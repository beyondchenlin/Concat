// SPDX-License-Identifier: AGPL-3.0-or-later
// Original native recovery, storage and tool ports; one implementation.

use std::collections::BTreeSet;
use std::fs::{self, File};
use std::io::Read;
use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;

use concat_agent::conversations::CONVERSATIONS_FILE_NAME;
use concat_agent::operations::{
    Invocation, JournalInspection, OPERATIONS_FILE_NAME, RecoveryReview, inspect_operations,
    inspect_recovery,
};
use concat_agent::sqlite::{
    DATABASE_FILE_NAME, NativeSqlite, PI_SCHEMA_VERSION, SqliteMethod, SqliteRequest,
    StorageInspection, StorageState, inspect_storage,
};
use concat_agent::{Phase, Reconciliation, RecoveryDecision};
use serde::Deserialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

use super::platform::{self, CurrentProject};
use super::tool_approval::NativeToolPermissions;
use super::{AgentBridge, Ordering};
use concat_agent::runtime_resources::random_capability;

/// A logical application store, never a caller-selected directory.
pub(crate) const STORAGE_ID: &str = "bk-cat-agent-session-v1";

type ProjectReader = Arc<dyn Fn() -> Result<Option<CurrentProject>, String> + Send + Sync>;

#[derive(Clone, Debug, Eq, PartialEq)]
struct Evidence {
    project: Option<CurrentProject>,
    storage: StorageInspection,
    journal: JournalInspection,
    session_revision: String,
    project_fingerprint: String,
    bindings_fingerprint: String,
    discard_conversations: Vec<u64>,
    discard_scope_error: Option<String>,
    operation_review: Option<RecoveryReview>,
    resume_task: Option<super::tasks::RecoveryTaskScope>,
    resume_scope_error: Option<String>,
}

impl Evidence {
    fn unfinished_pi(&self) -> bool {
        self.storage.counts.as_ref().is_some_and(|counts| {
            counts
                .tasks
                .iter()
                .any(|(status, count)| *count > 0 && status != "terminal")
                || counts.submissions.iter().any(|(status, count)| {
                    *count > 0 && !matches!(status.as_str(), "done" | "unanswered")
                })
        })
    }

    fn unsettled_edits(&self) -> bool {
        self.operation_review.as_ref().map_or_else(
            || {
                self.journal.needs_project_reconciliation > 0
                    || self.journal.applied_not_saved > 0
                    || self.journal.saved_not_notified > 0
            },
            |review| review.unreviewed_current > 0 || review.pending_other_projects > 0,
        )
    }

    fn interrupted(&self) -> bool {
        self.unfinished_pi() || self.unsettled_edits()
    }

    fn common_blocked_reason(&self) -> Option<&'static str> {
        if self.project.is_none() {
            return Some("agent.openProject");
        }
        if self.storage.state == StorageState::Existing && !self.storage.compatible {
            return Some("agent.errorRecoveryStorage");
        }
        if self
            .operation_review
            .as_ref()
            .is_some_and(|review| review.pending_other_projects > 0)
        {
            return Some("agent.errorRecoveryOtherProject");
        }
        None
    }

    fn blocked_reason(&self) -> Option<&str> {
        if let Some(reason) = self.common_blocked_reason() {
            return Some(reason);
        }
        if self.unfinished_pi() {
            self.resume_scope_error.as_deref().or_else(|| {
                self.resume_task
                    .is_none()
                    .then_some("agent.errorRecoverySnapshotMissing")
            })
        } else {
            None
        }
    }

    fn discard_blocked_reason(&self) -> Option<&str> {
        if let Some(reason) = self.common_blocked_reason() {
            return Some(reason);
        }
        if !self.unfinished_pi() {
            Some("agent.recoveryNoInterruptedTask")
        } else if let Some(error) = self.discard_scope_error.as_deref() {
            Some(error)
        } else if self.discard_conversations.is_empty() {
            Some("agent.errorRecoveryBinding")
        } else {
            None
        }
    }

    fn can_review_current_project(&self) -> bool {
        self.project.is_some()
            && self.operation_review.as_ref().is_some_and(|review| {
                review.unreviewed_current > 0 && review.pending_other_projects > 0
            })
    }

    fn decision_blocked_reason(&self, decision: &str) -> Option<&str> {
        if decision == "review" {
            return (!self.can_review_current_project()).then_some("agent.errorRecoveryScope");
        }
        if decision == "discard" {
            self.discard_blocked_reason()
        } else {
            self.blocked_reason()
        }
    }

    /// Opening a clean, already selected project admits its own conversation.
    /// Interrupted tasks, unsettled edits, mismatched stores and absent projects
    /// still require the existing explicit recovery path.
    fn can_bind_without_recovery_prompt(&self) -> bool {
        self.project.is_some() && !self.interrupted() && self.blocked_reason().is_none()
    }
}

#[derive(Clone)]
struct Snapshot {
    id: String,
    evidence: Evidence,
}

impl Snapshot {
    fn value(&self) -> Value {
        let project = self.evidence.project.as_ref();
        let schema = if self.evidence.storage.state == StorageState::Empty {
            json!("empty")
        } else {
            json!(self.evidence.storage.schema_version.unwrap_or(0))
        };
        json!({
            "snapshotId": self.id,
            "projectSession": project.map(|p| p.session_id.to_string()).unwrap_or_else(|| "none".into()),
            "projectRevision": project.map(|p| p.revision.to_string()).unwrap_or_else(|| "none".into()),
            "sessionRevision": self.evidence.session_revision,
            "schemaVersion": schema,
            "hasInterruptedWork": self.evidence.interrupted(),
            "hasUnfinishedPi": self.evidence.unfinished_pi(),
            "canReviewCurrentProject": self.evidence.can_review_current_project(),
            "canContinueInterrupted": self.evidence.unfinished_pi() && self.evidence.blocked_reason().is_none(),
            "operationFacts": self.evidence.operation_review.as_ref().map(RecoveryReview::facts),
            "resumeTask": self.evidence.resume_task.as_ref().map(super::tasks::RecoveryTaskScope::value),
            "canDiscardInterrupted": self.evidence.discard_blocked_reason().is_none(),
            "projectPath": project.map(|p| p.path.as_str()),
            "blockedReason": self.evidence.blocked_reason(),
        })
    }
}

#[derive(Default)]
struct ApprovalState {
    snapshot: Option<Snapshot>,
    pending: Option<Value>,
}

#[derive(Default)]
struct State {
    acquired: bool,
    granted: bool,
    reviewed_only: bool,
    initialize_empty: bool,
    database: Option<NativeSqlite>,
    closed_database: Option<String>,
    closed: bool,
    awaiting_delivery: BTreeSet<u64>,
    discard: Option<DiscardVerification>,
    resume: Option<ResumeVerification>,
}

#[derive(Clone)]
struct DiscardVerification {
    project: CurrentProject,
    project_fingerprint: String,
    bindings_fingerprint: String,
    conversations: Vec<u64>,
    attempted: bool,
    verified: bool,
}

#[derive(Clone)]
struct ResumeVerification {
    project: CurrentProject,
    project_fingerprint: String,
    bindings_fingerprint: String,
    review: RecoveryReview,
    scope: super::tasks::RecoveryTaskScope,
    attempted: bool,
    verified: bool,
}

impl State {
    fn execution_ready(&self) -> bool {
        self.granted
            && !self.closed
            && self.discard.as_ref().is_none_or(|scope| scope.verified)
            && self.resume.as_ref().is_none_or(|scope| scope.verified)
    }
}

/// A single component bound to an already-held cross-process session owner.
/// Slow work is serialised on the private worker. The UI approval lock is
/// separate and short-lived: no UI action waits for the editor or disk.
pub(crate) struct NativeSession {
    pub(crate) tasks: super::tasks::NativeTasks,
    bridge: Arc<AgentBridge>,
    handle: String,
    generation: String,
    project_reader: ProjectReader,
    state: Mutex<State>,
    approval: Mutex<ApprovalState>,
    pub(crate) tool_approval: NativeToolPermissions,
}

impl NativeSession {
    pub(crate) fn new(bridge: Arc<AgentBridge>, component_id: String) -> Result<Self, String> {
        let live = Arc::clone(&bridge.live);
        Self::with_reader(
            bridge,
            component_id,
            Arc::new(move || platform::current_project(&live)),
        )
    }

    fn with_reader(
        bridge: Arc<AgentBridge>,
        component_id: String,
        project_reader: ProjectReader,
    ) -> Result<Self, String> {
        if component_id.is_empty()
            || component_id.len() > 256
            || component_id.chars().any(char::is_control)
        {
            return Err("native component identity is invalid".into());
        }
        let handle = format!("{component_id}.{}", random_capability()?);
        if bridge.status()?.phase != Phase::RecoveryRequired {
            return Err("a new component requires a fresh recovery-only native generation".into());
        }
        bridge
            .owner
            .with_owned(&bridge.token, || ())
            .map_err(|error| error.to_string())?;
        bridge
            .component_claimed
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .map_err(|_| {
                "this native generation already belongs to a runtime component".to_owned()
            })?;
        let tool_approval = platform::new_tool_permissions(&bridge);
        Ok(Self {
            tasks: super::tasks::NativeTasks::new(Arc::clone(&bridge)),
            generation: bridge.token.generation().to_string(),
            bridge,
            handle,
            project_reader,
            state: Mutex::new(State::default()),
            approval: Mutex::new(ApprovalState::default()),
            tool_approval,
        })
    }

    fn state(&self) -> Result<MutexGuard<'_, State>, String> {
        self.state
            .lock()
            .map_err(|_| "native component state failed".into())
    }

    fn approval(&self) -> Result<MutexGuard<'_, ApprovalState>, String> {
        self.approval
            .lock()
            .map_err(|_| "native recovery approval state failed".into())
    }

    /// A page's ready event cannot bypass the native completion of an explicit
    /// discard. Writable recovery storage alone never admits a new model task.
    pub(crate) fn prepare_submission<T>(
        &self,
        intent: &super::tasks::SubmissionIntent,
        encode: impl FnOnce(Value) -> Result<T, super::tasks::SubmissionError>,
    ) -> Result<T, super::tasks::SubmissionError> {
        if !self.state()?.execution_ready() {
            return Err("agent.errorRecoveryPending".into());
        }
        self.tasks.prepare(intent, encode)
    }

    /// Read the same native project source used by recovery verification.
    /// This grants no authority and does not expose the writable live bridge.
    pub(crate) fn current_project(&self) -> Result<Option<CurrentProject>, String> {
        (self.project_reader)()
    }

    /// Presentation acknowledgement only. This does not grant execution or
    /// revive an owner; a page cannot manufacture a successful local review.
    pub(crate) fn reviewed_current_project(&self) -> bool {
        self.state
            .lock()
            .is_ok_and(|state| state.reviewed_only && !state.granted)
    }

    fn check_bound(&self, payload: &Value) -> Result<(), String> {
        if payload.get("ownerHandle").and_then(Value::as_str) != Some(self.handle.as_str())
            || payload.get("generation").and_then(Value::as_str) != Some(self.generation.as_str())
        {
            return Err("native owner handle or generation does not match this component".into());
        }
        Ok(())
    }

    fn check_owned(&self) -> Result<(), String> {
        self.bridge
            .owner
            .with_owned(&self.bridge.token, || ())
            .map_err(|error| error.to_string())
    }

    /// Worker-only: routes the exact native-wire/sqlite-port contract.
    pub(crate) fn handle(&self, payload: Value) -> Result<Value, String> {
        let method = text_field(&payload, "method")?.to_owned();
        if method == "mcp.authorize" {
            return self.authorize_tool_frame(&payload);
        }
        let mut state = self.state()?;
        if method == "ownership.acquire" {
            allow_keys(&payload, &["method", "storageId"])?;
            if text_field(&payload, "storageId")? != STORAGE_ID {
                return Err("only the application's fixed session store is available".into());
            }
            self.check_owned()?;
            if state.acquired || state.closed {
                return Err("this component cannot acquire a second host or restart".into());
            }
            state.acquired = true;
            return Ok(
                json!({"storageId": STORAGE_ID, "handle": self.handle, "generation": self.generation}),
            );
        }
        if method == "request.cancel" {
            allow_keys(
                &payload,
                &["method", "requestId", "ownerHandle", "generation"],
            )?;
            text_field(&payload, "requestId")?;
            if payload.get("ownerHandle").is_some() || payload.get("generation").is_some() {
                self.check_bound(&payload)?;
            }
            // The outer component capability was already checked. Cancelling
            // even an acquire revokes this component only; it grants nothing.
            self.bridge.stop();
            self.tool_approval.cancel();
            self.approval()?.pending = None;
            return Ok(Value::Null);
        }
        if !state.acquired {
            return Err("native ownership has not been acquired by this component".into());
        }
        self.check_bound(&payload)?;
        if method == "ownership.revoke" {
            allow_bound_keys(&payload, &[])?;
            self.bridge.stop();
            self.tool_approval.cancel();
            self.approval()?.pending = None;
            return Ok(Value::Null);
        }
        if method == "ownership.drainAndRelease" {
            allow_bound_keys(&payload, &[])?;
            self.bridge.stop();
            self.close_resources(&mut state)?;
            // A page cannot attest to its own destruction. Final OS-lock
            // release occurs only in shutdown after the platform closed event.
            return Ok(json!({"released": false, "awaitingComponentClose": true}));
        }
        if method.starts_with("sqlite.") {
            return self.sqlite(&mut state, payload);
        }
        self.check_owned()?;
        if state.closed {
            return Err("native component is closed".into());
        }
        match method.as_str() {
            "task.bind" => {
                allow_bound_keys(&payload, &["taskId", "conversationId"])?;
                if !state.execution_ready() {
                    return Err("agent.errorRecoveryPending".into());
                }
                let conversation = payload["conversationId"]
                    .as_u64()
                    .ok_or("runtime.invalidRequest")?;
                self.tasks
                    .bind(text_field(&payload, "taskId")?, conversation)?;
                Ok(Value::Null)
            }
            "network.open" => {
                allow_bound_keys(
                    &payload,
                    &["networkPermit", "url", "methodName", "headers", "body"],
                )?;
                let request = serde_json::from_value(json!({"url":payload["url"],"methodName":payload["methodName"],"headers":payload["headers"],"body":payload["body"]}))
                    .map_err(|_| "runtime.invalidRequest")?;
                self.tasks
                    .open(text_field(&payload, "networkPermit")?, request)
            }
            "network.read" => {
                allow_bound_keys(&payload, &["networkPermit", "streamId"])?;
                self.tasks
                    .network(text_field(&payload, "networkPermit")?)?
                    .read(text_field(&payload, "streamId")?)
            }
            "network.cancel" => {
                allow_bound_keys(&payload, &["networkPermit", "streamId"])?;
                self.tasks
                    .network(text_field(&payload, "networkPermit")?)?
                    .cancel_stream(text_field(&payload, "streamId")?)?;
                Ok(Value::Null)
            }
            "recovery.read" => {
                allow_bound_keys(&payload, &[])?;
                self.snapshot_locked(&state)
            }
            "recovery.resumeVerified" => {
                allow_bound_keys(&payload, &[])?;
                self.verify_resume(&mut state)
            }
            "recovery.discardVerified" => {
                allow_bound_keys(&payload, &[])?;
                self.verify_discard(&mut state)
            }
            "ownership.confirm" => {
                allow_bound_keys(&payload, &["snapshot", "approval"])?;
                self.confirm(&mut state, &payload)
            }
            "operation.acknowledge" => {
                allow_bound_keys(&payload, &["operationId"])?;
                if !state.granted {
                    return Err("save acknowledgements are unavailable during recovery".into());
                }
                let text = text_field(&payload, "operationId")?;
                let operation_id: u64 = text
                    .parse()
                    .map_err(|_| "invalid native operation identity".to_owned())?;
                if operation_id.to_string() != text
                    || !state.awaiting_delivery.contains(&operation_id)
                {
                    return Err("this component has not received that save notification".into());
                }
                let journal = self
                    .bridge
                    .journal
                    .lock()
                    .map_err(|_| "native journal state failed".to_owned())?
                    .clone()
                    .ok_or_else(|| "native journal is closed".to_owned())?;
                journal
                    .record_notified(operation_id)
                    .map_err(|error| error.to_string())?;
                state.awaiting_delivery.remove(&operation_id);
                Ok(Value::Null)
            }
            "mcp.send" => {
                allow_bound_keys(&payload, &["message", "invocation", "approvalTicket"])?;
                let mut message = payload
                    .get("message")
                    .filter(|value| value.is_object())
                    .ok_or_else(|| "one internal protocol object is required".to_owned())?
                    .clone();
                let invocation = payload
                    .get("invocation")
                    .map(parse_invocation)
                    .transpose()?;
                if message.get("method").and_then(Value::as_str) == Some("initialize")
                    && message
                        .pointer("/params/protocolVersion")
                        .and_then(Value::as_str)
                        != Some("2025-11-25")
                {
                    return Err(
                        "the internal protocol version does not match the pinned runtime".into(),
                    );
                }
                if message.get("method").and_then(Value::as_str) == Some("tools/call")
                    && message.pointer("/params/name").and_then(Value::as_str)
                        == Some("edit_apply_guarded")
                    && (!state.granted || invocation.is_none())
                {
                    return Err(
                        "guarded edits require native recovery approval and original Pi invocation"
                            .into(),
                    );
                }
                let guarded_edit = message.get("method").and_then(Value::as_str)
                    == Some("tools/call")
                    && message.pointer("/params/name").and_then(Value::as_str)
                        == Some("edit_apply_guarded");
                self.tasks
                    .authorize_tool(&mut message, invocation.as_ref())?;
                // Human approval is a separate native wait BEFORE the original
                // MCP client starts its unchanged execution deadline. Consume
                // exactly the approved invocation/arguments here; never wait
                // for a UI decision while holding the session/mailbox lock.
                if guarded_edit {
                    self.tool_approval.consume(
                        &message,
                        invocation.as_ref(),
                        text_field(&payload, "approvalTicket")?,
                    )?;
                } else if payload.get("approvalTicket").is_some() {
                    return Err("permission.onlyGuarded".into());
                }
                let tool_name = message
                    .pointer("/params/name")
                    .and_then(Value::as_str)
                    .map(str::to_owned);
                let response = self
                    .bridge
                    .handle_with_invocation(message, invocation.clone())?;
                if guarded_edit {
                    let reply = response.as_ref().ok_or("runtime.editReceiptUnconfirmed")?;
                    self.tasks.record_edit_result(
                        invocation
                            .as_ref()
                            .ok_or("runtime.editReceiptUnconfirmed")?,
                        reply,
                    )?;
                }
                if let (Some(name), Some(reply)) = (tool_name.as_deref(), response.as_ref()) {
                    self.tool_approval
                        .record_result(name, reply, invocation.as_ref());
                }
                Ok(response.unwrap_or(Value::Null))
            }
            _ => Err("unreviewed native port method".into()),
        }
    }

    /// Runs on the component's bounded approval worker, never its ordinary
    /// mailbox or the editor thread. The brief state checks bracket the human
    /// wait, so SQLite/model terminal frames can continue during approval.
    fn authorize_tool_frame(&self, payload: &Value) -> Result<Value, String> {
        allow_bound_keys(payload, &["message", "invocation"])?;
        self.check_bound(payload)?;
        let mut message = payload
            .get("message")
            .filter(|message| message.is_object())
            .ok_or("permission.invalidArguments")?
            .clone();
        if message.get("jsonrpc").and_then(Value::as_str) != Some("2.0")
            || message.get("method").and_then(Value::as_str) != Some("tools/call")
            || message.pointer("/params/name").and_then(Value::as_str) != Some("edit_apply_guarded")
        {
            return Err("permission.onlyGuarded".into());
        }
        let invocation = parse_invocation(
            payload
                .get("invocation")
                .ok_or("permission.missingInvocation")?,
        )?;
        let check = |message: &mut Value| -> Result<(), String> {
            let state = self.state()?;
            if !state.acquired || !state.execution_ready() || state.closed {
                return Err("agent.connectAndReview".into());
            }
            self.check_owned()?;
            self.tasks.authorize_tool(message, Some(&invocation))
        };
        // A business refusal is a normal tool result. It does not revoke the
        // model conversation or turn a declined edit into a transport error.
        let refused = |message: String| Ok(json!({"approved":false,"message":message}));
        if let Err(error) = check(&mut message) {
            return refused(error);
        }
        let ticket = match self.tool_approval.authorize(&message, Some(&invocation)) {
            Ok(Some(ticket)) => ticket,
            Ok(None) => return Err("permission.missingTicket".into()),
            Err(error) => return refused(error),
        };
        if let Err(error) = check(&mut message) {
            // Dispose of a grant whose task/owner retired during approval.
            let _ = self
                .tool_approval
                .consume(&message, Some(&invocation), &ticket);
            return refused(error);
        }
        Ok(json!({"approved":true,"ticket":ticket}))
    }

    /// A network reader can be cancelled without waiting behind its own read.
    pub(crate) fn cancel_network_frame(&self, payload: &Value) -> Result<Value, String> {
        self.check_bound(payload)?;
        allow_bound_keys(payload, &["networkPermit", "streamId"])?;
        self.tasks
            .network(text_field(payload, "networkPermit")?)?
            .cancel_stream(text_field(payload, "streamId")?)?;
        Ok(Value::Null)
    }

    /// Worker-only: gather current evidence without creating a writable store.
    #[cfg(any(test, feature = "bk-cat-native-probe"))]
    pub(crate) fn snapshot(&self) -> Result<Value, String> {
        let state = self.state()?;
        if !state.acquired || state.closed {
            return Err("native recovery is not open".into());
        }
        self.snapshot_locked(&state)
    }

    /// Worker-only: deliver only saves created in this active generation.
    /// Dequeuing is not proof of receipt; the bound page must acknowledge each
    /// operation separately. Recovery never drains a prior generation's queue.
    pub(crate) fn take_saved_notifications(&self) -> Result<Vec<Value>, String> {
        let mut state = self.state()?;
        if !state.acquired || !state.granted || state.closed {
            return Ok(Vec::new());
        }
        self.check_owned()?;
        let journal = self
            .bridge
            .journal
            .lock()
            .map_err(|_| "native journal state failed".to_owned())?
            .clone()
            .ok_or_else(|| "native journal is closed".to_owned())?;
        let saved = journal
            .take_saved_notifications()
            .map_err(|error| error.to_string())?;
        let mut result = Vec::with_capacity(saved.len());
        for notification in saved {
            state.awaiting_delivery.insert(notification.operation_id);
            result.push(json!({"operationId":notification.operation_id.to_string(),
                "ownerHandle":self.handle,"generation":self.generation,"saved":notification.saved}));
        }
        Ok(result)
    }

    fn snapshot_locked(&self, state: &State) -> Result<Value, String> {
        if state.granted {
            return Err("this generation has already completed recovery".into());
        }
        let evidence = self.read_evidence()?;
        let mut approval = self.approval()?;
        if approval
            .snapshot
            .as_ref()
            .is_none_or(|snapshot| snapshot.evidence != evidence)
        {
            approval.snapshot = Some(Snapshot {
                id: random_capability()?,
                evidence,
            });
            approval.pending = None;
        }
        Ok(approval
            .snapshot
            .as_ref()
            .expect("snapshot was just installed")
            .value())
    }

    /// Worker-only convenience for a clean project the user already opened.
    /// This grants no model fee permission, resumes no task and never relaxes
    /// the full project/storage revalidation in `confirm`.
    pub(crate) fn approve_clean_project(&self, snapshot_id: &str) -> Result<Option<Value>, String> {
        let mut state = self.approval()?;
        let snapshot = state
            .snapshot
            .as_ref()
            .ok_or("native recovery evidence is missing")?;
        if snapshot.id != snapshot_id {
            return Err("native project evidence changed before clean open".into());
        }
        if !snapshot.evidence.can_bind_without_recovery_prompt() || state.pending.is_some() {
            return Ok(None);
        }
        let approval = json!({
            "snapshotId": snapshot_id,
            "decision": "continue",
            "approvalId": random_capability()?
        });
        state.pending = Some(approval.clone());
        log::info!("bk-cat-agent-audit event=clean_project_bound_without_prompt");
        Ok(Some(approval))
    }

    /// UI-only intent. It takes only the short approval lock; the worker will
    /// re-read every authority-bearing fact before consuming the one-shot id.
    pub(crate) fn approve_from_ui(
        &self,
        snapshot_id: &str,
        decision: &str,
    ) -> Result<Value, String> {
        if !matches!(decision, "continue" | "discard" | "review") {
            return Err("the recovery decision is invalid".into());
        }
        let mut state = self.approval()?;
        let snapshot = state
            .snapshot
            .as_ref()
            .ok_or_else(|| "read native recovery evidence first".to_owned())?;
        if snapshot.id != snapshot_id {
            return Err("the displayed recovery snapshot is stale; inspect again".into());
        }
        if let Some(reason) = snapshot.evidence.decision_blocked_reason(decision) {
            return Err(reason.to_owned());
        }
        if state.pending.is_some() {
            return Err("this native recovery decision is already awaiting consumption".into());
        }
        let approval = json!({"snapshotId": snapshot_id, "decision": decision, "approvalId": random_capability()?});
        state.pending = Some(approval.clone());
        Ok(approval)
    }

    fn confirm(&self, state: &mut State, payload: &Value) -> Result<Value, String> {
        if state.granted || state.reviewed_only {
            return Err("recovery was already confirmed for this native generation".into());
        }
        let supplied = payload
            .get("approval")
            .ok_or_else(|| "native approval is missing".to_owned())?;
        allow_keys(supplied, &["snapshotId", "decision", "approvalId"])?;
        let snapshot = {
            let mut approvals = self.approval()?;
            let pending = approvals.pending.take().ok_or_else(|| {
                "a native user approval is required; the page cannot approve itself".to_owned()
            })?;
            if &pending != supplied {
                return Err(
                    "native recovery approval does not match the pending user decision".into(),
                );
            }
            let snapshot = approvals
                .snapshot
                .clone()
                .ok_or_else(|| "native recovery evidence is missing".to_owned())?;
            if payload.get("snapshot") != Some(&snapshot.value()) {
                return Err("the page changed the native recovery evidence".into());
            }
            snapshot
        };
        // Compare full current evidence, not page-supplied counts or a cache.
        let current = self.read_evidence()?;
        if current != snapshot.evidence {
            return Err("agent.errorRecoveryChanged".into());
        }
        let decision = text_field(supplied, "decision")?;
        if let Some(reason) = current.decision_blocked_reason(decision) {
            return Err(reason.to_owned());
        }
        let project = current
            .project
            .as_ref()
            .ok_or_else(|| "agent.openProject".to_owned())?;
        let review_only = decision == "review";
        let decision = match decision {
            "continue" | "review" => RecoveryDecision::ContinueAfterRevalidation,
            "discard" => RecoveryDecision::DiscardInterrupted,
            _ => return Err("invalid native recovery decision".into()),
        };
        self.bridge.confirm_recovery(
            Reconciliation {
                project_identity: format!("{}#{}", project.path, project.session_id),
                project_revision: project.revision.to_string(),
                session_revision: current.session_revision.clone(),
            },
            decision,
        )?;
        state.granted = true;
        let reviewed = if let Some(review) = &current.operation_review {
            if review.unreviewed_current > 0 {
                let result = (|| -> Result<RecoveryReview, String> {
                    let journal = self
                        .bridge
                        .journal
                        .lock()
                        .map_err(|_| "native journal state failed")?
                        .clone()
                        .ok_or("native journal is closed")?;
                    journal
                        .reconcile_review(review)
                        .map_err(|error| error.to_string())
                })();
                match result {
                    Ok(review) => Some(review),
                    Err(error) => {
                        self.bridge.stop();
                        return Err(error);
                    }
                }
            } else {
                Some(review.clone())
            }
        } else {
            None
        };
        if review_only {
            state.granted = false;
            state.reviewed_only = true;
            return Ok(
                json!({"generation":self.generation,"snapshotId":snapshot.id,
                "allowInitializeEmptyStore":false,"reconciledOperations":true,"reviewedOnly":true,
                "remainingOtherOperations":reviewed.as_ref().map_or(0,|review|review.pending_other_projects)}),
            );
        }
        state.initialize_empty = current.storage.state == StorageState::Empty;
        let mut grant = json!({
            "generation": self.generation,
            "snapshotId": snapshot.id,
            "allowInitializeEmptyStore": state.initialize_empty,
        });
        if current
            .operation_review
            .as_ref()
            .is_some_and(|review| review.unreviewed_current > 0)
        {
            grant["reconciledOperations"] = json!(true);
        }
        if matches!(decision, RecoveryDecision::ContinueAfterRevalidation)
            && current.unfinished_pi()
        {
            let scope = current
                .resume_task
                .clone()
                .ok_or("agent.errorRecoverySnapshotMissing")?;
            let review = reviewed.ok_or("agent.errorRecoverySnapshotInvalid")?;
            state.resume = Some(ResumeVerification {
                project: project.clone(),
                project_fingerprint: current.project_fingerprint.clone(),
                bindings_fingerprint: current.bindings_fingerprint.clone(),
                review,
                scope: scope.clone(),
                attempted: false,
                verified: false,
            });
            grant["resumeTask"] = scope.value();
        }
        if matches!(decision, RecoveryDecision::DiscardInterrupted) {
            // This scope permits original Pi cancellation only. There is no
            // model grant, task authority, edit permission or automatic resume.
            state.discard = Some(DiscardVerification {
                project: project.clone(),
                project_fingerprint: current.project_fingerprint,
                bindings_fingerprint: current.bindings_fingerprint,
                conversations: current.discard_conversations.clone(),
                attempted: false,
                verified: false,
            });
            grant["discardConversationIds"] = json!(current.discard_conversations);
        }
        Ok(grant)
    }

    /// One final native fact check, never a new authorization. A failed first
    /// check keeps admission closed and cannot be retried in this component.
    /// A duplicate after success is refused without undoing that verified state.
    fn verify_discard(&self, state: &mut State) -> Result<Value, String> {
        if !state.granted || state.closed {
            return Err("agent.errorRecoveryPending".into());
        }
        let scope = state.discard.as_mut().ok_or("agent.errorRecoveryPending")?;
        if scope.attempted {
            return Err("agent.errorRecoveryChanged".into());
        }
        scope.attempted = true;
        let expected = scope.clone();
        let current = self.read_evidence()?;
        if current.storage.state != StorageState::Existing
            || !current.storage.compatible
            || current.storage.counts.is_none()
            || current.interrupted()
            || current.project.as_ref() != Some(&expected.project)
            || current.project_fingerprint != expected.project_fingerprint
            || current.bindings_fingerprint != expected.bindings_fingerprint
        {
            return Err("agent.errorRecoveryChanged".into());
        }
        if self.tasks.recovery_conversations(&expected.project)? != expected.conversations
            || (self.project_reader)()?.as_ref() != Some(&expected.project)
        {
            return Err("agent.errorRecoveryChanged".into());
        }
        self.check_owned()?;
        state
            .discard
            .as_mut()
            .expect("discard review retained")
            .verified = true;
        Ok(json!({"verified":true}))
    }

    /// Native-only final check after the original store was opened paused.
    /// A failed attempt consumes this generation's recovery admission.
    fn verify_resume(&self, state: &mut State) -> Result<Value, String> {
        if !state.granted || state.closed {
            return Err("agent.errorRecoveryChanged".into());
        }
        let expected = {
            let review = state.resume.as_mut().ok_or("agent.errorRecoveryScope")?;
            if review.attempted {
                return Err("agent.errorRecoveryChanged".into());
            }
            review.attempted = true;
            review.clone()
        };
        let current = self.read_evidence()?;
        if !current.storage.compatible
            || current.project.as_ref() != Some(&expected.project)
            || current.project_fingerprint != expected.project_fingerprint
            || current.bindings_fingerprint != expected.bindings_fingerprint
            || current.operation_review.as_ref() != Some(&expected.review)
            || current.resume_task.as_ref() != Some(&expected.scope)
            || current.operation_review.as_ref().is_none_or(|review| {
                review.unreviewed_current > 0 || review.pending_other_projects > 0
            })
        {
            return Err("agent.errorRecoveryChanged".into());
        }
        self.check_owned()?;
        // Clear the old task diagnostics before the runtime can schedule any
        // new tool. The later presentation event must not reset an approval.
        self.tool_approval.begin_task()?;
        let result =
            self.tasks
                .prepare_recovery(&expected.scope, &expected.project, &expected.review)?;
        if (self.project_reader)()?.as_ref() != Some(&expected.project) {
            self.tasks.abandon();
            return Err("agent.errorRecoveryChanged".into());
        }
        self.check_owned()?;
        state
            .resume
            .as_mut()
            .expect("resume review retained")
            .verified = true;
        Ok(result)
    }

    fn read_evidence(&self) -> Result<Evidence, String> {
        self.check_owned()?;
        let project = (self.project_reader)()?;
        let storage = inspect_storage(&self.bridge.owner, &self.bridge.token)
            .map_err(|error| error.to_string())?;
        let journal = inspect_operations(&self.bridge.owner, &self.bridge.token)
            .map_err(|error| error.to_string())?;
        let operation_review = project
            .as_ref()
            .map(|project| {
                inspect_recovery(&self.bridge.owner, &self.bridge.token, &project.path)
                    .map_err(|error| error.to_string())
            })
            .transpose()?;
        // The owner remains held, but read-only file I/O never holds its gate.
        // Stop can revoke immediately, and every block plus the final result
        // rechecks the original generation before approval can be consumed.
        let mut digest = Sha256::new();
        let mut bindings_fingerprint = String::new();
        for name in [
            DATABASE_FILE_NAME,
            OPERATIONS_FILE_NAME,
            CONVERSATIONS_FILE_NAME,
        ] {
            let mut file_digest = Sha256::new();
            for suffix in ["", "-wal", "-journal"] {
                fingerprint(
                    &self
                        .bridge
                        .owner
                        .storage_root()
                        .join(format!("{name}{suffix}")),
                    &mut file_digest,
                    || self.check_owned(),
                )?;
            }
            let file_fingerprint = format!("{:x}", file_digest.finalize());
            digest.update(file_fingerprint.as_bytes());
            if name == CONVERSATIONS_FILE_NAME {
                bindings_fingerprint = file_fingerprint;
            }
        }
        let mut project_digest = Sha256::new();
        if let Some(project) = &project {
            fingerprint(
                &concat_host::projects::manifest_path(Path::new(&project.path)),
                &mut project_digest,
                || self.check_owned(),
            )?;
        }
        let project_fingerprint = format!("{:x}", project_digest.finalize());
        digest.update(project_fingerprint.as_bytes());
        let revision = format!("{:x}", digest.finalize());
        if (self.project_reader)()? != project {
            return Err(
                "the current native project changed while reading recovery evidence".into(),
            );
        }
        self.check_owned()?;
        let mut evidence = Evidence {
            project,
            storage,
            journal,
            session_revision: revision,
            project_fingerprint,
            bindings_fingerprint,
            discard_conversations: Vec::new(),
            discard_scope_error: None,
            operation_review,
            resume_task: None,
            resume_scope_error: None,
        };
        if evidence.unfinished_pi() && evidence.common_blocked_reason().is_none() {
            let project = evidence.project.as_ref().expect("checked native project");
            match self.tasks.recovery_conversations(project) {
                Ok(conversations) if !conversations.is_empty() => {
                    evidence.discard_conversations = conversations;
                }
                Ok(_) => {
                    evidence.discard_scope_error = Some("agent.errorRecoveryBinding".into());
                }
                Err(error) => evidence.discard_scope_error = Some(error),
            }
        }
        if evidence.unfinished_pi() && evidence.common_blocked_reason().is_none() {
            let project = evidence.project.as_ref().expect("checked native project");
            match self.tasks.recovery_task_scope(project) {
                Ok(Some(scope)) => evidence.resume_task = Some(scope),
                Ok(None) => evidence.resume_scope_error = Some("agent.errorRecoveryScope".into()),
                Err(error) => evidence.resume_scope_error = Some(error),
            }
        }
        if (self.project_reader)()? != evidence.project {
            return Err("agent.errorRecoveryChanged".into());
        }
        self.check_owned()?;
        Ok(evidence)
    }

    fn sqlite(&self, state: &mut State, payload: Value) -> Result<Value, String> {
        let request: SqliteRequest = serde_json::from_value(payload)
            .map_err(|_| "invalid native SQLite request".to_owned())?;
        if request.method == SqliteMethod::Open {
            self.check_owned()?;
            if request.expected_schema_version != Some(PI_SCHEMA_VERSION) {
                return Err("the requested database schema is not the pinned Pi version".into());
            }
            if !state.granted || state.closed {
                return Err("writable storage requires a consumed native recovery approval".into());
            }
            if state.database.is_some() || state.closed_database.is_some() {
                return Err("this component already opened its one database connection".into());
            }
            let database = NativeSqlite::open_request(
                &self.bridge.owner,
                &self.bridge.token,
                &self.handle,
                state.initialize_empty,
                &request,
            )
            .map_err(|error| error.to_string())?;
            let result = json!({"databaseId": database.database_id()});
            state.database = Some(database);
            return Ok(result);
        }
        if request.method == SqliteMethod::Close
            && state.database.is_none()
            && request.database_id == state.closed_database
            && state.closed_database.is_some()
            && request.transaction_id.is_none()
            && request.sql.is_none()
            && request.params.is_none()
            && request.expected_schema_version.is_none()
            && request.allow_initialize_empty_store.is_none()
        {
            return Ok(Value::Null);
        }
        let database = state
            .database
            .as_mut()
            .ok_or_else(|| "the component has no matching open database".to_owned())?;
        let result = database
            .handle(&request)
            .map_err(|error| error.to_string())?;
        if request.method == SqliteMethod::Close {
            state.closed_database = Some(database.database_id().to_owned());
            state.database.take();
        }
        Ok(result)
    }

    fn close_resources(&self, state: &mut State) -> Result<(), String> {
        if let Some(database) = state.database.as_mut() {
            database.close().map_err(|error| error.to_string())?;
            state.closed_database = Some(database.database_id().to_owned());
            state.database.take();
        }
        self.bridge.close_journal()?;
        state.awaiting_delivery.clear();
        self.approval()?.pending = None;
        Ok(())
    }

    /// Called only by native glue after its actual platform closed event.
    /// A failed close/drain retains the revoked lock; no newer component wins.
    pub(crate) fn shutdown(&self) -> Result<(), String> {
        self.bridge.stop();
        self.tool_approval.cancel();
        self.tasks.abandon();
        {
            let mut state = self.state()?;
            self.close_resources(&mut state)?;
            state.closed = true;
        }
        self.bridge.finish_handoff(Duration::from_secs(3))
    }
}

impl Drop for NativeSession {
    fn drop(&mut self) {
        self.bridge.stop();
        self.tool_approval.cancel();
        self.tasks.abandon();
        // This is only a fail-closed fallback. Explicit shutdown owns the
        // platform-destruction acknowledgement and final handoff.
        let state = self
            .state
            .get_mut()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(database) = state.database.as_mut() {
            let _ = database.close();
        }
        let _ = self.bridge.close_journal();
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct WireInvocation {
    conversation_id: u64,
    task_id: u64,
    call_id: String,
}

fn parse_invocation(value: &Value) -> Result<Invocation, String> {
    let wire: WireInvocation = serde_json::from_value(value.clone())
        .map_err(|_| "the original Pi invocation identity is invalid".to_owned())?;
    if wire.conversation_id > 9_007_199_254_740_991
        || wire.task_id > 9_007_199_254_740_991
        || wire.call_id.is_empty()
        || wire.call_id.len() > 512
        || wire.call_id.chars().any(char::is_control)
    {
        return Err("the original Pi invocation identity is invalid".into());
    }
    Ok(Invocation {
        conversation_id: wire.conversation_id,
        task_id: wire.task_id,
        call_id: wire.call_id,
    })
}

fn text_field<'a>(value: &'a Value, field: &str) -> Result<&'a str, String> {
    value
        .get(field)
        .and_then(Value::as_str)
        .filter(|value| !value.is_empty())
        .ok_or_else(|| format!("native message requires {field}"))
}

fn allow_keys(value: &Value, allowed: &[&str]) -> Result<(), String> {
    let object = value
        .as_object()
        .ok_or_else(|| "native payload must be an object".to_owned())?;
    if object.keys().any(|key| !allowed.contains(&key.as_str())) {
        return Err("native message contains an unreviewed field".into());
    }
    Ok(())
}

fn allow_bound_keys(value: &Value, extra: &[&str]) -> Result<(), String> {
    let mut allowed = vec!["method", "ownerHandle", "generation"];
    allowed.extend_from_slice(extra);
    allow_keys(value, &allowed)
}

/// Hash content, not counts alone: edits preserving row counts still invalidate
/// a displayed recovery approval. Only native-owned/selected paths reach here.
fn fingerprint(
    path: &Path,
    digest: &mut Sha256,
    check: impl Fn() -> Result<(), String>,
) -> Result<(), String> {
    check()?;
    digest.update(path.to_string_lossy().as_bytes());
    match fs::symlink_metadata(path) {
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            digest.update([0]);
            Ok(())
        }
        Err(error) => Err(format!("recovery evidence could not be read: {error}")),
        Ok(metadata) => {
            if metadata.file_type().is_symlink() || !metadata.is_file() {
                return Err("recovery evidence is not an ordinary file".into());
            }
            #[cfg(windows)]
            {
                use std::os::windows::fs::MetadataExt;
                if metadata.file_attributes() & 0x400 != 0 {
                    return Err("recovery evidence cannot be a reparse point".into());
                }
            }
            digest.update([1]);
            digest.update(metadata.len().to_le_bytes());
            let mut file =
                File::open(path).map_err(|error| format!("read recovery evidence: {error}"))?;
            let mut read_total = 0_u64;
            let mut buffer = [0_u8; 64 * 1024];
            loop {
                check()?;
                let read = file
                    .read(&mut buffer)
                    .map_err(|error| format!("read recovery evidence: {error}"))?;
                if read == 0 {
                    break;
                }
                read_total += read as u64;
                digest.update(&buffer[..read]);
            }
            if read_total != metadata.len() {
                return Err("recovery evidence changed while it was being read".into());
            }
            Ok(())
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
//! Android adapter to the original shared runtime mailbox.
use crate::agent::AgentBridge;
use crate::agent::generation::GenerationRequest;
use crate::agent::native::{NativeSession, STORAGE_ID};
use crate::agent::tasks::{RecoveredTask, SubmissionError, SubmissionIntent, TaskMode};
use concat_agent::configuration::ConfigurationSnapshot;
use concat_agent::runtime_host::{PlatformHost, RuntimeCallbacks};
use concat_agent::runtime_resources::{RuntimeResources, random_capability};
use concat_agent::transport::{
    ByteBudget, ByteReservation, MAX_BRIDGE_FRAME_BYTES, MAX_QUEUED_FRAME_BYTES,
};
use concat_api::AppDirs;
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{self, SyncSender};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// Trusted native UI contract. Implementations must enqueue refreshes rather
/// than call back while a native permission or runtime gate is held.
/// A writing recovery requires the actual native workspace to restore its
/// original ticket, and a terminal result must be handled by that workspace.
pub(crate) trait RuntimeUi: concat_agent::tool_approval::PermissionUi {
    fn accepted(&self, intent: SubmissionIntent);
    fn editor_changed(&self) {}
    fn recover_writing(
        &self,
        task: &RecoveredTask,
        revoked: Arc<AtomicBool>,
    ) -> Result<GenerationRequest, String>;
    fn complete_writing(&self, request: GenerationRequest, result: Result<String, String>);
}

include!("../../concat-agent/shared/native_runtime/mailbox.rs");

impl EmbeddedRuntime {
    pub(crate) fn start(dirs: &AppDirs, bridge: Arc<AgentBridge>) -> Result<Arc<Self>, String> {
        let component = random_capability()?;
        let resources = Arc::new(crate::runtime_host::bundled_resources(dirs, &component)?);
        Self::start_with(bridge, component, resources, |resources, callbacks| {
            crate::runtime_host::open_resources(&resources, callbacks)
        })
    }

    pub(crate) fn retired(&self) -> bool {
        self.view().closed
            && self
                .bridge
                .status()
                .is_ok_and(|status| status.phase == concat_agent::Phase::Released)
    }

    pub(crate) fn submit_from_mobile_ui(&self, intent: SubmissionIntent) -> Result<(), String> {
        self.queue_submission(intent)
    }

    /// Runs under the final native editor and owner gate; no I/O or locks on
    /// the outer Android controller. The original task is the only authority.
    pub(crate) fn validate_mobile_edit(
        &self,
        current: &concat_agent::editor_link::CurrentProject,
        selected: Option<&concat_agent::scripts::VersionBinding>,
    ) -> Result<(), String> {
        if self.revoked.load(Ordering::Acquire) {
            return Err("permission.stopped".into());
        }
        self.native.tasks.validate_edit_context(
            current,
            current.session_id,
            current.revision,
            true,
            selected,
        )
    }

    /// The UI can approve only the recovery snapshot it actually displayed.
    pub(crate) fn confirm_mobile_recovery(
        &self,
        expected: &str,
        decision: &str,
    ) -> Result<(), String> {
        let view = self.view();
        if self.revoked.load(Ordering::Acquire)
            || view.phase != "recovery"
            || view
                .snapshot
                .as_ref()
                .and_then(|s| s["snapshotId"].as_str())
                != Some(expected)
            || !matches!(decision, "continue" | "discard" | "review")
        {
            return Err("agent.errorRecoveryChanged".into());
        }
        let approval = self.native.approve_from_ui(expected, decision)?;
        self.command(
            json!({"method":"runtime.confirmRecovery","approval":approval}),
            CommandKind::Confirm,
        )
    }

    /// A manual native save, not a model command. Match the immutable session
    /// and verify the actual manifest against its Written receipt. A failure
    /// cannot undo a successful user save; retire agent authority instead.
    pub(crate) fn observe_written_save(&self, receipt: &concat_host::session::WrittenProjectSave) {
        if self.revoked.load(Ordering::Acquire) || !self.bridge.owns_written_save(receipt) {
            return;
        }
        match self.bridge.record_saved(
            receipt.path(),
            receipt.session(),
            receipt.revision(),
            receipt.document(),
        ) {
            Ok(_) => self.poll_saved(),
            Err(_) if self.revoked.load(Ordering::Acquire) => {}
            Err(error) => self.fail_live_work(&error),
        }
    }

    pub(crate) fn owns_project_session(
        &self,
        current: &concat_agent::editor_link::CurrentProject,
    ) -> bool {
        self.bridge.owns_project_session(current)
    }

    fn publish(&self) {
        self.bridge.runtime_ui().changed();
    }

    fn missing_startup_project(&self) {
        self.fail_live_work("agent.openProject");
    }

    fn accept_ui_submission(&self, intent: SubmissionIntent) {
        self.bridge.runtime_ui().accepted(intent);
    }

    fn recover_writing_context(&self, task: &RecoveredTask) -> Result<GenerationRequest, String> {
        self.bridge
            .runtime_ui()
            .recover_writing(task, Arc::clone(&self.revoked))
    }

    fn deliver_generation(&self, request: GenerationRequest, result: Result<String, String>) {
        self.bridge.runtime_ui().complete_writing(request, result);
    }
}

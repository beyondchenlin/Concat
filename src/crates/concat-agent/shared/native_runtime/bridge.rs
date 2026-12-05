// SPDX-License-Identifier: AGPL-3.0-or-later
// Shared native endpoint, included only in trusted platform agent modules.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use concat_agent::operations::{Invocation, OperationJournal};
use concat_agent::{OwnerStatus, OwnerToken, Reconciliation, RecoveryDecision, SessionOwner};
use concat_api::{Api, ApiError, AppDirs, OpenProjects, Request};
use concat_host::export::Exporter;
use concat_mcp::Backend;
use serde_json::{Value, json};

use self::platform::{Live, PlatformState};

type JournalSlot = Arc<Mutex<Option<Arc<OperationJournal>>>>;
type InvocationSlot = Arc<Mutex<Option<Invocation>>>;

/// One internal protocol endpoint, bound to one persistent-storage owner.
///
/// Only trusted native platform glue may hold this object. Its recovery and
/// lifecycle methods are deliberately absent from the model's tool catalogue.
pub struct AgentBridge {
    dirs: AppDirs,
    owner: Arc<SessionOwner>,
    token: OwnerToken,
    live: Arc<Live>,
    protocol: Mutex<concat_mcp::Session>,
    journal: JournalSlot,
    invocation: InvocationSlot,
    component_claimed: AtomicBool,
    _platform: PlatformState,
}

impl AgentBridge {
    /// Finish construction after the platform has bound its actual native
    /// project source. All ownership, protocol, journal and invocation logic
    /// below is identical on both platforms.
    fn from_native_owner(
        dirs: &AppDirs,
        owner: Arc<SessionOwner>,
        token: OwnerToken,
        live: Arc<Live>,
        open: OpenProjects,
        exporter: Exporter,
        platform_state: PlatformState,
    ) -> Result<Self, String> {
        let mut api = Api::with_dirs(dirs.clone(), Arc::new(|_| {}));
        api.share_open_projects(open);
        api.share_exporter(exporter);
        api.share_window(Arc::clone(&live) as Arc<dyn concat_api::WindowLink>);
        api.add_capability("edit.guarded");
        let journal = Arc::new(Mutex::new(None));
        let invocation = Arc::new(Mutex::new(None));
        let backend = AgentBackend {
            api,
            owner: Arc::clone(&owner),
            token: token.clone(),
            journal: Arc::clone(&journal),
            invocation: Arc::clone(&invocation),
        };
        Ok(Self {
            dirs: dirs.clone(),
            owner,
            token,
            live,
            protocol: Mutex::new(concat_mcp::Session::embedded(Box::new(backend))),
            journal,
            invocation,
            component_claimed: AtomicBool::new(false),
            _platform: platform_state,
        })
    }

    /// The native host's current recovery/admission state, with no authority.
    pub fn status(&self) -> Result<OwnerStatus, String> {
        self.owner.status().map_err(|error| error.to_string())
    }

    /// Resolve one actual MCP frame on a background thread.
    ///
    /// The platform must also validate the local page's origin and original
    /// generation before reaching this entry. It is not a general IPC server.
    pub fn handle(&self, message: Value) -> Result<Option<Value>, String> {
        self.handle_with_invocation(message, None)
    }

    /// The private platform channel supplies original Pi call identity outside
    /// model arguments. The protocol lock scopes it to exactly this one frame.
    pub(crate) fn handle_with_invocation(
        &self,
        message: Value,
        invocation: Option<Invocation>,
    ) -> Result<Option<Value>, String> {
        // A protocol cancellation must never queue behind the mutex held by
        // the native edit it is trying to stop. Retire this whole host bridge;
        // continuing requires native reconciliation and a new bridge, never
        // replaying a cancelled Pi queue. This path also serves queued calls.
        if message.get("jsonrpc") == Some(&json!("2.0"))
            && message.get("method").and_then(Value::as_str) == Some("notifications/cancelled")
            && message.get("id").is_none()
            && message
                .pointer("/params/requestId")
                .is_some_and(|id| id.is_string() || id.is_i64() || id.is_u64())
        {
            self.stop();
            return Ok(None);
        }
        if platform::on_ui_thread()? {
            return Err("the embedded protocol must run off the native editing thread".to_owned());
        }
        self.owner
            .with_owned(&self.token, || ())
            .map_err(|error| error.to_string())?;
        let mut protocol = self
            .protocol
            .lock()
            .map_err(|_| "the embedded protocol failed".to_owned())?;
        *self
            .invocation
            .lock()
            .map_err(|_| "native invocation state failed".to_owned())? = invocation;
        let _scope = InvocationScope(&self.invocation);
        Ok(protocol.handle(message))
    }

    /// Record a real native user decision after storage and project reconciliation.
    ///
    /// The caller must first discard or revalidate the interrupted Pi queue.
    /// This function does not resume it, call a provider, or start any scheduler.
    pub fn confirm_recovery(
        &self,
        state: Reconciliation,
        decision: RecoveryDecision,
    ) -> Result<(), String> {
        self.owner
            .confirm_recovery(&self.token, state, decision)
            .map_err(|error| error.to_string())?;
        let journal = match OperationJournal::open(&self.owner, &self.token) {
            Ok(journal) => Arc::new(journal),
            Err(error) => {
                self.stop();
                return Err(error.to_string());
            }
        };
        *self
            .journal
            .lock()
            .map_err(|_| "native journal state failed".to_owned())? = Some(journal);
        Ok(())
    }

    /// Consume a genuine native Written result. Document matching and hashing
    /// happen over the same file bytes, never over a second later path read.
    pub(crate) fn record_saved(
        &self,
        path: &str,
        session: u64,
        revision: u64,
        expected_document: &Value,
    ) -> Result<u64, String> {
        let journal = self
            .journal
            .lock()
            .map_err(|_| "native journal state failed".to_owned())?
            .clone();
        match journal {
            Some(journal) => journal
                .record_saved_document(path, session, revision, expected_document)
                .map_err(|error| error.to_string()),
            None => Ok(0),
        }
    }

    /// Trusted native save callback. The receipt carries both file digests
    /// and cannot be constructed by the model or transport.
    pub(crate) fn record_native_saved(
        &self, proof: &concat_host::session::WrittenProjectSave,
    ) -> Result<u64, String> {
        let journal = self.journal.lock().map_err(|_| "native journal state failed".to_owned())?.clone();
        match journal {
            Some(journal) => journal.record_native_saved(proof).map_err(|error| error.to_string()),
            None => Ok(0),
        }
    }

    /// Connections and their permits must close before ownership is released.
    fn close_journal(&self) -> Result<(), String> {
        self.journal
            .lock()
            .map_err(|_| "native journal state failed".to_owned())?
            .take();
        Ok(())
    }

    /// Retire later admission first, then cancel this bridge's queued requests.
    /// This UI-safe request does not wait for an admitted synchronous write;
    /// finish_handoff fences and drains that work before ownership is released.
    pub fn stop(&self) {
        self.owner.request_stop();
        platform::cancel_pending(&self.live);
    }

    /// Release the lock only after the runtime and its writable storage close.
    ///
    /// Must run on a background thread while the native event loop can drain its
    /// callbacks. A timeout keeps the revoked owner locked; it never steals it.
    pub fn finish_handoff(&self, timeout: Duration) -> Result<(), String> {
        if platform::on_ui_thread()? {
            return Err("agent handoff must drain on a background thread".to_owned());
        }
        self.stop();
        self.close_journal()?;
        self.owner
            .finish_handoff(timeout)
            .map_err(|error| error.to_string())
    }
}

impl Drop for AgentBridge {
    fn drop(&mut self) {
        self.stop();
    }
}

struct InvocationScope<'a>(&'a Mutex<Option<Invocation>>);

impl Drop for InvocationScope<'_> {
    fn drop(&mut self) {
        self.0
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .take();
    }
}

struct AgentBackend {
    api: Api,
    owner: Arc<SessionOwner>,
    token: OwnerToken,
    journal: JournalSlot,
    invocation: InvocationSlot,
}

impl Backend for AgentBackend {
    fn call(&mut self, request: Request) -> Result<Value, ApiError> {
        concat_agent::editor_protocol::dispatch_embedded(
            &mut self.api,
            &self.owner,
            &self.token,
            &self.journal,
            &self.invocation,
            request,
            native_edit_checkpoint,
        )
    }

    fn describe(&self) -> Value {
        json!({ "mode": "embedded-current-window", "automaticRetry": false })
    }
}

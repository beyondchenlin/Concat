// SPDX-License-Identifier: AGPL-3.0-or-later
// Shared original runtime mailbox; native platform hooks own UI, not execution.

const CHANNEL: &str = "bk-cat-runtime-v1";
const MAX_FRAME_BYTES: usize = MAX_BRIDGE_FRAME_BYTES;
// Human command admission keeps its existing smaller bound; only persisted
// history/network/database frames need the larger transport envelope.
const MAX_COMMAND_FRAME_BYTES: usize = 2 * 1024 * 1024;

#[derive(Debug)]
pub(crate) enum FrameEncodingError {
    TooLarge,
    Serialization(serde_json::Error),
}

impl std::fmt::Display for FrameEncodingError {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::TooLarge => formatter.write_str("native response exceeds frame limit"),
            Self::Serialization(error) => std::fmt::Display::fmt(error, formatter),
        }
    }
}

impl From<FrameEncodingError> for SubmissionError {
    fn from(error: FrameEncodingError) -> Self {
        match error {
            FrameEncodingError::TooLarge => Self::RejectedInput("runtime.inputTooLarge"),
            FrameEncodingError::Serialization(error) => Self::Failed(error.to_string()),
        }
    }
}

/// Use the real envelope for every bound check, including JSON escapes and
/// the component/command identifiers. Admitted commands send these same bytes.
pub(crate) fn encode_frame(
    component: &str,
    mut envelope: Value,
) -> Result<String, FrameEncodingError> {
    envelope["channel"] = json!(CHANNEL);
    envelope["component"] = json!(component);
    let serialized = serde_json::to_string(&envelope).map_err(FrameEncodingError::Serialization)?;
    if serialized.len() > MAX_FRAME_BYTES {
        return Err(FrameEncodingError::TooLarge);
    }
    Ok(serialized)
}

struct EncodedCommand {
    id: String,
    serialized: String,
}

// Covers queued platform creation/focus and loading the controlled scripts. This is
// independent of the device smoke's unchanged 60-second production observation.
const LOAD_TIMEOUT: Duration = Duration::from_secs(30);
const LOAD_TIMEOUT_MESSAGE: &str = "runtime.loadTimeout";
const SEND_WAIT_TIMEOUT_MESSAGE: &str = "runtime.waitTimeout";

fn load_failure_message(code: &str) -> Option<&'static str> {
    match code {
        "web-platform" | "weak-references" | "secure-random" | "cancellation"
        | "collection-methods" | "promise-resolvers" | "structured-clone" => {
            Some("runtime.webCapability")
        }
        "script-resource" => Some("runtime.scriptResource"),
        "script-execution" | "runtime-missing" | "bootstrap-missing" => {
            Some("runtime.scriptExecution")
        }
        _ => None,
    }
}

type MailboxJob = Box<dyn FnOnce() + Send + 'static>;

fn spawn_mailbox(job: MailboxJob) -> std::io::Result<()> {
    std::thread::Builder::new()
        .name("bk-cat-native-mailbox".into())
        .spawn(job)
        .map(|_| ())
}

#[derive(Clone, Default)]
pub(crate) struct RuntimeView {
    pub loaded: bool,
    pub phase: String,
    pub snapshot: Option<Value>,
    pub error: String,
    pub closed: bool,
    pub configuration: Option<Value>,
    pub presentation: Option<Value>,
    pub task_running: bool,
    pub task_title: String,
    /// An explicit send is retained locally; no model task or grant exists yet.
    pub waiting_for_ready: bool,
}

fn clean_startup_snapshot(snapshot: &Value) -> bool {
    snapshot["snapshotId"]
        .as_str()
        .is_some_and(|id| !id.is_empty())
        && snapshot["projectPath"]
            .as_str()
            .is_some_and(|path| !path.is_empty())
        && snapshot["hasInterruptedWork"] == false
        && snapshot.get("blockedReason") == Some(&Value::Null)
}

// The transport phase "recovery" also occurs during every normal startup.
// Shape checks here are presentation/protocol checks, never execution grants.
// The native session still revalidates the complete evidence before binding.
fn complete_recovery_snapshot(snapshot: &Value) -> bool {
    snapshot["snapshotId"].as_str().is_some_and(|id| !id.is_empty())
        && snapshot["projectPath"].as_str().is_some_and(|path| !path.is_empty())
        && snapshot["hasInterruptedWork"].is_boolean()
        && (snapshot.get("blockedReason") == Some(&Value::Null)
            || snapshot["blockedReason"].as_str().is_some_and(|s| !s.trim().is_empty()))
}

impl RuntimeView {
    /// One shared native presentation decision for desktop and mobile.
    /// Unknown evidence is checking, not an invitation to approve recovery.
    /// Genuine interrupted/blocked snapshots stay reviewable even if a
    /// previous manual recovery action was refused.
    pub(crate) fn recovery_presentation(&self) -> &'static str {
        if self.closed { return "none"; }
        let checking = if self.error.is_empty() { "checking" } else { "failed" };
        match self.phase.as_str() {
            "loading" | "new" | "acquiring" | "activating" => checking,
            "recovery" => match self.snapshot.as_ref() {
                None => checking,
                Some(s) if !complete_recovery_snapshot(s) => "failed",
                Some(s) if clean_startup_snapshot(s) => checking,
                Some(_) => "review",
            },
            _ => "none",
        }
    }

    pub(crate) fn may_wait_for_readiness(&self) -> bool {
        // Recovery and activation require actual clean native evidence.
        // Only earlier startup phases may still await their first snapshot.
        !self.closed
            && self.error.is_empty()
            && !self.task_running
            && match self.phase.as_str() {
                "loading" | "new" | "acquiring" => {
                    self.snapshot.as_ref().is_none_or(clean_startup_snapshot)
                }
                "recovery" | "activating" => {
                    self.snapshot.as_ref().is_some_and(clean_startup_snapshot)
                }
                _ => false,
            }
    }
}

fn finish_task_view(
    view: &mut RuntimeView,
    successful: bool,
    edit_without_changes: bool,
    native_refusal: Option<String>,
) -> Result<(), String> {
    view.task_running = false;
    view.task_title.clear();
    // A terminal model receipt cannot erase a native/runtime failure already
    // recorded for this task. queue_submission clears errors for a new task.
    if !view.error.is_empty() {
        return Err(view.error.clone());
    }
    if edit_without_changes {
        if let Some(reason) = native_refusal {
            // A native preflight rejection or human refusal/expiry, before
            // any execution permit was consumed, is a completed zero-write
            // outcome. Keep its reason visible without blocking new input.
            view.task_title = reason;
        } else {
            return Err("runtime.editUnverified".into());
        }
    } else if !successful {
        return Err("runtime.taskIncomplete".into());
    }
    Ok(())
}

#[derive(Clone, Copy)]
enum CommandKind {
    Start,
    Inspect,
    Confirm,
    AutoConfirm,
    Submit,
    Observe,
}

impl CommandKind {
    fn is_confirmation(self) -> bool {
        matches!(self, Self::Confirm | Self::AutoConfirm)
    }
}

enum Work {
    Frame {
        envelope: Value,
        bytes: ByteReservation,
    },
    ApprovalFinished {
        id: String,
        result: Result<Value, String>,
    },
    SavedScan,
    Submit,
    Waiting,
    Closed,
}

/// Local user intent only. The snapshot contains no secret and grants no access.
struct WaitingSubmission {
    intent: SubmissionIntent,
    configuration: ConfigurationSnapshot,
    deadline: Instant,
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct AcceptedSubmission {
    task: String,
    conversation: u64,
    submission: u64,
}

impl AcceptedSubmission {
    fn parse(value: &Value) -> Result<Self, String> {
        let integer = |field: &str| {
            value[field]
                .as_u64()
                .filter(|id| *id <= 9_007_199_254_740_991)
                .ok_or("runtime.protocolViolation".to_owned())
        };
        Ok(Self {
            task: value["taskId"]
                .as_str()
                .filter(|id| !id.is_empty() && id.len() <= 256)
                .ok_or("runtime.protocolViolation")?
                .to_owned(),
            conversation: integer("conversationId")?,
            submission: integer("submissionId")?,
        })
    }
}

/// One web component, one already-owned native session. Queues carry messages,
/// never model jobs. There is no automatic retry or recovery approval here.
pub(crate) struct EmbeddedRuntime {
    component: String,
    bridge: Arc<AgentBridge>,
    native: NativeSession,
    platform: Mutex<Option<Box<dyn PlatformHost>>>,
    incoming: SyncSender<Work>,
    incoming_bytes: ByteBudget,
    view: Mutex<RuntimeView>,
    pending: Mutex<BTreeMap<String, CommandKind>>,
    seen: Mutex<BTreeSet<String>>,
    next: AtomicU64,
    revoked: Arc<AtomicBool>,
    foreground_reconnect: AtomicBool,
    platform_closed: AtomicBool,
    scan_queued: AtomicBool,
    waiting: Mutex<Option<WaitingSubmission>>,
    submission: Mutex<Option<SubmissionIntent>>,
    observed_conversation: Mutex<Option<u64>>,
    accepted_submission: Mutex<Option<AcceptedSubmission>>,
    approval_worker: Mutex<Option<std::thread::JoinHandle<()>>>,
}

impl EmbeddedRuntime {
    fn start_with(
        bridge: Arc<AgentBridge>,
        component: String,
        resources: Arc<RuntimeResources>,
        factory: impl FnOnce(
            Arc<RuntimeResources>,
            RuntimeCallbacks,
        ) -> Result<Box<dyn PlatformHost>, String>,
    ) -> Result<Arc<Self>, String> {
        Self::start_with_spawner(
            bridge,
            component,
            resources,
            factory,
            spawn_mailbox,
            LOAD_TIMEOUT,
        )
    }

    fn start_with_spawner(
        bridge: Arc<AgentBridge>,
        component: String,
        resources: Arc<RuntimeResources>,
        factory: impl FnOnce(
            Arc<RuntimeResources>,
            RuntimeCallbacks,
        ) -> Result<Box<dyn PlatformHost>, String>,
        spawn: impl FnOnce(MailboxJob) -> std::io::Result<()>,
        load_timeout: Duration,
    ) -> Result<Arc<Self>, String> {
        let (incoming, receiver) = mpsc::sync_channel(256);
        // First establish the cleanup worker. If thread creation fails, no
        // component has claimed the bridge and no platform/database exists;
        // the same recovery-only bridge can be retried without revocation.
        // A constructor error drops this sender and lets the worker exit.
        // The sole successful send occurs after platform creation/installation,
        // so mailbox dispatch and replies cannot race an absent platform handle.
        let (platform_ready, ready) = mpsc::channel::<std::sync::Weak<Self>>();
        spawn(Box::new(move || {
            let Ok(weak) = ready.recv() else {
                return;
            };
            let loading_deadline = Instant::now() + load_timeout;
            let mut awaiting_load = true;
            loop {
                // A send has its own deadline even after runtime.loaded. Read
                // the slot briefly; never retain an owner while blocking here.
                let waiting_deadline = weak
                    .upgrade()
                    .and_then(|runtime| runtime.waiting_deadline());
                let deadline = match (awaiting_load, waiting_deadline) {
                    (true, Some(waiting)) => Some(loading_deadline.min(waiting)),
                    (true, None) => Some(loading_deadline),
                    (false, waiting) => waiting,
                };
                let received = if let Some(deadline) = deadline {
                    receiver.recv_timeout(deadline.saturating_duration_since(Instant::now()))
                } else {
                    receiver
                        .recv()
                        .map_err(|_| mpsc::RecvTimeoutError::Disconnected)
                };
                let Some(runtime) = weak.upgrade() else {
                    break;
                };
                if runtime.platform_closed.load(Ordering::Acquire) {
                    // Revocation wakes the human waiter. Retain ownership until
                    // it has actually exited as well as the platform closing.
                    runtime.native.tool_approval.cancel();
                    let approval_result = runtime.join_approval_worker();
                    let shutdown_result = runtime.native.shutdown();
                    let result = approval_result.and(shutdown_result);
                    if result.is_err() {
                        log::error!("bk-cat-agent: state=failed");
                    }
                    log::info!("bk-cat-agent: state=closed");
                    if let Ok(mut view) = runtime.view.lock() {
                        finish_runtime_view(&mut view, result);
                    }
                    runtime.publish();
                    break;
                }
                if runtime.revoked.load(Ordering::Acquire) {
                    // Stop waiting for load, but keep the owner until the real
                    // platform destruction callback wakes this worker.
                    awaiting_load = false;
                    continue;
                }
                let work = match received {
                    Ok(work) => work,
                    Err(mpsc::RecvTimeoutError::Timeout) => {
                        if runtime
                            .waiting_deadline()
                            .is_some_and(|deadline| Instant::now() >= deadline)
                        {
                            runtime.fail_live_work(SEND_WAIT_TIMEOUT_MESSAGE);
                        } else if awaiting_load {
                            awaiting_load = false;
                            runtime.fail_live_work(LOAD_TIMEOUT_MESSAGE);
                        }
                        continue;
                    }
                    Err(mpsc::RecvTimeoutError::Disconnected) => break,
                };
                if awaiting_load && Instant::now() >= loading_deadline {
                    awaiting_load = false;
                    runtime.fail_live_work(LOAD_TIMEOUT_MESSAGE);
                    continue;
                }
                if runtime
                    .waiting_deadline()
                    .is_some_and(|deadline| Instant::now() >= deadline)
                {
                    runtime.fail_live_work(SEND_WAIT_TIMEOUT_MESSAGE);
                    continue;
                }
                match work {
                    Work::Frame { envelope, bytes } => {
                        runtime.handle(envelope);
                        drop(bytes);
                    }
                    Work::ApprovalFinished { id, result } => {
                        // Reap BEFORE publishing the result. A subsequent tool
                        // cannot race the previous thread's final instructions.
                        match runtime.join_approval_worker() {
                            Ok(()) => runtime.reply_native(&id, result),
                            Err(error) => runtime.fail_terminal(&error),
                        }
                    }
                    Work::Submit => runtime.prepare_submission(),
                    Work::Waiting => runtime.publish(),
                    Work::SavedScan => {
                        runtime.scan_queued.store(false, Ordering::Release);
                        match runtime.native.take_saved_notifications() {
                            Ok(notifications) => {
                                for mut notification in notifications {
                                    notification["event"] = json!("operation.saved");
                                    if let Err(error) = runtime.post(notification) {
                                        runtime.fail_live_work(&error);
                                        break;
                                    }
                                }
                            }
                            Err(error) => runtime.fail_live_work(&error),
                        }
                    }
                    Work::Closed => {}
                }
                if runtime.view().loaded {
                    awaiting_load = false;
                }
            }
        }))
        .map_err(|error| format!("could not start native mailbox: {error}"))?;
        let native = NativeSession::new(Arc::clone(&bridge), component.clone())?;
        let runtime = Arc::new(Self {
            component,
            bridge,
            native,
            platform: Mutex::new(None),
            incoming,
            incoming_bytes: ByteBudget::new(MAX_QUEUED_FRAME_BYTES),
            view: Mutex::new(RuntimeView {
                phase: "loading".into(),
                ..RuntimeView::default()
            }),
            pending: Mutex::new(BTreeMap::new()),
            seen: Mutex::new(BTreeSet::new()),
            next: AtomicU64::new(1),
            revoked: Arc::new(AtomicBool::new(false)),
            foreground_reconnect: AtomicBool::new(false),
            platform_closed: AtomicBool::new(false),
            scan_queued: AtomicBool::new(false),
            waiting: Mutex::new(None),
            submission: Mutex::new(None),
            observed_conversation: Mutex::new(None),
            accepted_submission: Mutex::new(None),
            approval_worker: Mutex::new(None),
        });
        let weak_message = Arc::downgrade(&runtime);
        let weak_stopping = Arc::downgrade(&runtime);
        let weak_closed = Arc::downgrade(&runtime);
        let callbacks = RuntimeCallbacks {
            message: Arc::new(move |raw| {
                if let Some(runtime) = weak_message.upgrade() {
                    runtime.receive(raw);
                }
            }),
            stopping: Arc::new(move |reason| {
                if let Some(runtime) = weak_stopping.upgrade() {
                    runtime.revoke(&reason);
                }
            }),
            closed: Arc::new(move |reason| {
                if let Some(runtime) = weak_closed.upgrade() {
                    runtime.revoke(&reason);
                    runtime.remember_terminal_failure(&reason);
                    runtime.platform_closed.store(true, Ordering::Release);
                    // A full queue already wakes the worker, which checks the
                    // close flag before consuming any more privileged work.
                    let _ = runtime.incoming.try_send(Work::Closed);
                }
            }),
        };
        match factory(resources, callbacks) {
            Ok(host) => {
                *runtime
                    .platform
                    .lock()
                    .map_err(|_| "runtime platform poisoned")? = Some(host)
            }
            Err(error) => {
                runtime.revoke(&error);
                runtime.platform_closed.store(true, Ordering::Release);
                let _ = runtime.incoming.try_send(Work::Closed);
            }
        }
        let _ = platform_ready.send(Arc::downgrade(&runtime));
        Ok(runtime)
    }

    pub(crate) fn component(&self) -> &str {
        &self.component
    }

    pub(crate) fn view(&self) -> RuntimeView {
        self.view
            .lock()
            .map(|view| view.clone())
            .unwrap_or_else(|_| RuntimeView {
                error: "agent.sessionUnavailable".into(),
                ..RuntimeView::default()
            })
    }

    /// Read a tiny readiness snapshot without cloning the persisted conversation.
    /// A busy worker must never stall the editor's rendering thread.
    pub(crate) fn try_ready(&self) -> Option<bool> {
        match self.view.try_lock() {
            Ok(view) => Some(view.phase == "ready" && !view.closed),
            Err(std::sync::TryLockError::WouldBlock) => None,
            Err(std::sync::TryLockError::Poisoned(_)) => Some(false),
        }
    }

    fn receive(&self, raw: String) {
        if self.revoked.load(Ordering::Acquire) {
            return;
        }
        let envelope = match authenticate(&raw, &self.component) {
            Ok(envelope) => envelope,
            Err(_) => {
                self.fail_live_work("runtime.protocolViolation");
                return;
            }
        };
        // Cancellation must not wait behind a synchronous edit/SQLite request.
        let method = envelope.pointer("/payload/method").and_then(Value::as_str);
        let protocol_cancel = method == Some("mcp.send")
            && envelope
                .pointer("/payload/message/jsonrpc")
                .and_then(Value::as_str)
                == Some("2.0")
            && envelope
                .pointer("/payload/message/method")
                .and_then(Value::as_str)
                == Some("notifications/cancelled");
        if matches!(method, Some("request.cancel" | "ownership.revoke")) || protocol_cancel {
            self.stop();
            return;
        }
        if method == Some("network.cancel") {
            let result = self.native.cancel_network_frame(&envelope["payload"]);
            let reply = match result {
                Ok(value) => json!({"id":envelope["id"],"result":value}),
                Err(message) => {
                    json!({"id":envelope["id"],"error":{"code":"refused","message":message}})
                }
            };
            if let Err(error) = self.post(reply) {
                self.fail_live_work(&error);
            }
            return;
        }
        let Some(bytes) = self.incoming_bytes.reserve(raw.len()) else {
            self.fail_live_work("runtime.queueFull");
            return;
        };
        if self
            .incoming
            .try_send(Work::Frame { envelope, bytes })
            .is_err()
        {
            self.fail_live_work("runtime.queueFull");
        }
    }

    fn handle(self: &Arc<Self>, envelope: Value) {
        self.handle_with(envelope, || {});
    }

    fn handle_with(self: &Arc<Self>, envelope: Value, before_command_result: impl FnOnce()) {
        if let Some(event) = envelope.get("event").and_then(Value::as_str) {
            match event {
                "runtime.loadFailed" => {
                    let message = envelope["code"]
                        .as_str()
                        .and_then(load_failure_message)
                        .unwrap_or("runtime.protocolViolation");
                    self.fail_live_work(message);
                    return;
                }
                "runtime.loaded" => {
                    let first = self.view.lock().is_ok_and(|mut view| {
                        if view.loaded {
                            return false;
                        }
                        view.loaded = true;
                        view.phase = "acquiring".into();
                        true
                    });
                    if !first {
                        self.fail_live_work("runtime.protocolViolation");
                        return;
                    }
                    let start = self.native.tasks.model_configuration().and_then(|configuration| {
                        if let Ok(mut view) = self.view.lock() { view.configuration = Some(configuration.clone()); }
                        self.command(json!({"method":"runtime.start","storageId":STORAGE_ID,"modelConfiguration":configuration}), CommandKind::Start)
                    });
                    if let Err(error) = start {
                        self.fail_live_work(&error);
                    }
                }
                "runtime.phase" => {
                    if let Some(phase) = envelope["phase"].as_str().filter(|phase| {
                        [
                            "new",
                            "acquiring",
                            "recovery",
                            "activating",
                            "ready",
                            "stopping",
                            "closed",
                        ]
                        .contains(phase)
                    }) && let Ok(mut view) = self.view.lock()
                    {
                        view.phase = phase.to_owned();
                    }
                }
                "runtime.failed" => {
                    // The bundled runtime reports this before revoking an
                    // activation that cannot finish. Otherwise its cleanup
                    // closes WebView2 before the original error reaches UI.
                    let stage = envelope["stage"].as_str();
                    let message = envelope["message"].as_str();
                    if !matches!(stage, Some("acquire" | "activate"))
                        || message.is_none_or(|message| {
                            message.is_empty()
                                || message.len() > 1024
                                || message.chars().any(char::is_control)
                        })
                    {
                        self.fail_live_work("runtime.protocolViolation");
                        return;
                    }
                    let stage = stage.expect("checked above");
                    let message = message.expect("checked above");
                    log::error!("bk-cat-agent: startup_failed stage={stage} reason={message}");
                    self.fail_live_work(&format!("runtime.startupFailed\n{message}"));
                    return;
                }
                "conversation.presentation" => {
                    if let Err(error) = self.accept_presentation(&envelope) {
                        self.fail_live_work(&error);
                        return;
                    }
                }
                "runtime.reviewed" => {
                    if !self.native.reviewed_current_project() {
                        self.fail_live_work("agent.errorRecoveryChanged");
                        return;
                    }
                    if let Ok(mut view) = self.view.lock() {
                        view.task_running = false;
                        view.waiting_for_ready = false;
                        view.task_title = "agent.recoveryReviewedNotice".into();
                    }
                }
                "runtime.resumed" => {
                    if let Err(error) = self.accept_recovered_submission(&envelope) {
                        self.fail_live_work(&error);
                        return;
                    }
                }
                "task.completed" => {
                    self.complete_submission(&envelope);
                    return;
                }
                "operation.failed" => {
                    self.fail_live_work(
                        envelope["message"]
                            .as_str()
                            .unwrap_or("runtime.saveNotificationUnconfirmed"),
                    );
                    return;
                }
                _ => {
                    self.fail_live_work("runtime.protocolViolation");
                    return;
                }
            }
            self.publish();
            if event == "runtime.phase" && envelope["phase"] == "recovery" {
                let view = self.view();
                let snapshot_returned = view.snapshot.as_ref().is_some_and(|snapshot| {
                    snapshot["snapshotId"]
                        .as_str()
                        .is_some_and(|id| !id.is_empty())
                });
                // Production startup evidence: the fixed local page has loaded,
                // its native snapshot round trip finished, and this generation
                // remains recovery-only. No token, credential or project path.
                if view.loaded
                    && !view.closed
                    && snapshot_returned
                    && !self.revoked.load(Ordering::Acquire)
                    && let Ok(owner) = self.bridge.status()
                    && owner.phase == concat_agent::Phase::RecoveryRequired
                {
                    log::info!(
                        "bk-cat-agent: state=recovery generation={}",
                        owner.generation
                    );
                }
            }
            if event == "runtime.phase" && envelope["phase"] == "closed" {
                self.stop();
            }
            return;
        }
        let Some(id) = envelope["id"]
            .as_str()
            .filter(|id| !id.is_empty() && id.len() <= 256)
        else {
            self.fail_live_work("runtime.protocolViolation");
            return;
        };
        if envelope.get("payload").is_some() {
            let fresh = self
                .seen
                .lock()
                .is_ok_and(|mut seen| seen.insert(id.to_owned()));
            if fresh
                && envelope.pointer("/payload/method").and_then(Value::as_str)
                    == Some("mcp.authorize")
            {
                self.start_approval_worker(envelope);
                return;
            }
            let result = if fresh {
                self.native.handle(envelope["payload"].clone())
            } else {
                Err("native request was replayed".into())
            };
            if envelope
                .pointer("/payload/method")
                .and_then(Value::as_str)
                .is_some_and(|method| method.starts_with("network."))
                && let Err(message) = &result
            {
                self.record_live_error(message);
            }
            self.reply_native(id, result);
            return;
        }
        let kind = self
            .pending
            .lock()
            .ok()
            .and_then(|mut pending| pending.remove(id));
        let Some(kind) = kind else {
            self.fail_live_work("runtime.protocolViolation");
            return;
        };
        before_command_result();
        if envelope.get("error").is_some() {
            let message = envelope
                .pointer("/error/message")
                .and_then(Value::as_str)
                .unwrap_or("agent.errorUnexpected");
            if matches!(kind, CommandKind::Submit) {
                self.fail_live_work("runtime.submissionUnconfirmed");
                return;
            }
            if matches!(kind, CommandKind::Start | CommandKind::Observe | CommandKind::AutoConfirm) {
                // Early startup and idle history reads have no later task
                // terminal callback to repair disabled input. Recovery
                // inspection/confirmation refusals remain retryable below.
                self.fail_live_work(message);
                return;
            }
            if let Ok(mut view) = self.view.lock()
                && !self.revoked.load(Ordering::Acquire)
            {
                view.error = message.to_owned();
            }
            self.publish();
            return;
        }
        let Some(result) = envelope.get("result") else {
            self.fail_live_work("runtime.protocolViolation");
            return;
        };
        if matches!(kind, CommandKind::Start | CommandKind::Inspect) {
            if self.revoked.load(Ordering::Acquire) { return; }
            if result.get("projectPath") == Some(&Value::Null) {
                self.missing_startup_project();
                return;
            }
            if !complete_recovery_snapshot(result) {
                self.fail_live_work("agent.errorRecoverySnapshotInvalid");
                return;
            }
            let recorded = self.view.lock().is_ok_and(|mut view| {
                if self.revoked.load(Ordering::Acquire) { return false; }
                view.snapshot = Some(result.clone());
                view.error.clear();
                true
            });
            if !recorded {
                if !self.revoked.load(Ordering::Acquire) {
                    self.fail_live_work("agent.sessionUnavailable");
                }
                return;
            }
            // Normal startup and an explicit recheck that proves all work
            // clean may bind the local conversation. Never invoke a model,
            // resume/discard a task or approve an edit from this path.
            if clean_startup_snapshot(result) {
                let id = result["snapshotId"].as_str().expect("validated snapshot id");
                match self.native.approve_clean_project(id) {
                    Ok(Some(approval)) => {
                        if let Err(error) = self.command(
                            json!({"method":"runtime.confirmRecovery","approval":approval}),
                            CommandKind::AutoConfirm,
                        ) {
                            self.fail_live_work(&error);
                            return;
                        }
                    }
                    // A claimed clean snapshot must actually be accepted by
                    // the native owner. Never leave an endless loading state
                    // or turn an automatic refusal into a user approval.
                    Ok(None) => {
                        self.fail_live_work("agent.errorRecoveryChanged");
                        return;
                    }
                    Err(error) => {
                        self.fail_live_work(&error);
                        return;
                    }
                }
            }
        }
        if matches!(kind, CommandKind::AutoConfirm)
            && (result["reviewed"] == true || result["resumed"] == true)
        {
            self.fail_live_work("agent.errorRecoveryScope");
            return;
        }
        if kind.is_confirmation()
            && let Ok(mut view) = self.view.lock()
            && !self.revoked.load(Ordering::Acquire)
        {
            view.error.clear();
        }
        if kind.is_confirmation() && result["reviewed"] == true {
            if !self.native.reviewed_current_project() {
                self.fail_live_work("agent.errorRecoveryChanged");
                return;
            }
            self.publish();
            return;
        }
        if kind.is_confirmation() && result["resumed"] == true {
            let valid = AcceptedSubmission::parse(result)
                .ok()
                .is_some_and(|receipt| {
                    self.native.tasks.recovered_task().is_some_and(|task| {
                        receipt.task == task.id
                            && receipt.conversation == task.conversation_id
                            && receipt.submission == task.submission_id
                            && !self.revoked.load(Ordering::Acquire)
                            && self.native.tasks.may_present(receipt.conversation, None)
                    })
                });
            if !valid {
                self.fail_live_work("agent.errorRecoveryChanged");
                return;
            }
            // The resumed original submission owns its observation and wait.
            // Observing the latest chat here would supersede that wait, and
            // could also select a different conversation from an edit/script.
            self.publish();
            return;
        }
        if kind.is_confirmation() {
            match self.native.tasks.latest() {
                Ok(Some(conversation)) => {
                    if let Ok(mut observed) = self.observed_conversation.lock() {
                        *observed = Some(conversation);
                    }
                    if let Err(error) = self.command(
                        json!({"method":"runtime.observe","conversationId":conversation}),
                        CommandKind::Observe,
                    ) {
                        self.fail_live_work(&error);
                        return;
                    }
                }
                Ok(None) => {}
                Err(error) => {
                    self.fail_live_work(&error);
                    return;
                }
            }
        }
        if matches!(kind, CommandKind::Submit)
            && let Err(error) = self.accept_submission(result)
        {
            self.fail_live_work(&error);
            return;
        }
        if matches!(kind, CommandKind::Observe)
            && let Err(error) = self.accept_presentation(result)
        {
            self.fail_live_work(&error);
            return;
        }
        self.publish();
    }

    fn start_approval_worker(self: &Arc<Self>, envelope: Value) {
        let id = envelope["id"]
            .as_str()
            .expect("validated request id")
            .to_owned();
        self.start_approval_operation(id, move |native| native.handle(envelope["payload"].clone()));
    }

    fn start_approval_operation(
        self: &Arc<Self>,
        id: String,
        operation: impl FnOnce(&NativeSession) -> Result<Value, String> + Send + 'static,
    ) {
        let started = (|| -> Result<(), String> {
            let mut worker = self
                .approval_worker
                .lock()
                .map_err(|_| "permission.stateUnavailable")?;
            if worker.is_some() {
                return Err("permission.alreadyPending".into());
            }
            // Native preflight may reject this attempt before authorize is
            // reached. Its result must not inherit a previous user refusal.
            self.native.tool_approval.begin_approval_attempt()?;
            let runtime = Arc::clone(self);
            let request_id = id.clone();
            *worker = Some(
                std::thread::Builder::new()
                    .name("bk-cat-tool-approval".into())
                    .spawn(move || {
                        let result = operation(&runtime.native);
                        runtime.dispatch_approval_result(
                            Work::ApprovalFinished {
                                id: request_id,
                                result,
                            },
                            |work| runtime.incoming.try_send(work),
                        );
                    })
                    .map_err(|error| format!("permission.stateUnavailable\n{error}"))?,
            );
            Ok(())
        })();
        if let Err(error) = started {
            self.reply_native(&id, Err(error));
        }
    }

    fn dispatch_approval_result(
        &self,
        work: Work,
        send: impl FnOnce(Work) -> Result<(), mpsc::TrySendError<Work>>,
    ) {
        if self.revoked.load(Ordering::Acquire) {
            return;
        }
        if send(work).is_err() {
            self.fail_live_work("runtime.approvalDeliveryFailed");
        }
    }

    fn join_approval_worker(&self) -> Result<(), String> {
        let worker = self
            .approval_worker
            .lock()
            .map_err(|_| "permission.stateUnavailable")?
            .take();
        if let Some(worker) = worker {
            worker.join().map_err(|_| "permission.stateUnavailable")?;
        }
        Ok(())
    }

    fn reply_native(&self, id: &str, result: Result<Value, String>) {
        self.reply_native_via(
            id,
            result,
            || self.bridge.status(),
            |reply| self.post(reply),
        );
    }

    fn reply_native_via(
        &self,
        id: &str,
        result: Result<Value, String>,
        status: impl FnOnce() -> Result<concat_agent::OwnerStatus, String>,
        post: impl FnOnce(Value) -> Result<(), String>,
    ) {
        if self.revoked.load(Ordering::Acquire) {
            return;
        }
        // A refused approval is a normal tool result. An uncertain native edit
        // still revokes the owner and enters the existing recovery protection.
        match status() {
            Ok(status)
                if matches!(
                    status.phase,
                    concat_agent::Phase::Draining | concat_agent::Phase::Released
                ) =>
            {
                self.fail_live_work("agent.connectAndReview");
                return;
            }
            Err(error) => {
                self.fail_live_work(&error);
                return;
            }
            _ => {}
        }
        let reply = match result {
            Ok(result) => json!({"id":id,"result":result}),
            Err(message) => json!({"id":id,"error":{"code":"refused","message":message}}),
        };
        if !self.revoked.load(Ordering::Acquire)
            && let Err(error) = post(reply)
        {
            self.fail_live_work(&error);
        }
    }

    fn post(&self, envelope: Value) -> Result<(), String> {
        let serialized =
            encode_frame(&self.component, envelope).map_err(|error| error.to_string())?;
        self.post_encoded(&serialized)
    }

    fn post_encoded(&self, serialized: &str) -> Result<(), String> {
        self.platform
            .lock()
            .map_err(|_| "runtime platform poisoned")?
            .as_ref()
            .ok_or("native platform is not ready")?
            .post_message(serialized)
    }

    fn waiting_deadline(&self) -> Option<Instant> {
        self.waiting
            .lock()
            .ok()
            .and_then(|waiting| waiting.as_ref().map(|waiting| waiting.deadline))
    }

    fn queue_waiting(
        &self,
        intent: SubmissionIntent,
        configuration: ConfigurationSnapshot,
    ) -> Result<(), String> {
        self.queue_waiting_with(intent, configuration, LOAD_TIMEOUT, || {
            self.incoming.try_send(Work::Waiting)
        })
    }

    fn queue_waiting_with(
        &self,
        intent: SubmissionIntent,
        configuration: ConfigurationSnapshot,
        timeout: Duration,
        send: impl FnOnce() -> Result<(), mpsc::TrySendError<Work>>,
    ) -> Result<(), String> {
        {
            // Match reject_submission's view-before-slot ordering. Waiting
            // never calls begin_task, installs a submission or grants a model.
            let mut view = self.view.lock().map_err(|_| "agent.sessionUnavailable")?;
            if self.revoked.load(Ordering::Acquire) || view.closed || !view.error.is_empty() {
                return Err("agent.closedDetail".into());
            }
            let mut waiting = self
                .waiting
                .lock()
                .map_err(|_| "agent.sessionUnavailable")?;
            if waiting.is_some() || view.waiting_for_ready {
                return Err("agent.alreadyWaiting".into());
            }
            if view.task_running
                || self
                    .submission
                    .lock()
                    .map_err(|_| "agent.sessionUnavailable")?
                    .is_some()
            {
                return Err("runtime.taskBusy".into());
            }
            if intent.mode == TaskMode::Script
                || !(view.may_wait_for_readiness()
                    || (view.phase == "ready"
                        && view.snapshot.as_ref().is_some_and(clean_startup_snapshot)))
            {
                return Err("agent.connectAndReview".into());
            }
            *waiting = Some(WaitingSubmission {
                intent,
                configuration,
                deadline: Instant::now() + timeout,
            });
            view.waiting_for_ready = true;
            view.task_title.clear();
        }
        // Wake the mailbox even if runtime.loaded already cancelled its load
        // deadline. Queue failure uses the same fail-closed cleanup as Submit.
        if send().is_err() {
            let error = "runtime.queueFull";
            self.fail_live_work(error);
            return Err(error.into());
        }
        self.publish();
        Ok(())
    }

    fn take_ready_waiting(&self) -> Result<Option<WaitingSubmission>, String> {
        let mut view = self.view.lock().map_err(|_| "agent.sessionUnavailable")?;
        let mut waiting = self
            .waiting
            .lock()
            .map_err(|_| "agent.sessionUnavailable")?;
        let Some(pending) = waiting.as_ref() else {
            return Ok(None);
        };
        if self.revoked.load(Ordering::Acquire) || view.closed {
            waiting.take();
            view.waiting_for_ready = false;
            return Ok(None);
        }
        if Instant::now() >= pending.deadline {
            return Err(SEND_WAIT_TIMEOUT_MESSAGE.into());
        }
        if !view.error.is_empty() {
            return Err(view.error.clone());
        }
        if view
            .snapshot
            .as_ref()
            .is_some_and(|snapshot| !clean_startup_snapshot(snapshot))
        {
            if view.phase == "ready" {
                return Err("runtime.protocolViolation".into());
            }
            // A legitimate recovery block is not consent to resume old work.
            // Leave its recovery controls intact and discard only this send.
            waiting.take();
            view.waiting_for_ready = false;
            view.task_title = "agent.sendNeedsRecovery".into();
            return Ok(None);
        }
        if view.phase != "ready" {
            return Ok(None);
        }
        let snapshot = view.snapshot.as_ref().ok_or("runtime.protocolViolation")?;
        let expected_session = pending.intent.project.session_id.to_string();
        let expected_revision = pending.intent.project.revision.to_string();
        if snapshot["projectPath"] != pending.intent.project.path
            || snapshot["projectSession"].as_str() != Some(expected_session.as_str())
            || snapshot["projectRevision"].as_str() != Some(expected_revision.as_str())
        {
            return Err("runtime.stateChanged".into());
        }
        // The UI thread rechecks current project/configuration after this
        // single take. No waiting/view lock crosses the normal submit chain.
        view.waiting_for_ready = false;
        Ok(waiting.take())
    }

    fn queue_submission(&self, intent: SubmissionIntent) -> Result<(), String> {
        self.queue_submission_with(intent, || self.incoming.try_send(Work::Submit))
    }

    fn queue_submission_with(
        &self,
        intent: SubmissionIntent,
        send: impl FnOnce() -> Result<(), mpsc::TrySendError<Work>>,
    ) -> Result<(), String> {
        let view = self.view();
        if self.revoked.load(Ordering::Acquire) || view.phase != "ready" || view.waiting_for_ready {
            return Err("agent.connectAndReview".into());
        }
        if let Some(generation) = &intent.generation {
            generation.bind_component_revocation(Arc::clone(&self.revoked))?;
        }
        let task_configuration = intent
            .model
            .as_ref()
            .map(|channel| serde_json::json!({"id": channel.id.as_str(), "model": channel.model}));
        let title = match intent.mode {
            TaskMode::Chat => "agent.runningChat",
            TaskMode::Script => "agent.runningWriting",
            TaskMode::Edit => "agent.runningEdit",
        };
        {
            let mut submission = self
                .submission
                .lock()
                .map_err(|_| "agent.sessionUnavailable")?;
            if submission.is_some() {
                return Err("runtime.taskBusy".into());
            }
            self.native.tool_approval.begin_task()?;
            *submission = Some(intent);
        }
        if let Ok(mut view) = self.view.lock() {
            if self.revoked.load(Ordering::Acquire) {
                return Err("agent.stopDetail".into());
            }
            view.task_running = true;
            if let Some(configuration) = task_configuration {
                view.configuration = Some(configuration);
            }
            view.task_title = title.into();
            view.error.clear();
        }
        if send().is_err() {
            self.submission
                .lock()
                .map_err(|_| "agent.sessionUnavailable")?
                .take();
            let error = "runtime.queueFull";
            self.fail_live_work(error);
            return Err(error.into());
        }
        self.publish();
        Ok(())
    }

    fn prepare_submission(&self) {
        let intent = self
            .submission
            .lock()
            .ok()
            .and_then(|intent| intent.clone());
        let Some(intent) = intent else {
            return;
        };
        let result = self
            .native
            .prepare_submission(&intent, |payload| self.encode_command(payload))
            .and_then(|command| {
                self.send_command(command, CommandKind::Submit)
                    .map_err(SubmissionError::Failed)
            });
        self.finish_submission_preparation(intent, result);
    }

    fn finish_submission_preparation(
        &self,
        intent: SubmissionIntent,
        result: Result<(), SubmissionError>,
    ) {
        match result {
            Ok(()) => {}
            Err(SubmissionError::RejectedInput(message)) => {
                if let Err(error) = self.reject_submission(&intent.id, message) {
                    self.fail_live_work(&error);
                }
            }
            Err(SubmissionError::Failed(error)) => {
                self.native.tasks.abandon();
                if let Ok(mut submission) = self.submission.lock() {
                    submission.take();
                }
                if let Some(generation) = intent.generation {
                    self.deliver_generation(generation, Err(error.clone()));
                }
                self.fail_live_work(&error);
            }
        }
    }

    fn reject_submission(&self, task: &str, message: &str) -> Result<(), String> {
        let rejected = {
            // Stop marks revoked before taking this view lock. Never restore a
            // phase or permission, and never clear a different task's state.
            let mut view = self.view.lock().map_err(|_| "agent.sessionUnavailable")?;
            if self.revoked.load(Ordering::Acquire) || view.closed {
                return Ok(());
            }
            if view.phase != "ready" || !view.error.is_empty() {
                return Err("runtime.stateChanged".into());
            }
            let mut submission = self
                .submission
                .lock()
                .map_err(|_| "agent.sessionUnavailable")?;
            if submission.as_ref().is_none_or(|intent| intent.id != task) {
                return Err("runtime.protocolViolation".into());
            }
            let rejected = submission.take().ok_or("runtime.protocolViolation")?;
            view.task_running = false;
            view.task_title = message.to_owned();
            rejected
        };
        // No accepted receipt was received, so the editor draft and reference
        // selection stay untouched. A script candidate likewise stays failed.
        if let Some(generation) = rejected.generation {
            self.deliver_generation(generation, Err(message.to_owned()));
        }
        self.publish();
        Ok(())
    }

    fn accept_submission(&self, result: &Value) -> Result<(), String> {
        let accepted = AcceptedSubmission::parse(result)?;
        let intent = self
            .submission
            .lock()
            .map_err(|_| "agent.sessionUnavailable")?
            .clone()
            .ok_or("runtime.protocolViolation")?;
        if result["taskId"] != intent.id
            || result["submissionId"]
                .as_u64()
                .is_none_or(|id| id > 9_007_199_254_740_991)
        {
            return Err("runtime.protocolViolation".into());
        }
        let conversation = result["conversationId"]
            .as_u64()
            .ok_or("runtime.protocolViolation")?;
        if !self.native.tasks.may_present(conversation, None) {
            return Err("runtime.protocolViolation".into());
        }
        *self
            .observed_conversation
            .lock()
            .map_err(|_| "agent.sessionUnavailable")? = Some(conversation);
        let mut receipt = self
            .accepted_submission
            .lock()
            .map_err(|_| "agent.sessionUnavailable")?;
        if self.revoked.load(Ordering::Acquire) {
            return Err("agent.stopDetail".into());
        }
        if receipt.is_some() {
            return Err("runtime.protocolViolation".into());
        }
        *receipt = Some(accepted);
        drop(receipt);
        self.accept_ui_submission(intent);
        Ok(())
    }

    fn accept_presentation(&self, value: &Value) -> Result<(), String> {
        let conversation = value["conversationId"]
            .as_u64()
            .ok_or("runtime.protocolViolation")?;
        let observed = *self
            .observed_conversation
            .lock()
            .map_err(|_| "agent.sessionUnavailable")?;
        // A detached observation can have one already queued frame. It is
        // ignored instead of replacing another project's/task's presentation.
        if !self.native.tasks.may_present(conversation, observed) {
            return Ok(());
        }
        let messages = value["messages"]
            .as_array()
            .ok_or("runtime.protocolViolation")?;
        if messages.len() > 100
            || messages.iter().any(|message| {
                !matches!(
                    message["role"].as_str(),
                    Some("user" | "assistant" | "tool" | "compaction")
                ) || message["text"]
                    .as_str()
                    .is_none_or(|text| text.len() > 128 * 1024)
            })
            || value["partialText"]
                .as_str()
                .is_none_or(|text| text.len() > 256 * 1024)
            || !value["busy"].is_boolean()
        {
            return Err("runtime.protocolViolation".into());
        }
        self.view
            .lock()
            .map_err(|_| "agent.sessionUnavailable")?
            .presentation = Some(value.clone());
        Ok(())
    }

    /// Only the native recovery protocol can produce the task behind this
    /// event. Event-supplied model, language, path or writing data is ignored.
    fn accept_recovered_submission(self: &Arc<Self>, event: &Value) -> Result<(), String> {
        let receipt = AcceptedSubmission::parse(event)?;
        let task = self
            .native
            .tasks
            .recovered_task()
            .ok_or("agent.errorRecoveryScope")?;
        if receipt.task != task.id
            || receipt.conversation != task.conversation_id
            || receipt.submission != task.submission_id
            || self.revoked.load(Ordering::Acquire)
            || !self.native.tasks.may_present(receipt.conversation, None)
            || self
                .native
                .current_project()?
                .as_ref()
                .is_none_or(|current| {
                    current.path != task.project.path
                        || current.project_id != task.project.project_id
                        || current.session_id != task.project.session_id
                        || (task.mode == TaskMode::Script
                            && current.revision != task.project.revision)
                })
        {
            return Err("agent.errorRecoveryChanged".into());
        }
        let generation = if task.mode == TaskMode::Script {
            Some(self.recover_writing_context(&task)?)
        } else {
            if task.generation_snapshot.is_some() {
                return Err("agent.errorRecoverySnapshotInvalid".into());
            }
            None
        };
        let intent = SubmissionIntent {
            languages: task.languages,
            model: Some(task.model.clone()),
            id: task.id,
            project: task.project,
            mode: task.mode,
            input: task.input,
            ui_draft: task.ui_draft,
            reference_keys: Vec::new(),
            selected: task.selected,
            generation: generation.clone(),
        };
        let result = (|| -> Result<(), String> {
            let mut view = self.view.lock().map_err(|_| "runtime.protocolViolation")?;
            let mut submission = self
                .submission
                .lock()
                .map_err(|_| "runtime.protocolViolation")?;
            let mut accepted = self
                .accepted_submission
                .lock()
                .map_err(|_| "runtime.protocolViolation")?;
            let mut observed = self
                .observed_conversation
                .lock()
                .map_err(|_| "runtime.protocolViolation")?;
            if self.revoked.load(Ordering::Acquire)
                || view.closed
                || view.phase != "ready"
                || !view.error.is_empty()
                || view.waiting_for_ready
                || submission.is_some()
                || accepted.is_some()
            {
                return Err("agent.errorRecoveryChanged".into());
            }
            *observed = Some(receipt.conversation);
            *accepted = Some(receipt);
            *submission = Some(intent);
            view.task_running = true;
            view.task_title = match task.mode {
                TaskMode::Chat => "agent.runningChat",
                TaskMode::Script => "agent.runningWriting",
                TaskMode::Edit => "agent.runningEdit",
            }
            .into();
            view.configuration =
                Some(json!({"id":task.model.id.as_str(), "model":task.model.model}));
            Ok(())
        })();
        if let Err(error) = &result
            && let Some(generation) = generation
        {
            self.deliver_generation(generation, Err(error.clone()));
        }
        result
    }

    fn complete_submission(&self, event: &Value) {
        let result = (|| -> Result<(bool, bool, Option<String>), String> {
            let completed = AcceptedSubmission::parse(event)?;
            if self
                .accepted_submission
                .lock()
                .map_err(|_| "agent.sessionUnavailable")?
                .as_ref()
                != Some(&completed)
            {
                return Err("runtime.protocolViolation".into());
            }
            let id = event["taskId"]
                .as_str()
                .ok_or("runtime.protocolViolation")?;
            let conversation = event["conversationId"]
                .as_u64()
                .ok_or("runtime.protocolViolation")?;
            let successful = match event["status"].as_str() {
                Some("done") => true,
                Some("unanswered") => false,
                _ => return Err("runtime.protocolViolation".into()),
            };
            let text = event["text"]
                .as_str()
                .filter(|text| text.len() <= 1024 * 1024)
                .ok_or("runtime.protocolViolation")?;
            let intent = self
                .submission
                .lock()
                .map_err(|_| "agent.sessionUnavailable")?
                .clone()
                .filter(|intent| intent.id == id)
                .ok_or("runtime.protocolViolation")?;
            let native_edit_verified = self.native.tasks.finish(id, conversation)?;
            let edit_without_changes =
                successful && intent.mode == TaskMode::Edit && !native_edit_verified;
            let native_refusal = self.native.tool_approval.last_refusal(conversation);
            self.accepted_submission
                .lock()
                .map_err(|_| "agent.sessionUnavailable")?
                .take();
            self.submission
                .lock()
                .map_err(|_| "agent.sessionUnavailable")?
                .take();
            if let Some(generation) = intent.generation {
                self.deliver_generation(
                    generation,
                    if successful {
                        Ok(text.to_owned())
                    } else {
                        Err("script.generationFailed".into())
                    },
                );
            }
            Ok((successful, edit_without_changes, native_refusal))
        })();
        match result {
            Ok((successful, edit_without_changes, native_refusal)) => {
                self.finish_task_presentation(successful, edit_without_changes, native_refusal);
            }
            Err(error) => self.fail_live_work(&error),
        }
    }

    fn finish_task_presentation(
        &self,
        successful: bool,
        edit_without_changes: bool,
        native_refusal: Option<String>,
    ) {
        self.finish_task_presentation_with(successful, edit_without_changes, native_refusal, || {});
    }

    fn finish_task_presentation_with(
        &self,
        successful: bool,
        edit_without_changes: bool,
        native_refusal: Option<String>,
        before_view: impl FnOnce(),
    ) {
        if self.revoked.load(Ordering::Acquire) {
            return;
        }
        before_view();
        let result = self
            .view
            .lock()
            .map_err(|_| "agent.sessionUnavailable".to_owned())
            .and_then(|mut view| {
                finish_task_view(&mut view, successful, edit_without_changes, native_refusal)
            });
        // A real failure must retire through the native lifecycle, not leave
        // a ready owner with input disabled and no reconnect/review route.
        // Classification does not write a new error: only a failure winning
        // the atomic race with explicit stop may publish that diagnosis.
        // Drop the view lock before failure revokes and publishes the runtime.
        match result {
            Ok(()) => self.publish(),
            Err(error) => self.fail_live_work(&error),
        }
    }

    fn command(&self, payload: Value, kind: CommandKind) -> Result<(), String> {
        let command = self
            .encode_command(payload)
            .map_err(|error| error.to_string())?;
        self.send_command(command, kind)
    }

    fn encode_command(&self, payload: Value) -> Result<EncodedCommand, SubmissionError> {
        if self.revoked.load(Ordering::Acquire) {
            return Err("agent.stopDetail".into());
        }
        let sequence = self
            .next
            .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1))
            .map_err(|_| "native command sequence exhausted")?;
        let id = format!("native:{sequence}");
        let serialized = encode_frame(&self.component, json!({"id":id,"payload":payload}))?;
        if serialized.len() > MAX_COMMAND_FRAME_BYTES {
            return Err(FrameEncodingError::TooLarge.into());
        }
        Ok(EncodedCommand { id, serialized })
    }

    fn send_command(&self, command: EncodedCommand, kind: CommandKind) -> Result<(), String> {
        if self.revoked.load(Ordering::Acquire) {
            return Err("agent.stopDetail".into());
        }
        let EncodedCommand { id, serialized } = command;
        {
            let mut pending = self
                .pending
                .lock()
                .map_err(|_| "runtime command registry poisoned")?;
            if pending.len() >= 32 {
                return Err("native command limit reached".into());
            }
            pending.insert(id.clone(), kind);
        }
        if let Err(error) = self.post_encoded(&serialized) {
            if let Ok(mut pending) = self.pending.lock() {
                pending.remove(&id);
            }
            return Err(error);
        }
        Ok(())
    }

    /// Triggered only by a real save completion, never by an idle timer.
    /// The brief native-view lock guarantees we do not silently lose a
    /// completion receipt if a worker is publishing at the same instant.
    pub(crate) fn poll_saved(&self) {
        if self.revoked.load(Ordering::Acquire) || self.view().phase != "ready" {
            return;
        }
        if self.scan_queued.swap(true, Ordering::AcqRel) {
            return;
        }
        if self.incoming.try_send(Work::SavedScan).is_err() {
            self.scan_queued.store(false, Ordering::Release);
        }
    }

    pub(crate) fn inspect(&self) -> Result<(), String> {
        if self.view().recovery_presentation() != "review" {
            return Err("agent.connectAndReview".into());
        }
        self.command(json!({"method":"runtime.inspect"}), CommandKind::Inspect)
    }

    pub(crate) fn confirm(&self) -> Result<(), String> {
        self.confirm_decision("continue")
    }

    pub(crate) fn confirm_current_review(&self) -> Result<(), String> {
        self.confirm_decision("review")
    }

    pub(crate) fn discard_interrupted(&self) -> Result<(), String> {
        self.confirm_decision("discard")
    }

    fn confirm_decision(&self, decision: &str) -> Result<(), String> {
        let view = self.view();
        if view.recovery_presentation() != "review" {
            return Err("agent.connectAndReview".into());
        }
        let snapshot = view.snapshot.ok_or("agent.reviewBeforeContinue")?;
        let id = snapshot["snapshotId"]
            .as_str()
            .ok_or("agent.errorRecoverySnapshotInvalid")?;
        let approval = self.native.approve_from_ui(id, decision)?;
        self.command(
            json!({"method":"runtime.confirmRecovery","approval":approval}),
            CommandKind::Confirm,
        )
    }

    fn revoke(&self, reason: &str) {
        // Publish retirement before revoking ownership or waking a human/model
        // waiter. Their late replies must observe stop before native drain.
        let first = !self.revoked.swap(true, Ordering::AcqRel);
        self.revoke_marked(reason, first);
    }

    fn revoke_marked(&self, reason: &str, first: bool) {
        // Native execution loses authority synchronously, before any page or
        // database cleanup. A late JavaScript callback cannot keep it alive.
        debug_assert!(self.revoked.load(Ordering::Acquire));
        if first {
            self.foreground_reconnect
                .store(platform_reason_is_background(reason), Ordering::Release);
        }
        self.bridge.stop();
        self.native.tool_approval.cancel();
        self.native.tasks.cancel();
        if let Ok(mut accepted) = self.accepted_submission.lock() {
            accepted.take();
        }
        log::info!("bk-cat-agent: state=stopping");
        if let Ok(mut view) = self.view.lock() {
            if !view.closed {
                view.phase = "stopping".into();
            }
            view.task_running = false;
            view.waiting_for_ready = false;
            // Teardown milestones are not failures, even if they are the first
            // callback or arrive after a completed close. A real failure may
            // replace an old placeholder but never the other way around.
            if !platform_reason_is_placeholder(reason)
                && (first || platform_reason_is_placeholder(&view.error))
            {
                view.error = reason.to_owned();
            }
        }
        if let Ok(mut waiting) = self.waiting.lock() {
            waiting.take();
        }
        if let Ok(mut submission) = self.submission.lock()
            && let Some(intent) = submission.take()
            && let Some(generation) = intent.generation
        {
            self.deliver_generation(generation, Err("script.stopped".into()));
        }
        self.publish();
    }

    fn remember_terminal_failure(&self, reason: &str) {
        if let Ok(mut view) = self.view.lock()
            && terminal_reason_replaces_placeholder(&view.error, reason)
        {
            log::error!("bk-cat-agent: platform_failed reason={reason}");
            view.error = format!("runtime.platformFailed\n{reason}");
        }
    }

    pub(crate) fn tool_permission_view(
        &self,
    ) -> Result<crate::agent::tool_approval::PermissionView, String> {
        self.native.tool_approval.view()
    }

    pub(crate) fn set_tool_mode_from_ui(&self, index: i32) -> Result<(), String> {
        if self.revoked.load(Ordering::Acquire) || self.view().phase != "ready" {
            return Err("agent.connectAndReview".into());
        }
        self.native.tool_approval.set_mode_from_ui(index)
    }

    pub(crate) fn decide_tool_from_ui(
        &self,
        request_id: &str,
        approve: bool,
    ) -> Result<(), String> {
        if self.revoked.load(Ordering::Acquire) || self.view().phase != "ready" {
            return Err("agent.notReady".into());
        }
        self.native
            .tool_approval
            .decide_from_ui(request_id, approve)
    }

    pub(crate) fn stop(&self) {
        self.revoke("");
        // An explicit stop/project change is never a foreground recovery.
        self.foreground_reconnect.store(false, Ordering::Release);
        self.close_platform();
    }

    fn close_platform(&self) {
        if let Ok(platform) = self.platform.lock()
            && let Some(platform) = platform.as_ref()
        {
            platform.close();
        }
    }

    fn fail_terminal(&self, message: &str) {
        // Joining a crashed approval worker is a real cleanup failure even
        // when the user stopped first. Platform/cleanup faults are never
        // filtered by the live-work cancellation race.
        log::error!("bk-cat-agent: state=failed");
        self.revoke(message);
        self.close_platform();
    }

    fn record_live_error(&self, message: &str) {
        self.record_live_error_with(message, || {});
    }

    fn record_live_error_with(&self, message: &str, before_view: impl FnOnce()) {
        before_view();
        if let Ok(mut view) = self.view.lock()
            && !self.revoked.load(Ordering::Acquire)
            && view.error.is_empty()
        {
            // Cancellation wakes blocked native reads with an error. A read
            // returning after native retirement is not a new runtime fault.
            // A live transport fault still reaches its original tool and is
            // retained for task completion; later errors cannot replace it.
            view.error = message.to_owned();
        }
    }

    fn fail_live_work(&self, message: &str) {
        // All failures from live frames, commands, deadlines and submissions
        // claim retirement atomically against explicit stop. A late callback
        // cannot relabel normal cancellation; a failure winning first keeps
        // its diagnosis. This is the single default work-failure entry point.
        // Platform destruction and native cleanup errors never use this gate.
        if self
            .revoked
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_ok()
        {
            log::error!("bk-cat-agent: state=failed");
            self.revoke_marked(message, true);
            self.close_platform();
        }
    }
}

fn platform_reason_is_placeholder(reason: &str) -> bool {
    matches!(
        reason,
        "" | "lifecycle.windowsStopping" | "lifecycle.windowsClosed"
    ) || platform_reason_is_background(reason)
}

fn platform_reason_is_background(reason: &str) -> bool {
    matches!(
        reason,
        "lifecycle.activityPaused" | "lifecycle.activityStopped" | "lifecycle.activitySaved"
    )
}

fn terminal_reason_replaces_placeholder(current: &str, reason: &str) -> bool {
    platform_reason_is_placeholder(current) && !platform_reason_is_placeholder(reason)
}

fn finish_runtime_view(view: &mut RuntimeView, result: Result<(), String>) {
    // Only the actual platform-destruction path calls this, after joining the
    // approval worker and attempting native resource/ownership cleanup.
    view.closed = true;
    view.phase = "closed".into();
    match result {
        Err(error) => view.error = error,
        Ok(()) if platform_reason_is_placeholder(&view.error) => view.error.clear(),
        Ok(()) => {}
    }
}

impl Drop for EmbeddedRuntime {
    fn drop(&mut self) {
        self.bridge.stop();
        self.native.tool_approval.cancel();
        self.native.tasks.cancel();
        if let Ok(platform) = self.platform.lock()
            && let Some(platform) = platform.as_ref()
        {
            platform.close();
        }
    }
}

fn authenticate(raw: &str, component: &str) -> Result<Value, String> {
    if raw.len() > MAX_FRAME_BYTES {
        return Err("frame too large".into());
    }
    let value: Value = serde_json::from_str(raw).map_err(|_| "invalid frame JSON")?;
    if !value.is_object() || value["component"] != component || value["channel"] != CHANNEL {
        return Err("frame does not belong to this native component".into());
    }
    let has_payload = value.get("payload").is_some();
    let has_event = value.get("event").is_some();
    let has_result = value.get("result").is_some();
    let has_error = value.get("error").is_some();
    if [has_payload, has_event, has_result, has_error]
        .into_iter()
        .filter(|v| *v)
        .count()
        != 1
    {
        return Err("ambiguous native frame".into());
    }
    if has_payload && !value["payload"].is_object() {
        return Err("payload must be an object".into());
    }
    Ok(value)
}

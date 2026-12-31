// SPDX-License-Identifier: AGPL-3.0-or-later
//! Android's native assistant controller. UI intents are typed and bound to
//! the actual editor. No second engine, model-facing command bus or timer.
use crate::{
    ApiEvents, EditorApi, MobileError,
    agent::{
        AgentBridge,
        tasks::{RecoveredTask, SubmissionIntent, TaskLanguages, TaskMode},
    },
    embedded::{EmbeddedRuntime, RuntimeUi},
};
use concat_agent::{
    configuration::{ChannelId, ConfigurationStore, ModelChannel},
    editor_link::CurrentProject,
    runtime_resources::random_capability,
    script_workspace::{NativeScriptWorkspace, WritingRequest, WritingView},
    tool_approval::PermissionUi,
};
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, HashSet},
    path::Path,
    sync::{
        Arc, Mutex, MutexGuard, OnceLock, Weak,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
};

// Model configuration mutations and verification requests must not race the
// session that captured a connection. Reads remain available. Keep the actual
// runtime alive until its original native owner proves full release.
enum Admission {
    Idle,
    Settings,
    Connecting,
    Live(Arc<EmbeddedRuntime>),
}
static ADMISSION: Mutex<Admission> = Mutex::new(Admission::Idle);

fn reclaim(gate: &mut Admission) {
    if matches!(gate, Admission::Live(runtime) if runtime.retired()) {
        *gate = Admission::Idle;
    }
}
pub(crate) struct SettingsLease;
impl Drop for SettingsLease {
    fn drop(&mut self) {
        if let Ok(mut gate) = ADMISSION.lock() {
            if matches!(*gate, Admission::Settings) {
                *gate = Admission::Idle;
            }
        }
    }
}
pub(crate) fn reserve_model_settings() -> Result<SettingsLease, MobileError> {
    let mut gate = ADMISSION
        .try_lock()
        .map_err(|_| error("modelSettings.busy"))?;
    reclaim(&mut gate);
    if !matches!(*gate, Admission::Idle) {
        return Err(error("agent.stopSession"));
    }
    *gate = Admission::Settings;
    Ok(SettingsLease)
}
struct ConnectionLease(bool);
impl ConnectionLease {
    fn acquire() -> Result<Self, String> {
        let mut gate = ADMISSION
            .try_lock()
            .map_err(|_| "agent.sessionUnavailable")?;
        reclaim(&mut gate);
        if !matches!(*gate, Admission::Idle) {
            return Err("agent.stopDetail".into());
        }
        *gate = Admission::Connecting;
        Ok(Self(true))
    }
    fn attach(&mut self, runtime: Arc<EmbeddedRuntime>) -> Result<(), String> {
        let mut gate = ADMISSION.lock().map_err(|_| "agent.sessionUnavailable")?;
        if !matches!(*gate, Admission::Connecting) {
            return Err("runtime.stateChanged".into());
        }
        *gate = Admission::Live(runtime);
        self.0 = false;
        Ok(())
    }
}
impl Drop for ConnectionLease {
    fn drop(&mut self) {
        if self.0 {
            if let Ok(mut gate) = ADMISSION.lock() {
                if matches!(*gate, Admission::Connecting) {
                    *gate = Admission::Idle;
                }
            }
        }
    }
}

fn error(reason: impl Into<String>) -> MobileError {
    MobileError::Failed {
        reason: reason.into(),
    }
}
fn encode(v: Value) -> Result<String, MobileError> {
    serde_json::to_string(&v).map_err(|_| error("runtime.protocolViolation"))
}
fn same_session(a: &CurrentProject, b: &CurrentProject) -> bool {
    a.project_id == b.project_id && a.path == b.path && a.session_id == b.session_id
}
fn signal(events: &dyn ApiEvents) {
    events.event(r#"{"event":"assistant.changed"}"#.into());
}

#[derive(Default)]
struct WritingStatus {
    pending: AtomicBool,
    revision: AtomicU64,
    result: Mutex<Option<String>>,
}
struct PhoneUi {
    editor: Arc<EditorApi>,
    project: CurrentProject,
    workspace: Arc<NativeScriptWorkspace>,
    words: BTreeMap<String, String>,
    events: Arc<dyn ApiEvents>,
    accepted: Mutex<Option<String>>,
    writing: Arc<WritingStatus>,
    editor_change: AtomicU64,
}
impl PermissionUi for PhoneUi {
    fn text(&self, key: &str) -> String {
        self.words.get(key).cloned().unwrap_or_else(|| key.into())
    }
    // This callback may run under an original native gate. It only signals
    // the UI; the callback implementation must never query native state.
    fn changed(&self) {
        signal(self.events.as_ref());
    }
}
impl RuntimeUi for PhoneUi {
    fn accepted(&self, intent: SubmissionIntent) {
        if let Ok(mut id) = self.accepted.lock() {
            *id = Some(intent.id);
        }
        self.changed();
    }
    fn editor_changed(&self) {
        self.editor_change.fetch_add(1, Ordering::AcqRel);
        self.changed();
    }
    fn recover_writing(
        &self,
        task: &RecoveredTask,
        revoked: Arc<AtomicBool>,
    ) -> Result<WritingRequest, String> {
        let current = self.editor.capture_agent_project(&self.project.path)?;
        if current != task.project || revoked.load(Ordering::Acquire) {
            return Err("agent.errorRecoveryChanged".into());
        }
        let request = self.workspace.recover_generation(
            &current,
            &task.id,
            task.generation_snapshot
                .as_ref()
                .ok_or("agent.errorRecoverySnapshotMissing")?,
        )?;
        if let Err(e) = request.bind_component_revocation(Arc::clone(&revoked)) {
            self.workspace.cancel_generation();
            return Err(e);
        }
        if revoked.load(Ordering::Acquire) {
            self.workspace.cancel_generation();
            return Err("script.lateStopped".into());
        }
        self.changed();
        Ok(request)
    }
    fn complete_writing(&self, request: WritingRequest, result: Result<String, String>) {
        // Do not reenter the editor, native task or storage gate from a
        // runtime callback. The independent candidate transaction owns
        // no timeline authority and does not overwrite the manuscript.
        if self.writing.pending.swap(true, Ordering::AcqRel) {
            self.workspace.cancel_generation();
            return;
        }
        let editor = Arc::clone(&self.editor);
        let path = self.project.path.clone();
        let workspace = Arc::clone(&self.workspace);
        let status = Arc::clone(&self.writing);
        let events = Arc::clone(&self.events);
        let started = std::thread::Builder::new()
            .name("bkcut-writing-result".into())
            .spawn(move || {
                let completed = editor
                    .capture_agent_project(&path)
                    .and_then(|current| workspace.complete(&current, &request, result))
                    .map(|_| ());
                if completed.is_err() {
                    workspace.cancel_generation();
                }
                if let Ok(mut result) = status.result.lock() {
                    *result = completed.err();
                }
                status.revision.fetch_add(1, Ordering::AcqRel);
                status.pending.store(false, Ordering::Release);
                signal(events.as_ref());
            });
        if started.is_err() {
            self.workspace.cancel_generation();
            if let Ok(mut result) = self.writing.result.lock() {
                *result = Some("script.errorConnection".into());
            }
            self.writing.revision.fetch_add(1, Ordering::AcqRel);
            self.writing.pending.store(false, Ordering::Release);
            self.changed();
        }
    }
}

struct Bound {
    project: CurrentProject,
    language: String,
    workspace: Arc<NativeScriptWorkspace>,
    ui: Arc<PhoneUi>,
    runtime: Arc<EmbeddedRuntime>,
}

/// The native app owns a single controller for the same EditorApi instance.
/// Every operation is called on a worker; ordinary editing has no polling.
#[derive(uniffi::Object)]
pub struct MobileAssistant {
    editor: Arc<EditorApi>,
    events: Arc<dyn ApiEvents>,
    operation: Mutex<()>,
    binding: Mutex<Option<Arc<Bound>>>,
    stop_epoch: AtomicU64,
}
impl MobileAssistant {
    fn enter(&self) -> Result<MutexGuard<'_, ()>, MobileError> {
        self.operation
            .try_lock()
            .map_err(|_| error("runtime.taskBusy"))
    }
    fn bound(&self) -> Result<Arc<Bound>, MobileError> {
        self.binding
            .lock()
            .map_err(|_| error("agent.sessionUnavailable"))?
            .clone()
            .ok_or_else(|| error("agent.openProject"))
    }
    fn current(&self, binding: &Bound) -> Result<CurrentProject, MobileError> {
        let current = self
            .editor
            .capture_agent_project(&binding.project.path)
            .map_err(error)?;
        if !same_session(&current, &binding.project) {
            return Err(error("runtime.stateChanged"));
        }
        Ok(current)
    }
    fn idle(&self, binding: &Bound) -> Result<(), MobileError> {
        if binding.runtime.view().task_running || binding.ui.writing.pending.load(Ordering::Acquire)
        {
            return Err(error("runtime.taskBusy"));
        }
        Ok(())
    }
    fn store(&self) -> Result<ConfigurationStore, MobileError> {
        Ok(ConfigurationStore::new(
            self.editor
                .agent_dirs()
                .map_err(error)?
                .config
                .join("bk-cat")
                .join("model-settings"),
        ))
    }
    fn channel(&self, id: String, version: u64) -> Result<ModelChannel, MobileError> {
        let store = self.store()?;
        let snapshot = store.load().map_err(|e| error(e.code()))?;
        if version != snapshot.version() {
            return Err(error("modelSettings.staleConfiguration"));
        }
        let id = ChannelId::parse(&id).map_err(|e| error(e.code()))?;
        let channel = snapshot
            .channel(&id)
            .filter(|c| !c.model.is_empty())
            .cloned()
            .ok_or_else(|| error("agent.errorModelRequired"))?;
        store
            .assert_connection_current(&channel)
            .map_err(|e| error(e.code()))?;
        Ok(channel)
    }
    fn draft_value(view: WritingView) -> Value {
        json!({"text":view.text,"dirty":view.dirty,"saved":view.saved.is_some(),
            "latestVersion":view.saved.as_ref().map(|s|s.latest.version.to_string()),
            "selectedVersion":view.saved.as_ref().and_then(|s|s.selected.as_ref()).map(|s|s.version.to_string())})
    }
    fn script_action(
        &self,
        write: bool,
        action: impl FnOnce(&NativeScriptWorkspace, &CurrentProject) -> Result<WritingView, String>,
    ) -> Result<String, MobileError> {
        let _operation = self.enter()?;
        let binding = self.bound()?;
        let current = self.current(&binding)?;
        if write {
            self.idle(&binding)?;
        }
        encode(Self::draft_value(
            action(&binding.workspace, &current).map_err(error)?,
        ))
    }
    fn submit_native(
        &self,
        binding: &Bound,
        input: String,
        mode: TaskMode,
        rewrite: bool,
        channel: ModelChannel,
        refs: Vec<String>,
    ) -> Result<String, MobileError> {
        self.idle(binding)?;
        if binding.runtime.try_ready() != Some(true) {
            return Err(error("agent.connectAndReview"));
        }
        if input.trim().is_empty() || input.len() > 256 * 1024 {
            return Err(error("agent.enterRequest"));
        }
        let project = self.current(binding)?;
        concat_host::projects::drafts::retain_external_work(Path::new(&project.path))
            .map_err(error)?;
        let selected = if mode == TaskMode::Edit {
            binding.workspace.try_selection().map_err(error)?
        } else {
            None
        };
        let references = if mode == TaskMode::Script {
            if !refs.is_empty() {
                return Err(error("runtime.invalidRequest"));
            }
            String::new()
        } else {
            self.editor
                .agent_references(&project, &refs)
                .map_err(error)?
        };
        let generation = if mode == TaskMode::Script {
            Some(
                binding
                    .workspace
                    .begin_generation(&project, &input, rewrite)
                    .map_err(error)?,
            )
        } else {
            None
        };
        let id = match &generation {
            Some(g) => g.request_id().to_owned(),
            None => random_capability().map_err(error)?,
        };
        let prompt = match &generation {
            Some(g) => g.prompt().to_owned(),
            None => format!("{input}{references}"),
        };
        let intent = SubmissionIntent {
            languages: TaskLanguages::capture_for(binding.language.clone(), None),
            model: Some(channel),
            id: id.clone(),
            project,
            mode,
            input: prompt,
            ui_draft: input,
            reference_keys: refs,
            selected,
            generation: generation.clone(),
        };
        if let Err(e) = binding.runtime.submit_from_mobile_ui(intent) {
            if generation.is_some() {
                binding.workspace.cancel_generation();
            }
            return Err(error(e));
        }
        Ok(id)
    }
}

#[uniffi::export]
impl MobileAssistant {
    /// Create the controller once for the application's real editor. No
    /// resources, model call or project session are opened by construction.
    #[uniffi::constructor]
    pub fn new(editor: Arc<EditorApi>, events: Box<dyn ApiEvents>) -> Arc<Self> {
        Arc::new(Self {
            editor,
            events: Arc::from(events),
            operation: Mutex::new(()),
            binding: Mutex::new(None),
            stop_epoch: AtomicU64::new(0),
        })
    }
    /// Connect automatically when the user opens the assistant. The locale
    /// is taken from the native app's reviewed local catalogue.
    pub fn connect(
        &self,
        path: String,
        language: String,
        locale_json: String,
        locked_tracks: Vec<String>,
    ) -> Result<(), MobileError> {
        let _operation = self.enter()?;
        let epoch = self.stop_epoch.load(Ordering::Acquire);
        if locale_json.len() > 2 * 1024 * 1024 {
            return Err(error("runtime.invalidRequest"));
        }
        let words: BTreeMap<String, String> =
            serde_json::from_str(&locale_json).map_err(|_| error("runtime.invalidRequest"))?;
        let selected = self.editor.capture_agent_project(&path).map_err(error)?;
        let old = self
            .binding
            .lock()
            .map_err(|_| error("agent.sessionUnavailable"))?
            .clone();
        if let Some(old) = &old {
            if !old.runtime.retired() {
                if same_session(&selected, &old.project)
                    && !old.runtime.view().closed
                    && old.runtime.view().phase != "stopping"
                {
                    return Ok(());
                }
                return Err(error("agent.stopDetail"));
            }
            if old.ui.writing.pending.load(Ordering::Acquire) {
                return Err(error("script.waitOperation"));
            }
            if !same_session(&selected, &old.project)
                && old.workspace.view(&old.project).map_err(error)?.dirty
            {
                return Err(error("script.unsavedClose"));
            }
        }
        let mut lease = ConnectionLease::acquire().map_err(error)?;
        let dirs = self.editor.agent_dirs().map_err(error)?;
        let workspace = match old.as_ref().filter(|b| same_session(&selected, &b.project)) {
            Some(b) => Arc::clone(&b.workspace),
            None => Arc::new(
                NativeScriptWorkspace::open(
                    &dirs.data.join("bk-cat").join("script-workspaces"),
                    selected.clone(),
                )
                .map_err(error)?,
            ),
        };
        let ui = Arc::new(PhoneUi {
            editor: Arc::clone(&self.editor),
            project: selected.clone(),
            workspace: Arc::clone(&workspace),
            words,
            events: Arc::clone(&self.events),
            accepted: Mutex::new(None),
            writing: Arc::new(WritingStatus::default()),
            editor_change: AtomicU64::new(0),
        });
        // The final guard runs inside the real editor and owner mutex. No
        // project recapture, disk access, UI lock or owner re-entry here.
        let runtime_slot = Arc::new(OnceLock::<Weak<EmbeddedRuntime>>::new());
        let weak_slot = Arc::clone(&runtime_slot);
        let writing = Arc::clone(&workspace);
        let guard = Arc::new(move |current: &CurrentProject| {
            let runtime = weak_slot
                .get()
                .and_then(Weak::upgrade)
                .ok_or("permission.taskScope")?;
            let selected = writing.try_selection()?;
            runtime.validate_mobile_edit(current, selected.as_ref())
        });
        let bridge = Arc::new(
            AgentBridge::acquire_for_editor(
                &self.editor,
                &selected,
                locked_tracks.into_iter().collect::<HashSet<_>>(),
                ui.clone(),
                guard,
            )
            .map_err(error)?,
        );
        if self.stop_epoch.load(Ordering::Acquire) != epoch {
            bridge.stop();
            return Err(error("agent.stopDetail"));
        }
        let runtime = EmbeddedRuntime::start(&dirs, bridge).map_err(error)?;
        runtime_slot
            .set(Arc::downgrade(&runtime))
            .map_err(|_| error("runtime.stateChanged"))?;
        if let Err(e) = lease.attach(Arc::clone(&runtime)) {
            runtime.stop();
            return Err(error(e));
        }
        let binding = Arc::new(Bound {
            project: selected.clone(),
            language,
            workspace,
            ui: ui.clone(),
            runtime: runtime.clone(),
        });
        *self
            .binding
            .lock()
            .map_err(|_| error("agent.sessionUnavailable"))? = Some(binding);
        if let Err(e) = self.editor.observe_agent_runtime(&runtime, &selected) {
            runtime.stop();
            return Err(error(e));
        }
        if self.stop_epoch.load(Ordering::Acquire) != epoch {
            runtime.stop();
            return Err(error("agent.stopDetail"));
        }
        ui.changed();
        Ok(())
    }
    /// Read current native facts on a UI event or explicit action; no polling.
    pub fn snapshot(&self) -> Result<String, MobileError> {
        let binding = match self
            .binding
            .lock()
            .map_err(|_| error("agent.sessionUnavailable"))?
            .clone()
        {
            Some(b) => b,
            None => {
                return encode(
                    json!({"phase":"disconnected","recoveryPresentation":"none","taskRunning":false,"closed":true}),
                );
            }
        };
        let view = binding.runtime.view();
        let permission = binding.runtime.tool_permission_view().map_err(error)?;
        let accepted = binding
            .ui
            .accepted
            .lock()
            .map_err(|_| error("agent.sessionUnavailable"))?
            .clone();
        let writing_error = binding
            .ui
            .writing
            .result
            .lock()
            .map_err(|_| error("script.errorConnection"))?
            .clone();
        // Only native-approved presentation and recovery facts are shown.
        // Provider credentials and network permits never enter this projection.
        let snapshot=view.snapshot.as_ref().map(|s|json!({
            "snapshotId":s["snapshotId"],"hasInterruptedWork":s["hasInterruptedWork"],"hasUnfinishedPi":s["hasUnfinishedPi"],
            "canReviewCurrentProject":s["canReviewCurrentProject"],"canContinueInterrupted":s["canContinueInterrupted"],
            "canDiscardInterrupted":s["canDiscardInterrupted"],"blockedReason":s["blockedReason"],
            "operationFacts":s["operationFacts"],"projectRevision":s["projectRevision"],"projectPath":s["projectPath"],
            "resumeTask":s["resumeTask"].as_object().map(|task|json!({"taskId":task.get("taskId"),"mode":task.get("mode"),"conversationId":task.get("conversationId"),"submissionId":task.get("submissionId"),"model":task.get("modelConfiguration").and_then(|v| v.get("model")),"connection":task.get("modelConfiguration").and_then(|v| v.get("id"))})),
        }));
        let released = binding.runtime.retired();
        if released {
            if let Ok(mut gate) = ADMISSION.try_lock() {
                reclaim(&mut gate);
            }
        }
        encode(
            json!({"phase":view.phase,"recoveryPresentation":view.recovery_presentation(),"loaded":view.loaded,"closed":view.closed,"released":released,
            "path":binding.project.path,"sessionId":binding.project.session_id.to_string(),
            "error":view.error,"taskRunning":view.task_running,"taskTitle":view.task_title,
            "presentation":view.presentation,"configuration":view.configuration.as_ref().map(|c|json!({"id":c["id"],"model":c["model"]})),
            "acceptedId":accepted,"permission":{"mode":permission.mode,"pendingId":permission.pending_id,
                "summary":permission.pending_summary,"clipIds":permission.pending_clip_ids},"recovery":snapshot,
            "writingPending":binding.ui.writing.pending.load(Ordering::Acquire),"writingError":writing_error,
            "writingRevision":binding.ui.writing.revision.load(Ordering::Acquire).to_string(),
            "editorChange":binding.ui.editor_change.load(Ordering::Acquire).to_string()}),
        )
    }
    /// Actual saved model options, independent of the global default setting.
    pub fn models(&self) -> Result<String, MobileError> {
        let s = self.store()?.load().map_err(|e| error(e.code()))?;
        let channels: Vec<_> = s
            .channels()
            .iter()
            .filter(|c| !c.model.is_empty())
            .map(|c| json!({"id":c.id.as_str(),"label":c.label,"model":c.model}))
            .collect();
        encode(
            json!({"version":s.version().to_string(),"default":s.active().map(|c|c.id.as_str()),"channels":channels}),
        )
    }
    /// Explicit user send, after the displayed connection has been confirmed.
    pub fn send(
        &self,
        input: String,
        edit: bool,
        connection: String,
        version: u64,
        references: Vec<String>,
    ) -> Result<String, MobileError> {
        let _operation = self.enter()?;
        let binding = self.bound()?;
        let model = self.channel(connection, version)?;
        self.submit_native(
            &binding,
            input,
            if edit { TaskMode::Edit } else { TaskMode::Chat },
            false,
            model,
            references,
        )
    }
    /// Approve or reject the exact native-issued pending edit, never text.
    pub fn decide_tool(&self, id: String, approve: bool) -> Result<(), MobileError> {
        let binding = self.bound()?;
        binding
            .runtime
            .decide_tool_from_ui(&id, approve)
            .map_err(error)
    }
    /// Change the native approval mode after the UI's explicit warning.
    pub fn set_tool_mode(&self, mode: i32) -> Result<(), MobileError> {
        let _operation = self.enter()?;
        let binding = self.bound()?;
        self.idle(&binding)?;
        binding.runtime.set_tool_mode_from_ui(mode).map_err(error)
    }
    /// Review only the exact displayed recovery snapshot. No automatic retry.
    pub fn confirm_recovery(&self, id: String, decision: String) -> Result<(), MobileError> {
        let _operation = self.enter()?;
        let binding = self.bound()?;
        self.current(&binding)?;
        binding
            .runtime
            .confirm_mobile_recovery(&id, &decision)
            .map_err(error)
    }
    /// Refresh native recovery evidence on an explicit user action.
    pub fn inspect_recovery(&self) -> Result<(), MobileError> {
        self.bound()?.runtime.inspect().map_err(error)
    }
    /// Stop before closing or leaving the assistant. Never waits for disk IO.
    pub fn stop(&self) {
        self.stop_epoch.fetch_add(1, Ordering::AcqRel);
        if let Ok(slot) = self.binding.lock() {
            if let Some(binding) = slot.as_ref() {
                binding.workspace.cancel_generation();
                binding.runtime.stop();
            }
        }
        signal(self.events.as_ref());
    }
    /// Current manuscript, independent of the conversation.
    pub fn manuscript(&self) -> Result<String, MobileError> {
        let b = self.bound()?;
        let p = self.current(&b)?;
        encode(Self::draft_value(b.workspace.view(&p).map_err(error)?))
    }
    /// Native user typing is retained in the existing draft, not a model tool.
    pub fn edit_manuscript(&self, text: String) -> Result<String, MobileError> {
        self.script_action(false, |w, p| w.edit(p, text))
    }
    /// Explicit durable manuscript save. Does not auto-select a version.
    pub fn save_manuscript(&self) -> Result<String, MobileError> {
        self.script_action(true, |w, p| {
            concat_host::projects::drafts::retain_external_work(Path::new(&p.path))?;
            w.save(p)
        })
    }
    /// Explicit saved version selection.
    pub fn select_version(&self, version: u64) -> Result<String, MobileError> {
        self.script_action(true, |w, p| w.select(p, version))
    }
    /// Explicit candidate adoption; does not overwrite a stale manuscript.
    pub fn accept_candidate(&self, id: String) -> Result<String, MobileError> {
        self.script_action(true, |w, p| w.accept_candidate(p, &id))
    }
    /// Explicit reload with discard acknowledgement.
    pub fn reload_manuscript(&self, discard: bool) -> Result<String, MobileError> {
        self.script_action(true, |w, p| w.reload(p, discard))
    }
    /// List persisted versions and candidates without transferring their full
    /// contents until the user selects an entry for inspection.
    pub fn history(&self) -> Result<String, MobileError> {
        let b = self.bound()?;
        let p = self.current(&b)?;
        let versions = b
            .workspace
            .versions(&p)
            .map_err(error)?
            .into_iter()
            .map(
                |v| json!({"version":v.version.to_string(),"characters":v.content.chars().count()}),
            )
            .collect::<Vec<_>>();
        let candidates=b.workspace.candidates(&p).map_err(error)?.into_iter().map(|v|json!({"id":v.candidate_id,"characters":v.content.chars().count(),"sourceVersion":v.ticket.revision.to_string()})).collect::<Vec<_>>();
        encode(json!({"versions":versions,"candidates":candidates}))
    }
    /// Inspect an existing saved version.
    pub fn version_text(&self, version: u64) -> Result<String, MobileError> {
        let b = self.bound()?;
        let p = self.current(&b)?;
        b.workspace
            .versions(&p)
            .map_err(error)?
            .into_iter()
            .find(|v| v.version == version)
            .map(|v| v.content)
            .ok_or_else(|| error("script.versionMissing"))
    }
    /// Inspect an existing generated candidate.
    pub fn candidate_text(&self, id: String) -> Result<String, MobileError> {
        let b = self.bound()?;
        let p = self.current(&b)?;
        b.workspace
            .candidates(&p)
            .map_err(error)?
            .into_iter()
            .find(|v| v.candidate_id == id)
            .map(|v| v.content)
            .ok_or_else(|| error("script.errorCandidate"))
    }
    /// Explicit writing generation, using the original native ticket.
    pub fn generate(
        &self,
        instruction: String,
        rewrite: bool,
        connection: String,
        version: u64,
    ) -> Result<String, MobileError> {
        let _operation = self.enter()?;
        let binding = self.bound()?;
        let model = self.channel(connection, version)?;
        self.submit_native(
            &binding,
            instruction,
            TaskMode::Script,
            rewrite,
            model,
            Vec::new(),
        )
    }
}

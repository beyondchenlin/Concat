// SPDX-License-Identifier: AGPL-3.0-or-later
//! Native writing workspace for the phone's actual editor session.
//! The existing ScriptStore is the sole persistence and version authority.

use crate::{
    editor_link::CurrentProject,
    runtime_resources::random_capability,
    script_locations::with_project_location,
    scripts::{
        GenerationTicket, ScriptCandidate, ScriptDraft, ScriptSnapshot, ScriptStore, ScriptVersion,
        VersionBinding,
    },
};
use serde_json::{Value, json};
use std::{
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicBool, Ordering},
    },
};

/// Immutable capture of an actual saved manuscript and editor generation.
#[derive(Clone)]
pub struct WritingRequest {
    id: String,
    project: CurrentProject,
    ticket: GenerationTicket,
    prompt: String,
    active: Arc<AtomicBool>,
    completing: Arc<AtomicBool>,
    revoked: Arc<OnceLock<Arc<AtomicBool>>>,
}

impl WritingRequest {
    /// Native-issued identity of this writing request.
    pub fn request_id(&self) -> &str {
        &self.id
    }
    /// Persistent project identity.
    pub fn project_id(&self) -> &str {
        &self.project.project_id
    }
    /// Native open-session identity.
    pub fn session_id(&self) -> u64 {
        self.project.session_id
    }
    /// Actual editor revision at capture.
    pub fn project_revision(&self) -> u64 {
        self.project.revision
    }
    /// Exact saved-source and local edit epoch.
    pub fn ticket(&self) -> &GenerationTicket {
        &self.ticket
    }
    /// Original prompt derived from the manuscript.
    pub fn prompt(&self) -> &str {
        &self.prompt
    }
    /// Bind exactly one native runtime component before task admission.
    pub fn bind_component_revocation(&self, revoked: Arc<AtomicBool>) -> Result<(), String> {
        self.revoked
            .set(revoked)
            .map_err(|_| "script.componentBound".into())
    }
    /// Cancel before any late result may be admitted for persistence.
    pub fn cancel(&self) {
        self.active.store(false, Ordering::Release);
    }
    /// Both this request and its bound runtime must still be active.
    pub fn is_active(&self) -> bool {
        self.active.load(Ordering::Acquire)
            && self
                .revoked
                .get()
                .is_some_and(|flag| !flag.load(Ordering::Acquire))
    }
    /// Original immutable recovery envelope; never model-supplied authority.
    pub fn recovery_snapshot(&self) -> Value {
        json!({"schema":1,"requestId":self.id,"prompt":self.prompt,"ticket":{
            "projectId":self.ticket.project_id,"documentId":self.ticket.document_id,
            "revision":self.ticket.revision,"editRevision":self.ticket.edit_revision,
            "sha256":self.ticket.sha256,
        }})
    }
}

#[derive(Clone, Debug)]
/// Native document projection, without model authorization.
pub struct WritingView {
    /// Current in-memory manuscript.
    pub text: String,
    /// Committed snapshot, absent for an unsaved initial draft.
    pub saved: Option<ScriptSnapshot>,
    /// Current manuscript has unsaved edits.
    pub dirty: bool,
}
struct DraftState {
    initial: String,
    draft: Option<ScriptDraft>,
}

/// One actual native project/session. The caller captures CurrentProject
/// from the editor; it must freeze selection while an edit task is active.
pub struct NativeScriptWorkspace {
    project: CurrentProject,
    root: PathBuf,
    state: Mutex<DraftState>,
    generation: Mutex<Option<WritingRequest>>,
}
fn storage_error(error: crate::scripts::ScriptError) -> String {
    error.to_string()
}

impl NativeScriptWorkspace {
    /// Explicitly open the writing workspace. No implicit version/selection.
    pub fn open(root: &Path, project: CurrentProject) -> Result<Self, String> {
        if concat_host::project_identity::read_persisted(Path::new(&project.path))?.as_deref()
            != Some(project.project_id.as_str())
        {
            return Err("agent.reopenIdentity".into());
        }
        std::fs::create_dir_all(root).map_err(|_| "script.errorConnection")?;
        let workspace = Self {
            project,
            root: root.to_owned(),
            state: Mutex::new(DraftState {
                initial: String::new(),
                draft: None,
            }),
            generation: Mutex::new(None),
        };
        let saved = workspace.with_store(|store| {
            store
                .load(&workspace.project.project_id)
                .map_err(storage_error)
        })?;
        workspace
            .state
            .lock()
            .map_err(|_| "script.errorConnection")?
            .draft = saved.map(ScriptDraft::from_snapshot);
        Ok(workspace)
    }
    fn check(&self, current: &CurrentProject) -> Result<(), String> {
        if self.project.project_id != current.project_id
            || self.project.path != current.path
            || self.project.session_id != current.session_id
        {
            return Err("script.projectChanged".into());
        }
        Ok(())
    }
    fn with_store<T>(
        &self,
        action: impl FnOnce(&ScriptStore) -> Result<T, String>,
    ) -> Result<T, String> {
        with_project_location(
            &self.root,
            &self.project.project_id,
            Path::new(&self.project.path),
            concat_host::project_identity::read_persisted,
            || {
                let store = ScriptStore::open(&self.root).map_err(storage_error)?;
                action(&store)
            },
        )
    }
    fn projection(state: &DraftState) -> WritingView {
        match &state.draft {
            Some(draft) => WritingView {
                text: draft.text().to_owned(),
                saved: Some(draft.snapshot().clone()),
                dirty: draft.is_dirty(),
            },
            None => WritingView {
                text: state.initial.clone(),
                saved: None,
                dirty: !state.initial.is_empty(),
            },
        }
    }
    /// Read actual manuscript state; never initializes saved text.
    pub fn view(&self, current: &CurrentProject) -> Result<WritingView, String> {
        self.check(current)?;
        let state = self.state.lock().map_err(|_| "script.errorConnection")?;
        Ok(Self::projection(&state))
    }
    /// Explicit native user typing.
    pub fn edit(&self, current: &CurrentProject, text: String) -> Result<WritingView, String> {
        self.check(current)?;
        // Same bound as the existing ScriptStore content validator.
        if text.len() > 16 * 1024 * 1024 {
            return Err("script.errorVersion".into());
        }
        let mut state = self.state.lock().map_err(|_| "script.errorConnection")?;
        if let Some(draft) = state.draft.as_mut() {
            draft.set_text(text).map_err(storage_error)?;
        } else {
            state.initial = text;
        }
        Ok(Self::projection(&state))
    }
    /// Explicit save, preserving the draft on every failure.
    pub fn save(&self, current: &CurrentProject) -> Result<WritingView, String> {
        self.check(current)?;
        let mut state = self.state.lock().map_err(|_| "script.errorConnection")?;
        if let Some(draft) = state.draft.as_mut() {
            self.with_store(|s| s.save(draft).map_err(storage_error))?;
        } else {
            let saved = self.with_store(|s| {
                s.create(&self.project.project_id, &state.initial)
                    .map_err(storage_error)
            })?;
            state.draft = Some(ScriptDraft::from_snapshot(saved));
            state.initial.clear();
        }
        Ok(Self::projection(&state))
    }
    /// Choose an immutable saved version; unsaved text is not discarded.
    pub fn select(&self, current: &CurrentProject, version: u64) -> Result<WritingView, String> {
        self.check(current)?;
        let mut state = self.state.lock().map_err(|_| "script.errorConnection")?;
        let draft = state.draft.as_mut().ok_or("script.saveFirst")?;
        if draft.is_dirty() {
            return Err("script.saveBeforeSelect".into());
        }
        let selected =
            self.with_store(|s| s.select(draft.snapshot(), version).map_err(storage_error))?;
        draft.update_selection(selected).map_err(storage_error)?;
        Ok(Self::projection(&state))
    }
    /// Read settled selection without blocking the actual editor's final gate.
    pub fn try_selection(&self) -> Result<Option<VersionBinding>, String> {
        let state = self.state.try_lock().map_err(|_| "script.waitOperation")?;
        Ok(state
            .draft
            .as_ref()
            .and_then(|draft| draft.snapshot().selected.clone()))
    }
    /// Read and verify immutable saved versions.
    pub fn versions(&self, current: &CurrentProject) -> Result<Vec<ScriptVersion>, String> {
        self.check(current)?;
        let state = self.state.lock().map_err(|_| "script.errorConnection")?;
        if state.draft.is_none() {
            return Ok(Vec::new());
        }
        self.with_store(|s| s.versions(&self.project.project_id).map_err(storage_error))
    }
    /// Read independently persisted candidates.
    pub fn candidates(&self, current: &CurrentProject) -> Result<Vec<ScriptCandidate>, String> {
        self.check(current)?;
        let state = self.state.lock().map_err(|_| "script.errorConnection")?;
        if state.draft.is_none() {
            return Ok(Vec::new());
        }
        self.with_store(|s| {
            s.candidates(&self.project.project_id)
                .map_err(storage_error)
        })
    }
    /// Explicit adoption uses the original store's exact stale-candidate check.
    pub fn accept_candidate(
        &self,
        current: &CurrentProject,
        id: &str,
    ) -> Result<WritingView, String> {
        self.check(current)?;
        let mut state = self.state.lock().map_err(|_| "script.errorConnection")?;
        let draft = state.draft.as_mut().ok_or("script.saveFirst")?;
        self.with_store(|s| s.apply_candidate(draft, id).map_err(storage_error))?;
        Ok(Self::projection(&state))
    }
    /// Reload only with explicit discard approval when text is unsaved.
    pub fn reload(
        &self,
        current: &CurrentProject,
        discard_unsaved: bool,
    ) -> Result<WritingView, String> {
        self.check(current)?;
        let mut state = self.state.lock().map_err(|_| "script.errorConnection")?;
        if self
            .generation
            .lock()
            .map_err(|_| "script.errorConnection")?
            .is_some()
        {
            return Err("script.stopBeforeReload".into());
        }
        if Self::projection(&state).dirty && !discard_unsaved {
            return Err("script.saveOrDiscard".into());
        }
        let saved = self.with_store(|s| s.load(&self.project.project_id).map_err(storage_error))?;
        // Preserve the local edit epoch when reloading the same committed
        // document. Discarding unsaved text must not resurrect an old
        // generation ticket just because the manuscript text matches again.
        let old = state.draft.as_ref();
        let next = match saved {
            Some(saved) if old.is_some_and(|d| d.snapshot() == &saved) => {
                let old = old.expect("checked");
                if old.is_dirty() {
                    let epoch = old
                        .generation_ticket()
                        .edit_revision
                        .checked_add(1)
                        .ok_or("script.errorVersion")?;
                    Some(
                        ScriptDraft::from_editor(
                            saved.clone(),
                            saved.latest.content.clone(),
                            epoch,
                        )
                        .map_err(storage_error)?,
                    )
                } else {
                    Some(old.clone())
                }
            }
            Some(saved) => Some(ScriptDraft::from_snapshot(saved)),
            None => None,
        };
        state.draft = next;
        state.initial.clear();
        Ok(Self::projection(&state))
    }
    fn install_request(
        &self,
        project: CurrentProject,
        id: String,
        ticket: GenerationTicket,
        prompt: String,
    ) -> Result<WritingRequest, String> {
        let mut slot = self
            .generation
            .lock()
            .map_err(|_| "script.errorConnection")?;
        if slot.is_some() {
            return Err("script.waitOperation".into());
        }
        let request = WritingRequest {
            id,
            project,
            ticket,
            prompt,
            active: Arc::new(AtomicBool::new(true)),
            completing: Arc::new(AtomicBool::new(false)),
            revoked: Arc::new(OnceLock::new()),
        };
        *slot = Some(request.clone());
        Ok(request)
    }
    /// Capture generation, not a model call. Initial draft must be saved first.
    pub fn begin_generation(
        &self,
        current: &CurrentProject,
        instruction: &str,
        rewrite: bool,
    ) -> Result<WritingRequest, String> {
        self.check(current)?;
        let instruction = instruction.trim();
        if instruction.is_empty() || instruction.len() > 8192 {
            return Err("script.requireInstruction".into());
        }
        let state = self.state.lock().map_err(|_| "script.errorConnection")?;
        let draft = state.draft.as_ref().ok_or("script.saveFirst")?;
        if rewrite && draft.text().trim().is_empty() {
            return Err("script.requireText".into());
        }
        let action = if rewrite {
            "改写下方文案"
        } else {
            "根据要求生成一份文案"
        };
        let prompt = format!(
            "{action}。只返回文案正文，保留段落，不修改任何工程、轨道或素材。\n\n用户要求：\n{instruction}\n\n当前文案：\n{}",
            draft.text()
        );
        self.install_request(
            current.clone(),
            random_capability()?,
            draft.generation_ticket(),
            prompt,
        )
    }
    /// Stop immediately; does not wait for an admitted candidate transaction.
    pub fn cancel_generation(&self) {
        if let Ok(mut slot) = self.generation.lock() {
            if let Some(request) = slot.take() {
                request.cancel();
            }
        }
    }
    /// Restore only the exact native-reviewed interrupted writing ticket.
    pub fn recover_generation(
        &self,
        current: &CurrentProject,
        task_id: &str,
        saved: &Value,
    ) -> Result<WritingRequest, String> {
        self.check(current)?;
        let invalid = || "script.recoveryInvalid".to_owned();
        if saved["schema"] != 1 || saved.as_object().is_none_or(|v| v.len() != 4) {
            return Err(invalid());
        }
        let string = |value: &Value| {
            value
                .as_str()
                .filter(|s| !s.is_empty() && s.len() <= 4096)
                .map(str::to_owned)
                .ok_or_else(invalid)
        };
        let id = string(&saved["requestId"])?;
        if id != task_id || id.len() > 256 || id.chars().any(char::is_control) {
            return Err(invalid());
        }
        let prompt = saved["prompt"]
            .as_str()
            .filter(|s| !s.is_empty() && s.len() <= 32 * 1024 * 1024)
            .ok_or_else(invalid)?
            .to_owned();
        let raw = &saved["ticket"];
        if raw.as_object().is_none_or(|v| v.len() != 5) {
            return Err(invalid());
        }
        let ticket = GenerationTicket {
            project_id: string(&raw["projectId"])?,
            document_id: string(&raw["documentId"])?,
            revision: raw["revision"].as_u64().ok_or_else(invalid)?,
            edit_revision: raw["editRevision"].as_u64().ok_or_else(invalid)?,
            sha256: string(&raw["sha256"])?,
        };
        if ticket.project_id != current.project_id
            || ticket.revision == 0
            || ticket.sha256.len() != 64
            || !ticket
                .sha256
                .bytes()
                .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
        {
            return Err(invalid());
        }
        let state = self.state.lock().map_err(|_| "script.errorConnection")?;
        let draft = state.draft.as_ref().ok_or_else(invalid)?;
        if draft.snapshot().document_id != ticket.document_id
            || ticket.revision > draft.snapshot().revision
        {
            return Err(invalid());
        }
        self.install_request(current.clone(), id, ticket, prompt)
    }
    /// Persist a genuine terminal result as an independent candidate. Duplicate,
    /// stopped or foreign results cannot enter the store or replace the draft.
    pub fn complete(
        &self,
        current: &CurrentProject,
        request: &WritingRequest,
        result: Result<String, String>,
    ) -> Result<ScriptCandidate, String> {
        let _state = self.state.lock().map_err(|_| "script.errorConnection")?;
        {
            let mut slot = self
                .generation
                .lock()
                .map_err(|_| "script.errorConnection")?;
            if !slot
                .as_ref()
                .is_some_and(|r| Arc::ptr_eq(&r.active, &request.active) && r.id == request.id)
            {
                return Err("script.lateStopped".into());
            }
            if !request.is_active() {
                request.cancel();
                slot.take();
                return Err("script.lateStopped".into());
            }
            if request.completing.swap(true, Ordering::AcqRel) {
                return Err("script.lateStopped".into());
            }
        }
        let outcome: Result<ScriptCandidate, String> = (|| {
            self.check(current)?;
            if current != &request.project {
                return Err("script.projectChanged".into());
            }
            let content = result?;
            if content.trim().is_empty() {
                return Err("script.emptyResult".into());
            }
            if !request.is_active() {
                return Err("script.lateStopped".into());
            }
            self.with_store(|s| {
                if !request.is_active() {
                    return Err("script.lateStopped".into());
                }
                s.record_candidate(&request.ticket, &content)
                    .map_err(storage_error)
            })
        })();
        request.cancel();
        if let Ok(mut slot) = self.generation.lock() {
            if slot
                .as_ref()
                .is_some_and(|r| Arc::ptr_eq(&r.active, &request.active))
            {
                slot.take();
            }
        }
        outcome
    }
}

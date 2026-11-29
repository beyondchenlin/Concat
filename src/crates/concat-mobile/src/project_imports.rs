// SPDX-License-Identifier: AGPL-3.0-or-later
//! Product-owned legacy import jobs. Neither this owner nor its roots are
//! reachable through concat_api::Request or an embedded model's dispatcher.

use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, TryLockError};

use concat_api::Api;
use concat_host::project_import as core;
use serde::{Deserialize, Serialize};

const JOURNAL: &str = "job.json";
const INPUT: &str = "input";
const MAX_JOURNAL_BYTES: u64 = 64 * 1024 * 1024;
type Result<T> = std::result::Result<T, MobileImportError>;
type ReadLocations = dyn Fn(&Path) -> std::result::Result<Vec<PathBuf>, String> + Send + Sync;
type RandomIdentity = fn() -> std::result::Result<String, String>;

#[derive(Clone, Debug, uniffi::Record)]
pub struct MobileImportJob {
    pub job_id: String,
    pub staging_path: String,
    pub phase: String,
}
#[derive(Clone, Debug, uniffi::Record)]
pub struct MobileImportReference {
    pub reference: String,
    pub kind: String,
    pub source_path: String,
}
#[derive(Clone, Debug, uniffi::Record)]
pub struct MobileImportInspection {
    pub manifest_name: String,
    pub source_sha256: String,
    pub name: String,
    pub persistent_project_id: Option<String>,
    pub references: Vec<MobileImportReference>,
}
#[derive(Clone, Debug, uniffi::Record)]
pub struct MobileImportBinding {
    pub reference: String,
    pub staged_path: String,
    pub bytes: u64,
    pub sha256: String,
}
#[derive(Clone, Debug, uniffi::Record)]
pub struct MobileImportRequest {
    pub source_sha256: String,
    pub bindings: Vec<MobileImportBinding>,
}
#[derive(Clone, Debug, uniffi::Record)]
pub struct MobileImportOutcome {
    pub disposition: String,
    pub path: String,
    pub fingerprint: String,
    pub name: String,
    pub persistent_project_id: String,
}
#[derive(Clone, Debug, uniffi::Record)]
pub struct MobileImportRecovery {
    pub job: MobileImportJob,
    pub outcome: Option<MobileImportOutcome>,
    pub can_publish: bool,
}
#[derive(Clone, Debug, uniffi::Record)]
pub struct MobileImportCancellation {
    pub job_id: String,
    pub state: String,
    pub outcome: Option<MobileImportOutcome>,
}

/// Only stable categories cross the native boundary, never raw I/O/provider
/// text, source contents, a private ownership token, or credential material.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum MobileImportError {
    #[error("{code}")]
    Failed {
        code: String,
        reference: Option<String>,
        published_path: Option<String>,
        details: Option<String>,
    },
}
impl MobileImportError {
    fn new(code: &str) -> Self {
        Self::Failed {
            code: code.into(),
            reference: None,
            published_path: None,
            details: None,
        }
    }
    fn at(code: &str, outcome: &core::ImportOutcome, category: &str) -> Self {
        Self::Failed {
            code: code.into(),
            reference: None,
            published_path: Some(outcome.path.clone()),
            details: Some(category.into()),
        }
    }
}
impl From<core::ImportError> for MobileImportError {
    fn from(value: core::ImportError) -> Self {
        Self::Failed {
            code: enum_text(value.code),
            reference: value.reference,
            published_path: value.published_path,
            details: value.details,
        }
    }
}
fn enum_text(value: impl Serialize) -> String {
    serde_json::to_value(value)
        .ok()
        .and_then(|value| value.as_str().map(str::to_owned))
        .unwrap_or_else(|| "unavailable".into())
}
impl From<MobileImportRequest> for core::ImportRequest {
    fn from(value: MobileImportRequest) -> Self {
        Self {
            source_sha256: value.source_sha256,
            bindings: value
                .bindings
                .into_iter()
                .map(|binding| core::AssetBinding {
                    reference: binding.reference,
                    staged_path: binding.staged_path,
                    bytes: binding.bytes,
                    sha256: binding.sha256,
                })
                .collect(),
        }
    }
}
impl From<core::ImportOutcome> for MobileImportOutcome {
    fn from(value: core::ImportOutcome) -> Self {
        Self {
            disposition: enum_text(value.disposition),
            path: value.path,
            fingerprint: value.fingerprint,
            name: value.name,
            persistent_project_id: value.persistent_project_id,
        }
    }
}
impl From<core::Inspection> for MobileImportInspection {
    fn from(value: core::Inspection) -> Self {
        Self {
            manifest_name: value.manifest_name,
            source_sha256: value.source_sha256,
            name: value.name,
            persistent_project_id: value.persistent_project_id,
            references: value
                .references
                .into_iter()
                .map(|reference| MobileImportReference {
                    reference: reference.reference,
                    kind: enum_text(reference.kind),
                    source_path: reference.source_path,
                })
                .collect(),
        }
    }
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
enum Phase {
    Staging,
    Prepared,
    RecoveryRequired,
    Registered,
    CleanupPending,
}
#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
enum Cleanup {
    Cancelled,
    Registered,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Journal {
    schema: u32,
    job_id: String,
    owner_token: String,
    projects_root: PathBuf,
    config_root: PathBuf,
    phase: Phase,
    request: Option<core::ImportRequest>,
    outcome: Option<core::ImportOutcome>,
    cleanup: Option<Cleanup>,
}
#[derive(Default)]
struct Control {
    busy: AtomicBool,
    cancel: AtomicBool,
}
struct Running<'a> {
    _sequence: MutexGuard<'a, ()>,
    control: Arc<Control>,
}
impl Drop for Running<'_> {
    fn drop(&mut self) {
        self.control.busy.store(false, Ordering::Release);
    }
}

/// The native bridge constructs exactly one owner from its application context.
/// A kernel lock prevents a second owner/process from sharing these journals.
#[derive(uniffi::Object)]
pub struct MobileProjectImports {
    api: Arc<Mutex<Api>>,
    staging: PathBuf,
    projects: PathBuf,
    config: PathBuf,
    locations: Arc<ReadLocations>,
    random: RandomIdentity,
    sequence: Mutex<()>,
    controls: Mutex<HashMap<String, Arc<Control>>>,
    _owner_lock: concat_host::lock::ProjectLock,
}

impl MobileProjectImports {
    #[cfg(target_os = "android")]
    pub(crate) fn for_host(
        api: Arc<Mutex<Api>>,
        staging: PathBuf,
        projects: PathBuf,
    ) -> Result<Self> {
        Self::with_services(
            api,
            staging,
            projects,
            Arc::new(|root| {
                concat_agent::script_locations::registered_project_locations(
                    root,
                    concat_host::project_identity::read_persisted,
                )
            }),
            concat_agent::runtime_resources::random_capability,
        )
    }

    fn with_services(
        api: Arc<Mutex<Api>>,
        staging: PathBuf,
        projects: PathBuf,
        locations: Arc<ReadLocations>,
        random: RandomIdentity,
    ) -> Result<Self> {
        let staging = create_owned_root(&staging)?;
        let projects = create_owned_root(&projects)?;
        if staging.starts_with(&projects) || projects.starts_with(&staging) {
            return Err(MobileImportError::new("invalidContext"));
        }
        let config = {
            let api = api
                .lock()
                .map_err(|_| MobileImportError::new("unavailable"))?;
            checked_directory(&api.dirs().config)?
        };
        for name in ["concat.json", "wolfcut.json"] {
            match fs::symlink_metadata(projects.join(name)) {
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
                _ => return Err(MobileImportError::new("invalidContext")),
            }
        }
        regular_or_absent(&staging.join(concat_host::lock::FILE))?;
        let owner_lock = concat_host::lock::ProjectLock::acquire(&staging, "legacy-import-jobs")
            .map_err(|error| match error {
                concat_host::lock::LockError::Held(_) => MobileImportError::new("busy"),
                concat_host::lock::LockError::Io(_) => MobileImportError::new("jobStorageFailed"),
            })?;
        Ok(Self {
            api,
            staging,
            projects,
            config,
            locations,
            random,
            sequence: Mutex::new(()),
            controls: Mutex::new(HashMap::new()),
            _owner_lock: owner_lock,
        })
    }

    pub(crate) fn matches_roots(&self, staging: &Path, projects: &Path) -> bool {
        fs::canonicalize(staging).is_ok_and(|path| path == self.staging)
            && fs::canonicalize(projects).is_ok_and(|path| path == self.projects)
    }

    fn serial(&self) -> Result<MutexGuard<'_, ()>> {
        self.sequence.try_lock().map_err(|error| match error {
            TryLockError::WouldBlock => MobileImportError::new("busy"),
            TryLockError::Poisoned(_) => MobileImportError::new("unavailable"),
        })
    }
    fn control(&self, job_id: &str) -> Result<Arc<Control>> {
        require_id(job_id)?;
        let mut controls = self
            .controls
            .lock()
            .map_err(|_| MobileImportError::new("unavailable"))?;
        Ok(controls.entry(job_id.into()).or_default().clone())
    }
    fn running(&self, job_id: &str) -> Result<(Running<'_>, Journal)> {
        let sequence = self.serial()?;
        let control = self.control(job_id)?;
        control.busy.store(true, Ordering::Release);
        let running = Running {
            _sequence: sequence,
            control,
        };
        let journal = self.load(job_id)?;
        Ok((running, journal))
    }
    fn root(&self, job_id: &str) -> Result<PathBuf> {
        require_id(job_id)?;
        if checked_directory(&self.staging)? != self.staging {
            return Err(MobileImportError::new("invalidContext"));
        }
        Ok(self.staging.join(job_id))
    }
    fn load(&self, job_id: &str) -> Result<Journal> {
        let root = self.root(job_id)?;
        if checked_directory(&root)? != root {
            return Err(MobileImportError::new("invalidJob"));
        }
        let path = root.join(JOURNAL);
        regular_or_absent(&path)?;
        let mut bytes = Vec::new();
        File::open(&path)
            .map_err(storage_error)?
            .take(MAX_JOURNAL_BYTES + 1)
            .read_to_end(&mut bytes)
            .map_err(storage_error)?;
        if bytes.len() as u64 > MAX_JOURNAL_BYTES {
            return Err(MobileImportError::new("invalidJob"));
        }
        let journal: Journal =
            serde_json::from_slice(&bytes).map_err(|_| MobileImportError::new("invalidJob"))?;
        if journal.schema != 1
            || journal.job_id != job_id
            || !valid_id(&journal.owner_token)
            || journal.projects_root != self.projects
            || journal.config_root != self.config
            || (journal.phase != Phase::Staging
                && journal.phase != Phase::CleanupPending
                && journal.request.is_none())
            || (journal.phase == Phase::Registered && journal.outcome.is_none())
            || (journal.phase == Phase::CleanupPending && journal.cleanup.is_none())
            || (journal.cleanup == Some(Cleanup::Registered) && journal.outcome.is_none())
            || (journal.phase != Phase::CleanupPending && journal.cleanup.is_some())
        {
            return Err(MobileImportError::new("invalidJob"));
        }
        if journal.phase != Phase::CleanupPending
            && checked_directory(&root.join(INPUT))? != root.join(INPUT)
        {
            return Err(MobileImportError::new("invalidJob"));
        }
        Ok(journal)
    }
    fn persist(&self, journal: &Journal) -> Result<()> {
        let root = self.root(&journal.job_id)?;
        checked_directory(&root)?;
        self.write_journal_at(&root, journal)
    }
    fn write_journal_at(&self, root: &Path, journal: &Journal) -> Result<()> {
        let bytes = serde_json::to_vec_pretty(journal)
            .map_err(|_| MobileImportError::new("jobStorageFailed"))?;
        if bytes.len() as u64 > MAX_JOURNAL_BYTES {
            return Err(MobileImportError::new("invalidRequest"));
        }
        let nonce = (self.random)().map_err(|_| MobileImportError::new("jobStorageFailed"))?;
        require_id(&nonce)?;
        let temporary = root.join(format!(".job-{nonce}.tmp"));
        // Cleanup authority starts only after exclusive creation succeeds.
        // A colliding existing temporary is neither adopted nor deleted.
        let file = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&temporary)
            .map_err(storage_error)?;
        let mut cleanup = TemporaryFile {
            path: Some(temporary.clone()),
            file: Some(file),
        };
        let file = cleanup.file.as_mut().expect("owned journal temporary");
        file.write_all(&bytes)
            .and_then(|()| file.sync_all())
            .map_err(storage_error)?;
        drop(cleanup.file.take());
        regular_or_absent(&root.join(JOURNAL))?;
        fs::rename(&temporary, root.join(JOURNAL)).map_err(storage_error)?;
        cleanup.path = None;
        sync_directory(root)
    }
    fn job(&self, journal: &Journal) -> MobileImportJob {
        MobileImportJob {
            job_id: journal.job_id.clone(),
            staging_path: self
                .staging
                .join(&journal.job_id)
                .join(INPUT)
                .to_string_lossy()
                .into_owned(),
            phase: enum_text(journal.phase),
        }
    }

    fn context(&self, journal: &Journal) -> Result<core::ImportContext> {
        let api = self
            .api
            .lock()
            .map_err(|_| MobileImportError::new("unavailable"))?;
        let registry = api.dirs().data.join("bk-cat").join("script-workspaces");
        // Failure is not an empty list: it must not hide identity conflicts.
        let mut locations = (self.locations)(&registry)
            .map_err(|_| MobileImportError::new("registryUnavailable"))?;
        for info in concat_host::projects::list(&api.dirs().config) {
            let path = fs::canonicalize(info.path)
                .map_err(|_| MobileImportError::new("registryUnavailable"))?;
            locations.push(path);
        }
        drop(api);
        locations.sort();
        locations.dedup();
        Ok(core::ImportContext::new(
            self.root(&journal.job_id)?.join(INPUT),
            self.projects.clone(),
            locations,
        )
        .with_owner_token(journal.owner_token.clone()))
    }

    fn begin(&self) -> Result<MobileImportJob> {
        let _sequence = self.serial()?;
        let job_id = (self.random)().map_err(|_| MobileImportError::new("jobStorageFailed"))?;
        let owner_token =
            (self.random)().map_err(|_| MobileImportError::new("jobStorageFailed"))?;
        require_id(&job_id)?;
        require_id(&owner_token)?;
        let root = self.root(&job_id)?;
        let preparing = self.staging.join(format!(".preparing-{job_id}"));
        fs::create_dir(&preparing).map_err(storage_error)?;
        let journal = Journal {
            schema: 1,
            job_id,
            owner_token,
            projects_root: self.projects.clone(),
            config_root: self.config.clone(),
            phase: Phase::Staging,
            request: None,
            outcome: None,
            cleanup: None,
        };
        let prepared = (|| {
            fs::create_dir(preparing.join(INPUT)).map_err(storage_error)?;
            self.write_journal_at(&preparing, &journal)?;
            sync_directory(&preparing)?;
            match fs::symlink_metadata(&root) {
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
                _ => return Err(MobileImportError::new("invalidJob")),
            }
            fs::rename(&preparing, &root).map_err(storage_error)?;
            sync_directory(&self.staging)?;
            Ok(())
        })();
        if let Err(error) = prepared {
            // It has not been handed to a reader. Remove only this private,
            // newly allocated temporary; a committed job remains recoverable.
            let _ = remove_owned_tree(&preparing);
            return Err(error);
        }
        self.control(&journal.job_id)?;
        Ok(self.job(&journal))
    }

    fn inspect(&self, job_id: &str) -> Result<MobileImportInspection> {
        let (running, journal) = self.running(job_id)?;
        if journal.phase == Phase::CleanupPending {
            return Err(MobileImportError::new("jobStateChanged"));
        }
        if running.control.cancel.load(Ordering::Acquire) {
            return Err(MobileImportError::new("cancelled"));
        }
        core::inspect(&self.context(&journal)?)
            .map(Into::into)
            .map_err(Into::into)
    }

    fn publish(&self, job_id: &str, request: MobileImportRequest) -> Result<MobileImportOutcome> {
        let (running, mut journal) = self.running(job_id)?;
        if matches!(
            journal.phase,
            Phase::RecoveryRequired | Phase::CleanupPending
        ) {
            return Err(MobileImportError::new("recoveryRequired"));
        }
        let request: core::ImportRequest = request.into();
        if let Some(previous) = &journal.request
            && previous != &request
        {
            return Err(MobileImportError::new("jobStateChanged"));
        }
        if running.control.cancel.load(Ordering::Acquire) {
            return Err(MobileImportError::new("cancelled"));
        }
        let context = self.context(&journal)?;
        // Real read_back fully validates even a not-yet-published request.
        // Invalid requests are rejected before becoming immutable job state.
        let existing = core::read_back(&context, &request)?;
        if running.control.cancel.load(Ordering::Acquire) {
            return Err(MobileImportError::new("cancelled"));
        }
        if journal.request.is_none() {
            journal.request = Some(request.clone());
            journal.phase = Phase::Prepared;
            self.persist(&journal)?;
        }
        if let Some(outcome) = existing {
            return self.register(&mut journal, outcome);
        }
        if journal.phase == Phase::Registered {
            return Err(MobileImportError::new("receiptMismatch"));
        }
        // Persist before the first target mutation. A killed process always
        // takes the explicit recovery path, never guesses whether it committed.
        journal.phase = Phase::RecoveryRequired;
        self.persist(&journal)?;
        let outcome = core::publish(&context, &request, &running.control.cancel)?;
        self.register(&mut journal, outcome)
    }

    fn register(
        &self,
        journal: &mut Journal,
        outcome: core::ImportOutcome,
    ) -> Result<MobileImportOutcome> {
        // Remember actual publication before attempting the separate recents
        // write. A later missing/changed manifest must never be reclaimed as
        // an unpublished output merely because registration failed.
        journal.outcome = Some(outcome.clone());
        journal.phase = Phase::RecoveryRequired;
        self.persist(journal).map_err(|_| {
            MobileImportError::at("registrationFailed", &outcome, "publicationAcknowledgement")
        })?;
        {
            // Same mutex as every ordinary EditorApi call. This reads only
            // ProjectInfo and writes recents; it never calls Session::open.
            let api = self.api.lock().map_err(|_| {
                MobileImportError::at("registrationFailed", &outcome, "editorUnavailable")
            })?;
            let identity = concat_host::project_identity::read_persisted(Path::new(&outcome.path))
                .map_err(|_| {
                    MobileImportError::at("registrationFailed", &outcome, "identityRead")
                })?;
            if identity.as_deref() != Some(outcome.persistent_project_id.as_str()) {
                return Err(MobileImportError::at(
                    "registrationFailed",
                    &outcome,
                    "identityChanged",
                ));
            }
            let info = concat_host::projects::open(&outcome.path).map_err(|_| {
                MobileImportError::at("registrationFailed", &outcome, "metadataRead")
            })?;
            concat_host::projects::remember(&api.dirs().config, &info).map_err(|_| {
                MobileImportError::at("registrationFailed", &outcome, "recentWrite")
            })?;
        }
        journal.outcome = Some(outcome.clone());
        journal.phase = Phase::Registered;
        self.persist(journal).map_err(|_| {
            MobileImportError::at("registrationFailed", &outcome, "jobAcknowledgement")
        })?;
        Ok(outcome.into())
    }

    fn reconcile(&self, journal: &Journal) -> Result<Option<core::ImportOutcome>> {
        let request = journal
            .request
            .as_ref()
            .ok_or_else(|| MobileImportError::new("jobStateChanged"))?;
        let context = self.context(journal)?;
        match core::read_back(&context, request) {
            Ok(None) if journal.phase == Phase::Registered || journal.outcome.is_some() => {
                Err(MobileImportError::new("receiptMismatch"))
            }
            Ok(result) => Ok(result),
            Err(error)
                if journal.phase != Phase::Registered
                    && journal.outcome.is_none()
                    && matches!(
                        error.code,
                        core::ImportErrorCode::ReceiptMismatch
                            | core::ImportErrorCode::DestinationConflict
                    ) =>
            {
                let stop = AtomicBool::new(false);
                let result = core::recover_unpublished(&context, request, &stop)?;
                match (result.disposition, result.published) {
                    (core::RecoveryDisposition::Published, Some(outcome)) => Ok(Some(outcome)),
                    (
                        core::RecoveryDisposition::Absent | core::RecoveryDisposition::Cleaned,
                        None,
                    ) => Ok(None),
                    _ => Err(MobileImportError::new("receiptMismatch")),
                }
            }
            Err(error) => Err(error.into()),
        }
    }

    fn read_back(&self, job_id: &str) -> Result<MobileImportRecovery> {
        let (running, mut journal) = self.running(job_id)?;
        if journal.phase == Phase::CleanupPending {
            // Inputs can already be absent. A stored completion acknowledgement
            // is never presented as a fresh full target validation.
            return Err(MobileImportError::new("jobStateChanged"));
        }
        let outcome = if journal.request.is_some() {
            match self.reconcile(&journal)? {
                Some(outcome) => Some(self.register(&mut journal, outcome)?),
                None => {
                    journal.phase = Phase::Prepared;
                    journal.outcome = None;
                    self.persist(&journal)?;
                    running.control.cancel.store(false, Ordering::Release);
                    None
                }
            }
        } else {
            None
        };
        Ok(MobileImportRecovery {
            job: self.job(&journal),
            can_publish: journal.request.is_some() && outcome.is_none(),
            outcome,
        })
    }

    fn cancel(&self, job_id: &str) -> Result<MobileImportCancellation> {
        let control = self.control(job_id)?;
        control.cancel.store(true, Ordering::Release);
        if control.busy.load(Ordering::Acquire) {
            return Ok(cancellation(job_id, "requested", None));
        }
        let _sequence = match self.serial() {
            Ok(guard) => guard,
            Err(MobileImportError::Failed { code, .. }) if code == "busy" => {
                return Ok(cancellation(job_id, "requested", None));
            }
            Err(error) => return Err(error),
        };
        if self.job_absent(job_id)? {
            // A completed publication may already have been finished. Absence
            // alone cannot prove a cancelled/unpublished result.
            return Err(MobileImportError::new("jobStateChanged"));
        }
        let mut journal = self.load(job_id)?;
        if journal.phase == Phase::CleanupPending {
            if journal.cleanup != Some(Cleanup::Cancelled) {
                return Err(MobileImportError::new("jobStateChanged"));
            }
        } else {
            if journal.request.is_some() {
                if let Some(outcome) = self.reconcile(&journal)? {
                    let outcome = self.register(&mut journal, outcome)?;
                    return Ok(cancellation(job_id, "published", Some(outcome)));
                }
            }
            journal.phase = Phase::CleanupPending;
            journal.cleanup = Some(Cleanup::Cancelled);
            journal.outcome = None;
            self.persist(&journal)?;
        }
        self.remove_job(job_id)?;
        Ok(cancellation(job_id, "cancelled", None))
    }

    fn recover(&self) -> Result<Vec<MobileImportJob>> {
        let _sequence = self.serial()?;
        let mut jobs = Vec::new();
        for entry in fs::read_dir(&self.staging).map_err(storage_error)? {
            let entry = entry.map_err(storage_error)?;
            let Some(id) = entry.file_name().to_str().map(str::to_owned) else {
                return Err(MobileImportError::new("invalidJob"));
            };
            if !valid_id(&id) {
                // The root lock and begin's unpublished private directories
                // never represent a job that has been handed to the UI.
                continue;
            }
            if empty_directory(&entry.path())? {
                // Journal unlink completed but final directory unlink did not.
                // Report cleanup only, never a freshly verified project result.
                jobs.push(MobileImportJob {
                    job_id: id.clone(),
                    staging_path: entry.path().join(INPUT).to_string_lossy().into_owned(),
                    phase: "cleanupPending".into(),
                });
                continue;
            }
            let journal = self.load(&id)?;
            self.control(&id)?;
            jobs.push(self.job(&journal));
        }
        jobs.sort_by(|left, right| left.job_id.cmp(&right.job_id));
        Ok(jobs)
    }

    fn finish(&self, job_id: &str) -> Result<()> {
        self.finish_with_hook(job_id, |_| Ok(()))
    }

    fn finish_with_hook(
        &self,
        job_id: &str,
        hook: impl FnMut(CleanupBoundary) -> Result<()>,
    ) -> Result<()> {
        let _sequence = self.serial()?;
        if self.job_absent(job_id)? {
            return Ok(()); // Idempotent acknowledgement, not a new target check.
        }
        let mut journal = self.load(job_id)?;
        if journal.phase != Phase::CleanupPending {
            if journal.phase != Phase::Registered {
                return Err(MobileImportError::new("recoveryRequired"));
            }
            let request = journal
                .request
                .as_ref()
                .ok_or_else(|| MobileImportError::new("invalidJob"))?;
            let outcome = core::read_back(&self.context(&journal)?, request)?
                .ok_or_else(|| MobileImportError::new("receiptMismatch"))?;
            self.register(&mut journal, outcome)?;
            journal.phase = Phase::CleanupPending;
            journal.cleanup = Some(Cleanup::Registered);
            self.persist(&journal)?;
        }
        // CleanupPending records the completed publication/registration or
        // confirmed cancellation *before* deleting any input. Restarted cleanup
        // needs no source and cannot claim that it just revalidated a target.
        self.remove_job_with_hook(job_id, hook)
    }

    fn job_absent(&self, job_id: &str) -> Result<bool> {
        let root = self.root(job_id)?;
        match fs::symlink_metadata(&root) {
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(true),
            Err(error) => Err(storage_error(error)),
            Ok(_) => {
                checked_directory(&root)?;
                if empty_directory(&root)? {
                    fs::remove_dir(&root).map_err(storage_error)?;
                    Ok(true)
                } else {
                    Ok(false)
                }
            }
        }
    }

    fn remove_job(&self, job_id: &str) -> Result<()> {
        self.remove_job_with_hook(job_id, |_| Ok(()))
    }

    // Exercise the real cleanup boundaries without replacing the filesystem
    // or pretending that publication/registration succeeded.
    fn remove_job_with_hook(
        &self,
        job_id: &str,
        mut hook: impl FnMut(CleanupBoundary) -> Result<()>,
    ) -> Result<()> {
        let root = self.root(job_id)?;
        let journal = self.load(job_id)?;
        if journal.phase != Phase::CleanupPending {
            return Err(MobileImportError::new("jobStateChanged"));
        }
        let mut temporaries = Vec::new();
        for entry in fs::read_dir(&root).map_err(storage_error)? {
            let entry = entry.map_err(storage_error)?;
            let name = entry
                .file_name()
                .into_string()
                .map_err(|_| MobileImportError::new("invalidJob"))?;
            if name == JOURNAL || name == INPUT {
                continue;
            }
            if name
                .strip_prefix(".job-")
                .and_then(|name| name.strip_suffix(".tmp"))
                .is_some_and(valid_id)
            {
                regular_or_absent(&entry.path())?;
                temporaries.push(entry.path());
            } else {
                return Err(MobileImportError::new("invalidJob"));
            }
        }
        // The reader contract requires cancelAndAwait before this boundary.
        // Never follow a link, and validate the entire private subtree first.
        remove_owned_tree(&root.join(INPUT))?;
        hook(CleanupBoundary::InputsRemoved)?;
        for path in temporaries {
            fs::remove_file(path).map_err(storage_error)?;
        }
        regular_or_absent(&root.join(JOURNAL))?;
        fs::remove_file(root.join(JOURNAL)).map_err(storage_error)?;
        hook(CleanupBoundary::JournalRemoved)?;
        fs::remove_dir(&root).map_err(storage_error)?;
        // At this point no recoverable job exists. A directory-sync failure
        // cannot be reported as requiring a job which was just removed.
        if sync_directory(&self.staging).is_err() {
            log::warn!("mobile import cleanup directory sync could not complete");
        }
        if let Ok(mut controls) = self.controls.lock() {
            controls.remove(job_id);
        }
        Ok(())
    }
}

#[cfg(target_os = "android")]
#[uniffi::export]
impl MobileProjectImports {
    pub fn begin_legacy_import(&self) -> Result<MobileImportJob> {
        self.begin()
    }
    pub fn inspect_legacy_import(&self, job_id: String) -> Result<MobileImportInspection> {
        self.inspect(&job_id)
    }
    pub fn publish_legacy_import(
        &self,
        job_id: String,
        request: MobileImportRequest,
    ) -> Result<MobileImportOutcome> {
        self.publish(&job_id, request)
    }
    pub fn read_back_legacy_import(&self, job_id: String) -> Result<MobileImportRecovery> {
        self.read_back(&job_id)
    }
    pub fn cancel_legacy_import(&self, job_id: String) -> Result<MobileImportCancellation> {
        self.cancel(&job_id)
    }
    pub fn recover_legacy_imports(&self) -> Result<Vec<MobileImportJob>> {
        self.recover()
    }
    pub fn finish_legacy_import(&self, job_id: String) -> Result<()> {
        self.finish(&job_id)
    }
}

fn cancellation(
    job_id: &str,
    state: &str,
    outcome: Option<MobileImportOutcome>,
) -> MobileImportCancellation {
    MobileImportCancellation {
        job_id: job_id.into(),
        state: state.into(),
        outcome,
    }
}
fn valid_id(value: &str) -> bool {
    value.len() == 64
        && value
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
}
fn require_id(value: &str) -> Result<()> {
    if valid_id(value) {
        Ok(())
    } else {
        Err(MobileImportError::new("invalidJob"))
    }
}
fn storage_error(_: std::io::Error) -> MobileImportError {
    MobileImportError::new("jobStorageFailed")
}
fn redirected(metadata: &fs::Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        metadata.file_attributes() & 0x400 != 0
    }
    #[cfg(not(windows))]
    {
        metadata.file_type().is_symlink()
    }
}
fn checked_directory(path: &Path) -> Result<PathBuf> {
    if !path.is_absolute() {
        return Err(MobileImportError::new("invalidContext"));
    }
    let metadata = fs::symlink_metadata(path).map_err(storage_error)?;
    if !metadata.is_dir() || redirected(&metadata) {
        return Err(MobileImportError::new("unsafePath"));
    }
    fs::canonicalize(path).map_err(storage_error)
}
fn create_owned_root(path: &Path) -> Result<PathBuf> {
    if !path.is_absolute() {
        return Err(MobileImportError::new("invalidContext"));
    }
    match fs::symlink_metadata(path) {
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            fs::create_dir_all(path).map_err(storage_error)?
        }
        Err(error) => return Err(storage_error(error)),
        Ok(_) => {}
    }
    checked_directory(path)
}
fn regular_or_absent(path: &Path) -> Result<()> {
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_file() && !redirected(&metadata) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        _ => Err(MobileImportError::new("unsafePath")),
    }
}
fn sync_directory(path: &Path) -> Result<()> {
    #[cfg(unix)]
    File::open(path)
        .and_then(|file| file.sync_all())
        .map_err(storage_error)?;
    #[cfg(not(unix))]
    let _ = path;
    Ok(())
}
fn empty_directory(path: &Path) -> Result<bool> {
    checked_directory(path)?;
    Ok(fs::read_dir(path)
        .map_err(storage_error)?
        .next()
        .transpose()
        .map_err(storage_error)?
        .is_none())
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CleanupBoundary {
    InputsRemoved,
    JournalRemoved,
}
struct TemporaryFile {
    path: Option<PathBuf>,
    file: Option<File>,
}
impl Drop for TemporaryFile {
    fn drop(&mut self) {
        drop(self.file.take());
        if let Some(path) = &self.path {
            let _ = fs::remove_file(path);
        }
    }
}
fn remove_owned_tree(root: &Path) -> Result<()> {
    let metadata = match fs::symlink_metadata(root) {
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(error) => return Err(storage_error(error)),
        Ok(value) => value,
    };
    if !metadata.is_dir() || redirected(&metadata) {
        return Err(MobileImportError::new("unsafePath"));
    }
    fn collect(
        root: &Path,
        files: &mut Vec<PathBuf>,
        directories: &mut Vec<PathBuf>,
    ) -> Result<()> {
        for entry in fs::read_dir(root).map_err(storage_error)? {
            let path = entry.map_err(storage_error)?.path();
            let metadata = fs::symlink_metadata(&path).map_err(storage_error)?;
            if redirected(&metadata) {
                return Err(MobileImportError::new("unsafePath"));
            }
            if metadata.is_dir() {
                collect(&path, files, directories)?;
                directories.push(path);
            } else if metadata.is_file() {
                files.push(path);
            } else {
                return Err(MobileImportError::new("unsafePath"));
            }
        }
        Ok(())
    }
    let mut files = Vec::new();
    let mut directories = Vec::new();
    collect(root, &mut files, &mut directories)?;
    for path in files {
        fs::remove_file(path).map_err(storage_error)?;
    }
    for path in directories {
        fs::remove_dir(path).map_err(storage_error)?;
    }
    fs::remove_dir(root).map_err(storage_error)
}

#[cfg(test)]
#[path = "project_imports_tests.rs"]
mod tests;

// SPDX-License-Identifier: AGPL-3.0-or-later
//! Actual files, native parser/publisher and the actual EditorApi owner.
//! The injectable location reader supplies fixture locations only; it never
//! substitutes a successful import, recent write, native identity or session.
use super::*;
use concat_api::AppDirs;
use concat_project::model::{MediaItem, MediaKind};
use concat_project::{DocumentSettings, Project};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::sync::atomic::AtomicU64;

static NEXT: AtomicU64 = AtomicU64::new(1);
fn random_fixture_id() -> std::result::Result<String, String> {
    // Tests are deterministic and unique within this process. Production
    // exclusively uses concat_agent::runtime_resources::random_capability.
    let counter = NEXT.fetch_add(1, Ordering::SeqCst);
    Ok(format!(
        "{:x}",
        Sha256::digest(format!("{}:{counter}", std::process::id()).as_bytes())
    ))
}
fn colliding_fixture_id() -> std::result::Result<String, String> {
    Ok("c".repeat(64))
}
fn code(error: MobileImportError) -> String {
    match error {
        MobileImportError::Failed { code, .. } => code,
    }
}

struct Fixture {
    root: PathBuf,
    config: PathBuf,
    staging: PathBuf,
    projects: PathBuf,
    source: PathBuf,
    api: Arc<Mutex<Api>>,
}
impl Fixture {
    fn new() -> Self {
        let root = std::env::temp_dir().join(format!(
            "bkcat-mobile-import-{}",
            random_fixture_id().unwrap()
        ));
        fs::create_dir(&root).unwrap();
        let root = root.canonicalize().unwrap();
        let config = root.join("config");
        let source = root.join("original");
        fs::create_dir(&config).unwrap();
        fs::create_dir(&source).unwrap();
        let settings = DocumentSettings {
            name: "旧工程：原始名称".into(),
            width: 1280,
            height: 720,
            rate_num: 30,
            rate_den: 1,
            canvas: [0, 0, 0, 255],
        };
        let mut project = Project::with_video(settings.video());
        project.media.push(MediaItem {
            id: "legacy-media".into(),
            path: "素材/原片段.mp4".into(),
            name: "保留原名".into(),
            kind: MediaKind::Video,
            ..MediaItem::default()
        });
        let mut document = concat_project::to_document(&settings, &project);
        document["future"] = json!({"path": "用户字段/不重写", "values": [1, 2, 3]});
        fs::write(
            source.join("wolfcut.json"),
            serde_json::to_vec_pretty(&document).unwrap(),
        )
        .unwrap();
        fs::write(
            source.join("original.bin"),
            b"actual copied bytes for transaction testing",
        )
        .unwrap();
        let api = Arc::new(Mutex::new(Api::for_native_window(
            AppDirs {
                config: config.clone(),
                data: config.clone(),
            },
            Arc::new(|_| {}),
        )));
        Self {
            staging: root.join("jobs"),
            projects: root.join("projects"),
            root,
            config,
            source,
            api,
        }
    }
    fn owner(&self) -> MobileProjectImports {
        self.owner_with(Arc::new(|_| Ok(Vec::new())), random_fixture_id)
    }
    fn owner_with(
        &self,
        locations: Arc<ReadLocations>,
        random: RandomIdentity,
    ) -> MobileProjectImports {
        MobileProjectImports::with_services(
            self.api.clone(),
            self.staging.clone(),
            self.projects.clone(),
            locations,
            random,
        )
        .unwrap()
    }
    fn stage(&self, owner: &MobileProjectImports) -> (MobileImportJob, MobileImportRequest) {
        let job = owner.begin().unwrap();
        let input = PathBuf::from(&job.staging_path);
        fs::copy(self.source.join("wolfcut.json"), input.join("wolfcut.json")).unwrap();
        let inspection = owner.inspect(&job.job_id).unwrap();
        assert_eq!(inspection.name, "旧工程：原始名称");
        assert_eq!(inspection.references.len(), 1);
        let bytes = fs::read(self.source.join("original.bin")).unwrap();
        fs::write(input.join("asset-0.bin"), &bytes).unwrap();
        (
            job,
            MobileImportRequest {
                source_sha256: inspection.source_sha256,
                bindings: vec![MobileImportBinding {
                    reference: inspection.references[0].reference.clone(),
                    staged_path: "asset-0.bin".into(),
                    bytes: bytes.len() as u64,
                    sha256: format!("{:x}", Sha256::digest(&bytes)),
                }],
            },
        )
    }
    fn original_bytes(&self) -> Vec<u8> {
        fs::read(self.source.join("wolfcut.json")).unwrap()
    }
    fn count_targets(&self) -> usize {
        fs::read_dir(&self.projects)
            .unwrap()
            .map(|entry| entry.unwrap())
            .filter(|entry| entry.file_type().unwrap().is_dir())
            .count()
    }
}
impl Drop for Fixture {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
    }
}

#[test]
fn real_publication_registers_recents_without_opening_a_session_or_mutating_source() {
    let fixture = Fixture::new();
    let owner = fixture.owner();
    let original = fixture.original_bytes();
    let (job, request) = fixture.stage(&owner);
    let outcome = owner.publish(&job.job_id, request).unwrap();
    assert_eq!(outcome.name, "旧工程：原始名称");
    assert_eq!(outcome.disposition, "published");
    assert!(outcome.persistent_project_id.starts_with("bkcat-project:"));
    let target = PathBuf::from(&outcome.path);
    let actual = concat_host::projects::read_document(&outcome.path)
        .unwrap()
        .unwrap();
    assert_eq!(actual["media"][0]["name"], "保留原名");
    assert_eq!(
        actual["future"],
        json!({"path":"用户字段/不重写","values":[1,2,3]})
    );
    assert!(!target.join("wolfcut.opened.json").exists());
    assert!(!target.join("concat.opened.json").exists());
    assert_eq!(
        concat_host::projects::list(&fixture.config)[0].path,
        outcome.path
    );
    assert_eq!(owner.load(&job.job_id).unwrap().phase, Phase::Registered);
    assert_eq!(fixture.original_bytes(), original);
    assert_eq!(fixture.count_targets(), 1);
    owner.finish(&job.job_id).unwrap();
    owner.finish(&job.job_id).unwrap();
    assert!(owner.recover().unwrap().is_empty());
    assert!(target.join("wolfcut.json").is_file());
    assert_eq!(fixture.original_bytes(), original);
}

#[test]
fn actual_registration_failure_keeps_the_publication_for_restart_and_idempotent_registration() {
    let fixture = Fixture::new();
    let owner = fixture.owner();
    let (job, request) = fixture.stage(&owner);
    fs::create_dir(fixture.config.join("recents.json")).unwrap();
    let failed = owner.publish(&job.job_id, request).unwrap_err();
    let path = match failed {
        MobileImportError::Failed {
            code,
            published_path,
            ..
        } => {
            assert_eq!(code, "registrationFailed");
            published_path.unwrap()
        }
    };
    assert!(Path::new(&path).join("wolfcut.json").is_file());
    assert!(Path::new(&job.staging_path).join("asset-0.bin").is_file());
    let before = fs::read(Path::new(&path).join("wolfcut.json")).unwrap();
    let persisted = owner.load(&job.job_id).unwrap();
    assert_eq!(persisted.phase, Phase::RecoveryRequired);
    assert!(
        persisted.outcome.is_some(),
        "publication acknowledged before recents is attempted"
    );
    drop(owner);
    fs::remove_dir(fixture.config.join("recents.json")).unwrap();
    let restarted = fixture.owner();
    assert_eq!(restarted.recover().unwrap()[0].job_id, job.job_id);
    let recovered = restarted.read_back(&job.job_id).unwrap();
    assert_eq!(recovered.outcome.unwrap().path, path);
    assert!(!recovered.can_publish);
    assert_eq!(concat_host::projects::list(&fixture.config).len(), 1);
    restarted.read_back(&job.job_id).unwrap();
    assert_eq!(concat_host::projects::list(&fixture.config).len(), 1);
    assert_eq!(
        fs::read(Path::new(&path).join("wolfcut.json")).unwrap(),
        before
    );
    assert_eq!(fixture.count_targets(), 1);
    restarted.finish(&job.job_id).unwrap();
}

#[test]
fn malformed_or_unreadable_identity_registry_does_not_become_empty_input() {
    let fixture = Fixture::new();
    let available = Arc::new(AtomicBool::new(true));
    let read = available.clone();
    let owner = fixture.owner_with(
        Arc::new(move |_| {
            if read.load(Ordering::SeqCst) {
                Ok(Vec::new())
            } else {
                Err("damaged native registry".into())
            }
        }),
        random_fixture_id,
    );
    let (job, request) = fixture.stage(&owner);
    available.store(false, Ordering::SeqCst);
    assert_eq!(
        code(owner.publish(&job.job_id, request).unwrap_err()),
        "registryUnavailable"
    );
    assert_eq!(fixture.count_targets(), 0);
    assert!(owner.load(&job.job_id).unwrap().request.is_none());
    assert!(Path::new(&job.staging_path).join("wolfcut.json").is_file());
    // A purely staged cancellation needs no identity enumeration or target deletion.
    assert_eq!(owner.cancel(&job.job_id).unwrap().state, "cancelled");
}

#[test]
fn cancellation_is_repeatable_and_never_removes_input_while_native_work_is_running() {
    let fixture = Fixture::new();
    let owner = fixture.owner();
    let (job, _) = fixture.stage(&owner);
    let (running, _) = owner.running(&job.job_id).unwrap();
    for _ in 0..2 {
        assert_eq!(owner.cancel(&job.job_id).unwrap().state, "requested");
        assert!(running.control.cancel.load(Ordering::Acquire));
        assert!(Path::new(&job.staging_path).join("wolfcut.json").is_file());
    }
    drop(running);
    assert_eq!(owner.cancel(&job.job_id).unwrap().state, "cancelled");
    assert_eq!(
        code(owner.cancel(&job.job_id).unwrap_err()),
        "jobStateChanged"
    );
    owner.finish(&job.job_id).unwrap();
    assert!(owner.recover().unwrap().is_empty());
    assert_eq!(fixture.count_targets(), 0);
}

#[test]
fn an_existing_journal_temporary_is_not_deleted_when_exclusive_creation_fails() {
    let fixture = Fixture::new();
    let owner = fixture.owner_with(Arc::new(|_| Ok(Vec::new())), colliding_fixture_id);
    let job = owner.begin().unwrap();
    let journal = owner.load(&job.job_id).unwrap();
    let root = fixture.staging.join(&job.job_id);
    let ledger = fs::read(root.join(JOURNAL)).unwrap();
    let temporary = root.join(format!(".job-{}.tmp", "c".repeat(64)));
    let sentinel = b"pre-existing unrelated temporary; must survive";
    fs::write(&temporary, sentinel).unwrap();
    assert_eq!(
        code(owner.persist(&journal).unwrap_err()),
        "jobStorageFailed"
    );
    assert_eq!(fs::read(&temporary).unwrap(), sentinel);
    assert_eq!(fs::read(root.join(JOURNAL)).unwrap(), ledger);
}

#[test]
fn registered_target_disappearance_never_recreates_or_discards_the_retained_job() {
    let fixture = Fixture::new();
    let owner = fixture.owner();
    let (job, request) = fixture.stage(&owner);
    let outcome = owner.publish(&job.job_id, request.clone()).unwrap();
    let target = PathBuf::from(&outcome.path);
    let moved = fixture.root.join("user-moved-completed-project");
    fs::rename(&target, &moved).unwrap();
    assert_eq!(
        code(owner.publish(&job.job_id, request).unwrap_err()),
        "receiptMismatch"
    );
    assert_eq!(
        code(owner.read_back(&job.job_id).unwrap_err()),
        "receiptMismatch"
    );
    assert_eq!(
        code(owner.cancel(&job.job_id).unwrap_err()),
        "receiptMismatch"
    );
    assert!(!target.exists());
    assert!(moved.join("wolfcut.json").is_file());
    assert!(Path::new(&job.staging_path).join("asset-0.bin").is_file());
}

#[test]
fn acknowledged_publication_with_a_missing_manifest_is_not_reclaimed_as_unpublished() {
    for registration_failed in [false, true] {
        let fixture = Fixture::new();
        let owner = fixture.owner();
        let (job, request) = fixture.stage(&owner);
        if registration_failed {
            fs::create_dir(fixture.config.join("recents.json")).unwrap();
        }
        let path = match owner.publish(&job.job_id, request) {
            Ok(outcome) => outcome.path,
            Err(MobileImportError::Failed {
                code,
                published_path,
                ..
            }) => {
                assert!(registration_failed);
                assert_eq!(code, "registrationFailed");
                published_path.unwrap()
            }
        };
        let target = PathBuf::from(path);
        fs::remove_file(target.join("wolfcut.json")).unwrap();
        let asset = fs::read_dir(target.join("assets"))
            .unwrap()
            .next()
            .unwrap()
            .unwrap()
            .path();
        let asset_before = fs::read(&asset).unwrap();
        assert_eq!(
            code(owner.read_back(&job.job_id).unwrap_err()),
            "receiptMismatch"
        );
        assert_eq!(
            code(owner.cancel(&job.job_id).unwrap_err()),
            "receiptMismatch"
        );
        assert_eq!(fs::read(asset).unwrap(), asset_before);
        assert!(target.join(".bkcut-import-owner").is_file());
        assert!(Path::new(&job.staging_path).join("asset-0.bin").is_file());
    }
}

#[test]
fn real_cleanup_boundary_failures_are_resumable_without_reusing_deleted_inputs() {
    for boundary in [
        CleanupBoundary::InputsRemoved,
        CleanupBoundary::JournalRemoved,
    ] {
        let fixture = Fixture::new();
        let owner = fixture.owner();
        let (job, request) = fixture.stage(&owner);
        let outcome = owner.publish(&job.job_id, request).unwrap();
        let manifest = Path::new(&outcome.path).join("wolfcut.json");
        let completed = fs::read(&manifest).unwrap();
        let failed = owner.finish_with_hook(&job.job_id, |at| {
            if at == boundary {
                Err(MobileImportError::new("jobStorageFailed"))
            } else {
                Ok(())
            }
        });
        assert_eq!(code(failed.unwrap_err()), "jobStorageFailed");
        assert!(!Path::new(&job.staging_path).exists());
        let pending = owner.recover().unwrap();
        assert_eq!(pending.len(), 1);
        assert_eq!(pending[0].phase, "cleanupPending");
        drop(owner);
        let restarted = fixture.owner();
        let pending = restarted.recover().unwrap();
        assert_eq!(pending[0].phase, "cleanupPending");
        // Both a persisted cleanup authorization and the final empty directory
        // can be finished; neither returns a fake fresh ImportOutcome.
        restarted.finish(&job.job_id).unwrap();
        restarted.finish(&job.job_id).unwrap();
        assert!(restarted.recover().unwrap().is_empty());
        assert_eq!(fs::read(&manifest).unwrap(), completed);
        assert_eq!(
            concat_host::projects::list(&fixture.config)[0].path,
            outcome.path
        );
    }
}

#[test]
fn changed_requests_are_rejected_and_invalid_requests_never_become_durable_authority() {
    let fixture = Fixture::new();
    let owner = fixture.owner();
    let (job, request) = fixture.stage(&owner);
    let mut bad = request.clone();
    bad.source_sha256 = "0".repeat(64);
    assert_eq!(
        code(owner.publish(&job.job_id, bad).unwrap_err()),
        "sourceChanged"
    );
    assert!(owner.load(&job.job_id).unwrap().request.is_none());
    assert_eq!(fixture.count_targets(), 0);
    let outcome = owner.publish(&job.job_id, request.clone()).unwrap();
    let manifest = Path::new(&outcome.path).join("wolfcut.json");
    let before = fs::read(&manifest).unwrap();
    let mut changed = request;
    changed.bindings[0].staged_path = "replacement.bin".into();
    assert_eq!(
        code(owner.publish(&job.job_id, changed).unwrap_err()),
        "jobStateChanged"
    );
    assert_eq!(fs::read(manifest).unwrap(), before);
}

#[test]
fn a_second_owner_cannot_adopt_the_same_live_job_store_and_ids_cannot_redirect_it() {
    let fixture = Fixture::new();
    let owner = fixture.owner();
    let second = MobileProjectImports::with_services(
        fixture.api.clone(),
        fixture.staging.clone(),
        fixture.projects.clone(),
        Arc::new(|_| Ok(Vec::new())),
        random_fixture_id,
    );
    assert_eq!(
        code(second.err().expect("one real kernel-lock owner")),
        "busy"
    );
    let uppercase = "A".repeat(64);
    for id in ["../projects", "", "a/b", uppercase.as_str()] {
        assert_eq!(code(owner.cancel(id).unwrap_err()), "invalidJob");
    }
    assert!(!owner.matches_roots(&fixture.staging, &fixture.source));
}

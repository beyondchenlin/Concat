// SPDX-License-Identifier: AGPL-3.0-or-later

//! Real filesystem tests. Synthetic dependency bytes deliberately test file
//! transactions, not media decoding, rendering, device grants or UI behavior.

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

use concat_doc::model::MediaKind;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

use crate::project_import::{
    AssetBinding, ImportContext, ImportDisposition, ImportError, ImportErrorCode, ImportRequest,
    Phase, inspect, publish, publish_with_hook, read_back,
};

const SOURCE: &str = ".bkcut-import-source.json";
const RECEIPT: &str = ".bkcut-import-receipt.json";
const ID: &str = "bkcat-project:0123456789abcdef0123456789abcdef";

fn hash(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}

fn document() -> Value {
    let tracks = json!([{"id":"T1"},{"id":"T2"},{"id":"T3"},{"id":"T4"}]);
    json!({
        "concat":"0.2.13",
        "version":2,
        "name":"旧工程：片段一",
        "video":{"width":1920,"height":1080,"rateNum":30000,"rateDen":1001,"canvas":[0,0,0,255]},
        "tracks":tracks.clone(),
        "clips":[],
        "timelines":[{"id":"TL1","name":"Timeline 1","tracks":tracks,"clips":[]}],
        "activeTimelineId":"TL1",
        "media":[{"id":"m1","path":"/old/movie/片段.mp4","name":"片段原名","kind":"video"}],
        "fonts":[{"family":"Legacy Font","path":"/old/fonts/字体.ttf"}],
        "cover":{"kind":"picture","path":"/old/pictures/封面.png"},
        "futureData":{"path":"/not/a/known/dependency","nested":[{"uri":"content://unknown/keep","amount":1.25}],"enabled":true}
    })
}

struct Fixture {
    directory: tempfile::TempDir,
    staging: PathBuf,
    projects: PathBuf,
    manifest_name: String,
    original: Vec<u8>,
    request: ImportRequest,
    owner_token: String,
}

impl Fixture {
    fn new(document: Value) -> Self {
        Self::named(document, "concat.json")
    }

    fn named(document: Value, manifest_name: &str) -> Self {
        let directory = tempfile::tempdir().unwrap();
        let staging = directory.path().join("staging");
        let projects = directory.path().join("projects");
        fs::create_dir(&staging).unwrap();
        fs::create_dir(&projects).unwrap();
        let original = serde_json::to_vec_pretty(&document).unwrap();
        fs::write(staging.join(manifest_name), &original).unwrap();
        let context = ImportContext::new(staging.clone(), projects.clone(), Vec::new());
        let inspection = inspect(&context).unwrap();
        fs::create_dir(staging.join("copied")).unwrap();
        let bindings = inspection
            .references
            .iter()
            .enumerate()
            .map(|(index, reference)| {
                let staged_path = format!("copied/{index}.data");
                let bytes =
                    format!("synthetic dependency {index}: {}", reference.reference).into_bytes();
                fs::write(staging.join(&staged_path), &bytes).unwrap();
                AssetBinding {
                    reference: reference.reference.clone(),
                    staged_path,
                    bytes: bytes.len() as u64,
                    sha256: hash(&bytes),
                }
            })
            .collect();
        let mut token = [0_u8; 32];
        getrandom::fill(&mut token).unwrap();
        Self {
            owner_token: hash(&token),
            directory,
            staging,
            projects,
            manifest_name: manifest_name.into(),
            original,
            request: ImportRequest {
                source_sha256: inspection.source_sha256,
                bindings,
            },
        }
    }

    fn context(&self) -> ImportContext {
        ImportContext::new(self.staging.clone(), self.projects.clone(), Vec::new())
            .with_owner_token(self.owner_token.clone())
    }

    fn read_target(&self, target: &str) -> Value {
        crate::projects::read_document(target).unwrap().unwrap()
    }

    fn target_count(&self) -> usize {
        fs::read_dir(&self.projects)
            .unwrap()
            .filter_map(|e| e.ok())
            .filter(|entry| entry.file_type().unwrap().is_dir())
            .count()
    }

    fn assert_no_outputs(&self) {
        crate::lock::ProjectLock::ensure_unheld(&self.projects).unwrap();
        for entry in fs::read_dir(&self.projects).unwrap() {
            let entry = entry.unwrap();
            assert_eq!(entry.file_name(), crate::lock::FILE);
            assert!(entry.file_type().unwrap().is_file());
        }
    }
}

fn error(code: ImportErrorCode) -> ImportError {
    ImportError {
        code,
        reference: None,
        published_path: None,
        details: Some("test-injection".into()),
    }
}

fn code<T: std::fmt::Debug>(result: Result<T, ImportError>, expected: ImportErrorCode) {
    assert_eq!(result.unwrap_err().code, expected);
}

fn files(root: &Path) -> BTreeMap<PathBuf, Vec<u8>> {
    fn walk(root: &Path, directory: &Path, output: &mut BTreeMap<PathBuf, Vec<u8>>) {
        for entry in fs::read_dir(directory).unwrap() {
            let entry = entry.unwrap();
            let path = entry.path();
            if entry.file_type().unwrap().is_dir() {
                walk(root, &path, output);
            } else {
                output.insert(
                    path.strip_prefix(root).unwrap().to_path_buf(),
                    fs::read(path).unwrap(),
                );
            }
        }
    }
    let mut output = BTreeMap::new();
    walk(root, root, &mut output);
    output
}

#[test]
fn inspection_uses_native_parser_and_is_read_only() {
    let fixture = Fixture::new(document());
    let before = files(fixture.directory.path());
    let inspection = inspect(&fixture.context()).unwrap();
    assert_eq!(inspection.name, "旧工程：片段一");
    assert_eq!(inspection.persistent_project_id, None);
    assert_eq!(
        inspection
            .references
            .iter()
            .map(|r| r.reference.as_str())
            .collect::<Vec<_>>(),
        ["/cover/path", "/fonts/0/path", "/media/0/path"]
    );
    assert_eq!(inspection.source_sha256, hash(&fixture.original));
    assert_eq!(files(fixture.directory.path()), before);
    fixture.assert_no_outputs();
}

#[test]
fn publication_preserves_every_other_value_and_original_bytes() {
    let fixture = Fixture::new(document());
    let before = files(&fixture.staging);
    let inspection = inspect(&fixture.context()).unwrap();
    let output = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    assert_eq!(output.disposition, ImportDisposition::Published);
    assert_eq!(fixture.target_count(), 1);
    let target = Path::new(&output.path);
    assert_eq!(fs::read(target.join(SOURCE)).unwrap(), fixture.original);
    let stored = fixture.read_target(&output.path);
    assert!(concat_import::import(&stored.to_string()).is_ok());
    assert_eq!(
        crate::project_identity::read_persisted(target).unwrap(),
        Some(output.persistent_project_id.clone())
    );
    let mut restored = stored.clone();
    for reference in inspection.references {
        let path = Path::new(
            stored
                .pointer(&reference.reference)
                .unwrap()
                .as_str()
                .unwrap(),
        );
        assert!(path.starts_with(fs::canonicalize(&fixture.projects).unwrap()));
        let binding = fixture
            .request
            .bindings
            .iter()
            .find(|b| b.reference == reference.reference)
            .unwrap();
        assert_eq!(
            fs::read(path).unwrap(),
            fs::read(fixture.staging.join(&binding.staged_path)).unwrap()
        );
        *restored.pointer_mut(&reference.reference).unwrap() = reference.source_path.into();
    }
    restored
        .as_object_mut()
        .unwrap()
        .remove(crate::project_identity::FIELD);
    assert_eq!(
        restored,
        serde_json::from_slice::<Value>(&fixture.original).unwrap()
    );
    assert_eq!(files(&fixture.staging), before);
}

#[test]
fn missing_identity_is_initialized_before_publication_and_repeat_reuses_it() {
    let fixture = Fixture::new(document());
    let output = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    assert!(crate::project_identity::valid(
        &output.persistent_project_id
    ));
    let receipt: Value =
        serde_json::from_slice(&fs::read(Path::new(&output.path).join(RECEIPT)).unwrap()).unwrap();
    assert_eq!(receipt["sourceProjectId"], Value::Null);
    assert_eq!(receipt["identityInitialized"], true);
    assert_eq!(receipt["resultProjectId"], output.persistent_project_id);
    let read = read_back(&fixture.context(), &fixture.request)
        .unwrap()
        .unwrap();
    assert_eq!(read.disposition, ImportDisposition::AlreadyImported);
    assert_eq!(read.persistent_project_id, output.persistent_project_id);
    // Actual host save, using the exact unchanged document, must not mint an ID.
    let stored = fixture.read_target(&output.path);
    crate::projects::save(&output.path, &stored).unwrap();
    let repeated = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    assert_eq!(repeated.disposition, ImportDisposition::AlreadyImported);
    assert_eq!(repeated.path, output.path);
    assert_eq!(repeated.persistent_project_id, output.persistent_project_id);
    assert_eq!(fixture.target_count(), 1);
    assert_eq!(
        fs::read(fixture.staging.join("concat.json")).unwrap(),
        fixture.original
    );
}

#[test]
fn valid_source_identity_is_preserved() {
    let mut source = document();
    source[crate::project_identity::FIELD] = ID.into();
    let fixture = Fixture::new(source);
    let output = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    assert_eq!(output.persistent_project_id, ID);
    let receipt: Value =
        serde_json::from_slice(&fs::read(Path::new(&output.path).join(RECEIPT)).unwrap()).unwrap();
    assert_eq!(receipt["sourceProjectId"], ID);
    assert_eq!(receipt["identityInitialized"], false);
}

#[test]
fn malformed_source_identity_is_rejected_without_writes() {
    for invalid in [
        json!(null),
        json!("wrong"),
        json!("bkcat-project:ABCDEF0123456789ABCDEF0123456789"),
    ] {
        let fixture = Fixture::new(document());
        let mut source = document();
        source[crate::project_identity::FIELD] = invalid;
        fs::write(
            fixture.staging.join("concat.json"),
            serde_json::to_vec(&source).unwrap(),
        )
        .unwrap();
        let before = files(fixture.directory.path());
        code(
            inspect(&fixture.context()),
            ImportErrorCode::InvalidIdentity,
        );
        assert_eq!(files(fixture.directory.path()), before);
        fixture.assert_no_outputs();
    }
}

#[test]
fn identity_conflict_checks_target_root_and_registered_locations() {
    for external in [false, true] {
        let mut source = document();
        source[crate::project_identity::FIELD] = ID.into();
        let fixture = Fixture::new(source.clone());
        let existing = if external {
            fixture.directory.path().join("registered")
        } else {
            fixture.projects.join("existing")
        };
        fs::create_dir(&existing).unwrap();
        fs::write(
            existing.join("concat.json"),
            serde_json::to_vec_pretty(&source).unwrap(),
        )
        .unwrap();
        let context = ImportContext::new(
            fixture.staging.clone(),
            fixture.projects.clone(),
            if external { vec![existing] } else { Vec::new() },
        );
        let before = files(fixture.directory.path());
        code(
            publish(&context, &fixture.request, &AtomicBool::new(false)),
            ImportErrorCode::IdentityConflict,
        );
        crate::lock::ProjectLock::ensure_unheld(&fixture.projects).unwrap();
        let mut after = files(fixture.directory.path());
        after.remove(&Path::new("projects").join(crate::lock::FILE));
        assert_eq!(after, before);
    }
}

#[test]
fn bindings_are_an_exact_set_and_missing_staged_files_are_explicit() {
    let fixture = Fixture::new(document());
    let mut missing = fixture.request.clone();
    missing.bindings.pop();
    code(
        publish(&fixture.context(), &missing, &AtomicBool::new(false)),
        ImportErrorCode::MissingBinding,
    );
    let mut duplicate = fixture.request.clone();
    duplicate.bindings.push(duplicate.bindings[0].clone());
    code(
        publish(&fixture.context(), &duplicate, &AtomicBool::new(false)),
        ImportErrorCode::AmbiguousBinding,
    );
    let mut extra = fixture.request.clone();
    extra.bindings[0].reference = "/futureData/path".into();
    code(
        publish(&fixture.context(), &extra, &AtomicBool::new(false)),
        ImportErrorCode::UnexpectedBinding,
    );
    let mut absent_file = fixture.request.clone();
    absent_file.bindings[0].staged_path = "copied/absent.data".into();
    let failed = publish(&fixture.context(), &absent_file, &AtomicBool::new(false)).unwrap_err();
    assert_eq!(failed.code, ImportErrorCode::MissingBinding);
    assert_eq!(
        failed.reference,
        Some(absent_file.bindings[0].reference.clone())
    );
    fixture.assert_no_outputs();
}

#[test]
fn serialized_request_cannot_override_native_roots() {
    let fixture = Fixture::new(document());
    for key in [
        "projectsRoot",
        "stagingRoot",
        "registeredProjects",
        "ownerToken",
    ] {
        let mut value = serde_json::to_value(&fixture.request).unwrap();
        value[key] = json!("/an/untrusted/root");
        assert!(serde_json::from_value::<ImportRequest>(value).is_err());
    }
    fixture.assert_no_outputs();
}

#[test]
fn same_basename_is_not_used_to_guess_dependency_identity() {
    let mut source = document();
    source["media"][0]["path"] = "/old/one/common.mp4".into();
    let mut second = source["media"][0].clone();
    second["id"] = "m2".into();
    second["path"] = "/old/two/common.mp4".into();
    second["name"] = "第二个同名文件".into();
    source["media"].as_array_mut().unwrap().push(second);
    let fixture = Fixture::new(source);
    let output = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    let target = fixture.read_target(&output.path);
    assert_ne!(target["media"][0]["path"], target["media"][1]["path"]);
    assert_eq!(target["media"][0]["name"], "片段原名");
    assert_eq!(target["media"][1]["name"], "第二个同名文件");
    assert_eq!(target["media"][0]["id"], "m1");
    assert_eq!(target["media"][1]["id"], "m2");
}

#[test]
fn unknown_and_unread_records_are_not_rewritten_as_dependencies() {
    let mut source = document();
    let future_media = json!({"id":"future-media","kind":"future-format","path":"/unknown/retain.bin","vendor":99});
    let unread_font = json!({"family":42,"path":"/unknown/retain.font","vendor":{"x":true}});
    source["media"]
        .as_array_mut()
        .unwrap()
        .push(future_media.clone());
    source["fonts"]
        .as_array_mut()
        .unwrap()
        .push(unread_font.clone());
    let actual = concat_import::import(&source.to_string()).unwrap();
    assert_eq!(
        actual
            .document
            .media
            .iter()
            .filter(|(_, m)| matches!(m.kind, MediaKind::Unknown(_)))
            .count(),
        1
    );
    assert!(!actual.notes.is_empty());
    let fixture = Fixture::new(source);
    assert_eq!(fixture.request.bindings.len(), 3);
    let output = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    let target = fixture.read_target(&output.path);
    assert_eq!(target["media"][1], future_media);
    assert_eq!(target["fonts"][1], unread_font);
    assert_eq!(target["futureData"], document()["futureData"]);
}

#[test]
fn unsafe_relative_bindings_and_overlapping_roots_are_rejected() {
    let fixture = Fixture::new(document());
    let outside = fixture.directory.path().join("outside.data");
    fs::write(&outside, b"must remain").unwrap();
    let before = files(fixture.directory.path());
    for path in [
        "../outside.data",
        "/outside.data",
        "C:/outside.data",
        "copied\\0.data",
        "copied/./0.data",
        "copied//0.data",
        "copied/0.data ",
    ] {
        let mut request = fixture.request.clone();
        request.bindings[0].staged_path = path.into();
        code(
            publish(&fixture.context(), &request, &AtomicBool::new(false)),
            ImportErrorCode::UnsafePath,
        );
    }
    let overlapping =
        ImportContext::new(fixture.staging.clone(), fixture.staging.clone(), Vec::new());
    code(inspect(&overlapping), ImportErrorCode::InvalidContext);
    assert_eq!(files(fixture.directory.path()), before);
    fixture.assert_no_outputs();
}

#[cfg(unix)]
#[test]
fn symlink_dependency_is_rejected_without_touching_its_target() {
    use std::os::unix::fs::symlink;
    let fixture = Fixture::new(document());
    let outside = fixture.directory.path().join("outside.data");
    fs::write(&outside, b"outside").unwrap();
    let staged = fixture
        .staging
        .join(&fixture.request.bindings[0].staged_path);
    fs::remove_file(&staged).unwrap();
    symlink(&outside, &staged).unwrap();
    code(
        publish(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
        ),
        ImportErrorCode::UnsafePath,
    );
    assert_eq!(fs::read(outside).unwrap(), b"outside");
    fixture.assert_no_outputs();
}

#[test]
fn changed_source_or_dependency_checksum_cannot_publish() {
    let fixture = Fixture::new(document());
    for change_length in [false, true] {
        let mut request = fixture.request.clone();
        if change_length {
            request.bindings[0].bytes += 1;
        } else {
            request.bindings[0].sha256 = "0".repeat(64);
        }
        code(
            publish(&fixture.context(), &request, &AtomicBool::new(false)),
            ImportErrorCode::ChecksumMismatch,
        );
    }
    let mut source = document();
    source["name"] = "changed".into();
    fs::write(
        fixture.staging.join("concat.json"),
        serde_json::to_vec_pretty(&source).unwrap(),
    )
    .unwrap();
    code(
        publish(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
        ),
        ImportErrorCode::SourceChanged,
    );
    fixture.assert_no_outputs();
}

#[test]
fn source_change_during_copy_cleans_only_the_unpublished_target() {
    let fixture = Fixture::new(document());
    let mut changed = document();
    changed["name"] = "changed during import".into();
    let changed = serde_json::to_vec_pretty(&changed).unwrap();
    let result = publish_with_hook(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
        |phase, _| {
            if phase == Phase::TargetCreated {
                fs::write(fixture.staging.join("concat.json"), &changed).unwrap();
            }
            Ok(())
        },
    );
    code(result, ImportErrorCode::SourceChanged);
    assert_eq!(
        fs::read(fixture.staging.join("concat.json")).unwrap(),
        changed
    );
    fixture.assert_no_outputs();
}

#[test]
fn cancellation_before_and_during_copy_does_not_leave_a_partial_project() {
    let fixture = Fixture::new(document());
    let before = files(&fixture.staging);
    code(
        publish(&fixture.context(), &fixture.request, &AtomicBool::new(true)),
        ImportErrorCode::Cancelled,
    );
    fixture.assert_no_outputs();
    let stop = AtomicBool::new(false);
    code(
        publish_with_hook(&fixture.context(), &fixture.request, &stop, |phase, _| {
            if phase == Phase::AssetCopied(0) {
                stop.store(true, Ordering::Release);
            }
            Ok(())
        }),
        ImportErrorCode::Cancelled,
    );
    fixture.assert_no_outputs();
    assert_eq!(files(&fixture.staging), before);
}

#[test]
fn prepublication_io_failure_removes_only_owned_files() {
    let fixture = Fixture::new(document());
    let before = files(&fixture.staging);
    code(
        publish_with_hook(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
            |phase, target| {
                if phase == Phase::BeforeManifest {
                    assert!(!crate::projects::is_project(target));
                    return Err(error(ImportErrorCode::IoBeforePublication));
                }
                Ok(())
            },
        ),
        ImportErrorCode::IoBeforePublication,
    );
    fixture.assert_no_outputs();
    assert_eq!(files(&fixture.staging), before);
}

#[test]
fn cleanup_preserves_an_unowned_file_in_the_target() {
    let fixture = Fixture::new(document());
    let mut target_path = None;
    code(
        publish_with_hook(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
            |phase, target| {
                if phase == Phase::BeforeManifest {
                    target_path = Some(target.to_owned());
                    fs::write(target.join("foreign-note.txt"), b"do not delete").unwrap();
                    return Err(error(ImportErrorCode::IoBeforePublication));
                }
                Ok(())
            },
        ),
        ImportErrorCode::IoBeforePublication,
    );
    let target = target_path.unwrap();
    assert_eq!(
        files(&target),
        BTreeMap::from([(PathBuf::from("foreign-note.txt"), b"do not delete".to_vec())])
    );
    assert!(!crate::projects::is_project(&target));
    assert_eq!(fixture.target_count(), 1);
}

#[test]
fn a_changed_existing_project_is_never_overwritten_or_duplicated() {
    let fixture = Fixture::new(document());
    let output = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    let mut changed = fixture.read_target(&output.path);
    changed["name"] = "用户已编辑".into();
    crate::projects::save(&output.path, &changed).unwrap();
    let before = files(Path::new(&output.path));
    code(
        publish(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
        ),
        ImportErrorCode::ReceiptMismatch,
    );
    assert_eq!(files(Path::new(&output.path)), before);
    assert_eq!(fixture.target_count(), 1);
}

#[test]
fn a_foreign_existing_destination_is_preserved() {
    let fixture = Fixture::new(document());
    let first = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    let other_root = fixture.directory.path().join("other-projects");
    fs::create_dir(&other_root).unwrap();
    let foreign = other_root.join(format!("import-{}", first.fingerprint));
    fs::create_dir(&foreign).unwrap();
    fs::write(foreign.join("foreign.txt"), b"keep").unwrap();
    let context = ImportContext::new(fixture.staging.clone(), other_root.clone(), Vec::new());
    let before = files(&other_root);
    code(
        publish(&context, &fixture.request, &AtomicBool::new(false)),
        ImportErrorCode::ReceiptMismatch,
    );
    crate::lock::ProjectLock::ensure_unheld(&other_root).unwrap();
    let mut after = files(&other_root);
    after.remove(Path::new(crate::lock::FILE));
    assert_eq!(after, before);
}

#[test]
fn after_publication_failure_is_reconciled_without_removal_or_duplicate() {
    let fixture = Fixture::new(document());
    let failed = publish_with_hook(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
        |phase, target| {
            if phase == Phase::ManifestPublished {
                assert!(crate::projects::is_project(target));
                return Err(error(ImportErrorCode::IoBeforePublication));
            }
            Ok(())
        },
    )
    .unwrap_err();
    assert_eq!(failed.code, ImportErrorCode::PublicationUncertain);
    let path = failed.published_path.unwrap();
    let before = files(Path::new(&path));
    let read = read_back(&fixture.context(), &fixture.request)
        .unwrap()
        .unwrap();
    assert_eq!(read.path, path);
    assert_eq!(read.disposition, ImportDisposition::AlreadyImported);
    let repeated = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    assert_eq!(repeated.persistent_project_id, read.persistent_project_id);
    assert_eq!(repeated.disposition, ImportDisposition::AlreadyImported);
    assert_eq!(files(Path::new(&path)), before);
    assert_eq!(fixture.target_count(), 1);
}

#[test]
fn a_late_cancel_cannot_undo_a_complete_publication() {
    let fixture = Fixture::new(document());
    let stop = AtomicBool::new(false);
    let output = publish_with_hook(&fixture.context(), &fixture.request, &stop, |phase, _| {
        if phase == Phase::ManifestPublished {
            stop.store(true, Ordering::Release);
        }
        Ok(())
    })
    .unwrap();
    assert_eq!(output.disposition, ImportDisposition::Published);
    assert!(crate::projects::is_project(Path::new(&output.path)));
    assert_eq!(
        read_back(&fixture.context(), &fixture.request)
            .unwrap()
            .unwrap()
            .path,
        output.path
    );
}

#[test]
fn receipt_snapshot_or_asset_tampering_is_detected_without_repairing_it() {
    for kind in ["receipt", "source", "asset", "alternateManifest"] {
        let fixture = Fixture::new(document());
        let output = publish(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
        )
        .unwrap();
        let root = Path::new(&output.path);
        let path = match kind {
            "receipt" => root.join(RECEIPT),
            "source" => root.join(SOURCE),
            "asset" => {
                let target = fixture.read_target(&output.path);
                PathBuf::from(target["media"][0]["path"].as_str().unwrap())
            }
            "alternateManifest" => root.join("wolfcut.json"),
            _ => unreachable!(),
        };
        fs::write(path, b"tampered").unwrap();
        let before = files(root);
        code(
            read_back(&fixture.context(), &fixture.request),
            ImportErrorCode::ReceiptMismatch,
        );
        assert_eq!(files(root), before);
        assert_eq!(fixture.target_count(), 1);
    }
}

#[test]
fn legacy_manifest_name_and_flat_version_one_use_the_real_migration_reader() {
    let mut source = document();
    source["version"] = 1.into();
    source.as_object_mut().unwrap().remove("timelines");
    source.as_object_mut().unwrap().remove("activeTimelineId");
    let concat = source.as_object_mut().unwrap().remove("concat").unwrap();
    source["wolfcut"] = concat;
    assert!(concat_import::import(&source.to_string()).is_ok());
    let fixture = Fixture::named(source, "wolfcut.json");
    assert_eq!(
        inspect(&fixture.context()).unwrap().manifest_name,
        "wolfcut.json"
    );
    let output = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    assert!(Path::new(&output.path).join("wolfcut.json").is_file());
    assert!(!Path::new(&output.path).join("concat.json").exists());
    assert_eq!(
        read_back(&fixture.context(), &fixture.request)
            .unwrap()
            .unwrap()
            .path,
        output.path
    );
}

#[test]
fn future_duplicate_malformed_and_ambiguous_manifests_are_rejected() {
    let fixture = Fixture::new(document());
    let source_path = fixture.staging.join(&fixture.manifest_name);
    let mut future = document();
    future["version"] = 3.into();
    fs::write(&source_path, serde_json::to_vec(&future).unwrap()).unwrap();
    code(
        inspect(&fixture.context()),
        ImportErrorCode::UnsupportedDocument,
    );
    fs::write(&source_path, br#"{"name":"first","name":"second"}"#).unwrap();
    code(
        inspect(&fixture.context()),
        ImportErrorCode::MalformedManifest,
    );
    fs::write(&source_path, b"{broken").unwrap();
    code(
        inspect(&fixture.context()),
        ImportErrorCode::MalformedManifest,
    );
    fs::write(&source_path, &fixture.original).unwrap();
    fs::write(fixture.staging.join("wolfcut.json"), &fixture.original).unwrap();
    code(
        inspect(&fixture.context()),
        ImportErrorCode::AmbiguousManifest,
    );
    fixture.assert_no_outputs();
}

#[test]
fn empty_placeholder_media_is_not_a_missing_dependency_but_real_media_is() {
    let mut source = document();
    source["media"][0]["placeholder"] = true.into();
    source["media"][0]["path"] = "".into();
    let fixture = Fixture::new(source.clone());
    assert_eq!(fixture.request.bindings.len(), 2);
    let output = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    assert_eq!(fixture.read_target(&output.path)["media"][0]["path"], "");
    source["media"][0]["placeholder"] = false.into();
    fs::write(
        fixture.staging.join("concat.json"),
        serde_json::to_vec(&source).unwrap(),
    )
    .unwrap();
    code(inspect(&fixture.context()), ImportErrorCode::MissingBinding);
}

#[test]
fn duplicate_media_ids_are_rejected_before_dependency_resolution() {
    let fixture = Fixture::new(document());
    let mut source = document();
    let duplicate = source["media"][0].clone();
    source["media"].as_array_mut().unwrap().push(duplicate);
    fs::write(
        fixture.staging.join("concat.json"),
        serde_json::to_vec(&source).unwrap(),
    )
    .unwrap();
    code(
        inspect(&fixture.context()),
        ImportErrorCode::AmbiguousBinding,
    );
    fixture.assert_no_outputs();
}

#[test]
fn an_active_root_lock_prevents_a_second_writer() {
    let fixture = Fixture::new(document());
    let guard = crate::lock::ProjectLock::acquire(&fixture.projects, "test-import-holder").unwrap();
    code(
        publish(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
        ),
        ImportErrorCode::Busy,
    );
    assert_eq!(fixture.target_count(), 0);
    drop(guard);
    fixture.assert_no_outputs();
    assert_eq!(
        publish(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false)
        )
        .unwrap()
        .disposition,
        ImportDisposition::Published
    );
}

#[test]
fn cancel_after_temporary_manifest_sync_prevents_publication() {
    let fixture = Fixture::new(document());
    let stop = AtomicBool::new(false);
    let result = publish_with_hook(
        &fixture.context(),
        &fixture.request,
        &stop,
        |phase, target| {
            if phase == Phase::ManifestPrepared {
                assert!(target.join(".bkcut-import-manifest.tmp").is_file());
                assert!(!crate::projects::is_project(target));
                stop.store(true, Ordering::Release);
            }
            Ok(())
        },
    );
    code(result, ImportErrorCode::Cancelled);
    fixture.assert_no_outputs();
}

#[test]
fn owner_partial_write_and_sync_boundary_failure_clean_only_this_invocation() {
    for phase_to_fail in [Phase::OwnerPartWritten, Phase::OwnerWritten] {
        for add_foreign_file in [false, true] {
            let fixture = Fixture::new(document());
            let mut created = None;
            let result = publish_with_hook(
                &fixture.context(),
                &fixture.request,
                &AtomicBool::new(false),
                |phase, target| {
                    if phase == phase_to_fail {
                        created = Some(target.to_owned());
                        assert!(
                            !fs::read(target.join(".bkcut-import-owner"))
                                .unwrap()
                                .is_empty()
                        );
                        if add_foreign_file {
                            fs::write(target.join("foreign.txt"), b"keep").unwrap();
                        }
                        return Err(error(ImportErrorCode::IoBeforePublication));
                    }
                    Ok(())
                },
            );
            code(result, ImportErrorCode::IoBeforePublication);
            let created = created.unwrap();
            if add_foreign_file {
                assert_eq!(
                    files(&created),
                    BTreeMap::from([(PathBuf::from("foreign.txt"), b"keep".to_vec())])
                );
            } else {
                assert!(!created.exists());
                fixture.assert_no_outputs();
            }
        }
    }
}

#[test]
fn new_publication_requires_a_private_native_owner_token() {
    let fixture = Fixture::new(document());
    let without = ImportContext::new(
        fixture.staging.clone(),
        fixture.projects.clone(),
        Vec::new(),
    );
    code(
        publish(&without, &fixture.request, &AtomicBool::new(false)),
        ImportErrorCode::InvalidContext,
    );
    let invalid = without.with_owner_token("not-a-native-token".into());
    code(
        publish(&invalid, &fixture.request, &AtomicBool::new(false)),
        ImportErrorCode::InvalidContext,
    );
    fixture.assert_no_outputs();
}

#[test]
fn settings_only_project_uses_actual_host_creation_and_empty_reader_semantics() {
    let source_root = tempfile::tempdir().unwrap();
    let created = crate::projects::create(
        source_root.path().to_str().unwrap(),
        "empty-old-project",
        1920,
        1080,
        30,
        1,
        [0, 0, 0, 255],
    )
    .unwrap();
    let mut source = crate::projects::read_document(&created.path)
        .unwrap()
        .unwrap();
    source
        .as_object_mut()
        .unwrap()
        .remove(crate::project_identity::FIELD);
    assert!(crate::projects::is_settings_only(&source));
    let fixture = Fixture::new(source.clone());
    assert!(fixture.request.bindings.is_empty());
    let output = publish(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    let mut stored = fixture.read_target(&output.path);
    stored
        .as_object_mut()
        .unwrap()
        .remove(crate::project_identity::FIELD);
    assert_eq!(stored, source);
    assert_eq!(
        read_back(&fixture.context(), &fixture.request)
            .unwrap()
            .unwrap()
            .path,
        output.path
    );
}

/// A child process exits without unwinding, so real Drop cleanup is skipped.
#[test]
fn process_interruption_child() {
    let Ok(job_path) = std::env::var("BKCAT_IMPORT_TEST_JOB") else {
        return;
    };
    let job: Value = serde_json::from_slice(&fs::read(&job_path).unwrap()).unwrap();
    let context = ImportContext::new(
        PathBuf::from(job["staging"].as_str().unwrap()),
        PathBuf::from(job["projects"].as_str().unwrap()),
        Vec::new(),
    )
    .with_owner_token(job["ownerToken"].as_str().unwrap().to_owned());
    let request: ImportRequest = serde_json::from_value(job["request"].clone()).unwrap();
    let phase_name = std::env::var("BKCAT_IMPORT_TEST_PHASE").unwrap();
    let _ = publish_with_hook(
        &context,
        &request,
        &AtomicBool::new(false),
        |phase, target| {
            let should_exit = match phase_name.as_str() {
                "ownerPartial" => phase == Phase::OwnerPartWritten,
                "target" => phase == Phase::TargetCreated,
                "asset" | "partialAsset" => phase == Phase::AssetCopied(0),
                "manifest" => phase == Phase::ManifestPrepared,
                "published" => phase == Phase::ManifestPublished,
                _ => false,
            };
            if should_exit {
                if phase_name == "partialAsset" {
                    let entry = fs::read_dir(target.join("assets"))
                        .unwrap()
                        .next()
                        .unwrap()
                        .unwrap();
                    let file = fs::OpenOptions::new()
                        .write(true)
                        .open(entry.path())
                        .unwrap();
                    file.set_len(file.metadata().unwrap().len() / 2).unwrap();
                    file.sync_all().unwrap();
                }
                std::process::exit(73);
            }
            Ok(())
        },
    );
    panic!("child did not reach its requested transaction boundary");
}

fn interrupt(fixture: &Fixture, phase: &str) -> PathBuf {
    let job = fixture.directory.path().join("native-test-job.json");
    fs::write(
        &job,
        serde_json::to_vec(&json!({
            "staging": fixture.staging,
            "projects": fixture.projects,
            "ownerToken": fixture.owner_token,
            "request": fixture.request,
        }))
        .unwrap(),
    )
    .unwrap();
    let output = std::process::Command::new(std::env::current_exe().unwrap())
        .args([
            "--exact",
            "project_import_tests::process_interruption_child",
            "--nocapture",
        ])
        .env("BKCAT_IMPORT_TEST_JOB", &job)
        .env("BKCAT_IMPORT_TEST_PHASE", phase)
        .output()
        .unwrap();
    assert_eq!(
        output.status.code(),
        Some(73),
        "child failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let targets: Vec<_> = fs::read_dir(&fixture.projects)
        .unwrap()
        .map(|e| e.unwrap().path())
        .filter(|p| p.is_dir())
        .collect();
    assert_eq!(targets.len(), 1);
    targets[0].clone()
}

#[test]
fn fresh_context_recovers_proven_unpublished_files_after_process_exit() {
    use crate::project_import::{RecoveryDisposition, recover_unpublished};
    for phase in ["target", "asset", "partialAsset", "manifest"] {
        let fixture = Fixture::new(document());
        let before = files(&fixture.staging);
        let target = interrupt(&fixture, phase);
        assert!(!crate::projects::is_project(&target));
        code(
            read_back(&fixture.context(), &fixture.request),
            ImportErrorCode::ReceiptMismatch,
        );
        assert!(target.is_dir()); // Read-back has no cleanup side effect.
        let recovery = recover_unpublished(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
        )
        .unwrap();
        assert_eq!(recovery.disposition, RecoveryDisposition::Cleaned);
        assert_eq!(recovery.published, None);
        fixture.assert_no_outputs();
        let output = publish(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
        )
        .unwrap();
        assert_eq!(output.disposition, ImportDisposition::Published);
        assert_eq!(files(&fixture.staging), before);
        assert_eq!(fixture.target_count(), 1);
    }
}

#[test]
fn recovery_preserves_unproven_partial_owner_and_unknown_files() {
    use crate::project_import::recover_unpublished;
    for phase in ["ownerPartial", "target"] {
        let fixture = Fixture::new(document());
        let target = interrupt(&fixture, phase);
        if phase == "target" {
            fs::write(target.join("unknown.txt"), b"must retain").unwrap();
        }
        let before = files(&target);
        code(
            recover_unpublished(
                &fixture.context(),
                &fixture.request,
                &AtomicBool::new(false),
            ),
            ImportErrorCode::DestinationConflict,
        );
        assert_eq!(files(&target), before);
        assert_eq!(fixture.target_count(), 1);
    }
}

#[test]
fn recovery_rejects_wrong_job_token_and_nonprefix_artifacts() {
    use crate::project_import::recover_unpublished;
    let fixture = Fixture::new(document());
    let target = interrupt(&fixture, "asset");
    let before = files(&target);
    let wrong = ImportContext::new(
        fixture.staging.clone(),
        fixture.projects.clone(),
        Vec::new(),
    )
    .with_owner_token("a".repeat(64));
    code(
        recover_unpublished(&wrong, &fixture.request, &AtomicBool::new(false)),
        ImportErrorCode::DestinationConflict,
    );
    assert_eq!(files(&target), before);
    let asset = fs::read_dir(target.join("assets"))
        .unwrap()
        .next()
        .unwrap()
        .unwrap()
        .path();
    fs::write(asset, b"foreign data").unwrap();
    let changed = files(&target);
    code(
        recover_unpublished(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
        ),
        ImportErrorCode::DestinationConflict,
    );
    assert_eq!(files(&target), changed);
}

#[test]
fn recovery_returns_published_or_absent_without_deleting_complete_projects() {
    use crate::project_import::{RecoveryDisposition, recover_unpublished};
    let fixture = Fixture::new(document());
    assert_eq!(
        recover_unpublished(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false)
        )
        .unwrap()
        .disposition,
        RecoveryDisposition::Absent
    );
    let target = interrupt(&fixture, "published");
    let before = files(&target);
    let recovered = recover_unpublished(
        &fixture.context(),
        &fixture.request,
        &AtomicBool::new(false),
    )
    .unwrap();
    assert_eq!(recovered.disposition, RecoveryDisposition::Published);
    assert_eq!(
        recovered.published.unwrap().path,
        fs::canonicalize(target.clone()).unwrap().to_string_lossy()
    );
    assert_eq!(files(&target), before);
    fs::write(target.join("concat.json"), b"corrupt final manifest").unwrap();
    let corrupt = files(&target);
    code(
        recover_unpublished(
            &fixture.context(),
            &fixture.request,
            &AtomicBool::new(false),
        ),
        ImportErrorCode::ReceiptMismatch,
    );
    assert_eq!(files(&target), corrupt);
}

#[test]
fn native_pair_cannot_be_imported_as_a_settings_only_legacy_transfer() {
    let fixture = Fixture::new(document());
    let mut source = json!({"concat":"0.2.13","name":"Native","video":{"width":640,"height":360,"rateNum":30,"rateDen":1},"bkCutNativeDocument":1});
    fs::write(
        fixture.staging.join("concat.json"),
        serde_json::to_vec(&source).unwrap(),
    )
    .unwrap();
    code(
        inspect(&fixture.context()),
        ImportErrorCode::UnsupportedDocument,
    );
    source
        .as_object_mut()
        .unwrap()
        .remove("bkCutNativeDocument");
    fs::write(
        fixture.staging.join("concat.json"),
        serde_json::to_vec(&source).unwrap(),
    )
    .unwrap();
    fs::write(fixture.staging.join("project.concat"), b"native companion").unwrap();
    code(
        inspect(&fixture.context()),
        ImportErrorCode::UnsupportedDocument,
    );
    fixture.assert_no_outputs();
}

#[test]
fn malformed_media_kind_cannot_authorize_a_default_native_video_binding() {
    let fixture = Fixture::new(document());
    let mut source = document();
    source["media"][0]["kind"] = json!({"unknown":true});
    fs::write(
        fixture.staging.join("concat.json"),
        serde_json::to_vec(&source).unwrap(),
    )
    .unwrap();
    code(
        inspect(&fixture.context()),
        ImportErrorCode::UnsupportedDocument,
    );
    fixture.assert_no_outputs();
}

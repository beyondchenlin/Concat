// SPDX-License-Identifier: AGPL-3.0-or-later
//! Recoverable publication of the native document and its project manifest.
//!
//! The caller holds the current native project lock AND the per-project
//! ordered-save mutex throughout. This module has no authority to open a
//! different project. The prepared journal records the directory object and
//! exact old/new bytes; recovery refuses a changed target or damaged journal.
//! The native document stays the only edit model. The manifest is metadata.
//! No success receipt is returned before both files have been read back.

use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use super::directory_identity::Directory;
use crate::project_identity;

const DOCUMENT: &str = "project.concat";
const JOURNAL: &str = "bkcut-save.pending.json";
static TEMP: AtomicU64 = AtomicU64::new(1);

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Pair {
    manifest: String,
    document: Option<String>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Intent {
    version: u32,
    directory: String,
    canonical_root: PathBuf,
    manifest_name: String,
    identity: String,
    writer: String,
    ticket: u64,
    before: Pair,
    after: Pair,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Envelope {
    checksum: String,
    body: Intent,
}

/// The completed transaction's ordering information. The enclosing project
/// writer uses it to reconcile its in-process save ticket, not as permission.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Completed {
    pub(super) writer: String,
    pub(super) ticket: u64,
}

fn digest(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}

fn ordinary_directory(root: &Path) -> Result<Directory, String> {
    let metadata = fs::symlink_metadata(root).map_err(|error| error.to_string())?;
    if !metadata.is_dir() || project_identity::redirected(&metadata) {
        return Err("Save root is not an ordinary project directory.".into());
    }
    Directory::open(root)
}

fn ordinary_bytes(path: &Path) -> Result<Option<Vec<u8>>, String> {
    match fs::symlink_metadata(path) {
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Ok(metadata) if metadata.is_file() && !project_identity::redirected(&metadata) => {
            fs::read(path)
                .map(Some)
                .map_err(|error| format!("{}: {error}", path.display()))
        }
        Ok(_) => Err(format!(
            "Refusing a redirected or non-regular file: {}",
            path.display()
        )),
        Err(error) => Err(format!("{}: {error}", path.display())),
    }
}

fn text_at(path: &Path) -> Result<Option<String>, String> {
    ordinary_bytes(path)?
        .map(|bytes| {
            String::from_utf8(bytes).map_err(|_| format!("{} is not UTF-8", path.display()))
        })
        .transpose()
}

fn manifest_name(path: &Path) -> Result<String, String> {
    let name = path
        .file_name()
        .and_then(|s| s.to_str())
        .ok_or("Invalid manifest name.")?;
    if !matches!(name, "concat.json" | "wolfcut.json") {
        return Err("Unexpected project manifest name.".into());
    }
    Ok(name.to_owned())
}

fn current(root: &Path, name: &str) -> Result<Pair, String> {
    if !matches!(name, "concat.json" | "wolfcut.json") {
        return Err("Invalid manifest name.".into());
    }
    // Two manifest names make ownership ambiguous; never choose a fallback.
    let other = if name == "concat.json" {
        "wolfcut.json"
    } else {
        "concat.json"
    };
    if ordinary_bytes(&root.join(other))?.is_some() {
        return Err("Project contains two competing manifests.".into());
    }
    Ok(Pair {
        manifest: text_at(&root.join(name))?.ok_or("The original project manifest is missing.")?,
        document: text_at(&root.join(DOCUMENT))?,
    })
}

fn validate_identity(pair: &Pair, identity: &str, required: bool) -> Result<(), String> {
    let manifest: serde_json::Value = serde_json::from_str(&pair.manifest)
        .map_err(|_| "Unreadable project manifest.".to_owned())?;
    let value = project_identity::from_document(&manifest)?;
    match value.as_deref() {
        Some(id) if id == identity => {}
        None if !required => {}
        _ => return Err("Manifest identity does not match the captured project.".into()),
    }
    if required {
        // The new manifest is settings only; native edit state lives in the
        // single native document. Never publish the old writable edit form.
        let object = manifest.as_object().ok_or("Invalid manifest.")?;
        if ["timelines", "tracks", "clips", "media"]
            .iter()
            .any(|field| object.contains_key(*field))
        {
            return Err("A native manifest cannot carry a second edit model.".into());
        }
        if object.get("name").and_then(|v| v.as_str()).is_none()
            || object.get("video").and_then(|v| v.as_object()).is_none()
        {
            return Err("Native manifest is missing its settings.".into());
        }
    }
    if let Some(doc) = &pair.document {
        let opened = concat_doc::file::read(doc.as_bytes())
            .map_err(|error| format!("Native project cannot be read: {error}"))?;
        // For this migration do not silently discard repairs or unreadable
        // data. A later, explicit recovery flow can resolve such notes.
        if !opened.notes.is_empty() && concat_doc::file::write(&opened.document) != *doc {
            return Err("Native document requires explicit recovery before saving.".into());
        }
        match project_identity::from_native(opened.document.tables())?.as_deref() {
            Some(id) if id == identity => {}
            None if !required => {}
            _ => {
                return Err("Native document identity does not match the captured project.".into());
            }
        }
    } else if required {
        return Err("Native document is missing from the save intent.".into());
    }
    Ok(())
}

fn flush_directory(root: &Path) -> Result<(), String> {
    #[cfg(unix)]
    {
        File::open(root)
            .and_then(|file| file.sync_all())
            .map_err(|error| error.to_string())?;
    }
    // On Windows, file contents are explicitly flushed; the filesystem
    // journals directory renames. Hardware power-loss acceptance is separate.
    #[cfg(not(unix))]
    let _ = root;
    Ok(())
}

fn atomic_write(root: &Path, target: &Path, bytes: &[u8]) -> Result<(), String> {
    let mut temp = None;
    for _ in 0..32 {
        let nonce = TEMP.fetch_add(1, Ordering::Relaxed);
        let path = root.join(format!("bkcut-pair-stage.{}.{}", std::process::id(), nonce));
        match OpenOptions::new().write(true).create_new(true).open(&path) {
            Ok(file) => {
                temp = Some((path, file));
                break;
            }
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => {}
            Err(error) => return Err(error.to_string()),
        }
    }
    let (path, mut file) = temp.ok_or("Could not reserve a unique save staging file.")?;
    let result = (|| -> Result<(), String> {
        file.write_all(bytes)
            .and_then(|()| file.sync_all())
            .map_err(|error| error.to_string())?;
        drop(file);
        if ordinary_bytes(&path)?.as_deref() != Some(bytes) {
            return Err("Staged bytes failed verification.".into());
        }
        // Refuse an existing redirected target instead of following it.
        ordinary_bytes(target)?;
        fs::rename(&path, target).map_err(|error| format!("{}: {error}", target.display()))?;
        flush_directory(root)?;
        if ordinary_bytes(target)?.as_deref() != Some(bytes) {
            return Err("Published bytes failed verification.".into());
        }
        Ok(())
    })();
    // Only this transaction's reserved staging file; the journal and old
    // document are never discarded on error.
    if path.exists() {
        let _ = fs::remove_file(&path);
    }
    result
}

fn verify_root(root: &Path, intent: &Intent) -> Result<(), String> {
    if intent.version != 1
        || !project_identity::valid(&intent.identity)
        || !project_identity::valid(&intent.writer)
        || intent.ticket == 0
        || !matches!(
            intent.manifest_name.as_str(),
            "concat.json" | "wolfcut.json"
        )
    {
        return Err("Unknown or invalid paired-save intent.".into());
    }
    let directory = ordinary_directory(root)?;
    if directory.persisted_identity() != intent.directory
        || fs::canonicalize(root).map_err(|error| error.to_string())? != intent.canonical_root
    {
        return Err("The project directory was moved or replaced; recovery refused.".into());
    }
    Ok(())
}

fn load(root: &Path) -> Result<Option<Intent>, String> {
    let Some(bytes) = ordinary_bytes(&root.join(JOURNAL))? else {
        return Ok(None);
    };
    let envelope: Envelope =
        serde_json::from_slice(&bytes).map_err(|_| "Damaged paired-save journal.".to_owned())?;
    let body = serde_json::to_vec(&envelope.body).map_err(|error| error.to_string())?;
    if digest(&body) != envelope.checksum {
        return Err("Paired-save journal checksum mismatch.".into());
    }
    verify_root(root, &envelope.body)?;
    validate_identity(&envelope.body.before, &envelope.body.identity, false)?;
    validate_identity(&envelope.body.after, &envelope.body.identity, true)?;
    Ok(Some(envelope.body))
}

fn checked_current(root: &Path, intent: &Intent) -> Result<Pair, String> {
    verify_root(root, intent)?;
    let actual = current(root, &intent.manifest_name)?;
    if (actual.manifest != intent.before.manifest && actual.manifest != intent.after.manifest)
        || (actual.document != intent.before.document && actual.document != intent.after.document)
    {
        return Err(
            "Project changed outside the recorded save; no recovery writes performed.".into(),
        );
    }
    Ok(actual)
}

// Old upstream waiting saves do not carry this paired transaction. Never
// auto-adopt, overwrite, or remove them while pairing the native document.
fn no_unowned_waiting(root: &Path, name: &str) -> Result<(), String> {
    for file in [format!("{DOCUMENT}.new"), format!("{name}.new")] {
        if ordinary_bytes(&root.join(file))?.is_some() {
            return Err("A previous unpaired save requires explicit recovery.".into());
        }
    }
    Ok(())
}

fn prepare(
    root: &Path,
    manifest: &Path,
    expected_manifest: &str,
    expected_document: Option<&str>,
    new_manifest: String,
    new_document: String,
    identity: &str,
    writer: &str,
    ticket: u64,
) -> Result<Intent, String> {
    let directory = ordinary_directory(root)?;
    let name = manifest_name(manifest)?;
    if manifest.parent() != Some(root) {
        return Err("Manifest is outside the native project root.".into());
    }
    if ordinary_bytes(&root.join(JOURNAL))?.is_some() {
        return Err("Previous paired save must be recovered first.".into());
    }
    no_unowned_waiting(root, &name)?;
    let before = current(root, &name)?;
    if before.manifest != expected_manifest || before.document.as_deref() != expected_document {
        return Err("Project changed after native save authority was checked.".into());
    }
    let after = Pair {
        manifest: new_manifest,
        document: Some(new_document),
    };
    validate_identity(&before, identity, false)?;
    validate_identity(&after, identity, true)?;
    let intent = Intent {
        version: 1,
        directory: directory.persisted_identity(),
        canonical_root: fs::canonicalize(root).map_err(|error| error.to_string())?,
        manifest_name: name,
        identity: identity.to_owned(),
        writer: writer.to_owned(),
        ticket,
        before,
        after,
    };
    verify_root(root, &intent)?;
    // Validate the existing backup targets too. Refuse before creating an
    // intent if a backup is not an ordinary file.
    ordinary_bytes(&root.join(format!("{DOCUMENT}.prev")))?;
    ordinary_bytes(&root.join(format!("{}.prev", intent.manifest_name)))?;
    let body = serde_json::to_vec(&intent).map_err(|error| error.to_string())?;
    let envelope = Envelope {
        checksum: digest(&body),
        body: intent.clone(),
    };
    let encoded = serde_json::to_vec(&envelope).map_err(|error| error.to_string())?;
    atomic_write(root, &root.join(JOURNAL), &encoded)?;
    let actual = load(root)?.ok_or("The durable save journal disappeared.")?;
    if serde_json::to_vec(&actual).map_err(|error| error.to_string())?
        != serde_json::to_vec(&intent).map_err(|error| error.to_string())?
    {
        return Err("The durable journal failed verification.".into());
    }
    Ok(intent)
}

fn complete(
    root: &Path,
    intent: &Intent,
    mut step: impl FnMut(&str) -> Result<(), String>,
) -> Result<Completed, String> {
    no_unowned_waiting(root, &intent.manifest_name)?;
    checked_current(root, intent)?;
    // Every recovery step is idempotent. Preserve the exact old bytes
    // before either replacement, including a legacy manifest.
    if let Some(before) = &intent.before.document {
        let backup = root.join(format!("{DOCUMENT}.prev"));
        if text_at(&backup)?.as_ref() != Some(before) {
            atomic_write(root, &backup, before.as_bytes())?;
        }
    }
    let backup = root.join(format!("{}.prev", intent.manifest_name));
    if text_at(&backup)?.as_ref() != Some(&intent.before.manifest) {
        atomic_write(root, &backup, intent.before.manifest.as_bytes())?;
    }
    step("backups")?;
    let actual = checked_current(root, intent)?;
    if actual.document != intent.after.document {
        atomic_write(
            root,
            &root.join(DOCUMENT),
            intent.after.document.as_ref().unwrap().as_bytes(),
        )?;
    }
    step("document")?;
    let actual = checked_current(root, intent)?;
    if actual.manifest != intent.after.manifest {
        atomic_write(
            root,
            &root.join(&intent.manifest_name),
            intent.after.manifest.as_bytes(),
        )?;
    }
    step("manifest")?;
    if checked_current(root, intent)? != intent.after {
        return Err("Paired save is not wholly published.".into());
    }
    step("verified")?;
    // Re-read the same journal before retiring it; no foreign intent is removed.
    let persisted = load(root)?.ok_or("Paired save journal disappeared.")?;
    if serde_json::to_vec(&persisted).map_err(|error| error.to_string())?
        != serde_json::to_vec(intent).map_err(|error| error.to_string())?
    {
        return Err("Save journal changed during publication.".into());
    }
    fs::remove_file(root.join(JOURNAL)).map_err(|error| error.to_string())?;
    flush_directory(root)?;
    Ok(Completed {
        writer: intent.writer.clone(),
        ticket: intent.ticket,
    })
}

/// Publish a pair captured by the owning session. Both expected files are
/// checked against the actual disk before the first write. Recovery must be
/// called separately on open before a new write is allowed.
#[allow(clippy::too_many_arguments)]
pub(super) fn write(
    root: &Path,
    manifest: &Path,
    expected_manifest: &str,
    expected_document: Option<&str>,
    new_manifest: String,
    new_document: String,
    identity: &str,
    writer: &str,
    ticket: u64,
) -> Result<Completed, String> {
    let intent = prepare(
        root,
        manifest,
        expected_manifest,
        expected_document,
        new_manifest,
        new_document,
        identity,
        writer,
        ticket,
    )?;
    complete(root, &intent, |_| Ok(()))
}

/// Recover only a verified journal in the same directory and with the same
/// exact old/new files. The owning project/session has checked its lock.
pub(super) fn recover(root: &Path) -> Result<Option<Completed>, String> {
    let Some(intent) = load(root)? else {
        return Ok(None);
    };
    complete(root, &intent, |_| Ok(())).map(Some)
}

/// Keep the exact bytes captured by the native open before it writes.
pub(super) fn keep_opened(root: &Path, bytes: &[u8]) -> Result<(), String> {
    ordinary_directory(root)?;
    atomic_write(root, &root.join("project.opened.concat"), bytes)
}

/// Read the current native file without adopting an unpaired waiting save.
pub(super) fn read_native(root: &Path) -> Result<Option<Vec<u8>>, String> {
    if ordinary_bytes(&root.join(format!("{DOCUMENT}.new")))?.is_some() {
        return Err("Unpaired waiting native save requires explicit recovery.".into());
    }
    ordinary_bytes(&root.join(DOCUMENT))
}

/// Read-only indication: a damaged or redirected journal is an error, not
/// permission to proceed with an ordinary single-file save.
pub(super) fn pending(root: &Path) -> Result<bool, String> {
    Ok(ordinary_bytes(&root.join(JOURNAL))?.is_some())
}

#[cfg(test)]
mod tests {
    use super::*;
    use concat_doc::commands::{self, Command};
    use concat_doc::model::Model;
    use concat_doc::{Document, Origin};

    const ID: &str = "bkcat-project:0123456789abcdef0123456789abcdef";
    const OTHER: &str = "bkcat-project:11111111111111111111111111111111";
    const WRITER: &str = "bkcat-project:22222222222222222222222222222222";

    fn manifest(name: &str, id: &str) -> String {
        serde_json::json!({"concat":"0.2.13","name":name,"video":{"width":1920,"height":1080,"rateNum":30,"rateDen":1},
            "bkCatProjectId":id}).to_string()
    }
    fn document(id: &str, tracks: bool) -> String {
        let d = Document::<Model>::new();
        let (d, _) = commands::made(&d, &Command::AddTimeline).unwrap();
        let d = if tracks {
            commands::made(&d, &Command::AddTrack { bottom: false })
                .unwrap()
                .0
        } else {
            d
        };
        let d = project_identity::bind_native(d, id).unwrap();
        concat_doc::file::write(&d)
    }
    struct Fixture {
        root: tempfile::TempDir,
        before: Pair,
        after: Pair,
    }
    impl Fixture {
        fn new(existing: bool) -> Self {
            let root = tempfile::tempdir().unwrap();
            let before = Pair {
                manifest: manifest("old", ID),
                document: existing.then(|| document(ID, false)),
            };
            let after = Pair {
                manifest: manifest("new", ID),
                document: Some(document(ID, true)),
            };
            fs::write(root.path().join("concat.json"), before.manifest.as_bytes()).unwrap();
            if let Some(doc) = &before.document {
                fs::write(root.path().join(DOCUMENT), doc).unwrap();
            }
            Self {
                root,
                before,
                after,
            }
        }
        fn prepare(&self) -> Intent {
            prepare(
                self.root.path(),
                &self.root.path().join("concat.json"),
                &self.before.manifest,
                self.before.document.as_deref(),
                self.after.manifest.clone(),
                self.after.document.clone().unwrap(),
                ID,
                WRITER,
                7,
            )
            .unwrap()
        }
        fn assert_after(&self) {
            assert_eq!(
                current(self.root.path(), "concat.json").unwrap(),
                self.after
            );
            assert!(!pending(self.root.path()).unwrap());
            assert_eq!(
                text_at(&self.root.path().join("concat.json.prev"))
                    .unwrap()
                    .as_deref(),
                Some(self.before.manifest.as_str())
            );
            assert_eq!(
                text_at(&self.root.path().join("project.concat.prev")).unwrap(),
                self.before.document
            );
        }
    }
    #[test]
    fn first_and_subsequent_native_pair_save_preserve_exact_bytes() {
        for existing in [false, true] {
            let f = Fixture::new(existing);
            let done = write(
                f.root.path(),
                &f.root.path().join("concat.json"),
                &f.before.manifest,
                f.before.document.as_deref(),
                f.after.manifest.clone(),
                f.after.document.clone().unwrap(),
                ID,
                WRITER,
                7,
            )
            .unwrap();
            assert_eq!(
                done,
                Completed {
                    writer: WRITER.into(),
                    ticket: 7
                }
            );
            f.assert_after();
            assert!(recover(f.root.path()).unwrap().is_none());
        }
    }
    #[test]
    fn every_publication_boundary_recovers_the_same_complete_pair() {
        for stopped in ["prepared", "backups", "document", "manifest", "verified"] {
            let f = Fixture::new(true);
            let intent = f.prepare();
            if stopped != "prepared" {
                assert!(
                    complete(f.root.path(), &intent, |step| if step == stopped {
                        Err("simulated process interruption".into())
                    } else {
                        Ok(())
                    })
                    .is_err()
                );
            }
            assert!(pending(f.root.path()).unwrap());
            let done = recover(f.root.path()).unwrap().unwrap();
            assert_eq!(done.ticket, 7);
            f.assert_after();
        }
    }
    #[test]
    fn invalid_or_replaced_source_is_refused_before_a_journal_is_written() {
        let f = Fixture::new(true);
        let root = f.root.path();
        assert!(
            write(
                root,
                &root.join("concat.json"),
                "not the manifest",
                f.before.document.as_deref(),
                f.after.manifest.clone(),
                f.after.document.clone().unwrap(),
                ID,
                WRITER,
                7
            )
            .is_err()
        );
        assert!(
            write(
                root,
                &root.join("concat.json"),
                &f.before.manifest,
                f.before.document.as_deref(),
                f.after.manifest.clone(),
                document(OTHER, true),
                ID,
                WRITER,
                7
            )
            .is_err()
        );
        assert_eq!(current(root, "concat.json").unwrap(), f.before);
        assert!(!pending(root).unwrap());
    }
    #[test]
    fn external_edit_after_interrupted_save_never_gets_overwritten() {
        let f = Fixture::new(true);
        let intent = f.prepare();
        assert!(
            complete(f.root.path(), &intent, |step| if step == "document" {
                Err("stop".into())
            } else {
                Ok(())
            })
            .is_err()
        );
        let root = f.root.path();
        let replacement = manifest("external", OTHER);
        fs::write(root.join("concat.json"), &replacement).unwrap();
        let before = current(root, "concat.json").unwrap();
        assert!(recover(root).is_err());
        assert_eq!(current(root, "concat.json").unwrap(), before);
        assert!(pending(root).unwrap());
    }
    #[test]
    fn corrupted_journal_and_unpaired_waiting_file_are_never_discarded() {
        let f = Fixture::new(true);
        let root = f.root.path();
        f.prepare();
        let mut envelope: serde_json::Value =
            serde_json::from_slice(&fs::read(root.join(JOURNAL)).unwrap()).unwrap();
        envelope["body"]["ticket"] = serde_json::json!(99);
        fs::write(root.join(JOURNAL), serde_json::to_vec(&envelope).unwrap()).unwrap();
        assert!(recover(root).is_err());
        assert_eq!(current(root, "concat.json").unwrap(), f.before);
        assert!(pending(root).unwrap());
        let f = Fixture::new(true);
        let root = f.root.path();
        fs::write(
            root.join("project.concat.new"),
            f.after.document.as_ref().unwrap(),
        )
        .unwrap();
        assert!(
            write(
                root,
                &root.join("concat.json"),
                &f.before.manifest,
                f.before.document.as_deref(),
                f.after.manifest.clone(),
                f.after.document.clone().unwrap(),
                ID,
                WRITER,
                7
            )
            .is_err()
        );
        assert!(!pending(root).unwrap());
        assert!(root.join("project.concat.new").exists());
    }
    #[test]
    fn copied_journal_cannot_bind_to_another_directory() {
        let f = Fixture::new(true);
        f.prepare();
        let other = Fixture::new(true);
        fs::copy(f.root.path().join(JOURNAL), other.root.path().join(JOURNAL)).unwrap();
        assert!(recover(other.root.path()).is_err());
        assert_eq!(
            current(other.root.path(), "concat.json").unwrap(),
            other.before
        );
    }
    #[test]
    fn ambiguous_manifest_and_nonregular_backup_targets_refuse_before_writes() {
        let f = Fixture::new(true);
        let root = f.root.path();
        fs::write(root.join("wolfcut.json"), &f.before.manifest).unwrap();
        assert!(
            write(
                root,
                &root.join("concat.json"),
                &f.before.manifest,
                f.before.document.as_deref(),
                f.after.manifest.clone(),
                f.after.document.clone().unwrap(),
                ID,
                WRITER,
                7
            )
            .is_err()
        );
        assert!(!pending(root).unwrap());
        fs::remove_file(root.join("wolfcut.json")).unwrap();
        fs::create_dir(root.join("project.concat.prev")).unwrap();
        assert!(
            write(
                root,
                &root.join("concat.json"),
                &f.before.manifest,
                f.before.document.as_deref(),
                f.after.manifest.clone(),
                f.after.document.clone().unwrap(),
                ID,
                WRITER,
                7
            )
            .is_err()
        );
        assert!(!pending(root).unwrap());
    }
    #[test]
    fn native_identity_survives_serialization_and_refuses_rebinding() {
        let (d, _) = commands::made(&Document::<Model>::new(), &Command::AddTimeline).unwrap();
        let d = project_identity::bind_native(d, ID).unwrap();
        let reopened = concat_doc::file::read(concat_doc::file::write(&d).as_bytes()).unwrap();
        assert_eq!(
            project_identity::from_native(reopened.document.tables())
                .unwrap()
                .as_deref(),
            Some(ID)
        );
        assert!(project_identity::bind_native(reopened.document, OTHER).is_err());
        // Valid edits never alter the host-owned identity.
        let (d, _) = commands::made(&d, &Command::AddTrack { bottom: false }).unwrap();
        assert_eq!(
            project_identity::from_native(d.tables())
                .unwrap()
                .as_deref(),
            Some(ID)
        );
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
//! A complete saved-project copy with its own identity before publication.

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};

use serde_json::Value;
use sha2::{Digest, Sha256};

use super::{ProjectInfo, folder_name};
use crate::project_identity;

const STAGE_PREFIX: &str = ".bkcut-project-copy-";

#[derive(Clone, Debug, PartialEq, Eq)]
enum Entry {
    Directory,
    File { bytes: u64, digest: [u8; 32] },
}

type Snapshot = BTreeMap<PathBuf, Entry>;

/// Duplicate the saved project beside itself, without opening or saving the
/// source. Native callers reject their in-process open sessions first. The
/// host also refuses a live project lock and checks the complete source
/// contents before and after copying; a changing source is never published.
///
/// All ordinary project files and opaque document fields are retained. Only
/// the new name, persistent identity and explicit draft-retention state differ.
/// Media references are kept exactly as stored. Runtime lock/reuse markers are
/// not transferred. External referenced files are not moved or rewritten.
pub fn duplicate(path: &str, name: &str) -> Result<ProjectInfo, String> {
    duplicate_with_hook(path, name, |_| Ok(()))
}

fn duplicate_with_hook(
    path: &str,
    name: &str,
    before_check: impl FnOnce(&Path) -> Result<(), String>,
) -> Result<ProjectInfo, String> {
    let name = name.trim();
    if name.is_empty() {
        return Err("a project copy needs a name".into());
    }
    let source = checked_source(Path::new(path))?;
    let parent = source.parent().ok_or("cannot copy a filesystem root")?;
    let destination = parent.join(folder_name(name));
    match fs::symlink_metadata(&destination) {
        Ok(_) => return Err(format!("{} already exists", destination.display())),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(at(&destination, error)),
    }
    ensure_idle(&source)?;
    let original = snapshot(&source)?;
    let manifest = super::manifest_path(&source);
    let manifest_name = manifest
        .strip_prefix(&source)
        .map_err(|_| "the project manifest is outside its folder")?;
    let expected = original
        .get(manifest_name)
        .ok_or("the project has no manifest")?;
    let bytes = read_manifest(&manifest, expected)?;
    let mut document: Value = serde_json::from_slice(&bytes)
        .map_err(|error| format!("{} is not a supported project: {error}", manifest.display()))?;
    // Missing identity is a legacy project; malformed identity is refused.
    // Neither case gives this operation permission to alter the source.
    let source_identity = project_identity::from_document(&document)?;
    let (captured, source_pair) = super::read_for_session(&source.to_string_lossy())?;
    if source_pair.stored_bytes() != Some(bytes.as_slice()) || captured.as_ref() != Some(&document)
    {
        return Err("Source manifest changed during copy.".into());
    }
    super::describe_manifest(&source.to_string_lossy(), &document)?;
    let native = source_pair.native_bytes().map(|b| b.to_vec());
    let original_doc = if let Some(raw) = native.as_deref() {
        if !super::is_settings_only(&document) {
            return Err("Source has two edit models.".into());
        }
        let opened = concat_doc::file::read(raw).map_err(|e| e.to_string())?;
        if !opened.notes.is_empty()
            || project_identity::from_native(opened.document.tables())? != source_identity
        {
            return Err("Source native document requires explicit recovery.".into());
        }
        Some(opened.document)
    } else {
        if !super::is_settings_only(&document) {
            let mut value = document.clone();
            if value.get("version").is_none() {
                value["version"] = 1.into();
            }
            if !matches!(value.get("version").and_then(Value::as_u64), Some(1 | 2)) {
                return Err("Unsupported legacy project.".into());
            }
            concat_import::import(&value.to_string()).map_err(|e| e.to_string())?;
        }
        None
    };
    let identity = project_identity::new()?;
    if source_identity.as_deref() == Some(identity.as_str()) {
        return Err("could not generate a distinct project identity".into());
    }
    document["name"] = name.into();
    document[project_identity::FIELD] = identity.clone().into();
    let native_encoded = original_doc
        .map(|doc| {
            let doc = project_identity::without_native_identity(doc)?;
            let doc = project_identity::bind_native(doc, &identity)?;
            let encoded = concat_doc::file::write(&doc).into_bytes();
            let opened = concat_doc::file::read(&encoded).map_err(|e| e.to_string())?;
            if !opened.notes.is_empty() || !opened.document.same_content(&doc) {
                return Err("Native copy failed round-trip.".into());
            }
            Ok::<_, String>(encoded)
        })
        .transpose()?;
    if native_encoded.is_some() {
        document[super::NATIVE_FIELD] = 1.into();
    }
    if let Some(draft) = document.get_mut(super::drafts::DRAFT_FIELD) {
        if draft.get("version").and_then(Value::as_u64) == Some(1) {
            // Copy is an explicit keep action, including an otherwise empty
            // draft whose source is retained only by independent writing.
            draft["retained"] = true.into();
        }
    }
    let encoded = serde_json::to_vec_pretty(&document).map_err(|error| error.to_string())?;

    // A private wrapper remains owned even after its completed child moves.
    // A failed copy can remove only this wrapper, never a competing target.
    let stage = tempfile::Builder::new()
        .prefix(STAGE_PREFIX)
        .tempdir_in(parent)
        .map_err(|error| at(parent, error))?;
    let prepared = stage.path().join("project");
    fs::create_dir(&prepared).map_err(|error| at(&prepared, error))?;
    for (relative, entry) in &original {
        let target = prepared.join(relative);
        match entry {
            Entry::Directory => fs::create_dir(&target).map_err(|error| at(&target, error))?,
            Entry::File { .. }
                if relative == manifest_name
                    || (native_encoded.is_some() && relative == Path::new("project.concat")) => {}
            Entry::File { .. } => copy_file(&source.join(relative), &target, entry)?,
        }
    }
    let target_manifest = prepared.join(manifest_name);
    let mut output = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&target_manifest)
        .map_err(|error| at(&target_manifest, error))?;
    output
        .write_all(&encoded)
        .and_then(|()| output.sync_all())
        .map_err(|error| at(&target_manifest, error))?;
    drop(output);
    if let Some(bytes) = native_encoded.as_ref() {
        super::publication::write_new(&prepared.join("project.concat"), bytes)?;
    }
    // Settings and the complete document have both been validated while the
    // target is private. Nothing after publication needs to open a session.
    let mut info = super::open(&prepared.to_string_lossy())?;
    verify_copy(
        &prepared,
        manifest_name,
        &encoded,
        native_encoded.as_deref(),
        &original,
    )?;
    before_check(&prepared)?;
    ensure_idle(&source)?;
    if checked_source(Path::new(path))? != source || snapshot(&source)? != original {
        return Err("the source project changed while it was being copied".into());
    }
    ensure_idle(&source)?;
    sync_directories(&prepared, &original)?;
    crate::templates::publish_directory(&prepared, &destination)
        .map_err(|error| at(&destination, error))?;
    info.path = destination.to_string_lossy().into_owned();
    Ok(info)
}

fn at(path: &Path, error: impl std::fmt::Display) -> String {
    format!("{}: {error}", path.display())
}

fn ensure_idle(source: &Path) -> Result<(), String> {
    crate::lock::ProjectLock::ensure_unheld(source).map_err(|error| error.to_string())
}

fn checked_source(path: &Path) -> Result<PathBuf, String> {
    if path
        .components()
        .any(|part| matches!(part, Component::ParentDir))
    {
        return Err("a project path cannot traverse parent directories".into());
    }
    let absolute = std::path::absolute(path).map_err(|error| at(path, error))?;
    for ancestor in absolute.ancestors() {
        let metadata = fs::symlink_metadata(ancestor).map_err(|error| at(ancestor, error))?;
        if !metadata.is_dir() || project_identity::redirected(&metadata) {
            return Err("project directories must be ordinary directories, without links".into());
        }
    }
    fs::canonicalize(&absolute).map_err(|error| at(path, error))
}

fn runtime_marker(relative: &Path) -> bool {
    relative.components().count() == 1
        && matches!(
            relative.to_str(),
            Some(crate::lock::FILE | ".bkcut-unopened-draft" | ".bkcut-draft-keep")
        )
}

fn snapshot(root: &Path) -> Result<Snapshot, String> {
    fn walk(root: &Path, relative: &Path, entries: &mut Snapshot) -> Result<(), String> {
        let directory = root.join(relative);
        let metadata = fs::symlink_metadata(&directory).map_err(|error| at(&directory, error))?;
        if !metadata.is_dir() || project_identity::redirected(&metadata) {
            return Err("project directories cannot be links".into());
        }
        for child in fs::read_dir(&directory).map_err(|error| at(&directory, error))? {
            let child = child.map_err(|error| at(&directory, error))?;
            let relative = relative.join(child.file_name());
            if runtime_marker(&relative) {
                continue;
            }
            let path = root.join(&relative);
            let metadata = fs::symlink_metadata(&path).map_err(|error| at(&path, error))?;
            if project_identity::redirected(&metadata) {
                return Err("project copies cannot include links or junctions".into());
            }
            if metadata.is_dir() {
                entries.insert(relative.clone(), Entry::Directory);
                walk(root, &relative, entries)?;
            } else if metadata.is_file() {
                entries.insert(relative, fingerprint(&path, None)?);
            } else {
                return Err("project copies require ordinary files and directories".into());
            }
        }
        Ok(())
    }
    let mut entries = Snapshot::new();
    walk(root, Path::new(""), &mut entries)?;
    Ok(entries)
}

fn open_regular(path: &Path) -> Result<File, String> {
    let before = fs::symlink_metadata(path).map_err(|error| at(path, error))?;
    if !before.is_file() || project_identity::redirected(&before) {
        return Err("a project copy encountered a non-ordinary file".into());
    }
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW);
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        options.custom_flags(windows_sys::Win32::Storage::FileSystem::FILE_FLAG_OPEN_REPARSE_POINT);
    }
    let file = options.open(path).map_err(|error| at(path, error))?;
    let held = file.metadata().map_err(|error| at(path, error))?;
    if !held.is_file() || project_identity::redirected(&held) {
        return Err("a project file changed while it was being opened".into());
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if held.dev() != before.dev() || held.ino() != before.ino() {
            return Err("a project file was replaced while it was being opened".into());
        }
    }
    Ok(file)
}

/// A bounded streaming read also detects a growing/truncated source. No media
/// file is loaded wholly into memory, and copied bytes are hashed as written.
fn fingerprint(path: &Path, mut output: Option<&mut File>) -> Result<Entry, String> {
    let file = open_regular(path)?;
    let length = file.metadata().map_err(|error| at(path, error))?.len();
    let mut reader = file.take(length.saturating_add(1));
    let mut bytes = 0_u64;
    let mut digest = Sha256::new();
    let mut buffer = [0_u8; 64 * 1024];
    loop {
        let read = reader.read(&mut buffer).map_err(|error| at(path, error))?;
        if read == 0 {
            break;
        }
        bytes += read as u64;
        digest.update(&buffer[..read]);
        if let Some(output) = output.as_mut() {
            output
                .write_all(&buffer[..read])
                .map_err(|error| at(path, error))?;
        }
    }
    if bytes != length {
        return Err("a project file changed length while it was being read".into());
    }
    Ok(Entry::File {
        bytes,
        digest: digest.finalize().into(),
    })
}

fn read_manifest(path: &Path, expected: &Entry) -> Result<Vec<u8>, String> {
    let Entry::File { bytes, digest } = expected else {
        return Err("the project manifest must be an ordinary file".into());
    };
    // The import path uses the same bound; unbounded media stays streaming.
    if *bytes > 64 * 1024 * 1024 {
        return Err("the project manifest is too large".into());
    }
    let mut contents = Vec::new();
    open_regular(path)?
        .take(bytes.saturating_add(1))
        .read_to_end(&mut contents)
        .map_err(|error| at(path, error))?;
    let actual: [u8; 32] = Sha256::digest(&contents).into();
    if contents.len() as u64 != *bytes || actual != *digest {
        return Err("the project manifest changed while it was being copied".into());
    }
    Ok(contents)
}

fn copy_file(source: &Path, target: &Path, expected: &Entry) -> Result<(), String> {
    let mut output = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(target)
        .map_err(|error| at(target, error))?;
    if fingerprint(source, Some(&mut output))? != *expected {
        return Err("a source file changed while it was being copied".into());
    }
    output.sync_all().map_err(|error| at(target, error))
}

fn verify_copy(
    root: &Path,
    manifest: &Path,
    encoded: &[u8],
    native: Option<&[u8]>,
    original: &Snapshot,
) -> Result<(), String> {
    let copied = snapshot(root)?;
    let entry = |bytes: &[u8]| Entry::File {
        bytes: bytes.len() as u64,
        digest: Sha256::digest(bytes).into(),
    };
    let mut expected = original.clone();
    expected.insert(manifest.to_path_buf(), entry(encoded));
    if let Some(bytes) = native {
        expected.insert(PathBuf::from("project.concat"), entry(bytes));
    }
    if copied != expected {
        return Err("Prepared project copy did not match its source.".into());
    }
    Ok(())
}

fn sync_directories(root: &Path, entries: &Snapshot) -> Result<(), String> {
    #[cfg(unix)]
    {
        for (relative, entry) in entries.iter().rev() {
            if *entry == Entry::Directory {
                let path = root.join(relative);
                File::open(&path)
                    .and_then(|file| file.sync_all())
                    .map_err(|error| at(&path, error))?;
            }
        }
        File::open(root)
            .and_then(|file| file.sync_all())
            .map_err(|error| at(root, error))?;
    }
    #[cfg(not(unix))]
    let _ = (root, entries);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn source(parent: &Path) -> PathBuf {
        let parent = fs::canonicalize(parent).unwrap();
        let info = super::super::create(
            &parent.to_string_lossy(),
            "Original",
            1280,
            720,
            30,
            1,
            [0, 0, 0, 255],
        )
        .unwrap();
        let root = PathBuf::from(info.path);
        let identity = project_identity::read_persisted(&root).unwrap().unwrap();
        // A literal historical fixture: the old editable crate is no longer linked.
        let document = json!({
            "concat":"0.2.13","version":2,"name":"Original",
            "video":{"width":1280,"height":720,"rateNum":30,"rateDen":1,"canvas":[0,0,0,255]},
            "bkCatProjectId":identity,
            "vendorExtension":{"nested":[1,{"keep":"opaque"}]},
            "media":[
                {"id":"local","path":"assets/clip.bin","name":"Local","duration":2.0,"kind":"video","hasAudio":true},
                {"id":"external","path":parent.join("external.bin").to_string_lossy(),"name":"External","duration":3.0,"kind":"video","hasAudio":false}
            ],
            "timelines":[{"id":"first","name":"First","tracks":[{"id":"T1"}],"clips":[]},
                {"id":"second-timeline","name":"Second","tracks":[{"id":"T2"}],"clips":[]}],
            "activeTimelineId":"first"
        });
        assert!(concat_import::import(&document.to_string()).is_ok());
        fs::write(
            super::super::manifest_path(&root),
            serde_json::to_vec_pretty(&document).unwrap(),
        )
        .unwrap();
        fs::create_dir(root.join("assets")).unwrap();
        fs::create_dir(root.join("empty")).unwrap();
        fs::write(root.join("assets/clip.bin"), b"original media bytes").unwrap();
        fs::write(root.join("notes.txt"), b"unreferenced user notes").unwrap();
        fs::write(parent.join("external.bin"), b"external reference").unwrap();
        root
    }

    fn assert_no_stage(parent: &Path) {
        assert!(fs::read_dir(parent).unwrap().all(|entry| {
            !entry
                .unwrap()
                .file_name()
                .to_string_lossy()
                .starts_with(STAGE_PREFIX)
        }));
    }

    #[test]
    fn complete_copy_has_a_fresh_identity_before_open_and_keeps_all_content() {
        let temp = tempfile::tempdir().unwrap();
        let original = source(temp.path());
        let manifest = super::super::manifest_path(&original);
        let before = fs::read(&manifest).unwrap();
        let source_document: Value = serde_json::from_slice(&before).unwrap();
        let old_identity = source_document[project_identity::FIELD].clone();
        let result = duplicate(&original.to_string_lossy(), "Copy").unwrap();
        let copied = Path::new(&result.path);
        let mut document = super::super::read_document(&result.path).unwrap().unwrap();
        let identity = project_identity::from_document(&document).unwrap().unwrap();
        assert!(project_identity::valid(&identity));
        assert_ne!(document[project_identity::FIELD], old_identity);
        assert_eq!(document["name"], "Copy");
        document[project_identity::FIELD] = old_identity;
        document["name"] = source_document["name"].clone();
        assert_eq!(document, source_document);
        assert_eq!(
            fs::read(copied.join("assets/clip.bin")).unwrap(),
            b"original media bytes"
        );
        assert_eq!(
            fs::read(copied.join("notes.txt")).unwrap(),
            b"unreferenced user notes"
        );
        assert!(copied.join("empty").is_dir());
        assert_eq!(fs::read(&manifest).unwrap(), before);
        assert_eq!(
            fs::read(temp.path().join("external.bin")).unwrap(),
            b"external reference"
        );
        assert!(!original.join(crate::lock::FILE).exists());
        assert!(!copied.join(crate::lock::FILE).exists());
        assert!(!original.join("concat.opened.json").exists());
        assert!(!copied.join("concat.opened.json").exists());
        assert_no_stage(temp.path());
    }

    #[test]
    fn legacy_source_without_identity_is_not_rebound_or_renamed() {
        let temp = tempfile::tempdir().unwrap();
        let original = source(temp.path());
        let current = original.join(super::super::MANIFEST);
        let mut document: Value = serde_json::from_slice(&fs::read(&current).unwrap()).unwrap();
        document
            .as_object_mut()
            .unwrap()
            .remove(project_identity::FIELD);
        let before = serde_json::to_vec_pretty(&document).unwrap();
        fs::write(original.join("wolfcut.json"), &before).unwrap();
        fs::remove_file(current).unwrap();
        let copied = duplicate(&original.to_string_lossy(), "Legacy copy").unwrap();
        assert!(
            project_identity::read_persisted(Path::new(&copied.path))
                .unwrap()
                .is_some()
        );
        assert_eq!(fs::read(original.join("wolfcut.json")).unwrap(), before);
        assert!(!original.join("concat.json").exists());
        assert!(!Path::new(&copied.path).join("concat.json").exists());
        assert_no_stage(temp.path());
    }

    #[test]
    fn existing_targets_and_self_copy_are_never_changed() {
        let temp = tempfile::tempdir().unwrap();
        let original = source(temp.path());
        fs::create_dir(temp.path().join("Empty")).unwrap();
        fs::create_dir(temp.path().join("Occupied")).unwrap();
        fs::write(temp.path().join("Occupied/keep.txt"), b"keep").unwrap();
        let before = snapshot(&original).unwrap();
        for name in ["Original", "Empty", "Occupied"] {
            assert!(duplicate(&original.to_string_lossy(), name).is_err());
        }
        assert_eq!(snapshot(&original).unwrap(), before);
        assert_eq!(fs::read_dir(temp.path().join("Empty")).unwrap().count(), 0);
        assert_eq!(
            fs::read(temp.path().join("Occupied/keep.txt")).unwrap(),
            b"keep"
        );
        assert_no_stage(temp.path());
    }

    #[test]
    fn a_competing_target_created_after_copy_is_preserved() {
        let temp = tempfile::tempdir().unwrap();
        let original = source(temp.path());
        let result = duplicate_with_hook(&original.to_string_lossy(), "Copy", |_| {
            fs::create_dir(temp.path().join("Copy")).unwrap();
            fs::write(temp.path().join("Copy/keep.txt"), b"other owner").unwrap();
            Ok(())
        });
        assert!(result.is_err());
        assert_eq!(
            fs::read(temp.path().join("Copy/keep.txt")).unwrap(),
            b"other owner"
        );
        assert!(!temp.path().join("Copy/concat.json").exists());
        assert_no_stage(temp.path());
    }

    #[test]
    fn changed_file_bytes_or_directory_inventory_abort_publication() {
        for change in 0..3 {
            let temp = tempfile::tempdir().unwrap();
            let original = source(temp.path());
            let result = duplicate_with_hook(&original.to_string_lossy(), "Copy", |_| {
                match change {
                    0 => fs::write(original.join("assets/clip.bin"), b"different media data")
                        .unwrap(),
                    1 => fs::create_dir(original.join("added-empty-directory")).unwrap(),
                    _ => fs::remove_file(original.join("notes.txt")).unwrap(),
                }
                Ok(())
            });
            assert!(result.is_err());
            assert!(!temp.path().join("Copy").exists());
            assert_no_stage(temp.path());
        }
    }

    #[test]
    fn a_failure_after_copy_leaves_no_published_project() {
        let temp = tempfile::tempdir().unwrap();
        let original = source(temp.path());
        let before = snapshot(&original).unwrap();
        assert!(
            duplicate_with_hook(&original.to_string_lossy(), "Copy", |_| Err(
                "injected copy failure".into()
            ))
            .is_err()
        );
        assert!(!temp.path().join("Copy").exists());
        assert_eq!(snapshot(&original).unwrap(), before);
        assert_no_stage(temp.path());
    }

    #[test]
    fn malformed_identity_and_documents_never_publish_a_copy() {
        for invalid in [json!({"not": "a project"}), json!(null)] {
            let temp = tempfile::tempdir().unwrap();
            let original = source(temp.path());
            fs::write(
                original.join("concat.json"),
                serde_json::to_vec(&invalid).unwrap(),
            )
            .unwrap();
            assert!(duplicate(&original.to_string_lossy(), "Copy").is_err());
            assert!(!temp.path().join("Copy").exists());
            assert_no_stage(temp.path());
        }
        let temp = tempfile::tempdir().unwrap();
        let original = source(temp.path());
        let mut document = super::super::read_document(&original.to_string_lossy())
            .unwrap()
            .unwrap();
        document[project_identity::FIELD] = "damaged identity".into();
        fs::write(
            original.join("concat.json"),
            serde_json::to_vec(&document).unwrap(),
        )
        .unwrap();
        assert!(duplicate(&original.to_string_lossy(), "Copy").is_err());
        assert!(!temp.path().join("Copy").exists());
    }

    #[test]
    fn a_live_project_is_refused_without_touching_its_lock_or_content() {
        let temp = tempfile::tempdir().unwrap();
        let original = source(temp.path());
        let held = crate::lock::ProjectLock::acquire(&original, "test-editor").unwrap();
        let lock_bytes = fs::read(held.path()).unwrap();
        let before = snapshot(&original).unwrap();
        assert!(duplicate(&original.to_string_lossy(), "Copy").is_err());
        assert_eq!(fs::read(held.path()).unwrap(), lock_bytes);
        assert_eq!(snapshot(&original).unwrap(), before);
        assert!(!temp.path().join("Copy").exists());
        assert_no_stage(temp.path());
    }

    #[test]
    fn a_project_opened_during_copy_is_refused_before_publication() {
        let temp = tempfile::tempdir().unwrap();
        let original = source(temp.path());
        let mut held = None;
        let result = duplicate_with_hook(&original.to_string_lossy(), "Copy", |_| {
            held = Some(crate::lock::ProjectLock::acquire(&original, "test-editor").unwrap());
            Ok(())
        });
        assert!(result.is_err());
        assert!(!temp.path().join("Copy").exists());
        assert_no_stage(temp.path());
    }

    #[test]
    fn copying_a_writing_only_draft_is_an_explicit_keep_action() {
        let temp = tempfile::tempdir().unwrap();
        let source = super::super::create_draft(
            &temp.path().to_string_lossy(),
            "Writing",
            concat_doc::model::Frame::hd(),
            true,
        )
        .unwrap();
        let original = Path::new(&source.path);
        super::super::drafts::retain_external_work(original).unwrap();
        let before = fs::read(super::super::manifest_path(original)).unwrap();
        let marker = fs::read(original.join(".bkcut-draft-keep")).unwrap();
        let copied = duplicate(&source.path, "Writing copy").unwrap();
        let document = super::super::read_document(&copied.path).unwrap().unwrap();
        assert_eq!(
            document[super::super::drafts::DRAFT_FIELD]["retained"],
            true
        );
        assert!(!super::super::drafts::hidden_from_recents(&copied.path));
        assert!(!super::super::drafts::reusable(&copied.path));
        assert_eq!(
            fs::read(super::super::manifest_path(original)).unwrap(),
            before
        );
        assert_eq!(
            fs::read(original.join(".bkcut-draft-keep")).unwrap(),
            marker
        );
        assert!(
            !Path::new(&copied.path)
                .join(".bkcut-unopened-draft")
                .exists()
        );
    }

    #[cfg(unix)]
    #[test]
    fn linked_files_and_directories_are_refused() {
        for directory in [false, true] {
            let temp = tempfile::tempdir().unwrap();
            let original = source(temp.path());
            let outside = temp.path().join("outside");
            if directory {
                fs::create_dir(&outside).unwrap();
            } else {
                fs::write(&outside, b"outside").unwrap();
            }
            std::os::unix::fs::symlink(&outside, original.join("linked")).unwrap();
            assert!(duplicate(&original.to_string_lossy(), "Copy").is_err());
            assert!(!temp.path().join("Copy").exists());
            assert!(outside.exists());
            assert_no_stage(temp.path());
        }
    }

    #[cfg(windows)]
    #[test]
    fn windows_directory_junction_is_refused() {
        let temp = tempfile::tempdir().unwrap();
        let original = source(temp.path());
        let outside = temp.path().join("outside");
        fs::create_dir(&outside).unwrap();
        fs::write(outside.join("keep.txt"), b"outside").unwrap();
        let junction = original.join("linked");
        let result = std::process::Command::new("cmd")
            .args(["/C", "mklink", "/J"])
            .arg(&junction)
            .arg(&outside)
            .output()
            .unwrap();
        assert!(
            result.status.success(),
            "{}",
            String::from_utf8_lossy(&result.stderr)
        );
        assert!(duplicate(&original.to_string_lossy(), "Copy").is_err());
        assert!(!temp.path().join("Copy").exists());
        assert_eq!(fs::read(outside.join("keep.txt")).unwrap(), b"outside");
        fs::remove_dir(junction).unwrap();
        assert_no_stage(temp.path());
    }
    #[test]
    fn native_copy_rebinds_both_files_and_preserves_source() {
        let temp = tempfile::tempdir().unwrap();
        let info = super::super::create_draft(
            temp.path().to_str().unwrap(),
            "Original",
            concat_doc::model::Frame::hd(),
            false,
        )
        .unwrap();
        let mut session = crate::session::Session::open_info(&info).unwrap();
        session
            .apply(&concat_doc::commands::Command::AddTrack { bottom: false })
            .unwrap();
        session.save(None).unwrap();
        let source = session.document();
        let old_id = session.project_identity().to_owned();
        drop(session);
        let original = Path::new(&info.path);
        let manifest = fs::read(original.join("concat.json")).unwrap();
        let bytes = fs::read(original.join("project.concat")).unwrap();
        let copy = duplicate(&info.path, "Native copy").unwrap();
        let mut session = crate::session::Session::open_info(&copy).unwrap();
        assert_ne!(session.project_identity(), old_id);
        assert!(
            project_identity::without_native_identity(source)
                .unwrap()
                .same_content(
                    &project_identity::without_native_identity(session.document()).unwrap()
                )
        );
        session
            .apply(&concat_doc::commands::Command::AddTrack { bottom: false })
            .unwrap();
        session.save(None).unwrap();
        drop(session);
        assert_eq!(fs::read(original.join("concat.json")).unwrap(), manifest);
        assert_eq!(fs::read(original.join("project.concat")).unwrap(), bytes);
        fs::remove_file(original.join("project.concat")).unwrap();
        assert!(duplicate(&info.path, "Missing").is_err());
        assert!(!temp.path().join("Missing").exists());
    }
}

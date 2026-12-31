// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! Persistent drafts use the existing manifest, identity and save authority.
//! Only an explicit marker identifies an unused draft; old projects never do.

use std::io::Write;
use std::path::Path;

use concat_doc::Document;

use concat_doc::commands::initial_format;
use concat_doc::model::{Frame, Model};
use sha2::{Digest, Sha256};

use super::{MANIFEST, Manifest, ProjectInfo, Video, folder_name};

/// Additive metadata; it does not rename the installation or project format.
pub const DRAFT_FIELD: &str = "bkCutDraft";

const KEEP_MARKER: &str = ".bkcut-draft-keep";
const REUSABLE_MARKER: &str = ".bkcut-unopened-draft";

#[derive(serde::Serialize, serde::Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
struct Unopened {
    version: u32,
    manifest: String,
    native: Option<String>,
}

fn digest(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}

fn snapshot(path: &str) -> Result<Option<(Unopened, Document<Model>)>, String> {
    let root = Path::new(path);
    if external_work_retained(root) {
        return Ok(None);
    }
    let (manifest, source) = super::read_for_session(path)?;
    let Some(manifest) = manifest else {
        return Ok(None);
    };
    let Some(marker) = manifest.get(DRAFT_FIELD) else {
        return Ok(None);
    };
    if marker.get("version").and_then(serde_json::Value::as_u64) != Some(1)
        || marker.get("retained").and_then(serde_json::Value::as_bool) != Some(false)
        || marker
            .get("initialName")
            .and_then(serde_json::Value::as_str)
            != manifest.get("name").and_then(serde_json::Value::as_str)
    {
        return Ok(None);
    }
    let Some(id) = crate::project_identity::from_document(&manifest)? else {
        return Ok(None);
    };
    let Some(bytes) = source.stored_bytes() else {
        return Ok(None);
    };
    let doc = if let Some(native) = source.native_bytes() {
        if !super::is_settings_only(&manifest) {
            return Ok(None);
        }
        let opened = concat_doc::file::read(native).map_err(|e| e.to_string())?;
        if !opened.notes.is_empty()
            || crate::project_identity::from_native(opened.document.tables())?.as_deref()
                != Some(id.as_str())
        {
            return Ok(None);
        }
        opened.document
    } else if !super::is_settings_only(&manifest) {
        // Read-only migration of an older explicitly marked empty draft.
        let mut legacy = manifest.clone();
        if legacy.get("version").is_none() {
            legacy["version"] = 1.into();
        }
        if !matches!(
            legacy.get("version").and_then(serde_json::Value::as_u64),
            Some(1 | 2)
        ) {
            return Ok(None);
        }
        concat_import::import(&legacy.to_string())
            .map_err(|e| e.to_string())?
            .document
    } else {
        return Ok(None);
    };
    if !doc.media.is_empty()
        || !doc.items.is_empty()
        || !doc.held.is_empty()
        || doc.sequences.len() != 1
        || !doc.fonts.is_empty()
        || doc.cover.is_some()
        || !matches!(
            initial_format::state(&doc),
            initial_format::State::Waiting | initial_format::State::Disabled
        )
    {
        return Ok(None);
    }
    Ok(Some((
        Unopened {
            version: 2,
            manifest: digest(bytes),
            native: source.native_bytes().map(digest),
        },
        doc,
    )))
}

/// Remember the exact unused project pair without overwriting an older marker.
pub fn remember_unopened(info: &ProjectInfo) -> Result<(), String> {
    let path = Path::new(&info.path);
    let _lock =
        crate::lock::ProjectLock::acquire(path, "unused-draft").map_err(|e| e.to_string())?;
    let Some((stamp, _)) = snapshot(&info.path)? else {
        return Ok(());
    };
    let bytes = serde_json::to_vec(&stamp).map_err(|e| e.to_string())?;
    let marker = path.join(REUSABLE_MARKER);
    match std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&marker)
    {
        Ok(mut file) => file
            .write_all(&bytes)
            .and_then(|()| file.sync_all())
            .map_err(|e| e.to_string()),
        Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
            let original = regular_read(&marker)?;
            if original == bytes || legacy_marker_matches(&original, &stamp, path)? {
                Ok(())
            } else {
                Err("Unused draft marker does not match the captured project pair.".into())
            }
        }
        Err(e) => Err(e.to_string()),
    }
}

fn regular_read(path: &Path) -> Result<Vec<u8>, String> {
    let metadata = std::fs::symlink_metadata(path).map_err(|e| e.to_string())?;
    if !metadata.is_file() || crate::project_identity::redirected(&metadata) {
        return Err("Unsafe draft marker or project file.".into());
    }
    std::fs::read(path).map_err(|e| e.to_string())
}
fn legacy_marker_matches(bytes: &[u8], stamp: &Unopened, root: &Path) -> Result<bool, String> {
    if stamp.native.is_some() {
        return Ok(false);
    }
    Ok(digest(bytes) == stamp.manifest && regular_read(&super::manifest_path(root))? == bytes)
}

/// Claim only an unchanged, unlocked, explicitly marked unused draft in
/// the requested directory. Both files and creation-time defaults must match.
pub fn take_unopened(
    location: &str,
    frame: Frame,
    match_media: bool,
) -> Result<Option<ProjectInfo>, String> {
    let entries = match std::fs::read_dir(location) {
        Ok(entries) => entries,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e.to_string()),
    };
    let mut paths = Vec::new();
    for entry in entries {
        let entry = entry.map_err(|e| e.to_string())?;
        if entry.file_type().is_ok_and(|kind| kind.is_dir())
            && entry.path().join(REUSABLE_MARKER).is_file()
        {
            paths.push(entry.path());
        }
    }
    paths.sort();
    for path in paths {
        let marker = path.join(REUSABLE_MARKER);
        let Ok(_lock) = crate::lock::ProjectLock::acquire(&path, "unused-draft") else {
            continue;
        };
        let Ok(original) = regular_read(&marker) else {
            continue;
        };
        let path_text = path.to_string_lossy();
        let Ok(Some((stamp, doc))) = snapshot(&path_text) else {
            continue;
        };
        let same = serde_json::from_slice::<Unopened>(&original).is_ok_and(|v| v == stamp)
            || legacy_marker_matches(&original, &stamp, &path).unwrap_or(false);
        if !same || !initial_format::matches_creation_defaults(&doc, &frame, match_media) {
            continue;
        }
        let info = super::open(&path_text)?;
        std::fs::remove_file(&marker).map_err(|e| e.to_string())?;
        return Ok(Some(info));
    }
    Ok(None)
}

/// A separately durable keep marker protects independent text/conversation work
/// without saving or changing the native edit's current unsaved revision.
/// Existence is the entire marker protocol, so even an interrupted write fails
/// conservatively toward retaining the draft.
pub fn external_work_retained(path: &Path) -> bool {
    match std::fs::symlink_metadata(path.join(KEEP_MARKER)) {
        Ok(_) => true,
        Err(error) => error.kind() != std::io::ErrorKind::NotFound,
    }
}

/// Before independent user work is persisted, atomically retain a recognized
/// draft. Established projects are a no-op. Never overwrite any project file.
pub fn retain_external_work(path: &Path) -> Result<(), String> {
    let manifest = super::manifest_path(path);
    let document: serde_json::Value = serde_json::from_slice(
        &std::fs::read(&manifest).map_err(|error| format!("{}: {error}", manifest.display()))?,
    )
    .map_err(|error| format!("{}: {error}", manifest.display()))?;
    if document
        .get(DRAFT_FIELD)
        .and_then(|value| value.get("version"))
        .and_then(serde_json::Value::as_u64)
        != Some(1)
    {
        return Ok(());
    }
    let marker = path.join(KEEP_MARKER);
    match std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&marker)
    {
        Ok(file) => file
            .sync_all()
            .map_err(|error| format!("{}: {error}", marker.display())),
        Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => {
            // A marker is immutable, and re-opening it is unnecessary.
            Ok(())
        }
        Err(error) => Err(format!("{}: {error}", marker.display())),
    }
}

/// Create a complete native draft before exposing its editor.
pub fn create_draft(
    location: &str,
    name: &str,
    frame: Frame,
    match_media: bool,
) -> Result<ProjectInfo, String> {
    let doc = initial_document(frame, match_media)?;
    publish_document(location, name, &doc, false)
}

/// Initial native document shared by desktop drafts and the mobile picker.
pub(crate) fn initial_document(frame: Frame, match_media: bool) -> Result<Document<Model>, String> {
    let doc = crate::session::fresh(&frame)?;
    let mut draft = doc.begin("Initialize project defaults", concat_doc::Origin(0));
    initial_format::initialize(draft.tables_mut(), match_media).map_err(|e| e.to_string())?;
    let doc = draft.commit().map_err(|e| e.to_string())?.into_document();
    crate::project_identity::bind_native(doc, &crate::project_identity::new()?)
}

/// Encode the exact native pair once, with the document's actual frame.
/// The manifest carries settings/identity only.
pub(crate) fn encoded_pair(
    name: &str,
    doc: &Document<Model>,
    retained: bool,
) -> Result<(Vec<u8>, Vec<u8>), String> {
    encoded_project_pair(name, doc, Some(retained))
}
fn encoded_project_pair(
    name: &str,
    doc: &Document<Model>,
    retained: Option<bool>,
) -> Result<(Vec<u8>, Vec<u8>), String> {
    if name.trim().is_empty() {
        return Err("Project name is empty.".into());
    }
    let id = crate::project_identity::from_native(doc.tables())?
        .ok_or("Missing native project identity.")?;
    let seq = doc
        .view
        .showing
        .and_then(|id| doc.sequences.get(id))
        .ok_or("Missing initial timeline.")?;
    let frame = &seq.frame;
    let canvas = frame.canvas;
    let mut rest = serde_json::Map::from_iter([
        (crate::project_identity::FIELD.into(), id.into()),
        (super::NATIVE_FIELD.into(), 1.into()),
    ]);
    if let Some(retained) = retained {
        rest.insert(
            DRAFT_FIELD.into(),
            serde_json::json!({"version":1,"retained":retained,"initialName":name}),
        );
    }
    let manifest = Manifest {
        concat: env!("CARGO_PKG_VERSION").into(),
        name: name.into(),
        video: Video {
            width: frame.width.get(),
            height: frame.height.get(),
            rate_num: frame.rate.num().into(),
            rate_den: frame.rate.den().into(),
            canvas: [canvas.r, canvas.g, canvas.b, canvas.a],
        },
        rest,
    };
    let manifest = serde_json::to_vec_pretty(&manifest).map_err(|e| e.to_string())?;
    let native = concat_doc::file::write(doc).into_bytes();
    let opened = concat_doc::file::read(&native).map_err(|e| e.to_string())?;
    if !opened.notes.is_empty() || !opened.document.same_content(doc) {
        return Err("Prepared native project cannot round-trip without loss.".into());
    }
    Ok((manifest, native))
}

/// Publish an already prepared draft with a single no-replace directory rename.
pub(crate) fn publish_document(
    location: &str,
    name: &str,
    doc: &Document<Model>,
    retained: bool,
) -> Result<ProjectInfo, String> {
    publish_pair(location, name, doc, Some(retained), |_, _| Ok(()))
}

/// Publish a complete established native project and its selected assets.
pub(crate) fn publish_pair(
    location: &str,
    name: &str,
    doc: &Document<Model>,
    retained: Option<bool>,
    populate: impl FnOnce(&Path, &Path) -> Result<(), String>,
) -> Result<ProjectInfo, String> {
    let (manifest, native) = encoded_project_pair(name, doc, retained)?;
    super::publication::publish(location, name, |root, destination| {
        populate(root, destination)?;
        super::publication::write_new(&root.join("project.concat"), &native)?;
        super::publication::write_new(&root.join(MANIFEST), &manifest)?;
        let (_, source) = super::read_for_session(&root.to_string_lossy())?;
        if source.stored_bytes() != Some(manifest.as_slice())
            || source.native_bytes() != Some(native.as_slice())
        {
            return Err("Prepared project differs from the captured pair.".into());
        }
        super::open(&root.to_string_lossy())
    })
}

/// A disk draft is reusable, never deleted. Unknown or damaged metadata,
/// independently kept work, and any pending save all retain it.
pub fn reusable(path: &str) -> bool {
    matches!(snapshot(path), Ok(Some(_)))
}

/// Do not hide an established edit whose name, media or timelines were changed.
pub fn hidden_from_recents(path: &str) -> bool {
    reusable(path)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn superseded_creation_is_reused_once_with_its_original_identity() {
        let temp = tempfile::tempdir().unwrap();
        let location = temp.path().to_str().unwrap();
        let info = create_draft(location, "Late", Frame::hd(), true).unwrap();
        let original = std::fs::read(Path::new(&info.path).join(MANIFEST)).unwrap();
        remember_unopened(&info).unwrap();
        remember_unopened(&info).unwrap();
        let claimed = take_unopened(location, Frame::hd(), true).unwrap().unwrap();
        assert_eq!(claimed.path, info.path);
        assert_eq!(
            std::fs::read(Path::new(&claimed.path).join(MANIFEST)).unwrap(),
            original
        );
        assert!(
            take_unopened(location, Frame::hd(), true)
                .unwrap()
                .is_none()
        );
        // A second explicit open can supersede this claim too.
        remember_unopened(&claimed).unwrap();
        assert_eq!(
            take_unopened(location, Frame::hd(), true)
                .unwrap()
                .unwrap()
                .path,
            info.path
        );
    }

    #[test]
    fn unopened_candidate_never_replaces_changed_retained_or_live_work() {
        let temp = tempfile::tempdir().unwrap();
        let location = temp.path().to_str().unwrap();
        let info = create_draft(location, "Late", Frame::hd(), true).unwrap();
        remember_unopened(&info).unwrap();
        let lock = crate::lock::ProjectLock::acquire(Path::new(&info.path), "window").unwrap();
        assert!(
            take_unopened(location, Frame::hd(), true)
                .unwrap()
                .is_none()
        );
        drop(lock);
        let mut defaults = Frame::hd();
        defaults.width = 1280.try_into().unwrap();
        assert!(take_unopened(location, defaults, true).unwrap().is_none());
        let manifest = Path::new(&info.path).join(MANIFEST);
        let original = std::fs::read(&manifest).unwrap();
        let mut changed = original.clone();
        changed.push(b'\n');
        std::fs::write(&manifest, &changed).unwrap();
        assert!(
            take_unopened(location, Frame::hd(), true)
                .unwrap()
                .is_none()
        );
        assert_eq!(std::fs::read(&manifest).unwrap(), changed);
        std::fs::write(&manifest, &original).unwrap();
        retain_external_work(Path::new(&info.path)).unwrap();
        assert!(
            take_unopened(location, Frame::hd(), true)
                .unwrap()
                .is_none()
        );
        assert_eq!(std::fs::read(&manifest).unwrap(), original);
    }

    #[test]
    fn external_work_survives_reopen_without_saving_the_native_edit() {
        let temp = tempfile::tempdir().unwrap();
        let info = create_draft(temp.path().to_str().unwrap(), "Keep", Frame::hd(), true).unwrap();
        let path = Path::new(&info.path);
        let before = std::fs::read(path.join(MANIFEST)).unwrap();
        let mut session = crate::session::Session::open_info(&info).unwrap();
        let revision = session.revision();
        assert!(session.is_unused_draft());
        retain_external_work(path).unwrap();
        retain_external_work(path).unwrap();
        assert!(external_work_retained(path));
        assert!(!reusable(&info.path));
        assert!(!hidden_from_recents(&info.path));
        assert!(!session.is_unused_draft());
        assert_eq!(session.revision(), revision);
        assert_eq!(std::fs::read(path.join(MANIFEST)).unwrap(), before);
        session.preserve_draft().unwrap();
        assert!(
            !crate::session::Session::open_info(&info)
                .unwrap()
                .is_unused_draft()
        );
    }

    #[test]
    fn retaining_legacy_work_does_not_add_draft_metadata() {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path();
        std::fs::write(path.join(MANIFEST), b"{}").unwrap();
        retain_external_work(path).unwrap();
        assert!(!external_work_retained(path));
        assert_eq!(std::fs::read(path.join(MANIFEST)).unwrap(), b"{}");
        assert!(retain_external_work(&path.join("absent")).is_err());
    }

    #[test]
    fn drafts_are_complete_persistent_documents_and_do_not_overwrite() {
        let temp = tempfile::tempdir().unwrap();
        let base = temp.path().to_str().unwrap();
        let info = create_draft(base, "Draft", Frame::hd(), true).unwrap();
        assert!(reusable(&info.path));
        let value: serde_json::Value =
            serde_json::from_slice(&std::fs::read(Path::new(&info.path).join(MANIFEST)).unwrap())
                .unwrap();
        assert!(
            crate::project_identity::from_document(&value)
                .unwrap()
                .is_some()
        );
        let project = crate::session::read_document(Path::new(&info.path))
            .unwrap()
            .unwrap();
        assert_eq!(
            initial_format::state(&project),
            initial_format::State::Waiting
        );
        assert!(create_draft(base, "Draft", Frame::hd(), true).is_err());
        assert_eq!(
            serde_json::from_slice::<serde_json::Value>(
                &std::fs::read(Path::new(&info.path).join(MANIFEST)).unwrap()
            )
            .unwrap(),
            value
        );
    }

    #[test]
    fn native_pair_reuse_refuses_a_changed_native_file_even_if_manifest_unchanged() {
        let temp = tempfile::tempdir().unwrap();
        let location = temp.path().to_str().unwrap();
        let info = create_draft(location, "Late", Frame::hd(), true).unwrap();
        remember_unopened(&info).unwrap();
        let root = Path::new(&info.path);
        let manifest = std::fs::read(root.join(MANIFEST)).unwrap();
        let native = std::fs::read(root.join("project.concat")).unwrap();
        let mut changed = native.clone();
        changed.push(b'\n');
        std::fs::write(root.join("project.concat"), &changed).unwrap();
        assert!(
            take_unopened(location, Frame::hd(), true)
                .unwrap()
                .is_none()
        );
        assert_eq!(std::fs::read(root.join(MANIFEST)).unwrap(), manifest);
        assert_eq!(std::fs::read(root.join("project.concat")).unwrap(), changed);
        std::fs::write(root.join("project.concat"), native).unwrap();
        assert!(
            take_unopened(location, Frame::hd(), true)
                .unwrap()
                .is_some()
        );
    }
}

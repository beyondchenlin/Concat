// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! Template bundles on disk.
//!
//! A template is a folder in the app config directory's `templates/`:
//!
//! - `template.json` - an ordinary project document whose placeholder media
//!   (engine `placeholder: true`) have blank paths, and whose bundled media
//!   and fonts - the music, overlays and faces that are part of the design -
//!   have paths relative to the bundle (`assets/...`).
//! - `assets/` - those bundled files, copied in at save time.
//! - `poster.jpg` - a frame of the edit, for the gallery card.
//!
//! Saving packs the open project into a bundle; instantiating unpacks one
//! into a fresh project folder and fills every slot with the user's media
//! *through the engine* (`Command::FillSlot` in a batch), so what a fill
//! means is defined in exactly one place - `concat-project` - and the editor
//! never opens on a slot with a dead path.

use std::{
    collections::HashSet,
    path::{Component, Path, PathBuf},
};

use concat_project::{Command, DocumentSettings, Editor};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::{media, projects};

const MANIFEST: &str = "template.json";
const ASSETS: &str = "assets";
const POSTER: &str = "poster.jpg";

/// One template, as the gallery sees it.
#[cfg_attr(feature = "schema", derive(schemars::JsonSchema))]
#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct TemplateInfo {
    /// The bundle folder.
    pub path: String,
    /// The template's name.
    pub name: String,
    /// Output width in pixels.
    pub width: u32,
    /// Output height in pixels.
    pub height: u32,
    /// Frame rate numerator.
    pub rate_num: i64,
    /// Frame rate denominator.
    pub rate_den: i64,
    /// The slots to fill, in the order they first appear on the timeline.
    pub slots: Vec<SlotInfo>,
    /// Whether the bundle carries a poster.
    pub has_poster: bool,
}

/// One placeholder the user's media will replace.
#[cfg_attr(feature = "schema", derive(schemars::JsonSchema))]
#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct SlotInfo {
    /// The placeholder media's id in the template document.
    pub media_id: String,
    /// The placeholder's name, as the creator labelled it.
    pub name: String,
    /// What kind of media the slot wants.
    pub kind: concat_project::model::MediaKind,
    /// Timeline seconds this slot covers, summed over its clips.
    pub seconds: f64,
}

/// The user's media for one slot, straight from a probe.
#[derive(Deserialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct SlotFill {
    /// Which slot.
    pub media_id: String,
    /// What fills it.
    pub item: concat_project::commands::NewMedia,
}

/// Where the library lives under the config directory.
pub fn templates_dir(config: &Path) -> PathBuf {
    config.join("templates")
}

/// Packs the given document into a new template bundle.
///
/// `project_path` is where the document's media paths currently resolve; it
/// also donates the poster frame. Refuses a name that already exists rather
/// than overwriting someone's work.
pub fn save(
    config: &Path,
    document: &Value,
    settings: &DocumentSettings,
    project_path: &str,
    name: &str,
) -> Result<TemplateInfo, String> {
    save_with_slots(config, document, settings, project_path, name, None)
}

/// Saves a template from a document snapshot. An explicit slot selection only
/// changes this snapshot; the source project and its undo history stay intact.
pub fn save_with_slots(
    config: &Path,
    document: &Value,
    settings: &DocumentSettings,
    project_path: &str,
    name: &str,
    slots: Option<&[String]>,
) -> Result<TemplateInfo, String> {
    let library = templates_dir(config);
    let destination = library.join(projects::folder_name(name));
    std::fs::create_dir_all(&library)
        .map_err(|error| format!("could not create the template library: {error}"))?;
    // Work only in a fresh owned directory. Failed copies never leave a
    // half-template in the library or modify an existing same-named bundle.
    let stage = tempfile::Builder::new()
        .prefix(".bkcut-template-")
        .tempdir_in(&library)
        .map_err(|error| format!("could not prepare the template: {error}"))?;
    let root = stage.path();
    let assets = root.join(ASSETS);
    std::fs::create_dir(&assets)
        .map_err(|error| format!("could not prepare template assets: {error}"))?;

    // Typed through the engine's reader and writer, not hand-edited JSON:
    // the manifest is written by the same code path every save uses, and a
    // schema change breaks this at compile time.
    let Some(mut project) = concat_project::from_document(document) else {
        return Err("the open project is not a document this build can read".to_owned());
    };
    if let Some(slots) = slots {
        let selected: HashSet<&str> = slots.iter().map(String::as_str).collect();
        if selected.len() != slots.len()
            || selected
                .iter()
                .any(|id| !project.media.iter().any(|item| item.id == *id))
        {
            return Err("template slots must name distinct existing media".to_owned());
        }
        for item in &mut project.media {
            item.placeholder = selected.contains(item.id.as_str());
        }
    }
    // A reusable design does not carry the original project's script identity.
    project.extra.remove(crate::project_identity::FIELD);

    // Placeholder media loses its path - it was the creator's own footage,
    // standing in. Everything else is part of the design and ships in the
    // bundle, referenced relative to it.
    for item in &mut project.media {
        if item.placeholder {
            item.path = String::new();
            continue;
        }
        item.path = bundle_file(&assets, &item.id.clone(), &item.path.clone())?;
    }
    for (index, font) in project.fonts.iter_mut().enumerate() {
        font.path = bundle_file(&assets, &format!("font{index}"), &font.path.clone())?;
    }

    let mut settings = settings.clone();
    settings.name = name.to_owned();
    let document = concat_project::to_document(&settings, &project);

    let encoded = serde_json::to_vec_pretty(&document)
        .map_err(|error| format!("could not encode the template: {error}"))?;
    std::fs::write(root.join(MANIFEST), encoded)
        .map_err(|error| format!("could not write the template: {error}"))?;

    // Best effort: a template without a poster is still a template.
    if let Ok(bytes) = media::poster_frame(project_path) {
        let _ = std::fs::write(root.join(POSTER), bytes);
    }

    // Validate before publication; a failed read cannot turn a published
    // bundle into an error with an ambiguous result.
    let mut info = read_info(root)?;
    publish_directory(root, &destination)
        .map_err(|error| format!("could not publish the template: {error}"))?;
    info.path = destination.to_string_lossy().into_owned();
    Ok(info)
}

/// Copies one source file into `assets/` and returns its bundle-relative
/// path. The bundle must be self-contained, so a missing source is an error,
/// not a warning - a template that cannot find its own music is not one.
fn bundle_file(assets: &Path, id: &str, source: &str) -> Result<String, String> {
    if source.is_empty() {
        return Err(
            "a media item has no file behind it; fill or remove it before saving a template"
                .to_owned(),
        );
    }
    let base = Path::new(source)
        .file_name()
        .and_then(|name| name.to_str())
        .map(projects::folder_name)
        .unwrap_or_else(|| "file".to_owned());
    let name = format!("{}-{base}", projects::folder_name(id));
    let destination = assets.join(&name);
    std::fs::copy(source, &destination)
        .map_err(|error| format!("could not bundle {source}: {error}"))?;
    Ok(format!("{ASSETS}/{name}"))
}

/// Every template in the library, in name order.
///
/// A folder that does not parse is skipped rather than sinking the whole
/// gallery - the same grace the recents list extends to vanished projects.
pub fn list(config: &Path) -> Vec<TemplateInfo> {
    let Ok(entries) = std::fs::read_dir(templates_dir(config)) else {
        return Vec::new();
    };
    let mut templates: Vec<TemplateInfo> = entries
        .filter_map(|entry| entry.ok())
        .filter(|entry| {
            !entry
                .file_name()
                .to_string_lossy()
                .starts_with(".bkcut-template-")
        })
        .filter_map(|entry| read_info(&entry.path()).ok())
        .collect();
    templates.sort_by(|left, right| left.name.cmp(&right.name));
    templates
}

/// Reads one bundle's manifest into gallery form.
fn read_info(root: &Path) -> Result<TemplateInfo, String> {
    let manifest = root.join(MANIFEST);
    let bytes = std::fs::read(&manifest)
        .map_err(|error| format!("could not read {}: {error}", manifest.display()))?;
    let document: Value = serde_json::from_slice(&bytes)
        .map_err(|error| format!("{} is not a template: {error}", manifest.display()))?;

    info_from_document(root, &document)
}

fn info_from_document(root: &Path, document: &Value) -> Result<TemplateInfo, String> {
    if concat_project::from_document(document).is_none() {
        return Err("the template is not a readable project document".to_owned());
    }
    let video = document
        .get("video")
        .ok_or("the template names no output format")?;
    let dimension = |field: &str| {
        video
            .get(field)
            .and_then(Value::as_u64)
            .and_then(|value| u32::try_from(value).ok())
            .filter(|value| *value > 0)
            .ok_or_else(|| format!("the template has no usable {field}"))
    };
    let rate = |field: &str| {
        video
            .get(field)
            .and_then(Value::as_i64)
            .filter(|value| *value > 0)
            .ok_or_else(|| format!("the template has no usable {field}"))
    };

    Ok(TemplateInfo {
        path: root.to_string_lossy().into_owned(),
        name: document
            .get("name")
            .and_then(Value::as_str)
            .unwrap_or("Template")
            .to_owned(),
        width: dimension("width")?,
        height: dimension("height")?,
        rate_num: rate("rateNum")?,
        rate_den: rate("rateDen")?,
        slots: slots_of(document),
        has_poster: root.join(POSTER).exists(),
    })
}

/// The placeholder media of a document, ordered by when each first appears
/// on the active timeline - the order a user fills them in.
///
/// Typed through the engine's own reader: a schema change breaks this at
/// compile time, not as a gallery that silently shows no slots.
fn slots_of(document: &Value) -> Vec<SlotInfo> {
    let Some(project) = concat_project::from_document(document) else {
        return Vec::new();
    };
    let clips = project
        .timelines
        .iter()
        .find(|timeline| timeline.id == project.active_timeline_id)
        .or_else(|| project.timelines.first())
        .map(|timeline| timeline.clips.as_slice())
        .unwrap_or(&[]);

    let mut slots: Vec<(f64, SlotInfo)> = Vec::new();
    for item in &project.media {
        if !item.placeholder {
            continue;
        }

        let mut first = f64::MAX;
        let mut seconds = 0.0;
        for clip in clips.iter().filter(|clip| clip.media_id == item.id) {
            first = first.min(clip.start);
            seconds += clip.duration;
        }

        slots.push((
            first,
            SlotInfo {
                media_id: item.id.clone(),
                name: item.name.clone(),
                kind: item.kind,
                seconds,
            },
        ));
    }
    slots.sort_by(|(left, _), (right, _)| left.total_cmp(right));
    slots.into_iter().map(|(_, slot)| slot).collect()
}

/// Unpacks a template into a fresh project with every slot filled.
///
/// The fills go through the engine as one `Batch` of `FillSlot` commands, so
/// the semantics live in `concat-project` and a half-fillable set of media
/// leaves no half-made project behind.
pub fn instantiate(
    template: &str,
    location: &str,
    name: &str,
    fills: Vec<SlotFill>,
) -> Result<projects::ProjectInfo, String> {
    let bundle = PathBuf::from(template);
    let manifest = bundle.join(MANIFEST);
    let bytes = std::fs::read(&manifest)
        .map_err(|error| format!("could not read {}: {error}", manifest.display()))?;
    let mut document: Value = serde_json::from_slice(&bytes)
        .map_err(|error| format!("{} is not a template: {error}", manifest.display()))?;
    let info = info_from_document(&bundle, &document)?;
    let requested: HashSet<String> = fills.iter().map(|fill| fill.media_id.clone()).collect();
    if requested.len() != fills.len()
        || requested.len() != info.slots.len()
        || info
            .slots
            .iter()
            .any(|slot| !requested.contains(slot.media_id.as_str()))
    {
        return Err("every template slot must be filled exactly once".to_owned());
    }
    for fill in &fills {
        let slot = info
            .slots
            .iter()
            .find(|slot| slot.media_id == fill.media_id)
            .ok_or("an unknown template slot was supplied")?;
        if slot.kind != fill.item.kind {
            return Err(format!(
                "the selected media does not match slot {:?}",
                slot.name
            ));
        }
    }

    // Fill and validate the in-memory document before creating any project.
    // Imported templates do not carry the source project's identity.
    if let Some(object) = document.as_object_mut() {
        object.remove(crate::project_identity::FIELD);
    }
    let mut editor = Editor::from_document(&document)
        .ok_or("this template holds a document this build cannot read")?;
    // A template saved before an effect was retired opens the way a
    // project does: its links read as links to the stand-ins.
    let catalogue = concat_effects::Catalogue::builtin();
    editor.upgrade_links(|link| catalogue.upgrade(link));
    if !fills.is_empty() {
        editor
            .apply(Command::Batch {
                commands: fills
                    .into_iter()
                    .map(|fill| Command::FillSlot {
                        media_id: fill.media_id,
                        item: fill.item,
                    })
                    .collect(),
            })
            .map_err(|error| format!("could not fill the template: {error}"))?;
    }

    let parent = Path::new(location);
    std::fs::create_dir_all(parent)
        .map_err(|error| format!("could not prepare the project location: {error}"))?;
    let destination = parent.join(projects::folder_name(name));
    let stage = tempfile::Builder::new()
        .prefix(".bkcut-template-project-")
        .tempdir_in(parent)
        .map_err(|error| format!("could not prepare the project: {error}"))?;
    let mut project = projects::create(
        &stage.path().to_string_lossy(),
        name,
        info.width,
        info.height,
        info.rate_num,
        info.rate_den,
        editor.project().active().video.canvas,
    )?;
    let root = PathBuf::from(&project.path);
    let identity = crate::project_identity::read_persisted(&root)?
        .ok_or("the newly created project has no persistent identity")?;
    let settings = DocumentSettings {
        name: project.name.clone(),
        width: info.width,
        height: info.height,
        rate_num: info.rate_num,
        rate_den: info.rate_den,
        canvas: editor.project().active().video.canvas,
    };
    let mut document = editor.to_document(&settings);
    document[crate::project_identity::FIELD] = identity.into();
    // Copy only referenced design assets. Reject traversal, absolute paths,
    // symlinks and junctions rather than copying unrelated files from a bundle.
    let fill_ids = requested;
    for section in ["media", "fonts"] {
        if let Some(items) = document.get_mut(section).and_then(Value::as_array_mut) {
            for item in items {
                if section == "media"
                    && item
                        .get("id")
                        .and_then(Value::as_str)
                        .is_some_and(|id| fill_ids.contains(id))
                {
                    continue; // selected files were probed by the API
                }
                let path = item
                    .get("path")
                    .and_then(Value::as_str)
                    .ok_or("a template asset has no file")?;
                let relative = checked_bundle_asset(&bundle, path)?;
                let target = root.join(&relative);
                if let Some(parent) = target.parent() {
                    std::fs::create_dir_all(parent)
                        .map_err(|error| format!("could not prepare bundled assets: {error}"))?;
                }
                std::fs::copy(bundle.join(&relative), &target)
                    .map_err(|error| format!("could not copy a template asset: {error}"))?;
                item["path"] =
                    Value::String(destination.join(relative).to_string_lossy().into_owned());
            }
        }
    }
    projects::save(&project.path, &document)?;
    if regular_file(&bundle.join(POSTER)).is_ok() {
        let cache = root.join("cache");
        let _ = std::fs::create_dir_all(&cache);
        let _ = std::fs::copy(bundle.join(POSTER), cache.join("preview.jpg"));
    }
    publish_directory(&root, &destination)
        .map_err(|error| format!("could not publish the project: {error}"))?;
    project.path = destination.to_string_lossy().into_owned();
    Ok(project)
}

fn regular_file(path: &Path) -> Result<(), String> {
    let metadata = std::fs::symlink_metadata(path)
        .map_err(|error| format!("could not read a template asset: {error}"))?;
    if !metadata.is_file() || is_link(&metadata) {
        return Err("template assets must be ordinary files".to_owned());
    }
    Ok(())
}

fn is_link(metadata: &std::fs::Metadata) -> bool {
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

fn checked_bundle_asset(bundle: &Path, path: &str) -> Result<PathBuf, String> {
    let relative = Path::new(path);
    let mut components = relative.components();
    if components.next() != Some(Component::Normal(ASSETS.as_ref()))
        || !components
            .clone()
            .all(|part| matches!(part, Component::Normal(_)))
        || components.clone().next().is_none()
    {
        return Err("template asset paths must stay inside assets/".to_owned());
    }
    let mut current = bundle.join(ASSETS);
    let parent = std::fs::symlink_metadata(&current)
        .map_err(|error| format!("could not read template assets: {error}"))?;
    if !parent.is_dir() || is_link(&parent) {
        return Err("template asset directories cannot be links".to_owned());
    }
    let pieces: Vec<_> = components.collect();
    for (index, part) in pieces.iter().enumerate() {
        current.push(part.as_os_str());
        if index + 1 == pieces.len() {
            regular_file(&current)?;
        } else {
            let metadata = std::fs::symlink_metadata(&current)
                .map_err(|error| format!("could not read a template asset directory: {error}"))?;
            if !metadata.is_dir() || is_link(&metadata) {
                return Err("template asset directories cannot be links".to_owned());
            }
        }
    }
    Ok(relative.to_owned())
}

/// Atomic no-replace publication. A competing existing directory, even an
/// empty one, is never replaced or removed. Unsupported kernels fail closed.
pub(crate) fn publish_directory(source: &Path, destination: &Path) -> std::io::Result<()> {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        let source: Vec<u16> = source.as_os_str().encode_wide().chain(Some(0)).collect();
        let destination: Vec<u16> = destination
            .as_os_str()
            .encode_wide()
            .chain(Some(0))
            .collect();
        // SAFETY: both paths are NUL-terminated and live for the call. No
        // REPLACE_EXISTING flag is set, so an existing target is untouched.
        let moved = unsafe {
            windows_sys::Win32::Storage::FileSystem::MoveFileExW(
                source.as_ptr(),
                destination.as_ptr(),
                windows_sys::Win32::Storage::FileSystem::MOVEFILE_WRITE_THROUGH,
            )
        };
        if moved != 0 {
            Ok(())
        } else {
            Err(std::io::Error::last_os_error())
        }
    }
    #[cfg(any(target_os = "linux", target_os = "android"))]
    {
        use std::{ffi::CString, os::unix::ffi::OsStrExt};
        let source = CString::new(source.as_os_str().as_bytes())
            .map_err(|_| std::io::ErrorKind::InvalidInput)?;
        let destination = CString::new(destination.as_os_str().as_bytes())
            .map_err(|_| std::io::ErrorKind::InvalidInput)?;
        // SAFETY: valid C strings outlive the syscall. RENAME_NOREPLACE is
        // enforced by the filesystem, not by a racy pre-existence check.
        let moved = unsafe {
            libc::syscall(
                libc::SYS_renameat2,
                libc::AT_FDCWD,
                source.as_ptr(),
                libc::AT_FDCWD,
                destination.as_ptr(),
                libc::RENAME_NOREPLACE,
            )
        };
        if moved == 0 {
            Ok(())
        } else {
            Err(std::io::Error::last_os_error())
        }
    }
    #[cfg(any(target_os = "macos", target_os = "ios"))]
    {
        use std::{ffi::CString, os::unix::ffi::OsStrExt};
        let source = CString::new(source.as_os_str().as_bytes())
            .map_err(|_| std::io::ErrorKind::InvalidInput)?;
        let destination = CString::new(destination.as_os_str().as_bytes())
            .map_err(|_| std::io::ErrorKind::InvalidInput)?;
        // SAFETY: valid C strings outlive this exclusive directory rename.
        let moved =
            unsafe { libc::renamex_np(source.as_ptr(), destination.as_ptr(), libc::RENAME_EXCL) };
        if moved == 0 {
            Ok(())
        } else {
            Err(std::io::Error::last_os_error())
        }
    }
    #[cfg(not(any(
        windows,
        target_os = "linux",
        target_os = "android",
        target_os = "macos",
        target_os = "ios"
    )))]
    {
        let _ = (source, destination);
        Err(std::io::ErrorKind::Unsupported.into())
    }
}

/// Removes one template bundle for good.
///
/// Only ever a folder inside the templates directory that actually holds a
/// manifest - this function deletes recursively, and a stray path here would
/// be a catastrophe, so it is checked rather than trusted.
pub fn delete(config: &Path, path: &str) -> Result<(), String> {
    let target = PathBuf::from(path);
    let library = templates_dir(config);
    let (Ok(target), Ok(library)) = (target.canonicalize(), library.canonicalize()) else {
        return Err(format!("{path} is not a template"));
    };
    if !target.starts_with(&library) || target == library || !target.join(MANIFEST).is_file() {
        return Err(format!("{path} is not a template"));
    }
    std::fs::remove_dir_all(&target)
        .map_err(|error| format!("could not delete {}: {error}", target.display()))
}

/// The poster bytes for one bundle, or an error the caller treats as "no art".
pub fn poster(path: &str) -> Result<Vec<u8>, String> {
    std::fs::read(Path::new(path).join(POSTER))
        .map_err(|error| format!("no poster for {path}: {error}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use concat_project::model::MediaKind;
    use serde_json::json;

    fn template_document() -> Value {
        json!({
            "concat": "0.1.0", "version": 1, "name": "Beat Intro",
            "video": { "width": 1920, "height": 1080, "rateNum": 30, "rateDen": 1 },
            "media": [
                { "id": "m1", "path": "", "name": "A-roll", "duration": 4.0, "kind": "video",
                  "hasAudio": true, "placeholder": true },
                { "id": "m2", "path": "", "name": "B-roll", "duration": 2.0, "kind": "video",
                  "hasAudio": false, "placeholder": true }
            ],
            "tracks": [{ "id": "T1", "name": "Track 1", "visible": true, "muted": false }],
            "clips": [
                { "id": "c2", "trackId": "T1", "mediaId": "m2", "name": "B-roll",
                  "kind": "video", "start": 4.0, "duration": 2.0, "sourceStart": 0.0,
                  "volume": 1.0, "fadeIn": 0.0, "fadeOut": 0.0, "scale": 1.0,
                  "offsetX": 0.0, "offsetY": 0.0, "rotation": 0.0, "opacity": 1.0,
                  "speed": 1.0, "preservePitch": true, "filters": [], "videoEffects": [] },
                { "id": "c1", "trackId": "T1", "mediaId": "m1", "name": "A-roll",
                  "kind": "video", "start": 0.0, "duration": 4.0, "sourceStart": 1.0,
                  "volume": 1.0, "fadeIn": 0.0, "fadeOut": 0.0, "scale": 1.0,
                  "offsetX": 0.0, "offsetY": 0.0, "rotation": 0.0, "opacity": 1.0,
                  "speed": 1.0, "preservePitch": true, "filters": [], "videoEffects": [] }
            ]
        })
    }

    fn fill(media_id: &str, path: &str, duration: f64) -> SlotFill {
        SlotFill {
            media_id: media_id.to_owned(),
            item: concat_project::commands::NewMedia {
                path: path.to_owned(),
                name: path.rsplit('/').next().unwrap_or(path).to_owned(),
                duration: Some(duration),
                kind: MediaKind::Video,
                width: Some(1920),
                height: Some(1080),
                frame_rate: Some(30.0),
                frame_rate_fraction: Some("30/1".to_owned()),
                video_codec: Some("h264".to_owned()),
                audio_codec: None,
                has_audio: false,
                audio_tracks: Vec::new(),
                origin: None,
                color_space: Default::default(),
            },
        }
    }

    #[test]
    fn slots_come_back_in_timeline_order() {
        // c2 is listed first but starts later; the fill order is by time.
        let slots = slots_of(&template_document());
        assert_eq!(slots.len(), 2);
        assert_eq!(slots[0].media_id, "m1");
        assert_eq!(slots[0].seconds, 4.0);
        assert_eq!(slots[1].media_id, "m2");
    }

    #[test]
    fn saving_packs_a_bundle_and_it_round_trips() {
        let scratch = std::env::temp_dir().join("concat-template-save-test");
        let _ = std::fs::remove_dir_all(&scratch);
        let config = scratch.join("config");
        let project = scratch.join("project");
        std::fs::create_dir_all(&project).expect("scratch dirs");

        // A real file for the bundled music; the placeholder needs none.
        let music = project.join("music.mp3");
        std::fs::write(&music, b"not really an mp3").expect("writes");

        let mut document = template_document();
        let original_identity = crate::project_identity::new().unwrap();
        document[crate::project_identity::FIELD] = original_identity.clone().into();
        {
            let media = document["media"].as_array_mut().expect("media");
            // m1 stays a placeholder; m2 becomes ordinary bundled media.
            media[1]["placeholder"] = Value::Bool(false);
            media[1]["path"] = Value::String(music.to_string_lossy().into_owned());
            media[1]["kind"] = Value::String("audio".to_owned());
        }

        let settings = DocumentSettings {
            canvas: [0, 0, 0, 255],
            name: "Beat Intro".to_owned(),
            width: 1920,
            height: 1080,
            rate_num: 30,
            rate_den: 1,
        };
        let info = save(
            &config,
            &document,
            &settings,
            &project.to_string_lossy(),
            "Beat Intro",
        )
        .expect("saves");
        assert_eq!(info.name, "Beat Intro");
        assert_eq!(info.slots.len(), 1, "only the placeholder is a slot");
        assert_eq!(info.slots[0].media_id, "m1");

        // The same name again is refused, not overwritten.
        assert!(
            save(
                &config,
                &document,
                &settings,
                &project.to_string_lossy(),
                "Beat Intro"
            )
            .is_err()
        );

        let bundle = PathBuf::from(&info.path);
        let packed: Value =
            serde_json::from_slice(&std::fs::read(bundle.join(MANIFEST)).expect("manifest"))
                .expect("parses");
        let media = packed["media"].as_array().expect("media");
        assert!(packed.get(crate::project_identity::FIELD).is_none());
        assert_eq!(media[0]["path"], "", "the placeholder's path is blanked");
        let bundled = media[1]["path"].as_str().expect("path");
        assert!(
            bundled.starts_with("assets/"),
            "bundled media went relative: {bundled}"
        );
        assert!(
            bundle.join(bundled).is_file(),
            "and the file really is in the bundle"
        );

        assert_eq!(list(&config).len(), 1, "the library sees it");

        // An old/imported bundle that retained a source ID still creates a
        // distinct project rather than sharing the source's independent data.
        let mut older_bundle = packed.clone();
        older_bundle[crate::project_identity::FIELD] = original_identity.clone().into();
        std::fs::write(
            bundle.join(MANIFEST),
            serde_json::to_vec(&older_bundle).unwrap(),
        )
        .unwrap();

        // And it instantiates: the asset lands in the project, absolute.
        let location = scratch.join("projects");
        std::fs::create_dir_all(&location).expect("scratch dir");
        let made = instantiate(
            &info.path,
            &location.to_string_lossy(),
            "From bundle",
            vec![fill("m1", "/mine/clip.mp4", 6.0)],
        )
        .expect("instantiates");

        let opened = projects::read_document(&made.path)
            .expect("reads back")
            .expect("a document");
        let new_identity = crate::project_identity::from_document(&opened)
            .unwrap()
            .unwrap();
        assert_ne!(new_identity, original_identity);
        let media = opened["media"].as_array().expect("media");
        let sound = media[1]["path"].as_str().expect("path");
        assert!(
            Path::new(sound).is_absolute() && Path::new(sound).is_file(),
            "the bundled asset was copied into the project and repointed: {sound}"
        );

        let _ = std::fs::remove_dir_all(&scratch);
    }

    #[test]
    fn instantiating_fills_through_the_engine() {
        let scratch = std::env::temp_dir().join("concat-template-test");
        let _ = std::fs::remove_dir_all(&scratch);
        let bundle = scratch.join("templates").join("Beat Intro");
        std::fs::create_dir_all(&bundle).expect("scratch dir");
        std::fs::write(
            bundle.join(MANIFEST),
            serde_json::to_vec(&template_document()).expect("encodes"),
        )
        .expect("writes");

        let projects_dir = scratch.join("projects");
        std::fs::create_dir_all(&projects_dir).expect("scratch dir");
        let location = projects_dir.to_string_lossy().into_owned();

        // Missing a slot is refused before any folder is written.
        let refused = instantiate(
            &bundle.to_string_lossy(),
            &location,
            "Missing",
            vec![fill("m1", "/mine/a.mp4", 9.0)],
        );
        assert!(refused.unwrap_err().contains("slot"));

        let project = instantiate(
            &bundle.to_string_lossy(),
            &location,
            "My edit",
            vec![
                fill("m1", "/mine/a.mp4", 9.0),
                fill("m2", "/mine/b.mp4", 9.0),
            ],
        )
        .expect("instantiates");
        assert_eq!((project.width, project.height), (1920, 1080));

        let document = projects::read_document(&project.path)
            .expect("reads back")
            .expect("a document");
        let media = document["media"].as_array().expect("media");
        assert!(media.iter().all(|item| {
            !item
                .get("placeholder")
                .and_then(Value::as_bool)
                .unwrap_or(false)
        }));
        assert_eq!(media[0]["path"], "/mine/a.mp4");
        // The slot kept the template's timing; the in-point reset (c1 had 1.0).
        let clips = document["clips"].as_array().expect("clips");
        let c1 = clips.iter().find(|clip| clip["id"] == "c1").expect("c1");
        assert_eq!(c1["start"], 0.0);
        assert_eq!(c1["duration"], 4.0);
        assert_eq!(c1["sourceStart"], 0.0);

        let _ = std::fs::remove_dir_all(&scratch);
    }

    fn test_bundle(root: &Path, document: &Value) -> PathBuf {
        let bundle = root.join("bundle");
        std::fs::create_dir_all(&bundle).unwrap();
        std::fs::write(bundle.join(MANIFEST), serde_json::to_vec(document).unwrap()).unwrap();
        bundle
    }

    fn test_settings() -> DocumentSettings {
        DocumentSettings {
            name: "Original".to_owned(),
            width: 1920,
            height: 1080,
            rate_num: 30,
            rate_den: 1,
            canvas: [0, 0, 0, 255],
        }
    }

    #[test]
    fn slot_selection_only_changes_the_saved_template_copy() {
        let scratch = tempfile::tempdir().unwrap();
        let source = scratch.path().join("original");
        std::fs::create_dir(&source).unwrap();
        let source_file = source.join("media.mp4");
        std::fs::write(&source_file, b"original media remains").unwrap();
        let mut document = template_document();
        for item in document["media"].as_array_mut().unwrap() {
            item["placeholder"] = false.into();
            item["path"] = source_file.to_string_lossy().as_ref().into();
        }
        let original = serde_json::to_vec(&document).unwrap();
        let info = save_with_slots(
            &scratch.path().join("config"),
            &document,
            &test_settings(),
            &source.to_string_lossy(),
            "Reusable",
            Some(&["m1".to_owned()]),
        )
        .unwrap();
        assert_eq!(info.slots.len(), 1);
        assert_eq!(info.slots[0].media_id, "m1");
        assert_eq!(serde_json::to_vec(&document).unwrap(), original);
        assert_eq!(
            std::fs::read(&source_file).unwrap(),
            b"original media remains"
        );
        let saved: Value =
            serde_json::from_slice(&std::fs::read(Path::new(&info.path).join(MANIFEST)).unwrap())
                .unwrap();
        assert_eq!(saved["media"][0]["path"], "");
        assert!(
            saved["media"][1]["path"]
                .as_str()
                .unwrap()
                .starts_with("assets/")
        );
    }

    #[test]
    fn invalid_slot_selection_cannot_publish_a_template() {
        let scratch = tempfile::tempdir().unwrap();
        let config = scratch.path().join("config");
        for slots in [
            vec!["m1".to_owned(), "m1".to_owned()],
            vec!["missing".to_owned()],
        ] {
            assert!(
                save_with_slots(
                    &config,
                    &template_document(),
                    &test_settings(),
                    &scratch.path().to_string_lossy(),
                    "Invalid",
                    Some(&slots)
                )
                .is_err()
            );
            assert_eq!(
                std::fs::read_dir(templates_dir(&config)).unwrap().count(),
                0
            );
        }
    }

    #[test]
    fn failed_asset_copy_leaves_no_partial_template() {
        let scratch = tempfile::tempdir().unwrap();
        let config = scratch.path().join("config");
        let mut document = template_document();
        document["media"][0]["placeholder"] = false.into();
        document["media"][0]["path"] = scratch
            .path()
            .join("missing.mp4")
            .to_string_lossy()
            .as_ref()
            .into();
        assert!(
            save(
                &config,
                &document,
                &test_settings(),
                &scratch.path().to_string_lossy(),
                "Broken"
            )
            .is_err()
        );
        assert_eq!(
            std::fs::read_dir(templates_dir(&config)).unwrap().count(),
            0
        );
    }

    #[test]
    fn duplicate_unknown_missing_or_wrong_kind_fills_make_no_project() {
        let scratch = tempfile::tempdir().unwrap();
        let bundle = test_bundle(scratch.path(), &template_document());
        let location = scratch.path().join("projects");
        std::fs::create_dir(&location).unwrap();
        let mut wrong_kind = fill("m1", "/media/a.wav", 9.0);
        wrong_kind.item.kind = MediaKind::Audio;
        let cases = [
            vec![fill("m1", "/media/a.mp4", 9.0)],
            vec![
                fill("m1", "/media/a.mp4", 9.0),
                fill("m1", "/media/b.mp4", 9.0),
            ],
            vec![
                fill("m1", "/media/a.mp4", 9.0),
                fill("unknown", "/media/b.mp4", 9.0),
            ],
            vec![wrong_kind, fill("m2", "/media/b.mp4", 9.0)],
        ];
        for fills in cases {
            assert!(
                instantiate(
                    &bundle.to_string_lossy(),
                    &location.to_string_lossy(),
                    "Failed",
                    fills
                )
                .is_err()
            );
            assert_eq!(std::fs::read_dir(&location).unwrap().count(), 0);
        }
    }

    #[test]
    fn missing_or_escaping_bundled_assets_leave_no_project() {
        let scratch = tempfile::tempdir().unwrap();
        let mut document = template_document();
        document["media"][1]["placeholder"] = false.into();
        let location = scratch.path().join("projects");
        std::fs::create_dir(&location).unwrap();
        for path in [
            "assets/missing.mp4",
            "assets/../outside.mp4",
            "/outside.mp4",
        ] {
            document["media"][1]["path"] = path.into();
            let bundle = test_bundle(scratch.path(), &document);
            assert!(
                instantiate(
                    &bundle.to_string_lossy(),
                    &location.to_string_lossy(),
                    "Failed",
                    vec![fill("m1", "/media/a.mp4", 9.0)]
                )
                .is_err()
            );
            assert_eq!(std::fs::read_dir(&location).unwrap().count(), 0);
        }
    }

    #[test]
    fn publication_preserves_an_existing_empty_directory() {
        let scratch = tempfile::tempdir().unwrap();
        let source = scratch.path().join("prepared");
        let target = scratch.path().join("existing");
        std::fs::create_dir(&source).unwrap();
        std::fs::create_dir(&target).unwrap();
        std::fs::write(source.join("new"), b"new contents").unwrap();
        assert!(publish_directory(&source, &target).is_err());
        assert_eq!(std::fs::read_dir(&target).unwrap().count(), 0);
        assert_eq!(std::fs::read(source.join("new")).unwrap(), b"new contents");
    }

    #[test]
    fn colliding_project_keeps_its_contents_and_discards_only_staging() {
        let scratch = tempfile::tempdir().unwrap();
        let bundle = test_bundle(scratch.path(), &template_document());
        let location = scratch.path().join("projects");
        let target = location.join("Existing");
        std::fs::create_dir_all(&target).unwrap();
        std::fs::write(target.join("keep"), b"user contents").unwrap();
        assert!(
            instantiate(
                &bundle.to_string_lossy(),
                &location.to_string_lossy(),
                "Existing",
                vec![
                    fill("m1", "/media/a.mp4", 9.0),
                    fill("m2", "/media/b.mp4", 9.0)
                ]
            )
            .is_err()
        );
        assert_eq!(
            std::fs::read(target.join("keep")).unwrap(),
            b"user contents"
        );
        assert_eq!(std::fs::read_dir(&location).unwrap().count(), 1);
        assert_eq!(std::fs::read_dir(&target).unwrap().count(), 1);
    }

    #[test]
    fn concurrent_publication_has_one_winner_without_overwriting() {
        let scratch = tempfile::tempdir().unwrap();
        let target = scratch.path().join("published");
        let barrier = std::sync::Arc::new(std::sync::Barrier::new(2));
        let mut workers = Vec::new();
        for name in ["one", "two"] {
            let source = scratch.path().join(name);
            std::fs::create_dir(&source).unwrap();
            std::fs::write(source.join("owner"), name.as_bytes()).unwrap();
            let target = target.clone();
            let barrier = barrier.clone();
            workers.push(std::thread::spawn(move || {
                barrier.wait();
                (name, publish_directory(&source, &target).is_ok())
            }));
        }
        let results: Vec<_> = workers
            .into_iter()
            .map(|worker| worker.join().unwrap())
            .collect();
        assert_eq!(results.iter().filter(|(_, won)| *won).count(), 1);
        let winner = results.iter().find(|(_, won)| *won).unwrap().0;
        let loser = results.iter().find(|(_, won)| !*won).unwrap().0;
        assert_eq!(
            std::fs::read(target.join("owner")).unwrap(),
            winner.as_bytes()
        );
        assert_eq!(
            std::fs::read(scratch.path().join(loser).join("owner")).unwrap(),
            loser.as_bytes()
        );
    }
}

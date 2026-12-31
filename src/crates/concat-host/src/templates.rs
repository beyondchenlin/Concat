// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! Template bundles on disk.
//!
//! A template is a folder in the app config directory's `templates/`:
//!
//! - `template.json` - the bundle's name and frame, as a project's manifest
//!   holds them.
//! - `template.concat` - an ordinary project document whose placeholder
//!   media have blank paths, and whose bundled media and fonts - the music,
//!   overlays and faces that are part of the design - have paths relative
//!   to the bundle (`assets/...`).
//! - `assets/` - those bundled files, copied in at save time.
//! - `poster.jpg` - a frame of the edit, for the gallery card.
//!
//! Saving packs the open project into a bundle; instantiating unpacks one
//! into a fresh project folder and fills every slot with the user's media
//! through the document's own command (`FillSlot` in a batch), so what a
//! fill means is defined in one place, and the editor never opens on a
//! slot with a dead path.

use std::{
    collections::HashSet,
    path::{Component, Path, PathBuf},
};

use concat_doc::commands::{self, Command};
use concat_doc::model::{Frame, Media, MediaId, Model};
use concat_doc::{Document, Origin};
use serde::{Deserialize, Serialize};

use crate::{media, projects};

const MANIFEST: &str = "template.json";
const DOCUMENT: &str = "template.concat";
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
    /// The placeholder file's id in the template document.
    pub media_id: String,
    /// The placeholder's name, as the creator labelled it.
    pub name: String,
    /// What kind of file the slot wants.
    pub kind: media::FileKind,
    /// Timeline seconds this slot covers, summed over its clips.
    pub seconds: f64,
}

/// The user's file for one slot, straight from a probe.
#[derive(Clone, Debug)]
pub struct SlotFill {
    /// Which slot.
    pub media_id: MediaId,
    /// What fills it.
    pub item: Media,
}

/// A bundle's name and frame.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Manifest {
    name: String,
    width: u32,
    height: u32,
    rate_num: i64,
    rate_den: i64,
}

/// Where the library lives under the config directory.
pub fn templates_dir(config: &Path) -> PathBuf {
    config.join("templates")
}

/// Packs the given document into a new template bundle, in `frame`.
///
/// `project_path` is where the document's media paths currently resolve; it
/// also donates the poster frame. Refuses a name that already exists rather
/// than overwriting someone's work.
pub fn save(
    config: &Path,
    document: &Document<Model>,
    frame: &Frame,
    project_path: &str,
    name: &str,
) -> Result<TemplateInfo, String> {
    save_with_slots(config, document, frame, project_path, name, None)
}

/// Saves a template from a document snapshot. An explicit slot selection only
/// changes this snapshot; the source project and its undo history stay intact.
pub fn save_with_slots(
    config: &Path,
    document: &Document<Model>,
    frame: &Frame,
    project_path: &str,
    name: &str,
    slots: Option<&[String]>,
) -> Result<TemplateInfo, String> {
    if name.trim().is_empty() {
        return Err("Template name is empty.".into());
    }
    if !document.held.is_empty() {
        return Err("A template cannot safely package unreadable records.".into());
    }
    let selected = slots
        .map(|ids| {
            let parsed: HashSet<MediaId> = ids
                .iter()
                .map(|id| id.parse::<MediaId>().map_err(|e| e.to_string()))
                .collect::<Result<_, _>>()?;
            if parsed.len() != ids.len() || parsed.iter().any(|id| !document.media.contains(*id)) {
                return Err("Template slots must name distinct existing media.".into());
            }
            Ok::<_, String>(parsed)
        })
        .transpose()?;
    let document = crate::project_identity::without_native_identity(document.clone())?;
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

    // Placeholder media loses its path - it was the creator's own footage,
    // standing in. Everything else is part of the design and ships in the
    // bundle, referenced relative to it.
    let mut draft = document.begin("Pack template", Origin(0));
    let ids: Vec<MediaId> = draft.media.ids().collect();
    for id in ids {
        let Some(item) = draft.media.get(id).cloned() else {
            continue;
        };
        let placeholder = selected
            .as_ref()
            .map_or(item.placeholder, |ids| ids.contains(&id));
        if matches!(item.kind, concat_doc::model::MediaKind::Unknown(_)) {
            return Err("A template cannot package an unknown media type.".into());
        }
        let path = if placeholder {
            String::new()
        } else {
            bundle_file(
                &assets,
                &id.to_string(),
                &resolve_asset(project_path, &item.path)?,
            )?
        };
        draft
            .media
            .update(id, |item| {
                item.path = path;
                item.placeholder = placeholder;
            })
            .map_err(|error| error.to_string())?;
    }
    let mut fonts = draft.fonts.clone();
    for (index, font) in fonts.iter_mut().enumerate() {
        font.path = bundle_file(
            &assets,
            &format!("font{index}"),
            &resolve_asset(project_path, &font.path)?,
        )?;
    }
    draft.fonts = fonts;
    let packed = draft
        .commit()
        .map_err(|error| format!("the template could not be packed: {error}"))?
        .into_document();

    write_manifest(
        &root,
        &Manifest {
            name: name.to_owned(),
            width: frame.width.get(),
            height: frame.height.get(),
            rate_num: i64::from(frame.rate.num()),
            rate_den: i64::from(frame.rate.den()),
        },
    )?;
    concat_doc::save::save_document(&root.join(DOCUMENT), &packed)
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

fn write_manifest(root: &Path, manifest: &Manifest) -> Result<(), String> {
    let encoded = serde_json::to_vec_pretty(manifest)
        .map_err(|error| format!("could not encode the template: {error}"))?;
    std::fs::write(root.join(MANIFEST), encoded)
        .map_err(|error| format!("could not write the template: {error}"))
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
    copy_asset(Path::new(source), &destination)?;
    Ok(format!("{ASSETS}/{name}"))
}

fn resolve_asset(project_path: &str, path: &str) -> Result<String, String> {
    if path.is_empty() {
        return Err("Template asset has no file.".into());
    }
    let path = Path::new(path);
    let path = if path.is_absolute() {
        path.to_path_buf()
    } else {
        Path::new(project_path).join(path)
    };
    regular_file(&path)?;
    Ok(path.to_string_lossy().into_owned())
}

fn copy_asset(source: &Path, destination: &Path) -> Result<(), String> {
    regular_file(source)?;
    let mut input = std::fs::File::open(source).map_err(|e| e.to_string())?;
    let before = input.metadata().map_err(|e| e.to_string())?;
    if !before.is_file() || is_link(&before) {
        return Err("Unsafe template source.".into());
    }
    let mut output = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(destination)
        .map_err(|e| e.to_string())?;
    let count = std::io::copy(&mut input, &mut output).map_err(|e| e.to_string())?;
    output.sync_all().map_err(|e| e.to_string())?;
    let after = input.metadata().map_err(|e| e.to_string())?;
    if count != before.len()
        || after.len() != before.len()
        || after.modified().ok() != before.modified().ok()
    {
        return Err("Template asset changed while being copied.".into());
    }
    Ok(())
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

/// Read a bundle once. Older bundles are converted read-only by the actual
/// earlier-document importer, not by a second mutable editor.
fn read_bundle(root: &Path) -> Result<(Manifest, Document<Model>), String> {
    let m = root.join(MANIFEST);
    regular_file(&m)?;
    let bytes = std::fs::read(&m).map_err(|e| e.to_string())?;
    let file = root.join(DOCUMENT);
    let (manifest, document) = match std::fs::symlink_metadata(&file) {
        Ok(_) => {
            regular_file(&file)?;
            let manifest: Manifest = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
            let opened = concat_doc::file::read(&std::fs::read(&file).map_err(|e| e.to_string())?)
                .map_err(|e| e.to_string())?;
            if !opened.notes.is_empty() {
                return Err("Template requires explicit document recovery.".into());
            }
            (manifest, opened.document)
        }
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            let mut value: serde_json::Value =
                serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
            let info = projects::describe_manifest(&root.to_string_lossy(), &value)?;
            if value.get("version").is_none() {
                value["version"] = 1.into();
            }
            if !matches!(
                value.get("version").and_then(serde_json::Value::as_u64),
                Some(1 | 2)
            ) {
                return Err("Unsupported earlier template edition.".into());
            }
            crate::project_identity::from_document(&value)?;
            value
                .as_object_mut()
                .ok_or("Invalid template.")?
                .remove(crate::project_identity::FIELD);
            let opened = concat_import::import(&value.to_string()).map_err(|e| e.to_string())?;
            let manifest = Manifest {
                name: info.name,
                width: info.width,
                height: info.height,
                rate_num: info.rate_num,
                rate_den: info.rate_den,
            };
            (manifest, opened.document)
        }
        Err(e) => return Err(e.to_string()),
    };
    if manifest.width == 0
        || manifest.height == 0
        || manifest.rate_num <= 0
        || manifest.rate_den <= 0
        || !document.held.is_empty()
        || document.view.showing.is_none()
    {
        return Err("Template has invalid settings or unreadable records.".into());
    }
    Ok((manifest, document))
}

#[cfg(test)]
fn read_document(root: &Path) -> Result<Document<Model>, String> {
    read_bundle(root).map(|(_, doc)| doc)
}
fn info_of(root: &Path, manifest: Manifest, document: &Model) -> TemplateInfo {
    TemplateInfo {
        path: root.to_string_lossy().into_owned(),
        name: manifest.name,
        width: manifest.width,
        height: manifest.height,
        rate_num: manifest.rate_num,
        rate_den: manifest.rate_den,
        slots: slots_of(document),
        has_poster: regular_file(&root.join(POSTER)).is_ok(),
    }
}
fn read_info(root: &Path) -> Result<TemplateInfo, String> {
    let (manifest, document) = read_bundle(root)?;
    Ok(info_of(root, manifest, &document))
}

/// The placeholder media of a document, ordered by when each first appears
/// on the sequence showing - the order a user fills them in.
fn slots_of(document: &Model) -> Vec<SlotInfo> {
    let showing = document.view.showing;
    let mut slots: Vec<(concat_doc::Tick, SlotInfo)> = Vec::new();
    for (id, item) in document.media.iter() {
        if !item.placeholder {
            continue;
        }
        let mut first = concat_doc::Tick::MAX;
        let mut seconds = 0.0;
        for clip in document.items.index().using_media(id) {
            let Some(clip) = document.items.get(clip) else {
                continue;
            };
            let on_showing = document
                .lanes
                .get(clip.lane)
                .is_some_and(|lane| Some(lane.sequence) == showing);
            if !on_showing {
                continue;
            }
            first = first.min(clip.start);
            seconds += concat_doc::TickDur::from(clip.len).display_seconds();
        }
        let kind = match item.kind {
            concat_doc::model::MediaKind::Audio => media::FileKind::Audio,
            concat_doc::model::MediaKind::Image => media::FileKind::Image,
            _ => media::FileKind::Video,
        };
        slots.push((
            first,
            SlotInfo {
                media_id: id.to_string(),
                name: item.name.clone(),
                kind,
                seconds,
            },
        ));
    }
    slots.sort_by_key(|(first, _)| *first);
    slots.into_iter().map(|(_, slot)| slot).collect()
}

/// Unpacks a template into a fresh project with every slot filled.
///
/// The fills are one `Batch` of `FillSlot` commands, so the meaning lives
/// with the document and a half-fillable set of media leaves no half-made
/// project behind.
pub fn instantiate(
    template: &str,
    location: &str,
    name: &str,
    fills: Vec<SlotFill>,
) -> Result<projects::ProjectInfo, String> {
    let bundle = PathBuf::from(template);
    let (manifest, document) = read_bundle(&bundle)?;
    let info = info_of(&bundle, manifest, &document);
    let requested: HashSet<MediaId> = fills.iter().map(|fill| fill.media_id).collect();
    if requested.len() != fills.len()
        || requested.len() != info.slots.len()
        || info
            .slots
            .iter()
            .any(|slot| !requested.iter().any(|id| id.to_string() == slot.media_id))
    {
        return Err("Every template slot must be filled exactly once.".into());
    }
    for fill in &fills {
        let slot = document
            .media
            .get(fill.media_id)
            .ok_or("Unknown template slot.")?;
        if !slot.placeholder
            || slot.kind != fill.item.kind
            || fill.item.placeholder
            || fill.item.path.trim().is_empty()
        {
            return Err("Selected media does not match template slot.".into());
        }
    }
    let document = crate::project_identity::without_native_identity(document)?;
    let mut document = crate::session::upgrade_links(document).0;
    if !fills.is_empty() {
        let fill = Command::Batch {
            commands: fills
                .into_iter()
                .map(|f| Command::FillSlot {
                    media: f.media_id,
                    file: f.item,
                })
                .collect(),
        };
        document = commands::made(&document, &fill)
            .map_err(|e| e.to_string())?
            .0;
    }
    // The final paths are bound before publication. Only referenced design
    // assets are copied; caller-selected media remain external.
    let destination = std::path::absolute(location)
        .map_err(|e| e.to_string())?
        .join(projects::folder_name(name));
    let mut draft = document.begin("Unpack template", Origin(0));
    let ids: Vec<_> = draft.media.ids().collect();
    let mut assets = std::collections::BTreeSet::<PathBuf>::new();
    for id in ids {
        let item = draft.media.get(id).ok_or("Missing media row.")?;
        if requested.contains(&id) {
            continue;
        }
        if item.placeholder {
            return Err("Unfilled template slot.".into());
        }
        let relative = checked_bundle_asset(&bundle, &item.path)?;
        let path = destination.join(&relative).to_string_lossy().into_owned();
        assets.insert(relative);
        draft
            .media
            .update(id, |item| item.path = path)
            .map_err(|e| e.to_string())?;
    }
    let mut fonts = draft.fonts.clone();
    for font in &mut fonts {
        let relative = checked_bundle_asset(&bundle, &font.path)?;
        font.path = destination.join(&relative).to_string_lossy().into_owned();
        assets.insert(relative);
    }
    draft.fonts = fonts;
    let document = draft.commit().map_err(|e| e.to_string())?.into_document();
    let identity = crate::project_identity::new()?;
    let document = crate::project_identity::bind_native(document, &identity)?;
    projects::drafts::publish_pair(location, name, &document, None, |root, final_path| {
        if final_path != destination {
            return Err("Template destination changed.".into());
        }
        for relative in assets {
            // Recheck the source at use, and create only the owned output.
            checked_bundle_asset(&bundle, &relative.to_string_lossy())?;
            let target = root.join(&relative);
            std::fs::create_dir_all(target.parent().ok_or("Template asset has no parent.")?)
                .map_err(|e| e.to_string())?;
            copy_asset(&bundle.join(&relative), &target)?;
        }
        if regular_file(&bundle.join(POSTER)).is_ok() {
            let cache = root.join("cache");
            std::fs::create_dir(&cache).map_err(|e| e.to_string())?;
            copy_asset(&bundle.join(POSTER), &cache.join("preview.jpg"))?;
        }
        Ok(())
    })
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
    use crate::test_doc::{Doc, at, video};
    use concat_doc::model::{ItemId, MediaKind};

    /// A document with two slots: the A-roll at 0 for 4 s, the B-roll after
    /// it, the B-roll added to the bin first.
    fn template_document() -> (Doc, MediaId, MediaId) {
        let mut doc = Doc::new();
        let slot = |doc: &mut Doc, name: &str, seconds: f64| {
            let mut file = video("", seconds);
            file.name = name.to_owned();
            file.placeholder = true;
            doc.media(file)
        };
        let b = slot(&mut doc, "B-roll", 2.0);
        let a = slot(&mut doc, "A-roll", 4.0);
        doc.apply(Command::AddClipAtFirstFree {
            media: a,
            start: at(0.0),
        });
        doc.apply(Command::AddClipAtFirstFree {
            media: b,
            start: at(4.0),
        });
        (doc, a, b)
    }

    fn fill(media_id: MediaId, path: &str, seconds: f64) -> SlotFill {
        SlotFill {
            media_id,
            item: video(path, seconds),
        }
    }

    fn hd() -> Frame {
        Frame::hd()
    }

    #[test]
    fn slots_come_back_in_timeline_order() {
        let (doc, a, b) = template_document();
        let slots = slots_of(doc.model());
        assert_eq!(slots.len(), 2);
        assert_eq!(slots[0].media_id, a.to_string());
        assert_eq!(slots[0].seconds, 4.0);
        assert_eq!(slots[1].media_id, b.to_string());
    }

    #[test]
    fn saving_packs_a_bundle_and_instantiating_fills_it() {
        let scratch = tempfile::tempdir().expect("scratch");
        let config = scratch.path().join("config");
        let project = scratch.path().join("project");
        std::fs::create_dir_all(&project).expect("scratch dirs");
        // A real file for the bundled music; the placeholder needs none.
        let music = project.join("music.mp3");
        std::fs::write(&music, b"not really an mp3").expect("writes");

        let (mut doc, a, b) = template_document();
        doc.apply(Command::SetMediaPlaceholder {
            media: b,
            placeholder: false,
        });
        doc.apply(Command::UpdateMediaPath {
            media: b,
            path: music.to_string_lossy().into_owned(),
        });
        let original_identity = crate::project_identity::new().unwrap();
        doc.0 = crate::project_identity::bind_native(doc.0, &original_identity).unwrap();

        let info = save(
            &config,
            &doc.0,
            &hd(),
            &project.to_string_lossy(),
            "Beat Intro",
        )
        .expect("saves");
        assert_eq!(info.name, "Beat Intro");
        assert_eq!(info.slots.len(), 1, "only the placeholder is a slot");
        assert_eq!(info.slots[0].media_id, a.to_string());
        assert!(
            save(
                &config,
                &doc.0,
                &hd(),
                &project.to_string_lossy(),
                "Beat Intro"
            )
            .is_err(),
            "the same name again is refused, not overwritten"
        );
        let bundle = PathBuf::from(&info.path);
        let packed = read_document(&bundle).expect("reads");
        assert_eq!(packed.media.get(a).expect("a").path, "", "blanked");
        let bundled = packed.media.get(b).expect("b").path.clone();
        assert!(bundled.starts_with("assets/") && bundle.join(&bundled).is_file());
        assert_eq!(list(&config).len(), 1, "the library sees it");

        assert!(
            crate::project_identity::from_native(packed.tables())
                .unwrap()
                .is_none()
        );
        // An older native bundle that carried an identity cannot share it.
        let old = crate::project_identity::bind_native(packed, &original_identity).unwrap();
        std::fs::write(bundle.join(DOCUMENT), concat_doc::file::write(&old)).unwrap();
        let location = scratch.path().join("projects");
        std::fs::create_dir_all(&location).expect("scratch dir");
        let refused = instantiate(&info.path, &location.to_string_lossy(), "None", Vec::new());
        assert!(refused.unwrap_err().contains("slot"));
        let made = instantiate(
            &info.path,
            &location.to_string_lossy(),
            "From bundle",
            vec![fill(a, "/mine/clip.mp4", 6.0)],
        )
        .expect("instantiates");
        let opened = crate::session::read_document(Path::new(&made.path))
            .expect("reads back")
            .expect("a document");
        let new_identity = crate::project_identity::from_native(opened.tables())
            .unwrap()
            .unwrap();
        assert_ne!(new_identity, original_identity);
        let sound = &opened.media.get(b).expect("b").path;
        assert!(
            Path::new(sound).is_absolute() && Path::new(sound).is_file(),
            "{sound}"
        );
        let filled = opened.media.get(a).expect("a");
        assert!(!filled.placeholder && filled.path == "/mine/clip.mp4");
        assert_eq!(filled.kind, MediaKind::Video);
        // The slot's clip kept its place and length.
        let clip: ItemId = opened.items.index().using_media(a).next().expect("a clip");
        let clip = opened.items.get(clip).expect("there");
        assert_eq!(clip.start, at(0.0));
    }

    fn test_bundle(root: &Path, document: &Document<Model>) -> PathBuf {
        let bundle = root.join("bundle");
        std::fs::create_dir_all(&bundle).unwrap();
        let frame = &document
            .sequences
            .get(document.view.showing.unwrap())
            .unwrap()
            .frame;
        write_manifest(
            &bundle,
            &Manifest {
                name: "Original".into(),
                width: frame.width.get(),
                height: frame.height.get(),
                rate_num: frame.rate.num().into(),
                rate_den: frame.rate.den().into(),
            },
        )
        .unwrap();
        std::fs::write(bundle.join(DOCUMENT), concat_doc::file::write(document)).unwrap();
        bundle
    }
    #[test]
    fn slot_selection_only_changes_the_saved_template_copy() {
        let scratch = tempfile::tempdir().unwrap();
        let source = scratch.path().join("original");
        std::fs::create_dir(&source).unwrap();
        let file = source.join("media.mp4");
        std::fs::write(&file, b"original media remains").unwrap();
        let (mut doc, a, b) = template_document();
        for id in [a, b] {
            doc.apply(Command::SetMediaPlaceholder {
                media: id,
                placeholder: false,
            });
            doc.apply(Command::UpdateMediaPath {
                media: id,
                path: file.to_string_lossy().into_owned(),
            });
        }
        let original = doc.0.clone();
        let info = save_with_slots(
            &scratch.path().join("config"),
            &doc.0,
            &hd(),
            &source.to_string_lossy(),
            "Reusable",
            Some(&[a.to_string()]),
        )
        .unwrap();
        assert_eq!(info.slots.len(), 1);
        assert_eq!(info.slots[0].media_id, a.to_string());
        assert!(doc.0.same_content(&original));
        let packed = read_document(Path::new(&info.path)).unwrap();
        assert_eq!(packed.media.get(a).unwrap().path, "");
        assert!(packed.media.get(b).unwrap().path.starts_with("assets/"));
        assert_eq!(std::fs::read(file).unwrap(), b"original media remains");
    }
    #[test]
    fn invalid_slot_selection_cannot_publish_a_template() {
        let scratch = tempfile::tempdir().unwrap();
        let config = scratch.path().join("config");
        let (doc, a, _) = template_document();
        for slots in [vec![a.to_string(), a.to_string()], vec!["missing".into()]] {
            assert!(
                save_with_slots(
                    &config,
                    &doc.0,
                    &hd(),
                    &scratch.path().to_string_lossy(),
                    "Invalid",
                    Some(&slots)
                )
                .is_err()
            );
            assert!(list(&config).is_empty());
        }
    }
    #[test]
    fn failed_asset_copy_leaves_no_partial_template() {
        let scratch = tempfile::tempdir().unwrap();
        let config = scratch.path().join("config");
        let (mut doc, a, _) = template_document();
        doc.apply(Command::SetMediaPlaceholder {
            media: a,
            placeholder: false,
        });
        doc.apply(Command::UpdateMediaPath {
            media: a,
            path: scratch
                .path()
                .join("missing.mp4")
                .to_string_lossy()
                .into_owned(),
        });
        assert!(
            save(
                &config,
                &doc.0,
                &hd(),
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
        let (mut doc, a, b) = template_document();
        let bundle = test_bundle(scratch.path(), &doc.0);
        let location = scratch.path().join("projects");
        std::fs::create_dir(&location).unwrap();
        let mut wrong = fill(a, "/media/a.wav", 9.0);
        wrong.item.kind = MediaKind::Audio;
        let unknown = doc.media(video("other.mp4", 9.0));
        for fills in [
            vec![fill(a, "/media/a.mp4", 9.0)],
            vec![fill(a, "/media/a.mp4", 9.0), fill(a, "/media/b.mp4", 9.0)],
            vec![
                fill(a, "/media/a.mp4", 9.0),
                fill(unknown, "/media/b.mp4", 9.0),
            ],
            vec![wrong, fill(b, "/media/b.mp4", 9.0)],
        ] {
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
        let (mut doc, a, b) = template_document();
        doc.apply(Command::SetMediaPlaceholder {
            media: b,
            placeholder: false,
        });
        let location = scratch.path().join("projects");
        std::fs::create_dir(&location).unwrap();
        for path in [
            "assets/missing.mp4",
            "assets/../outside.mp4",
            "/outside.mp4",
        ] {
            doc.apply(Command::UpdateMediaPath {
                media: b,
                path: path.into(),
            });
            let bundle = test_bundle(scratch.path(), &doc.0);
            assert!(
                instantiate(
                    &bundle.to_string_lossy(),
                    &location.to_string_lossy(),
                    "Failed",
                    vec![fill(a, "/media/a.mp4", 9.0)]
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
        let (doc, a, b) = template_document();
        let bundle = test_bundle(scratch.path(), &doc.0);
        let location = scratch.path().join("projects");
        let target = location.join("Existing");
        std::fs::create_dir_all(&target).unwrap();
        std::fs::write(target.join("keep"), b"user contents").unwrap();
        assert!(
            instantiate(
                &bundle.to_string_lossy(),
                &location.to_string_lossy(),
                "Existing",
                vec![fill(a, "/media/a.mp4", 9.0), fill(b, "/media/b.mp4", 9.0)]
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

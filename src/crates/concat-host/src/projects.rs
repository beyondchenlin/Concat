// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah and Concat contributors

//! Project folders on disk, and the list of recently opened ones.
//!
//! A project is a directory containing `concat.json`. That file is written the
//! moment the project is created, so a project is a real thing from the start
//! rather than a promise the app keeps only if you remember to save.
//!
//! The recents list lives in the app's config directory, not in any project.
//! It describes this machine's history, and copying a project folder to
//! another machine should not drag one person's recent files along with it.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

pub mod drafts;
pub use drafts::create_draft;
mod duplicate;
pub use duplicate::duplicate;
mod directory_identity;
mod publication;
/// A native edit exists; losing its companion must never mean a fresh project.
pub(crate) const NATIVE_FIELD: &str = "bkCutNativeDocument";
mod paired_save;
mod save_identity;
pub use save_identity::SaveAuthority;
pub(crate) use save_identity::read_for_session;

const MANIFEST: &str = "concat.json";
/// The manifest's earlier names, newest first. Projects created before a
/// rename keep theirs forever: the manifest is read and written under the
/// name it has, and only brand-new projects get the current one. A rename
/// must never orphan an edit.
const LEGACY_MANIFESTS: &[&str] = &["wolfcut.json"];

/// The manifest file this project actually uses: the current name, a legacy
/// name if that is what exists, the current name for a fresh folder.
pub fn manifest_path(root: &Path) -> PathBuf {
    let current = root.join(MANIFEST);
    if current.is_file() {
        return current;
    }
    for legacy in LEGACY_MANIFESTS {
        let candidate = root.join(legacy);
        if candidate.is_file() {
            return candidate;
        }
    }
    current
}

/// Whether `root` holds a project: any manifest, current or legacy.
pub fn is_project(root: &Path) -> bool {
    manifest_path(root).is_file()
}

const RECENTS: &str = "recents.json";
/// Long enough to be a working set of projects, short enough that the
/// launch screen's grid stays scannable - and past a page of it, the screen
/// has a search and a sort to find one by.
const MAX_RECENTS: usize = 40;

/// Everything needed to reopen a project.
#[cfg_attr(feature = "schema", derive(schemars::JsonSchema))]
#[derive(Serialize, Deserialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct ProjectInfo {
    /// The project folder.
    pub path: String,
    /// The name shown in the title bar and the recents list.
    pub name: String,
    /// Output width in pixels.
    pub width: u32,
    /// Output height in pixels.
    pub height: u32,
    /// Frame rate as an exact fraction; the decimal is never stored.
    pub rate_num: i64,
    /// Denominator of the frame rate.
    pub rate_den: i64,
    /// What shows where no picture covers the frame, for a project's first
    /// timeline; see `VideoSettings::canvas`. Opaque black for a recents
    /// entry written before there was one.
    #[serde(
        default = "opaque_black",
        deserialize_with = "concat_export::rgba::array"
    )]
    pub canvas: [u8; 4],
    /// Milliseconds since the epoch.
    pub opened_at: u64,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Manifest {
    /// The version of the app that wrote the file, under whichever name the
    /// app had at the time. Informational: nothing reads it back.
    #[serde(alias = "wolfcut")]
    concat: String,
    name: String,
    video: Video,
    /// Everything else in the file is ignored when reading settings for the
    /// recents list. `flatten` keeps it from being dropped on a rewrite.
    #[serde(flatten)]
    #[allow(dead_code)]
    rest: serde_json::Map<String, serde_json::Value>,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Video {
    width: u32,
    height: u32,
    rate_num: i64,
    rate_den: i64,
    /// `#rrggbb` or `#rrggbbaa`, left out while opaque black; see
    /// `VideoSettings::canvas`.
    #[serde(
        default = "opaque_black",
        skip_serializing_if = "is_black",
        with = "concat_export::rgba::hex"
    )]
    canvas: [u8; 4],
}

fn opaque_black() -> [u8; 4] {
    concat_export::rgba::OPAQUE_BLACK
}

fn is_black(rgba: &[u8; 4]) -> bool {
    *rgba == concat_export::rgba::OPAQUE_BLACK
}

fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|elapsed| elapsed.as_millis() as u64)
        .unwrap_or(0)
}

/// Creates the project folder and writes its manifest.
///
/// Refuses to touch a folder that already holds a manifest. Overwriting
/// someone's edit because they reused a name is not a recoverable mistake.
pub fn create(
    location: &str,
    name: &str,
    width: u32,
    height: u32,
    rate_num: i64,
    rate_den: i64,
    canvas: [u8; 4],
) -> Result<ProjectInfo, String> {
    if width == 0 || height == 0 || rate_num <= 0 || rate_den <= 0 {
        return Err("Invalid project frame.".into());
    }
    // Settings only: a fresh project has no edit yet. The full document -
    // timelines included - is written by the session's save from the first
    // change.
    let document = Manifest {
        concat: env!("CARGO_PKG_VERSION").to_owned(),
        name: name.to_owned(),
        video: Video {
            width,
            height,
            rate_num,
            rate_den,
            canvas,
        },
        rest: serde_json::Map::from_iter([(
            crate::project_identity::FIELD.to_owned(),
            crate::project_identity::new()?.into(),
        )]),
    };

    let encoded = serde_json::to_vec_pretty(&document)
        .map_err(|error| format!("could not encode the manifest: {error}"))?;
    publication::publish(location, name, |root, _| {
        publication::write_new(&root.join(MANIFEST), &encoded)?;
        let value: serde_json::Value =
            serde_json::from_slice(&encoded).map_err(|e| e.to_string())?;
        describe_manifest(&root.to_string_lossy(), &value)
    })
}

/// Publish a generated native example only after both files are complete.
/// Its media and fonts must already live outside the temporary workspace.
pub fn publish_example(
    location: &Path,
    name: &str,
    build: impl FnOnce(&Path, &Path) -> Result<String, String>,
) -> Result<ProjectInfo, String> {
    publication::publish(&location.to_string_lossy(), name, |root, destination| {
        let scratch = tempfile::tempdir_in(root).map_err(|e| e.to_string())?;
        let path = build(scratch.path(), destination)?;
        let built = Path::new(&path);
        if built.parent() != Some(scratch.path()) {
            return Err("Unexpected example location".into());
        }
        for file in [MANIFEST, "project.concat"] {
            let data = std::fs::read(built.join(file)).map_err(|e| e.to_string())?;
            publication::write_new(&root.join(file), &data)?;
        }
        scratch.close().map_err(|e| e.to_string())?;
        open(&root.to_string_lossy())
    })
}

/// A snapshot's place in this process's write order.
///
/// Minted by [`ticket`] where a document is captured - on the thread that
/// captures it, before the write is handed to a worker - and carried to
/// [`save_ordered`], where the write happens. Two snapshots of one project
/// are written in ticket order, so a worker that finishes late cannot put an
/// older document back on disk after a newer one.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct Ticket(u64);

/// Mints the next ticket; see [`Ticket`].
///
/// The counter is process-wide, so tickets are monotonic for every project,
/// and therefore for each project on its own. It is not shared with another
/// process; see [`save_ordered`] for what that leaves unordered.
pub fn ticket() -> Ticket {
    Ticket(NEXT_TICKET.fetch_add(1, Ordering::Relaxed))
}

static NEXT_TICKET: AtomicU64 = AtomicU64::new(1);

/// What an ordered save did.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Saved {
    /// The document is on disk.
    Written,
    /// A snapshot minted after this one was already written, so this older
    /// document was left alone rather than put back on disk. Nothing went
    /// wrong: the project is saved, to the newer document.
    Superseded,
}

/// One project's writes: the lock that runs them one at a time, and the
/// highest ticket already on disk.
struct Writes {
    /// Held for a whole write - the temporary file, its flush and the
    /// rename - so two workers never write one manifest at once.
    writing: Mutex<()>,
    /// The highest ticket whose document reached the manifest. Read and
    /// written under `writing`, so the check that skips an older snapshot
    /// and the write that follows it cannot be split by another writer.
    written: AtomicU64,
}

/// The per-project write state, keyed by the folder as the filesystem
/// spells it; see [`project_key`].
fn writes() -> &'static Mutex<HashMap<PathBuf, Arc<Writes>>> {
    static WRITES: OnceLock<Mutex<HashMap<PathBuf, Arc<Writes>>>> = OnceLock::new();
    WRITES.get_or_init(|| Mutex::new(HashMap::new()))
}

/// One key per project folder: the real path where the filesystem will say
/// it, so `/var` and `/private/var`, a trailing slash, a symlinked parent
/// and a different case on a case-insensitive volume all name one project.
/// A missing final directory uses its resolved parent and missing tail, so
/// creating it does not change which write mutex protects it.
fn project_key(root: &Path) -> Result<PathBuf, String> {
    save_identity::target_key(root)
}

/// The write state for one project folder.
fn write_state(key: &Path) -> Arc<Writes> {
    let mut all = writes()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    Arc::clone(all.entry(key.to_path_buf()).or_insert_with(|| {
        Arc::new(Writes {
            writing: Mutex::new(()),
            written: AtomicU64::new(0),
        })
    }))
}

/// Writes the whole project document to the project's manifest, now.
///
/// The document is passed through as opaque JSON rather than being mirrored
/// into a second editable model. The remaining legacy manifest entry
/// refuses all writes once a native document or paired journal exists.
///
/// The write is ordered like [`save_ordered`], with its ticket minted here: a
/// caller that captured the document and writes it at once - the API, a
/// template - is in call order already. A caller that captures a document on
/// one thread and writes it on another (the window's autosave) mints the
/// ticket where it captures the document and calls [`save_ordered`] instead.
pub fn save(path: &str, document: &serde_json::Value) -> Result<(), String> {
    save_ordered(path, document, ticket()).map(|_| ())
}

/// Writes a document captured at `ticket`, in this process's write order.
///
/// A snapshot older than the one already on disk is skipped whole - see
/// [`Saved`] - so a worker that finishes late cannot put an older document
/// back over a newer one, whatever order the two are scheduled in. A write
/// that fails is always a failure: a document that should have been written
/// and could not returns the error, never [`Saved::Superseded`].
///
/// The temporary file is this call's own (`create_new`), so two saves -
/// including ones in different processes on the same folder - never write one
/// another's bytes, and the rename over the manifest is atomic on a local
/// disk (not always on FAT or a network share, where it is still one call
/// that replaces or fails). What a folder shared between processes does not get is the
/// order: each process counts tickets on its own, so a stale snapshot in one
/// process can still land after a newer document written by another.
/// Ordering across processes would need a lock both honour, and a project
/// folder has none today.
pub fn save_ordered(
    path: &str,
    document: &serde_json::Value,
    ticket: Ticket,
) -> Result<Saved, String> {
    save_ordered_inner(path, document, ticket, None)
}

/// Save a native session snapshot, allowing only its exact, still-unconsumed
/// first binding when that session originally opened a legacy/empty project.
/// Ordinary identified saves need no first-binding allowance; the default
/// [`save_ordered`] never infers one from a path or a missing metadata field.
pub fn save_ordered_with_authority(
    path: &str,
    document: &serde_json::Value,
    ticket: Ticket,
    authority: &SaveAuthority,
) -> Result<Saved, String> {
    save_ordered_inner(path, document, ticket, Some(authority))
}

fn save_ordered_inner(
    path: &str,
    document: &serde_json::Value,
    ticket: Ticket,
    authority: Option<&SaveAuthority>,
) -> Result<Saved, String> {
    let root = project_key(Path::new(path))?;
    let state = write_state(&root);
    // Held across the write: the check below and the write it decides are
    // one step, so two saves cannot both decide to write and have the older
    // one land second.
    let _writing = state
        .writing
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    // Validate before even reporting Superseded: a delayed snapshot for a
    // replaced project is a refusal, never a successful save receipt.
    if paired_save::pending(&root)? || paired_save::read_native(&root)?.is_some() {
        return Err(
            "The native project must use its paired document save, not the legacy writer.".into(),
        );
    }
    // A missing native companion is not permission for the legacy writer.
    validate_native_presence(
        &root,
        save_identity::read_manifest_as_stored(&root)?
            .1
            .as_ref()
            .map(|(v, _)| v),
        false,
    )?;
    if document.get(NATIVE_FIELD).is_some() {
        return Err("Only paired native saves may declare a native edit.".into());
    }
    let (manifest, _) = save_identity::validate(&root, document, authority)?;
    if ticket.0 < state.written.load(Ordering::Acquire) {
        return Ok(Saved::Superseded);
    }

    let encoded = serde_json::to_vec_pretty(document)
        .map_err(|error| format!("could not encode the project: {error}"))?;
    write_manifest(&root, &manifest, &encoded)?;
    if let Some(authority) = authority {
        authority.persisted();
    }
    state.written.store(ticket.0, Ordering::Release);
    Ok(Saved::Written)
}

/// The temporary file a save writes: flushed and renamed into place on the
/// way through, removed on every other way out, so a failure leaves no
/// `.saving` file behind. The name is this call's own - process id and a
/// counter - so no two saves share it.
struct Temporary {
    path: PathBuf,
    file: Option<std::fs::File>,
    renamed: bool,
}

impl Temporary {
    /// Creates a fresh temporary beside the manifest. `create_new` never
    /// reuses or follows a name already there, so it cannot write through a
    /// symlink someone planted and fails rather than sharing a temporary
    /// with another save; a leftover from a crashed run makes it try another
    /// name.
    ///
    /// Named after the file it will replace, `name`, in the folder `dir`
    /// that file is in: a rename only stays atomic within one file system.
    fn open(dir: &Path, name: &str) -> Result<Temporary, String> {
        let mut attempts = 0;
        loop {
            let nonce = NEXT_TEMPORARY.fetch_add(1, Ordering::Relaxed);
            let path = dir.join(format!("{name}.saving.{}.{nonce}", std::process::id()));
            match std::fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&path)
            {
                Ok(file) => {
                    return Ok(Temporary {
                        path,
                        file: Some(file),
                        renamed: false,
                    });
                }
                Err(error)
                    if error.kind() == std::io::ErrorKind::AlreadyExists && attempts < 16 =>
                {
                    attempts += 1;
                }
                Err(error) => return Err(format!("could not write {}: {error}", path.display())),
            }
        }
    }

    /// Writes `encoded` and flushes its contents before the atomic rename.
    /// Atomic replacement and durability are distinct: flushing the file
    /// reduces power-loss risk, but does not also sync the parent directory.
    fn write(&mut self, encoded: &[u8]) -> Result<(), String> {
        let file = self.file.as_mut().expect("a fresh temporary");
        std::io::Write::write_all(file, encoded)
            .map_err(|error| format!("could not write {}: {error}", self.path.display()))?;
        file.sync_all()
            .map_err(|error| format!("could not flush {}: {error}", self.path.display()))
    }

    /// Closes the file and renames it over the manifest. Every path out but
    /// this one removes the temporary when the value drops.
    fn commit(&mut self, manifest: &Path) -> Result<(), String> {
        // Closed first, so the name is free for Windows to replace.
        self.file.take();
        // A scanner, a sync client or a backup tool holding the manifest a
        // moment makes Windows refuse the replace (access denied, sharing
        // violation). That passes; a close that failed on it would not.
        let mut wait = std::time::Duration::from_millis(50);
        let mut tries = 0;
        loop {
            match std::fs::rename(&self.path, manifest) {
                Ok(()) => break,
                Err(error) if tries < 5 && transient(&error) => {
                    tries += 1;
                    std::thread::sleep(wait);
                    wait *= 2;
                }
                Err(error) => {
                    return Err(format!("could not replace {}: {error}", manifest.display()));
                }
            }
        }
        self.renamed = true;
        Ok(())
    }
}

impl Drop for Temporary {
    fn drop(&mut self) {
        // The handle goes first: Windows will not take a file back while it
        // is open.
        self.file.take();
        if !self.renamed {
            let _ = std::fs::remove_file(&self.path);
        }
    }
}

/// Whether a failed replace is another program holding the file for a
/// moment: on Windows, access denied (5) or a sharing violation (32).
/// Elsewhere a rename is not refused that way, so nothing is retried.
fn transient(error: &std::io::Error) -> bool {
    cfg!(windows)
        && (error.kind() == std::io::ErrorKind::PermissionDenied
            || matches!(error.raw_os_error(), Some(5 | 32)))
}

static NEXT_TEMPORARY: AtomicU64 = AtomicU64::new(0);

/// Writes `encoded` to the project's manifest: a temporary of its own,
/// flushed to the disk, then renamed over the manifest, because a save
/// interrupted halfway is worse than no save at all - a truncated manifest
/// loses the project, while a failed rename leaves the previous one intact.
fn write_manifest(root: &Path, manifest: &Path, encoded: &[u8]) -> Result<(), String> {
    let mut temporary = Temporary::open(root, MANIFEST)?;
    temporary.write(encoded)?;
    temporary.commit(manifest)
}

/// True when a document carries no edit state at all - the settings-only
/// manifest `create` writes, in a project closed before its first save.
/// Such a document is a legitimately empty project. A document that claims
/// edit state the build then cannot load is a different thing: corrupt.
pub fn is_settings_only(document: &serde_json::Value) -> bool {
    document.is_object()
        && ["timelines", "tracks", "clips", "media"]
            .iter()
            .all(|key| document.get(key).is_none())
}

/// Refuse damaged legacy containers before either ordinary open or the
/// read-only import protocol can interpret them as an empty edit.
pub(crate) fn validate_legacy_edit_structure(document: &serde_json::Value) -> Result<(), String> {
    let bad = || {
        "The earlier Concat project's edit structure is damaged; its folder was left as it was."
            .to_owned()
    };
    for field in ["timelines", "tracks", "clips", "media", "fonts"] {
        if document.get(field).is_some_and(|v| !v.is_array()) {
            return Err(bad());
        }
    }
    let timelines = document
        .get("timelines")
        .and_then(serde_json::Value::as_array);
    if timelines.is_none_or(|v| v.is_empty()) && document.get("tracks").is_none() {
        return Err(bad());
    }
    if let Some(timelines) = timelines {
        for timeline in timelines {
            if !timeline.is_object()
                || ["tracks", "clips"]
                    .iter()
                    .any(|field| timeline.get(field).is_some_and(|v| !v.is_array()))
            {
                return Err(bad());
            }
        }
    }
    Ok(())
}

/// Reads the whole project document back: `None` when the folder has no
/// document yet, an error for one that is there and cannot be read or
/// parsed. The two are kept apart because a caller that treats them alike
/// opens a half-written document as an empty project and saves over it
/// (audit 2026-09-23, #1).
pub fn read_document(path: &str) -> Result<Option<serde_json::Value>, String> {
    read_document_as_stored(path).map(|read| read.map(|(document, _)| document))
}

/// [`read_document`], with the bytes the document was read from: what
/// [`keep_opened_copy`] keeps.
pub fn read_document_as_stored(path: &str) -> Result<Option<(serde_json::Value, Vec<u8>)>, String> {
    let manifest = manifest_path(Path::new(path));
    let bytes = match std::fs::read(&manifest) {
        Ok(bytes) => bytes,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(format!("could not read {}: {error}", manifest.display())),
    };
    serde_json::from_slice(&bytes)
        .map(|document| Some((document, bytes)))
        .map_err(|error| format!("{} is not a supported project: {error}", manifest.display()))
}

/// Where the copy of the document as it was last opened lives: beside the
/// manifest, under its name with `.opened` before the extension
/// (`concat.opened.json`). Never a manifest itself, so nothing that looks
/// for projects takes it for one.
pub fn opened_copy_path(root: &Path) -> PathBuf {
    let manifest = manifest_path(root);
    let stem = manifest
        .file_stem()
        .map(|stem| stem.to_string_lossy().into_owned())
        .unwrap_or_else(|| "concat".to_owned());
    root.join(format!("{stem}.opened.json"))
}

/// Keeps `bytes` - the document exactly as an open read it - beside the
/// manifest, replacing the copy the last open kept. Written before the
/// session's first save, so whatever that save and every one after it do,
/// the file as it stood before this run touched it is one rename away.
/// Written like the manifest: a temporary of its own, flushed, renamed.
pub fn keep_opened_copy(path: &str, bytes: &[u8]) -> Result<(), String> {
    let root = Path::new(path);
    let mut temporary = Temporary::open(root, MANIFEST)?;
    temporary.write(bytes)?;
    temporary.commit(&opened_copy_path(root))
}

/// Where the manifest of an earlier Concat's project is kept as it was
/// once its document has been made from it: beside the manifest, under its
/// name with `.earlier` before the extension (`concat.earlier.json`).
/// Never a manifest itself, so nothing that looks for projects takes it
/// for one.
pub fn earlier_copy_path(root: &Path) -> PathBuf {
    let manifest = manifest_path(root);
    let stem = manifest
        .file_stem()
        .map(|stem| stem.to_string_lossy().into_owned())
        .unwrap_or_else(|| "concat".to_owned());
    root.join(format!("{stem}.earlier.json"))
}

/// Keeps `bytes` - the manifest of an earlier Concat's project exactly as
/// it was read - at [`earlier_copy_path`], and returns where. A copy that
/// is already there is never replaced: the same bytes are left as they
/// are, and different bytes go beside it under the next free number
/// (`concat.earlier.2.json`), so no original is ever lost. Written like
/// the manifest: a temporary of its own, flushed, renamed.
pub fn keep_earlier_copy(path: &str, bytes: &[u8]) -> Result<PathBuf, String> {
    let root = Path::new(path);
    let first = earlier_copy_path(root);
    let stem = first
        .file_name()
        .map(|name| name.to_string_lossy().trim_end_matches(".json").to_owned())
        .unwrap_or_else(|| "concat.earlier".to_owned());
    let mut copy = first;
    for number in 2.. {
        match std::fs::read(&copy) {
            Ok(kept) if kept == bytes => return Ok(copy),
            Ok(_) => copy = root.join(format!("{stem}.{number}.json")),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => break,
            Err(error) => return Err(format!("could not read {}: {error}", copy.display())),
        }
    }
    let mut temporary = Temporary::open(root, MANIFEST)?;
    temporary.write(bytes)?;
    temporary.commit(&copy)?;
    Ok(copy)
}

/// Reads an existing project's settings.
pub fn open(path: &str) -> Result<ProjectInfo, String> {
    let (_, bytes) = read_document_as_stored(path)?.ok_or("Project manifest is missing.")?;
    let value = serde_json::from_slice(&bytes).map_err(|error| error.to_string())?;
    describe_manifest(path, &value)
}

/// Describe the exact manifest captured with the native file.
pub(crate) fn describe_manifest(
    path: &str,
    value: &serde_json::Value,
) -> Result<ProjectInfo, String> {
    let document: Manifest = serde_json::from_value(value.clone())
        .map_err(|error| format!("{path} is not a supported project: {error}"))?;
    if document.video.width == 0
        || document.video.height == 0
        || document.video.rate_num <= 0
        || document.video.rate_den <= 0
    {
        return Err(format!("{path} has invalid frame settings"));
    }
    Ok(ProjectInfo {
        path: path.to_owned(),
        name: document.name,
        width: document.video.width,
        height: document.video.height,
        canvas: document.video.canvas,
        rate_num: document.video.rate_num,
        rate_den: document.video.rate_den,
        opened_at: now_millis(),
    })
}

/// Refuse missing native companions and malformed declarations. Old
/// unmarked settings-only projects remain readable unless a native backup
/// proves that an edit already existed there.
fn validate_native_presence(
    root: &Path,
    manifest: Option<&serde_json::Value>,
    native: bool,
) -> Result<(), String> {
    let marker = manifest.and_then(|m| m.get(NATIVE_FIELD));
    if marker.is_some_and(|v| v.as_u64() != Some(1)) {
        return Err("Unknown native project companion format.".into());
    }
    if native && manifest.is_none() {
        return Err("Native project manifest is missing.".into());
    }
    if !native {
        if marker.is_some() {
            return Err(
                "Native project document is missing; restore the saved edit before opening.".into(),
            );
        }
        for name in ["project.concat.prev", "project.opened.concat"] {
            match std::fs::symlink_metadata(root.join(name)) {
                Ok(_) => {
                    return Err(
                        "A native edit backup exists but the primary document is missing.".into(),
                    );
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => return Err(e.to_string()),
            }
        }
    }
    Ok(())
}

/// Preserve the exact native file as opened, without following a redirection.
pub(crate) fn keep_native_opened_copy(root: &Path, bytes: &[u8]) -> Result<(), String> {
    paired_save::keep_opened(root, bytes)
}

/// The writer identity differentiates recovery of a current-process ticket
/// from a ticket left by a previous process (whose counter is unrelated).
fn save_writer() -> Result<&'static str, String> {
    static WRITER: OnceLock<Result<String, String>> = OnceLock::new();
    WRITER
        .get_or_init(crate::project_identity::new)
        .as_deref()
        .map_err(Clone::clone)
}

/// Replay an interrupted paired save under the current project lock and
/// ordered-save mutex. Call on the owning open path before reading either
/// manifest or native document into a new session.
pub(crate) fn recover_native_save(root: &Path) -> Result<(), String> {
    if std::fs::symlink_metadata(root).is_ok_and(|m| crate::project_identity::redirected(&m)) {
        return Err("Project folder is redirected.".into());
    }
    let root = project_key(root)?;
    let state = write_state(&root);
    let _writing = state.writing.lock().unwrap_or_else(|p| p.into_inner());
    if let Some(done) = paired_save::recover(&root)? {
        if done.writer == save_writer()? {
            state.written.fetch_max(done.ticket, Ordering::Release);
        }
    }
    Ok(())
}

/// Close the authority under the very mutex that runs its disk writes.
/// The caller still holds the native project lock until this returns.
pub(crate) fn revoke_native_authority(authority: &SaveAuthority) {
    let state = write_state(authority.key());
    let _writing = state.writing.lock().unwrap_or_else(|p| p.into_inner());
    authority.revoke();
}

/// Saves one authoritative native document plus its settings manifest. The
/// capture must carry the owning session's authority, never a path-only
/// permission. Older completed tickets are skipped after ownership checks;
/// a partial save is not a successful receipt.
#[allow(clippy::too_many_arguments)]
pub fn save_document_ordered(
    root: &Path,
    document_file: &Path,
    name: &str,
    frame: &concat_doc::model::Frame,
    document: &concat_doc::Document<concat_doc::model::Model>,
    ticket: Ticket,
    authority: &SaveAuthority,
    draft_retained: Option<bool>,
) -> Result<Saved, String> {
    save_document_ordered_evidence(
        root,
        document_file,
        name,
        frame,
        document,
        ticket,
        authority,
        draft_retained,
    )
    .map(|evidence| {
        if evidence.is_some() {
            Saved::Written
        } else {
            Saved::Superseded
        }
    })
}

/// Digests of the exact bytes of a completed native pair.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct NativePairEvidence {
    /// Native editing document byte count.
    pub document_bytes: u64,
    /// Native editing document SHA-256.
    pub document_sha256: String,
    /// Settings manifest byte count.
    pub manifest_bytes: u64,
    /// Settings manifest SHA-256.
    pub manifest_sha256: String,
}
impl NativePairEvidence {
    fn from_bytes(document: &[u8], manifest: &[u8]) -> Self {
        use sha2::{Digest, Sha256};
        Self {
            document_bytes: document.len() as u64,
            document_sha256: format!("{:x}", Sha256::digest(document)),
            manifest_bytes: manifest.len() as u64,
            manifest_sha256: format!("{:x}", Sha256::digest(manifest)),
        }
    }
}

/// Read-only evidence of the current complete native project pair. This
/// never recovers a pending save, repairs data, or opens an editing session.
pub fn read_native_pair_evidence(
    root: &Path,
) -> Result<Option<(NativePairEvidence, serde_json::Value)>, String> {
    read_native_pair_evidence_for(root, None)
}

pub(crate) fn read_native_pair_evidence_for(
    root: &Path,
    authority: Option<&SaveAuthority>,
) -> Result<Option<(NativePairEvidence, serde_json::Value)>, String> {
    let (manifest, source) = read_for_session(&root.to_string_lossy())?;
    if let Some(authority) = authority {
        authority.check_receipt_source(&source)?;
    }
    let Some(native) = source.native_bytes() else {
        return Ok(None);
    };
    let manifest = manifest.ok_or("Native manifest is missing.")?;
    let stored = source
        .stored_bytes()
        .ok_or("Native manifest bytes are missing.")?;
    let opened = concat_doc::file::read(native).map_err(|e| e.to_string())?;
    let identity = crate::project_identity::from_native(opened.document.tables())?
        .ok_or("Native project identity is missing.")?;
    if crate::project_identity::from_document(&manifest)?.as_deref() != Some(identity.as_str()) {
        return Err("Native pair identity mismatch.".into());
    }
    let value = serde_json::from_slice(native).map_err(|e| e.to_string())?;
    Ok(Some((
        NativePairEvidence::from_bytes(native, stored),
        value,
    )))
}

pub(crate) fn verify_save_target(
    root: &Path,
    authority: &SaveAuthority,
    identity: &str,
) -> Result<Option<String>, String> {
    let (manifest, source) = read_for_session(&root.to_string_lossy())?;
    authority.check_receipt_source(&source)?;
    let manifest = manifest.ok_or("Native project manifest is missing.")?;
    let stored = source
        .stored_bytes()
        .ok_or("Native project manifest bytes are missing.")?;
    authority.check_native(authority.key(), identity, source.native_bytes(), stored)?;
    let persisted = crate::project_identity::from_document(&manifest)?;
    if persisted.as_deref().is_some_and(|id| id != identity) {
        return Err("Native project identity changed.".into());
    }
    if let Some(native) = source.native_bytes() {
        let opened = concat_doc::file::read(native).map_err(|e| e.to_string())?;
        if crate::project_identity::from_native(opened.document.tables())? != persisted {
            return Err("Native project companion identity changed.".into());
        }
    }
    Ok(persisted)
}

pub(crate) fn save_document_ordered_evidence(
    root: &Path,
    document_file: &Path,
    name: &str,
    frame: &concat_doc::model::Frame,
    document: &concat_doc::Document<concat_doc::model::Model>,
    ticket: Ticket,
    authority: &SaveAuthority,
    draft_retained: Option<bool>,
) -> Result<Option<NativePairEvidence>, String> {
    if document_file != root.join("project.concat") {
        return Err("Native save destination is not the project document.".into());
    }
    let root = project_key(root)?;
    let state = write_state(&root);
    let _writing = state.writing.lock().unwrap_or_else(|p| p.into_inner());
    if paired_save::pending(&root)? {
        return Err("Previous native save must be reconciled before a new save.".into());
    }
    let id = crate::project_identity::from_native(document.tables())?
        .ok_or("Native save snapshot has no project identity.")?;
    let native = paired_save::read_native(&root)?;
    // Retain the known host-owned metadata. Legacy editing fields have
    // already been carried by the native document importer and original
    // manifest backup; never keep a second writable timeline in the manifest.
    let old = read_document_as_stored(&root.to_string_lossy())?.ok_or_else(|| {
        format!(
            "Native project's original manifest is missing: {}",
            root.display()
        )
    })?;
    authority.check_native(&root, &id, native.as_deref(), &old.1)?;
    let old_value = old.0;
    let mut rest = if is_settings_only(&old_value) {
        serde_json::from_value::<Manifest>(old_value.clone())
            .map_err(|error| error.to_string())?
            .rest
    } else {
        let mut rest = serde_json::Map::new();
        if let Some(draft) = old_value.get("bkCutDraft") {
            rest.insert("bkCutDraft".into(), draft.clone());
        }
        rest
    };
    rest.insert(crate::project_identity::FIELD.to_owned(), id.clone().into());
    rest.insert(NATIVE_FIELD.into(), 1.into());
    if let Some(retained) = draft_retained {
        if let Some(draft) = rest.get_mut("bkCutDraft") {
            let object = draft
                .as_object_mut()
                .ok_or("Native draft metadata is malformed.")?;
            object.insert("retained".into(), retained.into());
        }
    }
    let canvas = frame.canvas;
    let manifest = Manifest {
        concat: env!("CARGO_PKG_VERSION").to_owned(),
        name: name.to_owned(),
        video: Video {
            width: frame.width.get(),
            height: frame.height.get(),
            rate_num: i64::from(frame.rate.num()),
            rate_den: i64::from(frame.rate.den()),
            canvas: [canvas.r, canvas.g, canvas.b, canvas.a],
        },
        rest,
    };
    let incoming = serde_json::to_value(&manifest).map_err(|error| error.to_string())?;
    let (manifest_path, checked_bytes) =
        save_identity::validate(&root, &incoming, Some(authority))?;
    authority.check_manifest(&manifest_path)?;
    let checked_bytes = checked_bytes.ok_or("Native save cannot create an unrelated manifest.")?;
    if checked_bytes != old.1 {
        return Err("Manifest changed during save preflight.".into());
    }
    if ticket.0 < state.written.load(Ordering::Acquire) {
        return Ok(None);
    }
    let encoded = serde_json::to_string_pretty(&manifest).map_err(|error| error.to_string())?;
    let doc_bytes = concat_doc::file::write(document);
    let old_manifest = std::str::from_utf8(&checked_bytes).map_err(|error| error.to_string())?;
    let old_doc = native
        .as_deref()
        .map(std::str::from_utf8)
        .transpose()
        .map_err(|error| error.to_string())?;
    let done = paired_save::write(
        &root,
        &manifest_path,
        old_manifest,
        old_doc,
        encoded.clone(),
        doc_bytes.clone(),
        &id,
        save_writer()?,
        ticket.0,
    )?;
    if done.ticket != ticket.0 || done.writer != save_writer()? {
        return Err("Paired save receipt does not match its captured ticket.".into());
    }
    authority.native_written(doc_bytes.as_bytes(), encoded.as_bytes());
    state.written.store(ticket.0, Ordering::Release);
    Ok(Some(NativePairEvidence::from_bytes(
        doc_bytes.as_bytes(),
        encoded.as_bytes(),
    )))
}

/// Moves a project to the front of the recents list.
pub fn remember(config: &Path, project: &ProjectInfo) -> Result<(), String> {
    let _changing = recents_lock(config);
    let mut entries = read_recents(config);
    entries.retain(|entry| !same_path(&entry.path, &project.path));
    entries.insert(0, project.clone());
    entries.truncate(MAX_RECENTS);
    write_recents(config, &entries)
}

/// Refresh saved card fields without moving an entry or undoing "forget".
pub fn refresh_recent(config: &Path, path: &str) -> Result<(), String> {
    let _changing = recents_lock(config);
    let mut entries = read_recents(config);
    let Some(entry) = entries.iter_mut().find(|e| same_path(&e.path, path)) else {
        return Ok(());
    };
    let saved = open(path)?;
    if entry.name == saved.name
        && entry.width == saved.width
        && entry.height == saved.height
        && entry.rate_num == saved.rate_num
        && entry.rate_den == saved.rate_den
        && entry.canvas == saved.canvas
    {
        return Ok(());
    }
    *entry = ProjectInfo {
        opened_at: entry.opened_at,
        ..saved
    };
    write_recents(config, &entries)
}

/// The recents list, most recent first, with vanished folders dropped.
///
/// Filtering on read rather than pruning on write means a project on a drive
/// that happens to be unplugged comes back when the drive does.
pub fn list(config: &Path) -> Vec<ProjectInfo> {
    read_recents(config)
        .into_iter()
        .filter(|entry| is_project(Path::new(&entry.path)))
        .collect()
}

/// One row of the recents list as the launch screen shows it.
#[derive(Clone, Debug)]
pub struct Recent {
    /// What the list remembers of it.
    pub info: ProjectInfo,
    /// The folder is there and still holds a project. One on a drive that
    /// is unplugged is not, and the launch screen shows it as missing
    /// rather than dropping it, so the person sees where it went and can
    /// forget it - and it comes back by itself when the drive does.
    pub present: bool,
    /// When the project was last written, in milliseconds since the epoch:
    /// the manifest's own time, which every autosave moves. None for a
    /// missing folder, or a file system that keeps no times.
    pub edited_at: Option<u64>,
}

/// The recents list, most recent first, missing folders included and
/// marked. One stat per project, so it is read when the list changes and
/// not on every frame.
pub fn recents(config: &Path) -> Vec<Recent> {
    read_recents(config)
        .into_iter()
        .filter(|info| !drafts::hidden_from_recents(&info.path))
        .map(|info| {
            let manifest = manifest_path(Path::new(&info.path));
            let meta = std::fs::metadata(&manifest)
                .ok()
                .filter(|meta| meta.is_file());
            let edited_at = meta
                .as_ref()
                .and_then(|meta| meta.modified().ok())
                .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
                .map(|elapsed| elapsed.as_millis() as u64);
            Recent {
                present: meta.is_some(),
                edited_at,
                info,
            }
        })
        .collect()
}

/// Removes one project from the list. The folder itself is left alone.
pub fn forget(config: &Path, path: &str) -> Result<(), String> {
    let _changing = recents_lock(config);
    let mut entries = read_recents(config);
    entries.retain(|entry| !same_path(&entry.path, path));
    write_recents(config, &entries)
}

fn read_recents(config: &Path) -> Vec<ProjectInfo> {
    // A missing or corrupt list is not an error worth showing anyone; it just
    // means there is no history yet.
    std::fs::read(config.join(RECENTS))
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .unwrap_or_default()
}

// Prepare the exact list without truncating the existing file.
fn prepare_recents(config: &Path, entries: &[ProjectInfo]) -> Result<Temporary, String> {
    std::fs::create_dir_all(config)
        .map_err(|error| format!("could not create {}: {error}", config.display()))?;
    let encoded = serde_json::to_vec_pretty(entries)
        .map_err(|error| format!("could not encode the recents list: {error}"))?;
    let mut temporary = Temporary::open(config, RECENTS)?;
    temporary.write(&encoded)?;
    Ok(temporary)
}

fn write_recents(config: &Path, entries: &[ProjectInfo]) -> Result<(), String> {
    let mut temporary = prepare_recents(config, entries)?;
    temporary.commit(&config.join(RECENTS))?;
    #[cfg(unix)]
    std::fs::File::open(config)
        .and_then(|directory| directory.sync_all())
        .map_err(|error| format!("could not flush the recents list directory: {error}"))?;
    Ok(())
}

/// Serialize list reads and updates so simultaneous opens cannot drop entries.
fn recents_lock(config: &Path) -> RecentsLock {
    static LOCK: Mutex<()> = Mutex::new(());
    let threads = LOCK.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    let _ = std::fs::create_dir_all(config);
    let file = std::fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(config.join(RECENTS_LOCK))
        .and_then(|file| file.lock().map(|()| file))
        .inspect_err(|error| {
            log::warn!(
                "projects: the recents list is changed without a lock other processes see: {error}"
            );
        })
        .ok();
    RecentsLock {
        _file: file,
        _threads: threads,
    }
}

/// The two holds `recents_lock` takes; the file's lock goes when it closes.
struct RecentsLock {
    _file: Option<std::fs::File>,
    _threads: std::sync::MutexGuard<'static, ()>,
}

/// Compares paths case-insensitively, because Windows does, and on Windows
/// with either slash, because a path typed or joined with `/` names the same
/// folder as the one the file dialog hands back with `\`. A trailing
/// separator names the same folder too.
fn same_path(left: &str, right: &str) -> bool {
    fn spelled(path: &str) -> String {
        let path = if cfg!(windows) {
            path.replace('/', "\\")
        } else {
            path.to_owned()
        };
        path.trim_end_matches(['/', '\\']).to_owned()
    }
    spelled(left).eq_ignore_ascii_case(&spelled(right))
}

/// Turns a project name into something a filesystem will accept. Also used
/// for template bundle folders and the files inside them.
pub fn folder_name(name: &str) -> String {
    let cleaned: String = name
        .trim()
        .chars()
        .map(|character| {
            if character.is_control() || r#"<>:"/\|?*"#.contains(character) {
                '-'
            } else {
                character
            }
        })
        .collect();

    // Windows refuses names ending in a dot or a space.
    let trimmed = cleaned.trim_matches(['.', ' ']);
    if trimmed.is_empty() {
        "Untitled project".to_owned()
    } else if is_device_name(trimmed) {
        // A folder called `NUL` is made, but nothing can be written in it.
        format!("_{trimmed}")
    } else {
        trimmed.to_owned()
    }
}

/// Whether Windows takes `name` for a device - `CON`, `NUL`, `COM1` and
/// the rest - rather than a file. Only the part before the first dot
/// counts, so `nul.mp4` is the device too.
fn is_device_name(name: &str) -> bool {
    let stem = name.split('.').next().unwrap_or(name).trim_end();
    let stem = stem.to_ascii_uppercase();
    let port = |prefix: &str| {
        stem.strip_prefix(prefix).is_some_and(|number| {
            matches!(number.as_bytes(), [b'0'..=b'9']) || matches!(number, "¹" | "²" | "³")
        })
    };
    matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL") || port("COM") || port("LPT")
}

/// Removes regenerable cached artwork, waveforms, proxies and scratch data
/// from a project folder while keeping derived media (`freeze-*`, `enhance-*`,
/// `reverse-*`) and any file in `cache/` referenced by the saved document.
pub fn clear_cache(path: &str) -> Result<usize, String> {
    let root = Path::new(path);
    let cache_dir = root.join("cache");
    if !cache_dir.exists() {
        return Ok(0);
    }
    let referenced = referenced_paths(root);
    let (removed, empty) = sweep_dir(&cache_dir, &cache_dir, &referenced)?;
    if empty {
        std::fs::remove_dir(&cache_dir)
            .map_err(|error| format!("cannot remove {}: {error}", cache_dir.display()))?;
    }
    Ok(removed)
}

/// Paths inside the project's saved document (`media` and `fonts`) that must
/// not be swept if they live inside `cache/`.
fn referenced_paths(root: &Path) -> Vec<PathBuf> {
    let Ok(Some(document)) = crate::session::read_document(root) else {
        return Vec::new();
    };
    let resolve = |raw: &str| {
        let path = Path::new(raw);
        if path.is_absolute() {
            path.to_path_buf()
        } else {
            root.join(path)
        }
    };
    let mut paths: Vec<PathBuf> = document
        .media
        .iter()
        .filter(|(_, media)| !media.path.is_empty())
        .map(|(_, media)| resolve(&media.path))
        .collect();
    paths.extend(
        document
            .fonts
            .iter()
            .filter(|font| !font.path.is_empty())
            .map(|font| resolve(&font.path)),
    );
    paths
}

/// Whether a top-level filename in `cache/` is project-owned derived media
/// rather than regenerable cache data. Preserved even when an edit has not
/// been saved to disk yet.
fn is_derived_media(name: &str) -> bool {
    !name.ends_with(".part")
        && (name.starts_with("freeze-")
            || name.starts_with("enhance-")
            || name.starts_with("reverse-"))
}

/// Whether `file` inside `cache_dir` should be spared by [`clear_cache`].
fn is_kept(file: &Path, cache_dir: &Path, referenced: &[PathBuf]) -> bool {
    if file.parent() == Some(cache_dir)
        && file
            .file_name()
            .and_then(|name| name.to_str())
            .is_some_and(is_derived_media)
    {
        return true;
    }
    let file_str = file.to_string_lossy();
    let canonical = std::fs::canonicalize(file).ok();
    referenced.iter().any(|target| {
        if same_path(&file_str, &target.to_string_lossy()) {
            return true;
        }
        let Some(canon) = canonical.as_ref() else {
            return false;
        };
        std::fs::canonicalize(target).ok().as_ref() == Some(canon)
    })
}

/// Recursively removes regenerable files under `dir`, returning how many files
/// were removed and whether `dir` is now empty.
fn sweep_dir(
    dir: &Path,
    cache_dir: &Path,
    referenced: &[PathBuf],
) -> Result<(usize, bool), String> {
    let entries = std::fs::read_dir(dir)
        .map_err(|error| format!("cannot read {}: {error}", dir.display()))?;
    let mut removed = 0;
    let mut kept_any = false;
    for entry in entries {
        let entry = entry.map_err(|error| format!("cannot read {}: {error}", dir.display()))?;
        let entry_path = entry.path();
        let file_type = entry
            .file_type()
            .map_err(|error| format!("cannot inspect {}: {error}", entry_path.display()))?;
        if file_type.is_dir() {
            let (sub_removed, empty) = sweep_dir(&entry_path, cache_dir, referenced)?;
            removed += sub_removed;
            if empty {
                std::fs::remove_dir(&entry_path)
                    .map_err(|error| format!("cannot remove {}: {error}", entry_path.display()))?;
            } else {
                kept_any = true;
            }
        } else if is_kept(&entry_path, cache_dir, referenced) {
            kept_any = true;
        } else {
            std::fs::remove_file(&entry_path)
                .map_err(|error| format!("cannot remove {}: {error}", entry_path.display()))?;
            removed += 1;
        }
    }
    Ok((removed, !kept_any))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn recent_fixture(index: usize) -> ProjectInfo {
        ProjectInfo {
            path: format!("/projects/{index}"),
            name: format!("Project {index}"),
            width: 1920,
            height: 1080,
            rate_num: 30,
            rate_den: 1,
            canvas: opaque_black(),
            opened_at: index as u64,
        }
    }

    #[test]
    fn refreshing_a_saved_card_does_not_reorder_or_restore_removed_entries() {
        let temp = tempfile::tempdir().unwrap();
        let config = temp.path().join("config");
        let saved = create(
            temp.path().to_str().unwrap(),
            "new",
            1920,
            1080,
            30,
            1,
            opaque_black(),
        )
        .unwrap();
        let mut old = saved.clone();
        old.name = "old".into();
        old.width = 1080;
        old.height = 1920;
        old.opened_at = 42;
        remember(&config, &old).unwrap();
        remember(&config, &recent_fixture(1)).unwrap();
        refresh_recent(&config, &saved.path).unwrap();
        let rows = read_recents(&config);
        assert_eq!(rows[1].name, "new");
        assert_eq!(
            (rows[1].width, rows[1].height, rows[1].opened_at),
            (1920, 1080, 42)
        );
        forget(&config, &saved.path).unwrap();
        refresh_recent(&config, &saved.path).unwrap();
        assert_eq!(read_recents(&config).len(), 1);
    }

    #[test]
    fn aborted_recent_preparation_keeps_the_previous_bytes() {
        let directory = tempfile::tempdir().unwrap();
        remember(directory.path(), &recent_fixture(1)).unwrap();
        let before = std::fs::read(directory.path().join(RECENTS)).unwrap();
        let staged_path = {
            let staged = prepare_recents(directory.path(), &[recent_fixture(2)]).unwrap();
            assert_eq!(
                std::fs::read(directory.path().join(RECENTS)).unwrap(),
                before
            );
            assert_ne!(std::fs::read(&staged.path).unwrap(), before);
            let path = staged.path.clone();
            // Simulate the caller leaving after a fully flushed preparation,
            // before the replace boundary. This is the real save temporary.
            drop(staged);
            path
        };
        assert_eq!(
            std::fs::read(directory.path().join(RECENTS)).unwrap(),
            before
        );
        assert!(!staged_path.exists());
    }

    #[cfg(windows)]
    #[test]
    fn actual_recent_replace_failure_preserves_the_old_list() {
        use std::os::windows::fs::OpenOptionsExt;
        let directory = tempfile::tempdir().unwrap();
        remember(directory.path(), &recent_fixture(1)).unwrap();
        let path = directory.path().join(RECENTS);
        let before = std::fs::read(&path).unwrap();
        let held = std::fs::OpenOptions::new()
            .read(true)
            .share_mode(0)
            .open(&path)
            .unwrap();
        assert!(remember(directory.path(), &recent_fixture(2)).is_err());
        drop(held);
        assert_eq!(std::fs::read(&path).unwrap(), before);
        assert!(directory.path().join(RECENTS_LOCK).is_file());
        assert_eq!(std::fs::read_dir(directory.path()).unwrap().count(), 2);
    }

    #[test]
    fn atomic_recent_save_preserves_order_capacity_and_path_deduplication() {
        let directory = tempfile::tempdir().unwrap();
        for index in 0..45 {
            remember(directory.path(), &recent_fixture(index)).unwrap();
        }
        let stored = read_recents(directory.path());
        assert_eq!(stored.len(), 40);
        assert_eq!(
            stored
                .iter()
                .map(|entry| entry.name.clone())
                .collect::<Vec<_>>(),
            (5..45)
                .rev()
                .map(|index| format!("Project {index}"))
                .collect::<Vec<_>>()
        );
        let mut moved = recent_fixture(20);
        moved.path = "/PROJECTS/20/".into();
        moved.name = "Moved to front".into();
        remember(directory.path(), &moved).unwrap();
        let stored = read_recents(directory.path());
        assert_eq!(stored.len(), 40);
        assert_eq!(stored[0].name, "Moved to front");
        assert_eq!(stored[1].name, "Project 44");
        assert_eq!(
            stored
                .iter()
                .filter(|entry| same_path(&entry.path, "/projects/20"))
                .count(),
            1
        );
        forget(directory.path(), "/projects/20").unwrap();
        assert_eq!(read_recents(directory.path()).len(), 39);
    }

    /// A recents list written while the canvas was three channels still
    /// reads, each entry opaque, and a four-channel one keeps its alpha
    /// (#456): a list that failed to read would be an empty Start screen.
    #[test]
    fn recents_with_a_three_channel_canvas_still_read() {
        let entry = |canvas: &str| {
            format!(
                r#"{{"path":"/p","name":"p","width":8,"height":8,"rateNum":30,"rateDen":1,"canvas":{canvas},"openedAt":1}}"#
            )
        };
        let list = format!("[{},{}]", entry("[0,177,64]"), entry("[0,0,0,0]"));
        let read: Vec<ProjectInfo> = serde_json::from_str(&list).expect("reads");
        assert_eq!(read[0].canvas, [0, 177, 64, 255]);
        assert_eq!(read[1].canvas, [0, 0, 0, 0]);
    }

    /// Projects remembered from many threads at once leave a list that
    /// reads and holds every one of them, and no temporary behind.
    #[test]
    fn recents_remembered_at_once_all_land_and_still_read() {
        let config = PathBuf::from(scratch("recents-at-once"));
        let threads: Vec<_> = (0..8)
            .map(|thread| {
                let config = config.clone();
                std::thread::spawn(move || {
                    for round in 0..10 {
                        let info = ProjectInfo {
                            path: format!("/projects/{thread}-{round}-{}", "x".repeat(thread * 40)),
                            name: format!("{thread}-{round}"),
                            width: 8,
                            height: 8,
                            rate_num: 30,
                            rate_den: 1,
                            canvas: [0, 0, 0, 255],
                            opened_at: round,
                        };
                        remember(&config, &info).expect("remembers");
                    }
                })
            })
            .collect();
        for thread in threads {
            thread.join().expect("a thread");
        }
        let bytes = std::fs::read(config.join(RECENTS)).expect("a list");
        let read: Vec<ProjectInfo> = serde_json::from_slice(&bytes).expect("reads");
        assert_eq!(read.len(), 80.min(MAX_RECENTS));
        let left: Vec<_> = std::fs::read_dir(&config)
            .expect("the folder")
            .filter_map(Result::ok)
            .filter(|entry| entry.file_name().to_string_lossy().contains(".saving."))
            .collect();
        assert!(left.is_empty(), "no temporary is left behind");
    }

    #[test]
    fn sanitises_names_windows_would_reject() {
        assert_eq!(folder_name("My: Project?"), "My- Project-");
        assert_eq!(folder_name("  trailing.  "), "trailing");
        assert_eq!(folder_name("..."), "Untitled project");
        assert_eq!(folder_name(""), "Untitled project");
    }

    #[test]
    fn device_names_get_a_folder_windows_will_open() {
        for name in [
            "NUL", "con", "Aux", "prn", "COM1", "lpt9", "nul.mp4", "CON .txt",
        ] {
            assert_eq!(folder_name(name), format!("_{name}"));
        }
        // Only the device names themselves, not names that start like them.
        assert_eq!(folder_name("Console"), "Console");
        assert_eq!(folder_name("COM10"), "COM10");
        assert_eq!(folder_name("nul-and-void"), "nul-and-void");
    }

    #[test]
    fn a_project_named_nul_is_created_and_reads_back() {
        let location = scratch("device-name");
        let info = create(&location, "nul", 1920, 1080, 30, 1, [0, 0, 0, 255]).expect("creates");
        assert!(is_project(Path::new(&info.path)));
        assert_eq!(info.name, "nul");
    }

    #[test]
    fn a_legacy_manifest_keeps_its_name() {
        for legacy in LEGACY_MANIFESTS {
            let scratch = std::env::temp_dir().join(format!("concat-legacy-{legacy}-test"));
            let _ = std::fs::remove_dir_all(&scratch);
            std::fs::create_dir_all(&scratch).expect("scratch dir");
            // A fresh folder resolves to the current name...
            assert!(manifest_path(&scratch).ends_with(MANIFEST));
            assert!(!is_project(&scratch));
            // ...a pre-rename project keeps the manifest it has, forever...
            std::fs::write(scratch.join(legacy), b"{}").expect("writes");
            assert!(manifest_path(&scratch).ends_with(legacy));
            assert!(is_project(&scratch));
            // ...and the current name wins only where it actually exists.
            std::fs::write(scratch.join(MANIFEST), b"{}").expect("writes");
            assert!(manifest_path(&scratch).ends_with(MANIFEST));
            let _ = std::fs::remove_dir_all(&scratch);
        }
    }

    #[test]
    fn a_manifest_under_any_of_its_names_opens() {
        let scratch = std::env::temp_dir().join("concat-manifest-key-test");
        let _ = std::fs::remove_dir_all(&scratch);
        std::fs::create_dir_all(&scratch).expect("scratch dir");
        for key in ["concat", "wolfcut"] {
            let document = serde_json::json!({
                key: "0.2.0",
                "name": "Old",
                "video": { "width": 1920, "height": 1080, "rateNum": 30, "rateDen": 1 },
            });
            std::fs::write(
                scratch.join(MANIFEST),
                serde_json::to_vec(&document).unwrap(),
            )
            .expect("writes");
            let info = open(&scratch.to_string_lossy()).expect("opens");
            assert_eq!((info.width, info.height, info.rate_num), (1920, 1080, 30));
        }
        let _ = std::fs::remove_dir_all(&scratch);
    }

    #[test]
    fn new_project_publication_never_adopts_existing_folders() {
        let temp = tempfile::tempdir().unwrap();
        let location = temp.path().to_str().unwrap();
        std::fs::create_dir(temp.path().join("Occupied")).unwrap();
        std::fs::write(temp.path().join("Occupied/keep.txt"), b"other owner").unwrap();
        assert!(create(location, "Occupied", 640, 360, 30, 1, [0, 0, 0, 255]).is_err());
        assert_eq!(
            std::fs::read(temp.path().join("Occupied/keep.txt")).unwrap(),
            b"other owner"
        );
        let barrier = std::sync::Barrier::new(2);
        let results = std::thread::scope(|scope| {
            let a = scope.spawn(|| {
                barrier.wait();
                create(location, "One", 640, 360, 30, 1, [0, 0, 0, 255])
            });
            let b = scope.spawn(|| {
                barrier.wait();
                create(location, "One", 800, 600, 25, 1, [0, 0, 0, 255])
            });
            [a.join().unwrap(), b.join().unwrap()]
        });
        assert_eq!(results.iter().filter(|x| x.is_ok()).count(), 1);
        let winner = results.into_iter().find_map(Result::ok).unwrap();
        let disk = open(&winner.path).unwrap();
        assert_eq!(
            (disk.width, disk.height, disk.rate_num),
            (winner.width, winner.height, winner.rate_num)
        );
        assert!(std::fs::read_dir(temp.path()).unwrap().all(|e| {
            !e.unwrap()
                .file_name()
                .to_string_lossy()
                .starts_with(".bkcut-new-project-")
        }));
    }
    #[test]
    fn a_fresh_manifest_is_settings_only_and_a_saved_edit_is_not() {
        // Exactly what `create` writes: settings, no edit state.
        let fresh = serde_json::json!({
            "concat": "0.2.0",
            "name": "Untitled project",
            "video": { "width": 1080, "height": 1920, "rateNum": 30, "rateDen": 1 },
        });
        assert!(is_settings_only(&fresh));
        // Any edit state present means the document must load or fail loudly.
        assert!(!is_settings_only(&serde_json::json!({ "tracks": [] })));
        assert!(!is_settings_only(
            &serde_json::json!({ "timelines": "garbage" })
        ));
        assert!(!is_settings_only(&serde_json::json!("nonsense")));
    }

    #[test]
    fn paths_compare_case_insensitively() {
        assert!(same_path("D:\\Work\\Film", "d:\\work\\film"));
        assert!(!same_path("D:\\Work\\Film", "D:\\Work\\Other"));
        assert!(same_path("/work/film/", "/work/film"));
    }

    #[cfg(windows)]
    #[test]
    fn either_slash_names_the_same_folder_on_windows() {
        assert!(same_path(
            "C:\\Temp\\.tmp1\\Round trip",
            "C:\\Temp\\.tmp1/Round trip"
        ));
        assert!(same_path("C:/Work/Film/", "c:\\work\\film"));
    }

    /// A project folder of this test's own, swept if it is already there.
    fn scratch(name: &str) -> String {
        let root =
            std::env::temp_dir().join(format!("concat-projects-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).expect("scratch dir");
        root.to_string_lossy().into_owned()
    }

    /// A whole document, as a save writes one.
    fn document(marker: &str) -> serde_json::Value {
        serde_json::json!({
            "concat": "0.2.0", "name": marker, "marker": marker,
            "video": {"width": 1920, "height": 1080, "rateNum": 30, "rateDen": 1},
            "tracks": [{"id": "T1"}], "clips": []
        })
    }

    /// How many temporary files a folder holds: none, after any save.
    fn temporaries(root: &str) -> usize {
        std::fs::read_dir(root)
            .expect("reads the scratch")
            .filter_map(Result::ok)
            .filter(|entry| {
                entry
                    .file_name()
                    .to_string_lossy()
                    .starts_with(&format!("{MANIFEST}.saving"))
            })
            .count()
    }

    #[test]
    fn a_late_snapshot_never_lands_after_a_newer_one() {
        let root = scratch("late-snapshot");
        let older = document("older");
        let newer = document("newer");
        // Minted where each document is captured: the older one first.
        let older_ticket = ticket();
        let newer_ticket = ticket();
        // The newer worker finishes first, the older one arrives after it -
        // the order two workers on the pool can take.
        assert_eq!(
            save_ordered(&root, &newer, newer_ticket).expect("writes"),
            Saved::Written
        );
        assert_eq!(
            save_ordered(&root, &older, older_ticket).expect("skips, it does not fail"),
            Saved::Superseded
        );
        assert_eq!(
            read_document(&root).expect("reads"),
            Some(newer),
            "the newer document stands"
        );
        assert_eq!(temporaries(&root), 0, "no temporary is left behind");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn concurrent_saves_keep_the_document_readable() {
        let root = scratch("concurrent");
        const SAVES: usize = 8;
        let documents: Vec<serde_json::Value> = (0..SAVES)
            .map(|index| document(&format!("doc-{index}")))
            .collect();
        let tickets: Vec<Ticket> = (0..SAVES).map(|_| ticket()).collect();
        std::thread::scope(|scope| {
            for (document, ticket) in documents.iter().zip(&tickets) {
                let root = root.clone();
                scope.spawn(move || {
                    save_ordered(&root, document, *ticket).expect("a save that cannot fail here");
                });
            }
        });
        assert_eq!(
            read_document(&root).expect("reads"),
            Some(documents[SAVES - 1].clone()),
            "the last ticket's document stands, whatever order the workers took"
        );
        assert_eq!(temporaries(&root), 0, "no temporary is left behind");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn an_older_ticket_is_skipped_and_a_real_failure_is_not() {
        let root = scratch("skip-or-fail");
        let first = ticket();
        let second = ticket();
        save_ordered(&root, &document("one"), first).expect("writes");
        save_ordered(&root, &document("two"), second).expect("writes");
        // An older ticket is a skip, told apart from a failure.
        assert_eq!(
            save_ordered(&root, &document("stale"), Ticket(first.0)).expect("not an error"),
            Saved::Superseded
        );
        assert_eq!(read_document(&root).expect("reads"), Some(document("two")));

        // A write that truly cannot happen is an error, never a skip.
        let blocked = scratch("skip-or-fail-blocked");
        let manifest = Path::new(&blocked).join(MANIFEST);
        std::fs::create_dir(&manifest).expect("the manifest spot");
        std::fs::write(manifest.join("kept"), b"kept").expect("something worth keeping");
        let error = save_ordered(&blocked, &document("three"), ticket())
            .expect_err("cannot replace a directory");
        assert!(!error.is_empty());
        assert!(
            manifest.join("kept").exists(),
            "what was there is untouched"
        );
        assert_eq!(
            temporaries(&blocked),
            0,
            "the temporary is cleaned up on failure"
        );
        let _ = std::fs::remove_dir_all(&root);
        let _ = std::fs::remove_dir_all(&blocked);
    }

    #[cfg(unix)]
    #[test]
    fn a_failed_save_keeps_the_document_it_had() {
        use std::os::unix::fs::PermissionsExt;

        let root = scratch("keeps-document");
        let saved = document("saved");
        save(&root, &saved).expect("first save");
        let manifest = Path::new(&root).join(MANIFEST);
        let before = std::fs::read(&manifest).expect("reads");

        // A folder that refuses new files: the temporary cannot be created.
        std::fs::set_permissions(&root, std::fs::Permissions::from_mode(0o555))
            .expect("read-only folder");
        let probe = Path::new(&root).join("probe");
        if std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&probe)
            .is_ok()
        {
            // A privileged account ignores the permission; nothing to test.
            let _ = std::fs::remove_file(&probe);
            let _ = std::fs::set_permissions(&root, std::fs::Permissions::from_mode(0o755));
            let _ = std::fs::remove_dir_all(&root);
            return;
        }

        let error = save(&root, &document("next")).expect_err("the folder refuses a temporary");
        assert!(!error.is_empty());
        assert_eq!(
            std::fs::read(&manifest).expect("reads"),
            before,
            "the document that was saved stands"
        );
        assert_eq!(temporaries(&root), 0, "no temporary is left behind");

        let _ = std::fs::set_permissions(&root, std::fs::Permissions::from_mode(0o755));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn clear_cache_preserves_derived_media_and_referenced_files() {
        use crate::test_doc::Doc;
        use concat_doc::model::{Media, MediaKind, Size};

        let root = scratch("clear-cache-keeps");
        let root_path = Path::new(&root);
        std::fs::write(root_path.join(MANIFEST), b"{}").expect("manifest");
        let cache = root_path.join("cache");
        std::fs::create_dir_all(cache.join("art")).expect("art dir");
        std::fs::create_dir_all(cache.join("audio")).expect("audio dir");

        let custom_still = cache.join("custom-still.png");
        let mut doc = Doc::new();
        doc.media(Media {
            path: custom_still.to_string_lossy().into_owned(),
            name: "custom-still.png".to_owned(),
            kind: MediaKind::Image,
            size: Size::new(16, 9),
            ..Media::default()
        });
        concat_doc::save::save_document(&crate::session::document_path(root_path), &doc.0)
            .expect("saves document");

        let kept = [
            cache.join("freeze-c1-500.png"),
            cache.join("freeze-c2-1000.jpg"),
            cache.join("enhance-deadbeef-2x.png"),
            cache.join("reverse-deadbeef-0-1000.mp4"),
            custom_still,
        ];
        let swept = [
            cache.join("poster.jpg"),
            cache.join("abc-b1000.peaks"),
            cache.join("art").join("thumb.jpg"),
            cache.join("audio").join("clip.pcm"),
            cache.join(".freeze-c1-0.png.1.0.part"),
            cache.join("freeze-partial.png.part"),
        ];
        for file in kept.iter().chain(swept.iter()) {
            std::fs::write(file, b"data").expect("writes file");
        }

        let removed = clear_cache(&root).expect("clears");
        assert_eq!(removed, swept.len());
        for file in &kept {
            assert!(
                file.is_file(),
                "expected {} to be preserved",
                file.display()
            );
        }
        for file in &swept {
            assert!(!file.exists(), "expected {} to be removed", file.display());
        }
        assert!(!cache.join("art").exists());
        assert!(!cache.join("audio").exists());

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn clear_cache_removes_empty_cache_folder_when_nothing_is_kept() {
        let root = scratch("clear-cache-empty");
        let cache = Path::new(&root).join("cache");
        std::fs::create_dir_all(cache.join("art")).expect("art dir");
        std::fs::write(cache.join("poster.jpg"), b"poster").expect("poster");
        std::fs::write(cache.join("art").join("thumb.jpg"), b"thumb").expect("thumb");

        assert_eq!(clear_cache(&root).expect("clears"), 2);
        assert!(!cache.exists());
        assert_eq!(clear_cache(&root).expect("idempotent"), 0);

        let _ = std::fs::remove_dir_all(&root);
    }
}

#[cfg(test)]
mod native_pair_tests {
    use super::*;
    use concat_doc::commands::{self, Command};
    use concat_doc::model::{Frame, Model};
    use concat_doc::{Document, Origin};

    fn fixture() -> (
        tempfile::TempDir,
        ProjectInfo,
        SaveAuthority,
        Document<Model>,
        String,
    ) {
        let scratch = tempfile::tempdir().unwrap();
        let info = create(
            scratch.path().to_str().unwrap(),
            "Native",
            1920,
            1080,
            30,
            1,
            [0, 0, 0, 255],
        )
        .unwrap();
        let (stored, source) = read_for_session(&info.path).unwrap();
        let id = crate::project_identity::from_document(&stored.unwrap())
            .unwrap()
            .unwrap();
        assert!(source.native_bytes().is_none());
        let authority = SaveAuthority::opened(id.clone(), source, true);
        let (doc, _) = commands::made(&Document::<Model>::new(), &Command::AddTimeline).unwrap();
        let doc = crate::project_identity::bind_native(doc, &id).unwrap();
        (scratch, info, authority, doc, id)
    }

    fn save(
        info: &ProjectInfo,
        authority: &SaveAuthority,
        doc: &Document<Model>,
        name: &str,
        ticket: Ticket,
    ) -> Result<Saved, String> {
        let root = Path::new(&info.path);
        save_document_ordered(
            root,
            &root.join("project.concat"),
            name,
            &Frame::hd(),
            doc,
            ticket,
            authority,
            None,
        )
    }

    fn disk(info: &ProjectInfo) -> (Vec<u8>, Vec<u8>) {
        let root = Path::new(&info.path);
        (
            std::fs::read(manifest_path(root)).unwrap(),
            std::fs::read(root.join("project.concat")).unwrap(),
        )
    }

    #[test]
    fn native_ordered_save_keeps_identity_and_rejects_late_snapshots() {
        let (_scratch, info, authority, doc, id) = fixture();
        let older = ticket();
        let (newer, _) = commands::made(&doc, &Command::AddTrack { bottom: false }).unwrap();
        let latest = ticket();
        assert_eq!(
            save(&info, &authority, &newer, "New name", latest).unwrap(),
            Saved::Written
        );
        let before = disk(&info);
        assert_eq!(
            save(&info, &authority, &doc, "Old name", older).unwrap(),
            Saved::Superseded
        );
        assert_eq!(disk(&info), before);
        let manifest: serde_json::Value = serde_json::from_slice(&before.0).unwrap();
        assert_eq!(
            crate::project_identity::from_document(&manifest)
                .unwrap()
                .as_deref(),
            Some(id.as_str())
        );
        assert_eq!(manifest["name"], "New name");
        assert!(is_settings_only(&manifest));
        let opened = concat_doc::file::read(&before.1).unwrap().document;
        assert!(opened.same_content(&newer));
        // The retired manifest writer cannot overwrite a native document.
        assert!(save_ordered(&info.path, &manifest, ticket()).is_err());
        assert_eq!(disk(&info), before);
    }

    #[test]
    fn native_save_refuses_replaced_document_even_when_identity_is_the_same() {
        let (_scratch, info, authority, doc, _id) = fixture();
        save(&info, &authority, &doc, "First", ticket()).unwrap();
        let (external, _) = commands::made(&doc, &Command::AddTrack { bottom: false }).unwrap();
        let root = Path::new(&info.path);
        std::fs::write(
            root.join("project.concat"),
            concat_doc::file::write(&external),
        )
        .unwrap();
        let before = disk(&info);
        assert!(save(&info, &authority, &doc, "Old", ticket()).is_err());
        assert_eq!(disk(&info), before);
    }

    #[test]
    fn native_save_refuses_revoked_session_and_different_project() {
        let (_scratch, info, authority, doc, _id) = fixture();
        save(&info, &authority, &doc, "First", ticket()).unwrap();
        let before = disk(&info);
        authority.revoke();
        assert!(save(&info, &authority, &doc, "Late", ticket()).is_err());
        assert_eq!(disk(&info), before);
        let (_other, other_info, other_authority, other_doc, _) = fixture();
        assert!(save(&info, &other_authority, &other_doc, "Wrong", ticket()).is_err());
        assert_eq!(disk(&info), before);
        assert!(!Path::new(&other_info.path).join("project.concat").exists());
    }

    #[test]
    fn native_open_source_captures_same_bytes_and_reopened_authority_can_save() {
        let (_scratch, info, authority, doc, id) = fixture();
        save(&info, &authority, &doc, "First", ticket()).unwrap();
        let before = disk(&info);
        let (manifest, source) = read_for_session(&info.path).unwrap();
        assert_eq!(source.native_bytes(), Some(before.1.as_slice()));
        assert_eq!(source.stored_bytes(), Some(before.0.as_slice()));
        assert_eq!(
            crate::project_identity::from_document(&manifest.unwrap())
                .unwrap()
                .as_deref(),
            Some(id.as_str())
        );
        let opened = concat_doc::file::read(source.native_bytes().unwrap())
            .unwrap()
            .document;
        let new_authority = SaveAuthority::opened(id, source, true);
        authority.revoke();
        let (after, _) = commands::made(&opened, &Command::AddTrack { bottom: false }).unwrap();
        assert_eq!(
            save(&info, &new_authority, &after, "Reopened", ticket()).unwrap(),
            Saved::Written
        );
        assert!(
            concat_doc::file::read(&disk(&info).1)
                .unwrap()
                .document
                .same_content(&after)
        );
        assert!(save(&info, &authority, &doc, "Late", ticket()).is_err());
    }
}

const RECENTS_LOCK: &str = "recents.lock";
const OWN_FILES: [&str; 3] = [MANIFEST, "project.", crate::lock::FILE];

/// Takes away the links in place of the files Concat keeps in a project's
/// folder: its document and what is beside it, and everything in its
/// cache. Concat never makes one, and a project someone sent can hold one
/// that leads to a file of the person's own, which the next write under
/// that name would then replace. A link is only ever unlinked, never
/// followed; a folder or a cache that is itself a link to another place -
/// a bigger disk - is left as it is and not looked into. Called as a
/// folder is taken, before anything is written in it.
pub(crate) fn unlink_planted(root: &Path) {
    fn sweep(folder: &Path, deeper: usize, ours: &dyn Fn(&str) -> bool) {
        let Ok(entries) = std::fs::read_dir(folder) else {
            return;
        };
        for entry in entries.flatten() {
            let Ok(kind) = entry.file_type() else {
                continue;
            };
            if !ours(&entry.file_name().to_string_lossy()) {
                continue;
            }
            if kind.is_symlink() {
                match std::fs::remove_file(entry.path()) {
                    Ok(()) => {
                        log::warn!("project: a link in place of one of its files was removed")
                    }
                    Err(error) => {
                        log::warn!("project: a link in place of one of its files stays: {error}")
                    }
                }
            } else if kind.is_dir() && deeper > 0 {
                sweep(&entry.path(), deeper - 1, &|_| true);
            }
        }
    }
    sweep(root, 0, &|name| {
        OWN_FILES.iter().any(|own| name.starts_with(own))
    });
    let cache = root.join("cache");
    if std::fs::symlink_metadata(&cache).is_ok_and(|meta| meta.is_dir()) {
        sweep(&cache, 8, &|_| true);
    }
}

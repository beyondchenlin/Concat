// SPDX-License-Identifier: AGPL-3.0-or-later

//! Windows-only, unconnected copy primitive for the future independent identity.
//!
//! It deliberately does not call `AppDirs::locate`, discover user directories,
//! read a credential store, parse preferences, activate a new data root, or edit
//! a project document. The caller must separately establish source ownership and
//! consent. Only explicitly selected existing payload collections are accepted.
//! Raw settings contain `server.token`; model connections, native approval books
//! and live SQLite sessions need their own typed migration and are refused here.
//! Models copied here are bytes, not models registered as verified/available.
//!
//! All source opens are read-only and disallow other write/delete opens. Ancestor
//! directory handles and reparse checks keep traversal on the selected objects.
//! Publication renames the owned staging *handle*, with replacement disabled.
//! Cleanup deletes only recorded objects created by this invocation, by handle.
//! An interrupted process can leave an unactivated staging directory; this small
//! primitive neither scans nor deletes such historical directories on startup.

use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::os::windows::ffi::OsStrExt;
use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
use std::os::windows::io::{AsRawHandle, FromRawHandle, RawHandle};
use std::path::{Component, Path, PathBuf, Prefix};
use std::sync::atomic::{AtomicBool, Ordering};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use windows_sys::Win32::Storage::FileSystem::{
    BY_HANDLE_FILE_INFORMATION, DELETE, FILE_ATTRIBUTE_DIRECTORY, FILE_ATTRIBUTE_REPARSE_POINT,
    FILE_DISPOSITION_INFO, FILE_FLAG_BACKUP_SEMANTICS, FILE_FLAG_OPEN_REPARSE_POINT,
    FILE_GENERIC_READ, FILE_GENERIC_WRITE, FILE_LIST_DIRECTORY, FILE_READ_ATTRIBUTES,
    FILE_RENAME_INFO, FILE_SHARE_READ, FILE_SHARE_WRITE, FileDispositionInfo, FileRenameInfo,
    GetFileInformationByHandle, SetFileInformationByHandle,
};

const RECEIPT: &str = ".bkcut-copy-receipt-v1.json";
const STAGING_PREFIX: &str = ".bkcut-copy-";
const CHUNK: usize = 64 * 1024;

/// No configuration, connection, history, approval, lock, log or update trees.
const PAYLOAD_ROOTS: &[&str] = &[
    "audio",
    "voices",
    "sounds",
    "cutout-models",
    "whisper-models",
    "tts-models",
    "cards",
    "titles",
    "effects",
    "concat.json",
];

/// A local copy request for explicitly selected profile entries.
#[derive(Clone, Debug)]
pub struct CopyPlan {
    /// Directory from which selected entries will be read.
    pub source_root: PathBuf,
    /// Must exist already, use a drive-qualified path and be outside the source.
    pub destination_parent: PathBuf,
    /// One new directory name; an existing unrelated target is never merged.
    pub destination_name: String,
    /// Exact top-level entries from the closed payload allowlist, never `.`.
    pub selected_roots: Vec<String>,
}

/// Reason a profile snapshot could not be copied.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Failure {
    /// The source or destination does not meet the plan requirements.
    InvalidPlan,
    /// A requested entry is outside the permitted set.
    DisallowedSelection,
    /// A file or directory is linked or otherwise unsupported.
    LinkedOrUnsupported,
    /// The copier could not obtain stable read access.
    BusyOrUnreadable,
    /// A conflicting destination is already present.
    DestinationExists,
    /// The source changed during verification.
    SourceChanged,
    /// The caller requested cancellation.
    Cancelled,
    /// A filesystem operation failed.
    Io,
}

/// Details of a failed copy and any remaining cleanup.
#[derive(Debug)]
pub struct CopyError {
    /// Failure category.
    pub kind: Failure,
    /// Operation that reported the failure.
    pub operation: &'static str,
    /// This invocation's current directory if cleanup failed, including its
    /// published name when post-publication validation rejected interference.
    pub cleanup_required: Option<PathBuf>,
    /// Native error code when reported by the operating system.
    pub os_error: Option<i32>,
}

impl std::fmt::Display for CopyError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "migration copy {:?}: {} ({:?})",
            self.kind, self.operation, self.os_error
        )
    }
}
impl std::error::Error for CopyError {}
type Result<T> = std::result::Result<T, CopyError>;

fn fail(kind: Failure, operation: &'static str) -> CopyError {
    CopyError {
        kind,
        operation,
        cleanup_required: None,
        os_error: None,
    }
}
fn io_error(error: io::Error) -> CopyError {
    CopyError {
        os_error: error.raw_os_error(),
        ..fail(Failure::Io, "filesystem operation")
    }
}
fn check_cancel(cancel: &AtomicBool) -> Result<()> {
    if cancel.load(Ordering::Acquire) {
        Err(fail(Failure::Cancelled, "cancelled before publication"))
    } else {
        Ok(())
    }
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq, PartialOrd, Ord)]
#[serde(deny_unknown_fields)]
pub(crate) struct Identity {
    volume: u32,
    index_high: u32,
    index_low: u32,
}

fn information(file: &File) -> Result<BY_HANDLE_FILE_INFORMATION> {
    let mut information = BY_HANDLE_FILE_INFORMATION::default();
    // SAFETY: `file` owns a live handle; the output pointer is valid for the call.
    if unsafe { GetFileInformationByHandle(file.as_raw_handle(), &mut information) } == 0 {
        return Err(io_error(io::Error::last_os_error()));
    }
    if information.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
        return Err(fail(Failure::LinkedOrUnsupported, "reparse point refused"));
    }
    Ok(information)
}
fn identity(info: &BY_HANDLE_FILE_INFORMATION) -> Identity {
    Identity {
        volume: info.dwVolumeSerialNumber,
        index_high: info.nFileIndexHigh,
        index_low: info.nFileIndexLow,
    }
}
fn directory(file: &File) -> Result<Identity> {
    let info = information(file)?;
    if info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY == 0 {
        return Err(fail(
            Failure::LinkedOrUnsupported,
            "ordinary directory required",
        ));
    }
    Ok(identity(&info))
}
pub(crate) fn regular(file: &File) -> Result<(Identity, u64)> {
    let info = information(file)?;
    if info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY != 0 || info.nNumberOfLinks != 1 {
        return Err(fail(
            Failure::LinkedOrUnsupported,
            "ordinary single-link file required",
        ));
    }
    Ok((
        identity(&info),
        (u64::from(info.nFileSizeHigh) << 32) | u64::from(info.nFileSizeLow),
    ))
}

fn name(value: &str) -> Result<()> {
    let reserved = value
        .split('.')
        .next()
        .unwrap_or("")
        .trim_end_matches(' ')
        .to_ascii_uppercase();
    if value.is_empty()
        || value == "."
        || value == ".."
        || value.ends_with(['.', ' '])
        || value.chars().any(|c| c < ' ' || "\\/:*?\"<>|".contains(c))
        || matches!(
            reserved.as_str(),
            "CON" | "PRN" | "AUX" | "NUL" | "CLOCK$" | "CONIN$" | "CONOUT$"
        )
        || reserved
            .strip_prefix("COM")
            .or_else(|| reserved.strip_prefix("LPT"))
            .is_some_and(|suffix| {
                matches!(
                    suffix,
                    "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"
                )
            })
    {
        return Err(fail(
            Failure::InvalidPlan,
            "ambiguous or escaping path component",
        ));
    }
    Ok(())
}
fn drive_absolute(path: &Path) -> Result<()> {
    let mut components = path.components();
    match (components.next(), components.next()) {
        (Some(Component::Prefix(prefix)), Some(Component::RootDir))
            if matches!(prefix.kind(), Prefix::Disk(_) | Prefix::VerbatimDisk(_)) => {}
        _ => {
            return Err(fail(
                Failure::InvalidPlan,
                "drive-qualified absolute path required",
            ));
        }
    }
    for component in components {
        match component {
            Component::Normal(part) => name(
                part.to_str()
                    .ok_or_else(|| fail(Failure::InvalidPlan, "non-text path"))?,
            )?,
            _ => return Err(fail(Failure::InvalidPlan, "non-normal path component")),
        }
    }
    Ok(())
}
fn entry_name(path: &Path) -> Result<String> {
    let text = path
        .file_name()
        .and_then(|s| s.to_str())
        .ok_or_else(|| fail(Failure::InvalidPlan, "non-text entry name"))?;
    name(text)?;
    let lower = text.to_ascii_lowercase();
    if matches!(
        lower.as_str(),
        "settings.json"
            | "model-channels.json"
            | "model-settings"
            | "credentials"
            | "agent-session"
            | "native-operations"
            | "native-task-snapshots-v1"
            | ".bk-cat-agent-owner.lock"
            | "concat.lock"
            | "tokens"
            | "token"
            | "logs"
            | "updates"
            | "cache"
            | "caches"
    ) || lower.starts_with(".bkcut-copy-")
        || [
            "pi-session.sqlite3",
            "native-operations.sqlite3",
            "native-conversations.sqlite3",
        ]
        .iter()
        .any(|base| lower == *base || lower.starts_with(&format!("{base}-")))
    {
        return Err(fail(
            Failure::DisallowedSelection,
            "sensitive or operational state refused",
        ));
    }
    Ok(text.to_owned())
}

fn reject_path_reparse(path: &Path) -> Result<()> {
    // A reparse object can reject the requested data/list access before the
    // handle-based check runs. Reject its no-follow path attributes first.
    // This is only an early negative check: an unavailable metadata hint keeps
    // the original open/error mapping, and every successful open is still
    // checked by `information` with OPEN_REPARSE_POINT in force.
    if let Ok(metadata) = fs::symlink_metadata(path) {
        if metadata.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
            return Err(fail(Failure::LinkedOrUnsupported, "reparse path refused"));
        }
    }
    Ok(())
}

pub(crate) struct Pin {
    pub(crate) file: File,
    pub(crate) id: Identity,
}
pub(crate) fn open_directory_shared(path: &Path, delete: bool, allow_write: bool) -> Result<Pin> {
    reject_path_reparse(path)?;
    // Actual directory read access participates in Windows sharing rules;
    // a metadata-only handle would not pin the name against rename/deletion.
    let file = OpenOptions::new()
        .access_mode(FILE_LIST_DIRECTORY | FILE_READ_ATTRIBUTES | if delete { DELETE } else { 0 })
        .share_mode(FILE_SHARE_READ | if allow_write { FILE_SHARE_WRITE } else { 0 })
        .custom_flags(FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT)
        .open(path)
        .map_err(|_| fail(Failure::BusyOrUnreadable, "directory cannot be pinned"))?;
    let id = directory(&file)?;
    Ok(Pin { file, id })
}
fn open_directory(path: &Path, delete: bool) -> Result<Pin> {
    open_directory_shared(path, delete, false)
}

// Narrow ABI declarations for the documented user-mode atomic directory create.
// NtCreateFile returns the newly created object's handle in the same operation.
// Existing host dependencies and the application's minimum OS version are unchanged.
#[repr(C)]
struct NtUnicodeString {
    length: u16,
    maximum_length: u16,
    buffer: *mut u16,
}
#[repr(C)]
struct NtObjectAttributes {
    length: u32,
    root: RawHandle,
    name: *mut NtUnicodeString,
    attributes: u32,
    security_descriptor: *mut std::ffi::c_void,
    security_qos: *mut std::ffi::c_void,
}
#[repr(C)]
struct NtIoStatus {
    status_or_pointer: usize,
    information: usize,
}
#[link(name = "ntdll")]
unsafe extern "system" {
    fn NtCreateFile(
        handle: *mut RawHandle,
        access: u32,
        attributes: *mut NtObjectAttributes,
        status: *mut NtIoStatus,
        allocation: *const i64,
        file_attributes: u32,
        share: u32,
        disposition: u32,
        options: u32,
        ea: *const std::ffi::c_void,
        ea_length: u32,
    ) -> i32;
    fn RtlNtStatusToDosError(status: i32) -> u32;
}
fn create_owned_directory(parent: &File, component: &str, path: &Path) -> Result<Pin> {
    name(component)?;
    directory(parent)?;
    let mut wide: Vec<u16> = component.encode_utf16().chain(Some(0)).collect();
    let length = u16::try_from((wide.len() - 1) * 2)
        .map_err(|_| fail(Failure::InvalidPlan, "directory name too long"))?;
    let maximum_length = u16::try_from(wide.len() * 2)
        .map_err(|_| fail(Failure::InvalidPlan, "directory name too long"))?;
    let mut object_name = NtUnicodeString {
        length,
        maximum_length,
        buffer: wide.as_mut_ptr(),
    };
    let mut attributes = NtObjectAttributes {
        length: std::mem::size_of::<NtObjectAttributes>() as u32,
        root: parent.as_raw_handle(),
        name: &mut object_name,
        attributes: 0x0040 | 0x1000, // OBJ_CASE_INSENSITIVE | OBJ_DONT_REPARSE
        security_descriptor: std::ptr::null_mut(),
        security_qos: std::ptr::null_mut(),
    };
    let mut status = NtIoStatus {
        status_or_pointer: 0,
        information: 0,
    };
    let mut handle = std::ptr::null_mut();
    // SAFETY: all buffers are live and correctly aligned for the documented ABI;
    // synchronous FILE_CREATE creates one directory relative to an owned parent.
    let code = unsafe {
        NtCreateFile(
            &mut handle,
            FILE_LIST_DIRECTORY | FILE_READ_ATTRIBUTES | DELETE | 0x0010_0000, // SYNCHRONIZE
            &mut attributes,
            &mut status,
            std::ptr::null(),
            FILE_ATTRIBUTE_DIRECTORY,
            FILE_SHARE_READ,
            2,
            0x0001 | 0x0020, // FILE_CREATE; DIRECTORY | SYNCHRONOUS_IO_NONALERT
            std::ptr::null(),
            0,
        )
    };
    if code < 0 {
        if code == 0xC000_0035u32 as i32 {
            // STATUS_OBJECT_NAME_COLLISION
            return Err(fail(
                Failure::DestinationExists,
                "atomic directory name already exists",
            ));
        }
        // SAFETY: the OS converts a returned NTSTATUS to its public error code.
        return Err(io_error(io::Error::from_raw_os_error(
            unsafe { RtlNtStatusToDosError(code) } as i32,
        )));
    }
    if handle.is_null() || handle == (-1isize) as RawHandle {
        return Err(fail(
            Failure::Io,
            "unexpected asynchronous directory creation status",
        ));
    }
    // SAFETY: successful synchronous NtCreateFile transferred this unique handle.
    let file = unsafe { File::from_raw_handle(handle) };
    if code != 0 || status.information != 2 {
        // FILE_CREATED, never FILE_OPENED or FILE_OVERWRITTEN
        return Err(fail(
            Failure::Io,
            "directory creation did not establish new ownership",
        ));
    }
    match directory(&file) {
        Ok(id) => Ok(Pin { file, id }),
        Err(mut error) => {
            if delete_owned(&file).is_err() {
                error.cleanup_required = Some(path.to_owned());
            }
            Err(error)
        }
    }
}
pub(crate) fn ancestors(path: &Path) -> Result<Vec<Pin>> {
    drive_absolute(path)?;
    let mut paths: Vec<_> = path.ancestors().filter(|p| p.has_root()).collect();
    paths.reverse();
    paths
        .into_iter()
        .map(|p| open_directory(p, false))
        .collect()
}
pub(crate) fn open_source(path: &Path) -> Result<File> {
    reject_path_reparse(path)?;
    let file = OpenOptions::new()
        .read(true)
        .share_mode(FILE_SHARE_READ)
        .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
        .open(path)
        .map_err(|_| {
            fail(
                Failure::BusyOrUnreadable,
                "source is open for writing or unreadable",
            )
        })?;
    regular(&file)?;
    Ok(file)
}
fn digest(file: &mut File, cancel: &AtomicBool) -> Result<String> {
    file.seek(SeekFrom::Start(0)).map_err(io_error)?;
    let mut hash = Sha256::new();
    let mut buffer = [0u8; CHUNK];
    loop {
        check_cancel(cancel)?;
        let count = file.read(&mut buffer).map_err(io_error)?;
        if count == 0 {
            break;
        }
        hash.update(&buffer[..count]);
    }
    Ok(format!("{:x}", hash.finalize()))
}
fn children(path: &Path, cancel: &AtomicBool) -> Result<Vec<String>> {
    let mut result = Vec::new();
    for entry in fs::read_dir(path).map_err(io_error)? {
        check_cancel(cancel)?;
        let entry = entry.map_err(io_error)?;
        result.push(entry_name(&entry.path())?);
    }
    result.sort();
    Ok(result)
}
fn relative_text(path: &Path) -> String {
    path.to_string_lossy().replace('\\', "/")
}

/// Contents of one regular file included in the snapshot.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct CopiedFile {
    /// File path relative to the copied directory.
    pub path: String,
    /// Verified file length in bytes.
    pub bytes: u64,
    /// SHA-256 of the file contents.
    pub sha256: String,
}
/// Verified inventory of a copied profile snapshot.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct CopyReceipt {
    /// Receipt format version.
    pub schema: u32,
    /// Scope of the copied payload.
    pub scope: String,
    source_identity: Identity,
    /// Top-level entries the caller selected.
    pub selected_roots: Vec<String>,
    /// Relative directory names in the copy.
    pub directories: Vec<String>,
    /// Files and their verified digests.
    pub files: Vec<CopiedFile>,
    /// Digest identifying the complete snapshot.
    pub snapshot_sha256: String,
}
/// Result of publishing or verifying the requested snapshot.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CopyOutcome {
    /// A new snapshot was published.
    Copied(CopyReceipt),
    /// The destination already contained the same verified snapshot.
    AlreadyCopied(CopyReceipt),
}

struct SourceFile {
    file: File,
    id: Identity,
    record: CopiedFile,
}
struct SourceDirectory {
    pin: Pin,
    children: Vec<String>,
}
struct Snapshot {
    source: PathBuf,
    _ancestors: Vec<Pin>,
    directories: BTreeMap<PathBuf, SourceDirectory>,
    files: BTreeMap<PathBuf, SourceFile>,
    receipt: CopyReceipt,
}
impl Snapshot {
    fn read(plan: &CopyPlan, cancel: &AtomicBool) -> Result<Self> {
        let pins = ancestors(&plan.source_root)?;
        let source_identity = pins
            .last()
            .ok_or_else(|| fail(Failure::InvalidPlan, "missing source"))?
            .id;
        let mut snapshot = Snapshot {
            source: plan.source_root.clone(),
            _ancestors: pins,
            directories: BTreeMap::new(),
            files: BTreeMap::new(),
            receipt: CopyReceipt {
                schema: 1,
                scope: "selected-payload-copy-not-activated".into(),
                source_identity,
                selected_roots: plan.selected_roots.clone(),
                directories: Vec::new(),
                files: Vec::new(),
                snapshot_sha256: String::new(),
            },
        };
        snapshot.receipt.selected_roots.sort();
        for selected in &plan.selected_roots {
            snapshot.walk(Path::new(selected), cancel)?;
        }
        snapshot.receipt.directories = snapshot
            .directories
            .keys()
            .map(|p| relative_text(p))
            .collect();
        snapshot.receipt.files = snapshot.files.values().map(|f| f.record.clone()).collect();
        let bytes = serde_json::to_vec(&snapshot.receipt)
            .map_err(|_| fail(Failure::Io, "snapshot serialization"))?;
        snapshot.receipt.snapshot_sha256 = format!("{:x}", Sha256::digest(bytes));
        Ok(snapshot)
    }
    fn walk(&mut self, relative: &Path, cancel: &AtomicBool) -> Result<()> {
        check_cancel(cancel)?;
        entry_name(relative)?;
        let path = self.source.join(relative);
        // This is only a kind hint. The following no-follow handle is authoritative.
        let meta = fs::symlink_metadata(&path).map_err(io_error)?;
        if relative.components().count() == 1
            && (relative == Path::new("concat.json")) == meta.is_dir()
        {
            return Err(fail(
                Failure::InvalidPlan,
                "payload root has the wrong kind",
            ));
        }
        if meta.is_dir() {
            let pin = open_directory(&path, false)?;
            let entries = children(&path, cancel)?;
            self.directories.insert(
                relative.to_owned(),
                SourceDirectory {
                    pin,
                    children: entries.clone(),
                },
            );
            for child in entries {
                self.walk(&relative.join(child), cancel)?;
            }
        } else {
            let mut file = open_source(&path)?;
            let (id, bytes) = regular(&file)?;
            let sha256 = digest(&mut file, cancel)?;
            check_cancel(cancel)?;
            let record = CopiedFile {
                path: relative_text(relative),
                bytes,
                sha256,
            };
            self.files
                .insert(relative.to_owned(), SourceFile { file, id, record });
        }
        Ok(())
    }
    fn unchanged(&mut self, cancel: &AtomicBool) -> Result<()> {
        for (relative, entry) in &self.directories {
            check_cancel(cancel)?;
            if directory(&entry.pin.file)? != entry.pin.id
                || children(&self.source.join(relative), cancel)? != entry.children
            {
                return Err(fail(
                    Failure::SourceChanged,
                    "selected directory membership changed",
                ));
            }
        }
        for entry in self.files.values_mut() {
            if regular(&entry.file)? != (entry.id, entry.record.bytes)
                || digest(&mut entry.file, cancel)? != entry.record.sha256
            {
                return Err(fail(
                    Failure::SourceChanged,
                    "selected file identity or bytes changed",
                ));
            }
        }
        Ok(())
    }
}

struct Created {
    relative: PathBuf,
    id: Identity,
    is_dir: bool,
    handle: Option<File>,
}
struct Stage {
    path: PathBuf,
    root: Pin,
    entries: Vec<Created>,
}
impl Stage {
    fn create(parent: &Path, parent_pin: &Pin) -> Result<Self> {
        for _ in 0..8 {
            let mut random = [0u8; 16];
            getrandom::fill(&mut random)
                .map_err(|_| fail(Failure::Io, "staging identity generation"))?;
            let token: String = random.iter().map(|b| format!("{b:02x}")).collect();
            let component = format!("{STAGING_PREFIX}{token}");
            let path = parent.join(&component);
            match create_owned_directory(&parent_pin.file, &component, &path) {
                Err(error) if error.kind == Failure::DestinationExists => continue,
                Err(error) => return Err(error),
                Ok(root) => {
                    return Ok(Stage {
                        path,
                        root,
                        entries: Vec::new(),
                    });
                }
            }
        }
        Err(fail(Failure::Io, "exclusive staging creation"))
    }
    fn directory(&mut self, relative: &Path) -> Result<()> {
        let path = self.path.join(relative);
        let parent = relative.parent().unwrap_or(Path::new(""));
        let parent_handle = if parent.as_os_str().is_empty() {
            &self.root.file
        } else {
            self.entries
                .iter()
                .find(|entry| entry.is_dir && entry.relative == parent)
                .and_then(|entry| entry.handle.as_ref())
                .ok_or_else(|| fail(Failure::Io, "owned staging parent missing"))?
        };
        let pin = create_owned_directory(parent_handle, &entry_name(relative)?, &path)?;
        self.entries.push(Created {
            relative: relative.to_owned(),
            id: pin.id,
            is_dir: true,
            handle: Some(pin.file),
        });
        Ok(())
    }
    fn file(&mut self, relative: &Path) -> Result<&mut File> {
        let file = OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .access_mode(FILE_GENERIC_READ | FILE_GENERIC_WRITE | DELETE)
            .share_mode(FILE_SHARE_READ)
            .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
            .open(self.path.join(relative))
            .map_err(io_error)?;
        let (id, _) = regular(&file)?;
        self.entries.push(Created {
            relative: relative.to_owned(),
            id,
            is_dir: false,
            handle: Some(file),
        });
        Ok(self
            .entries
            .last_mut()
            .expect("just inserted")
            .handle
            .as_mut()
            .expect("owned handle"))
    }
    fn close_children(&mut self) {
        for entry in &mut self.entries {
            entry.handle.take();
        }
    }
    fn verify_owned_membership(
        &self,
        cancel: &AtomicBool,
        observer: &mut impl Observer,
    ) -> Result<()> {
        check_cancel(cancel)?;
        if directory(&self.root.file)? != self.root.id {
            return Err(fail(Failure::Io, "staging root identity changed"));
        }
        let mut expected: BTreeMap<PathBuf, BTreeSet<String>> = BTreeMap::new();
        expected.entry(PathBuf::new()).or_default();
        for entry in &self.entries {
            check_cancel(cancel)?;
            let file = entry
                .handle
                .as_ref()
                .expect("publication keeps handles until verification");
            let found = if entry.is_dir {
                directory(file)?
            } else {
                regular(file)?.0
            };
            if found != entry.id {
                return Err(fail(Failure::Io, "staging object identity changed"));
            }
            expected
                .entry(entry.relative.parent().unwrap_or(Path::new("")).to_owned())
                .or_default()
                .insert(
                    entry
                        .relative
                        .file_name()
                        .and_then(|s| s.to_str())
                        .expect("validated name")
                        .into(),
                );
            if entry.is_dir {
                expected.entry(entry.relative.clone()).or_default();
            }
        }
        for (relative, names) in expected {
            check_cancel(cancel)?;
            let mut actual = BTreeSet::new();
            for child in fs::read_dir(self.path.join(relative)).map_err(io_error)? {
                check_cancel(cancel)?;
                actual.insert(
                    child
                        .map_err(io_error)?
                        .file_name()
                        .into_string()
                        .map_err(|_| fail(Failure::Io, "unexpected staging entry"))?,
                );
            }
            if actual != names {
                return Err(fail(Failure::Io, "unowned staging entry refused"));
            }
            observer.staging_directory_verified().map_err(io_error)?;
        }
        Ok(())
    }
    fn repin_owned(&mut self) -> Result<()> {
        if directory(&self.root.file)? != self.root.id {
            return Err(fail(Failure::Io, "staging identity changed"));
        }
        // Re-pin closed ancestors in creation order before looking up descendants.
        for entry in &mut self.entries {
            if entry.handle.is_some() {
                continue;
            }
            let file = if entry.is_dir {
                open_directory(&self.path.join(&entry.relative), true)?.file
            } else {
                OpenOptions::new()
                    .access_mode(FILE_GENERIC_READ | DELETE)
                    .share_mode(FILE_SHARE_READ)
                    .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
                    .open(self.path.join(&entry.relative))
                    .map_err(io_error)?
            };
            let found = if entry.is_dir {
                directory(&file)?
            } else {
                regular(&file)?.0
            };
            if found != entry.id {
                return Err(fail(Failure::Io, "cleanup object identity differs"));
            }
            entry.handle = Some(file);
        }
        Ok(())
    }
    fn verify_published(&mut self, receipt: &CopyReceipt) -> Result<()> {
        self.repin_owned()?;
        let committed = AtomicBool::new(false);
        let mut expected: BTreeMap<PathBuf, (u64, String)> = receipt
            .files
            .iter()
            .map(|file| (PathBuf::from(&file.path), (file.bytes, file.sha256.clone())))
            .collect();
        let bytes = serde_json::to_vec_pretty(receipt)
            .map_err(|_| fail(Failure::Io, "receipt serialization"))?;
        expected.insert(
            PathBuf::from(RECEIPT),
            (bytes.len() as u64, format!("{:x}", Sha256::digest(&bytes))),
        );
        for entry in self.entries.iter_mut().filter(|entry| !entry.is_dir) {
            let (bytes, hash) = expected
                .get(&entry.relative)
                .ok_or_else(|| fail(Failure::Io, "unexpected owned file"))?;
            let file = entry
                .handle
                .as_mut()
                .expect("all published children are pinned");
            if regular(file)? != (entry.id, *bytes) || digest(file, &committed)? != *hash {
                return Err(fail(
                    Failure::Io,
                    "published content differs from validated source",
                ));
            }
        }
        self.verify_owned_membership(&committed, &mut NoObserver)
    }
    fn cleanup(&mut self) -> Result<()> {
        self.repin_owned()?;
        for entry in self.entries.iter_mut().rev() {
            let file = entry
                .handle
                .take()
                .expect("all cleanup handles were pinned");
            if entry.is_dir {
                delete_staging_directory(&file)?;
            } else {
                delete_owned(&file)?;
            }
            drop(file);
        }
        // Foreign extra children make directory deletion fail; they are not removed.
        delete_staging_directory(&self.root.file)
    }
}

fn delete_staging_directory(directory: &File) -> Result<()> {
    use windows_sys::Win32::Foundation::ERROR_DIR_NOT_EMPTY;

    // Windows can keep a child pending deletion until a concurrent reader closes
    // its handle. Retry only the pinned directory, never enumerate or remove extras.
    for delay_ms in [2, 5, 10, 20, 40, 80, 160] {
        match delete_owned(directory) {
            Err(error) if error.os_error == Some(ERROR_DIR_NOT_EMPTY as i32) => {
                std::thread::sleep(std::time::Duration::from_millis(delay_ms));
            }
            result => return result,
        }
    }
    delete_owned(directory)
}

pub(crate) fn delete_owned(file: &File) -> Result<()> {
    let info = FILE_DISPOSITION_INFO { DeleteFile: true };
    // SAFETY: a live owned DELETE handle and a valid fixed-size information buffer.
    if unsafe {
        SetFileInformationByHandle(
            file.as_raw_handle(),
            FileDispositionInfo,
            (&info as *const FILE_DISPOSITION_INFO).cast(),
            std::mem::size_of::<FILE_DISPOSITION_INFO>() as u32,
        )
    } == 0
    {
        return Err(io_error(io::Error::last_os_error()));
    }
    Ok(())
}

pub(crate) fn publish_no_replace(root: &File, parent: &File, target: &Path) -> Result<()> {
    drive_absolute(target)?;
    directory(parent)?;
    // All target ancestors remain pinned, including the parent read/name guard.
    // This platform accepts Win32's null-root absolute-name form; the relative
    // root-handle form returned ERROR_INVALID_PARAMETER in the actual test.
    let wide: Vec<u16> = target.as_os_str().encode_wide().chain(Some(0)).collect();
    let filename_bytes = (wide.len() - 1)
        .checked_mul(2)
        .ok_or_else(|| fail(Failure::InvalidPlan, "path too long"))?;
    let bytes = std::mem::offset_of!(FILE_RENAME_INFO, FileName)
        .checked_add(wide.len() * 2)
        .ok_or_else(|| fail(Failure::InvalidPlan, "path too long"))?;
    let size = u32::try_from(bytes).map_err(|_| fail(Failure::InvalidPlan, "path too long"))?;
    // usize storage supplies the pointer alignment required by FILE_RENAME_INFO.
    let mut storage = vec![0usize; bytes.div_ceil(std::mem::size_of::<usize>())];
    let info = storage.as_mut_ptr().cast::<FILE_RENAME_INFO>();
    // SAFETY: aligned owned storage includes the complete variable-length name.
    let ok = unsafe {
        (*info).Anonymous.ReplaceIfExists = false;
        (*info).RootDirectory = std::ptr::null_mut();
        (*info).FileNameLength = u32::try_from(filename_bytes)
            .map_err(|_| fail(Failure::InvalidPlan, "path too long"))?;
        std::ptr::copy_nonoverlapping(wide.as_ptr(), (*info).FileName.as_mut_ptr(), wide.len());
        SetFileInformationByHandle(root.as_raw_handle(), FileRenameInfo, info.cast(), size)
    };
    if ok == 0 {
        let error = io::Error::last_os_error();
        return Err(if matches!(error.raw_os_error(), Some(80 | 183)) {
            fail(
                Failure::DestinationExists,
                "target appeared before exclusive publication",
            )
        } else {
            io_error(error)
        });
    }
    Ok(())
}

trait Observer {
    fn chunk_written(&mut self) -> io::Result<()> {
        Ok(())
    }
    fn before_publish(&mut self, _stage: &Path, _target: &Path) -> io::Result<()> {
        Ok(())
    }
    fn staging_directory_verified(&mut self) -> io::Result<()> {
        Ok(())
    }
    fn after_publish(&mut self, _target: &Path) -> io::Result<()> {
        Ok(())
    }
}
struct NoObserver;
impl Observer for NoObserver {}

/// Copies only the selected payload. Returns no success until every copied file
/// and receipt is flushed and the owned directory is published without replace.
/// A late cancellation after that publication cannot undo a committed copy.
pub fn copy_selected(plan: &CopyPlan, cancel: &AtomicBool) -> Result<CopyOutcome> {
    copy_with(plan, cancel, &mut NoObserver)
}

fn copy_with(
    plan: &CopyPlan,
    cancel: &AtomicBool,
    observer: &mut impl Observer,
) -> Result<CopyOutcome> {
    check_cancel(cancel)?;
    name(&plan.destination_name)?;
    if plan
        .destination_name
        .to_ascii_lowercase()
        .starts_with(STAGING_PREFIX)
        || plan.selected_roots.is_empty()
    {
        return Err(fail(
            Failure::InvalidPlan,
            "empty selection or reserved destination",
        ));
    }
    let mut selected = BTreeSet::new();
    for root in &plan.selected_roots {
        name(root)?;
        if !PAYLOAD_ROOTS.contains(&root.as_str()) || !selected.insert(root) {
            return Err(fail(
                Failure::DisallowedSelection,
                "selection is not an approved payload root",
            ));
        }
    }
    let mut parent_pins = ancestors(&plan.destination_parent)?;
    let mut source = Snapshot::read(plan, cancel)?;
    if parent_pins
        .iter()
        .any(|pin| pin.id == source.receipt.source_identity)
    {
        return Err(fail(Failure::InvalidPlan, "destination is inside source"));
    }
    let target = plan.destination_parent.join(&plan.destination_name);
    match fs::symlink_metadata(&target) {
        Ok(_) => return verify_existing(&target, &source.receipt, cancel),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(io_error(e)),
    }
    check_cancel(cancel)?;
    let mut stage = Stage::create(
        &plan.destination_parent,
        parent_pins.last().expect("absolute parent pin"),
    )?;
    // Retain the replacement name guard through any error cleanup as well.
    let mut publication_parent = None;
    let operation = (|| {
        for relative in source.directories.keys() {
            check_cancel(cancel)?;
            stage.directory(relative)?;
        }
        for (relative, original) in &mut source.files {
            check_cancel(cancel)?;
            original.file.seek(SeekFrom::Start(0)).map_err(io_error)?;
            let copied = stage.file(relative)?;
            let mut buffer = [0u8; CHUNK];
            let mut hash = Sha256::new();
            loop {
                check_cancel(cancel)?;
                let count = original.file.read(&mut buffer).map_err(io_error)?;
                if count == 0 {
                    break;
                }
                copied.write_all(&buffer[..count]).map_err(io_error)?;
                hash.update(&buffer[..count]);
                observer.chunk_written().map_err(io_error)?;
            }
            copied.sync_all().map_err(io_error)?;
            if format!("{:x}", hash.finalize()) != original.record.sha256
                || regular(copied)?.1 != original.record.bytes
                || digest(copied, cancel)? != original.record.sha256
            {
                return Err(fail(
                    Failure::SourceChanged,
                    "copy digest did not match pinned source",
                ));
            }
        }
        let receipt_bytes = serde_json::to_vec_pretty(&source.receipt)
            .map_err(|_| fail(Failure::Io, "receipt serialization"))?;
        let receipt_file = stage.file(Path::new(RECEIPT))?;
        receipt_file.write_all(&receipt_bytes).map_err(io_error)?;
        receipt_file.sync_all().map_err(io_error)?;
        observer
            .before_publish(&stage.path, &target)
            .map_err(io_error)?;
        check_cancel(cancel)?;
        source.unchanged(cancel)?;
        stage.verify_owned_membership(cancel, observer)?;
        check_cancel(cancel)?;
        // The rename opens the destination directory for FILE_WRITE_DATA. Keep
        // a real read/name guard while allowing that write open, then retire all
        // redundant strict guards for this same directory object (including a
        // shared source ancestor). No selected source file/directory is relaxed.
        let replacement_parent = open_directory_shared(&plan.destination_parent, false, true)?;
        if replacement_parent.id != parent_pins.last().expect("parent pin").id {
            return Err(fail(Failure::Io, "publication parent identity changed"));
        }
        let parent_id = replacement_parent.id;
        publication_parent = Some(replacement_parent);
        parent_pins.retain(|pin| pin.id != parent_id);
        source._ancestors.retain(|pin| pin.id != parent_id);
        // The rename is performed on the still-owned root handle. Windows requires
        // descendants' incompatible handles to close before renaming the directory.
        stage.close_children();
        check_cancel(cancel)?;
        publish_no_replace(
            &stage.root.file,
            &publication_parent.as_ref().expect("publication guard").file,
            &target,
        )?;
        stage.path = target.clone();
        observer.after_publish(&target).map_err(io_error)?;
        stage.verify_published(&source.receipt)?;
        Ok(CopyOutcome::Copied(source.receipt.clone()))
    })();
    match operation {
        Ok(outcome) => Ok(outcome),
        Err(mut error) => {
            if stage.cleanup().is_err() {
                error.cleanup_required = Some(stage.path.clone());
            }
            Err(error)
        }
    }
}

fn verify_existing(
    target: &Path,
    expected: &CopyReceipt,
    cancel: &AtomicBool,
) -> Result<CopyOutcome> {
    let target_pin = open_directory(target, false)?;
    if target_pin.id == expected.source_identity {
        return Err(fail(
            Failure::DestinationExists,
            "source cannot be its own target",
        ));
    }
    let mut receipt_file = open_source(&target.join(RECEIPT)).map_err(|_| {
        fail(
            Failure::DestinationExists,
            "existing target is not this copy",
        )
    })?;
    if regular(&receipt_file)?.1 > 16 * 1024 * 1024 {
        return Err(fail(
            Failure::DestinationExists,
            "existing receipt is outside bounds",
        ));
    }
    let mut bytes = Vec::new();
    receipt_file.read_to_end(&mut bytes).map_err(io_error)?;
    let actual: CopyReceipt = serde_json::from_slice(&bytes)
        .map_err(|_| fail(Failure::DestinationExists, "existing receipt differs"))?;
    if &actual != expected {
        return Err(fail(
            Failure::DestinationExists,
            "existing target belongs to another input",
        ));
    }
    let mut children_expected: BTreeMap<PathBuf, BTreeSet<String>> = BTreeMap::new();
    children_expected
        .entry(PathBuf::new())
        .or_default()
        .insert(RECEIPT.into());
    for path in expected
        .directories
        .iter()
        .chain(expected.files.iter().map(|r| &r.path))
    {
        let relative = PathBuf::from(path);
        children_expected
            .entry(relative.parent().unwrap_or(Path::new("")).to_owned())
            .or_default()
            .insert(
                relative
                    .file_name()
                    .and_then(|s| s.to_str())
                    .expect("generated relative path")
                    .to_owned(),
            );
    }
    for path in &expected.directories {
        children_expected.entry(PathBuf::from(path)).or_default();
    }
    let mut pins = vec![target_pin];
    for (relative, names) in children_expected {
        check_cancel(cancel)?;
        if !relative.as_os_str().is_empty() {
            pins.push(open_directory(&target.join(&relative), false)?);
        }
        let mut found = BTreeSet::new();
        for entry in fs::read_dir(target.join(relative)).map_err(io_error)? {
            check_cancel(cancel)?;
            let entry = entry.map_err(io_error)?;
            let value = entry
                .file_name()
                .into_string()
                .map_err(|_| fail(Failure::DestinationExists, "non-text target entry"))?;
            found.insert(value);
        }
        if found != names {
            return Err(fail(
                Failure::DestinationExists,
                "existing target membership differs",
            ));
        }
    }
    let mut files = Vec::new();
    for record in &expected.files {
        check_cancel(cancel)?;
        let mut file = open_source(&target.join(&record.path))?;
        if regular(&file)?.1 != record.bytes || digest(&mut file, cancel)? != record.sha256 {
            return Err(fail(
                Failure::DestinationExists,
                "existing copied file differs",
            ));
        }
        files.push(file);
    }
    Ok(CopyOutcome::AlreadyCopied(expected.clone()))
}

#[cfg(test)]
#[path = "migration_copy_tests.rs"]
mod tests;

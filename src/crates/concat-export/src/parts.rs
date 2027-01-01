// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! An export's picture written in parts, so an export that stops - a
//! driver that fails an hour in, a worker that dies, the app closed - is
//! taken up again at the part it stopped in, not from its first frame.
//!
//! Each part is a file of its own, beside the output in a hidden folder,
//! encoded from a keyframe; a small manifest there says which parts are
//! finished and for which export. The next export of the same edit, at the
//! same size, rate and settings, to the same file, finds them and renders
//! only what is missing; the parts are then copied into one file without
//! being encoded again (`concat_media::join`). A different edit, or other
//! settings, finds a manifest that is not its own and starts afresh.
//!
//! An export short enough that losing it costs little is written whole,
//! as it always was.

use std::fs::{File, OpenOptions};
use std::io::{self, Read, Write};
use std::ops::Range;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use sha2::{Digest, Sha256};
use tempfile::NamedTempFile;

use concat_core::frame::YuvLayout;
use concat_core::time::{FrameRate, Rational};
use concat_media::{Encoder, Error};

use crate::{Drawn, Writer};

/// How long a part runs. Long enough that opening an encoder for each
/// costs nothing that shows; short enough that an export that stops loses
/// at most this much of its work.
const PART_SECONDS: i64 = 30;

/// Under this, an export is written whole: a failure costs little, and
/// nothing about its file changes.
const WHOLE_UNDER_SECONDS: i64 = 120;

/// What lets an export be taken up again, from whoever flattened it.
#[derive(Clone, Debug, Default)]
pub struct Resume {
    /// What the edit is: a digest of the project and of the files it
    /// reads. With the same key, size, rate and settings, the parts
    /// already written are the parts this export would write.
    pub key: String,
    /// Frames a part. None: thirty seconds' worth, and an export under two
    /// minutes written whole.
    pub part_frames: Option<i64>,
    /// For tests: after this many parts are written by this run, the
    /// export stops as a crash would, its parts left where they are.
    pub stop_after: Option<usize>,
}

/// The ranges of frames an export of `total` frames is written in.
pub(crate) fn ranges(total: i64, rate: FrameRate, part_frames: Option<i64>) -> Vec<Range<i64>> {
    let fps = rate.fps().as_f64();
    let size = match part_frames {
        Some(frames) => frames.max(1),
        None => {
            if (total as f64) < fps * WHOLE_UNDER_SECONDS as f64 {
                return std::iter::once(0..total).collect();
            }
            ((fps * PART_SECONDS as f64).round() as i64).max(1)
        }
    };
    (0..total)
        .step_by(usize::try_from(size).unwrap_or(usize::MAX))
        .map(|start| start..(start + size).min(total))
        .collect()
}

/// The complete output name keeps different containers in different folders.
pub(crate) fn folder_for(output: &Path) -> PathBuf {
    let mut name = std::ffi::OsString::from(".");
    name.push(output.file_name().unwrap_or(std::ffi::OsStr::new("concat")));
    name.push(".concat-parts");
    output.parent().unwrap_or(Path::new(".")).join(name)
}

/// A strong, stable digest; old version-one receipts cannot authorize reuse.
pub fn digest(text: &str) -> String {
    format!("{:x}", Sha256::digest(text.as_bytes()))
}

fn invalid(why: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, why.into())
}

fn media_error(operation: &'static str, path: &Path, error: io::Error) -> Error {
    Error::Ffi {
        operation,
        path: path.to_path_buf(),
        detail: error.to_string(),
    }
}

fn read_file(path: &Path) -> io::Result<File> {
    let mut options = OpenOptions::new();
    options.read(true);
    // Keep the input's name and bytes stable while it is being checked.
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        options.share_mode(1);
    }
    options.open(path)
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct Stamp {
    bytes: u64,
    sha256: String,
}

fn hash_open_file(file: &mut File, cancel: &AtomicBool) -> io::Result<Stamp> {
    use std::io::Seek;
    let before = file.metadata()?;
    if !before.is_file() {
        return Err(invalid("an export input is not a regular file"));
    }
    file.rewind()?;
    let mut hash = Sha256::new();
    let mut bytes = 0_u64;
    let mut buffer = [0_u8; 64 * 1024];
    loop {
        if cancel.load(Ordering::Relaxed) {
            return Err(io::Error::new(
                io::ErrorKind::Interrupted,
                "export cancelled",
            ));
        }
        let read = file.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        bytes = bytes
            .checked_add(read as u64)
            .ok_or_else(|| invalid("input is too large"))?;
        hash.update(&buffer[..read]);
    }
    let after = file.metadata()?;
    if before.len() != bytes || after.len() != bytes || before.modified()? != after.modified()? {
        return Err(invalid(
            "an export input changed while it was being fingerprinted",
        ));
    }
    Ok(Stamp {
        bytes,
        sha256: format!("{:x}", hash.finalize()),
    })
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

fn file_identity(file: &File) -> io::Result<(String, u64)> {
    #[cfg(windows)]
    {
        use std::os::windows::io::AsRawHandle;
        use windows_sys::Win32::Storage::FileSystem::{
            BY_HANDLE_FILE_INFORMATION, GetFileInformationByHandle,
        };
        // SAFETY: this output-only structure contains integers and FILETIMEs.
        let mut info: BY_HANDLE_FILE_INFORMATION = unsafe { std::mem::zeroed() };
        // SAFETY: the File keeps its native handle live and info is writable.
        if unsafe { GetFileInformationByHandle(file.as_raw_handle(), &mut info) } == 0 {
            return Err(io::Error::last_os_error());
        }
        let index = (u64::from(info.nFileIndexHigh) << 32) | u64::from(info.nFileIndexLow);
        Ok((
            format!("w:{:x}:{index:x}", info.dwVolumeSerialNumber),
            u64::from(info.nNumberOfLinks),
        ))
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let metadata = file.metadata()?;
        Ok((
            format!("u:{:x}:{:x}", metadata.dev(), metadata.ino()),
            metadata.nlink(),
        ))
    }
    #[cfg(not(any(windows, unix)))]
    {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "native file identity is unavailable",
        ))
    }
}

fn stamp(path: &Path) -> io::Result<(Stamp, String)> {
    let metadata = std::fs::symlink_metadata(path)?;
    if is_link(&metadata) || !metadata.is_file() {
        return Err(invalid("a recorded part is not an ordinary file"));
    }
    let mut file = read_file(path)?;
    let (identity, links) = file_identity(&file)?;
    if links != 1 {
        return Err(invalid("a recorded part has additional hard links"));
    }
    Ok((
        hash_open_file(&mut file, &AtomicBool::new(false))?,
        identity,
    ))
}

fn feed_path(hash: &mut Sha256, path: &Path) {
    let bytes = path.as_os_str().as_encoded_bytes();
    hash.update((bytes.len() as u64).to_le_bytes());
    hash.update(bytes);
}

/// The actual files read by a render, fingerprinted on the render's worker.
/// Memory use is bounded by a 64 KiB read buffer per file, not media size.
pub(crate) struct Sources {
    files: Vec<PathBuf>,
    caches: Vec<PathBuf>,
    pub(crate) key: String,
}

impl Sources {
    pub(crate) fn capture<'a>(
        pictures: impl IntoIterator<Item = &'a crate::ExportClip>,
        audio: &[concat_media::audio::AudioClip],
        cancel: &AtomicBool,
    ) -> io::Result<Self> {
        // Use the mixer's actual inputs: separated stems replace their source,
        // and zero-gain stems are absent from audio_pieces altogether.
        let mut files: Vec<_> = audio.iter().map(|clip| clip.path.clone()).collect();
        let mut caches = Vec::new();
        for clip in pictures {
            let picture = matches!(clip.kind, crate::ClipKind::Video | crate::ClipKind::Image)
                && !clip.hidden;
            if picture && !clip.path.is_empty() {
                files.push(PathBuf::from(&clip.path));
            }
            if picture && let Some(crate::ExportBackdrop::Image { path, .. }) = &clip.backdrop {
                files.push(PathBuf::from(path));
            }
            if picture && clip.cutout.is_some() && !clip.mask_dir.is_empty() {
                caches.push(PathBuf::from(&clip.mask_dir));
            }
            if picture && clip.stabilize.is_some() && !clip.motion_dir.is_empty() {
                caches.push(PathBuf::from(&clip.motion_dir));
            }
        }
        files.sort();
        files.dedup();
        caches.sort();
        caches.dedup();
        let key = Self::fingerprint(&files, &caches, cancel)?;
        Ok(Self { files, caches, key })
    }

    fn fingerprint(
        files: &[PathBuf],
        caches: &[PathBuf],
        cancel: &AtomicBool,
    ) -> io::Result<String> {
        fn cache_files(path: &Path, files: &mut Vec<PathBuf>) -> io::Result<()> {
            let metadata = std::fs::symlink_metadata(path)?;
            if is_link(&metadata) {
                return Err(invalid("linked render cache"));
            }
            if metadata.is_file() {
                files.push(path.to_path_buf());
            } else if metadata.is_dir() {
                for entry in std::fs::read_dir(path)? {
                    cache_files(&entry?.path(), files)?;
                }
            } else {
                return Err(invalid("unsupported render cache entry"));
            }
            Ok(())
        }
        let mut hash = Sha256::new();
        hash.update(b"BK CUT export sources 2\0");
        let mut all = files.to_vec();
        for cache in caches {
            feed_path(&mut hash, cache);
            match std::fs::symlink_metadata(cache) {
                Ok(_) => {
                    hash.update([1]);
                    cache_files(cache, &mut all)?;
                }
                Err(error) if error.kind() == io::ErrorKind::NotFound => hash.update([0]),
                Err(error) => return Err(error),
            }
        }
        all.sort();
        all.dedup();
        for path in all {
            feed_path(&mut hash, &path);
            let stamp = hash_open_file(&mut read_file(&path)?, cancel)?;
            hash.update(stamp.bytes.to_le_bytes());
            hash.update(stamp.sha256.as_bytes());
        }
        Ok(format!("{:x}", hash.finalize()))
    }

    pub(crate) fn verify(&self, cancel: &AtomicBool) -> io::Result<()> {
        if Self::fingerprint(&self.files, &self.caches, cancel)? != self.key {
            return Err(invalid(
                "source media changed during export; retained parts are not reusable",
            ));
        }
        Ok(())
    }
}

const MANIFEST: &str = "manifest";
const VERSION: &str = "BK CUT export parts 2";
const LEASE_VERSION: &str = "BK CUT export lease 2";
const MAX_MANIFEST: u64 = 1024 * 1024;

#[derive(Clone, Debug, PartialEq, Eq)]
struct Part {
    index: usize,
    name: String,
    stamp: Stamp,
    identity: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct Receipt {
    output: String,
    fingerprint: String,
    parts: Vec<Part>,
}

impl Receipt {
    fn text(&self) -> String {
        let mut text = format!(
            "{VERSION}\n{}\n{}\n",
            self.output,
            if self.fingerprint.is_empty() {
                "-"
            } else {
                &self.fingerprint
            }
        );
        for part in &self.parts {
            text.push_str(&format!(
                "{}\t{}\t{}\t{}\t{}\n",
                part.index, part.name, part.stamp.bytes, part.stamp.sha256, part.identity
            ));
        }
        text
    }

    fn read(folder: &Path, output: &str) -> io::Result<Self> {
        let path = folder.join(MANIFEST);
        let metadata = std::fs::symlink_metadata(&path)?;
        if !metadata.is_file() || is_link(&metadata) || metadata.len() > MAX_MANIFEST {
            return Err(invalid(
                "unrecognized export parts receipt; directory was preserved",
            ));
        }
        let mut text = String::new();
        read_file(&path)?
            .take(MAX_MANIFEST + 1)
            .read_to_string(&mut text)?;
        if text.len() as u64 > MAX_MANIFEST {
            return Err(invalid("export receipt is too large"));
        }
        let mut lines = text.lines();
        if lines.next() != Some(VERSION) || lines.next() != Some(output) {
            return Err(invalid(
                "unowned or legacy export parts directory was preserved",
            ));
        }
        let fingerprint = lines
            .next()
            .ok_or_else(|| invalid("missing export fingerprint"))?;
        let hex = |s: &str| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit());
        if fingerprint != "-" && !hex(fingerprint) {
            return Err(invalid("invalid export fingerprint"));
        }
        let mut parts = Vec::new();
        for line in lines {
            let fields: Vec<_> = line.split('\t').collect();
            if fields.len() != 5 {
                return Err(invalid("invalid part receipt"));
            }
            let index: usize = fields[0]
                .parse()
                .map_err(|_| invalid("invalid part index"))?;
            let name = fields[1];
            let prefix = format!("part-{index:05}-");
            let safe_name = name.strip_prefix(&prefix).is_some_and(|tail| {
                tail.rsplit_once('.').is_some_and(|(nonce, extension)| {
                    !nonce.is_empty()
                        && nonce.bytes().all(|b| b.is_ascii_alphanumeric())
                        && matches!(extension, "mp4" | "mov" | "webm")
                })
            });
            let bytes = fields[2]
                .parse::<u64>()
                .map_err(|_| invalid("invalid part length"))?;
            let identity = fields[4]
                .strip_prefix("u:")
                .or_else(|| fields[4].strip_prefix("w:"));
            let valid_identity = identity.is_some_and(|id| {
                id.split_once(':').is_some_and(|(a, b)| {
                    !a.is_empty()
                        && !b.is_empty()
                        && a.bytes()
                            .chain(b.bytes())
                            .all(|byte| byte.is_ascii_hexdigit())
                })
            });
            if index != parts.len()
                || !safe_name
                || bytes == 0
                || !hex(fields[3])
                || !valid_identity
            {
                return Err(invalid("unrecognized export part entry"));
            }
            parts.push(Part {
                index,
                name: name.into(),
                stamp: Stamp {
                    bytes,
                    sha256: fields[3].into(),
                },
                identity: fields[4].into(),
            });
        }
        Ok(Self {
            output: output.into(),
            fingerprint: if fingerprint == "-" {
                String::new()
            } else {
                fingerprint.into()
            },
            parts,
        })
    }
}

fn try_lease(file: &File) -> io::Result<()> {
    #[cfg(not(target_os = "android"))]
    {
        file.try_lock().map_err(|error| match error {
            std::fs::TryLockError::WouldBlock => io::Error::new(
                io::ErrorKind::WouldBlock,
                "another export holds the parts lease",
            ),
            std::fs::TryLockError::Error(error) => error,
        })
    }
    #[cfg(target_os = "android")]
    {
        use std::os::fd::AsRawFd;
        loop {
            // SAFETY: File owns the descriptor throughout this nonblocking kernel call.
            if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == 0 {
                return Ok(());
            }
            let error = io::Error::last_os_error();
            if error.kind() != io::ErrorKind::Interrupted {
                return Err(error);
            }
        }
    }
}

fn pin_directory(path: &Path) -> io::Result<File> {
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        // Open the directory itself, never a reparse target; deny rename/deletion.
        options.custom_flags(0x0220_0000).share_mode(3);
    }
    let file = options.open(path)?;
    if !file.metadata()?.is_dir() {
        return Err(invalid("parts parent is not a directory"));
    }
    Ok(file)
}

fn check_name(file: &File, path: &Path) -> io::Result<()> {
    let named = std::fs::symlink_metadata(path)?;
    if is_link(&named) {
        return Err(invalid("owned export path was replaced by a link"));
    }
    let opened = file.metadata()?;
    if opened.is_dir() != named.is_dir() || opened.is_file() != named.is_file() {
        return Err(invalid("owned export path was replaced"));
    }
    if opened.is_file() && file_identity(file)?.1 != 1 {
        return Err(invalid("owned export lease has additional hard links"));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if (opened.dev(), opened.ino()) != (named.dev(), named.ino()) {
            return Err(invalid("owned export path no longer names its held file"));
        }
    }
    // Windows handles were opened without FILE_SHARE_DELETE, so names cannot
    // be replaced while these handles remain live.
    Ok(())
}

/// A permanent sibling lock prevents unlink/recreate from splitting the lease.
/// Cleanup never removes this file, and never recursively removes any directory.
struct Directory {
    folder: PathBuf,
    receipt: Mutex<Receipt>,
    _lease: File,
    lease_path: PathBuf,
    _parent: File,
    pin: Mutex<Option<File>>,
}

impl Directory {
    fn acquire(output: &Path) -> io::Result<Self> {
        let parent = output.parent().unwrap_or(Path::new(".")).canonicalize()?;
        let output = parent.join(
            output
                .file_name()
                .ok_or_else(|| invalid("output needs a file name"))?,
        );
        let identity = output.to_string_lossy().into_owned();
        #[cfg(windows)]
        let identity = identity.to_lowercase();
        let output_key = digest(&identity);
        let folder = folder_for(&output);
        let mut lock_name = folder.as_os_str().to_os_string();
        lock_name.push(".lock");
        let lock_path = PathBuf::from(lock_name);
        let parent_pin = pin_directory(&parent)?;
        let mut options = OpenOptions::new();
        options.read(true).write(true);
        #[cfg(windows)]
        {
            use std::os::windows::fs::OpenOptionsExt;
            options.custom_flags(0x0020_0000).share_mode(3);
        }
        let (mut lease, fresh) = match options.clone().create_new(true).open(&lock_path) {
            Ok(file) => (file, true),
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => {
                let metadata = std::fs::symlink_metadata(&lock_path)?;
                if is_link(&metadata) || !metadata.is_file() {
                    return Err(invalid("unrecognized export lease was preserved"));
                }
                (options.open(&lock_path)?, false)
            }
            Err(error) => return Err(error),
        };
        try_lease(&lease)?;
        check_name(&lease, &lock_path)?;
        let marker = format!("{LEASE_VERSION}\n{output_key}\n");
        if fresh {
            lease.write_all(marker.as_bytes())?;
            lease.sync_all()?;
        } else {
            let mut actual = String::new();
            (&mut lease).take(256).read_to_string(&mut actual)?;
            if actual != marker {
                return Err(invalid("unrecognized export lease was preserved"));
            }
        }
        let created = match std::fs::create_dir(&folder) {
            Ok(()) => true,
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => false,
            Err(error) => return Err(error),
        };
        let metadata = std::fs::symlink_metadata(&folder)?;
        if !metadata.is_dir() || is_link(&metadata) {
            return Err(invalid("unowned parts path was preserved"));
        }
        let pin = pin_directory(&folder)?;
        let receipt = if created {
            let receipt = Receipt {
                output: output_key,
                fingerprint: String::new(),
                parts: Vec::new(),
            };
            Self::publish(&folder, &receipt, true)?;
            receipt
        } else {
            Receipt::read(&folder, &output_key)?
        };
        Ok(Self {
            folder,
            receipt: Mutex::new(receipt),
            _lease: lease,
            lease_path: lock_path,
            _parent: parent_pin,
            pin: Mutex::new(Some(pin)),
        })
    }

    fn publish(folder: &Path, receipt: &Receipt, first: bool) -> io::Result<()> {
        let mut scratch = tempfile::Builder::new()
            .prefix(".receipt-")
            .tempfile_in(folder)?;
        scratch.write_all(receipt.text().as_bytes())?;
        scratch.as_file().sync_all()?;
        let destination = folder.join(MANIFEST);
        let file = if first {
            scratch.persist_noclobber(destination)
        } else {
            scratch.persist(destination)
        }
        .map_err(|error| error.error)?;
        file.sync_all()?;
        #[cfg(unix)]
        File::open(folder)?.sync_all()?;
        Ok(())
    }

    fn check_receipt(&self, receipt: &Receipt) -> io::Result<()> {
        check_name(&self._lease, &self.lease_path)?;
        let pin = self
            .pin
            .lock()
            .map_err(|_| invalid("parts pin lock poisoned"))?;
        check_name(
            pin.as_ref()
                .ok_or_else(|| invalid("parts owner already settled"))?,
            &self.folder,
        )?;
        if Receipt::read(&self.folder, &receipt.output)? != *receipt {
            return Err(invalid(
                "parts receipt changed outside its owner; contents were preserved",
            ));
        }
        Ok(())
    }

    fn same_part(&self, part: &Part) -> bool {
        stamp(&self.folder.join(&part.name))
            .is_ok_and(|(actual, identity)| actual == part.stamp && identity == part.identity)
    }

    fn remove_verified(&self, part: &Part) -> io::Result<()> {
        if self.same_part(part) {
            std::fs::remove_file(self.folder.join(&part.name))?;
        }
        // A missing, linked or replaced member has lost our proof of ownership.
        Ok(())
    }

    fn prepare(&self, fingerprint: &str, count: usize) -> io::Result<Vec<Part>> {
        let mut receipt = self
            .receipt
            .lock()
            .map_err(|_| invalid("parts receipt lock poisoned"))?;
        self.check_receipt(&receipt)?;
        let done = if receipt.fingerprint == fingerprint {
            receipt
                .parts
                .iter()
                .take(count)
                .take_while(|part| self.same_part(part))
                .count()
        } else {
            0
        };
        for part in &receipt.parts[done..] {
            self.remove_verified(part)?;
        }
        let next = Receipt {
            fingerprint: fingerprint.into(),
            parts: receipt.parts[..done].to_vec(),
            ..receipt.clone()
        };
        Self::publish(&self.folder, &next, false)?;
        *receipt = next;
        Ok(receipt.parts.clone())
    }

    fn temporary(&self, index: usize, container: &str) -> io::Result<NamedTempFile> {
        tempfile::Builder::new()
            .prefix(&format!("part-{index:05}-"))
            .suffix(&format!(".{container}"))
            .tempfile_in(&self.folder)
    }

    fn completed(&self, index: usize, mut temporary: NamedTempFile) -> io::Result<PathBuf> {
        temporary.as_file().sync_all()?;
        let stamp = hash_open_file(temporary.as_file_mut(), &AtomicBool::new(false))?;
        let (identity, links) = file_identity(temporary.as_file())?;
        if links != 1 {
            return Err(invalid("completed part has additional hard links"));
        }
        if stamp.bytes == 0 {
            return Err(invalid("encoded part is empty"));
        }
        let name = temporary
            .path()
            .file_name()
            .and_then(|name| name.to_str())
            .ok_or_else(|| invalid("invalid temporary part name"))?
            .to_owned();
        let part = Part {
            index,
            name,
            stamp,
            identity,
        };
        let mut receipt = self
            .receipt
            .lock()
            .map_err(|_| invalid("parts receipt lock poisoned"))?;
        self.check_receipt(&receipt)?;
        if index != receipt.parts.len() {
            return Err(invalid("part completed out of order"));
        }
        let (file, path) = temporary.keep().map_err(|error| error.error)?;
        drop(file);
        if !self.same_part(&part) {
            return Err(invalid("completed part changed before publication"));
        }
        let mut next = receipt.clone();
        next.parts.push(part.clone());
        if let Err(error) = Self::publish(&self.folder, &next, false) {
            let _ = self.remove_verified(&part);
            return Err(error);
        }
        *receipt = next;
        Ok(path)
    }

    fn verified_files(&self, fingerprint: &str, count: usize) -> io::Result<Vec<File>> {
        let receipt = self
            .receipt
            .lock()
            .map_err(|_| invalid("parts receipt lock poisoned"))?;
        self.check_receipt(&receipt)?;
        if receipt.fingerprint != fingerprint || receipt.parts.len() != count {
            return Err(invalid("not every export part has a matching receipt"));
        }
        let mut files = Vec::new();
        for part in &receipt.parts {
            let path = self.folder.join(&part.name);
            if is_link(&std::fs::symlink_metadata(&path)?) {
                return Err(invalid("a recorded part was replaced by a link"));
            }
            let mut file = read_file(&path)?;
            if file_identity(&file)? != (part.identity.clone(), 1)
                || hash_open_file(&mut file, &AtomicBool::new(false))? != part.stamp
            {
                return Err(invalid(
                    "a recorded part's identity, length or content changed",
                ));
            }
            files.push(file);
        }
        // These handles deny writes/deletion on Windows until joining completes.
        Ok(files)
    }

    fn settle(&self, keep: bool) -> io::Result<()> {
        let mut receipt = self
            .receipt
            .lock()
            .map_err(|_| invalid("parts receipt lock poisoned"))?;
        self.check_receipt(&receipt)?;
        let done = if keep {
            receipt
                .parts
                .iter()
                .take_while(|part| self.same_part(part))
                .count()
        } else {
            0
        };
        for part in &receipt.parts[done..] {
            self.remove_verified(part)?;
        }
        let next = Receipt {
            parts: receipt.parts[..done].to_vec(),
            ..receipt.clone()
        };
        Self::publish(&self.folder, &next, false)?;
        *receipt = next;
        if !keep {
            let names = std::fs::read_dir(&self.folder)?
                .map(|entry| entry.map(|entry| entry.file_name()))
                .collect::<io::Result<Vec<_>>>()?;
            if names.len() == 1 && names[0] == MANIFEST {
                self.check_receipt(&receipt)?;
                std::fs::remove_file(self.folder.join(MANIFEST))?;
                self.pin
                    .lock()
                    .map_err(|_| invalid("parts pin lock poisoned"))?
                    .take();
                // Nonrecursive removal: a foreign member created concurrently is preserved.
                match std::fs::remove_dir(&self.folder) {
                    Ok(()) => {}
                    Err(error) if error.kind() == io::ErrorKind::DirectoryNotEmpty => {}
                    Err(error) => return Err(error),
                }
            }
        }
        Ok(())
    }
}

/// Where an export's parts go, held for the complete render/mix/publish lifetime.
pub(crate) struct Plan {
    pub(crate) folder: PathBuf,
    pub(crate) container: &'static str,
    pub(crate) ranges: Vec<Range<i64>>,
    pub(crate) identity: String,
    pub(crate) stop_after: Option<usize>,
    directory: Arc<Directory>,
}

impl Plan {
    pub(crate) fn create(
        output: &Path,
        container: &'static str,
        ranges: Vec<Range<i64>>,
        identity: String,
        stop_after: Option<usize>,
    ) -> io::Result<Option<Self>> {
        if ranges.len() <= 1 {
            return Ok(None);
        }
        let directory = Arc::new(Directory::acquire(output)?);
        Ok(Some(Self {
            folder: directory.folder.clone(),
            container,
            ranges,
            identity,
            stop_after,
            directory,
        }))
    }

    pub(crate) fn settle(&self, keep: bool) -> io::Result<()> {
        self.directory.settle(keep)
    }
}

/// Opens an encoder writing to the path given.
pub(crate) type Open = Arc<dyn Fn(&Path) -> Result<Encoder, Error> + Send + Sync>;

/// The picture's writer, whole or in parts. Takes the frames in order and
/// hands each to the part it belongs to, closing one part's encoder and
/// opening the next at each boundary; drops the frames drawn only to warm
/// up an export taken up part way.
pub(crate) struct Split {
    /// Each part's file and its frames. Whole: one part, the destination.
    files: Vec<(PathBuf, Range<i64>)>,
    /// The parts folder, its manifest's fingerprint and the parts in it
    /// that are finished; None when written whole.
    folder: Option<(Arc<Directory>, String)>,
    done: usize,
    /// Where the joined file goes, when written in parts.
    destination: PathBuf,
    rate: FrameRate,
    open: Open,
    /// The part being written, and its encoder.
    current: Option<(usize, Writer)>,
    // Dropped after Writer, which joins its encoding thread before cleanup.
    current_file: Option<NamedTempFile>,
    /// The index of the next frame handed over.
    next: i64,
    /// Frames before this are drawn only to warm the drawing up.
    keep_from: i64,
    /// The YUV the encoder takes, and which encoder it is: the first
    /// part's, which every part shares.
    pub(crate) takes: Option<YuvLayout>,
    pub(crate) encoder: String,
    /// The time the finished parts' encoders spent.
    busy: Duration,
    /// How many frames were written when the encoder stopped, and why.
    stopped: Option<(i64, Error)>,
    stop_after: Option<usize>,
    written_now: usize,
}

impl Split {
    /// The writer for a pass: whole to `destination` when `plan` is None;
    /// otherwise in the plan's parts, taking up those a manifest for this
    /// export says are done. `settings` is what the pass encodes with,
    /// part of the parts' fingerprint. `warm`: frames drawn and dropped
    /// before a part taken up part way, for drawing that remembers the
    /// frames before (a person's cutout).
    pub(crate) fn start(
        destination: &Path,
        total: i64,
        rate: FrameRate,
        plan: Option<&Plan>,
        settings: &str,
        warm: i64,
        open: Open,
    ) -> Result<Split, Error> {
        let mut split = Split {
            files: Vec::new(),
            folder: None,
            done: 0,
            destination: destination.to_path_buf(),
            rate,
            open,
            current: None,
            current_file: None,
            next: 0,
            keep_from: 0,
            takes: None,
            encoder: String::new(),
            busy: Duration::ZERO,
            stopped: None,
            stop_after: None,
            written_now: 0,
        };
        match plan.filter(|plan| plan.ranges.len() > 1) {
            None => split.files = vec![(destination.to_path_buf(), 0..total)],
            Some(plan) => {
                let fingerprint = digest(&format!("{}\n{settings}", plan.identity));
                let completed = plan
                    .directory
                    .prepare(&fingerprint, plan.ranges.len())
                    .map_err(|error| {
                        media_error("validate retained export parts", &plan.folder, error)
                    })?;
                let done = completed.len();
                if done > 0 {
                    log::info!(
                        "export: taking up where it stopped: {done} of {} parts are written",
                        plan.ranges.len()
                    );
                }
                split.files = plan
                    .ranges
                    .iter()
                    .enumerate()
                    .map(|(index, range)| {
                        (
                            completed.get(index).map_or_else(
                                || {
                                    plan.folder
                                        .join(format!("unwritten-{index}.{}", plan.container))
                                },
                                |part| plan.folder.join(&part.name),
                            ),
                            range.clone(),
                        )
                    })
                    .collect();
                split.folder = Some((Arc::clone(&plan.directory), fingerprint));
                split.done = done;
                split.stop_after = plan.stop_after;
                if let Some((_, range)) = split.files.get(done) {
                    split.keep_from = range.start;
                    split.next = if done == 0 {
                        0
                    } else {
                        (range.start - warm).max(0)
                    };
                } else {
                    split.keep_from = total;
                    split.next = total;
                }
            }
        }
        if split.done < split.files.len() {
            split.open_part(split.done)?;
        }
        Ok(split)
    }

    /// The first frame the pass draws.
    pub(crate) fn first(&self) -> i64 {
        self.next
    }

    /// Whether the pass picks up part way, after parts already written.
    pub(crate) fn taken_up(&self) -> bool {
        self.done > 0
    }

    fn open_part(&mut self, index: usize) -> Result<(), Error> {
        let temporary = if let Some((folder, _)) = &self.folder {
            // A replaced or interrupted old filename is never truncated.
            let container = self.files[index]
                .0
                .extension()
                .and_then(|value| value.to_str())
                .unwrap_or("mp4");
            let temporary = folder.temporary(index, container).map_err(|error| {
                media_error("create a fresh export part", &folder.folder, error)
            })?;
            self.files[index].0 = temporary.path().to_path_buf();
            Some(temporary)
        } else {
            None
        };
        let (path, _) = self.files[index].clone();
        let open = Arc::clone(&self.open);
        let target = path.clone();
        let writer = Writer::start(&path, move || open(&target))?;
        if self.encoder.is_empty() {
            self.takes = writer.takes;
            self.encoder = writer.encoder.clone();
        }
        self.current = Some((index, writer));
        self.current_file = temporary;
        Ok(())
    }

    /// The time the encoders have spent so far.
    pub(crate) fn encoding(&self) -> Duration {
        self.busy
            + self
                .current
                .as_ref()
                .map_or(Duration::ZERO, |(_, writer)| writer.encoding())
    }

    /// Why the export stopped of its own accord: a test's `stop_after`.
    pub(crate) fn halt(&self) -> Option<String> {
        let wanted = self.stop_after?;
        (self.written_now >= wanted).then(|| format!("stopped after {wanted} parts, as asked"))
    }

    /// Hands `drawn` to the part it belongs to. False when the encoder
    /// stopped; [`Split::finish`] says why.
    pub(crate) fn write(&mut self, drawn: Drawn) -> bool {
        if self.stopped.is_some() {
            return false;
        }
        let index = self.next;
        self.next += 1;
        if index < self.keep_from {
            return true;
        }
        let Some((part, writer)) = self.current.as_mut() else {
            // Past the last part: nothing is drawn there.
            return true;
        };
        let part = *part;
        if !writer.write(drawn) {
            let (_, writer) = self.current.take().expect("written to above");
            self.stopped = Some(match writer.finish() {
                Err((written, error)) => (self.files[part].1.start + written, error),
                Ok(_) => unreachable!("an encoder that refused a frame finished"),
            });
            return false;
        }
        if self.next == self.files[part].1.end {
            let (_, writer) = self.current.take().expect("written to above");
            match writer.finish() {
                Ok(busy) => self.busy += busy,
                Err((written, error)) => {
                    self.stopped = Some((self.files[part].1.start + written, error));
                    return false;
                }
            }
            if let Some((folder, _)) = &self.folder {
                let temporary = self
                    .current_file
                    .take()
                    .expect("a split part owns a temporary file");
                match folder.completed(part, temporary) {
                    Ok(path) => {
                        self.files[part].0 = path;
                        self.done = part + 1;
                        self.written_now += 1;
                    }
                    Err(error) => {
                        self.stopped = Some((
                            self.next,
                            media_error(
                                "publish the completed part receipt",
                                &folder.folder,
                                error,
                            ),
                        ));
                        return false;
                    }
                }
            }
            if part + 1 < self.files.len()
                && self.halt().is_none()
                && let Err(error) = self.open_part(part + 1)
            {
                self.stopped = Some((self.next, error));
                return false;
            }
        }
        true
    }

    /// Finishes the picture once every frame is handed over: the time the
    /// encoders spent, or how many frames were written when one stopped
    /// and why. In parts, the parts are joined into the destination.
    pub(crate) fn finish(mut self) -> Result<Duration, (i64, Error)> {
        if let Some(stopped) = self.stopped.take() {
            return Err(stopped);
        }
        if let Some((_, writer)) = self.current.take() {
            self.busy += writer.finish()?;
        }
        if self.folder.is_none() {
            return Ok(self.busy);
        }
        let total = self.files.last().map_or(0, |(_, range)| range.end);
        let (folder, fingerprint) = self.folder.as_ref().expect("split export");
        let _verified = folder
            .verified_files(fingerprint, self.files.len())
            .map_err(|error| {
                (
                    total,
                    media_error("verify export parts before joining", &folder.folder, error),
                )
            })?;
        let parts: Vec<concat_media::join::Part> = self
            .files
            .iter()
            .map(|(path, range)| concat_media::join::Part {
                path: path.clone(),
                start: self.rate.time_of_frame(range.start),
            })
            .collect();
        if let Err(error) = concat_media::join::join_video(&parts, &self.destination) {
            drop(_verified);
            // These validated bytes could not join. Retire only their owned
            // entries; keep the lease for a software pass or final cleanup.
            let _ = folder.prepare("", 0);
            return Err((total, error));
        }
        Ok(self.busy)
    }
}

/// How many frames to draw and drop before a part taken up part way, when
/// the drawing remembers the frames before: a second's worth.
pub(crate) fn warm_up(rate: FrameRate, remembers: bool) -> i64 {
    if remembers {
        (rate.fps() * Rational::from_int(1)).floor().max(1)
    } else {
        0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_short_export_is_one_part() {
        let rate = FrameRate::THIRTY;
        assert_eq!(ranges(30 * 119, rate, None), vec![0..30 * 119]);
    }

    #[test]
    fn a_long_export_is_parts_of_thirty_seconds_covering_every_frame_once() {
        let rate = FrameRate::THIRTY;
        let total = 30 * 125 + 7;
        let parts = ranges(total, rate, None);
        assert_eq!(parts.len(), 5);
        assert_eq!(parts[0], 0..900);
        assert_eq!(parts.last().cloned(), Some(3600..total));
        for pair in parts.windows(2) {
            assert_eq!(pair[0].end, pair[1].start, "no gap, no overlap");
        }
    }

    #[test]
    fn a_named_part_size_parts_even_a_short_export() {
        assert_eq!(
            ranges(25, FrameRate::THIRTY, Some(10)),
            vec![0..10, 10..20, 20..25]
        );
    }

    fn owned(root: &Path, name: &str) -> Directory {
        Directory::acquire(&root.join(name)).expect("fresh synthetic output lease")
    }

    fn append(owner: &Directory, index: usize, bytes: &[u8]) -> PathBuf {
        let mut temporary = owner.temporary(index, "mp4").expect("fresh part");
        temporary.write_all(bytes).expect("synthetic part bytes");
        owner
            .completed(index, temporary)
            .expect("durable completed part")
    }

    fn part_error(result: io::Result<Directory>) -> io::Error {
        match result {
            Err(error) => error,
            Ok(_) => panic!("unowned directory was accepted"),
        }
    }

    #[test]
    fn a_short_plan_never_acquires_or_cleans_a_sibling_directory() {
        let root = tempfile::tempdir().unwrap();
        let output = root.path().join("short.mp4");
        let folder = folder_for(&output);
        std::fs::create_dir(&folder).unwrap();
        let sentinel = folder.join("user-owned.bin");
        std::fs::write(&sentinel, b"preserve exactly").unwrap();
        let plan = Plan::create(
            &output,
            "mp4",
            std::iter::once(0..48).collect(),
            digest("short"),
            None,
        )
        .unwrap();
        assert!(plan.is_none());
        assert_eq!(std::fs::read(&sentinel).unwrap(), b"preserve exactly");
        assert_eq!(
            std::fs::read_dir(root.path()).unwrap().count(),
            1,
            "not even a lease was acquired"
        );
    }

    #[test]
    fn unknown_and_legacy_directories_are_preserved_and_refused() {
        for legacy in [false, true] {
            let root = tempfile::tempdir().unwrap();
            let output = root.path().join("unknown.mp4");
            let folder = folder_for(&output);
            std::fs::create_dir(&folder).unwrap();
            let sentinel = folder.join("user-owned.bin");
            std::fs::write(&sentinel, b"never delete").unwrap();
            if legacy {
                std::fs::write(folder.join(MANIFEST), b"concat-parts 1\nold\n0\n").unwrap();
            }
            assert_eq!(
                part_error(Directory::acquire(&output)).kind(),
                if legacy {
                    io::ErrorKind::InvalidData
                } else {
                    io::ErrorKind::NotFound
                }
            );
            assert_eq!(std::fs::read(sentinel).unwrap(), b"never delete");
            if legacy {
                assert_eq!(
                    std::fs::read(folder.join(MANIFEST)).unwrap(),
                    b"concat-parts 1\nold\n0\n"
                );
            }
        }
    }

    #[test]
    fn distinct_output_extensions_have_distinct_live_leases() {
        let root = tempfile::tempdir().unwrap();
        let mp4 = owned(root.path(), "same.mp4");
        let mov = owned(root.path(), "same.mov");
        assert_ne!(mp4.folder, mov.folder);
        assert_eq!(
            part_error(Directory::acquire(&root.path().join("same.mp4"))).kind(),
            io::ErrorKind::WouldBlock
        );
    }

    #[test]
    fn completed_verified_prefix_survives_reopen_and_resumes() {
        let root = tempfile::tempdir().unwrap();
        let key = digest("the same export");
        let first = owned(root.path(), "resume.mp4");
        assert!(first.prepare(&key, 4).unwrap().is_empty());
        let a = append(&first, 0, b"first complete part");
        let b = append(&first, 1, b"second complete part");
        let before = std::fs::read(first.folder.join(MANIFEST)).unwrap();
        drop(first);
        let next = owned(root.path(), "resume.mp4");
        assert_eq!(next.prepare(&key, 4).unwrap().len(), 2);
        assert_eq!(std::fs::read(next.folder.join(MANIFEST)).unwrap(), before);
        assert_eq!(std::fs::read(a).unwrap(), b"first complete part");
        assert_eq!(std::fs::read(b).unwrap(), b"second complete part");
        next.settle(true).unwrap();
    }

    #[test]
    fn same_length_replaced_part_is_not_reused_or_overwritten() {
        let root = tempfile::tempdir().unwrap();
        let owner = owned(root.path(), "replacement.mp4");
        let key = digest("edit");
        owner.prepare(&key, 3).unwrap();
        let replaced = append(&owner, 0, b"original");
        append(&owner, 1, b"valid later part");
        std::fs::write(&replaced, b"replaced").unwrap();
        assert!(
            owner.verified_files(&key, 2).is_err(),
            "joining must check content again"
        );
        assert!(owner.prepare(&key, 3).unwrap().is_empty());
        let replacement = append(&owner, 0, b"new render");
        assert_ne!(
            replacement, replaced,
            "fresh output must never truncate the unknown old name"
        );
        owner.settle(false).unwrap();
        assert_eq!(std::fs::read(replaced).unwrap(), b"replaced");
        assert!(!replacement.exists());
        assert!(
            owner.folder.exists(),
            "unknown content keeps the directory alive"
        );
    }

    #[test]
    fn changed_last_part_preserves_the_verified_prefix_only() {
        let root = tempfile::tempdir().unwrap();
        let owner = owned(root.path(), "prefix.mp4");
        let key = digest("edit");
        owner.prepare(&key, 4).unwrap();
        append(&owner, 0, b"one");
        append(&owner, 1, b"two");
        let bad = append(&owner, 2, b"three!");
        std::fs::write(&bad, b"other!").unwrap();
        assert_eq!(owner.prepare(&key, 4).unwrap().len(), 2);
        let redrawn = append(&owner, 2, b"three!");
        assert_ne!(bad, redrawn);
        assert!(owner.verified_files(&key, 3).is_ok());
        assert_eq!(std::fs::read(bad).unwrap(), b"other!");
    }

    #[test]
    fn fingerprint_change_and_cancel_remove_only_verified_owned_members() {
        let root = tempfile::tempdir().unwrap();
        let owner = owned(root.path(), "change.mp4");
        owner.prepare(&digest("old"), 2).unwrap();
        let first = append(&owner, 0, b"owned first");
        let sentinel = owner.folder.join("user-notes.txt");
        std::fs::write(&sentinel, b"foreign member").unwrap();
        assert!(owner.prepare(&digest("new"), 2).unwrap().is_empty());
        assert!(!first.exists());
        let second = append(&owner, 0, b"owned second");
        owner.settle(false).unwrap();
        assert!(!second.exists());
        assert_eq!(std::fs::read(sentinel).unwrap(), b"foreign member");
        let output_key = owner.receipt.lock().unwrap().output.clone();
        assert!(
            Receipt::read(&owner.folder, &output_key)
                .unwrap()
                .parts
                .is_empty()
        );
    }

    #[test]
    fn successful_cleanup_is_nonrecursive_and_releases_an_empty_folder() {
        let root = tempfile::tempdir().unwrap();
        let owner = owned(root.path(), "success.mp4");
        owner.prepare(&digest("edit"), 2).unwrap();
        append(&owner, 0, b"owned");
        let folder = owner.folder.clone();
        owner.settle(false).unwrap();
        assert!(!folder.exists());
        let lease = owner.lease_path.clone();
        drop(owner);
        assert!(
            lease.is_file(),
            "the permanent lease name must never be unlinked"
        );
        let reopened = owned(root.path(), "success.mp4");
        assert!(reopened.folder.is_dir());
    }

    #[test]
    fn altered_receipt_is_never_replaced_or_cleaned() {
        let root = tempfile::tempdir().unwrap();
        let owner = owned(root.path(), "receipt.mp4");
        let receipt = owner.folder.join(MANIFEST);
        std::fs::write(&receipt, b"external replacement").unwrap();
        assert!(owner.prepare(&digest("new"), 2).is_err());
        assert!(owner.settle(false).is_err());
        assert_eq!(std::fs::read(receipt).unwrap(), b"external replacement");
    }

    #[test]
    fn identical_bytes_at_a_new_file_identity_are_preserved_as_unknown() {
        let root = tempfile::tempdir().unwrap();
        let owner = owned(root.path(), "identity.mp4");
        let key = digest("edit");
        owner.prepare(&key, 2).unwrap();
        let original = append(&owner, 0, b"identical content");
        std::fs::rename(&original, root.path().join("held-original-part")).unwrap();
        std::fs::write(&original, b"identical content").unwrap();
        assert!(owner.prepare(&key, 2).unwrap().is_empty());
        owner.settle(false).unwrap();
        assert_eq!(std::fs::read(&original).unwrap(), b"identical content");
    }

    #[test]
    fn a_part_with_an_external_hard_link_is_not_reused_deleted_or_truncated() {
        let root = tempfile::tempdir().unwrap();
        let owner = owned(root.path(), "hardlink.mp4");
        let key = digest("edit");
        owner.prepare(&key, 2).unwrap();
        let original = append(&owner, 0, b"external bytes");
        let external = root.path().join("user-media.mp4");
        std::fs::hard_link(&original, &external).unwrap();
        assert!(owner.prepare(&key, 2).unwrap().is_empty());
        let replacement = append(&owner, 0, b"fresh render");
        owner.settle(false).unwrap();
        assert!(!replacement.exists());
        assert_eq!(std::fs::read(original).unwrap(), b"external bytes");
        assert_eq!(std::fs::read(external).unwrap(), b"external bytes");
    }

    #[test]
    fn same_size_and_mtime_source_change_has_a_different_strong_fingerprint() {
        let root = tempfile::tempdir().unwrap();
        let source = root.path().join("source.mp4");
        std::fs::write(&source, b"first source").unwrap();
        let modified = source.metadata().unwrap().modified().unwrap();
        let files = vec![source.clone()];
        let cancel = AtomicBool::new(false);
        let first = Sources::fingerprint(&files, &[], &cancel).unwrap();
        std::fs::write(&source, b"other source").unwrap();
        OpenOptions::new()
            .write(true)
            .open(&source)
            .unwrap()
            .set_times(std::fs::FileTimes::new().set_modified(modified))
            .unwrap();
        assert_eq!(source.metadata().unwrap().modified().unwrap(), modified);
        let second = Sources::fingerprint(&files, &[], &cancel).unwrap();
        assert_ne!(first, second);
        let snapshot = Sources {
            files,
            caches: Vec::new(),
            key: first,
        };
        assert!(
            snapshot.verify(&cancel).is_err(),
            "changed sources cannot publish or retain mixed parts"
        );
    }

    #[test]
    fn missing_or_cancelled_source_fingerprints_never_authorize_reuse() {
        let root = tempfile::tempdir().unwrap();
        let source = root.path().join("source");
        assert!(
            Sources::fingerprint(std::slice::from_ref(&source), &[], &AtomicBool::new(false))
                .is_err()
        );
        std::fs::write(&source, b"bytes").unwrap();
        assert_eq!(
            Sources::fingerprint(&[source], &[], &AtomicBool::new(true))
                .unwrap_err()
                .kind(),
            io::ErrorKind::Interrupted
        );
    }

    #[test]
    fn hidden_silent_media_is_not_an_input_but_a_visible_missing_source_is_refused() {
        let root = tempfile::tempdir().unwrap();
        let mut clip = crate::ExportClip::blank(crate::ClipKind::Video, 0.0, 5.0, 0);
        clip.path = root
            .path()
            .join("offline-unused-media.mp4")
            .to_string_lossy()
            .into_owned();
        clip.hidden = true;
        clip.has_audio = Some(false);
        let cancel = AtomicBool::new(false);
        assert!(Sources::capture([&clip], &[], &cancel).is_ok());
        clip.hidden = false;
        assert!(Sources::capture([&clip], &[], &cancel).is_err());
    }

    #[test]
    fn separated_audio_fingerprints_only_the_actual_nonzero_gain_stems() {
        let root = tempfile::tempdir().unwrap();
        let original = root.path().join("offline-original.wav");
        let voice = root.path().join("voice.wav");
        let rest = root.path().join("unused-rest.wav");
        std::fs::write(&voice, b"kept-voice").unwrap();
        let mut clip = crate::ExportClip::blank(crate::ClipKind::Audio, 0.0, 5.0, 0);
        clip.path = original.to_string_lossy().into_owned();
        clip.has_audio = Some(true);
        clip.voice = Some(crate::VoiceStems {
            voice: voice.to_string_lossy().into_owned(),
            rest: rest.to_string_lossy().into_owned(),
            voice_gain: 1.0,
            rest_gain: 0.0,
        });
        let cancel = AtomicBool::new(false);
        let mix = crate::audio_pieces(&clip);
        assert_eq!(mix.len(), 1);
        assert_eq!(mix[0].path, voice);
        let snapshot = Sources::capture(std::iter::empty(), &mix, &cancel).expect(
            "existing voice stem is sufficient even when the original and silent stem are missing",
        );
        assert_eq!(snapshot.files, vec![voice.clone()]);
        std::fs::write(&original, b"irrelevant original bytes").unwrap();
        std::fs::write(&rest, b"irrelevant silent stem bytes").unwrap();
        snapshot
            .verify(&cancel)
            .expect("unused sources cannot invalidate this export");
        std::fs::write(&voice, b"next-voice").unwrap();
        assert!(
            snapshot.verify(&cancel).is_err(),
            "the actual audible source remains strongly checked"
        );
        clip.voice.as_mut().unwrap().voice_gain = 0.0;
        let silent = crate::audio_pieces(&clip);
        assert!(silent.is_empty());
        assert!(
            Sources::capture(std::iter::empty(), &silent, &cancel)
                .unwrap()
                .files
                .is_empty()
        );
    }

    #[test]
    fn visible_video_still_requires_its_picture_source_when_audio_uses_stems() {
        let root = tempfile::tempdir().unwrap();
        let original = root.path().join("video.mp4");
        let voice = root.path().join("voice.wav");
        std::fs::write(&voice, b"voice source").unwrap();
        let mut clip = crate::ExportClip::blank(crate::ClipKind::Video, 0.0, 5.0, 0);
        clip.path = original.to_string_lossy().into_owned();
        clip.voice = Some(crate::VoiceStems {
            voice: voice.to_string_lossy().into_owned(),
            rest: root
                .path()
                .join("silent.wav")
                .to_string_lossy()
                .into_owned(),
            voice_gain: 1.0,
            rest_gain: 0.0,
        });
        let mix = crate::audio_pieces(&clip);
        let cancel = AtomicBool::new(false);
        assert!(Sources::capture([&clip], &mix, &cancel).is_err());
        std::fs::write(&original, b"picture source").unwrap();
        let snapshot = Sources::capture([&clip], &mix, &cancel).unwrap();
        assert!(snapshot.files.contains(&original));
        assert!(snapshot.files.contains(&voice));
        assert_eq!(snapshot.files.len(), 2);
    }

    #[test]
    fn a_real_competing_process_cannot_acquire_the_live_parts_lease() {
        let root = tempfile::Builder::new()
            .prefix("bk-cut-parts-lease-")
            .tempdir()
            .unwrap();
        std::fs::write(
            root.path().join("synthetic-root"),
            b"BK CUT parts lease fixture",
        )
        .unwrap();
        let owner = owned(root.path(), "process.mp4");
        let output = std::process::Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "parts::tests::lease_probe_child",
                "--ignored",
                "--nocapture",
            ])
            .env("BK_CUT_PARTS_LEASE_ROOT", root.path())
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert_eq!(
            std::fs::read(root.path().join("child-result")).unwrap(),
            b"held"
        );
        drop(owner);
        assert!(Directory::acquire(&root.path().join("process.mp4")).is_ok());
    }

    #[test]
    #[ignore = "invoked only by the isolated real-process lease regression"]
    fn lease_probe_child() {
        let root =
            PathBuf::from(std::env::var_os("BK_CUT_PARTS_LEASE_ROOT").expect("owned fixture root"));
        assert_eq!(
            std::fs::read(root.join("synthetic-root")).unwrap(),
            b"BK CUT parts lease fixture"
        );
        let error = part_error(Directory::acquire(&root.join("process.mp4")));
        assert_eq!(error.kind(), io::ErrorKind::WouldBlock);
        std::fs::write(root.join("child-result"), b"held").unwrap();
    }

    #[test]
    fn the_digest_is_stable_strong_and_tells_exports_apart() {
        assert_eq!(digest("one"), digest("one"));
        assert_ne!(digest("one"), digest("two"));
        assert_eq!(digest("one").len(), 64);
        assert_eq!(
            digest("abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }
}

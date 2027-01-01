// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! One process at a time on a project folder: the window, `concat --mcp`,
//! `concat-cli`, a second window.
//!
//! Two processes editing one folder each save their own document over the
//! other's, and the last save wins whatever it lost. So a process that
//! opens a project takes `concat.lock` in its folder: a file it holds an
//! exclusive operating-system lock on (`flock` on Unix, including a
//! direct Android system call; `LockFileEx` on Windows), with its process
//! id, its role and when it started written inside for whoever is refused.
//!
//! Windows enforces a lock on the bytes it covers - nobody else can read
//! them - so there the lock is one byte far past the words, not the whole
//! file, and the words stay readable to the process that is refused.
//!
//! The lock is the operating system's, not the file's: it lives exactly
//! as long as the process's handle, so a process that crashes or is killed
//! lets go with it, and the file it leaves behind is taken over by the
//! next opener without anybody deciding whether its pid is still running -
//! a question a reused pid answers wrongly. The words in the file are only
//! what a refusal says.
//!
//! Within one process the window and the API it serves share
//! `concat_api::OpenProjects`, which holds one of these per folder; this
//! is the line between processes.

use std::fs::{File, OpenOptions, TryLockError};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

/// The lock file's name in a project folder.
pub const FILE: &str = "concat.lock";

/// A project folder held by this process; let go when dropped.
#[derive(Debug)]
pub struct ProjectLock {
    file: Option<File>,
    path: PathBuf,
}

/// Who holds a folder, as the lock file says.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Owner {
    /// The holding process, when the file names one.
    pub pid: Option<u32>,
    /// What it is: "window", "api", or empty when the file does not say.
    pub role: String,
}

/// Why a folder could not be taken.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum LockError {
    /// Another process holds it.
    Held(Owner),
    /// The lock file could not be made or locked: a folder that cannot be
    /// written, a file system without locks.
    Io(String),
}

impl std::fmt::Display for LockError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            LockError::Held(owner) => match owner.pid {
                Some(pid) => write!(f, "open in another editor (process {pid})"),
                None => f.write_str("open in another editor"),
            },
            LockError::Io(why) => f.write_str(why),
        }
    }
}

impl ProjectLock {
    /// Takes `folder` for this process, as `role`. Refused with the owner
    /// when another live process holds it; a lock file left by a process
    /// that is gone is taken over.
    pub fn acquire(folder: &Path, role: &str) -> Result<ProjectLock, LockError> {
        let path = folder.join(FILE);
        let could_not =
            |error: &dyn std::fmt::Display| LockError::Io(format!("{}: {error}", path.display()));
        let mut file = open_checked(&path, true).map_err(|error| could_not(&error))?;
        match try_lock(&file, true) {
            Ok(()) => {}
            Err(TryLockError::WouldBlock) => return Err(LockError::Held(owner_in(&mut file))),
            Err(TryLockError::Error(error)) => return Err(could_not(&error)),
        }
        // Never truncate a redirected, shared, or replaced file. The second
        // check also closes the open-to-lock race with an older editor that
        // removes its lock file on close.
        validate_file(&file, &path).map_err(|error| could_not(&error))?;
        let started = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|since| since.as_millis())
            .unwrap_or(0);
        let text = format!("{}\n{role}\n{started}\n", std::process::id());
        file.set_len(0)
            .and_then(|()| file.seek(SeekFrom::Start(0)).map(|_| ()))
            .and_then(|()| file.write_all(text.as_bytes()))
            .and_then(|()| file.flush())
            .map_err(|error| could_not(&error))?;
        // Only the owner may clean project files. In particular, opening a
        // linked lock must fail before the sweep could remove the evidence.
        crate::projects::unlink_planted(folder);
        Ok(ProjectLock {
            file: Some(file),
            path,
        })
    }

    /// Read-only check for operations such as copying a closed project.
    /// A missing file is unheld; a malformed, redirected, unreadable, or
    /// un-lockable file is an error, not evidence that the project is free.
    /// This includes locks held by this process through another register.
    pub fn ensure_unheld(folder: &Path) -> Result<(), LockError> {
        let path = folder.join(FILE);
        let could_not =
            |error: &dyn std::fmt::Display| LockError::Io(format!("{}: {error}", path.display()));
        match std::fs::symlink_metadata(&path) {
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(()),
            Err(error) => return Err(could_not(&error)),
            Ok(_) => {}
        }
        let mut file = open_checked(&path, false).map_err(|error| could_not(&error))?;
        match try_lock(&file, true) {
            Ok(()) => {
                let checked = validate_file(&file, &path).map_err(|error| could_not(&error));
                unlock(&file);
                checked
            }
            Err(TryLockError::WouldBlock) => Err(LockError::Held(owner_in(&mut file))),
            Err(TryLockError::Error(error)) => Err(could_not(&error)),
        }
    }

    /// The lock file.
    pub fn path(&self) -> &Path {
        &self.path
    }

    /// Who holds `folder`, if a live process does: the owner its lock file
    /// names. `None` when nobody does, when this process does, or when the
    /// diagnostic cannot be read. Never use this display-only helper to
    /// authorize writes: use `acquire`, or `ensure_unheld` for a read-only copy.
    pub fn holder(folder: &Path) -> Option<Owner> {
        let path = folder.join(FILE);
        let mut file = open_checked(&path, false).ok()?;
        match try_lock(&file, false) {
            Ok(()) => None,
            Err(TryLockError::WouldBlock) => {
                let owner = owner_in(&mut file);
                (owner.pid != Some(std::process::id())).then_some(owner)
            }
            Err(TryLockError::Error(_)) => None,
        }
    }
}

impl Drop for ProjectLock {
    /// Keep the rendezvous file. Removing it could delete a replacement or
    /// leave different processes locking different inodes for one project.
    /// The operating-system lock, not the file's presence, records ownership.
    fn drop(&mut self) {
        if let Some(file) = self.file.take() {
            unlock(&file);
        }
    }
}

fn unsafe_file() -> std::io::Error {
    std::io::Error::new(
        std::io::ErrorKind::InvalidData,
        "project lock must be an ordinary, unredirected, single-link file at its original path",
    )
}

fn options(writable: bool) -> OpenOptions {
    let mut options = OpenOptions::new();
    options
        .read(true)
        .write(writable)
        .create(writable)
        .truncate(false);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK);
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        use windows_sys::Win32::Storage::FileSystem::{
            FILE_FLAG_OPEN_REPARSE_POINT, FILE_SHARE_READ, FILE_SHARE_WRITE,
        };
        // Prevent rename/unlink while held, and inspect a reparse point
        // itself instead of following it to an unrelated user's file.
        options
            .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT)
            .share_mode(FILE_SHARE_READ | FILE_SHARE_WRITE);
    }
    options
}

fn open_checked(path: &Path, writable: bool) -> std::io::Result<File> {
    match std::fs::symlink_metadata(path) {
        Ok(meta) if !meta.is_file() || meta.file_type().is_symlink() => return Err(unsafe_file()),
        Ok(_) => {}
        Err(error) if writable && error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => return Err(error),
    }
    let file = options(writable).open(path)?;
    validate_file(&file, path)?;
    Ok(file)
}

#[cfg(unix)]
fn validate_file(file: &File, path: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::MetadataExt;
    let held = file.metadata()?;
    let named = std::fs::symlink_metadata(path)?;
    if !held.is_file()
        || !named.is_file()
        || named.file_type().is_symlink()
        || held.nlink() != 1
        || named.nlink() != 1
        || held.dev() != named.dev()
        || held.ino() != named.ino()
    {
        return Err(unsafe_file());
    }
    Ok(())
}

#[cfg(windows)]
fn file_info(
    file: &File,
) -> std::io::Result<windows_sys::Win32::Storage::FileSystem::BY_HANDLE_FILE_INFORMATION> {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Storage::FileSystem::{
        BY_HANDLE_FILE_INFORMATION, FILE_ATTRIBUTE_REPARSE_POINT, GetFileInformationByHandle,
    };
    // SAFETY: this zeroed POD output is filled by the API while the borrowed
    // file keeps its handle live. No ownership passes across the call.
    let mut info: BY_HANDLE_FILE_INFORMATION = unsafe { std::mem::zeroed() };
    if unsafe { GetFileInformationByHandle(file.as_raw_handle(), &mut info) } == 0 {
        return Err(std::io::Error::last_os_error());
    }
    if !file.metadata()?.is_file()
        || info.nNumberOfLinks != 1
        || info.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT != 0
    {
        return Err(unsafe_file());
    }
    Ok(info)
}

#[cfg(windows)]
fn validate_file(file: &File, path: &Path) -> std::io::Result<()> {
    let held = file_info(file)?;
    let named = file_info(&options(false).open(path)?)?;
    if held.dwVolumeSerialNumber != named.dwVolumeSerialNumber
        || held.nFileIndexHigh != named.nFileIndexHigh
        || held.nFileIndexLow != named.nFileIndexLow
    {
        return Err(unsafe_file());
    }
    Ok(())
}

#[cfg(not(any(unix, windows)))]
fn validate_file(_file: &File, _path: &Path) -> std::io::Result<()> {
    Err(std::io::Error::new(
        std::io::ErrorKind::Unsupported,
        "project lock file identity is unsupported on this platform",
    ))
}

/// Locks `file` without waiting: exclusively, or shared with other readers.
#[cfg(all(not(windows), not(target_os = "android")))]
fn try_lock(file: &File, exclusive: bool) -> Result<(), TryLockError> {
    if exclusive {
        file.try_lock()
    } else {
        file.try_lock_shared()
    }
}

#[cfg(all(not(windows), not(target_os = "android")))]
fn unlock(file: &File) {
    let _ = file.unlock();
}

// The pinned Rust standard library does not implement file locking on Android.
// Use the real kernel lock there; an unsupported filesystem remains an error.
#[cfg(target_os = "android")]
fn android_flock(file: &File, operation: libc::c_int) -> std::io::Result<()> {
    use std::os::fd::AsRawFd;

    loop {
        // SAFETY: the borrowed File keeps this descriptor valid for the call;
        // flock changes only its lock state and does not take ownership of it.
        if unsafe { libc::flock(file.as_raw_fd(), operation) } == 0 {
            return Ok(());
        }
        let error = std::io::Error::last_os_error();
        if error.kind() != std::io::ErrorKind::Interrupted {
            return Err(error);
        }
    }
}

#[cfg(target_os = "android")]
fn try_lock(file: &File, exclusive: bool) -> Result<(), TryLockError> {
    let operation = if exclusive {
        libc::LOCK_EX
    } else {
        libc::LOCK_SH
    };
    android_flock(file, operation | libc::LOCK_NB).map_err(|error| {
        if error.kind() == std::io::ErrorKind::WouldBlock {
            TryLockError::WouldBlock
        } else {
            TryLockError::Error(error)
        }
    })
}

#[cfg(target_os = "android")]
fn unlock(file: &File) {
    let _ = android_flock(file, libc::LOCK_UN);
}

/// The byte a Windows lock covers: past anything the file will ever hold,
/// so the words before it stay readable.
#[cfg(windows)]
const LOCKED_BYTE: u32 = u32::MAX;

/// Locks `file` without waiting: exclusively, or shared with other readers.
#[cfg(windows)]
fn try_lock(file: &File, exclusive: bool) -> Result<(), TryLockError> {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Foundation::{ERROR_IO_PENDING, ERROR_LOCK_VIOLATION};
    use windows_sys::Win32::Storage::FileSystem::{
        LOCKFILE_EXCLUSIVE_LOCK, LOCKFILE_FAIL_IMMEDIATELY, LockFileEx,
    };
    let mut flags = LOCKFILE_FAIL_IMMEDIATELY;
    if exclusive {
        flags |= LOCKFILE_EXCLUSIVE_LOCK;
    }
    // SAFETY: the handle is `file`'s and open for as long as the call; the
    // OVERLAPPED is zeroed apart from the offset, as LockFileEx wants.
    let locked = unsafe {
        let mut at: windows_sys::Win32::System::IO::OVERLAPPED = std::mem::zeroed();
        at.Anonymous.Anonymous.Offset = LOCKED_BYTE;
        LockFileEx(file.as_raw_handle(), flags, 0, 1, 0, &mut at)
    };
    if locked != 0 {
        return Ok(());
    }
    let error = std::io::Error::last_os_error();
    match error.raw_os_error() {
        Some(code) if code == ERROR_LOCK_VIOLATION as i32 || code == ERROR_IO_PENDING as i32 => {
            Err(TryLockError::WouldBlock)
        }
        _ => Err(TryLockError::Error(error)),
    }
}

#[cfg(windows)]
fn unlock(file: &File) {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Storage::FileSystem::UnlockFileEx;
    // SAFETY: as for the lock.
    unsafe {
        let mut at: windows_sys::Win32::System::IO::OVERLAPPED = std::mem::zeroed();
        at.Anonymous.Anonymous.Offset = LOCKED_BYTE;
        UnlockFileEx(file.as_raw_handle(), 0, 1, 0, &mut at);
    }
}

/// The owner a lock file names.
fn owner_in(file: &mut File) -> Owner {
    let mut text = String::new();
    let _ = file.seek(SeekFrom::Start(0));
    let _ = file.take(1024).read_to_string(&mut text);
    let mut lines = text.lines();
    Owner {
        pid: lines.next().and_then(|line| line.trim().parse().ok()),
        role: lines
            .next()
            .unwrap_or_default()
            .trim()
            .chars()
            .take(128)
            .collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::process::{Command, Stdio};

    #[test]
    fn a_hard_link_is_refused_without_changing_the_external_file() {
        let scratch = tempfile::tempdir().expect("scratch");
        let project = scratch.path().join("project");
        std::fs::create_dir(&project).expect("project");
        let outside = scratch.path().join("keep.txt");
        std::fs::write(&outside, b"user data must survive").expect("sentinel");
        std::fs::hard_link(&outside, project.join(FILE)).expect("hard link");
        assert!(matches!(
            ProjectLock::acquire(&project, "api"),
            Err(LockError::Io(_))
        ));
        assert!(matches!(
            ProjectLock::ensure_unheld(&project),
            Err(LockError::Io(_))
        ));
        assert_eq!(std::fs::read(&outside).unwrap(), b"user data must survive");
    }

    #[test]
    fn a_directory_is_an_error_not_an_unheld_lock() {
        let scratch = tempfile::tempdir().expect("scratch");
        std::fs::create_dir(scratch.path().join(FILE)).expect("directory sentinel");
        assert!(matches!(
            ProjectLock::acquire(scratch.path(), "api"),
            Err(LockError::Io(_))
        ));
        assert!(matches!(
            ProjectLock::ensure_unheld(scratch.path()),
            Err(LockError::Io(_))
        ));
        assert!(scratch.path().join(FILE).is_dir());
    }

    #[test]
    fn the_read_only_probe_preserves_bytes_and_refuses_even_our_own_lock() {
        let scratch = tempfile::tempdir().expect("scratch");
        ProjectLock::ensure_unheld(scratch.path()).expect("no lock file");
        assert!(!scratch.path().join(FILE).exists());
        let bytes = b"999999\nprevious editor\n123\n";
        std::fs::write(scratch.path().join(FILE), bytes).expect("stale file");
        ProjectLock::ensure_unheld(scratch.path()).expect("stale file is unheld");
        assert_eq!(std::fs::read(scratch.path().join(FILE)).unwrap(), bytes);
        let held = ProjectLock::acquire(scratch.path(), "api").expect("held");
        assert!(matches!(
            ProjectLock::ensure_unheld(scratch.path()),
            Err(LockError::Held(_))
        ));
        drop(held);
        ProjectLock::ensure_unheld(scratch.path()).expect("released");
    }

    #[cfg(unix)]
    #[test]
    fn a_named_pipe_is_refused_without_waiting_for_a_writer() {
        use std::os::unix::ffi::OsStrExt;
        let scratch = tempfile::tempdir().expect("scratch");
        let path =
            std::ffi::CString::new(scratch.path().join(FILE).as_os_str().as_bytes()).unwrap();
        // SAFETY: path is a live NUL-terminated path in this test's private directory.
        assert_eq!(unsafe { libc::mkfifo(path.as_ptr(), 0o600) }, 0);
        assert!(matches!(
            ProjectLock::ensure_unheld(scratch.path()),
            Err(LockError::Io(_))
        ));
        assert_eq!(ProjectLock::holder(scratch.path()), None);
        assert!(matches!(
            ProjectLock::acquire(scratch.path(), "api"),
            Err(LockError::Io(_))
        ));
    }

    #[cfg(unix)]
    #[test]
    fn a_symbolic_link_is_refused_without_touching_its_target() {
        let scratch = tempfile::tempdir().expect("scratch");
        let outside = scratch.path().join("keep.txt");
        std::fs::write(&outside, b"keep").expect("sentinel");
        std::os::unix::fs::symlink(&outside, scratch.path().join(FILE)).expect("symlink");
        assert!(matches!(
            ProjectLock::acquire(scratch.path(), "api"),
            Err(LockError::Io(_))
        ));
        assert!(matches!(
            ProjectLock::ensure_unheld(scratch.path()),
            Err(LockError::Io(_))
        ));
        assert_eq!(std::fs::read(&outside).unwrap(), b"keep");
    }

    #[cfg(unix)]
    #[test]
    fn dropping_a_lock_never_deletes_a_replacement_path() {
        let scratch = tempfile::tempdir().expect("scratch");
        let held = ProjectLock::acquire(scratch.path(), "api").expect("held");
        std::fs::rename(scratch.path().join(FILE), scratch.path().join("old.lock")).unwrap();
        std::fs::write(scratch.path().join(FILE), b"replacement must survive").unwrap();
        drop(held);
        assert_eq!(
            std::fs::read(scratch.path().join(FILE)).unwrap(),
            b"replacement must survive"
        );
    }

    #[cfg(windows)]
    #[test]
    fn windows_prevents_replacing_the_lock_while_held() {
        let scratch = tempfile::tempdir().expect("scratch");
        let held = ProjectLock::acquire(scratch.path(), "api").expect("held");
        assert!(
            std::fs::rename(scratch.path().join(FILE), scratch.path().join("old.lock")).is_err()
        );
        assert!(std::fs::remove_file(scratch.path().join(FILE)).is_err());
        drop(held);
        ProjectLock::ensure_unheld(scratch.path()).expect("released");
    }

    #[test]
    fn a_lock_is_taken_named_and_given_back() {
        let scratch = tempfile::tempdir().expect("scratch");
        let lock = ProjectLock::acquire(scratch.path(), "window").expect("taken");
        let text = std::fs::read_to_string(lock.path()).expect("written");
        assert!(text.starts_with(&format!("{}\nwindow\n", std::process::id())));
        assert_eq!(
            ProjectLock::holder(scratch.path()),
            None,
            "ours is not another's"
        );
        drop(lock);
        assert!(
            scratch.path().join(FILE).is_file(),
            "the rendezvous file remains"
        );
        ProjectLock::ensure_unheld(scratch.path()).expect("the kernel lock was released");
        let again = ProjectLock::acquire(scratch.path(), "api").expect("free again");
        drop(again);
    }

    #[test]
    fn a_file_left_by_a_process_that_died_is_taken_over() {
        let scratch = tempfile::tempdir().expect("scratch");
        // A crash leaves the file and its words, and no lock.
        std::fs::write(scratch.path().join(FILE), "999999\nwindow\n0\n").expect("written");
        assert_eq!(ProjectLock::holder(scratch.path()), None);
        let lock = ProjectLock::acquire(scratch.path(), "api").expect("taken over");
        let text = std::fs::read_to_string(lock.path()).expect("rewritten");
        assert!(text.contains("\napi\n"), "{text}");
    }

    /// Another process holds the folder: this test's own binary, run as a
    /// child that takes the lock and waits for its input to close.
    #[test]
    fn a_second_process_is_refused_and_told_who_holds_it() {
        if let Ok(folder) = std::env::var("CONCAT_LOCK_CHILD") {
            let _lock = ProjectLock::acquire(Path::new(&folder), "window").expect("child takes it");
            println!("held");
            let mut line = String::new();
            let _ = std::io::stdin().read_line(&mut line);
            return;
        }
        let scratch = tempfile::tempdir().expect("scratch");
        let mut child = Command::new(std::env::current_exe().expect("this test"))
            .args([
                "--exact",
                "lock::tests::a_second_process_is_refused_and_told_who_holds_it",
                "--nocapture",
                "--test-threads=1",
            ])
            .env("CONCAT_LOCK_CHILD", scratch.path())
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .expect("a child");
        let mut out = std::io::BufReader::new(child.stdout.take().expect("stdout"));
        let mut line = String::new();
        loop {
            line.clear();
            let read = std::io::BufRead::read_line(&mut out, &mut line).expect("reads");
            assert!(read > 0, "the child never held it");
            // The harness prints the test's name on the same line first.
            if line.trim_end().ends_with("held") {
                break;
            }
        }
        let refused = ProjectLock::acquire(scratch.path(), "api").expect_err("held elsewhere");
        let owner = Owner {
            pid: Some(child.id()),
            role: "window".to_owned(),
        };
        assert_eq!(refused, LockError::Held(owner.clone()));
        assert_eq!(ProjectLock::holder(scratch.path()), Some(owner.clone()));
        assert_eq!(
            ProjectLock::ensure_unheld(scratch.path()),
            Err(LockError::Held(owner))
        );
        // The child goes - as a crash would - and the folder is free.
        let _ = child.kill();
        let _ = child.wait();
        let lock = ProjectLock::acquire(scratch.path(), "api").expect("free once it is gone");
        drop(lock);
    }
    /// A project someone sent, with links where Concat keeps its files: what
    /// they lead to is not written, and the project's own files stay.
    #[cfg(unix)]
    #[test]
    fn a_link_planted_in_a_project_is_never_written_through() {
        use std::os::unix::fs::symlink;
        let scratch = tempfile::tempdir().expect("scratch");
        let victim = scratch.path().join("victim");
        std::fs::write(&victim, "mine").expect("written");
        let project = scratch.path().join("project");
        let art = project.join("cache").join("art");
        std::fs::create_dir_all(&art).expect("folders");
        std::fs::write(project.join("project.concat"), "echo planted").expect("written");
        let planted = [
            project.join(FILE),
            project.join("project.opened.concat"),
            project.join("cache").join("poster.jpg"),
            art.join("one.peaks"),
        ];
        for link in &planted {
            symlink(&victim, link).expect("a link");
        }
        // The person's own link, to footage, is not Concat's to touch.
        symlink(&victim, project.join("footage.mp4")).expect("a link");

        assert!(matches!(
            ProjectLock::acquire(&project, "window"),
            Err(LockError::Io(_))
        ));
        for link in &planted {
            assert_eq!(std::fs::read_link(link).unwrap(), victim);
        }
        // Once the unsafe lock has been explicitly removed, a legitimate
        // owner can clean up the other links without following them.
        std::fs::remove_file(&planted[0]).unwrap();
        let held = ProjectLock::acquire(&project, "window").expect("taken");
        for link in &planted[1..] {
            assert!(std::fs::symlink_metadata(link).is_err(), "{link:?}");
        }
        assert!(
            std::fs::symlink_metadata(held.path())
                .expect("the lock")
                .is_file()
        );
        assert!(project.join("footage.mp4").exists());

        // A contender must not sweep files belonging to the active owner.
        symlink(&victim, &planted[2]).unwrap();
        assert!(matches!(
            ProjectLock::acquire(&project, "api"),
            Err(LockError::Held(_))
        ));
        assert_eq!(std::fs::read_link(&planted[2]).unwrap(), victim);
        assert_eq!(std::fs::read_to_string(&victim).expect("there"), "mine");
    }
}

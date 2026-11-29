// SPDX-License-Identifier: AGPL-3.0-or-later
//! Platform file operations for private, inert transfer stages.
use super::{Failure, Result, err, io};
#[cfg(any(target_os = "android", target_os = "linux"))]
use std::fs::File;
use std::path::Path;
#[cfg(any(target_os = "android", target_os = "linux"))]
use std::path::PathBuf;
#[cfg(windows)]
mod platform {
    use super::{Failure, Result, err, io};
    use std::ffi::c_void;
    use std::fs::{self, File, OpenOptions};
    use std::os::windows::ffi::OsStrExt;
    use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
    use std::os::windows::io::{AsRawHandle, FromRawHandle, RawHandle};
    use std::path::{Path, PathBuf};

    const REPARSE: u32 = 0x400;
    const DIRECTORY: u32 = 0x10;
    const BACKUP: u32 = 0x02000000;
    const OPEN_REPARSE: u32 = 0x00200000;
    const READ: u32 = 0x80000000;
    const DELETE: u32 = 0x00010000;

    #[repr(C)]
    #[derive(Default)]
    struct FileTime {
        low: u32,
        high: u32,
    }
    #[repr(C)]
    #[derive(Default)]
    struct FileInfo {
        attributes: u32,
        created: FileTime,
        accessed: FileTime,
        modified: FileTime,
        volume: u32,
        size_high: u32,
        size_low: u32,
        links: u32,
        index_high: u32,
        index_low: u32,
    }
    #[repr(C)]
    struct RenameInfo {
        replace: u32,
        root: *mut c_void,
        length: u32,
        name: [u16; 1],
    }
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
        security_descriptor: *mut c_void,
        security_qos: *mut c_void,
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
            ea: *const c_void,
            ea_length: u32,
        ) -> i32;
        fn RtlNtStatusToDosError(status: i32) -> u32;
    }
    #[link(name = "kernel32")]
    unsafe extern "system" {
        fn GetFileInformationByHandle(file: *mut c_void, information: *mut FileInfo) -> i32;
        fn SetFileInformationByHandle(
            file: *mut c_void,
            class: i32,
            information: *const c_void,
            length: u32,
        ) -> i32;
    }

    #[derive(Clone, Copy, Debug, PartialEq, Eq)]
    pub(crate) struct ObjectId {
        volume: u32,
        high: u32,
        low: u32,
    }

    fn information(file: &File) -> Result<FileInfo> {
        let mut info = FileInfo::default();
        // SAFETY: File retains the live OS handle; output points at the complete
        // documented BY_HANDLE_FILE_INFORMATION layout throughout this call.
        if unsafe { GetFileInformationByHandle(file.as_raw_handle(), &mut info) } == 0 {
            return Err(io(std::io::Error::last_os_error()));
        }
        if info.attributes & REPARSE != 0 || (info.attributes & DIRECTORY == 0 && info.links != 1) {
            return Err(err(Failure::LinkedOrUnsupported));
        }
        Ok(info)
    }
    pub(crate) fn identity(file: &File) -> Result<ObjectId> {
        let info = information(file)?;
        Ok(ObjectId {
            volume: info.volume,
            high: info.index_high,
            low: info.index_low,
        })
    }

    pub(crate) struct Guard {
        pub file: File,
        pub id: ObjectId,
        path: PathBuf,
        directory: bool,
    }
    impl Guard {
        fn open(path: &Path, directory: bool, delete: bool, allow_write: bool) -> Result<Self> {
            let meta = fs::symlink_metadata(path).map_err(io)?;
            if meta.file_attributes() & REPARSE != 0
                || meta.is_dir() != directory
                || (!directory && !meta.is_file())
            {
                return Err(err(Failure::LinkedOrUnsupported));
            }
            let access = if directory { 1 | 0x80 } else { READ };
            let file = OpenOptions::new()
                .access_mode(access | if delete { DELETE } else { 0 })
                // Files reject existing or future writers. Directories allow new
                // children but retain their names; membership is checked again.
                .share_mode(if directory || allow_write { 1 | 2 } else { 1 })
                .custom_flags(OPEN_REPARSE | if directory { BACKUP } else { 0 })
                .open(path)
                .map_err(|_| err(Failure::SourceBusy))?;
            let info = information(&file)?;
            if (info.attributes & DIRECTORY != 0) != directory {
                return Err(err(Failure::LinkedOrUnsupported));
            }
            let id = ObjectId {
                volume: info.volume,
                high: info.index_high,
                low: info.index_low,
            };
            Ok(Self {
                file,
                id,
                path: path.to_owned(),
                directory,
            })
        }
        pub fn file(path: &Path) -> Result<Self> {
            Self::open(path, false, false, false)
        }
        pub fn mutable_file(path: &Path) -> Result<Self> {
            Self::open(path, false, false, true)
        }
        pub fn deletable_file(path: &Path) -> Result<Self> {
            Self::open(path, false, true, false)
        }
        pub fn directory(path: &Path, delete: bool) -> Result<Self> {
            Self::open(path, true, delete, true)
        }
        pub fn ancestor(path: &Path) -> Result<Self> {
            Self::directory(path, false)
        }
        pub fn create_directory(
            parent: &Guard,
            name: &str,
            path: &Path,
            delete: bool,
        ) -> Result<Self> {
            super::super::component(name)?;
            parent.same()?;
            let mut wide = name.encode_utf16().chain(Some(0)).collect::<Vec<_>>();
            let length =
                u16::try_from((wide.len() - 1) * 2).map_err(|_| err(Failure::InvalidPlan))?;
            let maximum_length =
                u16::try_from(wide.len() * 2).map_err(|_| err(Failure::InvalidPlan))?;
            let mut object_name = NtUnicodeString {
                length,
                maximum_length,
                buffer: wide.as_mut_ptr(),
            };
            let mut attributes = NtObjectAttributes {
                length: std::mem::size_of::<NtObjectAttributes>() as u32,
                root: parent.file.as_raw_handle(),
                name: &mut object_name,
                attributes: 0x0040 | 0x1000,
                security_descriptor: std::ptr::null_mut(),
                security_qos: std::ptr::null_mut(),
            };
            let mut status = NtIoStatus {
                status_or_pointer: 0,
                information: 0,
            };
            let mut handle = std::ptr::null_mut();
            // SAFETY: a synchronous FILE_CREATE is relative to the pinned parent;
            // all buffers have the documented ABI layout and live through the call.
            let code = unsafe {
                NtCreateFile(
                    &mut handle,
                    1 | 0x80 | 0x0010_0000 | if delete { DELETE } else { 0 },
                    &mut attributes,
                    &mut status,
                    std::ptr::null(),
                    DIRECTORY,
                    1 | 2,
                    2,
                    0x0001 | 0x0020,
                    std::ptr::null(),
                    0,
                )
            };
            if code < 0 {
                return Err(if code == 0xC000_0035u32 as i32 {
                    err(Failure::DestinationExists)
                } else {
                    // SAFETY: convert the OS-supplied NTSTATUS to a Win32 code.
                    io(std::io::Error::from_raw_os_error(
                        unsafe { RtlNtStatusToDosError(code) } as i32,
                    ))
                });
            }
            if handle.is_null() || handle == (-1isize) as RawHandle {
                return Err(err(Failure::Io));
            }
            // SAFETY: successful synchronous creation transfers this unique handle.
            let file = unsafe { File::from_raw_handle(handle) };
            if code != 0 || status.information != 2 {
                return Err(err(Failure::Io));
            }
            let id = identity(&file)?;
            Ok(Self {
                file,
                id,
                path: path.to_owned(),
                directory: true,
            })
        }
        pub fn same(&self) -> Result<()> {
            if identity(&self.file)? != self.id {
                return Err(err(Failure::SourceChanged));
            }
            let observed = OpenOptions::new()
                .access_mode(0x80)
                .share_mode(1 | 2 | 4)
                .custom_flags(OPEN_REPARSE | if self.directory { BACKUP } else { 0 })
                .open(&self.path)
                .map_err(|_| err(Failure::SourceChanged))?;
            if identity(&observed)? != self.id {
                return Err(err(Failure::SourceChanged));
            }
            Ok(())
        }
        pub fn publish(&mut self, target: &Path) -> Result<()> {
            // The Win32 wrapper reads the trailing terminator even though its
            // FILE_RENAME_INFO length excludes that terminator. Keep both, just
            // as the independently exercised selected-copy transaction does.
            let wide = target
                .as_os_str()
                .encode_wide()
                .chain(Some(0))
                .collect::<Vec<_>>();
            let length = std::mem::offset_of!(RenameInfo, name)
                .checked_add(wide.len() * 2)
                .ok_or_else(|| err(Failure::InvalidPlan))?;
            let mut storage = vec![0usize; length.div_ceil(std::mem::size_of::<usize>())];
            let info = storage.as_mut_ptr().cast::<RenameInfo>();
            // SAFETY: pointer-aligned storage covers the fixed header and complete
            // UTF-16 absolute destination. Replacement is false; root is NULL.
            let ok = unsafe {
                (*info).replace = 0;
                (*info).root = std::ptr::null_mut();
                (*info).length = ((wide.len() - 1) * 2) as u32;
                std::ptr::copy_nonoverlapping(wide.as_ptr(), (*info).name.as_mut_ptr(), wide.len());
                SetFileInformationByHandle(self.file.as_raw_handle(), 3, info.cast(), length as u32)
            };
            if ok == 0 {
                let error = std::io::Error::last_os_error();
                return Err(if matches!(error.raw_os_error(), Some(80 | 183)) {
                    err(Failure::DestinationExists)
                } else {
                    io(error)
                });
            }
            self.path = target.to_owned();
            Ok(())
        }
        pub fn sync_directory(&self) -> Result<()> {
            Ok(())
        }
        pub fn delete(&self) -> Result<()> {
            let delete = 1u8;
            // SAFETY: deletion is requested on this pinned object's handle, never
            // by a possibly replaced path. Non-empty directories are not removed.
            if unsafe {
                SetFileInformationByHandle(
                    self.file.as_raw_handle(),
                    4,
                    (&delete as *const u8).cast(),
                    1,
                )
            } == 0
            {
                return Err(err(Failure::Io));
            }
            Ok(())
        }
    }

    pub(crate) fn create_file(path: &Path) -> Result<File> {
        OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .share_mode(1 | 2)
            .custom_flags(OPEN_REPARSE)
            .open(path)
            .map_err(io)
    }
}
#[cfg(any(target_os = "android", target_os = "linux"))]
mod platform {
    use super::*;
    use std::ffi::CString;
    use std::os::fd::{AsRawFd, FromRawFd};
    use std::os::unix::ffi::OsStrExt;
    use std::os::unix::fs::MetadataExt;

    #[derive(Clone, Copy, Debug, Eq, PartialEq)]
    pub(crate) struct ObjectId {
        device: u64,
        inode: u64,
    }

    fn c_name(name: &std::ffi::OsStr) -> Result<CString> {
        CString::new(name.as_bytes()).map_err(|_| err(Failure::LinkedOrUnsupported))
    }

    pub(crate) fn identity(file: &File) -> Result<ObjectId> {
        let metadata = file.metadata().map_err(io)?;
        if (!metadata.is_file() && !metadata.is_dir())
            || (metadata.is_file() && metadata.nlink() != 1)
        {
            return Err(err(Failure::LinkedOrUnsupported));
        }
        Ok(ObjectId {
            device: metadata.dev(),
            inode: metadata.ino(),
        })
    }

    /// Walk every component relative to an already opened directory. No input
    /// component, including the leaf, may be a link. Android callers must give
    /// the canonical app-owned root from Context, not a document-provider URI.
    fn open_absolute(path: &Path, flags: i32, mode: libc::mode_t) -> Result<File> {
        super::super::absolute(path)?;
        let names = path
            .components()
            .filter_map(|p| match p {
                std::path::Component::Normal(value) => Some(value),
                _ => None,
            })
            .collect::<Vec<_>>();
        let root = c"/";
        // Traversal/identity needs search permission, not directory listing.
        // A root-only request is itself the leaf and must retain its requested
        // access mode (e.g. a real readable directory used for fsync).
        let root_flags = if names.is_empty() {
            flags
        } else {
            libc::O_PATH | libc::O_DIRECTORY
        };
        // SAFETY: constant NUL-terminated root, documented open flags.
        let fd = unsafe {
            libc::open(
                root.as_ptr(),
                root_flags | libc::O_CLOEXEC | libc::O_NOFOLLOW,
                mode,
            )
        };
        if fd < 0 {
            return Err(io(std::io::Error::last_os_error()));
        }
        // SAFETY: successful open returns a uniquely owned descriptor.
        let mut file = unsafe { File::from_raw_fd(fd) };
        for (index, name) in names.iter().enumerate() {
            let name = c_name(name)?;
            let requested = if index + 1 == names.len() {
                flags
            } else {
                libc::O_PATH | libc::O_DIRECTORY
            };
            // SAFETY: live parent descriptor, valid leaf and open flags; mode
            // is consumed only with O_CREAT. Returned descriptor is owned.
            let next = unsafe {
                libc::openat(
                    file.as_raw_fd(),
                    name.as_ptr(),
                    requested | libc::O_CLOEXEC | libc::O_NOFOLLOW,
                    mode,
                )
            };
            if next < 0 {
                let error = std::io::Error::last_os_error();
                return Err(match error.raw_os_error() {
                    Some(libc::ELOOP | libc::ENOTDIR) => err(Failure::LinkedOrUnsupported),
                    Some(libc::EEXIST) => err(Failure::DestinationExists),
                    _ => io(error),
                });
            }
            // SAFETY: next is a successful, unique openat descriptor.
            file = unsafe { File::from_raw_fd(next) };
        }
        Ok(file)
    }

    /// An OFD read lock conflicts with SQLite's ordinary fcntl write locks,
    /// including locks from another connection in this same process. Covering
    /// the whole file includes the main-database and shared-memory lock bytes.
    /// A kernel without OFD locks is rejected; no unlocked fallback is used.
    fn freeze_file(file: &File) -> Result<()> {
        // SAFETY: zero initializes the documented flock structure, then all
        // fields used by F_OFD_SETLK are filled before the call.
        let mut lock: libc::flock = unsafe { std::mem::zeroed() };
        lock.l_type = libc::F_RDLCK as _;
        lock.l_whence = libc::SEEK_SET as _;
        lock.l_start = 0;
        lock.l_len = 0;
        loop {
            // SAFETY: live descriptor and flock structure for this call.
            if unsafe { libc::fcntl(file.as_raw_fd(), libc::F_OFD_SETLK, &lock) } == 0 {
                return Ok(());
            }
            let error = std::io::Error::last_os_error();
            if error.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(match error.raw_os_error() {
                Some(libc::EAGAIN | libc::EACCES) => err(Failure::SourceBusy),
                Some(libc::EINVAL | libc::ENOSYS | libc::EOPNOTSUPP) => {
                    err(Failure::PlatformUnsupported)
                }
                _ => io(error),
            });
        }
    }

    fn freeze_owner(file: &File) -> Result<()> {
        loop {
            // SAFETY: compatible with Android SessionOwner's descriptor-scoped
            // flock. Read-only access never increments the old generation.
            if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == 0 {
                return Ok(());
            }
            let error = std::io::Error::last_os_error();
            if error.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(if error.kind() == std::io::ErrorKind::WouldBlock {
                err(Failure::SourceBusy)
            } else {
                io(error)
            });
        }
    }

    pub(crate) struct Guard {
        pub file: File,
        pub id: ObjectId,
        path: PathBuf,
        directory: bool,
        path_only: bool,
    }
    impl Guard {
        fn open(path: &Path, directory: bool, freeze: bool, path_only: bool) -> Result<Self> {
            let access = if path_only {
                libc::O_PATH
            } else {
                libc::O_RDONLY
            };
            let file = open_absolute(
                path,
                access | if directory { libc::O_DIRECTORY } else { 0 },
                0,
            )?;
            let metadata = file.metadata().map_err(io)?;
            if metadata.is_dir() != directory || (!directory && !metadata.is_file()) {
                return Err(err(Failure::LinkedOrUnsupported));
            }
            let id = identity(&file)?;
            if freeze && !directory {
                freeze_file(&file)?;
                if path
                    .file_name()
                    .and_then(|name| name.to_str())
                    .is_some_and(|name| name.ends_with(".lock"))
                {
                    freeze_owner(&file)?;
                }
            }
            Ok(Self {
                file,
                id,
                path: path.to_owned(),
                directory,
                path_only,
            })
        }
        pub fn file(path: &Path) -> Result<Self> {
            Self::open(path, false, true, false)
        }
        pub fn mutable_file(path: &Path) -> Result<Self> {
            Self::open(path, false, false, false)
        }
        pub fn directory(path: &Path, _delete: bool) -> Result<Self> {
            Self::open(path, true, false, false)
        }
        pub fn ancestor(path: &Path) -> Result<Self> {
            Self::open(path, true, false, true)
        }
        pub fn create_directory(
            parent: &Guard,
            name: &str,
            path: &Path,
            _delete: bool,
        ) -> Result<Self> {
            super::super::component(name)?;
            parent.same()?;
            if path.parent() != Some(parent.path.as_path())
                || path.file_name().and_then(|v| v.to_str()) != Some(name)
            {
                return Err(err(Failure::InvalidPlan));
            }
            let name = CString::new(name).map_err(|_| err(Failure::InvalidPlan))?;
            // SAFETY: creation is relative to the held parent and never
            // replaces another object. 0700 is limited further by umask.
            if unsafe { libc::mkdirat(parent.file.as_raw_fd(), name.as_ptr(), 0o700) } != 0 {
                let error = std::io::Error::last_os_error();
                return Err(if error.kind() == std::io::ErrorKind::AlreadyExists {
                    err(Failure::DestinationExists)
                } else {
                    io(error)
                });
            }
            let guard = Self::directory(path, false)?;
            let metadata = guard.file.metadata().map_err(io)?;
            // SAFETY: geteuid has no arguments or memory side effects.
            if metadata.uid() != unsafe { libc::geteuid() } || metadata.mode() & 0o077 != 0 {
                return Err(err(Failure::LinkedOrUnsupported));
            }
            parent.same()?;
            parent.file.sync_all().map_err(io)?;
            Ok(guard)
        }
        pub fn same(&self) -> Result<()> {
            if identity(&self.file)? != self.id {
                return Err(err(Failure::SourceChanged));
            }
            // Recheck with the original access purpose. Reopening a path-only
            // ancestor as a readable directory would repeat Android's denial.
            let observed = Self::open(&self.path, self.directory, false, self.path_only)
                .map_err(|_| err(Failure::SourceChanged))?;
            if observed.id != self.id {
                return Err(err(Failure::SourceChanged));
            }
            Ok(())
        }
        pub fn publish(&mut self, target: &Path) -> Result<()> {
            self.same()?;
            let source_parent = Self::directory(
                self.path
                    .parent()
                    .ok_or_else(|| err(Failure::InvalidPlan))?,
                false,
            )?;
            let destination_parent = Self::directory(
                target.parent().ok_or_else(|| err(Failure::InvalidPlan))?,
                false,
            )?;
            if source_parent.id != destination_parent.id {
                return Err(err(Failure::InvalidPlan));
            }
            let source = c_name(
                self.path
                    .file_name()
                    .ok_or_else(|| err(Failure::InvalidPlan))?,
            )?;
            let destination = c_name(
                target
                    .file_name()
                    .ok_or_else(|| err(Failure::InvalidPlan))?,
            )?;
            self.file.sync_all().map_err(io)?;
            source_parent.same()?;
            destination_parent.same()?;
            // SAFETY: descriptor-relative no-replace publication. The syscall
            // is also used by the existing Android atomic_publish module and
            // avoids an API-30 bionic wrapper. Unsupported kernels fail closed.
            let result = unsafe {
                libc::syscall(
                    libc::SYS_renameat2,
                    source_parent.file.as_raw_fd(),
                    source.as_ptr(),
                    destination_parent.file.as_raw_fd(),
                    destination.as_ptr(),
                    libc::RENAME_NOREPLACE,
                )
            };
            if result != 0 {
                let error = std::io::Error::last_os_error();
                return Err(match error.raw_os_error() {
                    Some(libc::EEXIST | libc::ENOTEMPTY) => err(Failure::DestinationExists),
                    Some(libc::ENOSYS | libc::EINVAL | libc::EOPNOTSUPP) => {
                        err(Failure::PlatformUnsupported)
                    }
                    _ => io(error),
                });
            }
            self.path = target.to_owned();
            Ok(())
        }
        pub fn sync_directory(&self) -> Result<()> {
            self.file.sync_all().map_err(io)
        }
    }

    pub(crate) fn create_file(path: &Path) -> Result<File> {
        let file = open_absolute(path, libc::O_RDWR | libc::O_CREAT | libc::O_EXCL, 0o600)?;
        identity(&file)?;
        Ok(file)
    }
}

pub(super) use platform::{Guard, ObjectId, create_file, identity};

pub(super) fn open_database(
    path: &Path,
    flags: rusqlite::OpenFlags,
) -> rusqlite::Result<rusqlite::Connection> {
    // Called only for an owned stage or a fully inventoried sealed snapshot.
    // Never open a live source through SQLite: its WAL/SHM may otherwise change.
    #[cfg(windows)]
    {
        let parent = path
            .parent()
            .ok_or(rusqlite::Error::InvalidPath(path.to_owned()))?;
        let parent = parent
            .canonicalize()
            .map_err(|_| rusqlite::Error::InvalidPath(path.to_owned()))?;
        let leaf = path
            .file_name()
            .ok_or(rusqlite::Error::InvalidPath(path.to_owned()))?;
        rusqlite::Connection::open_with_flags_and_vfs(parent.join(leaf), flags, "win32-longpath")
    }
    #[cfg(not(windows))]
    {
        rusqlite::Connection::open_with_flags(path, flags)
    }
}

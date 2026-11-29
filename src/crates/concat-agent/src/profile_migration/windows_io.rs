// SPDX-License-Identifier: AGPL-3.0-or-later
//! Windows name/identity pins used only by the offline profile transaction.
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
pub(super) struct ObjectId {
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
pub(super) fn identity(file: &File) -> Result<ObjectId> {
    let info = information(file)?;
    Ok(ObjectId {
        volume: info.volume,
        high: info.index_high,
        low: info.index_low,
    })
}

pub(super) struct Guard {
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
    pub fn create_directory(parent: &Guard, name: &str, path: &Path, delete: bool) -> Result<Self> {
        super::component(name)?;
        parent.same()?;
        let mut wide = name.encode_utf16().chain(Some(0)).collect::<Vec<_>>();
        let length = u16::try_from((wide.len() - 1) * 2).map_err(|_| err(Failure::InvalidPlan))?;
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

pub(super) fn create_file(path: &Path) -> Result<File> {
    OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .share_mode(1 | 2)
        .custom_flags(OPEN_REPARSE)
        .open(path)
        .map_err(io)
}

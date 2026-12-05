// SPDX-License-Identifier: AGPL-3.0-or-later
//! Native directory-object identity, shared by first binding and paired writes.
use std::fs::File;
use std::path::Path;

pub(super) struct Directory {
    // Keep the object alive while its identity is evidence for initialization.
    _file: File,
    identity: DirectoryIdentity,
}

#[cfg(unix)]
type DirectoryIdentity = (u64, u64);
#[cfg(windows)]
type DirectoryIdentity = (u64, [u8; 16]);
#[cfg(not(any(unix, windows)))]
type DirectoryIdentity = ();

impl Directory {
    pub(super) fn persisted_identity(&self) -> String {
        format!("{:?}", self.identity)
    }

    pub(super) fn open(root: &Path) -> Result<Self, String> {
        open_directory(root)
            .map(|(file, identity)| Self {
                _file: file,
                identity,
            })
            .map_err(|error| format!("无法核对工程目录对象 {}：{error}", root.display()))
    }

    pub(super) fn same_object(&self, other: &Self) -> bool {
        self.identity == other.identity
    }

    pub(super) fn matches(&self, root: &Path) -> Result<bool, String> {
        Ok(self.identity == Self::open(root)?.identity)
    }
}

#[cfg(unix)]
fn open_directory(root: &Path) -> std::io::Result<(File, DirectoryIdentity)> {
    use std::os::unix::fs::MetadataExt;
    let file = File::open(root)?;
    let metadata = file.metadata()?;
    if !metadata.is_dir() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "工程位置不是目录",
        ));
    }
    let identity = (metadata.dev(), metadata.ino());
    Ok((file, identity))
}

#[cfg(windows)]
fn open_directory(root: &Path) -> std::io::Result<(File, DirectoryIdentity)> {
    use std::os::windows::fs::OpenOptionsExt;
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::Storage::FileSystem::{
        FILE_FLAG_BACKUP_SEMANTICS, FILE_ID_INFO, FILE_READ_ATTRIBUTES, FILE_SHARE_DELETE,
        FILE_SHARE_READ, FILE_SHARE_WRITE, FileIdInfo, GetFileInformationByHandleEx,
    };
    let file = std::fs::OpenOptions::new()
        .access_mode(FILE_READ_ATTRIBUTES)
        .share_mode(FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE)
        .custom_flags(FILE_FLAG_BACKUP_SEMANTICS)
        .open(root)?;
    if !file.metadata()?.is_dir() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "工程位置不是目录",
        ));
    }
    let mut info = FILE_ID_INFO::default();
    // SAFETY: file owns a live handle; info is writable, aligned storage of
    // the exact FILE_ID_INFO size selected by FileIdInfo. Neither is retained.
    let ok = unsafe {
        GetFileInformationByHandleEx(
            file.as_raw_handle(),
            FileIdInfo,
            (&mut info as *mut FILE_ID_INFO).cast(),
            std::mem::size_of::<FILE_ID_INFO>() as u32,
        )
    };
    if ok == 0 {
        return Err(std::io::Error::last_os_error());
    }
    Ok((file, (info.VolumeSerialNumber, info.FileId.Identifier)))
}

#[cfg(not(any(unix, windows)))]
fn open_directory(_root: &Path) -> std::io::Result<(File, DirectoryIdentity)> {
    Err(std::io::Error::new(
        std::io::ErrorKind::Unsupported,
        "当前平台无法核对工程目录对象",
    ))
}

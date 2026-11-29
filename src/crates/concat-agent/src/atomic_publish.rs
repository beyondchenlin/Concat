// SPDX-License-Identifier: AGPL-3.0-or-later
//! Publish a fully prepared immutable file without replacing a destination.
#[cfg(not(target_os = "android"))]
use std::fs;
use std::{io, path::Path};

#[cfg(not(target_os = "android"))]
pub(crate) fn publish_new_file(source: &Path, destination: &Path) -> io::Result<()> {
    fs::hard_link(source, destination)
}

#[cfg(target_os = "android")]
pub(crate) fn publish_new_file(source: &Path, destination: &Path) -> io::Result<()> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;

    // Android SELinux can deny hard links even in app-private storage.
    // The syscall avoids a dependency on the API-30 bionic wrapper while
    // retaining atomic no-replace semantics. Unsupported kernels fail closed.
    let source = CString::new(source.as_os_str().as_bytes())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "source path contains NUL"))?;
    let destination = CString::new(destination.as_os_str().as_bytes()).map_err(|_| {
        io::Error::new(io::ErrorKind::InvalidInput, "destination path contains NUL")
    })?;
    // SAFETY: both C strings are valid and live until the syscall returns;
    // AT_FDCWD is ignored for absolute paths and the flags require no replace.
    let result = unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            libc::AT_FDCWD,
            source.as_ptr(),
            libc::AT_FDCWD,
            destination.as_ptr(),
            libc::RENAME_NOREPLACE,
        )
    };
    if result == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn publication_never_replaces_an_existing_file() {
        let root = tempfile::tempdir().unwrap();
        let source = root.path().join("prepared");
        let dest = root.path().join("published");
        std::fs::write(&source, b"new").unwrap();
        std::fs::write(&dest, b"old").unwrap();
        assert_eq!(
            publish_new_file(&source, &dest).unwrap_err().kind(),
            io::ErrorKind::AlreadyExists
        );
        assert_eq!(std::fs::read(&source).unwrap(), b"new");
        assert_eq!(std::fs::read(&dest).unwrap(), b"old");
        std::fs::remove_file(&dest).unwrap();
        publish_new_file(&source, &dest).unwrap();
        assert_eq!(std::fs::read(&dest).unwrap(), b"new");
        #[cfg(target_os = "android")]
        assert!(!source.exists());
        #[cfg(not(target_os = "android"))]
        assert!(source.exists());
    }
}

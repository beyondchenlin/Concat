// SPDX-License-Identifier: AGPL-3.0-or-later
//! Private file-opening boundary for the native application databases.
//!
//! Windows needs both an extended absolute filename and the standard long-path
//! VFS. Keep the caller's validated leaf name: canonicalizing the entire file
//! would resolve a leaf link before SQLITE_OPEN_NOFOLLOW could reject it.
//! The callers retain their existing ownership, schema and directory guards.

use std::path::Path;

use rusqlite::{Connection, OpenFlags};

pub(crate) fn open(path: impl AsRef<Path>, flags: OpenFlags) -> rusqlite::Result<Connection> {
    #[cfg(windows)]
    {
        windows::open(path.as_ref(), flags)
    }
    #[cfg(not(windows))]
    {
        Connection::open_with_flags(path, flags)
    }
}

#[cfg(windows)]
mod windows {
    use super::*;
    use std::fs::{self, File, OpenOptions};
    use std::io;
    use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
    use std::path::{Component, PathBuf};

    const REPARSE: u32 = 0x400;
    const READ_ATTRIBUTES: u32 = 0x80;
    const OPEN_REPARSE: u32 = 0x0020_0000;
    const BACKUP_SEMANTICS: u32 = 0x0200_0000;

    fn refused() -> rusqlite::Error {
        rusqlite::Error::SqliteFailure(
            rusqlite::ffi::Error::new(rusqlite::ffi::SQLITE_CANTOPEN),
            Some("application database path is unavailable or unsupported".into()),
        )
    }

    fn pin(path: &Path, directory: bool) -> io::Result<File> {
        // Read attributes without following the final reparse point. Share
        // reads/writes with SQLite, but keep this name from being replaced
        // until SQLite has acquired its own database handle.
        let file = OpenOptions::new()
            .access_mode(READ_ATTRIBUTES)
            .share_mode(1 | 2)
            .custom_flags(OPEN_REPARSE | if directory { BACKUP_SEMANTICS } else { 0 })
            .open(path)?;
        let metadata = file.metadata()?;
        if metadata.file_attributes() & REPARSE != 0
            || metadata.is_dir() != directory
            || (!directory && !metadata.is_file())
        {
            return Err(io::Error::from(io::ErrorKind::InvalidInput));
        }
        Ok(file)
    }

    pub(super) fn open(path: &Path, flags: OpenFlags) -> rusqlite::Result<Connection> {
        if !path.is_absolute()
            || path
                .components()
                .any(|part| matches!(part, Component::ParentDir))
        {
            return Err(refused());
        }
        let parent = path.parent().ok_or_else(refused)?;
        let leaf = path.file_name().ok_or_else(refused)?;
        let _parent = pin(parent, true).map_err(|_| refused())?;
        // Canonicalize only the existing, pinned parent. Appending the fixed
        // leaf works for both existing databases and authorized first creation.
        // This does not create a directory or alter any stored/user-facing path.
        let canonical: PathBuf = fs::canonicalize(parent).map_err(|_| refused())?.join(leaf);
        let _existing = match pin(&canonical, false) {
            Ok(file) => Some(file),
            Err(error)
                if error.kind() == io::ErrorKind::NotFound
                    && flags.contains(OpenFlags::SQLITE_OPEN_CREATE)
                    && flags.contains(OpenFlags::SQLITE_OPEN_READ_WRITE)
                    && !flags.contains(OpenFlags::SQLITE_OPEN_READ_ONLY) =>
            {
                None
            }
            Err(_) => return Err(refused()),
        };
        // Choose the standard locking implementation per connection. Never
        // register a different global default and never fall back to a no-lock
        // VFS or ordinary-path open after failure.
        Connection::open_with_flags_and_vfs(
            canonical,
            flags | OpenFlags::SQLITE_OPEN_NOFOLLOW,
            "win32-longpath",
        )
    }
}

#[cfg(all(test, windows))]
mod tests {
    use super::*;
    use std::ffi::CStr;
    use std::fs;
    use std::path::PathBuf;
    use std::time::Duration;

    fn deep_directory(root: &Path) -> PathBuf {
        let mut path = root.to_owned();
        while path.as_os_str().to_string_lossy().len() < 1150 {
            path.push("synthetic-sqlite-path-component-0123456789abcdef");
        }
        fs::create_dir_all(&path).unwrap();
        path
    }

    fn default_vfs() -> String {
        // SAFETY: SQLite is initialized by a connection first; its registered
        // default VFS name remains valid without global registration changes.
        unsafe {
            let vfs = rusqlite::ffi::sqlite3_vfs_find(std::ptr::null());
            assert!(!vfs.is_null());
            CStr::from_ptr((*vfs).zName).to_str().unwrap().to_owned()
        }
    }

    #[test]
    fn extended_paths_keep_standard_locks_for_rollback_and_wal() {
        let root = tempfile::tempdir().unwrap();
        let path = deep_directory(root.path()).join("owned.sqlite3");
        assert!(path.as_os_str().to_string_lossy().len() > 1040);
        let flags = OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NO_MUTEX;
        let connection = open(&path, flags | OpenFlags::SQLITE_OPEN_CREATE).unwrap();
        let before = default_vfs();
        connection.execute_batch("CREATE TABLE evidence(id INTEGER PRIMARY KEY, value INTEGER); INSERT INTO evidence VALUES(1,0)").unwrap();
        connection.busy_timeout(Duration::ZERO).unwrap();
        for journal in ["DELETE", "WAL"] {
            let actual: String = connection
                .query_row(&format!("PRAGMA journal_mode={journal}"), [], |row| {
                    row.get(0)
                })
                .unwrap();
            assert!(actual.eq_ignore_ascii_case(journal));
            connection
                .execute_batch("BEGIN IMMEDIATE; UPDATE evidence SET value=10 WHERE id=1")
                .unwrap();
            let competing = open(&path, flags).unwrap();
            competing.busy_timeout(Duration::ZERO).unwrap();
            assert!(
                matches!(competing.execute("UPDATE evidence SET value=20 WHERE id=1", []),
                Err(rusqlite::Error::SqliteFailure(error, _)) if error.code == rusqlite::ErrorCode::DatabaseBusy)
            );
            connection.execute_batch("ROLLBACK").unwrap();
            assert_eq!(
                competing
                    .execute("UPDATE evidence SET value=20 WHERE id=1", [])
                    .unwrap(),
                1
            );
            assert_eq!(
                competing
                    .pragma_query_value(None, "integrity_check", |row| row.get::<_, String>(0))
                    .unwrap(),
                "ok"
            );
        }
        assert_eq!(default_vfs(), before);
    }

    #[test]
    fn readonly_never_creates_files_or_directories_and_cannot_write() {
        let root = tempfile::tempdir().unwrap();
        let directory = deep_directory(root.path());
        let missing = directory.join("missing.sqlite3");
        assert!(open(&missing, OpenFlags::SQLITE_OPEN_READ_ONLY).is_err());
        assert!(!missing.exists());
        let absent_parent = directory.join("absent-parent");
        assert!(
            open(
                absent_parent.join("new.sqlite3"),
                OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE
            )
            .is_err()
        );
        assert!(!absent_parent.exists());
        let path = directory.join("owned.sqlite3");
        open(
            &path,
            OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE,
        )
        .unwrap()
        .execute_batch("CREATE TABLE evidence(value INTEGER); INSERT INTO evidence VALUES(1)")
        .unwrap();
        let before = fs::read(&path).unwrap();
        let connection = open(&path, OpenFlags::SQLITE_OPEN_READ_ONLY).unwrap();
        assert_eq!(
            connection
                .query_row("SELECT value FROM evidence", [], |row| row.get::<_, i64>(0))
                .unwrap(),
            1
        );
        assert!(
            matches!(connection.execute("UPDATE evidence SET value=2", []),
            Err(rusqlite::Error::SqliteFailure(error, _)) if error.code == rusqlite::ErrorCode::ReadOnly)
        );
        drop(connection);
        assert_eq!(fs::read(&path).unwrap(), before);
    }

    #[test]
    #[ignore = "requires file-symlink privilege or developer mode; run explicitly only where already available"]
    fn a_leaf_file_link_is_refused_without_changing_its_target() {
        let root = tempfile::tempdir().unwrap();
        let target = root.path().join("target.sqlite3");
        open(
            &target,
            OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE,
        )
        .unwrap()
        .execute_batch("CREATE TABLE evidence(value INTEGER); INSERT INTO evidence VALUES(1)")
        .unwrap();
        let before = fs::read(&target).unwrap();
        let linked = root.path().join("linked.sqlite3");
        std::os::windows::fs::symlink_file(&target, &linked)
            .expect("create actual synthetic file symlink");
        for flags in [
            OpenFlags::SQLITE_OPEN_READ_ONLY,
            OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE,
        ] {
            assert!(open(&linked, flags).is_err());
        }
        assert_eq!(fs::read(&target).unwrap(), before);
    }

    #[test]
    fn directory_junctions_are_refused_before_parent_resolution_or_leaf_open() {
        use std::os::windows::fs::MetadataExt;
        let root = tempfile::tempdir().unwrap();
        let directory = root.path().join("owned-target");
        fs::create_dir(&directory).unwrap();
        let target = directory.join("evidence.sqlite3");
        open(
            &target,
            OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE,
        )
        .unwrap()
        .execute_batch("CREATE TABLE evidence(value INTEGER); INSERT INTO evidence VALUES(1)")
        .unwrap();
        let before = fs::read(&target).unwrap();
        let linked = root.path().join("owned-junction");
        let command = PathBuf::from(std::env::var_os("SystemRoot").unwrap())
            .join("System32")
            .join("cmd.exe");
        let created = std::process::Command::new(command)
            .args(["/D", "/C", "mklink", "/J"])
            .arg(&linked)
            .arg(&directory)
            .output()
            .unwrap();
        assert!(
            created.status.success(),
            "create actual synthetic directory junction: {:?}; {}; {}",
            created.status.code(),
            String::from_utf8_lossy(&created.stdout),
            String::from_utf8_lossy(&created.stderr)
        );
        assert_ne!(
            fs::symlink_metadata(&linked).unwrap().file_attributes() & 0x400,
            0
        );
        for flags in [
            OpenFlags::SQLITE_OPEN_READ_ONLY,
            OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_CREATE,
        ] {
            assert!(open(linked.join("evidence.sqlite3"), flags).is_err());
            assert!(open(&linked, flags).is_err());
        }
        assert_eq!(fs::read(&target).unwrap(), before);
    }
}

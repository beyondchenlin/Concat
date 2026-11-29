// SPDX-License-Identifier: AGPL-3.0-or-later
//! A native identity may use only one existing project location for script writes.
//! Records are separate from the version database, so existing script rows never
//! need a schema rewrite. The permanent kernel-lock file is never replaced.

use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

const DIRECTORY: &str = "project-locations";
static NEXT: AtomicU64 = AtomicU64::new(0);

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Location {
    format: u32,
    project_id: String,
    path: PathBuf,
}

/// Run local script work only after checking the native manifest at the current
/// and previously registered locations. `read_identity` must inspect native
/// files; it must not obtain the identity from chat, the model, or path text.
///
/// A moved project keeps its identity. A copy while the old identity still
/// exists elsewhere is refused. Reusing the old folder for a *different*
/// native identity does not prevent the original project from moving.
pub fn with_project_location<T>(
    root: &Path,
    project_id: &str,
    path: &Path,
    read_identity: impl Fn(&Path) -> Result<Option<String>, String>,
    action: impl FnOnce() -> Result<T, String>,
) -> Result<T, String> {
    with_location(root, project_id, path, read_identity, true, action)
}

/// Recovery inspection uses the already registered location and permanent
/// kernel lock without creating directories/files or rewriting a moved path.
/// A historical conversation without that native location record is refused.
pub fn with_read_only_project_location<T>(
    root: &Path,
    project_id: &str,
    path: &Path,
    read_identity: impl Fn(&Path) -> Result<Option<String>, String>,
    action: impl FnOnce() -> Result<T, String>,
) -> Result<T, String> {
    with_location(root, project_id, path, read_identity, false, action)
}

/// Read every existing native location registration, without creating or
/// repairing anything. Recent projects are a bounded UI history, so they
/// cannot substitute for this collection when checking imported identities.
///
/// Each record is read under its existing permanent identity lock, decoded
/// through the actual Location type, and validated against its hashed name.
/// Missing storage or a vanished project is distinct from corrupt/unreadable
/// storage. An existing location is retained even if its old identity moved:
/// the caller must check the identity currently persisted at that location.
pub fn registered_project_locations(
    root: &Path,
    read_identity: impl Fn(&Path) -> Result<Option<String>, String>,
) -> Result<Vec<PathBuf>, String> {
    for directory in [root.to_path_buf(), root.join(DIRECTORY)] {
        match fs::symlink_metadata(&directory) {
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(Vec::new()),
            Err(error) => return Err(io_error(error)),
            Ok(_) => regular_directory(&directory)?,
        }
    }
    let directory = root.join(DIRECTORY);
    let mut records = fs::read_dir(&directory)
        .map_err(io_error)?
        .map(|entry| entry.map(|entry| entry.path()).map_err(io_error))
        .collect::<Result<Vec<_>, _>>()?;
    records.sort();
    let mut locations = Vec::new();
    for path in records {
        if path.extension().and_then(|value| value.to_str()) != Some("json") {
            continue; // Permanent locks and the writer's private temporaries.
        }
        regular_file_or_absent(&path)?;
        let key = path
            .file_stem()
            .and_then(|value| value.to_str())
            .ok_or("工程文案位置登记名称无效，导入已停止。")?;
        if key.len() != 64
            || !key
                .bytes()
                .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
        {
            return Err("工程文案位置登记名称无效，导入已停止。".into());
        }
        let lock_path = directory.join(format!("{key}.lock"));
        regular_file_or_absent(&lock_path)?;
        let file = File::open(&lock_path).map_err(io_error)?;
        super::try_lock_owner_file(&file)
            .map_err(|_| "工程文案归属正在被另一操作核对，请稍后重试。".to_owned())?;
        let guard = LocationLock { file: Some(file) };
        let location = (|| {
            regular_file_or_absent(&path)?;
            let mut bytes = Vec::new();
            File::open(&path)
                .map_err(io_error)?
                .take(32 * 1024 + 1)
                .read_to_end(&mut bytes)
                .map_err(io_error)?;
            if bytes.len() > 32 * 1024 {
                return Err("工程文案位置登记超出限制，原记录保持不变。".into());
            }
            let record: Location = serde_json::from_slice(&bytes)
                .map_err(|_| "工程文案位置登记已损坏，原记录保持不变。".to_owned())?;
            if record.format != 1
                || record.project_id.is_empty()
                || record.project_id.len() > 4096
                || !record.path.is_absolute()
                || format!("{:x}", Sha256::digest(record.project_id.as_bytes())) != key
            {
                return Err("工程文案位置登记不兼容，原记录保持不变。".into());
            }
            match fs::symlink_metadata(&record.path) {
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
                Err(error) => return Err(io_error(error)),
                Ok(_) => regular_directory(&record.path)?,
            }
            // Propagate a real manifest read/identity error. A valid directory
            // without an identity remains in the input for the core's check.
            read_identity(&record.path)?;
            Ok(Some(record.path))
        })();
        if let Some(path) = guard.finish(location)? {
            locations.push(path);
        }
    }
    locations.sort();
    locations.dedup();
    Ok(locations)
}

fn with_location<T>(
    root: &Path,
    project_id: &str,
    path: &Path,
    read_identity: impl Fn(&Path) -> Result<Option<String>, String>,
    register: bool,
    action: impl FnOnce() -> Result<T, String>,
) -> Result<T, String> {
    if project_id.is_empty() || project_id.len() > 4096 {
        return Err("工程标识无效，文案操作已停止。".into());
    }
    let current = path
        .canonicalize()
        .map_err(|_| "当前工程位置无法读取，文案操作已停止。".to_owned())?;
    if read_identity(&current)?.as_deref() != Some(project_id) {
        return Err("当前工程标识尚未保存或已改变，文案操作已停止，请重新打开工程。".into());
    }
    regular_directory(root)?;
    let directory = root.join(DIRECTORY);
    if register {
        fs::create_dir_all(&directory).map_err(io_error)?;
    }
    regular_directory(&directory)?;
    let key = format!("{:x}", Sha256::digest(project_id.as_bytes()));
    let lock_path = directory.join(format!("{key}.lock"));
    regular_file_or_absent(&lock_path)?;
    let lock = OpenOptions::new()
        .read(true)
        .write(register)
        .create(register)
        .truncate(false)
        .open(&lock_path)
        .map_err(io_error)?;
    regular_file_or_absent(&lock_path)?;
    super::try_lock_owner_file(&lock)
        .map_err(|_| "工程文案归属正在被另一操作核对，请稍后重试。".to_owned())?;
    let lock = LocationLock { file: Some(lock) };
    let record_path = directory.join(format!("{key}.json"));
    regular_file_or_absent(&record_path)?;
    let previous = match fs::read(&record_path) {
        Ok(bytes) if bytes.len() <= 32 * 1024 => {
            let record: Location = serde_json::from_slice(&bytes)
                .map_err(|_| "工程文案位置登记已损坏，原记录保持不变。".to_owned())?;
            if record.format != 1 || record.project_id != project_id || !record.path.is_absolute() {
                return Err("工程文案位置登记不兼容，原记录保持不变。".into());
            }
            Some(record)
        }
        Ok(_) => return Err("工程文案位置登记超出限制，原记录保持不变。".into()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
        Err(error) => return Err(io_error(error)),
    };
    if !register && previous.is_none() {
        return Err("历史会话缺少原生工程位置登记，未允许放弃任务；现有记录保持不变。".into());
    }
    if let Some(previous) = &previous
        && previous.path != current
        && read_identity(&previous.path)?.as_deref() == Some(project_id)
    {
        return Err("agent.errorProjectIdentity".into());
    }
    // Read again while holding the identity's lock, before any version action.
    if read_identity(&current)?.as_deref() != Some(project_id) {
        return Err("核对期间工程标识已改变，文案操作已停止。".into());
    }
    if register
        && previous
            .as_ref()
            .is_none_or(|record| record.path != current)
    {
        write_record(
            &record_path,
            &Location {
                format: 1,
                project_id: project_id.into(),
                path: current,
            },
        )?;
    }
    lock.finish(action())
}

// A concurrent spawn can temporarily inherit an open file description. Every
// exit explicitly unlocks before closing, including validation errors/unwind.
struct LocationLock {
    file: Option<File>,
}

impl LocationLock {
    fn finish<T>(mut self, result: Result<T, String>) -> Result<T, String> {
        let Some(file) = self.file.as_ref() else {
            return result;
        };
        match super::unlock_owner_file(file) {
            Ok(()) => {
                drop(self.file.take());
                result
            }
            Err(error) => match result {
                Ok(_) => Err(format!("文案位置登记未能完成解锁，请重新核对：{error}")),
                Err(original) => {
                    // This core crate has no logging facade. Keep the action's
                    // error authoritative and expose cleanup failure on stderr.
                    eprintln!(
                        "native script location unlock failed after an operation error: {error}"
                    );
                    Err(original)
                }
            },
        }
    }
}

impl Drop for LocationLock {
    fn drop(&mut self) {
        if let Some(file) = self.file.as_ref()
            && let Err(error) = super::unlock_owner_file(file)
        {
            eprintln!("native script location cleanup could not unlock: {error}");
        }
    }
}

fn io_error(error: std::io::Error) -> String {
    format!("无法保存工程文案位置登记，文案操作已停止：{error}")
}

fn regular_directory(path: &Path) -> Result<(), String> {
    let metadata = fs::symlink_metadata(path).map_err(io_error)?;
    if !metadata.is_dir() || redirected(&metadata) {
        return Err("文案位置登记目录不是可核对的普通目录。".into());
    }
    Ok(())
}

fn regular_file_or_absent(path: &Path) -> Result<(), String> {
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_file() && !redirected(&metadata) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        _ => Err("文案位置登记不是可核对的普通文件，原文件保持不变。".into()),
    }
}

fn redirected(metadata: &fs::Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        metadata.file_attributes() & 0x400 != 0 // FILE_ATTRIBUTE_REPARSE_POINT
    }
    #[cfg(not(windows))]
    {
        metadata.file_type().is_symlink()
    }
}

struct Temporary(PathBuf);

impl Drop for Temporary {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

fn write_record(path: &Path, record: &Location) -> Result<(), String> {
    let directory = path.parent().ok_or("文案位置登记缺少父目录。")?;
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|_| "当前时间无法用于保存位置登记。")?
        .as_nanos();
    let temporary = Temporary(directory.join(format!(
        ".location-{}-{stamp}-{}.tmp",
        std::process::id(),
        NEXT.fetch_add(1, Ordering::Relaxed)
    )));
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&temporary.0)
        .map_err(io_error)?;
    let encoded = serde_json::to_vec(record).map_err(|error| error.to_string())?;
    file.write_all(&encoded).map_err(io_error)?;
    file.sync_all().map_err(io_error)?;
    drop(file);
    regular_file_or_absent(path)?;
    fs::rename(&temporary.0, path).map_err(io_error)?;
    #[cfg(unix)]
    File::open(directory)
        .and_then(|file| file.sync_all())
        .map_err(io_error)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    struct TestDirectory(PathBuf);
    impl TestDirectory {
        fn new() -> Self {
            let stamp = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos();
            let path = std::env::temp_dir().join(format!(
                "bkcat-location-enumeration-{}-{stamp}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            ));
            fs::create_dir(&path).unwrap();
            Self(path.canonicalize().unwrap())
        }
    }
    impl Drop for TestDirectory {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }
    fn fixture_identity(path: &Path) -> Result<Option<String>, String> {
        match fs::read_to_string(path.join("identity")) {
            Ok(value) if value.starts_with("id-") => Ok(Some(value)),
            Ok(_) => Err("corrupt identity".into()),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(error) => Err(error.to_string()),
        }
    }
    fn register_fixture(root: &Path, parent: &Path, index: usize) -> PathBuf {
        let path = parent.join(format!("project-{index}"));
        fs::create_dir(&path).unwrap();
        let identity = format!("id-{index}");
        fs::write(path.join("identity"), &identity).unwrap();
        with_project_location(root, &identity, &path, fixture_identity, || Ok(())).unwrap();
        path
    }

    #[test]
    fn missing_registry_reads_without_creating_it() {
        let fixture = TestDirectory::new();
        let missing = fixture.0.join("missing");
        assert!(
            registered_project_locations(&missing, fixture_identity)
                .unwrap()
                .is_empty()
        );
        assert!(!missing.exists());
        assert!(
            registered_project_locations(&fixture.0, fixture_identity)
                .unwrap()
                .is_empty()
        );
        assert!(!fixture.0.join(DIRECTORY).exists());
    }

    #[test]
    fn registered_locations_are_complete_beyond_recent_capacity_and_read_only() {
        let fixture = TestDirectory::new();
        let root = fixture.0.join("workspaces");
        fs::create_dir(&root).unwrap();
        let mut expected = (0..45)
            .map(|index| register_fixture(&root, &fixture.0, index))
            .collect::<Vec<_>>();
        expected.sort();
        let before = fs::read_dir(root.join(DIRECTORY))
            .unwrap()
            .map(|entry| {
                let path = entry.unwrap().path();
                (path.clone(), fs::read(path).unwrap())
            })
            .collect::<std::collections::BTreeMap<_, _>>();
        assert_eq!(
            registered_project_locations(&root, fixture_identity).unwrap(),
            expected
        );
        let after = fs::read_dir(root.join(DIRECTORY))
            .unwrap()
            .map(|entry| {
                let path = entry.unwrap().path();
                (path.clone(), fs::read(path).unwrap())
            })
            .collect::<std::collections::BTreeMap<_, _>>();
        assert_eq!(before, after);
    }

    #[test]
    fn damaged_registration_or_manifest_is_not_an_empty_registry() {
        let fixture = TestDirectory::new();
        let root = fixture.0.join("workspaces");
        fs::create_dir(&root).unwrap();
        let path = register_fixture(&root, &fixture.0, 1);
        fs::write(path.join("identity"), "damaged").unwrap();
        assert!(registered_project_locations(&root, fixture_identity).is_err());
        fs::write(path.join("identity"), "id-1").unwrap();
        let record = root
            .join(DIRECTORY)
            .join(format!("{:x}.json", Sha256::digest(b"id-1")));
        let old = fs::read(&record).unwrap();
        fs::write(&record, b"{broken").unwrap();
        assert!(registered_project_locations(&root, fixture_identity).is_err());
        assert_eq!(fs::read(&record).unwrap(), b"{broken");
        fs::write(&record, old).unwrap();
        fs::remove_dir_all(&path).unwrap();
        assert!(
            registered_project_locations(&root, fixture_identity)
                .unwrap()
                .is_empty()
        );
    }

    #[test]
    fn a_stale_registered_path_still_checks_its_current_native_identity() {
        let fixture = TestDirectory::new();
        let root = fixture.0.join("workspaces");
        fs::create_dir(&root).unwrap();
        let path = register_fixture(&root, &fixture.0, 1);
        fs::write(path.join("identity"), "id-replacement").unwrap();
        assert_eq!(
            registered_project_locations(&root, fixture_identity).unwrap(),
            [path]
        );
        let record = root
            .join(DIRECTORY)
            .join(format!("{:x}.json", Sha256::digest(b"id-1")));
        let mut value: serde_json::Value =
            serde_json::from_slice(&fs::read(&record).unwrap()).unwrap();
        value["project_id"] = serde_json::Value::String("wrong-record-key".into());
        fs::write(&record, serde_json::to_vec(&value).unwrap()).unwrap();
        assert!(registered_project_locations(&root, fixture_identity).is_err());
    }

    #[test]
    fn explicit_release_is_not_delayed_by_another_descriptor_for_the_same_file() {
        for finish in [true, false] {
            let stamp = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos();
            let path = std::env::temp_dir().join(format!(
                "bk-cat-location-unlock-{}-{stamp}-{}",
                std::process::id(),
                NEXT.fetch_add(1, Ordering::Relaxed)
            ));
            let cleanup = Temporary(path.clone());
            let file = OpenOptions::new()
                .read(true)
                .write(true)
                .create_new(true)
                .open(&path)
                .unwrap();
            super::super::try_lock_owner_file(&file).unwrap();
            let inherited = file.try_clone().unwrap();
            let guard = LocationLock { file: Some(file) };
            if finish {
                assert_eq!(
                    guard.finish(Err::<(), _>("original document failure".into())),
                    Err("original document failure".into())
                );
            } else {
                // The guard's early-return/unwind path must release as well.
                drop(guard);
            }
            assert!(
                inherited.metadata().is_ok(),
                "the duplicate descriptor is still open"
            );
            let next = OpenOptions::new()
                .read(true)
                .write(true)
                .open(&path)
                .unwrap();
            super::super::try_lock_owner_file(&next).expect(
                "explicit unlock permits the next operation while the duplicate stays open",
            );
            super::super::unlock_owner_file(&next).unwrap();
            drop(next);
            drop(inherited);
            drop(cleanup);
        }
    }
}

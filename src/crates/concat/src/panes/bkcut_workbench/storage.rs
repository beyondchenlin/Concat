// SPDX-License-Identifier: AGPL-3.0-or-later
//! Publish a new index and a byte-exact legacy snapshot in one directory rename.
//! Pre-versioned builds only know the original file. Never fall back to it after cutover.
use super::{PersistedWorkbench, short_id};
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::{self, Write};
use std::path::Path;

const VERSION: u32 = 1;
const INDEX: &str = "workbench.json";
const BACKUP: &str = "legacy.snapshot";

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn write_new(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut file = File::create_new(path)?;
    file.write_all(bytes)?;
    file.sync_all()
}

// Hold the original index lock across recovery, transfers and cleanup too.
// Earlier schema-v1 writers already check this file before opening or saving.
pub(super) fn writer(data: &Path) -> io::Result<File> {
    let root = data.join("bkcut-workbench");
    fs::create_dir_all(&root)?;
    lock(&root)
}

pub(super) fn verify_revision(path: &Path, expected: [u8; 32]) -> io::Result<()> {
    if <[u8; 32]>::from(Sha256::digest(fs::read(path)?)) != expected {
        return Err(invalid(
            "工作台已被其他程序更改，请重新打开，未覆盖磁盘数据",
        ));
    }
    Ok(())
}

fn lock(root: &Path) -> io::Result<File> {
    let file = File::options()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .open(root.join("index.lock"))?;
    file.try_lock()
        .map_err(|_| io::Error::other("另一个窗口正在使用工作台，请关闭该窗口后重启"))?;
    Ok(file)
}

fn check(data: &PersistedWorkbench) -> io::Result<()> {
    if data.schema_version != VERSION || data.minimum_writer != VERSION {
        return Err(invalid("工作台版本不兼容，请使用匹配的版本恢复"));
    }
    Ok(())
}

pub(super) fn read_index(path: &Path) -> io::Result<(PersistedWorkbench, [u8; 32])> {
    let bytes = fs::read(path)?;
    let data = serde_json::from_slice(&bytes)?;
    check(&data)?;
    Ok((data, Sha256::digest(&bytes).into()))
}

pub(super) fn open(root: &Path, guard: &File) -> io::Result<(PersistedWorkbench, [u8; 32])> {
    let (data, rev) = open_index(root, guard)?;
    let path = root.join("index/workbench.json");
    let mut meta = super::sync_meta::Meta::load(&path)?;
    meta.reconcile(&data, rev, super::now_ms());
    let file = path.with_file_name("sync-meta.json");
    let bytes = serde_json::to_vec(&meta)?;
    if fs::read(&file).ok().as_ref() != Some(&bytes) {
        let tmp = path.with_extension(short_id("sync"));
        write_new(&tmp, &bytes)?;
        fs::rename(tmp, file)?;
    }
    Ok((data, rev))
}
fn open_index(root: &Path, mut guard: &File) -> io::Result<(PersistedWorkbench, [u8; 32])> {
    let live = root.join("index");
    // Record cutover outside the new directory too. A missing directory must
    // not make an old, now divergent, index look like a first migration.
    let activated = guard.metadata()?.len() != 0;
    if activated || live.try_exists()? {
        let restored = read_index(&live.join(INDEX))?;
        if !activated {
            guard.write_all(b"active")?;
            guard.sync_all()?;
        }
        return Ok(restored);
    }
    let source = root.join(INDEX);
    let legacy = match fs::read(&source) {
        Ok(bytes) => Some(bytes),
        Err(e) if e.kind() == io::ErrorKind::NotFound => None,
        Err(e) => return Err(e),
    };
    let mut data = if let Some(bytes) = &legacy {
        // All supported unversioned desktop writers emit these keys, even for an empty library.
        let value: serde_json::Value = serde_json::from_slice(bytes)?;
        if value.get("schema_version").is_some()
            || value.get("minimum_writer").is_some()
            || !["materials", "bgm_tracks", "copy_packs", "profiles"]
                .iter()
                .all(|k| value.get(k).is_some_and(serde_json::Value::is_array))
        {
            return Err(invalid("无法识别旧工作台格式，已停止迁移"));
        }
        serde_json::from_slice::<PersistedWorkbench>(bytes)?
    } else {
        PersistedWorkbench::default()
    };
    data.schema_version = VERSION;
    data.minimum_writer = VERSION;
    let stage = root.join(short_id("index-stage"));
    fs::create_dir(&stage)?;
    let result = (|| {
        if let Some(bytes) = &legacy {
            let backup = stage.join(BACKUP);
            write_new(&backup, bytes)?;
            if fs::read(&backup)? != *bytes {
                return Err(invalid("旧工作台快照校验失败"));
            }
        }
        let path = stage.join(INDEX);
        let encoded = serde_json::to_vec_pretty(&data)?;
        write_new(&path, &encoded)?;
        let (restored, revision) = read_index(&path)?;
        if revision != <[u8; 32]>::from(Sha256::digest(&encoded)) {
            return Err(invalid("工作台试恢复校验失败"));
        }
        // Old writers do not take the lock.
        if match &legacy {
            Some(bytes) => fs::read(&source)? != *bytes,
            None => source.try_exists()?,
        } {
            return Err(invalid("旧工作台正在更改，请关闭旧程序后重试"));
        }
        fs::rename(&stage, &live)?;
        guard.write_all(b"active")?;
        guard.sync_all()?;
        Ok((restored, revision))
    })();
    if result.is_err() {
        let _ = fs::remove_file(stage.join(INDEX));
        let _ = fs::remove_file(stage.join(BACKUP));
        let _ = fs::remove_dir(stage);
    }
    result
}

static SIDECAR: std::sync::Mutex<()> = std::sync::Mutex::new(());
#[cfg(target_os = "windows")]
pub(super) fn cache_index(path: &Path, meta: &super::sync_meta::Meta) -> io::Result<()> {
    let _guard = SIDECAR.lock().map_err(|_| invalid("sync"))?;
    let mut current = super::sync_meta::Meta::load(path)?;
    if current.workbench_sha256 == meta.workbench_sha256 && current.content != meta.content {
        current.content.clone_from(&meta.content);
        let stage = path.with_extension(short_id("cache"));
        write_new(&stage, &serde_json::to_vec(&current)?)?;
        fs::rename(stage, path.with_file_name("sync-meta.json"))?;
    }
    Ok(())
}
pub(super) fn save(
    path: &Path,
    expected: [u8; 32],
    data: &PersistedWorkbench,
    writer: Option<&File>,
    synced: Option<&super::sync_meta::Meta>,
) -> io::Result<[u8; 32]> {
    check(data)?;
    let bytes = serde_json::to_vec_pretty(data)?;
    let root = path
        .parent()
        .and_then(Path::parent)
        .ok_or_else(|| invalid("工作台路径无效"))?;
    let _guard = writer.is_none().then(|| lock(root)).transpose()?;
    let _sidecar = SIDECAR.lock().map_err(|_| invalid("sync"))?;
    verify_revision(path, expected)?;
    let revision = Sha256::digest(&bytes).into();
    let mut meta = super::sync_meta::Meta::load(path)?;
    if let Some(updated) = synced {
        if updated.workbench_sha256 != meta.workbench_sha256 {
            return Err(invalid("同步基准已变化"));
        }
        meta.devices.clone_from(&updated.devices);
        meta.clock.clone_from(&updated.clock);
    }
    meta.reconcile(data, revision, super::now_ms());
    let side = path.with_extension(short_id("sync"));
    write_new(&side, &serde_json::to_vec(&meta)?)?;
    let tmp = path.with_extension(short_id("tmp"));
    if let Err(error) = write_new(&tmp, &bytes).and_then(|_| fs::rename(&tmp, path)) {
        let _ = fs::remove_file(tmp);
        let _ = fs::remove_file(side);
        return Err(error);
    }
    // The library is committed. Never roll back its assets on a second-rename error.
    if fs::rename(&side, path.with_file_name("sync-meta.json")).is_err() {
        let _ = fs::remove_file(side);
        log::warn!("同步侧车待重新对账");
    }
    Ok(revision)
}

#[cfg(test)]
mod tests {
    use super::super::DesktopWorkbenchState as State;
    use super::*;
    use serde_json::json;

    fn fixture() -> (std::path::PathBuf, std::path::PathBuf) {
        let home = std::env::temp_dir().join(short_id("bkcut-upgrade"));
        let root = home.join("bkcut-workbench");
        fs::create_dir_all(&root).unwrap();
        (home, root)
    }

    #[test]
    fn second_process_cannot_start_recovery_or_cleanup() {
        const CHILD: &str = "BK_CUT_WORKBENCH_LEASE_CHILD";
        if let Some(dir) = std::env::var_os(CHILD) {
            let error = writer(Path::new(&dir)).expect_err("second writer");
            assert_eq!(error.kind(), io::ErrorKind::Other);
            println!("writer correctly refused");
            return;
        }
        let (home, root) = fixture();
        let lease = std::sync::Arc::new(writer(&home).unwrap());
        let active = State::load_locked(&home, lease.clone());
        active.save().unwrap();
        assert!(lock(&root).is_err());
        drop(active);
        let page = root.join("001.jpg");
        fs::write(&page, b"active transfer").unwrap();
        let child = std::process::Command::new(std::env::current_exe().unwrap())
            .env(CHILD, &home)
            .args([
                "second_process_cannot_start_recovery_or_cleanup",
                "--nocapture",
            ])
            .output()
            .unwrap();
        assert!(child.status.success());
        assert!(String::from_utf8_lossy(&child.stdout).contains("writer correctly refused"));
        assert_eq!(fs::read(page).unwrap(), b"active transfer");
        drop(lease);
        drop(writer(&home).unwrap());
        fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn upgrade_preserves_legacy_bytes_and_isolates_a_downgrade() {
        let (home, root) = fixture();
        let legacy = root.join(INDEX);
        let sample = json!({
            "bgm_tracks": [], "copy_packs": [], "profiles": [],
            "materials": [{"key":"DY-1","site_code":"DY","study_draft":"校对","album_tail":["2.jpg"]}],
            "quick_projects": [{"name":"剪辑","path":"project","pinned":true,"favorite":false}],
            "trash": [{"key":"KS-1","site_code":"KS"}],
            "catalog_cleanup":["hold"],"download_queue":["DY-1"]
        });
        let bytes = serde_json::to_vec(&sample).unwrap();
        fs::write(&legacy, &bytes).unwrap();
        let mut state = State::load(&home);
        assert!(state.load_error.is_none());
        assert_eq!(fs::read(&legacy).unwrap(), bytes);
        state.persisted.tasks.change("KS-2", "已完成", "test");
        state.save().unwrap();
        // An old build replaces the old file, unaware of the new format.
        fs::write(&legacy, b"{}").unwrap();
        let current = State::load(&home);
        assert_eq!(current.persisted.materials[0].study_draft, "校对");
        assert_eq!(current.persisted.materials[0].album_tail, ["2.jpg"]);
        assert!(current.persisted.quick_projects[0].pinned);
        assert_eq!(current.persisted.trash[0].key, "KS-1");
        assert!(current.persisted.catalog_cleanup.contains("hold"));
        assert!(current.downloads.paused);
        assert_eq!(current.downloads.pending.front().unwrap(), "DY-1");
        assert_eq!(
            serde_json::to_value(&current.persisted.tasks).unwrap()["history"][0]["phase"],
            "已完成"
        );
        assert_eq!(fs::read(root.join("index").join(BACKUP)).unwrap(), bytes);
        assert_eq!(fs::read(legacy).unwrap(), b"{}");
        fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn incompatible_missing_and_stale_indexes_never_get_replaced() {
        let (home, root) = fixture();
        let original = State::load(&home);
        let mut other = State::load(&home);
        other.persisted.last_custom_w = 1440;
        other.save().unwrap();
        assert!(original.save().is_err());
        let path = &other.store_file;
        let valid: serde_json::Value = serde_json::from_slice(&fs::read(path).unwrap()).unwrap();
        assert_eq!(valid["last_custom_w"], 1440);
        for key in ["schema_version", "minimum_writer", "unknown_field"] {
            let mut changed = valid.clone();
            changed[key] = json!(9);
            let bytes = serde_json::to_vec(&changed).unwrap();
            fs::write(path, &bytes).unwrap();
            assert!(other.save().is_err());
            let blocked = State::load(&home);
            assert!(blocked.load_error.is_some() && blocked.save().is_err());
            assert_eq!(fs::read(path).unwrap(), bytes);
        }
        fs::remove_file(path).unwrap();
        fs::write(root.join(INDEX), b"{}").unwrap();
        assert!(State::load(&home).save().is_err());
        assert!(!path.exists());
        fs::remove_file(root.join("index/sync-meta.json")).unwrap();
        fs::remove_dir(root.join("index")).unwrap();
        fs::write(
            root.join(INDEX),
            r#"{"materials":[],"bgm_tracks":[],"copy_packs":[],"profiles":[]}"#,
        )
        .unwrap();
        assert!(State::load(&home).save().is_err());
        assert!(!path.exists());
        fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn interrupted_migration_and_bad_legacy_inputs_are_not_published() {
        let (home, root) = fixture();
        fs::create_dir(root.join("index-stage-old")).unwrap();
        for bad in [
            r#"{}"#,
            r#"{"materials":[],"bgm_tracks":[],"copy_packs":[],"profiles":[],"schema_version":0}"#,
            "{",
        ] {
            fs::write(root.join(INDEX), bad).unwrap();
            assert!(State::load(&home).save().is_err());
            assert!(!root.join("index").exists());
            assert_eq!(fs::read_to_string(root.join(INDEX)).unwrap(), bad);
        }
        fs::write(
            root.join(INDEX),
            r#"{"materials":[],"bgm_tracks":[],"copy_packs":[],"profiles":[]}"#,
        )
        .unwrap();
        assert!(State::load(&home).save().is_ok());
        fs::remove_dir_all(home).unwrap();
    }
}

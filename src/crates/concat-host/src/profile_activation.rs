// SPDX-License-Identifier: AGPL-3.0-or-later
//! Select a verified imported profile on the next application launch.
//!
//! Selection is an append-only journal. A fully written, synced record is
//! published without replacement, so an interrupted switch leaves either the
//! previous selection or the new one. Rollback publishes another selection;
//! it never removes the imported data or the work made after migration.

use crate::dirs::AppDirs;
use crate::lock::ProjectLock;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::BTreeSet;
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};

const JOURNAL: &str = "profile-selection";
/// Directory containing imported profiles under the base configuration root.
pub const PROFILES: &str = "imported-profiles";
const LIMIT: u64 = 16 * 1024;
const RECEIPT: &str = ".bkcut-profile-v1.json";

/// One immutable entry in the profile selection journal.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Selection {
    /// Journal record format version.
    pub schema_version: u32,
    /// Monotonically increasing selection number.
    pub generation: u64,
    /// Selected profile, or the base directories when absent.
    pub profile: Option<String>,
    /// Selection to restore on rollback.
    pub previous_profile: Option<String>,
    /// Digest of the selected profile's import receipt.
    pub receipt_sha256: Option<String>,
}

/// An import that has never been activated. Contents are fully revalidated
/// by the migration layer before selection; this inventory is metadata only.
#[derive(Clone, Debug)]
pub struct PendingProfile {
    /// Name of the imported profile.
    pub name: String,
    /// Directory containing the imported state.
    pub root: PathBuf,
    /// Original configuration location recorded in the receipt.
    pub source_config: PathBuf,
    /// Original data location recorded in the receipt.
    pub source_data: PathBuf,
}

#[cfg(windows)]
fn pins(path: &Path) -> Result<Vec<crate::migration_copy::Pin>, String> {
    crate::migration_copy::ancestors(path).map_err(|e| e.to_string())
}
#[cfg(not(windows))]
// Only Windows pins the ancestors with open handles. Elsewhere keep the
// validated directory path under the same binding.
fn pins(path: &Path) -> Result<&Path, String> {
    plain(path, true)?;
    Ok(path)
}

fn read_checked(path: &Path, limit: u64) -> Result<Vec<u8>, String> {
    plain(path, false)?;
    #[cfg(windows)]
    let file = crate::migration_copy::open_source(path).map_err(|e| e.to_string())?;
    #[cfg(not(windows))]
    let file = fs::File::open(path).map_err(|e| e.to_string())?;
    let mut bytes = Vec::new();
    file.take(limit + 1)
        .read_to_end(&mut bytes)
        .map_err(|e| e.to_string())?;
    if bytes.len() as u64 > limit {
        return Err("oversized profile metadata".into());
    }
    Ok(bytes)
}

fn valid_name(name: &str) -> bool {
    (1..=96).contains(&name.len())
        && name
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
}

/// Reject redirected locations before reading or publishing anything.
fn plain(path: &Path, directory: bool) -> Result<(), String> {
    if !path.is_absolute() {
        return Err("profile path must be absolute".into());
    }
    let metadata = fs::symlink_metadata(path).map_err(|e| e.to_string())?;
    if directory != metadata.is_dir() || (!directory && !metadata.is_file()) {
        return Err("profile path has the wrong type".into());
    }
    for ancestor in path.ancestors().filter(|p| p.has_root()) {
        let meta = fs::symlink_metadata(ancestor).map_err(|e| e.to_string())?;
        if meta.file_type().is_symlink() {
            return Err("linked profile path is forbidden".into());
        }
        #[cfg(windows)]
        {
            use std::os::windows::fs::MetadataExt;
            if meta.file_attributes() & 0x400 != 0 {
                return Err("redirected profile path is forbidden".into());
            }
        }
    }
    Ok(())
}

fn journal(base: &AppDirs, create: bool) -> Result<Option<PathBuf>, String> {
    let path = base.config.join(JOURNAL);
    if !base.config.exists() {
        if !create {
            return Ok(None);
        }
        create_plain_directory(&base.config)?;
    }
    plain(&base.config, true)?;
    let _base_pins = pins(&base.config)?;
    if !path.exists() {
        if fs::symlink_metadata(&path).is_ok() {
            return Err("invalid profile selection directory".into());
        }
        if !create {
            return Ok(None);
        }
        match fs::create_dir(&path) {
            Ok(()) => (),
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => (),
            Err(e) => return Err(e.to_string()),
        }
    }
    plain(&path, true)?;
    Ok(Some(path))
}

fn create_plain_directory(path: &Path) -> Result<(), String> {
    if !path.is_absolute() {
        return Err("profile path must be absolute".into());
    }
    match fs::symlink_metadata(path) {
        Ok(_) => return plain(path, true),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => (),
        Err(error) => return Err(error.to_string()),
    }
    let parent = path.parent().ok_or("missing profile directory ancestor")?;
    create_plain_directory(parent)?;
    let _pins = pins(parent)?;
    match fs::create_dir(path) {
        Ok(()) => (),
        Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => (),
        Err(error) => return Err(error.to_string()),
    }
    plain(path, true)
}

fn records(path: &Path) -> Result<Vec<Selection>, String> {
    let _pins = pins(path)?;
    let mut names = Vec::new();
    for item in fs::read_dir(path).map_err(|e| e.to_string())? {
        let item = item.map_err(|e| e.to_string())?;
        let name = item
            .file_name()
            .into_string()
            .map_err(|_| "invalid selection filename")?;
        if name == crate::lock::FILE || name.starts_with(".stage-") {
            continue;
        }
        let digits = name
            .strip_prefix("activation-")
            .and_then(|s| s.strip_suffix(".json"))
            .ok_or("unexpected profile selection file")?;
        if digits.len() != 20 || !digits.bytes().all(|c| c.is_ascii_digit()) {
            return Err("invalid profile selection generation".into());
        }
        let generation = digits.parse::<u64>().map_err(|e| e.to_string())?;
        names.push((generation, item.path()));
    }
    names.sort_by_key(|x| x.0);
    let mut result: Vec<Selection> = Vec::new();
    for (generation, file) in names {
        let bytes = read_checked(&file, LIMIT)?;
        let record: Selection =
            serde_json::from_slice(&bytes).map_err(|_| "invalid profile selection record")?;
        let expected = result.last().map_or(Ok(1), |last| {
            last.generation
                .checked_add(1)
                .ok_or("profile selection generation exhausted")
        })?;
        if record.schema_version != 1
            || generation != expected
            || record.generation != generation
            || record.profile.as_deref().is_some_and(|s| !valid_name(s))
            || record
                .previous_profile
                .as_deref()
                .is_some_and(|s| !valid_name(s))
            || (record.profile.is_some() != record.receipt_sha256.is_some())
            || record
                .receipt_sha256
                .as_deref()
                .is_some_and(|s| s.len() != 64 || !s.bytes().all(|c| c.is_ascii_hexdigit()))
            || record.previous_profile != result.last().and_then(|last| last.profile.clone())
        {
            return Err("inconsistent profile selection history".into());
        }
        result.push(record);
    }
    Ok(result)
}

/// Return the latest validated selection, if a journal exists.
pub fn current(base: &AppDirs) -> Result<Option<Selection>, String> {
    let Some(path) = journal(base, false)? else {
        return Ok(None);
    };
    // Readers see only complete atomically published records. A writer's
    // uncommitted .stage file does not change the current selection.
    Ok(records(&path)?.pop())
}

/// List valid imported profiles that have never been selected.
pub fn pending(base: &AppDirs) -> Result<Vec<PendingProfile>, String> {
    let used: BTreeSet<String> = match journal(base, false)? {
        Some(path) => records(&path)?
            .into_iter()
            .filter_map(|entry| entry.profile)
            .collect(),
        None => BTreeSet::new(),
    };
    let parent = base.config.join(PROFILES);
    if !parent.exists() {
        return Ok(Vec::new());
    }
    let _pins = pins(&parent)?;
    let mut candidates = Vec::new();
    for entry in fs::read_dir(&parent).map_err(|e| e.to_string())? {
        let entry = entry.map_err(|e| e.to_string())?;
        let Some(name) = entry.file_name().to_str().map(str::to_owned) else {
            continue;
        };
        if !valid_name(&name) || used.contains(&name) {
            continue;
        }
        if profile_dirs(base, &name).is_err() {
            continue;
        }
        let bytes = read_checked(&entry.path().join(RECEIPT), 16 * 1024 * 1024)?;
        let receipt: serde_json::Value =
            serde_json::from_slice(&bytes).map_err(|_| "invalid profile receipt")?;
        let (Some(config), Some(data)) = (
            receipt["source"]["config"].as_str(),
            receipt["source"]["data"].as_str(),
        ) else {
            continue;
        };
        candidates.push(PendingProfile {
            name,
            root: entry.path(),
            source_config: PathBuf::from(config),
            source_data: PathBuf::from(data),
        });
    }
    candidates.sort_by(|a, b| a.name.cmp(&b.name));
    Ok(candidates)
}

/// Resolve the directories of a validated imported profile.
pub fn profile_dirs(base: &AppDirs, profile: &str) -> Result<AppDirs, String> {
    if !valid_name(profile) {
        return Err("invalid imported profile identity".into());
    }
    let root = base.config.join(PROFILES).join(profile);
    plain(&root, true)?;
    let _pins = pins(&root)?;
    let config = root.join("config");
    let data = root.join("data");
    plain(&config, true)?;
    plain(&data, true)?;
    receipt_digest(base, profile)?;
    Ok(AppDirs { config, data })
}

/// Resolve only an explicitly selected profile. Failure does not fall back
/// to a different writable directory and silently create a new history.
pub fn locate(base: AppDirs) -> Result<AppDirs, String> {
    match current(&base)? {
        Some(entry) if entry.profile.is_some() => {
            let profile = entry.profile.as_deref().ok_or("missing profile")?;
            if entry.receipt_sha256.as_deref() != Some(receipt_digest(&base, profile)?.as_str()) {
                return Err("selected profile receipt changed".into());
            }
            profile_dirs(&base, profile)
        }
        _ => Ok(base),
    }
}

fn receipt_digest(base: &AppDirs, profile: &str) -> Result<String, String> {
    if !valid_name(profile) {
        return Err("invalid imported profile identity".into());
    }
    let root = base.config.join(PROFILES).join(profile);
    let _pins = pins(&root)?;
    let bytes = read_checked(&root.join(RECEIPT), 16 * 1024 * 1024)?;
    let receipt: serde_json::Value =
        serde_json::from_slice(&bytes).map_err(|_| "invalid profile receipt")?;
    if receipt["schema_version"].as_u64() != Some(1)
        || receipt["session_recovery_required"].as_bool() != Some(true)
        || receipt["automation_reauthorization_required"].as_bool() != Some(true)
        || receipt["project_locations_preserved"].as_bool() != Some(true)
    {
        return Err("incomplete profile receipt".into());
    }
    Ok(format!("{:x}", Sha256::digest(&bytes)))
}

/// Safely create the installation-owned parent for new imported profiles.
pub fn prepare_parent(base: &AppDirs) -> Result<PathBuf, String> {
    journal(base, true)?;
    let _pins = pins(&base.config)?;
    let path = base.config.join(PROFILES);
    match fs::create_dir(&path) {
        Ok(()) => (),
        Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => (),
        Err(e) => return Err(e.to_string()),
    }
    plain(&path, true)?;
    Ok(path)
}

fn sync_parent(path: &Path) -> Result<(), String> {
    #[cfg(unix)]
    {
        fs::File::open(path)
            .and_then(|file| file.sync_all())
            .map_err(|e| e.to_string())?;
    }
    #[cfg(not(unix))]
    {
        let _ = path;
    }
    Ok(())
}

fn publish(base: &AppDirs, target: Option<&str>, rollback: bool) -> Result<Selection, String> {
    let path = journal(base, true)?.ok_or("missing selection directory")?;
    let mut _pins = pins(&path)?;
    let _lock = ProjectLock::acquire(&path, "profile-selection").map_err(|e| e.to_string())?;
    let history = records(&path)?;
    let existing = history.last().cloned();
    let previous = existing.as_ref().and_then(|entry| entry.profile.clone());
    let target = if rollback {
        existing
            .as_ref()
            .ok_or("no profile switch to roll back")?
            .previous_profile
            .clone()
    } else {
        target.map(str::to_owned)
    };
    if let Some(ref name) = target {
        profile_dirs(base, name)?;
        if let Some(prior) = history
            .iter()
            .rev()
            .find(|entry| entry.profile.as_deref() == Some(name))
            && prior.receipt_sha256.as_deref() != Some(receipt_digest(base, name)?.as_str())
        {
            return Err("previously activated profile receipt changed".into());
        }
    }
    if previous == target {
        return existing.ok_or_else(|| "no profile change requested".into());
    }
    let generation = existing.as_ref().map_or(Ok(1), |entry| {
        entry
            .generation
            .checked_add(1)
            .ok_or("profile selection generation exhausted")
    })?;
    let receipt_sha256 = target
        .as_deref()
        .map(|name| receipt_digest(base, name))
        .transpose()?;
    let record = Selection {
        schema_version: 1,
        generation,
        profile: target,
        previous_profile: previous,
        receipt_sha256,
    };
    let bytes = serde_json::to_vec_pretty(&record).map_err(|e| e.to_string())?;
    let mut random = [0u8; 16];
    getrandom::fill(&mut random).map_err(|e| e.to_string())?;
    let id: String = random.iter().map(|v| format!("{v:02x}")).collect();
    let staging = path.join(format!(".stage-{id}"));
    let destination = path.join(format!("activation-{generation:020}.json"));
    let mut options = OpenOptions::new();
    options.create_new(true).write(true).read(true);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        options
            .access_mode(0x80000000 | 0x40000000 | 0x00010000)
            .share_mode(1)
            .custom_flags(0x00200000);
    }
    let mut file = options.open(&staging).map_err(|e| e.to_string())?;
    let mut published = false;
    let result = (|| {
        file.write_all(&bytes)
            .and_then(|()| file.sync_all())
            .map_err(|e| e.to_string())?;
        #[cfg(windows)]
        {
            let parent = crate::migration_copy::open_directory_shared(&path, false, true)
                .map_err(|e| e.to_string())?;
            // Keep ancestors and the replacement parent pinned, while
            // releasing the earlier strict parent handle that would deny
            // the directory write access required by an atomic rename.
            _pins.retain(|pin| pin.id != parent.id);
            crate::migration_copy::publish_no_replace(&file, &parent.file, &destination)
                .map_err(|e| e.to_string())?;
        }
        #[cfg(not(windows))]
        fs::hard_link(&staging, &destination).map_err(|e| e.to_string())?;
        published = true;
        sync_parent(&path)?;
        Ok(record)
    })();
    #[cfg(windows)]
    if !published {
        let _ = crate::migration_copy::delete_owned(&file);
    }
    drop(file);
    #[cfg(not(windows))]
    {
        let _ = published;
        let _ = fs::remove_file(&staging);
    }
    result
}

/// Call only after the migration module verifies the new profile receipt.
/// The current process continues using its already opened AppDirs.
pub fn activate(base: &AppDirs, profile: &str) -> Result<Selection, String> {
    if !valid_name(profile) {
        return Err("invalid imported profile identity".into());
    }
    publish(base, Some(profile), false)
}

/// Publish a new selection restoring the previous profile.
pub fn rollback(base: &AppDirs) -> Result<Selection, String> {
    publish(base, None, true)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn fixture() -> (tempfile::TempDir, AppDirs) {
        let temp = tempfile::tempdir().unwrap();
        let base = AppDirs::under(temp.path());
        for id in ["first", "second"] {
            let root = base.config.join(PROFILES).join(id);
            fs::create_dir_all(root.join("config")).unwrap();
            fs::create_dir_all(root.join("data")).unwrap();
            fs::write(root.join(RECEIPT), serde_json::to_vec(&serde_json::json!({
                "schema_version":1,"session_recovery_required":true,
                "automation_reauthorization_required":true,"project_locations_preserved":true,
                "source":{"config":temp.path().join("legacy-config"),"data":temp.path().join("legacy-data")}
            })).unwrap()).unwrap();
        }
        (temp, base)
    }
    #[test]
    fn activation_and_rollback_keep_both_histories_and_new_work() {
        let (_temp, base) = fixture();
        assert!(current(&base).unwrap().is_none());
        assert_eq!(locate(base.clone()).unwrap().config, base.config);
        activate(&base, "first").unwrap();
        let first = locate(base.clone()).unwrap();
        fs::write(first.data.join("new-export.mp4"), b"new-work").unwrap();
        assert_eq!(activate(&base, "first").unwrap().generation, 1);
        activate(&base, "second").unwrap();
        assert_eq!(rollback(&base).unwrap().profile.as_deref(), Some("first"));
        assert_eq!(
            fs::read(first.data.join("new-export.mp4")).unwrap(),
            b"new-work"
        );
        assert!(profile_dirs(&base, "second").unwrap().data.is_dir());
    }
    #[test]
    fn first_switch_can_return_to_original_without_deleting_import() {
        let (_temp, base) = fixture();
        activate(&base, "first").unwrap();
        rollback(&base).unwrap();
        assert_eq!(locate(base.clone()).unwrap().config, base.config);
        assert!(profile_dirs(&base, "first").is_ok());
    }
    #[test]
    fn interrupted_unpublished_record_does_not_select_a_profile() {
        let (_temp, base) = fixture();
        let path = journal(&base, true).unwrap().unwrap();
        fs::write(path.join(".stage-abandoned"), b"partial").unwrap();
        assert!(current(&base).unwrap().is_none());
        activate(&base, "first").unwrap();
        assert_eq!(current(&base).unwrap().unwrap().generation, 1);
    }
    #[test]
    fn malformed_history_and_unsafe_or_missing_profiles_are_refused() {
        let (_temp, base) = fixture();
        for name in ["../first", "first/second", "C:first", "", "missing"] {
            assert!(activate(&base, name).is_err());
        }
        activate(&base, "first").unwrap();
        fs::write(
            base.config
                .join(JOURNAL)
                .join("activation-00000000000000000002.json"),
            b"{}",
        )
        .unwrap();
        assert!(locate(base.clone()).is_err());
        assert!(rollback(&base).is_err());
    }
    #[test]
    fn concurrent_selection_is_refused_by_the_existing_os_lock() {
        let (_temp, base) = fixture();
        let path = journal(&base, true).unwrap().unwrap();
        let _lock = ProjectLock::acquire(&path, "test").unwrap();
        assert!(activate(&base, "first").is_err());
        assert!(current(&base).unwrap().is_none());
    }
    #[test]
    fn changed_receipt_cannot_be_silently_selected() {
        let (_temp, base) = fixture();
        activate(&base, "first").unwrap();
        fs::write(
            base.config.join(PROFILES).join("first").join(RECEIPT),
            b"{}",
        )
        .unwrap();
        assert!(locate(base).is_err());
    }
    #[test]
    fn completed_imports_are_recoverable_after_restart_until_first_activation() {
        let (_temp, base) = fixture();
        let before = pending(&base).unwrap();
        assert_eq!(
            before
                .iter()
                .map(|entry| entry.name.as_str())
                .collect::<Vec<_>>(),
            ["first", "second"]
        );
        assert_eq!(before[0].source_config, base.config.join("legacy-config"));
        assert_eq!(before[0].source_data, base.config.join("legacy-data"));
        activate(&base, "first").unwrap();
        rollback(&base).unwrap();
        // A previously used profile has new state; it is not offered as a
        // pristine interrupted import. Rollback remains its explicit path.
        let recovered = pending(&base.clone()).unwrap();
        assert_eq!(
            recovered
                .iter()
                .map(|entry| entry.name.as_str())
                .collect::<Vec<_>>(),
            ["second"]
        );
    }
    #[cfg(windows)]
    #[test]
    fn windows_directory_junction_never_becomes_active_or_receives_metadata() {
        let (_temp, base) = fixture();
        let linked = base.config.join(PROFILES).join("linked");
        let destination = base.config.join(PROFILES).join("first");
        let command = std::process::Command::new("cmd.exe")
            .args(["/D", "/C", "mklink", "/J"])
            .arg(&linked)
            .arg(&destination)
            .output()
            .unwrap();
        assert!(
            command.status.success(),
            "{}",
            String::from_utf8_lossy(&command.stderr)
        );
        let activate_result = activate(&base, "linked");
        let linked_base = AppDirs::under(&linked.join("fresh-config"));
        let prepare_result = prepare_parent(&linked_base);
        fs::remove_dir(&linked).unwrap();
        assert!(activate_result.is_err());
        assert!(prepare_result.is_err());
        assert!(!destination.join("fresh-config").exists());
        assert!(current(&base).unwrap().is_none());
    }
    #[cfg(unix)]
    #[test]
    fn redirected_profile_never_becomes_active() {
        let (_temp, base) = fixture();
        std::os::unix::fs::symlink(
            base.config.join(PROFILES).join("first"),
            base.config.join(PROFILES).join("linked"),
        )
        .unwrap();
        assert!(activate(&base, "linked").is_err());
        assert!(current(&base).unwrap().is_none());
    }
}

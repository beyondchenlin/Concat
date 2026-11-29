// SPDX-License-Identifier: AGPL-3.0-or-later
//! Explicit current-format Android profile snapshots and imports.
//!
//! A caller must quiesce its engine and pass app-owned canonical paths. Export
//! reads only selected public profile files; import accepts this exact snapshot
//! protocol after its manifest, current schemas, rows and references verify.
//! Neither call activates directories, resumes work, reads system credentials,
//! imports external projects, or obtains a document-provider grant. A successful
//! import returns separate config/data directories for a future startup adapter.
//! All failures retain their private stage and every pre-existing destination.

use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
#[cfg(windows)]
use std::path::Prefix;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

use rusqlite::{Connection, OpenFlags};
use serde::{Deserialize, Serialize};
use serde_json::Value;
#[cfg(test)]
use serde_json::json;
use sha2::{Digest, Sha256};

mod current_format;
mod mobile_preferences;
#[path = "profile_transfer/io.rs"]
mod transfer_io;
pub use mobile_preferences::MobilePreferences;
use transfer_io::{Guard, ObjectId};

const PROTOCOL: &str = "bkcut-android-profile-transfer";
const PLATFORM: &str = if cfg!(target_os = "android") {
    "android"
} else {
    "synthetic-host"
};

#[derive(Clone, Copy, Debug, Serialize, Deserialize, Eq, PartialEq)]
#[serde(rename_all = "snake_case")]
pub enum TransferPurpose {
    Snapshot,
    Imported,
}

// A conventional SQLite POSIX lock belongs to its process: closing ANY fd for
// that inode releases the process's locks. Therefore even a failed OFD lock
// attempt must not open/close a source file while a native connection lives.
// The Core lease is retained by in-flight operation permits; the ScriptStore
// lease outlives its connection. Transfer takes the exclusive side before any
// source open. All stage-only SQLite validation occurs under that same lease.
#[derive(Default)]
struct Activity {
    runtime: usize,
    offline: bool,
}
static ACTIVITY: std::sync::Mutex<Activity> = std::sync::Mutex::new(Activity {
    runtime: 0,
    offline: false,
});
pub(crate) struct RuntimeLease;
impl RuntimeLease {
    pub(crate) fn acquire() -> std::result::Result<Self, ()> {
        let mut state = ACTIVITY.lock().map_err(|_| ())?;
        if state.offline {
            return Err(());
        }
        state.runtime = state.runtime.checked_add(1).ok_or(())?;
        Ok(Self)
    }
}
impl Drop for RuntimeLease {
    fn drop(&mut self) {
        let mut state = ACTIVITY.lock().unwrap_or_else(|p| p.into_inner());
        state.runtime = state.runtime.saturating_sub(1);
    }
}
pub(crate) struct OfflineLease {
    _private: (),
}
impl OfflineLease {
    fn acquire() -> Result<Self> {
        let mut state = ACTIVITY.lock().map_err(|_| err(Failure::Io))?;
        if state.offline || state.runtime != 0 {
            return Err(err(Failure::SourceBusy));
        }
        state.offline = true;
        Ok(Self { _private: () })
    }
}
impl Drop for OfflineLease {
    fn drop(&mut self) {
        ACTIVITY.lock().unwrap_or_else(|p| p.into_inner()).offline = false;
    }
}

const FORMAT: u32 = 1;
pub const RECEIPT: &str = ".bkcut-android-transfer-v1.json";
const MAX_JSON: u64 = 16 * 1024 * 1024;
const MAX_FILES: usize = 100_000;
const SESSION: &str = "bk-cat/agent-session";
const SCRIPTS: &str = "bk-cat/script-workspaces";
const CHANNELS: &str = "bk-cat/model-settings";
const PI: &str = "pi-session.sqlite3";
const BINDINGS: &str = "native-conversations.sqlite3";
const OPERATIONS: &str = "native-operations.sqlite3";
const SCRIPT_DB: &str = "script-versions.sqlite3";

/// Explicitly selected, existing old app directories, not a discovered home.
#[derive(Clone, Debug, Serialize, Deserialize, Eq, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct ProfileSource {
    pub config: PathBuf,
    pub data: PathBuf,
}

/// A new sibling profile. Existing profiles are never merged or overwritten.
#[derive(Clone, Debug, Serialize, Deserialize, Eq, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct ProfilePlan {
    pub source: ProfileSource,
    pub destination_parent: PathBuf,
    pub destination_name: String,
    pub include_session_history: bool,
    pub include_models: bool,
    pub mobile_ui: MobilePreferences,
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, Eq, PartialEq)]
pub enum Failure {
    InvalidPlan,
    SourceBusy,
    SourceChanged,
    InvalidSettings,
    InvalidConnections,
    InvalidSession,
    InconsistentReferences,
    UnsupportedSchema,
    DestinationExists,
    LinkedOrUnsupported,
    Cancelled,
    Io,
    PlatformUnsupported,
}

/// Messages contain no file contents, database rows or secret values.
#[derive(Debug)]
pub struct MigrationError {
    pub kind: Failure,
    pub cleanup_required: Option<PathBuf>,
    pub operation: &'static str,
    pub os_error: Option<i32>,
}
impl std::fmt::Display for MigrationError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self.kind {
            Failure::SourceBusy => "旧资料正在使用，请关闭旧软件后重试。",
            Failure::SourceChanged => "旧资料已发生变化，本次迁移未发布，请重新检查。",
            Failure::InvalidSettings => "旧设置格式无效，原设置保持不变。",
            Failure::InvalidConnections => "模型连接配置无效，原连接和凭据保持不变。",
            Failure::InvalidSession | Failure::UnsupportedSchema => {
                "旧会话数据库格式不兼容或已损坏，本次迁移未发布。"
            }
            Failure::InconsistentReferences => "旧会话、文案或工程关联不一致，本次迁移未发布。",
            Failure::DestinationExists => "目标资料已存在或已改变，不会覆盖。",
            Failure::LinkedOrUnsupported => {
                "资料包含链接、重解析点或不支持的路径，本次迁移已拒绝。"
            }
            Failure::Cancelled => "迁移已取消，旧资料保持不变。",
            Failure::InvalidPlan => "请选择有效的旧资料目录和独立的新资料位置。",
            Failure::PlatformUnsupported => {
                "当前系统未提供所需文件锁或原子发布能力，资料保持不变。"
            }
            Failure::Io => "迁移读写未完成，旧资料和现有目标保持不变。",
        })
    }
}
impl std::error::Error for MigrationError {}
type Result<T> = std::result::Result<T, MigrationError>;
fn err(kind: Failure) -> MigrationError {
    MigrationError {
        kind,
        cleanup_required: None,
        operation: "migration",
        os_error: None,
    }
}
fn io(error: std::io::Error) -> MigrationError {
    MigrationError {
        os_error: error.raw_os_error(),
        ..err(Failure::Io)
    }
}
fn context<T>(result: Result<T>, operation: &'static str) -> Result<T> {
    result.map_err(|mut error| {
        error.operation = operation;
        error
    })
}
fn db(_: rusqlite::Error) -> MigrationError {
    err(Failure::InvalidSession)
}
fn check_cancel(cancel: &AtomicBool) -> Result<()> {
    if cancel.load(Ordering::Acquire) {
        Err(err(Failure::Cancelled))
    } else {
        Ok(())
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, Eq, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct ProfileFile {
    pub path: String,
    pub bytes: u64,
    pub sha256: String,
}

/// The historic scope remains stable. This record grants no network authority.
#[derive(Clone, Debug, Serialize, Deserialize, Eq, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct CredentialReference {
    pub channel_id: String,
    pub scope_key: String,
}

#[derive(Clone, Debug, Serialize, Deserialize, Eq, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct ProfileReceipt {
    pub protocol: String,
    pub source_platform: String,
    pub purpose: TransferPurpose,
    pub origin_snapshot_sha256: Option<String>,
    pub mobile_ui: MobilePreferences,
    pub credentials_require_reauthorization: bool,
    pub external_projects_copied: bool,
    pub activation_performed: bool,
    pub schema_version: u32,
    pub source: ProfileSource,
    pub source_revision: String,
    pub include_session_history: bool,
    pub include_models: bool,
    pub files: Vec<ProfileFile>,
    pub directories: Vec<String>,
    pub omitted_setting_keys: Vec<String>,
    pub credentials: Vec<CredentialReference>,
    pub project_paths: Vec<String>,
    pub session_recovery_required: bool,
    pub automation_reauthorization_required: bool,
    pub project_locations_preserved: bool,
    pub invalidated_recovery_reviews: u64,
}

#[derive(Clone, Debug)]
pub struct ProfileOutcome {
    pub root: PathBuf,
    pub config: PathBuf,
    pub data: PathBuf,
    pub already_imported: bool,
    pub receipt: ProfileReceipt,
}

fn component(value: &str) -> Result<()> {
    if value.is_empty()
        || value == "."
        || value == ".."
        || value
            .chars()
            .any(|c| c.is_control() || c == '/' || c == '\\')
    {
        return Err(err(Failure::LinkedOrUnsupported));
    }
    #[cfg(windows)]
    windows_component(value)?;
    Ok(())
}
#[cfg(windows)]
fn windows_component(value: &str) -> Result<()> {
    let upper = value.split('.').next().unwrap_or("").to_ascii_uppercase();
    if value.is_empty()
        || value == "."
        || value == ".."
        || value.ends_with(['.', ' '])
        || value.chars().any(|c| c < ' ' || "\\/:*?\"<>|".contains(c))
        || matches!(
            upper.as_str(),
            "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$"
        )
        || upper
            .strip_prefix("COM")
            .or_else(|| upper.strip_prefix("LPT"))
            .is_some_and(|suffix| {
                matches!(
                    suffix,
                    "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"
                )
            })
    {
        return Err(err(Failure::LinkedOrUnsupported));
    }
    Ok(())
}
fn absolute(path: &Path) -> Result<()> {
    let mut components = path.components();
    #[cfg(windows)]
    {
        if !matches!((components.next(), components.next()), (Some(Component::Prefix(prefix)), Some(Component::RootDir))
            if matches!(prefix.kind(), Prefix::Disk(_) | Prefix::VerbatimDisk(_)))
        {
            return Err(err(Failure::InvalidPlan));
        }
    }
    #[cfg(not(windows))]
    {
        if !matches!(components.next(), Some(Component::RootDir)) {
            return Err(err(Failure::InvalidPlan));
        }
        // Path::components normalizes interior '.', so reject those bytes too.
        if path
            .to_str()
            .is_none_or(|p| p.split('/').any(|part| part == "." || part == ".."))
        {
            return Err(err(Failure::InvalidPlan));
        }
    }
    for part in components {
        match part {
            Component::Normal(value) => {
                component(value.to_str().ok_or_else(|| err(Failure::InvalidPlan))?)?
            }
            _ => return Err(err(Failure::InvalidPlan)),
        }
    }
    Ok(())
}
fn relative(path: &str) -> Result<PathBuf> {
    let p = PathBuf::from(path);
    if p.as_os_str().is_empty() || p.components().any(|c| !matches!(c, Component::Normal(_))) {
        return Err(err(Failure::InvalidPlan));
    }
    for p in p.components() {
        component(
            p.as_os_str()
                .to_str()
                .ok_or_else(|| err(Failure::InvalidPlan))?,
        )?;
    }
    Ok(p)
}

struct SourceFile {
    guard: Guard,
    target: PathBuf,
    sha256: String,
    bytes: u64,
}
struct SourceSnapshot {
    guards: Vec<Guard>,
    directories: Vec<(PathBuf, BTreeSet<String>)>,
    target_directories: BTreeSet<PathBuf>,
    selected_roots: Vec<(PathBuf, bool)>,
    files: Vec<SourceFile>,
    revision: String,
}
fn membership(path: &Path) -> Result<BTreeSet<String>> {
    fs::read_dir(path)
        .map_err(io)?
        .map(|item| {
            let name = item
                .map_err(io)?
                .file_name()
                .into_string()
                .map_err(|_| err(Failure::LinkedOrUnsupported))?;
            component(&name)?;
            Ok(name)
        })
        .collect()
}
fn hash(file: &mut File, cancel: &AtomicBool) -> Result<String> {
    file.seek(SeekFrom::Start(0)).map_err(io)?;
    let mut digest = Sha256::new();
    let mut bytes = [0; 64 * 1024];
    loop {
        check_cancel(cancel)?;
        let count = file.read(&mut bytes).map_err(io)?;
        if count == 0 {
            break;
        }
        digest.update(&bytes[..count]);
    }
    Ok(format!("{:x}", digest.finalize()))
}
fn read_json(file: &mut File) -> Result<Value> {
    let length = file.metadata().map_err(io)?.len();
    if length > MAX_JSON || length == 0 {
        return Err(err(Failure::InvalidSettings));
    }
    file.seek(SeekFrom::Start(0)).map_err(io)?;
    let mut data = Vec::new();
    file.take(MAX_JSON + 1).read_to_end(&mut data).map_err(io)?;
    if data.len() as u64 != length {
        return Err(err(Failure::SourceChanged));
    }
    serde_json::from_slice(&data).map_err(|_| err(Failure::InvalidSettings))
}

impl SourceSnapshot {
    fn read(plan: &ProfilePlan, cancel: &AtomicBool) -> Result<Self> {
        let mut snapshot = Self {
            guards: Vec::new(),
            directories: Vec::new(),
            target_directories: BTreeSet::new(),
            selected_roots: Vec::new(),
            files: Vec::new(),
            revision: String::new(),
        };
        for root in [&plan.source.config, &plan.source.data] {
            absolute(root)?;
            for parent in root.ancestors().collect::<Vec<_>>().into_iter().rev() {
                snapshot.guards.push(Guard::ancestor(parent)?);
            }
        }
        for path in [
            "settings.json",
            "recents.json",
            "templates",
            "effects",
            CHANNELS,
        ] {
            snapshot.add_optional(
                &plan.source.config.join(path),
                &Path::new("config").join(path),
                cancel,
                0,
            )?;
        }
        for path in ["audio", "voices", "sounds", "cards", "titles"] {
            snapshot.add_optional(
                &plan.source.data.join(path),
                &Path::new("data").join(path),
                cancel,
                0,
            )?;
        }
        if plan.include_models {
            for path in ["cutout-models", "whisper-models", "tts-models"] {
                let newer = plan.source.data.join(path);
                let older = plan.source.config.join(path);
                let source = if newer.try_exists().map_err(io)? {
                    newer
                } else {
                    snapshot.selected_roots.push((newer, false));
                    older
                };
                snapshot.add_optional(&source, &Path::new("data").join(path), cancel, 0)?;
            }
        }
        if plan.include_session_history {
            snapshot.add_optional(
                &plan.source.data.join(SESSION),
                &Path::new("data").join(SESSION),
                cancel,
                0,
            )?;
            snapshot.add_optional(
                &plan.source.data.join(SCRIPTS),
                &Path::new("data").join(SCRIPTS),
                cancel,
                0,
            )?;
        }
        plan.mobile_ui.validate()?;
        snapshot.files.sort_by(|a, b| a.target.cmp(&b.target));
        let mut revision = Sha256::new();
        revision.update(
            serde_json::to_vec(&plan.mobile_ui).map_err(|_| err(Failure::InvalidSettings))?,
        );
        for directory in &snapshot.target_directories {
            revision.update(b"directory\0");
            revision.update(directory.to_string_lossy().replace('\\', "/").as_bytes());
            revision.update([0]);
        }
        for entry in &snapshot.files {
            // Only a digest is retained. Source settings bytes, including a
            // legacy automation token, never enter a receipt or ordinary copy.
            revision.update(entry.target.to_string_lossy().as_bytes());
            revision.update([0]);
            revision.update(entry.sha256.as_bytes());
        }
        revision.update([
            u8::from(plan.include_models),
            u8::from(plan.include_session_history),
        ]);
        snapshot.revision = format!("{:x}", revision.finalize());
        Ok(snapshot)
    }
    fn add_optional(
        &mut self,
        source: &Path,
        target: &Path,
        cancel: &AtomicBool,
        depth: usize,
    ) -> Result<()> {
        check_cancel(cancel)?;
        if depth > 32 || self.files.len() + self.directories.len() > MAX_FILES {
            return Err(err(Failure::InvalidPlan));
        }
        let meta = match fs::symlink_metadata(source) {
            Ok(v) => v,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                if depth == 0 {
                    self.selected_roots.push((source.to_owned(), false));
                }
                return Ok(());
            }
            Err(e) => return Err(io(e)),
        };
        if depth == 0 {
            self.selected_roots.push((source.to_owned(), true));
        }
        if meta.is_dir() {
            if target == Path::new("config/bk-cat/model-settings/catalogues") {
                // Cached catalogue replies expire and are safely re-fetched
                // by an explicit user request; they are not connection state.
                return Ok(());
            }
            let guard = Guard::directory(source, false)?;
            let entries = membership(source)?;
            self.guards.push(guard);
            self.directories.push((source.to_owned(), entries.clone()));
            self.target_directories.insert(target.to_owned());
            for name in entries {
                let next = target.join(&name);
                // Lock/journal files are pinned for quiescence but never copied.
                // Only known session and channel files are admitted below.
                self.add_optional(&source.join(name), &next, cancel, depth + 1)?;
            }
        } else {
            let mut guard = Guard::file(source)?;
            if operational_file(target) {
                self.guards.push(guard);
                return Ok(());
            }
            selected_path(target)?;
            let bytes = guard.file.metadata().map_err(io)?.len();
            let sha256 = hash(&mut guard.file, cancel)?;
            self.files.push(SourceFile {
                guard,
                target: target.to_owned(),
                sha256,
                bytes,
            });
        }
        Ok(())
    }
    fn unchanged(&mut self, cancel: &AtomicBool) -> Result<()> {
        for guard in &self.guards {
            guard.same()?;
        }
        for (path, existed) in &self.selected_roots {
            let exists = match fs::symlink_metadata(path) {
                Ok(_) => true,
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => false,
                Err(e) => return Err(io(e)),
            };
            if exists != *existed {
                return Err(err(Failure::SourceChanged));
            }
        }
        for (path, names) in &self.directories {
            if &membership(path)? != names {
                return Err(err(Failure::SourceChanged));
            }
        }
        for entry in &mut self.files {
            entry.guard.same()?;
            if hash(&mut entry.guard.file, cancel)? != entry.sha256 {
                return Err(err(Failure::SourceChanged));
            }
        }
        Ok(())
    }
}

fn operational_file(path: &Path) -> bool {
    let name = path.file_name().and_then(|s| s.to_str()).unwrap_or("");
    name.ends_with(".lock") || name == ".bk-cat-agent-owner.lock"
}
fn selected_path(path: &Path) -> Result<()> {
    let normalized = path.to_string_lossy().replace('\\', "/");
    let last = path
        .file_name()
        .and_then(|s| s.to_str())
        .ok_or_else(|| err(Failure::InvalidPlan))?;
    if normalized.starts_with("config/bk-cat/model-settings/") {
        if normalized != "config/bk-cat/model-settings/model-channels.json" {
            return Err(err(Failure::InvalidConnections));
        }
    } else if normalized.starts_with("data/bk-cat/agent-session/") {
        let rel = normalized
            .strip_prefix("data/bk-cat/agent-session/")
            .expect("prefix");
        let database = [PI, BINDINGS, OPERATIONS].iter().any(|db| {
            rel == *db
                || ["-wal", "-shm"]
                    .iter()
                    .any(|suffix| rel == format!("{db}{suffix}"))
        });
        let snapshot = rel
            .strip_prefix("native-task-snapshots-v1/")
            .is_some_and(|name| {
                name.len() == 69
                    && name.ends_with(".json")
                    && name[..64].bytes().all(|b| b.is_ascii_hexdigit())
            });
        if !database && !snapshot {
            return Err(err(Failure::InvalidSession));
        }
    } else if normalized.starts_with("data/bk-cat/script-workspaces/") {
        let rel = normalized
            .strip_prefix("data/bk-cat/script-workspaces/")
            .expect("prefix");
        if rel != SCRIPT_DB
            && rel != format!("{SCRIPT_DB}-wal")
            && rel != format!("{SCRIPT_DB}-shm")
            && !rel.strip_prefix("project-locations/").is_some_and(|name| {
                name.len() == 69
                    && name.ends_with(".json")
                    && name[..64].bytes().all(|b| b.is_ascii_hexdigit())
            })
        {
            return Err(err(Failure::InvalidSession));
        }
    } else if last.ends_with("-journal")
        || matches!(last, "credentials" | "tokens" | "token" | "automation.json")
    {
        return Err(err(Failure::LinkedOrUnsupported));
    }
    Ok(())
}

struct Owned {
    path: PathBuf,
    id: ObjectId,
    directory: bool,
    guard: Option<Guard>,
}
struct Stage {
    root: PathBuf,
    guard: Guard,
    owned: Vec<Owned>,
    published: bool,
}
impl Stage {
    fn create(parent: &Path, parent_guard: &Guard) -> Result<Self> {
        for _ in 0..8 {
            let mut random = [0u8; 16];
            getrandom::fill(&mut random).map_err(|_| err(Failure::Io))?;
            let name = format!(
                ".bkcut-profile-{}",
                random
                    .iter()
                    .map(|b| format!("{b:02x}"))
                    .collect::<String>()
            );
            let root = parent.join(&name);
            match Guard::create_directory(parent_guard, &name, &root, true) {
                Ok(guard) => {
                    return Ok(Self {
                        root,
                        guard,
                        owned: Vec::new(),
                        published: false,
                    });
                }
                Err(error) if error.kind == Failure::DestinationExists => continue,
                Err(error) => return Err(error),
            }
        }
        Err(err(Failure::Io))
    }
    fn parents(&mut self, relative: &Path) -> Result<()> {
        let mut current = PathBuf::new();
        for part in relative.components() {
            current.push(part.as_os_str());
            if let Some(entry) = self
                .owned
                .iter()
                .find(|entry| entry.directory && entry.path == current)
            {
                entry
                    .guard
                    .as_ref()
                    .ok_or_else(|| err(Failure::Io))?
                    .same()?;
                continue;
            }
            let parent = current.parent().unwrap_or(Path::new(""));
            let parent_guard = if parent.as_os_str().is_empty() {
                &self.guard
            } else {
                self.owned
                    .iter()
                    .find(|entry| entry.directory && entry.path == parent)
                    .and_then(|entry| entry.guard.as_ref())
                    .ok_or_else(|| err(Failure::Io))?
            };
            let name = part
                .as_os_str()
                .to_str()
                .ok_or_else(|| err(Failure::InvalidPlan))?;
            let guard =
                Guard::create_directory(parent_guard, name, &self.root.join(&current), false)?;
            self.owned.push(Owned {
                path: current.clone(),
                id: guard.id,
                directory: true,
                guard: Some(guard),
            });
        }
        Ok(())
    }
    fn output(&mut self, relative: &Path) -> Result<File> {
        if let Some(parent) = relative.parent() {
            self.parents(parent)?;
        }
        let file = transfer_io::create_file(&self.root.join(relative))?;
        let guard = Guard::mutable_file(&self.root.join(relative))?;
        let id = transfer_io::identity(&file)?;
        if guard.id != id {
            return Err(err(Failure::SourceChanged));
        }
        self.owned.push(Owned {
            path: relative.to_owned(),
            id,
            directory: false,
            guard: Some(guard),
        });
        Ok(file)
    }
    fn write(&mut self, path: &str, bytes: &[u8]) -> Result<()> {
        let path = relative(path)?;
        let mut file = self.output(&path)?;
        file.write_all(bytes).map_err(io)?;
        file.sync_all().map_err(io)?;
        drop(file);
        self.seal(&path)
    }
    fn seal(&mut self, path: &Path) -> Result<()> {
        let entry = self
            .owned
            .iter_mut()
            .find(|entry| !entry.directory && entry.path == path)
            .ok_or_else(|| err(Failure::Io))?;
        let guard = Guard::file(&self.root.join(path))?;
        if guard.id != entry.id {
            return Err(err(Failure::SourceChanged));
        }
        entry.guard = Some(guard);
        Ok(())
    }
    fn release_database_sidecars(&mut self) {
        for entry in &mut self.owned {
            if mutable_database(&entry.path)
                && entry
                    .path
                    .file_name()
                    .and_then(|n| n.to_str())
                    .is_some_and(|n| n.ends_with("-wal") || n.ends_with("-shm"))
            {
                entry.guard.take();
            }
        }
    }
    fn seal_databases(&mut self) -> Result<()> {
        let files = self
            .owned
            .iter()
            .filter(|entry| {
                !entry.directory
                    && mutable_database(&entry.path)
                    && self.root.join(&entry.path).exists()
            })
            .map(|entry| entry.path.clone())
            .collect::<Vec<_>>();
        for path in files {
            self.seal(&path)?;
        }
        Ok(())
    }
    fn close_children(&mut self) {
        for entry in &mut self.owned {
            entry.guard.take();
        }
    }
    fn cleanup(&mut self) -> bool {
        self.close_children();
        false
    }
}

fn mutable_database(path: &Path) -> bool {
    let path = path.to_string_lossy().replace('\\', "/");
    [
        format!("data/{SESSION}/{PI}"),
        format!("data/{SESSION}/{BINDINGS}"),
        format!("data/{SESSION}/{OPERATIONS}"),
        format!("data/{SCRIPTS}/{SCRIPT_DB}"),
    ]
    .iter()
    .any(|database| {
        path == *database || path == format!("{database}-wal") || path == format!("{database}-shm")
    })
}

fn settings(value: Value) -> Result<(Value, Vec<String>)> {
    mobile_preferences::project(value)
}

fn open_db(path: &Path, writable: bool) -> Result<Connection> {
    let flags = if writable {
        OpenFlags::SQLITE_OPEN_READ_WRITE
    } else {
        OpenFlags::SQLITE_OPEN_READ_ONLY
    };
    let connection = transfer_io::open_database(
        path,
        flags | OpenFlags::SQLITE_OPEN_NOFOLLOW | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .map_err(db)?;
    connection
        .busy_timeout(std::time::Duration::ZERO)
        .map_err(db)?;
    connection
        .pragma_update(None, "trusted_schema", false)
        .map_err(db)?;
    connection
        .set_db_config(rusqlite::config::DbConfig::SQLITE_DBCONFIG_DEFENSIVE, true)
        .map_err(db)?;
    Ok(connection)
}
fn consolidate_database(path: &Path) -> Result<()> {
    if !path.exists() {
        for suffix in ["-wal", "-shm"] {
            if path
                .with_file_name(format!(
                    "{}{suffix}",
                    path.file_name().unwrap().to_string_lossy()
                ))
                .exists()
            {
                return Err(err(Failure::InvalidSession));
            }
        }
        return Ok(());
    }
    let connection = open_db(path, true)?;
    let integrity: String = connection
        .pragma_query_value(None, "integrity_check", |row| row.get(0))
        .map_err(db)?;
    if integrity != "ok" {
        return Err(err(Failure::InvalidSession));
    }
    let foreign: Option<String> = connection
        .prepare("PRAGMA foreign_key_check")
        .map_err(db)?
        .query_map([], |row| row.get(0))
        .map_err(db)?
        .next()
        .transpose()
        .map_err(db)?;
    if foreign.is_some() {
        return Err(err(Failure::InconsistentReferences));
    }
    let (busy, log, done): (i64, i64, i64) = connection
        .query_row("PRAGMA wal_checkpoint(TRUNCATE)", [], |row| {
            Ok((row.get(0)?, row.get(1)?, row.get(2)?))
        })
        .map_err(db)?;
    if busy != 0 || log != done {
        return Err(err(Failure::InvalidSession));
    }
    let journal: String = connection
        .query_row("PRAGMA journal_mode=DELETE", [], |row| row.get(0))
        .map_err(db)?;
    if journal != "delete" {
        return Err(err(Failure::InvalidSession));
    }
    connection
        .close()
        .map_err(|_| err(Failure::InvalidSession))?;
    OpenOptions::new()
        .write(true)
        .open(path)
        .map_err(io)?
        .sync_all()
        .map_err(io)
}

fn invalidate_recovery_reviews(root: &Path) -> Result<u64> {
    let path = root.join("data").join(SESSION).join(OPERATIONS);
    if !path.exists() {
        return Ok(0);
    }
    let connection = open_db(&path, true)?;
    let exists:bool=connection.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE type='table' AND name='operation_reviews')",[],|row|row.get(0)).map_err(db)?;
    let count = if exists {
        connection
            .execute("DELETE FROM operation_reviews", [])
            .map_err(db)? as u64
    } else {
        0
    };
    connection
        .close()
        .map_err(|_| err(Failure::InvalidSession))?;
    OpenOptions::new()
        .write(true)
        .open(path)
        .map_err(io)?
        .sync_all()
        .map_err(io)?;
    Ok(count)
}

fn ensure_no_recovery_reviews(root: &Path) -> Result<()> {
    let path = root.join("data").join(SESSION).join(OPERATIONS);
    if !path.exists() {
        return Ok(());
    }
    let connection = open_db(&path, false)?;
    let exists:bool=connection.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE type='table' AND name='operation_reviews')",[],|row|row.get(0)).map_err(db)?;
    if exists {
        let count: i64 = connection
            .query_row("SELECT count(*) FROM operation_reviews", [], |row| {
                row.get(0)
            })
            .map_err(db)?;
        if count != 0 {
            return Err(err(Failure::InconsistentReferences));
        }
    }
    Ok(())
}

fn validate_profile(
    root: &Path,
    offline: &OfflineLease,
) -> Result<(Vec<CredentialReference>, Vec<String>)> {
    let config = root.join("config");
    let data = root.join("data");
    if config.join("settings.json").exists() {
        let mut file = Guard::file(&config.join("settings.json"))?;
        let preferences = read_json(&mut file.file)?;
        let (sanitized, _) = settings(preferences.clone())?;
        if sanitized != preferences {
            return Err(err(Failure::InvalidSettings));
        }
    }
    let channels_path = config
        .join(CHANNELS)
        .join(crate::configuration::CONFIGURATION_FILE);
    if channels_path.exists() {
        let mut file = Guard::file(&channels_path)?;
        if read_json(&mut file.file)?["schema_version"].as_u64()
            != Some(crate::configuration::CONFIGURATION_SCHEMA as u64)
        {
            return Err(err(Failure::UnsupportedSchema));
        }
    }
    let channels = crate::configuration::ConfigurationStore::new(config.join(CHANNELS))
        .load()
        .map_err(|_| err(Failure::InvalidConnections))?;
    let mut credentials = Vec::new();
    for channel in channels.channels() {
        let scope = crate::credentials::CredentialScope::new(
            channel.id.as_str(),
            &channel
                .service_origin()
                .map_err(|_| err(Failure::InvalidConnections))?,
        )
        .map_err(|_| err(Failure::InvalidConnections))?;
        credentials.push(CredentialReference {
            channel_id: channel.id.as_str().into(),
            scope_key: scope.key_id().to_owned(),
        });
    }
    let mut projects = BTreeSet::new();
    let recents = config.join("recents.json");
    if recents.exists() {
        let value = read_json(&mut File::open(recents).map_err(io)?)?;
        for entry in value
            .as_array()
            .ok_or_else(|| err(Failure::InvalidSettings))?
        {
            let path = entry["path"]
                .as_str()
                .ok_or_else(|| err(Failure::InvalidSettings))?;
            absolute(Path::new(path))?;
            projects.insert(path.to_owned());
        }
    }
    let session = data.join(SESSION);
    let scripts = data.join(SCRIPTS);
    let session = if session.exists() {
        session.canonicalize().map_err(io)?
    } else {
        session
    };
    if session.join(PI).exists() {
        let inspection = crate::sqlite::inspect_migration_snapshot(&session)
            .map_err(|_| err(Failure::InvalidSession))?;
        if !inspection.compatible {
            return Err(err(Failure::UnsupportedSchema));
        }
    }
    if session.join(BINDINGS).exists() {
        crate::conversations::inspect_migration_snapshot(&session)
            .map_err(|_| err(Failure::InvalidSession))?;
    }
    if session.join(OPERATIONS).exists() {
        crate::operations::inspect_migration_snapshot(&session)
            .map_err(|_| err(Failure::InvalidSession))?;
    }
    if scripts.join(SCRIPT_DB).exists() {
        crate::scripts::ScriptStore::inspect_transfer_snapshot(&scripts, offline)
            .map_err(|_| err(Failure::InvalidSession))?;
    }
    validate_relationships(&session, &scripts, &channels, &mut projects)?;
    Ok((credentials, projects.into_iter().collect()))
}

fn validate_relationships(
    session: &Path,
    scripts: &Path,
    channels: &crate::configuration::ConfigurationSnapshot,
    projects: &mut BTreeSet<String>,
) -> Result<()> {
    let pi = if session.join(PI).exists() {
        Some(open_db(&session.join(PI), false)?)
    } else {
        None
    };
    let mut bindings = BTreeMap::<u64, String>::new();
    if session.join(BINDINGS).exists() {
        let connection = open_db(&session.join(BINDINGS), false)?;
        let mut stmt = connection
            .prepare("SELECT conversation_id,project_id FROM conversation_bindings")
            .map_err(db)?;
        let mut rows = stmt.query([]).map_err(db)?;
        while let Some(row) = rows.next().map_err(db)? {
            let id: i64 = row.get(0).map_err(db)?;
            let project: String = row.get(1).map_err(db)?;
            if !(0..=9_007_199_254_740_991).contains(&id) {
                return Err(err(Failure::InconsistentReferences));
            }
            let exists: bool = pi
                .as_ref()
                .ok_or_else(|| err(Failure::InconsistentReferences))?
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM conversations WHERE id=?1)",
                    [id],
                    |row| row.get(0),
                )
                .map_err(db)?;
            if !exists {
                return Err(err(Failure::InconsistentReferences));
            }
            bindings.insert(id as u64, project);
        }
    }
    let snapshots = session.join("native-task-snapshots-v1");
    if snapshots.exists() {
        for path in fs::read_dir(snapshots).map_err(io)? {
            let path = path.map_err(io)?.path();
            let value = read_json(&mut File::open(&path).map_err(io)?)?;
            let snapshot: crate::task_snapshots::TaskSnapshot =
                serde_json::from_value(value).map_err(|_| err(Failure::InconsistentReferences))?;
            if snapshot.schema_version != 1
                || snapshot.request_id.is_empty()
                || snapshot.request_id.len() > 256
                || snapshot.request_id.chars().any(char::is_control)
                || bindings.get(&snapshot.conversation_id) != Some(&snapshot.project_id)
                || snapshot.project_id.is_empty()
                || snapshot.project_id.len() > 256
                || snapshot.project_path.len() > 32_768
                || !snapshot.metadata.is_object()
                || path.file_stem().and_then(|v| v.to_str())
                    != Some(
                        format!("{:x}", Sha256::digest(snapshot.request_id.as_bytes())).as_str(),
                    )
            {
                return Err(err(Failure::InconsistentReferences));
            }
            absolute(Path::new(&snapshot.project_path))?;
            projects.insert(snapshot.project_path.clone());
            if let Some(pi) = pi.as_ref() {
                // A snapshot is committed before submit: no submission is valid
                // after an interrupted submit. An existing indexed request may
                // never silently change the conversation it originally names.
                let mut statement = pi
                    .prepare(
                        "SELECT record FROM submissions WHERE conversation_id=?1 AND request_id=?2",
                    )
                    .map_err(db)?;
                let records = statement
                    .query_map(
                        rusqlite::params![snapshot.conversation_id as i64, snapshot.request_id],
                        |row| row.get::<_, String>(0),
                    )
                    .map_err(db)?;
                for record in records {
                    let record: Value = serde_json::from_str(&record.map_err(db)?)
                        .map_err(|_| err(Failure::InconsistentReferences))?;
                    if record["requestId"].as_str() != Some(snapshot.request_id.as_str()) {
                        return Err(err(Failure::InconsistentReferences));
                    }
                }
            }
            let model = &snapshot.metadata["model"];
            if let Some(id) = model["id"].as_str() {
                let id = crate::configuration::ChannelId::parse(id)
                    .map_err(|_| err(Failure::InconsistentReferences))?;
                if channels.channel(&id).is_none() {
                    return Err(err(Failure::InconsistentReferences));
                }
            }
        }
    }
    let locations = scripts.join("project-locations");
    let mut current_locations = BTreeMap::<String, String>::new();
    if locations.exists() {
        for path in fs::read_dir(locations).map_err(io)? {
            let path = path.map_err(io)?.path();
            let value = read_json(&mut File::open(&path).map_err(io)?)?;
            let id = value["project_id"]
                .as_str()
                .ok_or_else(|| err(Failure::InconsistentReferences))?;
            let location = value["path"]
                .as_str()
                .ok_or_else(|| err(Failure::InconsistentReferences))?;
            if value["format"].as_u64() != Some(1)
                || id.is_empty()
                || id.len() > 4096
                || value.as_object().is_none_or(|v| v.len() != 3)
                || path.file_stem().and_then(|v| v.to_str())
                    != Some(format!("{:x}", Sha256::digest(id.as_bytes())).as_str())
            {
                return Err(err(Failure::InconsistentReferences));
            }
            absolute(Path::new(location))?;
            projects.insert(location.into());
            #[cfg(windows)]
            let normalized = location
                .strip_prefix("\\\\?\\")
                .unwrap_or(location)
                .replace('/', "\\")
                .to_lowercase();
            #[cfg(not(windows))]
            let normalized = location.to_owned();
            if current_locations
                .insert(normalized, id.into())
                .is_some_and(|prior| prior != id)
            {
                return Err(err(Failure::InconsistentReferences));
            }
        }
    }
    if scripts.join(SCRIPT_DB).exists() {
        let connection = open_db(&scripts.join(SCRIPT_DB), false)?;
        let mut statement = connection
            .prepare("SELECT project_id FROM script_documents")
            .map_err(db)?;
        let ids = statement
            .query_map([], |row| row.get::<_, String>(0))
            .map_err(db)?;
        for id in ids {
            let id = id.map_err(db)?;
            if id.is_empty() || id.len() > 4096 {
                return Err(err(Failure::InconsistentReferences));
            }
        }
        for table in ["script_versions", "script_candidates"] {
            let mut statement = connection
                .prepare(&format!("SELECT content,sha256 FROM {table}"))
                .map_err(db)?;
            let mut rows = statement.query([]).map_err(db)?;
            while let Some(row) = rows.next().map_err(db)? {
                let content: String = row.get(0).map_err(db)?;
                let digest: String = row.get(1).map_err(db)?;
                if content.len() > MAX_JSON as usize
                    || format!("{:x}", Sha256::digest(content.as_bytes())) != digest
                {
                    return Err(err(Failure::InconsistentReferences));
                }
            }
        }
        let count:i64=connection.query_row("SELECT count(*) FROM script_documents d LEFT JOIN script_versions v ON v.document_id=d.document_id AND v.version=d.head_version WHERE v.version IS NULL",[],|row|row.get(0)).map_err(db)?;
        if count != 0 {
            return Err(err(Failure::InconsistentReferences));
        }
    }
    if session.join(OPERATIONS).exists() {
        let connection = open_db(&session.join(OPERATIONS), false)?;
        let mut statement = connection
            .prepare("SELECT conversation,task,project FROM operations")
            .map_err(db)?;
        let mut rows = statement.query([]).map_err(db)?;
        while let Some(row) = rows.next().map_err(db)? {
            let conversation = row
                .get::<_, String>(0)
                .map_err(db)?
                .parse::<u64>()
                .map_err(|_| err(Failure::InconsistentReferences))?;
            let task = row
                .get::<_, String>(1)
                .map_err(db)?
                .parse::<u64>()
                .map_err(|_| err(Failure::InconsistentReferences))?;
            let project: String = row.get(2).map_err(db)?;
            absolute(Path::new(&project))?;
            projects.insert(project);
            if !bindings.contains_key(&conversation) || task > 9_007_199_254_740_991 {
                return Err(err(Failure::InconsistentReferences));
            }
            let exists: bool = pi
                .as_ref()
                .ok_or_else(|| err(Failure::InconsistentReferences))?
                .query_row(
                    "SELECT EXISTS(SELECT 1 FROM tasks WHERE id=?1 AND conversation_id=?2)",
                    rusqlite::params![task as i64, conversation as i64],
                    |row| row.get(0),
                )
                .map_err(db)?;
            if !exists {
                return Err(err(Failure::InconsistentReferences));
            }
        }
    }
    if let Some(pi) = pi {
        for table in ["entries", "tasks", "submissions"] {
            let sql = format!(
                "SELECT count(*) FROM {table} AS item LEFT JOIN conversations AS c ON c.id=item.conversation_id WHERE c.id IS NULL"
            );
            let count: i64 = pi.query_row(&sql, [], |row| row.get(0)).map_err(db)?;
            if count != 0 {
                return Err(err(Failure::InconsistentReferences));
            }
        }
        let count:i64=pi.query_row("SELECT count(*) FROM document_revisions r LEFT JOIN documents d ON d.id=r.document_id WHERE d.id IS NULL",[],|row|row.get(0)).map_err(db)?;
        if count != 0 {
            return Err(err(Failure::InconsistentReferences));
        }
    }
    Ok(())
}

fn inventory(root: &Path, cancel: &AtomicBool) -> Result<(Vec<ProfileFile>, Vec<String>)> {
    fn walk(
        root: &Path,
        at: &Path,
        result: &mut Vec<ProfileFile>,
        directories: &mut Vec<String>,
        cancel: &AtomicBool,
        depth: usize,
    ) -> Result<()> {
        if depth > 32 || result.len() + directories.len() > MAX_FILES {
            return Err(err(Failure::InvalidPlan));
        }
        // The caller retains the root's name pin, including during handle-
        // based publication. Descendants acquire their own ordinary pins.
        let _guard = if at != root {
            Some(Guard::directory(at, false)?)
        } else {
            None
        };
        if at != root {
            directories.push(
                at.strip_prefix(root)
                    .map_err(|_| err(Failure::InvalidPlan))?
                    .to_string_lossy()
                    .replace('\\', "/"),
            );
        }
        for name in membership(at)? {
            check_cancel(cancel)?;
            let path = at.join(name);
            if path == root.join(RECEIPT) {
                continue;
            }
            let meta = fs::symlink_metadata(&path).map_err(io)?;
            if meta.is_dir() {
                walk(root, &path, result, directories, cancel, depth + 1)?;
            } else {
                let mut guard = Guard::file(&path)?;
                result.push(ProfileFile {
                    path: path
                        .strip_prefix(root)
                        .map_err(|_| err(Failure::InvalidPlan))?
                        .to_string_lossy()
                        .replace('\\', "/"),
                    bytes: meta.len(),
                    sha256: hash(&mut guard.file, cancel)?,
                });
            }
        }
        Ok(())
    }
    let mut files = Vec::new();
    let mut directories = Vec::new();
    walk(root, root, &mut files, &mut directories, cancel, 0)?;
    files.sort_by(|a, b| a.path.cmp(&b.path));
    directories.sort();
    Ok((files, directories))
}

/// Produce an inert snapshot from the current Android engine directory.
/// or a previously imported sibling config/data pair. Mobile UI
/// preference values are supplied explicitly by the trusted platform adapter.
pub fn snapshot_profile(plan: &ProfilePlan, cancel: &AtomicBool) -> Result<ProfileOutcome> {
    let split_profile = plan.source.config.parent() == plan.source.data.parent()
        && plan.source.config.file_name().and_then(|n| n.to_str()) == Some("config")
        && plan.source.data.file_name().and_then(|n| n.to_str()) == Some("data");
    if plan.source.config != plan.source.data && !split_profile {
        return Err(err(Failure::InvalidPlan));
    }
    migrate_with(plan, cancel, &mut |_, _| Ok(()))
}

/// Import a verified, current-protocol snapshot into a new app-owned sibling.
/// Existing profiles are never merged, overwritten, deleted or activated.
pub fn import_snapshot(
    snapshot: &Path,
    destination_parent: &Path,
    destination_name: &str,
    cancel: &AtomicBool,
) -> Result<ProfileOutcome> {
    let offline = OfflineLease::acquire()?;
    let receipt = verify_snapshot_with_lease(snapshot, &offline)?;
    if receipt.purpose != TransferPurpose::Snapshot {
        return Err(err(Failure::InvalidPlan));
    }
    let mut manifest = Guard::file(&snapshot.join(RECEIPT))?;
    let digest = hash(&mut manifest.file, cancel)?;
    let plan = ProfilePlan {
        source: ProfileSource {
            config: snapshot.join("config"),
            data: snapshot.join("data"),
        },
        destination_parent: destination_parent.to_owned(),
        destination_name: destination_name.to_owned(),
        include_session_history: receipt.include_session_history,
        include_models: receipt.include_models,
        mobile_ui: receipt.mobile_ui.clone(),
    };
    let mut observe = |phase: &str, _: &Path| {
        if phase == "before_publish" {
            manifest.same()?;
            if hash(&mut manifest.file, cancel)? != digest
                || verify_snapshot_with_lease(snapshot, &offline)? != receipt
            {
                return Err(err(Failure::SourceChanged));
            }
        }
        Ok(())
    };
    migrate_with_validation(
        &plan,
        cancel,
        &mut observe,
        TransferPurpose::Imported,
        Some(digest.clone()),
        &offline,
    )
}

fn migrate_with(
    plan: &ProfilePlan,
    cancel: &AtomicBool,
    observe: &mut impl FnMut(&str, &Path) -> Result<()>,
) -> Result<ProfileOutcome> {
    let offline = OfflineLease::acquire()?;
    migrate_with_validation(
        plan,
        cancel,
        observe,
        TransferPurpose::Snapshot,
        None,
        &offline,
    )
}
fn migrate_with_validation(
    plan: &ProfilePlan,
    cancel: &AtomicBool,
    observe: &mut impl FnMut(&str, &Path) -> Result<()>,
    purpose: TransferPurpose,
    origin_snapshot_sha256: Option<String>,
    offline: &OfflineLease,
) -> Result<ProfileOutcome> {
    check_cancel(cancel)?;
    component(&plan.destination_name)?;
    absolute(&plan.destination_parent)?;
    if plan.destination_name.starts_with('.') {
        return Err(err(Failure::InvalidPlan));
    }
    let target = plan.destination_parent.join(&plan.destination_name);
    for source in [&plan.source.config, &plan.source.data] {
        if target.starts_with(source) || source.starts_with(&target) {
            return Err(err(Failure::InvalidPlan));
        }
    }
    let parent_pins = plan
        .destination_parent
        .ancestors()
        .collect::<Vec<_>>()
        .into_iter()
        .rev()
        .map(|path| {
            if path == plan.destination_parent.as_path() {
                // The actual publication parent creates children and is synced.
                Guard::directory(path, false)
            } else {
                Guard::ancestor(path)
            }
        })
        .collect::<Result<Vec<_>>>()?;
    let parent = parent_pins
        .last()
        .ok_or_else(|| err(Failure::InvalidPlan))?;
    for source in [&plan.source.config, &plan.source.data] {
        let source_id = Guard::ancestor(source)?.id;
        if parent_pins.iter().any(|p| p.id == source_id) {
            return Err(err(Failure::InvalidPlan));
        }
    }
    let mut source = SourceSnapshot::read(plan, cancel)?;
    if target.exists() {
        let receipt = verify_snapshot_with_lease(&target, offline)
            .map_err(|_| err(Failure::DestinationExists))?;
        if receipt.purpose != purpose
            || receipt.origin_snapshot_sha256 != origin_snapshot_sha256
            || receipt.mobile_ui != plan.mobile_ui
            || receipt.source != plan.source
            || receipt.source_revision != source.revision
            || receipt.include_session_history != plan.include_session_history
            || receipt.include_models != plan.include_models
        {
            return Err(err(Failure::DestinationExists));
        }
        return Ok(ProfileOutcome {
            config: target.join("config"),
            data: target.join("data"),
            root: target,
            already_imported: true,
            receipt,
        });
    }
    let mut stage = Stage::create(&plan.destination_parent, parent)?;
    let operation = (|| {
        stage.parents(Path::new("config"))?;
        stage.parents(Path::new("data"))?;
        for directory in &source.target_directories {
            stage.parents(directory)?;
        }
        let mut omitted = Vec::new();
        for original in &mut source.files {
            check_cancel(cancel)?;
            if original.target == Path::new("config/settings.json") {
                let (safe, keys) = settings(read_json(&mut original.guard.file)?)?;
                omitted = keys;
                stage.write(
                    "config/settings.json",
                    &serde_json::to_vec_pretty(&safe).map_err(|_| err(Failure::InvalidSettings))?,
                )?;
            } else {
                original.guard.file.seek(SeekFrom::Start(0)).map_err(io)?;
                let mut output = stage.output(&original.target)?;
                let mut buffer = [0; 64 * 1024];
                let mut digest = Sha256::new();
                let mut written = 0u64;
                loop {
                    check_cancel(cancel)?;
                    let count = original.guard.file.read(&mut buffer).map_err(io)?;
                    if count == 0 {
                        break;
                    }
                    output.write_all(&buffer[..count]).map_err(io)?;
                    digest.update(&buffer[..count]);
                    written += count as u64;
                    observe("chunk", &stage.root)?;
                }
                output.sync_all().map_err(io)?;
                if written != original.bytes
                    || format!("{:x}", digest.finalize()) != original.sha256
                {
                    return Err(err(Failure::SourceChanged));
                }
                drop(output);
                if !mutable_database(&original.target) {
                    stage.seal(&original.target)?;
                }
            }
        }
        observe("copied", &stage.root)?;
        stage.release_database_sidecars();
        for path in [
            format!("data/{SESSION}/{PI}"),
            format!("data/{SESSION}/{BINDINGS}"),
            format!("data/{SESSION}/{OPERATIONS}"),
            format!("data/{SCRIPTS}/{SCRIPT_DB}"),
        ] {
            check_cancel(cancel)?;
            consolidate_database(&stage.root.join(path))?;
        }
        // This protocol supports only the evidenced current four schemas.
        // Unknown and older versions are rejected without conversion.
        context(
            current_format::validate(&stage.root, cancel),
            "validate current schemas",
        )?;
        let (credentials, project_paths) = validate_profile(&stage.root, offline)?;
        // Reviewed operations are historical facts in the old profile. Its
        // acknowledgements must not authorize a newly activated profile.
        let invalidated_recovery_reviews = invalidate_recovery_reviews(&stage.root)?;
        stage.seal_databases()?;
        source.unchanged(cancel)?;
        let (files, directories) = inventory(&stage.root, cancel)?;
        let receipt = ProfileReceipt {
            protocol: PROTOCOL.into(),
            source_platform: PLATFORM.into(),
            purpose,
            origin_snapshot_sha256: origin_snapshot_sha256.clone(),
            mobile_ui: plan.mobile_ui.clone(),
            credentials_require_reauthorization: true,
            external_projects_copied: false,
            activation_performed: false,
            schema_version: FORMAT,
            source: plan.source.clone(),
            source_revision: source.revision.clone(),
            include_session_history: plan.include_session_history,
            include_models: plan.include_models,
            files,
            directories,
            omitted_setting_keys: omitted,
            credentials,
            project_paths,
            session_recovery_required: true,
            automation_reauthorization_required: true,
            project_locations_preserved: true,
            invalidated_recovery_reviews,
        };
        stage.write(
            RECEIPT,
            &serde_json::to_vec_pretty(&receipt).map_err(|_| err(Failure::Io))?,
        )?;
        observe("before_publish", &stage.root)?;
        check_cancel(cancel)?;
        source.unchanged(cancel)?;
        if inventory(&stage.root, cancel)? != (receipt.files.clone(), receipt.directories.clone()) {
            return Err(err(Failure::SourceChanged));
        }
        stage.guard.same()?;
        // Linux descriptors retain object identities, not their path names.
        // Recheck every ancestor, including replacement above an unchanged leaf.
        for pin in &parent_pins {
            pin.same()?;
        }
        // The complete parent chain has been rechecked. Normalize only that
        // existing parent for the Windows rename call; keep the validated
        // target leaf and all stored/user-facing paths unchanged.
        let publish_target = plan
            .destination_parent
            .canonicalize()
            .map_err(io)?
            .join(&plan.destination_name);
        stage.close_children();
        stage.guard.publish(&publish_target)?;
        stage.root = target.clone();
        stage.published = true;
        parent.sync_directory()?;
        observe("published", &stage.root)?;
        // A publication cannot be undone by a late cancellation.
        let verified = verify_pinned_profile(&target, offline)?;
        if verified != receipt {
            return Err(err(Failure::SourceChanged));
        }
        Ok(ProfileOutcome {
            config: target.join("config"),
            data: target.join("data"),
            root: target.clone(),
            already_imported: false,
            receipt,
        })
    })();
    match operation {
        Ok(value) => Ok(value),
        Err(mut error) => {
            if !stage.cleanup() {
                error.cleanup_required = Some(stage.root.clone());
            }
            Err(error)
        }
    }
}

/// Exact verification before activation. Once a profile has been used, its
/// mutable data is expected to differ; never overwrite it to restore a receipt.
pub fn verify_snapshot(root: &Path) -> Result<ProfileReceipt> {
    let offline = OfflineLease::acquire()?;
    verify_snapshot_with_lease(root, &offline)
}
fn verify_snapshot_with_lease(root: &Path, offline: &OfflineLease) -> Result<ProfileReceipt> {
    absolute(root)?;
    let _root = Guard::directory(root, false)?;
    verify_pinned_profile(root, offline)
}
fn verify_pinned_profile(root: &Path, offline: &OfflineLease) -> Result<ProfileReceipt> {
    let mut file = Guard::file(&root.join(RECEIPT))?;
    let receipt: ProfileReceipt =
        serde_json::from_value(context(read_json(&mut file.file), "read receipt")?)
            .map_err(|_| err(Failure::InvalidPlan))?;
    receipt.mobile_ui.validate()?;
    if receipt.protocol != PROTOCOL
        || receipt.source_platform != PLATFORM
        || !receipt.credentials_require_reauthorization
        || receipt.external_projects_copied
        || receipt.activation_performed
        || (receipt.purpose == TransferPurpose::Snapshot
            && receipt.origin_snapshot_sha256.is_some())
        || (receipt.purpose == TransferPurpose::Imported
            && receipt
                .origin_snapshot_sha256
                .as_ref()
                .is_none_or(|s| s.len() != 64 || !s.bytes().all(|b| b.is_ascii_hexdigit())))
        || receipt.schema_version != FORMAT
        || !receipt.session_recovery_required
        || !receipt.automation_reauthorization_required
        || !receipt.project_locations_preserved
    {
        return Err(err(Failure::UnsupportedSchema));
    }
    absolute(&receipt.source.config)?;
    absolute(&receipt.source.data)?;
    if receipt.source_revision.len() != 64
        || !receipt
            .source_revision
            .bytes()
            .all(|b| b.is_ascii_hexdigit())
    {
        return Err(err(Failure::InvalidPlan));
    }
    for item in &receipt.files {
        let path = relative(&item.path)?;
        if ["-wal", "-shm", "-journal"]
            .iter()
            .any(|suffix| item.path.ends_with(suffix))
        {
            return Err(err(Failure::InvalidSession));
        }
        admitted_inventory(&item.path, false, &receipt)?;
        selected_path(&path)?;
    }
    for directory in &receipt.directories {
        relative(directory)?;
        admitted_inventory(directory, true, &receipt)?;
    }
    if context(inventory(root, &AtomicBool::new(false)), "verify inventory")?
        != (receipt.files.clone(), receipt.directories.clone())
    {
        return Err(err(Failure::SourceChanged));
    }
    current_format::validate(root, &AtomicBool::new(false))?;
    let (credentials, paths) = context(validate_profile(root, offline), "verify profile")?;
    ensure_no_recovery_reviews(root)?;
    if credentials != receipt.credentials || paths != receipt.project_paths {
        return Err(err(Failure::InconsistentReferences));
    }
    Ok(receipt)
}

// The transport may extract only this documented current envelope. Unknown
// roots are rejected, even if an untrusted writer recomputes its manifest.
fn admitted_inventory(path: &str, directory: bool, receipt: &ProfileReceipt) -> Result<()> {
    let mut roots = vec![
        "config/templates",
        "config/effects",
        "config/bk-cat/model-settings",
        "data/audio",
        "data/voices",
        "data/sounds",
        "data/cards",
        "data/titles",
    ];
    if receipt.include_models {
        roots.extend([
            "data/cutout-models",
            "data/whisper-models",
            "data/tts-models",
        ]);
    }
    if receipt.include_session_history {
        roots.extend(["data/bk-cat/agent-session", "data/bk-cat/script-workspaces"]);
    }
    let valid = if directory {
        path == "config"
            || path == "data"
            || roots.iter().any(|root| {
                *root == path
                    || root.starts_with(&format!("{path}/"))
                    || path.starts_with(&format!("{root}/"))
            })
    } else {
        ["config/settings.json", "config/recents.json"].contains(&path)
            || roots
                .iter()
                .any(|root| path.starts_with(&format!("{root}/")))
    };
    if valid {
        Ok(())
    } else {
        Err(err(Failure::UnsupportedSchema))
    }
}

#[cfg(test)]
mod tests {
    // Retain every existing complete-profile/lock regression unchanged.
    include!("profile_transfer/tests.rs");

    #[cfg(target_os = "linux")]
    fn require_unprivileged_permissions() {
        // This regression must exercise real DAC denial, never pass as root
        // or with a capability that bypasses the directory permission check.
        assert_ne!(unsafe { libc::geteuid() }, 0);
        let status = fs::read_to_string("/proc/self/status").unwrap();
        let caps = status
            .lines()
            .find_map(|line| line.strip_prefix("CapEff:\t"))
            .unwrap();
        assert_eq!(u64::from_str_radix(caps.trim(), 16).unwrap(), 0);
    }

    #[cfg(target_os = "linux")]
    struct SearchOnlyDirectory(PathBuf);
    #[cfg(target_os = "linux")]
    impl Drop for SearchOnlyDirectory {
        fn drop(&mut self) {
            use std::os::unix::fs::PermissionsExt;
            // Only this test's newly created directory is changed/restored.
            let _ = fs::set_permissions(&self.0, fs::Permissions::from_mode(0o700));
        }
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn r17_search_only_ancestors_keep_full_profile_and_directory_sync_working() {
        use std::os::fd::AsRawFd;
        use std::os::unix::fs::PermissionsExt;
        require_unprivileged_permissions();
        let root = tempfile::tempdir().unwrap();
        let search_only = root.path().join("search-only");
        fs::create_dir(&search_only).unwrap();
        let fixture = Fixture::under(&search_only);
        let before = fixture.source_bytes();
        let _restore = SearchOnlyDirectory(search_only.clone());
        fs::set_permissions(&search_only, fs::Permissions::from_mode(0o111)).unwrap();
        assert_eq!(
            fs::read_dir(&search_only).err().unwrap().kind(),
            std::io::ErrorKind::PermissionDenied
        );
        assert!(Guard::directory(&search_only, false).is_err());
        let pin = Guard::ancestor(&search_only).unwrap();
        pin.same().unwrap();
        assert_ne!(
            unsafe { libc::fcntl(pin.file.as_raw_fd(), libc::F_GETFL) } & libc::O_PATH,
            0
        );
        let root_pin = Guard::ancestor(Path::new("/")).unwrap();
        root_pin.same().unwrap();
        assert_ne!(
            unsafe { libc::fcntl(root_pin.file.as_raw_fd(), libc::F_GETFL) } & libc::O_PATH,
            0
        );
        // A root-only terminal request still obeys its explicit readable mode.
        let root_read = Guard::directory(Path::new("/"), false).unwrap();
        assert_eq!(
            unsafe { libc::fcntl(root_read.file.as_raw_fd(), libc::F_GETFL) } & libc::O_PATH,
            0
        );
        let parent = Guard::directory(&fixture.plan.destination_parent, false).unwrap();
        assert_eq!(
            unsafe { libc::fcntl(parent.file.as_raw_fd(), libc::F_GETFL) } & libc::O_PATH,
            0
        );
        let stage = fixture.plan.destination_parent.join("directory-probe");
        let mut directory =
            Guard::create_directory(&parent, "directory-probe", &stage, false).unwrap();
        let published = fixture.plan.destination_parent.join("directory-published");
        directory.publish(&published).unwrap();
        parent.sync_directory().unwrap();
        directory.same().unwrap();
        let backup = snapshot_profile(&fixture.plan, &AtomicBool::new(false)).unwrap();
        let verified = verify_snapshot(&backup.root).unwrap();
        for path in [
            format!("data/{SESSION}/{PI}"),
            format!("data/{SESSION}/{BINDINGS}"),
            format!("data/{SESSION}/{OPERATIONS}"),
            format!("data/{SCRIPTS}/{SCRIPT_DB}"),
        ] {
            assert!(verified.files.iter().any(|file| file.path == path));
        }
        let imported = import_snapshot(
            &backup.root,
            &fixture.plan.destination_parent,
            "permission-roundtrip",
            &AtomicBool::new(false),
        )
        .unwrap();
        assert_eq!(
            verify_snapshot(&imported.root).unwrap().purpose,
            TransferPurpose::Imported
        );
        assert!(fixture.source_bytes() == before);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn r17_path_pins_reject_links_and_replaced_ancestors_with_same_leaf() {
        use std::os::unix::fs::symlink;
        require_unprivileged_permissions();
        let root = tempfile::tempdir().unwrap();
        let ancestor = root.path().join("ancestor");
        let leaf = ancestor.join("leaf");
        fs::create_dir_all(&leaf).unwrap();
        let file = leaf.join("value");
        fs::write(&file, b"owned permission fixture").unwrap();
        let link = root.path().join("link");
        symlink(&ancestor, &link).unwrap();
        assert!(matches!(Guard::ancestor(&link), Err(e) if e.kind == Failure::LinkedOrUnsupported));
        assert!(
            matches!(Guard::file(&link.join("leaf/value")), Err(e) if e.kind == Failure::LinkedOrUnsupported)
        );
        let leaf_link = leaf.join("linked-value");
        symlink(&file, &leaf_link).unwrap();
        assert!(
            matches!(Guard::file(&leaf_link), Err(e) if e.kind == Failure::LinkedOrUnsupported)
        );
        let hard_link = leaf.join("hard-linked-value");
        fs::hard_link(&file, &hard_link).unwrap();
        assert!(matches!(Guard::file(&file), Err(e) if e.kind == Failure::LinkedOrUnsupported));
        let ancestor_pin = Guard::ancestor(&ancestor).unwrap();
        let leaf_pin = Guard::directory(&leaf, false).unwrap();
        let saved = root.path().join("old-ancestor");
        fs::rename(&ancestor, &saved).unwrap();
        fs::create_dir(&ancestor).unwrap();
        fs::rename(saved.join("leaf"), &leaf).unwrap();
        leaf_pin.same().unwrap();
        assert!(matches!(ancestor_pin.same(), Err(e) if e.kind == Failure::SourceChanged));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn r17_full_parent_chain_change_before_publication_rejects_and_retains() {
        require_unprivileged_permissions();
        let mut fixture = Fixture::new();
        let ancestor = fixture._root.path().join("publication-ancestor");
        let destination = ancestor.join("profiles");
        fs::create_dir_all(&destination).unwrap();
        fixture.plan.destination_parent = destination.clone();
        let before = fixture.source_bytes();
        let saved = fixture._root.path().join("old-publication-ancestor");
        let mut changed = false;
        let result = migrate_with(&fixture.plan, &AtomicBool::new(false), &mut |phase, _| {
            if phase == "before_publish" {
                fs::rename(&ancestor, &saved).unwrap();
                fs::create_dir(&ancestor).unwrap();
                // Deliberately retain the last parent identity. Only checking
                // that last descriptor would miss the changed ancestor.
                fs::rename(saved.join("profiles"), &destination).unwrap();
                changed = true;
            }
            Ok(())
        });
        let failure = match result {
            Err(e) => e,
            Ok(_) => panic!("changed ancestor was published"),
        };
        assert!(changed);
        assert_eq!(failure.kind, Failure::SourceChanged);
        assert!(!fixture.target().exists());
        assert!(
            failure
                .cleanup_required
                .as_ref()
                .is_some_and(|path| path.is_dir())
        );
        assert!(fixture.source_bytes() == before);
    }
}

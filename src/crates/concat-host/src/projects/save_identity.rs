// SPDX-License-Identifier: AGPL-3.0-or-later
//! Native save authority: a persistent identity, or one exact first binding.

use super::directory_identity::Directory;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use serde_json::Value;
use sha2::{Digest, Sha256};

/// A native session's save authority. Its fields and constructor are private
/// to the host: it is neither document metadata nor a model-supplied option.
/// Clones share the first-binding state, which is consumed permanently once
/// this identity is observed on disk or a write successfully persists it.
#[derive(Clone)]
pub struct SaveAuthority(Arc<Authority>);

struct Authority {
    identity: String,
    key: PathBuf,
    manifest: PathBuf,
    initial: Mutex<Option<Initial>>,
    directory: Option<Arc<Directory>>,
    native_hash: Mutex<Option<[u8; 32]>>,
    manifest_hash: Mutex<Option<[u8; 32]>>,
    revoked: AtomicBool,
}

struct Initial {
    directory: Option<Arc<Directory>>,
    document: Option<[u8; 32]>,
}

/// The very document read for `Session::open`, plus its actual directory.
/// No later read can silently become proof for a previously opened session.
pub(crate) struct Source {
    key: PathBuf,
    manifest: PathBuf,
    directory: Option<Arc<Directory>>,
    document: Option<[u8; 32]>,
    // Kept only until the opened-copy backup is made, never in save authority.
    stored: Option<Vec<u8>>,
    native: Option<Vec<u8>>,
}

impl Source {
    pub(super) fn manifest(&self) -> &Path {
        &self.manifest
    }
    /// Exact bytes from the same guarded read that established this source.
    pub(crate) fn stored_bytes(&self) -> Option<&[u8]> {
        self.stored.as_deref()
    }

    /// The exact native document bytes read alongside the manifest.
    pub(crate) fn native_bytes(&self) -> Option<&[u8]> {
        self.native.as_deref()
    }
}

impl SaveAuthority {
    pub(crate) fn opened(identity: String, source: Source, already_identified: bool) -> Self {
        Self(Arc::new(Authority {
            identity,
            key: source.key,
            manifest: source.manifest,
            directory: source.directory.clone(),
            native_hash: Mutex::new(
                source
                    .native
                    .as_deref()
                    .map(|bytes| Sha256::digest(bytes).into()),
            ),
            manifest_hash: Mutex::new(
                source
                    .stored
                    .as_deref()
                    .map(|bytes| Sha256::digest(bytes).into()),
            ),
            revoked: AtomicBool::new(false),
            initial: Mutex::new((!already_identified).then_some(Initial {
                directory: source.directory,
                document: source.document,
            })),
        }))
    }

    fn initial(&self) -> std::sync::MutexGuard<'_, Option<Initial>> {
        self.0
            .initial
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn check_target(&self, key: &Path, identity: Option<&str>) -> Result<(), String> {
        if self.0.revoked.load(Ordering::Acquire)
            || key != self.0.key
            || identity != Some(self.0.identity.as_str())
        {
            return Err("保存快照与原生会话的工程归属不一致，未写入工程。".into());
        }
        Ok(())
    }

    /// Invalidate all delayed snapshots when the owning session is closed.
    pub(crate) fn revoke(&self) {
        self.0.revoked.store(true, Ordering::Release);
    }

    /// Verify the original directory object and actual native bytes under
    /// the same ordered write mutex that will publish the pair.
    pub(super) fn key(&self) -> &Path {
        &self.0.key
    }

    /// A proof may be inspected after the session has closed; it cannot
    /// authorize another write or follow a byte-identical replacement folder.
    pub(super) fn check_receipt_source(&self, source: &Source) -> Result<(), String> {
        if self.0.key != source.key
            || self.0.manifest != source.manifest
            || !matches!((&self.0.directory, &source.directory), (Some(a), Some(b)) if a.same_object(b))
        {
            return Err("The original native project directory or manifest was replaced.".into());
        }
        Ok(())
    }

    pub(super) fn check_manifest(&self, path: &Path) -> Result<(), String> {
        if self.0.manifest != path {
            return Err("The original project manifest name changed.".into());
        }
        Ok(())
    }

    pub(super) fn check_native(
        &self,
        root: &Path,
        identity: &str,
        actual: Option<&[u8]>,
        manifest: &[u8],
    ) -> Result<(), String> {
        self.check_target(root, Some(identity))?;
        let directory = self
            .0
            .directory
            .as_ref()
            .ok_or("Native save has no captured directory object.")?;
        if !directory.matches(root)? {
            return Err("The original native project directory was replaced.".into());
        }
        let expected = self.0.native_hash.lock().unwrap_or_else(|p| p.into_inner());
        let found = actual.map(|bytes| -> [u8; 32] { Sha256::digest(bytes).into() });
        if *expected != found {
            return Err(
                "Native document changed outside its owning session; reopen before saving.".into(),
            );
        }
        let expected_manifest = self
            .0
            .manifest_hash
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        let actual_manifest: [u8; 32] = Sha256::digest(manifest).into();
        if *expected_manifest != Some(actual_manifest) {
            return Err(
                "Project manifest changed outside its owning session; reopen before saving.".into(),
            );
        }
        Ok(())
    }

    /// Advance the authority only after both actual files were verified.
    pub(super) fn native_written(&self, bytes: &[u8], manifest: &[u8]) {
        *self.0.native_hash.lock().unwrap_or_else(|p| p.into_inner()) =
            Some(Sha256::digest(bytes).into());
        *self
            .0
            .manifest_hash
            .lock()
            .unwrap_or_else(|p| p.into_inner()) = Some(Sha256::digest(manifest).into());
        self.persisted();
    }

    /// Called under the ordinary per-project write lock. A session which
    /// originally saw no folder may create only the final directory itself;
    /// it never adopts a directory which appeared in the meantime.
    fn create_missing_directory(&self, root: &Path) -> Result<(), String> {
        let mut initial = self.initial();
        let Some(initial) = initial.as_mut() else {
            return Err("原工程目录已不存在，保存已停止；请先恢复或重新打开工程。".into());
        };
        if initial.directory.is_some() || initial.document.is_some() {
            return Err("首次保存前原工程目录已被移走，未创建替代工程。".into());
        }
        if let Some(parent) = root.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|error| format!("无法准备工程父目录：{error}"))?;
        }
        std::fs::create_dir(root)
            .map_err(|error| format!("无法独占创建首次保存的工程目录：{error}"))?;
        // Retain the newly created object even if a later write fails. A retry
        // may use this directory, but cannot adopt its replacement.
        initial.directory = Some(Arc::new(Directory::open(root)?));
        Ok(())
    }

    fn allows_first_binding(&self, root: &Path, document: Option<&Value>) -> Result<(), String> {
        let initial = self.initial();
        let Some(initial) = initial.as_ref() else {
            return Err("工程持久标识已丢失或被移除，保存已停止，现有文件保持不变。".into());
        };
        let Some(directory) = &initial.directory else {
            return Err("首次保存的位置已出现另一目录，未认领其中的工程。".into());
        };
        if !directory.matches(root)? || initial.document != fingerprint(document)? {
            return Err("首次保存前工程内容或目录已被替换，现有文件保持不变。".into());
        }
        Ok(())
    }

    pub(super) fn persisted(&self) {
        *self.initial() = None;
    }
}

/// Resolve an existing path, or resolve the nearest existing parent and keep
/// the missing tail. This is the same write-lock key before and after a first
/// save creates its directory; the key itself is never ownership evidence.
pub(super) fn target_key(root: &Path) -> Result<PathBuf, String> {
    let mut at = root;
    let mut tail = Vec::new();
    loop {
        let probe = if at.as_os_str().is_empty() {
            Path::new(".")
        } else {
            at
        };
        match std::fs::canonicalize(probe) {
            Ok(mut key) => {
                for name in tail.iter().rev() {
                    key.push(name);
                }
                return Ok(key);
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                let name = at
                    .file_name()
                    .ok_or_else(|| format!("无法解析工程保存位置 {}", root.display()))?;
                tail.push(name.to_os_string());
                at = at.parent().ok_or("工程保存位置没有可核对的父目录")?;
            }
            Err(error) => return Err(format!("无法核对工程保存位置：{error}")),
        }
    }
}

pub(crate) fn read_for_session(path: &str) -> Result<(Option<Value>, Source), String> {
    let root = Path::new(path);
    if let Ok(metadata) = std::fs::symlink_metadata(root)
        && crate::project_identity::redirected(&metadata)
    {
        return Err("Project folder is redirected.".into());
    }
    let key = target_key(root)?;
    let state = super::write_state(&key);
    let _reading = state.writing.lock().unwrap_or_else(|p| p.into_inner());
    if super::paired_save::pending(&key)? {
        return Err("A prepared paired save must be recovered on the owning thread first.".into());
    }
    // Capture the exact directory object before reading either file.
    let directory = match std::fs::symlink_metadata(&key) {
        Ok(_) => Directory::open(&key).map(|directory| Some(Arc::new(directory))),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(format!("无法读取工程目录：{error}")),
    };
    let native = super::paired_save::read_native(&key)?;
    let (manifest, stored) = read_manifest_as_stored(&key)?;
    let (document, stored) = match stored {
        Some((document, bytes)) => (Some(document), Some(bytes)),
        None => (None, None),
    };
    super::validate_native_presence(&key, document.as_ref(), native.is_some())?;
    // A paired writer publishes two names. A read must not accept a mixed
    // capture just because both happen to carry the same project identity.
    // The mutex excludes our own writers; the journal and exact repeat
    // detect publication or outside interference during the captured read.
    let (confirmed_manifest, confirmed_stored) = read_manifest_as_stored(&key)?;
    if super::paired_save::pending(&key)?
        || super::paired_save::read_native(&key)? != native
        || confirmed_manifest != manifest
        || confirmed_stored.as_ref().map(|(_, bytes)| bytes) != stored.as_ref()
        || super::paired_save::pending(&key)?
    {
        return Err("Project files changed during capture; reopen after saving completes.".into());
    }
    if target_key(Path::new(path))? != key {
        return Err("读取期间工程目录已被替换，请重新打开工程。".into());
    }
    // Invalid manifest identity is an error even before a new session exists.
    document
        .as_ref()
        .map(crate::project_identity::from_document)
        .transpose()?;
    let directory = directory?;
    let unchanged = match &directory {
        Some(directory) => directory.matches(&key)?,
        None => {
            matches!(std::fs::symlink_metadata(&key), Err(error) if error.kind() == std::io::ErrorKind::NotFound)
        }
    };
    if !unchanged {
        return Err("读取期间工程目录已被替换，请重新打开工程。".into());
    }
    let source = Source {
        key,
        manifest,
        directory,
        document: fingerprint(document.as_ref())?,
        stored,
        native,
    };
    Ok((document, source))
}

/// Validate the actual destination while the caller holds the same mutex used
/// for its temporary write and rename. Return that exact manifest path, so the
/// commit cannot choose a different legacy/current name after the check.
pub(super) fn validate(
    root: &Path,
    document: &Value,
    authority: Option<&SaveAuthority>,
) -> Result<(PathBuf, Option<Vec<u8>>), String> {
    let incoming = crate::project_identity::from_document(document)?;
    if let Some(authority) = authority {
        authority.check_target(root, incoming.as_deref())?;
    }
    match std::fs::symlink_metadata(root) {
        Ok(metadata) if metadata.is_dir() && !crate::project_identity::redirected(&metadata) => {}
        Ok(_) => return Err(format!("工程保存位置不是可核对的目录：{}", root.display())),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => match authority {
            Some(authority) => authority.create_missing_directory(root)?,
            None if incoming.is_none() => std::fs::create_dir_all(root)
                .map_err(|error| format!("无法创建工程目录：{error}"))?,
            None => return Err("工程目录已不存在，通用保存不能重新绑定工程身份。".into()),
        },
        Err(error) => return Err(format!("无法核对工程目录：{error}")),
    }
    let (manifest, stored) = read_manifest_as_stored(root)?;
    let (current, stored_bytes) = match stored {
        Some((value, bytes)) => (Some(value), Some(bytes)),
        None => (None, None),
    };
    let existing = current
        .as_ref()
        .map(crate::project_identity::from_document)
        .transpose()?
        .flatten();
    match (incoming.as_deref(), existing.as_deref()) {
        (Some(incoming), Some(existing)) if incoming == existing => {
            if let Some(authority) = authority {
                // Seeing this identity persisted is enough to retire the
                // permit, even for a superseded or subsequently failed write.
                authority.persisted();
            }
        }
        (Some(_), Some(_)) => return Err("工程位置已属于另一份工程，原工程快照未写入。".into()),
        (None, Some(_)) => return Err("保存快照缺少持久工程标识，未覆盖已有工程。".into()),
        (Some(_), None) => authority
            .ok_or("磁盘工程没有对应持久标识，首次绑定需要原生会话的读取凭据。")?
            .allows_first_binding(root, current.as_ref())?,
        (None, None) => {}
    }
    if let Some(current) = &current {
        require_readable(current, &manifest)?;
    }
    require_readable(document, &manifest)?;
    Ok((manifest, stored_bytes))
}

fn fingerprint(document: Option<&Value>) -> Result<Option<[u8; 32]>, String> {
    document
        .map(|document| {
            serde_json::to_vec(document)
                .map(|encoded| Sha256::digest(encoded).into())
                .map_err(|error| format!("无法核对原始工程内容：{error}"))
        })
        .transpose()
}

fn require_readable(document: &Value, manifest: &Path) -> Result<(), String> {
    let known_version = match document.get("version") {
        None => true,
        Some(value) => matches!(value.as_u64(), Some(1 | 2)),
    };
    let settings = serde_json::from_value::<super::Manifest>(document.clone()).is_ok_and(|m| {
        m.video.width > 0 && m.video.height > 0 && m.video.rate_num > 0 && m.video.rate_den > 0
    });
    let readable = known_version
        && settings
        && if super::is_settings_only(document) {
            true
        } else {
            let mut earlier = document.clone();
            if earlier.get("version").is_none() {
                earlier["version"] = Value::from(1);
            }
            // The importer is read-only. Original bytes are retained before
            // conversion, including fields it cannot interpret.
            concat_import::import(&earlier.to_string()).is_ok()
        };
    if readable {
        Ok(())
    } else {
        Err(format!(
            "{} is not a safely readable project; nothing was overwritten.",
            manifest.display()
        ))
    }
}

type StoredManifest = (Value, Vec<u8>);

pub(super) fn read_manifest_as_stored(
    root: &Path,
) -> Result<(PathBuf, Option<StoredManifest>), String> {
    let mut found = None;
    for name in std::iter::once(super::MANIFEST).chain(super::LEGACY_MANIFESTS.iter().copied()) {
        let manifest = root.join(name);
        match std::fs::symlink_metadata(&manifest) {
            Ok(metadata)
                if metadata.is_file() && !crate::project_identity::redirected(&metadata) => {}
            Ok(_) => {
                return Err(format!(
                    "工程清单不是可核对的普通文件：{}",
                    manifest.display()
                ));
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => return Err(format!("无法核对工程清单 {}：{error}", manifest.display())),
        }
        let bytes = std::fs::read(&manifest)
            .map_err(|error| format!("无法读取工程清单 {}：{error}", manifest.display()))?;
        let document = serde_json::from_slice(&bytes)
            .map_err(|error| format!("工程清单 {} 已损坏，未覆盖：{error}", manifest.display()))?;
        if found.is_some() {
            return Err("More than one project manifest exists.".into());
        }
        found = Some((manifest, Some((document, bytes))));
    }
    Ok(found.unwrap_or_else(|| (root.join(super::MANIFEST), None)))
}

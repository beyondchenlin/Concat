// SPDX-License-Identifier: AGPL-3.0-or-later
//! Private, engine-free startup bridge for the reviewed current profile format.
//! Input accepts local job/selection identifiers, never arbitrary filesystem paths.
use concat_agent::profile_transfer::{
    self as transfer, MobilePreferences, ProfilePlan, ProfileReceipt, ProfileSource,
    TransferPurpose,
};
use serde::Deserialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::fs::{self, OpenOptions};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicBool;

const RECEIPT: &str = ".bkcut-android-transfer-v1.json";
type Result<T> = std::result::Result<T, String>;
fn code(value: &str) -> String {
    value.into()
}
fn id(value: &str) -> bool {
    value.len() == 32
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
fn digest(value: &str) -> bool {
    value.len() == 64
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}
fn native_error(error: transfer::MigrationError) -> String {
    format!("{:?}", error.kind)
}

#[derive(Clone, Debug, Deserialize)]
#[serde(deny_unknown_fields)]
struct Selection {
    id: String,
    namespace: String,
    receipt: String,
}
#[derive(Deserialize)]
#[serde(tag = "command", rename_all = "snake_case", deny_unknown_fields)]
enum Request {
    Protocol {
        version: u32,
    },
    Snapshot {
        version: u32,
        job: String,
        selection: Selection,
        language: String,
        models: bool,
        history: bool,
    },
    VerifyBackup {
        version: u32,
        job: String,
    },
    VerifySnapshot {
        version: u32,
        job: String,
        staged: String,
    },
    Import {
        version: u32,
        job: String,
        staged: String,
        origin: String,
    },
    VerifyImport {
        version: u32,
        job: String,
        origin: String,
    },
    CheckSelection {
        version: u32,
        selection: Selection,
    },
    VerifySelection {
        version: u32,
        selection: Selection,
    },
    Install {
        version: u32,
        selection: Selection,
    },
}
impl Request {
    fn version(&self) -> u32 {
        match self {
            Self::Protocol { version }
            | Self::Snapshot { version, .. }
            | Self::VerifyBackup { version, .. }
            | Self::VerifySnapshot { version, .. }
            | Self::Import { version, .. }
            | Self::VerifyImport { version, .. }
            | Self::CheckSelection { version, .. }
            | Self::VerifySelection { version, .. }
            | Self::Install { version, .. } => *version,
        }
    }
}

struct Layout {
    files: PathBuf,
    base: PathBuf,
}
impl Layout {
    #[cfg(target_os = "android")]
    fn current() -> Result<Self> {
        let base =
            concat_host::AppDirs::android_base().map_err(|_| code("PrivateRootUnavailable"))?;
        let files = base
            .config
            .parent()
            .ok_or_else(|| code("PrivateRootUnavailable"))?
            .to_path_buf();
        plain_directory(&files)?;
        Ok(Self {
            files,
            base: base.config,
        })
    }
    fn job(&self, job: &str) -> Result<PathBuf> {
        if !id(job) {
            return Err(code("InvalidRequest"));
        }
        let root = self
            .files
            .join("bkcut-profile-transfer-v1")
            .join("jobs")
            .join(job);
        plain_directory(&root)?;
        Ok(root)
    }
    fn input(&self, job: &str, staged: &str) -> Result<PathBuf> {
        let number = staged
            .strip_prefix("incoming-")
            .ok_or_else(|| code("InvalidRequest"))?;
        if number.is_empty()
            || number.len() > 5
            || !number.bytes().all(|b| b.is_ascii_digit())
            || number.parse::<u32>().is_err()
        {
            return Err(code("InvalidRequest"));
        }
        Ok(self.job(job)?.join(staged))
    }
    fn profile(&self, profile: &str) -> Result<PathBuf> {
        if !id(profile) {
            return Err(code("InvalidRequest"));
        }
        Ok(self.files.join("bkcut-profiles-v1").join(profile))
    }
    fn selection(&self, selection: &Selection) -> Result<ProfileSource> {
        if selection.id == "base" {
            if !selection.namespace.is_empty() || !selection.receipt.is_empty() {
                return Err(code("InvalidRequest"));
            }
            // Native initialisation normally created logs here. First-run absence is safe.
            plain_directory(&self.files)?;
            match fs::create_dir(&self.base) {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {}
                Err(_) => return Err(code("PrivateRootUnavailable")),
            }
            plain_directory(&self.base)?;
            return Ok(ProfileSource {
                config: self.base.clone(),
                data: self.base.clone(),
            });
        }
        if !id(&selection.namespace) || !digest(&selection.receipt) {
            return Err(code("InvalidRequest"));
        }
        let profile = self.profile(&selection.id)?;
        let (receipt, sha) = read_receipt(&profile)?;
        if sha != selection.receipt || receipt.purpose != TransferPurpose::Imported {
            return Err(code("ProfileReceiptChanged"));
        }
        let config = profile.join("config");
        let data = profile.join("data");
        plain_directory(&config)?;
        plain_directory(&data)?;
        Ok(ProfileSource { config, data })
    }
}

fn plain_directory(path: &Path) -> Result<()> {
    if !path.is_absolute()
        || path
            .to_str()
            .is_none_or(|p| p.split('/').any(|c| c == "." || c == ".."))
    {
        return Err(code("UnsafePath"));
    }
    for parent in path.ancestors() {
        let meta = fs::symlink_metadata(parent).map_err(|_| code("UnsafePath"))?;
        if !meta.is_dir() || meta.file_type().is_symlink() {
            return Err(code("UnsafePath"));
        }
    }
    Ok(())
}

/// The receipt is immutable; database files are allowed to contain later saved work.
/// This deliberately does not open SQLite or enforce the original file manifest.
fn read_receipt(root: &Path) -> Result<(ProfileReceipt, String)> {
    use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
    plain_directory(root)?;
    let path = root.join(RECEIPT);
    let mut file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&path)
        .map_err(|_| code("ProfileReceiptChanged"))?;
    let before = file.metadata().map_err(|_| code("ProfileReceiptChanged"))?;
    if !before.is_file() || before.nlink() != 1 || before.len() > 8 * 1024 * 1024 {
        return Err(code("ProfileReceiptChanged"));
    }
    let mut bytes = Vec::new();
    Read::by_ref(&mut file)
        .take(8 * 1024 * 1024 + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| code("ProfileReceiptChanged"))?;
    let after = file.metadata().map_err(|_| code("ProfileReceiptChanged"))?;
    let named = fs::symlink_metadata(&path).map_err(|_| code("ProfileReceiptChanged"))?;
    if bytes.len() as u64 != before.len()
        || after.len() != before.len()
        || before.mtime() != after.mtime()
        || before.mtime_nsec() != after.mtime_nsec()
        || named.file_type().is_symlink()
        || named.dev() != before.dev()
        || named.ino() != before.ino()
        || named.nlink() != 1
    {
        return Err(code("ProfileReceiptChanged"));
    }
    let receipt: ProfileReceipt =
        serde_json::from_slice(&bytes).map_err(|_| code("ProfileReceiptChanged"))?;
    let platform = if cfg!(target_os = "android") {
        "android"
    } else {
        "synthetic-host"
    };
    if receipt.protocol != "bkcut-android-profile-transfer"
        || receipt.schema_version != 1
        || receipt.source_platform != platform
        || !receipt.credentials_require_reauthorization
        || receipt.external_projects_copied
        || receipt.activation_performed
        || !receipt.session_recovery_required
        || !receipt.automation_reauthorization_required
        || !receipt.project_locations_preserved
        || MobilePreferences::new(&receipt.mobile_ui.language).is_err()
    {
        return Err(code("UnsupportedSnapshot"));
    }
    Ok((receipt, format!("{:x}", Sha256::digest(&bytes))))
}
fn summary(root: &Path, receipt: &ProfileReceipt) -> Result<Value> {
    let (stored, hash) = read_receipt(root)?;
    if stored != *receipt {
        return Err(code("ProfileReceiptChanged"));
    }
    Ok(
        json!({"ok":true,"receipt":hash,"language":receipt.mobile_ui.language,
        "files":receipt.files.len(),"bytes":receipt.files.iter().map(|f|f.bytes).sum::<u64>(),
        "connections":receipt.credentials.len(),"external_projects":receipt.project_paths.len()}),
    )
}
fn full(root: &Path, purpose: TransferPurpose) -> Result<ProfileReceipt> {
    let receipt = transfer::verify_snapshot(root).map_err(native_error)?;
    if receipt.purpose != purpose {
        return Err(code("UnsupportedSnapshot"));
    }
    Ok(receipt)
}

fn execute(layout: &Layout, request: Request) -> Result<Value> {
    if request.version() != 1 {
        return Err(code("UnsupportedProtocol"));
    }
    let cancel = AtomicBool::new(false);
    match request {
        Request::Protocol { .. } => Ok(json!({"ok":true,"version":1})),
        Request::Snapshot {
            job,
            selection,
            language,
            models,
            history,
            ..
        } => {
            let source = layout.selection(&selection)?;
            let plan = ProfilePlan {
                source,
                destination_parent: layout.job(&job)?,
                destination_name: "snapshot".into(),
                include_session_history: history,
                include_models: models,
                mobile_ui: MobilePreferences::new(&language).map_err(native_error)?,
            };
            let outcome = transfer::snapshot_profile(&plan, &cancel).map_err(native_error)?;
            summary(&outcome.root, &outcome.receipt)
        }
        Request::VerifyBackup { job, .. } => {
            let root = layout.job(&job)?.join("snapshot");
            let receipt = full(&root, TransferPurpose::Snapshot)?;
            summary(&root, &receipt)
        }
        Request::VerifySnapshot { job, staged, .. } => {
            let root = layout.input(&job, &staged)?;
            let receipt = full(&root, TransferPurpose::Snapshot)?;
            summary(&root, &receipt)
        }
        Request::Import {
            job,
            staged,
            origin,
            ..
        } => {
            if !digest(&origin) {
                return Err(code("InvalidRequest"));
            }
            let root = layout.input(&job, &staged)?;
            if read_receipt(&root)?.1 != origin {
                return Err(code("ProfileReceiptChanged"));
            }
            let destination = layout.files.join("bkcut-profiles-v1");
            plain_directory(&destination)?;
            let outcome = transfer::import_snapshot(&root, &destination, &job, &cancel)
                .map_err(native_error)?;
            if outcome.receipt.origin_snapshot_sha256.as_deref() != Some(&origin) {
                return Err(code("ProfileReceiptChanged"));
            }
            summary(&outcome.root, &outcome.receipt)
        }
        Request::VerifyImport { job, origin, .. } => {
            if !digest(&origin) {
                return Err(code("InvalidRequest"));
            }
            let root = layout.profile(&job)?;
            let receipt = full(&root, TransferPurpose::Imported)?;
            if receipt.origin_snapshot_sha256.as_deref() != Some(&origin) {
                return Err(code("ProfileReceiptChanged"));
            }
            summary(&root, &receipt)
        }
        Request::CheckSelection { selection, .. } => {
            layout.selection(&selection)?;
            Ok(json!({"ok":true}))
        }
        Request::VerifySelection { selection, .. } => {
            layout.selection(&selection)?;
            if selection.id != "base" {
                full(&layout.profile(&selection.id)?, TransferPurpose::Imported)?;
            }
            Ok(json!({"ok":true}))
        }
        Request::Install { selection, .. } => {
            let dirs = layout.selection(&selection)?;
            #[cfg(target_os = "android")]
            {
                // Both are process-once. No Activity recreation can select another profile.
                crate::profile_credentials::install(&selection.namespace)
                    .map_err(|_| code("RestartRequired"))?;
                concat_host::AppDirs::install_android_profile(
                    dirs.config.clone(),
                    dirs.data.clone(),
                )
                .map_err(|_| code("RestartRequired"))?;
            }
            #[cfg(not(target_os = "android"))]
            return Err(code("PlatformUnsupported"));
            #[cfg(target_os = "android")]
            Ok(json!({"ok":true,"config":dirs.config,"data":dirs.data}))
        }
    }
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_concat_editor_profile_ProfileNativeBridge_transact(
    env: *mut jni_sys::JNIEnv,
    _class: jni_sys::jclass,
    input: jni_sys::jstring,
) -> jni_sys::jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<Value> {
        // SAFETY: the VM supplies these pointers for this native invocation.
        let source = unsafe { java_string(env, input) }?;
        if source.len() > 65536 {
            return Err(code("InvalidRequest"));
        }
        let request: Request = serde_json::from_str(&source).map_err(|_| code("InvalidRequest"))?;
        execute(&Layout::current()?, request)
    }))
    .unwrap_or_else(|_| Err(code("InternalFailure")));
    let response = match result {
        Ok(value) => value,
        Err(error) => json!({"ok":false,"code":error}),
    }
    .to_string();
    let utf16 = response.encode_utf16().collect::<Vec<_>>();
    // SAFETY: utf16 remains live during NewString; JNI copies its contents.
    unsafe {
        ((**env).NewString.expect("JNI NewString"))(
            env,
            utf16.as_ptr(),
            utf16.len() as jni_sys::jsize,
        )
    }
}
#[cfg(target_os = "android")]
unsafe fn java_string(env: *mut jni_sys::JNIEnv, value: jni_sys::jstring) -> Result<String> {
    if env.is_null() || value.is_null() {
        return Err(code("InvalidRequest"));
    }
    let length = unsafe {
        ((**env)
            .GetStringLength
            .ok_or_else(|| code("InvalidRequest"))?)(env, value)
    };
    if !(0..=65536).contains(&length) {
        return Err(code("InvalidRequest"));
    }
    let chars = unsafe {
        ((**env)
            .GetStringChars
            .ok_or_else(|| code("InvalidRequest"))?)(env, value, std::ptr::null_mut())
    };
    if chars.is_null() {
        return Err(code("InvalidRequest"));
    }
    let result = String::from_utf16(unsafe { std::slice::from_raw_parts(chars, length as usize) })
        .map_err(|_| code("InvalidRequest"));
    unsafe {
        ((**env)
            .ReleaseStringChars
            .ok_or_else(|| code("InvalidRequest"))?)(env, value, chars)
    };
    result
}

#[cfg(test)]
mod tests;

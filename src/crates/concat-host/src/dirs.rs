// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! Where the app keeps what belongs to this machine rather than to a
//! project: the recents list, remembered settings, downloaded models.
//!
//! Two directories, named by the app identifier and following each
//! platform's convention for configuration and data. On macOS they are the
//! same folder. On an iPhone the settings are in the sandbox's
//! `Application Support` and the rest in its `Caches`. On Windows the
//! settings roam (`%APPDATA%`) and the models and caches stay on the
//! machine (`%LOCALAPPDATA%`), since gigabytes of model have no business
//! following a domain profile to every PC it logs into. On Linux they
//! follow the XDG split.
//!
//! Or one directory, chosen by the person running the app: a folder named
//! `portable` beside the executable holds both, and nothing is written
//! anywhere else on the machine. That is what makes the zip a portable
//! build - unpack it on a stick, make the folder, and the settings, recents
//! and models travel with it and leave with it.

use std::path::{Path, PathBuf};
#[cfg(not(target_os = "android"))]
use std::sync::OnceLock;

#[cfg(not(target_os = "android"))]
static PROCESS_DIRS: OnceLock<Result<AppDirs, String>> = OnceLock::new();

#[cfg(not(target_os = "android"))]
fn resolve_once(
    selected: &OnceLock<Result<AppDirs, String>>,
    base: impl FnOnce() -> Result<AppDirs, String>,
) -> Result<AppDirs, String> {
    selected
        .get_or_init(|| crate::profile_activation::locate(base()?))
        .clone()
}

/// The approved independent product identity. The default isolated build
/// retains its existing data-folder name so this review does not reset tests.
pub const PRODUCT_IDENTIFIER: &str = "com.beyondchenlin.bkcut";
pub const IDENTIFIER: &str = if PRODUCT_IDENTITY_BUILD {
    PRODUCT_IDENTIFIER
} else {
    "app.concat.editor"
};

/// The identifier builds of `main` used between 2026-10-26 and
/// 2026-11-04, never released. Those builds moved the folder to it and
/// left a link at the old name, which [`IDENTIFIER`] now finds again;
/// [`adopt`] moves the folder back where there is no link.
#[cfg(test)]
const FORMER_IDENTIFIER: &str = "org.standalones.concat";

/// The app's own directories on this machine.
#[derive(Clone, Debug)]
pub struct AppDirs {
    /// Small state: recents, remembered settings, the template library.
    pub config: PathBuf,
    /// Large state: downloaded models.
    pub data: PathBuf,
}

impl AppDirs {
    /// The default build remains isolated, independently of release optimisation.
    pub const fn is_isolated_build() -> bool {
        SYNC_TEST_BUILD
    }

    pub const fn data_identifier() -> &'static str {
        IDENTIFIER
    }

    #[cfg(target_os = "android")]
    pub const fn android_application_id() -> &'static str {
        if PRODUCT_IDENTITY_BUILD {
            PRODUCT_IDENTIFIER
        } else {
            SYNC_TEST_PACKAGE
        }
    }

    /// The platform's directories for this app, created lazily by whoever
    /// writes into them - or the `portable` folder beside the executable,
    /// when there is one.
    pub fn locate() -> Result<AppDirs, String> {
        #[cfg(target_os = "android")]
        {
            if let Some(selected) = ANDROID_SELECTED_DIRS.get() {
                return Ok(selected.clone());
            }
            Self::locate_base()
        }
        #[cfg(not(target_os = "android"))]
        {
            // A scheduled desktop switch takes effect in the next process.
            // Every subsystem in this process keeps the startup choice.
            resolve_once(&PROCESS_DIRS, Self::locate_base)
        }
    }

    /// The installation's original directories before an imported profile is
    /// selected. Migration and rollback retain this independent anchor.
    pub fn locate_base() -> Result<AppDirs, String> {
        if SYNC_TEST_BUILD {
            sync_test_dirs()
        } else {
            product_dirs()
        }
    }

    /// The platform-selected private base, independent of a restored profile.
    #[cfg(target_os = "android")]
    pub fn android_base() -> Result<AppDirs, String> {
        android_private_dirs(Self::android_application_id())
    }

    /// Called once by the private startup protocol before any engine is created.
    /// An activity recreation cannot change the process selection.
    #[cfg(target_os = "android")]
    pub fn install_android_profile(config: PathBuf, data: PathBuf) -> Result<AppDirs, String> {
        let base = Self::android_base()?;
        let files = base.config.parent().ok_or("private base has no parent")?;
        let original = config == base.config && data == base.data;
        let imported = config.file_name().and_then(|v| v.to_str()) == Some("config")
            && data.file_name().and_then(|v| v.to_str()) == Some("data")
            && config.parent() == data.parent()
            && config.parent().and_then(Path::parent)
                == Some(files.join("bkcut-profiles-v1").as_path())
            && config
                .parent()
                .and_then(Path::file_name)
                .and_then(|v| v.to_str())
                .is_some_and(|v| {
                    v.len() == 32
                        && v.bytes()
                            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
                });
        if !original && !imported {
            return Err("invalid private profile selection".into());
        }
        for path in [&config, &data] {
            plain_dir(path)?;
        }
        let selected = AppDirs { config, data };
        if let Some(current) = ANDROID_SELECTED_DIRS.get() {
            return if current.config == selected.config && current.data == selected.data {
                Ok(current.clone())
            } else {
                Err("profile selection requires a new process".into())
            };
        }
        let _ = ANDROID_SELECTED_DIRS.set(selected.clone());
        let current = ANDROID_SELECTED_DIRS
            .get()
            .ok_or("profile selection unavailable")?;
        if current.config != selected.config || current.data != selected.data {
            return Err("profile selection requires a new process".into());
        }
        Ok(current.clone())
    }

    /// Both directories under one root. For tests, and for anyone running
    /// a portable build out of a folder.
    pub fn under(root: &Path) -> AppDirs {
        AppDirs {
            config: root.to_path_buf(),
            data: root.to_path_buf(),
        }
    }

    /// The effect packages and looks the user imported, each in a folder
    /// of its own. Read by the window, and by every process that draws
    /// the edit apart from it: an export's worker, an agent's server.
    pub fn effects(&self) -> PathBuf {
        self.config.join("effects")
    }

    /// Where what the user made and cannot download again is kept - the
    /// Audio page's own sounds, the voices they cloned: `data` everywhere
    /// but an iPhone, whose `data` is `Caches`, which the phone may empty
    /// when it runs short of space and does not back up. There it is
    /// `config`, `Application Support`, which it keeps.
    pub fn library(&self) -> PathBuf {
        if cfg!(target_os = "ios") {
            self.config.clone()
        } else {
            self.data.clone()
        }
    }
}

#[cfg(target_os = "android")]
static ANDROID_SELECTED_DIRS: std::sync::OnceLock<AppDirs> = std::sync::OnceLock::new();

// Intentionally compile-time, with no runtime switch to the installed paths.
const PRODUCT_IDENTITY_BUILD: bool = cfg!(bkcut_product_identity);
const SYNC_TEST_BUILD: bool = !PRODUCT_IDENTITY_BUILD;
#[cfg(target_os = "android")]
const SYNC_TEST_PACKAGE: &str = "com.beyondchenlin.bkcut.synctest";
#[cfg(not(target_os = "android"))]
const SYNC_ROOT_NAME: &str = "bkcut-sync-test-data";
#[cfg(not(target_os = "android"))]
const SYNC_ROOT_MARKER: &str = "BK CUT isolated sync data v1";

/// Independent product storage: selecting it never adopts or moves an old root.
#[cfg(not(target_os = "android"))]
fn product_dirs() -> Result<AppDirs, String> {
    if let Some(portable) = portable_root() {
        return product_dirs_under(&portable, &portable);
    }
    match convention(std::env::consts::OS) {
        Convention::Apple => {
            let library = home()?.join("Library");
            let config = library.join("Application Support");
            let data = if cfg!(target_os = "ios") {
                library.join("Caches")
            } else {
                config.clone()
            };
            product_dirs_under(&config, &data)
        }
        Convention::Windows => {
            let config = std::env::var_os("APPDATA")
                .map(PathBuf::from)
                .ok_or_else(|| "APPDATA is not set".to_owned())?;
            let data = std::env::var_os("LOCALAPPDATA")
                .map(PathBuf::from)
                .unwrap_or_else(|| config.clone());
            product_dirs_under(&config, &data)
        }
        Convention::Xdg => {
            let base = |name: &str| {
                std::env::var_os(name)
                    .map(PathBuf::from)
                    .filter(|p| p.is_absolute())
            };
            let config = match base("XDG_CONFIG_HOME") {
                Some(path) => path,
                None => home()?.join(".config"),
            };
            let data = match base("XDG_DATA_HOME") {
                Some(path) => path,
                None => home()?.join(".local/share"),
            };
            product_dirs_under(&config, &data)
        }
    }
}

#[cfg(target_os = "android")]
fn product_dirs() -> Result<AppDirs, String> {
    android_private_dirs(PRODUCT_IDENTIFIER)
}

/// Pure name selection plus checks of the selected product paths. No creation,
/// old-name search, content reads, adoption, copying, or moving occurs here.
#[cfg(not(target_os = "android"))]
fn product_dirs_under(config_base: &Path, data_base: &Path) -> Result<AppDirs, String> {
    if !config_base.is_absolute() || !data_base.is_absolute() {
        return Err("product directory bases must be absolute".into());
    }
    let dirs = AppDirs {
        config: config_base.join(PRODUCT_IDENTIFIER),
        data: data_base.join(PRODUCT_IDENTIFIER),
    };
    for path in [&dirs.config, &dirs.data] {
        match std::fs::symlink_metadata(path) {
            Ok(meta) => {
                if !meta.is_dir() || meta.file_type().is_symlink() {
                    return Err("product directory must be an ordinary directory".into());
                }
                #[cfg(windows)]
                {
                    use std::os::windows::fs::MetadataExt;
                    if meta.file_attributes() & 0x400 != 0 {
                        return Err("linked product directory is forbidden".into());
                    }
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
            Err(_) => return Err("product directory could not be checked".into()),
        }
    }
    Ok(dirs)
}

fn plain_dir(path: &Path) -> Result<(), String> {
    if !path.is_absolute() || !path.is_dir() {
        return Err("sync test directory must be an existing absolute directory".into());
    }
    for parent in path.ancestors().filter(|path| path.has_root()) {
        let meta = std::fs::symlink_metadata(parent).map_err(|e| e.to_string())?;
        if meta.file_type().is_symlink() {
            return Err("linked sync test directory is forbidden".into());
        }
        #[cfg(windows)]
        {
            use std::os::windows::fs::MetadataExt;
            if meta.file_attributes() & 0x400 != 0 {
                return Err("reparse-point sync test directory is forbidden".into());
            }
        }
    }
    Ok(())
}

#[cfg(not(target_os = "android"))]
fn checked_sync_root(root: &Path) -> Result<AppDirs, String> {
    plain_dir(root)?;
    if root.file_name().and_then(|name| name.to_str()) != Some(SYNC_ROOT_NAME) {
        return Err("use a dedicated bkcut-sync-test-data directory".into());
    }
    let marker = root.join(".bkcut-sync-test");
    let meta = std::fs::symlink_metadata(&marker).map_err(|_| "sync test marker is missing")?;
    if !meta.is_file() || meta.file_type().is_symlink() {
        return Err("invalid sync test marker".into());
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        if meta.file_attributes() & 0x400 != 0 {
            return Err("linked sync test marker is forbidden".into());
        }
    }
    if std::fs::read_to_string(&marker)
        .map_err(|e| e.to_string())?
        .trim()
        != SYNC_ROOT_MARKER
    {
        return Err("invalid sync test marker content".into());
    }
    let folder = root.join(IDENTIFIER);
    // No legacy-name search, links, adoption or migration in this path.
    if folder.exists() || std::fs::symlink_metadata(&folder).is_ok() {
        plain_dir(&folder)?;
    }
    Ok(AppDirs::under(&folder))
}

#[cfg(not(target_os = "android"))]
fn sync_test_dirs() -> Result<AppDirs, String> {
    let root = std::env::var_os("BK_CUT_SYNC_TEST_ROOT")
        .ok_or("BK CUT isolated sync build: dedicated test root is required")?;
    checked_sync_root(Path::new(&root))
}

#[cfg(target_os = "android")]
fn sync_test_dirs() -> Result<AppDirs, String> {
    android_private_dirs(SYNC_TEST_PACKAGE)
}

#[cfg(target_os = "android")]
fn android_private_dirs(application_id: &str) -> Result<AppDirs, String> {
    let config =
        std::env::var_os("XDG_CONFIG_HOME").ok_or("missing private Android files directory")?;
    let data = std::env::var_os("XDG_DATA_HOME").ok_or("missing private Android data directory")?;
    if config != data {
        return Err("one private Android files directory is required".into());
    }
    let root = std::fs::canonicalize(PathBuf::from(config)).map_err(|e| e.to_string())?;
    let private = root.file_name().and_then(|name| name.to_str()) == Some("files")
        && root
            .parent()
            .and_then(Path::file_name)
            .and_then(|name| name.to_str())
            == Some(application_id)
        && root.starts_with("/data");
    if !private {
        return Err("not the selected Android application private files directory".into());
    }
    plain_dir(&root)?;
    let folder = root.join(IDENTIFIER);
    if folder.exists() || std::fs::symlink_metadata(&folder).is_ok() {
        plain_dir(&folder)?;
    }
    Ok(AppDirs::under(&folder))
}

/// The folders under `data`, each named where it is made: models, caches
/// and logs. What is not listed is the settings', and stays in `config`.
#[cfg(test)]
const DATA_FOLDERS: [&str; 10] = [
    "cutout-models",  // concat-vision, models.rs
    "whisper-models", // concat-speech, transcribe.rs
    "tts-models",     // concat-speech, tts.rs
    "cards",          // concat, studio.rs
    "titles",         // titles.rs
    "updates",        // updates.rs
    "logs",           // logs.rs
    "audio",          // sounds.rs: the Audio page's own sounds; see `library`
    "voices",         // voices.rs: saved cloned voices; see `library`
    "sounds",         // sounds.rs: Concat's sounds, downloaded on first use
];

/// Moves what an older build kept under `from` - Windows kept models and
/// settings in one roaming folder - into `to`, once: a folder already at
/// `to` is left alone. A rename, so nothing is copied when both are on one
/// volume, as %APPDATA% and %LOCALAPPDATA% are; a folder that will not move
/// stays behind, and is downloaded or rebuilt again where it is now looked
/// for.
#[cfg(test)]
fn move_data(from: &Path, to: &Path) {
    if from == to {
        return;
    }
    for name in DATA_FOLDERS {
        let (old, new) = (from.join(name), to.join(name));
        if old.is_dir() && !new.exists() {
            let _ = std::fs::create_dir_all(to);
            let _ = std::fs::rename(&old, &new);
        }
    }
}

/// Moves the folder the former identifier named, beside `folder`, to
/// `folder`, once: the settings, recents, models and the user's own sounds
/// and voices of every build before the rename, so an update does not
/// open on an empty app and fetch every model again. Nothing happens when
/// `folder` exists already or there is nothing to move.
///
/// A link is left where the old folder was, to the new one: a project
/// that took a sound from the Audio page or a saved voice holds its path,
/// under the old name, and finds it through the link. A symbolic link on
/// a Mac and on Linux, a directory junction on Windows, which needs no
/// rights a symbolic link would. A folder that will not move - another
/// volume, something holding it open - is left where it is, and the app
/// starts afresh beside it rather than not at all.
#[cfg(test)]
fn adopt(folder: &Path) {
    let (Some(parent), Some(name)) = (folder.parent(), folder.file_name()) else {
        return;
    };
    if name != IDENTIFIER || folder.exists() {
        return;
    }
    let former = parent.join(FORMER_IDENTIFIER);
    if !former.is_dir() || former.is_symlink() {
        return;
    }
    if let Err(error) = std::fs::rename(&former, folder) {
        log::warn!(
            "could not move {} to {}: {error}",
            former.display(),
            folder.display()
        );
        return;
    }
    if let Err(error) = link(folder, &former) {
        log::warn!("could not leave a link at {}: {error}", former.display());
    }
}

#[cfg(all(test, unix))]
fn link(target: &Path, at: &Path) -> std::io::Result<()> {
    std::os::unix::fs::symlink(target, at)
}

#[cfg(all(test, windows))]
fn link(target: &Path, at: &Path) -> std::io::Result<()> {
    use std::os::windows::process::CommandExt;
    /// No console window flashing up behind the app's for it.
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let status = std::process::Command::new("cmd")
        .args(["/C", "mklink", "/J"])
        .arg(at)
        .arg(target)
        .creation_flags(CREATE_NO_WINDOW)
        .status()?;
    if status.success() {
        Ok(())
    } else {
        Err(std::io::Error::other(format!(
            "mklink /J answered {status}"
        )))
    }
}

#[cfg(all(test, not(any(unix, windows))))]
fn link(_target: &Path, _at: &Path) -> std::io::Result<()> {
    Ok(())
}

/// Which platform's rule names the directories.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Convention {
    /// `~/Library/Application Support`, both directories in one.
    Apple,
    /// `%APPDATA%` for the settings, `%LOCALAPPDATA%` for the rest.
    Windows,
    /// The XDG bases, or their defaults under the home directory.
    Xdg,
}

/// The convention for `os`, as `std::env::consts::OS` names it.
///
/// An iPhone is Apple's, as a Mac is: its `HOME` is the app's sandbox,
/// where `Library` is the app's own and the top of the container is not a
/// place the app may make folders. It used to fall through to the XDG branch, and the
/// settings, the recents and the log went to `~/.config` and
/// `~/.local/share`. https://github.com/jub0t/Concat/issues/299
fn convention(os: &str) -> Convention {
    match os {
        "macos" | "ios" => Convention::Apple,
        "windows" => Convention::Windows,
        _ => Convention::Xdg,
    }
}

/// Apple's directories under `home`. A Mac keeps both in one folder in
/// `Application Support`. An iPhone keeps the settings there and the rest -
/// models, caches, logs, every one of them made again or downloaded again
/// when missing - in `Caches`, which the phone does not back up to iCloud
/// and may empty when it runs short of space.
#[cfg(test)]
fn apple(home: &Path, phone: bool) -> AppDirs {
    let library = home.join("Library");
    let config = library.join("Application Support").join(IDENTIFIER);
    let data = if phone {
        library.join("Caches").join(IDENTIFIER)
    } else {
        config.clone()
    };
    AppDirs { config, data }
}

/// The `portable` folder beside the executable, when someone has made one.
/// A folder rather than a marker file, because it *is* where everything
/// then goes, and its presence is the whole of the switch: no flag, no
/// setting, nothing to remember. A phone's executable has no such
/// neighbour, and the desktop's never has one unless a person put it there.
fn portable_root() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    let folder = exe.parent()?.join("portable");
    folder.is_dir().then_some(folder)
}

fn home() -> Result<PathBuf, String> {
    std::env::var_os("HOME")
        .or_else(|| std::env::var_os("USERPROFILE"))
        .map(PathBuf::from)
        .ok_or_else(|| "could not locate the home directory".to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_product_identity_requires_explicit_build_selection() {
        assert_eq!(AppDirs::is_isolated_build(), !cfg!(bkcut_product_identity));
        assert_eq!(
            AppDirs::data_identifier(),
            if cfg!(bkcut_product_identity) {
                "com.beyondchenlin.bkcut"
            } else {
                "app.concat.editor"
            }
        );
    }

    #[cfg(not(target_os = "android"))]
    #[test]
    fn selecting_product_directories_does_not_adopt_or_move_old_data() {
        let temp = tempfile::tempdir().unwrap();
        let config = temp.path().join("roaming");
        let data = temp.path().join("local");
        for base in [&config, &data] {
            for old in ["app.concat.editor", "org.standalones.concat"] {
                let legacy = base.join(old).join("cutout-models");
                std::fs::create_dir_all(&legacy).unwrap();
                std::fs::write(legacy.join("keep"), b"unchanged old data").unwrap();
            }
        }
        let selected = product_dirs_under(&config, &data).unwrap();
        assert_eq!(selected.config, config.join(PRODUCT_IDENTIFIER));
        assert_eq!(selected.data, data.join(PRODUCT_IDENTIFIER));
        assert!(!selected.config.exists());
        assert!(!selected.data.exists());
        for base in [&config, &data] {
            for old in ["app.concat.editor", "org.standalones.concat"] {
                assert_eq!(
                    std::fs::read(base.join(old).join("cutout-models/keep")).unwrap(),
                    b"unchanged old data"
                );
            }
        }
    }

    #[cfg(not(target_os = "android"))]
    #[test]
    fn product_roots_reject_relative_paths_and_existing_files() {
        let temp = tempfile::tempdir().unwrap();
        assert!(product_dirs_under(Path::new("relative"), temp.path()).is_err());
        std::fs::write(temp.path().join(PRODUCT_IDENTIFIER), b"not a directory").unwrap();
        assert!(product_dirs_under(temp.path(), temp.path()).is_err());
    }

    #[cfg(all(unix, not(target_os = "android")))]
    #[test]
    fn product_roots_do_not_follow_a_link_to_old_data() {
        let temp = tempfile::tempdir().unwrap();
        let old = temp.path().join("app.concat.editor");
        std::fs::create_dir(&old).unwrap();
        std::os::unix::fs::symlink(&old, temp.path().join(PRODUCT_IDENTIFIER)).unwrap();
        assert!(product_dirs_under(temp.path(), temp.path()).is_err());
        assert!(old.is_dir());
    }

    #[cfg(not(target_os = "android"))]
    #[test]
    fn a_scheduled_profile_switch_keeps_the_current_process_directories() {
        let temp = tempfile::tempdir().unwrap();
        let base = AppDirs::under(temp.path());
        let selected = OnceLock::new();
        let opened = resolve_once(&selected, || Ok(base.clone())).unwrap();
        let root = base
            .config
            .join(crate::profile_activation::PROFILES)
            .join("next");
        std::fs::create_dir_all(root.join("config")).unwrap();
        std::fs::create_dir_all(root.join("data")).unwrap();
        std::fs::write(root.join(".bkcut-profile-v1.json"), br#"{"schema_version":1,"session_recovery_required":true,"automation_reauthorization_required":true,"project_locations_preserved":true}"#).unwrap();
        crate::profile_activation::activate(&base, "next").unwrap();
        let still_open = resolve_once(&selected, || Ok(base.clone())).unwrap();
        assert_eq!(still_open.config, opened.config);
        assert_eq!(still_open.data, opened.data);
        let next_process = resolve_once(&OnceLock::new(), || Ok(base.clone())).unwrap();
        assert_eq!(next_process.config, root.join("config"));
        assert_eq!(next_process.data, root.join("data"));
    }

    #[cfg(not(target_os = "android"))]
    #[test]
    fn intermediate_root_requires_explicit_marker_and_never_adopts() {
        let tmp = tempfile::tempdir().expect("isolated root");
        let root = tmp.path().join(SYNC_ROOT_NAME);
        std::fs::create_dir(&root).unwrap();
        assert!(checked_sync_root(tmp.path()).is_err());
        assert!(checked_sync_root(&root).is_err());
        std::fs::write(root.join(".bkcut-sync-test"), "wrong").unwrap();
        assert!(checked_sync_root(&root).is_err());
        std::fs::write(root.join(".bkcut-sync-test"), SYNC_ROOT_MARKER).unwrap();
        let old = root.join(FORMER_IDENTIFIER);
        std::fs::create_dir(&old).unwrap();
        let dirs = checked_sync_root(&root).unwrap();
        assert_eq!(dirs.config, root.join(IDENTIFIER));
        assert_eq!(dirs.data, dirs.config);
        assert!(old.is_dir());
        assert!(!dirs.config.exists());
    }

    #[test]
    fn the_directories_are_named_by_the_identifier() {
        let dirs = AppDirs::locate().expect("locates");
        assert!(dirs.config.ends_with(IDENTIFIER));
        assert!(dirs.data.ends_with(IDENTIFIER));
        assert!(dirs.config.is_absolute());
    }

    /// A Mac and an iPhone keep their directories where Apple says to;
    /// Android and Linux take the XDG bases.
    #[test]
    fn an_iphone_follows_apples_convention() {
        assert_eq!(convention("ios"), Convention::Apple);
        assert_eq!(convention("macos"), Convention::Apple);
        assert_eq!(convention("windows"), Convention::Windows);
        assert_eq!(convention("android"), Convention::Xdg);
        assert_eq!(convention("linux"), Convention::Xdg);
    }

    #[test]
    fn a_mac_keeps_one_folder_and_an_iphone_caches_the_rest() {
        let home = Path::new("/home");
        let mac = apple(home, false);
        let support = home
            .join("Library")
            .join("Application Support")
            .join(IDENTIFIER);
        assert_eq!((&mac.config, &mac.data), (&support, &support));
        let phone = apple(home, true);
        assert_eq!(phone.config, support);
        assert_eq!(
            phone.data,
            home.join("Library").join("Caches").join(IDENTIFIER)
        );
    }

    /// A folder under the former identifier moves to the new name with
    /// everything in it, once, and its old path still reaches it.
    #[test]
    fn the_former_identifiers_folder_is_adopted() {
        let root = std::env::temp_dir().join(format!("concat-adopt-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let former = root.join(FORMER_IDENTIFIER);
        std::fs::create_dir_all(former.join("voices")).unwrap();
        std::fs::write(former.join("settings.json"), b"{}").unwrap();
        std::fs::write(former.join("voices").join("me.wav"), b"voice").unwrap();

        let folder = root.join(IDENTIFIER);
        adopt(&folder);
        assert!(folder.join("settings.json").is_file());
        assert!(folder.join("voices").join("me.wav").is_file());
        // A project's path under the old name still finds the file.
        assert_eq!(
            std::fs::read(former.join("voices").join("me.wav")).unwrap(),
            b"voice"
        );

        // Run again, nothing changes; and a folder already there is left be.
        adopt(&folder);
        assert!(folder.join("settings.json").is_file());
        let _ = std::fs::remove_dir_all(&root);
    }

    /// An older layout's models move to the new home once, and the settings
    /// beside them stay where they were.
    #[test]
    fn the_models_move_and_the_settings_stay() {
        let root = std::env::temp_dir().join(format!("concat-dirs-{}", std::process::id()));
        let (roaming, local) = (root.join("roaming"), root.join("local"));
        std::fs::create_dir_all(roaming.join("whisper-models")).unwrap();
        std::fs::write(roaming.join("whisper-models").join("base.bin"), b"model").unwrap();
        std::fs::write(roaming.join("settings.json"), b"{}").unwrap();

        move_data(&roaming, &local);
        assert!(local.join("whisper-models").join("base.bin").is_file());
        assert!(!roaming.join("whisper-models").exists());
        assert!(roaming.join("settings.json").is_file());
        assert!(!local.join("settings.json").exists());

        // A second run finds them moved and changes nothing.
        move_data(&roaming, &local);
        assert!(local.join("whisper-models").join("base.bin").is_file());
        let _ = std::fs::remove_dir_all(&root);
    }
}

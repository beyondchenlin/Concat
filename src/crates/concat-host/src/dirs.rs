// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! Where the app keeps what belongs to this machine rather than to a
//! project: the recents list, remembered settings, downloaded models.
//!
//! Two directories, named by the app identifier and following each
//! platform's convention for configuration and data. On macOS they are the
//! same folder. On Windows the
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
pub const PRODUCT_IDENTIFIER: &str = if cfg!(bkcut_android_beta) {
    "com.beyondchenlin.bkcut.beta"
} else {
    "com.beyondchenlin.bkcut"
};
/// Directory namespace selected at build time.
pub const IDENTIFIER: &str = if PRODUCT_IDENTITY_BUILD {
    PRODUCT_IDENTIFIER
} else {
    "app.concat.editor"
};

// Historical upstream identity used solely in isolated regression fixtures.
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

    /// Return the application identifier used for local storage.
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

    /// The effect packages of the library's packs, fetched and kept by
    /// the app itself, each in a folder of its own: see `packs`. In
    /// `data`, as everything that can be downloaded again is; read by
    /// every process that reads [`AppDirs::effects`].
    pub fn packs(&self) -> PathBuf {
        self.data.join("packs")
    }

    /// The caption styles the user installed, each in a folder of its
    /// own holding its `caption.toml`; see `caption_styles`.
    pub fn caption_styles(&self) -> PathBuf {
        self.config.join("caption-styles")
    }

    /// Where what the user made and cannot download again is kept - the
    /// Audio page's own sounds, the voices they cloned: in `data`.
    pub fn library(&self) -> PathBuf {
        self.data.clone()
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
fn convention(os: &str) -> Convention {
    match os {
        "macos" => Convention::Apple,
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

/// `path` as a program outside this one finds it. They are the same,
/// except in the Microsoft Store's package: Windows keeps what a packaged
/// app writes under AppData in the package's own folder and shows it to
/// the app alone, so the file manager, handed the path the app uses, finds
/// nothing there.
pub fn seen_from_outside(path: &Path) -> PathBuf {
    let base = |variable: &str| std::env::var_os(variable).map(PathBuf::from);
    let kept = package_family()
        .and_then(|family| in_package(path, &family, base("LOCALAPPDATA"), base("APPDATA")));
    match kept {
        // A file the app found there and did not write is where it was.
        Some(kept) if kept.exists() => kept,
        _ => path.to_path_buf(),
    }
}

/// Where the package `family` keeps its own copy of `path`, if `path` is
/// under one of the two AppData folders.
fn in_package(
    path: &Path,
    family: &str,
    local: Option<PathBuf>,
    roaming: Option<PathBuf>,
) -> Option<PathBuf> {
    let local = local?;
    let cache = local.join("Packages").join(family).join("LocalCache");
    if let Ok(rest) = path.strip_prefix(&local) {
        return Some(cache.join("Local").join(rest));
    }
    let rest = path.strip_prefix(roaming?).ok()?;
    Some(cache.join("Roaming").join(rest))
}

/// The family name of the package this process runs in, and None for an
/// ordinary install.
#[cfg(windows)]
fn package_family() -> Option<String> {
    use windows_sys::Win32::Foundation::ERROR_SUCCESS;
    use windows_sys::Win32::Storage::Packaging::Appx::GetCurrentPackageFamilyName;

    // A family name is at most 64 characters and its terminator.
    let mut name = [0u16; 128];
    let mut length = name.len() as u32;
    // SAFETY: `name` has room for the `length` characters it is said to.
    let status = unsafe { GetCurrentPackageFamilyName(&mut length, name.as_mut_ptr()) };
    if status != ERROR_SUCCESS {
        return None;
    }
    // The length that comes back counts the terminator.
    let name = name.get(..(length as usize).saturating_sub(1))?;
    String::from_utf16(name).ok()
}

#[cfg(not(windows))]
fn package_family() -> Option<String> {
    None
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

    /// A Mac keeps its directories where Apple says to; Android and Linux
    /// take the XDG bases.
    #[test]
    fn each_platform_follows_its_convention() {
        assert_eq!(convention("macos"), Convention::Apple);
        assert_eq!(convention("windows"), Convention::Windows);
        assert_eq!(convention("android"), Convention::Xdg);
        assert_eq!(convention("linux"), Convention::Xdg);
    }

    #[test]
    fn a_mac_keeps_one_folder() {
        let home = Path::new("/home");
        let mac = apple(home, false);
        let support = home
            .join("Library")
            .join("Application Support")
            .join(IDENTIFIER);
        assert_eq!((&mac.config, &mac.data), (&support, &support));
    }

    /// The Store's package keeps both AppData folders in its own, and
    /// nothing else moves.
    #[test]
    fn a_packages_appdata_is_found_from_outside() {
        let user = Path::new("/users/ada");
        let local = user.join("Local");
        let roaming = user.join("Roaming");
        let find =
            |path: &Path| in_package(path, "a.b_c", Some(local.clone()), Some(roaming.clone()));
        let cache = local.join("Packages").join("a.b_c").join("LocalCache");
        assert_eq!(
            find(&local.join("app").join("logs")),
            Some(cache.join("Local").join("app").join("logs"))
        );
        assert_eq!(
            find(&roaming.join("app").join("prefs.json")),
            Some(cache.join("Roaming").join("app").join("prefs.json"))
        );
        assert_eq!(find(&user.join("Videos").join("cut.mp4")), None);
        // Not in a package, as this test is not, a path is itself.
        assert_eq!(seen_from_outside(&local), local);
    }

    #[test]
    fn a_phone_keeps_rebuildable_files_out_of_its_settings_directory() {
        let home = Path::new("/home");
        let phone = apple(home, true);
        assert_eq!(
            phone.config,
            home.join("Library/Application Support").join(IDENTIFIER)
        );
        assert_eq!(phone.data, home.join("Library/Caches").join(IDENTIFIER));
    }

    #[cfg(not(target_os = "android"))]
    #[test]
    fn a_former_identity_is_never_adopted_even_if_the_product_already_exists() {
        let root = tempfile::tempdir().unwrap();
        let former = root.path().join(FORMER_IDENTIFIER);
        std::fs::create_dir_all(former.join("voices")).unwrap();
        std::fs::write(former.join("settings.json"), b"old settings").unwrap();
        std::fs::write(former.join("voices/me.wav"), b"old voice").unwrap();
        let target = root.path().join(PRODUCT_IDENTIFIER);
        std::fs::create_dir(&target).unwrap();
        std::fs::write(target.join("settings.json"), b"product settings").unwrap();
        for _ in 0..2 {
            let dirs = product_dirs_under(root.path(), root.path()).unwrap();
            assert_eq!(dirs.config, target);
            assert_eq!(
                std::fs::read(dirs.config.join("settings.json")).unwrap(),
                b"product settings"
            );
            assert_eq!(
                std::fs::read(former.join("settings.json")).unwrap(),
                b"old settings"
            );
            assert_eq!(
                std::fs::read(former.join("voices/me.wav")).unwrap(),
                b"old voice"
            );
            assert!(!target.join("voices").exists());
            assert!(
                !std::fs::symlink_metadata(&former)
                    .unwrap()
                    .file_type()
                    .is_symlink()
            );
        }
    }

    #[cfg(not(target_os = "android"))]
    #[test]
    fn selecting_separate_data_does_not_move_old_models_or_settings() {
        let root = tempfile::tempdir().unwrap();
        let roaming = root.path().join("roaming");
        let local = root.path().join("local");
        let old = roaming.join(FORMER_IDENTIFIER);
        std::fs::create_dir_all(old.join("whisper-models")).unwrap();
        std::fs::create_dir(&local).unwrap();
        std::fs::write(old.join("whisper-models/base.bin"), b"model").unwrap();
        std::fs::write(old.join("settings.json"), b"old settings").unwrap();
        for _ in 0..2 {
            let selected = product_dirs_under(&roaming, &local).unwrap();
            assert_eq!(selected.config, roaming.join(PRODUCT_IDENTIFIER));
            assert_eq!(selected.data, local.join(PRODUCT_IDENTIFIER));
            assert_eq!(
                std::fs::read(old.join("whisper-models/base.bin")).unwrap(),
                b"model"
            );
            assert_eq!(
                std::fs::read(old.join("settings.json")).unwrap(),
                b"old settings"
            );
            assert!(!selected.config.exists() && !selected.data.exists());
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
//! Explicit profile copying and next-launch selection from Settings.

use crate::host::{Shell, spawn_long};
use crate::i18n::{t, tf};
use crate::ui::{App, ProfileCandidate, ProfileMigrationUi};
use concat_agent::profile_migration::{Failure, ProfileSource, verify_profile};
use concat_host::{AppDirs, profile_activation};
use slint::{ComponentHandle, Model, ModelRc, VecModel};
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};

enum Attempt {
    Activated(usize),
    Copied(String),
    Failed(Failure, Option<PathBuf>),
    CurrentSource,
}

fn failure_text(failure: Failure) -> String {
    match failure {
        Failure::Cancelled => t("bkcut.migration.cancelled"),
        Failure::SourceBusy => t("bkcut.migration.sourceBusy"),
        Failure::SourceChanged => t("bkcut.migration.sourceChanged"),
        Failure::InvalidSettings | Failure::InvalidConnections => {
            t("bkcut.migration.invalidConfig")
        }
        Failure::InvalidSession | Failure::InconsistentReferences | Failure::UnsupportedSchema => {
            t("bkcut.migration.invalidHistory")
        }
        Failure::LinkedOrUnsupported | Failure::InvalidPlan => t("bkcut.migration.unsafePath"),
        Failure::DestinationExists => t("bkcut.migration.targetExists"),
        Failure::Io => t("bkcut.migration.failed"),
    }
}

fn completed(app: &App, attempt: Attempt) {
    let ui = app.global::<ProfileMigrationUi>();
    ui.set_busy(false);
    ui.set_authorized(false);
    ui.set_retained_path("".into());
    match attempt {
        Attempt::Activated(omitted) => {
            ui.set_pending_profile("".into());
            ui.set_restart_pending(true);
            let mut message = format!(
                "{}\n{}",
                t("bkcut.migration.restart"),
                t("bkcut.migration.securityNotice")
            );
            if omitted != 0 {
                message.push_str(&format!("\n{}", tf("bkcut.migration.omitted", &[&omitted])));
            }
            ui.set_message(message.into());
        }
        Attempt::Copied(profile) => {
            ui.set_pending_profile(profile.into());
            ui.set_message(t("bkcut.migration.copiedNotActivated").into());
        }
        Attempt::Failed(kind, retained) => {
            ui.set_message("".into());
            ui.set_error(failure_text(kind).into());
            if let Some(path) = retained {
                ui.set_retained_path(path.to_string_lossy().as_ref().into());
            }
        }
        Attempt::CurrentSource => {
            ui.set_message("".into());
            ui.set_error(t("bkcut.migration.closeSource").into());
        }
    }
    refresh(app);
}

fn refresh(app: &App) {
    let epoch = app.global::<ProfileMigrationUi>().get_epoch();
    spawn_long(
        || {
            let base = AppDirs::locate_base()?;
            let can_rollback = profile_activation::current(&base)?.is_some();
            Ok::<_, String>((can_rollback, profile_activation::pending(&base)?))
        },
        move |_, app, _, result| {
            let ui = app.global::<ProfileMigrationUi>();
            if ui.get_epoch() != epoch || ui.get_busy() {
                return;
            }
            let Ok((can_rollback, pending)) = result else {
                return;
            };
            ui.set_can_rollback(can_rollback);
            let selected = ui.get_pending_profile().to_string();
            let rows: Vec<_> = pending
                .into_iter()
                .map(|profile| ProfileCandidate {
                    id: profile.name.into(),
                    label: profile.source_config.to_string_lossy().as_ref().into(),
                    config: profile.source_config.to_string_lossy().as_ref().into(),
                    data: profile.source_data.to_string_lossy().as_ref().into(),
                    path: profile.root.to_string_lossy().as_ref().into(),
                })
                .collect();
            let index = rows
                .iter()
                .position(|row| row.id.as_str() == selected)
                .map_or(-1, |index| index as i32);
            if let Some(row) = rows.get(index as usize) {
                ui.set_retained_path(row.path.clone());
            }
            ui.set_candidate_index(index);
            ui.set_candidate_labels(ModelRc::new(VecModel::from(
                rows.iter().map(|row| row.label.clone()).collect::<Vec<_>>(),
            )));
            ui.set_candidates(ModelRc::new(VecModel::from(rows)));
        },
    );
}

fn choose(config: bool) {
    Shell::with(|_, app| {
        let ui = app.global::<ProfileMigrationUi>();
        if ui.get_busy() {
            return;
        }
        let title = t(if config {
            "bkcut.migration.chooseConfig"
        } else {
            "bkcut.migration.chooseData"
        });
        spawn_long(
            move || crate::platform::pick_folder(&title, ""),
            move |_, app, _, chosen| {
                let Some(chosen) = chosen else {
                    return;
                };
                let ui = app.global::<ProfileMigrationUi>();
                if ui.get_busy() {
                    return;
                }
                ui.set_authorized(false);
                ui.set_epoch(ui.get_epoch().wrapping_add(1));
                ui.set_pending_profile("".into());
                ui.set_candidate_index(-1);
                ui.set_retained_path("".into());
                ui.set_error("".into());
                if config {
                    ui.set_config_source(chosen.to_string_lossy().as_ref().into());
                } else {
                    ui.set_data_source(chosen.to_string_lossy().as_ref().into());
                }
            },
        );
    });
}

pub fn install(app: &App) {
    let cancellation = Arc::new(AtomicBool::new(false));
    let ui = app.global::<ProfileMigrationUi>();
    ui.set_supported(true);
    ui.on_choose_config(|| choose(true));
    ui.on_choose_data(|| choose(false));
    ui.on_candidate_chosen(|index| {
        Shell::with(|_, app| {
            let ui = app.global::<ProfileMigrationUi>();
            if ui.get_busy() || index < 0 {
                return;
            }
            let Some(row) = ui.get_candidates().row_data(index as usize) else {
                return;
            };
            ui.set_epoch(ui.get_epoch().wrapping_add(1));
            ui.set_pending_profile(row.id);
            ui.set_candidate_index(index);
            ui.set_config_source(row.config);
            ui.set_data_source(row.data);
            ui.set_retained_path(row.path);
            ui.set_authorized(false);
            ui.set_error("".into());
            ui.set_message(t("bkcut.migration.copiedNotActivated").into());
        });
    });
    let cancel = cancellation.clone();
    ui.on_cancel(move || {
        cancel.store(true, Ordering::Release);
    });
    ui.on_begin(move || {
        Shell::with(|_, app| {
            let ui = app.global::<ProfileMigrationUi>();
            if ui.get_busy() || ui.get_restart_pending() || !ui.get_authorized() {
                return;
            }
            let source = ProfileSource {
                config: PathBuf::from(ui.get_config_source().as_str()),
                data: PathBuf::from(ui.get_data_source().as_str()),
            };
            let include_session_history = ui.get_include_history();
            let include_models = ui.get_include_models();
            cancellation.store(false, Ordering::Release);
            let cancel = cancellation.clone();
            ui.set_busy(true);
            ui.set_epoch(ui.get_epoch().wrapping_add(1));
            ui.set_pending_profile("".into());
            ui.set_candidate_index(-1);
            ui.set_error("".into());
            ui.set_message(t("bkcut.migration.copying").into());
            spawn_long(
                move || {
                    let Ok(base) = AppDirs::locate_base() else {
                        return Attempt::Failed(Failure::Io, None);
                    };
                    let Ok(live) = AppDirs::locate() else {
                        return Attempt::Failed(Failure::Io, None);
                    };
                    let (id, outcome) = match offline::copy_or_reuse(
                        &base,
                        &live,
                        &source,
                        include_session_history,
                        include_models,
                        &cancel,
                        &|value| {
                            serde_json::from_value::<crate::prefs::Preferences>(value.clone())
                                .is_ok()
                        },
                    ) {
                        Ok(outcome) => outcome,
                        Err(offline::ImportError::CurrentSource) => return Attempt::CurrentSource,
                        Err(offline::ImportError::Failed(kind, retained)) => {
                            return Attempt::Failed(kind, retained);
                        }
                    };
                    if let Err(error) = verify_profile(&outcome.root) {
                        return Attempt::Failed(error.kind, Some(outcome.root));
                    }
                    if cancel.load(Ordering::Acquire) {
                        return Attempt::Copied(id);
                    }
                    if profile_activation::activate(&base, &id).is_err() {
                        return Attempt::Copied(id);
                    }
                    Attempt::Activated(outcome.receipt.omitted_setting_keys.len())
                },
                |_, app, _, result| completed(app, result),
            );
        });
    });
    ui.on_activate_pending(|| {
        Shell::with(|_, app| {
            let ui = app.global::<ProfileMigrationUi>();
            let id = ui.get_pending_profile().to_string();
            if ui.get_busy() || id.is_empty() {
                return;
            }
            ui.set_busy(true);
            ui.set_error("".into());
            spawn_long(
                move || {
                    let Ok(base) = AppDirs::locate_base() else {
                        return Attempt::Copied(id);
                    };
                    // profile_dirs validates the component and refuses redirected paths.
                    if profile_activation::profile_dirs(&base, &id).is_err() {
                        return Attempt::Failed(Failure::LinkedOrUnsupported, None);
                    }
                    let root = base.config.join(profile_activation::PROFILES).join(&id);
                    let receipt = match offline::verify_pending(&root, &|value| {
                        serde_json::from_value::<crate::prefs::Preferences>(value.clone()).is_ok()
                    }) {
                        Ok(receipt) => receipt,
                        Err(offline::ImportError::CurrentSource) => return Attempt::CurrentSource,
                        Err(offline::ImportError::Failed(kind, retained)) => {
                            return Attempt::Failed(kind, retained);
                        }
                    };
                    if profile_activation::activate(&base, &id).is_err() {
                        return Attempt::Copied(id);
                    }
                    Attempt::Activated(receipt.omitted_setting_keys.len())
                },
                |_, app, _, result| completed(app, result),
            );
        });
    });
    ui.on_rollback(|| {
        Shell::with(|_, app| {
            let ui = app.global::<ProfileMigrationUi>();
            if ui.get_busy() {
                return;
            }
            ui.set_busy(true);
            ui.set_error("".into());
            spawn_long(
                || AppDirs::locate_base().and_then(|base| profile_activation::rollback(&base)),
                |_, app, _, result| {
                    let ui = app.global::<ProfileMigrationUi>();
                    ui.set_busy(false);
                    if result.is_ok() {
                        ui.set_restart_pending(true);
                        ui.set_message(t("bkcut.migration.rollbackReady").into());
                    } else {
                        ui.set_error(t("bkcut.migration.rollbackFailed").into());
                    }
                    refresh(app);
                },
            );
        });
    });
    refresh(app);
}

/// The worker's filesystem phase has no window or global application state.
/// Reuse is delegated to the core's exact source-version and receipt check;
/// choosing a fresh random destination first would bypass that idempotence.
mod offline {
    use std::fs;
    use std::io::Read;
    use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicBool, Ordering};

    use concat_agent::profile_migration::{
        Failure, ProfileOutcome, ProfilePlan, ProfileReceipt, ProfileSource,
        migrate_profile_checked, verify_profile,
    };
    use concat_host::{AppDirs, profile_activation};
    use serde_json::Value;

    #[derive(Debug)]
    pub(super) enum ImportError {
        CurrentSource,
        Failed(Failure, Option<PathBuf>),
    }

    fn failed(kind: Failure) -> ImportError {
        ImportError::Failed(kind, None)
    }

    fn existing_directory(path: &Path) -> Result<PathBuf, ImportError> {
        let canonical = path.canonicalize().map_err(|error| {
            failed(if error.kind() == std::io::ErrorKind::NotFound {
                Failure::InvalidPlan
            } else {
                Failure::Io
            })
        })?;
        let metadata = fs::metadata(&canonical).map_err(|_| failed(Failure::Io))?;
        if !metadata.is_dir() {
            return Err(failed(Failure::InvalidPlan));
        }
        Ok(canonical)
    }

    fn canonical_source(source: &ProfileSource) -> Result<ProfileSource, ImportError> {
        Ok(ProfileSource {
            config: existing_directory(&source.config)?,
            data: existing_directory(&source.data)?,
        })
    }

    fn current_directory(path: &Path) -> Result<Option<PathBuf>, ImportError> {
        match path.canonicalize() {
            Ok(canonical) => {
                if !fs::metadata(&canonical)
                    .map_err(|_| failed(Failure::Io))?
                    .is_dir()
                {
                    return Err(failed(Failure::InvalidPlan));
                }
                Ok(Some(canonical))
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                // A first launch may not have written its own config/data
                // folder. A present-but-unresolvable object is not absence.
                match fs::symlink_metadata(path) {
                    Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
                    _ => Err(failed(Failure::InvalidPlan)),
                }
            }
            Err(_) => Err(failed(Failure::Io)),
        }
    }

    fn reject_current_source(
        source: &ProfileSource,
        live: &AppDirs,
    ) -> Result<ProfileSource, ImportError> {
        let source = canonical_source(source)?;
        for current in [&live.config, &live.data] {
            if let Some(current) = current_directory(current)?
                && (source.config == current || source.data == current)
            {
                return Err(ImportError::CurrentSource);
            }
        }
        Ok(source)
    }

    fn check_cancel(cancel: &AtomicBool) -> Result<(), ImportError> {
        if cancel.load(Ordering::Acquire) {
            Err(failed(Failure::Cancelled))
        } else {
            Ok(())
        }
    }

    fn check_reused_preferences(
        root: &Path,
        receipt: &ProfileReceipt,
        preferences_valid: &impl Fn(&Value) -> bool,
    ) -> Result<(), ImportError> {
        // The core's existing-target branch validates the receipt but does
        // not re-run the desktop-specific deserializer. A reused copy must
        // satisfy the current desktop's preferences contract as well.
        if let Some(expected) = receipt
            .files
            .iter()
            .find(|file| file.path == "config/settings.json")
        {
            let path = root.join("config").join("settings.json");
            let error = |kind| ImportError::Failed(kind, Some(root.to_owned()));
            let file = fs::OpenOptions::new()
                .read(true)
                .share_mode(1)
                .custom_flags(0x0020_0000)
                .open(path)
                .map_err(|_| error(Failure::Io))?;
            let metadata = file.metadata().map_err(|_| error(Failure::Io))?;
            if !metadata.is_file()
                || metadata.file_attributes() & 0x400 != 0
                || metadata.len() > 16 * 1024 * 1024
                || metadata.len() != expected.bytes
            {
                return Err(error(Failure::InvalidSettings));
            }
            let mut bytes = Vec::new();
            file.take(expected.bytes + 1)
                .read_to_end(&mut bytes)
                .map_err(|_| error(Failure::Io))?;
            if bytes.len() as u64 != expected.bytes {
                return Err(error(Failure::SourceChanged));
            }
            let value: Value =
                serde_json::from_slice(&bytes).map_err(|_| error(Failure::InvalidSettings))?;
            if !preferences_valid(&value) {
                return Err(error(Failure::InvalidSettings));
            }
        }
        Ok(())
    }

    pub(super) fn verify_pending(
        root: &Path,
        preferences_valid: &impl Fn(&Value) -> bool,
    ) -> Result<ProfileReceipt, ImportError> {
        let receipt = verify_profile(root)
            .map_err(|error| ImportError::Failed(error.kind, Some(root.to_owned())))?;
        check_reused_preferences(root, &receipt, preferences_valid)?;
        Ok(receipt)
    }

    pub(super) fn copy_or_reuse(
        base: &AppDirs,
        live: &AppDirs,
        source: &ProfileSource,
        include_session_history: bool,
        include_models: bool,
        cancel: &AtomicBool,
        preferences_valid: &impl Fn(&Value) -> bool,
    ) -> Result<(String, ProfileOutcome), ImportError> {
        check_cancel(cancel)?;
        let canonical = reject_current_source(source, live)?;
        let parent = profile_activation::prepare_parent(base).map_err(|_| failed(Failure::Io))?;
        let pending = profile_activation::pending(base).map_err(|_| failed(Failure::Io))?;
        for candidate in pending {
            check_cancel(cancel)?;
            let prior_source = ProfileSource {
                config: candidate.source_config,
                data: candidate.source_data,
            };
            if canonical_source(&prior_source).ok().as_ref() != Some(&canonical) {
                continue;
            }
            let receipt = match verify_profile(&candidate.root) {
                Ok(receipt) => receipt,
                Err(error)
                    if matches!(
                        error.kind,
                        Failure::Io | Failure::SourceBusy | Failure::Cancelled
                    ) =>
                {
                    return Err(ImportError::Failed(error.kind, Some(candidate.root)));
                }
                // Changed or invalid older copies stay intact. They never
                // become the destination of a new merge or overwrite.
                Err(_) => continue,
            };
            if receipt.include_session_history != include_session_history
                || receipt.include_models != include_models
                || canonical_source(&receipt.source).ok().as_ref() != Some(&canonical)
            {
                continue;
            }
            let plan = ProfilePlan {
                source: receipt.source,
                destination_parent: parent.clone(),
                destination_name: candidate.name.clone(),
                include_session_history,
                include_models,
            };
            match migrate_profile_checked(&plan, cancel, preferences_valid) {
                Ok(outcome) => {
                    check_reused_preferences(&outcome.root, &outcome.receipt, preferences_valid)?;
                    return Ok((candidate.name, outcome));
                }
                // A different source revision needs a separate new copy.
                Err(error) if error.kind == Failure::DestinationExists => continue,
                Err(error) => return Err(ImportError::Failed(error.kind, error.cleanup_required)),
            }
        }
        check_cancel(cancel)?;
        let mut random = [0u8; 16];
        getrandom::fill(&mut random).map_err(|_| failed(Failure::Io))?;
        let id: String = random.iter().map(|value| format!("{value:02x}")).collect();
        let plan = ProfilePlan {
            source: source.clone(),
            destination_parent: parent,
            destination_name: id.clone(),
            include_session_history,
            include_models,
        };
        migrate_profile_checked(&plan, cancel, preferences_valid)
            .map(|outcome| (id, outcome))
            .map_err(|error| ImportError::Failed(error.kind, error.cleanup_required))
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        // Own only the fresh synthetic directory created by this test. This
        // stays within existing application dependencies and never selects
        // an installed profile or a pre-existing temporary directory.
        struct TestRoot(PathBuf);
        impl TestRoot {
            fn new() -> Self {
                loop {
                    let mut random = [0u8; 16];
                    getrandom::fill(&mut random).unwrap();
                    let id: String = random.iter().map(|value| format!("{value:02x}")).collect();
                    let path = std::env::temp_dir().join(format!("bkcut-profile-ui-test-{id}"));
                    match fs::create_dir(&path) {
                        Ok(()) => return Self(path),
                        Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
                        Err(error) => panic!("cannot create synthetic test directory: {error}"),
                    }
                }
            }
            fn path(&self) -> &Path {
                &self.0
            }
        }
        impl Drop for TestRoot {
            fn drop(&mut self) {
                let _ = fs::remove_dir_all(&self.0);
            }
        }

        struct Fixture {
            _root: TestRoot,
            source: ProfileSource,
            base: AppDirs,
        }
        impl Fixture {
            fn new() -> Self {
                let root = TestRoot::new();
                let source = ProfileSource {
                    config: root.path().join("old-config"),
                    data: root.path().join("old-data"),
                };
                fs::create_dir(&source.config).unwrap();
                fs::create_dir(&source.data).unwrap();
                fs::write(
                    source.config.join("settings.json"),
                    br#"{"locale":"en","dark":true}"#,
                )
                .unwrap();
                fs::create_dir(source.data.join("voices")).unwrap();
                fs::write(
                    source.data.join("voices").join("kept.wav"),
                    b"synthetic original voice",
                )
                .unwrap();
                let base = AppDirs::under(&root.path().join("new-application"));
                Self {
                    _root: root,
                    source,
                    base,
                }
            }
            fn copy(
                &self,
                history: bool,
                models: bool,
            ) -> Result<(String, ProfileOutcome), ImportError> {
                copy_or_reuse(
                    &self.base,
                    &self.base,
                    &self.source,
                    history,
                    models,
                    &AtomicBool::new(false),
                    &|_| true,
                )
            }
        }

        #[test]
        fn current_source_aliases_and_crossed_directories_are_refused() {
            let fixture = Fixture::new();
            let live = AppDirs {
                config: fixture.source.config.clone(),
                data: fixture.source.data.clone(),
            };
            let alias = ProfileSource {
                config: PathBuf::from(fixture.source.config.to_string_lossy().to_ascii_uppercase()),
                data: fixture.source.data.clone(),
            };
            assert!(matches!(
                reject_current_source(&alias, &live),
                Err(ImportError::CurrentSource)
            ));
            let crossed = ProfileSource {
                config: fixture.source.data.clone(),
                data: fixture.source.config.clone(),
            };
            assert!(matches!(
                reject_current_source(&crossed, &live),
                Err(ImportError::CurrentSource)
            ));
            assert!(!fixture.base.config.exists());
        }

        #[test]
        fn a_missing_current_directory_allows_the_first_import_but_invalid_sources_do_not() {
            let fixture = Fixture::new();
            assert!(!fixture.base.config.exists());
            let (_, copied) = fixture.copy(true, true).unwrap();
            assert!(!copied.already_imported);
            let missing = ProfileSource {
                config: fixture._root.path().join("missing-source"),
                data: fixture.source.data.clone(),
            };
            assert!(matches!(
                reject_current_source(&missing, &fixture.base),
                Err(ImportError::Failed(Failure::InvalidPlan, _))
            ));
            let file = fixture._root.path().join("not-a-directory");
            fs::write(&file, b"unchanged").unwrap();
            let invalid_live = AppDirs {
                config: file.clone(),
                data: fixture.base.data.clone(),
            };
            assert!(reject_current_source(&fixture.source, &invalid_live).is_err());
            assert_eq!(fs::read(file).unwrap(), b"unchanged");
        }

        #[test]
        fn repeating_an_unchanged_import_reuses_the_original_pending_copy_even_with_an_alias() {
            let fixture = Fixture::new();
            let (first, original) = fixture.copy(true, true).unwrap();
            let alias = ProfileSource {
                config: PathBuf::from(fixture.source.config.to_string_lossy().to_ascii_uppercase()),
                data: PathBuf::from(fixture.source.data.to_string_lossy().to_ascii_uppercase()),
            };
            let (again, repeated) = copy_or_reuse(
                &fixture.base,
                &fixture.base,
                &alias,
                true,
                true,
                &AtomicBool::new(false),
                &|_| true,
            )
            .unwrap();
            assert_eq!(first, again);
            assert_eq!(original.root, repeated.root);
            assert!(repeated.already_imported);
            assert_eq!(profile_activation::pending(&fixture.base).unwrap().len(), 1);
        }

        #[test]
        fn changed_source_or_options_get_a_new_copy_and_retain_all_previous_copies() {
            let fixture = Fixture::new();
            let (first, original) = fixture.copy(true, true).unwrap();
            fs::write(
                fixture.source.data.join("voices").join("kept.wav"),
                b"new synthetic revision",
            )
            .unwrap();
            let (second, changed) = fixture.copy(true, true).unwrap();
            assert_ne!(first, second);
            assert_eq!(
                fs::read(original.data.join("voices").join("kept.wav")).unwrap(),
                b"synthetic original voice"
            );
            assert_eq!(
                fs::read(changed.data.join("voices").join("kept.wav")).unwrap(),
                b"new synthetic revision"
            );
            assert_eq!(fixture.copy(true, true).unwrap().0, second);
            let third = fixture.copy(true, false).unwrap().0;
            let fourth = fixture.copy(false, false).unwrap().0;
            assert_ne!(second, third);
            assert_ne!(third, fourth);
            assert_eq!(profile_activation::pending(&fixture.base).unwrap().len(), 4);
        }

        #[test]
        fn a_changed_pending_copy_is_retained_and_never_overwritten() {
            let fixture = Fixture::new();
            let (first, original) = fixture.copy(true, true).unwrap();
            fs::write(
                original.data.join("new-work.mp4"),
                b"new work outside this migration",
            )
            .unwrap();
            let (second, fresh) = fixture.copy(true, true).unwrap();
            assert_ne!(first, second);
            assert!(!fresh.already_imported);
            assert_eq!(
                fs::read(original.data.join("new-work.mp4")).unwrap(),
                b"new work outside this migration"
            );
            assert_eq!(profile_activation::pending(&fixture.base).unwrap().len(), 2);
        }

        #[test]
        fn cancellation_does_not_create_or_activate_a_profile() {
            let fixture = Fixture::new();
            assert!(matches!(
                copy_or_reuse(
                    &fixture.base,
                    &fixture.base,
                    &fixture.source,
                    true,
                    true,
                    &AtomicBool::new(true),
                    &|_| true
                ),
                Err(ImportError::Failed(Failure::Cancelled, _))
            ));
            assert!(!fixture.base.config.exists());
        }

        #[test]
        fn reusing_a_copy_still_runs_the_current_desktop_preferences_validator() {
            let fixture = Fixture::new();
            let (_, original) = fixture.copy(true, true).unwrap();
            let called = AtomicBool::new(false);
            let result = copy_or_reuse(
                &fixture.base,
                &fixture.base,
                &fixture.source,
                true,
                true,
                &AtomicBool::new(false),
                &|value| {
                    called.store(true, Ordering::Release);
                    assert_eq!(value["server"]["token"], "");
                    false
                },
            );
            assert!(called.load(Ordering::Acquire));
            assert!(matches!(
                result,
                Err(ImportError::Failed(Failure::InvalidSettings, Some(_)))
            ));
            assert!(original.root.is_dir());
            assert_eq!(profile_activation::pending(&fixture.base).unwrap().len(), 1);
        }

        #[test]
        fn activating_a_pending_copy_uses_the_same_current_preferences_validator() {
            let fixture = Fixture::new();
            let (_, original) = fixture.copy(true, true).unwrap();
            let called = AtomicBool::new(false);
            let result = verify_pending(&original.root, &|value| {
                called.store(true, Ordering::Release);
                assert_eq!(value["server"]["enabled"], false);
                false
            });
            assert!(called.load(Ordering::Acquire));
            assert!(matches!(
                result,
                Err(ImportError::Failed(Failure::InvalidSettings, Some(_)))
            ));
            assert!(
                profile_activation::current(&fixture.base)
                    .unwrap()
                    .is_none()
            );
            assert!(original.root.is_dir());
            assert!(verify_pending(&original.root, &|_| true).is_ok());
        }
    }
}

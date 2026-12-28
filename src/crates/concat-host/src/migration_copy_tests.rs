// SPDX-License-Identifier: AGPL-3.0-or-later

use super::*;
use std::os::windows::fs::MetadataExt;
use std::process::Command;

struct Fixture {
    _temporary: tempfile::TempDir,
    source: PathBuf,
    parent: PathBuf,
    outside: PathBuf,
}
impl Fixture {
    fn new() -> Self {
        let fixture_root = PathBuf::from(
            std::env::var_os("BK_CUT_MIGRATION_FIXTURE_ROOT")
                .expect("explicit isolated synthetic fixture root required"),
        );
        assert!(fixture_root.is_absolute());
        assert_eq!(
            fs::read(fixture_root.join(".bkcut-migration-fixtures")).unwrap(),
            b"BK CUT migration synthetic fixtures v1\n"
        );
        assert_eq!(
            fs::symlink_metadata(&fixture_root)
                .unwrap()
                .file_attributes()
                & FILE_ATTRIBUTE_REPARSE_POINT,
            0
        );
        let temporary = tempfile::Builder::new()
            .prefix("migration-case-")
            .tempdir_in(&fixture_root)
            .expect("test-owned isolated temporary directory");
        assert!(
            temporary
                .path()
                .canonicalize()
                .unwrap()
                .starts_with(fixture_root.canonicalize().unwrap())
        );
        let source = temporary.path().join("old-data");
        let parent = temporary.path().join("new-parent");
        let outside = temporary.path().join("external-original.wav");
        fs::create_dir_all(source.join("audio/nested")).unwrap();
        fs::create_dir(source.join("voices")).unwrap();
        fs::create_dir(source.join("logs")).unwrap();
        fs::create_dir(&parent).unwrap();
        fs::write(source.join("audio/original.bin"), vec![31u8; CHUNK * 3 + 7]).unwrap();
        fs::write(source.join("audio/nested/note.txt"), b"user-created source").unwrap();
        fs::write(
            source.join("voices/my-voice.wav"),
            b"synthetic voice sample",
        )
        .unwrap();
        fs::write(
            source.join("settings.json"),
            br#"{"server":{"token":"synthetic-not-a-credential"}}"#,
        )
        .unwrap();
        fs::write(source.join("logs/history.log"), b"must not be selected").unwrap();
        fs::write(
            &outside,
            b"external synthetic source remains outside copied data",
        )
        .unwrap();
        let manifest = serde_json::json!({
            "oldAbsoluteAudio": source.join("audio/original.bin").to_str().unwrap(),
            "externalAbsoluteAudio": outside.to_str().unwrap(),
            "userText": "old-data/audio is user text, never a replacement rule"
        });
        fs::write(
            source.join("concat.json"),
            serde_json::to_vec_pretty(&manifest).unwrap(),
        )
        .unwrap();
        Self {
            _temporary: temporary,
            source,
            parent,
            outside,
        }
    }
    fn plan(&self) -> CopyPlan {
        CopyPlan {
            source_root: self.source.clone(),
            destination_parent: self.parent.clone(),
            destination_name: "copied".into(),
            selected_roots: vec!["audio".into(), "voices".into(), "concat.json".into()],
        }
    }
    fn target(&self) -> PathBuf {
        self.parent.join("copied")
    }
    fn keep_foreign_stage(&self) -> PathBuf {
        let path = self.parent.join(".bkcut-copy-unrelated");
        fs::create_dir(&path).unwrap();
        fs::write(path.join("keep.txt"), b"not owned by this invocation").unwrap();
        path
    }
}

fn tree(root: &Path) -> BTreeMap<String, String> {
    fn visit(root: &Path, path: &Path, result: &mut BTreeMap<String, String>) {
        let relative = relative_text(path.strip_prefix(root).unwrap());
        let meta = fs::symlink_metadata(path).unwrap();
        if meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
            result.insert(relative, "reparse-point-not-followed".into());
        } else if meta.is_dir() {
            result.insert(relative, "directory".into());
            for child in fs::read_dir(path).unwrap() {
                visit(root, &child.unwrap().path(), result);
            }
        } else {
            result.insert(
                relative,
                format!("{:x}", Sha256::digest(fs::read(path).unwrap())),
            );
        }
    }
    let mut result = BTreeMap::new();
    visit(root, root, &mut result);
    result
}
fn no_stage_left(fixture: &Fixture, expected_parent: &BTreeMap<String, String>) {
    assert_eq!(
        &tree(&fixture.parent),
        expected_parent,
        "only this invocation's staging may be cleaned"
    );
    assert!(!fixture.target().exists());
}

#[test]
fn migration_copy_success_is_byte_exact_preserves_absolute_media_and_is_idempotent() {
    let f = Fixture::new();
    let before = tree(&f.source);
    let outside = fs::read(&f.outside).unwrap();
    let plan = f.plan();
    let first = copy_selected(&plan, &AtomicBool::new(false)).unwrap();
    let CopyOutcome::Copied(receipt) = first else {
        panic!("first invocation must copy")
    };
    assert_eq!(receipt.scope, "selected-payload-copy-not-activated");
    assert_eq!(receipt.files.len(), 4);
    assert_eq!(tree(&f.source), before);
    assert_eq!(
        fs::read(f.target().join("concat.json")).unwrap(),
        fs::read(f.source.join("concat.json")).unwrap()
    );
    let manifest: serde_json::Value =
        serde_json::from_slice(&fs::read(f.target().join("concat.json")).unwrap()).unwrap();
    assert_eq!(
        manifest["oldAbsoluteAudio"],
        f.source.join("audio/original.bin").to_str().unwrap()
    );
    assert_eq!(
        manifest["externalAbsoluteAudio"],
        f.outside.to_str().unwrap()
    );
    assert_eq!(fs::read(&f.outside).unwrap(), outside);
    assert!(!f.target().join("settings.json").exists());
    assert!(!f.target().join("logs").exists());
    let published = tree(&f.target());
    assert_eq!(
        copy_selected(&plan, &AtomicBool::new(false)).unwrap(),
        CopyOutcome::AlreadyCopied(receipt)
    );
    assert_eq!(tree(&f.target()), published);
    assert_eq!(tree(&f.source), before);
}

#[test]
fn migration_copy_refuses_sensitive_roots_traversal_streams_and_source_overlap() {
    let f = Fixture::new();
    let before = tree(&f.source);
    let parent = tree(&f.parent);
    for selection in [
        "settings.json",
        "model-settings",
        "agent-session",
        "bk-cat",
        "logs",
        "updates",
        "..",
        "audio/../settings.json",
        "C:\\outside",
    ] {
        let mut plan = f.plan();
        plan.selected_roots = vec![selection.into()];
        assert!(
            copy_selected(&plan, &AtomicBool::new(false)).is_err(),
            "refuse {selection}"
        );
    }
    for target in [
        "..",
        "../escape",
        "x\\y",
        "x:stream",
        "x.",
        "NUL",
        "NUL .txt",
        "COM¹",
        "LPT².log",
        ".bkcut-copy-owned",
    ] {
        let mut plan = f.plan();
        plan.destination_name = target.into();
        assert!(
            copy_selected(&plan, &AtomicBool::new(false)).is_err(),
            "refuse {target}"
        );
    }
    let mut overlapping = f.plan();
    overlapping.destination_parent = f.source.join("audio");
    assert_eq!(
        copy_selected(&overlapping, &AtomicBool::new(false))
            .unwrap_err()
            .kind,
        Failure::InvalidPlan
    );
    assert_eq!(tree(&f.source), before);
    for sensitive in [
        "settings.json",
        "model-channels.json",
        "pi-session.sqlite3",
        "pi-session.sqlite3-wal",
        "native-operations.sqlite3-shm",
        ".bk-cat-agent-owner.lock",
    ] {
        let file = f.source.join("audio").join(sensitive);
        fs::write(&file, b"synthetic sensitive state must not be copied").unwrap();
        let with_sensitive = tree(&f.source);
        assert_eq!(
            copy_selected(&f.plan(), &AtomicBool::new(false))
                .unwrap_err()
                .kind,
            Failure::DisallowedSelection
        );
        assert_eq!(tree(&f.source), with_sensitive);
        no_stage_left(&f, &parent);
        fs::remove_file(file).unwrap();
    }
    assert_eq!(tree(&f.source), before);
    no_stage_left(&f, &parent);
}

struct CancelOnChunk<'a>(&'a AtomicBool);
impl Observer for CancelOnChunk<'_> {
    fn chunk_written(&mut self) -> io::Result<()> {
        self.0.store(true, Ordering::Release);
        Ok(())
    }
}
struct CancelOnPublish<'a>(&'a AtomicBool);
impl Observer for CancelOnPublish<'_> {
    fn before_publish(&mut self, _: &Path, _: &Path) -> io::Result<()> {
        self.0.store(true, Ordering::Release);
        Ok(())
    }
}
struct CancelAtLastMembership<'a> {
    cancel: &'a AtomicBool,
    visited: usize,
}
impl Observer for CancelAtLastMembership<'_> {
    fn staging_directory_verified(&mut self) -> io::Result<()> {
        self.visited += 1;
        if self.visited == 4 {
            self.cancel.store(true, Ordering::Release);
        }
        Ok(())
    }
}

#[test]
fn migration_copy_cancel_before_during_and_before_publish_keeps_source_and_foreign_stage() {
    let f = Fixture::new();
    f.keep_foreign_stage();
    let before = tree(&f.source);
    let parent = tree(&f.parent);
    assert_eq!(
        copy_selected(&f.plan(), &AtomicBool::new(true))
            .unwrap_err()
            .kind,
        Failure::Cancelled
    );
    let cancel = AtomicBool::new(false);
    let error = copy_with(&f.plan(), &cancel, &mut CancelOnChunk(&cancel)).unwrap_err();
    assert_eq!(error.kind, Failure::Cancelled);
    assert!(error.cleanup_required.is_none());
    no_stage_left(&f, &parent);
    let cancel = AtomicBool::new(false);
    let error = copy_with(&f.plan(), &cancel, &mut CancelOnPublish(&cancel)).unwrap_err();
    assert_eq!(error.kind, Failure::Cancelled);
    assert!(error.cleanup_required.is_none());
    no_stage_left(&f, &parent);
    let cancel = AtomicBool::new(false);
    let mut final_check = CancelAtLastMembership {
        cancel: &cancel,
        visited: 0,
    };
    let error = copy_with(&f.plan(), &cancel, &mut final_check).unwrap_err();
    assert_eq!(
        final_check.visited, 4,
        "cancel after the last staging directory validation"
    );
    assert_eq!(error.kind, Failure::Cancelled);
    assert!(error.cleanup_required.is_none());
    assert_eq!(tree(&f.source), before);
    no_stage_left(&f, &parent);
}

#[test]
fn migration_copy_directory_read_pins_really_prevent_rename_until_released() {
    let f = Fixture::new();
    let empty_source = f.source.join("sounds");
    fs::create_dir(&empty_source).unwrap();
    for path in [empty_source, f.parent.clone()] {
        assert_eq!(fs::read_dir(&path).unwrap().count(), 0);
        let moved = path.with_file_name(format!(
            "{}-moved",
            path.file_name().unwrap().to_str().unwrap()
        ));
        let pin = open_directory(&path, false).unwrap();
        assert!(
            fs::rename(&path, &moved).is_err(),
            "real directory read pin must deny rename"
        );
        assert!(path.is_dir());
        assert!(!moved.exists());
        drop(pin);
        fs::rename(&path, &moved).unwrap();
        fs::rename(&moved, &path).unwrap();
    }
}

#[test]
fn migration_copy_atomic_directory_creation_never_adopts_an_existing_object() {
    let f = Fixture::new();
    let parent = open_directory(&f.parent, false).unwrap();
    let path = f.parent.join("owned-directory");
    let created = create_owned_directory(&parent.file, "owned-directory", &path).unwrap();
    assert_eq!(directory(&created.file).unwrap(), created.id);
    drop(created);
    fs::write(
        path.join("owner.txt"),
        b"already present before another invocation",
    )
    .unwrap();
    let before = tree(&path);
    assert!(create_owned_directory(&parent.file, "owned-directory", &path).is_err());
    assert_eq!(tree(&path), before);
}

struct WriteFailure;
impl Observer for WriteFailure {
    fn chunk_written(&mut self) -> io::Result<()> {
        Err(io::Error::other(
            "injected failure after a real partial write",
        ))
    }
}
#[test]
fn migration_copy_real_partial_write_error_cleans_only_owned_staging() {
    let f = Fixture::new();
    f.keep_foreign_stage();
    let before = tree(&f.source);
    let parent = tree(&f.parent);
    let error = copy_with(&f.plan(), &AtomicBool::new(false), &mut WriteFailure).unwrap_err();
    assert_eq!(error.kind, Failure::Io);
    assert!(error.cleanup_required.is_none());
    assert_eq!(tree(&f.source), before);
    no_stage_left(&f, &parent);
}

#[test]
fn migration_copy_cleanup_waits_for_a_reader_of_an_owned_file() {
    let f = Fixture::new();
    let parent = open_directory(&f.parent, false).unwrap();
    let mut stage = Stage::create(&f.parent, &parent).unwrap();
    let path = stage.path.clone();
    stage.directory(Path::new("audio")).unwrap();
    let child = Path::new("audio/partial.bin");
    stage.file(child).unwrap().write_all(b"partial").unwrap();
    let reader = File::open(path.join(child)).unwrap();
    let release = std::thread::spawn(move || {
        std::thread::sleep(std::time::Duration::from_millis(30));
        drop(reader);
    });
    let result = stage.cleanup();
    release.join().unwrap();
    result.unwrap();
    drop(stage);
    assert!(!path.exists());
}

struct SourceMembershipChange(PathBuf);
impl Observer for SourceMembershipChange {
    fn before_publish(&mut self, _: &Path, _: &Path) -> io::Result<()> {
        fs::write(
            self.0.join("audio/newly-created-by-source-owner.wav"),
            b"preserve this external source update",
        )
    }
}
#[test]
fn migration_copy_source_membership_change_is_refused_without_deleting_the_new_source_file() {
    let f = Fixture::new();
    let parent = tree(&f.parent);
    let mut changed = tree(&f.source);
    changed.insert(
        "audio/newly-created-by-source-owner.wav".into(),
        format!(
            "{:x}",
            Sha256::digest(b"preserve this external source update")
        ),
    );
    let error = copy_with(
        &f.plan(),
        &AtomicBool::new(false),
        &mut SourceMembershipChange(f.source.clone()),
    )
    .unwrap_err();
    assert_eq!(error.kind, Failure::SourceChanged);
    assert!(error.cleanup_required.is_none());
    assert_eq!(tree(&f.source), changed);
    no_stage_left(&f, &parent);
}

#[test]
fn migration_copy_existing_target_and_tampered_prior_copy_are_never_overwritten() {
    let f = Fixture::new();
    fs::create_dir(f.target()).unwrap();
    fs::write(f.target().join("keep.txt"), b"existing user target").unwrap();
    let before = tree(&f.source);
    let target = tree(&f.target());
    assert_eq!(
        copy_selected(&f.plan(), &AtomicBool::new(false))
            .unwrap_err()
            .kind,
        Failure::DestinationExists
    );
    assert_eq!(tree(&f.source), before);
    assert_eq!(tree(&f.target()), target);
    let clean = Fixture::new();
    copy_selected(&clean.plan(), &AtomicBool::new(false)).unwrap();
    fs::write(
        clean.target().join("audio/original.bin"),
        b"changed by the target owner",
    )
    .unwrap();
    let changed = tree(&clean.target());
    let source = tree(&clean.source);
    assert_eq!(
        copy_selected(&clean.plan(), &AtomicBool::new(false))
            .unwrap_err()
            .kind,
        Failure::DestinationExists
    );
    assert_eq!(tree(&clean.target()), changed);
    assert_eq!(tree(&clean.source), source);
}

struct TargetRace;
impl Observer for TargetRace {
    fn before_publish(&mut self, _: &Path, target: &Path) -> io::Result<()> {
        fs::create_dir(target)?;
        fs::write(target.join("keep.txt"), b"competing publisher won")
    }
}
#[test]
fn migration_copy_destination_created_at_publication_wins_without_replacement() {
    let f = Fixture::new();
    f.keep_foreign_stage();
    let before = tree(&f.source);
    let error = copy_with(&f.plan(), &AtomicBool::new(false), &mut TargetRace).unwrap_err();
    assert_eq!(error.kind, Failure::DestinationExists);
    assert!(error.cleanup_required.is_none());
    assert_eq!(
        fs::read(f.target().join("keep.txt")).unwrap(),
        b"competing publisher won"
    );
    assert_eq!(fs::read_dir(f.target()).unwrap().count(), 1);
    assert_eq!(
        fs::read_dir(&f.parent).unwrap().count(),
        2,
        "target plus preexisting foreign stage only"
    );
    assert_eq!(tree(&f.source), before);
}

fn junction(link: &Path, target: &Path, fixture: &Fixture) {
    let fixture_root = fixture._temporary.path().canonicalize().unwrap();
    let target_identity_path = target.canonicalize().unwrap();
    assert!(link.is_absolute() && target.is_absolute());
    assert!(
        link.parent()
            .unwrap()
            .canonicalize()
            .unwrap()
            .starts_with(&fixture_root)
    );
    assert!(target_identity_path.starts_with(&fixture_root));
    assert_eq!(
        fs::symlink_metadata(link).unwrap_err().kind(),
        io::ErrorKind::NotFound
    );
    assert_eq!(
        fs::symlink_metadata(target).unwrap().file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT,
        0
    );
    assert!(
        !link.to_str().unwrap().contains('/') && !target.to_str().unwrap().contains('/'),
        "the command receives native Windows separators and separate arguments"
    );
    let target_before = tree(target);
    let command = PathBuf::from(std::env::var_os("SystemRoot").expect("Windows system root"))
        .join("System32")
        .join("cmd.exe");
    let output = Command::new(command)
        .args(["/D", "/C", "mklink", "/J"])
        .arg(link)
        .arg(target)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "test-owned junction setup must actually succeed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    assert_ne!(
        fs::symlink_metadata(link).unwrap().file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT,
        0
    );
    assert_eq!(link.canonicalize().unwrap(), target_identity_path);
    assert_eq!(
        tree(target),
        target_before,
        "junction creation preserves its synthetic target"
    );
    eprintln!(
        "{}",
        serde_json::json!({"case":"actual-junction-setup", "fixtureRoot":fixture_root,
        "link":link, "target":target, "actualReparsePoint":true, "resolvedTarget":target_identity_path,
        "insideFixture":true, "targetContentUnchanged":true, "separateArguments":true})
    );
}
#[test]
fn migration_copy_rejects_real_windows_junctions_at_source_and_destination() {
    let f = Fixture::new();
    let outside = f._temporary.path().join("outside-directory");
    fs::create_dir(&outside).unwrap();
    fs::write(outside.join("untouched.bin"), b"outside boundary").unwrap();
    let linked = f.source.join("audio").join("junction");
    junction(&linked, &outside, &f);
    assert_eq!(
        fs::read(linked.join("untouched.bin")).unwrap(),
        b"outside boundary"
    );
    let before = tree(&f.source);
    let external = tree(&outside);
    let parent = tree(&f.parent);
    assert_eq!(
        copy_selected(&f.plan(), &AtomicBool::new(false))
            .unwrap_err()
            .kind,
        Failure::LinkedOrUnsupported
    );
    assert_eq!(tree(&f.source), before);
    assert_eq!(tree(&outside), external);
    no_stage_left(&f, &parent);
    fs::remove_dir(&linked).unwrap();
    let destination_link = f._temporary.path().join("destination-link");
    junction(&destination_link, &f.parent, &f);
    let mut plan = f.plan();
    plan.destination_parent = destination_link.clone();
    assert_eq!(
        copy_selected(&plan, &AtomicBool::new(false))
            .unwrap_err()
            .kind,
        Failure::LinkedOrUnsupported
    );
    no_stage_left(&f, &parent);
    assert_eq!(tree(&outside), external);
    fs::remove_dir(destination_link).unwrap();
}

#[test]
fn migration_copy_rejects_hardlinked_sources_and_an_active_source_writer() {
    use windows_sys::Win32::Storage::FileSystem::{FILE_SHARE_DELETE, FILE_SHARE_WRITE};
    let f = Fixture::new();
    let parent = tree(&f.parent);
    let alias = f.source.join("audio/hardlink.bin");
    fs::hard_link(&f.outside, &alias).unwrap();
    let before = tree(&f.source);
    let external = fs::read(&f.outside).unwrap();
    assert_eq!(
        copy_selected(&f.plan(), &AtomicBool::new(false))
            .unwrap_err()
            .kind,
        Failure::LinkedOrUnsupported
    );
    assert_eq!(tree(&f.source), before);
    assert_eq!(fs::read(&f.outside).unwrap(), external);
    no_stage_left(&f, &parent);
    fs::remove_file(alias).unwrap();
    let before = tree(&f.source);
    let writer = OpenOptions::new()
        .write(true)
        .share_mode(FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE)
        .open(f.source.join("audio/original.bin"))
        .unwrap();
    assert_eq!(
        copy_selected(&f.plan(), &AtomicBool::new(false))
            .unwrap_err()
            .kind,
        Failure::BusyOrUnreadable
    );
    drop(writer);
    assert_eq!(tree(&f.source), before);
    no_stage_left(&f, &parent);
}

struct ForeignStagingEntry;
impl Observer for ForeignStagingEntry {
    fn before_publish(&mut self, stage: &Path, _: &Path) -> io::Result<()> {
        fs::write(
            stage.join("not-created-by-migrator.txt"),
            b"never remove an unowned object",
        )
    }
}
#[test]
fn migration_copy_unowned_staging_entry_is_not_published_or_deleted() {
    let f = Fixture::new();
    let before = tree(&f.source);
    let error =
        copy_with(&f.plan(), &AtomicBool::new(false), &mut ForeignStagingEntry).unwrap_err();
    assert_eq!(error.kind, Failure::Io);
    let residual = error
        .cleanup_required
        .expect("unowned child requires explicit recovery");
    assert_eq!(residual.parent(), Some(f.parent.as_path()));
    assert_eq!(
        fs::read(residual.join("not-created-by-migrator.txt")).unwrap(),
        b"never remove an unowned object"
    );
    assert!(!f.target().exists());
    assert_eq!(tree(&f.source), before);
    assert_eq!(fs::read_dir(residual).unwrap().count(), 1);
}

struct ReplaceAfterPublication;
impl Observer for ReplaceAfterPublication {
    fn after_publish(&mut self, target: &Path) -> io::Result<()> {
        let audio = target.join("audio");
        fs::rename(audio.join("original.bin"), audio.join("moved-original.bin"))?;
        fs::write(
            audio.join("original.bin"),
            b"foreign replacement must be retained",
        )
    }
}
#[test]
fn migration_copy_post_publication_replacement_never_reports_success_or_deletes_foreign_content() {
    let f = Fixture::new();
    let before = tree(&f.source);
    let error = copy_with(
        &f.plan(),
        &AtomicBool::new(false),
        &mut ReplaceAfterPublication,
    )
    .unwrap_err();
    assert_eq!(error.kind, Failure::Io);
    assert_eq!(
        error.cleanup_required.as_deref(),
        Some(f.target().as_path())
    );
    assert_eq!(
        fs::read(f.target().join("audio/original.bin")).unwrap(),
        b"foreign replacement must be retained"
    );
    assert_eq!(
        fs::read(f.target().join("audio/moved-original.bin")).unwrap(),
        fs::read(f.source.join("audio/original.bin")).unwrap()
    );
    assert_eq!(tree(&f.source), before);
}

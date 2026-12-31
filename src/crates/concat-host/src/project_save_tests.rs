// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! How a project document reaches the disk: whole or not at all, in the
//! order the documents were captured, and never at the cost of what was
//! there before. Also who may hold a project folder.

use std::collections::BTreeSet;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Barrier, mpsc};

use serde_json::{Value, json};

use crate::lock::{self, LockError, ProjectLock};
use crate::projects::{self, ProjectInfo, Saved};
use crate::session::Session;

/// A document with a label to tell it apart and some bulk, so a write takes
/// long enough for a reader to catch one under way.
fn page(label: &str, bulk: usize) -> Value {
    // Compatibility writer tests use valid settings-only manifests.
    // Native editing tests below always use a real document and authority.
    let mut document = json!({
        "concat": "0.2.13", "name": "Save probe",
        "video": {"width":1280,"height":720,"rateNum":25,"rateDen":1,"canvas":[0,0,0,255]},
    });
    document["label"] = label.into();
    document["bulk"] = json!(
        (0..bulk)
            .map(|n| format!("{label}-{n}"))
            .collect::<Vec<_>>()
    );
    document
}

fn text(path: &Path) -> String {
    path.to_string_lossy().into_owned()
}

/// The names in a folder.
fn names(folder: &Path) -> BTreeSet<String> {
    std::fs::read_dir(folder)
        .expect("lists the folder")
        .map(|entry| {
            entry
                .expect("an entry")
                .file_name()
                .to_string_lossy()
                .into_owned()
        })
        .collect()
}

/// A project folder under a fresh scratch directory, made.
fn film(scratch: &tempfile::TempDir) -> PathBuf {
    let root = scratch.path().join("Film");
    std::fs::create_dir_all(&root).expect("the project folder");
    root
}

fn label_on_disk(root: &Path) -> String {
    projects::read_document(&text(root))
        .expect("reads")
        .expect("a document is there")["label"]
        .as_str()
        .expect("a label")
        .to_owned()
}

fn info_for(root: &Path) -> ProjectInfo {
    ProjectInfo {
        path: text(root),
        name: "Probe".to_owned(),
        width: 1280,
        height: 720,
        rate_num: 25,
        rate_den: 1,
        canvas: [0, 0, 0, 255],
        opened_at: 0,
    }
}

fn track_count(session: &Session) -> usize {
    session.document().lanes.len()
}

fn add() -> concat_doc::commands::Command {
    concat_doc::commands::Command::AddTrack { bottom: false }
}

// ── the write ──

#[test]
fn a_save_writes_the_whole_document_and_leaves_nothing_else() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    std::fs::write(root.join("notes.txt"), b"mine").expect("a file of the person's");
    let before = names(&root);

    let document = page("first", 50);
    projects::save(&text(&root), &document).expect("saves");
    assert_eq!(
        projects::read_document(&text(&root)).expect("reads"),
        Some(document.clone())
    );

    // The same document again: still exactly that document.
    projects::save(&text(&root), &document).expect("saves again");
    assert_eq!(
        projects::read_document(&text(&root)).expect("reads"),
        Some(document)
    );

    let mut expected = before;
    expected.insert("concat.json".to_owned());
    assert_eq!(names(&root), expected, "only the manifest was added");
    assert_eq!(
        std::fs::read(root.join("notes.txt")).expect("still there"),
        b"mine"
    );
}

#[test]
fn a_save_into_a_folder_that_is_not_there_makes_it() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = scratch.path().join("deep").join("er").join("Film");
    let document = page("made", 3);
    projects::save(&text(&root), &document).expect("saves");
    assert!(root.is_dir());
    assert_eq!(
        projects::read_document(&text(&root)).expect("reads"),
        Some(document)
    );
}

#[test]
fn a_manifest_under_its_older_name_is_written_under_that_name() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    std::fs::write(
        root.join("wolfcut.json"),
        serde_json::to_vec(&page("old", 1)).expect("encodes"),
    )
    .expect("an older project");

    let document = page("new", 2);
    projects::save(&text(&root), &document).expect("saves");
    let written: Value = serde_json::from_slice(
        &std::fs::read(root.join("wolfcut.json")).expect("reads the older name"),
    )
    .expect("parses");
    assert_eq!(written, document);
    assert!(
        !root.join("concat.json").exists(),
        "no second manifest appears beside it"
    );
    assert_eq!(names(&root), BTreeSet::from(["wolfcut.json".to_owned()]));
}

#[test]
fn leftover_temporaries_neither_stop_a_save_nor_are_read() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let pid = std::process::id();
    let mut leftovers = vec![
        "concat.json.saving".to_owned(),
        "concat.json.saving.1.0".to_owned(),
        "concat.json.saving.1.1".to_owned(),
    ];
    leftovers.extend((0..8).map(|n| format!("concat.json.saving.{pid}.{n}")));
    for name in &leftovers {
        std::fs::write(root.join(name), b"{ \"label\": \"half").expect("a crash's leftover");
    }

    let document = page("whole", 4);
    projects::save(&text(&root), &document).expect("saves past the leftovers");
    assert_eq!(
        projects::read_document(&text(&root)).expect("reads"),
        Some(document)
    );
    for name in &leftovers {
        // Whatever happens to them, none of them became the document.
        if let Ok(bytes) = std::fs::read(root.join(name)) {
            assert_eq!(bytes, b"{ \"label\": \"half");
        }
    }
}

// ── order ──

#[test]
fn the_plain_save_is_ordered_with_captured_ones() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    // Captured first, written last.
    let early = projects::ticket();
    projects::save(&text(&root), &page("plain", 1)).expect("saves");
    assert_eq!(
        projects::save_ordered(&text(&root), &page("early", 1), early).expect("not an error"),
        Saved::Superseded
    );
    assert_eq!(label_on_disk(&root), "plain");
}

#[test]
fn an_earlier_capture_written_late_is_skipped_not_failed() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let path = text(&root);
    let first = projects::ticket();
    let second = projects::ticket();
    let third = projects::ticket();

    assert_eq!(
        projects::save_ordered(&path, &page("third", 1), third).expect("writes"),
        Saved::Written
    );
    assert_eq!(
        projects::save_ordered(&path, &page("first", 1), first).expect("skips"),
        Saved::Superseded
    );
    assert_eq!(
        projects::save_ordered(&path, &page("second", 1), second).expect("skips"),
        Saved::Superseded
    );
    assert_eq!(label_on_disk(&root), "third");

    let fourth = projects::ticket();
    assert_eq!(
        projects::save_ordered(&path, &page("fourth", 1), fourth).expect("writes"),
        Saved::Written,
        "a newer capture still lands"
    );
    assert_eq!(label_on_disk(&root), "fourth");
    assert_eq!(names(&root), BTreeSet::from(["concat.json".to_owned()]));
}

#[test]
fn many_writers_at_once_leave_the_newest_capture() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let path = text(&root);
    const WRITERS: usize = 12;
    let captures: Vec<(Value, projects::Ticket)> = (0..WRITERS)
        .map(|n| (page(&format!("w{n}"), 200), projects::ticket()))
        .collect();
    let start = Arc::new(Barrier::new(WRITERS));
    let results: Vec<Saved> = std::thread::scope(|scope| {
        let handles: Vec<_> = captures
            .iter()
            .rev()
            .map(|(document, ticket)| {
                let start = Arc::clone(&start);
                let path = path.clone();
                scope.spawn(move || {
                    start.wait();
                    projects::save_ordered(&path, document, *ticket).expect("no failure here")
                })
            })
            .collect();
        handles
            .into_iter()
            .map(|handle| handle.join().expect("a writer"))
            .collect()
    });
    // The newest capture was spawned first (the list is reversed).
    assert_eq!(
        results[0],
        Saved::Written,
        "the newest capture always lands"
    );
    assert_eq!(label_on_disk(&root), format!("w{}", WRITERS - 1));
    assert_eq!(names(&root), BTreeSet::from(["concat.json".to_owned()]));
}

#[test]
fn a_reader_never_sees_half_a_document() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let path = text(&root);
    projects::save(&path, &page("w-start", 2000)).expect("the first save");

    let running = Arc::new(AtomicBool::new(true));
    let reader = {
        let running = Arc::clone(&running);
        let path = path.clone();
        std::thread::spawn(move || {
            let mut seen = 0usize;
            while running.load(Ordering::Relaxed) {
                match projects::read_document(&path) {
                    Ok(Some(document)) => {
                        let label = document["label"].as_str().expect("a whole document");
                        assert!(label.starts_with("w-"), "{label}");
                        assert_eq!(document["bulk"].as_array().map(Vec::len), Some(2000));
                        seen += 1;
                    }
                    Ok(None) => panic!("the manifest went missing during a save"),
                    // Windows may refuse an open while the file is being
                    // replaced; that is not a torn read.
                    Err(error) if cfg!(windows) => {
                        let _ = error;
                    }
                    Err(error) => panic!("read a broken manifest: {error}"),
                }
            }
            seen
        })
    };
    std::thread::scope(|scope| {
        for writer in 0..4 {
            let path = path.clone();
            scope.spawn(move || {
                for round in 0..15 {
                    let document = page(&format!("w-{writer}-{round}"), 2000);
                    let ticket = projects::ticket();
                    projects::save_ordered(&path, &document, ticket).expect("saves");
                }
            });
        }
    });
    running.store(false, Ordering::Relaxed);
    let seen = reader
        .join()
        .expect("the reader never saw a broken document");
    assert!(seen > 0, "the reader read at least once");
    assert_eq!(names(&root), BTreeSet::from(["concat.json".to_owned()]));
}

#[test]
fn order_is_kept_per_folder() {
    let scratch = tempfile::tempdir().expect("scratch");
    let one = scratch.path().join("One");
    let two = scratch.path().join("Two");
    let for_two = projects::ticket();
    let for_one = projects::ticket();
    assert_eq!(
        projects::save_ordered(&text(&one), &page("one", 1), for_one).expect("writes"),
        Saved::Written
    );
    assert_eq!(
        projects::save_ordered(&text(&two), &page("two", 1), for_two).expect("writes"),
        Saved::Written,
        "another folder's newer write does not hold this one back"
    );
    assert_eq!(label_on_disk(&two), "two");
}

#[test]
fn one_folder_spelled_two_ways_shares_one_order() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let older = projects::ticket();
    let newer = projects::ticket();
    let dotted = root.join(".");
    projects::save_ordered(&text(&dotted), &page("newer", 1), newer).expect("writes");
    assert_eq!(
        projects::save_ordered(&text(&root), &page("older", 1), older).expect("skips"),
        Saved::Superseded
    );
    assert_eq!(label_on_disk(&root), "newer");
}

#[cfg(unix)]
#[test]
fn a_folder_reached_through_a_link_shares_one_order() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let link = scratch.path().join("Shortcut");
    std::os::unix::fs::symlink(&root, &link).expect("a link to the folder");
    let older = projects::ticket();
    let newer = projects::ticket();
    projects::save_ordered(&text(&link), &page("newer", 1), newer).expect("writes");
    assert_eq!(
        projects::save_ordered(&text(&root), &page("older", 1), older).expect("skips"),
        Saved::Superseded
    );
    assert_eq!(label_on_disk(&root), "newer");
}

#[test]
fn a_failed_write_does_not_count_as_written() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let path = text(&root);
    let older = projects::ticket();
    let newer = projects::ticket();
    std::fs::create_dir(root.join("concat.json")).expect("a block at the manifest");
    projects::save_ordered(&path, &page("newer", 1), newer).expect_err("cannot land");
    std::fs::remove_dir(root.join("concat.json")).expect("the block goes");
    assert_eq!(
        projects::save_ordered(&path, &page("older", 1), older).expect("writes"),
        Saved::Written,
        "nothing newer reached the disk, so the older capture is the best there is"
    );
    assert_eq!(label_on_disk(&root), "older");
}

#[test]
fn a_capture_is_a_value_that_later_edits_do_not_reach() {
    let scratch = tempfile::tempdir().expect("scratch");
    let info = projects::create(
        &text(scratch.path()),
        "Snapshot",
        1280,
        720,
        25,
        1,
        [0, 0, 0, 255],
    )
    .expect("creates");
    let lock = ProjectLock::acquire(Path::new(&info.path), "test").expect("lock");
    let mut session = Session::open_info(&info).expect("opens");
    let before = track_count(&session);
    let captured = session.prepare_save(None).expect("captures");
    session.apply(&add()).expect("adds a track");
    assert!(!session.document().same_content(captured.document()));
    let receipt = crate::session::write_save_with_receipt(&captured)
        .unwrap()
        .unwrap();
    assert_eq!(receipt.revision(), captured.revision());
    assert!(receipt.document().same_content(captured.document()));
    drop(session);
    drop(lock);
    let _lock = ProjectLock::acquire(Path::new(&info.path), "reopen").expect("lock");
    let reopened = Session::open_info(&info).expect("reopens");
    assert_eq!(track_count(&reopened), before);
}

#[test]
fn autosaves_queued_before_a_close_never_land_after_it() {
    let scratch = tempfile::tempdir().expect("scratch");
    let info = projects::create(
        &text(scratch.path()),
        "Queued",
        1280,
        720,
        25,
        1,
        [0, 0, 0, 255],
    )
    .expect("creates");
    let lock = ProjectLock::acquire(Path::new(&info.path), "test").expect("lock");
    let mut session = Session::open_info(&info).expect("opens");
    let first = session.prepare_save(None).expect("first capture");
    session.apply(&add()).expect("first edit");
    let second = session.prepare_save(None).expect("second capture");
    session.apply(&add()).expect("second edit");
    let closing = session.prepare_save(None).expect("final capture");
    let edited = track_count(&session);
    let receipt = crate::session::write_save_with_receipt(&closing)
        .unwrap()
        .unwrap();
    assert_eq!(receipt.revision(), closing.revision());

    // A superseded capture still owned by the live session earns no receipt.
    assert!(
        crate::session::write_save_with_receipt(&first)
            .unwrap()
            .is_none()
    );
    assert!(
        crate::session::write_save_with_receipt(&second)
            .unwrap()
            .is_none()
    );

    // Hold the original captures on a worker until the actual owner closes.
    let (go, wait) = mpsc::channel::<()>();
    let worker = std::thread::spawn(move || {
        wait.recv().expect("released");
        (
            crate::session::write_save_with_receipt(&second).is_err(),
            crate::session::write_save_with_receipt(&first).is_err(),
        )
    });
    let root = Path::new(&info.path);
    let manifest = std::fs::read(projects::manifest_path(root)).unwrap();
    let document = std::fs::read(crate::session::document_path(root)).unwrap();
    drop(session);
    drop(lock);
    go.send(()).unwrap();
    assert_eq!(worker.join().unwrap(), (true, true));
    assert_eq!(
        std::fs::read(projects::manifest_path(root)).unwrap(),
        manifest
    );
    assert_eq!(
        std::fs::read(crate::session::document_path(root)).unwrap(),
        document
    );
    let _lock = ProjectLock::acquire(root, "reopen").expect("lock");
    let reopened = Session::open_info(&info).expect("reopens");
    assert_eq!(track_count(&reopened), edited, "the last edit is on disk");
}

// ── failures ──

#[test]
fn a_directory_where_the_manifest_goes_fails_and_is_left_alone() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let manifest = root.join("concat.json");
    std::fs::create_dir(&manifest).expect("a directory in the way");
    std::fs::write(manifest.join("keep.txt"), b"keep").expect("something in it");
    let before = names(&root);

    let error = projects::save(&text(&root), &page("blocked", 1)).expect_err("cannot land");
    assert!(
        error.contains("concat.json"),
        "the error names the file it failed on: {error}"
    );
    assert!(manifest.is_dir());
    assert_eq!(
        std::fs::read(manifest.join("keep.txt")).expect("kept"),
        b"keep"
    );
    assert_eq!(names(&root), before, "no temporary is left behind");
}

#[cfg(unix)]
#[test]
fn a_read_only_folder_fails_and_keeps_the_saved_document() {
    use std::os::unix::fs::PermissionsExt;

    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let path = text(&root);
    projects::save(&path, &page("kept", 10)).expect("the first save");
    let manifest = projects::manifest_path(&root);
    let bytes = std::fs::read(&manifest).expect("reads");
    let before = names(&root);

    std::fs::set_permissions(&root, std::fs::Permissions::from_mode(0o555)).expect("read-only");
    // An account that ignores permissions cannot show this.
    let privileged = std::fs::write(root.join("probe"), b"").is_ok();
    if !privileged {
        let error = projects::save(&path, &page("refused", 10)).expect_err("cannot write");
        assert!(!error.is_empty());
        assert_eq!(std::fs::read(&manifest).expect("reads"), bytes);
        assert_eq!(names(&root), before, "no temporary is left behind");
    }
    std::fs::set_permissions(&root, std::fs::Permissions::from_mode(0o755)).expect("writable");
}

#[test]
fn a_file_where_the_folder_goes_fails_and_is_left_alone() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = scratch.path().join("Film");
    std::fs::write(&root, b"not a folder").expect("a file in the way");
    projects::save(&text(&root), &page("nowhere", 1)).expect_err("cannot make the folder");
    assert_eq!(std::fs::read(&root).expect("kept"), b"not a folder");
}

#[test]
fn opening_never_mistakes_a_broken_manifest_for_an_empty_project() {
    let scratch = tempfile::tempdir().expect("scratch");

    let missing = film(&scratch);
    assert_eq!(
        projects::read_document(&text(&missing)).expect("fine"),
        None
    );

    let broken = scratch.path().join("Broken");
    std::fs::create_dir_all(&broken).expect("folder");
    std::fs::write(
        broken.join("concat.json"),
        b"{ \"concat\": \"0.2\", \"name\": \"Cut",
    )
    .expect("a manifest cut short");
    assert!(projects::read_document(&text(&broken)).is_err());
    assert!(Session::open_info(&info_for(&broken)).is_err());

    let fresh = projects::create(
        &text(scratch.path()),
        "Fresh",
        1280,
        720,
        25,
        1,
        [0, 0, 0, 255],
    )
    .expect("creates");
    let session = Session::open_info(&fresh).expect("a settings-only project opens");
    assert!(session.document().items.is_empty());
}

// ── who holds a folder ──

#[test]
fn the_lock_file_says_who_holds_the_folder_and_goes_with_it() {
    let scratch = tempfile::tempdir().expect("scratch");
    let held = ProjectLock::acquire(scratch.path(), "api").expect("taken");
    assert_eq!(held.path(), scratch.path().join(lock::FILE).as_path());
    let words = std::fs::read_to_string(held.path()).expect("readable while held");
    let lines: Vec<&str> = words.lines().collect();
    assert_eq!(lines.len(), 3, "{words:?}");
    assert_eq!(lines[0], std::process::id().to_string());
    assert_eq!(lines[1], "api");
    assert!(lines[2].parse::<u128>().expect("milliseconds") > 0);
    drop(held);
    assert!(scratch.path().join(lock::FILE).is_file());
    ProjectLock::ensure_unheld(scratch.path()).expect("the kernel lock is released");
    let _again = ProjectLock::acquire(scratch.path(), "window").expect("reclaimable");
}

#[test]
fn a_lock_file_nobody_holds_is_taken_over_whatever_it_says() {
    let scratch = tempfile::tempdir().expect("scratch");
    std::fs::write(scratch.path().join(lock::FILE), b"not a pid\n\n").expect("a leftover");
    let held = ProjectLock::acquire(scratch.path(), "window").expect("taken over");
    let words = std::fs::read_to_string(held.path()).expect("rewritten");
    assert!(words.starts_with(&format!("{}\nwindow\n", std::process::id())));
}

#[test]
fn a_folder_that_cannot_hold_a_lock_file_says_so() {
    let scratch = tempfile::tempdir().expect("scratch");
    std::fs::create_dir(scratch.path().join(lock::FILE)).expect("a directory in the way");
    match ProjectLock::acquire(scratch.path(), "window") {
        Err(LockError::Io(why)) => assert!(!why.is_empty()),
        other => panic!("expected an I/O refusal, got {other:?}"),
    }
}

#[test]
fn a_second_taker_is_refused_and_told_who_holds_it() {
    let scratch = tempfile::tempdir().expect("scratch");
    let _held = ProjectLock::acquire(scratch.path(), "window").expect("taken");
    match ProjectLock::acquire(scratch.path(), "api") {
        Err(LockError::Held(owner)) => {
            assert_eq!(owner.pid, Some(std::process::id()));
            assert_eq!(owner.role, "window");
        }
        other => panic!("expected a refusal naming the holder, got {other:?}"),
    }
}

#[test]
fn native_reader_and_paired_autosaves_never_observe_a_mixed_generation() {
    use concat_doc::commands::Command;
    let scratch = tempfile::tempdir().unwrap();
    let info = projects::create(
        &text(scratch.path()),
        "Paired reader",
        640,
        360,
        30,
        1,
        [0, 0, 0, 255],
    )
    .unwrap();
    let _lock = ProjectLock::acquire(Path::new(&info.path), "test").unwrap();
    let mut session = Session::open_info(&info).unwrap();
    session.save(None).unwrap();
    let path = info.path.clone();
    let running = Arc::new(AtomicBool::new(true));
    let start = Arc::new(Barrier::new(2));
    let reader = {
        let running = Arc::clone(&running);
        let start = Arc::clone(&start);
        std::thread::spawn(move || {
            start.wait();
            let mut seen = 0;
            while running.load(Ordering::Acquire) {
                let (manifest, source) = projects::read_for_session(&path).unwrap();
                let manifest = manifest.unwrap();
                let native = concat_doc::file::read(source.native_bytes().unwrap())
                    .unwrap()
                    .document;
                let frame = &native
                    .sequences
                    .get(native.view.showing.unwrap())
                    .unwrap()
                    .frame;
                assert_eq!(
                    manifest["video"]["width"].as_u64(),
                    Some(u64::from(frame.width.get()))
                );
                assert_eq!(
                    manifest["video"]["height"].as_u64(),
                    Some(u64::from(frame.height.get()))
                );
                seen += 1;
                std::thread::yield_now();
            }
            seen
        })
    };
    start.wait();
    for width in [800, 960, 1280, 1920, 640, 800, 1280, 640] {
        let seq = session.showing().unwrap();
        let mut frame = session.frame();
        frame.width = width.try_into().unwrap();
        session
            .apply(&Command::SetTimelineVideo {
                sequence: seq,
                frame,
            })
            .unwrap();
        session.save(None).unwrap();
    }
    running.store(false, Ordering::Release);
    assert!(reader.join().unwrap() > 0, "at least one paired read");
}

// ── the document and its manifest, as the editor saves them ──

/// What a session's save writes, written as the session writes it.
use crate::session::write_save as write_capture;

fn made_project(scratch: &tempfile::TempDir, name: &str) -> ProjectInfo {
    projects::create(
        &text(scratch.path()),
        name,
        1280,
        720,
        25,
        1,
        [0, 0, 0, 255],
    )
    .expect("creates")
}

fn no_temporary_in(folder: &Path) -> bool {
    names(folder).iter().all(|name| !name.contains(".saving"))
}

#[test]
fn a_save_whose_manifest_cannot_be_written_fails_and_a_later_save_lands() {
    let scratch = tempfile::tempdir().expect("scratch");
    let info = made_project(&scratch, "Blocked");
    let root = PathBuf::from(&info.path);
    let mut session = Session::open_info(&info).expect("opens");
    let older = session.prepare_save(None).expect("capture");
    session.apply(&add()).expect("an edit");
    let edited = track_count(&session);
    let blocked = session.prepare_save(None).expect("capture");

    // The manifest's place is taken by a folder, so the save cannot end.
    let manifest = root.join("concat.json");
    let original = std::fs::read(&manifest).expect("original manifest");
    std::fs::remove_file(&manifest).expect("the manifest goes");
    std::fs::create_dir(&manifest).expect("a folder in its place");
    std::fs::write(manifest.join("keep"), b"mine").expect("something in it");
    assert!(
        write_capture(&blocked).is_err(),
        "a save that cannot finish is a failure"
    );
    assert_eq!(
        std::fs::read(manifest.join("keep")).expect("still there"),
        b"mine",
        "what stood in the way is left alone"
    );
    assert!(no_temporary_in(&root), "no temporary is left behind");
    std::fs::remove_dir_all(&manifest).expect("the block goes");

    // Neither a delayed snapshot nor a new edit can claim an unrelated
    // directory. Recovery is possible once the original identity returns.
    assert!(write_capture(&older).is_err());
    assert!(!manifest.exists());
    std::fs::write(&manifest, original).expect("restore the original identity");
    assert!(write_capture(&older).is_ok());
    // A save made after the failure lands the edit, manifest and all.
    session.save(None).expect("the next save lands");
    assert!(manifest.is_file(), "the manifest is back");
    assert!(no_temporary_in(&root), "no temporary is left behind");
    drop(session);
    let reopened = Session::open_info(&info).expect("reopens");
    assert_eq!(track_count(&reopened), edited);
}

#[test]
fn the_native_manifest_stays_stable_after_the_first_paired_save() {
    let scratch = tempfile::tempdir().expect("scratch");
    let info = made_project(&scratch, "Steady");
    let root = PathBuf::from(&info.path);
    let manifest = root.join("concat.json");
    let original = std::fs::read(&manifest).expect("original manifest");
    let mut session = Session::open_info(&info).expect("opens");
    session.save(None).expect("first native save");
    // The first save records native project metadata and retains the previous manifest.
    assert_eq!(
        std::fs::read(root.join("concat.json.prev")).unwrap(),
        original
    );
    let as_made = std::fs::read(&manifest).expect("first native manifest");
    session.apply(&add()).expect("an edit");
    session.save(None).expect("saves again");
    assert_eq!(
        std::fs::read(&manifest).expect("reads"),
        as_made,
        "the name and the frame did not change, so neither did the manifest"
    );
    assert_eq!(
        names(&root),
        BTreeSet::from([
            "concat.json".to_owned(),
            "concat.json.prev".to_owned(),
            "project.concat".to_owned(),
            "project.concat.prev".to_owned(),
        ]),
        "only the document and manifest and their paired backups"
    );

    session
        .save(Some("Renamed"))
        .expect("saves under a new name");
    assert_eq!(
        projects::open(&info.path).expect("reads the manifest").name,
        "Renamed"
    );
    assert!(no_temporary_in(&root), "no temporary is left behind");
}

#[test]
fn the_small_files_beside_a_project_are_written_whole_with_no_temporary_left() {
    let scratch = tempfile::tempdir().expect("scratch");
    let config = scratch.path().join("config");
    let root = film(&scratch);

    projects::remember(&config, &info_for(&root)).expect("remembers");
    projects::remember(&config, &info_for(&root)).expect("remembers again");
    assert_eq!(
        names(&config),
        BTreeSet::from(["recents.json".to_owned(), "recents.lock".to_owned()])
    );

    let kept =
        projects::keep_earlier_copy(&text(&root), b"{\"older\":true}").expect("keeps a copy");
    assert_eq!(std::fs::read(&kept).expect("reads"), b"{\"older\":true}");
    assert_eq!(
        names(&root),
        BTreeSet::from(["concat.earlier.json".to_owned()])
    );
}

#[test]
fn a_project_under_the_older_manifest_name_keeps_that_name_when_saved() {
    let scratch = tempfile::tempdir().expect("scratch");
    let root = film(&scratch);
    let older = json!({
        "wolfcut": "0.1.0",
        "name": "Probe",
        "video": { "width": 1280, "height": 720, "rateNum": 25, "rateDen": 1 },
    });
    std::fs::write(
        root.join("wolfcut.json"),
        serde_json::to_vec(&older).expect("encodes"),
    )
    .expect("an older project with settings only");

    let mut session = Session::open_info(&info_for(&root)).expect("opens");
    session.apply(&add()).expect("an edit");
    session.save(None).expect("saves");

    assert_eq!(
        names(&root),
        BTreeSet::from([
            "project.concat".to_owned(),
            "wolfcut.json".to_owned(),
            "wolfcut.json.prev".to_owned()
        ]),
        "no second manifest appears beside the older one"
    );
    assert_eq!(
        projects::open(&text(&root))
            .expect("reads the manifest")
            .name,
        "Probe"
    );
}

#[test]
fn a_missing_project_is_not_silently_recreated_or_written_to_a_replacement() {
    let scratch = tempfile::tempdir().expect("scratch");
    let info = made_project(&scratch, "Gone");
    let root = PathBuf::from(&info.path);
    let mut session = Session::open_info(&info).expect("opens");
    session.apply(&add()).expect("an edit");
    let edited = track_count(&session);

    let original = scratch.path().join("moved");
    std::fs::rename(&root, &original).expect("project moved");
    assert!(session.save(None).is_err());
    assert!(!root.exists(), "no accidental replacement");
    std::fs::create_dir(&root).unwrap();
    std::fs::write(root.join("keep"), b"other").unwrap();
    assert!(session.save(None).is_err());
    assert_eq!(names(&root), BTreeSet::from(["keep".to_owned()]));
    assert_eq!(std::fs::read(root.join("keep")).unwrap(), b"other");
    std::fs::rename(&root, scratch.path().join("other")).unwrap();
    std::fs::rename(&original, &root).unwrap();
    session
        .save(None)
        .expect("save after restoring original project");
    drop(session);
    let reopened = Session::open_info(&info).expect("reopens");
    assert_eq!(track_count(&reopened), edited);
}

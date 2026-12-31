// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! Saving and closing a project through the API when the disk refuses the
//! write: the edit stays in the session, the folder stays held, and a later
//! try lands it.

use super::*;

/// An API with its own scratch config and data folders, and a sink that
/// drops events.
fn scratch_api() -> (Api, tempfile::TempDir) {
    let scratch = tempfile::tempdir().expect("scratch");
    let dirs = AppDirs {
        config: scratch.path().join("config"),
        data: scratch.path().join("data"),
    };
    let api = Api::with_dirs(dirs, Arc::new(|_event: Event| {}));
    (api, scratch)
}

fn answered(response: Response) -> Reply {
    match response {
        Response::Result(reply) => reply,
        Response::Error(error) => panic!("refused: {error}"),
    }
}

fn refused(response: Response) -> bool {
    matches!(response, Response::Error(_))
}

/// A new project called `name`, open in `api`; its folder.
fn new_project(api: &mut Api, scratch: &tempfile::TempDir, name: &str) -> String {
    answered(api.dispatch(Request::ProjectCreate {
        location: scratch.path().to_string_lossy().into_owned(),
        name: name.to_owned(),
        video: None,
    }));
    scratch.path().join(name).to_string_lossy().into_owned()
}

fn add_track(api: &mut Api, path: &str) {
    answered(api.dispatch(Request::EditApply {
        path: path.to_owned(),
        command: Box::new(Command::AddTrack { bottom: false }),
    }));
}

fn tracks_open(api: &mut Api, path: &str) -> usize {
    match answered(api.dispatch(Request::ProjectGet {
        path: path.to_owned(),
    })) {
        Reply::View(view) => lanes(&view.document().expect("the view carries the document")),
        _ => panic!("not a view"),
    }
}

/// How many lanes the timeline showing has.
fn lanes(document: &Model) -> usize {
    let showing = document.view.showing.expect("a timeline shows");
    document.lanes.index().of(showing).count()
}

/// What is on disk of the project: its manifest and its document.
fn on_disk(path: &str) -> (Vec<u8>, Vec<u8>) {
    let folder = Path::new(path);
    (
        std::fs::read(projects::manifest_path(folder)).expect("the manifest"),
        std::fs::read(concat_host::session::document_path(folder)).expect("the document"),
    )
}

/// Puts a directory where the manifest goes, so a save cannot land.
/// Retain the exact persisted identity and document for recovery.
fn block(path: &str) -> Vec<u8> {
    let manifest = projects::manifest_path(Path::new(path));
    let original = std::fs::read(&manifest).expect("original manifest");
    std::fs::remove_file(&manifest).expect("moves the manifest away");
    std::fs::create_dir(&manifest).expect("blocks the manifest");
    original
}

/// Restoring the original manifest (not a new identity) models a repaired
/// disk. An absent identified manifest must still refuse recovery.
fn unblock(api: &mut Api, path: &str, original: &[u8]) {
    let manifest = Path::new(path).join("concat.json");
    std::fs::remove_dir(&manifest).expect("clears the block");
    let before = tracks_open(api, path);
    assert!(
        refused(api.dispatch(Request::ProjectSave {
            path: path.to_owned(),
            name: None,
        })),
        "never recreate a missing persisted identity"
    );
    assert!(
        !manifest.exists(),
        "refused save must not recreate manifest"
    );
    assert_eq!(tracks_open(api, path), before, "edit survives the refusal");
    assert_eq!(
        api.open.holder(path),
        Some(Holder::Api),
        "lock remains held"
    );
    std::fs::write(&manifest, original).expect("restores original manifest");
    assert_eq!(std::fs::read(&manifest).expect("restored bytes"), original);
}

#[test]
fn a_save_the_disk_refuses_keeps_the_edit_and_a_later_save_lands() {
    let (mut api, scratch) = scratch_api();
    let path = new_project(&mut api, &scratch, "Refused");
    let before = tracks_open(&mut api, &path);
    add_track(&mut api, &path);

    let original = block(&path);
    assert!(refused(api.dispatch(Request::ProjectSave {
        path: path.clone(),
        name: None,
    })));
    assert_eq!(
        tracks_open(&mut api, &path),
        before + 1,
        "the edit is still held"
    );

    unblock(&mut api, &path, &original);
    answered(api.dispatch(Request::ProjectSave {
        path: path.clone(),
        name: None,
    }));
    // Read back by a session of its own, as the next open would.
    let probe = Session::open_info(&projects::open(&path).expect("settings")).expect("opens");
    assert_eq!(lanes(&probe.document()), before + 1);
}

#[test]
fn a_close_whose_save_fails_keeps_the_project_open_and_held() {
    let (mut api, scratch) = scratch_api();
    let path = new_project(&mut api, &scratch, "Kept");
    let before = tracks_open(&mut api, &path);
    add_track(&mut api, &path);

    let original = block(&path);
    assert!(refused(api.dispatch(Request::ProjectClose {
        path: path.clone(),
        save: true,
    })));
    assert_eq!(
        tracks_open(&mut api, &path),
        before + 1,
        "still open, edit and all"
    );
    assert_eq!(api.open.holder(&path), Some(Holder::Api), "still held");

    unblock(&mut api, &path, &original);
    answered(api.dispatch(Request::ProjectClose {
        path: path.clone(),
        save: true,
    }));
    assert_eq!(api.open.holder(&path), None, "let go once saved");
    assert!(refused(
        api.dispatch(Request::ProjectGet { path: path.clone() })
    ));

    answered(api.dispatch(Request::ProjectOpen { path: path.clone() }));
    assert_eq!(
        tracks_open(&mut api, &path),
        before + 1,
        "the edit reached the disk"
    );
}

#[test]
fn a_close_without_saving_drops_the_edit_and_lets_the_folder_go() {
    let (mut api, scratch) = scratch_api();
    let path = new_project(&mut api, &scratch, "Dropped");
    let before = tracks_open(&mut api, &path);
    answered(api.dispatch(Request::ProjectSave {
        path: path.clone(),
        name: None,
    }));
    let saved = on_disk(&path);
    add_track(&mut api, &path);

    answered(api.dispatch(Request::ProjectClose {
        path: path.clone(),
        save: false,
    }));
    assert_eq!(api.open.holder(&path), None);
    assert!(
        Path::new(&path).join(lock::FILE).is_file(),
        "keep the persistent lock rendezvous file"
    );
    lock::ProjectLock::ensure_unheld(Path::new(&path))
        .expect("the session released its kernel lock");
    assert_eq!(
        on_disk(&path),
        saved,
        "neither the manifest nor the native document was written"
    );

    answered(api.dispatch(Request::ProjectOpen { path: path.clone() }));
    assert_eq!(tracks_open(&mut api, &path), before);
}

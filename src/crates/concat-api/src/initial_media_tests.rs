// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;

fn native() -> (Api, tempfile::TempDir) {
    let scratch = tempfile::tempdir().unwrap();
    let dirs = AppDirs {
        config: scratch.path().join("config"),
        data: scratch.path().join("data"),
    };
    (
        Api::for_native_window(dirs, Arc::new(|_: Event| {})),
        scratch,
    )
}

#[test]
fn canceled_or_empty_selection_creates_no_directory() {
    let (mut api, scratch) = native();
    let root = scratch.path().join("projects");
    assert!(
        api.create_native_from_media(
            root.to_str().unwrap(),
            "Empty",
            dm::Frame::hd(),
            true,
            vec![]
        )
        .is_err()
    );
    assert!(!root.exists());
}

#[test]
fn real_initial_media_saved_with_single_undo_record() {
    let (mut api, scratch) = native();
    let fixture = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../concat-media/fixtures/picture-starts-late.mov")
        .canonicalize()
        .unwrap();
    let item = media::probe(fixture.to_str().unwrap())
        .unwrap()
        .to_new_media();
    let size = item.size.unwrap();
    let width = size.width.get();
    let height = size.height.get();
    let rate = item.rate.unwrap();
    let root = scratch.path().join("projects");
    let (path, view) = api
        .create_native_from_media(
            root.to_str().unwrap(),
            "Picked",
            dm::Frame::hd(),
            true,
            vec![item],
        )
        .unwrap();
    assert_eq!(view.document().unwrap().items.len(), 1);
    assert_eq!((view.settings.width, view.settings.height), (width, height));
    assert_eq!(
        (view.settings.rate_num, view.settings.rate_den),
        (i64::from(rate.num()), i64::from(rate.den()))
    );
    assert!(view.can_undo);
    assert_eq!(view.revision, 1);
    let manifest = std::fs::read(projects::manifest_path(Path::new(&path))).unwrap();
    let document: serde_json::Value = serde_json::from_slice(&manifest).unwrap();
    assert_eq!(document["bkCutNativeDocument"], 1);
    assert!(document.get("clips").is_none());
    let native = std::fs::read(Path::new(&path).join("project.concat")).unwrap();
    let saved = concat_doc::file::read(&native).unwrap();
    assert_eq!(saved.document.items.len(), 1);
    assert!(saved.notes.is_empty());
    assert_eq!(document["bkCutDraft"]["retained"], true);
    let undone = api.undo(&path).unwrap();
    assert!(undone.document().unwrap().items.is_empty());
    assert!(undone.document().unwrap().media.is_empty());
    assert!(!undone.can_undo);
    assert!(undone.can_redo);
    let redone = api.redo(&path).unwrap();
    assert_eq!(redone.document().unwrap().items.len(), 1);
    api.save(&path, None).unwrap();
    api.close(&path, false).unwrap();
    assert_eq!(api.open(&path).unwrap().document().unwrap().items.len(), 1);
}

#[test]
fn existing_destination_not_overwritten() {
    let (mut api, scratch) = native();
    let root = scratch.path().join("projects");
    let occupied = root.join("Occupied");
    std::fs::create_dir_all(&occupied).unwrap();
    let marker = occupied.join("existing.txt");
    std::fs::write(&marker, b"do not replace").unwrap();
    let fixture = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../concat-media/fixtures/picture-starts-late.mov")
        .canonicalize()
        .unwrap();
    let item = media::probe(fixture.to_str().unwrap())
        .unwrap()
        .to_new_media();
    assert!(
        api.create_native_from_media(
            root.to_str().unwrap(),
            "Occupied",
            dm::Frame::hd(),
            true,
            vec![item]
        )
        .is_err()
    );
    assert_eq!(std::fs::read(marker).unwrap(), b"do not replace");
    assert!(!occupied.join("concat.json").exists());
}

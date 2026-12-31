// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! Every seed project of the earlier format imports, and the document it
//! makes keeps every rule of the model.

use std::path::PathBuf;

fn seeds() -> Vec<(String, String)> {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/seeds");
    let mut out = Vec::new();
    for entry in std::fs::read_dir(&dir).expect("the seeds are there") {
        let path = entry.expect("an entry").path();
        if path.extension().is_some_and(|e| e == "json") {
            let name = path
                .file_stem()
                .unwrap_or_default()
                .to_string_lossy()
                .into_owned();
            out.push((name, std::fs::read_to_string(&path).expect("reads")));
        }
    }
    out.sort();
    out
}

#[test]
fn every_seed_imports_and_keeps_every_rule() {
    let seeds = seeds();
    assert!(seeds.len() >= 9, "found {} seeds", seeds.len());
    for (name, text) in seeds {
        let imported = concat_import::import(&text).unwrap_or_else(|e| panic!("{name}: {e}"));
        let document = imported.document;
        let again = concat_doc::Document::load(
            document.tables().clone(),
            document.mint().clone(),
            concat_doc::Revision::default(),
        );
        assert!(again.is_ok(), "{name}: {again:?}");
        for note in &imported.notes {
            eprintln!("{name}: {note}");
        }
    }
}

#[test]
fn bkcut_caption_metadata_moves_into_the_document_not_residual_fields() {
    use concat_doc::model::{CaptionLayout, Content};
    use serde_json::{Value, json};
    let mut legacy: Value = serde_json::from_str(include_str!("seeds/title.json")).unwrap();
    let clip = &mut legacy["timelines"][0]["clips"][1];
    clip["captionSourceText"] = json!("123, original.");
    clip["text"]["content"] = json!("123 corrected");
    clip["text"]["captionLayout"] = json!("top");
    clip["offsetX"] = json!(0.15);
    clip["offsetY"] = json!(-0.25);
    let clip = clip.clone();
    legacy["clips"][1] = clip;
    let look = json!({"style":{"captionLayout":"top"},"offsetX":0.15,"offsetY":-0.25});
    legacy["timelines"][0]["tracks"][1]["captions"] = look.clone();
    legacy["tracks"][1]["captions"] = look;
    let imported = concat_import::import(&legacy.to_string()).unwrap();
    let document = imported.document;
    let (_, item) = document
        .items
        .iter()
        .find(|(_, item)| matches!(&item.content, Content::Title(_)))
        .unwrap();
    let Content::Title(title) = &item.content else {
        panic!()
    };
    assert_eq!(title.content, "123 corrected");
    assert_eq!(title.caption_layout, Some(CaptionLayout::Top));
    assert_eq!(item.caption_source_text.as_deref(), Some("123, original."));
    let lane = document.lanes.get(item.lane).unwrap();
    assert_eq!(lane.captions.as_ref().unwrap().offset_x, 0.15);
    assert_eq!(item.picture.offset_x.value, 0.15);
    let data = concat_doc::file::write(&document);
    let reopened = concat_doc::file::read(data.as_bytes()).unwrap().document;
    assert_eq!(reopened.tables(), document.tables());
}

#[test]
fn ordinary_earlier_titles_do_not_acquire_caption_metadata() {
    use concat_doc::model::Content;
    let imported = concat_import::import(include_str!("seeds/title.json")).unwrap();
    let (_, item) = imported
        .document
        .items
        .iter()
        .find(|(_, item)| matches!(&item.content, Content::Title(_)))
        .unwrap();
    let Content::Title(title) = &item.content else {
        panic!()
    };
    assert!(title.caption_layout.is_none());
    assert!(item.caption_source_text.is_none());
}

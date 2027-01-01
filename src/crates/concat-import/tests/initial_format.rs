// SPDX-License-Identifier: AGPL-3.0-or-later

//! Preservation of initial format state when loading older projects.

use concat_doc::commands::initial_format::{self, State};
use concat_doc::commands::{Command, made};
use concat_doc::model::{Media, MediaKind, Size};
use concat_doc::{Rate, TICKS_PER_SECOND, Tick, TickLen};
fn old(state: &str) -> serde_json::Value {
    serde_json::json!({
        "concat":"0.2.13","version":2,"name":"Draft","activeTimelineId":"TL1",
        "video":{"width":1920,"height":1080,"rateNum":30,"rateDen":1},
        "timelines":[{"id":"TL1","name":"Timeline 1","tracks":[{"id":"T1"}],"clips":[]}],
        "media":[],
        "bkCutInitialFormat":{"version":1,"state":state,
            "defaults":{"width":1920,"height":1080,"rateNum":30,"rateDen":1},
            "source":"newProjectDefaults","mediaId":null,"timelineId":null,
            "displayWidth":null,"displayHeight":null,"usedDefaultRate":false}
    })
}
#[test]
fn legacy_waiting_draft_keeps_pending_format_in_native_document() {
    let imported = concat_import::import(&old("waiting").to_string()).unwrap();
    let doc = imported.document;
    assert_eq!(initial_format::state(&doc), State::Waiting);
    let (doc, applied) = made(
        &doc,
        &Command::AddMedia {
            media: Media {
                path: "vertical.mov".into(),
                name: "vertical".into(),
                kind: MediaKind::Video,
                size: Size::new(1080, 1920),
                rate: Some(Rate::FPS_29_97),
                length: Some(TickLen::new(3 * TICKS_PER_SECOND).unwrap()),
                ..Media::default()
            },
        },
    )
    .unwrap();
    let id = applied.created.unwrap().typed().unwrap();
    let (doc, _) = made(
        &doc,
        &Command::AddClipsInSequence {
            media: vec![id],
            start: Tick::ZERO,
            lane: None,
            ripple: false,
        },
    )
    .unwrap();
    assert_eq!(initial_format::state(&doc), State::Matched);
    let f = &doc.sequences.get(doc.view.showing.unwrap()).unwrap().frame;
    assert_eq!((f.width.get(), f.height.get()), (1080, 1920));
}
#[test]
fn unknown_legacy_format_is_preserved_without_opt_in() {
    let mut value = old("waiting");
    value["bkCutInitialFormat"]["version"] = 99.into();
    let doc = concat_import::import(&value.to_string()).unwrap().document;
    assert_eq!(initial_format::state(&doc), State::UserSet);
    assert!(
        doc.residual
            .fields
            .iter()
            .any(|(key, raw)| key == "imported" && raw.0.contains("bkCutInitialFormat"))
    );
}

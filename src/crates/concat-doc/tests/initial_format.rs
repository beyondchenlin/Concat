// SPDX-License-Identifier: AGPL-3.0-or-later

//! Initial timeline format matching and explicit user choices.

use concat_doc::commands::initial_format::{self, State};
use concat_doc::commands::{
    Applied, Command, ExactMediaKind, GuardError, GuardScope, run, run_guarded,
};
use concat_doc::model::{
    Color, ColorSpace, Frame, LaneId, Media, MediaId, MediaKind, Model, Raw, SequenceId, Size,
};
use concat_doc::{Budget, Document, Entry, History, Origin, Rate, TICKS_PER_SECOND, Tick, TickLen};
use std::collections::HashSet;
type Hist = History<Model, Command, ()>;
fn apply(h: &mut Hist, c: Command) -> Applied {
    let o = run(h.current(), &c, Origin(0)).unwrap();
    if let Some(commit) = o.commit {
        h.record(commit, Entry::new(vec![c], (), ())).unwrap();
    }
    o.applied
}
fn project(enabled: Option<bool>) -> Hist {
    let mut h = History::new(Document::new(), Budget::default());
    apply(&mut h, Command::AddTimeline);
    if let Some(enabled) = enabled {
        let mut d = h.current().begin("Initial format", Origin(0));
        initial_format::initialize(d.tables_mut(), enabled).unwrap();
        h.record(d.commit().unwrap(), Entry::new(vec![], (), ()))
            .unwrap();
    }
    h.clear();
    h
}
fn seq(h: &Hist) -> SequenceId {
    h.current().view.showing.unwrap()
}
fn frame(h: &Hist) -> Frame {
    h.current().sequences.get(seq(h)).unwrap().frame.clone()
}
fn lane(h: &Hist, n: usize) -> LaneId {
    h.current().lanes.index().of(seq(h)).nth(n).unwrap().0
}
fn media(
    h: &mut Hist,
    kind: MediaKind,
    w: u32,
    hg: u32,
    rate: Option<Rate>,
    color: ColorSpace,
) -> MediaId {
    let path = format!("media-{}.mov", h.current().media.len());
    apply(
        h,
        Command::AddMedia {
            media: Media {
                path: path.clone(),
                name: path,
                kind,
                size: Size::new(w, hg),
                rate,
                color,
                length: Some(TickLen::new(TICKS_PER_SECOND * 3).unwrap()),
                ..Media::default()
            },
        },
    )
    .created
    .unwrap()
    .typed()
    .unwrap()
}
fn insert(h: &mut Hist, ids: Vec<MediaId>) {
    apply(
        h,
        Command::AddClipsInSequence {
            media: ids,
            start: Tick::ZERO,
            lane: None,
            ripple: false,
        },
    );
}
fn state(h: &Hist) -> State {
    initial_format::state(h.current())
}
fn dimensions(f: &Frame) -> (u32, u32) {
    (f.width.get(), f.height.get())
}
#[test]
fn audio_and_bin_do_not_match_then_first_visual_undo_redo_and_no_rematch() {
    let mut h = project(Some(true));
    let a = media(&mut h, MediaKind::Audio, 0, 0, None, ColorSpace::Sdr);
    insert(&mut h, vec![a]);
    let v = media(
        &mut h,
        MediaKind::Video,
        1080,
        1920,
        Some(Rate::FPS_29_97),
        ColorSpace::Sdr,
    );
    assert_eq!(state(&h), State::Waiting);
    let before = h.current().clone();
    insert(&mut h, vec![v]);
    let after = h.current().clone();
    assert_eq!(dimensions(&frame(&h)), (1080, 1920));
    assert_eq!(frame(&h).rate, Rate::FPS_29_97);
    assert_eq!(state(&h), State::Matched);
    assert_eq!(h.undo().unwrap().document.tables(), before.tables());
    assert_eq!(state(&h), State::Waiting);
    assert_eq!(h.redo().unwrap().document.tables(), after.tables());
    let other = media(
        &mut h,
        MediaKind::Video,
        3840,
        2160,
        Some(Rate::FPS_60),
        ColorSpace::Sdr,
    );
    insert(&mut h, vec![other]);
    assert_eq!(dimensions(&frame(&h)), (1080, 1920));
}
#[test]
fn frame_confirmation_and_canvas_change_stay_waiting_real_frame_edit_does_not() {
    let mut h = project(Some(true));
    let s = seq(&h);
    let mut f = frame(&h);
    apply(
        &mut h,
        Command::SetTimelineVideo {
            sequence: s,
            frame: f.clone(),
        },
    );
    assert_eq!(state(&h), State::Waiting);
    f.canvas = Color::rgb(12, 34, 56);
    apply(
        &mut h,
        Command::SetTimelineVideo {
            sequence: s,
            frame: f.clone(),
        },
    );
    assert_eq!(state(&h), State::Waiting);
    f.width = 1280.try_into().unwrap();
    f.height = 720.try_into().unwrap();
    apply(
        &mut h,
        Command::SetTimelineVideo {
            sequence: s,
            frame: f.clone(),
        },
    );
    assert_eq!(state(&h), State::UserSet);
    let v = media(&mut h, MediaKind::Video, 1080, 1920, None, ColorSpace::Sdr);
    insert(&mut h, vec![v]);
    assert_eq!(frame(&h), f);
}
#[test]
fn image_cap_and_even_rounding_keep_rate() {
    for (w, hg, expected) in [
        (6000, 4000, (1920, 1280)),
        (300, 200, (300, 200)),
        (301, 201, (300, 200)),
        (3, 3, (2, 2)),
        (4000, 6000, (1280, 1920)),
        (6000, 4005, (1920, 1282)),
    ] {
        let mut h = project(Some(true));
        let v = media(&mut h, MediaKind::Image, w, hg, None, ColorSpace::Sdr);
        insert(&mut h, vec![v]);
        assert_eq!(dimensions(&frame(&h)), expected);
        assert_eq!(frame(&h).rate, Rate::FPS_30);
    }
}
#[test]
fn missing_invalid_and_disabled_metadata_never_auto_match() {
    for enabled in [None, Some(false)] {
        let mut h = project(enabled);
        let v = media(&mut h, MediaKind::Video, 1080, 1920, None, ColorSpace::Sdr);
        insert(&mut h, vec![v]);
        assert_eq!(dimensions(&frame(&h)), (1920, 1080));
    }
    let mut h = project(Some(true));
    let mut d = h.current().begin("unknown metadata", Origin(0));
    d.residual
        .fields
        .push((initial_format::FIELD.into(), Raw("null".into())));
    h.record(d.commit().unwrap(), Entry::new(vec![], (), ()))
        .unwrap();
    let before = h.current().residual.clone();
    let v = media(&mut h, MediaKind::Video, 1080, 1920, None, ColorSpace::Sdr);
    insert(&mut h, vec![v]);
    assert_eq!(dimensions(&frame(&h)), (1920, 1080));
    assert_eq!(h.current().residual, before);
}
#[test]
fn unknown_dimensions_skip_and_rate_falls_back_with_canvas_preserved() {
    let mut h = project(Some(true));
    let s = seq(&h);
    let mut f = frame(&h);
    f.canvas = Color::WHITE;
    apply(
        &mut h,
        Command::SetTimelineVideo {
            sequence: s,
            frame: f,
        },
    );
    let bad = media(&mut h, MediaKind::Video, 0, 0, None, ColorSpace::Sdr);
    insert(&mut h, vec![bad]);
    assert_eq!(state(&h), State::Waiting);
    let too = media(&mut h, MediaKind::Video, 9000, 9000, None, ColorSpace::Sdr);
    insert(&mut h, vec![too]);
    assert_eq!(state(&h), State::Waiting);
    let v = media(
        &mut h,
        MediaKind::Video,
        1080,
        1920,
        Some(Rate::new(2000, 1).unwrap()),
        ColorSpace::Sdr,
    );
    insert(&mut h, vec![v]);
    assert_eq!(frame(&h).rate, Rate::FPS_30);
    assert_eq!(frame(&h).canvas, Color::WHITE);
    let raw = &h
        .current()
        .residual
        .fields
        .iter()
        .find(|(k, _)| k == initial_format::FIELD)
        .unwrap()
        .1;
    let value: serde_json::Value = serde_json::from_str(&raw.0).unwrap();
    assert_eq!(value["usedDefaultRate"], true);
}
#[test]
fn guarded_first_hdr_matches_only_waiting_and_failed_batch_changes_nothing() {
    for enabled in [Some(true), Some(false), None] {
        let mut h = project(enabled);
        let v = media(
            &mut h,
            MediaKind::Video,
            1080,
            1920,
            Some(Rate::FPS_29_97),
            ColorSpace::Pq,
        );
        let l = lane(&h, 0);
        let command = Command::AddMediaClipExact {
            media: v,
            lane: l,
            kind: ExactMediaKind::Video,
            start: Tick::ZERO,
            source_start: Tick::ZERO,
            source_end: Tick::new(TICKS_PER_SECOND),
        };
        let before = h.current().clone();
        let locks = HashSet::from([l]);
        let open = HashSet::new();
        let scope = |locks| GuardScope {
            revision: before.revision(),
            sequence: seq(&h),
            locked_lanes: locks,
        };
        assert!(matches!(
            run_guarded(&before, &command, &scope(&locks), Origin(1)),
            Err(GuardError::LockedTracks { .. })
        ));
        let failed = Command::Batch {
            commands: vec![command.clone(), command.clone()],
        };
        assert!(run_guarded(&before, &failed, &scope(&open), Origin(1)).is_err());
        assert_eq!(h.current().tables(), before.tables());
        let result = run_guarded(&before, &command, &scope(&open), Origin(1));
        if enabled == Some(true) {
            let commit = result.unwrap().commit.unwrap();
            h.record(commit, Entry::new(vec![command], (), ())).unwrap();
            assert_eq!(dimensions(&frame(&h)), (1080, 1920));
            assert_eq!(frame(&h).color, ColorSpace::Hlg);
            assert_eq!(state(&h), State::Matched);
            assert_eq!(h.undo().unwrap().document.tables(), before.tables());
        } else {
            assert!(matches!(result, Err(GuardError::UnsupportedEffect)));
        }
    }
}
#[test]
fn matching_survives_native_serialization() {
    let mut h = project(Some(true));
    let v = media(
        &mut h,
        MediaKind::Video,
        1080,
        1920,
        Some(Rate::FPS_29_97),
        ColorSpace::Sdr,
    );
    insert(&mut h, vec![v]);
    let bytes = concat_doc::file::write(h.current());
    let opened = concat_doc::file::read(bytes.as_bytes()).unwrap();
    assert_eq!(initial_format::state(&opened.document), State::Matched);
    assert_eq!(opened.document.tables(), h.current().tables());
}

// SPDX-License-Identifier: AGPL-3.0-or-later

//! Editing a single main track with linked items.

use concat_doc::commands::{
    self, Command, GuardError, GuardScope, SingleMainPlan, TemplateMedia, TemplateText,
};
use concat_doc::model::{
    ColorSpace, Content, Media, MediaId, MediaKind, Model, Size, TextRun, Title,
};
use concat_doc::{Budget, Document, Entry, History, Origin, Rate, Tick, TickLen};
use std::collections::HashSet;
type Hist = History<Model, Command, ()>;
fn t(s: f64) -> Tick {
    Tick::from_display_seconds(s).unwrap()
}
fn len(s: f64) -> TickLen {
    TickLen::new(t(s).get()).unwrap()
}
fn add(h: &mut Hist, c: Command) -> commands::Applied {
    let result = commands::run(h.current(), &c, Origin(0)).unwrap();
    if let Some(commit) = result.commit {
        h.record(commit, Entry::new(vec![c], (), ())).unwrap();
    }
    result.applied
}
fn seeded(waiting: Option<bool>, hdr: bool) -> (Hist, MediaId, MediaId) {
    let mut h = History::new(Document::new(), Budget::default());
    add(&mut h, Command::AddTimeline);
    if let Some(enabled) = waiting {
        let mut draft = h.current().begin("initial", Origin(0));
        commands::initial_format::initialize(draft.tables_mut(), enabled).unwrap();
        h.record(draft.commit().unwrap(), Entry::new(vec![], (), ()))
            .unwrap();
    }
    let v = add(
        &mut h,
        Command::AddMedia {
            media: Media {
                path: "video.mov".into(),
                name: "Video".into(),
                kind: MediaKind::Video,
                length: Some(len(12.0)),
                size: Size::new(1080, 1920),
                rate: Some(Rate::FPS_29_97),
                color: if hdr { ColorSpace::Pq } else { ColorSpace::Sdr },
                ..Media::default()
            },
        },
    )
    .created
    .unwrap()
    .typed()
    .unwrap();
    let a = add(
        &mut h,
        Command::AddMedia {
            media: Media {
                path: "sound.wav".into(),
                name: "Audio".into(),
                kind: MediaKind::Audio,
                length: Some(len(12.0)),
                has_sound: true,
                ..Media::default()
            },
        },
    )
    .created
    .unwrap()
    .typed()
    .unwrap();
    h.clear();
    (h, v, a)
}
fn media(id: MediaId, start: f64, from: f64, to: f64) -> TemplateMedia {
    TemplateMedia {
        media: id,
        start: t(start),
        source_start: t(from),
        source_end: t(to),
        volume: 0.5,
    }
}
fn text(s: &str, start: f64, duration: f64) -> TemplateText {
    TemplateText {
        start: t(start),
        len: len(duration),
        title: Title {
            content: s.into(),
            ..Title::default()
        },
        offset_y: 0.3,
    }
}
fn plan(v: MediaId, a: MediaId) -> SingleMainPlan {
    SingleMainPlan {
        start: t(1.0),
        videos: vec![media(v, 0.0, 1.0, 3.0), media(v, 2.0, 3.0, 5.0)],
        subtitles: vec![text("first", 0.0, 2.0), text("second", 2.0, 2.0)],
        overlays: vec![text("overlay", 0.0, 4.0)],
        music: vec![media(a, 0.0, 0.0, 4.0)],
        voice: vec![media(a, 0.0, 4.0, 8.0)],
    }
}
fn run(
    h: &Hist,
    c: &Command,
    locks: &HashSet<concat_doc::model::LaneId>,
) -> Result<commands::Outcome, GuardError> {
    commands::run_guarded(
        h.current(),
        c,
        &GuardScope {
            revision: h.current().revision(),
            sequence: h.current().view.showing.unwrap(),
            locked_lanes: locks,
        },
        Origin(1),
    )
}
fn apply(h: &mut Hist, c: Command) {
    let locks = h.current().lanes.ids().collect();
    let out = run(h, &c, &locks).unwrap();
    h.record(out.commit.unwrap(), Entry::new(vec![c], (), ()))
        .unwrap();
}
fn command(plan: SingleMainPlan) -> Command {
    Command::ApplySingleMainTemplate { plan }
}
fn unchanged(h: &Hist, c: &Command) {
    let before = h.current().clone();
    assert!(run(h, c, &HashSet::new()).is_err());
    assert_eq!(h.current().tables(), before.tables());
    assert_eq!(h.current().mint(), before.mint());
    assert_eq!(h.current().revision(), before.revision());
}
#[test]
fn five_roles_exact_editable_one_undo_and_locked_old_lanes_unchanged() {
    let (mut h, v, a) = seeded(None, false);
    let before = h.current().clone();
    let p = plan(v, a);
    apply(&mut h, command(p.clone()));
    let after = h.current().clone();
    let sequence = after.view.showing.unwrap();
    let lanes: Vec<_> = after.lanes.index().of(sequence).map(|(id, _)| id).collect();
    assert_eq!(lanes.len(), before.lanes.len() + 5);
    for (id, lane) in before.lanes.iter() {
        assert_eq!(after.lanes.get(id), Some(lane));
    }
    let new = &lanes[before.lanes.len()..];
    for (role, wanted) in [1, 1, 2, 2, 1].into_iter().enumerate() {
        let clips: Vec<_> = after
            .items
            .index()
            .on_lane(new[role])
            .map(|(id, _, _)| after.items.get(id).unwrap())
            .collect();
        assert_eq!(clips.len(), wanted);
        for item in clips {
            assert!(item.start >= t(1.0));
            assert!(item.end().unwrap() <= t(5.0));
            if role <= 2 {
                assert_eq!(item.sound.volume.value, 0.5);
                assert!(matches!(&item.content, Content::Media(_)));
            } else {
                assert!(matches!(&item.content, Content::Title(_)));
                assert_eq!(item.picture.offset_y.value, 0.3);
            }
        }
    }
    assert_eq!(h.undo_len(), 1);
    assert_eq!(h.undo().unwrap().document.tables(), before.tables());
    assert_eq!(h.redo().unwrap().document.tables(), after.tables());
    let file = concat_doc::file::write(&after);
    assert_eq!(
        concat_doc::file::read(file.as_bytes())
            .unwrap()
            .document
            .tables(),
        after.tables()
    );
}
#[test]
fn invalid_plan_rolls_back_and_does_not_consume_ids() {
    let (h, v, a) = seeded(None, false);
    let base = plan(v, a);
    let mut bad = Vec::new();
    let mut p = base.clone();
    p.videos[1].start = t(2.5);
    bad.push(p);
    let mut p = base.clone();
    p.videos[1].start = t(1.5);
    bad.push(p);
    let mut p = base.clone();
    p.voice[0].source_end = t(15.0);
    bad.push(p);
    let mut p = base.clone();
    p.music[0].media = v;
    bad.push(p);
    let mut p = base.clone();
    p.music[0].volume = f64::NAN;
    bad.push(p);
    let mut p = base.clone();
    p.subtitles[1].start = t(1.0);
    bad.push(p);
    let mut p = base.clone();
    p.overlays[0].len = len(5.0);
    bad.push(p);
    let mut p = base.clone();
    p.videos.clear();
    bad.push(p);
    let mut p = base.clone();
    p.overlays = vec![text("x", 0.0, 1.0); 1024];
    bad.push(p);
    for p in bad {
        unchanged(&h, &command(p));
    }
    assert!(!h.can_undo());
    let expected = run(&h, &command(base.clone()), &HashSet::new())
        .unwrap()
        .commit
        .unwrap();
    let actual = run(&h, &command(base), &HashSet::new())
        .unwrap()
        .commit
        .unwrap();
    assert_eq!(expected.document().mint(), actual.document().mint());
}
#[test]
fn existing_edit_nested_template_and_generic_lane_creation_refuse() {
    let (mut h, v, a) = seeded(None, false);
    let p = plan(v, a);
    unchanged(
        &h,
        &Command::Batch {
            commands: vec![command(p.clone())],
        },
    );
    unchanged(&h, &Command::AddTrack { bottom: false });
    apply(&mut h, command(p.clone()));
    unchanged(&h, &command(p));
    assert_eq!(h.undo_len(), 1);
}
#[test]
fn template_hdr_only_allowed_with_native_waiting_match() {
    for enabled in [Some(true), Some(false), None] {
        let (mut h, v, a) = seeded(enabled, true);
        let p = plan(v, a);
        if enabled == Some(true) {
            let before = h.current().clone();
            apply(&mut h, command(p));
            let f = &h
                .current()
                .sequences
                .get(h.current().view.showing.unwrap())
                .unwrap()
                .frame;
            assert_eq!(f.color, ColorSpace::Hlg);
            assert_eq!(f.width.get(), 1080);
            assert_eq!(f.rate, Rate::FPS_29_97);
            assert_eq!(h.undo().unwrap().document.tables(), before.tables());
        } else {
            assert!(matches!(
                run(&h, &command(p), &HashSet::new()),
                Err(GuardError::UnsupportedEffect)
            ));
        }
    }
}
#[test]
fn both_text_roles_reject_invalid_numbers_runs_and_tidy_changes() {
    let (h, v, a) = seeded(None, false);
    for val in [f64::NAN, f64::INFINITY, f64::NEG_INFINITY] {
        for field in 0..11 {
            let mut title = text("valid", 0.0, 1.0).title;
            let fields = [
                &mut title.font_size,
                &mut title.font_weight,
                &mut title.opacity,
                &mut title.stroke_width,
                &mut title.plate_radius,
                &mut title.plate_padding_x,
                &mut title.plate_padding_y,
                &mut title.line_height,
                &mut title.tracking,
                &mut title.max_width,
                &mut title.max_height,
            ];
            *fields.into_iter().nth(field).unwrap() = val;
            for overlay in [false, true] {
                let mut p = plan(v, a);
                (if overlay {
                    &mut p.overlays[0]
                } else {
                    &mut p.subtitles[0]
                })
                .title = title.clone();
                unchanged(&h, &command(p));
            }
        }
    }
    for run in [
        TextRun {
            start: 0,
            end: 99,
            font_weight: Some(700.0),
            ..TextRun::default()
        },
        TextRun {
            start: 0,
            end: 1,
            font_weight: Some(1.0),
            ..TextRun::default()
        },
        TextRun {
            start: 0,
            end: 1,
            font_scale: Some(0.0),
            ..TextRun::default()
        },
        TextRun {
            start: 0,
            end: 1,
            ..TextRun::default()
        },
    ] {
        let mut p = plan(v, a);
        p.subtitles[0].title.runs.push(run);
        unchanged(&h, &command(p));
    }
}

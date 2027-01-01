// SPDX-License-Identifier: AGPL-3.0-or-later

//! Guarded edits and their effect on document history.

use concat_doc::commands::{
    ClipMove, Command, ExactMediaKind, GuardError, GuardScope, ItemPatch, run, run_guarded,
};
use concat_doc::model::{
    Content, ItemId, LaneId, Media, MediaId, MediaKind, Model, SequenceId, Size, Title,
};
use concat_doc::{
    Budget, Document, Entry as Step, History, Origin, TICKS_PER_SECOND, Tick, TickLen,
};
use std::collections::HashSet;

type Hist = History<Model, Command, ()>;
fn at(s: f64) -> Tick {
    Tick::from_display_seconds(s).unwrap()
}
fn len(s: f64) -> TickLen {
    TickLen::new((s * TICKS_PER_SECOND as f64).round() as i64).unwrap()
}
fn apply(h: &mut Hist, command: Command) -> concat_doc::commands::Applied {
    let result = run(h.current(), &command, Origin(0)).unwrap();
    if let Some(commit) = result.commit {
        h.record(commit, Step::new(vec![command], (), ())).unwrap();
    }
    result.applied
}
fn project() -> Hist {
    let mut h = History::new(Document::new(), Budget::default());
    apply(&mut h, Command::AddTimeline);
    h.clear();
    h
}
fn sequence(h: &Hist) -> SequenceId {
    h.current().view.showing.unwrap()
}
fn lanes(h: &Hist) -> Vec<LaneId> {
    h.current()
        .lanes
        .index()
        .of(sequence(h))
        .map(|(id, _)| id)
        .collect()
}
fn file(
    h: &mut Hist,
    path: &str,
    kind: MediaKind,
    duration: Option<TickLen>,
    placeholder: bool,
) -> MediaId {
    apply(
        h,
        Command::AddMedia {
            media: Media {
                path: path.into(),
                name: path.into(),
                kind,
                length: duration,
                size: Size::new(1920, 1080),
                has_sound: true,
                placeholder,
                ..Media::default()
            },
        },
    )
    .created
    .unwrap()
    .typed()
    .unwrap()
}
fn exact(
    media: MediaId,
    lane: LaneId,
    kind: ExactMediaKind,
    dest: f64,
    from: f64,
    to: f64,
) -> Command {
    Command::AddMediaClipExact {
        media,
        lane,
        kind,
        start: at(dest),
        source_start: at(from),
        source_end: at(to),
    }
}
fn text(lane: LaneId, start: f64) -> Command {
    Command::AddTextClip {
        lane: Some(lane),
        start: at(start),
        len: Some(len(1.0)),
        above: false,
        offset_y: None,
        title: Some(Title::default()),
    }
}
fn guarded(
    h: &Hist,
    command: &Command,
    locks: &HashSet<LaneId>,
) -> Result<concat_doc::commands::Outcome, GuardError> {
    run_guarded(
        h.current(),
        command,
        &GuardScope {
            revision: h.current().revision(),
            sequence: sequence(h),
            locked_lanes: locks,
        },
        Origin(77),
    )
}
fn refused(h: &Hist, command: &Command, locks: &HashSet<LaneId>) -> GuardError {
    let snapshot = h.current().clone();
    let result = guarded(h, command, locks);
    let Err(error) = result else {
        panic!("expected refusal: {command:?}");
    };
    assert_eq!(h.current().tables(), snapshot.tables());
    assert_eq!(h.current().revision(), snapshot.revision());
    assert_eq!(h.current().mint(), snapshot.mint());
    error
}
#[test]
fn exact_video_and_audio_preserve_source_interval_and_destination() {
    let mut h = project();
    let ls = lanes(&h);
    let video = file(
        &mut h,
        "video.mp4",
        MediaKind::Video,
        Some(len(10.0)),
        false,
    );
    let audio = file(&mut h, "sound.wav", MediaKind::Audio, Some(len(6.0)), false);
    for (media, lane, kind) in [
        (video, ls[0], ExactMediaKind::Video),
        (audio, ls[1], ExactMediaKind::Audio),
    ] {
        let id: ItemId = apply(&mut h, exact(media, lane, kind, 3.5, 1.25, 4.0))
            .created
            .unwrap()
            .typed()
            .unwrap();
        let clip = h.current().items.get(id).unwrap();
        assert_eq!(clip.lane, lane);
        assert_eq!(clip.start, at(3.5));
        assert_eq!(clip.len, len(2.75));
        let Content::Media(cut) = &clip.content else {
            panic!("source")
        };
        assert_eq!(cut.media, media);
        assert_eq!(cut.time.source_at(Tick::ZERO), Some(at(1.25)));
        assert_eq!(cut.time.source_at(at(2.75)), Some(at(4.0)));
    }
    assert_eq!(lanes(&h), ls);
}
#[test]
fn exact_refuses_unknown_sources_kind_collisions_and_invalid_bounds() {
    let mut h = project();
    let ls = lanes(&h);
    let v = file(
        &mut h,
        "video.mp4",
        MediaKind::Video,
        Some(len(10.0)),
        false,
    );
    let a = file(
        &mut h,
        "audio.wav",
        MediaKind::Audio,
        Some(len(10.0)),
        false,
    );
    let unknown = file(&mut h, "unknown.mp4", MediaKind::Video, None, false);
    let slot = file(&mut h, "slot.mp4", MediaKind::Video, Some(len(10.0)), true);
    apply(
        &mut h,
        exact(v, ls[0], ExactMediaKind::Video, 0.0, 1.0, 3.0),
    );
    for command in [
        exact(v, ls[0], ExactMediaKind::Video, 0.5, 0.0, 1.0),
        exact(a, ls[0], ExactMediaKind::Audio, 4.0, 0.0, 1.0),
        exact(v, ls[1], ExactMediaKind::Audio, 0.0, 0.0, 1.0),
        exact(unknown, ls[1], ExactMediaKind::Video, 0.0, 0.0, 1.0),
        exact(slot, ls[1], ExactMediaKind::Video, 0.0, 0.0, 1.0),
        exact(v, ls[1], ExactMediaKind::Video, -1.0, 0.0, 1.0),
        exact(v, ls[1], ExactMediaKind::Video, 0.0, -0.25, 1.0),
        exact(v, ls[1], ExactMediaKind::Video, 0.0, 1.0, 10.5),
        exact(v, ls[1], ExactMediaKind::Video, 0.0, 2.0, 1.0),
        exact(v, ls[1], ExactMediaKind::Video, 0.0, 1.0, 1.001),
        exact(v, ls[1], ExactMediaKind::Video, 359999.5, 0.0, 1.0),
    ] {
        refused(&h, &command, &HashSet::new());
    }
    assert_eq!(lanes(&h), ls);
}
#[test]
fn guarded_exact_and_text_batch_is_one_native_history_step() {
    let mut h = project();
    let ls = lanes(&h);
    let v = file(
        &mut h,
        "video.mp4",
        MediaKind::Video,
        Some(len(10.0)),
        false,
    );
    let baseline = h.current().clone();
    let steps = h.undo_len();
    let command = Command::Batch {
        commands: vec![
            exact(v, ls[0], ExactMediaKind::Video, 0.0, 1.0, 3.0),
            text(ls[1], 0.0),
        ],
    };
    let result = guarded(&h, &command, &HashSet::new()).unwrap();
    h.record(result.commit.unwrap(), Step::new(vec![command], (), ()))
        .unwrap();
    assert_eq!(h.undo_len(), steps + 1);
    assert_eq!(h.current().items.len(), baseline.items.len() + 2);
    let after = h.current().clone();
    assert_eq!(h.undo().unwrap().document.tables(), baseline.tables());
    assert_eq!(h.redo().unwrap().document.tables(), after.tables());
}
#[test]
fn guarded_locks_even_noops_and_discards_all_prior_leaves() {
    let mut h = project();
    let ls = lanes(&h);
    let v = file(
        &mut h,
        "video.mp4",
        MediaKind::Video,
        Some(len(10.0)),
        false,
    );
    let id: ItemId = apply(&mut h, text(ls[1], 0.0))
        .created
        .unwrap()
        .typed()
        .unwrap();
    let locked = HashSet::from([ls[1]]);
    let noop = Command::UpdateClip {
        item: id,
        patch: ItemPatch::default(),
    };
    assert!(matches!(
        refused(&h, &noop, &locked),
        GuardError::LockedTracks { .. }
    ));
    let command = Command::Batch {
        commands: vec![exact(v, ls[0], ExactMediaKind::Video, 0.0, 0.0, 2.0), noop],
    };
    assert!(matches!(
        refused(&h, &command, &locked),
        GuardError::LockedTracks { .. }
    ));
    assert_eq!(h.current().items.len(), 1);
}
#[test]
fn guarded_moves_refuse_implicit_fallback_and_locked_destinations() {
    let mut h = project();
    let ls = lanes(&h);
    let a: ItemId = apply(&mut h, text(ls[0], 0.0))
        .created
        .unwrap()
        .typed()
        .unwrap();
    let b: ItemId = apply(&mut h, text(ls[1], 0.0))
        .created
        .unwrap()
        .typed()
        .unwrap();
    let conflict = Command::MoveClips {
        moves: vec![ClipMove {
            item: a,
            start: at(0.0),
            lane: Some(ls[1]),
        }],
    };
    assert!(matches!(
        refused(&h, &conflict, &HashSet::new()),
        GuardError::InexactPlacement | GuardError::UnsupportedEffect
    ));
    assert!(matches!(
        refused(&h, &conflict, &HashSet::from([ls[1]])),
        GuardError::LockedTracks { .. }
    ));
    let duplicate = Command::MoveClips {
        moves: vec![
            ClipMove {
                item: b,
                start: at(2.0),
                lane: Some(ls[1])
            };
            2
        ],
    };
    assert_eq!(
        refused(&h, &duplicate, &HashSet::new()),
        GuardError::DuplicateClip
    );
    let good = Command::MoveClips {
        moves: vec![ClipMove {
            item: a,
            start: at(2.0),
            lane: Some(ls[1]),
        }],
    };
    let result = guarded(&h, &good, &HashSet::new()).unwrap();
    let changed = result.commit.unwrap();
    assert_eq!(changed.document().items.get(a).unwrap().start, at(2.0));
    assert_eq!(changed.document().items.get(a).unwrap().lane, ls[1]);
}
#[test]
fn guarded_refuses_structural_ripple_stale_and_inactive_targets() {
    let mut h = project();
    let ls = lanes(&h);
    let a: ItemId = apply(&mut h, text(ls[0], 0.0))
        .created
        .unwrap()
        .typed()
        .unwrap();
    assert_eq!(
        refused(&h, &Command::AddTrack { bottom: false }, &HashSet::new()),
        GuardError::Unsupported
    );
    assert_eq!(
        refused(
            &h,
            &Command::RemoveClips {
                items: vec![a],
                ripple: true
            },
            &HashSet::new()
        ),
        GuardError::Unsupported
    );
    let old = h.current().revision();
    apply(&mut h, Command::AddTrack { bottom: false });
    let locks = HashSet::new();
    assert!(matches!(
        run_guarded(
            h.current(),
            &text(ls[1], 0.0),
            &GuardScope {
                revision: old,
                sequence: sequence(&h),
                locked_lanes: &locks
            },
            Origin(77)
        ),
        Err(GuardError::StaleRevision)
    ));
    let original = sequence(&h);
    apply(&mut h, Command::AddTimeline);
    assert_ne!(sequence(&h), original);
    assert_eq!(
        refused(
            &h,
            &Command::UpdateClip {
                item: a,
                patch: ItemPatch::default()
            },
            &locks
        ),
        GuardError::TargetChanged
    );
}
#[test]
fn guarded_batches_bound_depth_and_count_and_allow_true_noops() {
    let mut h = project();
    let ls = lanes(&h);
    let a: ItemId = apply(&mut h, text(ls[0], 0.0))
        .created
        .unwrap()
        .typed()
        .unwrap();
    let noop = Command::UpdateClip {
        item: a,
        patch: ItemPatch::default(),
    };
    assert!(
        guarded(&h, &noop, &HashSet::new())
            .unwrap()
            .commit
            .is_none()
    );
    let mut nested = noop.clone();
    for _ in 0..17 {
        nested = Command::Batch {
            commands: vec![nested],
        };
    }
    assert_eq!(
        refused(&h, &nested, &HashSet::new()),
        GuardError::BatchLimit
    );
    let wide = Command::Batch {
        commands: vec![Command::Batch { commands: vec![] }; 1024],
    };
    assert_eq!(refused(&h, &wide, &HashSet::new()), GuardError::BatchLimit);
}

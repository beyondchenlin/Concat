// SPDX-License-Identifier: AGPL-3.0-or-later
use std::cell::Cell;
use std::collections::HashSet;
use std::path::Path;

use super::ExactMediaChecks;
use crate::session::Session;
use concat_doc::commands::{self, Command, ExactMediaKind, SingleMainPlan, TemplateMedia};
use concat_doc::model::{Content, MediaId, MediaKind, Model, Title};
use concat_doc::{Document, Origin, TICKS_PER_SECOND, Tick, TickLen};

fn tick(s: f64) -> Tick {
    Tick::from_display_seconds(s).unwrap()
}
fn wave(path: &Path, seconds: u32) {
    let samples = 8000 * seconds;
    let len = samples * 2;
    let mut b = Vec::new();
    b.extend_from_slice(b"RIFF");
    b.extend_from_slice(&(36 + len).to_le_bytes());
    b.extend_from_slice(b"WAVEfmt ");
    b.extend_from_slice(&16u32.to_le_bytes());
    b.extend_from_slice(&1u16.to_le_bytes());
    b.extend_from_slice(&1u16.to_le_bytes());
    b.extend_from_slice(&8000u32.to_le_bytes());
    b.extend_from_slice(&16000u32.to_le_bytes());
    b.extend_from_slice(&2u16.to_le_bytes());
    b.extend_from_slice(&16u16.to_le_bytes());
    b.extend_from_slice(b"data");
    b.extend_from_slice(&len.to_le_bytes());
    for i in 0..samples {
        let sample = if i % 40 < 20 { 2000i16 } else { -2000i16 };
        b.extend_from_slice(&sample.to_le_bytes());
    }
    std::fs::write(path, b).unwrap();
}
struct Fixture {
    session: Session,
    command: Command,
    media: MediaId,
    source: std::path::PathBuf,
    info: crate::projects::ProjectInfo,
    lock: crate::lock::ProjectLock,
    scratch: tempfile::TempDir,
}
fn fixture() -> Fixture {
    let scratch = tempfile::tempdir().unwrap();
    let source = scratch.path().join("source.wav");
    wave(&source, 2);
    let summary = crate::media::probe(source.to_str().unwrap()).expect("actual PCM probe");
    let info = crate::projects::create(
        scratch.path().to_str().unwrap(),
        "Proof",
        640,
        360,
        30,
        1,
        [0, 0, 0, 255],
    )
    .unwrap();
    let lock = crate::lock::ProjectLock::acquire(Path::new(&info.path), "test").unwrap();
    let mut session = Session::open_info(&info).unwrap();
    let media: MediaId = session
        .apply(&Command::AddMedia {
            media: summary.to_new_media(),
        })
        .unwrap()
        .applied
        .created
        .unwrap()
        .typed()
        .unwrap();
    let doc = session.document();
    let lane = doc
        .lanes
        .index()
        .of(doc.view.showing.unwrap())
        .next()
        .unwrap()
        .0;
    let command = Command::AddMediaClipExact {
        media,
        lane,
        kind: ExactMediaKind::Audio,
        start: tick(3.25),
        source_start: tick(0.5),
        source_end: tick(1.75),
    };
    Fixture {
        session,
        command,
        media,
        source,
        info,
        lock,
        scratch,
    }
}
fn alter(
    doc: &Document<Model>,
    media: MediaId,
    edit: impl FnOnce(&mut concat_doc::model::Media),
) -> Document<Model> {
    let mut draft = doc.begin("External metadata change", Origin(0));
    draft.media.update(media, edit).unwrap();
    draft.commit().unwrap().into_document()
}
#[test]
fn actual_file_exact_edit_uses_one_history_and_reopens_with_same_identity() {
    let Fixture {
        mut session,
        command,
        info,
        lock,
        scratch,
        ..
    } = fixture();
    let before = session.document();
    let lane = before
        .lanes
        .index()
        .of(before.view.showing.unwrap())
        .nth(1)
        .unwrap()
        .0;
    let plan = Command::Batch {
        commands: vec![
            command,
            Command::AddTextClip {
                lane: Some(lane),
                above: false,
                start: tick(3.25),
                len: TickLen::new(tick(1.25).get()),
                title: Some(Title {
                    content: "可编辑字幕".into(),
                    ..Title::default()
                }),
                offset_y: None,
            },
        ],
    };
    let proof = ExactMediaChecks::probe(&before, &plan, || Ok(())).unwrap();
    let id = session.session_id();
    let rev = session.revision();
    proof.recheck(&session.document(), &plan).unwrap();
    session
        .apply_guarded(&plan, &HashSet::new(), id, rev)
        .unwrap();
    let after = session.document();
    let audio = after
        .items
        .iter()
        .find(|(_, item)| matches!(item.content, Content::Media(_)))
        .unwrap()
        .1;
    assert_eq!(audio.start, tick(3.25));
    assert_eq!(audio.len.get(), tick(1.25).get());
    let Content::Media(cut) = &audio.content else {
        panic!("media")
    };
    assert_eq!(cut.time.source_at(Tick::ZERO), Some(tick(0.5)));
    assert!(
        after.items.iter().any(
            |(_, i)| matches!(&i.content,Content::Title(title) if title.content=="可编辑字幕")
        )
    );
    session.undo().unwrap();
    assert!(session.document().same_content(&before));
    session.redo().unwrap();
    assert!(session.document().same_content(&after));
    let project_id = session.project_identity().to_owned();
    session.save(None).unwrap();
    drop(session);
    drop(lock);
    let lock = crate::lock::ProjectLock::acquire(Path::new(&info.path), "test-reopen").unwrap();
    let reopened = Session::open_info(&info).unwrap();
    assert!(reopened.document().same_content(&after));
    assert_eq!(reopened.project_identity(), project_id);
    assert_ne!(reopened.session_id(), id);
    drop(reopened);
    drop(lock);
    drop(scratch);
}
#[test]
fn proof_cannot_authorize_changed_command_or_changed_revision_even_after_undo() {
    let mut f = fixture();
    let before = f.session.document();
    let id = f.session.session_id();
    let rev = f.session.revision();
    let proof = ExactMediaChecks::probe(&before, &f.command, || Ok(())).unwrap();
    let mut changed = f.command.clone();
    if let Command::AddMediaClipExact { source_end, .. } = &mut changed {
        *source_end = tick(1.8);
    }
    assert!(proof.recheck(&before, &changed).is_err());
    let lane = before
        .lanes
        .index()
        .of(before.view.showing.unwrap())
        .next()
        .unwrap()
        .0;
    assert!(
        f.session
            .apply_guarded(&f.command, &HashSet::from([lane.to_string()]), id, rev)
            .is_err()
    );
    f.session
        .apply(&Command::AddTrack { bottom: false })
        .unwrap();
    f.session.undo().unwrap();
    assert!(f.session.document().same_content(&before));
    assert!(f.session.check_revision(id, rev).is_err());
    assert!(proof.recheck(&f.session.document(), &f.command).is_err());
}
#[test]
fn counterfeit_imported_duration_and_media_kind_are_refused_by_actual_probe() {
    let f = fixture();
    let doc = f.session.document();
    let changed = alter(&doc, f.media, |m| {
        m.length = TickLen::new(9 * TICKS_PER_SECOND)
    });
    assert!(ExactMediaChecks::probe(&changed, &f.command, || Ok(())).is_err());
    let changed = alter(&doc, f.media, |m| m.kind = MediaKind::Video);
    let mut wrong = f.command.clone();
    if let Command::AddMediaClipExact { kind, .. } = &mut wrong {
        *kind = ExactMediaKind::Video;
    }
    assert!(ExactMediaChecks::probe(&changed, &wrong, || Ok(())).is_err());
}
#[test]
fn same_path_same_length_replacement_invalidates_open_file_identity() {
    let f = fixture();
    let doc = f.session.document();
    let proof = ExactMediaChecks::probe(&doc, &f.command, || Ok(())).unwrap();
    let replacement = f.scratch.path().join("replacement.wav");
    wave(&replacement, 2);
    std::fs::remove_file(&f.source).unwrap();
    std::fs::rename(replacement, &f.source).unwrap();
    assert!(proof.recheck(&doc, &f.command).is_err());
    assert!(f.session.document().items.is_empty());
}
#[test]
fn removed_or_modified_source_is_refused() {
    let f = fixture();
    let doc = f.session.document();
    let proof = ExactMediaChecks::probe(&doc, &f.command, || Ok(())).unwrap();
    wave(&f.source, 3);
    assert!(proof.recheck(&doc, &f.command).is_err());
    std::fs::remove_file(&f.source).unwrap();
    assert!(ExactMediaChecks::probe(&doc, &f.command, || Ok(())).is_err());
}
#[test]
fn stop_during_real_probe_refuses_late_admission() {
    let f = fixture();
    let calls = Cell::new(0);
    let doc = f.session.document();
    let result = ExactMediaChecks::probe(&doc, &f.command, || {
        calls.set(calls.get() + 1);
        if calls.get() < 3 {
            Ok(())
        } else {
            Err("stopped after file probe".into())
        }
    });
    assert!(result.is_err());
    assert_eq!(calls.get(), 3);
    assert!(f.session.document().items.is_empty());
}
#[test]
fn different_imported_row_or_empty_proof_does_not_authorize_new_source() {
    let f = fixture();
    let doc = f.session.document();
    let proof = ExactMediaChecks::probe(&doc, &f.command, || Ok(())).unwrap();
    let changed = alter(&doc, f.media, |m| m.path = "another.wav".into());
    assert!(proof.recheck(&changed, &f.command).is_err());
    let empty = Command::Batch { commands: vec![] };
    let none = ExactMediaChecks::probe(&doc, &empty, || Ok(())).unwrap();
    assert!(none.recheck(&doc, &f.command).is_err());
}
#[test]
fn typed_template_cannot_hide_counterfeit_video() {
    let f = fixture();
    let doc = alter(&f.session.document(), f.media, |m| {
        m.kind = MediaKind::Video
    });
    let plan = Command::ApplySingleMainTemplate {
        plan: SingleMainPlan {
            start: Tick::ZERO,
            videos: vec![TemplateMedia {
                media: f.media,
                start: Tick::ZERO,
                source_start: Tick::ZERO,
                source_end: tick(1.0),
                volume: 1.0,
            }],
            subtitles: vec![],
            overlays: vec![],
            music: vec![],
            voice: vec![],
        },
    };
    let calls = Cell::new(0);
    assert!(
        ExactMediaChecks::probe(&doc, &plan, || {
            calls.set(calls.get() + 1);
            Ok(())
        })
        .is_err()
    );
    assert!(calls.get() >= 3, "must reach the real decoder");
}
#[test]
fn invalid_and_nested_template_are_refused_before_source_probe() {
    let f = fixture();
    let doc = f.session.document();
    let plan = Command::ApplySingleMainTemplate {
        plan: SingleMainPlan {
            start: Tick::ZERO,
            videos: vec![TemplateMedia {
                media: f.media,
                start: Tick::ZERO,
                source_start: Tick::ZERO,
                source_end: tick(1.0),
                volume: f64::INFINITY,
            }],
            subtitles: vec![],
            overlays: vec![],
            music: vec![],
            voice: vec![],
        },
    };
    let calls = Cell::new(0);
    assert!(
        ExactMediaChecks::probe(&doc, &plan, || {
            calls.set(calls.get() + 1);
            Ok(())
        })
        .is_err()
    );
    assert_eq!(calls.get(), 1, "only initial active check, no file probe");
}

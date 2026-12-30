// SPDX-License-Identifier: AGPL-3.0-or-later
use super::*;
use crate::doc_view::bench::Bench;
use crate::host::frame_publication_tests::with_window;

#[test]
fn relink_invalidates_only_the_replaced_items_jobs_and_waveforms() {
    with_window(|_, studio, _| {
        for id in ["m1", "m10"] {
            studio.art_pending.insert(poster_key(id));
            studio.art_pending.insert(art_key(id, Some(2)));
            studio.window_pending.insert(window_key(id, 3, 1));
            studio.window_failed.insert(window_key(id, 4, 0));
            for prefix in ["", "end|"] {
                studio
                    .waves
                    .borrow_mut()
                    .insert(format!("{prefix}{id}#2|0.00"), "old".into());
            }
        }
        let old = studio.art_versions.get("m1").copied();
        studio.forget_failed_art(&["m1".to_owned()]);
        assert_ne!(old, studio.art_versions.get("m1").copied());
        assert!(!studio.art_versions.contains_key("m10"));
        for (id, kept) in [("m1", false), ("m10", true)] {
            assert_eq!(studio.art_pending.contains(&poster_key(id)), kept);
            assert_eq!(studio.art_pending.contains(&art_key(id, Some(2))), kept);
            assert_eq!(studio.window_pending.contains(&window_key(id, 3, 1)), kept);
            assert_eq!(studio.window_failed.contains(&window_key(id, 4, 0)), kept);
            for prefix in ["", "end|"] {
                assert_eq!(
                    studio
                        .waves
                        .borrow()
                        .contains_key(&format!("{prefix}{id}#2|0.00")),
                    kept
                );
            }
        }
    });
}

#[test]
fn a_cached_cell_can_be_shown_before_the_whole_filmstrip() {
    with_window(|_, studio, _| {
        let mut bench = Bench::new();
        let file = bench.add_media("clip.mov", model::MediaKind::Video, 16.0);
        let file = doc_view::media(bench.doc(), file).unwrap().clone();
        let session = studio.session.as_mut().unwrap();
        let made = |change: concat_host::Change| change.applied.created.unwrap();
        let media = made(session.apply(&Command::AddMedia { media: file }).unwrap())
            .typed::<MediaId>()
            .unwrap();
        let lane = doc_view::lanes(&session.document())[0];
        let id = made(
            session
                .apply(&Command::AddClip {
                    media,
                    lane,
                    start: Tick::ZERO,
                    ripple: false,
                })
                .unwrap(),
        )
        .typed::<ItemId>()
        .unwrap();
        studio.refresh_document();
        let mut clip = doc_view::item(studio.doc(), id).unwrap().clone();
        clip.len = doc_view::len(1.0);
        let (level, cell) = strip_window(0.0, 1.0 / 16.0, 16.0).unwrap();
        let frame = concat_core::frame::Frame::black(64, 16);
        studio.windows.insert(
            window_key(&media.to_string(), level, cell),
            Strip::of(&frame, 4),
        );
        assert_eq!(studio.strip_of(&clip).frames, 4);
        studio
            .strips
            .insert(media.to_string(), Strip::of(&frame, 8));
        assert_eq!(studio.strip_of(&clip).frames, 4);
        studio.windows.clear();
        assert_eq!(studio.strip_of(&clip).frames, 8);
    });
}

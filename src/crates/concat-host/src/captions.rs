// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! What was said in a clip, as captions: the one way words heard become
//! captions, for every caller - the desktop's Captions sheet, the phone app
//! and an agent through the API - so captions look and time the same
//! whoever asked for them.
//!
//! Captions go on a caption lane, laid by one `PlaceCaptions`: one edit
//! however many there are, and one look the lane keeps, so restyling them
//! all is one `SetCaptionLook` rather than an edit to every caption.

use concat_doc::commands::{Command, Cue};
use concat_doc::model::{CaptionLayout, CaptionLook, Color, TextAlign, Title};
use concat_doc::{Tick, TickLen};

/// Where a caption sits, by the sheet's row: a frame-height fraction from
/// the centre, positive down. Bottom, centre, top.
pub const CAPTION_OFFSETS: [f64; 3] = [0.35, 0.0, -0.35];

/// A caption's cap height by the sheet's row, as a fraction of the frame:
/// small, medium, large.
pub const CAPTION_SIZES: [f64; 3] = [0.04, 0.05, 0.065];

/// The shortest a caption stays up, in seconds: a word on its own is not a
/// flicker.
const SHORTEST: f64 = 0.2;

/// One stretch of speech: when it starts and ends in the clip's own
/// source, in seconds, and its words.
#[derive(Clone, Debug, PartialEq)]
pub struct Heard {
    /// Seconds into the clip's sound.
    pub start: f64,
    /// Seconds into the clip's sound.
    pub end: f64,
    /// What was said.
    pub text: String,
}

/// The cues for what was heard in a clip that starts at `clip_start` on
/// the timeline and plays at `speed`: one a stretch, where it was said and
/// never shorter than a word can be read. Stretches with no words are left
/// out.
pub fn heard_cues(heard: &[Heard], clip_start: f64, speed: f64) -> Vec<Cue> {
    let speed = if speed > 0.0 { speed } else { 1.0 };
    heard
        .iter()
        .filter(|stretch| !stretch.text.trim().is_empty())
        .filter_map(|stretch| {
            let start = Tick::from_display_seconds((clip_start + stretch.start / speed).max(0.0))?;
            let seconds = ((stretch.end - stretch.start) / speed).max(SHORTEST);
            let len = TickLen::try_from(Tick::from_display_seconds(seconds)?.get()).ok()?;
            Some(Cue {
                start,
                len,
                words: stretch.text.trim().to_owned(),
                original_text: None,
            })
        })
        .collect()
}

/// One recognized interval. The display words and the exact recognition
/// are separate: editing display punctuation must not erase the source.
pub struct SpokenCaption<'a> {
    pub start: f64,
    pub end: f64,
    pub text: &'a str,
    pub original_text: Option<&'a str>,
}

/// Map forward, constant-speed speech into a new caption lane. The whole
/// result is refused on invalid or overlapping timing: never extend a short
/// cue beyond the actual audio, silently truncate one, or move it to a gap.
pub fn auto_cues<'a>(
    heard: impl IntoIterator<Item = SpokenCaption<'a>>,
    clip_start: f64,
    speed: f64,
    duration: f64,
) -> Result<Vec<Cue>, String> {
    let window = duration * speed;
    if !clip_start.is_finite() || clip_start < 0.0 || !speed.is_finite()
        || speed <= 0.0 || !duration.is_finite() || duration <= 0.0
        || !window.is_finite() || window <= 0.0
    {
        return Err("Automatic captions require a valid forward audio interval".to_owned());
    }
    let clip_end = Tick::from_display_seconds(clip_start + duration)
        .ok_or("Caption clip end is out of range")?;
    let mut previous = 0.0;
    let mut previous_tick = Tick::from_display_seconds(clip_start)
        .ok_or("Caption clip start is out of range")?;
    let mut output = Vec::new();
    for (index, segment) in heard.into_iter().enumerate() {
        if segment.text.trim().is_empty() { continue; }
        let a = segment.start;
        let b = segment.end;
        if !a.is_finite() || !b.is_finite() || a < previous || b <= a
            || a >= window || b > window + 1e-7
        {
            return Err(format!("Caption {} has an invalid or overlapping source interval", index + 1));
        }
        let end = b.min(window);
        let at = Tick::from_display_seconds(clip_start + a / speed)
            .ok_or("Caption start is out of range")?;
        let until = Tick::from_display_seconds(clip_start + end / speed)
            .ok_or("Caption end is out of range")?;
        if at < previous_tick || until > clip_end {
            return Err(format!("Caption {} crosses a timeline boundary", index + 1));
        }
        let len = (until - at).to_len().ok_or("Caption duration is too short")?;
        output.push(Cue {
            start: at, len,
            words: segment.text.trim().to_owned(),
            original_text: Some(segment.original_text.unwrap_or(segment.text).to_owned()),
        });
        previous = end;
        previous_tick = until;
    }
    Ok(output)
}

/// A caption lane's look: the kept look where there is one (family,
/// weight, colours, stroke, shadow, background) at the sheet's size and
/// place, the bundled face otherwise. `look` is (offset from the middle,
/// size).
pub fn caption_look(look: (f64, f64), base: Option<&Title>) -> CaptionLook {
    let (offset_y, font_size) = look;
    let title = match base {
        Some(base) => Title {
            content: String::new(),
            font_size,
            max_width: 0.0,
            max_height: 0.0,
            caption_layout: None,
            // Runs are some words' looks, and these are other words.
            runs: Vec::new(),
            ..base.clone()
        },
        None => Title {
            content: String::new(),
            font_family: "Hanken Grotesk".to_owned(),
            font_size,
            font_weight: 600.0,
            ..Title::default()
        },
    };
    CaptionLook { title, offset_x: 0.0, offset_y }
}

/// The spoken-caption preset uses the bundled Chinese face and the native
/// automatic-caption layout profile. Legacy and imported titles stay unchanged.
pub fn auto_caption_look(look: (f64, f64)) -> CaptionLook {
    let mut result = caption_look(look, None);
    result.title.caption_layout = Some(if look.0 > 0.0 {
        CaptionLayout::Bottom
    } else if look.0 < 0.0 {
        CaptionLayout::Top
    } else {
        CaptionLayout::Middle
    });
    result.title.font_family = "Noto Sans CJK SC".to_owned();
    result.title.font_weight = 600.0;
    result.title.align = TextAlign::Center;
    result.title.stroke_width = 0.002;
    result.title.stroke_color = Color::BLACK;
    result.title.line_height = 1.25;
    result.title.max_width = 0.84;
    result
}

/// `cues` laid on a new caption lane in `look` over `base`, as one edit.
/// None when no cue has words.
pub fn place_captions(cues: Vec<Cue>, look: (f64, f64), base: Option<&Title>) -> Option<Command> {
    let cues: Vec<Cue> = cues
        .into_iter()
        .filter(|cue| !cue.words.trim().is_empty())
        .collect();
    (!cues.is_empty()).then(|| Command::PlaceCaptions {
        lane: None,
        look: caption_look(look, base),
        cues,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::test_doc::Doc;
    use concat_doc::model::{Color, Content, LaneId};

    fn heard(start: f64, end: f64, text: &str) -> Heard {
        Heard {
            start,
            end,
            text: text.to_owned(),
        }
    }

    fn secs(len: TickLen) -> f64 {
        concat_doc::TickDur::from(len).display_seconds()
    }

    #[test]
    fn a_stretch_lands_where_it_was_said_at_the_clips_speed() {
        let cues = heard_cues(
            &[heard(2.0, 4.0, " hello "), heard(5.0, 5.05, "hi")],
            10.0,
            2.0,
        );
        assert_eq!(cues[0].start.display_seconds(), 11.0);
        assert_eq!(secs(cues[0].len), 1.0);
        assert_eq!(cues[0].words, "hello");
        assert_eq!(cues[1].start.display_seconds(), 12.5);
        assert_eq!(secs(cues[1].len), SHORTEST, "long enough to read");
    }

    #[test]
    fn auto_cues_preserve_recognition_and_exact_short_timing() {
        let cues = auto_cues([
            SpokenCaption { start: 0.0, end: 0.1, text: "3.14", original_text: Some("3.14!") },
            SpokenCaption { start: 0.1, end: 4.0, text: "next", original_text: None },
        ], 10.0, 2.0, 2.0).unwrap();
        assert_eq!(cues.len(), 2);
        assert_eq!(cues[0].start.display_seconds(), 10.0);
        assert_eq!(secs(cues[0].len), 0.05);
        assert_eq!(cues[0].original_text.as_deref(), Some("3.14!"));
        assert_eq!(cues[1].original_text.as_deref(), Some("next"));
        assert_eq!(cues[1].start + cues[1].len, Tick::from_display_seconds(12.0).unwrap());
    }

    #[test]
    fn auto_cues_refuse_the_whole_invalid_batch() {
        for (start, end) in [(0.5, 3.0), (2.0, 4.1), (f64::NAN, 3.0), (2.0, 2.0), (4.0, 4.00000001)] {
            let result = auto_cues([
                SpokenCaption { start: 0.0, end: 1.0, text: "one", original_text: None },
                SpokenCaption { start, end, text: "two", original_text: None },
            ], 0.0, 2.0, 2.0);
            assert!(result.is_err(), "{start}..{end}");
        }
        for speed in [0.0, -1.0, f64::INFINITY, f64::NAN] {
            assert!(auto_cues([], 0.0, speed, 2.0).is_err());
        }
    }

    #[test]
    fn a_stretch_with_no_words_is_left_out() {
        assert!(heard_cues(&[heard(0.0, 1.0, "   ")], 0.0, 1.0).is_empty());
        assert!(place_captions(Vec::new(), (0.0, 0.05), None).is_none());
    }

    /// Placed captions are one edit on one new caption lane, each a title
    /// in the lane's look with its own words; one change to the look
    /// restyles them all and keeps their words.
    #[test]
    fn captions_are_one_lane_one_edit_and_one_look() {
        let mut doc = Doc::new();
        let lanes = doc.model().lanes.len();
        let cues = heard_cues(
            &[
                heard(0.0, 1.5, "one"),
                heard(1.0, 3.0, "two"),
                heard(4.0, 5.0, "three"),
            ],
            0.0,
            1.0,
        );
        let command = place_captions(cues, (CAPTION_OFFSETS[0], CAPTION_SIZES[1]), None)
            .expect("words to place");
        let lane: LaneId = doc
            .apply(command)
            .created
            .expect("the lane")
            .typed()
            .expect("a lane");
        assert_eq!(doc.model().lanes.len(), lanes + 1, "one new lane");
        let on = |doc: &Doc| -> Vec<(String, Color, f64)> {
            doc.model()
                .items
                .index()
                .on_lane(lane)
                .filter_map(|(id, _, _)| doc.model().items.get(id).cloned())
                .map(|item| match &item.content {
                    Content::Title(title) => (
                        title.content.clone(),
                        title.color,
                        item.picture.offset_y.value,
                    ),
                    _ => panic!("a title"),
                })
                .collect()
        };
        let captions = on(&doc);
        assert_eq!(captions.len(), 3);
        assert!(captions.iter().all(|c| c.2 == CAPTION_OFFSETS[0]));
        let mut look = doc
            .model()
            .lanes
            .get(lane)
            .and_then(|lane| lane.captions.clone())
            .expect("a caption lane");
        let gold = Color::rgb(0xff, 0xd6, 0x0a);
        look.title.color = gold;
        look.offset_y = -0.3;
        doc.apply(Command::SetCaptionLook {
            lane,
            look: Some(look),
            preserve_positions: false,
        });
        assert_eq!(
            on(&doc),
            vec![
                ("one".to_owned(), gold, -0.3),
                ("two".to_owned(), gold, -0.3),
                ("three".to_owned(), gold, -0.3),
            ]
        );
    }

    #[test]
    fn auto_caption_profile_is_opt_in_and_keeps_the_bundled_font() {
        for (offset, expected) in [(0.35, CaptionLayout::Bottom), (0.0, CaptionLayout::Middle), (-0.35, CaptionLayout::Top)] {
            let look = auto_caption_look((offset, 0.05));
            assert_eq!(look.title.caption_layout, Some(expected));
            assert_eq!(look.title.font_family, "Noto Sans CJK SC");
            assert_eq!(look.title.align, TextAlign::Center);
            assert_eq!(look.title.font_size, 0.05);
            assert_eq!(look.title.max_width, 0.84);
            assert_eq!(look.title.stroke_color, Color::BLACK);
            assert_eq!(look.title.line_height, 1.25);
            assert_eq!(look.offset_x, 0.0);
            assert_eq!(look.offset_y, offset);
            assert!(caption_look((offset, 0.05), Some(&look.title)).title.caption_layout.is_none());
        }
    }

}

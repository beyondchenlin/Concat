// SPDX-License-Identifier: AGPL-3.0-or-later
//! One-time native format matching, stored with the same document revision
//! as the real visual insertion. Unknown metadata cannot opt a project in.

use super::CommandError;
use crate::model::{
    ColorSpace, Content, Frame, Media, MediaId, MediaKind, Model, Raw, SequenceId, Take,
};
use crate::{Rate, Schema};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::num::NonZeroU32;

/// Versioned extension in the one native document (not a second edit model).
pub const FIELD: &str = "bkCutInitialFormat";

/// Why automatic matching is, or is not, active.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub enum State {
    /// Waiting for the first eligible visual insertion.
    Waiting,
    /// The initial format has already been matched to a visual asset.
    Matched,
    /// The user explicitly chose the format.
    UserSet,
    /// Automatic format matching is disabled for this document.
    Disabled,
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Defaults {
    width: u32,
    height: u32,
    rate_num: u32,
    rate_den: u32,
    #[serde(default = "sdr")]
    color_space: String,
    #[serde(default = "black")]
    canvas: String,
}
fn sdr() -> String {
    "sdr".into()
}
fn black() -> String {
    "#000000".into()
}
fn valid_rate(num: u32, den: u32) -> bool {
    num > 0 && den > 0 && u64::from(num) <= 1000 * u64::from(den)
}
fn valid_size(w: u32, h: u32) -> bool {
    (1..=8192).contains(&w) && (1..=8192).contains(&h)
}
impl Defaults {
    fn sane(&self) -> bool {
        valid_size(self.width, self.height)
            && valid_rate(self.rate_num, self.rate_den)
            && matches!(self.color_space.as_str(), "sdr" | "hlg" | "pq")
            && self.canvas.strip_prefix('#').is_some_and(|s| {
                matches!(s.len(), 6 | 8) && s.bytes().all(|b| b.is_ascii_hexdigit())
            })
    }
    fn of(frame: &Frame) -> Option<Self> {
        let color_space = match frame.color {
            ColorSpace::Sdr => "sdr",
            ColorSpace::Hlg => "hlg",
            ColorSpace::Pq => "pq",
            ColorSpace::Unknown(_) => return None,
        };
        let c = frame.canvas;
        let canvas = if c.a == 255 {
            format!("#{:02x}{:02x}{:02x}", c.r, c.g, c.b)
        } else {
            format!("#{:02x}{:02x}{:02x}{:02x}", c.r, c.g, c.b, c.a)
        };
        let result = Self {
            width: frame.width.get(),
            height: frame.height.get(),
            rate_num: frame.rate.num(),
            rate_den: frame.rate.den(),
            color_space: color_space.into(),
            canvas,
        };
        result.sane().then_some(result)
    }
}

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct InitialFormat {
    version: u32,
    state: State,
    defaults: Defaults,
    source: String,
    media_id: Option<String>,
    timeline_id: Option<String>,
    display_width: Option<u32>,
    display_height: Option<u32>,
    used_default_rate: bool,
}
impl InitialFormat {
    fn parse(raw: &str) -> Option<Self> {
        let value: Self = serde_json::from_str(raw).ok()?;
        if value.version != 1 || !value.defaults.sane() {
            return None;
        }
        match value.state {
            State::Waiting | State::Disabled => {
                if value.source != "newProjectDefaults"
                    || value.media_id.is_some()
                    || value.timeline_id.is_some()
                    || value.display_width.is_some()
                    || value.display_height.is_some()
                    || value.used_default_rate
                {
                    return None;
                }
            }
            State::Matched => {
                if value.source != "visualTimelineInsertion"
                    || value.display_width.is_none_or(|v| v == 0)
                    || value.display_height.is_none_or(|v| v == 0)
                {
                    return None;
                }
            }
            State::UserSet => {}
        }
        Some(value)
    }
}
fn read(model: &Model) -> Option<InitialFormat> {
    let mut fields = model.residual.fields.iter().filter(|(key, _)| key == FIELD);
    let (_, raw) = fields.next()?;
    if fields.next().is_some() {
        return None;
    }
    InitialFormat::parse(&raw.0)
}
/// Missing, malformed and newer metadata leave the existing frame alone.
pub fn state(model: &Model) -> State {
    read(model).map_or(State::UserSet, |value| value.state)
}

/// Read-only provenance for the project settings display.
pub fn matched_media(model: &Model) -> Option<MediaId> {
    let value = read(model)?;
    if value.state != State::Matched {
        return None;
    }
    value.media_id?.parse().ok()
}

/// Whether matching used the configured rate because the source had none.
pub fn used_default_rate(model: &Model) -> bool {
    read(model).is_some_and(|value| value.used_default_rate)
}
fn write(model: &mut Model, value: &InitialFormat) -> Result<(), CommandError> {
    let raw = Raw(serde_json::to_string(value).map_err(|e| CommandError::Refused(e.to_string()))?);
    if let Some((_, existing)) = model
        .residual
        .fields
        .iter_mut()
        .find(|(key, _)| key == FIELD)
    {
        *existing = raw;
    } else {
        model.residual.fields.push((FIELD.into(), raw));
    }
    Ok(())
}

/// Initialize only a newly prepared, empty native draft. No old edit is
/// opted in by an import or a preference change.
pub fn initialize(model: &mut Model, enabled: bool) -> Result<(), CommandError> {
    if !model.items.is_empty()
        || !model.media.is_empty()
        || model.residual.fields.iter().any(|(key, _)| key == FIELD)
    {
        return Err(CommandError::Refused(
            "Initial format is only initialized on a new empty draft.".into(),
        ));
    }
    let frame = model
        .view
        .showing
        .and_then(|seq| model.sequences.get(seq))
        .ok_or_else(|| CommandError::Refused("A new draft must have a timeline.".into()))?;
    let defaults = Defaults::of(&frame.frame).ok_or_else(|| {
        CommandError::Refused("The initial frame is outside supported limits.".into())
    })?;
    write(
        model,
        &InitialFormat {
            version: 1,
            state: if enabled {
                State::Waiting
            } else {
                State::Disabled
            },
            defaults,
            source: "newProjectDefaults".into(),
            media_id: None,
            timeline_id: None,
            display_width: None,
            display_height: None,
            used_default_rate: false,
        },
    )
}

/// Translate recognized legacy metadata and provenance ids. Unrecognized
/// fields remain in the importer's preserved text instead of being changed.
pub fn import_legacy(
    model: &mut Model,
    value: &serde_json::Value,
    media: impl Fn(&str) -> Option<MediaId>,
    sequence: impl Fn(&str) -> Option<SequenceId>,
) -> bool {
    if model.residual.fields.iter().any(|(key, _)| key == FIELD) {
        return false;
    }
    let Some(mut initial) = InitialFormat::parse(&value.to_string()) else {
        return false;
    };
    initial.media_id = initial
        .media_id
        .as_deref()
        .and_then(media)
        .map(|id| id.to_string());
    initial.timeline_id = initial
        .timeline_id
        .as_deref()
        .and_then(sequence)
        .map(|id| id.to_string());
    write(model, &initial).is_ok()
}

/// Compare the stored creation defaults, not the current frame.
pub fn matches_creation_defaults(model: &Model, frame: &Frame, enabled: bool) -> bool {
    let Some(value) = read(model) else {
        return false;
    };
    let Some(expected) = Defaults::of(frame) else {
        return false;
    };
    value.state
        == if enabled {
            State::Waiting
        } else {
            State::Disabled
        }
        && value.defaults.width == expected.width
        && value.defaults.height == expected.height
        && Rate::new(value.defaults.rate_num, value.defaults.rate_den).ok() == Some(frame.rate)
        && value.defaults.color_space == expected.color_space
        && value.defaults.canvas.eq_ignore_ascii_case(&expected.canvas)
}

pub(crate) fn user_set(model: &mut Model) -> Result<(), CommandError> {
    if let Some(mut initial) = read(model) {
        initial.state = State::UserSet;
        initial.source = "user".into();
        write(model, &initial)?;
    }
    Ok(())
}

fn format_for(media: &Media, frame: &Frame) -> Option<(Frame, bool)> {
    if media.placeholder {
        return None;
    }
    let size = media.size?;
    let (w, h) = (size.width.get(), size.height.get());
    let mut next = frame.clone();
    let mut fallback = false;
    let (width, height) = match media.kind {
        MediaKind::Image => {
            let scale = (1920.0 / f64::from(w.max(h))).min(1.0);
            let even = |side: u32| {
                let nearest = ((f64::from(side) * scale / 2.0).round() as u32) * 2;
                nearest.clamp(2, (side / 2 * 2).max(2))
            };
            (even(w), even(h))
        }
        MediaKind::Video => {
            if let Some(rate) = media.rate.filter(|rate| valid_rate(rate.num(), rate.den())) {
                next.rate = rate;
            } else {
                fallback = true;
            }
            (w, h)
        }
        _ => return None,
    };
    if !valid_size(width, height) || !valid_rate(next.rate.num(), next.rate.den()) {
        return None;
    }
    next.width = NonZeroU32::new(width)?;
    next.height = NonZeroU32::new(height)?;
    Some((next, fallback))
}

/// Derive from actual new native items, not the bin or the proposed plan.
/// This is also the independent guard's expected-frame calculation.
pub(crate) fn match_inserted(before: &Model, after: &mut Model) -> Result<(), CommandError> {
    if state(before) != State::Waiting {
        return Ok(());
    }
    let Some(mut initial) = read(after) else {
        return Ok(());
    };
    if initial.state != State::Waiting {
        return Ok(());
    }
    let changes = <Model as Schema>::diff(before, after).items;
    let first = changes
        .added
        .iter()
        .filter_map(|(id, item)| {
            let Content::Media(cut) = &item.content else {
                return None;
            };
            if cut.take != Take::Whole {
                return None;
            }
            let media = after.media.get(cut.media)?;
            let sequence = after.lanes.get(item.lane)?.sequence;
            let frame = &after.sequences.get(sequence)?.frame;
            let (next, fallback) = format_for(media, frame)?;
            Some((sequence, *id, cut.media, media.size?, next, fallback))
        })
        .min_by_key(|(sequence, id, ..)| (*sequence, *id));
    let Some((sequence, _, media, size, frame, fallback)) = first else {
        return Ok(());
    };
    after.sequences.update(sequence, |seq| seq.frame = frame)?;
    initial.state = State::Matched;
    initial.source = "visualTimelineInsertion".into();
    initial.media_id = Some(media.to_string());
    initial.timeline_id = Some(sequence.to_string());
    initial.display_width = Some(size.width.get());
    initial.display_height = Some(size.height.get());
    initial.used_default_rate = fallback;
    write(after, &initial)
}

fn hdr_sequences(model: &Model) -> HashSet<SequenceId> {
    model
        .items
        .iter()
        .filter_map(|(_, item)| {
            let Content::Media(cut) = &item.content else {
                return None;
            };
            if cut.take != Take::Whole {
                return None;
            }
            let media = model.media.get(cut.media)?;
            if media.placeholder
                || media.kind != MediaKind::Video
                || !matches!(media.color, ColorSpace::Hlg | ColorSpace::Pq)
            {
                return None;
            }
            Some(model.lanes.get(item.lane)?.sequence)
        })
        .collect()
}

/// Follow the native editor's existing first-HDR policy, after the format
/// projection. Established timelines keep explicit color on later edits.
pub(crate) fn follow_first_hdr(before: &Model, after: &mut Model) -> Result<(), CommandError> {
    let changes = <Model as Schema>::diff(before, after);
    if changes.items.is_empty() && changes.media.is_empty() {
        return Ok(());
    }
    let had = hdr_sequences(before);
    let now = hdr_sequences(after);
    for seq in now.difference(&had).copied() {
        if before.sequences.contains(seq)
            && after
                .sequences
                .get(seq)
                .is_some_and(|s| s.frame.color == ColorSpace::Sdr)
        {
            after
                .sequences
                .update(seq, |s| s.frame.color = ColorSpace::Hlg)?;
        }
    }
    Ok(())
}

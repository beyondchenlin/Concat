// SPDX-License-Identifier: AGPL-3.0-or-later
//! Typed single-main film plans. No paths, caller-minted IDs or arbitrary edits.

use super::clips::{exact_source, exact_span};
use super::place::Stack;
use super::{CommandError, Ed, ExactMediaKind, first_line, refuse};
use crate::model::{
    CaptionLayout, Content, Item, Lane, LaneId, MediaId, Model, OrderKey, SequenceId, TextAlign,
    TextCase, TextRun, Title,
};
use crate::{Schema, Tick, TickLen, TypedId};

/// Maximum number of clips in one template, inherited from the plan limit.
pub const MAX_TEMPLATE_CLIPS: usize = 1023;

/// One exact range of an imported source.
#[derive(Clone, PartialEq, Debug)]
pub struct TemplateMedia {
    /// The imported native identity.
    pub media: MediaId,
    /// Relative start, in native ticks.
    pub start: Tick,
    /// Inclusive source in-point.
    pub source_start: Tick,
    /// Exclusive source out-point.
    pub source_end: Tick,
    /// Requested linear gain, zero to one.
    pub volume: f64,
}

/// A native editable text clip.
#[derive(Clone, PartialEq, Debug)]
pub struct TemplateText {
    /// Relative start.
    pub start: Tick,
    /// Explicit length.
    pub len: TickLen,
    /// Exact requested style, never tidied silently.
    pub title: Title,
    /// Vertical placement.
    pub offset_y: f64,
}

/// A complete film with a contiguous main video and four optional roles.
#[derive(Clone, PartialEq, Debug)]
pub struct SingleMainPlan {
    /// Absolute timeline start.
    pub start: Tick,
    /// Main video.
    pub videos: Vec<TemplateMedia>,
    /// Subtitle text.
    pub subtitles: Vec<TemplateText>,
    /// Overlay text.
    pub overlays: Vec<TemplateText>,
    /// Background music.
    pub music: Vec<TemplateMedia>,
    /// Narration.
    pub voice: Vec<TemplateMedia>,
}
fn same_style(a: &TextRun, b: &TextRun) -> bool {
    let mut a = a.clone();
    let mut b = b.clone();
    a.start = 0;
    a.end = 0;
    b.start = 0;
    b.end = 0;
    a == b
}
fn validate_title(t: &Title) -> bool {
    if t.content.trim().is_empty()
        || t.content.len() > 64 * 1024
        || !(0.01..=1.0).contains(&t.font_size)
        || !(100.0..=900.0).contains(&t.font_weight)
        || !(0.0..=1.0).contains(&t.opacity)
        || !t.line_height.is_finite()
        || t.line_height < 0.5
        || !t.tracking.is_finite()
        || [
            t.stroke_width,
            t.max_width,
            t.max_height,
            t.plate_radius,
            t.plate_padding_x,
            t.plate_padding_y,
        ]
        .iter()
        .any(|v| !v.is_finite() || *v < 0.0)
        || matches!(t.align, TextAlign::Unknown(_))
        || matches!(t.case, TextCase::Unknown(_))
        || matches!(t.caption_layout, Some(CaptionLayout::Unknown(_)))
    {
        return false;
    }
    let count = t.content.chars().count();
    let mut previous: Option<&TextRun> = None;
    for run in &t.runs {
        if run.start >= run.end
            || run.end as usize > count
            || previous
                .is_some_and(|p| p.end > run.start || (p.end == run.start && same_style(p, run)))
            || run.font_scale.is_some_and(|v| !(0.1..=10.0).contains(&v))
            || run
                .font_weight
                .is_some_and(|v| !(100.0..=900.0).contains(&v))
            || same_style(run, &TextRun::default())
        {
            return false;
        }
        previous = Some(run);
    }
    true
}
struct ClipSpec {
    start: Tick,
    len: TickLen,
    content: Content,
    name: String,
    volume: f64,
    offset_y: f64,
}
impl ClipSpec {
    fn item(&self, lane: LaneId) -> Item {
        let mut item = Item::new(lane, self.start, self.len, self.content.clone());
        item.name = self.name.clone();
        item.sound.volume.value = self.volume;
        item.picture.offset_y.value = self.offset_y;
        item
    }
}
fn absolute(base: Tick, relative: Tick) -> Result<Tick, CommandError> {
    base.checked_add(
        relative
            .checked_since(Tick::ZERO)
            .ok_or_else(|| CommandError::Refused("Invalid template start.".into()))?,
    )
    .ok_or_else(|| CommandError::Refused("Template time overflows.".into()))
}
fn span(
    start: Tick,
    len: TickLen,
    previous: Tick,
    film_end: Option<Tick>,
) -> Result<Tick, CommandError> {
    let end = exact_span(start, len)?;
    if start < previous || film_end.is_some_and(|limit| end > limit) {
        return refuse("Template clips overlap or leave the film range.");
    }
    Ok(end)
}
fn media_role(
    model: &Model,
    base: Tick,
    values: &[TemplateMedia],
    kind: ExactMediaKind,
    contiguous: bool,
    film_end: Option<Tick>,
) -> Result<(Vec<ClipSpec>, Tick), CommandError> {
    let mut previous = Tick::ZERO;
    let mut out = Vec::with_capacity(values.len());
    for m in values {
        if !(0.0..=1.0).contains(&m.volume) || contiguous && m.start != previous {
            return refuse("Template gain or contiguous video timing is invalid.");
        }
        let (file, len) = exact_source(model, m.media, kind, m.source_start, m.source_end)?;
        previous = span(m.start, len, previous, film_end)?;
        let start = absolute(base, m.start)?;
        exact_span(start, len)?;
        let mut cut = crate::model::MediaCut::whole(m.media);
        cut.time = crate::model::TimeMap::from_in(m.source_start);
        out.push(ClipSpec {
            start,
            len,
            content: Content::Media(cut),
            name: file.name.clone(),
            volume: m.volume,
            offset_y: 0.0,
        });
    }
    Ok((out, previous))
}
fn text_role(
    base: Tick,
    values: &[TemplateText],
    film_end: Tick,
) -> Result<Vec<ClipSpec>, CommandError> {
    let mut previous = Tick::ZERO;
    let mut out = Vec::with_capacity(values.len());
    for text in values {
        previous = span(text.start, text.len, previous, Some(film_end))?;
        if !validate_title(&text.title) || !(-3.0..=3.0).contains(&text.offset_y) {
            return refuse("Template title or placement requires normalization.");
        }
        let start = absolute(base, text.start)?;
        exact_span(start, text.len)?;
        out.push(ClipSpec {
            start,
            len: text.len,
            content: Content::Title(text.title.clone()),
            name: first_line(&text.title.content),
            volume: 1.0,
            offset_y: text.offset_y,
        });
    }
    Ok(out)
}
impl SingleMainPlan {
    fn prepare(&self, model: &Model) -> Result<(SequenceId, [Vec<ClipSpec>; 5]), CommandError> {
        let count = [
            self.videos.len(),
            self.subtitles.len(),
            self.overlays.len(),
            self.music.len(),
            self.voice.len(),
        ]
        .into_iter()
        .fold(0usize, usize::saturating_add);
        if self.videos.is_empty() || count > MAX_TEMPLATE_CLIPS {
            return refuse("Template requires a video and a bounded clip count.");
        }
        let seq = model
            .view
            .showing
            .filter(|id| model.sequences.contains(*id))
            .ok_or_else(|| CommandError::Refused("No current template timeline.".into()))?;
        if self.start < Tick::ZERO
            || !model.held.is_empty()
            || model
                .lanes
                .index()
                .of(seq)
                .any(|(id, _)| model.items.index().on_lane(id).next().is_some())
        {
            return refuse(
                "Template requires an empty readable timeline; existing edits are never replaced.",
            );
        }
        let (videos, end) = media_role(
            model,
            self.start,
            &self.videos,
            ExactMediaKind::Video,
            true,
            None,
        )?;
        let (music, _) = media_role(
            model,
            self.start,
            &self.music,
            ExactMediaKind::Audio,
            false,
            Some(end),
        )?;
        let (voice, _) = media_role(
            model,
            self.start,
            &self.voice,
            ExactMediaKind::Audio,
            false,
            Some(end),
        )?;
        let subtitles = text_role(self.start, &self.subtitles, end)?;
        let overlays = text_role(self.start, &self.overlays, end)?;
        Ok((seq, [music, voice, videos, subtitles, overlays]))
    }

    /// Validate the plan against the actual native document, before allocating IDs.
    pub fn validate(&self, model: &Model) -> Result<(), CommandError> {
        self.prepare(model).map(|_| ())
    }
}
impl Ed<'_> {
    pub(super) fn apply_single_main(&mut self, plan: &SingleMainPlan) -> Result<(), CommandError> {
        let (seq, roles) = plan.prepare(self.d.tables())?;
        let mut lanes = Vec::with_capacity(5);
        for _ in 0..5 {
            lanes.push(self.new_lane(seq, Stack::Top)?);
        }
        let mut created = None;
        let mut selected = Vec::new();
        for (lane, clips) in lanes.into_iter().zip(roles) {
            for clip in clips {
                let id = self.insert_item(clip.item(lane))?;
                created = Some(id.any());
                selected.push(id);
            }
        }
        self.out.created = created;
        self.out.selection = Some(selected);
        Ok(())
    }
}

// Check the exact permitted side effects against the plan and original
// model; never bless all changes to a table simply because a template ran.
// Existing IDs, lanes, held data, media, view and every other table are
// compared, not inferred from a count. The format is recomputed natively.
pub(super) fn verify_effects(
    before: &Model,
    after: &Model,
    plan: &SingleMainPlan,
    sequence: SequenceId,
    locked: &std::collections::HashSet<LaneId>,
) -> Result<bool, CommandError> {
    let (seq, roles) = plan.prepare(before)?;
    if seq != sequence {
        return Ok(false);
    }
    let delta = <Model as Schema>::diff(before, after);
    if delta.lanes.added.len() != 5
        || !delta.lanes.removed.is_empty()
        || !delta.lanes.replaced.is_empty()
        || !delta.items.removed.is_empty()
        || !delta.items.replaced.is_empty()
    {
        return Ok(false);
    }
    let existing: Vec<_> = before.lanes.index().of(seq).map(|(id, _)| id).collect();
    let actual: Vec<_> = after.lanes.index().of(seq).map(|(id, _)| id).collect();
    if actual.len() != existing.len() + 5 || !actual.starts_with(&existing) {
        return Ok(false);
    }
    let new = &actual[existing.len()..];
    let mut expected = before.clone();
    let mut prev = existing
        .last()
        .and_then(|id| before.lanes.get(*id))
        .map(|l| l.order.clone());
    for (&lane, specs) in new.iter().zip(roles.iter()) {
        if locked.contains(&lane) || before.lanes.contains(lane) {
            return Ok(false);
        }
        let Some(order) = OrderKey::between(prev.as_ref(), None) else {
            return Ok(false);
        };
        let wanted = Lane::new(seq, order.clone());
        if after.lanes.get(lane).map(|v| v.as_ref()) != Some(&wanted) {
            return Ok(false);
        }
        expected.lanes.insert(lane, wanted)?;
        prev = Some(order);
        let on: Vec<_> = after
            .items
            .index()
            .on_lane(lane)
            .map(|(id, _, _)| id)
            .collect();
        if on.len() != specs.len() {
            return Ok(false);
        }
        for (id, spec) in on.into_iter().zip(specs) {
            let wanted = spec.item(lane);
            if before.items.contains(id) || after.items.get(id).map(|v| v.as_ref()) != Some(&wanted)
            {
                return Ok(false);
            }
            expected.items.insert(id, wanted)?;
        }
    }
    super::initial_format::match_inserted(before, &mut expected)?;
    Ok(expected == *after)
}

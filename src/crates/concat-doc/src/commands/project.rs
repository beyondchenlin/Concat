// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The bin, caption lanes, lanes and timelines.

use crate::id::TypedId;
use crate::model::{
    Animated, Background, CaptionLook, Content, Cover, Frame, Item, ItemId, LaneId, Media, MediaId, Sequence,
    SequenceId,
};
use crate::time::Tick;

use super::place::{Stack, is_free, lanes, nearest_gap};
use super::speed::with_in_point;
use super::{CommandError, Cue, Ed, LaneFlag, first_line, refuse};

// Keep the same offset domain as the document's key and transform commands.
const CAPTION_POSITION_LIMIT: f64 = 3.0;

fn checked_caption_shift(animated: &Animated<f64>, target: f64) -> bool {
    let delta = target - animated.value;
    animated.value.is_finite() && animated.keys.iter().all(|key| {
        let moved = key.value + delta;
        moved.is_finite() && (-CAPTION_POSITION_LIMIT..=CAPTION_POSITION_LIMIT).contains(&moved)
    })
}

fn shift_caption_axis(animated: &mut Animated<f64>, target: f64) {
    let delta = target - animated.value;
    animated.value = target;
    for key in &mut animated.keys {
        key.value += delta;
    }
}

/// A caption look as a lane holds it: no words or runs of its own.
fn tidy_look(look: &CaptionLook) -> CaptionLook {
    let mut look = look.clone();
    look.title.content.clear();
    look.title.runs.clear();
    if !look.offset_x.is_finite() {
        look.offset_x = 0.0;
    }
    look.offset_x = look.offset_x.clamp(-CAPTION_POSITION_LIMIT, CAPTION_POSITION_LIMIT);
    if !look.offset_y.is_finite() {
        look.offset_y = 0.0;
    }
    look.offset_y = look.offset_y.clamp(-CAPTION_POSITION_LIMIT, CAPTION_POSITION_LIMIT);
    look
}

impl Ed<'_> {
    /// A file into the bin, or the one already there at its path.
    pub(crate) fn add_media(&mut self, media: &Media) -> Result<MediaId, CommandError> {
        if !media.path.is_empty()
            && let Some((id, _)) = self.d.media.iter().find(|(_, m)| m.path == media.path)
        {
            return Ok(id);
        }
        let id: MediaId = self.mint()?;
        self.d.media.insert(id, media.clone())?;
        Ok(id)
    }

    /// `removeMedia`.
    pub(crate) fn remove_media(&mut self, media: MediaId) -> Result<(), CommandError> {
        if !self.d.media.contains(media) {
            return Ok(());
        }
        let users: Vec<ItemId> = self.d.items.index().using_media(media).collect();
        let sequences = self.sequences_of(&users);
        for id in users {
            let Some(item) = self.d.items.get(id).cloned() else {
                continue;
            };
            if matches!(&item.content, Content::Media(cut) if cut.media == media) {
                self.take_out(id)?;
                continue;
            }
            self.update(id, |item| {
                if let Content::Media(cut) = &mut item.content
                    && cut.enhanced.as_ref().is_some_and(|e| e.copy == media)
                {
                    cut.enhanced = None;
                }
                if item.picture.background.as_ref().and_then(Background::media) == Some(media) {
                    item.picture.background = None;
                }
            })?;
        }
        let behind: Vec<SequenceId> = self
            .d
            .sequences
            .iter()
            .filter(|(_, s)| s.background.media() == Some(media))
            .map(|(id, _)| id)
            .collect();
        for id in behind {
            self.d
                .sequences
                .update(id, |s| s.background = Background::None)?;
        }
        if matches!(self.d.cover, Some(Cover::Picture { media: cover }) if cover == media) {
            self.d.cover = None;
        }
        self.d.media.remove(media)?;
        for sequence in sequences {
            self.sweep_transitions(sequence)?;
        }
        Ok(())
    }

    /// `fillSlot`.
    pub(crate) fn fill_slot(&mut self, media: MediaId, file: &Media) -> Result<(), CommandError> {
        let Some(slot) = self.d.media.get(media).cloned() else {
            return Err(CommandError::Gone {
                what: "file",
                id: media.any(),
            });
        };
        if !slot.placeholder {
            return refuse("Only a template's slot can be filled.");
        }
        let mut new = file.clone();
        new.placeholder = false;
        self.d.media.replace(media, new)?;
        let users: Vec<ItemId> = self.d.items.index().using_media(media).collect();
        for id in users {
            let name = file.name.clone();
            self.update(id, |item| {
                let offset = item.offset;
                if let Content::Media(cut) = &mut item.content
                    && cut.media == media
                {
                    if let Some(time) = with_in_point(&cut.time, offset, Tick::ZERO) {
                        cut.time = time;
                    }
                    cut.stream = None;
                    cut.enhanced = None;
                    item.name = name;
                }
            })?;
        }
        Ok(())
    }

    /// `placeCaptions`.
    pub(crate) fn place_captions(
        &mut self,
        cues: &[Cue],
        look: &CaptionLook,
        lane: Option<LaneId>,
    ) -> Result<(), CommandError> {
        let mut cues: Vec<&Cue> = cues.iter().filter(|c| !c.words.trim().is_empty()).collect();
        if cues.is_empty() {
            return Ok(());
        }
        cues.sort_by_key(|c| c.start);
        let (lane, look) = match lane {
            Some(lane) => {
                let held = self
                    .d
                    .lanes
                    .get(lane)
                    .ok_or(CommandError::Gone {
                        what: "lane",
                        id: lane.any(),
                    })?
                    .captions
                    .clone();
                match held {
                    Some(look) => (lane, look),
                    None => {
                        let look = tidy_look(look);
                        let set = look.clone();
                        self.d.lanes.update(lane, |l| l.captions = Some(set))?;
                        (lane, look)
                    }
                }
            }
            None => {
                let sequence = self.showing()?;
                let lane = self.new_lane(sequence, Stack::Top)?;
                let look = tidy_look(look);
                let set = look.clone();
                self.d.lanes.update(lane, |l| l.captions = Some(set))?;
                (lane, look)
            }
        };
        for (n, cue) in cues.iter().enumerate() {
            let start = cue.start.max(Tick::ZERO);
            let mut end = start + cue.len;
            if let Some(next) = cues.get(n + 1)
                && next.start > start
            {
                end = end.min(next.start);
            }
            let Some(len) = (end - start).to_len() else {
                continue;
            };
            let start = if is_free(self.d, lane, start, len, &[]) {
                start
            } else {
                nearest_gap(self.d, lane, start, len, &[])
            };
            let mut item = Item::new(
                lane,
                start,
                len,
                Content::Title(look.title_for(cue.words.clone(), Vec::new())),
            );
            item.name = first_line(&cue.words);
            item.caption_source_text = cue.original_text.clone();
            item.picture.offset_x.value = look.offset_x;
            item.picture.offset_y.value = look.offset_y;
            self.insert_item(item)?;
        }
        self.out.created = Some(lane.any());
        Ok(())
    }

    /// `setCaptionLook`.
    pub(crate) fn set_caption_look(
        &mut self,
        lane: LaneId,
        look: Option<&CaptionLook>,
        preserve_positions: bool,
    ) -> Result<(), CommandError> {
        if !self.d.lanes.contains(lane) {
            return Ok(());
        }
        let mut look = look.map(tidy_look);
        if let (Some(next), Some(previous)) = (
            look.as_mut(),
            self.d.lanes.get(lane).and_then(|l| l.captions.as_ref()),
        ) {
            next.offset_x = previous.offset_x;
            if preserve_positions {
                next.offset_y = previous.offset_y;
            }
        }
        self.d
            .lanes
            .update(lane, |l| l.captions.clone_from(&look))?;
        let Some(look) = look else {
            return Ok(());
        };
        let on: Vec<ItemId> = self
            .d
            .items
            .index()
            .on_lane(lane)
            .map(|(id, _, _)| id)
            .collect();
        for id in on {
            self.update(id, |item| {
                if let Content::Title(title) = &item.content {
                    let restyled = look.title_for(title.content.clone(), title.runs.clone());
                    item.content = Content::Title(restyled);
                    if !preserve_positions {
                        item.picture.offset_y.value = look.offset_y;
                    }
                }
            })?;
        }
        Ok(())
    }

    /// Move only the selected caption, or synchronize the real caption lane.
    /// Preflight every animated key before touching the draft.
    pub(crate) fn set_caption_position(
        &mut self,
        sequence: SequenceId,
        lane: LaneId,
        selected: ItemId,
        all: bool,
        offset_x: f64,
        offset_y: f64,
    ) -> Result<(), CommandError> {
        if self.showing()? != sequence
            || !self.d.lanes.get(lane).is_some_and(|track| {
                track.sequence == sequence && track.captions.is_some()
            })
            || !self.d.items.get(selected).is_some_and(|item| {
                item.lane == lane && matches!(item.content, Content::Title(_))
            })
        {
            return refuse("The caption target has changed.");
        }
        if !offset_x.is_finite() || !offset_y.is_finite() {
            return refuse("A caption position is not a finite number.");
        }
        let x = offset_x.clamp(-CAPTION_POSITION_LIMIT, CAPTION_POSITION_LIMIT);
        let y = offset_y.clamp(-CAPTION_POSITION_LIMIT, CAPTION_POSITION_LIMIT);
        let targets: Vec<ItemId> = if all {
            self.d.items.index().on_lane(lane)
                .filter_map(|(id, _, _)| {
                    self.d.items.get(id)
                        .filter(|item| matches!(item.content, Content::Title(_)))
                        .map(|_| id)
                })
                .collect()
        } else {
            vec![selected]
        };
        for id in &targets {
            let item = self.d.items.get(*id).ok_or(CommandError::Gone {
                what: "caption",
                id: id.any(),
            })?;
            if !checked_caption_shift(&item.picture.offset_x, x)
                || !checked_caption_shift(&item.picture.offset_y, y)
            {
                return refuse("Moving these captions would put a position key out of range.");
            }
        }
        if all {
            self.d.lanes.update(lane, |track| {
                if let Some(look) = track.captions.as_mut() {
                    look.offset_x = x;
                    look.offset_y = y;
                }
            })?;
        }
        for id in targets {
            self.update(id, |item| {
                shift_caption_axis(&mut item.picture.offset_x, x);
                shift_caption_axis(&mut item.picture.offset_y, y);
            })?;
        }
        Ok(())
    }

    /// `removeTrack`.
    pub(crate) fn remove_lane(&mut self, lane: LaneId) -> Result<(), CommandError> {
        let sequence = self.sequence_of(lane)?;
        if lanes(self.d, sequence).len() <= 1 {
            return refuse("A timeline keeps at least one lane.");
        }
        let on: Vec<ItemId> = self
            .d
            .items
            .index()
            .on_lane(lane)
            .map(|(id, _, _)| id)
            .collect();
        for id in on {
            self.take_out(id)?;
        }
        self.d.lanes.remove(lane)?;
        self.sweep_transitions(sequence)
    }

    /// `setTrackFlag`.
    pub(crate) fn set_lane_flag(
        &mut self,
        lane: LaneId,
        flag: LaneFlag,
        value: bool,
    ) -> Result<(), CommandError> {
        if !self.d.lanes.contains(lane) {
            return Ok(());
        }
        self.d.lanes.update(lane, |l| match flag {
            LaneFlag::Visible => l.visible = value,
            LaneFlag::Muted => l.muted = value,
        })?;
        Ok(())
    }

    /// `addTimeline`.
    pub(crate) fn add_timeline(&mut self) -> Result<(), CommandError> {
        let highest = self
            .d
            .sequences
            .iter()
            .filter_map(|(_, s)| s.name.strip_prefix("Timeline ")?.trim().parse::<u64>().ok())
            .max()
            .unwrap_or(0);
        let frame = self
            .d
            .view
            .showing
            .and_then(|s| self.d.sequences.get(s))
            .map_or_else(Frame::hd, |s| s.frame.clone());
        let id: SequenceId = self.mint()?;
        let name = format!("Timeline {}", highest.saturating_add(1));
        self.d.sequences.insert(id, Sequence::new(name, frame))?;
        for _ in 0..4 {
            self.new_lane(id, Stack::Top)?;
        }
        self.d.view.showing = Some(id);
        self.d.view.tabs.push(id);
        self.out.created = Some(id.any());
        Ok(())
    }

    /// `removeTimeline`.
    pub(crate) fn remove_timeline(&mut self, sequence: SequenceId) -> Result<(), CommandError> {
        if !self.d.sequences.contains(sequence) {
            return Ok(());
        }
        if self.d.sequences.len() <= 1 {
            return refuse("A project keeps at least one timeline.");
        }
        if self.d.items.index().nesting(sequence).next().is_some() {
            return refuse("That timeline is placed inside another; take it out of there first.");
        }
        for lane in lanes(self.d, sequence) {
            let on: Vec<ItemId> = self
                .d
                .items
                .index()
                .on_lane(lane)
                .map(|(id, _, _)| id)
                .collect();
            for id in on {
                self.d.items.remove(id)?;
            }
            self.d.lanes.remove(lane)?;
        }
        self.d.sequences.remove(sequence)?;
        let tabs = &mut self.d.view.tabs;
        let place = tabs.iter().position(|t| *t == sequence);
        tabs.retain(|t| *t != sequence);
        if self.d.view.showing == Some(sequence) {
            let tabs = &self.d.view.tabs;
            let next = place
                .and_then(|at| {
                    tabs.get(at)
                        .or_else(|| at.checked_sub(1).and_then(|b| tabs.get(b)))
                })
                .or(tabs.first())
                .copied()
                .or_else(|| self.d.sequences.ids().next());
            self.d.view.showing = next;
        }
        Ok(())
    }

    /// `selectTimeline`.
    pub(crate) fn select_timeline(&mut self, sequence: SequenceId) -> Result<(), CommandError> {
        if !self.d.sequences.contains(sequence) {
            return Ok(());
        }
        self.d.view.showing = Some(sequence);
        if !self.d.view.tabs.contains(&sequence) {
            self.d.view.tabs.push(sequence);
        }
        Ok(())
    }

    /// `moveTimeline`.
    pub(crate) fn move_timeline(
        &mut self,
        sequence: SequenceId,
        index: usize,
    ) -> Result<(), CommandError> {
        let tabs = &mut self.d.view.tabs;
        let Some(at) = tabs.iter().position(|t| *t == sequence) else {
            return Ok(());
        };
        tabs.remove(at);
        let index = index.min(tabs.len());
        tabs.insert(index, sequence);
        Ok(())
    }
}

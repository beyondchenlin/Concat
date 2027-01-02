// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The bin, caption lanes, lanes and timelines.

use crate::id::TypedId;
use crate::model::{
    Animated, Background, CaptionLook, Content, Cover, Folder, FolderId, Frame, Item, ItemId,
    LaneId, Media, MediaId, Sequence, SequenceId,
};
use crate::time::Tick;

use super::place::{Stack, is_free, lanes, nearest_gap};
use super::speed::with_in_point;
use super::{CommandError, Cue, Ed, KeyProperty, LaneFlag, first_line, refuse};

// Keep the same offset domain as the document's key and transform commands.
const CAPTION_POSITION_LIMIT: f64 = 3.0;

fn checked_caption_shift(animated: &Animated<f64>, target: f64, property: KeyProperty) -> bool {
    let delta = target - animated.value;
    animated.value.is_finite()
        && animated.keys.iter().all(|key| {
            let moved = key.value + delta;
            moved.is_finite() && super::look::hold(property, moved) == moved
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
    look.title.words.clear();
    if !look.offset_x.is_finite() {
        look.offset_x = 0.0;
    }
    look.offset_x = look
        .offset_x
        .clamp(-CAPTION_POSITION_LIMIT, CAPTION_POSITION_LIMIT);
    if !look.offset_y.is_finite() {
        look.offset_y = 0.0;
    }
    look.offset_y = look
        .offset_y
        .clamp(-CAPTION_POSITION_LIMIT, CAPTION_POSITION_LIMIT);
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
        let mut media = media.clone();
        // One carried over from another project may name a folder of that
        // one's.
        media.folder = media.folder.filter(|f| self.d.folders.contains(*f));
        self.d.media.insert(id, media)?;
        Ok(id)
    }

    /// `AddMediaUnder`.
    pub(crate) fn add_media_under(
        &mut self,
        into: Option<FolderId>,
        files: &[(Vec<String>, Media)],
    ) -> Result<(), CommandError> {
        self.folder_there(into)?;
        for (under, media) in files {
            // Files the bin has already make no folders.
            if self.d.media.iter().any(|(_, m)| m.path == media.path) {
                continue;
            }
            let mut at = into;
            for name in under {
                let name = name.trim();
                if name.is_empty() {
                    continue;
                }
                let held = self
                    .d
                    .folders
                    .iter()
                    .find(|(_, f)| f.parent == at && f.name == name)
                    .map(|(id, _)| id);
                at = Some(match held {
                    Some(id) => id,
                    None => self.add_folder(name, at)?,
                });
            }
            let mut media = media.clone();
            media.folder = at;
            let id = self.add_media(&media)?;
            self.out.created = Some(id.any());
        }
        Ok(())
    }

    /// Refuses a folder that is not there.
    fn folder_there(&self, folder: Option<FolderId>) -> Result<(), CommandError> {
        match folder {
            Some(id) if !self.d.folders.contains(id) => Err(CommandError::Gone {
                what: "folder",
                id: id.any(),
            }),
            _ => Ok(()),
        }
    }

    /// A folder, with nothing in it.
    pub(crate) fn add_folder(
        &mut self,
        name: &str,
        parent: Option<FolderId>,
    ) -> Result<FolderId, CommandError> {
        self.folder_there(parent)?;
        let name = name.trim();
        if name.is_empty() {
            return refuse("A folder has to have a name.");
        }
        let id: FolderId = self.mint()?;
        self.d.folders.insert(
            id,
            Folder {
                name: name.to_owned(),
                parent,
                ..Folder::default()
            },
        )?;
        Ok(id)
    }

    /// `RenameFolder`.
    pub(crate) fn rename_folder(
        &mut self,
        folder: FolderId,
        name: &str,
    ) -> Result<(), CommandError> {
        self.folder_there(Some(folder))?;
        let name = name.trim();
        if name.is_empty() {
            return refuse("A folder has to have a name.");
        }
        self.d
            .folders
            .update(folder, |held| name.clone_into(&mut held.name))?;
        Ok(())
    }

    /// `RemoveFolder`: its files and folders go where it was.
    pub(crate) fn remove_folder(&mut self, folder: FolderId) -> Result<(), CommandError> {
        let Some(parent) = self.d.folders.get(folder).map(|held| held.parent) else {
            return Ok(());
        };
        let media: Vec<MediaId> = self
            .d
            .media
            .iter()
            .filter(|(_, held)| held.folder == Some(folder))
            .map(|(id, _)| id)
            .collect();
        let folders: Vec<FolderId> = self
            .d
            .folders
            .iter()
            .filter(|(_, held)| held.parent == Some(folder))
            .map(|(id, _)| id)
            .collect();
        self.move_to_folder(&media, &folders, parent)?;
        self.d.folders.remove(folder)?;
        Ok(())
    }

    /// `MoveToFolder`. What is not there any more, or is there already, is
    /// left as it is.
    pub(crate) fn move_to_folder(
        &mut self,
        media: &[MediaId],
        folders: &[FolderId],
        into: Option<FolderId>,
    ) -> Result<(), CommandError> {
        self.folder_there(into)?;
        let way = into.map(|into| self.d.way_to(into)).unwrap_or_default();
        if folders.iter().any(|folder| way.contains(folder)) {
            return refuse("A folder cannot go inside itself.");
        }
        for id in media {
            if self.d.media.get(*id).is_some_and(|m| m.folder != into) {
                self.d.media.update(*id, |m| m.folder = into)?;
            }
        }
        for id in folders {
            if self.d.folders.get(*id).is_some_and(|f| f.parent != into) {
                self.d.folders.update(*id, |f| f.parent = into)?;
            }
        }
        Ok(())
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
        new.folder = slot.folder;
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
            // The top lane when nothing is on it and it is shown, so a
            // timeline with an empty lane up there does not grow another.
            None => {
                let sequence = self.showing()?;
                let empty_top = lanes(self.d, sequence).last().copied().filter(|lane| {
                    self.d.lanes.get(*lane).is_some_and(|l| l.visible)
                        && self.d.items.index().on_lane(*lane).next().is_none()
                });
                let lane = match empty_top {
                    Some(lane) => lane,
                    None => self.new_lane(sequence, Stack::Top)?,
                };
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
                Content::Title(look.title_for(
                    cue.words.clone(),
                    Vec::new(),
                    crate::model::tidy_words(&cue.words, &cue.times),
                )),
            );
            item.name = first_line(&cue.words);
            item.caption_source_text = cue.original_text.clone();
            item.picture.offset_x.value = look.offset_x;
            item.picture.offset_y.value = look.offset_y;
            item.heard = cue
                .heard
                .and_then(|clip| super::heard::heard_at(self.d, clip, lane, start, len));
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
        // Where the lane's captions sat before, if it had a place for them.
        let was = self
            .d
            .lanes
            .get(lane)
            .and_then(|l| l.captions.as_ref())
            .map(|look| look.offset_y);
        self.d
            .lanes
            .update(lane, |l| l.captions.clone_from(&look))?;
        let Some(look) = look else {
            return Ok(());
        };
        // The captions go where the look puts them when that is a new
        // place. A restyle that leaves the lane's place alone leaves each
        // caption where it is, one moved apart from the rest included.
        let placed = was != Some(look.offset_y);
        let on: Vec<ItemId> = self
            .d
            .items
            .index()
            .on_lane(lane)
            .map(|(id, _, _)| id)
            .collect();
        for id in on {
            self.update(id, |item| {
                if let Content::Title(title) = &item.content
                    && !item.own_title
                {
                    let restyled = look.title_for(
                        title.content.clone(),
                        title.runs.clone(),
                        title.words.clone(),
                    );
                    item.content = Content::Title(restyled);
                    if placed && !preserve_positions {
                        item.picture.offset_y.value = look.offset_y;
                    }
                }
            })?;
        }
        Ok(())
    }

    fn caption_targets(
        &self,
        sequence: SequenceId,
        lane: LaneId,
        selected: ItemId,
        all: bool,
    ) -> Result<Vec<ItemId>, CommandError> {
        if self.showing()? != sequence
            || !self
                .d
                .lanes
                .get(lane)
                .is_some_and(|track| track.sequence == sequence && track.captions.is_some())
            || !self
                .d
                .items
                .get(selected)
                .is_some_and(|item| item.lane == lane && self.d.is_caption(item))
        {
            return refuse("The caption target has changed.");
        }
        Ok(if all {
            self.d
                .items
                .index()
                .on_lane(lane)
                .filter_map(|(id, _, _)| {
                    self.d
                        .items
                        .get(id)
                        .filter(|item| self.d.is_caption(item))
                        .map(|_| id)
                })
                .collect()
        } else {
            vec![selected]
        })
    }

    /// Preserve key times, easing and relative values, including trimmed-out keys.
    pub(crate) fn set_caption_transform(
        &mut self,
        sequence: SequenceId,
        lane: LaneId,
        selected: ItemId,
        all: bool,
        [scale, rotation, opacity]: [Option<f64>; 3],
    ) -> Result<(), CommandError> {
        let targets = self.caption_targets(sequence, lane, selected, all)?;
        if [scale, rotation, opacity]
            .into_iter()
            .flatten()
            .any(|v| !v.is_finite())
        {
            return refuse("A caption transform is not a finite number.");
        }
        let scale = scale.map(|v| super::look::hold(KeyProperty::Scale, v));
        let rotation = rotation.map(super::look::wrap);
        let opacity = opacity.map(|v| super::look::hold(KeyProperty::Opacity, v));
        for id in &targets {
            let item = self.item(*id)?;
            let p = &item.picture;
            for (number, target, property) in [
                (&p.scale, scale, KeyProperty::Scale),
                (&p.rotation, rotation, KeyProperty::Rotation),
                (&p.opacity, opacity, KeyProperty::Opacity),
            ] {
                if target.is_some_and(|v| !checked_caption_shift(number, v, property)) {
                    return refuse("Changing these captions would put a key out of range.");
                }
            }
        }
        for id in targets {
            self.update(id, |item| {
                let p = &mut item.picture;
                for (number, target) in [
                    (&mut p.scale, scale),
                    (&mut p.rotation, rotation),
                    (&mut p.opacity, opacity),
                ] {
                    if let Some(value) = target {
                        shift_caption_axis(number, value);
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
        let targets = self.caption_targets(sequence, lane, selected, all)?;
        if !offset_x.is_finite() || !offset_y.is_finite() {
            return refuse("A caption position is not a finite number.");
        }
        let x = offset_x.clamp(-CAPTION_POSITION_LIMIT, CAPTION_POSITION_LIMIT);
        let y = offset_y.clamp(-CAPTION_POSITION_LIMIT, CAPTION_POSITION_LIMIT);
        for id in &targets {
            let item = self.d.items.get(*id).ok_or(CommandError::Gone {
                what: "caption",
                id: id.any(),
            })?;
            if !checked_caption_shift(&item.picture.offset_x, x, KeyProperty::OffsetX)
                || !checked_caption_shift(&item.picture.offset_y, y, KeyProperty::OffsetY)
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

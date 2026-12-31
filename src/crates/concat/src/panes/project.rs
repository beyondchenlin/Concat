// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The project sheet: the Details panel's Modify button, as a form.

use std::num::NonZeroU32;

use concat_doc::Rate;
use concat_doc::commands::Command;
use concat_doc::model::{Color, ColorSpace, Frame};
use slint::SharedString;

use crate::studio::{OUTPUTS, RATES, Studio, custom_frame, custom_rate, fps_of};
use crate::ui::ProjectSheetData;

/// Everything that can happen to the project sheet.
#[derive(Clone, Debug)]
pub enum ProjectMsg {
    /// The Details panel's Modify button.
    Open,
    Close,
    NameEdited(String),
    SizeChanged(i32),
    RateChanged(i32),
    /// The custom frame's sides and rate, as typed.
    CustomWidth(f32),
    CustomHeight(f32),
    CustomFps(f32),
    /// A row of the colour list: SDR, HDR HLG, HDR PQ.
    ColorSpaceChanged(i32),
    /// What shows where no picture covers the frame, `[r, g, b, a]` (#456).
    CanvasChanged([u8; 4]),
    Apply,
}

/// The project sheet's state.
#[derive(Default)]
pub struct ProjectPane {
    pub open: bool,
    pub name: String,
    /// Row in `OUTPUTS`, or one past its end for a custom frame.
    pub size: usize,
    /// Row in `RATES`, or one past its end for a custom rate.
    pub rate: usize,
    /// The custom frame, even on both sides.
    pub custom_size: (u32, u32),
    /// The custom rate, as the exact fraction.
    pub custom_rate: (i64, i64),
    /// What the timeline is output in.
    pub color_space: ColorSpace,
    /// What shows where no picture covers the frame.
    pub canvas: [u8; 4],
    session_id: Option<u64>,
    sequence_id: Option<concat_doc::model::SequenceId>,
    name_edited: bool,
    frame_edited: bool,
    rate_edited: bool,
    color_edited: bool,
    canvas_edited: bool,
}

/// The colour list's rows, in the sheet's order.
const COLOR_SPACES: [ColorSpace; 3] = [ColorSpace::Sdr, ColorSpace::Hlg, ColorSpace::Pq];

impl ProjectPane {
    /// Applies one message. The studio is the rest of the window; while
    /// this runs the studio's copy of the pane is a blank it must not read.
    pub fn update(&mut self, msg: ProjectMsg, studio: &mut Studio) {
        match msg {
            ProjectMsg::Open => {
                // The project and its active timeline as they stand.
                let (width, height) = studio.output_size();
                let frame = crate::doc_view::sequence(studio.doc())
                    .map_or_else(Frame::hd, |sequence| sequence.frame.clone());
                let (num, den) = (i64::from(frame.rate.num()), i64::from(frame.rate.den()));
                // A frame or a rate the lists do not carry opens as Custom
                // with the project's own numbers, exact: an Apply that only
                // renamed the project must not move its rate to the nearest
                // row, as it once moved every 23.976 project to 30.
                *self = ProjectPane {
                    open: true,
                    name: studio.project_name.clone(),
                    size: OUTPUTS
                        .iter()
                        .position(|size| *size == (width as i32, height as i32))
                        .unwrap_or(OUTPUTS.len()),
                    rate: RATES
                        .iter()
                        .position(|(_, n, d)| (*n, *d) == (num, den))
                        .unwrap_or(RATES.len()),
                    custom_size: (width, height),
                    custom_rate: (num, den),
                    color_space: frame.color.clone(),
                    canvas: [
                        frame.canvas.r,
                        frame.canvas.g,
                        frame.canvas.b,
                        frame.canvas.a,
                    ],
                    session_id: studio.session.as_ref().map(|s| s.session_id()),
                    sequence_id: crate::doc_view::showing(studio.doc()),
                    name_edited: false,
                    frame_edited: false,
                    rate_edited: false,
                    color_edited: false,
                    canvas_edited: false,
                };
            }
            ProjectMsg::Close => self.open = false,
            ProjectMsg::NameEdited(name) => {
                self.name_edited = true;
                self.name = name;
            }
            ProjectMsg::SizeChanged(index) => {
                let index = (index.max(0) as usize).min(OUTPUTS.len());
                if index == OUTPUTS.len() && self.size < OUTPUTS.len() {
                    self.custom_size = self.frame();
                }
                self.frame_edited |= self.size != index;
                self.size = index;
            }
            ProjectMsg::RateChanged(index) => {
                let index = (index.max(0) as usize).min(RATES.len());
                if index == RATES.len() && self.rate < RATES.len() {
                    self.custom_rate = self.rate();
                }
                self.rate_edited |= self.rate != index;
                self.rate = index;
            }
            ProjectMsg::CustomWidth(width) => {
                self.frame_edited = true;
                self.custom_size = custom_frame(width, self.custom_size.1 as f32);
            }
            ProjectMsg::CustomHeight(height) => {
                self.frame_edited = true;
                self.custom_size = custom_frame(self.custom_size.0 as f32, height);
            }
            ProjectMsg::CustomFps(fps) => {
                self.rate_edited = true;
                self.custom_rate = custom_rate(f64::from(fps));
            }
            ProjectMsg::ColorSpaceChanged(index) => {
                self.color_edited = true;
                self.color_space =
                    COLOR_SPACES[(index.max(0) as usize).min(COLOR_SPACES.len() - 1)].clone();
            }
            ProjectMsg::CanvasChanged(canvas) => {
                self.canvas_edited = true;
                self.canvas = canvas;
            }
            ProjectMsg::Apply => self.apply(studio),
        }
    }

    /// Applies the sheet and closes it. The name is the project's; the
    /// frame, the rate and the colour are the active timeline's, and go as
    /// one edit so an undo takes them back together. The frame goes the way the monitor's picker
    /// sends it, so the two cannot disagree about what a size means.
    fn apply(&mut self, studio: &mut Studio) {
        studio.flush_commit();
        let sheet = std::mem::take(self);
        let name = sheet.name.trim().to_owned();
        let (width, height) = sheet.frame();
        let (num, den) = sheet.rate();
        let Some(sequence) = crate::doc_view::showing(studio.doc()) else {
            return;
        };
        let Some(session) = studio.session.as_mut() else {
            return;
        };
        if sheet.session_id != Some(session.session_id()) || sheet.sequence_id != Some(sequence) {
            studio.notify(
                "The project settings sheet belongs to a different timeline",
                true,
            );
            return;
        }
        let mut frame = session.frame();
        // A late first insertion may have matched the source. Preserve all
        // newer fields the user did not explicitly touch in this sheet.
        if sheet.frame_edited {
            frame.width = NonZeroU32::new(width).unwrap_or(NonZeroU32::MIN);
            frame.height = NonZeroU32::new(height).unwrap_or(NonZeroU32::MIN);
        }
        if sheet.rate_edited {
            let rate = u32::try_from(num)
                .ok()
                .zip(u32::try_from(den).ok())
                .and_then(|(n, d)| Rate::new(n, d).ok());
            let Some(rate) = rate else {
                *self = sheet;
                self.open = true;
                studio.notify("Invalid project frame rate", true);
                return;
            };
            frame.rate = rate;
        }
        if sheet.color_edited {
            frame.color = sheet.color_space.clone();
        }
        if sheet.canvas_edited {
            let [r, g, b, a] = sheet.canvas;
            frame.canvas = Color { r, g, b, a };
        }
        let renamed = sheet.name_edited && !name.is_empty() && name != studio.project_name;
        if renamed {
            if let Err(error) = session.prepare_save(Some(&name)) {
                *self = sheet;
                self.open = true;
                studio.notify(&error, true);
                return;
            }
            studio.project_name = name;
        }
        if sheet.frame_edited || sheet.rate_edited || sheet.color_edited || sheet.canvas_edited {
            studio.apply(Command::SetTimelineVideo { sequence, frame });
            studio.request_preview();
        }
        if renamed {
            studio.save(false);
        }
    }

    /// The frame the sheet describes: the row picked, or the typed one.
    fn frame(&self) -> (u32, u32) {
        OUTPUTS
            .get(self.size)
            .map_or(self.custom_size, |&(width, height)| {
                (width as u32, height as u32)
            })
    }

    /// The rate the sheet describes, as the exact fraction.
    fn rate(&self) -> (i64, i64) {
        RATES
            .get(self.rate)
            .map_or(self.custom_rate, |&(_, num, den)| (num, den))
    }

    /// The sheet as Slint shows it.
    pub fn data(&self, studio: &Studio) -> ProjectSheetData {
        let (width, height) = self.frame();
        let (num, den) = self.rate();
        let folder: SharedString = studio
            .session
            .as_ref()
            .map(|session| session.path().to_owned())
            .unwrap_or_else(|| "—".to_owned())
            .into();
        ProjectSheetData {
            open: self.open,
            name: self.name.as_str().into(),
            folder,
            initial_format: format_status(studio.committed()).into(),
            timeline: crate::doc_view::sequence(studio.doc())
                .map(|sequence| sequence.name.as_str())
                .unwrap_or_default()
                .into(),
            size: self.size as i32,
            rate: self.rate as i32,
            custom_width: width as f32,
            custom_height: height as f32,
            custom_fps: fps_of(num, den) as f32,
            rate_readout: format!("{num}/{den}").into(),
            color_space: COLOR_SPACES
                .iter()
                .position(|space| *space == self.color_space)
                .unwrap_or(0) as i32,
            canvas: slint::Color::from_argb_u8(
                self.canvas[3],
                self.canvas[0],
                self.canvas[1],
                self.canvas[2],
            ),
        }
    }
}

fn format_status(project: &concat_doc::model::Model) -> String {
    use crate::i18n::{t, tf};
    use concat_doc::commands::initial_format::{self, State};
    let mut status = match initial_format::state(project) {
        State::Waiting => t("project.formatWaiting"),
        State::Matched => {
            let source = initial_format::matched_media(project)
                .and_then(|id| project.media.get(id))
                .map(|item| item.name.as_str())
                .unwrap_or("");
            tf("project.formatMatched", &[&source])
        }
        State::UserSet => t("project.formatUserSet"),
        State::Disabled => t("project.formatDisabled"),
    };
    if initial_format::used_default_rate(project) {
        status.push_str(&format!(" · {}", t("project.formatDefaultRate")));
    }
    status
}

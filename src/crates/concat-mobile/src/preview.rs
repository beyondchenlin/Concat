// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

//! The phone app's picture and sound of the project its API has open.
//!
//! [`crate::EditorApi`] edits; a [`Preview`] shows. It reads the session the
//! API holds rather than opening the project again - a second session on
//! the folder would fight the first for its lock and drift from its edits -
//! and the app calls [`Preview::refresh`] after each edit it sends. The
//! drawing is the spike's: a thread of its own owns the GPU device and the
//! Surface, draws the monitor's texture straight to it, and paces playback
//! from the audio device's clock.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use concat_api::Api;
use concat_host::playback::Playback;

use crate::{Clock, MobileError, Stats, audio_specs, render};

// A drag hint belongs to the preview only, never to a document command.
#[derive(serde::Deserialize)]
#[serde(untagged)]
enum DraftPreview {
    Slider {
        slider: concat_api::Command,
        #[serde(rename = "soundOnly")]
        sound_only: bool,
    },
    Drag {
        command: concat_api::Command,
        #[serde(rename = "clipId")]
        clip_id: Option<String>,
        ratio: Option<f64>,
    },
    Exact(concat_api::Command),
}

/// The picture and sound of one open project.
#[derive(uniffi::Object)]
pub struct Preview {
    api: Arc<Mutex<Api>>,
    path: String,
    playback: Arc<Playback>,
    renderer: render::Handle,
    effects: Mutex<Option<concat_api::EffectPreview>>,
    surface_size: Mutex<Option<(u32, u32)>>,
    /// Where the last clip ends, in seconds, as of the last refresh: read
    /// on every frame of the transport, so never by locking the API.
    duration_bits: AtomicU64,
}

impl Preview {
    /// A preview of `path`, which `api` must have open.
    pub(crate) fn open(api: Arc<Mutex<Api>>, path: String) -> Result<Arc<Preview>, MobileError> {
        {
            let api = lock(&api);
            api.open_session(&path)
                .map_err(|error| MobileError::Failed {
                    reason: error.message,
                })?;
        }
        let clock = Arc::new(Clock {
            position_bits: AtomicU64::new(0f64.to_bits()),
        });
        let playback = Playback::start(clock)?;
        let renderer = render::Handle::start(Arc::clone(&playback));
        let preview = Arc::new(Preview {
            api,
            path,
            playback,
            renderer,
            effects: Mutex::new(None),
            surface_size: Mutex::new(None),
            duration_bits: AtomicU64::new(0f64.to_bits()),
        });
        preview.refresh()?;
        Ok(preview)
    }
}

#[uniffi::export]
impl Preview {
    /// Reads the edit again from the API and hands it to playback and the
    /// picture: call it after every edit sent through the API.
    pub fn refresh(&self) -> Result<(), MobileError> {
        let api = lock(&self.api);
        let session = api
            .open_session(&self.path)
            .map_err(|error| MobileError::Failed {
                reason: error.message,
            })?;
        let picture = api
            .effect_preview(&self.path)
            .map_err(|error| MobileError::Failed {
                reason: error.message,
            })?;
        let clips = picture.clips();
        *lock(&self.effects) = Some(picture);
        let specs = audio_specs(&clips);
        self.playback
            .set_clips(std::path::PathBuf::from(session.path()), specs);
        self.renderer.edit(clips, session.frame());
        let duration = session.document().showing_end().display_seconds();
        self.duration_bits
            .store(duration.to_bits(), Ordering::Relaxed);
        drop(api);
        // The frame at the playhead, as the edit now is.
        self.renderer.seek(self.playback.position_now());
        Ok(())
    }

    /// Shared draft endpoint (original text ABI). Passing None restores the
    /// picture. Slider commits and cancellations restore both via refresh.
    pub fn preview_text(&self, command: Option<String>) -> Result<String, MobileError> {
        let failed = |error: concat_api::ApiError| MobileError::Failed {
            reason: error.message,
        };
        let json_error = |error: serde_json::Error| MobileError::Failed {
            reason: error.to_string(),
        };
        let api = lock(&self.api);
        let session = api.open_session(&self.path).map_err(failed)?;
        let (titles, bounds) = match command {
            Some(json) => {
                match serde_json::from_str(&json).map_err(json_error)? {
                    DraftPreview::Slider { slider, sound_only } => {
                        let video_effect = !sound_only && matches!(&slider,
                            concat_api::Command::UpdateClip { patch, .. } if patch.video_effects.is_some());
                        let cached = if video_effect {
                            lock(&self.effects).as_ref().and_then(|base| base.adjusting(session, &slider))
                        } else {
                            None
                        };
                        let clips = match cached {
                            Some(clips) => clips,
                            None => api.preview_clips(&self.path, &slider, sound_only).map_err(failed)?,
                        };
                        if sound_only {
                            self.playback.preview_mix(audio_specs(&clips));
                        } else if video_effect {
                            self.renderer.filter_drag(Arc::new(clips), session.frame());
                        } else {
                            self.renderer.edit(Arc::new(clips), session.frame());
                        }
                        return Ok("[]".to_owned());
                    }
                    DraftPreview::Exact(edit) => api.preview_titles(&self.path, &edit, None),
                    DraftPreview::Drag { command, clip_id, ratio } => {
                        let hint = match ratio {
                            Some(ratio) => Some(concat_api::TextDrag::Resize(ratio)),
                            None => lock(&self.surface_size).map(|surface| {
                                let frame = session.frame();
                                let (w, h) = render::fit((frame.width.get(), frame.height.get()), surface);
                                concat_api::TextDrag::Repaint(w, h)
                            }),
                        };
                        api.preview_titles(&self.path, &command, hint.map(|hint| (clip_id.as_deref(), hint)))
                    }
                }.map_err(failed)?
            }
            None => (api.title_pictures(&self.path).map_err(failed)?, Vec::new()),
        };
        let mut clips = session.flattened_clips();
        clips.extend(titles);
        // Edit already schedules the frame at the playhead. A separate seek
        // can arrive after drawing starts and render the same draft twice.
        self.renderer.edit(Arc::new(clips), session.frame());
        drop(api);
        serde_json::to_string(&bounds).map_err(json_error)
    }

    /// Where the last clip ends, in seconds, as of the last refresh.
    pub fn duration(&self) -> f64 {
        f64::from_bits(self.duration_bits.load(Ordering::Relaxed))
    }

    /// The playhead, in seconds: the audio device's clock while playing.
    pub fn position(&self) -> f64 {
        self.playback.position_now()
    }

    /// Whether playback is running.
    pub fn is_playing(&self) -> bool {
        self.playback.is_playing()
    }

    /// Starts playback from the playhead (from the start, at the end).
    pub fn play(&self) {
        let duration = self.duration();
        let mut at = self.playback.position_now();
        if at >= duration - 0.01 {
            at = 0.0;
        }
        self.playback.play(at);
        self.renderer.playing(true, duration);
    }

    /// Stops playback where it is.
    pub fn pause(&self) {
        self.playback.pause();
        self.renderer.playing(false, self.duration());
        self.renderer.seek(self.playback.position_now());
    }

    /// Moves the playhead and shows the frame there: a scrub.
    pub fn seek(&self, seconds: f64) {
        let seconds = seconds.clamp(0.0, self.duration().max(0.0));
        self.playback.seek(seconds);
        self.renderer.seek(seconds);
    }

    /// Takes the ANativeWindow of the preview's Surface (from
    /// `ConcatNative.windowFromSurface`, whose reference this now owns) and
    /// draws on it: `mode` "vulkan" (falling back to OpenGL ES), "gl" or
    /// "cpu". Which renderer took it.
    pub fn attach_surface(
        &self,
        window: u64,
        width: u32,
        height: u32,
        mode: String,
    ) -> Result<String, MobileError> {
        let described = self.renderer.attach(window, width, height, &mode)?;
        *lock(&self.surface_size) = Some((width, height));
        self.renderer.seek(self.playback.position_now());
        Ok(described)
    }

    /// Lets the Surface go; returns once nothing draws on it, as
    /// `surfaceDestroyed` requires.
    pub fn detach_surface(&self) {
        *lock(&self.surface_size) = None;
        self.renderer.detach();
    }

    /// What the render thread measured.
    pub fn stats(&self) -> Stats {
        self.renderer.stats()
    }
}

/// Recover the shared preview state even after a poisoned lock.
fn lock<T>(state: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    state
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

// SPDX-License-Identifier: AGPL-3.0-or-later
//! First editor paint on Windows. Each pane can make Skia compile new D3D
//! programs on the window thread. Append to the same seat model between
//! redraws so input can run between panes. Never change the saved dock.

use std::cell::Cell;
use std::time::Duration;

use slint::ComponentHandle;

use crate::host::{Shell, project_epoch};

#[derive(Clone, Copy, Default, PartialEq, Eq, Debug)]
enum Phase {
    #[default]
    Off,
    Armed,
    Painting {
        epoch: u64,
        limit: usize,
        total: usize,
    },
}

impl Phase {
    fn layout(self, editing: bool, epoch: u64, total: usize) -> Self {
        match self {
            Self::Armed if editing => Self::Painting {
                epoch,
                limit: 0,
                total,
            },
            Self::Painting {
                epoch: old, limit, ..
            } if editing && epoch == old => Self::Painting {
                epoch,
                limit,
                total,
            },
            Self::Painting { .. } => Self::Off,
            _ => self,
        }
    }

    fn staging(self, epoch: u64) -> bool {
        match self {
            Self::Armed => true,
            Self::Painting { epoch: current, .. } => current == epoch,
            Self::Off => false,
        }
    }

    fn next(self, epoch: u64, force: bool) -> Self {
        match self {
            // An initial draw can complete before Workspace has its size.
            Self::Painting {
                epoch: old,
                total: 0,
                ..
            } if !force && old == epoch => self,
            Self::Painting {
                epoch: old,
                limit,
                total,
            } if !force && old == epoch && limit < total => Self::Painting {
                epoch,
                limit: limit + 1,
                total,
            },
            _ => Self::Off,
        }
    }
}

#[derive(Default)]
pub(crate) struct Opening {
    phase: Cell<Phase>,
    warm: Cell<bool>,
    queued: Cell<bool>,
    no_redraw: slint::Timer,
    artwork: Cell<Option<u64>>,
}

impl Opening {
    /// Only the real event loop arms this. For a direct launch, keep effect
    /// compiler workers out of Skia's way until the last pane has drawn.
    pub(crate) fn arm(&self) {
        self.phase.set(Phase::Armed);
    }

    pub(crate) fn defer_warmup(&self, direct: bool) {
        self.warm.set(direct);
    }

    pub(super) fn visible(&self, app: &crate::ui::App, editing: bool, total: usize) -> usize {
        let old = self.phase.get();
        if old == Phase::Off {
            return total;
        }
        let phase = old.layout(editing, project_epoch(), total);
        self.phase.set(phase);
        if let Phase::Painting { limit, .. } = phase {
            if old == Phase::Armed {
                // A minimized or occluded window may see no further redraw.
                self.no_redraw
                    .start(slint::TimerMode::SingleShot, Duration::from_secs(2), || {
                        advance(true)
                    });
            }
            if total > 0 && limit == 0 && old != phase {
                if !self.queued.get() {
                    self.no_redraw.restart();
                }
                // Workspace::init can supply its size during the first paint.
                // No rows have changed yet to ask for the next one.
                app.window().request_redraw();
            }
            return limit.min(total);
        }
        if phase == Phase::Off {
            self.no_redraw.stop();
            if self.warm.get() {
                // Closed or replaced before the last paint. Do not retain the
                // old layout or lose the one pending preview warm-up.
                self.queue();
            }
        }
        total
    }

    fn queue(&self) {
        if !self.queued.replace(true) {
            // A slow but progressing draw must not use up the timeout.
            self.no_redraw.stop();
            slint::Timer::single_shot(Duration::ZERO, || advance(false));
        }
    }

    fn take_artwork(&self, epoch: u64) -> bool {
        if self.artwork.get() != Some(epoch) {
            return false;
        }
        self.artwork.set(None);
        true
    }

    /// Install thumbnails, waveforms and strips in their original callbacks,
    /// but share one publish among the results that arrive in a frame.
    pub(crate) fn artwork_changed(&self) {
        let epoch = project_epoch();
        if self.artwork.replace(Some(epoch)) != Some(epoch) {
            slint::Timer::single_shot(Duration::from_millis(16), move || {
                Shell::with(|shell, app| {
                    if shell.models.opening.take_artwork(epoch) && project_epoch() == epoch {
                        shell.studio.borrow().publish(&app, &shell.models);
                    }
                });
            });
        }
    }
}

// The monitor needs only its own frame. Let it and the first pane draws
// finish before filling media workers with every poster, waveform and strip.
// Re-read the current document when the last draw completes, so edits made
// during startup never leave stale paths or pending keys behind.
pub(super) fn staging_art() -> bool {
    let mut staging = false;
    Shell::with(|shell, _| staging = shell.models.opening.phase.get().staging(project_epoch()));
    staging
}

// Winit delivers RedrawRequested before Slint paints. Commit the next
// model change on the event loop only after the main window's draw returns.
pub(crate) fn redraw(window: &slint::Window) {
    Shell::with(|shell, app| {
        let opening = &shell.models.opening;
        // Pause the timeout even before the workspace has its size: its
        // init callback may run inside this very draw.
        if matches!(opening.phase.get(), Phase::Painting { .. })
            && std::ptr::eq(window, app.window())
        {
            opening.queue();
        }
    });
}

fn advance(force: bool) {
    Shell::with(|shell, app| {
        let opening = &shell.models.opening;
        opening.queued.set(false);
        let phase = opening.phase.get();
        if let Phase::Painting { total, .. } = phase {
            // A minimized window cannot present a frame. Keep the remaining
            // panes staged for restore rather than flushing them all at once.
            use slint::winit_030::WinitWindowAccessor;
            if app.window().with_winit_window(|w| w.is_minimized()) == Some(Some(true)) {
                opening.no_redraw.restart();
                return;
            }
            let next = phase.next(project_epoch(), force);
            opening.phase.set(next);
            if next == phase {
                opening.no_redraw.restart();
                return;
            }
            shell.studio.borrow().publish_dock(&app, &shell.models);
            if let Phase::Painting { limit, .. } = next {
                opening.no_redraw.restart();
                log::debug!("project: editor pane {limit} of {total}");
            } else {
                log::debug!("project: editor panes ready ({total} panes, fallback={force})");
                if phase.staging(project_epoch()) {
                    shell.studio.borrow_mut().request_media_art();
                }
            }
        }
        if opening.phase.get() == Phase::Off && opening.warm.replace(false) {
            shell.studio.borrow().host.monitor.warm_shaders();
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_draw_advances_the_first_layout() {
        let mut phase = Phase::Armed.layout(false, 3, 4);
        assert_eq!(phase, Phase::Armed);
        phase = phase.layout(true, 4, 0).layout(true, 4, 4);
        for limit in 0..=4 {
            assert_eq!(
                phase,
                Phase::Painting {
                    epoch: 4,
                    limit,
                    total: 4
                }
            );
            assert_eq!(phase.layout(true, 4, 4), phase);
            phase = phase.next(4, false);
        }
        assert_eq!(phase, Phase::Off);
        assert_eq!(phase.layout(true, 5, 4), Phase::Off);
    }

    #[test]
    fn redraw_before_workspace_size_waits_without_losing_the_timeout() {
        let waiting = Phase::Armed.layout(true, 4, 0);
        assert_eq!(waiting.next(4, false), waiting);
        assert_eq!(waiting.next(4, true), Phase::Off);
        assert_eq!(waiting.next(5, false), Phase::Off);
        let sized = waiting.layout(true, 4, 2);
        assert_eq!(
            sized.next(4, false),
            Phase::Painting {
                epoch: 4,
                limit: 1,
                total: 2
            }
        );
    }

    #[test]
    fn resize_close_replacement_and_occlusion_do_not_strand_a_partial_dock() {
        let first = Phase::Armed.layout(true, 7, 4).next(7, false);
        assert_eq!(first.layout(true, 7, 1).next(7, false), Phase::Off);
        assert_eq!(first.layout(false, 7, 4), Phase::Off);
        assert_eq!(first.layout(true, 8, 4), Phase::Off);
        assert_eq!(first.next(8, false), Phase::Off);
        assert_eq!(first.next(7, true), Phase::Off);
    }

    #[test]
    fn artwork_waits_only_for_the_first_layout_of_the_same_project() {
        assert!(!Phase::Off.staging(3));
        assert!(Phase::Armed.staging(3));
        let painting = Phase::Armed.layout(true, 3, 1).next(3, false);
        assert!(painting.staging(3));
        assert!(!painting.staging(4));
        assert!(!painting.next(3, false).staging(3));
        assert!(!painting.next(3, true).staging(3));
        assert!(!painting.layout(false, 3, 0).staging(3));
    }

    #[test]
    fn stale_timer_cannot_consume_the_next_projects_artwork() {
        let opening = Opening::default();
        opening.artwork.set(Some(8));
        assert!(!opening.take_artwork(7));
        assert!(opening.take_artwork(8));
        assert!(!opening.take_artwork(8));
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later

use super::{Drawn, Duration, Instant, ms};

/// Keep the cadence on time. If the next slot is already due, sample the
/// audio clock again immediately. Never sleep another period or queue stale draws.
pub(super) fn next_deadline(due: Instant, period: Duration, done: Instant) -> Instant {
    (due + period).max(done)
}

// The timeline is half open. Nearest-frame rounding can otherwise land
// a sample in the last half period on the empty frame after the clip.
pub(super) fn last_frame(duration: f64, fps: f64) -> i64 {
    ((duration.max(0.0) * fps).round() as i64 - 1).max(0)
}

pub(super) fn picture_time(at: f64, duration: f64, fps: f64) -> f64 {
    at.min(last_frame(duration, fps) as f64 / fps)
}

#[derive(Default)]
struct Counts {
    shown: u64,
    failed: u64,
    skipped: u64,
    repeated: u64,
    max_gap: Duration,
    max_decode: Duration,
    max_draw: Duration,
    max_work: Duration,
    slow_at: f64,
}

/// Only the timing of playback goes into the shared app log. No media
/// paths or text. Carry the last presentation across one-second samples.
pub(super) struct PlaybackWindow {
    start: Instant,
    first_attempt: Option<i64>,
    previous: Option<(i64, Instant)>,
    fps: f64,
    at: f64,
    counts: Counts,
}

impl PlaybackWindow {
    pub(super) fn new(start: Instant) -> Self {
        Self {
            start,
            first_attempt: None,
            previous: None,
            fps: 0.0,
            at: 0.0,
            counts: Counts::default(),
        }
    }

    pub(super) fn record(
        &mut self,
        at: f64,
        fps: f64,
        drawn: &Drawn,
        presented: Instant,
        work: Duration,
    ) -> u64 {
        self.at = at;
        self.fps = fps;
        // Same nearest-frame rule as concat_export::resolve::quantise.
        let frame = (at * fps).round() as i64;
        self.first_attempt.get_or_insert(frame);
        let c = &mut self.counts;
        if work > c.max_work {
            c.max_work = work;
            c.slow_at = at;
        }
        let Ok((decode, draw)) = drawn else {
            c.failed += 1;
            return 0;
        };
        c.shown += 1;
        c.max_decode = c.max_decode.max(*decode);
        c.max_draw = c.max_draw.max(*draw);
        let Some((last, then)) = self.previous.replace((frame, presented)) else {
            c.max_gap = presented - self.start;
            let missed = (frame - self.first_attempt.unwrap_or(frame)).max(0) as u64;
            c.skipped += missed;
            return missed;
        };
        c.max_gap = c.max_gap.max(presented - then);
        c.repeated += u64::from(frame == last);
        let missed = (frame - last - 1).max(0) as u64;
        c.skipped += missed;
        missed
    }

    pub(super) fn report_if_due(&mut self, now: Instant) -> Option<f64> {
        (now - self.start >= Duration::from_secs(1)).then(|| self.report(now, "sample"))
    }

    /// A slow draw may cross the end without a following presentation
    /// to account for the gap. A paused redraw cannot undo missed slots.
    pub(super) fn end(&mut self, last: i64) -> (u64, bool) {
        let shown = self.previous.map(|(frame, _)| frame);
        let next = shown.map(|frame| frame + 1).or(self.first_attempt);
        let missed = next.map_or(0, |frame| (last + 1 - frame).max(0) as u64);
        self.counts.skipped += missed;
        self.finish("end");
        (missed, shown != Some(last))
    }

    pub(super) fn finish(&mut self, reason: &str) {
        let now = Instant::now();
        if self.counts.shown + self.counts.failed + self.counts.skipped > 0 {
            self.report(now, reason);
        }
        *self = Self::new(now);
    }

    fn report(&mut self, now: Instant, reason: &str) -> f64 {
        let elapsed = now - self.start;
        let c = std::mem::take(&mut self.counts);
        let rate = c.shown as f64 / elapsed.as_secs_f64().max(1e-6);
        log::info!(
            "preview: {reason} at={:.3}s window_ms={:.0} target_fps={:.2} fps={rate:.1} \
             shown={} skipped={} repeated={} failed={} max_gap_ms={:.1} max_decode_ms={:.1} \
             max_draw_ms={:.1} max_work_ms={:.1} slow_at={:.3}s",
            self.at,
            ms(elapsed),
            self.fps,
            c.shown,
            c.skipped,
            c.repeated,
            c.failed,
            ms(c.max_gap),
            ms(c.max_decode),
            ms(c.max_draw),
            ms(c.max_work),
            c.slow_at
        );
        self.start = now;
        rate
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preview_never_rounds_past_the_last_picture() {
        for at in [2.9883, 3.0, 3.02] {
            assert_eq!(picture_time(at, 3.0, 30.0), 89.0 / 30.0);
        }
        assert_eq!(picture_time(1.125, 3.0, 30.0), 1.125);
        assert_eq!(picture_time(0.02, 0.02, 30.0), 0.0);
        assert_eq!(last_frame(8.0, 30_000.0 / 1001.0), 239);
    }

    #[test]
    fn slow_or_failed_tail_counts_missed_frames_once_and_requests_a_last_picture() {
        let now = Instant::now();
        let mut window = PlaybackWindow::new(now);
        let ok = Ok((Duration::ZERO, Duration::ZERO));
        let failed = Err("no surface".to_owned());
        window.record(1.0, 30.0, &ok, now, Duration::ZERO);
        window.report_if_due(now + Duration::from_secs(2));
        assert_eq!(window.end(89), (59, true));
        window.record(88.0 / 30.0, 30.0, &failed, Instant::now(), Duration::ZERO);
        assert_eq!(window.end(89), (2, true));
        window.record(89.0 / 30.0, 30.0, &ok, Instant::now(), Duration::ZERO);
        assert_eq!(window.end(89), (0, false));
    }

    #[test]
    fn a_slow_frame_does_not_cost_an_extra_period_or_cause_a_burst() {
        let period = Duration::from_secs_f64(1.0 / 30.0);
        let due = Instant::now();
        for cost in [10, 35, 150] {
            let done = due + Duration::from_millis(cost);
            let next = next_deadline(due, period, done);
            assert_eq!(next - due, period.max(done - due));
            assert_eq!(next_deadline(next, period, next), next + period);
        }
    }

    #[test]
    fn only_successful_presentations_advance_the_frame_count() {
        let start = Instant::now();
        let mut window = PlaybackWindow::new(start);
        let ok = Ok((Duration::from_millis(2), Duration::from_millis(4)));
        let failed = Err("unavailable".to_owned());
        let work = Duration::from_millis(7);
        let first = start + Duration::from_millis(990);
        window.record(0.98, 30.0, &ok, first, work);
        assert_eq!(window.report_if_due(first), None);
        let second = start + Duration::from_secs(1);
        window.record(1.0, 30.0, &failed, second, work);
        assert_eq!(window.counts.failed, 1);
        assert_eq!(window.report_if_due(second), Some(1.0));
        let next = second + Duration::from_millis(60);
        assert_eq!(window.record(1.05, 30.0, &ok, next, work), 2);
        assert_eq!(window.counts.max_gap, Duration::from_millis(70));
        window.record(1.06, 30.0, &ok, next + work, work);
        assert_eq!(window.counts.repeated, 1);
        window.finish("seek");
        assert_eq!(window.counts.shown, 0);
        assert_eq!(window.record(12.0, 30.0, &ok, next + work, work), 0);
    }
}

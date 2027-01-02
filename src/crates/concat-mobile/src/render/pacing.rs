// SPDX-License-Identifier: AGPL-3.0-or-later

use super::{Drawn, Duration, Instant, ms};

/// Keep the cadence on time. If the next slot is already due, sample the
/// audio clock again immediately. Never sleep another period or queue stale draws.
pub(super) fn next_deadline(due: Instant, period: Duration, done: Instant) -> Instant {
    (due + period).max(done)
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
    previous: Option<(i64, Instant)>,
    fps: f64,
    at: f64,
    counts: Counts,
}

impl PlaybackWindow {
    pub(super) fn new(start: Instant) -> Self {
        Self {
            start,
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
        // Same nearest-frame rule as concat_export::resolve::quantise.
        let frame = (at * fps).round() as i64;
        let Some((last, then)) = self.previous.replace((frame, presented)) else {
            c.max_gap = presented - self.start;
            return 0;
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

    pub(super) fn finish(&mut self, reason: &str) {
        let now = Instant::now();
        if self.counts.shown + self.counts.failed > 0 {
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

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.engine;

/** Process-owned optional speech attempts. Old completions never settle a retry. */
public final class PhoneVoiceLifecycle {
    public enum Phase { NOT_REQUESTED, STARTING, READY, UNAVAILABLE }

    private long generation;
    private Phase phase = Phase.NOT_REQUESTED;

    /** Returns an opaque attempt, or zero when already starting/ready. */
    public synchronized long begin() {
        if (phase == Phase.STARTING || phase == Phase.READY) return 0;
        generation += 1;
        phase = Phase.STARTING;
        return generation;
    }

    public synchronized boolean isActive(long attempt) {
        return attempt > 0 && attempt == generation && phase == Phase.STARTING;
    }

    public synchronized boolean complete(long attempt, boolean ready) {
        if (!isActive(attempt)) return false;
        phase = ready ? Phase.READY : Phase.UNAVAILABLE;
        return true;
    }

    public synchronized Phase phase() { return phase; }
}

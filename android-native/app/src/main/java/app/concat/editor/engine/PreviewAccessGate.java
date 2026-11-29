// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.engine;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Fences every access to one native preview against its final release. Closing
 * rejects queued work immediately, waits for an in-flight call, and releases
 * once. Stale UI work receives an inactive value without touching the handle.
 */
public final class PreviewAccessGate {
    private final Object lock = new Object();
    private final AtomicBoolean closing = new AtomicBoolean();
    private boolean released;

    public void runIfOpen(Runnable operation) {
        if (closing.get()) return;
        synchronized (lock) {
            if (!closing.get()) operation.run();
        }
    }

    public <T> T readOr(T inactive, Supplier<T> operation) {
        if (closing.get()) return inactive;
        synchronized (lock) {
            return closing.get() ? inactive : operation.get();
        }
    }

    public void closeOnce(Runnable release) {
        closing.set(true);
        synchronized (lock) {
            if (released) return;
            released = true;
            release.run();
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.engine;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Owns the preview's surface operations on one worker. A resize publishes only
 * the newest desired surface; it never waits for a native renderer on the UI.
 * Destruction is a fence: Android must not reclaim a surface still being drawn.
 * The fence includes any attachment already in flight and the subsequent detach.
 * Renderer registration can finish after editor close; the rejected caller then
 * retains ownership and must release that renderer on its background thread.
 */
public final class PreviewSurfaceCoordinator<S> {
    public interface Renderer<S> {
        void attach(S surface, int width, int height);
        void detach();
        /** Must stop drawing, release the surface, and release this renderer. */
        void release();
    }

    private static final class Desired<S> {
        final S surface;
        final int width;
        final int height;
        Desired(S surface, int width, int height) {
            this.surface = surface;
            this.width = width;
            this.height = height;
        }
    }

    private final Object lock = new Object();
    private final Consumer<Throwable> reportFailure;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "concat-surface");
        thread.setDaemon(true);
        return thread;
    });
    private Renderer<S> renderer;
    private Desired<S> desired;
    private long revision;
    private long appliedRevision;
    private long failedRevision;
    private Throwable failure;
    private boolean running;
    private boolean closing;
    private boolean terminated;

    public PreviewSurfaceCoordinator(Consumer<Throwable> reportFailure) {
        this.reportFailure = reportFailure;
    }

    /** Ownership transfers only when true is returned. Called by preview creation. */
    public boolean activate(Renderer<S> ready) {
        if (ready == null) throw new IllegalArgumentException("A renderer is required");
        synchronized (lock) {
            if (closing) return false;
            if (renderer != null) throw new IllegalStateException("Preview already registered");
            renderer = ready;
            revision++;
            scheduleLocked();
            return true;
        }
    }

    /** Main-thread callback: replace the pending request, without blocking. */
    public void surfaceChanged(S surface, int width, int height) {
        if (surface == null || width <= 0 || height <= 0) return;
        synchronized (lock) {
            if (closing) return;
            // SurfaceHolder also reports format changes with unchanged dimensions.
            // Keep those callbacks retryable; only requests not yet started coalesce.
            desired = new Desired<>(surface, width, height);
            revision++;
            scheduleLocked();
        }
    }

    /** Playback must not consume a short clip while its surface is still attaching. */
    public boolean isAttached() {
        synchronized (lock) {
            return !closing && renderer != null && desired != null
                && appliedRevision == revision && failure == null;
        }
    }

    /** Main-thread lifecycle fence. No old attachment can finish after this returns. */
    public void surfaceDestroyed() {
        long ticket;
        synchronized (lock) {
            if (terminated) {
                if (failure != null) throw new IllegalStateException("Preview release failed", failure);
                return;
            }
            if (!closing) {
                desired = null;
                revision++;
                scheduleLocked();
            }
            ticket = revision;
        }
        await(ticket, false);
    }

    /** Stop accepting surfaces immediately; release on the same worker, once. */
    public void closeAsync() {
        synchronized (lock) {
            if (closing) return;
            closing = true;
            desired = null;
            revision++;
            scheduleLocked();
        }
    }

    /** Used by the editor's existing background close before it closes the project. */
    public void awaitClosed() {
        closeAsync();
        await(0, true);
    }

    private void await(long ticket, boolean untilClosed) {
        boolean interrupted = false;
        Throwable problem;
        synchronized (lock) {
            while (untilClosed ? !terminated : appliedRevision < ticket && !terminated) {
                try { lock.wait(); }
                catch (InterruptedException ignored) { interrupted = true; }
            }
            problem = failure != null && (untilClosed || failedRevision >= ticket) ? failure : null;
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (problem != null) throw new IllegalStateException("Preview surface lifecycle failed", problem);
    }

    private void scheduleLocked() {
        if (running) return;
        running = true;
        worker.execute(this::drain);
    }

    private void drain() {
        while (true) {
            Renderer<S> owner;
            Desired<S> request;
            long ticket;
            boolean finish;
            synchronized (lock) {
                if (!closing && appliedRevision == revision) {
                    running = false;
                    return;
                }
                owner = renderer;
                request = desired;
                ticket = revision;
                finish = closing;
            }
            Throwable problem = null;
            try {
                if (owner != null) {
                    if (finish) owner.release();
                    else if (request == null) owner.detach();
                    else owner.attach(request.surface, request.width, request.height);
                }
            } catch (Throwable error) {
                problem = error;
            } finally {
                synchronized (lock) {
                    appliedRevision = ticket;
                    failure = problem;
                    if (problem != null) failedRevision = ticket;
                    if (finish) {
                        renderer = null;
                        terminated = true;
                        running = false;
                    }
                    lock.notifyAll();
                }
            }
            if (problem != null) {
                try { reportFailure.accept(problem); }
                catch (Throwable ignored) { /* Reporting must not strand a lifecycle fence. */ }
            }
            if (finish) {
                worker.shutdown();
                return;
            }
        }
    }
}

package app.concat.editor.engine;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic handle lifetime tests with synthetic native calls. */
public final class PreviewAccessGateTest {
    private static int passed;
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for synthetic work");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }
    private interface Checked { void run() throws Exception; }
    private static void test(String name, Checked action) throws Exception {
        action.run();
        passed++;
        System.out.println("passed: " + name);
    }
    private static final class Handle {
        final AtomicBoolean destroyed = new AtomicBoolean();
        final AtomicInteger calls = new AtomicInteger();
        int read() {
            if (destroyed.get()) throw new IllegalStateException("destroyed native handle");
            return calls.incrementAndGet();
        }
    }

    public static void main(String[] args) throws Exception {
        test("open reads and commands reach the same native handle", () -> {
            PreviewAccessGate gate = new PreviewAccessGate();
            Handle handle = new Handle();
            check(gate.readOr(0, handle::read) == 1, "Open read was dropped");
            gate.runIfOpen(handle::read);
            check(handle.calls.get() == 2, "Open command was dropped");
        });
        test("close between statistics reads never calls the destroyed handle", () -> {
            PreviewAccessGate gate = new PreviewAccessGate();
            Handle handle = new Handle();
            check(gate.readOr(0, handle::read) == 1, "Initial position read failed");
            gate.closeOnce(() -> handle.destroyed.set(true));
            check(!gate.readOr(false, () -> handle.read() > 0), "Closed playback should be inactive");
            check(!gate.readOr(false, () -> handle.read() > 0), "Closed statistics should be inactive");
            gate.runIfOpen(handle::read);
            check(handle.calls.get() == 1, "Stale playback or seek touched a destroyed handle");
        });
        test("release waits for an in-flight native call", () -> {
            PreviewAccessGate gate = new PreviewAccessGate();
            Handle handle = new Handle();
            CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1);
            CountDownLatch closeStarted = new CountDownLatch(1), closed = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread read = new Thread(() -> {
                try {
                    gate.runIfOpen(() -> { entered.countDown(); await(finish); handle.read(); });
                } catch (Throwable error) { failure.set(error); }
            });
            Thread close = new Thread(() -> {
                closeStarted.countDown();
                gate.closeOnce(() -> handle.destroyed.set(true));
                closed.countDown();
            });
            read.start(); await(entered); close.start(); await(closeStarted);
            check(!closed.await(100, TimeUnit.MILLISECONDS), "Release overtook a native call");
            finish.countDown(); await(closed); read.join(); close.join();
            check(failure.get() == null && handle.calls.get() == 1, "In-flight native call was invalidated");
        });
        test("queued work is rejected while release is running and repeated close waits", () -> {
            PreviewAccessGate gate = new PreviewAccessGate();
            CountDownLatch releaseEntered = new CountDownLatch(1), finishRelease = new CountDownLatch(1);
            CountDownLatch secondStarted = new CountDownLatch(1), secondReturned = new CountDownLatch(1);
            AtomicInteger releases = new AtomicInteger(), operations = new AtomicInteger();
            Thread first = new Thread(() -> gate.closeOnce(() -> {
                releases.incrementAndGet(); releaseEntered.countDown(); await(finishRelease);
            }));
            first.start(); await(releaseEntered);
            check(gate.readOr(-1, operations::incrementAndGet) == -1, "Read entered a closing handle");
            gate.runIfOpen(operations::incrementAndGet);
            Thread second = new Thread(() -> {
                secondStarted.countDown(); gate.closeOnce(releases::incrementAndGet); secondReturned.countDown();
            });
            second.start(); await(secondStarted);
            check(!secondReturned.await(100, TimeUnit.MILLISECONDS), "Repeated close returned before release finished");
            finishRelease.countDown(); await(secondReturned); first.join(); second.join();
            gate.closeOnce(releases::incrementAndGet);
            check(releases.get() == 1 && operations.get() == 0, "Native handle was released or accessed twice");
        });
        test("failed release is reported and never reopens the native handle", () -> {
            PreviewAccessGate gate = new PreviewAccessGate();
            AtomicInteger releases = new AtomicInteger(), calls = new AtomicInteger();
            boolean reported = false;
            try { gate.closeOnce(() -> { releases.incrementAndGet(); throw new IllegalStateException("detach failed"); }); }
            catch (IllegalStateException expected) { reported = true; }
            gate.closeOnce(releases::incrementAndGet);
            gate.runIfOpen(calls::incrementAndGet);
            check(reported && releases.get() == 1 && calls.get() == 0, "Failed close was hidden or retried");
        });
        System.out.println("passed=" + passed);
    }
}

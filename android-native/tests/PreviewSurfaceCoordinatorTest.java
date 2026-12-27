package app.concat.editor.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Standalone JVM lifecycle tests: synthetic renderers, no Android or real data. */
public final class PreviewSurfaceCoordinatorTest {
    private static int passed;
    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
    private static void await(CountDownLatch latch) throws Exception {
        check(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for synthetic renderer");
    }
    private static void test(String name, Checked action) throws Exception {
        action.run();
        passed++;
        System.out.println("passed: " + name);
    }
    private interface Checked { void run() throws Exception; }

    private static final class Fake implements PreviewSurfaceCoordinator.Renderer<String> {
        final List<String> calls = new CopyOnWriteArrayList<>();
        final List<String> threads = new CopyOnWriteArrayList<>();
        final CountDownLatch firstEntered = new CountDownLatch(1);
        final CountDownLatch permit = new CountDownLatch(1);
        final CountDownLatch finished;
        final AtomicInteger attempts = new AtomicInteger();
        boolean blockFirst;
        boolean failFirst;
        boolean failDetach;
        boolean failRelease;
        Fake(int expectedFinished) { finished = new CountDownLatch(expectedFinished); }
        public void attach(String surface, int width, int height) {
            int count = attempts.incrementAndGet();
            calls.add("attach:" + surface + ":" + width + "x" + height);
            threads.add(Thread.currentThread().getName());
            firstEntered.countDown();
            if (blockFirst && count == 1) {
                try { await(permit); } catch (Exception error) { throw new RuntimeException(error); }
            }
            if (failFirst && count == 1) throw new IllegalStateException("synthetic attach failure");
            finished.countDown();
        }
        public void detach() {
            calls.add("detach");
            if (failDetach) throw new IllegalStateException("synthetic detach failure");
        }
        public void release() {
            calls.add("release");
            if (failRelease) throw new IllegalStateException("synthetic release failure");
        }
        List<String> attachments() {
            List<String> result = new ArrayList<>();
            for (String call : calls) if (call.startsWith("attach:")) result.add(call);
            return result;
        }
        long releases() { return calls.stream().filter("release"::equals).count(); }
    }

    public static void main(String[] args) throws Exception {
        test("playback waits for the current surface and stops waiting on detach", () -> {
            Fake fake = new Fake(1); fake.blockFirst = true;
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.surfaceChanged("cold", 640, 360);
            check(!owner.isAttached(), "No renderer yet");
            owner.activate(fake);
            await(fake.firstEntered);
            check(!owner.isAttached(), "Starting the audio clock here could skip a short clip");
            fake.permit.countDown();
            await(fake.finished);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!owner.isAttached() && System.nanoTime() < deadline) Thread.sleep(1);
            check(owner.isAttached(), "Ready surface did not admit playback");
            owner.surfaceDestroyed();
            check(!owner.isAttached(), "Destroyed surface still admits playback");
            owner.awaitClosed();
            check(!owner.isAttached(), "Closed preview still admits playback");
        });
        test("attachment uses a worker and does not wait on the caller", () -> {
            Fake fake = new Fake(1); fake.blockFirst = true;
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.activate(fake);
            owner.surfaceChanged("A", 100, 200);
            await(fake.firstEntered);
            check(fake.finished.getCount() == 1, "Attachment should still be blocked after caller returned");
            check(fake.threads.get(0).equals("concat-surface"), "Attachment ran on UI caller");
            fake.permit.countDown(); await(fake.finished); owner.awaitClosed();
        });
        test("resizes during native attach keep only the newest dimensions", () -> {
            Fake fake = new Fake(2); fake.blockFirst = true;
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.activate(fake); owner.surfaceChanged("A", 100, 100); await(fake.firstEntered);
            owner.surfaceChanged("A", 200, 200); owner.surfaceChanged("A", 300, 300);
            owner.surfaceChanged("A", 400, 400); fake.permit.countDown(); await(fake.finished);
            owner.surfaceDestroyed(); owner.awaitClosed();
            check(fake.attachments().equals(List.of("attach:A:100x100", "attach:A:400x400")), "Obsolete dimensions were attached");
        });
        test("surface arriving before renderer keeps its latest dimensions", () -> {
            Fake fake = new Fake(1);
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.surfaceChanged("A", 100, 100); owner.surfaceChanged("A", 200, 200);
            check(owner.activate(fake), "Ready renderer rejected"); await(fake.finished);
            owner.surfaceDestroyed(); owner.awaitClosed();
            check(fake.attachments().equals(List.of("attach:A:200x200")), "Old pending dimensions survived");
        });
        test("destruction cancels obsolete resize and waits for attach then detach", () -> {
            Fake fake = new Fake(1); fake.blockFirst = true;
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.activate(fake); owner.surfaceChanged("A", 100, 100); await(fake.firstEntered);
            owner.surfaceChanged("A", 200, 200);
            CountDownLatch entered = new CountDownLatch(1), returned = new CountDownLatch(1);
            Thread destroy = new Thread(() -> { entered.countDown(); owner.surfaceDestroyed(); returned.countDown(); });
            destroy.start(); await(entered);
            check(!returned.await(100, TimeUnit.MILLISECONDS), "Destruction returned while attach was still in flight");
            fake.permit.countDown(); await(returned); destroy.join();
            check(fake.attachments().equals(List.of("attach:A:100x100")), "Destroyed pending surface attached late");
            check(fake.calls.get(fake.calls.size()-1).equals("detach"), "Destruction did not finish with detach");
            owner.awaitClosed();
        });
        test("a replacement after destruction cannot be overtaken by old attachment", () -> {
            Fake fake = new Fake(1);
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.surfaceChanged("old", 100, 100); owner.surfaceDestroyed();
            owner.activate(fake); owner.surfaceChanged("new", 300, 300); await(fake.finished);
            owner.surfaceDestroyed(); owner.awaitClosed();
            check(fake.attachments().equals(List.of("attach:new:300x300")), "Old surface was resurrected");
        });
        test("closing waits for in-flight work and releases once", () -> {
            Fake fake = new Fake(1); fake.blockFirst = true;
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.activate(fake); owner.surfaceChanged("A", 100, 100); await(fake.firstEntered);
            owner.closeAsync(); owner.surfaceChanged("late", 200, 200);
            check(fake.releases() == 0, "Renderer released while attach was running");
            fake.permit.countDown(); owner.awaitClosed(); owner.awaitClosed(); owner.surfaceDestroyed();
            check(fake.releases() == 1, "Renderer released repeatedly");
            check(fake.attachments().equals(List.of("attach:A:100x100")), "Closing accepted a late surface");
        });
        test("renderer finishing after close stays owned by its creator", () -> {
            Fake fake = new Fake(0);
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.surfaceChanged("old", 100, 100); owner.awaitClosed();
            check(!owner.activate(fake), "Closed owner accepted a renderer");
            check(fake.calls.isEmpty(), "Rejected renderer ownership was stolen");
            fake.release(); check(fake.releases() == 1, "Creator did not retain release responsibility");
        });
        test("failed attachment can be retried with the same dimensions", () -> {
            Fake fake = new Fake(1); fake.failFirst = true;
            CountDownLatch failed = new CountDownLatch(1);
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> failed.countDown());
            owner.activate(fake); owner.surfaceChanged("A", 100, 100); await(failed);
            owner.surfaceChanged("A", 100, 100); await(fake.finished); owner.awaitClosed();
            check(fake.attempts.get() == 2, "Same-size failure was permanently suppressed");
        });
        test("destruction failures are reported instead of claiming surface release", () -> {
            Fake fake = new Fake(1); fake.failDetach = true;
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.activate(fake); owner.surfaceChanged("A", 100, 100); await(fake.finished);
            boolean refused = false;
            try { owner.surfaceDestroyed(); } catch (IllegalStateException expected) { refused = true; }
            check(refused, "Failed detach was reported as successful destruction");
            owner.awaitClosed();
        });
        test("interruption cannot let destruction return before native detach", () -> {
            Fake fake = new Fake(1); fake.blockFirst = true;
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.activate(fake); owner.surfaceChanged("A", 100, 100); await(fake.firstEntered);
            CountDownLatch entered = new CountDownLatch(1), returned = new CountDownLatch(1);
            AtomicBoolean restored = new AtomicBoolean();
            Thread destroy = new Thread(() -> {
                entered.countDown(); owner.surfaceDestroyed();
                restored.set(Thread.currentThread().isInterrupted()); returned.countDown();
            });
            destroy.start(); await(entered); destroy.interrupt();
            check(!returned.await(100, TimeUnit.MILLISECONDS), "Interrupted destroy abandoned its fence");
            fake.permit.countDown(); await(returned); destroy.join();
            check(restored.get(), "Interrupt state was lost"); owner.awaitClosed();
        });
        test("a failed final release cannot masquerade as a completed destruction", () -> {
            Fake fake = new Fake(1); fake.failRelease = true;
            PreviewSurfaceCoordinator<String> owner = new PreviewSurfaceCoordinator<>(error -> {});
            owner.activate(fake); owner.surfaceChanged("A", 100, 100); await(fake.finished);
            boolean closeFailed = false, destroyFailed = false;
            try { owner.awaitClosed(); } catch (IllegalStateException expected) { closeFailed = true; }
            try { owner.surfaceDestroyed(); } catch (IllegalStateException expected) { destroyFailed = true; }
            check(closeFailed && destroyFailed, "Release failure was hidden");
            check(fake.releases() == 1, "Failed final release was repeated unexpectedly");
        });
        System.out.println("passed:" + passed);
    }
}

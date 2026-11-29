// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicInteger;

/** Native isolated project/session and platform lifecycle; no external credentials or user project mutations. */
public final class BKRuntimeHostInstrumentation extends Instrumentation {
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        int code = Activity.RESULT_CANCELED;
        try {
            Intent launch = new Intent(getTargetContext(), MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Activity activity = startActivitySync(launch);
            waitForIdleSync();
            if (!ConcatNative.runtimeHostAvailable())
                throw new IllegalStateException("native platform class unavailable");
            AtomicInteger status = new AtomicInteger(-1);
            Thread worker = new Thread(() -> {
                try { status.set(BKRuntimeHostProbe.run()); }
                catch (Throwable error) { status.set(10); }
            }, "runtime-host-test-worker");
            worker.start();
            long deadline = SystemClock.elapsedRealtime() + 260000;
            boolean backgrounded = false;
            while (worker.isAlive() && SystemClock.elapsedRealtime() < deadline) {
                if (!backgrounded && BKRuntimeHostProbe.phase() == 2) {
                    final boolean[] moved = {false};
                    runOnMainSync(() -> moved[0] = activity.moveTaskToBack(true));
                    if (!moved[0]) throw new IllegalStateException("could not background test Activity");
                    backgrounded = true;
                }
                worker.join(100);
            }
            if (worker.isAlive() || status.get() != 0 || !backgrounded || BKRuntimeHostProbe.phase() != 3)
                throw new IllegalStateException("runtime platform probe failed code=" + status.get());
            result.putString("status", "passed");
            result.putString("checks", "actual-native-session,clean-recovery,native-database,owner-ready,no-model-grant,session-owner-release,mobile-controller,authentic-load,duplicate-rejection,explicit-close,second-load,background-revocation,destruction-proof,background-create-rejection");
            code = Activity.RESULT_OK;
        } catch (Throwable error) {
            result.putString("status", "failed");
            result.putString("reason", error.getClass().getSimpleName() + ": " + error.getMessage());
        }
        finish(code, result);
    }
}

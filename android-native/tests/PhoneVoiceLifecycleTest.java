// SPDX-License-Identifier: AGPL-3.0-or-later
import app.concat.editor.engine.PhoneVoiceLifecycle;

/** No Android service needed: exercise timeout/retry/late-callback boundaries. */
public final class PhoneVoiceLifecycleTest {
    private static void expect(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    public static void main(String[] args) {
        PhoneVoiceLifecycle state = new PhoneVoiceLifecycle();
        expect(state.phase() == PhoneVoiceLifecycle.Phase.NOT_REQUESTED, "No eager phone voice");
        long first = state.begin();
        expect(first > 0 && state.isActive(first), "First request starts");
        expect(state.begin() == 0, "Repeated foreground/refresh cannot start a duplicate");
        expect(state.complete(first, false), "Timeout settles the first attempt");
        expect(state.phase() == PhoneVoiceLifecycle.Phase.UNAVAILABLE, "Failure remains visible");
        long retry = state.begin();
        expect(retry > first, "An explicit retry gets a distinct identity");
        expect(!state.complete(first, true), "Old success cannot register during a retry");
        expect(!state.complete(first, false), "Old timeout cannot fail a retry");
        expect(state.isActive(retry), "Retry is still active after stale callbacks");
        expect(state.complete(retry, true), "Retry can become ready");
        expect(!state.complete(retry, false), "Late duplicate cannot revoke ready voice");
        expect(state.begin() == 0, "Ready voice survives repeat refresh/Activity recreation");
        expect(state.phase() == PhoneVoiceLifecycle.Phase.READY, "Terminal ready preserved");
        System.out.println("PhoneVoiceLifecycle: 13 boundary checks passed");
    }
}

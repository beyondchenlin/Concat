// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;

/** Exercise the actual Java adapter's native wire reasons, not a mock enum. */
public final class BKCatRuntimeLifecycleReasonTest {
    public static void main(String[] args) throws Exception {
        Class<?> type = Class.forName("app.concat.editor.BKCatRuntime$StopReason");
        Field reason = type.getDeclaredField("nativeReason");
        Field code = type.getDeclaredField("code");
        reason.setAccessible(true);
        code.setAccessible(true);
        Map<String, String> benign = Map.of(
            "NATIVE_CLOSED", "",
            "ACTIVITY_PAUSED", "lifecycle.activityPaused",
            "ACTIVITY_STOPPED", "lifecycle.activityStopped",
            "ACTIVITY_SAVED", "lifecycle.activitySaved"
        );
        Map<String, String> seen = new HashMap<>();
        for (Object value : type.getEnumConstants()) {
            String name = ((Enum<?>) value).name();
            String wire = (String) reason.get(value);
            String diagnostic = (String) code.get(value);
            if (diagnostic.isEmpty() || seen.put(name, wire) != null)
                throw new AssertionError("missing diagnostic identity");
            if (benign.containsKey(name)) {
                if (!benign.get(name).equals(wire))
                    throw new AssertionError("incorrect normal lifecycle classification: " + name);
            } else if (wire.isEmpty() || benign.containsValue(wire)) {
                throw new AssertionError("fault hidden by normal lifecycle classification: " + name);
            }
        }
        if (seen.size() != 26 || !seen.keySet().containsAll(benign.keySet()))
            throw new AssertionError("review the complete lifecycle reason inventory");
        System.out.println("26 actual Android lifecycle reasons verified: 4 normal/background, 22 faults preserved");
    }
}

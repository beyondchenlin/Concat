// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor;

/** Pure viewport math shared by the launcher and the sheet. */
public final class AssistantOverlayGeometry {
    private AssistantOverlayGeometry() {}
    public static float clamp(float value, float available) {
        return Math.max(0f, Math.min(value, Math.max(0f, available)));
    }
    public static float position(float fraction, float available, float fallback) {
        return clamp(fraction < 0f ? fallback : fraction * Math.max(0f, available), available);
    }
    public static float fraction(float position, float available, float previous) {
        return available > 0f ? clamp(position, available) / available : previous;
    }
    /** -1 = no transition, 0 = guarded collapse, 1 = half, 2 = full. */
    public static int swipeTarget(float delta, float threshold, boolean full) {
        if (threshold <= 0f || Math.abs(delta) < threshold) return -1;
        if (delta < 0f) return full ? -1 : 2;
        return full ? 1 : 0;
    }
    public static float sheetHeight(float available, boolean full) {
        return clamp(full ? available : Math.max(340f, available * 0.58f), available);
    }
}

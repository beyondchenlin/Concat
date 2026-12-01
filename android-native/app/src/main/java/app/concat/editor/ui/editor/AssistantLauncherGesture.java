// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor;

/** One pointer owns the action until release or cancellation. */
public final class AssistantLauncherGesture {
    private final float slop;
    private float x, y;
    private boolean dragged, cancelled, ended;
    public AssistantLauncherGesture(float slop) {
        if (!Float.isFinite(slop) || slop <= 0f) throw new IllegalArgumentException("invalid slop");
        this.slop=slop;
    }
    public boolean move(float dx,float dy) {
        if (cancelled || ended) return false;
        if (!Float.isFinite(dx)||!Float.isFinite(dy)) { cancel(); return false; }
        x+=dx;y+=dy;
        if (Math.hypot(x,y)>=slop) dragged=true;
        return dragged;
    }
    public float x() { return x; }
    public float y() { return y; }
    public void cancel() { cancelled=true; }
    public boolean release(boolean inside) {
        if (ended) return false;
        ended=true;
        return inside && !cancelled && !dragged;
    }
}

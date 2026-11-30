package app.concat.editor.ui.editor;

/** Standalone regression tests; no device, fake assistant or network required. */
public final class AssistantOverlayGeometryTest {
    private static int passed;
    private static void equal(float expected, float actual, String label) {
        if (Math.abs(expected - actual) > 0.001f)
            throw new AssertionError(label + ": expected " + expected + ", got " + actual);
        passed++;
        System.out.println("PASS " + label);
    }
    public static void main(String[] args) {
        equal(12, AssistantOverlayGeometry.position(-1, 300, 12), "default left");
        equal(0, AssistantOverlayGeometry.clamp(-99, 300), "drag left boundary");
        equal(300, AssistantOverlayGeometry.clamp(999, 300), "drag right boundary");
        equal(0, AssistantOverlayGeometry.clamp(99, -1), "tiny viewport");
        equal(0.5f, AssistantOverlayGeometry.fraction(150, 300, -1), "drag fraction");
        equal(180, AssistantOverlayGeometry.position(0.6f, 300, 12), "saved position");
        equal(90, AssistantOverlayGeometry.position(0.6f, 150, 12), "position after resize");
        equal(0.6f, AssistantOverlayGeometry.fraction(0, 0, 0.6f), "preserve location when space collapses");
        equal(464, AssistantOverlayGeometry.sheetHeight(800, false), "half sheet ratio");
        equal(340, AssistantOverlayGeometry.sheetHeight(480, false), "minimum useful half sheet");
        equal(270, AssistantOverlayGeometry.sheetHeight(270, false), "sheet stays inside viewport");
        equal(800, AssistantOverlayGeometry.sheetHeight(800, true), "full sheet");
        equal(0, AssistantOverlayGeometry.sheetHeight(0, true), "empty viewport");
        equal(-1, AssistantOverlayGeometry.swipeTarget(20, 36, false), "short swipe ignored");
        equal(2, AssistantOverlayGeometry.swipeTarget(-80, 36, false), "swipe up to full");
        equal(1, AssistantOverlayGeometry.swipeTarget(80, 36, true), "swipe down to half");
        equal(0, AssistantOverlayGeometry.swipeTarget(80, 36, false), "swipe down to guarded collapse");
        equal(-1, AssistantOverlayGeometry.swipeTarget(-80, 36, true), "no expansion past full");
        System.out.println("PASS_COUNT=" + passed);
    }
}

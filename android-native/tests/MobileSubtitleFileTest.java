package app.concat.editor.ui.editor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class MobileSubtitleFileTest {
    private static int passed;
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
    public static void main(String[] args) throws Exception {
        String srt = "\uFEFF1\r\n00:00:00,100 --> 00:00:01,000\r\n\u4f60\u597d\r\n\u4e2d\u56fd\r\n\r\n2\r\n00:00:01,100 --> 00:00:02,000\r\n\u518d\u89c1\r\n";
        List<MobileSubtitleFile.Cue> cues = MobileSubtitleFile.read(new ByteArrayInputStream(srt.getBytes(StandardCharsets.UTF_8)));
        check(cues.size() == 2, "two UTF-8 cues");
        check(cues.get(0).text.equals("\u4f60\u597d\n\u4e2d\u56fd"), "BOM and Chinese multiline content");
        check(cues.get(0).start == 0.1 && cues.get(0).end == 1.0, "millisecond timing");
        check(MobileSubtitleFile.parse("00:00:00.250 --> 00:00:00.750\ntext").size() == 1, "optional index and dot timestamps");
        String gb = "1\n00:00:00,000 --> 00:00:01,000\n\u4f60\u597d";
        check(MobileSubtitleFile.read(new ByteArrayInputStream(gb.getBytes(Charset.forName("GB18030")))).get(0).text.equals("\u4f60\u597d"), "legacy Chinese encoding");
        check(new String(MobileSubtitleFile.timelineBytes(new ByteArrayInputStream(gb.getBytes(Charset.forName("GB18030")))), StandardCharsets.UTF_8).equals(gb), "timeline import converts GB18030 to UTF-8");
        byte[] western = {(byte) 0xe9};
        check(java.util.Arrays.equals(western, MobileSubtitleFile.timelineBytes(new ByteArrayInputStream(western))), "timeline import retains native fallback for non-GB18030 text");
        check(MobileSubtitleFile.read(new ByteArrayInputStream(("\uFEFF" + gb).getBytes(StandardCharsets.UTF_16LE))).size() == 1, "UTF-16 BOM");
        check(MobileSubtitleFile.parse("").isEmpty(), "empty document");
        byte[] timeline = gb.getBytes(StandardCharsets.UTF_8);
        check(java.util.Arrays.equals(timeline, MobileSubtitleFile.readBytes(new ByteArrayInputStream(timeline))),
            "timeline import preserves the original SRT bytes");
        try {
            MobileSubtitleFile.parse("1\n00:00:02,000 --> 00:00:01,000\ninvalid");
            throw new AssertionError("accepted reversed timestamps");
        } catch (IOException expected) { check(true, "reject reversed timestamps"); }
        try {
            MobileSubtitleFile.parse("not subtitles");
            throw new AssertionError("accepted arbitrary document");
        } catch (IOException expected) { check(true, "reject malformed document"); }
        try {
            MobileSubtitleFile.read(new ByteArrayInputStream(new byte[2 * 1024 * 1024 + 1]));
            throw new AssertionError("accepted oversized document");
        } catch (IOException expected) { check(true, "bounded file size"); }
        MobileSubtitleFile.Cue scaled = MobileSubtitleFile.fit(cues.get(0), 1.5, 2.0, true);
        check(scaled.start == 0.2 && scaled.end == 2.0, "SRT playback to source-time conversion");
        MobileSubtitleFile.Cue fitted = MobileSubtitleFile.fit(cues.get(1), 1.5, 1.0, true);
        check(fitted.start == 1.1 && fitted.end == 1.5, "fit to current clip end");
        MobileSubtitleFile.Cue recognized = MobileSubtitleFile.fit(cues.get(0), 1.5, 2.0, false);
        check(recognized.start == 0.1 && recognized.end == 1.0, "recognized source times not scaled twice");
        check(MobileSubtitleFile.fit(cues.get(1), 0.5, 1.0, true) == null, "out-of-window cue rejected");
        check(MobileSubtitleFile.fit(new MobileSubtitleFile.Cue(Double.NaN, 1, "x"), 3, 1, false) == null, "nonfinite time rejected");
        System.out.println("PASS_COUNT=" + passed);
    }
}

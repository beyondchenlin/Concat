// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bounded subtitle import. SRT times are relative to the selected clip's
 * playback; conversion to source time happens at the native placement boundary. */
public final class MobileSubtitleFile {
    private MobileSubtitleFile() {}
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CUES = 10000;
    private static final String TIME = "(\\d{2,4}):([0-5]\\d):([0-5]\\d)[,.](\\d{3})";
    private static final Pattern RANGE = Pattern.compile("^\\s*" + TIME + "\\s*-->\\s*" + TIME + "(?:\\s+.*)?$");

    public static final class Cue {
        public final double start;
        public final double end;
        public final String text;
        public Cue(double start, double end, String text) {
            this.start = start; this.end = end; this.text = text;
        }
    }

    public static List<Cue> read(InputStream input) throws IOException {
        return parse(decode(readBytes(input)));
    }

    /** Apply the same byte limit before forwarding a timeline SRT to the native parser. */
    static byte[] readBytes(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = input.read(chunk)) != -1) {
            if (bytes.size() + n > MAX_BYTES) throw new IOException("subtitle file exceeds 2 MiB");
            bytes.write(chunk, 0, n);
        }
        return bytes.toByteArray();
    }

    /** Use Android's Chinese decoding for timeline imports, retaining native's fallback. */
    static byte[] timelineBytes(InputStream input) throws IOException {
        byte[] bytes = readBytes(input);
        try {
            return decode(bytes).getBytes(StandardCharsets.UTF_8);
        } catch (CharacterCodingException invalidChinese) {
            return bytes;
        }
    }

    static String decode(byte[] bytes) throws CharacterCodingException {
        if (bytes.length >= 2 && (bytes[0] & 255) == 255 && (bytes[1] & 255) == 254)
            return decodeAs(bytes, StandardCharsets.UTF_16LE, 2);
        if (bytes.length >= 2 && (bytes[0] & 255) == 254 && (bytes[1] & 255) == 255)
            return decodeAs(bytes, StandardCharsets.UTF_16BE, 2);
        try { return decodeAs(bytes, StandardCharsets.UTF_8, 0); }
        catch (CharacterCodingException invalidUtf8) {
            return decodeAs(bytes, Charset.forName("GB18030"), 0);
        }
    }

    private static String decodeAs(byte[] bytes, Charset charset, int offset) throws CharacterCodingException {
        return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
    }

    private static double seconds(Matcher match, int i) {
        return Long.parseLong(match.group(i)) * 3600.0 + Long.parseLong(match.group(i + 1)) * 60.0
            + Long.parseLong(match.group(i + 2)) + Long.parseLong(match.group(i + 3)) / 1000.0;
    }

    public static List<Cue> parse(String document) throws IOException {
        String s = document.replace("\r\n", "\n").replace('\r', '\n').replaceFirst("^\\uFEFF", "").trim();
        List<Cue> out = new ArrayList<>();
        if (s.isEmpty()) return out;
        if (s.indexOf('\0') >= 0) throw new IOException("invalid subtitle text");
        for (String block : s.split("\\n[ \\t]*\\n+")) {
            String[] lines = block.split("\\n", -1);
            int at = lines[0].trim().matches("\\d+") ? 1 : 0;
            if (at >= lines.length) throw new IOException("missing subtitle timestamp");
            Matcher time = RANGE.matcher(lines[at]);
            if (!time.matches()) throw new IOException("invalid subtitle timestamp");
            double start = seconds(time, 1), end = seconds(time, 5);
            if (end <= start) throw new IOException("subtitle end must follow start");
            StringBuilder text = new StringBuilder();
            for (int i = at + 1; i < lines.length; i++) {
                if (i > at + 1) text.append('\n');
                text.append(lines[i]);
            }
            if (!text.toString().trim().isEmpty()) {
                if (out.size() >= MAX_CUES) throw new IOException("too many subtitle cues");
                out.add(new Cue(start, end, text.toString().trim()));
            }
        }
        out.sort(Comparator.comparingDouble(c -> c.start));
        return out;
    }

    /** Source-relative timestamps for the current native captions.place call. */
    public static Cue fit(Cue cue, double duration, double speed, boolean playbackTime) {
        if (!Double.isFinite(cue.start) || !Double.isFinite(cue.end) || !Double.isFinite(duration)
            || !Double.isFinite(speed) || duration <= 0 || speed <= 0
            || cue.end <= cue.start || cue.text == null || cue.text.trim().isEmpty()) return null;
        double factor = playbackTime ? speed : 1.0;
        double start = Math.max(0, cue.start * factor);
        double end = Math.min(duration * speed, cue.end * factor);
        return end > start ? new Cue(start, end, cue.text.trim()) : null;
    }
}

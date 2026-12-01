// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor;

/** Display-only cleaning. Recognition output and manually typed text stay intact. */
public final class CaptionDisplayText {
    private CaptionDisplayText() {}
    private static final String SENTENCE = "，。、；：？！,.;:?!…“”‘’\"'（）()【】[]《》〈〉「」『』—–-．｡﹐﹑﹒﹔﹕﹖﹗";
    private static boolean digit(int c) { return c >= 0 && Character.isDigit(c); }
    private static boolean latin(int c) {
        return c >= 0 && (Character.isDigit(c) || Character.UnicodeScript.of(c) == Character.UnicodeScript.LATIN);
    }
    private static boolean meaningful(int c, int previous, int next) {
        // Decimals, numeric ranges/times, contractions and technical names.
        if ((c == '.' || c == '\uFF0E' || c == ':' || c == '\uFF1A') && digit(previous) && digit(next)) return true;
        if ((c == '\'' || c == '\u2019' || c == '.') && latin(previous) && latin(next)) return true;
        if ((c == '\u2013' || c == '\u2014') && digit(previous) && digit(next)) return true;
        if (c == '-' && (digit(next) || (latin(previous) && latin(next)))) return true;
        return false;
    }
    public static String clean(String source) {
        if (source == null || source.isEmpty()) return "";
        int[] cps = source.codePoints().toArray();
        StringBuilder result = new StringBuilder(source.length());
        boolean separator = false;
        for (int i = 0; i < cps.length; i++) {
            int c = cps[i], prev = i > 0 ? cps[i-1] : -1, next = i+1 < cps.length ? cps[i+1] : -1;
            // Commas are numeric only in an unambiguous thousands group.
            boolean grouping = (c == ',' || c == 0xFF0C) && digit(prev)
                && i+3 < cps.length && digit(cps[i+1]) && digit(cps[i+2])
                && digit(cps[i+3]) && (i+4 == cps.length || !digit(cps[i+4]));
            boolean remove = SENTENCE.indexOf(c) >= 0 && !meaningful(c, prev, next) && !grouping;
            if (remove || Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                separator = result.length() != 0;
                continue;
            }
            if (separator) result.append(' ');
            separator = false;
            result.appendCodePoint(c);
        }
        return result.toString();
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor;

import java.util.Locale;

/** Cursor-local completion, independent of the Android keyboard. A completion
 * is never authority to send a message or mutate the document. */
public final class AssistantComposerLogic {
    private AssistantComposerLogic() {}
    public static final class Token {
        public final int start, end, cursor;
        public final char marker;
        public final String query, original;
        private Token(int start, int end, int cursor, char marker, String query, String original) {
            this.start=start; this.end=end; this.cursor=cursor;
            this.marker=marker; this.query=query; this.original=original;
        }
    }
    private static boolean boundary(char c) {
        return Character.isWhitespace(c) || "([{，。！？；：、（【《「『".indexOf(c)>=0;
    }
    public static Token find(String draft, int cursor) {
        if (draft==null || cursor<0 || cursor>draft.length()) return null;
        if (cursor>0 && cursor<draft.length() && Character.isSurrogatePair(draft.charAt(cursor-1),draft.charAt(cursor))) return null;
        int start=cursor;
        while(start>0 && !boundary(draft.charAt(start-1))) start--;
        if(start>=cursor || cursor-start>256) return null;
        char marker=draft.charAt(start);
        if(marker!='@' && marker!='/') return null;
        String query=draft.substring(start+1,cursor);
        if(query.indexOf('/')>=0 || query.indexOf('@')>=0 || query.indexOf('\\')>=0) return null;
        int end=cursor;
        while(end<draft.length() && !boundary(draft.charAt(end))) end++;
        if(end-start>256) return null;
        return new Token(start,end,cursor,marker,query,draft);
    }
    public static String replace(String current, int cursor, Token token, String replacement) {
        if(token==null || !token.original.equals(current) || token.cursor!=cursor) return null;
        return current.substring(0,token.start)+replacement+current.substring(token.end);
    }
    public static boolean matches(String query,String value) {
        return value.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT));
    }
    /** Billing approval is scoped to one live native binding and exact config
     * snapshot. This does not replace the native operation/approval gate. */
    public static final class Grant {
        private final String session, model, version;
        private final long epoch;
        public Grant(String session,String model,String version,long epoch) {
            if(session.isEmpty() || model.isEmpty() || version.isEmpty()) throw new IllegalArgumentException("incomplete grant");
            this.session=session;this.model=model;this.version=version;this.epoch=epoch;
        }
        public boolean matches(String session,String model,String version,long epoch) {
            return this.session.equals(session) && this.model.equals(model) && this.version.equals(version) && this.epoch==epoch;
        }
    }
}

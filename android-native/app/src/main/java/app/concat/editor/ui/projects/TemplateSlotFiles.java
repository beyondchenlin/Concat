// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** A slot owns its directory, so its leaf name can remain the user's name. */
public final class TemplateSlotFiles {
    private TemplateSlotFiles() {}

    /** The caller owns a fresh operation directory and its failure cleanup. */
    public static File create(File operation, int index, String displayName) throws IOException {
        if (!operation.isDirectory() || index < 0) throw new IOException("Invalid template media directory");
        String name = leafName(displayName);
        File slot = new File(operation, "slot-" + index);
        if (!slot.mkdir()) throw new IOException("Template media slot already exists");
        File file = new File(slot, name);
        if (!file.createNewFile()) throw new IOException("Template media file already exists");
        return file;
    }

    static String leafName(String displayName) throws IOException {
        StringBuilder safe = new StringBuilder();
        String original = displayName == null ? "media" : displayName;
        for (int offset = 0; offset < original.length();) {
            int point = original.codePointAt(offset);
            offset += Character.charCount(point);
            boolean invalid = Character.isISOControl(point) || (point >= 0xd800 && point <= 0xdfff)
                || "/\\:*?\"<>|".indexOf(point) >= 0;
            safe.appendCodePoint(invalid ? '_' : point);
        }
        while (safe.length() > 0 && (safe.charAt(safe.length() - 1) == '.' || safe.charAt(safe.length() - 1) == ' ')) {
            safe.setLength(safe.length() - 1);
        }
        String name = safe.toString();
        if (name.trim().isEmpty()) name = "media";
        String stem = name.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
        if (stem.equals("CON") || stem.equals("PRN") || stem.equals("AUX") || stem.equals("NUL")
            || stem.matches("(?:COM|LPT)[1-9]")) name = "_" + name;
        // Reject unrepresentable names rather than silently changing a valid
        // filename into another one. Android's leaf limit is 255 UTF-8 bytes.
        if (name.getBytes(StandardCharsets.UTF_8).length > 255) throw new IOException("Template media filename is too long");
        return name;
    }
}

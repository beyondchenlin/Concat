// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor;

/** Internal test class included only with the explicit runtime probe build. */
public final class BKRuntimeHostProbe {
    private BKRuntimeHostProbe() {}
    public static native int run();
    public static native int phase();
}

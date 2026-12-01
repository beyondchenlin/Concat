// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Bottom-first project tracks; top-first, occupied-only phone lanes.
 * Never mutates the document or invents a track id. */
public final class TimelineTrackVisibility {
    private TimelineTrackVisibility() {}
    public static int mainIndex(List<String> tracks, Set<String> pictures, Set<String> occupied) {
        for (int i=0;i<tracks.size();i++) if (pictures.contains(tracks.get(i))) return i;
        for (int i=0;i<tracks.size();i++) if (occupied.contains(tracks.get(i))) return i;
        return tracks.isEmpty() ? -1 : 0;
    }
    public static List<Integer> topFirst(List<String> tracks, Set<String> occupied, int main) {
        List<Integer> rows = new ArrayList<>();
        for (int i=tracks.size()-1;i>=0;i--)
            if (i==main || occupied.contains(tracks.get(i))) rows.add(i);
        return rows;
    }
}

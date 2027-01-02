// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.ui.material.Shot
import org.junit.Assert.*
import org.junit.Test

class ShotSplitTest {
    private val clip = Clip("c", "main", "m", "scene", ClipKind.Video, 12.0, 4.0, 3.0, 1.0, 2.0, null)
    private val shots = listOf(0L, 1000, 3000, 3010, 5000, 10000, 11000, 14000)
        .zipWithNext(::Shot)

    @Test fun sourceCutsUseOnlyTrimmedSpanAtTimelinePositionAndSpeed() {
        assertEquals(listOf(13.0, 15.5), clip.shotTimes(shots))
        assertEquals(listOf(12.5, 15.0), clip.shotTimes(shots, reverse = true))
        assertTrue(clip.shotTimes(listOf(Shot(0, 14000))).isEmpty())
        assertFalse(clip.sameShotSource(clip.copy(sourceStart = 2.0)))
        assertFalse(clip.sameShotSource(clip.copy(trackId = "overlay")))
    }

    @Test fun verifiesTheSelectedRangeIndependentlyOfOtherLanesAndRepeatedSources() {
        val pieces = listOf(clip.copy(duration = 1.0), clip.copy(id = "d", start = 13.0, duration = 3.0))
        val others = listOf(clip.copy(id = "f", trackId = "other"), clip.copy(id = "g", start = 16.0))
        val view = ProjectView("Edit", 1080, 1920, 30, 1, true, false, emptyList(), emptyList(), others + pieces, null)
        assertTrue(view.matchesShots(clip, listOf(13.0)))
        assertFalse(view.matchesShots(clip, listOf(14.0)))
        assertFalse(view.matchesShots(clip, listOf(13.0, 15.0)))
    }

    @Test fun replacementNeverSeparatesVolumeAndShots() {
        val items = listOf("split", "detach", "speed", "volume", "shots", "fade", "replace")
        for (columns in 3..7) {
            val row = placeReplacement(items, "replace", columns, items.indexOf("shots"))
            assertEquals(row.indexOf("volume") + 1, row.indexOf("shots"))
        }
    }
}

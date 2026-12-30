// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import org.junit.Assert.*
import org.junit.Test
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.api.Track

class TimelineAxisTest {
    @Test fun storagePrefixDoesNotHideAudioNameOrModifyCustomLabels() {
        val file = "picked-609199469123456789-片头配音.m4a"
        assertEquals("片头配音.m4a", audioLabel(file, file))
        assertEquals("picked-1-配音", audioLabel("picked-1-配音", file))
        assertEquals("旁白", audioLabel("旁白", file))
        assertEquals("picked-live.mp3", audioLabel("picked-live.mp3", "picked-live.mp3"))
    }

    @Test fun appendFollowsMainPictureEvenWhenOtherTracksAreLonger() {
        fun clip(track: String, kind: ClipKind, length: Double) =
            Clip(track, track, track, track, kind, 0.0, length, 0.0, 1.0, 1.0, null)
        val project = ProjectView("Ordinary", 1080, 1920, 30, 1, false, false, emptyList(),
            listOf("sound", "main", "overlay").map { Track(it, true, false) },
            listOf(clip("sound", ClipKind.Audio, 16.0), clip("main", ClipKind.Video, 8.0),
                clip("overlay", ClipKind.Image, 12.0)), null)
        val append = pictureAppend(project, listOf("next"))
        assertEquals("main", append.getString("trackId"))
        assertEquals(8.0, append.getDouble("start"), 0.0)
        assertFalse(append.getBoolean("ripple"))
        val afterDelete = pictureAppend(project.copy(clips = project.clips.take(1)), listOf("next"))
        assertTrue(afterDelete.isNull("trackId"))
        assertEquals(0.0, afterDelete.getDouble("start"), 0.0)
        assertFalse(afterDelete.getBoolean("ripple"))
    }

    @Test fun sevenShotsRemainSelectableAndZoomBringsBackCutButtons() {
        for (dp in listOf(320f, 360f, 412f)) {
            val shot = TimelineAxis(dp, 1f, 56f, 35.0).fit * 5f
            assertFalse(roomForCut(shot, shot, 1f))
            assertTrue(1.5f * trimHandleWidth(shot, 1f) < shot / 2)
            assertTrue(roomForCut(shot * 3, shot * 3, 1f))
        }
    }

    @Test fun coverAndAddStayVisibleThroughoutPlayback() {
        for (duration in listOf(3.0, 8.0, 18.0, 3600.0)) {
            val axis = TimelineAxis(1080f, 3f, 168f, duration)
            val scale = axis.scale(0f)
            for (at in listOf(0.0, duration / 2, duration)) {
                val start = axis.head(at, scale) - at * scale
                assertEquals(348.0, start, 0.001)
                assertEquals(900.0, start + duration * scale, 0.001)
            }
            assertEquals(348f, axis.head(0.0, scale * 2), 0.001f)
            assertEquals(540f, axis.head(duration / 2, scale * 2), 0.001f)
            assertEquals(900f, axis.head(duration, scale * 2), 0.001f)
        }
    }

    @Test fun fitsOrdinaryAndSampleTracksAndPreservesTouchTargets() {
        val tracks = listOf(32f, 32f, 56f, 40f, 40f).mapIndexed { i, h -> i to h }
        for (rows in listOf(tracks, tracks.take(3), tracks.drop(1))) {
            val heights = fitTimelineRows(rows, 2, 170f, 1f)
            assertTrue(heights.sumOf { it.second.toDouble() } <= 170.001)
            assertEquals(rows.map { it.first }, heights.map { it.first })
        }
        val tiny = fitTimelineRows(tracks, 2, 90f, 1f)
        assertEquals(42f, tiny[2].second)
        assertTrue(tiny.all { it.second >= 24f })
    }
}

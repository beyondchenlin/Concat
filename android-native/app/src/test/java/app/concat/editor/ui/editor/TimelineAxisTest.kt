// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import org.junit.Assert.*
import org.junit.Test
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.MediaItem
import app.concat.editor.api.ProjectView
import app.concat.editor.api.Track

class TimelineAxisTest {
    @Test fun detachSkipsMutedCaptionAndPictureLanesAndRestoresDeletedSoundAtomically() {
        val view = shots(1, 4.0, ClipKind.Video, 6.0)
        val video = view.clips.single()
        val doc = org.json.JSONObject("""{
            "media":{"source":{"has_sound":true}},
            "items":{"shot0":{"lane":"main","start":0,"len":100,
                "sound":{"muted":true},"content":{"media":{"media":"source"}}}}
        }""")
        val other = Track("free", true, false)
        val withTrack = view.copy(tracks = view.tracks + other)
        val operations = detachAudioEdit(withTrack, video, doc).getJSONArray("commands")
        assertEquals(2, operations.length())
        assertFalse(operations.getJSONObject(0).getJSONObject("patch").getBoolean("muted"))
        assertEquals("detachAudio", operations.getJSONObject(1).getString("op"))
        val picture = video.copy(id = "p", trackId = "free", start = 10.0)
        for (sample in listOf(
            view, view.copy(tracks = view.tracks + other.copy(muted = true)),
            view.copy(tracks = view.tracks + other.copy(captions = org.json.JSONObject())),
            withTrack.copy(clips = view.clips + picture),
        )) {
            val commands = detachAudioEdit(sample, video, doc).getJSONArray("commands")
            assertEquals("addTrack", commands.getJSONObject(0).getString("op"))
            assertTrue(commands.getJSONObject(0).getBoolean("bottom"))
            assertEquals("detachAudio", commands.getJSONObject(2).getString("op"))
        }
        doc.getJSONObject("items").put("linked", org.json.JSONObject("""{"link":{"to":"shot0"}}"""))
        assertThrows(IllegalArgumentException::class.java) { detachAudioEdit(view, video, doc) }
        doc.getJSONObject("items").remove("linked")
        doc.getJSONObject("media").getJSONObject("source").put("has_sound", false)
        assertThrows(IllegalArgumentException::class.java) { detachAudioEdit(view, video, doc) }
    }

    @Test fun detachTargetsOneVideoAndRevealsItsNewSoundLane() {
        val view = shots(1, 4.0, ClipKind.Video, 6.0)
        val video = view.clips.single()
        val op = app.concat.editor.api.Commands.detachAudio(video.id)
        assertEquals("detachAudio", op.getString("op"))
        assertEquals(video.id, op.getString("clipId"))
        val sound = video.copy(id = "new", trackId = "extra", kind = ClipKind.Audio)
        val updated = view.copy(tracks = view.tracks + Track("extra", true, false), clips = view.clips + sound)
        assertEquals("extra", updated.focusedSoundOrCaption(sound.id))
        assertNull(updated.focusedSoundOrCaption(video.id))
        assertNull(view.focusedSoundOrCaption(sound.id))
    }

    private fun shots(count: Int, length: Double, kind: ClipKind, sourceLength: Double): ProjectView {
        val media = MediaItem("source", "file", "file", kind.name.lowercase(), sourceLength)
        val clips = List(count) { i ->
            Clip("shot$i", "main", media.id, "shot", kind, i * length, length, 0.0, 1.0, 1.0, null)
        }
        return ProjectView("Edit", 1080, 1920, 30, 1, false, false, listOf(media),
            listOf(Track("main", true, false)), clips, null)
    }

    @Test fun stillsExtendBeyondDefaultAndKeepTheSequenceTogetherInBothDirections() {
        val view = shots(7, 5.0, ClipKind.Image, 5.0)
        for (i in listOf(0, 3, 6)) {
            val chosen = view.clips[i]
            val bounds = trimRange(view, chosen, "end")
            assertTrue(bounds.ripple)
            for (duration in listOf(3.0, 7.0, 8.0, 10.0)) {
                val delta = duration - chosen.duration
                assertEquals(delta, delta.coerceIn(bounds.low, bounds.high), 0.0)
                val preview = ripplePreview(view, chosen, duration)
                assertEquals(duration, preview.clips[i].duration, 0.0)
                assertEquals(chosen.start, preview.clips[i].start, 0.0)
                preview.clips.zipWithNext().forEach { (a, b) -> assertEquals(a.end, b.start, 0.0) }
                assertEquals(35.0 + delta, pictureAppend(preview, listOf("next")).getDouble("start"), 0.0)
            }
        }
    }

    @Test fun replacementUsesTheRemainingSourceAtItsPlaybackSpeed() {
        for (count in listOf(1, 7)) {
            val length = if (count == 1) 8.0 else 5.0
            for (source in listOf(10.0, 20.0)) {
                val view = shots(count, length, ClipKind.Video, source)
                val shot = view.clips.first()
                val range = trimRange(view, shot, "end")
                assertTrue(range.ripple)
                assertEquals(source - length, range.high, 0.0)
                val short = shot.copy(duration = 2.0, speed = 2.0, sourceStart = 4.0)
                assertEquals((source - 4.0) / 2 - 2.0, trimRange(view, short, "end").high, 0.0)
            }
        }
        val single = shots(1, 8.0, ClipKind.Image, 5.0)
        assertTrue(trimRange(single, single.clips.single(), "end").high >= 2.0)
    }

    @Test fun onlyMainPictureTailsRipple() {
        val base = shots(2, 5.0, ClipKind.Image, 5.0)
        for (kind in listOf(ClipKind.Video, ClipKind.Image, ClipKind.Audio, ClipKind.Text)) {
            val others = base.clips.map { it.copy(id = "other-" + it.id, trackId = "other", kind = kind) }
            val view = base.copy(tracks = base.tracks + Track("other", true, false), clips = base.clips + others)
            val tail = trimRange(view, others.first(), "end")
            assertFalse(tail.ripple)
            assertEquals(0.0, tail.high, 0.0)
            assertFalse(trimRange(view, base.clips.last(), "start").ripple)
            assertEquals(others, ripplePreview(view.copy(linkage = false), base.clips.first(), 10.0).clips.takeLast(2))
        }
    }

    @Test fun linkedPreviewMatchesTheBottomTrackAndRespectsEachLanesAvailableSpace() {
        val base = shots(2, 5.0, ClipKind.Video, 20.0)
        val first = base.clips.first()
        val captions = listOf(
            first.copy(id = "a", trackId = "text", kind = ClipKind.Text, duration = 4.0),
            first.copy(id = "b", trackId = "text", kind = ClipKind.Text, start = 5.0),
        )
        val view = base.copy(tracks = base.tracks + Track("text", true, false), clips = base.clips + captions)
        assertEquals(7.0, ripplePreview(view, first, 7.0).clip("b")!!.start, 0.0)
        val shorter = ripplePreview(view, first, 3.0)
        assertEquals(3.0, shorter.clip("shot1")!!.start, 0.0)
        assertEquals(4.0, shorter.clip("b")!!.start, 0.0)
        val sample = view.copy(tracks = listOf(Track("sound", true, false)) + view.tracks)
        assertEquals(5.0, ripplePreview(sample, first, 7.0).clip("b")!!.start, 0.0)
    }

    @Test fun engineHandlesOverrideTheForwardSpeedEstimateAndSeekOnlyWhenTrimmedOut() {
        val view = shots(1, 5.0, ClipKind.Video, 7.0)
        val reversed = view.clips.first().copy(sourceStart = 2.0, tailRoom = 2.0, headRoom = 0.0)
        assertEquals(2.0, trimRange(view, reversed, "end").high, 0.0)
        assertEquals(0.0, trimRange(view, reversed.copy(sourceStart = 0.0, tailRoom = 0.0), "end").high, 0.0)
        val short = reversed.copy(duration = 3.0)
        assertEquals(0.0, trimmedPlayhead(reversed, short, 4.0)!!, 0.0)
        assertNull(trimmedPlayhead(reversed, short, 2.0))
        assertNull(trimmedPlayhead(reversed, short, 6.0))
    }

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

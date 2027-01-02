// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.api.Track
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptionEditsTest {
    private val first = Clip("a", "lane", "", "", ClipKind.Text, 0.0, 1.0, 0.0, 1.0, 1.0, JSONObject(), caption = true)
    private val title = first.copy(id = "title", caption = false)
    private val view = ProjectView("Demo", 720, 1280, 30, 1, false, false, emptyList(),
        listOf(Track("lane", true, false, JSONObject()), Track("other", true, false, JSONObject())),
        listOf(first, title, first.copy(id = "b"), first.copy(id = "c", trackId = "other")), null, "timeline")

    @Test fun toggleIsPerLaneAndTimelineAndNeverChangesTheProject() {
        val initial = EditorUi(view)
        val single = initial.withCaptionsLinked("lane", false)
        assertTrue(initial.captionsLinked("lane"))
        assertFalse(single.captionsLinked("lane"))
        assertTrue(single.captionsLinked("other"))
        assertTrue(single.copy(view = view.copy(timelineId = "second")).captionsLinked("lane"))
        assertEquals(initial, single.withCaptionsLinked("lane", true))
        assertEquals(initial, initial.withCaptionsLinked("missing", false))
    }

    @Test fun oneGestureChangesOnlyRequestedPropertiesOnRealCaptions() {
        val batch = view.captionTransform(first, true, true, 0.2, -0.1, 1.5, null).getJSONArray("commands")
        assertEquals(2, batch.length())
        assertTrue(batch.getJSONObject(0).getBoolean("all"))
        assertEquals("timeline", batch.getJSONObject(0).getString("timelineId"))
        val edit = batch.getJSONObject(1)
        assertEquals("setCaptionTransform", edit.getString("op"))
        assertEquals("lane", edit.getString("trackId"))
        assertEquals("a", edit.getString("clipId"))
        assertTrue(edit.getBoolean("all"))
        assertEquals(1.5, edit.getDouble("scale"), 0.0)
        assertFalse(edit.has("rotation") || edit.has("offsetY") || edit.has("opacity"))
        val single = view.captionTransform(first, false, true, 0.2, -0.1, null, 45.0).getJSONArray("commands")
        assertEquals(2, single.length())
        assertFalse(single.getJSONObject(0).getBoolean("all"))
        assertFalse(single.getJSONObject(1).getBoolean("all"))
        assertEquals("a", single.getJSONObject(1).getString("clipId"))
        assertFalse(single.getJSONObject(1).has("scale"))
    }

    @Test fun opacityHonoursTheScopeAndLeavesTitlesAlone() {
        val linked = view.opacityEdit(first, 0.4, true)
        assertEquals("setCaptionTransform", linked.getString("op"))
        assertTrue(linked.getBoolean("all"))
        assertEquals(0.4, linked.getDouble("opacity"), 0.0)
        assertFalse(linked.has("scale"))
        assertFalse(view.opacityEdit(first, 0.4, false).getBoolean("all"))
        assertEquals("updateClip", view.opacityEdit(title, 0.4, true).getString("op"))
        assertEquals(listOf("a", "b"), view.captionsOn("lane").map { it.id }.toList())
    }

    @Test fun pinchAndLiftingEitherFingerDoNotMoveOrSnapANearCentreCaption() {
        val frame = Size(1000f, 1000f)
        val drag = PlacementDrag(Offset(504f, 600f), 8f, 10f)
        val start = Placement(1.0, 0.004, 0.1, 0.0)
        val zoom = start.copy(scale = 1.2, rotation = 15.0)
        assertEquals(zoom, drag.update(zoom, Offset.Zero, frame))
        assertEquals(zoom, drag.update(zoom, Offset(1f, 0f), frame))
        assertEquals(false to false, drag.snapped)
        val pan = drag.update(zoom, Offset(25f, 0f), frame)
        assertEquals(0.03, pan.offsetX, 1e-6)
        assertEquals(pan, drag.update(pan, Offset.Zero, frame))
        assertEquals(0.0, drag.update(pan, Offset(-26f, 0f), frame).offsetX, 0.0)
    }

    @Test fun captionBackgroundAndShadowEachKeepTheirIndependentColourOrAlpha() {
        val finish = JSONObject("""{"hollow":true,"shadows":[{"color":"#0000ff55","angle":32},{"color":"#123456"}]}""")
        val custom = JSONObject().put("background", "#0000ff66").put("finish", finish)
        val defaults = JSONObject().put("background", "#00ff0077")
        val captions = view.copy(
            tracks = listOf(Track("lane", true, false, JSONObject().put("style", defaults))),
            clips = listOf(first, first.copy(id = "b", text = custom)),
        )
        val fields = JSONObject().put("background", "#ff000099").put("shadow", false)
            .put("finish", shadowFinish(null, "#ff000033", false))
        fun apply(vararg parts: PaintEdit): Pair<JSONObject, JSONObject> {
            val edits = captions.captionStyleEdits(first, CaptionStylePatch(fields, parts.toSet()))
            return edits.first().getJSONObject("look").getJSONObject("style") to
                edits[1].getJSONObject("patch").getJSONObject("text")
        }
        val (base, strength) = apply(PaintEdit.BackgroundAlpha, PaintEdit.ShadowAlpha)
        assertEquals("#00ff0099", base.getString("background"))
        assertEquals("#0000ff99", strength.getString("background"))
        val layers = strength.getJSONObject("finish").getJSONArray("shadows")
        assertEquals("#0000ff33", layers.getJSONObject(0).getString("color"))
        assertEquals(32, layers.getJSONObject(0).getInt("angle"))
        assertEquals("#123456", layers.getJSONObject(1).getString("color"))
        assertTrue(strength.getJSONObject("finish").getBoolean("hollow"))
        val (_, recoloured) = apply(PaintEdit.BackgroundRgb, PaintEdit.ShadowRgb)
        assertEquals("#ff000066", recoloured.getString("background"))
        assertEquals("#ff000055", recoloured.getJSONObject("finish").getJSONArray("shadows").getJSONObject(0).getString("color"))
        assertEquals("#0000ff55", finish.getJSONArray("shadows").getJSONObject(0).getString("color"))
        val (_, preset) = apply(PaintEdit.Preset)
        assertEquals("#ff000099", preset.getString("background"))
        assertEquals(1, preset.getJSONObject("finish").getJSONArray("shadows").length())
        assertTrue(preset.getJSONObject("finish").getBoolean("hollow"))
    }

    @Test fun queuedWordOrStyleEditsMergeWithTheLatestCaption() {
        val old = JSONObject("""{"content":"old","color":"#ffffff","fontSize":0.05,"fontWeight":500}""")
        val current = JSONObject("""{"content":"new","color":"#ff0000","fontSize":0.08,"fontWeight":900}""")
        val project = view.copy(clips = listOf(first.copy(text = current)), tracks = listOf(
            Track("lane", true, false, JSONObject().put("style", JSONObject()))))
        val draft = TextDraft("a", 0.0, "old", 0.05, "#ffffff", 500.0, original = old)
        for (preview in listOf(true, false)) {
            val command = draft.copy(content = "corrected").command(project, { null }, preview)
            assertEquals("updateClip", command.getString("op"))
            val saved = command.getJSONObject("patch").getJSONObject("text")
            assertEquals("corrected", saved.getString("content"))
            assertEquals("#ff0000", saved.getString("color"))
            assertEquals(900, saved.getInt("fontWeight"))
            assertEquals(0.08, saved.getDouble("fontSize"), 0.0)
        }
        val edit = draft.copy(size = 0.1).command(project, { null }).getJSONArray("commands")
        val lane = edit.getJSONObject(0).getJSONObject("look").getJSONObject("style")
        assertEquals(1, lane.length())
        assertEquals(0.1, lane.getDouble("fontSize"), 0.0)
        assertEquals("new", edit.getJSONObject(1).getJSONObject("patch").getJSONObject("text").getString("content"))
    }
}

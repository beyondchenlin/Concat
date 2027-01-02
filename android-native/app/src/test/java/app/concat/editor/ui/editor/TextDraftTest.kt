// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.api.Track
import app.concat.editor.quickcut.TextFace
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextDraftTest {
    private val original = JSONObject().put("content", "旧文字").put("tracking", 0.01)
    private val clip = Clip("title", "lane", "", "", ClipKind.Text, 1.0, 3.0, 0.0, 1.0, 1.0, original)
    private val view = ProjectView("Test", 1080, 1920, 30, 1, false, false, emptyList(), emptyList(), listOf(clip), null)
    private val draft = TextDraft("title", 1.5, "新文字", 0.06, "#ffd60a", 900.0,
        JSONObject().put("strokeWidth", 0.005).put("fontFamily", "BK Song"))
    private val font: (String) -> JSONObject = { JSONObject().put("op", "addFont").put("family", it) }

    @Test fun displayFontsUseDistinctFilesAndKeepTheirFamilyThroughPreviewAndSave() {
        val bundled = TextFace.entries.filter { it.file.isNotEmpty() }
        assertEquals(bundled.size, bundled.map { it.file.substringAfterLast('/') }.distinct().size)
        assertEquals(bundled.size, bundled.map { it.family }.distinct().size)
        for (face in bundled.filter { it.file.startsWith("fonts/") }) {
            assertTrue(face.fixedWeight)
            val text = draft.copy(extras = JSONObject().put("fontFamily", face.family), weight = face.weight)
            val save = text.command(view, font)
            assertTrue(save.similar(text.command(view, font, preview = true)))
            val operations = save.getJSONArray("commands")
            assertEquals(face.family, operations.getJSONObject(0).getString("family"))
            val style = operations.getJSONObject(1).getJSONObject("patch").getJSONObject("text")
            assertEquals(face.family, style.getString("fontFamily"))
            assertEquals(face.weight, style.getDouble("fontWeight"), 0.0)
        }
    }

    @Test fun styleDragUsesTheMonitorOnlyUntilReleaseAndNeverChangesTheEdit() {
        for (id in listOf("title", null)) {
            val exact = draft.copy(clipId = id)
            val moving = exact.copy(draggingStyle = true)
            val painted = moving.command(view, font, preview = true)
            assertFalse(painted.has("ratio"))
            if (id == null) assertTrue(painted.isNull("clipId")) else assertEquals(id, painted.getString("clipId"))
            assertTrue(painted.getJSONObject("command").similar(exact.command(view, font, preview = true)))
            assertTrue(moving.command(view, font).similar(exact.command(view, font)))
        }
    }

    @Test fun sizeDragOnlyScalesThePreviewAndAlwaysCommitsTheRequestedSize() {
        for (id in listOf("title", null)) {
            val resizing = draft.copy(clipId = id, size = 0.09, resizeFrom = 0.06)
            val gesture = resizing.command(view, font, preview = true)
            assertEquals(1.5, gesture.getDouble("ratio"), 0.00001)
            if (id == null) assertTrue(gesture.isNull("clipId")) else assertEquals(id, gesture.getString("clipId"))
            val original = draft.copy(clipId = id).command(view, font, preview = true)
            assertTrue(original.similar(gesture.getJSONObject("command")))
            val exact = resizing.copy(resizeFrom = null).command(view, font, preview = true)
            assertTrue(exact.similar(resizing.command(view, font)))
            assertFalse(exact.has("ratio"))
            assertFalse(exact.similar(original))
        }
    }

    @Test fun newAndExistingTitlesPreviewTheConfirmedCommandWithoutMutatingTheOriginal() {
        for (edit in listOf(draft, draft.copy(clipId = null))) {
            val preview = edit.command(view, font, preview = true)
            assertTrue(preview.similar(edit.command(view, font)))
            val operations = preview.getJSONArray("commands")
            assertEquals("BK Song", operations.getJSONObject(0).getString("family"))
            val change = operations.getJSONObject(1)
            val style = if (edit.clipId == null) {
                assertEquals(1.5, change.getDouble("start"), 0.0)
                change.getJSONObject("style")
            } else {
                change.getJSONObject("patch").getJSONObject("text").also {
                    assertEquals(0.01, it.getDouble("tracking"), 0.0)
                }
            }
            assertEquals("新文字", style.getString("content"))
            assertEquals(0.005, style.getDouble("strokeWidth"), 0.0)
        }
        assertEquals("旧文字", original.getString("content"))
        assertFalse(original.has("strokeWidth"))
    }

    @Test fun captionPreviewEditsOnlyOneCueAndConfirmationLinksTheLaneOnce() {
        val look = JSONObject().put("style", JSONObject().put("content", "").put("align", "right"))
        val captions = view.copy(clips = listOf(clip.copy(caption = true)), tracks = listOf(Track("lane", true, false, look)))
        val preview = draft.command(captions, { null }, preview = true)
        val saved = draft.command(captions, { null }).getJSONArray("commands")
        assertTrue(preview.similar(saved.getJSONObject(1)))
        assertTrue(preview.similar(draft.command(captions, { null }, linkCaptions = false)))
        assertEquals(2, saved.length())
        val lane = saved.getJSONObject(0)
        assertEquals("setCaptionLook", lane.getString("op"))
        assertTrue(lane.getBoolean("preservePositions"))
        val style = lane.getJSONObject("look").getJSONObject("style")
        assertEquals("", style.getString("content"))
        assertEquals("right", style.getString("align"))
        assertFalse(look.getJSONObject("style").has("strokeWidth"))
    }

    @Test fun linkedSizeKeepsLocalColoursAndCorrectingWordsDoesNotRestyleTheLane() {
        val base = JSONObject("""{"content":"","fontSize":0.06,"color":"#ffffff"}""")
        val look = JSONObject().put("style", base).put("offsetY", 0.28)
        fun cue(id: String, colour: String) = clip.copy(id = id, caption = true,
            text = JSONObject(base.toString()).put("content", id).put("color", colour))
        val other = cue("other", "#0000ff")
        other.text!!.put("words", JSONArray("""[{"from":0,"to":5,"start":0.1,"end":0.3}]"""))
        val captions = view.copy(
            clips = listOf(cue("title", "#ff0000"), other, cue("plain", "#ffffff"),
                cue("different", "#ffff00").copy(trackId = "second"), clip.copy(id = "ordinary")),
            tracks = listOf(Track("lane", true, false, look), Track("second", true, false, look)),
        )
        val correction = TextDraft("title", 1.0, "改字", 0.06, "#ff0000")
        val edit = correction.command(captions, { null })
        assertEquals("updateClip", edit.getString("op"))
        assertEquals("title", edit.getString("clipId"))
        val commands = correction.copy(size = 0.09).command(captions, { null }).getJSONArray("commands")
        assertEquals(3, commands.length())
        val lane = commands.getJSONObject(0).getJSONObject("look")
        assertEquals(0.28, lane.getDouble("offsetY"), 0.0)
        assertEquals(0.09, lane.getJSONObject("style").getDouble("fontSize"), 0.0)
        assertEquals("#ffffff", lane.getJSONObject("style").getString("color"))
        fun text(i: Int) = commands.getJSONObject(i).getJSONObject("patch").getJSONObject("text")
        assertEquals("other", commands.getJSONObject(1).getString("clipId"))
        assertEquals("#0000ff", text(1).getString("color"))
        assertEquals(0.09, text(1).getDouble("fontSize"), 0.0)
        assertEquals("other", text(1).getString("content"))
        assertTrue(text(1).getJSONArray("words").similar(other.text.getJSONArray("words")))
        assertEquals("#ff0000", text(2).getString("color"))
        assertEquals("改字", text(2).getString("content"))
        assertEquals(0.06, other.text.getDouble("fontSize"), 0.0)
        assertEquals(0.06, base.getDouble("fontSize"), 0.0)
    }

    @Test fun editsRealignTimedWordsAndStyledRangesInUnicodeScalars() {
        val before = "春🌸秋冬"
        val text = JSONObject().put("content", before)
            .put("words", JSONArray("""[{"from":2,"to":4,"start":0.1,"end":0.3}]"""))
            .put("runs", JSONArray("""[{"start":2,"end":4,"color":"#ff375f"}]"""))
        val project = view.copy(clips = listOf(clip.copy(text = text)))
        fun edited(content: String, preview: Boolean = false) = draft.copy(content = content)
            .command(project, { null }, preview).getJSONObject("patch").getJSONObject("text")
        assertTrue(edited(before).has("words"))
        for (preview in listOf(true, false)) {
            val wrapped = edited("春\n🌸\n秋冬", preview)
            assertFalse(wrapped.has("words"))
            val run = wrapped.getJSONArray("runs").getJSONObject(0)
            assertEquals(4, run.getInt("start"))
            assertEquals(6, run.getInt("end"))
            assertEquals("#ff375f", run.getString("color"))
            assertEquals(3, edited("夏$before", preview).getJSONArray("runs").getJSONObject(0).getInt("start"))
            assertEquals(0, edited("春🌸", preview).getJSONArray("runs").length())
        }
        assertEquals(2, text.getJSONArray("runs").getJSONObject(0).getInt("start"))
        assertTrue(text.has("words"))
    }

    @Test fun colourChangesPreserveOpacityIncludingZeroAndLowStrength() {
        for (alpha in 0..255) {
            val value = withAlpha("#ff375f", alpha / 255f)
            val recoloured = replaceRgb(value, "#ffd60a")
            assertEquals("#ffd60a", recoloured.take(7))
            assertEquals(alpha / 255f, colourAlpha(recoloured), 0f)
        }
        assertEquals("#ffffff", replaceRgb("", "#ffffff"))
    }

    @Test fun presetDetectionUsesActiveOutlineShadowAndBackground() {
        assertNull(TextPreset.matching(null))
        val style = JSONObject().put("color", "#FFD60AFF").put("strokeWidth", 0.005).put("strokeColor", "#000000")
        assertEquals(TextPreset.Yellow, TextPreset.matching(style))
        assertNull(TextPreset.matching(style.put("strokeWidth", 0.0)))
        style.put("color", "#ffffff").put("background", "#000000CC")
        assertEquals(TextPreset.BlackPlate, TextPreset.matching(style))
        style.put("background", "").put("finish", JSONObject("""{"shadows":[{"color":"#000000a5"}]}"""))
        assertEquals(TextPreset.SoftShadow, TextPreset.matching(style))
    }
}

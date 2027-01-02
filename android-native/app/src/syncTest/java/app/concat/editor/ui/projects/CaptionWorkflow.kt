// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import app.concat.editor.ConcatApplication
import app.concat.editor.api.CaptionSegment
import app.concat.editor.api.Clip
import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import app.concat.editor.profile.ProfileStartupResult
import app.concat.editor.ui.editor.EditorViewModel
import app.concat.editor.ui.editor.PaintEdit
import app.concat.editor.ui.editor.TextDraft
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Run with -e captionEdits true on the isolated sync test build. Use the
 * recognition placement path without depending on an installed ASR model. */
internal suspend fun checkCaptionEdits(app: ConcatApplication) = withTimeout(90000) {
    app.prepareNative()
    check(app.prepareProfileStartup() is ProfileStartupResult.Ready)
    val api = app.api
    val path = api.createProject(app.projectsDir.path, "Captions-" + System.currentTimeMillis(), 720, 1280, 30)
    val bytes = 4 * 16000 * 2
    val wav = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
        .putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(bytes)
    val source = File(path, "silence.wav").apply { writeBytes(wav.array()) }
    val media = checkNotNull(api.import(path, source.path).createdId)
    val lane = checkNotNull(api.apply(path, Commands.addTrack(true)).createdId)
    val audio = checkNotNull(api.apply(path, Commands.addClip(media, lane, 0.0, false)).createdId)
    val title = checkNotNull(api.apply(path, Commands.addTextClip(0.0,
        Commands.textStyle("普通标题", 0.05, "#ffffff"), 4.0)).createdId)
    val placed = api.captionsPlace(path, audio, listOf(
        CaptionSegment(0.0, 1.8, "第一句"), CaptionSegment(2.0, 3.8, "第二句"),
    ), "bottom", "medium", autoLayout = true)
    val cues = placed.clips.filter { it.caption }.sortedBy { it.start }
    check(cues.size == 2)
    val (a, b) = cues
    fun ProjectView.cue(id: String) = checkNotNull(clip(id))
    fun Clip.colour() = text!!.getString("color").take(7).lowercase()
    fun Clip.size() = text!!.getDouble("fontSize")
    fun Clip.draft() = TextDraft(id, start, text!!.getString("content"), size(), text!!.getString("color"), original = text)
    suspend fun keyValues(): Map<String, Double> {
        val raw = api.request(JSONObject().put("method", "project.get").put("path", path)) as JSONObject
        val clips = raw.getJSONObject("project").getJSONArray("timelines").getJSONObject(0).getJSONArray("clips")
        val keys = (0 until clips.length()).map { clips.getJSONObject(it) }
            .single { it.getString("id") == a.id }.getJSONArray("keys")
        return (0 until keys.length()).map { keys.getJSONObject(it) }.associate {
            it.getString("property") to it.getDouble("value")
        }
    }
    api.close(path, true)
    withContext(Dispatchers.Main) {
        val editor = EditorViewModel(app, path)
        editor.ui.first { it.previewReady || it.previewFailed }
        suspend fun edit(action: () -> Unit): ProjectView {
            val before = editor.ui.value.view
            action()
            val result = editor.ui.first { !it.busy && (it.view !== before || it.message != null) }
            check(result.message == null) { result.message.orEmpty() }
            return checkNotNull(result.view)
        }
        editor.select(a.id)
        editor.setCaptionsLinked(a.trackId, false)
        val red = edit { editor.saveText(a.draft().copy(colour = "#ff0000",
            extras = JSONObject().put("background", "#ff000066"))) }
        check(red.cue(a.id).colour() == "#ff0000" && red.cue(b.id).colour() == b.colour())
        editor.scrubTo(0.5)
        edit { editor.toggleKeyframe() }
        val moved = edit { editor.setTransform(a.id, 1.2, 0.1, 0.2, 15.0) }
        check(keyValues()["scale"] == 1.2)
        check(moved.cue(b.id).scale == b.scale && moved.cue(b.id).offsetY == b.offsetY)
        editor.select(b.id)
        check(!editor.ui.value.captionsLinked(b.trackId))
        val blue = edit { editor.saveText(b.draft().copy(extras = JSONObject().put("background", "#0000ff77"))) }
        editor.setCaptionsLinked(b.trackId, true)
        val translucent = edit { editor.saveText(blue.cue(b.id).draft().copy(
            extras = JSONObject().put("background", "#0000ff99"), paintEdits = setOf(PaintEdit.BackgroundAlpha))) }
        check(translucent.cue(a.id).text!!.getString("background").lowercase() == "#ff000099")
        check(translucent.cue(b.id).text!!.getString("background").lowercase() == "#0000ff99")
        val resized = edit { editor.saveText(b.draft().copy(size = 0.08)) }
        check(resized.cue(a.id).colour() == "#ff0000" && resized.cue(b.id).colour() == b.colour())
        check(resized.cue(a.id).size() == 0.08 && resized.cue(b.id).size() == 0.08)
        check(resized.cue(a.id).offsetY == 0.2 && resized.cue(b.id).offsetY == b.offsetY)
        // An older panel still open while the previous size edit completed.
        val corrected = edit { editor.saveText(b.draft().copy(content = "改字")) }
        check(corrected.cue(a.id).draft().content == "第一句" && corrected.cue(a.id).colour() == "#ff0000")
        check(corrected.cue(b.id).size() == 0.08)
        val linked = edit { editor.setTransform(b.id, 1.1, 0.05, 0.15, 10.0) }
        check(linked.clips.filter { it.caption }.all { it.scale == 1.1 && it.rotation == 10.0 && it.offsetY == 0.15 })
        val keys = keyValues()
        check(keys["scale"] == 1.1 && keys["rotation"] == 10.0)
        val undone = edit { editor.undo() }
        check(undone.cue(a.id).scale == 1.2 && undone.cue(b.id).scale == b.scale)
        check(keyValues()["rotation"] == 15.0)
        val faded = edit { editor.setOpacity(0.5, true) }
        check(faded.cue(a.id).opacity == 0.5 && faded.cue(b.id).opacity == 0.5)
        val done = CompletableDeferred<Unit>()
        editor.close { done.complete(Unit) }
        done.await()
    }
    val saved = api.open(path)
    check(keyValues()["opacity"] == 0.5)
    check(saved.cue(a.id).text!!.getString("background").lowercase() == "#ff000099")
    check(saved.cue(a.id).colour() == "#ff0000" && saved.cue(b.id).draft().content == "改字")
    check(saved.cue(a.id).size() == 0.08 && saved.cue(b.id).size() == 0.08)
    check(saved.cue(title).size() == 0.05 && saved.cue(title).opacity == 1.0)
    check(cues.all { saved.cue(it.id).start == it.start && saved.cue(it.id).duration == it.duration })
    api.close(path, false)
    Unit
}

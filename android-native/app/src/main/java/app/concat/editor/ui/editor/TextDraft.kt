// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Keep the insertion time fixed while the panel is open. */
internal data class TextDraft(
    val clipId: String?,
    val start: Double,
    val content: String,
    val size: Double,
    val colour: String,
    val weight: Double? = null,
    val extras: JSONObject = JSONObject(),
    /** Cached size to draw at while the finger is moving. Never persisted. */
    val resizeFrom: Double? = null,
    /** Only repaint the edited title at monitor size during a style gesture. */
    val draggingStyle: Boolean = false,
) {
    fun command(view: ProjectView, fontCommand: (String) -> JSONObject?, preview: Boolean = false): JSONObject {
        val clip = clipId?.let { requireNotNull(view.clip(it)) }
        fun styled(words: String, base: JSONObject?) =
            Commands.textStyle(words, size, colour, base, weight).apply {
                extras.keys().forEach { put(it, extras.get(it)) }
            }

        val reference = resizeFrom?.takeIf { preview && it in 0.005..1.0 && it != size }
        val style = styled(content, clip?.text)
        if (reference != null) style.put("fontSize", reference)
        val previous = clip?.text?.optString("content")
        if (previous != null && content != previous) {
            // Omit stale time ranges so the engine realigns unchanged spoken words.
            style.remove("words")
            style.optJSONArray("runs")?.takeIf { it.length() > 0 }?.let {
                style.put("runs", moveTextRuns(previous, content, it))
            }
        }
        val commands = mutableListOf<JSONObject>()
        fontCommand(style.optString("fontFamily"))?.let { commands.add(it) }
        if (clip == null) {
            commands.add(Commands.addTextClip(start, style))
        } else {
            commands.add(Commands.updateClip(clip.id, JSONObject().put("text", style)))
            // While dragging only repaint the active cue. Link the whole
            // caption lane once, in the same undo step as the confirmed words.
            if (clip.caption && !preview) {
                view.tracks.firstOrNull { it.id == clip.trackId }?.captions?.let { captions ->
                    val look = JSONObject(captions.toString()).put("style", styled("", captions.optJSONObject("style")))
                    commands.add(Commands.setCaptionLook(clip.trackId, look, preservePositions = true))
                }
            }
        }
        val edit = commands.singleOrNull() ?: Commands.batch(commands)
        if (reference == null && !(preview && draggingStyle)) return edit
        return JSONObject().put("command", edit).put("clipId", clipId).apply {
            if (reference != null) put("ratio", size / reference)
        }
    }
}

/** The engine counts Unicode scalars, not UTF-16 code units. Move the untouched
 * suffix after an insertion/deletion and clip runs crossing the edited range. */
private fun moveTextRuns(before: String, after: String, runs: JSONArray): JSONArray {
    val old = before.codePoints().toArray()
    val new = after.codePoints().toArray()
    val common = minOf(old.size, new.size)
    var prefix = 0
    while (prefix < common && old[prefix] == new[prefix]) prefix++
    var suffix = 0
    while (suffix < common - prefix && old[old.lastIndex - suffix] == new[new.lastIndex - suffix]) suffix++
    val oldEnd = old.size - suffix
    val newEnd = new.size - suffix
    // Auto-wrap may insert more than one line break in a single edit.
    val positions = new.indices.filterNot { Character.isWhitespace(new[it]) }
    val dense = old.indices.filterNot { Character.isWhitespace(old[it]) }
    val respaced = positions.size == dense.size && positions.indices.all { new[positions[it]] == old[dense[it]] }
    val result = JSONArray()
    for (i in 0 until runs.length()) {
        val run = runs.getJSONObject(i)
        val from = run.getInt("start")
        val to = run.getInt("end")
        val start: Int
        val end: Int
        if (respaced) {
            val first = dense.indexOfFirst { it >= from }
            val last = dense.indexOfLast { it < to }
            if (first < 0 || last < first) continue
            start = positions[first]
            end = positions[last] + 1
        } else {
            start = if (from >= oldEnd) from + newEnd - oldEnd else minOf(from, newEnd)
            end = if (to <= prefix) to else if (to >= oldEnd) to + newEnd - oldEnd else minOf(to, newEnd)
        }
        if (start in 0 until end && end <= new.size) result.put(run.put("start", start).put("end", end))
    }
    return result
}

/** Each bundled Chinese face is a static font, with its own family name. */
internal enum class TextFace(val label: String, val family: String, val file: String, val weight: Double) {
    Regular("默认", "Noto Sans CJK SC", "", 400.0),
    Bold("粗黑", "BK Bold", "bold.otf", 700.0),
    Heavy("特粗黑", "BK Heavy", "black.otf", 900.0),
    Song("宋体", "BK Song", "song.otf", 700.0),
    Kai("楷体", "BK Kai", "kai.ttf", 400.0);

    val fixedWeight get() = this == Song || this == Kai
}

internal fun colourAlpha(hex: String): Float =
    if (hex.length == 9) (hex.takeLast(2).toIntOrNull(16) ?: 255) / 255f else 1f

internal fun withAlpha(hex: String, alpha: Float): String =
    hex.take(7) + (alpha.coerceIn(0f, 1f) * 255).roundToInt().toString(16).padStart(2, '0')

internal fun replaceRgb(previous: String, rgb: String): String =
    rgb.take(7) + if (previous.length == 9) previous.takeLast(2) else ""

internal enum class TextPreset(
    val title: String,
    val colour: String = "#ffffff",
    val stroke: String? = null,
    val background: String = "",
    val shadow: Boolean = false,
) {
    White("白字黑边", stroke = "#000000"),
    Yellow("黄字黑边", "#ffd60a", stroke = "#000000"),
    Red("红字白边", "#ff375f", stroke = "#ffffff"),
    SoftShadow("轻阴影", shadow = true),
    BlackPlate("黑底白字", background = "#000000cc"),
    WhitePlate("白底黑字", "#000000", background = "#ffffff"),
    YellowLabel("黄色标签", "#000000", background = "#ffd60a"),
    RedLabel("红色标签", background = "#ed3042");

    companion object {
        fun matching(style: JSONObject?): TextPreset? {
            if (style == null) return null
            val outline = style.optString("strokeColor", "#000000").takeIf { style.optDouble("strokeWidth", 0.0) > 0 }
            val shade = style.optJSONObject("finish")?.optJSONArray("shadows")?.optJSONObject(0)?.optString("color")
            val shadow = shade?.let { colourAlpha(it) > 0f } ?: style.optBoolean("shadow")
            return entries.find {
                it.colour.equals(style.optString("color").take(7), true) &&
                    it.stroke.equals(outline?.take(7), true) && it.shadow == shadow &&
                    it.background.take(7).equals(style.optString("background").take(7), true)
            }
        }
    }
}

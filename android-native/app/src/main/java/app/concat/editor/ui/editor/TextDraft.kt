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
    val duration: Double? = null,
    val offsetY: Double? = null,
    /** Immutable view when editing started. Queued saves can change the current view. */
    val original: JSONObject? = null,
    val paintEdits: Set<PaintEdit> = emptySet(),
) {
    private fun changesSince(base: JSONObject?): CaptionStylePatch {
        val fields = JSONObject()
        extras.keys().forEach { fields.put(it, extras.get(it)) }
        if (size != base?.optDouble("fontSize", 0.07)) fields.put("fontSize", size)
        if (colour != base?.optString("color", "#ffffff")) fields.put("color", colour)
        if (weight != null && (fields.has("fontFamily") || weight != base?.optDouble("fontWeight", 700.0))) {
            fields.put("fontWeight", weight)
        }
        return CaptionStylePatch(fields, paintEdits)
    }

    fun command(
        view: ProjectView, fontCommand: (String) -> JSONObject?, preview: Boolean = false, linkCaptions: Boolean = true,
    ): JSONObject {
        val clip = clipId?.let { requireNotNull(view.clip(it)) }
        val previous = clip?.text?.optString("content")
        val words = if (previous != null && content == original?.optString("content")) previous else content
        val patch = if (clip?.caption == true) changesSince(original ?: clip.text) else null
        val style = if (patch != null) {
            JSONObject(clip?.text?.toString() ?: "{}").put("content", words).also(patch::applyTo)
        } else {
            Commands.textStyle(words, size, colour, clip?.text, weight).apply {
                extras.keys().forEach { put(it, extras.get(it)) }
            }
        }

        val reference = resizeFrom?.takeIf { preview && it in 0.005..1.0 && it != size }
        if (reference != null) style.put("fontSize", reference)
        if (previous != null && words != previous) {
            // Omit stale time ranges so the engine realigns unchanged spoken words.
            style.remove("words")
            style.optJSONArray("runs")?.takeIf { it.length() > 0 }?.let {
                style.put("runs", moveTextRuns(previous, words, it))
            }
        }
        val commands = mutableListOf<JSONObject>()
        fontCommand(style.optString("fontFamily"))?.let { commands.add(it) }
        if (clip == null) {
            commands.add(Commands.addTextClip(start, style, duration).apply {
                offsetY?.let { put("offsetY", it) }
            })
        } else {
            // Preview and word-only corrections never restyle a lane. Explicit
            // preset fields apply together, even when one already matches.
            if (linkCaptions && !preview && patch != null && !patch.isEmpty) {
                commands.addAll(view.captionStyleEdits(clip, patch))
            }
            // Apply the selected cue last so its words, runs and any local
            // attributes survive the native lane-wide restyle.
            commands.add(Commands.updateClip(clip.id, JSONObject().put("text", style)))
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

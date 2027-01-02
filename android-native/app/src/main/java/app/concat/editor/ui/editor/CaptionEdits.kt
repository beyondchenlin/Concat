// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.Clip
import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import app.concat.editor.api.Track
import org.json.JSONArray
import org.json.JSONObject

internal fun ProjectView.captionLane(clip: Clip): Track? =
    if (clip.caption) tracks.firstOrNull { it.id == clip.trackId && it.captions != null } else null

// Ordinary titles can share a caption lane. Count and edit only real captions.
internal fun ProjectView.captionsOn(trackId: String) =
    clips.asSequence().filter { it.trackId == trackId && it.caption }

private fun List<JSONObject>.oneEdit() = singleOrNull() ?: Commands.batch(this)

internal fun ProjectView.opacityEdit(clip: Clip, opacity: Double, linked: Boolean): JSONObject {
    val value = opacity.coerceIn(0.0, 1.0)
    return if (captionLane(clip) != null) {
        Commands.setCaptionTransform(timelineId, clip.trackId, clip.id, linked, opacity = value)
    } else Commands.updateClip(clip.id, JSONObject().put("opacity", value))
}

internal fun ProjectView.captionTransform(
    clip: Clip, linked: Boolean, moved: Boolean, x: Double, y: Double, scale: Double?, rotation: Double?,
): JSONObject = buildList {
    if (moved) add(Commands.setCaptionPosition(timelineId, clip.trackId, clip.id, linked, x, y))
    if (scale != null || rotation != null) {
        add(Commands.setCaptionTransform(timelineId, clip.trackId, clip.id, linked, scale, rotation))
    }
}.oneEdit()

// The engine stores RGB and alpha together, and all text effects in one finish.
// Keep the UI's intent until we have the actual destination colour and layers.
internal enum class PaintEdit { BackgroundRgb, BackgroundAlpha, ShadowRgb, ShadowAlpha, Preset }

internal fun shadowFinish(finish: JSONObject?, colour: String, reset: Boolean): JSONObject {
    val updated = JSONObject(finish?.toString() ?: "{}")
    val layers = if (reset) JSONArray() else updated.optJSONArray("shadows") ?: JSONArray()
    val layer = layers.optJSONObject(0)
        ?: JSONObject().put("angle", 54).put("distance", 0.086).put("blur", 0.08)
    if (!reset || colourAlpha(colour) > 0f) layers.put(0, layer.put("color", colour))
    return updated.put("shadows", layers)
}

internal class CaptionStylePatch(private val fields: JSONObject, private val paint: Set<PaintEdit>) {
    private val preset = PaintEdit.Preset in paint
    val isEmpty get() = fields.length() == 0

    fun applyTo(target: JSONObject) {
        for (key in fields.keys()) {
            val value = fields.get(key)
            when {
                key == "background" && !preset && value is String && value.isNotEmpty() -> {
                    val old = target.optString(key)
                    val rgb = PaintEdit.BackgroundRgb in paint
                    val alpha = PaintEdit.BackgroundAlpha in paint
                    when {
                        rgb && !alpha -> target.put(key, replaceRgb(old, value))
                        alpha && !rgb -> if (old.isNotEmpty()) target.put(key, withAlpha(old, colourAlpha(value)))
                        else -> target.put(key, value)
                    }
                }
                key == "finish" && (preset || PaintEdit.ShadowRgb in paint || PaintEdit.ShadowAlpha in paint) -> {
                    val finish = target.optJSONObject(key)
                    val old = finish?.optJSONArray("shadows")?.optJSONObject(0)?.optString("color")
                        ?: if (target.optBoolean("shadow")) "#00000099" else "#00000000"
                    val shade = fields.getJSONObject(key).optJSONArray("shadows")?.optJSONObject(0)
                        ?.optString("color") ?: "#00000000"
                    val rgb = if (preset || PaintEdit.ShadowRgb in paint) shade else old
                    val alpha = if (preset || PaintEdit.ShadowAlpha in paint) colourAlpha(shade)
                        else colourAlpha(old).takeIf { it > 0f } ?: 0.6f
                    target.put(key, shadowFinish(finish, withAlpha(rgb, alpha), preset))
                }
                !preset && (key == "color" || key == "strokeColor") ->
                    target.put(key, replaceRgb(target.optString(key), fields.getString(key)))
                key != "shadow" -> target.put(key, value)
            }
        }
        // Read the old plain shadow before switching to explicit layers.
        if (fields.has("shadow")) target.put("shadow", fields.get("shadow"))
    }
}

// setCaptionLook updates the default for new cues and replaces the entire
// style of every existing cue. Reapply only the exceptions in the same batch.
internal fun ProjectView.captionStyleEdits(
    selected: Clip, patch: CaptionStylePatch,
): List<JSONObject> {
    val captions = captionLane(selected)?.captions ?: return emptyList()
    // Compare the original wire values. A JSON round trip on Android can
    // change 1.0 into 1 and falsely flag the whole lane as customized.
    val base = captions.getJSONObject("style")
    val look = JSONObject(captions.toString())
    patch.applyTo(look.getJSONObject("style"))
    // Even a touched field may contain independent sub-properties.
    val ignored = setOf("content", "runs", "words")
    val shared = base.keys().asSequence().filterNot { it in ignored }.toList()
    return buildList {
        add(Commands.setCaptionLook(selected.trackId, look, preservePositions = true))
        for (cue in captionsOn(selected.trackId)) {
            if (cue.id == selected.id) continue
            val before = cue.text ?: continue
            val custom = shared.any { before.opt(it)?.toString() != base.opt(it)?.toString() } ||
                before.keys().asSequence().any { it !in ignored && !base.has(it) }
            if (custom) {
                val updated = JSONObject(before.toString()).also(patch::applyTo)
                add(Commands.updateClip(cue.id, JSONObject().put("text", updated)))
            }
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import org.json.JSONObject

/** detachAudio picks the first free lane bottom-up, even a muted picture or
 * caption lane. Reserve an audible bottom lane in the same undo step when
 * needed. Check the live document first: a refused detach is a native no-op
 * and must not leave behind a lane or unmute an already detached picture. */
internal fun detachAudioEdit(view: ProjectView, video: Clip, document: JSONObject): JSONObject {
    val items = document.getJSONObject("items")
    val item = items.getJSONObject(video.id)
    val cut = item.getJSONObject("content").getJSONObject("media")
    require(video.kind == ClipKind.Video && cut.getString("media") == video.mediaId &&
        cut.optString("take", "whole") == "whole") { "视频已变化，请重新选择" }
    val media = document.getJSONObject("media").getJSONObject(video.mediaId)
    require(media.optString("kind", "video") == "video" && media.optBoolean("has_sound")) { "这段视频没有原声" }
    val occupied = mutableSetOf<String>()
    val start = item.getLong("start")
    val end = start + item.getLong("len")
    for (id in items.keys()) {
        val other = items.getJSONObject(id)
        require(other.optJSONObject("link")?.optString("to") != video.id) { "已分离音频，请直接编辑音频轨" }
        val at = other.getLong("start")
        if (at < end && at + other.getLong("len") > start) occupied.add(other.getString("lane"))
    }
    val next = view.tracks.firstOrNull { it.id !in occupied }
    val edits = buildList {
        if (next == null || next.muted || next.captions != null ||
            view.clips.any { it.trackId == next.id && it.kind != ClipKind.Audio }) {
            add(Commands.addTrack(bottom = true))
        }
        if (item.optJSONObject("sound")?.optBoolean("muted") == true) {
            add(Commands.updateClip(video.id, JSONObject().put("muted", false)))
        }
        add(Commands.detachAudio(video.id))
    }
    return edits.singleOrNull() ?: Commands.batch(edits)
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.ui.material.Shot
import kotlin.math.abs

internal fun Clip.sameShotSource(other: Clip) =
    kind == ClipKind.Video && other.kind == kind && id == other.id && trackId == other.trackId &&
        mediaId == other.mediaId && start == other.start && duration == other.duration &&
        sourceStart == other.sourceStart && speed == other.speed

// The detector reports source milliseconds. SplitClips takes absolute timeline seconds.
// Leave both sides longer than the native split margin, including after a speed change.
internal fun Clip.shotTimes(shots: List<Shot>, reverse: Boolean = false): List<Double> {
    require(kind == ClipKind.Video && speed.isFinite() && speed > 0) { "请先恢复正向匀速播放" }
    val points = mutableListOf<Double>()
    val changes = shots.drop(1)
    for (shot in if (reverse) changes.asReversed() else changes) {
        val offset = (shot.start / 1000.0 - sourceStart) / speed
        val at = if (reverse) end - offset else start + offset
        if (at - (points.lastOrNull() ?: start) > 1.0 / 60 + 1e-8 && end - at > 1.0 / 60 + 1e-8)
            points.add(at)
    }
    return points
}

internal fun ProjectView.matchesShots(clip: Clip, points: List<Double>): Boolean {
    val parts = clips.filter {
        it.trackId == clip.trackId && it.mediaId == clip.mediaId && it.kind == ClipKind.Video &&
            it.start >= clip.start - 1e-6 && it.end <= clip.end + 1e-6
    }.sortedBy { it.start }
    val edges = listOf(clip.start) + points + clip.end
    return parts.size == edges.size - 1 && parts.firstOrNull()?.id == clip.id &&
        parts.indices.all { i -> abs(parts[i].start - edges[i]) < 1e-6 && abs(parts[i].end - edges[i+1]) < 1e-6 }
}

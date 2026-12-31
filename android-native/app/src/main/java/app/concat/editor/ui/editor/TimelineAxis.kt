// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

// Leave the centre of each shot available for selection in the overview.
internal fun roomForCut(left: Float, right: Float, density: Float) =
    minOf(left, right) >= 48f * density

internal fun trimHandleWidth(width: Float, density: Float) =
    (width * 0.2f).coerceIn(4f * density, 14f * density)

/** Drawing, scrubbing, selection and trim handles all use this same transform. */
internal class TimelineAxis(
    private val width: Float,
    density: Float,
    mainHeight: Float,
    private val duration: Double,
) {
    // 4dp edge, 30dp mute, 10dp gap, cover, 16dp gap. On the right
    // keep 16dp of air before the 40dp button and 4dp after it.
    private val left = mainHeight + 60f * density
    private val room = (width - left - 60f * density).coerceAtLeast(1f)
    val fit = if (duration > 0.0) (room / duration).toFloat().coerceAtMost(600f * density)
        else 64f * density

    fun scale(requested: Float) = requested.coerceAtLeast(fit)

    fun head(position: Double, scale: Float): Float {
        val first = left + (position * scale).toFloat()
        val last = left + room - ((duration - position) * scale).toFloat()
        return if (scale == fit) first else (width / 2f).coerceIn(last.coerceAtMost(first), first)
    }
}

internal fun fitTimelineRows(rows: List<Pair<Int, Float>>, main: Int, space: Float, density: Float): List<Pair<Int, Float>> {
    val natural = rows.sumOf { it.second.toDouble() }.toFloat()
    if (natural <= space) return rows
    fun minimum(i: Int) = (if (i == main) 42f else 24f) * density
    val floor = rows.sumOf { minimum(it.first).toDouble() }.toFloat()
    val share = ((space - floor) / (natural - floor).coerceAtLeast(1f)).coerceIn(0f, 1f)
    return rows.map { (i, height) -> i to (minimum(i) + (height - minimum(i)) * share) }
}

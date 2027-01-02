// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import app.concat.editor.api.CaptionSegment
import app.concat.editor.settings.SubtitleRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

// Same UTF-16 indices as the editor. Local planning uses the renderer's
// dictionary and numeric constraints, not a second word list on Android.
internal data class LinePlan(
    val cuts: List<Int> = emptyList(), val forbidden: Set<Int> = emptySet(), val reserved: Boolean = false,
)

internal data class Boundary(
    val first: Int, val across: Boolean, val left: String, val right: String, val at: Int,
)

private fun Char.han() = this in '一'..'鿿' || this in '\u3400'..'\u4dbf'
private fun String.counted() = codePoints().filter {
    !Character.isWhitespace(it) && !Character.isSpaceChar(it)
}.count().toInt()

private fun List<CaptionSegment>.connected(i: Int) =
    i > 0 && this[i].start - this[i - 1].end in 0.0..0.120000001

private suspend fun linePlans(request: suspend (JSONObject) -> Any, input: List<CaptionSegment>, cap: Int): List<LinePlan> {
    val cues = JSONArray()
    input.forEachIndexed { i, cue ->
        cues.put(JSONArray().put(cue.text).put(cue.originalText ?: cue.text).put(input.connected(i)))
    }
    val raw = request(JSONObject().put("method", "captions.linePlan").put("cues", cues).put("cap", cap)) as JSONArray
    require(raw.length() == input.size)
    fun JSONArray.ints() = List(length()) { getInt(it) }
    return List(raw.length()) { i ->
        val row = raw.getJSONArray(i)
        LinePlan(row.getJSONArray(0).ints(), row.getJSONArray(1).ints().toSet(), row.getBoolean(2))
    }
}

internal fun captionBoundaries(
    input: List<CaptionSegment>, rules: SubtitleRules, layout: List<LinePlan>,
): List<Boundary> {
    val plans = mutableListOf<Boundary>()
    fun add(i: Int, across: Boolean, left: String, right: String) {
        // A dictionary can incorrectly mark a compound as two words.
        // Check every Chinese break, even a dictionary-approved one.
        val a = left.takeLast(6).takeLastWhile { it.han() }
        val b = right.take(6).takeWhile { it.han() }
        if (a.isNotEmpty() && b.isNotEmpty()) plans.add(Boundary(i, across, a, b, left.length))
    }
    val eligible = input.mapIndexed { i, cue ->
        val text = cue.text
        !layout[i].reserved && text.isNotBlank() && text.length <= 512 &&
            text.none { it == '\n' || it == '\r' } && !rules.matches(text)
    }
    for ((i, cue) in input.withIndex()) {
        if (!eligible[i]) continue
        val next = input.getOrNull(i + 1)
        if (next != null && eligible[i + 1] && input.connected(i + 1) &&
            (cue.originalText ?: cue.text).trimEnd().lastOrNull()?.han() == true &&
            (next.originalText ?: next.text).trimStart().firstOrNull()?.han() == true) {
            add(i, true, cue.text, next.text)
        }
        for (at in layout[i].cuts) {
            if (at in 1 until cue.text.length && at !in layout[i].forbidden) {
                add(i, false, cue.text.substring(0, at), cue.text.substring(at))
            }
        }
    }
    return plans
}

internal fun applyBoundaryChoices(
    input: List<CaptionSegment>, plans: List<Boundary>, offsets: List<Int>, cap: Int,
    layout: List<LinePlan>, rules: SubtitleRules,
): List<CaptionSegment> {
    if (plans.size != offsets.size || offsets.any { it !in -2..2 } || layout.size != input.size) return input
    val output = input.toMutableList()
    val changed = mutableSetOf<Int>()
    val local = mutableMapOf<Int, MutableMap<Int, Int>>()
    for ((plan, shift) in plans.zip(offsets)) {
        val i = plan.first
        if (shift == 0 || i in changed || (plan.across && i + 1 in changed)) continue
        val a = input[i]
        val b = if (plan.across) input[i + 1] else a
        val joined = if (plan.across) a.text + b.text else a.text
        val old = plan.at
        if (old !in 1 until joined.length || !joined.substring(0, old).endsWith(plan.left) ||
            !joined.substring(old).startsWith(plan.right) || shift !in -plan.left.length..plan.right.length) continue
        val at = old + shift
        if (at !in 1 until joined.length || !joined[at - 1].han() || !joined[at].han()) continue
        if (!plan.across) {
            if (old in layout[i].cuts && at !in layout[i].forbidden) {
                local.getOrPut(i) { mutableMapOf() }[old] = at
            }
            continue
        }
        if (old != a.text.length || !input.connected(i + 1) || layout[i].reserved || layout[i + 1].reserved ||
            (shift < 0 && at in layout[i].forbidden) || (shift > 0 && shift in layout[i + 1].forbidden)) continue
        val left = joined.substring(0, at)
        val right = joined.substring(at)
        if (left.counted() !in 2..cap * 4 || right.counted() !in 2..cap * 4) continue
        // Never manufacture a new literal replacement through a transfer.
        if (rules.matches(left) || rules.matches(right)) continue
        output[i] = a.copy(text = left)
        output[i + 1] = b.copy(text = right)
        changed.add(i)
        changed.add(i + 1)
    }
    // Evaluate all suggested breaks against the same original string. No
    // shifting indices, crossing cuts, empty lines, or partial invalid edits.
    for ((i, changes) in local) {
        if (i in changed || layout[i].reserved || layout[i].cuts.size !in 1..3) continue
        val text = input[i].text
        val cuts = listOf(0) + layout[i].cuts.map { changes[it] ?: it } + text.length
        if (cuts.zipWithNext().any { (a, b) -> a >= b || a < 0 || b > text.length }) continue
        val rows = cuts.zipWithNext { a, b -> text.substring(a, b) }
        val counts = rows.map { it.counted() }
        if (counts.min() < 2 || counts.max() > cap || counts.max() - counts.min() > 4) continue
        output[i] = input[i].copy(text = rows.joinToString("\n"))
    }
    return output
}

// An unavailable model is a normal offline path. Do not send even the
// local planning payload until the active connection has a credential.
internal suspend fun automaticCaptionReview(
    enabled: Boolean, request: suspend (JSONObject) -> Any, input: List<CaptionSegment>,
    cap: Int, rules: () -> SubtitleRules, onReady: () -> Unit = {},
): Pair<List<CaptionSegment>, String?> {
    val unchanged = input to null
    if (!enabled || input.none { it.text.isNotBlank() }) return unchanged
    return try {
        currentCoroutineContext().ensureActive()
        if (request(JSONObject().put("method", "captions.modelReady")) != true) return unchanged
        currentCoroutineContext().ensureActive()
        onReady()
        val reviewed = withContext(Dispatchers.IO) { refineCaptionDraft(request, input, cap, rules()) }
        if (reviewed.first == input) unchanged else reviewed
    } catch (_: Exception) {
        // A timed-out child request can be skipped. A cancelled recognition
        // job must not publish anything or start another batch.
        currentCoroutineContext().ensureActive()
        unchanged
    }
}

internal suspend fun refineCaptionDraft(
    request: suspend (JSONObject) -> Any, input: List<CaptionSegment>, cap: Int, rules: SubtitleRules,
): Pair<List<CaptionSegment>, String> {
    val layout = try {
        linePlans(request, input, cap)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        return input to "断点检查不可用，已保留自动排版"
    }
    val plans = captionBoundaries(input, rules, layout)
    if (plans.isEmpty()) return input to "没有可微调的中文断点"
    val shifts = mutableListOf<Int>()
    for (batch in plans.chunked(32)) {
        currentCoroutineContext().ensureActive()
        val windows = JSONArray()
        batch.forEach { windows.put(JSONArray().put(it.left).put(it.right)) }
        val reply = try {
            request(JSONObject().put("method", "captions.boundaries").put("windows", windows)) as? JSONArray
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
        if (reply == null || reply.length() != batch.size) return input to "模型不可用或返回异常，已保留自动排版"
        for (i in batch.indices) {
            val n = reply.opt(i)
            if (n !is Int || n !in -2..2) return input to "断点建议无效，已保留自动排版"
            shifts.add(n)
        }
    }
    val refined = applyBoundaryChoices(input, plans, shifts, cap, layout, rules)
    val count = refined.indices.count { refined[it].text != input[it].text }
    return refined to "已检查 " + plans.size + " 处断点，调整 " + count + " 条字幕"
}

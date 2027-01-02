// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import androidx.compose.material3.*
import androidx.compose.runtime.*
import app.concat.editor.api.CaptionSegment
import app.concat.editor.settings.SubtitleRules
import app.concat.editor.ui.editor.CaptionDisplayText
import app.concat.editor.ui.editor.CaptionToggle
import app.concat.editor.ui.editor.refineCaptionDraft
import app.concat.editor.ui.editor.automaticCaptionReview
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.math.roundToInt

// Roll back only a definitive pre-commit rejection. Unknown outcomes
// must retain priorCaptions until reconciliation prevents duplicate tracks.
internal fun JSONObject.resumeCaptionReview(previous: String, code: String) {
    if (previous == "待校对" && code == "invalid" && str("state") == "待核对" &&
        has("payload") && !has("titles") && !has("target")) {
        remove("priorCaptions")
        put("state", "待校对")
    }
}

internal fun JSONObject.captionOptions() = JSONObject()
    .put("charsPerLine", optInt("captionLimit", 12).coerceIn(6, 24))
    .put("hidePunctuation", optBoolean("captionHide", true))
    .put("protectNumbers", optBoolean("captionProtect", true))

// Keep indices stable. An empty entry blocks both neighbouring cuts and
// prevents a previous manual correction from being sent to the provider.
internal fun JSONObject.proofreadingInput(): List<CaptionSegment> {
    val duration = getJSONObject("snapshot").getJSONObject("source").getDouble("duration")
    val hide = optBoolean("captionHide", true)
    return validatedSegments(getJSONObject("payload"), duration).map { s ->
        val text = when {
            s.originalText != s.text || '\n' in s.text || '\r' in s.text -> ""
            hide -> CaptionDisplayText.clean(s.text)
            else -> s.text
        }
        s.copy(text = text)
    }
}

// Called only when a new LAN result is received, never on recomposition,
// acknowledgement retries, or opening a saved draft. Keep the downloaded
// payload intact until a complete, validated set of suggestions is ready.
internal suspend fun JSONObject.autoReviewPayload(
    payload: JSONObject, request: suspend (JSONObject) -> Any,
    rules: () -> SubtitleRules, onReady: () -> Unit,
): JSONObject {
    if (str("kind") != "captions" || !optBoolean("autoReview") || optBoolean("reviewStarted") ||
        optBoolean("cancel") || optBoolean("preview") || !payload.has("segments")) return payload
    return try {
        val draft = copyJson().put("state", "待校对").put("expires", now() + DAY).put("payload", payload)
        val before = draft.proofreadingInput()
        val (after, _) = automaticCaptionReview(true, request, before,
            draft.captionOptions().getInt("charsPerLine"), rules, onReady)
        if (before == after) return payload
        val reviewed = draft.copyJson()
        reviewed.saveBreaks(draft, before, after)
        reviewed.getJSONObject("payload")
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        payload
    }
}

internal fun JSONObject.saveBreaks(snapshot: JSONObject, before: List<CaptionSegment>, after: List<CaptionSegment>) {
    val lines = getJSONObject("payload").getJSONArray("segments")
    check(str("state") == "待校对" && now() < getLong("expires") &&
        captionOptions().toString() == snapshot.captionOptions().toString() &&
        lines.toString() == snapshot.getJSONObject("payload").getJSONArray("segments").toString()
    ) { "草稿已变更，未应用断点建议" }
    var group = -1
    for (i in before.indices) {
        if (before[i].text.isEmpty() || before[i].text == after[i].text) continue
        val segment = lines.getJSONObject(i)
        if (group < 0) group = i
        segment.put("originalText", segment.str("text")).put("text", after[i].text)
            .put("boundaryGroup", group)
        // A soft split affects one cue. A transfer always affects a pair.
        if (group != i || '\n' in after[i].text) group = -1
    }
}

// Revert only model suggestions. Pin both halves when either one was
// edited, so restoring the second half cannot duplicate or delete text.
internal fun JSONObject.clearBreaks(edited: Int? = null) {
    val lines = getJSONObject("payload").getJSONArray("segments")
    val pin = edited?.let { lines.getJSONObject(it).optInt("boundaryGroup", -1) }
    if (pin == -1) return
    for (index in 0 until lines.length()) {
        val segment = lines.getJSONObject(index)
        val group = segment.optInt("boundaryGroup", -1)
        if (group == -1 || (pin != null && group != pin)) continue
        if (pin == null) segment.put("text", segment.getString("originalText"))
        segment.remove("boundaryGroup")
    }
}

@Composable
internal fun CaptionProofreading(g: Generation, task: JSONObject, busy: Boolean, setBusy: (Boolean) -> Unit) {
    val id = task.taskId()
    val scope = rememberCoroutineScope()
    val cap = task.optInt("captionLimit", 12).coerceIn(6, 24)
    var limit by remember(id, cap) { mutableIntStateOf(cap) }
    var report by remember(id) { mutableStateOf("") }
    fun change(key: String, value: Any) {
        runCatching {
            g.update(id) {
                check(it.str("state") == "待校对")
                if (key == "captionLimit" || key == "captionHide") it.clearBreaks()
                it.put(key, value)
            }
            report = ""
        }.onFailure { report = it.reason() }
    }
    Text("每行最多 $limit 字（空格不计）")
    Slider(value = limit.toFloat(), onValueChange = { limit = it.roundToInt() }, valueRange = 6f..24f,
        enabled = !busy, steps = 17, onValueChangeFinished = { if (limit != cap) change("captionLimit", limit) })
    if (!busy) {
        CaptionToggle("textPanel.captionHidePunctuation", task.optBoolean("captionHide", true)) { change("captionHide", it) }
        CaptionToggle("textPanel.captionProtectNumbers", task.optBoolean("captionProtect", true)) { change("captionProtect", it) }
    }
    Text("可手动复查未修改的字幕。每处只发左右各最多 6 个汉字给当前模型，可能产生模型费用。",
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(enabled = !busy && cap == limit, onClick = {
        setBusy(true)
        scope.launch {
            try {
                report = withContext(Dispatchers.IO) {
                    val input = task.proofreadingInput()
                    val (result, message) = refineCaptionDraft(g.app.api::request, input, cap, SubtitleRules.read(g.app))
                    currentCoroutineContext().ensureActive()
                    if (result != input) g.update(id) { it.saveBreaks(task, input, result) }
                    message
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report = e.reason()
            } finally {
                setBusy(false)
            }
        }
    }) { Text(if (busy) "正在检查字幕断点" else "手动检查断点") }
    if (report.isNotEmpty()) Text(report)
}

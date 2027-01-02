// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import app.concat.editor.api.Commands
import app.concat.editor.api.ProjectView
import app.concat.editor.settings.SubtitleRules
import org.json.JSONArray
import org.json.JSONObject

internal fun ProjectView.replacementEdits(track: String, only: String?, rules: SubtitleRules) =
    captionsOn(track).filter { only == null || it.id == only }.mapNotNull { clip ->
        val old = clip.text ?: return@mapNotNull null
        val before = old.optString("content")
        val offsets = IntArray(before.codePointCount(0, before.length) + 1)
        val after = rules.replace(before, offsets)
        if (before == after) return@mapNotNull null
        val style = JSONObject(old.toString()).put("content", after)
        // Mutate only the clone. Building (or cancelling) a confirmation
        // must leave the current project and its undo state untouched.
        fun remap(field: String, start: String, end: String) {
            val spans = style.optJSONArray(field) ?: return
            val adjusted = JSONArray()
            for (index in 0 until spans.length()) {
                val span = spans.getJSONObject(index)
                val from = offsets.getOrNull(span.getInt(start)) ?: continue
                val to = offsets.getOrNull(span.getInt(end)) ?: continue
                if (from < to) adjusted.put(span.put(start, from).put(end, to))
            }
            style.put(field, adjusted)
        }
        remap("runs", "start", "end")
        remap("words", "from", "to")
        Commands.updateClip(clip.id, JSONObject().put("text", style))
    }.toList()

@Composable
internal fun SubtitleRuleAction(
    view: ProjectView, track: String, selected: String?, linked: Boolean, enabled: Boolean, model: EditorViewModel,
) {
    val context = LocalContext.current
    val rules = remember(context) { SubtitleRules.read(context) }
    if (!rules.active || selected == null) return
    var confirm by remember(track, selected, linked) { mutableStateOf(false) }
    TextButton(enabled = enabled, onClick = { confirm = true }) { Text("违禁词") }
    if (confirm) {
        val commands = remember(view, linked, selected) { view.replacementEdits(track, if (linked) null else selected, rules) }
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(if (linked) "替换本轨字幕" else "替换当前字幕") },
            text = { Text(if (commands.isEmpty()) "没有需要替换的内容" else "将按当前文字替换 ${commands.size} 条字幕。可一次撤销。") },
            confirmButton = { TextButton(enabled = enabled && commands.isNotEmpty(), onClick = {
                confirm = false
                model.applySubtitleRules(view, commands)
            }) { Text("替换") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
        )
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.me

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.concat.editor.settings.SubtitleRules
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType

@Composable
internal fun SubtitleRulesDialog(initial: SubtitleRules, cancel: () -> Unit, save: (SubtitleRules) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial.source) }
    var enabled by rememberSaveable { mutableStateOf(initial.enabled) }
    var example by rememberSaveable { mutableStateOf("") }
    val draft = remember(text, enabled) { SubtitleRules.parse(text, enabled) }
    AlertDialog(
        onDismissRequest = cancel,
        containerColor = ConcatColors.launchRaised,
        title = { Text("字幕违禁词", style = ConcatType.title, color = ConcatColors.fg) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("自动替换新生成和导入的字幕", Modifier.weight(1f), color = ConcatColors.fg)
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                Text("每行一条，等号两边的空格都会保留。可直接输入表情。同一位置优先匹配长词，替换结果不再参与匹配。", color = ConcatColors.fgMuted)
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth(),
                    label = { Text("原词=替换内容") },
                    placeholder = { Text("干细胞=干某包\n二型糖=二型🍬") },
                    minLines = 4, maxLines = 8, isError = draft.error != null,
                )
                val spaces = draft.pairs.filterValues { it.all { ch -> ch == ' ' } }
                Text(draft.error ?: "共 ${draft.pairs.size} 条规则",
                    color = if (draft.error == null) ConcatColors.fgMuted else ConcatColors.warn)
                for ((word, value) in spaces.entries.take(3)) {
                    Text("$word → ${value.length} 个空格", color = ConcatColors.accent)
                }
                if (draft.active) {
                    OutlinedTextField(value = example, onValueChange = { example = it },
                        modifier = Modifier.fillMaxWidth(), label = { Text("输入一句字幕试试") }, maxLines = 3)
                    if (example.isNotEmpty()) {
                        Text("预览（· 表示空格）", color = ConcatColors.fgMuted)
                        Text(draft.replace(example).replace(' ', '·'), color = ConcatColors.accent)
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("取消") } },
        confirmButton = { TextButton(enabled = draft.error == null, onClick = { save(draft) }) { Text("保存") } },
    )
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.concat.editor.material.DownloadOptions
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.icons.ConcatIcons

private data class PendingDownload(
    val count: Int, val imagesOnly: Boolean, val submit: ((DownloadOptions) -> Unit)?,
)

@Stable
internal class DownloadPrompt(private val context: Context) {
    private val prefs = context.getSharedPreferences("material-download", 0)
    private var pending by mutableStateOf<PendingDownload?>(null)
    val defaults get() = DownloadOptions.defaults(context)
    fun settings() { pending = PendingDownload(0, false, null) }
    fun request(count: Int = 1, imagesOnly: Boolean = false, submit: (DownloadOptions) -> Unit) {
        if (prefs.getBoolean("remember", false)) submit(defaults)
        else pending = PendingDownload(count, imagesOnly, submit)
    }

    @Composable
    fun Panel() {
        val task = pending ?: return
        var choice by remember(task) { mutableStateOf(defaults) }
        var direct by remember(task) { mutableStateOf(prefs.getBoolean("remember", false)) }
        val settings = task.submit == null
        MaterialActionSheet(
            title = if (settings) "下载设置" else "下载选项",
            subtitle = if (task.count > 1) "本批 ${task.count} 条 · 每条单独匹配" else "抖音、快手、小红书、Ins",
            onDismiss = { pending = null },
            footer = {
                AccentButton(if (settings) "保存设置" else "开始下载", {
                    if (pending === task) {
                        if (settings || direct) prefs.edit().putBoolean("standard", choice.standard)
                            .putBoolean("cover", choice.cover).putBoolean("remember", direct).apply()
                        pending = null
                        task.submit?.invoke(choice)
                    }
                }, Modifier.fillMaxWidth())
            },
        ) {
            if (!task.imagesOnly) {
                SheetOptionRow("最高可用", if (!choice.standard) ConcatIcons.Check else ConcatIcons.Film,
                    "优先最清晰版本，不可用时逐档降低", accent = !choice.standard) {
                    choice = choice.copy(standard = false)
                }
                SheetOptionRow("普通", if (choice.standard) ConcatIcons.Check else ConcatIcons.Film,
                    "优先 720p，只有更高版本时选最小可用档", accent = choice.standard) {
                    choice = choice.copy(standard = true)
                }
                SheetDivider()
            }
            SheetOptionRow("同时下载封面", if (choice.cover) ConcatIcons.Check else ConcatIcons.Image,
                "关闭后仍保留列表缩略图", accent = choice.cover) { choice = choice.copy(cover = !choice.cover) }
            SheetOptionRow("记住选择，下次直接下载", if (direct) ConcatIcons.Check else ConcatIcons.Settings,
                "可在素材库顶部的下载设置中修改", accent = direct) { direct = !direct }
        }
    }
}

@Composable
internal fun rememberDownloadPrompt(): DownloadPrompt {
    val context = LocalContext.current
    return remember(context) { DownloadPrompt(context) }.also { it.Panel() }
}

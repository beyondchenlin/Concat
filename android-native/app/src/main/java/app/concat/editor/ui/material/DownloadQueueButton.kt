// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.material.DownloadJob
import app.concat.editor.material.DownloadPhase
import app.concat.editor.material.MaterialItem
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.MaterialStore
import app.concat.editor.material.MaterialTransferService
import app.concat.editor.material.TaskEvent
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dynamic task banner (Decision 5A): hidden when idle to match original 0.9.26 compact Home density,
 * automatically surfaces when there are active, paused, interrupted, failed, or reconciling jobs.
 */
@Composable
internal fun DownloadQueueButton(
    store: MaterialStore,
    scopedWorks: List<MaterialItem>? = null,
    alwaysVisible: Boolean = false,
) {
    val jobs by store.downloads.jobs.collectAsStateWithLifecycle()
    var show by remember { mutableStateOf(false) }

    if (jobs.isNotEmpty() || alwaysVisible) {
        val active = jobs.values.count { it.live }
        val waiting = jobs.values.count { !it.live }
        val label = buildString {
            append("任务详情 · ${jobs.size}")
            if (active > 0) append("  进行中 $active")
            if (waiting > 0) append("  待处理 $waiting")
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .clip(RoundedCornerShape(Radii.md))
                .background(ConcatColors.launchRaised)
                .border(1.dp, if (waiting > 0) ConcatColors.warn.copy(alpha = 0.45f) else ConcatColors.line, RoundedCornerShape(Radii.md))
                .clickable { show = true }
                .padding(horizontal = Spacing.md, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ConcatIcon(ConcatIcons.Rows, tint = ConcatColors.accent, size = 16.dp)
            Text(label, style = ConcatType.label, color = ConcatColors.fg, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("查看 ›", style = ConcatType.label, color = ConcatColors.accent)
        }
    }

    if (show) {
        MaterialTaskCenterDialog(
            store = store,
            scopedWorks = scopedWorks,
            onDismiss = { show = false },
        )
    }
}

/** Unified Task Details dialog usable from Home dynamic banner, Home "素材工具 -> 任务详情", and WorkTable title. */
@Composable
internal fun MaterialTaskCenterDialog(
    store: MaterialStore,
    scopedWorks: List<MaterialItem>? = null,
    onDismiss: () -> Unit,
) {
    val jobs by store.downloads.jobs.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val ui by store.state.collectAsStateWithLifecycle()
    val works = remember(ui.allWorks) { ui.allWorks.associateBy { it.key } }
    val ledger by store.taskLog.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val export = rememberLauncherForActivityResult(CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                        it.write(store.buildDiagnosticsText())
                    }
                }.isSuccess
            }
            android.widget.Toast.makeText(context, if (ok) "已导出含作品链接的诊断日志" else "日志写入失败", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    var batch by remember { mutableStateOf("") }
    var site by remember { mutableStateOf("") }
    var status by remember { mutableIntStateOf(0) }
    var history by remember { mutableStateOf(false) }
    val labels = listOf("全部状态", "排队中", "下载中", "待继续", "失败", "待核对")
    val sites = listOf("") + MaterialSite.entries.map { it.code }
    fun siteName(code: String) = MaterialSite.entries.find { it.code == code }?.labelZh ?: "全部平台"
    fun matches(b: String, s: String) = (batch.isEmpty() || b == batch) && (site.isEmpty() || s == site)
    val receipts = ledger.receipts
    val batches = listOf("") + (jobs.values.map { it.batch } + receipts.map { it.batch }).distinct()
    val filtered = jobs.values.filter {
        matches(it.batch, it.platform) && when (status) {
            1 -> it.phase == DownloadPhase.QUEUED
            2 -> it.phase == DownloadPhase.RUNNING
            3 -> it.phase == DownloadPhase.INTERRUPTED || it.phase == DownloadPhase.PAUSED
            4 -> it.phase == DownloadPhase.FAILED
            5 -> it.ready != null
            else -> true
        }
    }.sortedWith(compareBy({ it.batch }, { it.position }))
    val queued = filtered.filter { it.phase == DownloadPhase.QUEUED }
    val resume = filtered.filter { it.retryable && it.phase != DownloadPhase.FAILED }
    val retry = filtered.filter { it.retryable && it.phase == DownloadPhase.FAILED }
    val recent = receipts.filter { matches(it.batch, it.site) }

    // 0.9.26 scoped summary (current filter scope stats)
    val jobsByKey = remember(jobs) { jobs.values.filter { it.key.isNotBlank() }.associateBy { it.key } }
    val scopeStats = remember(scopedWorks, ui.allWorks, jobsByKey) {
        val list = scopedWorks ?: ui.allWorks
        val saved = list.count { it.downloaded }
        val cleared = list.count { it.isClearedMedia }
        val noPreview = list.count { !it.hasPreview }
        val failedCount = list.count { jobsByKey[it.key]?.phase == DownloadPhase.FAILED || it.personal.optString("failure").isNotBlank() }
        "当前范围 ${list.size} 条 · 已下载 $saved · 已清理 $cleared · 缺图 $noPreview · 失败 $failedCount"
    }

    val waiting = jobs.values.count { !it.live }
    val headerLabel = "任务详情 · ${jobs.size}" + if (waiting > 0) "  待处理 $waiting" else ""

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .safeDrawingPadding()
                .padding(Spacing.md)
                .widthIn(max = 540.dp)
                .fillMaxWidth()
                .fillMaxHeight(.88f)
                .background(ConcatColors.page, RoundedCornerShape(Radii.md))
                .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                .padding(Spacing.md),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(headerLabel, style = ConcatType.title, color = ConcatColors.fg, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("完成", color = ConcatColors.accent) }
            }
            Text(scopeStats, style = ConcatType.caption, color = ConcatColors.fgMuted)
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TaskLink(if (history) "返回任务" else "最近回执") { history = !history }
                TaskLink("导出诊断（含链接）") { export.launch("BK-CUT-material-log.txt") }
                TaskLink("重置筛选") { site = ""; batch = ""; status = 0 }
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                TaskLink(siteName(site)) { site = sites[(sites.indexOf(site) + 1) % sites.size] }
                TaskLink(if (batch.isEmpty()) "全部批次" else "批次 " + batch.takeLast(6)) {
                    batch = batches[(batches.indexOf(batch) + 1) % batches.size]
                }
                if (!history) TaskLink(labels[status]) { status = (status + 1) % labels.size }
            }
            if (!history) {
                val interrupted = filtered.count { it.phase == DownloadPhase.INTERRUPTED }
                val unresolved = filtered.count { it.key.isBlank() }
                Text(
                    "已筛选 ${filtered.size} 条 · 中断 $interrupted · 未解析 $unresolved\n暂停会完成当前作品，重试将从头下载。移除任务保留作品。",
                    style = ConcatType.caption,
                    color = ConcatColors.fgMuted,
                )
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    if (queued.isNotEmpty()) TaskLink("暂停 ${queued.size}") { MaterialTransferService.pauseSelected(context, queued) }
                    if (resume.isNotEmpty()) TaskLink("继续 ${resume.size}") { MaterialTransferService.retry(context, resume) }
                    if (retry.isNotEmpty()) TaskLink("重试失败 ${retry.size}") { MaterialTransferService.retry(context, retry) }
                }
            } else Text("最近 50 条回执 · 已筛选 ${recent.size} 条", style = ConcatType.caption, color = ConcatColors.fgMuted)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                if (history) {
                    items(recent) { item ->
                        val time = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(item.time))
                        val counts = if (item.event in listOf(TaskEvent.PROBE, TaskEvent.CAPTURE)) "${item.position} 条"
                        else "第 ${item.position} 项 · 尝试 ${item.attempt} 次"
                        Column(Modifier.fillMaxWidth().background(ConcatColors.launchPanel, RoundedCornerShape(Radii.md)).padding(Spacing.sm)) {
                            Text("${item.event.label} · ${siteName(item.site)} · $counts", style = ConcatType.label, color = ConcatColors.fg)
                            item.counts?.let { Text(it.summary(), style = ConcatType.caption, color = ConcatColors.fgMuted) }
                            Text("$time · 批次 ${item.batch.takeLast(6)} · ${item.reason}", style = ConcatType.caption, color = ConcatColors.fgMuted)
                        }
                    }
                } else if (filtered.isEmpty()) {
                    item { Text("当前范围暂无任务", style = ConcatType.body, color = ConcatColors.fgMuted) }
                } else for ((id, group) in filtered.groupBy { it.batch }) {
                    item(key = "batch-$id") {
                        TaskLink("批次 ${id.takeLast(6)} · ${group.size} 条") { batch = if (batch == id) "" else id }
                    }
                    items(group, key = { it.id }) { task ->
                        val title = works[task.key]?.row?.optString("title").orEmpty()
                        DownloadRow(task, title.ifBlank { task.key.ifBlank { task.link.ifBlank { "请重新粘贴分享链接" } } })
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskLink(label: String, action: () -> Unit) {
    TextButton(onClick = action) { Text(label, color = ConcatColors.accent) }
}

@Composable
private fun DownloadRow(task: DownloadJob, title: String) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().background(ConcatColors.launchPanel, RoundedCornerShape(Radii.md)).padding(Spacing.md)) {
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = ConcatType.body, color = ConcatColors.fg)
        val last = if (!task.live && task.percent >= 0) " · 上次 ${task.percent}%" else ""
        Text("${task.kind.label} · 第 ${task.position} 项 · 尝试 ${task.attempt} 次 · ${task.status}$last", style = ConcatType.caption, color = ConcatColors.fgMuted)
        if (task.phase == DownloadPhase.RUNNING && task.percent >= 0) {
            Spacer(Modifier.height(Spacing.sm))
            LinearProgressIndicator(
                progress = { task.percent / 100f },
                modifier = Modifier.fillMaxWidth(),
                color = ConcatColors.accent,
                trackColor = ConcatColors.raised,
            )
        }
        Row {
            if (task.phase == DownloadPhase.QUEUED) {
                TaskLink("暂停") { MaterialTransferService.pauseSelected(context, listOf(task)) }
            } else if (task.ready != null) {
                TextButton(onClick = { MaterialTransferService.reconcile(context, task.id) }) {
                    Text("核对原片", color = ConcatColors.accent)
                }
            } else if (!task.live) {
                if (task.retryable) TextButton(onClick = { MaterialTransferService.retry(context, listOf(task)) }) {
                    Text("重新下载", color = ConcatColors.accent)
                }
                TextButton(onClick = { MaterialTransferService.dismiss(context, task.id) }) {
                    Text("移除任务", color = ConcatColors.fgMuted)
                }
            }
        }
    }
}

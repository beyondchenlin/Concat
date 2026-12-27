// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.WindowManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.material.MaterialItem
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.MaterialSourceParser
import app.concat.editor.material.MaterialStore
import app.concat.editor.material.MaterialTransferService
import app.concat.editor.material.MaterialWorkTable
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URL

/** Local Creator 3-column grid page grouped strictly by stable platform+creator identity. */
@Composable
fun MaterialCreatorScreen(
    creatorKey: String,
    anchorKey: String,
    onBack: () -> Unit,
    onOpenFeed: (MaterialRoute.Feed) -> Unit,
    onOpenProfileProbe: (String) -> Unit,
    onShareCreator: () -> Unit,
) {
    val context = LocalContext.current
    val store = context.concat.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    var byLikes by remember { mutableStateOf(false) }

    val works = remember(ui.downloadedWorks, creatorKey, byLikes) {
        store.creatorWorks(creatorKey, byLikes)
    }
    val anchor = works.firstOrNull { it.key == anchorKey } ?: works.firstOrNull()
    BackHandler(onBack = onBack)

    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onBack)
            Text(anchor?.author ?: locale.text("bkcut.material.creatorHome"), style = ConcatType.title, color = ConcatColors.fg, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = onShareCreator) { Text(locale.text("bkcut.material.shareList"), color = ConcatColors.accent) }
            val profileUrl = works.firstNotNullOfOrNull { it.profileUrl.takeIf { u -> u.isNotEmpty() } }
            if (!profileUrl.isNullOrEmpty()) {
                TextButton(onClick = { onOpenProfileProbe(profileUrl) }) {
                    Text("${anchor?.site?.labelZh ?: ""}主页 ›", color = ConcatColors.accent)
                }
            }
        }

        if (anchor != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                val avatarBmp = remember(anchor.avatarFile?.absolutePath) {
                    anchor.avatarFile?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath)?.asImageBitmap() }.getOrNull() }
                }
                Box(
                    Modifier.size(58.dp).clip(CircleShape).background(ConcatColors.launchRaised).border(1.dp, ConcatColors.line, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (avatarBmp != null) Image(avatarBmp, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    else Text(anchor.author.take(1), style = ConcatType.display, color = ConcatColors.fg)
                }
                Spacer(Modifier.width(Spacing.md))
                Column(Modifier.weight(1f)) {
                    Text(anchor.author, style = ConcatType.title, color = ConcatColors.fg)
                    val fans = works.firstNotNullOfOrNull { it.row.optLong("followers", -1L).takeIf { n -> n >= 0 } }
                    val meta = buildString {
                        append(anchor.site.labelZh)
                        if (fans != null) append(" · ${MaterialItem.formatMetric(fans)} 粉丝")
                        append(" · 本机 ${works.size} 条")
                    }
                    Text(meta, style = ConcatType.caption, color = ConcatColors.fgMuted)
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChoiceChip("按收录", selected = !byLikes, onClick = { byLikes = false })
            ChoiceChip("按高赞", selected = byLikes, onClick = { byLikes = true })
            Spacer(Modifier.weight(1f))
            val prof = works.firstNotNullOfOrNull { it.profileUrl.takeIf { u -> u.isNotEmpty() } }
            if (!prof.isNullOrEmpty()) {
                Text(
                    locale.text("bkcut.material.copyLink"),
                    style = ConcatType.label,
                    color = ConcatColors.accent,
                    modifier = Modifier.clickable {
                        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("主页链接", prof))
                        Toast.makeText(context, "已复制主页链接", Toast.LENGTH_SHORT).show()
                    },
                )
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            items(works, key = { it.key }) { item ->
                val bmp = remember(item.thumbFile?.absolutePath) {
                    item.thumbFile?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath)?.asImageBitmap() }.getOrNull() }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(0.75f)
                        .clip(RoundedCornerShape(4.dp))
                        .background(ConcatColors.launchPanel)
                        .clickable {
                            onOpenFeed(MaterialRoute.Feed(item.key, creatorKey = creatorKey, byLikes = byLikes))
                        },
                ) {
                    if (bmp != null) Image(bmp, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    if (item.likes >= 0L) {
                        Text(
                            "♥ ${MaterialItem.formatMetric(item.likes)}",
                            style = ConcatType.badge,
                            color = Color.White,
                            modifier = Modifier.align(Alignment.BottomStart).padding(4.dp),
                        )
                    }
                    Text(
                        item.durationBadge,
                        style = ConcatType.badge,
                        color = Color.White,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp),
                    )
                }
            }
        }
    }
}

/** 40-column WorkTable screen with CSV export, Share, Import, Backfill Pause/Resume, and per-row details. */
@Composable
fun MaterialTableScreen(
    onBack: () -> Unit,
    onOpenShare: () -> Unit,
    onOpenImport: (Uri) -> Unit,
) {
    val context = LocalContext.current
    val store = context.concat.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    val scope = rememberCoroutineScope()
    var detailItem by remember { mutableStateOf<MaterialItem?>(null) }
    var exporting by remember { mutableStateOf(false) }

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onOpenImport(uri)
    }

    val missingWorks = remember(ui.allWorks) { ui.allWorks.filter { !it.downloaded } }
    val runningBackfill = ui.backfillRunning
    val pausingBackfill = ui.backfillPausing

    BackHandler(onBack = onBack)

    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onBack)
            Text("${locale.text("bkcut.material.table")} · ${ui.allWorks.size}", style = ConcatType.title, color = ConcatColors.fg, modifier = Modifier.weight(1f))
            TextButton(
                enabled = ui.allWorks.isNotEmpty() && !exporting,
                onClick = {
                    exporting = true
                    scope.launch {
                        val msg = withContext(Dispatchers.IO) {
                            runCatching {
                                MaterialWorkTable.exportCsvToDownloads(context.contentResolver, ui.allWorks.map { it.row })
                                "已导出至 Download/BK CUT/"
                            }.getOrElse { "导出失败：${it.message}" }
                        }
                        exporting = false
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                },
            ) {
                Text(locale.text("bkcut.material.exportCsv"), color = ConcatColors.accent)
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            GhostButton(locale.text("bkcut.material.importList"), onClick = { importPicker.launch(arrayOf("*/*")) }, height = 36.dp)
            GhostButton(locale.text("bkcut.material.shareList"), enabled = ui.allWorks.isNotEmpty(), onClick = onOpenShare, height = 36.dp)
            val backfillLabel = when {
                pausingBackfill -> "正在暂停…"
                runningBackfill -> locale.text("bkcut.material.pauseBackfill")
                ui.pendingQueueKeys.isNotEmpty() -> locale.text("bkcut.material.resumeBackfill", ui.pendingQueueKeys.size.toString())
                missingWorks.isNotEmpty() -> "${locale.text("bkcut.material.backfill")} ${missingWorks.size}"
                else -> locale.text("bkcut.material.backfill")
            }
            AccentButton(
                backfillLabel,
                enabled = !pausingBackfill && (runningBackfill || ui.pendingQueueKeys.isNotEmpty() || missingWorks.isNotEmpty()),
                height = 36.dp,
                onClick = {
                    if (runningBackfill) {
                        MaterialTransferService.pauseBackfill(context)
                    } else {
                        if (ui.pendingQueueKeys.isEmpty()) store.enqueueMissingKeys(missingWorks.map { it.key })
                        MaterialTransferService.startBackfill(context)
                    }
                },
            )
        }

        if (ui.statusText.isNotBlank() || ui.lastResult.isNotBlank()) {
            Text(
                ui.statusText.ifBlank { ui.lastResult },
                style = ConcatType.caption,
                color = ConcatColors.fgMuted,
                modifier = Modifier.padding(horizontal = Spacing.lg, vertical = 4.dp),
            )
        }

        // Horizontally scrollable 40-column table
        val hScroll = rememberScrollState()
        Column(Modifier.weight(1f).fillMaxWidth().horizontalScroll(hScroll)) {
            Row(Modifier.background(ConcatColors.launchRaised).padding(vertical = 10.dp)) {
                MaterialWorkTable.COLUMNS.forEachIndexed { idx, col ->
                    Text(
                        col,
                        style = ConcatType.label,
                        color = ConcatColors.fgMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(colWidth(idx)).padding(horizontal = 10.dp),
                    )
                }
            }
            LazyColumn(Modifier.weight(1f)) {
                items(ui.allWorks, key = { it.key }) { item ->
                    Row(
                        Modifier
                            .border(0.5.dp, ConcatColors.line)
                            .clickable { detailItem = item }
                            .padding(vertical = 10.dp),
                    ) {
                        MaterialWorkTable.COLUMNS.indices.forEach { idx ->
                            Text(
                                MaterialWorkTable.cell(item.row, idx),
                                style = ConcatType.body,
                                color = ConcatColors.fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.width(colWidth(idx)).padding(horizontal = 10.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    detailItem?.let { item ->
        val sb = StringBuilder()
        for (i in MaterialWorkTable.KEYS.indices) {
            val v = MaterialWorkTable.cell(item.row, i)
            if (v.isNotEmpty()) sb.append(MaterialWorkTable.COLUMNS[i]).append("：").append(v).append("\n")
        }
        AlertDialog(
            onDismissRequest = { detailItem = null },
            containerColor = ConcatColors.launchRaised,
            title = { Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = ConcatType.title) },
            text = {
                Text(sb.toString(), style = ConcatType.caption, color = ConcatColors.fgMuted, modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            dismissButton = if (!item.downloaded) {
                {
                    TextButton(onClick = {
                        store.enqueueMissingKeys(listOf(item.key))
                        MaterialTransferService.startBackfill(context)
                        detailItem = null
                    }) { Text("下载此条", color = ConcatColors.accent) }
                }
            } else null,
            confirmButton = { TextButton(onClick = { detailItem = null }) { Text(locale.text("bkcut.mobile.ok")) } },
        )
    }
}

private fun colWidth(index: Int) = when (MaterialWorkTable.KEYS.getOrNull(index)) {
    "title", "url", "description", "profile", "sha256" -> 210.dp
    "time", "published", "observed", "authorId", "id", "author", "elapsed" -> 150.dp
    else -> 88.dp
}

/** Share List screen (ZIP manifest + CSV, sanitized with zero credentials or study drafts). */
@Composable
fun MaterialShareListScreen(
    route: MaterialRoute.ShareList,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val store = context.concat.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    val scope = rememberCoroutineScope()

    var siteScope by remember { mutableStateOf(route.siteFilter) }
    val candidates = remember(ui.allWorks, route, siteScope) {
        ui.allWorks.filter { item ->
            when {
                route.singleKey.isNotEmpty() -> item.key == route.singleKey
                route.creatorKey.isNotEmpty() -> item.creatorKey == route.creatorKey
                siteScope.isNotEmpty() -> item.site.code == siteScope
                else -> true
            }
        }
    }
    val checked = remember(candidates) {
        mutableStateListOf<String>().apply {
            candidates.filter { it.downloaded || route.singleKey.isNotEmpty() }.forEach { add(it.key) }
        }
    }
    var busy by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    fun shareAs(asZip: Boolean) {
        val rows = candidates.filter { it.key in checked }.map { it.row }
        if (rows.isEmpty()) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { store.buildShareChooserIntent(rows, asZip, locale.text("bkcut.material.shareList")) }
            }
            busy = false
            result.onSuccess { intent -> context.startActivity(intent) }
                .onFailure { err -> Toast.makeText(context, err.message ?: "生成清单失败", Toast.LENGTH_LONG).show() }
        }
    }

    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(horizontal = Spacing.lg)) {
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onBack)
            Text(locale.text("bkcut.material.shareList"), style = ConcatType.title, color = ConcatColors.fg, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                val allSelected = checked.size == candidates.size && candidates.isNotEmpty()
                checked.clear()
                if (!allSelected) candidates.forEach { checked.add(it.key) }
            }) {
                Text(if (checked.size == candidates.size && candidates.isNotEmpty()) "取消全选" else "全选", color = ConcatColors.accent)
            }
        }
        if (route.singleKey.isEmpty() && route.creatorKey.isEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoiceChip(locale.text("bkcut.material.all"), selected = siteScope == "", onClick = { siteScope = "" })
                for (s in MaterialSite.entries) {
                    ChoiceChip(s.labelZh, selected = siteScope == s.code, onClick = { siteScope = s.code })
                }
            }
        }
        Text(
            "已选 ${checked.size} / ${candidates.size} · 不含原视频、登录凭据与私人学习稿",
            style = ConcatType.caption,
            color = ConcatColors.fgDim,
            modifier = Modifier.padding(vertical = Spacing.sm),
        )
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(candidates, key = { it.key }) { item ->
                val isChecked = item.key in checked
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radii.md))
                        .background(ConcatColors.launchPanel)
                        .clickable { if (isChecked) checked.remove(item.key) else checked.add(item.key) }
                        .padding(horizontal = Spacing.md, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = isChecked, onCheckedChange = { if (it) checked.add(item.key) else checked.remove(item.key) })
                    Spacer(Modifier.width(Spacing.sm))
                    Column(Modifier.weight(1f)) {
                        Text(item.title, style = ConcatType.body, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${item.author} · ${item.site.labelZh} · ${if (item.downloaded) "已下载" else "仅链接"}", style = ConcatType.caption, color = ConcatColors.fgDim)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            GhostButton("分享 CSV", enabled = !busy && checked.isNotEmpty(), onClick = { shareAs(false) }, modifier = Modifier.weight(1f))
            AccentButton("分享清单 ZIP", enabled = !busy && checked.isNotEmpty(), onClick = { shareAs(true) }, modifier = Modifier.weight(1.4f))
        }
    }
}

/** Import List preview screen (ZIP/CSV) before committing merge & optional backfill download. */
@Composable
fun MaterialImportListScreen(
    uri: Uri,
    onDone: (openTable: Boolean) -> Unit,
) {
    val context = LocalContext.current
    val store = context.concat.materials
    val locale = LocalMobileLocale.current
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<MaterialStore.ImportPreview?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var committing by remember { mutableStateOf(false) }

    LaunchedEffect(uri) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw app.concat.editor.material.MaterialReasonException("无法读取所选文件")
                input.use { store.previewImport(MaterialWorkTable.readSharePackage(it)) }
            }
        }
        result.onSuccess { preview = it }.onFailure { error = it.message ?: "无法读取清单" }
    }

    BackHandler { onDone(false) }

    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(horizontal = Spacing.lg)) {
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = { onDone(false) })
            Text(locale.text("bkcut.material.importList"), style = ConcatType.title, color = ConcatColors.fg)
        }
        when {
            error != null -> {
                Text(error!!, style = ConcatType.body, color = ConcatColors.danger, modifier = Modifier.padding(top = Spacing.lg))
            }
            preview == null -> {
                Text(locale.text("mobile.loading"), style = ConcatType.body, color = ConcatColors.fgMuted, modifier = Modifier.padding(top = Spacing.lg))
            }
            else -> {
                val p = preview!!
                Text(
                    "共 ${p.parsed.items.size} 条 · 新增 ${p.added} · 更新 ${p.updated} · 本机已有 ${p.alreadyLocal} · 待补下载 ${p.missingCount}",
                    style = ConcatType.label,
                    color = ConcatColors.fgMuted,
                    modifier = Modifier.padding(vertical = Spacing.sm),
                )
                if (p.parsed.issues.isNotEmpty()) {
                    Text(
                        "无效 ${p.parsed.rejected} 条：${p.parsed.issues.first()}",
                        style = ConcatType.caption,
                        color = ConcatColors.warn,
                        modifier = Modifier.padding(bottom = Spacing.sm),
                    )
                }
                val entries = remember(p) { p.parsed.items.entries.toList() }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(entries, key = { it.key }) { (key, row) ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radii.md))
                                .background(ConcatColors.launchPanel)
                                .padding(Spacing.md),
                        ) {
                            Text(row.optString("title").ifBlank { key }, style = ConcatType.body, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${row.optString("author")} · ${row.optString("site")}", style = ConcatType.caption, color = ConcatColors.fgDim)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    GhostButton(
                        locale.text("bkcut.material.importOnly"),
                        enabled = !committing,
                        onClick = {
                            committing = true
                            scope.launch {
                                withContext(Dispatchers.IO) { store.commitImport(p.parsed, queueMissing = false) }
                                committing = false
                                onDone(true)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    if (p.missingCount > 0) {
                        AccentButton(
                            locale.text("bkcut.material.importAndDownload", p.missingCount.toString()),
                            enabled = !committing,
                            onClick = {
                                committing = true
                                scope.launch {
                                    val queued = withContext(Dispatchers.IO) { store.commitImport(p.parsed, queueMissing = true) }
                                    if (queued.isNotEmpty()) MaterialTransferService.startBackfill(context)
                                    committing = false
                                    onDone(true)
                                }
                            },
                            modifier = Modifier.weight(1.3f),
                        )
                    }
                }
            }
        }
    }
}

/** Online creator profile WebView probe using assets/bkcut-material-profile.js for batch selection & download. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MaterialProfileProbeScreen(
    profileUrl: String,
    onBack: () -> Unit,
    onOpenLogin: (MaterialSite) -> Unit,
) {
    val context = LocalContext.current
    val locale = LocalMobileLocale.current
    val parsed = remember(profileUrl) { runCatching { MaterialSourceParser(profileUrl) }.getOrNull() }
    if (parsed == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val site = parsed.site
    val probeScript = remember {
        runCatching { context.assets.open("bkcut-material-profile.js").bufferedReader().use { it.readText() } }.getOrDefault("")
    }
    var scanning by remember { mutableStateOf(false) }
    var desktopMode by remember { mutableStateOf(site.defaultDesktopWeb) }
    var showResults by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("正在读取${site.labelZh}主页") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val discoveredLinks = remember { mutableStateListOf<Pair<String, String>>() } // link to title
    val selectedLinks = remember { mutableStateListOf<String>() }

    LaunchedEffect(scanning, webViewRef) {
        while (scanning) {
            val wv = webViewRef ?: break
            wv.evaluateJavascript(probeScript) { raw ->
                runCatching {
                    val decoded = if (!raw.isNullOrEmpty() && raw.startsWith("\"")) {
                        JSONTokener(raw).nextValue()?.toString().orEmpty()
                    } else raw.orEmpty()
                    val obj = JSONObject(decoded)
                    val gate = obj.optInt("gate", 0)
                    val arr = obj.optJSONArray("items")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val it = arr.optJSONObject(i) ?: continue
                            val link = it.optString("link")
                            val title = it.optString("title").ifBlank { link }
                            if (link.isNotEmpty() && discoveredLinks.none { pair -> pair.first == link }) {
                                discoveredLinks.add(link to title)
                            }
                        }
                    }
                    statusText = when {
                        gate > 0 -> "页面要求验证或登录（已发现 ${discoveredLinks.size} 条）"
                        obj.optBoolean("end") -> "已读完（共 ${discoveredLinks.size} 条）"
                        else -> "已发现 ${discoveredLinks.size} 条公开作品"
                    }
                    if (gate > 0 || obj.optBoolean("end")) scanning = false
                }
            }
            wv.evaluateJavascript("if(window.__materialPostScrollTarget){window.__materialPostScrollTarget.scrollBy(0,700);}", null)
            delay(1800)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.apply {
                stopLoading()
                loadUrl("about:blank")
                destroy()
            }
            webViewRef = null
        }
    }

    BackHandler(onBack = onBack)

    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onBack)
            Text(statusText, style = ConcatType.label, color = ConcatColors.fg, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = { showResults = !showResults }) {
                Text(if (showResults) "网页" else "作品(${discoveredLinks.size})", color = ConcatColors.accent)
            }
            TextButton(onClick = {
                desktopMode = !desktopMode
                webViewRef?.let { configureWebView(it, desktopMode); it.loadUrl(profileUrl) }
            }) {
                Text(if (desktopMode) "电脑版" else "手机版", color = ConcatColors.fgMuted)
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        configureWebView(this, desktopMode)
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                                if (!req.isForMainFrame) return false
                                val u = runCatching { URL(req.url.toString()) }.getOrNull() ?: return true
                                return !MaterialSite.permitted(u, site.pageDomains)
                            }
                        }
                        loadUrl(profileUrl)
                        webViewRef = this
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (showResults) {
                LazyColumn(
                    Modifier.fillMaxSize().background(ConcatColors.page).padding(horizontal = Spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(discoveredLinks, key = { it.first }) { (link, title) ->
                        val picked = link in selectedLinks
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radii.md))
                                .background(ConcatColors.launchPanel)
                                .clickable { if (picked) selectedLinks.remove(link) else selectedLinks.add(link) }
                                .padding(Spacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = picked, onCheckedChange = { if (it) selectedLinks.add(link) else selectedLinks.remove(link) })
                            Spacer(Modifier.width(Spacing.sm))
                            Text(title, style = ConcatType.body, color = ConcatColors.fg, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().background(ConcatColors.launchPanel).padding(Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GhostButton("账号", onClick = { scanning = false; onOpenLogin(site) }, height = 38.dp)
            GhostButton(if (scanning) "暂停探测" else "开始探测", onClick = { scanning = !scanning }, height = 38.dp, modifier = Modifier.weight(1f))
            GhostButton("全选", onClick = {
                if (selectedLinks.size == discoveredLinks.size) selectedLinks.clear()
                else { selectedLinks.clear(); discoveredLinks.forEach { selectedLinks.add(it.first) } }
                showResults = true
            }, height = 38.dp)
            AccentButton(
                "下载(${selectedLinks.size})",
                enabled = selectedLinks.isNotEmpty(),
                height = 38.dp,
                onClick = {
                    MaterialTransferService.submitBatch(context, selectedLinks.toList())
                    onBack()
                },
            )
        }
    }
}

/** Isolated HTTPS-only platform sign-in screen (FLAG_SECURE, zero probe scripts). */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MaterialLoginScreen(
    site: MaterialSite,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val locale = LocalMobileLocale.current
    var hostLabel by remember { mutableStateOf(site.labelZh) }
    var loginWebView by remember { mutableStateOf<WebView?>(null) }

    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            loginWebView?.apply {
                stopLoading()
                loadUrl("about:blank")
                destroy()
            }
            loginWebView = null
        }
    }

    BackHandler(onBack = onDone)

    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onDone)
            Text(hostLabel, style = ConcatType.heading, color = ConcatColors.fg, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = onDone) { Text(locale.text("bkcut.mobile.done"), color = ConcatColors.accent) }
        }
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    configureWebView(this, site.defaultDesktopWeb)
                    isSaveEnabled = false
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            if (!request.isForMainFrame) return false
                            val u = runCatching { URL(request.url.toString()) }.getOrNull() ?: return true
                            val ok = MaterialSite.permitted(u, site.loginDomains)
                            if (!ok && request.hasGesture()) {
                                Toast.makeText(ctx, "仅支持在平台主站内登录", Toast.LENGTH_SHORT).show()
                            }
                            return !ok
                        }

                        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                            val u = runCatching { URL(url) }.getOrNull()
                            if (u == null || !MaterialSite.permitted(u, site.loginDomains)) {
                                view.stopLoading()
                                hostLabel = "跳转受限"
                            } else {
                                hostLabel = u.host
                            }
                        }

                        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                            if (request.isForMainFrame) hostLabel = "加载失败"
                        }

                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                            if (request.isForMainFrame) hostLabel = "页面不可用"
                        }
                    }
                    loadUrl(site.loginOrigin)
                    loginWebView = this
                }
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun configureWebView(view: WebView, desktop: Boolean) {
    view.settings.apply {
        allowFileAccess = false
        allowContentAccess = false
        javaScriptEnabled = true
        domStorageEnabled = true
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        mediaPlaybackRequiresUserGesture = true
        useWideViewPort = true
        loadWithOverviewMode = desktop
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
        val baseUa = WebSettings.getDefaultUserAgent(view.context)
        userAgentString = if (desktop) {
            baseUa.replaceFirst(Regex("\\(Linux;[^)]*\\)"), "(X11; Linux x86_64)").replace(" Mobile ", " ")
        } else baseUa
    }
}

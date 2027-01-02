// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.view.WindowManager
import android.webkit.WebResourceError
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.material.MaterialFilterState
import app.concat.editor.material.MaterialItem
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.MaterialSourceParser
import app.concat.editor.material.MaterialStore
import app.concat.editor.material.DownloadKind
import app.concat.editor.material.DownloadPhase
import app.concat.editor.material.MaterialDiagnostics
import app.concat.editor.material.PlatformSession
import app.concat.editor.material.MaterialTransferService
import app.concat.editor.material.MaterialWorkTable
import app.concat.editor.material.Origins
import app.concat.editor.material.organize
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
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URL

/** Local Creator 3-column grid page aligned 1:1 with 0.9.26 CreatorActivity (includes undownloaded works, multi-select -> WorkTable, long-press manage). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MaterialCreatorScreen(
    creatorKey: String,
    anchorKey: String,
    onBack: () -> Unit,
    onOpenFeed: (MaterialRoute.Feed) -> Unit,
    onOpenProfileProbe: (String) -> Unit,
    onOpenTableSelect: (MaterialFilterState) -> Unit,
    onShareCreator: () -> Unit,
) {
    val downloadPrompt = rememberDownloadPrompt()
    val context = LocalContext.current
    val store = context.concat.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val jobs by store.downloads.jobs.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    val scope = rememberCoroutineScope()
    var byLikes by remember { mutableStateOf(false) }
    var actionItem by remember { mutableStateOf<MaterialItem?>(null) }
    var labelItem by remember { mutableStateOf<MaterialItem?>(null) }
    var cleanItem by remember { mutableStateOf<MaterialItem?>(null) }

    val jobsByKey = remember(jobs) { jobs.values.filter { it.key.isNotBlank() }.associateBy { it.key } }
    val works = remember(ui.allWorks, creatorKey, byLikes) {
        store.creatorAllWorks(creatorKey, byLikes)
    }
    val anchor = works.firstOrNull { it.key == anchorKey } ?: works.firstOrNull()
    val savedCount = remember(works) { works.count { it.downloaded } }
    val waitingCount = remember(works) { works.count { !it.downloaded && it.site != MaterialSite.LOCAL && !it.isClearedMedia } }
    val measuredLikes = remember(works) { works.count { it.likes >= 0L } }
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
                val avatarBmp = rememberBoundedImageBitmap(anchor.avatarFile?.absolutePath, 192)
                Box(
                    Modifier.size(62.dp).clip(CircleShape).background(ConcatColors.launchRaised).border(1.dp, ConcatColors.line, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (avatarBmp != null) Image(avatarBmp, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    else Text(anchor.author.take(1), style = ConcatType.display, color = ConcatColors.fg)
                }
                Spacer(Modifier.width(Spacing.md))
                Column(Modifier.weight(1f)) {
                    Text(anchor.author, style = ConcatType.title, color = ConcatColors.fg)
                    val fans = works.firstNotNullOfOrNull { MaterialItem.parseCount(it.row, "followers").takeIf { n -> n >= 0 } }
                    val totalLikes = works.firstNotNullOfOrNull { MaterialItem.parseCount(it.row, "totalLikes").takeIf { n -> n >= 0 } }
                    val meta = buildString {
                        append(anchor.site.labelZh)
                        if (fans != null) append(" · ${MaterialItem.formatMetric(fans)} 粉丝")
                        if (totalLikes != null) append(" · ${MaterialItem.formatMetric(totalLikes)} 获赞")
                    }
                    Text(meta, style = ConcatType.caption, color = ConcatColors.fgMuted)
                    val prof = works.firstNotNullOfOrNull { it.profileUrl.takeIf { u -> u.isNotEmpty() } }
                    if (!prof.isNullOrEmpty()) {
                        Text(
                            "复制链接  $prof",
                            style = ConcatType.caption,
                            color = ConcatColors.accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp).clickable {
                                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("主页链接", prof))
                                Toast.makeText(context, "已复制主页链接", Toast.LENGTH_SHORT).show()
                            },
                        )
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "作品 ${works.size} · 已下 $savedCount · 待下 $waitingCount",
                style = ConcatType.caption,
                color = ConcatColors.fgMuted,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "多选",
                style = ConcatType.label,
                color = ConcatColors.accent,
                modifier = Modifier
                    .clip(RoundedCornerShape(Radii.sm))
                    .clickable(enabled = works.isNotEmpty()) {
                        onOpenTableSelect(
                            MaterialFilterState(
                                creatorKey = creatorKey,
                                offline = true,
                                sort = if (byLikes) 3 else 0,
                            ),
                        )
                    }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            )
            if (measuredLikes > 0) {
                ChoiceChip("收录", selected = !byLikes, onClick = { byLikes = false })
                ChoiceChip("高赞", selected = byLikes, onClick = { byLikes = true })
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
                val thumbFile = item.thumbFile ?: item.coverFile
                val bmp = rememberBoundedImageBitmap(thumbFile?.absolutePath, 400)
                val (shortBadge, _) = item.statusBadge(jobsByKey[item.key])
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(0.75f)
                        .clip(RoundedCornerShape(4.dp))
                        .background(ConcatColors.launchPanel)
                        .combinedClickable(
                            onClick = { onOpenFeed(MaterialRoute.Feed(item.key, creatorKey = creatorKey, byLikes = byLikes)) },
                            onLongClick = { actionItem = item },
                        ),
                ) {
                    if (bmp != null) Image(bmp, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    if (item.downloaded && item.likes >= 0L) {
                        Text(
                            "♥ ${MaterialItem.formatMetric(item.likes)}",
                            style = ConcatType.badge,
                            color = Color.White,
                            modifier = Modifier.align(Alignment.BottomStart).padding(4.dp),
                        )
                    }
                    Text(
                        shortBadge,
                        style = ConcatType.badge,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color.Black.copy(alpha = 0.6f))
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
        }
    }

    actionItem?.let { current ->
        val item = store.itemByKey(current.key)
        if (item == null) {
            LaunchedEffect(current.key) {
                actionItem = null
                Toast.makeText(context, "作品已变化，请重新打开", Toast.LENGTH_SHORT).show()
            }
        } else {
            MaterialActionSheet(title = item.title, onDismiss = { actionItem = null }) {
                if (!item.downloaded && item.site != MaterialSite.LOCAL) {
                    SheetOptionRow("联网下载原片", icon = ConcatIcons.Import, accent = true) {
                        actionItem = null
                        val url = MaterialWorkTable.cleanWorkUrl(item.row)
                        if (url.isNotBlank()) downloadPrompt.request { MaterialTransferService.submitLink(context, url, it) }
                    }
                }
                SheetOptionRow(if (item.favorite) "取消本地收藏" else "本地收藏", icon = ConcatIcons.MaskStar) {
                    actionItem = null
                    scope.launch(Dispatchers.IO) { store.toggleFavorite(item.key) }
                }
                SheetOptionRow("标签和分类", icon = ConcatIcons.Tag) {
                    actionItem = null
                    labelItem = item
                }
                SheetOptionRow("刷新资料", icon = ConcatIcons.Reset) {
                    actionItem = null
                    scope.launch {
                        val msg = withContext(Dispatchers.IO) { store.refreshMetadata(listOf(item), forceRefresh = true, restoreCover = false) }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }
                SheetOptionRow("清理", icon = ConcatIcons.Trash, danger = true) {
                    actionItem = null
                    cleanItem = item
                }
            }
        }
    }

    labelItem?.let { item ->
        MaterialLabelEditSheet(items = listOf(item), store = store, onDismiss = { labelItem = null }) {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
        }
    }
    cleanItem?.let { item ->
        MaterialCleanSheet(items = listOf(item), isTrash = false, store = store, onDismiss = { cleanItem = null }) {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
        }
    }
}

/**
 * WorkTable screen aligned 1:1 with 0.9.26 TableActivity + Decision 6A:
 * - Shares WorkBoard (quick scopes, sort, filter, multi-select, bottom selection bar)
 * - Default vertical summary list (checkbox + thumbnail + 3-line summary) matching 0.9.26
 * - One-tap toggle in top bar to switch to the horizontal grid view (Decision 6A)
 * - Clicking title opens unified Task Details; CSV export respects current filter/selection
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MaterialTableScreen(
    onVideo: (VideoRequest) -> Unit,
    initialFilter: MaterialFilterState? = null,
    startSelecting: Boolean = false,
    onBrowser: (String) -> Unit,
    onBack: () -> Unit,
    onOpenShare: (selectedKeys: List<String>) -> Unit,
    onOpenImport: (Uri) -> Unit,
    onOpenProfileProbe: (String) -> Unit = {},
    onSendToQuickCut: ((mediaPaths: List<String>, copyText: String?, bgmPath: String?) -> Unit)? = null,
    onSendToEdit: ((List<String>, String?) -> Unit)? = null,
) {
    val downloadPrompt = rememberDownloadPrompt()
    val context = LocalContext.current
    val app = context.concat
    val store = app.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val jobs by store.downloads.jobs.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    val scope = rememberCoroutineScope()

    var filter by remember(initialFilter) { mutableStateOf(initialFilter ?: MaterialFilterState()) }
    var selecting by remember(startSelecting) { mutableStateOf(startSelecting) }
    var selectedKeys by remember { mutableStateOf(emptySet<String>()) }
    var wideGridMode by remember { mutableStateOf(false) } // Decision 6A: default vertical list, toggleable to grid
    var detailItem by remember { mutableStateOf<MaterialItem?>(null) }
    var showSortSheet by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var showTasksSheet by remember { mutableStateOf(false) }
    var showPendingLinksSheet by remember { mutableStateOf(false) }
    var showBatchToolsSheet by remember { mutableStateOf(false) }
    var labelEditItems by remember { mutableStateOf<List<MaterialItem>?>(null) }
    var cleanTarget by remember { mutableStateOf<Pair<List<MaterialItem>, Boolean>?>(null) }
    var exporting by remember { mutableStateOf(false) }
    val withWritePermission = rememberMaterialWritePermission()

    var speechMatchedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var speechExcludedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(filter.q, filter.include, filter.exclude, ui.downloadedWorks.size) {
        if (!filter.searchesSpeech) {
            speechMatchedKeys = emptySet()
            speechExcludedKeys = emptySet()
            return@LaunchedEffect
        }
        delay(180)
        val (_, matched, excluded) = querySpeechFilterMatches(
            app.api,
            ui.downloadedWorks,
            "${filter.q} ${filter.include}",
            filter.exclude,
        )
        speechMatchedKeys = matched
        speechExcludedKeys = excluded
    }

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onOpenImport(uri)
    }

    val jobsByKey = remember(jobs) { jobs.values.filter { it.key.isNotBlank() }.associateBy { it.key } }
    val pendingLinkCount = remember(jobs) {
        jobs.values.count { it.key.isBlank() || it.phase == DownloadPhase.FAILED || it.phase == DownloadPhase.INTERRUPTED || it.phase == DownloadPhase.PAUSED }
    }
    val shown = remember(ui.allWorks, ui.trash, jobsByKey, filter, speechMatchedKeys, speechExcludedKeys) {
        filter.apply(ui.allWorks, ui.trash, jobsByKey, speechMatchedKeys, speechExcludedKeys)
    }
    val chosenItems = remember(shown, selectedKeys) { selectedKeys.mapNotNull(shown.associateBy { it.key }::get) }
    val missingWorks = remember(shown, filter) {
        if (filter.isTrash) emptyList() else shown.filter { !it.downloaded && it.site != MaterialSite.LOCAL && !it.isClearedMedia }
    }
    val scopedPendingKeys = remember(ui.pendingQueueKeys, missingWorks, filter) {
        if (filter.isTrash) emptyList()
        else {
            val pendingSet = ui.pendingQueueKeys.toHashSet()
            missingWorks.map { it.key }.filter { it in pendingSet }
        }
    }
    val pendingGroups = jobs.values.filter { it.kind == DownloadKind.TABLE && it.phase == DownloadPhase.QUEUED }
        .map { it.group }.toSet()
    val runningBackfill = pendingGroups.isNotEmpty()
    val pausingBackfill = !runningBackfill && jobs.values.any { it.kind == DownloadKind.TABLE && it.live }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    fun downloadBatch(items: List<MaterialItem>) {
        val keys = items.filter { !it.downloaded && it.site != MaterialSite.LOCAL }
            .mapNotNull { m -> if (MaterialWorkTable.cleanWorkUrl(m.row).isNotBlank()) m.key else null }
        if (keys.isEmpty()) {
            toast("没有可下载的作品")
            return
        }
        downloadPrompt.request(keys.size, items.all { it.isAlbum }) {
            store.enqueueMissingKeys(keys)
            MaterialTransferService.startBackfill(context, keys, it)
            toast("已提交 ${keys.size} 条下载任务")
        }
    }

    BackHandler {
        if (selecting) {
            selecting = false
            selectedKeys = emptySet()
        } else onBack()
    }

    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        // Top bar: Back | Title (clickable -> Task Details) | View Toggle (6A) | Export CSV
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onBack)
            Text(
                "${locale.text("bkcut.material.table")} · ${shown.size} ▾",
                style = ConcatType.title,
                color = ConcatColors.fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(Radii.sm))
                    .clickable { showTasksSheet = true }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
            )
            TextButton(onClick = { wideGridMode = !wideGridMode }) {
                Text(if (wideGridMode) "列表" else "横表", color = ConcatColors.fgMuted)
            }
            TextButton(
                enabled = shown.isNotEmpty() && !filter.isTrash && !exporting,
                onClick = {
                    val target = if (selecting) chosenItems else shown
                    if (target.isEmpty()) {
                        toast("请先选择要导出的作品")
                        return@TextButton
                    }
                    withWritePermission {
                        exporting = true
                        scope.launch {
                            val msg = withContext(Dispatchers.IO) {
                                runCatching {
                                    MaterialWorkTable.exportCsvToDownloads(context.contentResolver, target.map { it.row })
                                    "已导出 ${target.size} 条至 Download/BK CUT/"
                                }.getOrElse { "导出失败：${it.message}" }
                            }
                            exporting = false
                            toast(msg)
                        }
                    }
                },
            ) {
                Text(locale.text("bkcut.material.exportCsv"), color = ConcatColors.accent)
            }
        }

        // Action row: Import / Share / Backfill
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            GhostButton(locale.text("bkcut.material.importList"), onClick = { importPicker.launch(arrayOf("*/*")) }, height = 36.dp)
            GhostButton(
                locale.text("bkcut.material.shareList"),
                enabled = shown.isNotEmpty() && !filter.isTrash,
                onClick = {
                    val target = if (selecting) chosenItems else shown
                    if (target.isEmpty()) toast("请先选择要分享的作品")
                    else onOpenShare(target.map { it.key })
                },
                height = 36.dp,
            )
            val backfillLabel = when {
                selecting -> if (filter.isTrash) "管理所选" else "下载所选"
                filter.isTrash -> "回收站"
                pausingBackfill -> "正在暂停…"
                runningBackfill -> locale.text("bkcut.material.pauseBackfill")
                scopedPendingKeys.isNotEmpty() -> locale.text("bkcut.material.resumeBackfill", scopedPendingKeys.size.toString())
                missingWorks.isNotEmpty() -> "${locale.text("bkcut.material.backfill")} ${missingWorks.size}"
                else -> locale.text("bkcut.material.backfill")
            }
            AccentButton(
                backfillLabel,
                enabled = if (selecting) chosenItems.isNotEmpty()
                else !filter.isTrash && !pausingBackfill && (runningBackfill || scopedPendingKeys.isNotEmpty() || missingWorks.isNotEmpty()),
                height = 36.dp,
                modifier = Modifier.weight(1f),
                onClick = {
                    if (selecting) {
                        if (filter.isTrash) cleanTarget = chosenItems to true
                        else {
                            downloadBatch(chosenItems)
                            selecting = false
                            selectedKeys = emptySet()
                        }
                    } else if (runningBackfill) {
                        MaterialTransferService.pause(context, pendingGroups)
                    } else {
                        val targetKeys = scopedPendingKeys.ifEmpty { missingWorks.map { it.key } }
                        val retries = targetKeys.mapNotNull { jobsByKey[it]?.takeIf { job -> job.retryable } }
                        val fresh = targetKeys.filterNot { it in jobsByKey }
                        fun resumeExisting() {
                            if (retries.isNotEmpty()) MaterialTransferService.retry(context, retries)
                        }
                        if (fresh.isEmpty()) resumeExisting()
                        else {
                            val freshSet = fresh.toHashSet()
                            val imagesOnly = missingWorks.filter { it.key in freshSet }.all { it.isAlbum }
                            downloadPrompt.request(fresh.size, imagesOnly) {
                                resumeExisting()
                                store.enqueueMissingKeys(fresh)
                                MaterialTransferService.startBackfill(context, fresh, it)
                            }
                        }
                    }
                },
            )
        }

        if (ui.statusText.isNotBlank() || ui.lastResult.isNotBlank()) {
            Text(
                ui.statusText.ifBlank { ui.lastResult },
                style = ConcatType.caption,
                color = ConcatColors.fgMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showTasksSheet = true }
                    .padding(horizontal = Spacing.lg, vertical = 2.dp),
            )
        }

        // Shared WorkBoard header (1:1 0.9.26 TableActivity)
        Box(Modifier.fillMaxWidth().padding(horizontal = Spacing.md)) {
            MaterialWorkBoardHeader(
                filter = filter,
                resultCount = shown.size,
                pendingLinkCount = pendingLinkCount,
                selecting = selecting,
                onSelectQuick = { qIdx ->
                    filter = if (qIdx == MaterialFilterState.QUICK_TRASH) MaterialFilterState(quick = qIdx) else filter.copy(quick = qIdx)
                    selectedKeys = emptySet()
                },
                onOpenPendingLinks = { showPendingLinksSheet = true },
                onResetAll = {
                    filter = MaterialFilterState()
                    selectedKeys = emptySet()
                },
                onOpenSort = { showSortSheet = true },
                onOpenFilter = { showFilterSheet = true },
                onEnterSelection = { selecting = true },
            )
        }

        // Content: Default 0.9.26 vertical summary list OR toggleable horizontal grid (Decision 6A)
        if (wideGridMode) {
            val hScroll = rememberScrollState()
            Column(Modifier.weight(1f).fillMaxWidth().horizontalScroll(hScroll)) {
                Row(Modifier.background(ConcatColors.launchRaised).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (selecting) Spacer(Modifier.width(48.dp))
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
                    items(shown, key = { it.key }) { item ->
                        val isChecked = item.key in selectedKeys
                        Row(
                            Modifier
                                .background(if (isChecked) ConcatColors.accentSoft else Color.Transparent)
                                .border(0.5.dp, ConcatColors.line)
                                .combinedClickable(
                                    onClick = {
                                        if (selecting) selectedKeys = if (isChecked) selectedKeys - item.key else selectedKeys + item.key
                                        else if (filter.isTrash) cleanTarget = listOf(item) to true
                                        else detailItem = item
                                    },
                                    onLongClick = {
                                        selecting = true
                                        selectedKeys = if (isChecked) selectedKeys - item.key else selectedKeys + item.key
                                    },
                                )
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (selecting) {
                                Checkbox(
                                    checked = isChecked,
                                    onCheckedChange = {
                                        selectedKeys = if (it) selectedKeys + item.key else selectedKeys - item.key
                                    },
                                )
                            }
                            MaterialWorkTable.COLUMNS.indices.forEach { idx ->
                                Text(
                                    if (MaterialWorkTable.KEYS[idx] == "state") jobsByKey[item.key]?.status
                                        ?: MaterialWorkTable.cell(item.row, idx) else MaterialWorkTable.cell(item.row, idx),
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
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = Spacing.md, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(shown, key = { it.key }) { item ->
                    val isChecked = item.key in selectedKeys
                    val thumbFile = item.thumbFile ?: item.coverFile
                    val bmp = rememberBoundedImageBitmap(thumbFile?.absolutePath, 160)
                    val (_, fullState) = item.statusBadge(jobsByKey[item.key])
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Radii.md))
                            .background(if (isChecked) ConcatColors.accentSoft else ConcatColors.launchPanel)
                            .border(1.dp, if (isChecked) ConcatColors.accent else ConcatColors.line, RoundedCornerShape(Radii.md))
                            .combinedClickable(
                                onClick = {
                                    if (selecting) selectedKeys = if (isChecked) selectedKeys - item.key else selectedKeys + item.key
                                    else if (filter.isTrash) cleanTarget = listOf(item) to true
                                    else detailItem = item
                                },
                                onLongClick = {
                                    selecting = true
                                    selectedKeys = if (isChecked) selectedKeys - item.key else selectedKeys + item.key
                                },
                            )
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = isChecked,
                            onCheckedChange = {
                                selecting = true
                                selectedKeys = if (it) selectedKeys + item.key else selectedKeys - item.key
                            },
                        )
                        Box(
                            Modifier
                                .width(40.dp)
                                .height(54.dp)
                                .clip(RoundedCornerShape(Radii.xs))
                                .background(ConcatColors.launchRaised),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (bmp != null) Image(bmp, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                            else ConcatIcon(ConcatIcons.Film, tint = ConcatColors.fgDim, size = 16.dp)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                (if (item.favorite) "★ " else "") + item.title,
                                style = ConcatType.body,
                                color = ConcatColors.fg,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${item.author} · ♥ ${MaterialItem.formatMetric(item.likes)} · $fullState",
                                style = ConcatType.caption,
                                color = ConcatColors.fgMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        if (selecting) {
            MaterialSelectionBar(
                totalCount = shown.size,
                selectedCount = chosenItems.size,
                isTrash = filter.isTrash,
                restricted = filter.restricted,
                onToggleSelectAll = {
                    selectedKeys = if (chosenItems.size == shown.size && shown.isNotEmpty()) emptySet()
                    else shown.mapTo(linkedSetOf()) { it.key }
                },
                onOpenBatchActions = { showBatchToolsSheet = true },
                onPrimaryAction = {
                    if (chosenItems.isEmpty()) return@MaterialSelectionBar
                    if (filter.isTrash) cleanTarget = chosenItems to true
                    else {
                        downloadBatch(chosenItems)
                        selecting = false
                        selectedKeys = emptySet()
                    }
                },
                onCancel = {
                    selecting = false
                    selectedKeys = emptySet()
                },
            )
        }
    }

    var repair by remember { mutableStateOf<MaterialItem?>(null) }
    repair?.let { RepairShareSheet(it) { repair = null } }
    // Unified Detail ActionSheet (40 columns + personal fields + sources + download/browser/manage)
    detailItem?.let { selected ->
        val item = store.itemByKey(selected.key) ?: selected
        val task = jobsByKey[item.key]
        val sb = StringBuilder()
        for (i in MaterialWorkTable.KEYS.indices) {
            val v = MaterialWorkTable.cell(item.row, i)
            if (v.isNotEmpty()) sb.append(MaterialWorkTable.COLUMNS[i]).append("   ").append(v).append("\n\n")
        }
        for ((field, name) in listOf(
            "label" to "个人标签", "category" to "分类", "note" to "笔记",
            "previewStatus" to "预览", "previewReason" to "补全说明", "failure" to "失败原因",
        )) {
            val v = item.personal.optString(field)
            if (v.isNotEmpty()) sb.append(name).append("   ").append(v).append("\n\n")
        }
        val sources = Origins.read(item.personal)
        sources.forEachIndexed { idx, src ->
            sb.append("来源 ").append(idx + 1).append(" · ").append(Origins.describe(src, true)).append("\n\n")
        }
        val canBrowser = !filter.isTrash && task?.live != true && task?.ready == null && !item.downloaded && !item.isAlbum &&
            item.site != MaterialSite.LOCAL && item.row.optString("mediaType") !in setOf("单图", "图集", "图文", "轮播") &&
            !item.row.optString("url").contains("/note/")
        MaterialActionSheet(title = "作品详情", subtitle = item.title, onDismiss = { detailItem = null }) {
            if (!filter.isTrash && !item.downloaded && task?.live != true && task?.ready == null && item.site != MaterialSite.LOCAL) {
                SheetOptionRow(if (filter.restricted) "联网下载此条" else "下载此条", icon = ConcatIcons.Import, accent = true) {
                    if (task != null && task.retryable) MaterialTransferService.retry(context, listOf(task))
                    else downloadPrompt.request(imagesOnly = item.isAlbum) { MaterialTransferService.submitLink(context, MaterialWorkTable.cleanWorkUrl(item.row), it) }
                    detailItem = null
                }
            }
            if (canBrowser) {
                if (item.site == MaterialSite.KS) SheetOptionRow("补充分享链接", ConcatIcons.Link) {
                    detailItem = null
                    repair = item
                }
                SheetOptionRow("浏览器识别", icon = ConcatIcons.Search) {
                    detailItem = null
                    onBrowser(item.site.canonicalWorkUrl(item.workId))
                }
            }
            if (!filter.isTrash) {
                SheetOptionRow("整理标签和分类", icon = ConcatIcons.Tag) {
                    detailItem = null
                    labelEditItems = listOf(item)
                }
            }
            SheetOptionRow(if (filter.isTrash) "管理回收站项目" else "清理或移入回收站", icon = ConcatIcons.Trash, danger = true) {
                detailItem = null
                cleanTarget = listOf(item) to filter.isTrash
            }
            SheetDivider()
            SheetNote(sb.toString().trim())
        }
    }

    if (showSortSheet) {
        MaterialSortSheet(filter.sort, filter.asc, { s, a -> filter = filter.copy(sort = s, asc = a) }) { showSortSheet = false }
    }
    if (showFilterSheet) {
        MaterialFilterSheet(
            current = filter,
            allWorks = ui.allWorks,
            trash = ui.trash,
            jobsByKey = jobsByKey,
            speechMatchedKeys = speechMatchedKeys,
            onApply = { filter = it; selectedKeys = emptySet() },
            onReset = { filter = MaterialFilterState(); selectedKeys = emptySet() },
            onDismiss = { showFilterSheet = false },
        )
    }
    if (showTasksSheet) {
        MaterialTaskCenterDialog(store = store, scopedWorks = shown) { showTasksSheet = false }
    }
    if (showPendingLinksSheet) {
        MaterialPendingLinksSheet(
            store = store,
            onDismiss = { showPendingLinksSheet = false },
            onOpenProfileProbe = onOpenProfileProbe,
            onOpenBrowser = onBrowser,
            onToast = ::toast,
        )
    }
    if (showBatchToolsSheet && chosenItems.isNotEmpty()) {
        MaterialBatchToolsSheet(
            items = chosenItems,
            restricted = filter.restricted,
            isTrash = filter.isTrash,
            onDismiss = { showBatchToolsSheet = false },
            onDownloadSelected = { downloadBatch(chosenItems); selecting = false; selectedKeys = emptySet() },
            onCompleteMetadata = { force ->
                scope.launch {
                    val msg = withContext(Dispatchers.IO) { store.refreshMetadata(chosenItems, force, false) }
                    toast(msg)
                }
                selecting = false; selectedKeys = emptySet()
            },
            onToggleFavorite = { star ->
                scope.launch {
                    val res = withContext(Dispatchers.IO) { runCatching { store.organize(chosenItems, star = star) } }
                    res.onSuccess {
                        toast(if (star) "已收藏" else "已取消收藏")
                        selecting = false; selectedKeys = emptySet()
                    }.onFailure { err ->
                        toast(err.message ?: "收藏操作失败")
                    }
                }
            },
            onOpenLabels = { labelEditItems = chosenItems },
            onShareSelected = { onOpenShare(chosenItems.map { it.key }); selecting = false; selectedKeys = emptySet() },
            onSendToQuickCut = onSendToQuickCut?.let { cb ->
                {
                    val paths = chosenItems.flatMap { it.editableMediaPaths }
                    if (paths.isNotEmpty()) {
                        if (chosenItems.none { it.isAlbum }) onVideo(VideoRequest(paths, VideoAction.QUICK))
                        else cb(paths, chosenItems.firstOrNull()?.studyDraft?.ifBlank { chosenItems.first().originalCaption }, null)
                        selecting = false; selectedKeys = emptySet()
                    } else toast("所选作品暂无已下载原片")
                }
            },
            onSendToEdit = onSendToEdit?.let { cb ->
                {
                    val paths = chosenItems.flatMap { it.editableMediaPaths }
                    if (paths.isNotEmpty()) {
                        if (chosenItems.none { it.isAlbum }) onVideo(VideoRequest(paths, VideoAction.EDIT))
                        else cb(paths, null)
                        selecting = false; selectedKeys = emptySet()
                    } else toast("所选作品暂无已下载原片")
                }
            },
            onOpenClean = { cleanTarget = chosenItems to filter.isTrash },
        )
    }
    labelEditItems?.let { items ->
        MaterialLabelEditSheet(items, store, { labelEditItems = null }) {
            toast(it); selecting = false; selectedKeys = emptySet()
        }
    }
    cleanTarget?.let { (items, isTrashList) ->
        MaterialCleanSheet(items, isTrashList, store, { cleanTarget = null }) {
            toast(it); selecting = false; selectedKeys = emptySet()
        }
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
    val selectedKeySet = remember(route.selectedKeys) { route.selectedKeys.toSet() }
    val withWritePermission = rememberMaterialWritePermission()
    val records = remember(ui.allWorks, ui.trash, ui.pendingLinks, route, selectedKeySet) {
        val works = if (route.history) ui.allWorks + ui.trash else ui.allWorks
        val records = works.filter { item ->
            (!route.history || item.site != MaterialSite.LOCAL) &&
                (selectedKeySet.isEmpty() || item.key in selectedKeySet) &&
                (route.singleKey.isEmpty() || item.key == route.singleKey) &&
                (route.creatorKey.isEmpty() || item.creatorKey == route.creatorKey)
        }.associateTo(linkedMapOf()) { it.key to it.row }
        if (route.history) for (link in ui.pendingLinks) {
            records[link] = MaterialWorkTable.pendingRow(link)
        }
        records
    }
    val candidates = remember(records, siteScope) {
        if (siteScope.isEmpty()) records else records.filterValues { MaterialSite.fromCode(it.optString("site"))?.code == siteScope }
    }
    // Only initialize once. Neither a library refresh nor changing a filter grants
    // permission to reselect a previously unchecked record.
    var selected by remember(route) {
        mutableStateOf(records.filterValues { row ->
            route.history || selectedKeySet.isNotEmpty() || row.optString("state") == "已下载" || route.singleKey.isNotEmpty()
        }.keys.toSet())
    }
    val checked = remember(selected, candidates) { candidates.keys.intersect(selected) }
    fun select(key: String, value: Boolean) { selected = if (value) selected + key else selected - key }
    var busy by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    fun shareAs(asZip: Boolean, save: Boolean = false) {
        val rows = checked.mapNotNull(candidates::get)
        if (rows.isEmpty()) return
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (save) {
                        MaterialWorkTable.exportCsvToDownloads(context.contentResolver, rows)
                        null
                    } else store.buildShareChooserIntent(rows, asZip, locale.text("bkcut.material.shareList"))
                }
            }
            busy = false
            result.onSuccess { intent ->
                if (intent != null) context.startActivity(intent)
                else Toast.makeText(context, "已导出 ${rows.size} 条至 Download/BK CUT/", Toast.LENGTH_LONG).show()
            }
                .onFailure { err -> Toast.makeText(context, err.message ?: "生成清单失败", Toast.LENGTH_LONG).show() }
        }
    }

    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(horizontal = Spacing.lg)) {
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onBack)
            Text(if (route.history) "全部链接清单" else locale.text("bkcut.material.shareList"), style = ConcatType.title, color = ConcatColors.fg, modifier = Modifier.weight(1f))
            TextButton(enabled = !busy && checked.isNotEmpty(), onClick = {
                withWritePermission { shareAs(false, save = true) }
            }) { Text("导出 CSV", color = ConcatColors.accent) }
            TextButton(onClick = {
                val allSelected = checked.size == candidates.size && candidates.isNotEmpty()
                selected = if (allSelected) selected - candidates.keys else selected + candidates.keys
            }) {
                Text(if (checked.size == candidates.size && candidates.isNotEmpty()) "取消全选" else "全选", color = ConcatColors.accent)
            }
        }
        if (route.singleKey.isEmpty() && route.creatorKey.isEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoiceChip(locale.text("bkcut.material.all"), selected = siteScope == "", onClick = { siteScope = "" })
                for (s in MaterialSite.entries.filterNot { it == MaterialSite.LOCAL }) {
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
            items(candidates.entries.toList(), key = { it.key }) { item ->
                val isChecked = item.key in checked
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radii.md))
                        .background(ConcatColors.launchPanel)
                        .clickable { select(item.key, !isChecked) }
                        .padding(horizontal = Spacing.md, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = isChecked, onCheckedChange = { select(item.key, it) })
                    Spacer(Modifier.width(Spacing.sm))
                    Column(Modifier.weight(1f)) {
                        val row = item.value
                        Text(row.optString("title").ifBlank { item.key }, style = ConcatType.body, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOf(row.optString("author"), row.optString("site"), row.optString("state")).filter { it.isNotBlank() }.joinToString(" · "), style = ConcatType.caption, color = ConcatColors.fgDim)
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
    val downloadPrompt = rememberDownloadPrompt()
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
                    "共 ${p.parsed.items.size + p.parsed.pendingLinks.size} 条 · 新增 ${p.added} · 更新 ${p.updated} · 待解析 ${p.parsed.pendingLinks.size} · 本机已有 ${p.alreadyLocal} · 待补下载 ${p.missingCount}",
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
                if (p.inTrash > 0) Text("回收站中的 ${p.inTrash} 条将跳过，请先恢复后再导入。", style = ConcatType.caption, color = ConcatColors.warn)
                val entries = remember(p) { p.parsed.items.entries.toList() }
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(p.parsed.pendingLinks.toList(), key = { it }) { link ->
                        Text("待解析 · $link", style = ConcatType.caption, color = ConcatColors.fgMuted)
                    }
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
                                try {
                                    withContext(Dispatchers.IO) { store.commitImport(p.parsed, queueMissing = false) }
                                    onDone(true)
                                } catch (e: Exception) {
                                    Toast.makeText(context, e.message ?: "导入失败", Toast.LENGTH_LONG).show()
                                } finally {
                                    committing = false
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    if (p.missingCount > 0) {
                        AccentButton(
                            locale.text("bkcut.material.importAndDownload", p.missingCount.toString()),
                            enabled = !committing,
                            onClick = { downloadPrompt.request(p.missingCount) { options ->
                                committing = true
                                scope.launch {
                                    try {
                                        val queued = withContext(Dispatchers.IO) { store.commitImport(p.parsed, queueMissing = true) }
                                        if (queued.isNotEmpty()) MaterialTransferService.startBackfill(context, queued, options)
                                        onDone(true)
                                    } catch (e: Exception) {
                                        Toast.makeText(context, e.message ?: "导入失败", Toast.LENGTH_LONG).show()
                                    } finally {
                                        committing = false
                                    }
                                }
                            } },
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
    route: MaterialRoute.ProfileProbe,
    onBack: () -> Unit,
    onOpenLogin: (MaterialSite) -> Unit,
) {
    val downloadPrompt = rememberDownloadPrompt()
    val context = LocalContext.current
    val locale = LocalMobileLocale.current
    val parsed = route.home
    val scan = route.scan
    if (parsed == null || scan == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val site = parsed.site
    val probeScript = remember {
        runCatching { context.assets.open("bkcut-material-profile.js").bufferedReader().use { it.readText() } }.getOrDefault("")
    }
    var scanning by remember { mutableStateOf(false) }
    var pageFailed by remember(route) { mutableStateOf(route.rateLimited && route.retryAt > android.os.SystemClock.elapsedRealtime()) }
    var limitUntil by route::retryAt
    var rateLimited by route::rateLimited
    var desktopMode by remember(route) {
        mutableStateOf(route.desktop ?: if (site == MaterialSite.KS) !scan.mobileShare else context.desktopWeb(site))
    }
    var showResults by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("正在读取${site.labelZh}主页") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val discoveredLinks = route.cards
    val selectedLinks = route.selected
    val store = context.concat.materials
    val library by store.state.collectAsStateWithLifecycle()
    val downloaded = remember(library.downloadedWorks) { library.downloadedWorks.mapTo(hashSetOf()) { it.key } }
    val pending = discoveredLinks.filterNot { it.key in downloaded }

    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
        if (scanning) {
            scanning = false
            statusText = "离开主页，已暂停"
        }
    }
    LaunchedEffect(scanning, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (!scanning) return@LaunchedEffect
        val before = discoveredLinks.size
        scan.begin()
        var waits = 0
        while (scanning) {
            if (wv.progress < 80 || !scan.sameProfile(wv.url)) {
                if (++waits > 25) {
                    statusText = "请等待原主页加载完成再试"
                    break
                }
                delay(800)
                continue
            }
            waits = 0
            val raw = withTimeoutOrNull(8_000) {
                suspendCancellableCoroutine<String?> { token ->
                    wv.evaluateJavascript(probeScript) { if (token.isActive) token.resume(it) }
                }
            }
            if (!scanning || webViewRef !== wv) return@LaunchedEffect
            val data = runCatching {
                val decoded = if (raw?.startsWith("\"") == true) JSONTokener(raw).nextValue().toString() else raw.orEmpty()
                JSONObject(decoded)
            }.getOrNull()
            if (data == null || !scan.sameProfile(wv.url)) {
                statusText = "无法读取原主页，已暂停"
                break
            }
            val step = scan.read(data)
            discoveredLinks.addAll(step.added)
            val summary = "${site.code} desktop=$desktopMode cards=${data.optInt("cards")} rendered=${data.optBoolean("rendered")} " +
                "reported=${data.optInt("reported")} items="+(data.optJSONArray("items")?.length() ?: 0)+
                " added="+step.added.size+" total="+discoveredLinks.size+
                " scroll="+data.optInt("scroll",-1)+" height="+data.optInt("height",-1)+
                " gate="+data.optInt("gate")+" end="+data.optBoolean("end")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                MaterialDiagnostics.event("profile.scan",summary)
            }
            if (!scanning || webViewRef !== wv) return@LaunchedEffect
            statusText = "${step.stop ?: "正在探测"} · ${discoveredLinks.size} 条"
            if (step.stop != null) break
            if (scan.sameProfile(wv.url) && data.optJSONArray("items")?.length() != 0) {
                wv.evaluateJavascript(
                    "(()=>{const t=window.__materialPostScrollTarget;if(t&&t.isConnected&&window.__materialPostPage===location.href&&!document.hidden)t.scrollBy(0,Math.max(180,t.clientHeight*0.83))})()",
                    null,
                )
            }
            delay(3000)
        }
        store.captureEvent(app.concat.editor.material.TaskEvent.PROBE,site.code,discoveredLinks.size-before,statusText,scan.batch)
        scanning = false
        if (discoveredLinks.isNotEmpty()) showResults = true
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
            Text(statusText, style = ConcatType.label, color = ConcatColors.fg, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = { showResults = !showResults }) {
                Text(if (showResults) "网页" else "作品(${discoveredLinks.size})", color = ConcatColors.accent)
            }
            TextButton(onClick = {
                if (android.os.SystemClock.elapsedRealtime() < limitUntil) return@TextButton
                scanning = false
                pageFailed = false
                desktopMode = !desktopMode
                route.desktop = desktopMode
                showResults = false
                statusText = "正在读取${site.labelZh}主页"
                if (site != MaterialSite.KS) context.saveDesktopWeb(site, desktopMode)
                webViewRef?.let { configureWebView(it, desktopMode); it.loadUrl(scan.entryUrl(desktopMode)) }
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
                                if (scan.sameProfile(req.url.toString())) return false
                                if (req.url.path?.contains("login", ignoreCase = true) == true) {
                                    scanning = false
                                    statusText = "请点账号登录后返回主页"
                                }
                                return true
                            }
                            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                if (!request.isForMainFrame || !scan.sameProfile(request.url.toString())) return
                                scanning = false
                                rateLimited = false
                                statusText = describeWebError(error)
                                limitUntil = android.os.SystemClock.elapsedRealtime() + 10_000L
                                pageFailed = error.errorCode != WebViewClient.ERROR_FAILED_SSL_HANDSHAKE
                                store.captureEvent(app.concat.editor.material.TaskEvent.PROBE,site.code,0,statusText,scan.batch)
                            }
                            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                                if (!request.isForMainFrame || !scan.sameProfile(request.url.toString())) return
                                scanning = false
                                statusText = when (errorResponse.statusCode) {
                                    401,403 -> "请登录或验证"
                                    429 -> "平台限流，请稍后再试"
                                    else -> "主页加载失败"
                                }
                                rateLimited = errorResponse.statusCode == 429
                                if (rateLimited) {
                                    val retry = errorResponse.responseHeaders?.entries
                                        ?.firstOrNull { it.key.equals("Retry-After",ignoreCase = true) }
                                        ?.value?.toLongOrNull()?.coerceIn(60L,86400L) ?: 60L
                                    limitUntil = android.os.SystemClock.elapsedRealtime()+retry*1000L
                                }
                                pageFailed = errorResponse.statusCode >= 500 || errorResponse.statusCode == 429
                                store.captureEvent(app.concat.editor.material.TaskEvent.PROBE,site.code,0,statusText,scan.batch)
                            }
                            override fun onPageFinished(view: WebView, url: String) {
                                if (!scanning && !pageFailed && scan.sameProfile(url) && statusText.startsWith("正在读取")) {
                                    statusText = if (discoveredLinks.isEmpty()) "点探测读取作品"
                                        else "已保留 ${discoveredLinks.size} 条，可继续探测"
                                }
                            }
                        }
                        if (pageFailed) statusText = "平台限流，请稍后重载"
                        else loadUrl(scan.entryUrl(desktopMode))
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
                    items(discoveredLinks, key = { it.key }) { card ->
                        val link = card.key
                        val local = link in downloaded
                        val title = if (local) "已下载 · ${card.title}" else card.title
                        val picked = !local && link in selectedLinks
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radii.md))
                                .background(ConcatColors.launchPanel)
                                .clickable(enabled = !local) { if (picked) selectedLinks.remove(link) else selectedLinks.add(link) }
                                .padding(Spacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = picked, enabled = !local, onCheckedChange = { if (it) selectedLinks.add(link) else selectedLinks.remove(link) })
                            Spacer(Modifier.width(Spacing.sm))
                            Text(title, style = ConcatType.body, color = ConcatColors.fg, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().background(ConcatColors.launchPanel).padding(Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProfileAction("账号", Modifier.weight(1f)) { scanning = false; onOpenLogin(site) }
            ProfileAction(if (pageFailed) "重载" else if (scanning) "暂停" else if (discoveredLinks.isEmpty()) "探测" else "继续",
                Modifier.weight(1f),
                onClick = {
                    if (android.os.SystemClock.elapsedRealtime() < limitUntil) {
                        if (rateLimited) statusText = "平台限流，请稍后再试"
                        else Toast.makeText(context,"请检查网络，10 秒后可手动重载",Toast.LENGTH_SHORT).show()
                        return@ProfileAction
                    }
                    if (pageFailed) {
                        pageFailed = false
                        statusText = "正在读取主页"
                        webViewRef?.loadUrl(scan.entryUrl(desktopMode))
                        return@ProfileAction
                    }
                    if (scanning) {
                        statusText = "手动暂停 · "+discoveredLinks.size+" 条"
                        store.captureEvent(app.concat.editor.material.TaskEvent.PROBE,site.code,discoveredLinks.size,statusText,scan.batch)
                    }
                    scanning = !scanning
                    if (scanning) statusText = "正在探测 · 每批最多 50 条"
                    showResults = !scanning && discoveredLinks.isNotEmpty()
                })
            val allPicked = pending.isNotEmpty() && pending.all { it.key in selectedLinks }
            ProfileAction(if (allPicked) "取消" else "全选", Modifier.weight(1f), enabled = pending.isNotEmpty()) {
                selectedLinks.clear()
                if (!allPicked) selectedLinks.addAll(pending.map { it.key })
                showResults = true
            }
            val chosen = pending.filter { it.key in selectedLinks }
            ProfileAction("收录", Modifier.weight(1f), enabled = chosen.isNotEmpty()) {
                scanning=false
                MaterialTransferService.submitProfile(context,chosen,download=false)
                onBack()
            }
            ProfileAction(
                if (chosen.isEmpty()) "下载" else "下载(${chosen.size})",
                Modifier.weight(1.6f),
                enabled = chosen.isNotEmpty(),
                primary = true,
                onClick = {
                    scanning = false
                    downloadPrompt.request(chosen.size) {
                        MaterialTransferService.submitProfile(context, chosen, options = it)
                        onBack()
                    }
                },
            )
        }
    }
}

@Composable
private fun ProfileAction(text: String, modifier: Modifier, enabled: Boolean = true, primary: Boolean = false, onClick: () -> Unit) {
    val accent = enabled && primary
    Box(
        modifier.height(42.dp).clip(CircleShape)
            .background(if (accent) ConcatColors.accent else ConcatColors.raised)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = ConcatType.label.copy(fontSize = 14.sp), maxLines = 1,
            color = if (accent) ConcatColors.onAccent else if (enabled) ConcatColors.fg else ConcatColors.fgDim)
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
    var hostLabel by remember(site) { mutableStateOf(site.labelZh) }
    var loginWebView by remember { mutableStateOf<WebView?>(null) }
    var retryAt by remember(site) { mutableStateOf<Long?>(null) }
    var connectionFailed by remember(site) { mutableStateOf(false) }
    var firstEntry by remember(site) { mutableStateOf(true) }
    var desktop by remember(site) { mutableStateOf(context.desktopWeb(site)) }
    // Sign in on the content site first so its own web session is established.
    var entry by remember(site) { mutableStateOf(if (site == MaterialSite.KS) site.homePage else site.loginPage) }
    var pageLoading by remember(site) { mutableStateOf(false) }
    var observedSession by remember(site) { mutableStateOf<Boolean?>(null) }
    var status by remember(site) {
        mutableStateOf(
            if (desktop) "正在加载电脑版登录页…（默认扫码，可切手机号/验证码登录）"
            else "正在加载登录页…",
        )
    }
    fun load(url: String, mode: Boolean = desktop) {
        val wait = (retryAt ?: 0L) - android.os.SystemClock.elapsedRealtime()
        if (wait > 0 && !(connectionFailed && url != entry)) {
            Toast.makeText(context, "${(wait+999L)/1000L} 秒后可重载", Toast.LENGTH_SHORT).show()
            return
        }
        connectionFailed = false
        firstEntry = false
        desktop = mode
        context.saveDesktopWeb(site, mode)
        entry = url
        loginWebView?.let {
            it.stopLoading()
            configureWebView(it, mode)
            it.loadUrl(url)
        }
    }

    fun sessionHint(found: Boolean) = when {
        found -> "检测到登录记录，请在网页确认账号后点完成"
        site == MaterialSite.KS -> "请在快手网页点登录，确认头像后点完成。也可切换登录入口"
        else -> "请在网页内登录，完成后点右上角「完成」"
    }
    // The HTML shell can finish while the scripts for the login form fail to load.
    // Only ask about visible controls, never their values or the contents of the page.
    LaunchedEffect(site, loginWebView, pageLoading, observedSession, entry) {
        val view = loginWebView ?: return@LaunchedEffect
        if (site != MaterialSite.KS || pageLoading || observedSession != false) return@LaunchedEffect
        val current = view.url
        delay(3000)
        if (view !== loginWebView || view.url != current || pageLoading || observedSession != false) return@LaunchedEffect
        view.evaluateJavascript("""Array.from(document.querySelectorAll(
            'button,input:not([type=hidden]),a[href],iframe,canvas,[role=button],img'
        )).some(el => {
            const r = el.getBoundingClientRect()
            return r.width > 4 && r.height > 4 && getComputedStyle(el).visibility === 'visible'
        })""") { visible ->
            if (view !== loginWebView || view.url != current || pageLoading || observedSession != false)
                return@evaluateJavascript
            if (visible == "false") {
                status = "快手登录页未显示可用控件，请检查网络后重载或切换入口"
                MaterialDiagnostics.event("login.empty", "KS desktop=$desktop")
            }
        }
    }
    LaunchedEffect(pageLoading, entry) {
        if (site == MaterialSite.KS && pageLoading) {
            delay(12_000)
            if (pageLoading) status = "网页加载较慢，若登录框未出现，请切换登录入口"
        }
    }
    // QR and modal logins can finish without a navigation or another onPageFinished.
    LaunchedEffect(site, loginWebView, pageLoading, observedSession) {
        if (site != MaterialSite.KS || loginWebView == null || pageLoading || observedSession == null) return@LaunchedEffect
        while (true) {
            delay(1500)
            val found = withContext(Dispatchers.IO) { PlatformSession.hasSession(site) }
            if (observedSession != null && found != observedSession) {
                observedSession = found
                status = sessionHint(found)
                MaterialDiagnostics.event("login.change", "${site.code} session=$found")
            }
        }
    }

    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            MaterialDiagnostics.event("login.close", "${site.code} session=${PlatformSession.hasSession(site)}")
            context.concat.scope.launch(Dispatchers.IO) { CookieManager.getInstance().flush() }
        }
    }

    BackHandler(onBack = onDone)

    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm, vertical = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
            IconAction(ConcatIcons.ChevronLeft, locale.text("mobile.back"), onClick = onDone)
            Text(hostLabel, style = ConcatType.heading, color = ConcatColors.fg, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = { load(entry) }) { Text("重载",color = ConcatColors.accent) }
            TextButton(onClick = onDone) { Text(locale.text("bkcut.mobile.done"), color = ConcatColors.accent) }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChoiceChip("电脑版", desktop, { if (!desktop) load(entry, true) })
            ChoiceChip("手机版", !desktop, { if (desktop) load(entry, false) })
            if (site.homePage != site.loginPage) GhostButton(
                if (entry == site.loginPage) "从主页登录" else "切换登录入口",
                { load(if (entry == site.loginPage) site.homePage else site.loginPage) }, height = 32.dp)
        }
        Text(status, Modifier.padding(Spacing.sm), style = ConcatType.caption, color = ConcatColors.fgMuted)
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    configureWebView(this, desktop)
                    CookieManager.getInstance().setAcceptCookie(true)
                    isSaveEnabled = false
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            if (!request.isForMainFrame) return false
                            val raw = request.url.toString()
                            if (!raw.startsWith("https://", ignoreCase = true)) {
                                status = "已阻止跳转外部 App，请继续在网页内登录"
                                return true
                            }
                            val u = runCatching { URL(raw) }.getOrNull()
                            val ok = u != null && MaterialSite.permitted(u, site.loginDomains)
                            if (!ok && request.hasGesture()) {
                                status = "请在平台网页内登录，如提示打开 App 可切换电脑版"
                            }
                            return !ok
                        }

                        override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                            observedSession = null
                            val u = runCatching { URL(url) }.getOrNull()
                            if (u == null || !MaterialSite.permitted(u, site.loginDomains)) {
                                pageLoading = false
                                view.stopLoading()
                                status = "跳转受限，请使用平台站内登录"
                            } else {
                                retryAt = null
                                pageLoading = true
                                hostLabel = u.host
                                status = "正在加载网页…"
                                MaterialDiagnostics.event("login.start", "${site.code} host=${u.host} desktop=$desktop webview=${WebView.getCurrentWebViewPackage()?.versionName}")
                            }
                        }

                        override fun onPageFinished(view: WebView, url: String) {
                            if (view.url != url || !pageLoading) return
                            firstEntry = false
                            pageLoading = false
                            // Return only a boolean. Never read account fields or send page content to the log.
                            view.evaluateJavascript("""document.contentType === "application/json" ||
                                Array.from(document.scripts).some(s => s.type === "application/json" &&
                                s.textContent.includes('"pageID":"httpErrorPage"'))""") { failed ->
                                if (view !== loginWebView || view.url != url) return@evaluateJavascript
                                val session = PlatformSession.hasSession(site)
                                MaterialDiagnostics.event("login.loaded", "${site.code} desktop=$desktop session=$session errorPage=$failed")
                                if (failed == "true") status = "平台返回错误页，请检查网络或切换入口后重试"
                                else {
                                    observedSession = session
                                    status = sessionHint(session)
                                }
                            }
                        }

                        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                            if (!request.isForMainFrame) return
                            pageLoading = false
                            connectionFailed = error.errorCode in listOf(WebViewClient.ERROR_CONNECT, WebViewClient.ERROR_TIMEOUT,
                                WebViewClient.ERROR_HOST_LOOKUP, WebViewClient.ERROR_IO)
                            status = describeWebError(error) + if (site == MaterialSite.KS && connectionFailed) "，请切换登录入口" else "，请检查网络后重载"
                            MaterialDiagnostics.event("login.error", "${site.code} desktop=$desktop code=${error.errorCode} $status")
                            retryAt = when (error.errorCode) {
                                WebViewClient.ERROR_CONNECT, WebViewClient.ERROR_TIMEOUT, WebViewClient.ERROR_HOST_LOOKUP,
                                WebViewClient.ERROR_IO -> android.os.SystemClock.elapsedRealtime()+10_000L
                                else -> null
                            }
                            // Try the official account form once when the initial home request cannot
                            // connect. Never interrupt an ongoing login, retry a challenge or loop.
                            if (site == MaterialSite.KS && firstEntry && connectionFailed &&
                                request.url.toString() == site.homePage && entry == site.homePage) {
                                firstEntry = false
                                status = "快手主页连接失败，正在切换到账号登录页"
                                view.post {
                                    if (view === loginWebView && connectionFailed && entry == site.homePage)
                                        load(site.loginPage)
                                }
                            }
                        }

                        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                            if (!request.isForMainFrame) return
                            firstEntry = false
                            pageLoading = false
                            connectionFailed = false
                            retryAt = if (errorResponse.statusCode == 429) {
                                val seconds = errorResponse.responseHeaders?.entries
                                    ?.firstOrNull { it.key.equals("Retry-After", true) }?.value?.toLongOrNull()?.coerceIn(60,86400) ?: 60L
                                android.os.SystemClock.elapsedRealtime() + seconds * 1000L
                            } else null
                            MaterialDiagnostics.event("login.http", "${site.code} desktop=$desktop code=${errorResponse.statusCode}")
                            status = when(errorResponse.statusCode) {
                                401,403 -> "平台要求登录或验证"
                                429 -> "平台限流，已停止"
                                else -> "页面不可用"
                            }
                        }
                    }
                    loginWebView = this
                    loadUrl(entry)
                }
            },
            onRelease = { view ->
                if (loginWebView === view) loginWebView = null
                view.stopLoading()
                view.destroy()
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
internal fun configureWebView(view: WebView, desktop: Boolean) {
    CookieManager.getInstance().apply {
        setAcceptCookie(true)
        setAcceptThirdPartyCookies(view, true)
    }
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
        val ua = if (desktop) PlatformSession.DEFAULT_DESKTOP_UA else browserAgent(baseUa, false)
        if (desktop) PlatformSession.rememberDesktopAgent(ua)
        userAgentString = ua
    }
}

internal fun browserAgent(base: String, desktop: Boolean): String =
    if (!desktop) base else base.replaceFirst(Regex("\\(Linux;[^)]*\\)"), "(X11; Linux x86_64)")
        .replace(" Mobile ", " ").replace(" Version/4.0 ", " ")

internal fun android.content.Context.desktopWeb(site: MaterialSite): Boolean =
    getSharedPreferences("material-web", 0).getBoolean(site.code, site.defaultDesktopWeb)

private fun android.content.Context.saveDesktopWeb(site: MaterialSite, desktop: Boolean) {
    getSharedPreferences("material-web", 0).edit().putBoolean(site.code, desktop).apply()
}

// Only return constant labels. Chromium may include the page URL in a description.
private fun describeWebError(error: WebResourceError): String = when {
    error.errorCode == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "安全连接失败"
    error.errorCode == WebViewClient.ERROR_HOST_LOOKUP -> "域名解析失败"
    error.errorCode == WebViewClient.ERROR_TIMEOUT -> "连接超时"
    "ERR_CONNECTION_RESET" in error.description.toString() -> "网络连接被重置"
    "ERR_CONNECTION_CLOSED" in error.description.toString() -> "网络连接已关闭"
    else -> "网络连接失败"
}

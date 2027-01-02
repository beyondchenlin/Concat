// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.material.DownloadJob
import app.concat.editor.material.DownloadPhase
import app.concat.editor.material.MaterialBubbleService
import app.concat.editor.material.MaterialDiagnostics
import app.concat.editor.material.MaterialFilterState
import app.concat.editor.material.MaterialItem
import app.concat.editor.material.MaterialProfileScan
import app.concat.editor.material.hasCompleteOriginal
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.MaterialSourceParser
import app.concat.editor.material.MaterialTransferService
import app.concat.editor.material.MaterialWorkTable
import app.concat.editor.material.PlatformCookieCodec
import app.concat.editor.material.PlatformSession
import app.concat.editor.material.YtDlpFallbackEngine
import app.concat.editor.material.organize
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** Sub-routes owned by the Material Library workspace (hides bottom nav when non-null). */
sealed interface MaterialRoute {
    data class Analysis(
        val key: String = "",
        val model: String = "",
        val at: Long = -1,
        val initialTab: Int = 0, // 0 = 提取文案, 1 = 镜头分割
        val localUri: Uri? = null,
    ) : MaterialRoute

    data class Feed(
        val startKey: String,
        val siteFilter: String = "",
        val creatorKey: String = "",
        val byLikes: Boolean = false,
        val filter: MaterialFilterState? = null,
        val speechMatchedKeys: Set<String> = emptySet(),
        val speechExcludedKeys: Set<String> = emptySet(),
    ) : MaterialRoute

    data class Creator(val creatorKey: String, val anchorKey: String) : MaterialRoute
    // Survives the account screen, but never serialize signed card URLs or a WebView.
    class ProfileProbe(url: String) : MaterialRoute {
        internal val home = runCatching { MaterialSourceParser(url) }.getOrNull()?.takeIf { it.isProfile }
        internal val scan = home?.let(::MaterialProfileScan)
        internal val cards = mutableStateListOf<MaterialProfileScan.Card>()
        internal val selected = mutableStateListOf<String>()
        internal var desktop: Boolean? = null
        internal var retryAt = 0L
        internal var rateLimited = false
    }
    data class Login(val site: MaterialSite) : MaterialRoute
    data class Browser(val link: String) : MaterialRoute
    data class WorkTable(
        val initialFilter: MaterialFilterState? = null,
        val startSelecting: Boolean = false,
    ) : MaterialRoute

    data class ShareList(
        val singleKey: String = "",
        val creatorKey: String = "",
        val siteFilter: String = "",
        val selectedKeys: List<String> = emptyList(),
        val history: Boolean = false,
    ) : MaterialRoute

    data class ImportList(val uri: Uri) : MaterialRoute
}

/** Memory-safe bounded bitmap decoder preventing OOM on high-resolution photos and albums. */
internal fun decodeBoundedImageBitmap(path: String, maxDim: Int = 1440): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sample = 1
    while ((bounds.outWidth / sample) > maxDim || (bounds.outHeight / sample) > maxDim) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
}.getOrNull()



@Composable
fun MaterialLibraryScreen(
    onVideo: (VideoRequest) -> Unit,
    incomingLink: String?,
    onIncomingLinkConsumed: () -> Unit,
    onOpenRoute: (MaterialRoute) -> Unit,
    onSendToQuickCut: (mediaPaths: List<String>, copyText: String?, bgmPath: String?) -> Unit,
    onSendToEdit: (List<String>, String?) -> Unit,
) {
    val context = LocalContext.current
    val app = context.concat
    val store = app.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val jobs by store.downloads.jobs.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    val scope = rememberCoroutineScope()
    var section by rememberSaveable { mutableStateOf(MaterialSection.Video) }

    val prefs = remember { context.getSharedPreferences("bkcut-material-ui", Context.MODE_PRIVATE) }
    var tilesMode by rememberSaveable { mutableStateOf(prefs.getBoolean("tiles", false)) }
    fun toggleTiles() {
        tilesMode = !tilesMode
        prefs.edit().putBoolean("tiles", tilesMode).apply()
    }

    var linkText by rememberSaveable { mutableStateOf("") }
    var filter by remember { mutableStateOf(MaterialFilterState()) }
    var selecting by remember { mutableStateOf(false) }
    var selectedKeys by remember { mutableStateOf(emptySet<String>()) }

    // Pending auto-open into Editor / QuickCut after on-demand download finishes
    var pendingAutoAction by remember { mutableStateOf<Pair<String, VideoAction>?>(null) }
    var pendingAutoSeenLive by remember(pendingAutoAction) { mutableStateOf(false) }

    // Speech search hits synchronized with FilterPanel query terms (supports multi-word AND + exclude OR)
    var speechHits by remember { mutableStateOf<Map<String, Triple<String, Long, String>>>(emptyMap()) }
    var speechMatchedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var speechExcludedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(filter.q, filter.include, filter.exclude, ui.downloadedWorks.size) {
        if (!filter.searchesSpeech) {
            speechHits = emptyMap()
            speechMatchedKeys = emptySet()
            speechExcludedKeys = emptySet()
            return@LaunchedEffect
        }
        delay(180)
        val (snippets, matched, excluded) = querySpeechFilterMatches(
            app.api,
            ui.downloadedWorks,
            "${filter.q} ${filter.include}",
            filter.exclude,
        )
        speechHits = snippets
        speechMatchedKeys = matched
        speechExcludedKeys = excluded
    }

    // Auto-continue handled below after jobsByKey is computed.

    // Sheets & modal states
    var showLibraryTools by remember { mutableStateOf(false) }
    var showSortSheet by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var showTasksSheet by remember { mutableStateOf(false) }
    var showStorageSheet by remember { mutableStateOf(false) }
    var showPendingLinksSheet by remember { mutableStateOf(false) }
    var showAccountsSheet by remember { mutableStateOf(false) }
    var showBatchIntakeSheet by remember { mutableStateOf(false) }
    var showPersonalBackupSheet by remember { mutableStateOf(false) }
    var showBatchToolsSheet by remember { mutableStateOf(false) }

    var workToolsItem by remember { mutableStateOf<MaterialItem?>(null) }
    var labelEditItems by remember { mutableStateOf<List<MaterialItem>?>(null) }
    var cleanTarget by remember { mutableStateOf<Pair<List<MaterialItem>, Boolean>?>(null) }
    var album by remember { mutableStateOf<MaterialItem?>(null) }
    var audio by remember { mutableStateOf<MaterialItem?>(null) }
    val withWritePermission = rememberMaterialWritePermission()
    var coverPreview by remember { mutableStateOf<Pair<String, File>?>(null) }
    var detailItem by remember { mutableStateOf<MaterialItem?>(null) }
    var emptyTrashConfirm by remember { mutableStateOf(false) }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onOpenRoute(MaterialRoute.ImportList(uri))
    }
    val localVideoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            onOpenRoute(MaterialRoute.Analysis(localUri = uri, initialTab = 0))
        }
    }
    val saveLogLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                        it.write(store.buildDiagnosticsText())
                    }
                }.isSuccess
            }
            toast(if (ok) "日志已保存" else "日志保存失败")
        }
    }

    LaunchedEffect(incomingLink) {
        if (!incomingLink.isNullOrBlank()) {
            section = MaterialSection.Video
            linkText = incomingLink
            onIncomingLinkConsumed()
        }
    }

    LaunchedEffect(ui.pendingProfileUrl) {
        val url = ui.pendingProfileUrl
        if (!url.isNullOrBlank()) {
            store.setPendingProfile(null)
            onOpenRoute(MaterialRoute.ProfileProbe(url))
        }
    }

    val jobsByKey = remember(jobs) {
        jobs.values.filter { it.key.isNotBlank() }.associateBy { it.key }
    }
    val pendingLinkCount = remember(jobs, ui.pendingLinks) {
        val saved = ui.pendingLinks - jobs.values.map { it.link }.toSet()
        saved.size + jobs.values.count { it.key.isBlank() || it.phase == DownloadPhase.FAILED || it.phase == DownloadPhase.INTERRUPTED || it.phase == DownloadPhase.PAUSED }
    }

    LaunchedEffect(workToolsItem?.key, selecting, filter) {
        if (selecting || (workToolsItem != null && workToolsItem?.key != pendingAutoAction?.first)) {
            pendingAutoAction = null
        }
    }

    // Auto-continue into Editor / QuickCut once an on-demand download completes, or cancel if it fails/stops
    LaunchedEffect(ui.downloadedWorks, jobsByKey, pendingAutoAction) {
        val pending = pendingAutoAction ?: return@LaunchedEffect
        val ready = ui.downloadedWorks.firstOrNull { it.key == pending.first && it.downloaded }
        if (ready != null) {
            pendingAutoAction = null
            val paths = ready.editableMediaPaths
            if (paths.isNotEmpty()) {
                if (!ready.isAlbum) {
                    onVideo(VideoRequest(paths, pending.second, ready.key))
                } else if (pending.second == VideoAction.EDIT) {
                    onSendToEdit(paths, null)
                } else {
                    onSendToQuickCut(paths, ready.studyDraft.ifBlank { ready.originalCaption }, null)
                }
            }
            return@LaunchedEffect
        }
        val job = jobsByKey[pending.first]
        if (job?.live == true) {
            pendingAutoSeenLive = true
        } else if (
            job?.phase == DownloadPhase.FAILED ||
            job?.phase == DownloadPhase.PAUSED ||
            job?.phase == DownloadPhase.INTERRUPTED ||
            (pendingAutoSeenLive && job == null)
        ) {
            pendingAutoAction = null
        }
    }

    val filtered = remember(ui.allWorks, ui.trash, jobsByKey, filter, speechMatchedKeys, speechExcludedKeys) {
        filter.apply(ui.allWorks, ui.trash, jobsByKey, speechMatchedKeys, speechExcludedKeys)
    }

    // Keep selection coherent with visible items
    LaunchedEffect(filtered) {
        if (selectedKeys.isNotEmpty()) {
            val valid = filtered.mapTo(linkedSetOf()) { it.key }
            val next = selectedKeys.filterTo(linkedSetOf()) { it in valid }
            if (next.size != selectedKeys.size) selectedKeys = next
        }
    }

    BackHandler(enabled = section != MaterialSection.Video) { section = MaterialSection.Video }
    BackHandler(enabled = selecting && section == MaterialSection.Video) {
        selecting = false
        selectedKeys = emptySet()
    }

    val isProfileInput = remember(linkText) {
        val trimmed = linkText.trim()
        trimmed.isNotEmpty() && runCatching { MaterialSourceParser(trimmed).isProfile }.getOrDefault(false)
    }

    val downloadPrompt = rememberDownloadPrompt()
    fun submitLink() {
        val candidate = linkText.trim().ifEmpty { store.readClipboardText() }
        if (candidate.isBlank()) {
            toast(locale.text("bkcut.material.linkHint"))
            return
        }
        val parsed = runCatching { MaterialSourceParser(candidate) }.getOrNull()
        if (parsed != null && parsed.isProfile) {
            linkText = ""
            onOpenRoute(MaterialRoute.ProfileProbe(parsed.page.toString()))
            return
        }
        if (parsed == null) { toast("请粘贴有效的作品链接"); return }
        downloadPrompt.request {
            if (MaterialTransferService.submitLink(context, candidate, it)) linkText = ""
        }
    }

    fun toggleOverlay() {
        if (ui.overlayActive) {
            context.stopService(Intent(context, MaterialBubbleService::class.java))
            store.setOverlayActive(false)
        } else if (Settings.canDrawOverlays(context)) {
            context.startForegroundService(Intent(context, MaterialBubbleService::class.java))
        } else {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    fun downloadItems(items: List<MaterialItem>, singleDirect: Boolean = false, silent: Boolean = false,
                      onStarted: () -> Unit = {}) {
        val downloadable = items.filter { !it.downloaded && it.site != MaterialSite.LOCAL }
        if (downloadable.isEmpty()) {
            if (!silent) toast("没有可下载的作品")
            return
        }
        if (singleDirect && downloadable.size == 1) {
            val item = downloadable.first()
            val existingJob = jobsByKey[item.key]
            if (existingJob?.live == true) {
                onStarted(); return
            }
            if (existingJob != null && existingJob.retryable) {
                MaterialTransferService.retry(context, listOf(existingJob))
                if (!silent) toast("已开始重试下载")
                onStarted(); return
            }
            val url = MaterialWorkTable.cleanWorkUrl(item.row)
            if (url.isNotBlank()) {
                downloadPrompt.request(imagesOnly = item.isAlbum) {
                    if (MaterialTransferService.submitLink(context, url, it)) onStarted()
                }
                return
            }
        }
        val keys = downloadable.mapNotNull { m ->
            if (MaterialWorkTable.cleanWorkUrl(m.row).isNotBlank()) m.key else null
        }
        if (keys.isEmpty()) {
            toast("缺少可下载链接")
            return
        }
        downloadPrompt.request(keys.size, downloadable.all { it.isAlbum }) {
            store.enqueueMissingKeys(keys)
            MaterialTransferService.startBackfill(context, keys, it)
            onStarted()
        }
    }

    fun sendToEditorOrDownload(item: MaterialItem, target: VideoAction, audioMode: Boolean = false) {
        pendingAutoAction = null
        if (audioMode && item.audioLocalPath.isNotEmpty()) {
            if (target == VideoAction.QUICK) onSendToQuickCut(emptyList(), null, item.audioLocalPath)
            else onSendToEdit(listOf(item.audioLocalPath), null)
            return
        }
        if (item.downloaded && item.editableMediaPaths.isNotEmpty()) {
            if (!item.isAlbum) onVideo(VideoRequest(item.editableMediaPaths, target, item.key))
            else if (target == VideoAction.QUICK) {
                onSendToQuickCut(item.editableMediaPaths, item.studyDraft.ifBlank { item.originalCaption }, null)
            } else {
                onSendToEdit(item.editableMediaPaths, null)
            }
            return
        }
        if (item.site == MaterialSite.LOCAL) {
            toast("本地原片不可用")
            return
        }
        downloadItems(listOf(item), singleDirect = true, silent = true) {
            pendingAutoAction = item.key to target
            toast("正在下载原片，完成后自动执行「${target.title}」")
        }
    }

    fun runMetadataRefresh(items: List<MaterialItem>, forceRefresh: Boolean, restoreCover: Boolean) {
        toast("正在联网获取资料…")
        scope.launch {
            val msg = withContext(Dispatchers.IO) { store.refreshMetadata(items, forceRefresh, restoreCover) }
            toast(msg)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(ConcatColors.page),
    ) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = Spacing.lg)) library@{
            MaterialHeader(section, onSection = { section = it },
                overlay = ui.overlayActive, toggleOverlay = ::toggleOverlay, more = { showLibraryTools = true })
            when (section) {
                MaterialSection.Bgm -> {
                    MaterialMusic(onBack = { section = MaterialSection.Video }) { onSendToQuickCut(emptyList(), null, it) }
                    return@library
                }
                MaterialSection.Copy -> {
                    MaterialWriting(ui.allWorks) { onSendToQuickCut(emptyList(), it, null) }
                    return@library
                }
                MaterialSection.Video -> Unit
            }

            // 2. Link Capture Row
            Row(
                Modifier.fillMaxWidth().padding(top = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                BasicTextField(
                    value = linkText,
                    onValueChange = { linkText = it.take(8192) },
                    singleLine = true,
                    textStyle = ConcatType.body.copy(color = ConcatColors.fg),
                    cursorBrush = SolidColor(ConcatColors.accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { submitLink() }),
                    modifier = Modifier.weight(1f),
                    decorationBox = { field ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .clip(RoundedCornerShape(Radii.md))
                                .background(ConcatColors.launchField)
                                .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                                .padding(horizontal = Spacing.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ConcatIcon(ConcatIcons.Link, tint = ConcatColors.fgDim, size = 17.dp)
                            Spacer(Modifier.width(Spacing.sm))
                            Box(Modifier.weight(1f)) {
                                if (linkText.isEmpty()) {
                                    Text(
                                        locale.text("bkcut.material.linkHint"),
                                        style = ConcatType.body,
                                        color = ConcatColors.fgDim,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                field()
                            }
                        }
                    },
                )
                val buttonLabel = when {
                    linkText.isBlank() -> locale.text("bkcut.material.pasteDownload")
                    isProfileInput -> locale.text("bkcut.material.probeProfile")
                    else -> locale.text("bkcut.material.download")
                }
                AccentButton(buttonLabel, onClick = ::submitLink, height = 44.dp)
            }

            // 3. Slim 3dp Transfer Progress Line + compact status / browser retry
            if (ui.busy) {
                Spacer(Modifier.height(6.dp))
                if (ui.progressPercent in 0..100) {
                    LinearProgressIndicator(
                        progress = { ui.progressPercent / 100f },
                        modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape),
                        color = ConcatColors.accent,
                        trackColor = ConcatColors.raised,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape),
                        color = ConcatColors.accent,
                        trackColor = ConcatColors.raised,
                    )
                }
                if (ui.statusText.isNotBlank()) {
                    Text(
                        ui.statusText,
                        style = ConcatType.caption,
                        color = ConcatColors.fgMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.dp),
                    )
                }
            } else if (ui.browserRetry != null) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        ui.lastResult.ifBlank { "链接解析受限" },
                        style = ConcatType.caption,
                        color = ConcatColors.fgMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    GhostButton("浏览器识别", onClick = { onOpenRoute(MaterialRoute.Browser(ui.browserRetry!!)) }, height = 32.dp)
                }
            }

            // 4. Dynamic Task Banner (Decision 5A: hidden when idle)
            DownloadQueueButton(store = store, scopedWorks = filtered, alwaysVisible = false)

            // 5. Platform Tabs (Decision 2A: strictly 5 original platforms)
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val platforms = listOf(
                    "" to locale.text("bkcut.material.all"),
                    MaterialSite.DY.code to locale.text("bkcut.material.douyin"),
                    MaterialSite.KS.code to locale.text("bkcut.material.kuaishou"),
                    MaterialSite.XHS.code to locale.text("bkcut.material.xhs"),
                    MaterialSite.IG.code to locale.text("bkcut.material.instagram"),
                )
                for ((code, label) in platforms) {
                    val selected = filter.site == code && filter.sites.isEmpty()
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 40.dp)
                            .clip(RoundedCornerShape(Radii.sm))
                            .clickable {
                                filter = filter.copy(site = code, sites = emptySet())
                                if (selectedKeys.isNotEmpty()) {
                                    selectedKeys = emptySet()
                                    toast("筛选范围已变，选择已清空")
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            style = ConcatType.heading.copy(
                                fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = if (selected) ConcatColors.accent else ConcatColors.fgMuted,
                            maxLines = 1,
                        )
                    }
                }
            }

            // 6. WorkBoard Header (Quick scopes incl. "已分离音频" + "待解析", Count / Sort / Search-Filter / Multi-select)
            MaterialWorkBoardHeader(
                filter = filter,
                resultCount = filtered.size,
                pendingLinkCount = pendingLinkCount,
                selecting = selecting,
                onSelectQuick = { qIdx ->
                    filter = if (qIdx == MaterialFilterState.QUICK_TRASH) {
                        MaterialFilterState(quick = qIdx)
                    } else {
                        filter.copy(quick = qIdx)
                    }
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

            // 7. Works List / 2-Column Cover Grid
            if (filtered.isEmpty()) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clickable(enabled = filter.activeFilterCount() > 0 || filter.quick != 0 || filter.site.isNotEmpty()) {
                            filter = MaterialFilterState()
                            selectedKeys = emptySet()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (filter.activeFilterCount() > 0 || filter.quick != 0 || filter.site.isNotEmpty()) "暂无匹配作品 · 点此重置全部"
                        else locale.text("bkcut.material.empty"),
                        style = ConcatType.body,
                        color = ConcatColors.fgDim,
                    )
                }
            } else if (tilesMode) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(top = 4.dp, bottom = Spacing.xl),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(filtered, key = { it.key }) { item ->
                        val job = jobsByKey[item.key]
                        val hit = speechHits[item.key]
                        MaterialTileCard(
                            item = item,
                            job = job,
                            audioMode = filter.isAudioScope,
                            selecting = selecting,
                            checked = item.key in selectedKeys,
                            speechSnippet = hit?.third,
                            onClick = {
                                if (selecting) {
                                    selectedKeys = if (item.key in selectedKeys) selectedKeys - item.key else selectedKeys + item.key
                                } else if (filter.isTrash) {
                                    cleanTarget = listOf(item) to true
                                } else {
                                    onOpenRoute(
                                        MaterialRoute.Feed(
                                            startKey = item.key,
                                            siteFilter = filter.site,
                                            filter = filter,
                                            speechMatchedKeys = speechMatchedKeys,
                                            speechExcludedKeys = speechExcludedKeys,
                                        ),
                                    )
                                }
                            },
                            onLongClick = {
                                selecting = true
                                selectedKeys = if (item.key in selectedKeys) selectedKeys - item.key else selectedKeys + item.key
                            },
                            onOpenCreator = {
                                if (!selecting && !filter.isTrash && item.hasKnownCreator) {
                                    onOpenRoute(MaterialRoute.Creator(item.creatorKey, item.key))
                                }
                            },
                            onOpenMore = {
                                if (filter.isTrash) cleanTarget = listOf(item) to true
                                else workToolsItem = item
                            },
                            onJumpSpeechHit = hit?.let { (model, at, _) ->
                                { onOpenRoute(MaterialRoute.Analysis(key = item.key, model = model, at = at, initialTab = 0)) }
                            },
                        )
                    }
                }
            } else {
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(top = 4.dp, bottom = Spacing.xl),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    items(filtered, key = { it.key }) { item ->
                        val job = jobsByKey[item.key]
                        val hit = speechHits[item.key]
                        MaterialItemRow(
                            item = item,
                            job = job,
                            audioMode = filter.isAudioScope,
                            selecting = selecting,
                            checked = item.key in selectedKeys,
                            speechSnippet = hit?.third,
                            onClick = {
                                if (selecting) {
                                    selectedKeys = if (item.key in selectedKeys) selectedKeys - item.key else selectedKeys + item.key
                                } else if (filter.isTrash) {
                                    cleanTarget = listOf(item) to true
                                } else {
                                    onOpenRoute(
                                        MaterialRoute.Feed(
                                            startKey = item.key,
                                            siteFilter = filter.site,
                                            filter = filter,
                                            speechMatchedKeys = speechMatchedKeys,
                                            speechExcludedKeys = speechExcludedKeys,
                                        ),
                                    )
                                }
                            },
                            onLongClick = {
                                selecting = true
                                selectedKeys = if (item.key in selectedKeys) selectedKeys - item.key else selectedKeys + item.key
                            },
                            onOpenCreator = {
                                if (!selecting && !filter.isTrash && item.hasKnownCreator) {
                                    onOpenRoute(MaterialRoute.Creator(item.creatorKey, item.key))
                                }
                            },
                            onEditOriginal = if (filter.isTrash) null else {
                                { sendToEditorOrDownload(item, VideoAction.EDIT, audioMode = filter.isAudioScope) }
                            },
                            onOpenMore = {
                                if (filter.isTrash) cleanTarget = listOf(item) to true
                                else workToolsItem = item
                            },
                            onJumpSpeechHit = hit?.let { (model, at, _) ->
                                { onOpenRoute(MaterialRoute.Analysis(key = item.key, model = model, at = at, initialTab = 0)) }
                            },
                        )
                    }
                }
            }
        }

        // 8. Bottom Multi-Selection Bar (outside padding for edge-to-edge bar like 0.9.26)
        if (selecting && section == MaterialSection.Video) {
            val chosenItems = remember(filtered, selectedKeys) { selectedKeys.mapNotNull(filtered.associateBy { it.key }::get) }
            MaterialSelectionBar(
                totalCount = filtered.size,
                selectedCount = chosenItems.size,
                isTrash = filter.isTrash,
                restricted = filter.restricted,
                onToggleSelectAll = {
                    selectedKeys = if (chosenItems.size == filtered.size && filtered.isNotEmpty()) emptySet()
                    else filtered.mapTo(linkedSetOf()) { it.key }
                },
                onOpenBatchActions = { showBatchToolsSheet = true },
                onPrimaryAction = {
                    if (chosenItems.isEmpty()) return@MaterialSelectionBar
                    if (filter.isTrash) {
                        cleanTarget = chosenItems to true
                    } else {
                        downloadItems(chosenItems, singleDirect = false)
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

    // --- Unified Bottom ActionSheets ---

    // Home "素材工具" Sheet (0.9.26 parity + Decision 7A merged batch intake & .bkmat backup)
    if (showLibraryTools) {
        MaterialActionSheet(title = "素材工具", onDismiss = { showLibraryTools = false }) {
            SheetShortcutRow(listOf(
                SheetShortcut(ConcatIcons.Sliders, "下载设置") {
                    showLibraryTools = false
                    downloadPrompt.settings()
                },
                SheetShortcut(if (tilesMode) ConcatIcons.Rows else ConcatIcons.Slot,
                    if (tilesMode) "切换单列" else "切换双列") {
                    showLibraryTools = false
                    section = MaterialSection.Video
                    toggleTiles()
                },
                SheetShortcut(ConcatIcons.Dopesheet, locale.text("bkcut.material.table")) {
                    showLibraryTools = false
                    onOpenRoute(MaterialRoute.WorkTable(initialFilter = filter))
                },
            ))
            SheetDivider()
            SheetShortcutRow(
                listOf(
                    SheetShortcut(ConcatIcons.Import, "导入清单") {
                        showLibraryTools = false
                        importPicker.launch(arrayOf("*/*"))
                    },
                    if (filter.isTrash) {
                        SheetShortcut(ConcatIcons.Trash, "清空回收站") {
                            showLibraryTools = false
                            if (ui.trash.isEmpty()) toast("回收站为空")
                            else emptyTrashConfirm = true
                        }
                    } else {
                        SheetShortcut(ConcatIcons.Export, "分享清单") {
                            showLibraryTools = false
                            val scopeKeys = if (selecting && selectedKeys.isNotEmpty()) selectedKeys.toList() else filtered.map { it.key }
                            if (scopeKeys.isEmpty()) toast("当前没有可分享的作品")
                            else onOpenRoute(MaterialRoute.ShareList(siteFilter = filter.site, selectedKeys = scopeKeys))
                        }
                    },
                    SheetShortcut(ConcatIcons.Film, "分析视频") {
                        showLibraryTools = false
                        localVideoPicker.launch(arrayOf("video/*"))
                    },
                    SheetShortcut(ConcatIcons.Lock, "平台账号") {
                        showLibraryTools = false
                        showAccountsSheet = true
                    },
                ),
            )
            SheetDivider()
            if (!filter.isTrash) {
                SheetOptionRow("任务详情", icon = ConcatIcons.Rows, detail = if (jobs.isNotEmpty()) "当前 ${jobs.size} 条任务" else null) {
                    showLibraryTools = false
                    showTasksSheet = true
                }
            }
            SheetOptionRow("待解析与博主主页", icon = ConcatIcons.Link, detail = if (pendingLinkCount > 0) "待处理 $pendingLinkCount 条" else null) {
                showLibraryTools = false
                showPendingLinksSheet = true
            }
            SheetOptionRow("全部链接清单", icon = ConcatIcons.Export, detail = "导出或分享网络作品，包含已删除、回收站和待解析短链") {
                showLibraryTools = false
                onOpenRoute(MaterialRoute.ShareList(history = true))
            }
            SheetOptionRow("存储管理", icon = ConcatIcons.Folder) {
                showLibraryTools = false
                showStorageSheet = true
            }
            SheetDivider()
            // Decision 7A: BK CUT batch paste & .bkmat personal backup merged here
            SheetOptionRow("批量粘贴链接与旧库导入", icon = ConcatIcons.Copy, detail = "一次收录多条链接，或导入 CSV / 旧库") {
                showLibraryTools = false
                showBatchIntakeSheet = true
            }
            SheetOptionRow("个人备份迁移 (.bkmat)", icon = ConcatIcons.Book, detail = "含原件、标签与私人学习稿") {
                showLibraryTools = false
                if (filter.isTrash) {
                    toast("请先退出回收站后再进行个人备份迁移")
                } else {
                    showPersonalBackupSheet = true
                }
            }
            SheetDivider()
            SheetOptionRow(
                label = "导出日志",
                detail = "含作品链接和分镜记录，点按保存，长按分享",
                icon = ConcatIcons.Export,
                onLongClick = {
                    showLibraryTools = false
                    scope.launch {
                        val intent = withContext(Dispatchers.IO) { runCatching { store.buildDiagnosticsShareIntent() }.getOrNull() }
                        if (intent != null) context.startActivity(intent) else toast("生成日志失败")
                    }
                },
            ) {
                showLibraryTools = false
                saveLogLauncher.launch("BK-CUT-material-log.txt")
            }
            SheetOptionRow("标记日志起点", icon = ConcatIcons.Tag) {
                showLibraryTools = false
                val stamp = MaterialDiagnostics.mark()
                toast("已标记日志起点 · $stamp")
            }
        }
    }

    if (showSortSheet) {
        MaterialSortSheet(
            currentSort = filter.sort,
            currentAsc = filter.asc,
            onSelect = { s, a -> filter = filter.copy(sort = s, asc = a) },
            onDismiss = { showSortSheet = false },
        )
    }

    if (showFilterSheet) {
        MaterialFilterSheet(
            current = filter,
            allWorks = ui.allWorks,
            trash = ui.trash,
            jobsByKey = jobsByKey,
            speechMatchedKeys = speechMatchedKeys,
            onApply = { next ->
                filter = next
                selectedKeys = emptySet()
            },
            onReset = {
                filter = MaterialFilterState()
                selectedKeys = emptySet()
            },
            onDismiss = { showFilterSheet = false },
        )
    }

    if (showTasksSheet) {
        MaterialTaskCenterDialog(
            store = store,
            scopedWorks = filtered,
            onDismiss = { showTasksSheet = false },
        )
    }

    if (showStorageSheet) {
        MaterialStorageSheet(
            store = store,
            onDismiss = { showStorageSheet = false },
            onToast = ::toast,
        )
    }

    if (showPendingLinksSheet) {
        MaterialPendingLinksSheet(
            store = store,
            onDismiss = { showPendingLinksSheet = false },
            onOpenProfileProbe = { onOpenRoute(MaterialRoute.ProfileProbe(it)) },
            onOpenBrowser = { onOpenRoute(MaterialRoute.Browser(it)) },
            onToast = ::toast,
        )
    }

    if (showBatchIntakeSheet) {
        MaterialBatchIntakeSheet(
            store = store,
            onDismiss = { showBatchIntakeSheet = false },
            onDone = ::toast,
        )
    }

    if (showPersonalBackupSheet) {
        val exportScope = remember(filtered, selectedKeys, selecting, filter, ui.allWorks) {
            when {
                filter.isTrash -> emptyList()
                selecting && selectedKeys.isNotEmpty() -> selectedKeys.mapNotNull(filtered.associateBy { it.key }::get)
                filter == MaterialFilterState() -> ui.allWorks
                else -> filtered
            }
        }
        MaterialPersonalBackupSheet(
            items = exportScope,
            store = store,
            onDismiss = { showPersonalBackupSheet = false },
            onDone = ::toast,
        )
    }

    if (showBatchToolsSheet) {
        val chosen = remember(filtered, selectedKeys) { selectedKeys.mapNotNull(filtered.associateBy { it.key }::get) }
        if (chosen.isEmpty()) {
            showBatchToolsSheet = false
        } else {
            MaterialBatchToolsSheet(
                items = chosen,
                restricted = filter.restricted,
                isTrash = filter.isTrash,
                onDismiss = { showBatchToolsSheet = false },
                onDownloadSelected = {
                    downloadItems(chosen)
                    selecting = false
                    selectedKeys = emptySet()
                },
                onCompleteMetadata = { force ->
                    runMetadataRefresh(chosen, forceRefresh = force, restoreCover = false)
                    selecting = false
                    selectedKeys = emptySet()
                },
                onToggleFavorite = { star ->
                    scope.launch {
                        val res = withContext(Dispatchers.IO) { runCatching { store.organize(chosen, star = star) } }
                        res.onSuccess {
                            toast(if (star) "已收藏 ${chosen.size} 条" else "已取消收藏")
                            selecting = false
                            selectedKeys = emptySet()
                        }.onFailure { err ->
                            toast(err.message ?: "收藏操作失败")
                        }
                    }
                },
                onOpenLabels = { labelEditItems = chosen },
                onShareSelected = {
                    onOpenRoute(MaterialRoute.ShareList(selectedKeys = chosen.map { it.key }))
                    selecting = false
                    selectedKeys = emptySet()
                },
                onSendToQuickCut = {
                    val paths = chosen.flatMap { it.editableMediaPaths }
                    if (paths.isNotEmpty()) {
                        if (chosen.none { it.isAlbum }) onVideo(VideoRequest(paths, VideoAction.QUICK))
                        else onSendToQuickCut(paths, chosen.firstOrNull()?.studyDraft?.ifBlank { chosen.first().originalCaption }, null)
                        selecting = false
                        selectedKeys = emptySet()
                    } else toast("所选作品暂无已下载原片")
                },
                onSendToEdit = {
                    val paths = chosen.flatMap { it.editableMediaPaths }
                    if (paths.isNotEmpty()) {
                        if (chosen.none { it.isAlbum }) onVideo(VideoRequest(paths, VideoAction.EDIT))
                        else onSendToEdit(paths, null)
                        selecting = false
                        selectedKeys = emptySet()
                    } else toast("所选作品暂无已下载原片")
                },
                onOpenClean = { cleanTarget = chosen to filter.isTrash },
            )
        }
    }

    workToolsItem?.let { current ->
        val live = store.itemByKey(current.key)
        if (live == null) {
            LaunchedEffect(current.key) {
                workToolsItem = null
                toast("作品已变化，请重新打开")
            }
        } else {
            MaterialWorkToolsSheet(
                item = live,
                job = jobsByKey[live.key],
                restricted = filter.restricted,
                onDismiss = { workToolsItem = null },
                onToggleFavorite = { scope.launch(Dispatchers.IO) { store.toggleFavorite(live.key) } },
                onOpenLabels = { labelEditItems = listOf(live) },
                onShareItem = { onOpenRoute(MaterialRoute.ShareList(singleKey = live.key)) },
                onOpenSource = {
                    val url = MaterialWorkTable.cleanWorkUrl(live.row)
                    if (url.isBlank()) toast("无可用来源链接")
                    else runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        .onFailure { toast("没有可用浏览器") }
                },
                audioMode = filter.isAudioScope,
                onEdit = { sendToEditorOrDownload(live, it, audioMode = filter.isAudioScope) },
                onDownloadOrTask = {
                    val j = jobsByKey[live.key]
                    if (j?.live == true || j?.ready != null) showTasksSheet = true
                    else downloadItems(listOf(live), singleDirect = true)
                },
                onPickAlbumPages = { album = live },
                onAnalyzeSpeech = { onOpenRoute(MaterialRoute.Analysis(key = live.key, initialTab = 0)) },
                onExtractOrOpenAudio = {
                    if (live.audioLocalPath.isNotEmpty()) audio = live
                    else withWritePermission { MaterialTransferService.startAudioExtract(context, live.key) }
                },
                onOpenBrowser = { onOpenRoute(MaterialRoute.Browser(live.site.canonicalWorkUrl(live.workId))) },
                onOpenCreator = { onOpenRoute(MaterialRoute.Creator(live.creatorKey, live.key)) },
                onViewCover = { (live.coverFile ?: live.thumbFile)?.let { f -> coverPreview = live.title to f } },
                onShowDetails = { detailItem = live },
                onCompleteMetadata = { force, restore -> runMetadataRefresh(listOf(live), force, restore) },
                onOpenClean = { cleanTarget = listOf(live) to false },
            )
        }
    }

    labelEditItems?.let { items ->
        MaterialLabelEditSheet(
            items = items,
            store = store,
            onDismiss = { labelEditItems = null },
            onDone = {
                toast(it)
                if (selecting) {
                    selecting = false
                    selectedKeys = emptySet()
                }
            },
        )
    }

    cleanTarget?.let { (items, isTrashList) ->
        MaterialCleanSheet(
            items = items,
            isTrash = isTrashList,
            store = store,
            onDismiss = { cleanTarget = null },
            onDone = {
                toast(it)
                if (selecting) {
                    selecting = false
                    selectedKeys = emptySet()
                }
            },
        )
    }

    if (emptyTrashConfirm) {
        MaterialCleanSheet(
            items = ui.trash,
            isTrash = true,
            store = store,
            onDismiss = { emptyTrashConfirm = false },
            onDone = ::toast,
        )
    }

    var importCookieSite by remember { mutableStateOf<MaterialSite?>(null) }
    var importCookieText by remember { mutableStateOf("") }
    var importingCookies by remember { mutableStateOf(false) }
    var accountsRefresh by remember { mutableIntStateOf(0) }
    var updatingEngine by remember { mutableStateOf(false) }

    if (showAccountsSheet) {
        val accountSessions by produceState<Map<MaterialSite, Pair<Boolean, Boolean>>>(
            initialValue = emptyMap(),
            showAccountsSheet,
            accountsRefresh,
        ) {
            value = withContext(Dispatchers.IO) {
                MaterialSite.entries.filterNot { it == MaterialSite.LOCAL }.associateWith { site ->
                    PlatformSession.hasSession(site) to PlatformCookieCodec.hasAnyCookies(site)
                }
            }
        }
        MaterialActionSheet(title = locale.text("bkcut.material.accounts"), onDismiss = { showAccountsSheet = false }) {
            for (site in MaterialSite.entries.filterNot { it == MaterialSite.LOCAL }) {
                val (loggedIn, hasCookies) = accountSessions[site] ?: (false to false)
                SheetOptionRow(
                    label = site.labelZh,
                    detail = when {
                        loggedIn -> "已检测到登录记录 · 点击管理网页"
                        hasCookies -> "登录状态待确认 · 点击查看平台网页"
                        else -> "未检测到登录记录 · 点击登录"
                    },
                    icon = ConcatIcons.Lock,
                    accent = loggedIn,
                ) {
                    showAccountsSheet = false
                    onOpenRoute(MaterialRoute.Login(site))
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = Spacing.xl, end = Spacing.md, bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    TextButton(
                        onClick = {
                            importCookieText = ""
                            importCookieSite = site
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("导入 Cookie", style = ConcatType.caption, color = ConcatColors.accent)
                    }
                    if (loggedIn || hasCookies) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { PlatformCookieCodec.clearSiteCookies(site) }
                                    accountsRefresh++
                                    toast("已清除${site.labelZh}登录记录")
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("清除登录", style = ConcatType.caption, color = ConcatColors.danger)
                        }
                    }
                }
            }
            SheetDivider()
            SheetOptionRow(
                label = if (updatingEngine) "正在更新解析引擎…" else "更新兜底解析引擎（yt-dlp）",
                detail = "用于 Ins/小红书/抖音自动兜底与 1080p 合流",
                icon = ConcatIcons.Import,
                accent = false,
            ) {
                if (updatingEngine) return@SheetOptionRow
                updatingEngine = true
                val appCtx = context.applicationContext
                appCtx.concat.scope.launch {
                    val msg = withContext(Dispatchers.IO) {
                        runCatching { YtDlpFallbackEngine.updateEngine(appCtx) }
                            .getOrElse { it.message ?: "引擎更新失败，请检查网络" }
                    }
                    updatingEngine = false
                    toast(msg)
                }
            }
        }
    }

    importCookieSite?.let { site ->
        fun closeImportDialog() {
            importCookieSite = null
            importCookieText = ""
            importingCookies = false
        }
        AlertDialog(
            onDismissRequest = { if (!importingCookies) closeImportDialog() },
            containerColor = ConcatColors.launchRaised,
            title = { Text("导入 ${site.labelZh} Cookie", style = ConcatType.title, color = ConcatColors.fg) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(
                        "支持粘贴 Netscape cookies.txt 或浏览器请求头里的 Cookie 文本，仅写入${site.labelZh}官方域名。",
                        style = ConcatType.caption,
                        color = ConcatColors.fgMuted,
                    )
                    OutlinedTextField(
                        value = importCookieText,
                        onValueChange = { importCookieText = it },
                        placeholder = { Text("粘贴 cookies.txt 或 name=value; ...", style = ConcatType.caption) },
                        minLines = 3,
                        maxLines = 6,
                        enabled = !importingCookies,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        enabled = !importingCookies,
                        onClick = {
                            val clip = context.getSystemService(ClipboardManager::class.java)
                                ?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            if (clip.isNotBlank()) importCookieText = clip
                            else toast("剪贴板为空")
                        },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text("从剪贴板粘贴", style = ConcatType.caption, color = ConcatColors.accent)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !importingCookies,
                    onClick = {
                        val raw = importCookieText
                        importingCookies = true
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatching { PlatformCookieCodec.importIntoWebView(site, raw) }
                            }
                            importingCookies = false
                            res.onSuccess { count ->
                                closeImportDialog()
                                accountsRefresh++
                                toast("已导入 $count 条${site.labelZh} Cookie")
                            }.onFailure { err ->
                                toast(err.message ?: "Cookie 格式无效")
                            }
                        }
                    },
                ) {
                    Text(if (importingCookies) "导入中…" else "导入", color = ConcatColors.accent)
                }
            },
            dismissButton = {
                TextButton(enabled = !importingCookies, onClick = ::closeImportDialog) {
                    Text(locale.text("common.cancel"), color = ConcatColors.fgMuted)
                }
            },
        )
    }

    album?.let { m ->
        AlbumPages(
            m,
            { album = null },
            { onSendToEdit(it, null) },
            { onSendToQuickCut(it, m.studyDraft.ifBlank { m.originalCaption }, null) },
        )
    }
    audio?.let { m -> ExtractedAudio(m, { audio = null }) { onSendToQuickCut(emptyList(), null, it) } }

    coverPreview?.let { (title, file) ->
        val bmp = rememberBoundedImageBitmap(file.absolutePath, 1440)
        MaterialActionSheet(title = title, onDismiss = { coverPreview = null }) {
            if (bmp != null) {
                Image(
                    bmp,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).clip(RoundedCornerShape(Radii.md)),
                )
            } else {
                SheetNote("封面图片不可用")
            }
        }
    }

    detailItem?.let { item ->
        val summary = buildString {
            append(item.author).append(" · ").append(item.site.labelZh)
            if (item.width > 0 && item.height > 0) append("\n${item.width} × ${item.height}")
            val (_, fullBadge) = item.statusBadge(jobsByKey[item.key])
            append(" · ").append(fullBadge)
            if (item.bytes > 0L) append(String.format(Locale.CHINA, " · %.1f MiB", item.bytes / 1048576.0))
            val lbl = item.personal.optString("label")
            val cat = item.personal.optString("category")
            val note = item.personal.optString("note")
            if (lbl.isNotBlank() || cat.isNotBlank()) append("\n分类/标签：$cat $lbl".trimEnd())
            if (note.isNotBlank()) append("\n笔记：$note")
            append("\n\n").append(item.originalCaption.ifBlank { item.title })
        }
        MaterialActionSheet(title = locale.text("bkcut.material.details"), onDismiss = { detailItem = null }) {
            SheetNote(summary)
        }
    }
}

/**
 * Single-column row card with a compact edit shortcut and overflow menu on the right,
 * title shows ★ / ☑ / ☐ prefix matching 0.9.26, and compact status badge on poster.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MaterialItemRow(
    item: MaterialItem,
    job: DownloadJob?,
    audioMode: Boolean,
    selecting: Boolean,
    checked: Boolean,
    speechSnippet: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onOpenCreator: () -> Unit,
    onEditOriginal: (() -> Unit)?,
    onOpenMore: () -> Unit,
    onJumpSpeechHit: (() -> Unit)?,
) {
    val thumbFile = item.thumbFile ?: item.coverFile
    val thumb: ImageBitmap? = rememberBoundedImageBitmap(thumbFile?.absolutePath, 240)
    val (shortBadge, _) = item.statusBadge(job)

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radii.lg))
            .background(if (checked) ConcatColors.accentSoft else ConcatColors.launchPanel)
            .border(1.dp, if (checked) ConcatColors.accent else ConcatColors.line, RoundedCornerShape(Radii.lg))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = Spacing.md, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 3:4 portrait thumbnail
        Box(
            Modifier
                .width(56.dp)
                .height(74.dp)
                .clip(RoundedCornerShape(Radii.sm))
                .background(ConcatColors.launchRaised),
            contentAlignment = Alignment.Center,
        ) {
            if (audioMode) {
                ConcatIcon(ConcatIcons.Waveform, tint = ConcatColors.accent, size = 24.dp)
            } else if (thumb != null) {
                Image(thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                ConcatIcon(ConcatIcons.Film, tint = ConcatColors.fgDim, size = 22.dp)
            }
            Text(
                if (audioMode) "M4A" else shortBadge,
                style = ConcatType.badge,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(3.dp)
                    .clip(RoundedCornerShape(Radii.xs))
                    .background(Color.Black.copy(alpha = 0.68f))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }

        Spacer(Modifier.width(Spacing.md))

        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val prefix = when {
                selecting -> if (checked) "☑  " else "☐  "
                item.favorite -> "★  "
                else -> ""
            }
            Text(
                prefix + item.title,
                style = ConcatType.heading.copy(fontSize = 14.sp),
                color = ConcatColors.fg,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildString {
                append(item.author)
                append(" · ").append(item.site.labelZh)
                if (item.likes >= 0L) append(" · ♥ ").append(MaterialItem.formatMetric(item.likes))
            }
            Text(
                meta,
                style = ConcatType.caption,
                color = if (!selecting && item.hasKnownCreator) ConcatColors.accent else ConcatColors.fgDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(enabled = !selecting && item.hasKnownCreator, onClick = onOpenCreator),
            )
            if (!speechSnippet.isNullOrBlank() && onJumpSpeechHit != null) {
                Text(
                    "口播命中：$speechSnippet",
                    style = ConcatType.caption,
                    color = ConcatColors.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(onClick = onJumpSpeechHit),
                )
            }
        }

        if (!selecting) {
            Spacer(Modifier.width(Spacing.xs))
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (onEditOriginal != null) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .border(1.dp, ConcatColors.accent, RoundedCornerShape(14.dp))
                            .clickable(onClick = onEditOriginal)
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                    ) {
                        Text(VideoAction.EDIT.title, style = ConcatType.caption, color = ConcatColors.accent)
                    }
                }
                IconAction(
                    ConcatIcons.More,
                    "更多操作",
                    onClick = onOpenMore,
                    tint = ConcatColors.fgDim,
                    size = 18.dp,
                    box = 34.dp,
                )
            }
        }
    }
}

/**
 * 2-column cover tile card matching 0.9.26 video_tile.xml (Decision 1A: clean cover + top-right "•••",
 * QuickCut/Edit inside the unified WorkToolsSheet).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MaterialTileCard(
    item: MaterialItem,
    job: DownloadJob?,
    audioMode: Boolean,
    selecting: Boolean,
    checked: Boolean,
    speechSnippet: String?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onOpenCreator: () -> Unit,
    onOpenMore: () -> Unit,
    onJumpSpeechHit: (() -> Unit)?,
) {
    val thumbFile = item.coverFile ?: item.thumbFile
    val thumb: ImageBitmap? = rememberBoundedImageBitmap(thumbFile?.absolutePath, 640)
    val (shortBadge, _) = item.statusBadge(job)

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radii.lg))
            .background(if (checked) ConcatColors.accentSoft else ConcatColors.launchPanel)
            .border(1.dp, if (checked) ConcatColors.accent else ConcatColors.line, RoundedCornerShape(Radii.lg))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(6.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(0.8f) // 4:5 matching 0.9.26 width*5/4
                .clip(RoundedCornerShape(Radii.md))
                .background(ConcatColors.launchRaised),
            contentAlignment = Alignment.Center,
        ) {
            if (audioMode) {
                ConcatIcon(ConcatIcons.Waveform, tint = ConcatColors.accent, size = 32.dp)
            } else if (thumb != null) {
                Image(thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                ConcatIcon(ConcatIcons.Film, tint = ConcatColors.fgDim, size = 28.dp)
            }
            if (!selecting) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(Color(0x8A181922))
                        .clickable(onClick = onOpenMore),
                    contentAlignment = Alignment.Center,
                ) {
                    ConcatIcon(ConcatIcons.More, tint = Color.White, size = 16.dp)
                }
            }
            Text(
                if (audioMode) "M4A" else shortBadge,
                style = ConcatType.badge,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(Radii.xs))
                    .background(Color.Black.copy(alpha = 0.68f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        val prefix = when {
            selecting -> if (checked) "☑ " else "☐ "
            item.favorite -> "★ "
            else -> ""
        }
        Text(
            prefix + item.title,
            style = ConcatType.heading.copy(fontSize = 13.sp),
            color = ConcatColors.fg,
            maxLines = 2,
            minLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "${item.author} · ${item.site.labelZh}",
            style = ConcatType.caption,
            color = if (!selecting && item.hasKnownCreator) ConcatColors.accent else ConcatColors.fgDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable(enabled = !selecting && item.hasKnownCreator, onClick = onOpenCreator),
        )
        if (!speechSnippet.isNullOrBlank() && onJumpSpeechHit != null) {
            Text(
                "口播：$speechSnippet",
                style = ConcatType.caption,
                color = ConcatColors.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp).clickable(onClick = onJumpSpeechHit),
            )
        }
    }
}

/**
 * Native dark ToolPanel sheet shared by EditorScreen ("+ Media / Overlay / Audio") and QuickCutScreen
 * for selecting downloaded materials, extracted M4A audio, or jumping straight to Gallery / Files,
 * with inline link paste-and-download right inside the editor.
 */
@Composable
private fun pickerThumbnail(path: String?, pixels: Int): ImageBitmap? {
    val bitmap by produceState<ImageBitmap?>(null, path, pixels) {
        value = null
        if (path != null) value = withContext(Dispatchers.IO) { decodeBoundedImageBitmap(path, pixels) }
    }
    return bitmap
}

@Composable
fun MaterialPickerPanel(
    replacing: Boolean = false,
    audioOnlyDefault: Boolean = false,
    onPickGallery: () -> Unit,
    onPickFiles: () -> Unit,
    onConfirmFiles: (List<String>) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val store = context.concat.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    val zh = locale.code.startsWith("zh")

    var siteFilter by remember { mutableStateOf(if (audioOnlyDefault) "AUDIO" else "") }
    val downloadPrompt = rememberDownloadPrompt()
    var inlineLink by remember { mutableStateOf("") }
    val selectedKeys = remember { mutableStateListOf<String>() }
    var gallery by remember { mutableStateOf<List<String>>(emptyList()) }
    val pickerScope = rememberCoroutineScope()
    var resolving by remember { mutableStateOf(false) }
    if (gallery.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { gallery = emptyList() },
            title = { Text(if (zh) "选择一张素材" else "Choose an item", style = ConcatType.dialogTitle) },
            text = {
                LazyColumn {
                    items(gallery.size) { i ->
                        val path = gallery[i]
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                gallery = emptyList()
                                onClose()
                                onConfirmFiles(listOf(path))
                            }.padding(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            pickerThumbnail(path, 160)?.let {
                                Image(it, null, Modifier.size(60.dp), contentScale = ContentScale.Crop)
                            }
                            Text("  ${i + 1} · ${File(path).name}", maxLines = 1)
                        }
                    }
                }
            },
            confirmButton = {},
        )
    }

    val items = remember(ui.downloadedWorks, ui.extractedAudios, siteFilter) {
        when (siteFilter) {
            "" -> ui.downloadedWorks
            "AUDIO" -> ui.extractedAudios
            else -> ui.downloadedWorks.filter { it.site.code == siteFilter }
        }
    }

    BackHandler(onBack = onClose)

    var collecting by remember { mutableStateOf(false) }
    app.concat.editor.ui.components.PickerPanel(
        title = if (replacing) (if (zh) "替换画面" else "Replace visual") else locale.text("bkcut.material.pickerMaterials"),
        onClose = onClose,
        actions = {
            Text(if (collecting) (if (zh) "收起" else "Collapse") else (if (zh) "粘贴链接" else "Paste link"), style = ConcatType.label, color = ConcatColors.accent,
                modifier = Modifier.clickable { collecting = !collecting }.padding(10.dp))
        },
    ) { compact ->
        // Keep the focused field outside the grid when the IME changes the panel height.
        if (collecting) Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            BasicTextField(
                value = inlineLink,
                onValueChange = { inlineLink = it.take(4096) },
                singleLine = true,
                textStyle = ConcatType.label.copy(color = ConcatColors.fg),
                cursorBrush = SolidColor(ConcatColors.accent),
                modifier = Modifier.weight(1f),
                decorationBox = { field ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .clip(RoundedCornerShape(Radii.md))
                            .background(ConcatColors.launchField)
                            .padding(horizontal = Spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.weight(1f)) {
                            if (inlineLink.isEmpty()) {
                                Text(locale.text("bkcut.material.inlineLinkHint"), style = ConcatType.label, color = ConcatColors.fgDim, maxLines = 1)
                            }
                            field()
                        }
                    }
                },
            )
            Box(
                Modifier
                    .height(36.dp)
                    .clip(RoundedCornerShape(Radii.md))
                    .background(ConcatColors.raised)
                    .clickable {
                        val candidate = inlineLink.trim().ifEmpty { store.readClipboardText() }
                        if (candidate.isBlank()) {
                            Toast.makeText(context, locale.text("bkcut.material.linkHint"), Toast.LENGTH_SHORT).show()
                        } else downloadPrompt.request {
                            if (MaterialTransferService.submitLink(context, candidate, it)) inlineLink = ""
                        }
                    }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(locale.text("bkcut.material.collect"), style = ConcatType.label, color = ConcatColors.accent)
            }
        }

        // Short windows scroll the filters with the grid, leaving the action row reachable.
        val filters: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ChoiceChip(locale.text("bkcut.material.pickerMaterials"), true, { }, Modifier.weight(1f))
                    if (!audioOnlyDefault) ChoiceChip(locale.text("bkcut.material.pickerGallery"), false, {
                        if (!replacing) onClose()
                        onPickGallery()
                    }, Modifier.weight(1f))
                    ChoiceChip(locale.text("bkcut.material.pickerFiles"), false, {
                        if (!replacing) onClose()
                        onPickFiles()
                    }, Modifier.weight(1f))
                }
                if (ui.busy) {
                    if (ui.progressPercent in 0..100) {
                        LinearProgressIndicator(
                            progress = { ui.progressPercent / 100f },
                            modifier = Modifier.fillMaxWidth().height(2.dp).clip(CircleShape),
                            color = ConcatColors.accent,
                            trackColor = ConcatColors.raised,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(2.dp).clip(CircleShape),
                            color = ConcatColors.accent,
                            trackColor = ConcatColors.raised,
                        )
                    }
                }

                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val chips = listOf(
                        "" to locale.text("bkcut.material.all"),
                        MaterialSite.DY.code to locale.text("bkcut.material.douyin"),
                        MaterialSite.KS.code to locale.text("bkcut.material.kuaishou"),
                        MaterialSite.XHS.code to locale.text("bkcut.material.xhs"),
                        MaterialSite.IG.code to locale.text("bkcut.material.instagram"),
                        "AUDIO" to locale.text("bkcut.material.audioOnly"),
                    )
                    for ((code, label) in chips) {
                        if (replacing && code == "AUDIO") continue
                        ChoiceChip(label, selected = siteFilter == code, onClick = {
                            if (replacing && code.isNotEmpty()) selectedKeys.removeAll { !it.startsWith("M:$code-") }
                            siteFilter = code
                        })
                    }
                }
            }
        }
        if (!compact) filters()
        if (items.isEmpty() && !compact) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(locale.text("bkcut.material.empty"), style = ConcatType.body, color = ConcatColors.fgDim)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(96.dp),
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (compact) item(span = { GridItemSpan(maxLineSpan) }) { filters() }
                if (items.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        Text(locale.text("bkcut.material.empty"), style = ConcatType.body, color = ConcatColors.fgDim)
                    }
                }
                items(items, key = { it.key + siteFilter }) { item ->
                    val token = "${if (siteFilter == "AUDIO") "A:" else "M:"}${item.key}"
                    val audio = siteFilter == "AUDIO"
                    val hasTarget by produceState(false, item, audio) {
                        value = withContext(Dispatchers.IO) {
                            if (audio) File(item.audioLocalPath).let { it.isFile && it.length() > 0L }
                            else item.localFile?.isFile == true || item.albumFiles.any { it.isFile }
                        }
                    }
                    val selIndex = selectedKeys.indexOf(token)
                    val thumb = if (audio) null else pickerThumbnail(item.thumbFile?.absolutePath, 480)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(1.1f)
                            .clip(RoundedCornerShape(Radii.md))
                            .background(ConcatColors.launchRaised)
                            .border(
                                width = if (selIndex >= 0) 2.dp else 1.dp,
                                color = if (selIndex >= 0) ConcatColors.accent else ConcatColors.line,
                                shape = RoundedCornerShape(Radii.md),
                            )
                            .clickable(enabled = hasTarget && !resolving) {
                                if (selIndex >= 0) selectedKeys.removeAt(selIndex) else {
                                    if (replacing) selectedKeys.clear()
                                    selectedKeys.add(token)
                                }
                            },
                    ) {
                        if (siteFilter == "AUDIO") {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                ConcatIcon(ConcatIcons.Waveform, tint = ConcatColors.fgMuted, size = 28.dp)
                            }
                        } else if (thumb != null) {
                            Image(thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        }
                        Text(
                            item.site.labelZh,
                            style = ConcatType.badge,
                            color = Color.White,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(4.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color.Black.copy(alpha = 0.6f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                        if (selIndex >= 0) {
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(4.dp)
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(ConcatColors.accent),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("${selIndex + 1}", style = ConcatType.badge, color = ConcatColors.onAccent)
                            }
                        }
                        Text(
                            if (siteFilter == "AUDIO") "M4A" else item.durationBadge,
                            style = ConcatType.badge,
                            color = Color.White,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(4.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color.Black.copy(alpha = 0.65f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(top = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                locale.text("bkcut.material.selectedCount", selectedKeys.size.toString()),
                style = ConcatType.label,
                color = ConcatColors.fgMuted,
                modifier = Modifier.weight(1f),
            )
            AccentButton(
                if (replacing) (if (zh) "确认替换" else "Replace") else locale.text("bkcut.material.addToTrack", selectedKeys.size.toString()),
                enabled = selectedKeys.isNotEmpty() && !resolving,
                height = 38.dp,
                onClick = {
                    val tokens = selectedKeys.toList()
                    val works = if (replacing) items else ui.downloadedWorks
                    resolving = true
                    pickerScope.launch {
                        val chosen = withContext(Dispatchers.IO) {
                            val byKey = works.associateBy { it.key }
                            val paths = mutableListOf<String>()
                            for (token in tokens) {
                                val item = byKey[token.substring(2)] ?: return@withContext emptyList<String>()
                                if (token.startsWith("A:")) {
                                    val audio = item.audioLocalPath
                                    if (audio.isBlank() || !File(audio).isFile || File(audio).length() == 0L) return@withContext emptyList<String>()
                                    paths.add(audio)
                                } else {
                                    if (!item.hasCompleteOriginal()) return@withContext emptyList<String>()
                                    paths.addAll(item.editableMediaPaths)
                                }
                            }
                            paths
                        }
                        resolving = false
                        if (replacing && chosen.size > 1) gallery = chosen
                        else if (chosen.isNotEmpty()) {
                            onClose()
                            onConfirmFiles(chosen)
                        } else {
                            selectedKeys.clear()
                            Toast.makeText(context, if (zh) "所选素材已不可用，请重新选择" else "Media unavailable. Select again.", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
            )
        }
    }
}

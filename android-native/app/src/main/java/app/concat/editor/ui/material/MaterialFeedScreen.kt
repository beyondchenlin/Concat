// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import app.concat.editor.settings.captionModelChoice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.material.DownloadJob
import app.concat.editor.material.DownloadPhase
import app.concat.editor.material.MaterialItem
import app.concat.editor.material.MaterialSite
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Fullscreen vertical-swipe material player:
 * - Supports 3-state works (downloaded video/album, cover preview, metadata-only) with inline download progress & retry
 * - Top bar right: compact mute icon + "工具" (Decision 3A) opening unified WorkToolsSheet
 * - Right rail: scrollable author and metrics above fixed edit actions
 * - StudySheet: inline spoken transcript extraction/display inside "文案" tab + 2x3 metric grid in "数据" tab
 */
@Composable
fun MaterialFeedScreen(
    onVideo: (VideoRequest) -> Unit,
    resume: FeedResume, preparing: Boolean,
    route: MaterialRoute.Feed,
    onAnalyze: (key: String, initialTab: Int) -> Unit,
    onBack: () -> Unit,
    onOpenCreator: (String, String) -> Unit,
    onOpenBrowser: (String) -> Unit,
    onShareItem: (String) -> Unit,
    onAudioQuick: (String) -> Unit,
    onSendToQuickCut: (List<String>, String?, String?) -> Unit,
    onOneTapEdit: (List<String>, String?) -> Unit,
    onSendToSpeech: (List<String>, String) -> Unit,
) {
    val context = LocalContext.current
    val store = context.concat.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val jobs by store.downloads.jobs.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    val scope = rememberCoroutineScope()

    val jobsByKey = remember(jobs) {
        jobs.values.filter { it.key.isNotBlank() }.associateBy { it.key }
    }
    val byKey = remember(ui.allWorks) { ui.allWorks.associateBy { it.key } }

    var lifecycleResumed by remember { mutableStateOf(true) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { lifecycleResumed = true }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { lifecycleResumed = false }

    val items = remember(route) {
        val base = when {
            route.creatorKey.isNotEmpty() -> store.creatorAllWorks(route.creatorKey, route.byLikes)
            route.filter != null -> route.filter.apply(
                ui.allWorks,
                ui.trash,
                jobsByKey,
                route.speechMatchedKeys,
                route.speechExcludedKeys,
            )
            route.siteFilter.isNotEmpty() -> ui.allWorks.filter { it.site.code == route.siteFilter }
            else -> ui.allWorks
        }
        base.ifEmpty { ui.allWorks }
    }
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val initialIndex = remember(items, route.startKey) {
        items.indexOfFirst { it.key == (resume.key ?: route.startKey) }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(initialPage = initialIndex) { items.size }
    var muted by remember { mutableStateOf(false) }
    var studyTab by remember { mutableStateOf<Int?>(null) } // null = closed, 0=copy, 1=data, 2=draft
    var showToolsSheet by remember { mutableStateOf(false) }
    var showTasksSheet by remember { mutableStateOf(false) }
    var labelEditItem by remember { mutableStateOf<MaterialItem?>(null) }
    var cleanItem by remember { mutableStateOf<MaterialItem?>(null) }
    var coverPreview by remember { mutableStateOf<Pair<String, File>?>(null) }
    var detailItem by remember { mutableStateOf<MaterialItem?>(null) }
    var album by remember { mutableStateOf<MaterialItem?>(null) }
    var audio by remember { mutableStateOf<MaterialItem?>(null) }
    val withWritePermission = rememberMaterialWritePermission()

    // Pending auto-continue into Editor / QuickCut after inline download finishes
    var pendingAutoTarget by remember { mutableStateOf<Pair<String, VideoAction>?>(null) }
    var pendingAutoSeenLive by remember(pendingAutoTarget) { mutableStateOf(false) }

    var currentPosMs by remember { mutableIntStateOf(resume.position) }
    var dragging by remember { mutableStateOf(false) }
    var currentSlideIndex by remember { mutableIntStateOf(0) }

    val curItem = items.getOrNull(pagerState.currentPage)?.let { byKey[it.key] ?: it }
    var showSplitPopup by remember(curItem?.key) { mutableStateOf(false) }

    LaunchedEffect(pagerState.currentPage, curItem?.key) {
        currentSlideIndex = 0
        if (curItem?.key != resume.key) currentPosMs = 0
        val pending = pendingAutoTarget
        if (pending != null && curItem != null && pending.first != curItem.key) {
            pendingAutoTarget = null
        }
        curItem?.let { item ->
            withContext(Dispatchers.IO) { store.recordViewed(item.key) }
        }
    }

    fun send(item: MaterialItem, action: VideoAction) {
        pendingAutoTarget = null
        if (item.isAlbum) {
            val copy = item.studyDraft.ifBlank { item.originalCaption }
            if (action.quick) onSendToQuickCut(item.editableMediaPaths, copy, null)
            else onOneTapEdit(item.editableMediaPaths, copy)
        } else {
            resume.key = item.key
            resume.position = currentPosMs
            onVideo(VideoRequest(item.editableMediaPaths, action, item.key))
        }
    }
    LaunchedEffect(ui.downloadedWorks, jobsByKey, pendingAutoTarget, curItem?.key) {
        val pending = pendingAutoTarget ?: return@LaunchedEffect
        val ready = ui.downloadedWorks.firstOrNull { it.key == pending.first && it.downloaded }
        if (ready != null) {
            pendingAutoTarget = null
            if (curItem?.key == pending.first && ready.editableMediaPaths.isNotEmpty()) send(ready, pending.second)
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
            pendingAutoTarget = null
        }
    }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    val downloadPrompt = rememberDownloadPrompt()
    fun triggerInlineDownload(item: MaterialItem, openTasksIfLive: Boolean = true, onStarted: () -> Unit = {}) {
        val job = jobsByKey[item.key]
        if (job?.ready != null) {
            showTasksSheet = true
            return
        }
        if (job?.live == true) {
            if (openTasksIfLive) showTasksSheet = true
            onStarted(); return
        }
        if (job != null && job.retryable) {
            MaterialTransferService.retry(context, listOf(job))
            onStarted(); return
        }
        val url = MaterialWorkTable.cleanWorkUrl(item.row)
        if (url.isBlank()) {
            toast("缺少可下载链接")
            return
        }
        downloadPrompt.request(imagesOnly = item.isAlbum) {
            if (MaterialTransferService.submitLink(context, url, it)) onStarted()
        }
    }

    fun triggerEditOrQuick(item: MaterialItem, action: VideoAction) {
        if (item.downloaded && item.editableMediaPaths.isNotEmpty()) {
            send(item, action)
            return
        }
        if (item.site == MaterialSite.LOCAL) {
            toast("本地原片不可用")
            return
        }
        triggerInlineDownload(item, openTasksIfLive = false) {
            pendingAutoTarget = item.key to action
            toast("原片下载后自动执行「${action.title}」")
        }
    }

    val overlayActive = preparing || studyTab != null || showToolsSheet || showSplitPopup || showTasksSheet ||
        labelEditItem != null || cleanItem != null || coverPreview != null || detailItem != null ||
        album != null || audio != null || !lifecycleResumed

    BackHandler {
        when {
            studyTab != null -> studyTab = null
            showSplitPopup -> showSplitPopup = false
            showToolsSheet -> showToolsSheet = false
            else -> onBack()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        VerticalPager(
            state = pagerState,
            userScrollEnabled = !overlayActive && !dragging,
            modifier = Modifier.fillMaxSize(),
        ) { pageIndex ->
            val rawItem = items[pageIndex]
            val liveItem = byKey[rawItem.key] ?: rawItem
            val isCurrent = pagerState.currentPage == pageIndex

            FeedPageContent(
                item = liveItem,
                job = jobsByKey[liveItem.key],
                restricted = route.filter?.restricted == true || route.creatorKey.isNotEmpty() || liveItem.isOffline,
                isCurrent = isCurrent && !overlayActive,
                muted = muted,
                onPositionChange = { if (isCurrent) currentPosMs = it },
                onSlideChange = { if (isCurrent) currentSlideIndex = it },
                onOpenStudy = { tab -> studyTab = tab },
                onOpenCreator = {
                    if (route.creatorKey.isNotEmpty()) onBack()
                    else if (liveItem.hasKnownCreator) onOpenCreator(liveItem.creatorKey, liveItem.key)
                    else studyTab = 1
                },
                onRequestMedia = { triggerInlineDownload(liveItem) },
                resumeAt = resume.position.takeIf { resume.key == liveItem.key },
                onDrag = { dragging = it },
                onEditOriginal = { triggerEditOrQuick(liveItem, VideoAction.EDIT) },
                onChooseSplit = { if (isCurrent) showSplitPopup = true },
            )
        }

        // Top translucent bar (Decision 3A: Back | Counter | Compact Mute Icon + "工具")
        Row(
            Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.68f), Color.Transparent)))
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(Radii.md))
                    .clickable(onClick = onBack)
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ConcatIcon(ConcatIcons.ChevronLeft, tint = Color.White, size = 20.dp)
                Spacer(Modifier.width(4.dp))
                Text(
                    if (route.creatorKey.isEmpty()) locale.text("bkcut.material.title") else locale.text("bkcut.material.creatorHome"),
                    style = ConcatType.heading,
                    color = Color.White,
                )
            }
            Spacer(Modifier.weight(1f))
            if (curItem != null) {
                Text(
                    if (curItem.downloaded && curItem.isAlbum && curItem.pageCount > 1) "${curItem.site.labelZh} · ${currentSlideIndex + 1} / ${curItem.pageCount} 页"
                    else "${curItem.site.labelZh} · ${pagerState.currentPage + 1} / ${items.size}",
                    style = ConcatType.label,
                    color = Color.White.copy(alpha = 0.92f),
                    modifier = Modifier.clickable { studyTab = 1 },
                )
            }
            Spacer(Modifier.weight(1f))
            // Compact mute toggle icon beside "工具" (Decision 3A)
            IconAction(
                if (muted) ConcatIcons.VolumeOff else ConcatIcons.Volume,
                locale.text(if (muted) "bkcut.material.unmute" else "bkcut.material.mute"),
                onClick = { muted = !muted },
                tint = Color.White,
                size = 19.dp,
                box = 36.dp,
            )
            if (curItem != null) {
                val toolsLabel = when {
                    curItem.downloaded && curItem.isAlbum && curItem.pageCount > 1 -> "图集"
                    curItem.downloaded && curItem.isAlbum -> "单图"
                    else -> "工具"
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(Radii.md))
                        .clickable { showToolsSheet = true }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(toolsLabel, style = ConcatType.heading.copy(fontSize = 15.sp), color = Color.White)
                }
            }
        }

        // Integrated StudySheet bottom overlay with dismiss scrim
        val activeTab = studyTab
        if (activeTab != null && curItem != null) {
            MaterialStudySheet(
                item = curItem,
                initialTab = activeTab,
                positionMs = currentPosMs,
                slideNumber = currentSlideIndex + 1,
                onDismiss = { studyTab = null },
                onAnalyze = { tabKind -> studyTab = null; onAnalyze(curItem.key, tabKind) },
                onExtractAudio = {
                    if (curItem.audioLocalPath.isNotBlank()) audio = curItem
                    else withWritePermission { MaterialTransferService.startAudioExtract(context, curItem.key) }
                },
                onSendToSpeech = { draft ->
                    studyTab = null
                    if (curItem.downloaded) {
                        onSendToSpeech(curItem.editableMediaPaths, draft.ifBlank { curItem.originalCaption })
                    } else {
                        toast("请先下载原片再送去配音")
                    }
                },
                onCreateEdit = {
                    studyTab = null
                    triggerEditOrQuick(curItem, VideoAction.EDIT)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }

    if (showSplitPopup && curItem != null) {
        MaterialSplitDialog(onDismiss = { showSplitPopup = false }) { action ->
            showSplitPopup = false
            triggerEditOrQuick(curItem, action)
        }
    }

    // Unified WorkToolsSheet from top-right "工具" (Decision 3A)
    if (showToolsSheet && curItem != null) {
        MaterialWorkToolsSheet(
            item = curItem,
            job = jobsByKey[curItem.key],
            restricted = route.filter?.restricted == true || route.creatorKey.isNotEmpty() || curItem.isOffline,
            onDismiss = { showToolsSheet = false },
            onToggleFavorite = { scope.launch(Dispatchers.IO) { store.toggleFavorite(curItem.key) } },
            onOpenLabels = { labelEditItem = curItem },
            onShareItem = { onShareItem(curItem.key) },
            onOpenSource = {
                val url = MaterialWorkTable.cleanWorkUrl(curItem.row)
                if (url.isBlank()) toast("无可用来源链接")
                else runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    .onFailure { toast("没有可用浏览器") }
            },
            onEdit = { triggerEditOrQuick(curItem, it) },
            onDownloadOrTask = { triggerInlineDownload(curItem) },
            onPickAlbumPages = { album = curItem },
            onAnalyzeSpeech = { onAnalyze(curItem.key, 0) },
            onExtractOrOpenAudio = {
                if (curItem.audioLocalPath.isNotEmpty()) audio = curItem
                else withWritePermission { MaterialTransferService.startAudioExtract(context, curItem.key) }
            },
            onOpenBrowser = { onOpenBrowser(curItem.site.canonicalWorkUrl(curItem.workId)) },
            onOpenCreator = {
                if (route.creatorKey.isNotEmpty()) onBack()
                else onOpenCreator(curItem.creatorKey, curItem.key)
            },
            onViewCover = { (curItem.coverFile ?: curItem.thumbFile)?.let { f -> coverPreview = curItem.title to f } },
            onShowDetails = { detailItem = curItem },
            onCompleteMetadata = { force, restore ->
                toast("正在联网获取资料…")
                scope.launch {
                    val msg = withContext(Dispatchers.IO) { store.refreshMetadata(listOf(curItem), force, restore) }
                    toast(msg)
                }
            },
            onOpenClean = { cleanItem = curItem },
        )
    }

    if (showTasksSheet) {
        MaterialTaskCenterDialog(store = store, scopedWorks = items, onDismiss = { showTasksSheet = false })
    }

    labelEditItem?.let { m ->
        MaterialLabelEditSheet(items = listOf(m), store = store, onDismiss = { labelEditItem = null }, onDone = ::toast)
    }
    cleanItem?.let { m ->
        MaterialCleanSheet(
            items = listOf(m),
            isTrash = false,
            store = store,
            onDismiss = { cleanItem = null },
            onDone = { msg ->
                toast(msg)
                if (store.itemByKey(m.key) == null) onBack()
            },
        )
    }
    album?.let { m ->
        AlbumPages(
            m,
            { album = null },
            { onOneTapEdit(it, null) },
            { onSendToQuickCut(it, m.studyDraft.ifBlank { m.originalCaption }, null) },
        )
    }
    audio?.let { m -> ExtractedAudio(m, { audio = null }) { onAudioQuick(it) } }
    coverPreview?.let { (title, file) ->
        val bmp = rememberBoundedImageBitmap(file.absolutePath, 1440)
        MaterialActionSheet(title = title, onDismiss = { coverPreview = null }) {
            if (bmp != null) {
                Image(bmp, null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp))
            }
        }
    }
    detailItem?.let { item ->
        val summary = buildString {
            append(item.author).append(" · ").append(item.site.labelZh)
            if (item.width > 0 && item.height > 0) append("\n${item.width} × ${item.height}")
            append(" · ").append(item.statusBadge(jobsByKey[item.key]).second)
            if (item.bytes > 0L) append(String.format(Locale.CHINA, " · %.1f MiB", item.bytes / 1048576.0))
            append("\n\n").append(item.originalCaption.ifBlank { item.title })
        }
        MaterialActionSheet(title = "作品详情", onDismiss = { detailItem = null }) { SheetNote(summary) }
    }
}

// A seek into the audio tail can leave a paused VideoView black. Read only the final
// video GOP and use the latest presentation timestamp (B-frames can be reordered).
private fun lastVideoFrame(path: String, durationMs: Int): Int {
    val media = MediaExtractor()
    return try {
        media.setDataSource(path)
        val video = (0 until media.trackCount).first {
            media.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        media.selectTrack(video)
        media.seekTo(durationMs * 1000L - 1, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        var last = -1L
        while (media.sampleTime >= 0) {
            last = maxOf(last, media.sampleTime)
            if (!media.advance()) break
        }
        check(last >= 0)
        (last / 1000L).toInt().coerceIn(0, durationMs - 1)
    } catch (_: Exception) {
        (durationMs - 34).coerceAtLeast(0)
    } finally {
        media.release()
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun FeedPageContent(
    item: MaterialItem,
    job: DownloadJob?,
    restricted: Boolean,
    isCurrent: Boolean,
    muted: Boolean,
    onPositionChange: (Int) -> Unit,
    onSlideChange: (Int) -> Unit,
    onOpenStudy: (Int) -> Unit,
    onOpenCreator: () -> Unit,
    onRequestMedia: () -> Unit,
    resumeAt: Int?, onDrag: (Boolean) -> Unit,
    onEditOriginal: () -> Unit,
    onChooseSplit: () -> Unit,
) {
    var paused by remember(item.key) { mutableStateOf(resumeAt != null) }
    var durationMs by remember(item.key) { mutableIntStateOf(item.durationMs.toInt().coerceAtLeast(0)) }
    var posMs by remember(item.key) { mutableIntStateOf(resumeAt ?: 0) }
    var scrubbing by remember(item.key, isCurrent) { mutableStateOf(false) }
    var releaseMs by remember(item.key, durationMs) { mutableStateOf<Int?>(null) }
    var seekHoldUntil by remember(item.key) { mutableLongStateOf(0L) }
    var playerRef by remember(item.key) { mutableStateOf<MediaPlayer?>(null) }
    var videoViewRef by remember(item.key) { mutableStateOf<VideoView?>(null) }

    var lastFrame by remember(item.key, durationMs) { mutableIntStateOf((durationMs - 34).coerceAtLeast(0)) }
    val videoFile = item.localFile?.takeIf { !item.isAlbum && item.downloaded }
    var frameReady by remember(videoFile, durationMs) { mutableStateOf(false) }
    LaunchedEffect(videoFile, durationMs, isCurrent) {
        if (videoFile != null && isCurrent && durationMs > 0 && !frameReady) {
            val duration = durationMs
            lastFrame = withContext(Dispatchers.IO) { lastVideoFrame(videoFile.path, duration) }
            frameReady = true
        }
    }
    val latestMuted by rememberUpdatedState(muted)
    val latestIsCurrent by rememberUpdatedState(isCurrent)
    val latestPaused by rememberUpdatedState(paused || scrubbing)
    val latestFrame by rememberUpdatedState(if (frameReady) lastFrame else null)

    LaunchedEffect(muted, playerRef) {
        val vol = if (muted) 0f else 1f
        runCatching { playerRef?.setVolume(vol, vol) }
    }

    LaunchedEffect(isCurrent, paused, videoViewRef, scrubbing) {
        val vv = videoViewRef ?: return@LaunchedEffect
        if (isCurrent && !paused && !scrubbing) {
            if (!vv.isPlaying) runCatching { vv.start() }
        } else {
            if (vv.isPlaying) runCatching { vv.pause() }
        }
    }

    // Preserved smooth scrubbing loop: during drag thumb owns position once per display frame.
    LaunchedEffect(scrubbing, videoViewRef) {
        var last = -1
        while (scrubbing) {
            withFrameNanos { }
            if (scrubbing && last != posMs) {
                last = posMs
                runCatching { playerRef?.seekTo(last.toLong(), MediaPlayer.SEEK_CLOSEST_SYNC) }
            }
        }
    }
    LaunchedEffect(isCurrent, paused, videoViewRef, scrubbing) {
        if (scrubbing) return@LaunchedEffect
        while (isCurrent && !paused) {
            delay(300)
            if (SystemClock.elapsedRealtime() < seekHoldUntil) continue
            val cur = runCatching { videoViewRef?.currentPosition ?: 0 }.getOrDefault(0)
            posMs = cur
            onPositionChange(cur)
        }
    }

    val isDownloading = job?.phase == DownloadPhase.RUNNING
    val isQueued = job?.phase == DownloadPhase.QUEUED
    val isBusyDownload = isDownloading || isQueued

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (item.downloaded && item.isAlbum && item.albumFiles.isNotEmpty()) {
            val albumPager = rememberPagerState { item.albumFiles.size }
            LaunchedEffect(albumPager.currentPage) { onSlideChange(albumPager.currentPage) }
            HorizontalPager(state = albumPager, modifier = Modifier.fillMaxSize()) { idx ->
                val f = item.albumFiles[idx]
                val isSlideVideo = f.extension.equals("mp4", ignoreCase = true)
                if (isSlideVideo) {
                    val slideActive = isCurrent && albumPager.currentPage == idx && !paused
                    val latestSlideActive by rememberUpdatedState(slideActive)
                    var slideVv by remember(f.absolutePath) { mutableStateOf<VideoView?>(null) }
                    var slideMp by remember(f.absolutePath) { mutableStateOf<MediaPlayer?>(null) }
                    LaunchedEffect(muted, slideMp) {
                        val vol = if (muted) 0f else 1f
                        runCatching { slideMp?.setVolume(vol, vol) }
                    }
                    LaunchedEffect(slideActive, slideVv) {
                        val vv = slideVv ?: return@LaunchedEffect
                        if (slideActive) {
                            if (!vv.isPlaying) runCatching { vv.start() }
                        } else {
                            if (vv.isPlaying) runCatching { vv.pause() }
                        }
                    }
                    key(f.absolutePath) {
                        AndroidView(
                            factory = { ctx ->
                                VideoView(ctx).apply {
                                    setVideoPath(f.absolutePath)
                                    setOnErrorListener { _, _, _ -> true }
                                    setOnPreparedListener { mp ->
                                        slideMp = mp
                                        mp.isLooping = true
                                        val vol = if (latestMuted) 0f else 1f
                                        mp.setVolume(vol, vol)
                                        if (latestSlideActive) start()
                                    }
                                    slideVv = this
                                }
                            },
                            modifier = Modifier.fillMaxSize().clickable { paused = !paused },
                        )
                    }
                    DisposableEffect(f.absolutePath) {
                        onDispose {
                            runCatching { slideVv?.stopPlayback() }
                            slideMp = null
                            slideVv = null
                        }
                    }
                } else {
                    val bmp = rememberBoundedImageBitmap(f.absolutePath, 1440)
                    Box(Modifier.fillMaxSize().clickable { onOpenStudy(1) }, contentAlignment = Alignment.Center) {
                        if (bmp != null) {
                            Image(bmp, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                        }
                    }
                }
            }
        } else if (item.downloaded && item.localFile != null && item.localFile.isFile) {
            val videoPath = item.localFile.absolutePath
            key(videoPath) {
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setVideoPath(videoPath)
                            setOnErrorListener { _, _, _ -> true }
                            setOnPreparedListener { mp ->
                                playerRef = mp
                                mp.isLooping = true
                                val vol = if (latestMuted) 0f else 1f
                                mp.setVolume(vol, vol)
                                durationMs = mp.duration.coerceAtLeast(0)
                                val limit = latestFrame ?: (durationMs - 34).coerceAtLeast(0)
                                if (posMs > 0 || latestPaused) mp.seekTo(minOf(posMs, limit).toLong(), MediaPlayer.SEEK_CLOSEST)
                                if (latestIsCurrent && !latestPaused) start()
                            }
                            videoViewRef = this
                        }
                    },
                    modifier = Modifier.fillMaxSize().clickable { paused = !paused },
                )
            }
            DisposableEffect(videoPath) {
                onDispose {
                    runCatching { videoViewRef?.stopPlayback() }
                    playerRef = null
                    videoViewRef = null
                }
            }
            if (paused) {
                Box(
                    Modifier.align(Alignment.Center).size(64.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    ConcatIcon(ConcatIcons.Play, tint = Color.White, size = 30.dp)
                }
            }
        } else {
            // Non-local 3-state display (0.9.26 parity: preview cover OR centered title card)
            val previewFile = item.coverFile ?: item.thumbFile
            val previewBmp = rememberBoundedImageBitmap(previewFile?.absolutePath, 1440)
            Box(
                Modifier.fillMaxSize().clickable { onOpenStudy(0) },
                contentAlignment = Alignment.Center,
            ) {
                if (previewBmp != null) {
                    Image(previewBmp, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                } else {
                    Text(
                        item.title,
                        style = ConcatType.title.copy(fontSize = 18.sp),
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 26.dp, end = 74.dp),
                    )
                }
            }
        }

        val seekHeight = if (item.downloaded && !item.isAlbum && durationMs > 0) 48.dp else 0.dp
        // Author and caption avoid the right rail. The seekbar below gets the full safe width.
        // Draw the scrim behind the rail so the actions stay legible.
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .padding(bottom = seekHeight)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.80f))))
                .padding(start = Spacing.lg, end = 92.dp, top = 28.dp, bottom = Spacing.sm),
        ) {
            val authorName = item.row.optString("author").trim()
            if (authorName.isNotEmpty()) {
                Text(
                    "@$authorName${if (item.hasKnownCreator) " ›" else ""}",
                    style = ConcatType.title,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(onClick = onOpenCreator),
                )
                Spacer(Modifier.height(4.dp))
            }

            // 0.9.26 showPendingCaption logic: hide failure text while busy downloading, avoid duplicating centered title
            val rawCaption = item.originalCaption.ifBlank { item.title }
            val failureNote = job?.takeIf { it.phase == DownloadPhase.FAILED }?.message
                ?.ifBlank { "下载失败" }
                ?: item.personal.optString("failure")
            val shownCaption = if (item.downloaded) {
                rawCaption
            } else {
                val baseCaption = if (item.hasPreview || rawCaption != item.title) rawCaption else ""
                if (isBusyDownload || failureNote.isBlank()) baseCaption
                else "$failureNote\n$baseCaption".trim()
            }
            if (shownCaption.isNotEmpty()) {
                Text(
                    shownCaption,
                    style = ConcatType.body,
                    color = Color.White.copy(alpha = 0.92f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable { onOpenStudy(0) },
                )
            }

            if (!item.downloaded && item.site != MaterialSite.LOCAL) {
                Spacer(Modifier.height(10.dp))
                val actionLabel = when {
                    isBusyDownload -> {
                        val pct = job?.percent ?: -1
                        when {
                            pct >= 0 -> "下载中 $pct%"
                            isDownloading -> "下载中"
                            else -> "排队中"
                        }
                    }
                    job?.phase == DownloadPhase.PAUSED -> "已暂停 · 继续下载"
                    job?.phase == DownloadPhase.INTERRUPTED -> "下载中断 · 重试"
                    job?.ready != null || item.personal.has("review") -> "待核对 · 查看任务"
                    item.isClearedMedia -> "重新下载原片"
                    failureNote.isNotBlank() -> if (restricted) "下载失败 · 联网重试" else "下载失败 · 重试"
                    else -> if (restricted) "联网下载原片" else "下载原片"
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(ConcatColors.accent)
                        .alpha(if (isBusyDownload) 0.88f else 1f)
                        .clickable(enabled = !isBusyDownload, onClick = onRequestMedia),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        actionLabel,
                        style = ConcatType.heading.copy(fontSize = 15.sp),
                        color = ConcatColors.onAccent,
                        modifier = Modifier.padding(bottom = if (isBusyDownload) 6.dp else 0.dp),
                    )
                    if (isBusyDownload) {
                        val pct = job?.percent ?: -1
                        if (pct in 0..100) {
                            LinearProgressIndicator(
                                progress = { pct / 100f },
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 5.dp)
                                    .height(4.dp)
                                    .clip(CircleShape),
                                color = ConcatColors.onAccent,
                                trackColor = ConcatColors.onAccent.copy(alpha = 0.25f),
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 5.dp)
                                    .height(4.dp)
                                    .clip(CircleShape),
                                color = ConcatColors.onAccent,
                                trackColor = ConcatColors.onAccent.copy(alpha = 0.25f),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
        }
        if (item.downloaded && !item.isAlbum && durationMs > 0) {
            DisposableEffect(item.key, isCurrent) {
                onDispose { if (scrubbing) onDrag(false) }
            }
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(48.dp).padding(horizontal = 6.dp)) {
                if (scrubbing) {
                    fun time(ms: Int) = "%02d:%02d".format(ms / 60000, ms / 1000 % 60)
                    Text(time(posMs) + " / " + time(durationMs), color = Color.White,
                        style = ConcatType.caption, modifier = Modifier.align(Alignment.TopCenter))
                }
                Slider(
                    value = posMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                    onValueChange = {
                        onDrag(true)
                        scrubbing = true
                        posMs = it.toInt()
                    },
                    onValueChangeFinished = {
                        posMs = releaseMs ?: posMs
                        releaseMs = null
                        val target = minOf(posMs, lastFrame)
                        seekHoldUntil = SystemClock.elapsedRealtime() + 600L
                        runCatching {
                            playerRef?.seekTo(target.toLong(), MediaPlayer.SEEK_CLOSEST) ?: videoViewRef?.seekTo(target)
                        }
                        onPositionChange(target)
                        scrubbing = false
                        onDrag(false)
                    },
                    valueRange = 0f..durationMs.toFloat(),
                    thumb = { Box(Modifier.size(12.dp).background(ConcatColors.accent, CircleShape)) },
                    track = {
                        Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.35f))) {
                            Box(Modifier.fillMaxWidth((posMs.toFloat() / durationMs).coerceIn(0f, 1f))
                                .height(4.dp).background(ConcatColors.accent))
                        }
                    },
                    // Slider may skip the last move on a busy decoder. Observe the up
                    // coordinate without consuming gestures or replacing accessibility actions.
                    modifier = Modifier.fillMaxSize().pointerInput(item.key, durationMs) {
                        val inset = 6.dp.toPx()
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            releaseMs = null
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!pointer.pressed) {
                                    val span = (size.width - 2 * inset).coerceAtLeast(1f)
                                    val fraction = ((pointer.position.x - inset) / span).coerceIn(0f, 1f)
                                    releaseMs = (fraction * durationMs).toInt()
                                    break
                                }
                            }
                        }
                    },
                )
            }
        }

        // Keep the video actions visible when metrics scroll on compact screens.
        Column(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(top = 56.dp, end = 4.dp, bottom = seekHeight + 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                val avatarBmp = rememberBoundedImageBitmap(item.avatarFile?.absolutePath, 192)
                Box(Modifier.size(48.dp).clickable(onClick = onOpenCreator), contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(ConcatColors.launchRaised)
                            .border(1.dp, Color.White, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (avatarBmp != null) {
                            Image(avatarBmp, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        } else {
                            Text(item.author.take(1), style = ConcatType.heading, color = Color.White)
                        }
                    }
                }

                RailAction(ConcatIcons.MaskHeart, "点赞") { onOpenStudy(1) }
                RailAction(CommentIcon, "评论") { onOpenStudy(1) }
                RailAction(ConcatIcons.MaskStar, "收藏") { onOpenStudy(1) }
                RailAction(ConcatIcons.Book, "文案") { onOpenStudy(0) }
            }
            RailAction(ConcatIcons.Razor, VideoAction.EDIT.title, onEditOriginal)
            if (!item.isAlbum) RailAction(ConcatIcons.Split, "分割", onChooseSplit)
        }
    }
}

private val CommentIcon by lazy {
    ImageVector.Builder("comments", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            pathData = addPathNodes("M21 11.5a9 9 0 0 1-9 9 10 10 0 0 1-4.3-1L3 21l1.5-4.5A9 9 0 1 1 21 11.5Z M8 12h.1 M12 12h.1 M16 12h.1"),
            stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
        )
    }.build()
}

@Composable
private fun RailAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier.width(72.dp).heightIn(min = 48.dp).clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box {
            // Follow the glyph contour so light frames stay legible without a button background.
            ConcatIcon(icon, Modifier.offset(y = 1.dp).blur(1.dp), tint = Color.Black.copy(alpha = 0.55f), size = 24.dp)
            ConcatIcon(icon, tint = Color.White, size = 24.dp)
        }
        Spacer(Modifier.height(2.dp))
        Text(label, style = ConcatType.caption.copy(shadow = Shadow(Color.Black, blurRadius = 4f)),
            color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Dark rounded StudySheet aligned 1:1 with 0.9.26 StudySheet + BK CUT bridges:
 * - Tab 0 ("文案"): inline spoken transcript extraction/view + Copy Full / Proofread + original caption/tags/music/link
 * - Tab 1 ("数据"): 2x3 big metric grid + creator/platform/like-rate/rank/published/observed
 * - Tab 2 ("学习稿"): generate/timestamp/edit + extract audio / send to speech + bottom Copy / Send to Edit
 */
@Composable
private fun MaterialStudySheet(
    item: MaterialItem,
    initialTab: Int,
    positionMs: Int,
    slideNumber: Int,
    onDismiss: () -> Unit,
    onExtractAudio: () -> Unit,
    onAnalyze: (initialTab: Int) -> Unit,
    onSendToSpeech: (String) -> Unit,
    onCreateEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val app = context.concat
    val store = app.materials
    val locale = LocalMobileLocale.current
    val scope = rememberCoroutineScope()
    var tab by remember(item.key, initialTab) { mutableIntStateOf(initialTab) }
    var draft by remember(item.key) { mutableStateOf(item.studyDraft) }
    var savedDraft by remember(item.key) { mutableStateOf(item.studyDraft) }
    var replaceDraft by remember(item.key) { mutableStateOf(false) }

    // Spoken transcript state for Tab 0 (0.9.26 StudySheet.readSpeech parity)
    var speechText by remember(item.key) { mutableStateOf("") }
    var speechModel by remember(item.key) { mutableStateOf("") }
    var speechBusy by remember(item.key) { mutableStateOf(false) }
    var speechTaskId by remember(item.key) { mutableStateOf("") }
    var speechNotice by remember(item.key) { mutableStateOf("") }
    var speechLoaded by remember(item.key) { mutableStateOf(false) }

    val latestDraft by rememberUpdatedState(draft)
    val latestSavedDraft by rememberUpdatedState(savedDraft)
    val latestSpeechTaskId by rememberUpdatedState(speechTaskId)

    LaunchedEffect(item.key, draft) {
        if (draft == savedDraft) return@LaunchedEffect
        delay(350)
        val ok = withContext(Dispatchers.IO) { store.saveStudyDraft(item.key, draft) }
        if (ok) savedDraft = draft
    }

    DisposableEffect(item.key) {
        onDispose {
            val activeTask = latestSpeechTaskId
            if (activeTask.isNotEmpty()) {
                app.scope.launch {
                    runCatching {
                        app.api.request(JSONObject().put("method", "material.analyze").put("task", activeTask).put("action", "cancel"))
                    }
                }
            }
            if (latestDraft != latestSavedDraft) {
                val pendingDraft = latestDraft
                val key = item.key
                app.scope.launch(Dispatchers.IO) {
                    runCatching { store.saveStudyDraft(key, pendingDraft) }
                }
            }
        }
    }

    fun loadOrExtractSpeech(extract: Boolean) {
        val media = item.primaryMediaPath ?: return
        if (item.isAlbum || !item.downloaded || speechBusy) return
        val token = UUID.randomUUID().toString()
        speechTaskId = token
        speechBusy = true
        speechNotice = if (extract) "正在提取视频口播…" else ""
        scope.launch {
            try {
                val query = JSONObject()
                        .put("method", "material.analyze")
                        .put("path", media)
                        .put("work", item.key)
                        .put("action", if (extract) "speech" else "read")
                        .put("task", token)
                        .put("model", speechModel)
                var res = app.api.request(query) as JSONObject
                val installed = res.optJSONArray("models") ?: JSONArray()
                val preferred = context.captionModelChoice
                if (!extract && preferred != null && preferred != res.optString("model") &&
                    (0 until installed.length()).any { installed.getString(it) == preferred }) {
                    res = app.api.request(query.put("model", preferred)) as JSONObject
                }
                if (speechTaskId != token) return@launch
                speechModel = res.optString("model", speechModel)
                val arr = res.optJSONArray("lines")
                val joined = buildString {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val t = arr.optJSONObject(i)?.optString("text").orEmpty().trim()
                            if (t.isNotEmpty()) {
                                if (isNotEmpty()) append('\n')
                                append(t)
                            }
                        }
                    }
                }
                speechText = joined
                speechLoaded = true
                speechNotice = if (extract && joined.isEmpty()) "未识别到口播内容" else ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (speechTaskId == token) {
                    speechLoaded = true
                    if (extract) speechNotice = e.message ?: "提取口播失败"
                }
            } finally {
                if (speechTaskId == token) {
                    speechBusy = false
                    speechTaskId = ""
                }
            }
        }
    }

    LaunchedEffect(item.key, tab) {
        if (tab == 0 && item.downloaded && !item.isAlbum && !speechLoaded && !speechBusy) {
            loadOrExtractSpeech(extract = false)
        }
    }

    fun generate() {
        val baseText = speechText.ifBlank { item.originalCaption.ifBlank { item.title } }
        val next = store.generateLocalStudyDraft(baseText)
        if (next.length > 20_000) {
            Toast.makeText(context, "生成内容超过学习稿长度限制，已保留原稿", Toast.LENGTH_SHORT).show()
            return
        }
        draft = next
    }
    if (replaceDraft) AlertDialog(
        onDismissRequest = { replaceDraft = false },
        title = { Text("替换学习稿") },
        text = { Text("将用作品文案重新生成学习稿，当前修改会被覆盖。") },
        confirmButton = { TextButton(onClick = { replaceDraft = false; generate() }) { Text("替换") } },
        dismissButton = { TextButton(onClick = { replaceDraft = false }) { Text("取消") } },
    )

    fun copyToClipboard(label: String, value: String) {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
    }

    Box(
        modifier
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 340.dp, max = 560.dp)
                .clip(RoundedCornerShape(topStart = Radii.xl, topEnd = Radii.xl))
                .background(ConcatColors.launchPanel)
                .border(1.dp, ConcatColors.line, RoundedCornerShape(topStart = Radii.xl, topEnd = Radii.xl))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {}
                .imePadding()
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        ) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(Modifier.width(36.dp).height(4.dp).clip(CircleShape).background(ConcatColors.lineStrong))
        }
        Spacer(Modifier.height(Spacing.sm))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceChip(locale.text("bkcut.material.studyCopy"), selected = tab == 0, onClick = { tab = 0 })
            ChoiceChip(locale.text("bkcut.material.studyData"), selected = tab == 1, onClick = { tab = 1 })
            ChoiceChip(locale.text("bkcut.material.studyDraft"), selected = tab == 2, onClick = { tab = 2 })
            Spacer(Modifier.weight(1f))
            IconAction(ConcatIcons.Close, locale.text("voiceover.close"), onClick = onDismiss, size = 18.dp, box = 34.dp)
        }
        Spacer(Modifier.height(Spacing.md))

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            when (tab) {
                0 -> {
                    // 0.9.26 Spoken Transcript block inside "文案" tab
                    if (item.downloaded && !item.isAlbum) {
                        if (speechBusy) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(speechNotice.ifBlank { "读取口播中…" }, style = ConcatType.body, color = ConcatColors.fg, modifier = Modifier.weight(1f))
                                TextButton(onClick = {
                                    val t = speechTaskId
                                    if (t.isNotEmpty()) {
                                        app.scope.launch {
                                            runCatching {
                                                app.api.request(JSONObject().put("method", "material.analyze").put("task", t).put("action", "cancel"))
                                            }
                                        }
                                    }
                                }) { Text("取消", color = ConcatColors.accent) }
                            }
                            LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
                            HorizontalDivider(color = ConcatColors.line)
                        } else if (speechText.isNotEmpty()) {
                            Text("口播文案", style = ConcatType.caption, color = ConcatColors.fgDim)
                            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                                GhostButton("复制全文", onClick = { copyToClipboard("口播全文", speechText) }, height = 34.dp)
                                GhostButton("校对与导出", onClick = { onAnalyze(0) }, height = 34.dp)
                            }
                            Text(speechText, style = ConcatType.body, color = ConcatColors.fg)
                            HorizontalDivider(color = ConcatColors.line)
                            Text("发布原文", style = ConcatType.caption, color = ConcatColors.fgDim)
                        } else {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("视频口播", style = ConcatType.body, color = ConcatColors.fg)
                                    if (speechNotice.isNotBlank()) Text(speechNotice, style = ConcatType.caption, color = ConcatColors.fgMuted)
                                }
                                AccentButton("提取文案", onClick = { loadOrExtractSpeech(extract = true) }, height = 34.dp)
                            }
                            HorizontalDivider(color = ConcatColors.line)
                        }
                    }

                    val caption = item.originalCaption.ifBlank { "未获取到作品文案" }
                    Text(caption, style = ConcatType.body, color = ConcatColors.fg)
                    val tags = item.row.optString("tags")
                    if (tags.isNotBlank()) StatRow("话题", tags)
                    val music = item.row.optString("music")
                    if (music.isNotBlank()) StatRow("音乐", music)
                    val url = MaterialWorkTable.cleanWorkUrl(item.row)
                    if (url.isNotBlank()) StatRow("作品链接", url)
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), modifier = Modifier.padding(top = Spacing.sm)) {
                        GhostButton(locale.text("bkcut.material.copyText"), onClick = { copyToClipboard("原文", caption) }, height = 36.dp)
                        if (url.isNotBlank()) {
                            GhostButton(locale.text("bkcut.material.copyLink"), onClick = { copyToClipboard("链接", url) }, height = 36.dp)
                        }
                    }
                }

                1 -> {
                    // 0.9.26 2×3 Metric Grid
                    val shares = MaterialItem.parseCount(item.row, "shares")
                    val metricCells = listOf(
                        "点赞" to MaterialItem.formatMetric(item.likes),
                        "评论" to MaterialItem.formatMetric(item.comments),
                        "收藏" to MaterialItem.formatMetric(item.favoritesCount),
                        "播放" to MaterialItem.formatMetric(item.views),
                        "分享" to MaterialItem.formatMetric(shares),
                        (if (item.isAlbum) "作品" else "时长") to item.durationBadge,
                    )
                    for (rowCells in metricCells.chunked(3)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((label, value) in rowCells) {
                                Column(
                                    Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(Radii.md))
                                        .background(ConcatColors.launchRaised)
                                        .padding(vertical = 10.dp, horizontal = 6.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(value, style = ConcatType.heading.copy(fontSize = 15.sp), color = ConcatColors.fg, maxLines = 1)
                                    Spacer(Modifier.height(2.dp))
                                    Text(label, style = ConcatType.caption, color = ConcatColors.fgDim, maxLines = 1)
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = ConcatColors.line)
                    StatRow("博主", item.author)
                    StatRow("平台", item.site.labelZh)
                    if (item.views > 0L && item.likes in 0..item.views) {
                        StatRow("点赞 / 播放", String.format(Locale.CHINA, "%.2f%%", 100.0 * item.likes / item.views))
                    }
                    StatRow("本机同博主点赞排名", store.likeRankForCreator(item))
                    val pub = MaterialWorkTable.cell(item.row, MaterialWorkTable.KEYS.indexOf("published"))
                    if (pub.isNotBlank()) StatRow("发布", pub)
                    val obs = MaterialWorkTable.cell(item.row, MaterialWorkTable.KEYS.indexOf("observed"))
                    if (obs.isNotBlank()) StatRow("采集", obs)
                }

                2 -> {
                    val stamp = if (item.isAlbum) "第 $slideNumber 页" else String.format(Locale.ROOT, "%02d:%02d", positionMs / 60000, positionMs / 1000 % 60)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallPill(locale.text("bkcut.material.generateDraft"), accent = false) {
                            if (draft.isNotBlank()) replaceDraft = true else generate()
                        }
                        SmallPill("+ $stamp", accent = false) {
                            draft = ((if (draft.isBlank()) "" else "$draft\n") + "[$stamp] ").take(20_000)
                        }
                        if (!item.isAlbum && item.downloaded) {
                            SmallPill("高级选镜", accent = false) {
                                scope.launch {
                                    if (draft != savedDraft) {
                                        val ok = withContext(Dispatchers.IO) { store.saveStudyDraft(item.key, draft) }
                                        if (!ok) return@launch
                                        savedDraft = draft
                                    }
                                    onAnalyze(1)
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!item.isAlbum && item.downloaded) {
                            SmallPill(
                                locale.text(if (item.audioLocalPath.isBlank()) "bkcut.material.extractAudio" else "bkcut.material.openAudio"),
                                accent = false,
                                onClick = onExtractAudio,
                            )
                        }
                        SmallPill(locale.text("bkcut.material.sendToSpeech"), accent = true) {
                            onSendToSpeech(draft)
                        }
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it.take(20_000) },
                        textStyle = ConcatType.body.copy(color = ConcatColors.fg),
                        cursorBrush = SolidColor(ConcatColors.accent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 130.dp)
                            .clip(RoundedCornerShape(Radii.md))
                            .background(ConcatColors.page)
                            .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                            .padding(Spacing.md),
                        decorationBox = { field ->
                            Box {
                                if (draft.isEmpty()) Text("写下开场、转折和结尾…", style = ConcatType.body, color = ConcatColors.fgDim)
                                field()
                            }
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(Spacing.sm))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            GhostButton(
                locale.text("bkcut.material.copyText"),
                onClick = { copyToClipboard("学习稿", draft.ifBlank { speechText.ifBlank { item.originalCaption } }) },
                modifier = Modifier.weight(0.4f),
                height = 40.dp,
            )
            AccentButton(
                if (item.downloaded) locale.text("bkcut.material.sendToEdit") else "下载并剪辑",
                onClick = onCreateEdit,
                modifier = Modifier.weight(0.6f),
                height = 40.dp,
            )
        }
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = ConcatType.label, color = ConcatColors.fgDim, modifier = Modifier.width(116.dp))
        Text(value, style = ConcatType.body, color = ConcatColors.fg, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun SmallPill(label: String, accent: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(ConcatColors.raised)
            .border(1.dp, if (accent) ConcatColors.accent else ConcatColors.line, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(label, style = ConcatType.caption, color = if (accent) ConcatColors.accent else ConcatColors.fg, maxLines = 1)
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.material.MaterialItem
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
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Fullscreen vertical-swipe feed player for local downloaded videos & multi-page image albums,
 * with right interaction rail (stats + 1-tap lime "一键剪辑") and integrated StudySheet bottom sheet.
 */
@Composable
fun MaterialFeedScreen(
    route: MaterialRoute.Feed,
    onAnalyze: (String) -> Unit,
    onBack: () -> Unit,
    onOpenCreator: (String, String) -> Unit,
    onAudioQuick: (String) -> Unit,
    onOneTapEdit: (List<String>, String?) -> Unit,
    onSendToSpeech: (List<String>, String) -> Unit,
) {
    val context = LocalContext.current
    val store = context.concat.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current

    val items = remember(route) {
        val base = when {
            route.creatorKey.isNotEmpty() -> store.creatorWorks(route.creatorKey, route.byLikes)
            route.siteFilter.isNotEmpty() -> ui.downloadedWorks.filter { it.site.code == route.siteFilter }
            else -> ui.downloadedWorks
        }
        base.ifEmpty { ui.downloadedWorks }
    }
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val initialIndex = remember(items, route.startKey) {
        items.indexOfFirst { it.key == route.startKey }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(initialPage = initialIndex) { items.size }
    var muted by remember { mutableStateOf(true) }
    var studyTab by remember { mutableStateOf<Int?>(null) } // null = closed, 0=copy, 1=data, 2=draft
    var currentPosMs by remember { mutableIntStateOf(0) }
    var audio by remember { mutableStateOf<MaterialItem?>(null) }
    audio?.let { m -> ExtractedAudio(m, { audio = null }) { onAudioQuick(it) } }
    var currentSlideIndex by remember { mutableIntStateOf(0) }

    LaunchedEffect(pagerState.currentPage) {
        currentSlideIndex = 0
        currentPosMs = 0
    }

    BackHandler {
        if (studyTab != null) studyTab = null else onBack()
    }

    Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        VerticalPager(state = pagerState, modifier = Modifier.fillMaxSize()) { pageIndex ->
            val rawItem = items[pageIndex]
            val liveItem = store.itemByKey(rawItem.key) ?: rawItem
            val isCurrent = pagerState.currentPage == pageIndex

            FeedPageContent(
                item = liveItem,
                isCurrent = isCurrent && studyTab == null,
                muted = muted,
                onPositionChange = { if (isCurrent) currentPosMs = it },
                onSlideChange = { if (isCurrent) currentSlideIndex = it },
                onToggleFavorite = { store.toggleFavorite(liveItem.key) },
                onOpenStudy = { tab -> studyTab = tab },
                onOpenCreator = {
                    if (liveItem.hasKnownCreator) onOpenCreator(liveItem.creatorKey, liveItem.key)
                    else studyTab = 1
                },
                onOneTapEdit = {
                    onOneTapEdit(liveItem.editableMediaPaths, liveItem.studyDraft.ifBlank { liveItem.originalCaption })
                },
            )
        }

        // Top translucent bar
        val curItem = items.getOrNull(pagerState.currentPage)?.let { store.itemByKey(it.key) ?: it }
        Row(
            Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.65f), Color.Transparent)))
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
                    if (curItem.isAlbum && curItem.pageCount > 1) "${curItem.site.labelZh} · ${currentSlideIndex + 1} / ${curItem.pageCount} 页"
                    else "${curItem.site.labelZh} · ${pagerState.currentPage + 1} / ${items.size}",
                    style = ConcatType.label,
                    color = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.clickable { studyTab = 1 },
                )
            }
            Spacer(Modifier.weight(1f))
            Row(
                Modifier
                    .clip(RoundedCornerShape(Radii.md))
                    .clickable { muted = !muted }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ConcatIcon(if (muted) ConcatIcons.VolumeOff else ConcatIcons.Volume, tint = Color.White, size = 18.dp)
                Spacer(Modifier.width(4.dp))
                Text(
                    locale.text(if (muted) "bkcut.material.mute" else "bkcut.material.unmute"),
                    style = ConcatType.label,
                    color = Color.White,
                )
            }
        }

        // Integrated StudySheet bottom overlay
        val activeTab = studyTab
        if (activeTab != null && curItem != null) {
            MaterialStudySheet(
                item = curItem,
                initialTab = activeTab,
                positionMs = currentPosMs,
                slideNumber = currentSlideIndex + 1,
                onDismiss = { studyTab = null },
                onAnalyze = { studyTab = null; onAnalyze(curItem.key) },
                onExtractAudio = {
                    if (curItem.audioLocalPath.isNotBlank()) audio = curItem
                    else MaterialTransferService.startAudioExtract(context, curItem.key)
                },
                onSendToSpeech = { draft ->
                    studyTab = null
                    onSendToSpeech(curItem.editableMediaPaths, draft.ifBlank { curItem.originalCaption })
                },
                onCreateEdit = {
                    studyTab = null
                    onOneTapEdit(curItem.editableMediaPaths, curItem.studyDraft.ifBlank { curItem.originalCaption })
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

@Composable
private fun FeedPageContent(
    item: MaterialItem,
    isCurrent: Boolean,
    muted: Boolean,
    onPositionChange: (Int) -> Unit,
    onSlideChange: (Int) -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenStudy: (Int) -> Unit,
    onOpenCreator: () -> Unit,
    onOneTapEdit: () -> Unit,
) {
    val locale = LocalMobileLocale.current
    var paused by remember(item.key) { mutableStateOf(false) }
    var durationMs by remember(item.key) { mutableIntStateOf(item.durationMs.toInt().coerceAtLeast(0)) }
    var posMs by remember(item.key) { mutableIntStateOf(0) }
    var playerRef by remember(item.key) { mutableStateOf<MediaPlayer?>(null) }
    var videoViewRef by remember(item.key) { mutableStateOf<VideoView?>(null) }

    LaunchedEffect(muted, playerRef) {
        val vol = if (muted) 0f else 1f
        runCatching { playerRef?.setVolume(vol, vol) }
    }

    LaunchedEffect(isCurrent, paused, videoViewRef) {
        val vv = videoViewRef ?: return@LaunchedEffect
        if (isCurrent && !paused) {
            if (!vv.isPlaying) runCatching { vv.start() }
        } else {
            if (vv.isPlaying) runCatching { vv.pause() }
        }
    }

    LaunchedEffect(isCurrent, paused, videoViewRef) {
        while (isCurrent && !paused) {
            val cur = runCatching { videoViewRef?.currentPosition ?: 0 }.getOrDefault(0)
            posMs = cur
            onPositionChange(cur)
            delay(300)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (item.isAlbum && item.albumFiles.isNotEmpty()) {
            val albumPager = rememberPagerState { item.albumFiles.size }
            LaunchedEffect(albumPager.currentPage) { onSlideChange(albumPager.currentPage) }
            HorizontalPager(state = albumPager, modifier = Modifier.fillMaxSize()) { idx ->
                val f = item.albumFiles[idx]
                val isSlideVideo = f.extension.equals("mp4", ignoreCase = true)
                if (isSlideVideo) {
                    val slideActive = isCurrent && albumPager.currentPage == idx && !paused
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
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                setVideoPath(f.absolutePath)
                                setOnPreparedListener { mp ->
                                    slideMp = mp
                                    mp.isLooping = true
                                    val vol = if (muted) 0f else 1f
                                    mp.setVolume(vol, vol)
                                    if (slideActive) start()
                                }
                                slideVv = this
                            }
                        },
                        modifier = Modifier.fillMaxSize().clickable { paused = !paused },
                    )
                    DisposableEffect(f.absolutePath) {
                        onDispose {
                            runCatching { slideVv?.stopPlayback() }
                            slideMp = null
                            slideVv = null
                        }
                    }
                } else {
                    val bmp = remember(f.absolutePath) {
                        decodeBoundedImageBitmap(f.absolutePath, 1600)
                    }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (bmp != null) {
                            Image(bmp, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                        }
                    }
                }
            }
        } else if (item.localFile != null && item.localFile.isFile) {
            val videoPath = item.localFile.absolutePath
            AndroidView(
                factory = { ctx ->
                    VideoView(ctx).apply {
                        setVideoPath(videoPath)
                        setOnPreparedListener { mp ->
                            playerRef = mp
                            mp.isLooping = true
                            val vol = if (muted) 0f else 1f
                            mp.setVolume(vol, vol)
                            durationMs = mp.duration.coerceAtLeast(1)
                            if (isCurrent && !paused) start()
                        }
                        videoViewRef = this
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .clickable {
                        paused = !paused
                    },
            )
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
        }

        // Right interaction rail
        Column(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 10.dp, bottom = 74.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Creator badge
            val avatarBmp = remember(item.avatarFile?.absolutePath) {
                item.avatarFile?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath)?.asImageBitmap() }.getOrNull() }
            }
            Box(
                Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(ConcatColors.launchRaised)
                    .border(1.5.dp, Color.White, CircleShape)
                    .clickable(onClick = onOpenCreator),
                contentAlignment = Alignment.Center,
            ) {
                if (avatarBmp != null) {
                    Image(avatarBmp, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Text(item.author.take(1), style = ConcatType.title, color = Color.White)
                }
            }

            RailMetric(ConcatIcons.MaskHeart, MaterialItem.formatMetric(item.likes), onClick = { onOpenStudy(1) })
            RailMetric(ConcatIcons.MaskStar, if (item.favorite) "已藏" else MaterialItem.formatMetric(item.favoritesCount), tint = if (item.favorite) ConcatColors.accent else Color.White, onClick = onToggleFavorite)
            RailMetric(ConcatIcons.Book, locale.text("bkcut.material.studyCopy"), onClick = { onOpenStudy(0) })

            // Prominent signature lime CTA: 1-tap Edit
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(onClick = onOneTapEdit)) {
                Box(
                    Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(ConcatColors.accent),
                    contentAlignment = Alignment.Center,
                ) {
                    ConcatIcon(ConcatIcons.Razor, tint = ConcatColors.onAccent, size = 22.dp)
                }
                Spacer(Modifier.height(3.dp))
                Text(locale.text("bkcut.material.oneTapEdit"), style = ConcatType.caption, color = Color.White)
            }
        }

        // Bottom caption & seekbar gradient
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))))
                .padding(start = Spacing.lg, end = 78.dp, top = 28.dp, bottom = Spacing.sm),
        ) {
            Text(
                "@${item.author}${if (item.hasKnownCreator) " ›" else ""}",
                style = ConcatType.title,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(onClick = onOpenCreator),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                item.originalCaption.ifBlank { item.title },
                style = ConcatType.body,
                color = Color.White.copy(alpha = 0.9f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable { onOpenStudy(0) },
            )
            if (!item.isAlbum && durationMs > 0) {
                Slider(
                    value = posMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                    onValueChange = { target ->
                        posMs = target.toInt()
                        runCatching { videoViewRef?.seekTo(target.toInt()) }
                    },
                    valueRange = 0f..durationMs.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = ConcatColors.accent,
                        activeTrackColor = ConcatColors.accent,
                        inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                    ),
                    modifier = Modifier.fillMaxWidth().height(28.dp),
                )
            }
        }
    }
}

@Composable
private fun RailMetric(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color = Color.White,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(onClick = onClick)) {
        ConcatIcon(icon, tint = tint, size = 26.dp)
        Spacer(Modifier.height(2.dp))
        Text(label, style = ConcatType.caption, color = Color.White, maxLines = 1)
    }
}

/** Dark rounded StudySheet (Caption / Stats / Private Study Draft with Edit & Speech bridges). */
@Composable
private fun MaterialStudySheet(
    item: MaterialItem,
    initialTab: Int,
    positionMs: Int,
    slideNumber: Int,
    onDismiss: () -> Unit,
    onExtractAudio: () -> Unit,
    onAnalyze: () -> Unit,
    onSendToSpeech: (String) -> Unit,
    onCreateEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val store = context.concat.materials
    val locale = LocalMobileLocale.current
    var tab by remember(item.key, initialTab) { mutableIntStateOf(initialTab) }
    var draft by remember(item.key) { mutableStateOf(item.studyDraft) }

    var replaceDraft by remember(item.key) { mutableStateOf(false) }
    fun generate() {
        val next = store.generateLocalStudyDraft(item.originalCaption.ifBlank { item.title })
        if (next.length > 20_000) {
            Toast.makeText(context, "生成内容超过学习稿长度限制，已保留原稿", Toast.LENGTH_SHORT).show()
            return
        }
        if (store.saveStudyDraft(item.key, next)) draft = next
    }
    if (replaceDraft) androidx.compose.material3.AlertDialog(
        onDismissRequest = { replaceDraft = false },
        title = { Text("替换学习稿") },
        text = { Text("将用作品原文重新生成学习稿，当前修改会被覆盖。") },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { replaceDraft = false; generate() }) { Text("替换") } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { replaceDraft = false }) { Text("取消") } },
    )

    fun copyToClipboard(label: String, value: String) {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
    }

    Column(
        modifier
            .fillMaxWidth()
            .heightIn(min = 320.dp, max = 520.dp)
            .clip(RoundedCornerShape(topStart = Radii.xl, topEnd = Radii.xl))
            .background(ConcatColors.launchPanel)
            .border(1.dp, ConcatColors.line, RoundedCornerShape(topStart = Radii.xl, topEnd = Radii.xl))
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
                    StatRow("博主", item.author)
                    StatRow("平台", item.site.labelZh)
                    StatRow("播放量", MaterialItem.formatMetric(item.views))
                    StatRow("点赞", MaterialItem.formatMetric(item.likes))
                    StatRow("评论", MaterialItem.formatMetric(item.comments))
                    StatRow("收藏", MaterialItem.formatMetric(item.favoritesCount))
                    if (item.views > 0L && item.likes in 0..item.views) {
                        StatRow("点赞 / 播放", String.format(Locale.CHINA, "%.2f%%", 100.0 * item.likes / item.views))
                    }
                    StatRow("本机同博主点赞排名", store.likeRankForCreator(item))
                    StatRow(if (item.isAlbum) "作品" else "时长", item.durationBadge)
                    val pub = MaterialWorkTable.cell(item.row, MaterialWorkTable.KEYS.indexOf("published"))
                    if (pub.isNotBlank()) StatRow("发布", pub)
                }
                2 -> {
                    if (!item.isAlbum && item.primaryMediaPath != null) {
                        SmallPill("提取文案 · 镜头分割", accent = true) {
                            if (draft == item.studyDraft || store.saveStudyDraft(item.key, draft)) onAnalyze()
                        }
                    }
                    val stamp = if (item.isAlbum) "第 $slideNumber 页" else String.format(Locale.ROOT, "%02d:%02d", positionMs / 60000, positionMs / 1000 % 60)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallPill(locale.text("bkcut.material.generateDraft"), accent = false) {
                            if (draft.isNotBlank()) replaceDraft = true else generate()
                        }
                        SmallPill("+ $stamp", accent = false) {
                            val next = ((if (draft.isBlank()) "" else "$draft\n") + "[$stamp] ").take(20_000)
                            if (store.saveStudyDraft(item.key, next)) draft = next
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!item.isAlbum) {
                            SmallPill(locale.text(if (item.audioLocalPath.isBlank()) "bkcut.material.extractAudio" else "bkcut.material.openAudio"), accent = false, onClick = onExtractAudio)
                        }
                        SmallPill(locale.text("bkcut.material.sendToSpeech"), accent = true) {
                            onSendToSpeech(draft)
                        }
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = {
                            val next = it.take(20_000)
                            if (store.saveStudyDraft(item.key, next)) draft = next
                        },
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
                onClick = { copyToClipboard("学习稿", draft.ifBlank { item.originalCaption }) },
                modifier = Modifier.weight(0.4f),
                height = 40.dp,
            )
            AccentButton(
                locale.text("bkcut.material.sendToEdit"),
                onClick = onCreateEdit,
                modifier = Modifier.weight(0.6f),
                height = 40.dp,
            )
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

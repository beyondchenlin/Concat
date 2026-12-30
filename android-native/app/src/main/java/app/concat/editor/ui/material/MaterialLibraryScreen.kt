// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.material.MaterialBubbleService
import app.concat.editor.material.MaterialItem
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.MaterialSourceParser
import app.concat.editor.material.MaterialTransferService
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import java.io.File
import java.util.Locale

/** Sub-routes owned by the Material Library workspace (hides bottom nav when non-null). */
sealed interface MaterialRoute {
    data class Analysis(val key: String, val model: String = "", val at: Long = -1) : MaterialRoute
    data class Feed(val startKey: String, val siteFilter: String = "", val creatorKey: String = "", val byLikes: Boolean = false) : MaterialRoute
    data class Creator(val creatorKey: String, val anchorKey: String) : MaterialRoute
    data class ProfileProbe(val url: String) : MaterialRoute
    data class Login(val site: MaterialSite) : MaterialRoute
    data class Browser(val link: String) : MaterialRoute
    data object WorkTable : MaterialRoute
    data class ShareList(val singleKey: String = "", val creatorKey: String = "", val siteFilter: String = "") : MaterialRoute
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
    incomingLink: String?,
    onIncomingLinkConsumed: () -> Unit,
    onOpenRoute: (MaterialRoute) -> Unit,
    onSendToQuickCut: (mediaPaths: List<String>, copyText: String?, bgmPath: String?) -> Unit,
    onSendToEdit: (List<String>, String?) -> Unit,
) {
    val context = LocalContext.current
    val store = context.concat.materials
    val ui by store.state.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current

    var catalog by remember { mutableStateOf<String?>(null) }
    if (catalog != null) {
        CatalogScreen(catalog.orEmpty(), { catalog = null }, { onOpenRoute(MaterialRoute.Feed(startKey = it)) })
        return
    }
    var linkText by rememberSaveable { mutableStateOf("") }
    var siteFilter by rememberSaveable { mutableStateOf("") } // "", "DY", "KS", "XHS", "IG", "AUDIO"
    var speechSearch by remember { mutableStateOf(false) }
    if (speechSearch) MaterialSpeechSearch(
        onBack = { speechSearch = false },
        onHit = { speechSearch = false; onOpenRoute(it) },
    )
    var topMenuOpen by remember { mutableStateOf(false) }
    var album by remember { mutableStateOf<MaterialItem?>(null) }
    var audio by remember { mutableStateOf<MaterialItem?>(null) }
    album?.let { m ->
        AlbumPages(m, { album = null }, { onSendToEdit(it, null) },
            { onSendToQuickCut(it, m.studyDraft.ifBlank { m.originalCaption }, null) })
    }
    audio?.let { m -> ExtractedAudio(m, { audio = null }) { onSendToQuickCut(emptyList(), null, it) } }
    var accountDialog by remember { mutableStateOf(false) }
    var coverPreview by remember { mutableStateOf<Pair<String, File>?>(null) }
    var detailItem by remember { mutableStateOf<MaterialItem?>(null) }

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onOpenRoute(MaterialRoute.ImportList(uri))
    }

    LaunchedEffect(incomingLink) {
        if (!incomingLink.isNullOrBlank()) {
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

    val isProfileInput = remember(linkText) {
        val trimmed = linkText.trim()
        trimmed.isNotEmpty() && runCatching { MaterialSourceParser(trimmed).isProfile }.getOrDefault(false)
    }

    fun submitLink() {
        val candidate = linkText.trim().ifEmpty { store.readClipboardText() }
        if (candidate.isBlank()) {
            Toast.makeText(context, locale.text("bkcut.material.linkHint"), Toast.LENGTH_SHORT).show()
            return
        }
        val parsed = runCatching { MaterialSourceParser(candidate) }.getOrNull()
        if (parsed != null && parsed.isProfile) {
            linkText = ""
            onOpenRoute(MaterialRoute.ProfileProbe(parsed.page.toString()))
            return
        }
        if (MaterialTransferService.submitLink(context, candidate)) {
            linkText = ""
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

    val filtered = remember(ui.downloadedWorks, ui.extractedAudios, siteFilter) {
        when (siteFilter) {
            "" -> ui.downloadedWorks
            "AUDIO" -> ui.extractedAudios
            else -> ui.downloadedWorks.filter { it.site.code == siteFilter }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(ConcatColors.page)
            .padding(horizontal = Spacing.lg),
    ) {
        // Top Header Bar
        Row(
            Modifier.fillMaxWidth().padding(top = Spacing.md, bottom = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                locale.text("bkcut.material.title"),
                style = ConcatType.display,
                color = ConcatColors.fg,
                modifier = Modifier.weight(1f),
            )
            IconAction(
                ConcatIcons.Dopesheet,
                locale.text("bkcut.material.table"),
                onClick = { onOpenRoute(MaterialRoute.WorkTable) },
            )
            IconAction(
                ConcatIcons.Frame,
                locale.text(if (ui.overlayActive) "bkcut.material.overlayOn" else "bkcut.material.overlayOff"),
                onClick = ::toggleOverlay,
                tint = if (ui.overlayActive) ConcatColors.accent else ConcatColors.fg,
            )
            Box {
                IconAction(ConcatIcons.More, locale.text("phone.more"), onClick = { topMenuOpen = true })
                DropdownMenu(
                    expanded = topMenuOpen,
                    onDismissRequest = { topMenuOpen = false },
                    containerColor = ConcatColors.launchRaised,
                ) {
                    DropdownMenuItem(
                        text = { Text("素材管理 · 回收站") },
                        leadingIcon = { ConcatIcon(ConcatIcons.Dopesheet, size = 18.dp) },
                        onClick = { topMenuOpen = false; catalog = "" },
                    )
                    DropdownMenuItem(
                        text = { Text("全库口播搜索") },
                        leadingIcon = { ConcatIcon(ConcatIcons.Book, size = 18.dp) },
                        onClick = { topMenuOpen = false; speechSearch = true },
                    )
                    DropdownMenuItem(
                        text = { Text(locale.text("bkcut.material.importList")) },
                        leadingIcon = { ConcatIcon(ConcatIcons.Import, size = 18.dp) },
                        onClick = {
                            topMenuOpen = false
                            importPicker.launch(arrayOf("*/*"))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(locale.text("bkcut.material.shareList")) },
                        leadingIcon = { ConcatIcon(ConcatIcons.Export, size = 18.dp) },
                        onClick = {
                            topMenuOpen = false
                            onOpenRoute(MaterialRoute.ShareList(siteFilter = if (siteFilter == "AUDIO") "" else siteFilter))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(locale.text("bkcut.material.accounts")) },
                        leadingIcon = { ConcatIcon(ConcatIcons.Lock, size = 18.dp) },
                        onClick = {
                            topMenuOpen = false
                            accountDialog = true
                        },
                    )
                }
            }
        }

        // Link Capture Row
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

        // Progress line & compact status
        if (ui.busy || ui.statusText.isNotBlank()) {
            Spacer(Modifier.height(Spacing.sm))
            if (ui.progressPercent in 0..100) {
                LinearProgressIndicator(
                    progress = { ui.progressPercent / 100f },
                    modifier = Modifier.fillMaxWidth().height(2.5.dp).clip(CircleShape),
                    color = ConcatColors.accent,
                    trackColor = ConcatColors.raised,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.5.dp).clip(CircleShape),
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
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }

        if (!ui.busy && ui.lastResult.isNotBlank()) {
            Text(
                ui.lastResult,
                style = ConcatType.caption,
                color = ConcatColors.fgMuted,
                modifier = Modifier.padding(top = Spacing.sm),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            ui.browserRetry?.let { link ->
                GhostButton("浏览器识别", onClick = { onOpenRoute(MaterialRoute.Browser(link)) }, height = 36.dp)
            }
        }

        DownloadQueueButton(store)

        // Platform filter chips
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(vertical = Spacing.md),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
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
                ChoiceChip(label, selected = siteFilter == code, onClick = { siteFilter = code })
            }
        }

        // List of downloaded materials
        if (filtered.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(locale.text("bkcut.material.empty"), style = ConcatType.body, color = ConcatColors.fgDim)
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(bottom = Spacing.xl),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                items(filtered, key = { it.key }) { item ->
                    MaterialItemRow(
                        item = item,
                        audioMode = siteFilter == "AUDIO",
                        onAnalyze = { onOpenRoute(MaterialRoute.Analysis(item.key)) },
                        onOpenFeed = {
                            onOpenRoute(MaterialRoute.Feed(item.key, siteFilter = if (siteFilter == "AUDIO") "" else siteFilter))
                        },
                        onOpenCreator = {
                            if (item.hasKnownCreator) onOpenRoute(MaterialRoute.Creator(item.creatorKey, item.key))
                        },
                        onQuickCut = {
                            if (siteFilter == "AUDIO" && item.audioLocalPath.isNotEmpty()) {
                                onSendToQuickCut(emptyList(), null, item.audioLocalPath)
                            } else {
                                onSendToQuickCut(item.editableMediaPaths, item.studyDraft.ifBlank { item.originalCaption }, null)
                            }
                        },
                        onSendToEdit = {
                            val paths = if (siteFilter == "AUDIO" && item.audioLocalPath.isNotEmpty()) {
                                listOf(item.audioLocalPath)
                            } else item.editableMediaPaths
                            onSendToEdit(paths, null)
                        },
                        onToggleFavorite = { store.toggleFavorite(item.key) },
                        onPickPages = { album = item },
                        onExtractAudio = {
                            if (item.audioLocalPath.isNotEmpty()) audio = item
                            else MaterialTransferService.startAudioExtract(context, item.key)
                        },
                        onShareItem = { onOpenRoute(MaterialRoute.ShareList(singleKey = item.key)) },
                        onViewCover = { item.coverFile?.let { f -> coverPreview = item.title to f } },
                        onShowDetails = { detailItem = item },
                        onDelete = { catalog = item.key },
                    )
                }
            }
        }
    }

    if (accountDialog) {
        AlertDialog(
            onDismissRequest = { accountDialog = false },
            containerColor = ConcatColors.launchRaised,
            title = { Text(locale.text("bkcut.material.accounts"), style = ConcatType.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (site in MaterialSite.entries.filterNot { it == MaterialSite.LOCAL }) {
                        val loggedIn = app.concat.editor.material.PlatformSession.hasSession(site)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radii.md))
                                .clickable {
                                    accountDialog = false
                                    onOpenRoute(MaterialRoute.Login(site))
                                }
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(site.labelZh, style = ConcatType.body, color = ConcatColors.fg, modifier = Modifier.weight(1f))
                            Text(
                                if (loggedIn) "已登录" else "登录",
                                style = ConcatType.label,
                                color = if (loggedIn) ConcatColors.accent else ConcatColors.fgDim,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { accountDialog = false }) { Text(locale.text("common.cancel")) }
            },
        )
    }

    coverPreview?.let { (title, file) ->
        val bmp = remember(file.absolutePath) { decodeBoundedImageBitmap(file.absolutePath, 1440) }
        AlertDialog(
            onDismissRequest = { coverPreview = null },
            containerColor = ConcatColors.launchRaised,
            title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = ConcatType.heading) },
            text = {
                if (bmp != null) {
                    Image(bmp, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp))
                }
            },
            confirmButton = { TextButton(onClick = { coverPreview = null }) { Text(locale.text("bkcut.mobile.ok")) } },
        )
    }

    detailItem?.let { item ->
        val summary = String.format(
            Locale.CHINA,
            "%s · %s\n%d × %d · %s · %.1f MiB\n\n%s",
            item.author, item.site.labelZh, item.width, item.height,
            item.durationBadge, item.bytes / 1048576.0, item.originalCaption.ifBlank { item.title },
        )
        AlertDialog(
            onDismissRequest = { detailItem = null },
            containerColor = ConcatColors.launchRaised,
            title = { Text(locale.text("bkcut.material.details"), style = ConcatType.title) },
            text = { Text(summary, style = ConcatType.body, color = ConcatColors.fgMuted) },
            confirmButton = { TextButton(onClick = { detailItem = null }) { Text(locale.text("bkcut.mobile.ok")) } },
        )
    }
}

@Composable
private fun MaterialItemRow(
    item: MaterialItem,
    audioMode: Boolean,
    onAnalyze: () -> Unit,
    onOpenFeed: () -> Unit,
    onOpenCreator: () -> Unit,
    onQuickCut: () -> Unit,
    onSendToEdit: () -> Unit,
    onToggleFavorite: () -> Unit,
    onPickPages: () -> Unit,
    onExtractAudio: () -> Unit,
    onShareItem: () -> Unit,
    onViewCover: () -> Unit,
    onShowDetails: () -> Unit,
    onDelete: () -> Unit,
) {
    val locale = LocalMobileLocale.current
    var menu by remember { mutableStateOf(false) }
    val thumb: ImageBitmap? = remember(item.thumbFile?.absolutePath, item.thumbFile?.lastModified()) {
        item.thumbFile?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath)?.asImageBitmap() }.getOrNull() }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radii.lg))
            .background(ConcatColors.launchPanel)
            .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.lg))
            .clickable(onClick = onOpenFeed)
            .padding(Spacing.md),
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
                if (audioMode) "M4A" else item.durationBadge,
                style = ConcatType.badge,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(3.dp)
                    .clip(RoundedCornerShape(Radii.xs))
                    .background(Color.Black.copy(alpha = 0.68f))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }

        Spacer(Modifier.width(Spacing.md))

        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                item.title,
                style = ConcatType.heading.copy(fontSize = 14.sp),
                color = ConcatColors.fg,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildString {
                append("@").append(item.author)
                append(" · ").append(item.site.labelZh)
                if (item.likes >= 0L) append(" · ").append(MaterialItem.formatMetric(item.likes))
            }
            Text(
                meta,
                style = ConcatType.caption,
                color = if (item.hasKnownCreator) ConcatColors.fgMuted else ConcatColors.fgDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(enabled = item.hasKnownCreator, onClick = onOpenCreator),
            )
            if (!audioMode && item.localFile != null && item.width > 0 && item.height > 0) {
                Text("${item.width} × ${item.height}", style = ConcatType.caption, color = ConcatColors.fgMuted)
            }
        }

        Spacer(Modifier.width(Spacing.sm))

        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .border(1.dp, ConcatColors.accent, RoundedCornerShape(14.dp))
                    .clickable(onClick = onQuickCut)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(locale.text("bkcut.material.toQuickCut"), style = ConcatType.caption, color = ConcatColors.accent)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconAction(
                    ConcatIcons.MaskStar,
                    locale.text(if (item.favorite) "bkcut.material.unfavorite" else "bkcut.material.favorite"),
                    onClick = onToggleFavorite,
                    tint = if (item.favorite) ConcatColors.accent else ConcatColors.fgDim,
                    size = 16.dp,
                    box = 30.dp,
                )
                Box {
                    IconAction(ConcatIcons.More, locale.text("phone.more"), onClick = { menu = true }, tint = ConcatColors.fgDim, size = 16.dp, box = 30.dp)
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = ConcatColors.launchRaised) {
                        if (item.isAlbum && item.downloaded) {
                            DropdownMenuItem(
                                text = { Text("图集选页 · 导出原件") },
                                leadingIcon = { ConcatIcon(ConcatIcons.Image, size = 18.dp) },
                                onClick = { menu = false; onPickPages() },
                            )
                        }
                        if (!item.isAlbum && item.primaryMediaPath != null) {
                            DropdownMenuItem(
                                text = { Text("提取文案 · 镜头分割") },
                                leadingIcon = { ConcatIcon(ConcatIcons.Book, size = 18.dp) },
                                onClick = { menu = false; onAnalyze() },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(locale.text("bkcut.material.toEdit")) },
                            leadingIcon = { ConcatIcon(ConcatIcons.Razor, size = 18.dp) },
                            onClick = { menu = false; onSendToEdit() },
                        )
                        if (item.hasKnownCreator) {
                            DropdownMenuItem(
                                text = { Text(locale.text("bkcut.material.creatorHome")) },
                                leadingIcon = { ConcatIcon(ConcatIcons.Book, size = 18.dp) },
                                onClick = { menu = false; onOpenCreator() },
                            )
                        }
                        if (!item.isAlbum) {
                            DropdownMenuItem(
                                text = { Text(locale.text(if (item.audioLocalPath.isEmpty()) "bkcut.material.extractAudio" else "bkcut.material.openAudio")) },
                                leadingIcon = { ConcatIcon(ConcatIcons.Music, size = 18.dp) },
                                onClick = { menu = false; onExtractAudio() },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(locale.text("bkcut.material.shareList")) },
                            leadingIcon = { ConcatIcon(ConcatIcons.Export, size = 18.dp) },
                            onClick = { menu = false; onShareItem() },
                        )
                        if (item.coverFile != null) {
                            DropdownMenuItem(
                                text = { Text(locale.text("bkcut.material.viewCover")) },
                                leadingIcon = { ConcatIcon(ConcatIcons.Image, size = 18.dp) },
                                onClick = { menu = false; onViewCover() },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(locale.text("bkcut.material.details")) },
                            leadingIcon = { ConcatIcon(ConcatIcons.Info, size = 18.dp) },
                            onClick = { menu = false; onShowDetails() },
                        )
                        DropdownMenuItem(
                            text = { Text(locale.text("bkcut.material.deleteItem"), color = ConcatColors.danger) },
                            leadingIcon = { ConcatIcon(ConcatIcons.Trash, tint = ConcatColors.danger, size = 18.dp) },
                            onClick = { menu = false; onDelete() },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Native dark ToolPanel sheet shared by EditorScreen ("+ Media / Overlay / Audio") and QuickCutScreen
 * for selecting downloaded materials, extracted M4A audio, or jumping straight to Gallery / Files,
 * with inline link paste-and-download right inside the editor.
 */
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

    var siteFilter by remember { mutableStateOf(if (audioOnlyDefault) "AUDIO" else "") }
    var inlineLink by remember { mutableStateOf("") }
    val selectedKeys = remember { mutableStateListOf<String>() }
    var gallery by remember { mutableStateOf<List<String>>(emptyList()) }
    if (gallery.isNotEmpty()) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { gallery = emptyList() },
            title = { Text("选择一张素材") },
            text = {
                androidx.compose.foundation.lazy.LazyColumn {
                    items(gallery.size) { i ->
                        val path = gallery[i]
                        Row(Modifier.fillMaxWidth().clickable {
                            gallery = emptyList()
                            onClose()
                            onConfirmFiles(listOf(path))
                        }.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            remember(path) { decodeBoundedImageBitmap(path, 160) }?.let {
                                Image(it, null, Modifier.size(60.dp), contentScale = ContentScale.Crop)
                            }
                            Text("  ${i + 1} · ${java.io.File(path).name}", maxLines = 1)
                        }
                    }
                }
            }, confirmButton = {},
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

    ToolPanel(
        title = locale.text("bkcut.material.pickerMaterials"),
        onClose = onClose,
        scroll = false,
        actions = {
            Row(
                Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(ConcatColors.raised)
                    .padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(ConcatColors.accent)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(locale.text("bkcut.material.pickerMaterials"), style = ConcatType.caption, color = ConcatColors.onAccent)
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onClose(); onPickGallery() }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(locale.text("bkcut.material.pickerGallery"), style = ConcatType.caption, color = ConcatColors.fgMuted)
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onClose(); onPickFiles() }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(locale.text("bkcut.material.pickerFiles"), style = ConcatType.caption, color = ConcatColors.fgMuted)
                }
            }
        },
    ) {
        // Inline paste link to download while editing
        Row(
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
                        } else if (MaterialTransferService.submitLink(context, candidate)) {
                            inlineLink = ""
                        }
                    }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(locale.text("bkcut.material.collect"), style = ConcatType.label, color = ConcatColors.accent)
            }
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

        // Filter chips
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
                ChoiceChip(label, selected = siteFilter == code, onClick = { siteFilter = code })
            }
        }

        // 3-column selectable grid
        if (items.isEmpty()) {
            Box(Modifier.fillMaxWidth().height(140.dp), contentAlignment = Alignment.Center) {
                Text(locale.text("bkcut.material.empty"), style = ConcatType.body, color = ConcatColors.fgDim)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 260.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items, key = { it.key + siteFilter }) { item ->
                    val token = "${if (siteFilter == "AUDIO") "A:" else "M:"}${item.key}"
                    val hasTarget = if (siteFilter == "AUDIO") item.audioLocalPath.isNotEmpty() else item.editableMediaPaths.isNotEmpty()
                    val selIndex = selectedKeys.indexOf(token)
                    val thumb = remember(item.thumbFile?.absolutePath) {
                        item.thumbFile?.let { decodeBoundedImageBitmap(it.absolutePath, 480) }
                    }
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
                            .clickable(enabled = hasTarget) {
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

        // Bottom Confirm Row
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
                if (replacing) "确认替换" else locale.text("bkcut.material.addToTrack", selectedKeys.size.toString()),
                enabled = selectedKeys.isNotEmpty(),
                height = 38.dp,
                onClick = {
                    val byKey = ui.downloadedWorks.associateBy { it.key }
                    val chosen = selectedKeys.flatMap { token ->
                        val isAudio = token.startsWith("A:")
                        val k = token.substring(2)
                        val item = byKey[k] ?: return@flatMap emptyList()
                        if (isAudio) listOfNotNull(item.audioLocalPath.takeIf { it.isNotEmpty() })
                        else item.editableMediaPaths
                    }
                    if (replacing && chosen.size > 1) gallery = chosen
                    else if (chosen.isNotEmpty()) {
                        onClose()
                        onConfirmFiles(chosen)
                    } else Toast.makeText(context, "素材文件不可用", Toast.LENGTH_SHORT).show()
                },
            )
        }
    }
}

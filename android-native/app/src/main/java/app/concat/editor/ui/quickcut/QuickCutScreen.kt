// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.quickcut

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.quickcut.BgmTrack
import app.concat.editor.quickcut.CopyFileParser
import app.concat.editor.quickcut.CopyImportResult
import app.concat.editor.quickcut.CopyPack
import app.concat.editor.quickcut.QuickCutAspect
import app.concat.editor.quickcut.QuickCutProfile
import app.concat.editor.quickcut.QuickCutProjectBuilder
import app.concat.editor.quickcut.QuickCutSessionPrefs
import app.concat.editor.quickcut.QuickCutStyleConfig
import app.concat.editor.quickcut.TextLayoutFormatter
import app.concat.editor.quickcut.TextWrapMode
import app.concat.editor.quickcut.TransparentTextPreset
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.components.ValueSlider
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.material.MaterialPickerPanel
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

// Only the active composition session owns these potentially large lists.
// Do not put imported text packs or file lists in the Android saved-state Bundle.
internal class QuickCutDraft {
    val media = mutableStateListOf<String>()
    val lines = mutableStateListOf<String>()

    // Session preferences contain only the preset. Keep manual typography and
    // drag offsets in the draft while another workbench tab owns the screen.
    private var typography: androidx.compose.runtime.MutableState<QuickCutStyleConfig>? = null
    fun styleState(presetId: String): androidx.compose.runtime.MutableState<QuickCutStyleConfig> {
        typography?.let { return it }
        val preset = TransparentTextPreset.entries.firstOrNull { it.id == presetId }
            ?: TransparentTextPreset.WHITE_STROKE
        return mutableStateOf(QuickCutStyleConfig().withPreset(preset)).also { typography = it }
    }
}

/**
 * Tab 2: Standalone Quick-Cut Workspace (PRD D04: Quick-Cut is Quick-Cut, Templates are Templates —
 * NO "All Templates" mixed entry in header). Features 4 built-in transparent text styles, WYSIWYG
 * finger-drag positioning with magnetic center snap, 人设.txt UTF-8/GBK batch copy import with binary/PNG
 * safety guard, BGM beat-sync toggle, and 1-tap generation of real editable BK CUT projects.
 */
@Composable
internal fun QuickCutScreen(
    draft: QuickCutDraft,
    seedMediaPaths: List<String>,
    seedCopyText: String?,
    seedPresetId: String? = null,
    seedBgmPath: String? = null,
    seedOpenBgmSheet: Boolean = false,
    onSeedConsumed: () -> Unit,
    onOpenProject: (path: String, openAssistant: Boolean) -> Unit,
    onBatchCreated: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.concat
    val locale = LocalMobileLocale.current
    val scope = rememberCoroutineScope()
    val copyPacks by app.copyLibrary.packs.collectAsStateWithLifecycle()
    val favPresets by app.copyLibrary.favoritePresets.collectAsStateWithLifecycle()
    val savedProfiles by app.copyLibrary.profiles.collectAsStateWithLifecycle()
    val bgmTracks by app.bgmLibrary.tracks.collectAsStateWithLifecycle()
    val savedSession = remember { app.copyLibrary.loadLastSession() }

    var aspectMenu by remember { mutableStateOf(false) }
    var customAspectDialog by remember { mutableStateOf(false) }
    var aspectLabel by rememberSaveable { mutableStateOf(savedSession.aspectLabel) }
    var canvasWidth by rememberSaveable { mutableIntStateOf(savedSession.canvasWidth) }
    var canvasHeight by rememberSaveable { mutableIntStateOf(savedSession.canvasHeight) }

    var style by draft.styleState(savedSession.presetId)
    var snapXActive by remember { mutableStateOf(false) }
    var snapYActive by remember { mutableStateOf(false) }

    val selectedMedia = draft.media
    var bgmPath by remember { mutableStateOf<String?>(savedSession.bgmPath) }
    var beatSync by rememberSaveable { mutableStateOf(savedSession.beatSync) }
    var batchMode by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(style.preset.id, aspectLabel, canvasWidth, canvasHeight, beatSync, bgmPath) {
        app.copyLibrary.saveLastSession(
            QuickCutSessionPrefs(
                presetId = style.preset.id,
                aspectLabel = aspectLabel,
                canvasWidth = canvasWidth,
                canvasHeight = canvasHeight,
                beatSync = beatSync,
                bgmPath = bgmPath,
            ),
        )
    }

    var activePackName by rememberSaveable { mutableStateOf("") }
    val copyLines = draft.lines
    var activeLineIndex by rememberSaveable { mutableIntStateOf(0) }
    var copyText by rememberSaveable { mutableStateOf(locale.text("bkcut.quickcut.sampleText")) }

    var showMediaSheet by remember { mutableStateOf(false) }
    var showBgmSheet by remember { mutableStateOf(false) }
    var showCopyDialog by remember { mutableStateOf(false) }
    var showProfilesSheet by remember { mutableStateOf(false) }
    var showTypographySheet by remember { mutableStateOf(false) }
    var generating by remember { mutableStateOf(false) }

    LaunchedEffect(seedMediaPaths, seedCopyText, seedPresetId, seedBgmPath, seedOpenBgmSheet) {
        if (seedMediaPaths.isNotEmpty() || !seedCopyText.isNullOrBlank() || !seedPresetId.isNullOrBlank() || !seedBgmPath.isNullOrBlank() || seedOpenBgmSheet) {
            if (seedMediaPaths.isNotEmpty()) {
                selectedMedia.clear()
                selectedMedia.addAll(seedMediaPaths)
            }
            if (!seedCopyText.isNullOrBlank()) {
                activePackName = ""
                activeLineIndex = 0
                copyLines.clear()
                batchMode = false
                copyText = seedCopyText.take(2000)
            }
            if (!seedPresetId.isNullOrBlank()) {
                TransparentTextPreset.entries.firstOrNull { it.id == seedPresetId }?.let {
                    style = style.withPreset(it)
                }
            }
            if (!seedBgmPath.isNullOrBlank()) {
                bgmPath = seedBgmPath
            }
            if (seedOpenBgmSheet) {
                showBgmSheet = true
            }
            onSeedConsumed()
        }
    }

    // Some document providers serve a stream but do not expose a display name.
    fun displayName(uri: Uri, fallback: String): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback

    fun copyUriToMedia(uri: Uri, display: String = displayName(uri, "media")): File? = runCatching {
        val safe = display.replace(Regex("[^A-Za-z0-9_.-]"), "_").takeLast(80)
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = File.createTempFile("qc-", "-$safe", app.mediaDir)
            try {
                out.outputStream().use { output -> input.copyTo(output) }
                if (out.length() > 0L) out else { out.delete(); null }
            } catch (error: Exception) {
                out.delete()
                throw error
            }
        }
    }.getOrNull()

    fun importVisualMedia(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            val copied = withContext(Dispatchers.IO) { uris.mapNotNull { copyUriToMedia(it)?.absolutePath } }
            selectedMedia.addAll(copied)
            if (copied.size != uris.size) {
                Toast.makeText(context, "已导入 ${copied.size} 项，另有 ${uris.size - copied.size} 项无法读取", Toast.LENGTH_LONG).show()
            }
        }
    }

    val galleryPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { uris ->
        importVisualMedia(uris)
    }

    val fileMediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        importVisualMedia(uris)
    }

    val audioFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val imported = withContext(Dispatchers.IO) {
                val display = displayName(uri, "bgm.m4a")
                val copied = copyUriToMedia(uri, display) ?: return@withContext null
                app.bgmLibrary.importFile(copied, display, sourceLabel = "本地导入")
                    .also { if (it == null) copied.delete() }
            }
            if (imported != null) {
                bgmPath = imported.path
                Toast.makeText(context, "已导入常用 BGM：${imported.name}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "无法导入该音频文件", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Strict UTF-8 / GBK text import with PNG/binary protection
    val copyFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    val name = displayName(uri, "文案.txt")
                    context.contentResolver.openInputStream(uri)?.use { CopyFileParser.read(name, it) }
                }.getOrNull()
            }
            when (parsed) {
                null -> Toast.makeText(context, locale.text("bkcut.mobile.providerOpenFailed", uri.toString()), Toast.LENGTH_LONG).show()
                is CopyImportResult.TextPack -> {
                    val saved = app.copyLibrary.savePack(parsed.name, parsed.lines)
                    activePackName = saved.name
                    copyLines.clear()
                    copyLines.addAll(saved.lines)
                    activeLineIndex = 0
                    copyText = saved.lines.first()
                    Toast.makeText(context, "已导入 ${saved.name}（${saved.lines.size} 条 · ${parsed.charset}）", Toast.LENGTH_SHORT).show()
                }
                is CopyImportResult.ImageMedia -> {
                    // Transparent PNG / image automatically routed to visual media preserving alpha
                    val copied = withContext(Dispatchers.IO) { copyUriToMedia(uri)?.absolutePath }
                    if (copied != null) {
                        selectedMedia.add(copied)
                        Toast.makeText(context, locale.text("bkcut.quickcut.imageRouted"), Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(context, locale.text("bkcut.mobile.providerOpenFailed", uri.toString()), Toast.LENGTH_LONG).show()
                    }
                }
                is CopyImportResult.BinaryRejected -> {
                    Toast.makeText(context, "${locale.text("bkcut.quickcut.binaryRejected")}：${parsed.reason}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun generate(openAssistant: Boolean) {
        if (generating) return
        if (bgmPath?.let { !File(it).isFile } == true) {
            Toast.makeText(context, "配乐文件已离线，请重新选择或取消配乐", Toast.LENGTH_LONG).show()
            showBgmSheet = true
            return
        }
        generating = true
        scope.launch {
            val stamp = SimpleDateFormat("MM-dd HH.mm", Locale.ROOT).format(Date())
            val title = "快剪 $stamp"
            val activeTrack = bgmTracks.firstOrNull { it.path == bgmPath }
            val vol = activeTrack?.defaultVolume ?: 0.25
            val fadeOut = activeTrack?.fadeOutSec ?: 1.5
            try {
                if (batchMode && copyLines.size > 1 && !openAssistant) {
                    val paths = QuickCutProjectBuilder.buildBatchProjects(
                        api = app.api,
                        projectsDir = app.projectsDir,
                        baseName = activePackName.removeSuffix(".txt").ifBlank { "快剪" },
                        width = canvasWidth,
                        height = canvasHeight,
                        mediaPaths = selectedMedia.toList(),
                        bgmPath = bgmPath,
                        beatSync = beatSync,
                        lines = copyLines.toList(),
                        style = style,
                        bgmVolume = vol,
                        bgmFadeOut = fadeOut,
                    )
                    Toast.makeText(context, locale.text("bkcut.quickcut.batchDone", paths.size.toString()), Toast.LENGTH_LONG).show()
                    onBatchCreated()
                } else {
                    val path = QuickCutProjectBuilder.buildSingleProject(
                        api = app.api,
                        projectsDir = app.projectsDir,
                        projectName = title,
                        width = canvasWidth,
                        height = canvasHeight,
                        mediaPaths = selectedMedia.toList(),
                        bgmPath = bgmPath,
                        beatSync = beatSync,
                        copyLine = copyText,
                        style = style,
                        bgmVolume = vol,
                        bgmFadeOut = fadeOut,
                    )
                    onOpenProject(path, openAssistant)
                }
            } catch (e: Exception) {
                Toast.makeText(context, e.message ?: locale.text("bkcut.mobile.operationFailed"), Toast.LENGTH_LONG).show()
            } finally {
                generating = false
            }
        }
    }

    Box(Modifier.fillMaxSize().background(ConcatColors.page)) {
        Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg),
        ) {
            // Top bar: ONLY title "快剪" + aspect ratio selector (D04: no "All Templates")
            Row(
                Modifier.fillMaxWidth().padding(top = Spacing.md, bottom = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    locale.text("bkcut.quickcut.title"),
                    style = ConcatType.display,
                    color = ConcatColors.fg,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    Modifier
                        .clip(RoundedCornerShape(Radii.md))
                        .background(ConcatColors.launchPanel)
                        .border(1.dp, if (savedProfiles.isNotEmpty()) ConcatColors.accent.copy(alpha = 0.45f) else ConcatColors.line, RoundedCornerShape(Radii.md))
                        .clickable { showProfilesSheet = true }
                        .padding(horizontal = 9.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (savedProfiles.isEmpty()) locale.text("bkcut.quickcut.profiles") else "${locale.text("bkcut.quickcut.profiles")} ${savedProfiles.size}",
                        style = ConcatType.label,
                        color = if (savedProfiles.isNotEmpty()) ConcatColors.accent else ConcatColors.fgMuted,
                    )
                }
                Spacer(Modifier.width(Spacing.xs))
                Box {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(Radii.md))
                            .background(ConcatColors.launchPanel)
                            .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                            .clickable { aspectMenu = true }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(aspectLabel, style = ConcatType.label, color = ConcatColors.fg)
                        Spacer(Modifier.width(4.dp))
                        ConcatIcon(ConcatIcons.ChevronDown, tint = ConcatColors.fgMuted, size = 14.dp)
                    }
                    DropdownMenu(expanded = aspectMenu, onDismissRequest = { aspectMenu = false }, containerColor = ConcatColors.launchRaised) {
                        for (opt in QuickCutAspect.entries) {
                            DropdownMenuItem(
                                text = { Text("${opt.label}  (${opt.width}×${opt.height})") },
                                onClick = {
                                    aspectMenu = false
                                    aspectLabel = opt.label
                                    canvasWidth = opt.width
                                    canvasHeight = opt.height
                                    style = style.clampedOffset(style.offsetX, style.offsetY)
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(locale.text("bkcut.quickcut.aspectCustom")) },
                            onClick = { aspectMenu = false; customAspectDialog = true },
                        )
                    }
                }
                Spacer(Modifier.width(Spacing.xs))
                IconAction(
                    ConcatIcons.Sliders,
                    locale.text("bkcut.quickcut.typography"),
                    onClick = { showTypographySheet = true },
                    tint = if (showTypographySheet) ConcatColors.accent else ConcatColors.fg,
                )
            }

            // 4 built-in transparent text style preview cards
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                for (preset in TransparentTextPreset.entries) {
                    val selected = style.preset == preset
                    val starred = preset.id in favPresets
                    Column(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(Radii.md))
                            .background(ConcatColors.launchPanel)
                            .border(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) ConcatColors.accent else ConcatColors.line,
                                shape = RoundedCornerShape(Radii.md),
                            )
                            .clickable { style = style.withPreset(preset) }
                            .padding(6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .aspectRatio(1.15f)
                                .clip(RoundedCornerShape(Radii.sm)),
                            contentAlignment = Alignment.Center,
                        ) {
                            AlphaCheckerboard(Modifier.fillMaxSize())
                            PresetMiniSample(preset)
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(2.dp)
                                    .clickable { app.copyLibrary.toggleFavoritePreset(preset.id) },
                            ) {
                                ConcatIcon(
                                    ConcatIcons.MaskStar,
                                    tint = if (starred) ConcatColors.accent else ConcatColors.fgDim.copy(alpha = 0.5f),
                                    size = 11.dp,
                                )
                            }
                        }
                        Spacer(Modifier.height(5.dp))
                        Text(
                            locale.text(preset.nameKey),
                            style = ConcatType.badge,
                            color = if (selected) ConcatColors.accent else ConcatColors.fgMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Spacer(Modifier.height(Spacing.md))

            // Centered WYSIWYG transparent-text preview stage with direct drag + magnetic center snap
            val previewAspect = (canvasWidth.toFloat() / canvasHeight.coerceAtLeast(1)).coerceIn(0.45f, 1.9f)
            val firstMediaPath = selectedMedia.firstOrNull()
            val firstMediaPreview by produceState<ImageBitmap?>(initialValue = null, firstMediaPath) {
                value = withContext(Dispatchers.IO) {
                    val p = firstMediaPath
                    if (p == null || !File(p).isFile) return@withContext null
                    val decodedImage = runCatching {
                        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(p, b)
                        if (b.outWidth <= 0 || b.outHeight <= 0) null
                        else {
                            var s = 1
                            while ((b.outWidth / s) > 1080 || (b.outHeight / s) > 1080) s *= 2
                            BitmapFactory.decodeFile(p, BitmapFactory.Options().apply { inSampleSize = s })?.asImageBitmap()
                        }
                    }.getOrNull()
                    if (decodedImage != null) return@withContext decodedImage
                    // Video file fallback: extract first video frame asynchronously on IO dispatcher
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(p)
                        mmr.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.asImageBitmap()
                    } catch (_: Exception) {
                        null
                    } finally {
                        runCatching { mmr.release() }
                    }
                }
            }
            val formattedPreviewText = remember(copyText, style.wrapMode, style.fixedCharsPerLine) {
                TextLayoutFormatter.format(copyText, style.wrapMode, style.fixedCharsPerLine)
            }

            Box(
                Modifier.fillMaxWidth().height(228.dp),
                contentAlignment = Alignment.Center,
            ) {
                BoxWithConstraints(
                    Modifier
                        .fillMaxHeight()
                        .aspectRatio(previewAspect)
                        .clip(RoundedCornerShape(Radii.lg))
                        .background(Color(0xFF141418))
                        .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.lg)),
                ) {
                    val stageW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                    val stageH = constraints.maxHeight.toFloat().coerceAtLeast(1f)

                    val previewBmp = firstMediaPreview
                    if (previewBmp != null) {
                        Image(previewBmp, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    } else {
                        AlphaCheckerboard(Modifier.fillMaxSize())
                    }

                    // Magnetic snap guide lines
                    if (snapXActive || snapYActive) {
                        Canvas(Modifier.fillMaxSize()) {
                            if (snapXActive) {
                                drawLine(Color(0xFFCBF53F), Offset(size.width / 2f, 0f), Offset(size.width / 2f, size.height), strokeWidth = 2f)
                            }
                            if (snapYActive) {
                                drawLine(Color(0xFFCBF53F), Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), strokeWidth = 2f)
                            }
                        }
                    }

                    // Draggable transparent text block
                    val xPx = (style.offsetX * stageW).roundToInt()
                    val yPx = (style.offsetY * stageH).roundToInt()
                    Box(
                        Modifier
                            .align(Alignment.Center)
                            .offset { IntOffset(xPx, yPx) }
                            .pointerInput(stageW, stageH) {
                                detectDragGestures(
                                    onDragEnd = { snapXActive = false; snapYActive = false },
                                    onDragCancel = { snapXActive = false; snapYActive = false },
                                ) { change, drag ->
                                    change.consume()
                                    val nx = style.offsetX + drag.x / stageW
                                    val ny = style.offsetY + drag.y / stageH
                                    val (fx, fy, snaps) = TextLayoutFormatter.applyMagneticSnap(nx, ny)
                                    snapXActive = snaps.first
                                    snapYActive = snaps.second
                                    style = style.copy(offsetX = fx, offsetY = fy)
                                }
                            }
                            .border(1.dp, ConcatColors.accent.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    ) {
                        LiveStyledText(formattedPreviewText, style)
                    }
                }
            }

            Spacer(Modifier.height(Spacing.md))

            // Apple-Notes-style grouped 3-row configuration block
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radii.lg))
                    .background(ConcatColors.launchPanel)
                    .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.lg)),
            ) {
                ConfigRow(
                    icon = ConcatIcons.Film,
                    label = locale.text("bkcut.quickcut.media"),
                    value = if (selectedMedia.isEmpty()) locale.text("bkcut.quickcut.mediaEmpty")
                    else locale.text("bkcut.quickcut.mediaCount", selectedMedia.size.toString()),
                    onClick = { showMediaSheet = true },
                )
                HorizontalDivider(Modifier.padding(start = 46.dp), color = ConcatColors.line)
                ConfigRow(
                    icon = ConcatIcons.TextMark,
                    label = locale.text("bkcut.quickcut.copy"),
                    value = if (activePackName.isNotEmpty()) "$activePackName · ${locale.text("bkcut.quickcut.copyLines", copyLines.size.toString())}"
                    else copyText.lineSequence().firstOrNull().orEmpty().take(16),
                    onClick = { showCopyDialog = true },
                )
                HorizontalDivider(Modifier.padding(start = 46.dp), color = ConcatColors.line)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { showBgmSheet = true }
                        .padding(horizontal = Spacing.md, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ConcatIcon(ConcatIcons.Music, tint = ConcatColors.fgMuted, size = 18.dp)
                    Spacer(Modifier.width(Spacing.md))
                    Text(locale.text("bkcut.quickcut.bgm"), style = ConcatType.body, color = ConcatColors.fg)
                    Spacer(Modifier.width(Spacing.sm))
                    val activeBgmName = bgmTracks.firstOrNull { it.path == bgmPath }?.name
                        ?: bgmPath?.let { File(it).nameWithoutExtension }
                    Text(
                        activeBgmName?.take(14) ?: locale.text("bkcut.quickcut.bgmNone"),
                        style = ConcatType.label,
                        color = if (activeBgmName != null) ConcatColors.accent else ConcatColors.fgDim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(locale.text("bkcut.quickcut.beatSync"), style = ConcatType.caption, color = ConcatColors.fgMuted)
                    Spacer(Modifier.width(6.dp))
                    Switch(checked = beatSync, onCheckedChange = { beatSync = it })
                }
            }

            // Optional line selector & batch toggle when a multi-line copy pack is loaded
            if (copyLines.size > 1) {
                Row(
                    Modifier.fillMaxWidth().padding(top = Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    ChoiceChip(
                        "${activeLineIndex + 1} / ${copyLines.size}",
                        selected = true,
                        onClick = {
                            activeLineIndex = (activeLineIndex + 1) % copyLines.size
                            copyText = copyLines[activeLineIndex]
                        },
                    )
                    ChoiceChip(
                        locale.text("bkcut.quickcut.batchMode"),
                        selected = batchMode,
                        onClick = { batchMode = !batchMode },
                    )
                }
            }

            Spacer(Modifier.height(Spacing.md))
        }

            // Pinned primary action row: AI Arrange + Create Project
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(ConcatColors.page)
                    .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                GhostButton(
                    locale.text("bkcut.quickcut.aiArrange"),
                    icon = ConcatIcons.Sparkle,
                    enabled = !generating,
                    onClick = { generate(openAssistant = true) },
                    modifier = Modifier.weight(0.38f),
                    height = 44.dp,
                )
                val primaryLabel = if (batchMode && copyLines.size > 1) {
                    locale.text("bkcut.quickcut.batchCreate", copyLines.size.toString())
                } else {
                    locale.text("bkcut.quickcut.createProject")
                }
                AccentButton(
                    primaryLabel,
                    enabled = !generating,
                    onClick = { generate(openAssistant = false) },
                    modifier = Modifier.weight(0.62f),
                    height = 44.dp,
                )
            }
        }

        // Media Picker Sheet (Materials / Gallery / Files)
        if (showMediaSheet) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { showMediaSheet = false })
            Box(Modifier.align(Alignment.BottomCenter)) {
                MaterialPickerPanel(
                    audioOnlyDefault = false,
                    onPickGallery = { galleryPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                    onPickFiles = { fileMediaPicker.launch(arrayOf("video/*", "image/*")) },
                    onConfirmFiles = { paths -> selectedMedia.addAll(paths) },
                    onClose = { showMediaSheet = false },
                )
            }
        }

        // BGM Library Sheet: Saved BGM (Favorite / Pin / Reorder / Preview) + Extracted Material Audio + Local Import
        if (showBgmSheet) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { showBgmSheet = false })
            Box(Modifier.align(Alignment.BottomCenter)) {
                BgmLibrarySheet(
                    tracks = bgmTracks,
                    activePath = bgmPath,
                    onSelect = { chosen ->
                        if (chosen != null && !File(chosen).isFile) {
                            Toast.makeText(context, "配乐文件已离线，请重新选择或取消配乐", Toast.LENGTH_LONG).show()
                        } else {
                            bgmPath = chosen
                            showBgmSheet = false
                        }
                    },
                    onImportAudio = { audioFilePicker.launch(arrayOf("audio/*")) },
                    onSaveExtractedToLibrary = { path, title ->
                        scope.launch {
                            val saved = withContext(Dispatchers.IO) {
                                app.bgmLibrary.importFile(File(path), title, sourceLabel = "素材库音频")
                            }
                            if (saved != null) {
                                Toast.makeText(context, "已存入常用 BGM：${saved.name}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onTogglePin = { app.bgmLibrary.togglePin(it) },
                    onToggleFavorite = { app.bgmLibrary.toggleFavorite(it) },
                    onMoveUp = { app.bgmLibrary.moveUp(it) },
                    onMoveDown = { app.bgmLibrary.moveDown(it) },
                    onCycleVolume = { app.bgmLibrary.cycleVolume(it) },
                    onToggleFade = { app.bgmLibrary.toggleFadeOut(it) },
                    onDelete = { id ->
                        val removed = bgmTracks.firstOrNull { it.id == id }
                        if (removed != null && removed.path == bgmPath) bgmPath = null
                        app.bgmLibrary.deleteTrack(id)
                    },
                    onClose = { showBgmSheet = false },
                )
            }
        }

        // Typography & X/Y Position Panel
        if (showTypographySheet) {
            BackHandler { showTypographySheet = false }
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { showTypographySheet = false })
            Box(Modifier.align(Alignment.BottomCenter)) {
                ToolPanel(
                    title = locale.text("bkcut.quickcut.typography"),
                    onClose = { showTypographySheet = false },
                    onConfirm = { showTypographySheet = false },
                ) {
                    // Wrap modes
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ChoiceChip(locale.text("bkcut.quickcut.wrapAuto"), style.wrapMode == TextWrapMode.AUTO, { style = style.copy(wrapMode = TextWrapMode.AUTO) })
                        ChoiceChip(locale.text("bkcut.quickcut.wrapPunctuation"), style.wrapMode == TextWrapMode.PUNCTUATION, { style = style.copy(wrapMode = TextWrapMode.PUNCTUATION) })
                        ChoiceChip(locale.text("bkcut.quickcut.wrapFixed"), style.wrapMode == TextWrapMode.FIXED, { style = style.copy(wrapMode = TextWrapMode.FIXED) })
                        ChoiceChip(locale.text("bkcut.quickcut.wrapManual"), style.wrapMode == TextWrapMode.MANUAL, { style = style.copy(wrapMode = TextWrapMode.MANUAL) })
                    }
                    // Align & Shadow / Plate
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ChoiceChip(locale.text("bkcut.quickcut.alignLeft"), style.align == "left", { style = style.copy(align = "left") })
                        ChoiceChip(locale.text("bkcut.quickcut.alignCenter"), style.align == "center", { style = style.copy(align = "center") })
                        ChoiceChip(locale.text("bkcut.quickcut.alignRight"), style.align == "right", { style = style.copy(align = "right") })
                        ChoiceChip(locale.text("bkcut.quickcut.shadow"), style.shadow, { style = style.copy(shadow = !style.shadow) })
                        ChoiceChip(locale.text("bkcut.quickcut.plate"), style.plateEnabled, { style = style.copy(plateEnabled = !style.plateEnabled) })
                    }
                    ValueSlider(locale.text("bkcut.quickcut.fontSize"), style.fontSize.toFloat(), 0.03f..0.14f, { "${(it * 100).roundToInt()}" }, { style = style.copy(fontSize = it.toDouble()) })
                    ValueSlider(locale.text("bkcut.quickcut.lineHeight"), style.lineHeight.toFloat(), 0.9f..2.0f, { "%.2f".format(it) }, { style = style.copy(lineHeight = it.toDouble()) })
                    ValueSlider(locale.text("bkcut.quickcut.letterSpacing"), style.letterSpacing.toFloat(), -0.01f..0.05f, { "%.3f".format(it) }, { style = style.copy(letterSpacing = it.toDouble()) })
                    ValueSlider(locale.text("bkcut.quickcut.strokeWidth"), style.strokeWidth.toFloat(), 0f..0.03f, { "%.3f".format(it) }, { style = style.copy(strokeWidth = it.toDouble()) })
                    ValueSlider(locale.text("bkcut.quickcut.posX"), style.offsetX.toFloat(), -0.42f..0.42f, { "${(it * 100).roundToInt()}%" }, { style = style.copy(offsetX = it.toDouble()) })
                    ValueSlider(locale.text("bkcut.quickcut.posY"), style.offsetY.toFloat(), -0.42f..0.42f, { "${(it * 100).roundToInt()}%" }, { style = style.copy(offsetY = it.toDouble()) })
                    TextButton(onClick = { style = style.copy(offsetX = 0.0, offsetY = 0.0) }) {
                        Text(locale.text("bkcut.quickcut.resetPos"), color = ConcatColors.accent)
                    }
                }
            }
        }
        // Quick Cut Saved Setups Sheet (distinct from Concat native Templates)
        if (showProfilesSheet) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { showProfilesSheet = false })
            Box(Modifier.align(Alignment.BottomCenter)) {
                QuickCutProfilesSheet(
                    profiles = savedProfiles,
                    onSaveCurrent = { name ->
                        app.copyLibrary.saveProfile(
                            name = name,
                            aspectLabel = aspectLabel,
                            canvasWidth = canvasWidth,
                            canvasHeight = canvasHeight,
                            style = style,
                            bgmPath = bgmPath,
                            beatSync = beatSync,
                        )
                        Toast.makeText(context, "已保存常用配置：$name", Toast.LENGTH_SHORT).show()
                    },
                    onApply = { prof ->
                        aspectLabel = prof.aspectLabel
                        canvasWidth = prof.canvasWidth
                        canvasHeight = prof.canvasHeight
                        style = prof.toStyleConfig()
                        bgmPath = prof.bgmPath
                        beatSync = prof.beatSync
                        showProfilesSheet = false
                        if (prof.bgmPath?.let { !File(it).isFile } == true) {
                            Toast.makeText(context, "配置中的配乐已离线，请重新选择或取消配乐", Toast.LENGTH_LONG).show()
                            showBgmSheet = true
                        } else {
                            Toast.makeText(context, "已切换至「${prof.name}」", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onTogglePin = { app.copyLibrary.togglePinProfile(it) },
                    onDelete = { app.copyLibrary.deleteProfile(it) },
                    onClose = { showProfilesSheet = false },
                )
            }
        }

        // Copy Editor & Saved Copy Packs Sheet (with Pin / Favorite / Sort)
        if (showCopyDialog) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { showCopyDialog = false })
            Box(Modifier.align(Alignment.BottomCenter)) {
                CopyLibrarySheet(
                    copyText = copyText,
                    onCopyTextChange = { copyText = it },
                    packs = copyPacks,
                    activePackName = activePackName,
                    onImportTxt = { copyFilePicker.launch(arrayOf("*/*")) },
                    onSelectPack = { pack ->
                        activePackName = pack.name
                        copyLines.clear()
                        copyLines.addAll(pack.lines)
                        activeLineIndex = 0
                        copyText = pack.lines.first()
                    },
                    onTogglePin = { app.copyLibrary.togglePinPack(it) },
                    onToggleFavorite = { app.copyLibrary.toggleFavoritePack(it) },
                    onMoveUp = { app.copyLibrary.movePackUp(it) },
                    onMoveDown = { app.copyLibrary.movePackDown(it) },
                    onDeletePack = { id ->
                        val removed = copyPacks.firstOrNull { it.id == id }
                        if (removed != null && removed.name == activePackName) {
                            activePackName = ""
                            copyLines.clear()
                        }
                        app.copyLibrary.deletePack(id)
                    },
                    onClose = { showCopyDialog = false },
                )
            }
        }
    }

    // Custom Aspect Dialog
    if (customAspectDialog) {
        var wText by remember { mutableStateOf(canvasWidth.toString()) }
        var hText by remember { mutableStateOf(canvasHeight.toString()) }
        AlertDialog(
            onDismissRequest = { customAspectDialog = false },
            containerColor = ConcatColors.launchRaised,
            title = { Text(locale.text("bkcut.quickcut.aspectCustom"), style = ConcatType.title) },
            text = {
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    OutlinedTextField(wText, { wText = it.filter(Char::isDigit).take(4) }, label = { Text("W") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(hText, { hText = it.filter(Char::isDigit).take(4) }, label = { Text("H") }, singleLine = true, modifier = Modifier.weight(1f))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val nw = (wText.toIntOrNull() ?: 1080).coerceIn(360, 3840)
                    val nh = (hText.toIntOrNull() ?: 1920).coerceIn(360, 3840)
                    canvasWidth = nw
                    canvasHeight = nh
                    aspectLabel = "${nw}×${nh}"
                    style = style.clampedOffset(style.offsetX, style.offsetY)
                    customAspectDialog = false
                }) { Text(locale.text("bkcut.mobile.ok"), color = ConcatColors.accent) }
            },
            dismissButton = { TextButton(onClick = { customAspectDialog = false }) { Text(locale.text("common.cancel")) } },
        )
    }
}

@Composable
private fun ConfigRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.md, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ConcatIcon(icon, tint = ConcatColors.fgMuted, size = 18.dp)
        Spacer(Modifier.width(Spacing.md))
        Text(label, style = ConcatType.body, color = ConcatColors.fg)
        Spacer(Modifier.weight(1f))
        Text(value, style = ConcatType.label, color = ConcatColors.fgMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(6.dp))
        ConcatIcon(ConcatIcons.ChevronRight, tint = ConcatColors.fgDim, size = 15.dp)
    }
}

@Composable
private fun BgmPanel(
    embedded: Boolean,
    title: String,
    onClose: () -> Unit,
    actions: @Composable () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    if (embedded) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("点曲目用于快剪", Modifier.weight(1f), style = ConcatType.caption, color = ConcatColors.fgMuted)
                actions()
            }
            content()
        }
    } else app.concat.editor.ui.components.PickerPanel(title, onClose, actions) { content() }
}

@Composable
internal fun BgmLibrarySheet(
    tracks: List<BgmTrack>,
    activePath: String?,
    replacing: Boolean = false,
    embedded: Boolean = false,
    onSelect: (String?) -> Unit,
    onImportAudio: () -> Unit,
    onSaveExtractedToLibrary: (path: String, title: String) -> Unit,
    onTogglePin: (String) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onCycleVolume: (String) -> Unit,
    onToggleFade: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val locale = LocalMobileLocale.current
    val zh = locale.code.startsWith("zh")
    val materialUi by context.concat.materials.state.collectAsStateWithLifecycle()

    var tab by remember { mutableIntStateOf(0) } // 0 = Saved BGM Library, 1 = Material Extracted Audio
    var onlyFavorites by remember { mutableStateOf(false) }
    var playingPath by remember { mutableStateOf<String?>(null) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }

    fun stopPreview() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playingPath = null
    }

    fun togglePreview(path: String) {
        if (playingPath == path) {
            stopPreview()
            return
        }
        stopPreview()
        runCatching {
            val mp = MediaPlayer()
            player = mp
            playingPath = path
            mp.apply {
                setDataSource(path)
                setOnPreparedListener { prepared ->
                    if (playingPath == path && player === prepared) {
                        runCatching { prepared.start() }
                    }
                }
                setOnCompletionListener { if (player === it) stopPreview() }
                setOnErrorListener { failed, _, _ -> if (player === failed) stopPreview(); true }
                prepareAsync()
            }
        }.onFailure { stopPreview() }
    }

    DisposableEffect(Unit) {
        onDispose { stopPreview() }
    }
    BackHandler { stopPreview(); onClose() }

    val shownTracks = remember(tracks, onlyFavorites) {
        if (onlyFavorites) tracks.filter { it.favorite } else tracks
    }
    var cloudOpen by remember { mutableStateOf(false) }
    var cloudTrack by remember { mutableStateOf<String?>(null) }
    if (cloudOpen) app.concat.editor.ui.projects.LibraryTransfers(null, trackId = cloudTrack) { cloudOpen = false }

    var pendingPath by remember { mutableStateOf<String?>(null) }
    fun choose(path: String) {
        stopPreview()
        if (replacing) pendingPath = path else onSelect(path)
    }
    BgmPanel(embedded,
        title = if (replacing) (if (zh) "替换音频" else "Replace audio") else locale.text("bkcut.quickcut.bgmLibrary"),
        onClose = { stopPreview(); onClose() },
        actions = {
            Text(if (zh) "云同步" else "Sync", color = ConcatColors.accent, style = ConcatType.label,
                modifier = Modifier.clickable { stopPreview(); cloudTrack = null; cloudOpen = true }.padding(8.dp))
            Text(locale.text("bkcut.quickcut.bgmImport"), color = ConcatColors.accent, style = ConcatType.label,
                modifier = Modifier.clickable { stopPreview(); onImportAudio() }.padding(10.dp))
        },
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(locale.text("bkcut.quickcut.bgmLibrary"), locale.text("bkcut.material.audioOnly")).forEachIndexed { index, name ->
                ChoiceChip(name, selected = tab == index, onClick = {
                    if (tab != index) { stopPreview(); pendingPath = null; tab = index }
                }, modifier = Modifier.weight(1f))
            }
        }
        if (tab == 0) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChoiceChip(locale.text("bkcut.material.all"), selected = !onlyFavorites, onClick = { onlyFavorites = false; pendingPath = null; stopPreview() })
                ChoiceChip(locale.text("bkcut.quickcut.bgmFavorite"), selected = onlyFavorites, onClick = { onlyFavorites = true; pendingPath = null; stopPreview() })
                Spacer(Modifier.weight(1f))
                if (activePath != null) {
                    Text(
                        locale.text("bkcut.quickcut.bgmClear"),
                        style = ConcatType.caption,
                        color = ConcatColors.fgDim,
                        modifier = Modifier
                            .clip(RoundedCornerShape(Radii.sm))
                            .clickable { stopPreview(); onSelect(null) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
            if (shownTracks.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (onlyFavorites) (if (zh) "暂无收藏的音乐" else "No favorites yet")
                            else if (zh) "暂无常用 BGM" else locale.text("bkcut.quickcut.bgmEmpty"),
                            style = ConcatType.body, color = ConcatColors.fgMuted)
                        Spacer(Modifier.height(12.dp))
                        if (onlyFavorites) AccentButton(locale.text("bkcut.material.all"), { onlyFavorites = false })
                        else {
                            AccentButton(locale.text("bkcut.quickcut.bgmImport"), onImportAudio)
                            Text(locale.text("bkcut.material.audioOnly"), Modifier.clickable { tab = 1 }.padding(12.dp),
                                color = ConcatColors.accent)
                        }
                    }
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(shownTracks, key = { it.id }) { track ->
                        val selected = track.path == (if (replacing) pendingPath else activePath)
                        val playing = track.path == playingPath
                        val available = remember(track) { File(track.path).let { it.isFile && it.length() > 0L } }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radii.md))
                                .background(ConcatColors.launchRaised)
                                .border(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) ConcatColors.accent else ConcatColors.line,
                                    shape = RoundedCornerShape(Radii.md),
                                )
                                .clickable(enabled = available) { choose(track.path) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(if (playing) ConcatColors.accent else ConcatColors.launchPanel)
                                    .clickable(enabled = available) { togglePreview(track.path) },
                                contentAlignment = Alignment.Center,
                            ) {
                                ConcatIcon(
                                    if (playing) ConcatIcons.Volume else ConcatIcons.Play,
                                    tint = if (playing) ConcatColors.onAccent else ConcatColors.fg,
                                    size = 14.dp,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    if (track.pinned) {
                                        Text(
                                            locale.text("bkcut.quickcut.bgmPinned"),
                                            style = ConcatType.badge,
                                            color = ConcatColors.onAccent,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(ConcatColors.accent)
                                                .padding(horizontal = 4.dp, vertical = 1.dp),
                                        )
                                    }
                                    Text(
                                        if (available) track.name else (if (zh) "文件缺失" else "File missing") + " · " + track.name,
                                        style = ConcatType.label,
                                        color = if (selected) ConcatColors.accent else ConcatColors.fg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        track.durationLabel,
                                        style = ConcatType.badge,
                                        color = ConcatColors.fgDim,
                                    )
                                    if (!replacing) Text(
                                        "${locale.text("bkcut.quickcut.bgmVol")} ${track.volumePercentLabel}",
                                        style = ConcatType.badge,
                                        color = ConcatColors.fgMuted,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(ConcatColors.launchPanel)
                                            .clickable { onCycleVolume(track.id) }
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                    if (!replacing) Text(
                                        if (track.fadeOutSec > 0.0) "${locale.text("bkcut.quickcut.bgmFade")} ${track.fadeOutSec}s" else "无淡出",
                                        style = ConcatType.badge,
                                        color = if (track.fadeOutSec > 0.0) ConcatColors.accent else ConcatColors.fgDim,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(ConcatColors.launchPanel)
                                            .clickable { onToggleFade(track.id) }
                                            .padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            if (!replacing) Text(
                                locale.text(if (track.pinned) "bkcut.quickcut.bgmUnpin" else "bkcut.quickcut.bgmPin"),
                                style = ConcatType.badge,
                                color = if (track.pinned) ConcatColors.accent else ConcatColors.fgDim,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { onTogglePin(track.id) }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            )
                            IconAction(
                                ConcatIcons.MaskStar,
                                locale.text("bkcut.quickcut.bgmFavorite"),
                                onClick = { onToggleFavorite(track.id) },
                                tint = if (track.favorite) ConcatColors.accent else ConcatColors.fgDim,
                                size = 15.dp,
                                box = 28.dp,
                            )
                            if (!replacing && !onlyFavorites) {
                                Text(
                                    "↑",
                                    style = ConcatType.label,
                                    color = ConcatColors.fgMuted,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { onMoveUp(track.id) }
                                        .padding(horizontal = 5.dp, vertical = 4.dp),
                                )
                                Text(
                                    "↓",
                                    style = ConcatType.label,
                                    color = ConcatColors.fgMuted,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { onMoveDown(track.id) }
                                        .padding(horizontal = 5.dp, vertical = 4.dp),
                                )
                            }
                            if (!replacing) Box {
                                var menu by remember(track.id) { mutableStateOf(false) }
                                IconAction(ConcatIcons.More, "更多操作", { menu = true }, size = 18.dp, box = 32.dp)
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    DropdownMenuItem(text = { Text("上传这首 BGM") }, onClick = {
                                        menu = false
                                        stopPreview()
                                        cloudTrack = track.id
                                        cloudOpen = true
                                    })
                                    DropdownMenuItem(text = { Text(locale.text("bkcut.material.deleteItem")) },
                                        onClick = { menu = false; onDelete(track.id) })
                                }
                            }
                        }
                    }
                }
            }
        } else {
            val extracted = materialUi.extractedAudios
            if (extracted.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text(locale.text("bkcut.material.empty"), style = ConcatType.caption, color = ConcatColors.fgDim)
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(extracted, key = { it.key }) { item ->
                        val p = item.audioLocalPath
                        val selected = p == (if (replacing) pendingPath else activePath)
                        val playing = p == playingPath
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Radii.md))
                                .background(ConcatColors.launchRaised)
                                .border(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) ConcatColors.accent else ConcatColors.line,
                                    shape = RoundedCornerShape(Radii.md),
                                )
                                .clickable { choose(p) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(if (playing) ConcatColors.accent else ConcatColors.launchPanel)
                                    .clickable { togglePreview(p) },
                                contentAlignment = Alignment.Center,
                            ) {
                                ConcatIcon(
                                    if (playing) ConcatIcons.Volume else ConcatIcons.Play,
                                    tint = if (playing) ConcatColors.onAccent else ConcatColors.fg,
                                    size = 14.dp,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(item.title, style = ConcatType.label, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${item.author} · M4A", style = ConcatType.badge, color = ConcatColors.fgDim)
                            }
                            Text(
                                locale.text("bkcut.quickcut.bgmSaveToLib"),
                                style = ConcatType.caption,
                                color = ConcatColors.accent,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .border(1.dp, ConcatColors.accent, RoundedCornerShape(10.dp))
                                    .clickable { onSaveExtractedToLibrary(p, item.title) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
        if (replacing) {
            val label = if (tab == 0) shownTracks.firstOrNull { it.path == pendingPath && File(it.path).length() > 0L }?.name
                else materialUi.extractedAudios.firstOrNull { it.audioLocalPath == pendingPath && File(it.audioLocalPath).length() > 0L }?.title
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(label ?: if (zh) "请选择一条音频" else "Select audio", modifier = Modifier.weight(1f), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = ConcatColors.fgMuted)
                AccentButton(if (zh) "确认替换" else "Replace", { stopPreview(); pendingPath?.let(onSelect) }, enabled = label != null)
            }
        }
    }
}

@Composable
private fun CopyLibrarySheet(
    copyText: String,
    onCopyTextChange: (String) -> Unit,
    packs: List<CopyPack>,
    activePackName: String,
    onImportTxt: () -> Unit,
    onSelectPack: (CopyPack) -> Unit,
    onTogglePin: (String) -> Unit,
    onToggleFavorite: (String) -> Unit,
    onMoveUp: (String) -> Unit,
    onMoveDown: (String) -> Unit,
    onDeletePack: (String) -> Unit,
    onClose: () -> Unit,
) {
    val locale = LocalMobileLocale.current
    var onlyFavorites by remember { mutableStateOf(false) }
    val shown = remember(packs, onlyFavorites) { if (onlyFavorites) packs.filter { it.favorite } else packs }

    BackHandler(onBack = onClose)
    ToolPanel(
        title = locale.text("bkcut.quickcut.copy"),
        onClose = onClose,
        onConfirm = onClose,
        scroll = false,
        actions = {
            TextButton(onClick = onImportTxt) {
                Text(locale.text("bkcut.quickcut.importTxt"), color = ConcatColors.accent)
            }
        },
    ) {
        BasicTextField(
            value = copyText,
            onValueChange = { onCopyTextChange(it.take(2000)) },
            textStyle = ConcatType.body.copy(color = ConcatColors.fg),
            cursorBrush = SolidColor(ConcatColors.accent),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 84.dp, max = 140.dp)
                .clip(RoundedCornerShape(Radii.md))
                .background(ConcatColors.launchField)
                .padding(Spacing.md),
            decorationBox = { field ->
                Box {
                    if (copyText.isEmpty()) Text(locale.text("bkcut.quickcut.copyPlaceholder"), style = ConcatType.body, color = ConcatColors.fgDim)
                    field()
                }
            },
        )
        if (packs.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChoiceChip(locale.text("bkcut.material.all"), selected = !onlyFavorites, onClick = { onlyFavorites = false })
                ChoiceChip(locale.text("bkcut.quickcut.bgmFavorite"), selected = onlyFavorites, onClick = { onlyFavorites = true })
            }
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(min = 60.dp, max = 210.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(shown, key = { it.id }) { pack ->
                    val selected = pack.name == activePackName
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Radii.md))
                            .background(ConcatColors.launchRaised)
                            .border(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) ConcatColors.accent else ConcatColors.line,
                                shape = RoundedCornerShape(Radii.md),
                            )
                            .clickable { onSelectPack(pack) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (pack.pinned) {
                                    Text(
                                        locale.text("bkcut.quickcut.bgmPinned"),
                                        style = ConcatType.badge,
                                        color = ConcatColors.onAccent,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(ConcatColors.accent)
                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                    )
                                }
                                Text(
                                    pack.name,
                                    style = ConcatType.label,
                                    color = if (selected) ConcatColors.accent else ConcatColors.fg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                "${pack.lines.size} 条 · ${pack.lines.firstOrNull().orEmpty().take(18)}",
                                style = ConcatType.badge,
                                color = ConcatColors.fgDim,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            locale.text(if (pack.pinned) "bkcut.quickcut.bgmUnpin" else "bkcut.quickcut.bgmPin"),
                            style = ConcatType.badge,
                            color = if (pack.pinned) ConcatColors.accent else ConcatColors.fgDim,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onTogglePin(pack.id) }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                        IconAction(
                            ConcatIcons.MaskStar,
                            locale.text("bkcut.quickcut.bgmFavorite"),
                            onClick = { onToggleFavorite(pack.id) },
                            tint = if (pack.favorite) ConcatColors.accent else ConcatColors.fgDim,
                            size = 15.dp,
                            box = 28.dp,
                        )
                        if (!onlyFavorites) {
                            Text(
                                "↑",
                                style = ConcatType.label,
                                color = ConcatColors.fgMuted,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { onMoveUp(pack.id) }
                                    .padding(horizontal = 5.dp, vertical = 4.dp),
                            )
                            Text(
                                "↓",
                                style = ConcatType.label,
                                color = ConcatColors.fgMuted,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable { onMoveDown(pack.id) }
                                    .padding(horizontal = 5.dp, vertical = 4.dp),
                            )
                        }
                        IconAction(
                            ConcatIcons.Trash,
                            locale.text("bkcut.material.deleteItem"),
                            onClick = { onDeletePack(pack.id) },
                            tint = ConcatColors.fgDim,
                            size = 14.dp,
                            box = 26.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickCutProfilesSheet(
    profiles: List<QuickCutProfile>,
    onSaveCurrent: (String) -> Unit,
    onApply: (QuickCutProfile) -> Unit,
    onTogglePin: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClose: () -> Unit,
) {
    val locale = LocalMobileLocale.current
    var newName by remember { mutableStateOf("") }

    BackHandler(onBack = onClose)
    ToolPanel(
        title = locale.text("bkcut.quickcut.profiles"),
        onClose = onClose,
        scroll = false,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            BasicTextField(
                value = newName,
                onValueChange = { newName = it.take(30) },
                singleLine = true,
                textStyle = ConcatType.label.copy(color = ConcatColors.fg),
                cursorBrush = SolidColor(ConcatColors.accent),
                modifier = Modifier.weight(1f),
                decorationBox = { field ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(38.dp)
                            .clip(RoundedCornerShape(Radii.md))
                            .background(ConcatColors.launchField)
                            .padding(horizontal = Spacing.md),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.weight(1f)) {
                            if (newName.isEmpty()) {
                                Text(locale.text("bkcut.quickcut.profileNameHint"), style = ConcatType.caption, color = ConcatColors.fgDim, maxLines = 1)
                            }
                            field()
                        }
                    }
                },
            )
            AccentButton(
                locale.text("bkcut.quickcut.saveProfile"),
                height = 38.dp,
                onClick = {
                    val label = newName.trim().ifBlank { "常用配置 ${profiles.size + 1}" }
                    onSaveCurrent(label)
                    newName = ""
                },
            )
        }
        if (profiles.isEmpty()) {
            Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                Text(
                    locale.text("bkcut.quickcut.profileEmpty"),
                    style = ConcatType.caption,
                    color = ConcatColors.fgDim,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = Spacing.lg),
                )
            }
        } else {
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 260.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(profiles, key = { it.id }) { prof ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Radii.md))
                            .background(ConcatColors.launchRaised)
                            .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.md))
                            .clickable { onApply(prof) }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (prof.pinned) {
                                    Text(
                                        locale.text("bkcut.quickcut.bgmPinned"),
                                        style = ConcatType.badge,
                                        color = ConcatColors.onAccent,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(ConcatColors.accent)
                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                    )
                                }
                                Text(prof.name, style = ConcatType.label, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            val bgmTag = prof.bgmPath?.let { File(it).nameWithoutExtension.take(10) } ?: "无 BGM"
                            Text(
                                "${prof.aspectLabel} · $bgmTag${if (prof.beatSync) " · 踩点" else ""}",
                                style = ConcatType.badge,
                                color = ConcatColors.fgDim,
                            )
                        }
                        Text(
                            locale.text(if (prof.pinned) "bkcut.quickcut.bgmUnpin" else "bkcut.quickcut.bgmPin"),
                            style = ConcatType.badge,
                            color = if (prof.pinned) ConcatColors.accent else ConcatColors.fgDim,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onTogglePin(prof.id) }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                        IconAction(
                            ConcatIcons.Trash,
                            locale.text("bkcut.material.deleteItem"),
                            onClick = { onDelete(prof.id) },
                            tint = ConcatColors.fgDim,
                            size = 14.dp,
                            box = 26.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AlphaCheckerboard(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val cell = 10.dp.toPx()
        val c1 = Color(0xFF1A1A20)
        val c2 = Color(0xFF23232B)
        var y = 0f
        var row = 0
        while (y < size.height) {
            var x = 0f
            var col = row % 2
            while (x < size.width) {
                drawRect(if (col % 2 == 0) c1 else c2, Offset(x, y), Size(cell, cell))
                x += cell
                col++
            }
            y += cell
            row++
        }
    }
}

@Composable
private fun PresetMiniSample(preset: TransparentTextPreset) {
    val textColor = parseHexColor(preset.textColor)
    val bgModifier = when {
        preset.hasBorderFrame -> Modifier
            .border(1.dp, textColor.copy(alpha = 0.75f), RoundedCornerShape(3.dp))
            .background(Color(0x8014161A), RoundedCornerShape(3.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
        preset.plateColor.isNotEmpty() -> Modifier
            .background(Color(0xBF181B22), RoundedCornerShape(6.dp))
            .border(0.75.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
        else -> Modifier
    }
    Box(bgModifier) {
        Text(
            "样式",
            color = textColor,
            fontSize = 14.sp,
            fontFamily = if (preset.fontFamily == "serif") FontFamily.Serif else FontFamily.SansSerif,
            fontWeight = if (preset.fontWeight >= 700) FontWeight.Bold else FontWeight.Medium,
            style = ConcatType.title.copy(
                shadow = if (preset.strokeWidth > 0 || preset.shadow) Shadow(Color.Black, Offset(1f, 2f), 4f) else null,
            ),
        )
    }
}

@Composable
private fun LiveStyledText(text: String, style: QuickCutStyleConfig) {
    val color = parseHexColor(style.color)
    val plateMod = when {
        style.preset.hasBorderFrame && style.plateEnabled -> Modifier
            .background(Color(0x8014161A), RoundedCornerShape(4.dp))
            .border(1.dp, color.copy(alpha = 0.75f), RoundedCornerShape(4.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
        style.plateEnabled -> Modifier
            .background(Color(0xBF181B22), RoundedCornerShape(10.dp))
            .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
        else -> Modifier
    }
    val textAlign = when (style.align) {
        "left" -> TextAlign.Start
        "right" -> TextAlign.End
        else -> TextAlign.Center
    }
    val fontSizeSp = (style.fontSize * 240.0).sp
    val type = ConcatType.title.copy(
        fontSize = fontSizeSp,
        lineHeight = (fontSizeSp.value * style.lineHeight).sp,
        letterSpacing = (style.letterSpacing * 120.0).sp,
        textAlign = textAlign,
        fontFamily = if (style.preset.fontFamily == "serif") FontFamily.Serif else FontFamily.SansSerif,
        fontWeight = when {
            style.fontWeight >= 800 -> FontWeight.ExtraBold
            style.fontWeight >= 600 -> FontWeight.Bold
            else -> FontWeight.Medium
        },
    )
    val label = text.ifBlank { " " }
    val shadow = if (style.shadow) Shadow(Color.Black, Offset(1.5f, 2f), 4f) else null
    Box(plateMod) {
        if (style.strokeWidth > 0.0) {
            val width = with(LocalDensity.current) { (style.strokeWidth * 240.0).sp.toPx() }
            Text(label, color = parseHexColor(style.strokeColor), style = type.copy(drawStyle = Stroke(width), shadow = shadow))
        }
        Text(label, color = color, style = type.copy(shadow = shadow.takeIf { style.strokeWidth <= 0.0 }))
    }
}

private fun parseHexColor(hex: String): Color = runCatching {
    Color(android.graphics.Color.parseColor(hex))
}.getOrDefault(Color.White)

// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.res.stringResource
import app.concat.editor.R
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.ProjectView
import app.concat.editor.concat
import app.concat.editor.engine.AssistantAccess
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.components.ToolButton
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.material.MaterialPickerPanel
import app.concat.editor.ui.shortTimecode
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Dimens
import app.concat.editor.ui.theme.Motion
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.delay

/** Which row of tools shows when nothing is selected. */
private enum class Menu { Root, Audio, Text }

/** A tool's options, open above the toolbar. */
private enum class Panel { Speed, Volume, Opacity, Fade, Crop, Mask, Animation, TextNew, TextEdit, Poster, Effects, Filters, Transitions, Aspect, Background, Captions, Speech, Voiceover, Stickers, Cover }

/** The panels that belong to the selected clip, closed when it is let go. */
private val CLIP_PANELS = setOf(Panel.Speed, Panel.Volume, Panel.Opacity, Panel.Fade, Panel.Crop, Panel.Mask, Panel.Animation, Panel.TextEdit, Panel.Effects, Panel.Filters)

/** One tool of the bottom toolbar. */
private class Tool(val icon: ImageVector, val label: String, val enabled: Boolean = true, val active: Boolean = false, val replacement: Boolean = false, val shots: Boolean = false, val onClick: () -> Unit)

// Count whole cells after the back button. Only the initial viewport determines
// the order; every tool scrolls together, even when a label is wider than a cell.
internal fun clipToolColumns(availableDp: Float): Int =
    (availableDp / 64f + 0.5f).toInt().coerceAtLeast(2)

internal fun <T> placeReplacement(items: List<T>, replacement: T, columns: Int, keepPairAt: Int = -1): List<T> =
    items.toMutableList().apply {
        remove(replacement)
        val slot = (columns - 2).coerceIn(0, size)
        add(if (slot > 0 && slot == keepPairAt) slot - 1 else slot, replacement)
    }

/**
 * The editor: a top bar, the preview (at most about 42% of
 * the height: the timeline is the product), the transport, the timeline,
 * and a scrollable toolbar whose tools open their options in a panel
 * above it. [startTool] opens a panel at once ("captions", "speech").
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EditorScreen(path: String, session: Int, onClosed: () -> Unit, startTool: String? = null, openAssistantOnStart: Boolean = false, speechSeed: String? = null) {
    val application = LocalContext.current.applicationContext as Application
    val model: EditorViewModel = viewModel(
        key = "$path#$session",
        factory = viewModelFactory { initializer { EditorViewModel(application, path) } },
    )
    // The panels' own models, one each per open project: their jobs outlive the panel.
    val captions: CaptionsViewModel = viewModel(
        key = "$path#$session#captions",
        factory = viewModelFactory { initializer { CaptionsViewModel(application, path) } },
    )
    val speech: SpeechViewModel = viewModel(
        key = "$path#$session#speech",
        factory = viewModelFactory { initializer {
            SpeechViewModel(application, path).also { vm ->
                if (startTool == "speech" && !speechSeed.isNullOrBlank()) vm.setText(speechSeed)
            }
        } },
    )
    val voiceover: VoiceoverViewModel = viewModel(
        key = "$path#$session#voiceover",
        factory = viewModelFactory { initializer { VoiceoverViewModel(application) } },
    )
    val catalogue: CatalogueViewModel = viewModel(
        key = "catalogue",
        factory = viewModelFactory { initializer { CatalogueViewModel(application) } },
    )
    val ui by model.ui.collectAsStateWithLifecycle()
    var autoSplit by rememberSaveable(path, session) { mutableStateOf(startTool == "split-video") }
    var shotTarget by remember(path, session) { mutableStateOf<Clip?>(null) }
    val shotClip = shotTarget
    if ((autoSplit || shotClip != null) && ui.view != null) {
        var task by remember { mutableStateOf(java.util.UUID.randomUUID().toString()) }
        var committing by remember(task) { mutableStateOf(false) }
        var failure by remember(task) { mutableStateOf<String?>(null) }
        LaunchedEffect(task) {
            try {
                if (shotClip == null) model.splitOriginal(task) { committing = true }
                else model.splitSelectedShots(shotClip, task) { committing = true }
                shotTarget = null
                autoSplit = false
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: "识别失败"
            }
        }
        fun cancelSplit() {
            if (!committing || failure != null) {
                autoSplit = false
                shotTarget = null
                model.cancelVideoSplit(task)
            }
        }
        AlertDialog(onDismissRequest = ::cancelSplit, title = { Text(if (shotClip == null) "视频分割" else "按镜头分割", style = ConcatType.dialogTitle) },
            text = { Column {
                Text(failure ?: when {
                    committing -> "正在保存镜头…"
                    shotClip == null -> "原片已导入，正在识别镜头…"
                    else -> "正在识别所选视频的镜头…首次使用需下载约 31 MB 模型。"
                })
                if (failure == null) androidx.compose.material3.LinearProgressIndicator()
            } },
            confirmButton = { if (failure != null) TextButton(onClick = {
                task = java.util.UUID.randomUUID().toString()
            }) { Text("重试") } },
            dismissButton = { if (!committing || failure != null) TextButton(onClick = ::cancelSplit) {
                Text(if (failure != null) "返回剪辑" else "取消")
            } })
    }
    val haptics = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(Menu.Root) }
    var panel by remember {
        mutableStateOf(
            when (startTool) {
                "captions" -> Panel.Captions
                "speech" -> Panel.Speech
                else -> null
            },
        )
    }
    var textSession by remember { mutableStateOf(0) }
    var shownPanel by remember { mutableStateOf(panel) }
    if (panel != null) shownPanel = panel
    var catalogueShelf by remember { mutableStateOf<Shelf?>(null) }
    var catalogueAdjust by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    var inlineEdit by remember { mutableStateOf<String?>(null) }
    var replaceTarget by rememberSaveable(path, session) { mutableStateOf<String?>(null) }
    var materialPickerMode by rememberSaveable(path, session) { mutableStateOf<String?>(null) } // "media", "overlay", "audio"
    var assistantOpen by rememberSaveable(path, session) { mutableStateOf(openAssistantOnStart) }
    var assistantExitBlocked by remember(path, session) { mutableStateOf(false) }
    var confirmSpeechExit by remember(path, session) { mutableStateOf(false) }
    fun closeProject() {
        if (assistantExitBlocked) { model.pause(); assistantOpen = true }
        else if (speech.ui.value.running && !speech.ui.value.previewing && !speech.ui.value.placing) {
            confirmSpeechExit = true
        } else {
            speech.stopAudition()
            model.close(onClosed)
        }
    }
    if (confirmSpeechExit) {
        val state by speech.ui.collectAsStateWithLifecycle()
        LaunchedEffect(state.running, state.placing) {
            if (!state.running || state.placing) confirmSpeechExit = false
        }
        val zh = app.concat.editor.settings.LocalMobileLocale.current.code.startsWith("zh")
        AlertDialog(
            onDismissRequest = { confirmSpeechExit = false },
            title = { Text(if (zh) "配音还在生成" else "Voiceover in progress", style = ConcatType.dialogTitle) },
            text = { Text(if (zh) "现在退出会取消未完成的配音。" else "Leaving now cancels the unfinished voiceover.") },
            confirmButton = { TextButton(onClick = {
                confirmSpeechExit = false
                speech.cancel()
                model.close(onClosed)
            }) { Text(if (zh) "取消配音并退出" else "Cancel voiceover and leave") } },
            dismissButton = { TextButton(onClick = { confirmSpeechExit = false }) {
                Text(if (zh) "继续生成" else "Keep generating")
            } },
        )
    }
    var assistantX by rememberSaveable(path, session) { mutableStateOf(-1f) }
    var assistantY by rememberSaveable(path, session) { mutableStateOf(-1f) }
    val locale = LocalMobileLocale.current
    val assistant = (application.concat.api.engine as? AssistantAccess)?.assistant
    var poster by remember(path, session) { mutableStateOf<PosterSession?>(null) }
    var writingRequest by remember(path, session) { mutableStateOf<String?>(null) }
    fun openPoster(id: String?, entry: CopyEntry? = null) {
        model.pause()
        if (panel != Panel.Poster || poster?.clipId != id) {
            if (id == null) model.select(null)
            textSession++
            poster = PosterSession(id) { source ->
                model.pause()
                if (assistant != null) {
                    writingRequest = source
                    assistantOpen = true
                } else android.widget.Toast.makeText(application, "当前版本未连接智能助手", android.widget.Toast.LENGTH_SHORT).show()
            }
            panel = Panel.Poster
        }
        if (entry != null) poster?.let {
            it.browsing = false
            it.picker.group = ""
            it.picker.select(entry.text)
        }
        poster?.incoming = entry
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Warm local prerequisites only. Never bind a project, read credentials,
    // send a request or create an assistant session before an explicit tap.
    LaunchedEffect(assistant, ui.previewReady, ui.playing, ui.playPending, ui.busy, assistantOpen, locale) {
        if (assistant != null && ui.previewReady && !ui.playing && !ui.playPending && !ui.busy && !assistantOpen) {
            kotlinx.coroutines.delay(1200)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                AssistantWarmup.prepare(application, locale)
            }
        }
    }

    // Pause when the app is covered; save when it is no longer seen.
    DisposableEffect(lifecycle, model) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> model.pause()
                Lifecycle.Event.ON_STOP -> model.stopped()
                Lifecycle.Event.ON_START -> model.started()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    BackHandler {
        when {
            assistantOpen -> Unit // The in-window assistant handles its own guarded close.
            materialPickerMode != null -> materialPickerMode = null
            inlineEdit != null -> inlineEdit = null
            fullscreen -> fullscreen = false
            panel != null -> panel = null
            ui.selected != null -> model.select(null)
            menu != Menu.Root -> menu = Menu.Root
            else -> closeProject()
        }
    }

    val pickVisual = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        model.import(uris, audio = false)
    }
    val pickOverlay = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { uris ->
        model.importOverlay(uris)
    }
    val pickVisualFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        model.import(uris, audio = false)
    }
    val pickOverlayFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        model.importOverlay(uris)
    }
    val pickAudio = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        model.import(uris, audio = true)
    }
    var pendingReplacement by rememberSaveable(path, session) { mutableStateOf<android.net.Uri?>(null) }
    pendingReplacement?.let { uri ->
        AlertDialog(onDismissRequest = { pendingReplacement = null },
            title = { Text(if (materialPickerMode == "replaceAudio") "替换音频" else "替换画面", style = ConcatType.dialogTitle) },
            text = { Text("使用选中的文件替换当前片段？") },
            confirmButton = { TextButton(onClick = {
                pendingReplacement = null
                materialPickerMode = null
                model.replace(replaceTarget, uri)
            }) { Text("确认替换") } },
            dismissButton = { TextButton(onClick = { pendingReplacement = null }) { Text("重新选择") } })
    }
    val pickReplacement = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        pendingReplacement = uri
    }
    val pickCover = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        model.setCoverPicture(uri)
    }
    val pickReplacementSound = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pendingReplacement = uri
    }
    val replacementFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pendingReplacement = uri
    }
    fun addMedia() { materialPickerMode = "media" }

    val view = ui.view
    // Opened for captions on a project with nothing in it to caption (the
    // home's Auto captions): the video is asked for first, then the
    // captions open on it. Cancelling the pick still opens the captions.
    var askedForVideo by remember { mutableStateOf(startTool != "captions") }
    val pickForCaptions = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) model.import(listOf(uri), audio = false)
        panel = Panel.Captions
    }
    LaunchedEffect(view != null) {
        if (askedForVideo || view == null) return@LaunchedEffect
        askedForVideo = true
        if (view.clips.none { it.kind.hasSound }) {
            panel = null
            pickForCaptions.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
    }
    val coverImage = remember(ui.cover) { ui.cover?.asImageBitmap() }
    val selected = view?.clip(ui.selected)
    DisposableEffect(model, selected?.id, panel, catalogueShelf) {
        onDispose { model.cancelSlider() }
    }
    fun dismissTextDraft() {
        if (panel == Panel.TextEdit || panel == Panel.TextNew || panel == Panel.Poster) {
            panel = null
            model.previewText(null)
        }
    }
    val captionLane = selected?.let { view?.captionLane(it) }
    val captionLinked = captionLane != null && ui.captionsLinked(captionLane.id)
    val mainTrackId = view?.let { v -> v.tracks.getOrNull(mainTrackIndex(v))?.id }

    // A clip's panels go when the clip does.
    LaunchedEffect(selected?.id) {
        if (panel == Panel.Poster && selected?.id != poster?.clipId) panel = null
        if (panel == Panel.TextEdit && selected?.kind != ClipKind.Text) panel = null
        if (selected == null && panel in CLIP_PANELS) panel = null
        if (selected != null && panel == Panel.TextNew) panel = null
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
        val imeVisible = WindowInsets.isImeVisible
        val shape = editorShape()
        val browsing = panel == Panel.Poster && poster?.browsing == true
        Box(Modifier.fillMaxSize().then(if (assistantOpen || browsing) Modifier.clearAndSetSemantics {} else Modifier)) {
        EditorFrame(
            occupiedRows = view?.let { project ->
                remember(project.tracks, project.clips) {
                    val main = mainTrackIndex(project)
                    TimelineTrackVisibility.topFirst(project.tracks.map { it.id }, project.clips.map { it.trackId }.toSet(), main).size
                }
            } ?: 0,
            linkedBar = captionLane != null && !imeVisible,
            shape = shape,
            fullscreen = fullscreen,
            typing = imeVisible,
            panelOpen = panel != null,
            speechOpen = panel == Panel.Speech,
            posterOpen = panel == Panel.Poster,
            top = {
                TopBar(
                name = view?.name ?: "",
                resolution = view?.let { resolutionLabel(it) } ?: "",
                canExport = view != null && view.clips.isNotEmpty(),
                onClose = ::closeProject,
                onRename = { renaming = true },
                onExport = { exporting = true },
              )
            },
            // The preview, letterboxed on the page.
            preview = {
              BoxWithConstraints(
                Modifier.fillMaxSize().padding(vertical = 6.dp),
                contentAlignment = Alignment.Center,
              ) {
                if (view != null) {
                    val aspect = if (view.height > 0) view.width.toFloat() / view.height else 9f / 16f
                    val roomW = maxWidth - 24.dp
                    val roomH = maxHeight
                    val (w, h) = if (roomW / roomH > aspect) Pair(roomH * aspect, roomH) else Pair(roomW, roomW / aspect)
                    // Preview transforms stay in the native image coordinate system.
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Box(Modifier.size(w, h).background(Color.Black)) {
                            PreviewSurface(model, Modifier.fillMaxSize())
                            if (ui.previewSlower) SlowerPreviewNote(Modifier.align(Alignment.BottomCenter))
                            if (panel == Panel.Poster) {
                                val current = poster
                                Box(Modifier.fillMaxSize().pointerInput(current) {
                                    if (current?.clipId == null && current != null) {
                                        detectVerticalDragGestures { change, dy ->
                                            change.consume()
                                            current.offset = (current.offset + dy / size.height.toDouble()).coerceIn(-.4, .4)
                                        }
                                    }
                                })
                            } else PreviewOverlay(
                                view = view,
                                position = ui.position,
                                selected = if (inlineEdit != null) null else ui.selected,
                                mainTrackId = mainTrackId,
                                bounds = model.textPreviewBounds.collectAsStateWithLifecycle().value ?: ui.bounds,
                                onSelect = {
                                    model.select(it)
                                    if (it != null) menu = Menu.Root
                                },
                                onCommit = { id, p -> model.setTransform(id, p.scale, p.offsetX, p.offsetY, p.rotation) },
                                onEditText = {
                                    dismissTextDraft()
                                    model.pause()
                                    inlineEdit = it
                                },
                            )
                            inlineEdit?.let { id ->
                                view.clip(id)?.let { clip ->
                                    InlineTextEditor(clip, w, h, onDone = { content ->
                                        val style = clip.text
                                        model.saveText(TextDraft(
                                            clip.id, clip.start, content,
                                            style?.optDouble("fontSize", 0.07) ?: 0.07,
                                            style?.optString("color", "#ffffff") ?: "#ffffff",
                                            original = style,
                                        ))
                                        inlineEdit = null
                                    })
                                }
                            }
                        }
                    }
                }
                // What the editor has to say, for a moment, over the bottom of the preview.
                if (!assistantOpen && panel != Panel.Speech && ui.message == null) {
                    SpeechOverlay(speech, locale.code.startsWith("zh"),
                        Modifier.align(Alignment.BottomCenter).padding(bottom = Spacing.sm))
                }
                ui.message?.takeUnless { assistantOpen }?.let { message ->
                    LaunchedEffect(message) {
                        delay(3500)
                        model.dismissMessage()
                    }
                    Box(
                        Modifier.align(Alignment.BottomCenter).padding(horizontal = Spacing.xl, vertical = Spacing.sm)
                            .clip(RoundedCornerShape(Radii.lg)).background(ConcatColors.raised).clickable { model.dismissMessage() }
                            .padding(horizontal = Spacing.lg, vertical = 10.dp),
                    ) { Text(message, style = ConcatType.label, color = ConcatColors.fg, textAlign = TextAlign.Center) }
                }
              }
            },
            transport = {
              Column {
              CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
              Transport(
                position = ui.position,
                duration = view?.duration ?: 0.0,
                playing = ui.playing,
                pending = ui.playPending,
                failed = ui.previewFailed,
                canUndo = view?.canUndo == true && panel != Panel.Poster,
                canRedo = view?.canRedo == true && panel != Panel.Poster,
                keyframe = selected?.takeIf { it.placeable }?.let { clip ->
                    val at = ((ui.position - clip.start) / clip.duration.coerceAtLeast(1e-6)).coerceIn(0.0, 1.0)
                    clip.keyedAt(at, 0.5 / ((view?.fps ?: 30.0) * clip.duration.coerceAtLeast(1e-6)))
                },
                fullscreen = fullscreen,
                onPlay = { speech.stopAudition(); model.togglePlay() },
                onUndo = { dismissTextDraft(); model.undo() },
                onRedo = { dismissTextDraft(); model.redo() },
                onKeyframe = model::toggleKeyframe,
                onFullscreen = { fullscreen = !fullscreen },
              )
              }
            if (captionLane != null && !imeVisible) {
                val lane = captionLane
                val count = view!!.captionsOn(lane.id).count()
                Row(
                    Modifier.fillMaxWidth().height(42.dp)
                        .background(ConcatColors.panel)
                        .toggleable(value = captionLinked, enabled = !ui.busy && !assistantOpen, role = Role.Switch,
                            onValueChange = { model.setCaptionsLinked(lane.id, it) })
                        .padding(horizontal = Spacing.md),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(locale.text("bkcut.mobile.captionStyleLink"), color = ConcatColors.fg, fontSize = 13.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (captionLinked) locale.text("bkcut.mobile.captionPositionAll", count.toString())
                            else locale.text("bkcut.mobile.captionPositionSingle"),
                            color = ConcatColors.fgMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (panel == null) {
                        SubtitleRuleAction(view, lane.id, selected?.id, captionLinked, !ui.busy && !assistantOpen, model)
                    }
                    Switch(checked = captionLinked, onCheckedChange = null, enabled = !ui.busy && !assistantOpen)
                }
            }

              }
            },
            timeline = {
                    if (view != null) {
                        // Timeline drawing and hit testing share increasing time from left to right.
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Timeline(
                                view = view,
                                projectPath = path,
                                media = application.concat.media,
                                position = ui.position,
                                selected = ui.selected,
                                onScrub = model::scrubTo,
                                onCoast = model::coastTo,
                                transportActive = ui.playing || ui.playPending,
                                onSelect = {
                                    model.select(it)
                                    if (it != null) menu = Menu.Root
                                },
                                onMove = model::move,
                                onTrim = model::trim,
                                onAddMedia = ::addMedia,
                                onTransition = { next ->
                                    model.select(next)
                                    panel = Panel.Transitions
                                },
                                onMuteTrack = model::setTrackSoundMuted,
                                onCover = {
                                    model.select(null)
                                    panel = Panel.Cover
                                },
                                cover = coverImage,
                            )
                        }
                    }
            },
            panel = {
                // Clipped, so a panel sliding up never draws over the toolbar.
                Box(Modifier.fillMaxSize().clipToBounds()) {
                    PanelSlot(visible = panel != null, revision = ui.controlsRevision, modifier = Modifier.align(Alignment.BottomCenter)) {
                        Box(Modifier.fillMaxWidth()) {
                            val close = { panel = null }
                            when (shownPanel) {
                                Panel.Speed -> selected?.let { SpeedPanel(it, model::setSpeed, close) }
                                Panel.Volume -> selected?.let { VolumePanel(it, model::setVolume, model::toggleMute, close) }
                                Panel.Opacity -> selected?.let { OpacityPanel(it, model::setOpacity, close) }
                                Panel.Fade -> selected?.let { FadePanel(it, model::setFades, close) }
                                Panel.Crop -> selected?.let { CropPanel(it, { patch, commit -> model.setLook(R.string.clipInspector_crop, patch, commit) }, close) }
                                Panel.Mask -> selected?.let { MaskPanel(it, { patch, commit -> model.setLook(R.string.mask_title, patch, commit) }, close) }
                                Panel.Animation -> selected?.let { AnimationPanel(it, { patch, commit -> model.setLook(R.string.phoneClipLook_animation, patch, commit) }, close) }
                                Panel.Poster -> androidx.compose.runtime.key(textSession) {
                                    poster?.let { draft ->
                                        val clip = view?.clip(draft.clipId)
                                        if (draft.clipId == null || clip != null) {
                                            TextPanel(clip, ui.position, active = panel == Panel.Poster,
                                                editor = model, onClose = close, poster = draft)
                                        }
                                    }
                                }
                                Panel.TextNew, Panel.TextEdit -> androidx.compose.runtime.key(textSession) {
                                    val clip = selected?.takeIf { shownPanel == Panel.TextEdit && it.kind == ClipKind.Text }
                                    if (shownPanel == Panel.TextNew || clip != null) {
                                        TextPanel(clip, ui.position, active = panel != null, editor = model, onClose = close,
                                            captionsLinked = captionLinked)
                                    }
                                }
                                Panel.Effects -> PackagePanel(Shelf.Effects, catalogue, model, onMore = {
                                    catalogueAdjust = false
                                    catalogueShelf = Shelf.Effects
                                }, onClose = close)
                                Panel.Filters -> PackagePanel(Shelf.Filters, catalogue, model, onMore = {
                                    catalogueAdjust = false
                                    catalogueShelf = Shelf.Filters
                                }, onClose = close)
                                Panel.Transitions -> PackagePanel(Shelf.Transitions, catalogue, model, onMore = {
                                    catalogueAdjust = false
                                    catalogueShelf = Shelf.Transitions
                                }, onClose = close)
                                Panel.Aspect -> view?.let { v -> AspectPanel(v, { model.setAspect(it.width, it.height) }, close) }
                                Panel.Background -> BackgroundPanel(model::setBackground, close)
                                Panel.Cover -> CoverPanel(
                                    ui.cover,
                                    named = view?.cover != null,
                                    onFrame = model::setCoverFrame,
                                    onPicture = { pickCover.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                                    onReset = model::resetCover,
                                    onClose = close,
                                )
                                Panel.Stickers -> StickersPanel(ui.stickers, { card -> model.addSticker(card, stickerName(application, card)) }, close)
                                Panel.Captions -> CaptionsSheet(captions, model, preferClip = selected?.id, onDismiss = close)
                                Panel.Speech -> SpeechSheet(speech, model, onDismiss = close)
                                Panel.Voiceover -> VoiceoverSheet(voiceover, model, onDismiss = close)
                                null -> Unit
                            }
                        }
                    }
                }
            },
            tools = {
                    val tools = toolsFor(
                        selected = selected,
                        menu = menu,
                        mainTrackId = mainTrackId,
                        panel = panel,
                        locale = locale,
                        actions = ToolActions(
                            openPanel = open@{ tool ->
                                if (tool == Panel.Poster) {
                                    val clip = selected?.takeIf { it.kind == ClipKind.Text && !it.caption }
                                    if (clip != null && (ui.position < clip.start || ui.position >= clip.end)) model.scrubTo(clip.start)
                                    openPoster(clip?.id)
                                    return@open
                                }
                                if (tool == Panel.Speech && panel != Panel.Speech) {
                                    val clip = selected?.takeIf { it.kind == ClipKind.Text }
                                    val current = speech.ui.value
                                    if (clip != null && current.running && !current.previewing) {
                                        android.widget.Toast.makeText(application, "正在生成语音，请完成后再试", android.widget.Toast.LENGTH_SHORT).show()
                                        return@open
                                    }
                                    if (!current.running || current.previewing) {
                                        speech.stopAudition()
                                        speech.prepareText(clip, ui.view?.timelineId)
                                        if (clip != null) model.scrubTo(clip.start)
                                    }
                                }
                                panel = if (panel == tool) null else tool
                                if (panel == Panel.TextEdit || panel == Panel.TextNew) {
                                    textSession++ // Reopening during the exit animation starts a fresh draft.
                                    model.pause()
                                    if (panel == Panel.TextEdit && selected != null &&
                                        (ui.position < selected.start || ui.position >= selected.end)) {
                                        model.scrubTo(selected.start)
                                    }
                                }
                            },
                            setMenu = { menu = it },
                            deselect = {
                                model.select(null)
                                panel = null
                            },
                            addMedia = ::addMedia,
                            addOverlay = { materialPickerMode = "overlay" },
                            addAudio = { materialPickerMode = "audio" },
                            replace = { sound ->
                                model.pause()
                                replaceTarget = model.replacementTarget()
                                materialPickerMode = if (sound) "replaceAudio" else "replaceVisual"
                            },
                            reversing = ui.reversing,
                            view = view,
                            selectMain = { model.selectAtPlayhead(mainTrackId) },
                            splitShots = { clip ->
                                panel = null
                                model.pause()
                                shotTarget = clip
                            },
                            detachAudio = {
                                panel = null
                                model.detachAudio()
                            },
                            split = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                model.split()
                            },
                            catalogue = { shelf, adjust ->
                                catalogueAdjust = adjust
                                catalogueShelf = shelf
                            },
                            model = model,
                        ),
                    )
                    Toolbar(tools, selectionId = selected?.id, key = "${selected?.kind}-${selected != null}-$menu")
            },
        )
        }
        // The original editor remains mounted: no replacement page, no preview
        // surface teardown, and no loss of timeline selection when changing size.
        if (!assistantOpen && assistant != null && view != null && !imeVisible && panel != Panel.Speech && panel != Panel.Poster &&
            panel != Panel.TextEdit && panel != Panel.TextNew &&
            !exporting && !renaming && catalogueShelf == null && inlineEdit == null) {
            AssistantLauncher(
                viewportWidth = maxWidth,
                viewportHeight = maxHeight,
                defaultY = maxHeight * 0.32f,
                xFraction = assistantX,
                yFraction = assistantY,
                label = locale.text("agent.phoneOpen"),
                enabled = !ui.busy,
                onPosition = { x, y -> assistantX = x; assistantY = y },
                onOpen = {
                    model.pause()
                    model.dismissMessage()
                    assistantOpen = true
                },
            )
        }
        // Keep the editor and its preview mounted underneath the full-screen library.
        androidx.compose.animation.AnimatedVisibility(
            visible = browsing,
            enter = slideInVertically(androidx.compose.animation.core.tween(320)) { it },
            exit = slideOutVertically(androidx.compose.animation.core.tween(320)) { it },
        ) {
            poster?.let { draft ->
                androidx.compose.runtime.key(draft) {
                    Box(Modifier.fillMaxSize().background(ConcatColors.panel)
                        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
                        .then(if (assistantOpen) Modifier.clearAndSetSemantics {} else Modifier)) {
                        CopyPicker(model, draft.picker, onUse = { entry ->
                            draft.incoming = entry
                            draft.browsing = false
                        }, onAI = draft.onAI, enabled = browsing && !assistantOpen,
                            onBack = {
                                if (draft.clipId == null && draft.origin == null) panel = null
                                else draft.browsing = false
                            })
                    }
                }
            }
        }
        if (assistant != null && view != null) {
            AssistantPanel(assistant, path, view.media, locale, visible = assistantOpen,
                editor = model, onNativeEdit = model::refreshFromAssistant,
                posterRequest = writingRequest, onRequestRead = { writingRequest = null },
                onPoster = { entry ->
                    assistantOpen = false
                    inlineEdit = null
                    openPoster(poster?.clipId.takeIf { panel == Panel.Poster }, entry)
                },
                onExitBlocked = { assistantExitBlocked = it },
                onOpenRequired = { model.pause(); assistantOpen = true },
                onClosed = { assistantOpen = false })
        }
        materialPickerMode?.let { mode ->
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { materialPickerMode = null })
            Box(Modifier.align(Alignment.BottomCenter)) {
                if (mode == "replaceAudio") {
                    val library = application.concat.bgmLibrary
                    val tracks by library.tracks.collectAsStateWithLifecycle()
                    app.concat.editor.ui.quickcut.BgmLibrarySheet(
                        tracks = tracks, activePath = null, replacing = true,
                        onSelect = { chosen ->
                            materialPickerMode = null
                            if (chosen != null) model.replace(replaceTarget, local = chosen)
                        },
                        onImportAudio = { pickReplacementSound.launch(arrayOf("audio/*")) },
                        onSaveExtractedToLibrary = { file, title ->
                            application.concat.scope.launch { library.importFile(java.io.File(file), title, "素材库音频") }
                        },
                        onTogglePin = library::togglePin, onToggleFavorite = library::toggleFavorite,
                        onMoveUp = library::moveUp, onMoveDown = library::moveDown,
                        onCycleVolume = library::cycleVolume, onToggleFade = library::toggleFadeOut,
                        onDelete = library::deleteTrack, onClose = { materialPickerMode = null },
                    )
                } else MaterialPickerPanel(
                    replacing = mode == "replaceVisual",
                    audioOnlyDefault = mode == "audio",
                    onPickGallery = {
                        when (mode) {
                            "replaceVisual" -> pickReplacement.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            "overlay" -> pickOverlay.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            "audio" -> pickAudio.launch(arrayOf("audio/*"))
                            else -> pickVisual.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                        }
                    },
                    onPickFiles = {
                        if (mode == "replaceVisual") replacementFile.launch(arrayOf("video/*", "image/*"))
                        else if (mode == "audio") pickAudio.launch(arrayOf("audio/*"))
                        else if (mode == "overlay") pickOverlayFiles.launch(arrayOf("video/*", "image/*"))
                        else pickVisualFiles.launch(arrayOf("video/*", "image/*"))
                    },
                    onConfirmFiles = { paths ->
                        if (mode == "replaceVisual") model.replace(replaceTarget, local = paths.single())
                        else model.importLocalFiles(paths, audio = mode == "audio", overlay = mode == "overlay")
                    },
                    onClose = { materialPickerMode = null },
                )
            }
        }
    }

    catalogueShelf?.let { shelf ->
        androidx.compose.runtime.key(ui.controlsRevision) {
            CatalogueSheet(shelf, catalogue, model, catalogueAdjust, onDismiss = { catalogueShelf = null })
        }
    }
    if (exporting) ExportSheet(model, onDismiss = { exporting = false })
    if (renaming && view != null) {
        RenameDialog(view.name, onDismiss = { renaming = false }) {
            model.rename(it)
            renaming = false
        }
    }
}

/** How the editor's parts sit in the window. */
private enum class EditorShape {
    /** Upright: the preview over the timeline, a panel over the timeline. */
    Stacked,

    /** A phone on its side: too short to stack, so the preview is beside the timeline. */
    Beside,

    /** A tablet on its side: the timeline the whole width, a panel beside the preview. */
    Desk,
}

/** By the window, not by the room left in it, so the keyboard coming up does not turn the editor. */
@Composable
private fun editorShape(): EditorShape {
    val window = LocalConfiguration.current
    return when {
        window.screenWidthDp <= window.screenHeightDp || window.screenWidthDp < Dimens.WIDE_FROM -> EditorShape.Stacked
        window.screenHeightDp < Dimens.TALL_FROM -> EditorShape.Beside
        else -> EditorShape.Desk
    }
}

/**
 * The editor's six parts, placed for the window's shape. One layout that
 * places the same parts elsewhere, so that turning the device keeps what
 * each was doing: words half typed, a take being recorded, the timeline's
 * scroll and zoom.
 */
@Composable
private fun EditorFrame(
    occupiedRows: Int,
    linkedBar: Boolean,
    shape: EditorShape,
    fullscreen: Boolean,
    typing: Boolean,
    panelOpen: Boolean,
    speechOpen: Boolean,
    posterOpen: Boolean,
    top: @Composable () -> Unit,
    preview: @Composable () -> Unit,
    transport: @Composable () -> Unit,
    timeline: @Composable () -> Unit,
    panel: @Composable () -> Unit,
    tools: @Composable () -> Unit,
) {
    Layout(contents = listOf(top, preview, transport, timeline, panel, tools), modifier = Modifier.fillMaxSize()) { parts, room ->
        val width = room.maxWidth
        val height = room.maxHeight
        // On its side a phone has no height to spare for the bar once the
        // picture has the screen, or the keyboard has half of it.
        val bar = if (shape == EditorShape.Beside && (fullscreen || typing)) 0 else Dimens.topBar.roundToPx()
        val controls = (Dimens.transport + if (linkedBar) 42.dp else 0.dp).roundToPx()
        val toolbar = if (fullscreen || typing) 0 else Dimens.toolbar.roundToPx()
        val none = IntRect.Zero
        val areas: List<IntRect> = when {
            fullscreen -> {
                val under = (height - controls).coerceAtLeast(bar)
                listOf(IntRect(0, 0, width, bar), IntRect(0, bar, width, under), IntRect(0, under, width, height), none, none, none)
            }
            posterOpen && shape != EditorShape.Beside -> {
                val topHeight = if (typing || height < 510.dp.roundToPx()) 0 else bar
                val panelTop = if (typing) 0 else (height * 0.48f).toInt()
                val under = (panelTop - controls).coerceAtLeast(topHeight)
                listOf(IntRect(0, 0, width, topHeight), IntRect(0, topHeight, width, under),
                    IntRect(0, under, width, panelTop), none, IntRect(0, panelTop, width, height), none)
            }
            speechOpen && shape != EditorShape.Desk && shape != EditorShape.Beside -> {
                // Give the voice grid the toolbar and most of the preview's space.
                val previewHeight = (height - bar - controls - 564.dp.roundToPx())
                    .coerceIn(0, (height * 0.24f).toInt())
                val topHeight = if (typing || height < 510.dp.roundToPx()) 0 else bar
                val under = topHeight + if (typing) 0 else previewHeight
                val panelTop = if (typing) 0 else (under + controls).coerceAtMost(height)
                listOf(IntRect(0, 0, width, topHeight), IntRect(0, topHeight, width, under),
                    IntRect(0, under, width, panelTop), none, IntRect(0, panelTop, width, height), none)
            }
            (speechOpen || posterOpen) && shape == EditorShape.Beside -> {
                // Give the speech panel the full right side on short landscape phones.
                val split = (width * Dimens.BESIDE_SHARE).toInt()
                val under = (height - controls).coerceAtLeast(0)
                listOf(none, IntRect(0, 0, split, under), IntRect(0, under, split, height),
                    none, IntRect(split, 0, width, height), none)
            }
            shape == EditorShape.Beside -> {
                val split = (width * Dimens.BESIDE_SHARE).toInt()
                val under = (height - controls).coerceAtLeast(bar)
                val foot = (height - toolbar).coerceAtLeast(bar)
                val work = IntRect(split, bar, width, foot)
                listOf(IntRect(0, 0, width, bar), IntRect(0, bar, split, under), IntRect(0, under, split, height), work, work, IntRect(split, foot, width, height))
            }
            else -> {
                val desk = shape == EditorShape.Desk
                val normal = (height * (if (desk) Dimens.DESK_PREVIEW_SHARE else Dimens.PREVIEW_SHARE)).toInt()
                // On short screens reclaim space from the preview before
                // scrolling any tracks out of reach. Keep the preview usable.
                val needed = (Dimens.ruler + 16.dp + 48.dp + 34.dp * (occupiedRows - 1).coerceAtLeast(0)).roundToPx()
                val budget = height - bar - toolbar - controls - needed
                val under = bar + if (typing) normal else budget.coerceIn((height * 0.27f).toInt(), normal)
                val foot = (height - toolbar).coerceAtLeast(under + controls)
                val work = IntRect(0, under + controls, width, foot)
                val side = if (desk && panelOpen) width - Dimens.sidePanel.roundToPx() else width
                listOf(
                    IntRect(0, 0, width, bar),
                    IntRect(0, bar, side, under),
                    IntRect(0, under, side, under + controls),
                    work,
                    // Typing in a panel, it has the height the keyboard left.
                    if (desk) IntRect(width - Dimens.sidePanel.roundToPx(), bar, width, if (typing) foot else under + controls) else work,
                    IntRect(0, foot, width, height),
                )
            }
        }
        val placed = parts.zip(areas).map { (part, area) ->
            // A part with no room is left out, and so neither drawn nor touched.
            val shown = if (area.width > 0 && area.height > 0) part else emptyList()
            area to shown.map { it.measure(Constraints.fixed(area.width, area.height)) }
        }
        layout(width, height) {
            for ((area, part) in placed) part.forEach { it.placeRelative(area.left, area.top) }
        }
    }
}

/** Where a tool's panel slides up from the toolbar, and back down. */
@Composable
private fun PanelSlot(visible: Boolean, revision: Long, modifier: Modifier, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(Motion.tweenMedium()) { it } + fadeIn(Motion.tweenShort()),
        exit = slideOutVertically(Motion.tweenShort()) { it } + fadeOut(Motion.tweenShort()),
    ) { androidx.compose.runtime.key(revision) { content() } }
}

private fun resolutionLabel(view: ProjectView): String = when (minOf(view.width, view.height)) {
    in 2000..Int.MAX_VALUE -> "4K"
    in 1300..1999 -> "2K"
    in 1000..1299 -> "1080P"
    in 700..999 -> "720P"
    else -> "${minOf(view.width, view.height)}P"
}

@Composable
private fun TopBar(
    name: String,
    resolution: String,
    canExport: Boolean,
    onClose: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(Dimens.topBar).padding(horizontal = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(ConcatIcons.Close, app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.saveAndClose"), onClose)
        Box(Modifier.weight(1f).fillMaxHeight().clickable(onClickLabel = app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.rename"), onClick = onRename), contentAlignment = Alignment.Center) {
            Text(name, style = ConcatType.heading, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = Spacing.sm))
        }
        if (resolution.isNotEmpty()) {
            Box(
                Modifier.height(28.dp).clip(RoundedCornerShape(Radii.sm)).border(1.dp, ConcatColors.lineStrong, RoundedCornerShape(Radii.sm))
                    .clickable(onClickLabel = app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.exportSettings"), onClick = onExport).padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(resolution, style = ConcatType.badge.copy(fontSize = 11.sp), color = ConcatColors.fg)
                    ConcatIcon(ConcatIcons.ChevronDown, tint = ConcatColors.fgMuted, size = 14.dp)
                }
            }
        }
        Spacer(Modifier.width(Spacing.sm))
        AccentButton(app.concat.editor.settings.LocalMobileLocale.current.text("common.export"), onExport, enabled = canExport, height = 32.dp, modifier = Modifier.padding(end = Spacing.xs))
    }
}

@Composable
private fun Transport(
    position: Double,
    duration: Double,
    playing: Boolean,
    pending: Boolean,
    failed: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    keyframe: Boolean?,
    fullscreen: Boolean,
    onPlay: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onKeyframe: () -> Unit,
    onFullscreen: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(Dimens.transport).padding(horizontal = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = ConcatColors.fg)) { append(shortTimecode(position)) }
                withStyle(SpanStyle(color = ConcatColors.fgDim)) { append(" / " + shortTimecode(duration)) }
            },
            style = ConcatType.timecode,
            modifier = Modifier.weight(1f),
        )
        if (pending) {
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator(
                    Modifier.size(20.dp), color = ConcatColors.accent, strokeWidth = 2.dp)
            }
        } else IconAction(if (playing) ConcatIcons.Pause else ConcatIcons.Play, if (playing) app.concat.editor.settings.LocalMobileLocale.current.text("previewPane.pause") else app.concat.editor.settings.LocalMobileLocale.current.text("previewPane.play"), onPlay, enabled = duration > 0 && !failed, size = 24.dp, box = 44.dp)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            if (keyframe != null) {
                IconAction(
                    if (keyframe) ConcatIcons.KeyframeFilled else ConcatIcons.Keyframe,
                    app.concat.editor.settings.LocalMobileLocale.current.text("common.keyframes"),
                    onKeyframe,
                    tint = if (keyframe) ConcatColors.accent else ConcatColors.fg,
                    size = 18.dp,
                    box = 36.dp,
                )
            }
            IconAction(ConcatIcons.Undo, app.concat.editor.settings.LocalMobileLocale.current.text("phone.undo"), onUndo, enabled = canUndo, size = 20.dp, box = 36.dp)
            IconAction(ConcatIcons.Redo, app.concat.editor.settings.LocalMobileLocale.current.text("phone.redo"), onRedo, enabled = canRedo, size = 20.dp, box = 36.dp)
            IconAction(ConcatIcons.Maximize, if (fullscreen) app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.leaveFullScreen") else app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.fullScreen"), onFullscreen, size = 18.dp, box = 36.dp,
                tint = if (fullscreen) ConcatColors.accent else ConcatColors.fg)
        }
    }
}

@Composable
private fun Toolbar(tools: List<Tool>, selectionId: String?, key: String) {
    Box(Modifier.fillMaxWidth().height(Dimens.toolbar).background(ConcatColors.launchPanel)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(ConcatColors.line))
        // Keyed by what is selected, not by the tools' states, so a tool
        // lighting up does not swap the row (and lose its scroll).
        Crossfade(targetState = key, animationSpec = Motion.tweenShort(), label = "toolbar") { _ ->
            val back = tools.firstOrNull()?.takeIf { it.label.isEmpty() }
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                if (back != null) {
                    val label = app.concat.editor.settings.LocalMobileLocale.current.text("phone.back")
                    Box(
                        Modifier.width(44.dp).fillMaxHeight().clip(RoundedCornerShape(Radii.md))
                            .clickable(onClickLabel = label, onClick = back.onClick),
                        contentAlignment = Alignment.Center,
                    ) {
                        val icon = if (LocalLayoutDirection.current == LayoutDirection.Rtl) ConcatIcons.ChevronRight else back.icon
                        ConcatIcon(icon, size = 22.dp, label = label)
                    }
                    Box(Modifier.width(1.dp).height(32.dp).background(ConcatColors.lineStrong))
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                    val items = if (back == null) tools else tools.drop(1)
                    val replace = items.firstOrNull { it.replacement }
                    val columns = clipToolColumns(maxWidth.value).coerceAtMost(items.size)
                    val cell = if (replace != null) maxWidth / columns else null
                    // Keep shot detection directly after volume when six buttons fit.
                    val shown = if (replace != null) placeReplacement(items, replace, columns,
                        items.indexOfFirst { it.shots }) else items
                    val scroll = androidx.compose.runtime.key(selectionId, columns) { rememberScrollState() }
                    Row(
                        Modifier.fillMaxSize().horizontalScroll(scroll)
                            .padding(horizontal = if (cell == null) Spacing.xs else 0.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (tool in shown) {
                            val label = when (tool.label) {
                                "Edit" -> app.concat.editor.settings.LocalMobileLocale.current.text("phone.edit")
                                "Audio" -> app.concat.editor.settings.LocalMobileLocale.current.text("common.audio")
                                "Text" -> app.concat.editor.settings.LocalMobileLocale.current.text("common.text")
                                "Stickers" -> app.concat.editor.settings.LocalMobileLocale.current.text("mediaPane.stickers")
                                "Effects" -> app.concat.editor.settings.LocalMobileLocale.current.text("common.effects")
                                "Filters" -> app.concat.editor.settings.LocalMobileLocale.current.text("mediaPane.filters")
                                "Captions" -> app.concat.editor.settings.LocalMobileLocale.current.text("phone.captions")
                                "Transitions" -> app.concat.editor.settings.LocalMobileLocale.current.text("mediaPane.transitions")
                                "Background" -> app.concat.editor.settings.LocalMobileLocale.current.text("configPane.background")
                                "Adjust" -> app.concat.editor.settings.LocalMobileLocale.current.text("common.adjust")
                                "Media" -> app.concat.editor.settings.LocalMobileLocale.current.text("common.media")
                                "Voiceover" -> app.concat.editor.settings.LocalMobileLocale.current.text("phone.voiceover")
                                "Text to speech" -> app.concat.editor.settings.LocalMobileLocale.current.text("speech.textToSpeech")
                                "Auto captions" -> app.concat.editor.settings.LocalMobileLocale.current.text("mediaPane.autoCaptions")
                                "Split" -> app.concat.editor.settings.LocalMobileLocale.current.text("phone.split")
                                "Speed" -> app.concat.editor.settings.LocalMobileLocale.current.text("common.speed")
                                "Volume" -> app.concat.editor.settings.LocalMobileLocale.current.text("clipInspector.volumeLevel")
                                "Delete" -> app.concat.editor.settings.LocalMobileLocale.current.text("common.delete")
                                "Duplicate" -> app.concat.editor.settings.LocalMobileLocale.current.text("phone.duplicate")
                                "Opacity" -> app.concat.editor.settings.LocalMobileLocale.current.text("common.opacity")
                                "Animation" -> app.concat.editor.settings.LocalMobileLocale.current.text("motion.animate")
                                "Crop" -> app.concat.editor.settings.LocalMobileLocale.current.text("clipInspector.crop")
                                "Mask" -> app.concat.editor.settings.LocalMobileLocale.current.text("mask.title")
                                "Reverse" -> app.concat.editor.settings.LocalMobileLocale.current.text("common.reverse")
                                "Replace" -> app.concat.editor.settings.LocalMobileLocale.current.text("export.replace")
                                "Overlay" -> app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.overlay")
                                "Aspect" -> app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.aspectRatio")
                                "Sounds" -> app.concat.editor.settings.LocalMobileLocale.current.text("sounds.sounds")
                                "Add text" -> app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.addText")
                                "Change" -> app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.change")
                                "Fade" -> app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.fade")
                                "Flip" -> app.concat.editor.settings.LocalMobileLocale.current.text("clipInspector.flipHorizontal")
                                "Freeze" -> app.concat.editor.settings.LocalMobileLocale.current.text("timelinePane.freeze")
                                "Unmute" -> app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.unmute")
                                "Mute" -> app.concat.editor.settings.LocalMobileLocale.current.text("studio.mute")
                                "Reset" -> app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.reset")
                                "Transition" -> app.concat.editor.settings.LocalMobileLocale.current.text("mediaPane.transitions")
                                else -> tool.label
                            }
                            ToolButton(tool.icon, label, tool.onClick,
                                modifier = if (cell == null || tool.shots) Modifier else Modifier.width(cell),
                                active = tool.active, enabled = tool.enabled)
                        }
                    }
                }
            }
        }
    }
}

private class ToolActions(
    val openPanel: (Panel) -> Unit,
    val setMenu: (Menu) -> Unit,
    val deselect: () -> Unit,
    val addMedia: () -> Unit,
    val addOverlay: () -> Unit,
    val addAudio: () -> Unit,
    /** A file picked to stand in for the selected clip's: a sound file when true. */
    val replace: (Boolean) -> Unit,
    /** The clip a reverse is being written for, and how far it is. */
    val reversing: Pair<String, Float>?,
    /** The project as it stands: which files are a template's slots. */
    val view: ProjectView?,
    val selectMain: () -> Unit,
    val split: () -> Unit,
    val detachAudio: () -> Unit,
    val splitShots: (Clip) -> Unit,
    val catalogue: (Shelf, Boolean) -> Unit,
    val model: EditorViewModel,
)

/** The toolbar for what is selected (or the menu open when nothing is): only what the engine does. */
@Composable
private fun toolsFor(selected: Clip?, menu: Menu, mainTrackId: String?, panel: Panel?, locale: app.concat.editor.settings.MobileLocale, actions: ToolActions): List<Tool> {
    val a = actions
    val m = a.model
    fun open(which: Panel) = { a.openPanel(which) }
    if (selected == null) {
        return when (menu) {
            Menu.Root -> listOf(
                Tool(ConcatIcons.Razor, stringResource(R.string.titleBar_edit), onClick = a.selectMain),
                Tool(ConcatIcons.Music, stringResource(R.string.common_audio)) { a.setMenu(Menu.Audio) },
                Tool(ConcatIcons.TextMark, stringResource(R.string.common_text)) { a.setMenu(Menu.Text) },
                Tool(ConcatIcons.Sticker, stringResource(R.string.mediaPane_stickers), active = panel == Panel.Stickers, onClick = open(Panel.Stickers)),
                Tool(ConcatIcons.Image, stringResource(R.string.phoneEditor_overlay), onClick = a.addOverlay),
                Tool(ConcatIcons.Sparkle, stringResource(R.string.common_effects), active = panel == Panel.Effects) {
                    a.selectMain()
                    a.openPanel(Panel.Effects)
                },
                Tool(ConcatIcons.Filter, stringResource(R.string.mediaPane_filters), active = panel == Panel.Filters) {
                    a.selectMain()
                    a.openPanel(Panel.Filters)
                },
                Tool(ConcatIcons.Rows, stringResource(R.string.captions_captions), active = panel == Panel.Captions, onClick = open(Panel.Captions)),
                Tool(ConcatIcons.Transition, stringResource(R.string.mediaPane_transitions), active = panel == Panel.Transitions, onClick = open(Panel.Transitions)),
                Tool(ConcatIcons.Fit, stringResource(R.string.phoneEditor_aspect), active = panel == Panel.Aspect, onClick = open(Panel.Aspect)),
                Tool(ConcatIcons.Slot, stringResource(R.string.clipInspector_background), active = panel == Panel.Background, onClick = open(Panel.Background)),
                Tool(ConcatIcons.Sliders, stringResource(R.string.common_adjust)) {
                    a.selectMain()
                    a.catalogue(Shelf.Effects, true)
                },
                Tool(ConcatIcons.Import, stringResource(R.string.common_media), onClick = a.addMedia),
            )
            Menu.Audio -> listOf(
                Tool(ConcatIcons.ChevronLeft, "") { a.setMenu(Menu.Root) },
                Tool(ConcatIcons.Import, stringResource(R.string.sounds_sounds), onClick = a.addAudio),
                Tool(ConcatIcons.Mic, stringResource(R.string.voiceover_title), active = panel == Panel.Voiceover, onClick = open(Panel.Voiceover)),
                Tool(ConcatIcons.Waveform, stringResource(R.string.speech_textToSpeech), active = panel == Panel.Speech, onClick = open(Panel.Speech)),
                Tool(ConcatIcons.Rows, stringResource(R.string.captions_captions), active = panel == Panel.Captions, onClick = open(Panel.Captions)),
            )
            Menu.Text -> listOf(
                Tool(ConcatIcons.ChevronLeft, "") { a.setMenu(Menu.Root) },
                Tool(ConcatIcons.Plus, stringResource(R.string.phonePanels_addText), active = panel == Panel.TextNew, onClick = open(Panel.TextNew)),
                Tool(ConcatIcons.Rows, stringResource(R.string.mediaPane_autoCaptions), active = panel == Panel.Captions, onClick = open(Panel.Captions)),
                Tool(ConcatIcons.Waveform, stringResource(R.string.speech_textToSpeech), active = panel == Panel.Speech, onClick = open(Panel.Speech)),
                Tool(ConcatIcons.Frame, "大字报", active = panel == Panel.Poster, onClick = open(Panel.Poster)),
            )
        }
    }
    val back = Tool(ConcatIcons.ChevronLeft, "", onClick = a.deselect)
    if (selected.kind == ClipKind.Transition) {
        return listOf(
            back,
            Tool(ConcatIcons.Transition, stringResource(R.string.phoneEditor_change), active = panel == Panel.Transitions, onClick = open(Panel.Transitions)),
            Tool(ConcatIcons.Sliders, stringResource(R.string.common_adjust)) { a.catalogue(Shelf.Transitions, true) },
            Tool(ConcatIcons.Copy, stringResource(R.string.studio_duplicate), onClick = m::duplicate),
            Tool(ConcatIcons.Trash, stringResource(R.string.common_delete), onClick = m::delete),
        )
    }
    val picture = selected.kind == ClipKind.Video || selected.kind == ClipKind.Image
    val sound = selected.kind == ClipKind.Video || selected.kind == ClipKind.Audio
    val moved = selected.scale != 1.0 || selected.offsetX != 0.0 || selected.offsetY != 0.0 || selected.rotation != 0.0
    return buildList {
        add(back)
        if (selected.kind == ClipKind.Text) {
            add(Tool(ConcatIcons.TextMark, stringResource(if (selected.caption) R.string.titleBar_edit else R.string.common_text),
                active = panel == Panel.TextEdit, onClick = open(Panel.TextEdit)))
            if (!selected.caption) add(Tool(ConcatIcons.Frame, "大字报", active = panel == Panel.Poster, onClick = open(Panel.Poster)))
            add(Tool(ConcatIcons.Waveform, stringResource(R.string.speech_textToSpeech),
                active = panel == Panel.Speech, onClick = open(Panel.Speech)))
        }
        add(Tool(ConcatIcons.Split, stringResource(R.string.phoneEditor_split), onClick = a.split))
        if (selected.kind == ClipKind.Video) add(Tool(ConcatIcons.Waveform, "音频分离", onClick = a.detachAudio))
        if (selected.kind != ClipKind.Text) add(Tool(ConcatIcons.SpeedConstant, stringResource(R.string.common_speed), active = panel == Panel.Speed, onClick = open(Panel.Speed)))
        if (sound) add(Tool(ConcatIcons.Volume, stringResource(R.string.phoneCommon_volume), active = panel == Panel.Volume, onClick = open(Panel.Volume)))
        if (selected.kind == ClipKind.Video) add(Tool(ConcatIcons.Dopesheet, "按镜头分割", shots = true) { a.splitShots(selected) })
        if (sound) add(Tool(ConcatIcons.Curves, stringResource(R.string.motion_fade), active = panel == Panel.Fade, onClick = open(Panel.Fade)))
        add(Tool(ConcatIcons.Trash, stringResource(R.string.common_delete), onClick = m::delete))
        add(Tool(ConcatIcons.Copy, stringResource(R.string.studio_duplicate), onClick = m::duplicate))
        add(Tool(ConcatIcons.Sparkle, stringResource(R.string.common_effects), active = panel == Panel.Effects, onClick = open(Panel.Effects)))
        if (selected.kind != ClipKind.Audio) add(Tool(ConcatIcons.Filter, stringResource(R.string.mediaPane_filters), active = panel == Panel.Filters, onClick = open(Panel.Filters)))
        add(Tool(ConcatIcons.Sliders, stringResource(R.string.common_adjust)) { a.catalogue(Shelf.Effects, true) })
        if (selected.kind != ClipKind.Audio) add(Tool(ConcatIcons.Eye, stringResource(R.string.common_opacity), active = panel == Panel.Opacity, onClick = open(Panel.Opacity)))
        if (picture) add(Tool(ConcatIcons.FlipH, stringResource(R.string.motion_flip), active = selected.flipH, onClick = m::flip))
        if (selected.placeable) add(Tool(ConcatIcons.Wand, stringResource(R.string.phoneClipLook_animation), active = panel == Panel.Animation, onClick = open(Panel.Animation)))
        if (picture) add(Tool(ConcatIcons.Frame, stringResource(R.string.clipInspector_crop), active = panel == Panel.Crop, onClick = open(Panel.Crop)))
        if (picture) add(Tool(ConcatIcons.MaskCircle, stringResource(R.string.mask_title), active = panel == Panel.Mask, onClick = open(Panel.Mask)))
        if (picture) add(Tool(ConcatIcons.Pause, stringResource(R.string.timelinePane_freeze), onClick = m::freeze))
        if (selected.kind == ClipKind.Video || selected.kind == ClipKind.Audio) {
            val running = a.reversing
            when {
                running?.first == selected.id ->
                    add(Tool(ConcatIcons.Reverse, locale.text("bkcut.mobile.reversingProgress", (running.second * 100).toInt().toString()), active = true, onClick = m::cancelReverse))
                else -> add(Tool(ConcatIcons.Reverse, "Reverse", enabled = running == null, onClick = m::reverse))
            }
        }
        if (picture || selected.kind == ClipKind.Audio) add(Tool(ConcatIcons.Import, stringResource(R.string.export_replace), replacement = true) { a.replace(selected.kind == ClipKind.Audio) })
        // A file the template asks a person for, when this project is saved as one.
        if (picture || selected.kind == ClipKind.Audio) {
            val slot = a.view?.media?.firstOrNull { it.id == selected.mediaId }?.placeholder == true
            add(Tool(ConcatIcons.Slot, stringResource(R.string.phoneTemplates_slot), active = slot, onClick = m::toggleSlot))
        }
        if (selected.kind == ClipKind.Video) add(Tool(if (selected.muted) ConcatIcons.VolumeOff else ConcatIcons.Volume, stringResource(if (selected.muted) R.string.phoneEditor_unmute else R.string.studio_mute), onClick = m::toggleMute))
        if (selected.placeable) add(Tool(ConcatIcons.Reset, stringResource(R.string.phoneCommon_reset), enabled = moved, onClick = m::resetTransform))
        if (selected.kind.hasSound) add(Tool(ConcatIcons.Rows, stringResource(R.string.captions_captions), active = panel == Panel.Captions, onClick = open(Panel.Captions)))
        if (picture && selected.trackId == mainTrackId) add(Tool(ConcatIcons.Transition, stringResource(R.string.clipInspector_transition), active = panel == Panel.Transitions, onClick = open(Panel.Transitions)))
    }
}

/** A title's words edited where they sit: the keyboard up, the words over a dimmed frame. */
@Composable
private fun InlineTextEditor(clip: Clip, frameWidth: Dp, frameHeight: Dp, onDone: (String) -> Unit) {
    var content by remember(clip.id) { mutableStateOf(clip.text?.optString("content") ?: clip.name) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(clip.id) { focus.requestFocus() }
    val colour = colourOf(clip.text?.optString("color", "#ffffff") ?: "#ffffff")
    val responsive = clip.text?.optString("captionLayout").orEmpty() in listOf("bottom", "middle", "top")
    val unit = if (responsive) minOf(frameWidth.value, frameHeight.value) else frameHeight.value
    val size = ((clip.text?.optDouble("fontSize", 0.07) ?: 0.07) * unit * clip.scale).coerceIn(14.0, 40.0)
    val safeWidth = if (!responsive) 1f else if (frameWidth > frameHeight) 0.75f else 0.84f
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f))
            .clickable(remember { MutableInteractionSource() }, indication = null) { onDone(content) },
    ) {
        BasicTextField(
            value = content,
            onValueChange = { content = it },
            textStyle = ConcatType.title.copy(color = colour, fontSize = size.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center),
            cursorBrush = SolidColor(ConcatColors.accent),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            // Where the title sits on the frame, upright, so the words are edited in place.
            modifier = Modifier.align(Alignment.Center)
                .offset(x = frameWidth * clip.offsetX.toFloat(), y = frameHeight * clip.offsetY.toFloat())
                .fillMaxWidth(safeWidth).padding(horizontal = Spacing.lg).focusRequester(focus),
        )
        Box(
            Modifier.align(Alignment.TopEnd).padding(Spacing.sm).size(34.dp).clip(CircleShape).background(ConcatColors.accent)
                .clickable(onClickLabel = app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.done")) { onDone(content) },
            contentAlignment = Alignment.Center,
        ) { ConcatIcon(ConcatIcons.Check, tint = ConcatColors.onAccent, size = 20.dp, label = app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.done")) }
    }
}

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ConcatColors.launchRaised,
        title = { Text(app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.renameProject"), style = ConcatType.title) },
        text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onRename(name) }, enabled = name.isNotBlank()) { Text(app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.rename")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(app.concat.editor.settings.LocalMobileLocale.current.text("common.cancel")) } },
    )
}

/**
 * Said over the preview once it draws the slower way: this phone's graphics
 * failed under it, so playback may stutter. Exports are not affected.
 */
@Composable
private fun SlowerPreviewNote(modifier: Modifier) {
    Text(
        app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.slowPreviewHelp"),
        modifier = modifier
            .padding(6.dp)
            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        style = ConcatType.caption,
        color = ConcatColors.fgMuted,
    )
}

/** The engine's picture: a SurfaceView it draws on, attached and detached with the surface's life. */
@Composable
private fun PreviewSurface(model: EditorViewModel, modifier: Modifier) {
    // Before Android 12 a SurfaceView makes its hole in the window by
    // clearing the whole clip it is drawn under, and Compose does not clip a
    // view to its own bounds: the hole took in the top bar, which then took
    // taps while showing nothing (#924). Clipped, the hole is the preview's.
    AndroidExternalSurface(modifier = modifier.clipToBounds()) {
        onSurface { surface, width, height ->
            model.surfaceChanged(surface, width, height)
            surface.onChanged { w, h -> model.surfaceChanged(this, w, h) }
            surface.onDestroyed { model.surfaceDestroyed() }
        }
    }
}

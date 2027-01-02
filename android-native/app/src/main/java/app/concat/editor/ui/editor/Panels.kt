// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import androidx.compose.foundation.background
import app.concat.editor.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.api.AppliedEffect
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipKind
import app.concat.editor.api.PackageInfo
import app.concat.editor.settings.catalogueName
import app.concat.editor.settings.catalogueParameterLabel
import app.concat.editor.api.ProjectView
import app.concat.editor.quickcut.TextFace
import app.concat.editor.quickcut.TextLayoutFormatter
import app.concat.editor.quickcut.TextWrapMode
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.components.PanelLabel
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.components.ValueSlider
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject

/*
 * The tools' sub-panels: what opens above the toolbar when a tool has
 * options. Sliders preview while moving and commit on release (one undo
 * step each), chips at once; the check closes the panel.
 */

private val SPEEDS = listOf(0.25, 0.5, 1.0, 1.5, 2.0, 3.0, 5.0)

/** Speed on a log rail from 0.1x to 10x, with the usual stops as chips. */
@Composable
fun SpeedPanel(clip: Clip, onApply: (Double, Boolean) -> Unit, onClose: () -> Unit) {
    // The rail is log2 of the speed, so 1x sits in the middle.
    var rail by remember(clip.id) { mutableFloatStateOf(log2(clip.speed).toFloat()) }
    val speedNow = roundSpeed(2.0.pow(rail.toDouble()))
    ToolPanel(stringResource(R.string.common_speed), onClose = onClose, onConfirm = onClose) {
        ValueSlider(
            stringResource(R.string.common_speed),
            rail,
            log2(0.1).toFloat()..log2(10.0).toFloat(),
            { "%.2fx".format(2.0.pow(it.toDouble())) },
            onChange = { rail = it; onApply(roundSpeed(2.0.pow(it.toDouble())), false) },
            onDone = { onApply(roundSpeed(2.0.pow(rail.toDouble())), true) },
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            for (speed in SPEEDS) {
                ChoiceChip(
                    if (speed < 1) "${speed}x" else "${speed.toInt()}${if (speed % 1.0 != 0.0) ".5" else ""}x",
                    selected = abs(speedNow - speed) < 1e-3,
                    onClick = {
                        rail = log2(speed).toFloat()
                        onApply(speed, true)
                    },
                )
            }
        }
        PanelLabel(stringResource(R.string.phonePanels_duration, "%.1f".format(clip.duration * clip.speed / speedNow), "%.2f".format(speedNow)))
    }
}

private fun log2(value: Double) = ln(value.coerceAtLeast(1e-3)) / ln(2.0)
private fun roundSpeed(value: Double) = (kotlin.math.round(value * 100) / 100.0).coerceIn(0.1, 10.0)

/** The clip's gain, 0 to 200%. */
@Composable
fun VolumePanel(clip: Clip, onApply: (Double, Boolean) -> Unit, onMute: () -> Unit, onClose: () -> Unit) {
    var value by remember(clip.id) { mutableFloatStateOf(clip.volume.toFloat()) }
    ToolPanel(stringResource(R.string.phoneCommon_volume), onClose = onClose, onConfirm = onClose) {
        ValueSlider(stringResource(R.string.phoneCommon_volume), value, 0f..2f, { "${(it * 100).toInt()}%" }, onChange = { value = it; onApply(it.toDouble(), false) }, onDone = { onApply(value.toDouble(), true) })
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            for (preset in listOf(0.0, 0.5, 1.0, 1.5, 2.0)) {
                ChoiceChip("${(preset * 100).toInt()}%", selected = abs(value - preset) < 1e-3, onClick = {
                    value = preset.toFloat()
                    onApply(preset, true)
                })
            }
        }
        if (clip.kind == ClipKind.Video) {
            ChoiceChip(stringResource(if (clip.muted) R.string.phonePanels_mutedTap else R.string.phonePanels_muteClip), selected = clip.muted, onClick = onMute)
        }
    }
}

/** How see-through a picture or title is. */
@Composable
fun OpacityPanel(clip: Clip, onApply: (Double, Boolean) -> Unit, onClose: () -> Unit) {
    var value by remember(clip.id) { mutableFloatStateOf(clip.opacity.toFloat()) }
    ToolPanel(stringResource(R.string.common_opacity), onClose = onClose, onConfirm = onClose) {
        ValueSlider(stringResource(R.string.common_opacity), value, 0f..1f, { "${(it * 100).toInt()}%" }, onChange = { value = it; onApply(it.toDouble(), false) }, onDone = { onApply(value.toDouble(), true) })
    }
}

/** Sound ramps in and out. */
@Composable
fun FadePanel(clip: Clip, onApply: (Double, Double, Boolean) -> Unit, onClose: () -> Unit) {
    val most = (clip.duration / 2).coerceIn(0.1, 5.0).toFloat()
    var fadeIn by remember(clip.id) { mutableFloatStateOf(clip.fadeIn.toFloat().coerceAtMost(most)) }
    var fadeOut by remember(clip.id) { mutableFloatStateOf(clip.fadeOut.toFloat().coerceAtMost(most)) }
    ToolPanel(stringResource(R.string.motion_fade), onClose = onClose, onConfirm = onClose) {
        ValueSlider(stringResource(R.string.clipInspector_fadeIn), fadeIn, 0f..most, { "%.1fs".format(it) }, onChange = { fadeIn = it; onApply(fadeIn.toDouble(), fadeOut.toDouble(), false) }, onDone = { onApply(fadeIn.toDouble(), fadeOut.toDouble(), true) })
        ValueSlider(stringResource(R.string.clipInspector_fadeOut), fadeOut, 0f..most, { "%.1fs".format(it) }, onChange = { fadeOut = it; onApply(fadeIn.toDouble(), fadeOut.toDouble(), false) }, onDone = { onApply(fadeIn.toDouble(), fadeOut.toDouble(), true) })
    }
}

val TEXT_COLOURS = listOf("#ffffff", "#000000", "#cbf53f", "#ffd60a", "#ff9f0a", "#ff375f", "#bf5af2", "#0a84ff", "#30d158")

fun colourOf(hex: String): Color = try {
    Color(android.graphics.Color.parseColor(hex))
} catch (_: Exception) {
    Color.White
}

/**
 * A title's words and look: a new one (at the playhead) or [existing]
 * restyled. The words in a field that takes the keyboard at once.
 */
@Composable
internal fun TextPanel(
    existing: Clip?,
    position: Double,
    active: Boolean,
    editor: EditorViewModel,
    onClose: () -> Unit,
    poster: PosterSession? = null,
    captionsLinked: Boolean = false,
) {
    val caption = existing?.caption == true
    val style = existing?.text ?: editor.initialTitle.takeIf { existing == null && poster == null }
    val start = remember(existing?.id) { position }
    val project = editor.ui.value.view
    val available = remember { ((project?.duration ?: 0.0) - start).takeIf { it > 0.05 } ?: 3.0 }
    var duration by remember { mutableStateOf(available) }
    val fresh = poster != null && existing == null
    val defaultSize = if (fresh && project != null) posterSize(project.width, project.height, PosterLook.Classic) else 0.07
    var preset by remember(existing?.id) { mutableStateOf(TextPreset.matching(style)) }
    var content by remember(existing?.id) { mutableStateOf(style?.optString("content") ?: "") }
    // The document's size is a fraction of the frame's height.
    var size by remember(existing?.id) { mutableStateOf(style?.optDouble("fontSize", 0.07) ?: defaultSize) }
    var resizeFrom by remember(existing?.id) { mutableStateOf<Double?>(null) }
    var draggingStyle by remember(existing?.id) { mutableStateOf(false) }
    var colour by remember(existing?.id) { mutableStateOf(style?.optString("color", "#ffffff") ?: "#ffffff") }
    var weight by remember(existing?.id) { mutableStateOf(style?.optDouble("fontWeight", 700.0) ?: if (fresh) 700.0 else 400.0) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(existing?.id) { if (active && existing == null && !fresh) focus.requestFocus() }
    var editWords by remember { mutableStateOf(false) }
    LaunchedEffect(editWords, poster?.page) {
        if (editWords && active && poster?.page == "调节") {
            focus.requestFocus()
            editWords = false
        }
    }
    var tab by remember(existing?.id) { mutableStateOf("字体") }
    var extras by remember(existing?.id) {
        mutableStateOf(if (fresh) PosterLook.Classic.attributes(defaultSize) else JSONObject().apply {
            if (existing == null) {
                put("fontFamily", style?.optString("fontFamily") ?: TextFace.Regular.family)
                for (key in listOf("strokeWidth", "strokeColor", "align")) style?.opt(key)?.let { put(key, it) }
            }
        })
    }
    var smartWrap by remember(existing?.id) { mutableStateOf(fresh) }
    var paintEdits by remember(existing?.id) { mutableStateOf(emptySet<PaintEdit>()) }
    fun set(key: String, value: Any) {
        if (extras.opt(key) == value) return
        poster?.look = null
        // Nested finish layers are copied by shadow() before editing.
        extras = JSONObject().apply {
            extras.keys().forEach { put(it, extras.get(it)) }
            put(key, value)
        }
    }
    fun string(key: String, fallback: String = "") = extras.optString(key, style?.optString(key, fallback) ?: fallback)
    fun number(key: String, fallback: Double = 0.0) = extras.optDouble(key, style?.optDouble(key, fallback) ?: fallback).toFloat()
    val family = string("fontFamily")
    val selectedFace = TextFace.entries.find { it.family == family }
        ?: TextFace.Regular.takeIf { family.isBlank() || family == "Hanken Grotesk" }
    fun selectFace(face: TextFace) {
        weight = face.weight
        set("fontFamily", face.family)
    }
    val assets = androidx.compose.ui.platform.LocalContext.current.assets
    val typefaces = remember(assets) { mutableMapOf<String, android.graphics.Typeface>() }
    fun typeface(file: String) = typefaces.getOrPut(file) {
        if (file.isEmpty()) android.graphics.Typeface.DEFAULT
        else android.graphics.Typeface.createFromAsset(assets, "quickcut/$file")
    }
    @Composable fun face(file: String) = remember(file) {
        androidx.compose.ui.text.font.FontFamily(typeface(file))
    }
    @Composable fun paintSlider(
        label: String, value: Float, range: ClosedFloatingPointRange<Float>,
        describe: (Float) -> String = { "%.3f".format(it) },
        change: (Float) -> Unit,
    ) {
        ValueSlider(label, value, range, describe,
            onChange = {
                draggingStyle = true
                change(it)
            },
            onDone = { draggingStyle = false })
    }
    @Composable fun slider(label: String, key: String, range: ClosedFloatingPointRange<Float>, fallback: Double = 0.0) {
        paintSlider(label, number(key, fallback), range) { set(key, it.toDouble()) }
    }
    val responsive = style?.optString("captionLayout") in listOf("bottom", "middle", "top")
    fun textUnit(view: ProjectView) = if (responsive) minOf(view.width, view.height) else view.height
    val measure = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG) }
    fun measureAt(unit: Int, fontSize: Double) = measure.apply {
        textSize = (unit * fontSize).toFloat()
        val file = TextFace.entries.find { it.family == string("fontFamily") }?.file.orEmpty()
        this.typeface = typeface(file)
        letterSpacing = number("tracking") / fontSize.toFloat().coerceAtLeast(0.005f)
    }
    fun referenceSize(next: Double): Double {
        val reference = resizeFrom ?: size
        val view = editor.ui.value.view ?: return next
        // A scaled single line must not stay on one line after it would
        // wrap. Repaint once when the number of glyphs that fit changes.
        val unit = textUnit(view)
        val width = number("maxWidth").takeIf { it > 0f }
            ?: if (string("align", "center") == "center") 1f else 0.5f
        val line = content.lineSequence().maxByOrNull { it.length }.orEmpty()
        fun fitting(at: Double): Int {
            val limit = if (responsive) {
                val cap = if (view.width > view.height) 0.75f else 0.84f
                view.width * minOf(width, cap) - 2 * (unit * (number("strokeWidth") + at.toFloat() * 0.18f) + 2)
            } else view.width * width
            return measureAt(unit, at).breakText(line, true, limit.coerceAtLeast(1f), null)
        }
        return if (fitting(reference) == fitting(next)) reference else next
    }
    fun wrappedContent(at: Double): String {
        val view = editor.ui.value.view ?: return content
        val unit = textUnit(view)
        val paint = measureAt(unit, at)
        val width = number("maxWidth").takeIf { it > 0f }
            ?: if (string("align", "center") == "center") 1f else 0.5f
        val safeWidth = (0.94 / (existing?.scale ?: 1.0)).toFloat()
        val padding = if (poster != null && string("background").isNotEmpty()) number("backgroundPaddingX") else 0f
        val limit = view.width * minOf(width, safeWidth) - 2 * unit * (number("strokeWidth") + padding)
        val fits = { line: String, from: Int, to: Int -> paint.measureText(line, from, to) <= limit }
        return if (poster != null) posterWrap(content, fits)
            else TextLayoutFormatter.format(content, TextWrapMode.AUTO, fitsLine = fits)
    }
    fun applyLook(item: PosterLook) {
        if (poster == null || project == null) return
        poster.look = item
        poster.autoSize = true
        size = posterSize(project.width, project.height, item)
        weight = item.face.weight
        colour = item.ink
        smartWrap = true
        extras = item.attributes(size)
        preset = null
    }
    fun pick(entry: CopyEntry) {
        if (poster == null) return
        poster.previous = content.takeIf { it.isNotBlank() && it != entry.text }
        poster.origin = entry
        poster.picker.choose(entry)
        poster.browsing = false
        content = entry.text
        smartWrap = true
        poster.page = if (content.length > 4096) "调节" else "样式"
    }
    LaunchedEffect(poster?.incoming) {
        poster?.incoming?.let { entry -> pick(entry); poster.incoming = null }
    }
    // Recompute from the original manual breaks, never from the last soft wrap.
    // A manual size adjustment always wins over automatic fitting.
    val prepared by remember(existing?.id, poster) {
        androidx.compose.runtime.derivedStateOf {
            var at = size
            val tooLong = poster != null && content.length > 4096
            fun words() = if (tooLong) "" else if (smartWrap) wrappedContent(at) else content
            var value = words()
            fun height() = value.lineSequence().count() * at * number("lineHeight", 1.2)
            if (poster?.autoSize == true && !tooLong) {
                while (at > 0.03 && height() > .72) {
                    at = (at - .003).coerceAtLeast(.03)
                    value = words()
                }
            }
            val overflow = poster != null && (tooLong || height() > .90)
            val draft = TextDraft(existing?.id, start, if (overflow) "" else value, at, colour, weight, extras,
                resizeFrom, draggingStyle, duration.takeIf { fresh },
                poster?.offset?.takeIf { fresh && !overflow }?.coerceIn(-.45 + height()/2, .45 - height()/2),
                original = existing?.text, paintEdits = paintEdits)
            draft
        }
    }
    fun currentDraft() = prepared
    val initial = remember(existing?.id) { currentDraft() }
    var submitted by remember(existing?.id) { mutableStateOf(false) }
    // PanelSlot keeps composing during its exit animation. Stop painting
    // immediately on back, dismiss, a selection change or another tool.
    if (active) {
        DisposableEffect(editor, existing?.id) {
            onDispose { editor.previewText(null) }
        }
        // Observe input directly, without restarting an effect after each
        // panel recomposition. A preset's changes arrive together.
        LaunchedEffect(editor, existing) {
            snapshotFlow { currentDraft() }.collectLatest { draft ->
                if (!submitted) editor.previewText(draft.takeUnless {
                    it == initial || ((poster != null || existing == null) && it.content.isBlank())
                })
                // Also refine a held or interrupted gesture. Normal release
                // clears the reference immediately, without waiting for this.
                if (draft.resizeFrom != null || draft.draggingStyle) {
                    delay(140)
                    resizeFrom = null
                    draggingStyle = false
                }
            }
        }
    }
    fun save() {
        if (!active || submitted) return
        submitted = true
        val latest = currentDraft().copy(resizeFrom = null, draggingStyle = false)
        if (poster != null && content.isNotBlank() && (poster.origin != null || content != initial.content)) {
            editor.copies.remember(poster.origin?.takeIf { it.text == content } ?: CopyEntry("手写", content))
        }
        if (latest != initial) editor.saveText(latest)
        onClose()
    }

    val controls: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
        if (caption) PanelLabel(
            if (captionsLinked) stringResource(R.string.phonePanels_captionNote)
            else app.concat.editor.settings.LocalMobileLocale.current.text("bkcut.mobile.captionPositionSingle")
        )
        BasicTextField(
            value = content,
            onValueChange = { content = it },
            textStyle = ConcatType.title.copy(color = ConcatColors.fg, fontFamily = face(selectedFace?.file.orEmpty())),
            cursorBrush = SolidColor(ConcatColors.accent),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            maxLines = 4,
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            decorationBox = { field ->
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(Radii.md)).background(ConcatColors.launchField)
                        .padding(horizontal = Spacing.md, vertical = 10.dp),
                ) {
                    if (content.isEmpty()) Text(stringResource(R.string.phonePanels_enterText), style = ConcatType.title, color = ConcatColors.fgDim)
                    field()
                }
            },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (t in listOf("字体", "样式", "排版")) ChoiceChip(t, tab == t, onClick = { tab = t })
        }
        if (tab == "字体") {
            val columns = remember { TextFace.entries.chunked(2) }
            val fontScroll = rememberLazyListState(
                initialFirstVisibleItemIndex = ((selectedFace?.ordinal ?: 0) / 2 - 1).coerceAtLeast(0)
            )
            LazyRow(Modifier.fillMaxWidth(), state = fontScroll, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(columns) { column ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (item in column) {
                            val picked = selectedFace == item
                            Text(item.label, Modifier.clip(RoundedCornerShape(8.dp))
                                .background(if (picked) ConcatColors.accentSoft else ConcatColors.launchField)
                                .semantics { selected = picked }
                                .clickable { selectFace(item) }.padding(12.dp, 8.dp),
                                maxLines = 1, color = if (picked) ConcatColors.accent else ConcatColors.fg,
                                style = ConcatType.heading.copy(fontFamily = face(item.file)))
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                val shownWeight = selectedFace?.weight ?: weight
                for ((label, item) in listOf(
                    stringResource(R.string.textPanel_regular) to TextFace.Regular,
                    stringResource(R.string.textPanel_bold) to TextFace.Bold,
                    "特粗" to TextFace.Heavy,
                )) {
                    val picked = when (item) {
                        TextFace.Regular -> shownWeight < 600
                        TextFace.Bold -> shownWeight >= 600 && shownWeight < 800
                        else -> shownWeight >= 800
                    }
                    ChoiceChip(label, picked, enabled = selectedFace?.fixedWeight != true || picked, onClick = {
                        if (selectedFace == null) weight = item.weight
                        else if (!selectedFace.fixedWeight) selectFace(item)
                    })
                }
            }
            ValueSlider(stringResource(R.string.common_size), prepared.size.toFloat(), 0.03f..0.2f,
                { "%.1f".format(it * 100) },
                onChange = {
                    poster?.look = null
                    poster?.autoSize = false
                    resizeFrom = referenceSize(it.toDouble())
                    size = it.toDouble()
                },
                onDone = { resizeFrom = null })
        } else if (tab == "排版") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((title, id) in listOf("左对齐" to "left", "居中" to "center", "右对齐" to "right"))
                    ChoiceChip(title, string("align", "center") == id, onClick = { set("align", id) })
            }
            if (caption && responsive) {
                val cap = number("captionLineChars", 16.0).toInt().coerceIn(6, 24)
                val balanced = extras.optBoolean("captionBalanced", style?.optBoolean("captionBalanced", true) ?: true)
                CaptionLineLimit(cap) { set("captionLineChars", it) }
                CaptionToggle("textPanel.captionBalanced", balanced) {
                    if (style?.has("captionLineChars") != true) set("captionLineChars", cap)
                    set("captionBalanced", it)
                }
            } else {
                ChoiceChip("中文自动断行", smartWrap, onClick = { smartWrap = !smartWrap })
            }
            slider("行距", "lineHeight", 0.8f..2.5f, 1.2)
            slider("字距", "tracking", -0.01f..0.04f)
        } else {
            val bg = string("background")
            val finish = extras.optJSONObject("finish") ?: style?.optJSONObject("finish")
            val shadowLayer = finish?.optJSONArray("shadows")?.optJSONObject(0)
            val shade = shadowLayer?.optString("color")
                ?: if (extras.optBoolean("shadow", style?.optBoolean("shadow", true) ?: true)) "#00000099" else "#00000000"
            fun shadow(hex: String, strength: Float, edit: PaintEdit) {
                paintEdits = paintEdits + edit
                set("finish", shadowFinish(finish, withAlpha(hex, strength), edit == PaintEdit.Preset))
                set("shadow", false)
            }
            LazyRow(
                state = rememberLazyListState(initialFirstVisibleItemIndex = preset?.ordinal ?: 0),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(TextPreset.entries) { item ->
                    ChoiceChip(item.title, selected = preset == item, onClick = {
                        preset = item
                        colour = item.colour
                        // An explicit preset includes its fill even when this
                        // cue already has it and its neighbours do not.
                        set("color", colour)
                        set("strokeWidth", if (item.stroke != null) 0.005 else 0.0)
                        set("strokeColor", item.stroke ?: "#000000")
                        shadow("#000000", if (item.shadow) 0.65f else 0f, PaintEdit.Preset)
                        set("background", item.background)
                        set("backgroundPaddingX", 0.022); set("backgroundPaddingY", 0.012)
                        set("backgroundRadius", 0.009); set("opacity", 1.0)
                    })
                }
            }
            ColourRow("文字", colour) {
                poster?.look = null
                colour = replaceRgb(colour, it)
                set("color", colour)
            }
            // Opacity already reuses the full-resolution bitmap in the compositor.
            ValueSlider("透明度", number("opacity", 1.0), 0f..1f, { "%.3f".format(it) },
                onChange = { set("opacity", it.toDouble()) })
            ColourRow("描边", string("strokeColor", "#000000").takeIf { number("strokeWidth") > 0f }.orEmpty()) {
                set("strokeColor", replaceRgb(string("strokeColor"), it))
                if (number("strokeWidth") == 0f) set("strokeWidth", 0.004)
            }
            slider("描边粗细", "strokeWidth", 0f..0.025f)
            ColourRow("阴影", shade.takeIf { colourAlpha(it) > 0f }.orEmpty()) {
                shadow(it, colourAlpha(shade).takeIf { a -> a > 0f } ?: 0.6f, PaintEdit.ShadowRgb)
            }
            paintSlider("阴影强度", colourAlpha(shade), 0f..1f, { "${(it*100).toInt()}%" }) {
                shadow(shade, it, PaintEdit.ShadowAlpha)
            }
            ColourRow("底色", bg) {
                paintEdits = paintEdits + PaintEdit.BackgroundRgb
                set("background", replaceRgb(bg, it))
            }
            if (bg.startsWith("#")) {
                ChoiceChip("移除底色", false, onClick = { set("background", "") })
                paintSlider("背景透明度", colourAlpha(bg), 0f..1f, { "${(it*100).toInt()}%" }) {
                    paintEdits = paintEdits + PaintEdit.BackgroundAlpha
                    set("background", withAlpha(bg, it))
                }
                slider("圆角", "backgroundRadius", 0f..0.06f, 0.0135)
                slider("横向边距", "backgroundPaddingX", 0f..0.08f, 0.0315)
                slider("纵向边距", "backgroundPaddingY", 0f..0.08f, 0.018)
            }
        }
    }
    if (poster != null) {
        PosterPanel(poster, editor, content, duration, available, { duration = it }, ::pick, ::applyLook,
            onEdit = { editWords = it == "文案"; tab = "字体"; poster.page = "调节" }, onClose = onClose, onSave = ::save,
            canSave = prepared.content.isNotBlank() && !submitted, controls = controls)
    } else {
        ToolPanel(stringResource(if (existing == null) R.string.phonePanels_addText else if (caption) R.string.phonePanels_caption else R.string.common_text), onClose = onClose, onConfirm = ::save, content = controls)
    }
}

/**
 * Effects, filters or transitions as a row of tiles over the clip:
 * "None" first, a tap applies, and the newest of this shelf's links
 * gets its strength slider beneath. "All" opens the full catalogue sheet
 * with search, categories and every knob.
 */
@Composable
fun PackagePanel(
    shelf: Shelf,
    catalogue: CatalogueViewModel,
    editor: EditorViewModel,
    onMore: () -> Unit,
    onClose: () -> Unit,
) {
    val locale = app.concat.editor.settings.LocalMobileLocale.current
    val state by catalogue.ui.collectAsStateWithLifecycle()
    val editorUi by editor.ui.collectAsStateWithLifecycle()
    val clip = editorUi.view?.clip(editorUi.selected)
    val kinds = shelf.kinds(clip)
    LaunchedEffect(Unit) { catalogue.load() }
    val offered = state.packages.filter { it.kind in kinds }
    // The chain's links this shelf owns, as (field, index, link).
    val links = clip?.let { c ->
        buildList {
            if ("audio" in kinds) c.filters.forEachIndexed { i, link -> add(Triple("filters", i, link)) }
            c.videoEffects.forEachIndexed { i, link ->
                val kind = catalogue.find(link.id)?.kind
                if (c.kind == ClipKind.Transition || kind in kinds || (kind == null && "effect" in kinds)) add(Triple("videoEffects", i, link))
            }
        }
    }.orEmpty()
    val applied = links.map { it.third.id }.toSet()

    ToolPanel(
        stringResource(shelf.title),
        onClose = onClose,
        onConfirm = onClose,
        actions = { GhostButton(stringResource(R.string.common_all), onMore, icon = ConcatIcons.Search, height = 32.dp, modifier = Modifier.padding(end = Spacing.sm)) },
        padding = androidx.compose.foundation.layout.PaddingValues(vertical = Spacing.xs),
    ) {
        when {
            !state.loaded -> PanelLabel(stringResource(R.string.phoneCommon_loading), Modifier.padding(horizontal = Spacing.lg))
            state.error != null -> PanelLabel(state.error ?: "", Modifier.padding(horizontal = Spacing.lg))
            clip == null && shelf != Shelf.Transitions -> PanelLabel(stringResource(R.string.phoneCatalogue_selectToApply), Modifier.padding(horizontal = Spacing.lg))
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Spacing.lg),
        ) {
            if (shelf != Shelf.Transitions) {
                item(key = "none") {
                    PackageTileSmall(
                        name = stringResource(R.string.phoneCommon_none),
                        tint = null,
                        selected = links.isEmpty(),
                        enabled = clip != null && links.isNotEmpty(),
                    ) {
                        clip?.let { c -> editor.removeLinks(c.id, links.map { it.first to it.second }) }
                    }
                }
            }
            items(offered, key = { it.id }) { pkg ->
                PackageTileSmall(
                    name = locale.catalogueName(pkg),
                    tint = tileColour(pkg),
                    selected = pkg.id in applied,
                    enabled = clip != null || shelf == Shelf.Transitions,
                ) { editor.applyPackage(pkg.kind, pkg.id, pkg.name, displayName = locale.catalogueName(pkg)) }
            }
        }
        // The newest link's strength, live as the finger moves.
        val newest = links.maxByOrNull { if (it.first == "videoEffects") 1000 + it.second else it.second }
        val pkg = newest?.let { catalogue.find(it.third.id) }
        val knob = pkg?.params?.firstOrNull { it.key == pkg.intensity } ?: pkg?.params?.firstOrNull { it.type == "float" || it.type == "int" }
        // A transition's knobs are the clip itself, changed by picking another.
        if (clip != null && clip.kind != ClipKind.Transition && newest != null && pkg != null && knob != null) {
            LinkStrength(clip, newest.first, newest.second, newest.third, pkg, knob, editor)
        }
    }
}

@Composable
private fun LinkStrength(
    clip: Clip,
    field: String,
    index: Int,
    link: AppliedEffect,
    pkg: PackageInfo,
    knob: app.concat.editor.api.ParamInfo,
    editor: EditorViewModel,
) {
    val locale = app.concat.editor.settings.LocalMobileLocale.current
    val name = locale.catalogueName(pkg)
    val label = locale.catalogueParameterLabel(pkg, knob)
    var value by remember(clip.id, field, index, link.id) { mutableFloatStateOf((link.params[knob.key] ?: knob.default).toFloat()) }
    val low = knob.min.toFloat()
    val high = knob.max.toFloat().coerceAtLeast(low + 1e-3f)
    fun send(sample: Float, commit: Boolean) {
        editor.setLink(clip.id, field, index, link.id, commit) { current ->
            current.withParam(knob.key, sample.toDouble())
        }
    }
    Column(Modifier.padding(horizontal = Spacing.lg)) {
        ValueSlider(
            // The effect's name says what its strength is; another knob is named after it.
            if (knob.key == pkg.intensity) name else "$name $label",
            value,
            low..high,
            { if (knob.type == "int" || knob.step >= 1) "%.0f%s".format(it, knob.unit) else "%.2f%s".format(it, knob.unit) },
            onChange = {
                if (value != it) {
                    value = it
                    send(it, commit = false)
                }
            },
            onDone = { send(value, commit = true) },
        )
    }
}

/** A flat tile until the engine draws each package on the clip's own frame (#914). */
@Suppress("UNUSED_PARAMETER")
private fun tileColour(pkg: PackageInfo): Brush = SolidColor(ConcatColors.launchRaised)

@Composable
private fun PackageTileSmall(name: String, tint: Brush?, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Column(Modifier.width(64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val shape = RoundedCornerShape(Radii.md)
        Box(
            Modifier.size(64.dp).clip(shape)
                .then(if (tint != null) Modifier.background(tint) else Modifier.background(ConcatColors.raised))
                .border(if (selected) 2.dp else 0.dp, if (selected) ConcatColors.accent else Color.Transparent, shape)
                .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (tint == null) {
                ConcatIcon(ConcatIcons.EyeOff, tint = ConcatColors.fgMuted, size = 22.dp)
            } else if (selected) {
                Box(Modifier.size(22.dp).clip(CircleShape).background(ConcatColors.accent), contentAlignment = Alignment.Center) {
                    ConcatIcon(ConcatIcons.Check, tint = ConcatColors.onAccent, size = 14.dp)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            name,
            style = ConcatType.caption,
            color = if (selected) ConcatColors.accent else if (enabled) ConcatColors.fg else ConcatColors.fgDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/** The frame's shapes. */
enum class AspectChoice(val label: String, val width: Int, val height: Int) {
    Portrait("9:16", 1080, 1920),
    Landscape("16:9", 1920, 1080),
    Square("1:1", 1080, 1080),
    Feed("4:5", 1080, 1350),
    Classic("3:4", 1080, 1440),
    Cinema("21:9", 2520, 1080),
}

@Composable
fun AspectPanel(view: ProjectView, onPick: (AspectChoice) -> Unit, onClose: () -> Unit) {
    ToolPanel(stringResource(R.string.phonePanels_aspectRatio), onClose = onClose, onConfirm = onClose) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
            for (choice in AspectChoice.entries) {
                val picked = view.width * choice.height == view.height * choice.width
                Column(
                    Modifier.clip(RoundedCornerShape(Radii.md)).clickable { onPick(choice) }.padding(Spacing.xs),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val tall = 44.dp
                    val ratio = choice.width.toFloat() / choice.height
                    val w = if (ratio >= 1) tall else tall * ratio
                    val h = if (ratio >= 1) tall / ratio else tall
                    Box(Modifier.size(52.dp), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier.size(w, h).clip(RoundedCornerShape(4.dp))
                                .border(2.dp, if (picked) ConcatColors.accent else ConcatColors.fgMuted, RoundedCornerShape(4.dp)),
                        )
                    }
                    Text(choice.label, style = ConcatType.caption, color = if (picked) ConcatColors.accent else ConcatColors.fg)
                }
            }
        }
    }
}

private val BACKGROUNDS = listOf("#000000", "#ffffff", "#1e1e22", "#cbf53f", "#ff375f", "#0a84ff", "#ffd60a", "#bf5af2")

@Composable
fun BackgroundPanel(onPick: (JSONObject) -> Unit, onClose: () -> Unit) {
    ToolPanel(stringResource(R.string.clipInspector_background), onClose = onClose, onConfirm = onClose) {
        PanelLabel(stringResource(R.string.phonePanels_backgroundNote))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(Radii.sm)).background(ConcatColors.raised)
                    .clickable { onPick(JSONObject().put("kind", "blur").put("amount", 0.6)) },
                contentAlignment = Alignment.Center,
            ) { Text(stringResource(R.string.clipInspector_backgroundBlur), style = ConcatType.caption, color = ConcatColors.fg) }
            for (hex in BACKGROUNDS) {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(Radii.sm)).background(colourOf(hex))
                        .border(1.dp, ConcatColors.lineStrong, RoundedCornerShape(Radii.sm))
                        .clickable { onPick(JSONObject().put("kind", "color").put("color", hex)) },
                )
            }
        }
    }
}

@Composable
private fun ColourRow(label: String, value: String, change: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(label, style = ConcatType.label, color = ConcatColors.fg)
        val rgb = value.take(7).lowercase()
        val swatches = if (rgb.startsWith("#") && rgb.length == 7 && rgb !in TEXT_COLOURS) listOf(rgb) + TEXT_COLOURS else TEXT_COLOURS
        for (hex in swatches) {
            val picked = hex == rgb
            Box(Modifier.size(32.dp).clip(CircleShape).border(if (picked) 2.dp else 1.dp,
                if (picked) ConcatColors.accent else ConcatColors.lineStrong, CircleShape)
                .semantics { selected = picked }
                .padding(4.dp).clip(CircleShape).background(colourOf(hex)).clickable { change(hex) })
        }
    }
}

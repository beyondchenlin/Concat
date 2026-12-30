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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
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
import org.json.JSONObject

/*
 * The tools' sub-panels: what opens above the toolbar when a tool has
 * options. Sliders apply when the finger lifts (one undo
 * step each), chips at once; the check closes the panel.
 */

private val SPEEDS = listOf(0.25, 0.5, 1.0, 1.5, 2.0, 3.0, 5.0)

/** Speed on a log rail from 0.1x to 10x, with the usual stops as chips. */
@Composable
fun SpeedPanel(clip: Clip, onApply: (Double) -> Unit, onClose: () -> Unit) {
    // The rail is log2 of the speed, so 1x sits in the middle.
    var rail by remember(clip.id) { mutableFloatStateOf(log2(clip.speed).toFloat()) }
    ToolPanel(stringResource(R.string.common_speed), onClose = onClose, onConfirm = onClose) {
        ValueSlider(
            stringResource(R.string.common_speed),
            rail,
            log2(0.1).toFloat()..log2(10.0).toFloat(),
            { "%.2fx".format(2.0.pow(it.toDouble())) },
            onChange = { rail = it },
            onDone = { onApply(roundSpeed(2.0.pow(rail.toDouble()))) },
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            for (speed in SPEEDS) {
                ChoiceChip(
                    if (speed < 1) "${speed}x" else "${speed.toInt()}${if (speed % 1.0 != 0.0) ".5" else ""}x",
                    selected = abs(clip.speed - speed) < 1e-3,
                    onClick = {
                        rail = log2(speed).toFloat()
                        onApply(speed)
                    },
                )
            }
        }
        PanelLabel(stringResource(R.string.phonePanels_duration, "%.1f".format(clip.duration), "%.2f".format(clip.speed)))
    }
}

private fun log2(value: Double) = ln(value.coerceAtLeast(1e-3)) / ln(2.0)
private fun roundSpeed(value: Double) = (value * 100).toInt() / 100.0

/** The clip's gain, 0 to 200%. */
@Composable
fun VolumePanel(clip: Clip, onApply: (Double) -> Unit, onMute: () -> Unit, onClose: () -> Unit) {
    var value by remember(clip.id) { mutableFloatStateOf(clip.volume.toFloat()) }
    ToolPanel(stringResource(R.string.phoneCommon_volume), onClose = onClose, onConfirm = onClose) {
        ValueSlider(stringResource(R.string.phoneCommon_volume), value, 0f..2f, { "${(it * 100).toInt()}%" }, onChange = { value = it }, onDone = { onApply(value.toDouble()) })
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            for (preset in listOf(0.0, 0.5, 1.0, 1.5, 2.0)) {
                ChoiceChip("${(preset * 100).toInt()}%", selected = abs(clip.volume - preset) < 1e-3, onClick = {
                    value = preset.toFloat()
                    onApply(preset)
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
fun OpacityPanel(clip: Clip, onApply: (Double) -> Unit, onClose: () -> Unit) {
    var value by remember(clip.id) { mutableFloatStateOf(clip.opacity.toFloat()) }
    ToolPanel(stringResource(R.string.common_opacity), onClose = onClose, onConfirm = onClose) {
        ValueSlider(stringResource(R.string.common_opacity), value, 0f..1f, { "${(it * 100).toInt()}%" }, onChange = { value = it }, onDone = { onApply(value.toDouble()) })
    }
}

/** Sound ramps in and out. */
@Composable
fun FadePanel(clip: Clip, onApply: (Double, Double) -> Unit, onClose: () -> Unit) {
    val most = (clip.duration / 2).coerceIn(0.1, 5.0).toFloat()
    var fadeIn by remember(clip.id) { mutableFloatStateOf(clip.fadeIn.toFloat().coerceAtMost(most)) }
    var fadeOut by remember(clip.id) { mutableFloatStateOf(clip.fadeOut.toFloat().coerceAtMost(most)) }
    ToolPanel(stringResource(R.string.motion_fade), onClose = onClose, onConfirm = onClose) {
        ValueSlider(stringResource(R.string.clipInspector_fadeIn), fadeIn, 0f..most, { "%.1fs".format(it) }, onChange = { fadeIn = it }, onDone = { onApply(fadeIn.toDouble(), fadeOut.toDouble()) })
        ValueSlider(stringResource(R.string.clipInspector_fadeOut), fadeOut, 0f..most, { "%.1fs".format(it) }, onChange = { fadeOut = it }, onDone = { onApply(fadeIn.toDouble(), fadeOut.toDouble()) })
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
fun TextPanel(
    existing: Clip?,
    onSave: (content: String, size: Double, colour: String, weight: Double, extras: JSONObject) -> Unit,
    onClose: () -> Unit,
    caption: Boolean = false,
) {
    val style = existing?.text
    var content by remember(existing?.id) { mutableStateOf(style?.optString("content") ?: "") }
    // The document's size is a fraction of the frame's height.
    var size by remember(existing?.id) { mutableFloatStateOf((style?.optDouble("fontSize", 0.07) ?: 0.07).toFloat()) }
    var colour by remember(existing?.id) { mutableStateOf(style?.optString("color", "#ffffff") ?: "#ffffff") }
    var weight by remember(existing?.id) { mutableStateOf(style?.optDouble("fontWeight", 700.0) ?: 700.0) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(existing?.id) { if (existing == null) focus.requestFocus() }
    var tab by remember(existing?.id) { mutableStateOf("字体") }
    var extras by remember(existing?.id) { mutableStateOf(JSONObject()) }
    var smartWrap by remember(existing?.id) { mutableStateOf(false) }
    fun set(key: String, value: Any) { extras = JSONObject(extras.toString()).put(key, value) }
    fun string(key: String, fallback: String = "") = extras.optString(key, style?.optString(key, fallback) ?: fallback)
    fun number(key: String, fallback: Double = 0.0) = extras.optDouble(key, style?.optDouble(key, fallback) ?: fallback).toFloat()
    val family = string("fontFamily")
    val faces = listOf(Triple("默认", "Noto Sans CJK SC", ""), Triple("粗黑", "BK Bold", "bold.otf"),
        Triple("特粗黑", "BK Heavy", "black.otf"), Triple("宋体", "BK Song", "song.otf"), Triple("楷体", "BK Kai", "kai.ttf"))
    val assets = androidx.compose.ui.platform.LocalContext.current.assets
    @Composable fun face(file: String) = remember(file) {
        if (file.isEmpty()) androidx.compose.ui.text.font.FontFamily.Default
        else androidx.compose.ui.text.font.FontFamily(android.graphics.Typeface.createFromAsset(assets, "quickcut/$file"))
    }
    @Composable fun slider(label: String, key: String, range: ClosedFloatingPointRange<Float>, fallback: Double = 0.0) {
        ValueSlider(label, number(key, fallback), range, { "%.3f".format(it) }, onChange = { set(key, it.toDouble()) })
    }
    fun save() {
        val text = if (smartWrap) app.concat.editor.quickcut.TextLayoutFormatter.format(content, app.concat.editor.quickcut.TextWrapMode.AUTO) else content
        if (text.isNotBlank()) onSave(text, size.toDouble(), colour, weight, extras)
        onClose()
    }

    ToolPanel(stringResource(if (existing == null) R.string.phonePanels_addText else if (caption) R.string.phonePanels_caption else R.string.common_text), onClose = onClose, onConfirm = ::save) {
        if (caption) PanelLabel(stringResource(R.string.phonePanels_captionNote))
        BasicTextField(
            value = content,
            onValueChange = { content = it },
            textStyle = ConcatType.title.copy(color = ConcatColors.fg, fontFamily = face(faces.find { it.second == family }?.third.orEmpty())),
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
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((name, id, file) in faces) {
                    Text(name, Modifier.clip(RoundedCornerShape(8.dp))
                        .background(if (family == id) ConcatColors.accentSoft else ConcatColors.launchField)
                        .clickable { set("fontFamily", id) }.padding(12.dp, 8.dp),
                        color = if (family == id) ConcatColors.accent else ConcatColors.fg,
                        style = ConcatType.heading.copy(fontFamily = face(file)))
                }
            }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            ChoiceChip(stringResource(R.string.textPanel_regular), selected = weight < 600, onClick = { weight = 400.0 })
            ChoiceChip(stringResource(R.string.textPanel_bold), selected = weight >= 600 && weight < 800, onClick = { weight = 700.0 })
            ChoiceChip("特粗", selected = weight >= 800, onClick = { weight = 900.0 })
        }
        ValueSlider(stringResource(R.string.common_size), size, 0.03f..0.2f, { "${(it * 100).toInt()}" }, onChange = { size = it })
        } else if (tab == "排版") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((title, id) in listOf("左对齐" to "left", "居中" to "center", "右对齐" to "right"))
                    ChoiceChip(title, string("align", "center") == id, onClick = { set("align", id) })
            }
            ChoiceChip("中文自动断行", smartWrap, onClick = { smartWrap = !smartWrap })
            slider("行距", "lineHeight", 0.8f..2.5f, 1.2)
            slider("字距", "tracking", -0.01f..0.04f)
        } else {
            val presets = listOf("白字黑边", "黄字黑边", "红字白边", "轻阴影", "黑底白字", "白底黑字", "黄色标签", "红色标签")
            val bg = string("background")
            val finish = extras.optJSONObject("finish") ?: style?.optJSONObject("finish")
            val shade = finish?.optJSONArray("shadows")?.optJSONObject(0)?.optString("color")
                ?: if (extras.optBoolean("shadow", style?.optBoolean("shadow") == true)) "#00000099" else "#00000000"
            fun alpha(hex: String) = if (hex.length == 9) (hex.takeLast(2).toIntOrNull(16) ?: 255) / 255f else 1f
            fun rgba(hex: String, opacity: Float) = hex.take(7) + "%02x".format((opacity * 255).toInt())
            fun shadow(hex: String, strength: Float) {
                val layer = JSONObject().put("color", rgba(hex, strength)).put("distance", 0.004).put("blur", 0.006)
                set("finish", JSONObject(finish?.toString() ?: "{}").put("shadows", org.json.JSONArray().apply { if (strength > 0) put(layer) }))
                set("shadow", false)
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                presets.forEachIndexed { i, title ->
                    ChoiceChip(title, false, onClick = {
                        colour = when (i) { 1 -> "#ffd60a"; 2 -> "#ff375f"; 5,6 -> "#000000"; else -> "#ffffff" }
                        set("strokeWidth", if (i <= 2) 0.005 else 0.0)
                        set("strokeColor", if (i == 2) "#ffffff" else "#000000")
                        shadow("#000000", if (i == 3) 0.65f else 0f)
                        set("background", when (i) { 4 -> "#000000cc"; 5 -> "#ffffff"; 6 -> "#ffd60a"; 7 -> "#ed3042"; else -> "" })
                        set("backgroundPaddingX", 0.022); set("backgroundPaddingY", 0.012)
                        set("backgroundRadius", 0.009); set("opacity", 1.0)
                    })
                }
            }
            ColourRow("文字", colour) { colour = it }
            slider("透明度", "opacity", 0f..1f, 1.0)
            ColourRow("描边", string("strokeColor", "#000000")) {
                set("strokeColor", it)
                if (number("strokeWidth") == 0f) set("strokeWidth", 0.004)
            }
            slider("描边粗细", "strokeWidth", 0f..0.025f)
            ColourRow("阴影", shade) { shadow(it, alpha(shade).coerceAtLeast(0.6f)) }
            ValueSlider("阴影强度", alpha(shade), 0f..1f, { "${(it*100).toInt()}%" }, onChange = { shadow(shade, it) })
            ColourRow("底色", bg) { set("background", it) }
            if (bg.startsWith("#")) {
                ChoiceChip("移除底色", false, onClick = { set("background", "") })
                ValueSlider("背景透明度", alpha(bg), 0f..1f, { "${(it*100).toInt()}%" }, onChange = { set("background", rgba(bg, it)) })
                slider("圆角", "backgroundRadius", 0f..0.06f)
                slider("横向边距", "backgroundPaddingX", 0f..0.08f)
                slider("纵向边距", "backgroundPaddingY", 0f..0.08f)
            }
        }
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
    Column(Modifier.padding(horizontal = Spacing.lg)) {
        ValueSlider(
            // The effect's name says what its strength is; another knob is named after it.
            if (knob.key == pkg.intensity) name else "$name $label",
            value,
            low..high,
            { if (knob.type == "int" || knob.step >= 1) "%.0f%s".format(it, knob.unit) else "%.2f%s".format(it, knob.unit) },
            onChange = {
                value = it
                editor.setLink(clip.id, field, index, link.withParam(knob.key, it.toDouble()))
            },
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
        for (hex in TEXT_COLOURS) {
            val picked = hex.equals(value.take(7), true)
            Box(Modifier.size(32.dp).clip(CircleShape).border(if (picked) 2.dp else 1.dp,
                if (picked) ConcatColors.accent else ConcatColors.lineStrong, CircleShape)
                .padding(4.dp).clip(CircleShape).background(colourOf(hex)).clickable { change(hex) })
        }
    }
}

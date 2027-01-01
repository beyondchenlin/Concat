// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.concat.editor.quickcut.TextFace
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.components.ValueSlider
import app.concat.editor.ui.theme.ConcatColors
import java.text.BreakIterator
import java.util.Locale

internal enum class PosterLook(
    val label: String,
    val ink: String = "#ffffff",
    val stroke: String = "",
    val plate: String = "",
    val face: TextFace = TextFace.Bold,
    val spacing: Double = 1.38,
    val shadow: Boolean = false,
) {
    Classic("白字黑边", stroke = "#000000"),
    Heavy("纯白特粗", face = TextFace.Heavy, spacing = 1.25),
    Warm("暖黄黑边", "#ffe04c", "#100d0b", face = TextFace.Heavy),
    Open("细边宽行", stroke = "#000000", spacing = 1.58),
    Soft("轻影白字", face = TextFace.Regular, shadow = true),
    Dark("黑底白字", plate = "#000000cc"),
    Red("红字白边", "#ed3042", "#ffffff"),
    Label("黄色标签", "#111111", plate = "#ffdc45"),
    Paper("白底黑字", "#151515", plate = "#ffffff");

    fun attributes(size: Double) = org.json.JSONObject()
        .put("fontFamily", face.family).put("align", "center").put("maxWidth", 0.90)
        .put("strokeWidth", if (stroke.isEmpty()) 0.0 else size * if (this == Open) 0.055 else 0.10)
        .put("strokeColor", stroke.ifEmpty { "#000000" }).put("lineHeight", spacing)
        .put("background", plate).put("backgroundPaddingX", 0.018).put("backgroundPaddingY", 0.01)
        .put("backgroundRadius", 0.009).put("shadow", shadow).put("opacity", 1.0)
        .put("tracking", 0.0).put("finish", org.json.JSONObject())
}

internal class PosterSession(val clipId: String?, val onAI: (String) -> Unit) {
    var incoming by mutableStateOf<CopyEntry?>(null)
    var offset by mutableDoubleStateOf(0.095)
    var look by mutableStateOf(if (clipId == null) PosterLook.Classic else null)
    var page by mutableStateOf("样式")
    var browsing by mutableStateOf(clipId == null)
    val picker = CopyPickerState()
    var previous by mutableStateOf<String?>(null)
    var origin by mutableStateOf<CopyEntry?>(null)
    var autoSize by mutableStateOf(clipId == null)
}

internal fun posterSize(width: Int, height: Int, look: PosterLook): Double =
    ((if (look == PosterLook.Heavy) .102 else .093) * width / height.coerceAtLeast(1)).coerceIn(.03, .09)

private val numeric = Regex("[0-9]+(?:[.,:][0-9]+)*(?:%|％|公里|分钟|厘米|小时|公斤|秒|米|年|月|日)?")
private const val trailing = "，。！？、；：）】》」』”’…,.!?;:)]}"

/** Respect explicit newlines and prefer a complete decimal + unit on a new line. */
internal fun posterWrap(raw: String, fits: (String, Int, Int) -> Boolean): String {
    val iterator = BreakIterator.getCharacterInstance(Locale.CHINESE)
    return raw.replace("\r\n", "\n").replace('\r', '\n').trim().split('\n').joinToString("\n") { line ->
        iterator.setText(line)
        var start = 0
        var pos = 0
        var splitUntil = 0
        buildString {
            while (pos < line.length) {
                val cluster = iterator.following(pos).takeIf { it > pos } ?: line.length
                val number = if (pos >= splitUntil && line[pos] in '0'..'9') numeric.matchAt(line, pos) else null
                var next = number?.range?.last?.plus(1) ?: cluster
                if (next > cluster && !fits(line, pos, next)) {
                    splitUntil = next
                    next = cluster
                }
                while (next < line.length && line[next] in trailing) next++
                if (pos > start && !fits(line, start, next)) {
                    append(line, start, pos)
                    append('\n')
                    start = pos
                }
                pos = next
            }
            append(line, start, line.length)
        }
    }
}

@Composable
private fun PosterTile(look: PosterLook, chosen: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    val style = TextStyle(fontSize = 15.sp, lineHeight = (look.spacing * 15).sp, textAlign = TextAlign.Center,
        fontWeight = when (look.face) {
            TextFace.Heavy -> FontWeight.Black
            TextFace.Regular -> FontWeight.Normal
            else -> FontWeight.Bold
        }, shadow = if (look.shadow) Shadow(Color.Black, blurRadius = 6f) else null)
    Column(Modifier.clip(shape).clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().height(68.dp).clip(shape).background(ConcatColors.fieldActive)
            .then(if (chosen) Modifier.border(2.dp, ConcatColors.accent, shape) else Modifier),
            contentAlignment = Alignment.Center) {
            val sample = "今天跑了\n六公里"
            if (look.stroke.isNotEmpty()) Text(sample, color = colourOf(look.stroke),
                style = style.copy(drawStyle = Stroke(width = with(androidx.compose.ui.platform.LocalDensity.current) {
                    (if (look == PosterLook.Open) 1.4.dp else 2.8.dp).toPx()
                })))
            Text(sample, color = colourOf(look.ink), style = style, modifier = if (look.plate.isEmpty()) Modifier
                else Modifier.background(colourOf(look.plate.take(7)).copy(alpha = colourAlpha(look.plate)), RoundedCornerShape(5.dp)).padding(6.dp, 2.dp))
            if (chosen) Text("✓", Modifier.align(Alignment.TopEnd).background(ConcatColors.accent,
                RoundedCornerShape(bottomStart = 8.dp)).padding(horizontal = 4.dp), color = ConcatColors.onAccent, fontSize = 11.sp)
        }
        Text(look.label, color = if (chosen) ConcatColors.accent else ConcatColors.fg, fontSize = 12.sp,
            modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
internal fun PosterPanel(
    session: PosterSession, editor: EditorViewModel, content: String, duration: Double,
    available: Double, onDuration: (Double) -> Unit, onPick: (CopyEntry) -> Unit,
    applyLook: (PosterLook) -> Unit, onEdit: (String) -> Unit,
    onClose: () -> Unit, onSave: () -> Unit, canSave: Boolean,
    controls: @Composable ColumnScope.() -> Unit,
) {
    val focus = LocalFocusManager.current
    var time by remember { mutableStateOf(false) }
    fun page(name: String) {
        focus.clearFocus()
        if (name == "文案") {
            time = false
            session.picker.fromTitle(content)
            session.browsing = true
        } else session.page = name
    }
    fun ai() { focus.clearFocus(); session.onAI(content) }
    BackHandler(enabled = session.page == "调节" || time) {
        if (time) time = false else page(if (content.isBlank()) "文案" else "样式")
    }
    ToolPanel("大字报", onClose, modifier = Modifier.fillMaxHeight(), scroll = false,
        padding = PaddingValues(horizontal = 14.dp, vertical = 4.dp), actions = {
            for (name in listOf("文案", "样式", "调节")) {
                val selected = session.page == name
                Column(Modifier.width(58.dp).fillMaxHeight().clickable { page(name) },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Text(name, color = if (selected) ConcatColors.fg else ConcatColors.fgMuted,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal, fontSize = 15.sp)
                    Spacer(Modifier.height(4.dp))
                    Box(Modifier.width(24.dp).height(3.dp).background(if (selected) ConcatColors.accent else Color.Transparent))
                }
            }
        }) {
        when (session.page) {
            "样式" -> Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    CopyAction("编辑文案", Modifier.weight(1f)) { onEdit("文案") }
                    CopyAction(if (content.isBlank()) "AI 写文案" else "AI 改写", Modifier.weight(1f), true, click = ::ai)
                    CopyAction("字体", Modifier.weight(.8f)) { onEdit("字体") }
                    if (session.previous != null) CopyAction("还原", Modifier.weight(.7f)) {
                        val old = session.previous
                        if (old != null) onPick(CopyEntry("还原", old))
                    }
                }
                LazyVerticalGrid(GridCells.Fixed(3), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(PosterLook.entries) { item -> PosterTile(item, session.look == item) { applyLook(item) } }
                }
            }
            else -> Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp), content = controls)
        }
        if (time) ValueSlider("显示时长", duration.toFloat(), minOf(0.3f, available.toFloat())..available.toFloat(),
            { "%.1f 秒".format(it) }, onChange = { onDuration(it.toDouble()) })
        if (!canSave && content.isNotBlank()) Text("文字超出画面，请精简文案或缩小字号", color = ConcatColors.warn, fontSize = 12.sp)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (session.clipId == null) TextButton(onClick = { time = !time }, enabled = available > .3) {
                Text("%.1f 秒 ﹀".format(duration), color = ConcatColors.fg)
            }
            AccentButton(if (session.clipId == null) "加入时间线" else "保存修改", onSave, Modifier.weight(1f),
                enabled = canSave, height = 44.dp)
        }
    }
}

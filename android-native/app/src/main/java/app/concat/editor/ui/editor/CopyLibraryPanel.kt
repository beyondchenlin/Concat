// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class CopyPickerState {
    val list = LazyListState()
    var selection by mutableStateOf("")
        private set
    var selectionId by mutableStateOf("")
        private set
    var title by mutableStateOf("")

    fun choose(entry: CopyEntry?) {
        title = ""
        selection = entry?.text.orEmpty()
        selectionId = entry?.rowId.orEmpty()
    }

    fun fromTitle(text: String) {
        if (selection == text) return
        choose(null)
        title = text
    }
    fun selected(rows: List<CopyEntry>) = rows.firstOrNull { it.rowId == selectionId }

    var group by mutableStateOf("")
    var source by mutableStateOf("")
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    var reveal by mutableStateOf("")
    fun select(text: String) {
        choose(if (text.isEmpty()) null else CopyEntry("手写", text))
        reveal = selectionId
        query = ""
        searching = false
        source = ""
    }
}

private enum class Sheet { New, Manage, Delete, Edit, Group, Move, Create }

@Composable
private fun externalCopies(editor: EditorViewModel): List<CopyEntry>? {
    val app = LocalContext.current.applicationContext.concat
    val ui by editor.ui.collectAsStateWithLifecycle()
    val packs by app.copyLibrary.packs.collectAsStateWithLifecycle()
    val materials by app.materials.state.collectAsStateWithLifecycle()
    val clips = ui.view?.clips
    val media = ui.view?.media
    val external by produceState<List<CopyEntry>?>(null, clips, media, packs, materials.allWorks) {
        value = withContext(Dispatchers.Default) {
            val texts = clips.orEmpty().filter { it.text != null }.sortedBy { it.start }
            val paths = media.orEmpty().map { it.path }.toSet()
            buildList {
                val captions = texts.filter { it.caption }.joinToString("\n") { it.text.assistantString("content") }
                if (captions.isNotBlank()) add(CopyEntry("字幕", captions))
                texts.filterNot { it.caption }.forEach { add(CopyEntry("文本", it.text.assistantString("content"), it.id)) }
                packs.forEach { pack -> pack.lines.forEach { add(CopyEntry("文案包", it, pack.id)) } }
                materials.allWorks.sortedByDescending { it.localFile?.absolutePath in paths }.forEach {
                    if (it.studyDraft.isNotBlank()) add(CopyEntry("素材", it.studyDraft, it.key))
                    if (it.originalCaption.isNotBlank()) add(CopyEntry("素材", it.originalCaption, it.key))
                }
            }
        }
    }
    return external
}

@Composable
private fun CopyOption(icon: ImageVector, label: String, hint: String = "", danger: Boolean = false, onClick: () -> Unit) {
    val color = if (danger) Color(0xffff918f) else ConcatColors.fg
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ConcatIcon(icon, tint = color, size = 20.dp)
        Text(label, Modifier.weight(1f), color = color, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (hint.isNotBlank()) Text(hint, color = ConcatColors.fgMuted, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun CopyFilters(
    options: List<String>, selected: String, groups: Boolean, modifier: Modifier, pick: (String) -> Unit,
) {
    val list = rememberLazyListState()
    LaunchedEffect(selected, options) {
        val index = options.indexOf(selected)
        if (index >= 0 && list.layoutInfo.visibleItemsInfo.none {
            it.index == index && it.offset >= 0 && it.offset + it.size <= list.layoutInfo.viewportEndOffset
        }) list.scrollToItem(index)
    }
    LazyRow(modifier.height(42.dp), state = list, verticalAlignment = Alignment.CenterVertically) {
        itemsIndexed(options, key = { _, item -> item }) { _, item ->
            val active = selected == item
            Box(Modifier.clip(RoundedCornerShape(10.dp))
                .background(if (groups && active) ConcatColors.accentSoft else Color.Transparent)
                .clickable { pick(item) }.padding(horizontal = 11.dp, vertical = 8.dp)) {
                Text(item.ifBlank { if (groups) "全部分组" else "全部" },
                    color = if (active) ConcatColors.accent else ConcatColors.fgMuted,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                    fontSize = if (groups) 13.sp else 14.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun CopyRow(index: Int, entry: CopyEntry, chosen: Boolean, enabled: Boolean, hidden: Boolean,
                    select: () -> Unit, manage: () -> Unit) {
    val ink = if (chosen) ConcatColors.accent else ConcatColors.fg
    val summary = remember(entry) { entry.text.take(150).replace('\n', ' ').replace('\r', ' ') }
    val meta = remember(entry) {
        val series = if (entry.group.isBlank()) "" else entry.group.take(10) + " · 第 ${entry.episode} 篇　"
        series + entry.label + " · " + entry.text.codePointCount(0, entry.text.length) + " 字"
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp))
        .background(if (chosen) ConcatColors.accentSoft else Color.Transparent),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(enabled = enabled, onClick = select)
            .heightIn(min = 60.dp).padding(start = 6.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Box(Modifier.widthIn(min = 22.dp), contentAlignment = Alignment.Center) {
                if (chosen) Box(Modifier.size(18.dp).background(ConcatColors.accent, CircleShape),
                    contentAlignment = Alignment.Center) {
                    ConcatIcon(ConcatIcons.Check, tint = ConcatColors.onAccent, size = 14.dp, label = "已选中")
                } else Text((index + 1).toString().padStart(2, '0'), color = ConcatColors.fgMuted, fontSize = 12.sp)
            }
            Column(Modifier.weight(1f)) {
                Text(summary, fontSize = 15.sp, lineHeight = 21.sp, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(meta, fontSize = 11.sp, lineHeight = 17.sp, color = if (chosen) ink else ConcatColors.fgMuted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (hidden) TextButton(onClick = manage, enabled = enabled) { Text("恢复") }
        else IconAction(ConcatIcons.More, "管理第 ${index + 1} 条文案", manage, enabled = enabled,
            tint = ConcatColors.fgMuted, size = 19.dp, box = 44.dp)
    }
    if (!chosen) HorizontalDivider(Modifier.padding(horizontal = 8.dp), color = ConcatColors.line, thickness = .5.dp)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CopyPicker(
    editor: EditorViewModel, state: CopyPickerState, onUse: (CopyEntry) -> Unit, onAI: (String) -> Unit,
    onBack: (() -> Unit)? = null, versions: (() -> Unit)? = null, enabled: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val store = editor.copies
    var capture by editor.quickCopyDraft
    val book by store.book.collectAsStateWithLifecycle()
    var cloudOpen by remember { mutableStateOf(false) }
    if (cloudOpen) app.concat.editor.ui.projects.LibraryTransfers(store) { cloudOpen = false }
    val problem by store.problem.collectAsStateWithLifecycle()
    val sourcesReady = externalCopies(editor)
    val external = sourcesReady.orEmpty()
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var target by remember { mutableStateOf<CopyEntry?>(null) }
    var replace by remember { mutableStateOf<CopyEntry?>(null) }
    var origin by remember { mutableStateOf("手写") }
    var draft by remember { mutableStateOf("") }
    var original by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    var groupName by remember { mutableStateOf("") }
    var moving by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val undo by store.undo.collectAsStateWithLifecycle()
    val hidden = state.source == "已隐藏"
    var reading by remember { mutableStateOf(false) }
    var focusSearch by remember { mutableStateOf(false) }
    var loaded by remember(store) { mutableStateOf(false) }
    LaunchedEffect(store) { store.load().join(); loaded = true }
    val group = state.group
    val source = state.source
    val query = state.query
    // Do not offer the old rows with the new filter's actions while filtering.
    // Nor measure an empty lazy list when reattaching after the style picker.
    var result by remember(book, sourcesReady, group, source, query) { mutableStateOf<List<CopyEntry>?>(null) }
    LaunchedEffect(book, sourcesReady, group, source, query, loaded) {
        if (loaded && sourcesReady != null) {
            result = withContext(Dispatchers.Default) { copyRows(book, external, group, source, query) }
        }
    }
    val rows = result.orEmpty()
    val active = enabled && !saving && !reading && result != null
    val selected = remember(result, state.selectionId) { state.selected(rows) }
    LaunchedEffect(result, state.title) {
        if (state.title.isNotEmpty() && result != null) {
            state.choose(timelineCopy(rows, state.title))
            state.reveal = state.selectionId
        }
    }
    fun resetScroll() {
        state.reveal = ""
        scope.launch { state.list.scrollToItem(0) }
    }
    fun edit(entry: CopyEntry? = null, import: Boolean = false) {
        replace = entry?.takeUnless { it.external || import }
        origin = if (import) "导入" else "手写"
        draft = entry?.text.orEmpty()
        original = draft
        sheet = Sheet.Edit
    }
    val importTxt = rememberTxtImport({ reading = it }) { edit(it, true) }
    fun change(update: (CopyBook) -> CopyBook, done: () -> Unit) {
        if (!active) return
        saving = true
        scope.launch {
            try {
                if (store.change(update)) {
                    focus.clearFocus()
                    sheet = null
                    done()
                } else Toast.makeText(context, store.problem.value, Toast.LENGTH_LONG).show()
            } finally { saving = false }
        }
    }
    fun captureCopy() {
        val text = capture.ifEmpty { runCatching { context.concat.materials.readClipboardText() }.getOrDefault("") }.trim()
        if (text.isEmpty()) {
            Toast.makeText(context, "请先复制文案或在输入框中粘贴", Toast.LENGTH_SHORT).show()
            return
        }
        capture = text
        if (text.length > COPY_LIMIT) {
            Toast.makeText(context, "文案过长，请精简至 $COPY_LIMIT 字以内", Toast.LENGTH_LONG).show()
            return
        }
        val duplicate = book.rows.firstOrNull { it.text == text }
        if (duplicate != null) {
            focus.clearFocus()
            state.group = duplicate.group
            state.select(text)
            capture = ""
            Toast.makeText(context, "已有相同文案，已选中", Toast.LENGTH_SHORT).show()
        } else {
            val entry = CopyEntry("手写", text, group = state.group.takeUnless { it == "未分组" }.orEmpty())
            change({ it.put(entry) }) {
                state.select(text)
                capture = ""
            }
        }
    }
    fun dismiss() {
        if (saving) return
        if (sheet == Sheet.Edit && draft != original) confirm = true else sheet = null
    }
    fun endSearch() {
        state.searching = false
        state.query = ""
        focus.clearFocus()
        resetScroll()
    }
    fun goBack() { if (state.searching) endSearch() else if (enabled && !saving) onBack?.invoke() }
    BackHandler(enabled = onBack != null || state.searching) { goBack() }

    BoxWithConstraints(Modifier.fillMaxSize().background(ConcatColors.panel).imePadding()) {
        val compact = maxHeight < 400.dp
        val typing = maxHeight < 220.dp && WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
        LaunchedEffect(result, state.reveal, compact, typing) {
            if (result != null && state.reveal.isNotEmpty()) {
                val index = rows.indexOfFirst { it.rowId == state.reveal }
                if (index >= 0) {
                    state.list.scrollToItem(index + if (compact && !typing) 1 else 0)
                    state.reveal = ""
                }
            }
        }
        Column(Modifier.fillMaxSize()) {
            if (!typing) Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 6.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) IconAction(ConcatIcons.ChevronLeft, "返回", ::goBack)
                else Spacer(Modifier.width(9.dp))
                Text("文案库", color = ConcatColors.fg, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text("  ${rows.size} 条", Modifier.weight(1f), color = ConcatColors.fgMuted, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = { cloudOpen = true }, enabled = active) { Text("云同步") }
                if (versions != null) TextButton(onClick = versions, enabled = active) { Text("版本") }
                IconAction(ConcatIcons.Search, "搜索文案", {
                    if (state.searching) endSearch() else { focusSearch = true; state.searching = true }
                }, enabled = !reading && enabled, size = 20.dp, box = 44.dp)
                IconAction(ConcatIcons.Plus, "新建文案", { focus.clearFocus(); sheet = Sheet.New },
                    enabled = active, size = 22.dp, box = 44.dp)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp).heightIn(min = 44.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (reading) {
                    Text("正在读取 TXT…", color = ConcatColors.fgMuted)
                } else if (state.searching) {
                    val requester = remember { FocusRequester() }
                    LaunchedEffect(focusSearch) { if (focusSearch) { requester.requestFocus(); focusSearch = false } }
                    BasicTextField(state.query, { state.query = it; resetScroll() },
                        Modifier.weight(1f).focusRequester(requester).background(ConcatColors.launchRaised, RoundedCornerShape(12.dp))
                            .padding(10.dp), singleLine = true, cursorBrush = SolidColor(ConcatColors.accent),
                        textStyle = TextStyle(color = ConcatColors.fg, fontSize = 14.sp),
                        decorationBox = { field ->
                            Box { if (state.query.isEmpty()) Text("搜索文案正文", color = ConcatColors.fgMuted, fontSize = 14.sp); field() }
                        })
                    TextButton(onClick = ::endSearch) { Text("取消") }
                } else {
                    BasicTextField(capture, { capture = it },
                        Modifier.weight(1f).background(ConcatColors.launchRaised, RoundedCornerShape(12.dp))
                            .heightIn(min = 44.dp).padding(horizontal = 12.dp, vertical = 10.dp),
                        enabled = enabled && !saving, maxLines = if (compact) 1 else 3,
                        cursorBrush = SolidColor(ConcatColors.accent),
                        textStyle = TextStyle(color = ConcatColors.fg, fontSize = 14.sp),
                        decorationBox = { field ->
                            Box(contentAlignment = Alignment.CenterStart) {
                                if (capture.isEmpty()) Text("输入或粘贴文案", color = ConcatColors.fgMuted,
                                    fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                field()
                            }
                        })
                    AccentButton(if (capture.isEmpty()) "粘贴保存" else "保存文案",
                        ::captureCopy, enabled = active, height = 44.dp)
                }
            }
            val sources = remember(book.rows) {
                (listOf("", "手写", "AI 生成", "TXT 导入", "素材", "工程字幕", "工程文本", "工程版本") +
                    book.rows.map { it.label } + "已隐藏").distinct()
            }
            val filters: @Composable () -> Unit = {
                CopyFilters(sources, source, false, Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                    state.source = it
                    if (it == "已隐藏") state.group = ""
                    resetScroll()
                }
                if (!hidden) Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CopyFilters((listOf("", "未分组") + book.groups.keys).distinct(), group, true, Modifier.weight(1f)) {
                        state.group = it
                        resetScroll()
                    }
                    TextButton(onClick = { moving = false; sheet = Sheet.Group }, enabled = active) { Text("管理") }
                }
                if (problem.isNotBlank()) Text(problem, color = ConcatColors.warn, modifier = Modifier.padding(horizontal = 16.dp))
            }
            if (!compact) filters()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val empty: @Composable () -> Unit = {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(when {
                            hidden -> "没有隐藏的文案"
                            state.query.isNotBlank() || state.source.isNotEmpty() -> "没有匹配的文案"
                            state.group.isNotEmpty() -> "这个分组还没有文案"
                            else -> "在上方粘贴文案，或点 ＋ 导入"
                        }, Modifier.padding(12.dp), color = ConcatColors.fgMuted)
                        if (group.isNotBlank() || source.isNotBlank() || query.isNotBlank()) {
                            TextButton(onClick = { state.source = ""; state.group = ""; endSearch() }) { Text("清除筛选") }
                        }
                    }
                }
                if (result != null) LazyColumn(Modifier.fillMaxSize().padding(horizontal = 10.dp), state = state.list,
                    contentPadding = PaddingValues(bottom = if (undo != null) 64.dp else 8.dp)) {
                    if (compact && !typing) item(key = "copy-filters") { Column { filters() } }
                    if (rows.isEmpty() && compact) item { empty() }
                    itemsIndexed(rows, key = { _, e -> e.rowId }) { index, entry ->
                        CopyRow(index, entry, !hidden && entry == selected, active, hidden, select = {
                            focus.clearFocus()
                            if (!hidden) state.choose(entry)
                            else { target = entry; sheet = Sheet.Manage }
                        }, manage = {
                            focus.clearFocus()
                            if (hidden) change({ it.restore(entry, 0, external) }) { store.offerUndo(null) }
                            else { target = entry; sheet = Sheet.Manage }
                        })
                    }
                }
                if (!compact && result != null && rows.isEmpty()) Box(Modifier.align(Alignment.Center)) { empty() }
                undo?.let { action ->
                    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(12.dp)
                        .background(ConcatColors.launchRaised, RoundedCornerShape(12.dp)).padding(start = 16.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(if (action.row.external) "已隐藏文案" else "已删除文案", Modifier.weight(1f), color = ConcatColors.fg)
                        TextButton(enabled = active, onClick = {
                            change({ it.restore(action.row, action.index, external) }) {
                                if (action.chosen && state.selection.isBlank()) state.choose(action.row)
                                store.offerUndo(null)
                            }
                        }) { Text("撤销", color = ConcatColors.accent) }
                    }
                }
            }
            if (!typing) HorizontalDivider(color = ConcatColors.line)
            if (!typing) Row(Modifier.fillMaxWidth().padding(16.dp, if (compact) 4.dp else 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (hidden) AccentButton("返回全部文案", { state.source = ""; resetScroll() }, Modifier.weight(1f))
                else {
                    val usable = active && selected != null
                    TextButton(onClick = { edit(selected) }, enabled = usable, modifier = Modifier.weight(.72f)
                        .height(46.dp).background(ConcatColors.launchRaised, CircleShape)) {
                        Text(if (selected?.external == true) "复制后编辑" else "编辑文案",
                            color = if (usable) ConcatColors.fg else ConcatColors.fgMuted)
                    }
                    AccentButton(if (versions == null) "选样式  ›" else "做大字报  ›", {
                        focus.clearFocus()
                        selected?.let(onUse)
                    }, Modifier.weight(1f), enabled = usable, height = 46.dp)
                }
            }
        }
    }

    val current = sheet ?: return
    val entry = target
    val title = when (current) {
        Sheet.New -> "新建文案"
        Sheet.Group -> "选择分组"
        Sheet.Move -> "移入分组"
        Sheet.Create -> "新建分组"
        Sheet.Manage -> "文案管理"
        Sheet.Delete -> if (entry?.external == true) "隐藏这条文案？" else "删除这条文案？"
        Sheet.Edit -> if (replace == null) "新建文案" else "编辑文案"
    }
    val dirty = current == Sheet.Edit && original != draft
    val veto by rememberUpdatedState(dirty || saving)
    val modal = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || !veto })
    ModalBottomSheet(onDismissRequest = ::dismiss, sheetState = modal, containerColor = ConcatColors.launchPanel,
        contentColor = ConcatColors.fg, dragHandle = null) {
        BackHandler(enabled = dirty) { dismiss() }
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 18.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(39.dp, 4.dp)
                .background(ConcatColors.lineStrong, CircleShape))
            Row(Modifier.fillMaxWidth().height(50.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                IconAction(ConcatIcons.Close, "关闭", ::dismiss)
            }
            if ((current == Sheet.Manage || current == Sheet.Delete) && entry != null) {
                Text(entry.text, Modifier.fillMaxWidth().heightIn(max = 190.dp)
                    .background(ConcatColors.launchRaised, RoundedCornerShape(12.dp))
                    .verticalScroll(rememberScrollState()).padding(12.dp), fontSize = 15.sp, lineHeight = 23.sp)
                Spacer(Modifier.height(8.dp))
            }
            when (current) {
                Sheet.New -> {
                    CopyOption(ConcatIcons.TextMark, "输入或粘贴") { edit() }
                    CopyOption(ConcatIcons.Import, "导入 TXT", "一个文件一条") { sheet = null; importTxt() }
                    CopyOption(ConcatIcons.Sparkle, "AI 生成") { sheet = null; onAI("") }
                }
                Sheet.Manage -> if (entry != null) {
                    if (hidden) CopyOption(ConcatIcons.Check, "恢复显示") {
                        change({ it.restore(entry, 0, external) }) { store.offerUndo(null) }
                    } else {
                        CopyOption(ConcatIcons.TextMark, if (entry.external) "复制后编辑" else "编辑文案", entry.label) { edit(entry) }
                        CopyOption(ConcatIcons.Sparkle, "AI 改写", "保留原文") { sheet = null; onAI(entry.text) }
                        if (!entry.external) CopyOption(ConcatIcons.Folder, "移入分组", entry.group.take(10)) {
                            moving = true
                            sheet = Sheet.Move
                        }
                        CopyOption(ConcatIcons.Trash, if (entry.external) "在列表中隐藏" else "删除文案",
                            danger = true) { sheet = Sheet.Delete }
                    }
                }
                Sheet.Delete -> if (entry != null) {
                    Text(if (entry.external) "仅从文案列表隐藏，可在来源栏的「已隐藏」恢复。"
                        else "仅从文案库移除，已添加到时间线的文字不受影响。", color = ConcatColors.fgMuted, fontSize = 13.sp)
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(onClick = ::dismiss, enabled = active, modifier = Modifier.weight(1f)) { Text("取消") }
                        Button(onClick = {
                            val action = UndoCopy(entry, book.rows.indexOf(entry), entry == selected)
                            change({ it.remove(entry) }) {
                                if (action.chosen) state.choose(null)
                                store.offerUndo(action)
                            }
                        }, enabled = active, modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xffff918f), contentColor = Color(0xff331313))) {
                            Text(if (entry.external) "确认隐藏" else "确认删除")
                        }
                    }
                }
                Sheet.Edit -> {
                    val requester = remember { FocusRequester() }
                    LaunchedEffect(Unit) { requester.requestFocus() }
                    OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth().focusRequester(requester),
                        enabled = active, placeholder = { Text("在这里输入或粘贴文案…") }, minLines = 4, maxLines = 8)
                    Text(when {
                        draft.length > COPY_LIMIT -> "文案过长，请精简至 $COPY_LIMIT 字以内"
                        replace != null -> "只更新文案库，已上屏文字不会改变"
                        else -> "保存到「${state.group.ifBlank { "未分组" }}」"
                    }, color = ConcatColors.fgMuted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 10.dp))
                    AccentButton(if (replace == null) "保存并选中" else "保存修改", {
                        val value = draft.trim()
                        val old = replace
                        val next = old?.copy(text = value) ?: CopyEntry(origin, value, group = state.group.takeUnless { it == "未分组" }.orEmpty())
                        val duplicate = book.rows.firstOrNull { it.text == value }
                        if (old == null && duplicate?.automatic == true) {
                            change({ it.saveExplicitly(duplicate) }) {
                                state.group = duplicate.group
                                state.select(value)
                            }
                        } else if (old == null && duplicate != null) {
                            state.group = duplicate.group
                            state.select(value)
                            sheet = null
                            Toast.makeText(context, "已有相同文案，已选中", Toast.LENGTH_SHORT).show()
                        } else change({ it.put(next, old) }) {
                            if (old != null && state.group != old.group) state.group = ""
                            state.select(value)
                        }
                    }, Modifier.fillMaxWidth(), enabled = active && draft.isNotBlank() && draft.length <= COPY_LIMIT)
                }
                Sheet.Group, Sheet.Move -> {
                    val counts = remember(book.rows) { book.rows.groupingBy { it.group }.eachCount() }
                    CopyOption(ConcatIcons.Plus, "新建分组") { groupName = ""; sheet = Sheet.Create }
                    if (!moving) CopyOption(ConcatIcons.Folder, "全部分组") {
                        state.group = ""; resetScroll(); sheet = null
                    }
                    (book.groups.keys + "").forEach { group ->
                        val name = group.ifBlank { "未分组" }
                        val chosen = if (moving) group == entry?.group else name == state.group
                        CopyOption(if (chosen) ConcatIcons.Check else ConcatIcons.Folder, name,
                            if (group.isBlank()) "" else "${counts[group] ?: 0} 条") {
                            if (moving && entry != null) {
                                change({ it.put(entry.copy(group = group), entry) }) {
                                    if (state.group.isNotBlank()) state.group = name
                                    state.select(entry.text)
                                }
                            } else {
                                state.group = name
                                resetScroll()
                                sheet = null
                            }
                        }
                    }
                }
                Sheet.Create -> {
                    OutlinedTextField(groupName, { groupName = it.take(24) }, Modifier.fillMaxWidth(),
                        singleLine = true, placeholder = { Text("例如，夜跑日记") })
                    Spacer(Modifier.height(16.dp))
                    AccentButton(if (moving) "新建并移入" else "新建分组", {
                        val group = groupName.trim()
                        change({ base ->
                            val created = base.create(group)
                            if (moving && entry != null) created.put(entry.copy(group = group), entry) else created
                        }) {
                            state.group = group
                            state.select(if (moving) entry?.text.orEmpty() else "")
                            resetScroll()
                        }
                    }, Modifier.fillMaxWidth(), enabled = active && groupName.isNotBlank())
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, containerColor = ConcatColors.launchRaised,
        title = { Text("放弃这次修改？") }, text = { Text("未保存的文字会丢失。") },
        confirmButton = { TextButton(onClick = { confirm = false; sheet = null }) { Text("放弃修改") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("继续编辑") } },
    )
}

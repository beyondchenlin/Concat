// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.concat.editor.engine.AssistantBridge
import app.concat.editor.settings.MobileLocale
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

private const val DEFAULT_REWRITE = "口语自然，保留关键信息和数字，适合短视频大字报"

internal enum class WritingPage { List, Edit, Generate, Versions }

internal class WritingState {
    val picker = CopyPickerState()
    var page by mutableStateOf(WritingPage.List)
    var entry by mutableStateOf(CopyEntry("手写", ""))
    var body by mutableStateOf("")
    var instruction by mutableStateOf("")
    var result by mutableStateOf<List<CopyEntry>>(emptyList())
    var waitingFor by mutableStateOf<Set<String>?>(null)

    var saving by mutableStateOf(false)
    var saveError by mutableStateOf("")
    var confirmDiscard by mutableStateOf(false)
    private var fromEdit by mutableStateOf(false)
    private var previousPage by mutableStateOf(WritingPage.List)
    val rewriting get() = fromEdit || entry.text.isNotBlank()
    private var initialInstruction by mutableStateOf("")
    val promptEdited get() = page != WritingPage.List && result.isEmpty() &&
        instruction.isNotBlank() && instruction != initialInstruction
    val edited get() = page != WritingPage.List && (promptEdited || (body.isNotBlank() && body != entry.text))

    fun versions() {
        previousPage = page
        page = WritingPage.Versions
    }

    fun rewrite() {
        fromEdit = true
        instruction = DEFAULT_REWRITE
        initialInstruction = instruction
        result = emptyList()
        waitingFor = null
        page = WritingPage.Generate
    }

    fun back() {
        if (saving) return
        when {
            page == WritingPage.Versions -> page = previousPage
            promptEdited -> confirmDiscard = true
            page == WritingPage.Generate && (fromEdit || edited) -> page = WritingPage.Edit
            edited -> confirmDiscard = true
            else -> page = WritingPage.List
        }
    }

    fun open(copy: CopyEntry, generate: Boolean = false) {
        fromEdit = false
        saveError = ""
        confirmDiscard = false
        entry = copy
        body = copy.text
        instruction = if (body.isNotBlank()) DEFAULT_REWRITE else ""
        initialInstruction = instruction
        result = emptyList()
        waitingFor = null
        page = if (generate) WritingPage.Generate else WritingPage.Edit
    }
    fun current() = if (entry.text == body.trim()) entry else CopyEntry("手写", body.trim())
}

internal fun posterInstruction(request: String): String =
    request.trim() + "\n请给出三个独立版本，分别偏口语、精简、换开头。每版尽量用四至七行短句，" +
        "只输出正文，各版之间单独一行写 $COPY_SEPARATOR ，不要标题、编号或说明。"

/** Read only recent native results for this project. Older versions remain
 * available through the native inspect/adopt actions in the versions view. */
@Composable
internal fun BindWritingCopies(
    bridge: AssistantBridge, model: AssistantPanelModel, editor: EditorViewModel, hub: WritingState,
) {
    val history = model.history
    val cache = remember(model) { mutableMapOf<String, List<CopyEntry>>() }
    LaunchedEffect(history, model.ready, model.writingOpen) {
        if (!model.writingOpen || !model.ready || !history.has("versions")) return@LaunchedEffect
        val candidates = history.optJSONArray("candidates").assistantObjects().asReversed()
        val versions = history.optJSONArray("versions").assistantObjects().asReversed()
        val wanted = hub.waitingFor
        val incoming = candidates.firstOrNull { wanted != null && it.optString("id") !in wanted }?.optString("id")
        val keys = candidates.take(10).map { "ai:" + it.getString("id") } +
            versions.take(10).map { "v:" + it.getString("version") }
        cache.keys.retainAll(keys.toSet())
        for (key in keys) {
            if (key in cache) continue
            try {
                val rows = withContext(Dispatchers.IO) {
                    val id = key.substringAfter(':')
                    if (key.startsWith("ai:")) candidateCopies(id, bridge.candidateText(id))
                    else listOf(CopyEntry("版本 $id", bridge.versionText(id.toULong()), key))
                }
                cache[key] = rows.filter { it.text.length <= COPY_LIMIT }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* A closed session can be reconnected from the assistant. */ }
        }
        val results = cache["ai:$incoming"].orEmpty()
        if (incoming != null && results.isNotEmpty() && hub.waitingFor == wanted) {
            hub.result = results
            hub.waitingFor = null
        }
        editor.copies.merge(keys.flatMap { cache[it].orEmpty() })
    }
}

@Composable
internal fun WritingHub(
    state: WritingState, editor: EditorViewModel, model: AssistantPanelModel, locale: MobileLocale,
    blocked: Boolean, onUse: (CopyEntry) -> Unit, onSettings: () -> Unit, send: (SendIntent) -> Unit,
    versions: @Composable ColumnScope.() -> Unit,
) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    fun saveDraft() {
        if (state.saving) return
        state.saving = true
        state.saveError = ""
        val value = state.current()
        scope.launch {
            try {
                if (editor.copies.save(value)) {
                    focus.clearFocus()
                    state.picker.group = ""
                    state.picker.select(value.text)
                    state.page = WritingPage.List
                } else state.saveError = editor.copies.problem.value.ifBlank { "保存失败，请重试" }
            } finally { state.saving = false }
        }
    }
    if (state.confirmDiscard && state.promptEdited) androidx.compose.material3.AlertDialog(
        onDismissRequest = { state.confirmDiscard = false },
        containerColor = ConcatColors.launchRaised,
        title = { Text("放弃这次输入？") },
        text = { Text("尚未提交的要求和本次编辑的内容将丢失。") },
        confirmButton = { TextButton(onClick = {
            state.confirmDiscard = false
            state.page = WritingPage.List
        }) { Text("放弃修改") } },
        dismissButton = { TextButton(onClick = { state.confirmDiscard = false }) { Text("继续编辑") } },
    ) else if (state.confirmDiscard) androidx.compose.material3.AlertDialog(
        onDismissRequest = { state.confirmDiscard = false },
        containerColor = ConcatColors.launchRaised,
        title = { Text("保留这次修改？") },
        text = { Text("另存新稿不会覆盖原文。") },
        confirmButton = { TextButton(onClick = {
            state.confirmDiscard = false
            state.page = WritingPage.Edit
            saveDraft()
        }) { Text("另存新稿") } },
        dismissButton = { TextButton(onClick = {
            state.confirmDiscard = false
            state.page = WritingPage.List
        }) { Text("放弃修改") } },
    )
    fun use(entry: CopyEntry) {
        if (blocked || entry.text.isBlank()) return
        focus.clearFocus()
        state.page = WritingPage.List
        onUse(entry)
    }
    val listing = state.page == WritingPage.List
    Column(Modifier.fillMaxSize().then(if (listing) Modifier else Modifier.padding(horizontal = 14.dp, vertical = 8.dp)),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.page == WritingPage.List) {
            Box(Modifier.weight(1f)) {
                CopyPicker(editor, state.picker, ::use, onAI = { state.open(CopyEntry("手写", it), true) },
                    versions = { state.versions() }, enabled = !blocked)
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconAction(ConcatIcons.ChevronLeft, "返回文案列表", {
                    focus.clearFocus()
                    if (!blocked) state.back()
                }, box = 34.dp)
                Text(when (state.page) {
                    WritingPage.Versions -> "文案版本和剪辑依据"
                    WritingPage.Generate -> if (state.result.isNotEmpty()) "选择一稿做大字报" else if (!state.rewriting) "AI 写文案" else "AI 改写"
                    else -> "编辑文案"
                }, color = ConcatColors.fg)
                Spacer(Modifier.weight(1f))
                if (state.page == WritingPage.Generate && model.selectedModel != null)
                    Text(model.selectedModel.assistantString("label").take(14), color = ConcatColors.fgMuted, fontSize = 12.sp, maxLines = 1)
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state.page) {
                    WritingPage.Versions -> versions()
                    WritingPage.Edit -> {
                        OutlinedTextField(state.body, { state.body = it }, Modifier.fillMaxWidth(),
                            enabled = !blocked, placeholder = { Text("输入或粘贴文案，回车换行") }, minLines = 4, maxLines = 8)
                        if (state.saveError.isNotBlank()) Text(state.saveError, color = ConcatColors.warn)
                        if (state.body.length > COPY_LIMIT) Text("文案过长，请精简后再保存", color = ConcatColors.warn)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PasteAction(Modifier.weight(1f)) { if (!blocked) state.body = it.text }
                            CopyAction("另存新稿", Modifier.weight(1f), enabled = !blocked && state.body.isNotBlank() && state.body.length <= COPY_LIMIT) {
                                saveDraft()
                            }
                            CopyAction("AI 改写", Modifier.weight(1f), true, !blocked && state.body.isNotBlank()) {
                                state.rewrite()
                            }
                        }
                    }
                    WritingPage.Generate -> {
                        val rewrite = state.rewriting
                        if (state.result.isNotEmpty()) {
                            state.result.forEachIndexed { index, item ->
                                Text("候选 ${index + 1}", color = ConcatColors.accent, fontSize = 12.sp)
                                Text(item.text, color = ConcatColors.fg, fontSize = 15.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    CopyAction("先编辑", Modifier.weight(1f), enabled = !blocked) { state.open(item) }
                                    CopyAction("做大字报", Modifier.weight(1f), true, !blocked) { use(item) }
                                }
                            }
                            TextButton(onClick = { state.result = emptyList() }) { Text("调整要求，重新生成") }
                        } else {
                            if (rewrite) OutlinedTextField(state.body, { state.body = it }, Modifier.fillMaxWidth(),
                                enabled = !blocked, label = { Text("原文") }, maxLines = 4)
                            OutlinedTextField(state.instruction, { state.instruction = it }, Modifier.fillMaxWidth(),
                                enabled = !blocked, label = { Text(if (rewrite) "改写要求" else "主题和要求") },
                                placeholder = { Text("例如，写一段轻松的晨跑日记") }, minLines = 2, maxLines = 4)
                            val source = (if (rewrite) state.body else state.instruction).trim()
                            val request = posterInstruction(state.instruction)
                            when {
                                model.dirty && model.text != source -> {
                                    Text("另有未保存的文案，请先在版本中保存或放弃修改。", color = ConcatColors.warn)
                                    TextButton(onClick = { state.versions() }) { Text("查看草稿") }
                                }
                                !model.ready && !blocked -> TextButton(onClick = model::connect) { Text("重新连接智能助手") }
                                model.selectedModel == null && !blocked -> {
                                    Text("尚未配置 AI 模型。手动编辑和导入仍可用。", color = ConcatColors.fgMuted)
                                    TextButton(onClick = onSettings) { Text(locale.text("agent.configureModel")) }
                                }
                                request.toByteArray().size > 8192 -> Text("要求太长，请缩短后再生成。", color = ConcatColors.warn)
                                else -> {
                                    Text("提交时将原文或主题另存为工程版本，发送给所选模型。候选不会自动替换原稿。", color = ConcatColors.fgMuted, fontSize = 12.sp)
                                    AccentButton(if (rewrite) "改写文案" else "生成文案", {
                                        val intent = model.prepareSend(false, true, request, rewrite)
                                        if (intent != null) {
                                            state.waitingFor = model.history.optJSONArray("candidates").assistantObjects().map { it.optString("id") }.toSet()
                                            send(intent.copy(posterSource = source))
                                        }
                                    }, Modifier.fillMaxWidth(), enabled = model.canSend && !blocked && source.isNotEmpty() && state.instruction.isNotBlank())
                                }
                            }
                            if (model.writingError.isNotEmpty()) Text(locale.text(model.writingError), color = ConcatColors.warn)
                        }
                    }
                    else -> Unit
                }
            }
            if (state.page == WritingPage.Edit) AccentButton("做大字报", { use(state.current()) },
                Modifier.fillMaxWidth(), enabled = !blocked && state.body.isNotBlank())
        }
        if (model.running) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(locale.text("script.generating"), color = ConcatColors.fgMuted)
            TextButton(onClick = { model.stop() }) { Text(locale.text("agent.stop")) }
        }
        if (model.error.isNotBlank()) Text(locale.text(model.error), color = ConcatColors.warn, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

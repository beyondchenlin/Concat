// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.concat.editor.api.MediaItem
import app.concat.editor.engine.AssistantBridge
import kotlinx.coroutines.launch
import app.concat.editor.settings.MobileLocale
import app.concat.editor.ui.settings.ModelConnectionsScreen
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing

/** A modal sheet in the editor Activity. The native editor stays mounted;
 * resizing and idle collapse are presentation-only. The existing native
 * owner still validates each task and edit against the actual project. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AssistantPanel(
    bridge: AssistantBridge,
    path: String,
    media: List<MediaItem>,
    locale: MobileLocale,
    visible: Boolean,
    editor: EditorViewModel,
    posterRequest: String?,
    onRequestRead: () -> Unit,
    onPoster: (CopyEntry) -> Unit,
    onNativeEdit: () -> Unit,
    onExitBlocked: (Boolean) -> Unit,
    onOpenRequired: () -> Unit,
    onClosed: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val currentEdit by rememberUpdatedState(onNativeEdit)
    val model = remember(bridge, path, locale.code) { AssistantPanelModel(bridge, path, locale, scope) { currentEdit() } }
    var editMode by rememberSaveable(path) { mutableStateOf(false) }
    var writing by rememberSaveable(path) { mutableStateOf(false) }
    val hub = remember(editor) { WritingState() }
    BindWritingCopies(bridge, model, editor, hub)
    var instructions by rememberSaveable(path) { mutableStateOf("") }
    var send by remember { mutableStateOf<SendIntent?>(null) }
    var fullAccess by remember { mutableStateOf(false) }
    var discardDraft by remember { mutableStateOf(false) }
    var recover by remember { mutableStateOf<Pair<String,String>?>(null) }
    var settingsRequested by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    var expanded by rememberSaveable(path) { mutableStateOf(false) }
    var dragPixels by remember { mutableFloatStateOf(0f) }
    var composerHeight by rememberSaveable(path) { mutableFloatStateOf(66f) }
    var field by remember(path) { mutableStateOf(TextFieldValue(model.input, TextRange(model.input.length))) }
    var menu by remember { mutableStateOf<AssistantMenu?>(null) }
    var dismissedCompletion by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var importing by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf("") }
    var sendHelp by remember { mutableStateOf(false) }
    val scroll = rememberLazyListState()
    val editorUi by editor.ui.collectAsStateWithLifecycle()
    val currentClosed by rememberUpdatedState(onClosed)
    val currentExitGuard by rememberUpdatedState(onExitBlocked)
    val pendingApproval = model.runtime.optJSONObject("permission").assistantString("pendingId").isNotEmpty()
    val interactionBlocked = importing || hub.saving || model.busy || model.running || model.awaitingAdmission || model.stopping || model.pendingWrites != 0 || pendingApproval || settingsRequested
    val exitBlocked = interactionBlocked || model.dirty || hub.edited
    LaunchedEffect(exitBlocked) { currentExitGuard(exitBlocked) }
    val currentOpenRequired by rememberUpdatedState(onOpenRequired)
    LaunchedEffect(pendingApproval) {
        if (pendingApproval) {
            writing = false
            model.leaveWriting()
            menu = null
            send = null
            fullAccess = false
            if (!visible) currentOpenRequired()
        }
    }
    LaunchedEffect(model, visible) {
        if (visible) model.openPresentation()
        else { expanded = false; dragPixels = 0f; menu = null; sendHelp = false
            dismissedCompletion = field.text to field.selection.end }
    }
    // Remain subscribed while hidden. The native editor-close path, not a
    // visual collapse, stops the exact bound runtime.
    LaunchedEffect(model) { model.observe() }
    LaunchedEffect(model.showRecoveryReview, model.recoverySnapshotId) {
        if (recover?.let { !model.isCurrentRecovery(it.first) } == true) recover = null
    }
    LaunchedEffect(model.input) {
        if (field.text != model.input) field = TextFieldValue(model.input, TextRange(model.input.length))
    }
    LaunchedEffect(model.phase, model.runtime.optBoolean("released"), settingsRequested) {
        if (settingsRequested && (model.runtime.optBoolean("released") || model.phase == "disconnected")) {
            settingsRequested = false; settingsOpen = true
        }
    }
    LaunchedEffect(visible, posterRequest, model, pendingApproval) {
        if (visible && posterRequest != null && !pendingApproval) {
            writing = true
            hub.open(CopyEntry("手写", posterRequest), generate = true)
            model.openWriting()
            onRequestRead()
        }
    }
    val focus = LocalFocusManager.current
    fun changeField(value: TextFieldValue) {
        if (value.text.toByteArray(Charsets.UTF_8).size > 256 * 1024) return
        field = value
        if (model.input != value.text) model.typeInput(value.text)
        dismissedCompletion = null
        menu = null
        sendHelp = false
    }
    fun hideCompletion() {
        dismissedCompletion = field.text to field.selection.end
        menu = null
    }
    fun close() {
        // Hiding an idle assistant preserves input, manuscript, transcript,
        // model grant and runtime. Never hide active writes or an approval.
        if (interactionBlocked) return
        if (hub.edited) {
            writing = true
            hub.confirmDiscard = true
            return
        }
        hideCompletion()
        focus.clearFocus()
        currentClosed()
    }
    fun showSettings() {
        if (interactionBlocked) return
        hideCompletion()
        focus.clearFocus()
        model.revokeGrant()
        if (model.phase == "disconnected" || model.runtime.optBoolean("released")) settingsOpen = true
        else {
            settingsRequested = true
            model.stop(failed = { settingsRequested = false })
        }
    }
    fun openWriting() {
        if (interactionBlocked) return
        hideCompletion(); focus.clearFocus()
        writing = true
        model.openWriting()
    }
    fun openChat() {
        if (interactionBlocked) return
        if (hub.edited) {
            hub.confirmDiscard = true
            return
        }
        hideCompletion(); focus.clearFocus()
        writing = false
        model.leaveWriting()
    }
    fun requestSend(intent: SendIntent?) {
        if (intent == null) { sendHelp = true; return }
        hideCompletion()
        focus.clearFocus()
        if (model.granted) model.send(intent) else send = intent
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && !interactionBlocked && !editorUi.busy) {
            importing = true; importError = ""
            editor.importAssistantMedia(uris.take((50 - model.references.size).coerceAtLeast(0))) { ids, error ->
                model.changeReferences(model.references + ids)
                importError = error.orEmpty()
                importing = false
            }
        }
    }
    val token = if (!writing && !interactionBlocked && !model.showStartupSpinner && field.composition == null &&
        field.selection.collapsed && dismissedCompletion != (field.text to field.selection.end) && menu == null)
        AssistantComposerLogic.find(field.text, field.selection.end) else null
    fun replaceToken(chosen: AssistantComposerLogic.Token, replacement: String): Boolean {
        val next = AssistantComposerLogic.replace(field.text, field.selection.end, chosen, replacement) ?: return false
        changeField(TextFieldValue(next, TextRange(chosen.start + replacement.length)))
        return true
    }
    fun chooseCommand(chosen: AssistantComposerLogic.Token, command: String) {
        if (interactionBlocked) return
        if (command == "media") { replaceToken(chosen, "@"); return }
        if (!replaceToken(chosen, "")) return
        hideCompletion()
        when (command) {
            "model" -> showSettings()
            "script" -> { model.openWriting(); menu = AssistantMenu.Script }
        }
    }
    fun pickReference(chosen: AssistantComposerLogic.Token, item: MediaItem) {
        if (interactionBlocked) return
        if (model.references.size >= 50 && item.id !in model.references) return
        if (!media.any { it.id == item.id }) return
        if (replaceToken(chosen, "")) model.changeReferences(model.references + item.id)
    }

    if (!visible) return
    BackHandler {
        when {
            settingsOpen -> { settingsOpen = false; model.connect() }
            send != null -> send = null
            fullAccess -> fullAccess = false
            recover != null -> recover = null
            discardDraft -> discardDraft = false
            model.inspection != null -> model.inspection = null
            menu != null || token != null -> hideCompletion()
            writing && hub.page != WritingPage.List -> if (!interactionBlocked) hub.back()
            writing -> openChat()
            else -> close()
        }
    }
    // Keep confirmation in the editor window. Remove the interactive assistant
    // underneath it so focus and accessibility cannot reach the composer.
    if (fullAccess && !pendingApproval && !settingsOpen) {
        FullAccessConfirmation(locale, enabled = model.ready && !interactionBlocked,
            onCancel = { fullAccess = false },
            onConfirm = { fullAccess = false; model.permission(2) })
        return
    }
    val hasPrompt = !settingsOpen && (send != null || recover != null ||
        discardDraft || model.inspection != null)
    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
      val forcedFull = writing || hasPrompt || settingsOpen || settingsRequested || maxHeight < 360.dp
      val full = expanded || forcedFull
      val density = LocalDensity.current
      val settled = AssistantOverlayGeometry.sheetHeight(maxHeight.value, full)
      val sheetHeight = (settled - with(density) { dragPixels.toDp().value })
          .coerceIn(0f, maxHeight.value).dp
      LaunchedEffect(maxHeight, forcedFull, expanded) { dragPixels = 0f }
      Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.15f))
          .pointerInput(interactionBlocked, hasPrompt, settingsOpen) {
              detectTapGestures { if (!interactionBlocked && !hasPrompt && !settingsOpen) close() }
          })
      val shape = RoundedCornerShape(topStart = if (full) 0.dp else 18.dp, topEnd = if (full) 0.dp else 18.dp)
      Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(sheetHeight)
          .clip(shape).background(ConcatColors.panel).border(1.dp, ConcatColors.lineStrong, shape)
          .testTag("bkcut.assistant.sheet")) {
      if (settingsRequested) {
        // No new command, settings action or hidden manual edit may race
        // the native shutdown acknowledgement.
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(Modifier.size(28.dp))
            Spacer(Modifier.height(8.dp))
            Text(locale.text("agent.stopping"), color = ConcatColors.fgMuted)
        }
      } else if (!hasPrompt) {
        if (settingsOpen) {
            ModelConnectionsScreen(onBack = { settingsOpen = false; model.connect() })
        } else {
          Column(Modifier.fillMaxSize()) {
            val toggle = { if (!forcedFull) { expanded = !expanded; focus.clearFocus() } }
            val onToggle by rememberUpdatedState(toggle)
            val onCollapse by rememberUpdatedState(::close)
            val canDrag = !forcedFull
            val threshold = with(density) { 64.dp.toPx() }
            val collapseThreshold = with(density) { 80.dp.toPx() }
            val currentExpanded by rememberUpdatedState(expanded)
            val currentProtected by rememberUpdatedState(interactionBlocked)
            Column(Modifier.fillMaxWidth().height(64.dp)
                .pointerInput(canDrag, threshold, collapseThreshold) {
                    if (!canDrag) return@pointerInput
                    var distance = 0f
                    detectVerticalDragGestures(
                        onDragStart = { distance = 0f },
                        onDragCancel = { dragPixels = 0f },
                        onDragEnd = {
                            dragPixels = 0f
                            when {
                                distance < -threshold -> expanded = true
                                currentExpanded && distance > threshold -> expanded = false
                                !currentExpanded && distance > collapseThreshold && !currentProtected -> onCollapse()
                            }
                        },
                    ) { change, delta -> change.consume(); distance += delta; dragPixels = distance }
                }) {
                Box(Modifier.fillMaxWidth().height(16.dp)
                    .testTag("bkcut.assistant.handle")
                    .clickable(enabled = canDrag, role = Role.Button,
                        onClickLabel = locale.text(if (full) "bkcut.mobile.leaveFullScreen" else "bkcut.mobile.fullScreen")) { onToggle() },
                    contentAlignment = Alignment.Center) {
                    Box(Modifier.width(36.dp).height(4.dp)
                        .clip(RoundedCornerShape(2.dp)).background(ConcatColors.lineStrong))
                }
                Row(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(locale.text("agent.assistant"),
                        color = ConcatColors.fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).heightIn(min = 44.dp)
                            .testTag("bkcut.assistant.resize").clickable(enabled = canDrag,
                                onClickLabel = locale.text(if (full) "bkcut.mobile.leaveFullScreen" else "bkcut.mobile.fullScreen")) { onToggle() }
                            .wrapContentHeight(Alignment.CenterVertically))
                    for (tab in listOf(false, true)) {
                        Column(Modifier.width(54.dp).height(44.dp).clickable(enabled = !interactionBlocked) {
                            if (tab != writing) { if (tab) openWriting() else openChat() }
                        }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            Text(locale.text(if (tab) "script.title" else "agent.chat"), fontSize = 14.sp,
                                color = if (tab == writing) ConcatColors.fg else ConcatColors.fgMuted,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(4.dp))
                            Box(Modifier.width(22.dp).height(3.dp).background(if (tab == writing) ConcatColors.accent else Color.Transparent))
                        }
                    }
                    IconAction(ConcatIcons.Settings, locale.text("agent.modelSettings"), ::showSettings,
                        enabled = !interactionBlocked, box = 44.dp, tint = ConcatColors.fgMuted, size = 18.dp)
                    IconAction(ConcatIcons.ChevronDown, locale.text("agent.collapseAssistant"), ::close,
                        enabled = !interactionBlocked, box = 44.dp, tint = ConcatColors.fgMuted, size = 18.dp,
                        modifier = Modifier.testTag("bkcut.assistant.collapse"))
                }
                HorizontalDivider(color = ConcatColors.lineStrong)
            }
            val phase = model.statusKey
            val statusContent: @Composable ColumnScope.() -> Unit = {
                Text(locale.text(phase), color = ConcatColors.fgMuted, fontSize = 12.sp)
                val nativeError = model.runtime.assistantString("error")
                if (model.error.isNotBlank() || nativeError.isNotBlank())
                    Text(locale.text(model.error.ifEmpty { assistantError(nativeError) }), color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                if (!model.running && !pendingApproval && !model.busy && !model.ready &&
                    (model.error.isNotBlank() || nativeError.isNotBlank() || model.phase in listOf("closed", "disconnected"))) {
                    TextButton(onClick = model::connect, enabled = !interactionBlocked) {
                        Text(locale.text("agent.phoneOpen"))
                    }
                }
                if (model.syncFailed) Text(locale.text("script.errorConnection"), color = MaterialTheme.colorScheme.error)
                if (importError.isNotBlank()) Text(importError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                if (importing) Text(locale.text("agent.waitMedia"), color = ConcatColors.fgMuted, fontSize = 12.sp)
                if (model.showMissingModel || (sendHelp && !model.startupPending)) {
                    Text(locale.text(if (model.missingModelConfirmed) "agent.configureBeforeSend" else "agent.connectAndReview"),
                        color = ConcatColors.fgMuted, fontSize = 12.sp)
                    if (sendHelp) Row {
                        if (model.missingModelConfirmed) TextButton(onClick = ::showSettings, enabled = !interactionBlocked) {
                            Text(locale.text("agent.configureModel"))
                        } else if (!model.modelCatalogReady || model.phase in listOf("closed", "disconnected")) TextButton(onClick = model::connect, enabled = !interactionBlocked) {
                            Text(locale.text("agent.phoneOpen"))
                        }
                        IconAction(ConcatIcons.Close, locale.text("agent.closeSendHint"), { sendHelp = false }, box = 36.dp)
                    }
                }
                val recovery = model.runtime.optJSONObject("recovery")
                if (model.showRecoveryReview && recovery != null)
                    RecoveryFacts(recovery, locale, model.busy, onInspect = model::inspectRecovery) { decision ->
                        recover = recovery.assistantString("snapshotId") to decision
                    }
                if (pendingApproval) {
                    Text(locale.text("agent.approveQuestion"), color = ConcatColors.fg, fontWeight = FontWeight.SemiBold)
                    Text(model.runtime.optJSONObject("permission").assistantString("summary"), color = ConcatColors.fg)
                }
            }
            fun toPoster(entry: CopyEntry) {
                if (interactionBlocked || entry.text.isBlank()) return
                editor.copies.remember(entry)
                focus.clearFocus()
                hub.page = WritingPage.List
                onPoster(entry)
            }
            if (writing && !pendingApproval && !model.showRecoveryReview) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    WritingHub(hub, editor, model, locale, interactionBlocked, ::toPoster, ::showSettings, ::requestSend) {
                        statusContent()
                        if (model.text.isNotBlank()) TextButton(enabled = !interactionBlocked, onClick = {
                            toPoster(CopyEntry("手写", model.text))
                        }) { Text("当前文案做大字报") }
                        WritingWorkspace(model, locale, instructions, { instructions = it },
                            onGenerate = { rewrite -> requestSend(model.prepareSend(false, true, instructions, rewrite)) },
                            onDiscard = { discardDraft = true })
                    }
                }
            } else {
                Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // Menus stay inside the current window, above the composer.
                    // Bound their height so approvals and the send action stay reachable.
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                        // Keep all three permission hints visible at large font scales when there
                        // is space. The composer stays outside these bounds on short screens.
                        val menuHeight = if (menu == AssistantMenu.Permission)
                            (maxHeight * 0.82f).coerceAtMost(260.dp)
                        else (maxHeight * 0.65f).coerceAtMost(220.dp)
                        Column(Modifier.fillMaxSize()) {
                            Conversation(model, locale, Modifier.weight(1f).fillMaxWidth(), scroll, statusContent,
                                enabled = !interactionBlocked, onSaveCopy = {
                                    val entry = it
                                    if (!hub.saving) {
                                        hub.saving = true
                                        scope.launch {
                                            try {
                                                // A deliberate save may restore a previously deleted AI reply.
                                                if (editor.copies.save(entry)) {
                                                    hub.picker.group = ""
                                                    hub.picker.select(entry.text)
                                                    hub.page = WritingPage.List
                                                    openWriting()
                                                } else android.widget.Toast.makeText(context,
                                                    editor.copies.problem.value.ifBlank { "保存文案失败，请重试" },
                                                    android.widget.Toast.LENGTH_LONG).show()
                                            } finally { hub.saving = false }
                                        }
                                    }
                                }, onPoster = ::toPoster)
                            if (!pendingApproval && (menu != null || token != null)) {
                                Column(Modifier.fillMaxWidth().heightIn(max = menuHeight)
                                    .clip(RoundedCornerShape(6.dp)).background(ConcatColors.well)
                                    .border(1.dp, ConcatColors.line, RoundedCornerShape(6.dp))
                                    .verticalScroll(rememberScrollState()).padding(4.dp)) {
                                    when (menu) {
                                        AssistantMenu.Model -> {
                                            model.availableModels.forEach { choice ->
                                                MenuLine(choice.optString("label") + " · " + choice.optString("model"),
                                                    chosen = choice.optString("id") == model.modelId, enabled = !interactionBlocked) {
                                                    model.chooseModel(choice.optString("id")); menu = null
                                                }
                                            }
                                            MenuLine(locale.text("agent.modelSettings"), action = ::showSettings)
                                            if (model.granted) MenuLine(locale.text("agent.revoke")) {
                                                model.revokeGrant(); menu = null
                                            }
                                            if (model.ready) MenuLine(locale.text("agent.stopSession"), enabled = !interactionBlocked) {
                                                menu = null; model.stop()
                                            }
                                        }
                                        AssistantMenu.Mode -> {
                                            MenuLine(locale.text("agent.chat"), chosen = !editMode) { editMode = false; menu = null }
                                            MenuLine(locale.text("agent.edit"), chosen = editMode) { editMode = true; menu = null }
                                        }
                                        AssistantMenu.Permission -> {
                                            val mode = model.runtime.optJSONObject("permission")?.optInt("mode") ?: 0
                                            val keys = listOf("agent.permissionAsk", "agent.permissionAssist", "agent.permissionFull")
                                            keys.forEachIndexed { index, key ->
                                                MenuLine(locale.text(key), locale.text(key + "Hint"), chosen = index == mode,
                                                    enabled = model.ready && !interactionBlocked) {
                                                    menu = null
                                                    if (index != mode) {
                                                        if (index == 2) {
                                                            focus.clearFocus()
                                                            fullAccess = true
                                                        } else model.permission(index)
                                                    }
                                                }
                                            }
                                        }
                                        AssistantMenu.Script -> {
                                            Text(locale.text("script.chooseVersion"), color = ConcatColors.fgMuted, fontSize = 12.sp)
                                            val versions = model.history.optJSONArray("versions").assistantObjects().asReversed()
                                            if (versions.isEmpty()) Text(locale.text("script.noVersions"), color = ConcatColors.fgMuted, fontSize = 12.sp)
                                            if (model.dirty) Text(locale.text("script.saveOrDiscard"), color = ConcatColors.fgMuted, fontSize = 12.sp)
                                            versions.forEach { v ->
                                                val id = v.optString("version")
                                                MenuLine(locale.text("script.versionLabel", id, v.optString("characters")),
                                                    chosen = id == model.manuscript.assistantString("selectedVersion"),
                                                    enabled = model.canWrite && !model.dirty) {
                                                    id.toULongOrNull()?.let(model::selectVersion); editMode = true; menu = null
                                                }
                                            }
                                            MenuLine(locale.text("script.openWorkspace"), action = ::openWriting)
                                        }
                                        null -> token?.let { completion ->
                                            if (completion.marker == '@') {
                                                val choices = media.filter { AssistantComposerLogic.matches(completion.query, it.name) }.take(50)
                                                if (choices.isEmpty()) Text(locale.text("agent.noMediaMatch"), color = ConcatColors.fgMuted, fontSize = 12.sp)
                                                choices.forEach { item ->
                                                    MenuLine(item.name, item.kind, chosen = item.id in model.references) {
                                                        pickReference(completion, item)
                                                    }
                                                }
                                            } else {
                                                listOf("script", "media", "model").forEach { command ->
                                                    val key = "agent.command" + command.replaceFirstChar { it.uppercaseChar() }
                                                    val label = locale.text(key)
                                                    if (AssistantComposerLogic.matches(completion.query, label.removePrefix("/")) ||
                                                        AssistantComposerLogic.matches(completion.query, command))
                                                        MenuLine(label) { chooseCommand(completion, command) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (pendingApproval) {
                        val id = model.runtime.optJSONObject("permission").assistantString("pendingId")
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { model.decide(id, false) }, enabled = !model.busy,
                                modifier = Modifier.weight(1f)) { Text(locale.text("agent.reject")) }
                            Button(onClick = { model.decide(id, true) }, enabled = !model.busy,
                                modifier = Modifier.weight(1f)) { Text(locale.text("agent.approveOnce")) }
                        }
                    }
                    val mode = model.runtime.optJSONObject("permission")?.optInt("mode")?.coerceIn(0, 2) ?: 0
                    val modeKeys = listOf("agent.permissionAsk", "agent.permissionAssist", "agent.permissionFull")
                    val shape = RoundedCornerShape(7.dp)
                    Column(Modifier.fillMaxWidth().clip(shape).background(ConcatColors.well)
                        .border(1.dp, ConcatColors.lineStrong, shape).padding(5.dp)) {
                        val maxInput = (sheetHeight.value - 180f).coerceIn(56f, 150f)
                        val inputHeight = composerHeight.coerceIn(56f, maxInput)
                        Box(Modifier.fillMaxWidth().height(inputHeight.dp)) {
                            BasicTextField(value = field, onValueChange = ::changeField,
                                enabled = !model.busy && !importing && !pendingApproval && !model.stopping,
                                modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 6.dp)
                                    .padding(end = 12.dp).testTag("bkcut.assistant.composer"),
                                textStyle = TextStyle(color = ConcatColors.fg, fontSize = 14.sp),
                                cursorBrush = SolidColor(ConcatColors.accent),
                                decorationBox = { inner ->
                                    Box {
                                        if (field.text.isEmpty()) Text(locale.text(if (editMode) "agent.editPlaceholder" else "agent.chatPlaceholder"),
                                            color = ConcatColors.fgDim, fontSize = 13.sp)
                                        inner()
                                    }
                                })
                            Canvas(Modifier.align(Alignment.BottomEnd).size(22.dp)
                                .pointerInput(maxInput) {
                                    detectVerticalDragGestures { change, delta ->
                                        change.consume()
                                        composerHeight = (composerHeight - delta.toDp().value).coerceIn(56f, maxInput)
                                    }
                                }) {
                                drawLine(ConcatColors.fgMuted, Offset(size.width * .45f, size.height * .85f),
                                    Offset(size.width * .85f, size.height * .45f), strokeWidth = 1.5.dp.toPx())
                                drawLine(ConcatColors.fgMuted, Offset(size.width * .65f, size.height * .90f),
                                    Offset(size.width * .90f, size.height * .65f), strokeWidth = 1.5.dp.toPx())
                            }
                        }
                        val selectedVersion = model.manuscript.assistantString("selectedVersion")
                        if (model.references.isNotEmpty() || (editMode && selectedVersion.isNotEmpty())) {
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                model.references.forEach { id ->
                                    val item = media.firstOrNull { it.id == id }
                                    CompactChoice((item?.name ?: locale.text("agent.mediaMissing")) + " ×",
                                        modifier = Modifier.widthIn(max = 170.dp), enabled = !interactionBlocked, arrow = false) {
                                        model.changeReferences(model.references.filterNot { it == id })
                                    }
                                }
                                if (editMode && selectedVersion.isNotEmpty())
                                    CompactChoice(locale.text("script.selectedVersion", selectedVersion),
                                        modifier = Modifier.widthIn(max = 150.dp), enabled = !interactionBlocked, arrow = false) {
                                        model.openWriting(); menu = AssistantMenu.Script
                                    }
                            }
                        }
                        val readyControls = !interactionBlocked && !editorUi.busy && !model.showStartupSpinner
                        Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconAction(ConcatIcons.Plus, locale.text("agent.importMedia"), {
                                hideCompletion(); focus.clearFocus()
                                pickFiles.launch(arrayOf("video/*", "audio/*", "image/*"))
                            }, enabled = readyControls && model.references.size < 50, box = 44.dp,
                                tint = ConcatColors.fgMuted, size = 19.dp)
                            CompactChoice(model.selectedModel?.takeIf { model.modelCatalogReady }?.optString("label")?.ifBlank { locale.text("agent.model") }
                                ?: locale.text("agent.model"), Modifier.weight(1f), enabled = readyControls && !model.startupPending,
                                arrow = model.modelCatalogReady && model.availableModels.isNotEmpty()) {
                                if (!model.modelCatalogReady) model.connect()
                                else if (model.availableModels.isEmpty()) showSettings()
                                else menu = if (menu == AssistantMenu.Model) null else AssistantMenu.Model
                            }
                            CompactChoice(locale.text(if (editMode) "agent.edit" else "agent.chat"),
                                Modifier.weight(.9f), enabled = readyControls) {
                                menu = if (menu == AssistantMenu.Mode) null else AssistantMenu.Mode
                            }
                            CompactChoice(locale.text(modeKeys[mode]), Modifier.weight(1.55f),
                                enabled = readyControls) {
                                menu = if (menu == AssistantMenu.Permission) null else AssistantMenu.Permission
                            }
                            if (model.running) IconAction(ConcatIcons.Stop, locale.text("agent.stop"), { model.stop() },
                                box = 44.dp, tint = ConcatColors.accent, size = 19.dp)
                            else IconAction(ConcatIcons.Send, locale.text("agent.send"), {
                                requestSend(model.prepareSend(editMode))
                            }, enabled = readyControls && model.input.isNotBlank(), box = 44.dp,
                                tint = ConcatColors.accent, size = 19.dp,
                                modifier = Modifier.testTag("bkcut.assistant.send"))
                        }
                    }
                }
            }
          }
        }
      } else {
        send?.let { intent ->
            AssistantPrompt(onDismissRequest = { send = null }, title = { Text(locale.text("agent.authorizeModel")) },
                text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(intent.label + " · " + intent.model)
                    Text(locale.text("agent.billingNotice"))
                } },
                confirmButton = { TextButton(onClick = { send = null; model.send(intent, authorize = true) }) { Text(locale.text("agent.allowSend")) } },
                dismissButton = { TextButton(onClick = { send = null }) { Text(locale.text("agent.cancel")) } })
        }
        recover?.takeIf { model.isCurrentRecovery(it.first) }?.let { (id, decision) ->
            AssistantPrompt(onDismissRequest = { recover = null }, title = { Text(locale.text("agent.reviewBeforeContinue")) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val interrupted = model.runtime.optJSONObject("recovery")?.optJSONObject("resumeTask")
                        if (decision == "continue" && interrupted != null) {
                            Text(locale.text("agent.resumeTask"))
                            Text(interrupted.assistantString("model").ifBlank { locale.text("agent.noModel") })
                            Text(locale.text("agent.billingNotice"))
                        } else Text(locale.text("agent.reviewProject"))
                    }
                },
                confirmButton = { TextButton(onClick = { recover = null; model.recover(id, decision) }) { Text(locale.text("agent.confirmContinue")) } },
                dismissButton = { TextButton(onClick = { recover = null }) { Text(locale.text("agent.cancel")) } })
        }
        if (discardDraft) {
            AssistantPrompt(onDismissRequest = { discardDraft = false },
                title = { Text(locale.text("script.unsaved")) },
                text = { Text(locale.text("script.unsavedClose")) },
                confirmButton = { TextButton(onClick = {
                    discardDraft = false; model.discardWriting()
                }, enabled = !model.running && !model.busy && model.pendingWrites == 0) { Text(locale.text("script.discardChanges")) } },
                dismissButton = { TextButton(onClick = { discardDraft = false }) { Text(locale.text("agent.cancel")) } })
        }
        model.inspection?.let { selected ->
            val choices = selected.candidate?.let { candidateCopies(it, selected.text) }
                ?: listOf(CopyEntry("版本", selected.text))
            AssistantPrompt(onDismissRequest = { model.inspection = null }, title = { Text(selected.title) },
                text = {
                    Column {
                        choices.forEachIndexed { index, entry ->
                            if (choices.size > 1) Text("候选 ${index + 1}", color = ConcatColors.accent)
                            Text(entry.text)
                            Row {
                                if (choices.size > 1) TextButton(enabled = !interactionBlocked, onClick = {
                                    model.inspection = null
                                    hub.open(entry)
                                }) { Text("先编辑") }
                                TextButton(enabled = !interactionBlocked && entry.text.isNotBlank(), onClick = {
                                    model.inspection = null
                                    editor.copies.remember(entry)
                                    hub.page = WritingPage.List
                                    onPoster(entry)
                                }) { Text("做大字报") }
                            }
                        }
                    }
                },
                confirmButton = {
                    if (choices.size == 1) TextButton(onClick = {
                        selected.version?.let(model::selectVersion)
                        selected.candidate?.let(model::acceptCandidate)
                    }, enabled = model.canWrite) { Text(locale.text(if (selected.version != null) "script.useForEditing" else "script.acceptCandidate")) }
                },
                dismissButton = { TextButton(onClick = { model.inspection = null }) { Text(locale.text("agent.cancel")) } })
        }
      }
    }
}

}

@Composable
private fun FullAccessConfirmation(
    locale: MobileLocale, enabled: Boolean, onCancel: () -> Unit, onConfirm: () -> Unit,
) {
    val zh = locale.code == "zh-Hans" || locale.code == "zh-CN"
    Box(Modifier.fillMaxSize().imePadding().background(Color.Black.copy(alpha = .58f))
        .pointerInput(Unit) { detectTapGestures { /* Outside taps never approve. */ } }
        .padding(horizontal = Spacing.xl, vertical = Spacing.lg), contentAlignment = Alignment.Center) {
        val shape = RoundedCornerShape(Radii.xl)
        Column(Modifier.widthIn(max = 352.dp).fillMaxWidth().clip(shape)
            .background(ConcatColors.launchPanel).border(1.dp, ConcatColors.line, shape)
            .testTag("bkcut.assistant.fullAccess").padding(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(locale.text("agent.fullAccessQuestion"), style = ConcatType.dialogTitle, color = ConcatColors.fg)
                if (zh) {
                    Text("仅限本次会话和当前工程。AI 将自动执行通过校验的剪辑操作，不再逐项询问。",
                        color = ConcatColors.fg, style = ConcatType.dialogBody)
                    Text("包括移动、删除和批量修改片段", color = ConcatColors.warn,
                        style = ConcatType.label.copy(fontSize = 13.sp, lineHeight = 19.sp))
                    Text("仍受工程和任务权限限制，不会额外获得设备文件或网络访问权限。",
                        color = ConcatColors.fgMuted, style = ConcatType.body.copy(fontSize = 12.sp, lineHeight = 18.sp))
                } else {
                    Text(locale.text("agent.fullAccessExplanation"), color = ConcatColors.fg, style = ConcatType.dialogBody)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                    contentPadding = PaddingValues(8.dp)) {
                    Text(locale.text("agent.cancel"), style = ConcatType.dialogAction, color = ConcatColors.fg)
                }
                Button(onClick = onConfirm, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                    contentPadding = PaddingValues(8.dp)) { Text(locale.text("agent.confirmEnable"), style = ConcatType.dialogAction) }
            }
        }
    }
}

/** An in-window, accessible confirmation page. No platform Dialog or Popup
 * can delay creation or move a native approval to another window. */
@Composable
private fun AssistantPrompt(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
) {
    BackHandler(onBack = onDismissRequest)
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            ProvideTextStyle(ConcatType.dialogTitle, content = title)
            Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                // The media picker itself contains a bounded lazy list.
                // Do not create a new Activity/window for its choices.
                ProvideTextStyle(ConcatType.dialogBody, content = text)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically) {
                dismissButton()
                confirmButton()
            }
        }
    }
}

private enum class AssistantMenu { Model, Mode, Permission, Script }

@Composable
private fun CompactChoice(text: String, modifier: Modifier = Modifier, enabled: Boolean = true,
                          arrow: Boolean = true, action: () -> Unit) {
    Row(modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(4.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = action).padding(horizontal = 3.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Text(text, color = if (enabled) ConcatColors.fgMuted else ConcatColors.fgDim,
            fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (arrow) app.concat.editor.ui.components.ConcatIcon(ConcatIcons.ChevronDown,
            tint = ConcatColors.fgMuted, size = 12.dp)
    }
}

@Composable
private fun MenuLine(label: String, detail: String? = null, chosen: Boolean = false,
                     enabled: Boolean = true, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(5.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = action).padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 13.sp, color = if (enabled) ConcatColors.fg else ConcatColors.fgDim)
            detail?.let { Text(it, fontSize = 11.sp, color = ConcatColors.fgMuted) }
        }
        if (chosen) app.concat.editor.ui.components.ConcatIcon(ConcatIcons.Check, tint = ConcatColors.accent, size = 16.dp)
    }
}

@Composable
private fun RecoveryFacts(recovery: org.json.JSONObject, locale: MobileLocale, busy: Boolean,
                          onInspect: () -> Unit, onDecision: (String) -> Unit) {
    var details by remember(recovery.assistantString("snapshotId")) { mutableStateOf(false) }
    Column {
        Text(locale.text("agent.reviewBeforeContinue"), color = ConcatColors.fg)
        val blocked = recovery.assistantString("blockedReason")
        if (blocked.isNotBlank()) Text(locale.text(assistantError(blocked)), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { details = !details }) { Text(locale.text(if (details) "agent.collapse" else "agent.editDetails")) }
        if (details) {
            // Actual native facts; no invented saved/success status.
            Text(recovery.optJSONObject("operationFacts")?.toString(2).orEmpty(),
                Modifier.heightIn(max = 140.dp).verticalScroll(rememberScrollState()), color = ConcatColors.fgMuted)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onInspect, enabled = !busy) { Text(locale.text("agent.reviewProject")) }
            if (recovery.optBoolean("canReviewCurrentProject"))
                TextButton(onClick = { onDecision("review") }, enabled = !busy) { Text(locale.text("agent.confirmReviewCurrent")) }
            if (blocked.isBlank() && (recovery.optBoolean("canContinueInterrupted") || recovery.opt("hasUnfinishedPi") == false))
                TextButton(onClick = { onDecision("continue") }, enabled = !busy) { Text(locale.text("agent.confirmContinue")) }
            if (recovery.optBoolean("canDiscardInterrupted"))
                TextButton(onClick = { onDecision("discard") }, enabled = !busy) { Text(locale.text("agent.discardTask")) }
        }
    }
}

@Composable
private fun AssistantStartupIndicator(locale: MobileLocale) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CircularProgressIndicator(
            Modifier.size(22.dp).testTag("bkcut.assistant.startup")
                .semantics { contentDescription = locale.text("agent.connecting") },
            color = ConcatColors.accent, strokeWidth = 2.dp)
        Text(locale.text("agent.connecting"), color = ConcatColors.fgMuted, fontSize = 13.sp)
    }
}

@Composable
private fun Conversation(model: AssistantPanelModel, locale: MobileLocale, modifier: Modifier,
                         scroll: LazyListState, statusContent: @Composable ColumnScope.() -> Unit,
                         enabled: Boolean, onSaveCopy: (CopyEntry) -> Unit, onPoster: (CopyEntry) -> Unit) {
    val presentation = model.runtime.optJSONObject("presentation")
    val messages = presentation?.optJSONArray("messages").assistantObjects()
    val partial = presentation.assistantString("partialText")
    if (model.showStartupSpinner) {
        Box(modifier, contentAlignment = Alignment.Center) { AssistantStartupIndicator(locale) }
        return
    }
    val emptyGuide = model.showEmptyGuide
    val count = messages.size + (if (partial.isNotBlank()) 1 else 0) + (if (emptyGuide) 1 else 0) + 1
    val followLatest = !scroll.canScrollForward
    LaunchedEffect(count, partial.length) {
        if (count > 0 && followLatest && !scroll.isScrollInProgress) scroll.scrollToItem(count - 1)
    }
    LazyColumn(modifier, state = scroll, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (emptyGuide) item { Text(locale.text("agent.chatHint"), fontSize = 13.sp, color = ConcatColors.fgDim) }
        itemsIndexed(messages) { index, item ->
            val role = item.optString("role")
            val body = item.optString("text")
            val roleKey = when (role) {
                "user" -> "agent.roleUser"
                "tool" -> "agent.roleTool"
                "compaction" -> "agent.roleCompaction"
                else -> "agent.roleAssistant"
            }
            val collapsible = role == "tool" || role == "compaction" || body.length > 1800
            var expanded by remember(index, role) { mutableStateOf(!collapsible) }
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp))
                .background(if (role == "user") ConcatColors.well else Color.Transparent).padding(6.dp)) {
                Text(locale.text(roleKey), color = ConcatColors.fgMuted, fontSize = 12.sp)
                Text(if (expanded) body else body.take(180) + if (body.length > 180) "…" else "", color = ConcatColors.fg, fontSize = 14.sp)
                if (role == "assistant" && body.isNotBlank()) {
                    Row {
                        TextButton(enabled = enabled, onClick = { onSaveCopy(CopyEntry("AI", body)) }) { Text("存入文案") }
                        TextButton(enabled = enabled, onClick = { onPoster(CopyEntry("AI", body)) }) { Text("做大字报") }
                    }
                }
                if (collapsible) TextButton(onClick = { expanded = !expanded }) {
                    Text(locale.text(if (expanded) "agent.collapse" else "agent.expand"))
                }
            }
        }
        if (partial.isNotBlank()) item { Text(partial, color = ConcatColors.fg, fontSize = 14.sp) }
        item { Column(verticalArrangement = Arrangement.spacedBy(4.dp), content = statusContent) }
    }
}

@Composable
private fun WritingWorkspace(model: AssistantPanelModel, locale: MobileLocale, instruction: String,
                             onInstruction: (String) -> Unit, onGenerate: (Boolean) -> Unit, onDiscard: () -> Unit) {
    Text(locale.text("script.editorHint"), color = ConcatColors.fgMuted)
    OutlinedTextField(model.text, model::typeManuscript, Modifier.fillMaxWidth(), minLines = 6, maxLines = 14,
        enabled = !model.busy && !model.syncFailed, label = { Text(locale.text("script.title")) })
    val selected = model.manuscript.assistantString("selectedVersion")
    Text(if (selected.isEmpty()) locale.text("script.noSelection") else locale.text("script.selectedVersion", selected),
        color = ConcatColors.fgMuted)
    if (model.dirty) Text(locale.text("script.unsaved"), color = ConcatColors.fgMuted)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(onClick = model::saveWriting, enabled = model.canWrite, modifier = Modifier.weight(1f)) { Text(locale.text("script.saveVersion")) }
        OutlinedButton(onClick = {
            if (model.dirty) onDiscard() else model.reloadWriting()
        }, enabled = !model.running && !model.busy && model.pendingWrites == 0, modifier = Modifier.weight(1f)) { Text(locale.text("script.reload")) }
    }
    OutlinedTextField(instruction, onInstruction, Modifier.fillMaxWidth(), minLines = 2, maxLines = 5,
        label = { Text(locale.text("script.requirements")) }, placeholder = { Text(locale.text("script.requirementsHint")) })
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(onClick = { onGenerate(false) }, enabled = model.canSend && instruction.isNotBlank() && model.manuscript.optBoolean("saved"),
            modifier = Modifier.weight(1f)) { Text(locale.text("script.generate")) }
        OutlinedButton(onClick = { onGenerate(true) }, enabled = model.canSend && instruction.isNotBlank() && model.manuscript.optBoolean("saved") && model.text.isNotBlank(),
            modifier = Modifier.weight(1f)) { Text(locale.text("script.rewrite")) }
    }
    if (model.running) Text(locale.text("script.generating"), color = ConcatColors.fgMuted)
    if (model.writingError.isNotBlank()) Text(locale.text(model.writingError), color = MaterialTheme.colorScheme.error)
    Text(locale.text("script.chooseVersion"), fontWeight = FontWeight.SemiBold, color = ConcatColors.fg)
    val versions = model.history.optJSONArray("versions").assistantObjects()
    if (versions.isEmpty()) Text(locale.text("script.noVersions"), color = ConcatColors.fgMuted)
    versions.asReversed().forEach { v ->
        val version = v.optString("version")
        val title = locale.text("script.versionLabel", version, v.optString("characters")) +
            if (selected == version) locale.text("script.selectedFixedSuffix") else ""
        TextButton(onClick = { version.toULongOrNull()?.let { model.inspectVersion(it, title) } },
            enabled = !model.busy && model.pendingWrites == 0) { Text(title) }
    }
    Text(locale.text("script.candidateView"), fontWeight = FontWeight.SemiBold, color = ConcatColors.fg)
    model.history.optJSONArray("candidates").assistantObjects().asReversed().forEachIndexed { index, c ->
        val title = locale.text("script.candidateLabel", (index + 1).toString(), c.optString("characters"))
        TextButton(onClick = { model.inspectCandidate(c.optString("id"), title) },
            enabled = !model.busy && model.pendingWrites == 0) { Text(title) }
    }
}

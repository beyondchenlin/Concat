// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.concat.editor.api.MediaItem
import app.concat.editor.engine.AssistantBridge
import app.concat.editor.settings.MobileLocale
import app.concat.editor.ui.settings.ModelConnectionsScreen
import app.concat.editor.ui.theme.ConcatColors

/** The assistant is a page inside the foreground editor Activity. No
 * separate Android window may compete for the initial runtime's focus.
 * The original editor session and preview owner are retained by its VM.
 * All approval facts and completion messages come from the native owner. */
@Composable
internal fun AssistantPanel(
    bridge: AssistantBridge,
    path: String,
    media: List<MediaItem>,
    locale: MobileLocale,
    onNativeEdit: () -> Unit,
    onClosed: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val currentEdit by rememberUpdatedState(onNativeEdit)
    val model = remember(bridge, path, locale.code) { AssistantPanelModel(bridge, path, locale, scope) { currentEdit() } }
    var tab by remember { mutableStateOf(0) } // conversation, edit, manuscript
    var instructions by remember { mutableStateOf("") }
    var send by remember { mutableStateOf<SendIntent?>(null) }
    var referencePicker by remember { mutableStateOf(false) }
    var fullAccess by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf(false) }
    var discardDraft by remember { mutableStateOf(false) }
    var recover by remember { mutableStateOf<Pair<String,String>?>(null) }
    var settingsRequested by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
    LaunchedEffect(model) { model.connect() }
    LaunchedEffect(model, settingsOpen) { if (!settingsOpen) model.observe() }
    LaunchedEffect(model.phase, model.runtime.optBoolean("released"), settingsRequested) {
        if (settingsRequested && (model.runtime.optBoolean("released") || model.phase == "disconnected")) {
            settingsRequested = false; settingsOpen = true
        }
    }
    fun close() {
        if (model.pendingWrites > 0 || model.busy) return
        if (model.dirty) { confirmClose = true; return }
        model.stop(onClosed)
    }
    fun showSettings() {
        if (model.busy || model.pendingWrites > 0) return
        settingsRequested = true
        model.stop()
    }

    BackHandler {
        when {
            settingsOpen -> { settingsOpen = false; model.connect() }
            send != null -> send = null
            fullAccess -> fullAccess = false
            recover != null -> recover = null
            confirmClose || discardDraft -> { confirmClose = false; discardDraft = false }
            model.inspection != null -> model.inspection = null
            referencePicker -> referencePicker = false
            else -> close()
        }
    }
    val hasPrompt = !settingsOpen && (send != null || fullAccess || recover != null ||
        confirmClose || discardDraft || model.inspection != null || referencePicker)
    Box(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().imePadding()) {
      if (!hasPrompt) {
        Column(Modifier.fillMaxSize().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (settingsOpen) {
                ModelConnectionsScreen(onBack = { settingsOpen = false; model.connect() })
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(locale.text("agent.assistant"), color = ConcatColors.fg,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    TextButton(onClick = ::close, enabled = !model.busy && model.pendingWrites == 0) {
                        Text(locale.text("agent.collapseAssistant"))
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val phase = when (model.phase) {
                        "ready" -> if (model.running) model.runtime.assistantString("taskTitle").ifEmpty { "agent.connecting" } else "agent.idle"
                        "recovery" -> "agent.recoveryWaiting"
                        "stopping" -> "agent.stopping"
                        "closed" -> "agent.closed"
                        "disconnected" -> "agent.disconnected"
                        else -> "agent.connecting"
                    }
                    Text(locale.text(phase), color = ConcatColors.fgMuted, modifier = Modifier.weight(1f))
                    if (model.phase in listOf("closed", "disconnected")) {
                        TextButton(onClick = model::connect, enabled = !model.busy) { Text(locale.text("agent.phoneOpen")) }
                    } else {
                        TextButton(onClick = { model.stop() }) { Text(locale.text("agent.stop")) }
                    }
                }
                if (settingsRequested) Text(locale.text("agent.stopping"), color = ConcatColors.fgMuted)
                val nativeError = model.runtime.assistantString("error")
                if (model.error.isNotBlank() || nativeError.isNotBlank()) {
                    Text(locale.text(model.error.ifEmpty { assistantError(nativeError) }), color = MaterialTheme.colorScheme.error)
                }
                if (model.syncFailed) Text(locale.text("script.errorConnection"), color = MaterialTheme.colorScheme.error)
                ModelChoice(model, locale, ::showSettings)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("agent.chat", "agent.edit", "script.title").forEachIndexed { index, label ->
                        if (index == tab) {
                            Button(onClick = {}, enabled = false, modifier = Modifier.weight(1f)) { Text(locale.text(label), maxLines = 1) }
                        } else {
                            OutlinedButton(onClick = {
                                tab = index
                                if (index == 2) model.openWriting() else model.leaveWriting()
                            }, enabled = !model.busy && model.pendingWrites == 0, modifier = Modifier.weight(1f)) { Text(locale.text(label), maxLines = 1) }
                        }
                    }
                }
                val recovery = model.runtime.optJSONObject("recovery")
                if (model.phase == "recovery" && recovery != null) {
                    RecoveryFacts(recovery, locale, model.busy, onInspect = model::inspectRecovery) { decision ->
                        recover = recovery.assistantString("snapshotId") to decision
                    }
                }

                val permission = model.runtime.optJSONObject("permission")
                val pending = permission.assistantString("pendingId")
                if (pending.isNotEmpty()) {
                    // The complete original native approval summary, no model
                    // prose substituted for a real approval card.
                    Column(Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                        Text(locale.text("agent.approveQuestion"), color = ConcatColors.fg, fontWeight = FontWeight.SemiBold)
                        Text(permission.assistantString("summary"), color = ConcatColors.fg)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { model.decide(pending, false) }, enabled = !model.busy,
                            modifier = Modifier.weight(1f)) { Text(locale.text("agent.reject")) }
                        Button(onClick = { model.decide(pending, true) }, enabled = !model.busy,
                            modifier = Modifier.weight(1f)) { Text(locale.text("agent.approveOnce")) }
                    }
                }

                if (tab == 2) {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        WritingWorkspace(model, locale, instructions, { instructions = it },
                            onGenerate = { rewrite -> send = model.prepareSend(false, true, instructions, rewrite) },
                            onDiscard = { discardDraft = true })
                    }
                } else {
                    if (tab == 1) PermissionChoice(model, locale) { fullAccess = true }
                    Conversation(model, locale, Modifier.weight(1f).fillMaxWidth())
                    if (model.references.isNotEmpty()) {
                        Text(media.filter { it.id in model.references }.joinToString(" · ") { it.name },
                            color = ConcatColors.fgMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedTextField(model.input, model::typeInput, Modifier.fillMaxWidth(),
                        enabled = !model.busy, minLines = 2, maxLines = 4,
                        placeholder = { Text(locale.text(if (tab == 1) "agent.editPlaceholder" else "agent.chatPlaceholder")) })
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { referencePicker = true }, enabled = !model.busy) {
                            Text(locale.text("agent.addMedia"))
                        }
                        Spacer(Modifier.weight(1f))
                        Button(onClick = {
                            when (model.input.trim()) {
                                locale.text("agent.commandModel"), "/model", "/模型" -> showSettings()
                                locale.text("agent.commandScript"), "/script", "/文案" -> { tab = 2; model.openWriting() }
                                locale.text("agent.commandMedia"), "/media", "/素材" -> referencePicker = true
                                else -> send = model.prepareSend(tab == 1)
                            }
                        }, enabled = model.input.isNotBlank() && !model.busy &&
                            (model.canSend || model.input.trim() in listOf(
                                locale.text("agent.commandModel"), "/model", "/模型",
                                locale.text("agent.commandScript"), "/script", "/文案",
                                locale.text("agent.commandMedia"), "/media", "/素材"
                            ))) { Text(locale.text("agent.send")) }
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
                confirmButton = { TextButton(onClick = { send = null; model.send(intent) }) { Text(locale.text("agent.allowSend")) } },
                dismissButton = { TextButton(onClick = { send = null }) { Text(locale.text("agent.cancel")) } })
        }
        if (fullAccess) AssistantPrompt(onDismissRequest = { fullAccess = false },
            title = { Text(locale.text("agent.fullAccessQuestion")) },
            text = { Text(locale.text("agent.fullAccessExplanation")) },
            confirmButton = { TextButton(onClick = { fullAccess = false; model.permission(2) }) { Text(locale.text("agent.confirmEnable")) } },
            dismissButton = { TextButton(onClick = { fullAccess = false }) { Text(locale.text("agent.cancel")) } })
        recover?.let { (id, decision) ->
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
        if (confirmClose || discardDraft) {
            val closing = confirmClose
            AssistantPrompt(onDismissRequest = { confirmClose = false; discardDraft = false },
                title = { Text(locale.text("script.unsaved")) },
                text = { Text(locale.text("script.unsavedClose")) },
                confirmButton = { TextButton(onClick = {
                    confirmClose = false; discardDraft = false
                    model.discardWriting(if (closing) { { model.stop(onClosed) } } else null)
                }, enabled = !model.running && !model.busy && model.pendingWrites == 0) { Text(locale.text("script.discardChanges")) } },
                dismissButton = { TextButton(onClick = { confirmClose = false; discardDraft = false; tab = 2; model.openWriting() }) { Text(locale.text("agent.cancel")) } })
        }
        model.inspection?.let { selected ->
            AssistantPrompt(onDismissRequest = { model.inspection = null }, title = { Text(selected.title) },
                text = { Text(selected.text, Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) },
                confirmButton = {
                    TextButton(onClick = {
                        selected.version?.let(model::selectVersion)
                        selected.candidate?.let(model::acceptCandidate)
                    }, enabled = model.canWrite) { Text(locale.text(if (selected.version != null) "script.useForEditing" else "script.acceptCandidate")) }
                },
                dismissButton = { TextButton(onClick = { model.inspection = null }) { Text(locale.text("agent.cancel")) } })
        }
        if (referencePicker) {
            var picked by remember(model.references) { mutableStateOf(model.references.toSet()) }
            AssistantPrompt(onDismissRequest = { referencePicker = false }, title = { Text(locale.text("agent.chooseReference")) },
                text = {
                    if (media.isEmpty()) Text(locale.text("agent.noMediaMatch"))
                    else LazyColumn(Modifier.heightIn(max = 350.dp)) {
                        itemsIndexed(media) { _, item ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = item.id in picked, onCheckedChange = {
                                    if (!it) picked = picked - item.id else if (picked.size < 50) picked = picked + item.id
                                })
                                Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { model.changeReferences(picked.toList()); referencePicker = false }) { Text(locale.text("agent.confirmEnable")) } },
                dismissButton = { TextButton(onClick = { referencePicker = false }) { Text(locale.text("agent.cancel")) } })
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
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ProvideTextStyle(MaterialTheme.typography.titleLarge, content = title)
            Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                // The media picker itself contains a bounded lazy list.
                // Do not create a new Activity/window for its choices.
                text()
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically) {
                dismissButton()
                confirmButton()
            }
        }
    }
}

@Composable
private fun ModelChoice(model: AssistantPanelModel, locale: MobileLocale, settings: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    BackHandler(enabled = expanded) { expanded = false }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val current = model.selectedModel
            TextButton(onClick = { expanded = !expanded }, enabled = !model.running && !model.busy,
                modifier = Modifier.weight(1f)) {
                Text(if (current == null) locale.text("agent.noModel") else current.optString("label") + " · " + current.optString("model"),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = { expanded = false; settings() }, enabled = !model.busy && model.pendingWrites == 0) {
                Text(locale.text("agent.modelSettings"))
            }
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().heightIn(max = 156.dp).verticalScroll(rememberScrollState())) {
                model.availableModels.forEach { choice ->
                    TextButton(onClick = { model.modelId = choice.optString("id"); expanded = false },
                        modifier = Modifier.fillMaxWidth()) {
                        Text(choice.optString("label") + " · " + choice.optString("model"))
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionChoice(model: AssistantPanelModel, locale: MobileLocale, full: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    BackHandler(enabled = expanded) { expanded = false }
    val modes = listOf("agent.permissionAsk", "agent.permissionAssist", "agent.permissionFull")
    Column {
        TextButton(onClick = { expanded = !expanded }, enabled = model.ready && !model.running && !model.busy) {
            Text(locale.text(modes[model.runtime.optJSONObject("permission")?.optInt("mode")?.coerceIn(0, 2) ?: 0]))
        }
        if (expanded) {
            Column(Modifier.heightIn(max = 156.dp).verticalScroll(rememberScrollState())) {
                modes.forEachIndexed { index, key ->
                    TextButton(onClick = {
                        expanded = false
                        if (index == 2) full() else model.permission(index)
                    }) { Text(locale.text(key)) }
                }
            }
        }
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
            if (recovery.optBoolean("canContinueInterrupted") || (!recovery.optBoolean("hasUnfinishedPi") && blocked.isBlank()))
                TextButton(onClick = { onDecision("continue") }, enabled = !busy) { Text(locale.text("agent.confirmContinue")) }
            if (recovery.optBoolean("canDiscardInterrupted"))
                TextButton(onClick = { onDecision("discard") }, enabled = !busy) { Text(locale.text("agent.discardTask")) }
        }
    }
}

@Composable
private fun Conversation(model: AssistantPanelModel, locale: MobileLocale, modifier: Modifier) {
    val presentation = model.runtime.optJSONObject("presentation")
    val messages = presentation?.optJSONArray("messages").assistantObjects()
    val partial = presentation.assistantString("partialText")
    val scroll = rememberLazyListState()
    val count = messages.size + if (partial.isNotBlank()) 1 else 0
    LaunchedEffect(count) {
        if (count > 0 && !scroll.isScrollInProgress) scroll.scrollToItem(count - 1)
    }
    LazyColumn(modifier, state = scroll, verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
            var expanded by remember(index, role, body) { mutableStateOf(!collapsible) }
            Column {
                Text(locale.text(roleKey), color = ConcatColors.fgMuted, fontWeight = FontWeight.Medium)
                Text(if (expanded) body else body.take(180) + if (body.length > 180) "…" else "", color = ConcatColors.fg)
                if (collapsible) TextButton(onClick = { expanded = !expanded }) {
                    Text(locale.text(if (expanded) "agent.collapse" else "agent.expand"))
                }
            }
        }
        if (partial.isNotBlank()) item { Text(partial, color = ConcatColors.fg) }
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

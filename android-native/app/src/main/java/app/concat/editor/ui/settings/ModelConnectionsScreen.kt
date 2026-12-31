// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.Palette
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors

private data class Option(val id: String, val label: String, val detail: String = "")

@Composable
private fun Choice(label: String, selected: String, choices: List<Option>, enabled: Boolean,
                   searchable: Boolean = false, onSelect: (String) -> Unit) {
    val l = LocalMobileLocale.current
    var expanded by remember { mutableStateOf(false) }
    val current = choices.firstOrNull { it.id == selected }
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled && choices.isNotEmpty()) { expanded = true }
        .heightIn(min = 48.dp).padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (selected.isNotBlank() || current != null) Hint(label)
            Text(current?.label ?: selected.ifBlank { l.text("modelSettings.chooseModel") },
                fontSize = 15.sp, color = Palette.text)
        }
        Icon(ConcatIcons.ChevronDown, null, Modifier.size(18.dp), tint = Palette.muted)
    }
    if (expanded && enabled) {
        var query by remember { mutableStateOf("") }
        val filtered = remember(choices, query) {
            choices.filter { query.isBlank() || it.label.contains(query.trim(), true) || it.detail.contains(query.trim(), true) }
        }
        AlertDialog(onDismissRequest = { expanded = false }, title = { Text(label) },
            confirmButton = { TextButton(onClick = { expanded = false }) { Text(l.text("common.cancel")) } },
            text = {
                Column {
                    if (searchable) Field(query, l.text("modelSettings.searchModels"), true) { query = it }
                    if (filtered.isEmpty()) Hint(l.text("clipInspector.noMatchesThat", l.text("common.model")))
                    key(query) {
                        LazyColumn {
                            items(filtered, key = { it.id }) { item ->
                                Row(Modifier.fillMaxWidth().clickable {
                                    expanded = false
                                    if (selected != item.id) onSelect(item.id)
                                }.heightIn(min = 48.dp).padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(item.label, color = if (selected == item.id) Palette.accent else Palette.text)
                                        if (item.detail.isNotBlank()) Hint(item.detail)
                                    }
                                    if (selected == item.id) Icon(ConcatIcons.Check, null,
                                        Modifier.size(18.dp), tint = Palette.accent)
                                }
                            }
                        }
                    }
                }
            })
    }
}

@Composable
private fun Hint(text: String) = Text(text, color = Palette.muted, fontSize = 12.sp, lineHeight = 17.sp)

@Composable
private fun CardSection(icon: ImageVector, title: String, content: @Composable ColumnScope.() -> Unit) {
    Group {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, null, Modifier.size(18.dp), tint = Palette.accent)
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Palette.text)
            }
            content()
        }
    }
}

@Composable
private fun Field(value: String, label: String, enabled: Boolean, type: KeyboardType = KeyboardType.Text,
                  onChange: (String) -> Unit) {
    val numeric = type == KeyboardType.Decimal || type == KeyboardType.Number
    if (numeric) Hint(label)
    OutlinedTextField(value, onChange, enabled = enabled, label = if (numeric) null else { { Text(label, fontSize = 13.sp) } },
        singleLine = true, modifier = Modifier.fillMaxWidth().semantics { if (numeric) contentDescription = label },
        shape = RoundedCornerShape(10.dp),
        keyboardOptions = KeyboardOptions(keyboardType = type),
        textStyle = LocalTextStyle.current.copy(fontSize = 14.sp, textDirection =
            if (type == KeyboardType.Text) TextDirection.Content else TextDirection.Ltr))
}

@Composable
internal fun ModelConnectionsScreen(onBack: () -> Unit, model: ModelConnectionsViewModel = viewModel()) {
    var network by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (network) {
        Column(Modifier.fillMaxSize().background(Palette.background).safeDrawingPadding()) {
            app.concat.editor.generation.NetworkPane(onBack={network=false})
        }
        return
    }
    val s by model.state.collectAsStateWithLifecycle()
    val l = LocalMobileLocale.current
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    var password by remember(s.selected, s.version) { mutableStateOf("") } // never saved to instance state
    var advanced by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    val d = s.draft
    val channel = s.channel
    val active = s.channels.firstOrNull { it.optString("id") == s.active }
    val protocols = listOf(Option("openai-completions", l.text("modelSettings.protocolChat")),
        Option("openai-responses", l.text("modelSettings.protocolResponses")),
        Option("anthropic-messages", l.text("modelSettings.protocolMessages")),
        Option("google-generative-ai", l.text("modelSettings.protocolGoogle")))
    val facts = s.detail?.optJSONObject("facts")
    val directory = facts?.optJSONObject("directory")
    val models = remember(directory) { directory?.optJSONArray("models").objects() }
    // Use only committed IDs here. Including the text being typed makes the
    // manual field disappear after its first character on an empty directory.
    val choices = remember(models, channel) {
        val retained = channel?.optJSONArray("manual_models")
        (models.map { m ->
            val id = m.optString("id")
            Option(id, id, m.optString("name").takeUnless { it == id }.orEmpty())
        } + (0 until (retained?.length() ?: 0)).map { Option(retained!!.optString(it), retained.optString(it)) })
            .filter { it.id.isNotBlank() }.distinctBy { it.id }
    }
    val sourceKey = when (directory?.optString("source")) {
        "official" -> if ((s.detail?.optLong("now") ?: 0) - (directory?.optLong("fetched_at") ?: 0) in 0..86400L)
            "modelSettings.catalogueOfficial" else "modelSettings.catalogueCached"
        "publicRecommended" -> "modelSettings.catalogueRecommended"
        else -> "modelSettings.catalogueNone"
    }
    val ready = s.saved && password.isEmpty()
    val isDefault = s.active == s.selected && channel?.optString("model") == d.model
    val savedCapacity = channel?.optJSONObject("context_overrides")?.optionalString(d.model).orEmpty()
    var capacity by remember(s.selected, d.model, savedCapacity) { mutableStateOf(savedCapacity) }
    val capacityChanged = capacity != savedCapacity
    val metadata = models.firstOrNull { it.optString("id") == d.model }
    val committed = d.model.isNotBlank() && d.model == channel?.optString("model")
    val resolved = if (committed) s.detail?.optJSONArray("context") else null
    val context = resolved?.optLong(0)?.takeIf { it > 0 } ?: savedCapacity.toLongOrNull()
        ?: metadata?.optLong("context_window")?.takeIf { it > 0 }
    val output = if (committed) s.detail?.optLong("outputLimit")?.takeIf { it > 0 } else
        d.output.toLongOrNull()?.let { limit ->
            metadata?.optLong("max_output_tokens")?.takeIf { it > 0 }?.coerceAtMost(limit) ?: limit
        }
    fun leave(action: () -> Unit) {
        focus.clearFocus()
        val next = { password = ""; advanced = false; capacity = savedCapacity; action() }
        if (s.dirty || password.isNotEmpty() || capacityChanged) discard = next else next()
    }
    fun back() {
        if (s.busy) {
            if (s.network) model.cancel()
        } else leave(onBack)
    }
    LaunchedEffect(Unit) { model.reload() }
    LaunchedEffect(s.selected) { list.scrollToItem(0) }
    DisposableEffect(model) { onDispose { model.cancel() } }
    BackHandler { back() }

    Column(Modifier.fillMaxSize().background(Palette.background).safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::back, enabled = !s.busy || s.network) {
                Icon(if (LocalLayoutDirection.current == LayoutDirection.Rtl) ConcatIcons.ChevronRight else ConcatIcons.ChevronLeft,
                    l.text("mobile.back"), tint = Palette.text)
            }
            Text(l.text("modelSettings.title"), color = Palette.text, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        }
        // Status and cancellation stay reachable even after scrolling to a probe.
        if (s.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(l.text("modelSettings.working"), Modifier.weight(1f), color = Palette.muted, fontSize = 13.sp)
                if (s.network) TextButton(onClick = model::cancel) { Text(l.text("modelSettings.cancelRequest")) }
            }
        } else if (s.message != null || s.error != null) {
            Column(Modifier.fillMaxWidth().heightIn(max = 108.dp).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp)) {
                s.message?.let { Text(l.text(it), color = Palette.accent, fontSize = 13.sp) }
                s.error?.let { Text(l.text(it), color = ConcatColors.danger, fontSize = 13.sp) }
            }
        }
        LazyColumn(state = list, modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { OutlinedButton(onClick = { network=true }, modifier = Modifier.fillMaxWidth()) {
                Text("网络服务 · 局域网电脑与任务记录")
            } }
            if (s.version == null || s.needsReload) {
                item { OutlinedButton(onClick = { leave { model.reload() } }, enabled = !s.busy,
                    modifier = Modifier.fillMaxWidth()) { Text(l.text("modelSettings.reload")) } }
            }
            if (s.version != null && !s.needsReload) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(ConcatIcons.Sparkle, null, Modifier.size(16.dp), tint = Palette.accent)
                        Hint(if (active == null || active.optString("model").isBlank()) l.text("modelSettings.noDefault")
                            else l.text("modelSettings.applicationDefault", active.optString("label") + " · " + active.optString("model")))
                    }
                }
                item("connection") {
                    Group {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (s.channels.isNotEmpty()) {
                                Choice(l.text("modelSettings.connection"), s.selected,
                                    listOf(Option("", l.text("modelSettings.newConnection"))) + s.channels.map {
                                        Option(it.getString("id"), it.getString("label"), it.optString("model").ifBlank { it.optString("endpoint") })
                                    }, s.canOperate) { id -> leave { model.select(id) } }
                                HorizontalDivider(color = ConcatColors.line)
                            }
                            Choice(l.text("modelSettings.provider"), d.provider, s.providers.map { p ->
                                Option(p.getString("id"), l.text("modelSettings.provider." + p.getString("id")), p.optString("endpoint"))
                            }, s.canOperate) { id -> leave { model.provider(id) } }
                            if (d.provider == "custom" && channel == null) {
                                Field(d.label, l.text("modelSettings.connectionName"), s.canOperate) { v -> model.draft { it.copy(label = v) } }
                                Choice(l.text("modelSettings.protocol"), d.protocol, protocols, s.canOperate) { v ->
                                    password = ""; model.draft { it.copy(protocol = v) }
                                }
                                Field(d.endpoint, l.text("modelSettings.endpoint"), s.canOperate, KeyboardType.Uri) { v ->
                                    password = ""; model.draft { it.copy(endpoint = v) }
                                }
                                Spacer(Modifier.height(2.dp))
                            } else {
                                Hint(d.endpoint)
                                if (channel != null && s.credentialScopeMatches) s.detail?.optionalString("credential")?.let { Hint(l.text(it)) }
                            }
                            if (channel != null && !s.connectionMatches) Hint(l.text("modelSettings.saveChangesFirst"))
                        }
                    }
                }
                fun LazyListScope.credentials() = item("credential") {
                    CardSection(ConcatIcons.Lock, l.text("modelSettings.credential")) {
                        OutlinedTextField(password, { password = it }, enabled = s.canOperate, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth()
                                .semantics { contentDescription = l.text("modelSettings.credential") },
                            shape = RoundedCornerShape(10.dp))
                        val status = if (s.credentialScopeMatches) s.detail?.optionalString("credential") else null
                        Hint(l.text(status ?: "modelSettings.credentialNew"))
                        Hint(l.text("modelSettings.setupNotice"))
                        Button(onClick = {
                            focus.clearFocus()
                            if (model.saveLoadAndTest(password.toByteArray(Charsets.UTF_8))) password = ""
                        }, enabled = s.canOperate && !capacityChanged &&
                            (password.isNotBlank() || (password.isEmpty() && status == "modelSettings.credentialPresent")), modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                            shape = RoundedCornerShape(12.dp)) { Text(l.text("modelSettings.saveLoad")) }
                    }
                }
                val hasKey = s.detail?.optionalString("credential") == "modelSettings.credentialPresent" && s.connectionMatches
                if (!hasKey) credentials()
                if (channel != null && s.connectionMatches) {
                    item("models") {
                        CardSection(ConcatIcons.Sparkle, l.text("modelSettings.models")) {
                            Hint(l.text(sourceKey))
                            facts?.optJSONObject("refresh")?.optionalString("error_code")?.let {
                                Hint(l.text("modelSettings.refreshFailed", l.text(it)))
                            }
                            var manual by remember(s.selected) { mutableStateOf(false) }
                            if (choices.isNotEmpty()) {
                                Choice(l.text("modelSettings.chooseModel"), d.model, choices, ready && !capacityChanged, searchable = true) { v ->
                                    manual = false
                                    model.draft { it.copy(model = v) }
                                }
                            }
                            if (manual || choices.isEmpty()) {
                                Field(d.model, l.text("modelSettings.manualModel"), ready && !capacityChanged, KeyboardType.Ascii) { v ->
                                    model.draft { it.copy(model = v) }
                                }
                            } else {
                                TextButton(onClick = { manual = true }, enabled = ready && !capacityChanged) {
                                    Text(l.text("modelSettings.manualModel"))
                                }
                            }
                            if (d.model.isNotBlank() && output != null) {
                                Hint(l.text("modelSettings.modelLimits", context?.toString() ?: "—", output.toString()))
                            }
                            if (capacityChanged) Hint(l.text("common.unsavedChanges") + " · " + l.text("modelSettings.saveCapacity"))
                            if (d.model.isNotBlank() && !isDefault) {
                                Button(onClick = model::chooseDefault, enabled = ready,
                                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                                    Text(l.text("modelSettings.setDefault"))
                                }
                            }
                            OutlinedButton(onClick = { model.network("directory") }, enabled = ready,
                                shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Text(l.text("modelSettings.refreshModels"))
                            }
                            Hint(l.text("modelSettings.defaultScope"))
                        }
                    }
                    if (d.model.isNotBlank()) item("verification") {
                        CardSection(ConcatIcons.Check, l.text("modelSettings.verification")) {
                            Hint(l.text("modelSettings.verifyCostNotice"))
                            for ((kind, label) in listOf("inference" to "modelSettings.inference", "tools" to "modelSettings.tools")) {
                                val current = facts?.optJSONArray("verification").objects().lastOrNull {
                                    password.isEmpty() && it.optString("model") == d.model && it.optString("capability") == kind &&
                                        it.optLong("connection_version") == channel.optLong("version") &&
                                        it.optLong("credential_version") == channel.optLong("credential_version")
                                }
                                val status = if (current == null) "modelSettings.notVerified" else if (current.optBoolean("succeeded"))
                                    "modelSettings.verified" else "modelSettings.verificationFailed"
                                val action = if (kind == "inference") "modelSettings.verifyInference" else "modelSettings.verifyTools"
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(l.text("modelSettings.verificationState", l.text(label), l.text(status)),
                                        Modifier.weight(1f), fontSize = 13.sp, color = Palette.text)
                                    TextButton(onClick = { model.network(kind) }, enabled = ready,
                                        modifier = Modifier.widthIn(max = 140.dp)) { Text(l.text(action)) }
                                }
                                current?.optionalString("error_code")?.let {
                                    Text(l.text(it), color = ConcatColors.danger, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
                if (hasKey) credentials()
                item("advanced") {
                    Group {
                        Row(Modifier.fillMaxWidth().clickable(enabled = s.canOperate) { advanced = !advanced }
                            .padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(ConcatIcons.Sliders, null, Modifier.size(18.dp), tint = Palette.muted)
                            Text(l.text(if (advanced) "modelSettings.hideAdvanced" else "modelSettings.showAdvanced"),
                                Modifier.weight(1f), color = Palette.text, fontSize = 15.sp)
                            Icon(if (advanced) ConcatIcons.ChevronUp else ConcatIcons.ChevronDown,
                                null, Modifier.size(18.dp), tint = Palette.muted)
                        }
                        if (advanced) Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (channel != null || d.provider != "custom") {
                                Field(d.label, l.text("modelSettings.connectionName"), s.canOperate) { v -> model.draft { it.copy(label = v) } }
                            }
                            if (d.provider == "custom" && channel != null) {
                                Choice(l.text("modelSettings.protocol"), d.protocol, protocols, s.canOperate) { v ->
                                    password = ""; model.draft { it.copy(protocol = v) }
                                }
                                Field(d.endpoint, l.text("modelSettings.endpoint"), s.canOperate, KeyboardType.Uri) { v ->
                                    password = ""; model.draft { it.copy(endpoint = v) }
                                }
                            } else if (d.provider != "custom") {
                                Hint(protocols.firstOrNull { it.id == d.protocol }?.label ?: d.protocol)
                            }
                            Hint(l.text("modelSettings.endpointScope"))
                            Field(d.timeout, l.text("modelSettings.timeout"), s.canOperate, KeyboardType.Decimal) { v ->
                                model.draft { it.copy(timeout = v) }
                            }
                            Field(d.output, l.text("modelSettings.outputLimit"), s.canOperate, KeyboardType.Number) { v ->
                                model.draft { it.copy(output = v) }
                            }
                            Hint(l.text("modelSettings.outputNotBudget"))
                            if (!s.connectionMatches) {
                                Field(d.model, l.text("modelSettings.manualModel"), s.canOperate && !capacityChanged, KeyboardType.Ascii) { v ->
                                    model.draft { it.copy(model = v) }
                                }
                            }
                            OutlinedButton(onClick = { focus.clearFocus(); model.save() }, enabled = s.canOperate && password.isEmpty(),
                                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                                Text(l.text("modelSettings.saveConfiguration"))
                            }
                            Hint(l.text("modelSettings.secureOnly"))
                            Hint(l.text("modelSettings.credentialBlank"))
                            Hint(l.text("modelSettings.configurationOnly"))
                            if (s.connectionMatches && d.model.isNotBlank()) {
                                HorizontalDivider(color = ConcatColors.line)
                                val source = resolved?.optString(1) ?: if (savedCapacity.isNotEmpty())
                                    "user-conservative:${d.model}" else metadata?.optionalString("context_source").orEmpty()
                                Hint(if (context == null) l.text("modelSettings.contextUnknown")
                                    else l.text("modelSettings.contextKnown", context.toString(), source))
                                Field(capacity, l.text("modelSettings.conservativeCapacity"), ready, KeyboardType.Number) { capacity = it }
                                TextButton(onClick = { focus.clearFocus(); model.capacity(capacity) }, enabled = ready && capacityChanged) {
                                    Text(l.text("modelSettings.saveCapacity"))
                                }
                            }
                            Hint(l.text("modelSettings.realCallNotice"))
                            TextButton(onClick = { leave { model.reload() } }, enabled = s.canOperate) {
                                Text(l.text("modelSettings.reload"))
                            }
                            if (channel != null) {
                                HorizontalDivider(color = ConcatColors.line)
                                for (action in listOf("modelSettings.deleteCredential", "modelSettings.deleteConnection")) {
                                    TextButton(onClick = { confirm = action }, enabled = ready && !s.dirty && !capacityChanged,
                                        colors = ButtonDefaults.textButtonColors(contentColor = ConcatColors.danger)) {
                                        Text(l.text(action))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    confirm?.let { action ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(l.text("mobile.confirmDelete")) },
            text = { Text(l.text(action) + " · " + d.label) },
            confirmButton = { TextButton(onClick = {
                confirm = null; password = ""
                if (action == "modelSettings.deleteConnection") model.deleteConnection() else model.deleteCredential()
            }) { Text(l.text("common.delete"), color = ConcatColors.danger) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(l.text("common.cancel")) } })
    }
    discard?.let { proceed ->
        AlertDialog(onDismissRequest = { discard = null }, title = { Text(l.text("common.unsavedChanges")) },
            text = { Text(l.text("script.discardChanges") + " · " + d.label.ifBlank { l.text("modelSettings.newConnection") }) },
            confirmButton = { TextButton(onClick = { discard = null; proceed() }) {
                Text(l.text("bkcut.mobile.discard"), color = ConcatColors.danger)
            } },
            dismissButton = { TextButton(onClick = { discard = null }) { Text(l.text("common.cancel")) } })
    }
}

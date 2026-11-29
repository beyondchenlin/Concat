// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.Palette

/** The displayed label is never a native identity. */
@Composable
internal fun ModelSettingsChoice(label: String, selected: String, choices: List<Pair<String, String>>,
                                 enabled: Boolean, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled && choices.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
            Text(label + " · " + (choices.firstOrNull { it.first == selected }?.second ?: selected))
        }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            choices.forEach { (id, name) ->
                DropdownMenuItem(text = { Text(name) }, onClick = { expanded = false; onSelect(id) })
            }
        }
    }
}

@Composable
internal fun ModelConnectionsScreen(onBack: () -> Unit, model: ModelConnectionsViewModel = viewModel()) {
    val s by model.state.collectAsStateWithLifecycle()
    val l = LocalMobileLocale.current
    var password by remember(s.selected, s.version) { mutableStateOf("") } // never saved to instance state
    var capacity by remember(s.selected, s.version, s.draft.model) {
        mutableStateOf(s.channel?.optJSONObject("context_overrides")?.optionalString(s.draft.model).orEmpty())
    }
    var search by remember(s.selected) { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val d = s.draft
    val protocols = listOf("openai-completions" to l.text("modelSettings.protocolChat"),
        "openai-responses" to l.text("modelSettings.protocolResponses"),
        "anthropic-messages" to l.text("modelSettings.protocolMessages"),
        "google-generative-ai" to l.text("modelSettings.protocolGoogle"))
    val facts = s.detail?.optJSONObject("facts")
    val directory = facts?.optJSONObject("directory")
    val models = directory?.optJSONArray("models").objects()
    val retained = s.channel?.optJSONArray("manual_models")
    val choices = (models.map { it.optString("id") } +
        (0 until (retained?.length() ?: 0)).map { retained!!.optString(it) } + listOf(d.model))
        .filter { it.isNotBlank() }.distinct()
    val filtered = choices.filter { search.isBlank() || it.contains(search, ignoreCase = true) }
    val visible = filtered.take(60)
    val sourceKey = when (directory?.optString("source")) {
        "official" -> if ((s.detail?.optLong("now") ?: 0) - (directory?.optLong("fetched_at") ?: 0) in 0..86400L)
            "modelSettings.catalogueOfficial" else "modelSettings.catalogueCached"
        "publicRecommended" -> "modelSettings.catalogueRecommended"
        else -> "modelSettings.catalogueNone"
    }
    LaunchedEffect(Unit) { model.reload() }
    LaunchedEffect(s.busy) { if (s.busy) password = "" }
    DisposableEffect(Unit) { onDispose { model.cancel() } }
    fun back() { password = ""; model.cancel(); onBack() }
    BackHandler { back() }
    Column(Modifier.fillMaxSize().background(Palette.background).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(4.dp)) {
            TextButton(onClick = { back() }) { Text(l.text("mobile.back")) }
            Text(l.text("modelSettings.title"), color = Palette.text, fontSize = 18.sp, modifier = Modifier.padding(12.dp))
        }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (s.busy) item {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(l.text("modelSettings.working"), color = Palette.muted)
                if (s.network) TextButton(onClick = model::cancel) { Text(l.text("modelSettings.cancelRequest")) }
            }
            s.error?.let { key -> item { Text(l.text(key), color = Palette.text) } }
            s.message?.let { key -> item { Text(l.text(key), color = Palette.text) } }
            if (s.version == null || s.needsReload) {
                item {
                    OutlinedButton(onClick = { password = ""; model.reload() }, enabled = !s.busy,
                        modifier = Modifier.fillMaxWidth()) { Text(l.text("modelSettings.reload")) }
                }
            }
            if (s.version != null) {
                item {
                    val active = s.channels.firstOrNull { it.optString("id") == s.active }
                    Text(if (active == null) l.text("modelSettings.noDefault") else l.text("modelSettings.applicationDefault",
                        active.optString("label") + " · " + active.optString("model")), color = Palette.muted)
                    ModelSettingsChoice(l.text("modelSettings.connection"), s.selected,
                        listOf("" to l.text("modelSettings.newConnection")) +
                            s.channels.map { it.getString("id") to it.getString("label") },
                        s.canOperate) { password = ""; advanced = false; model.select(it) }
                    ModelSettingsChoice(l.text("modelSettings.provider"), d.provider,
                        s.providers.map { p -> p.getString("id") to l.text("modelSettings.provider." + p.getString("id")) },
                        s.canOperate) { password = ""; advanced = false; model.provider(it) }
                    if (d.provider == "custom" && (s.channel == null || advanced)) {
                        Field(d.label, l.text("modelSettings.connectionName"), s.canOperate) { v -> model.draft { it.copy(label = v) } }
                        ModelSettingsChoice(l.text("modelSettings.protocol"), d.protocol, protocols, s.canOperate) { v ->
                            password = ""; model.draft { it.copy(protocol = v) }
                        }
                        Field(d.endpoint, l.text("modelSettings.endpoint"), s.canOperate) { v ->
                            password = ""; model.draft { it.copy(endpoint = v) }
                        }
                    }
                    if (s.channel != null && !s.connectionMatches) Text(l.text("modelSettings.saveChangesFirst"), color = Palette.muted)
                }
                item {
                    Text(l.text("modelSettings.credential"), color = Palette.text, fontSize = 16.sp)
                    OutlinedTextField(password, { password = it }, enabled = s.canOperate, singleLine = true,
                        label = { Text(l.text("modelSettings.credential")) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    val status = if (s.credentialScopeMatches) s.detail?.optString("credential")?.takeIf { it.isNotEmpty() }
                        else "modelSettings.credentialNew"
                    Text(l.text(status ?: "modelSettings.credentialNew"), color = Palette.muted, fontSize = 12.sp)
                    Button(onClick = {
                        val bytes = password.toByteArray(Charsets.UTF_8)
                        password = ""
                        model.saveAndLoad(bytes)
                    }, enabled = s.canOperate, modifier = Modifier.fillMaxWidth()) {
                        Text(l.text("modelSettings.saveLoad"))
                    }
                }
                if (s.channel != null) item {
                    Text(l.text("modelSettings.models"), color = Palette.text, fontSize = 16.sp)
                    if (s.connectionMatches) {
                        Text(l.text(sourceKey), color = Palette.muted, fontSize = 12.sp)
                        facts?.optJSONObject("refresh")?.optionalString("error_code")?.let {
                            Text(l.text("modelSettings.refreshFailed", l.text(it)), color = Palette.muted)
                        }
                    }
                    OutlinedButton(onClick = { model.network("directory") }, enabled = s.saved && password.isEmpty(),
                        modifier = Modifier.fillMaxWidth()) { Text(l.text("modelSettings.refreshModels")) }
                    if (s.connectionMatches && choices.isNotEmpty()) {
                        if (choices.size > 8 || search.isNotEmpty()) {
                            Field(search, l.text("modelSettings.searchModels"), s.canOperate) { search = it }
                        }
                        ModelSettingsChoice(l.text("modelSettings.chooseModel"), d.model,
                            visible.map { it to it }, s.canOperate && password.isEmpty()) { v -> model.draft { it.copy(model = v) } }
                        if (filtered.size > visible.size) Text(visible.size.toString() + "/" + filtered.size, color = Palette.muted)
                    }
                    if (choices.isEmpty() || advanced) {
                        Field(d.model, l.text("modelSettings.manualModel"), s.canOperate) { v -> model.draft { it.copy(model = v) } }
                    }
                    if (d.model.isNotBlank()) {
                        OutlinedButton(onClick = model::chooseDefault, enabled = s.saved && password.isEmpty(),
                            modifier = Modifier.fillMaxWidth()) { Text(l.text("modelSettings.setDefault")) }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { model.network("inference") }, enabled = s.saved && password.isEmpty(),
                                modifier = Modifier.weight(1f)) { Text(l.text("modelSettings.verifyInference")) }
                            OutlinedButton(onClick = { model.network("tools") }, enabled = s.saved && password.isEmpty(),
                                modifier = Modifier.weight(1f)) { Text(l.text("modelSettings.verifyTools")) }
                        }
                        for ((kind, label) in listOf("inference" to "modelSettings.inference", "tools" to "modelSettings.tools")) {
                            val c = s.channel
                            val records = facts?.optJSONArray("verification").objects().filter {
                                it.optString("model") == d.model && it.optString("capability") == kind
                            }
                            val current = records.filter {
                                s.connectionMatches && password.isEmpty() && c != null &&
                                    it.optLong("connection_version") == c.optLong("version") &&
                                    it.optLong("credential_version") == c.optLong("credential_version")
                            }.maxByOrNull { it.optLong("checked_at") }
                            val status = if (current == null) "modelSettings.notVerified" else if (current.optBoolean("succeeded"))
                                "modelSettings.verified" else "modelSettings.verificationFailed"
                            Text(l.text("modelSettings.verificationState", l.text(label), l.text(status)), color = Palette.text)
                        }
                        Text(l.text("modelSettings.verifyCostNotice"), color = Palette.muted, fontSize = 12.sp)
                    }
                }
                item {
                    TextButton(onClick = { advanced = !advanced }, enabled = s.canOperate) {
                        Text(l.text(if (advanced) "modelSettings.hideAdvanced" else "modelSettings.showAdvanced"))
                    }
                    if (advanced) {
                        if (d.provider != "custom") {
                            Field(d.label, l.text("modelSettings.connectionName"), s.canOperate) { v -> model.draft { it.copy(label = v) } }
                            ModelSettingsChoice(l.text("modelSettings.protocol"), d.protocol, protocols, false) {}
                            Text(l.text("modelSettings.endpoint") + " · " + d.endpoint, color = Palette.muted)
                        }
                        Text(l.text("modelSettings.endpointScope"), color = Palette.muted, fontSize = 12.sp)
                        Field(d.timeout, l.text("modelSettings.timeout"), s.canOperate) { v -> model.draft { it.copy(timeout = v) } }
                        Field(d.output, l.text("modelSettings.outputLimit"), s.canOperate) { v -> model.draft { it.copy(output = v) } }
                        Text(l.text("modelSettings.outputNotBudget"), color = Palette.muted, fontSize = 12.sp)
                        Text(l.text("modelSettings.secureOnly"), color = Palette.muted, fontSize = 12.sp)
                        Text(l.text("modelSettings.credentialBlank"), color = Palette.muted, fontSize = 12.sp)
                        Text(l.text("modelSettings.configurationOnly"), color = Palette.muted, fontSize = 12.sp)
                        if (s.channel == null) {
                            Field(d.model, l.text("modelSettings.manualModel"), s.canOperate) { v -> model.draft { it.copy(model = v) } }
                        } else {
                            if (d.model.isNotBlank()) {
                                val metadata = models.firstOrNull { it.optString("id") == d.model }
                                val known = metadata?.optLong("context_window")?.takeIf { it > 0 }
                                Text(if (known == null) l.text("modelSettings.contextUnknown")
                                    else l.text("modelSettings.contextKnown", known.toString(), metadata?.optString("context_source").orEmpty()),
                                    color = Palette.muted, fontSize = 12.sp)
                                Field(capacity, l.text("modelSettings.conservativeCapacity"), s.saved && password.isEmpty()) { capacity = it }
                                TextButton(onClick = { model.capacity(capacity) }, enabled = s.saved && password.isEmpty()) {
                                    Text(l.text("modelSettings.saveCapacity"))
                                }
                            }
                            Text(l.text("modelSettings.defaultScope"), color = Palette.muted, fontSize = 12.sp)
                            Text(l.text("modelSettings.realCallNotice"), color = Palette.muted, fontSize = 12.sp)
                            TextButton(onClick = { confirm = "modelSettings.deleteCredential" }, enabled = s.saved && password.isEmpty()) {
                                Text(l.text("modelSettings.deleteCredential"))
                            }
                            TextButton(onClick = { confirm = "modelSettings.deleteConnection" }, enabled = s.saved && password.isEmpty()) {
                                Text(l.text("modelSettings.deleteConnection"))
                            }
                        }
                        OutlinedButton(onClick = model::save, enabled = s.canOperate && password.isEmpty(),
                            modifier = Modifier.fillMaxWidth()) { Text(l.text("modelSettings.saveConfiguration")) }
                        OutlinedButton(onClick = { password = ""; model.reload() }, enabled = !s.busy,
                            modifier = Modifier.fillMaxWidth()) { Text(l.text("modelSettings.reload")) }
                    }
                }
            }
        }
    }
    confirm?.let { action ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(l.text("mobile.confirmDelete")) },
            text = { Text(l.text(action)) },
            confirmButton = { TextButton(onClick = {
                confirm = null; password = ""
                if (action == "modelSettings.deleteConnection") model.deleteConnection() else model.deleteCredential()
            }) { Text(l.text("common.delete")) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(l.text("common.cancel")) } })
    }
}

@Composable
private fun Field(value: String, label: String, enabled: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, enabled = enabled, label = { Text(label) },
        singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp))
}

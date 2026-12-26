// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.settings

import android.text.TextUtils
import android.view.View
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import android.text.format.Formatter
import kotlinx.coroutines.ensureActive
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.concat.editor.concat
import app.concat.editor.engine.ProductPreferencesAccess
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.Palette
import app.concat.editor.ui.icons.ConcatIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale

/** Preset sources save immediately. A custom URL requires explicit Apply. No downloads
 * occur simply because the user opens the settings screen. */
@Composable
internal fun DownloadPreferencesRow() {
    val locale = LocalMobileLocale.current
    val context = LocalContext.current
    val storage by produceState<Pair<Long, Long>?>(null, context) {
        value = withContext(Dispatchers.IO) {
            val root = context.cacheDir
            val bytes = root.walkTopDown().onEnter { it == root || !java.nio.file.Files.isSymbolicLink(it.toPath()) }
                .sumOf { file ->
                    ensureActive()
                    if (file.isFile && !java.nio.file.Files.isSymbolicLink(file.toPath())) file.length() else 0L
                }
            root.usableSpace to bytes
        }
    }
    val access = context.concat.api.engine as? ProductPreferencesAccess
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<JSONObject?>(null) }
    var source by remember { mutableStateOf("") }
    var base by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var showPaths by remember { mutableStateOf(false) }
    val names = listOf(
        "auto" to locale.text("settings.automatic"),
        "mirror" to locale.text("settings.concatsMirror"),
        "hf-mirror" to "hf-mirror.com",
        "upstream" to locale.text("settings.originalSource"),
        "custom" to locale.text("settings.customUrl"),
        "modelscope" to locale.text("settings.modelscope"),
    )
    fun accept(value: JSONObject) {
        snapshot = value
        source = value.getString("source")
        base = value.getString("base")
    }
    suspend fun reload() {
        busy = true
        try {
            val value = withContext(Dispatchers.IO) {
                JSONObject(checkNotNull(access).downloadSettings())
            }
            accept(value)
            status = ""
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            snapshot = null
            status = "mobile.preferencesReadFailed"
        } finally { busy = false }
    }
    fun save(selected: String) {
        if (busy) return
        val current = snapshot
        val revision = current?.optString("revision").orEmpty()
        val edited = if (selected == "custom") base else current?.optString("base").orEmpty()
        busy = true
        scope.launch {
            try {
                accept(withContext(Dispatchers.IO) {
                    JSONObject(checkNotNull(access).saveDownloadSettings(revision, selected, edited))
                })
                status = "common.saved"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // No optimistic selection or success report. Reload
                // before another save after an uncertain commit.
                reload()
                status = "mobile.preferencesWriteFailed"
            } finally { busy = false }
        }
    }
    LaunchedEffect(access) { reload() }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(locale.text("settings.modelsFetchedFirstTime"), color = Palette.muted)
        if (snapshot != null) {
            Box(Modifier.fillMaxWidth()) {
                Group {
                    Setting(ConcatIcons.Import, names.firstOrNull { it.first == source }?.second.orEmpty(),
                        enabled = !busy) { expanded = true }
                }
                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    names.forEach { (id, label) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = {
                            expanded = false
                            status = ""
                            if (id == "custom") source = id
                            else if (id == snapshot?.optString("source")) snapshot?.let(::accept)
                            else save(id)
                        })
                    }
                }
            }
            if (source == "modelscope") Text(locale.text("settings.modelscopeHint"), color = Palette.muted)
            if (source == "custom") OutlinedTextField(base, { base = it },
                label = { Text(locale.text("settings.customUrl")) }, singleLine = true,
                textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                enabled = !busy, modifier = Modifier.fillMaxWidth())
            val current = snapshot
            val changed = current != null && (current.optString("source") != source ||
                (source == "custom" && current.optString("base") != base))
            if (source == "custom" && changed) {
                Button(onClick = { save(source) }, enabled = !busy && base.isNotBlank(),
                    modifier = Modifier.align(Alignment.End)) { Text(locale.text("common.apply")) }
            }
            TextButton(onClick = { showPaths = true }) {
                Text(locale.text("settings.modelDownloadLocation", "").trimEnd(' ', ':', '：'))
            }
            val paths = listOf(current?.optString("transcriberPath").orEmpty(), current?.optString("speechPath").orEmpty())
            if (showPaths) {
                val appDirection = remember(locale.code) {
                    if (TextUtils.getLayoutDirectionFromLocale(Locale.forLanguageTag(locale.code)) == View.LAYOUT_DIRECTION_RTL) {
                        LayoutDirection.Rtl
                    } else {
                        LayoutDirection.Ltr
                    }
                }
                val dialogTitle = locale.text("settings.downloads")
                Dialog(onDismissRequest = { showPaths = false }) {
                    // Dialog creates a new window. Reapply the application's
                    // language direction inside its content composition.
                    CompositionLocalProvider(LocalLayoutDirection provides appDirection) {
                        Surface(
                            modifier = Modifier.widthIn(min = 280.dp, max = 560.dp).fillMaxWidth().semantics { paneTitle = dialogTitle },
                            shape = MaterialTheme.shapes.extraLarge,
                            color = MaterialTheme.colorScheme.surface,
                            tonalElevation = 6.dp,
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                Text(
                                    dialogTitle,
                                    modifier = Modifier.semantics { heading() },
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                                    paths.forEach {
                                        Text(
                                            it,
                                            modifier = Modifier.fillMaxWidth(),
                                            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = { showPaths = false },
                                    modifier = Modifier.align(Alignment.End),
                                ) {
                                    Text(locale.text("voiceover.close"))
                                }
                            }
                        }
                    }
                }
            }
        } else {
            TextButton(onClick = { scope.launch { reload() } }, enabled = !busy) {
                Text(locale.text("mobile.reloadPreferences"))
            }
        }
        storage?.let { (space, cache) ->
            Group {
                listOf("bkcut.mobile.availableSpace" to space, "bkcut.mobile.appCache" to cache).forEach { (key, bytes) ->
                    Row(Modifier.fillMaxWidth().padding(14.dp)) {
                        Text(locale.text(key), Modifier.weight(1f), color = Palette.text)
                        Text(Formatter.formatFileSize(context, bytes), color = Palette.muted)
                    }
                }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (status.isNotEmpty()) Text(locale.text(status), color = if (status == "common.saved") Palette.muted else MaterialTheme.colorScheme.error)
    }
}

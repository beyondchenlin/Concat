// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.concat.editor.api.MediaItem
import app.concat.editor.api.ApiException
import app.concat.editor.api.ProjectView
import app.concat.editor.api.ProjectTemplate
import app.concat.editor.api.TemplateLibrary
import app.concat.editor.concat
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.secondsLabel
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

data class TemplatesUi(
    val templates: List<ProjectTemplate> = emptyList(),
    val sourcePath: String? = null,
    val sourceMedia: List<MediaItem> = emptyList(),
    val slotIds: Set<String> = emptySet(),
    val selected: ProjectTemplate? = null,
    val selectedMedia: Map<String, Uri> = emptyMap(),
    val name: String = "",
    val busy: Boolean = false,
    val canCancel: Boolean = false,
    val error: Boolean = false,
    val readyPath: String? = null,
)

class TemplatesViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.concat
    private val library = TemplateLibrary(app.api)
    private val _ui = MutableStateFlow(TemplatesUi())
    val ui: StateFlow<TemplatesUi> = _ui
    private var entry: String? = null
    private var operation: Job? = null

    private suspend fun <T> withSource(path: String, action: suspend (ProjectView) -> T): T {
        val existing = try { app.api.get(path) }
        catch (error: ApiException) { if (error.code == "notOpen") null else throw error }
        val snapshot = existing ?: app.api.open(path)
        try { return action(snapshot) }
        finally {
            // Never close an already-open session: it can contain unsaved
            // user edits. Only the read session opened here belongs to us.
            if (existing == null) withContext(NonCancellable) { app.api.close(path, save = false) }
        }
    }

    fun enter(token: String, sourcePath: String?, sourceName: String) {
        if (entry == token || _ui.value.busy) return
        entry = token
        _ui.value = TemplatesUi(busy = true, sourcePath = sourcePath, name = sourceName)
        viewModelScope.launch {
            try {
                if (sourcePath == null) {
                    val templates = library.list()
                    _ui.update { it.copy(templates = templates) }
                } else {
                    // Read a snapshot only. Template choices never edit the source.
                    withSource(sourcePath) { snapshot ->
                        _ui.update { it.copy(sourceMedia = snapshot.media,
                            slotIds = snapshot.media.filter { media -> media.kind == "video" || media.kind == "image" }
                                .map { media -> media.id }.toSet()) }
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { _ui.update { it.copy(error = true) } }
            finally { _ui.update { it.copy(busy = false) } }
        }
    }

    fun name(value: String) { if (!_ui.value.busy) _ui.update { it.copy(name = value.take(120)) } }
    fun slot(id: String, enabled: Boolean) {
        if (_ui.value.busy || _ui.value.sourceMedia.none { it.id == id }) return
        _ui.update { it.copy(slotIds = if (enabled) it.slotIds + id else it.slotIds - id) }
    }
    fun select(template: ProjectTemplate) {
        if (_ui.value.busy) return
        _ui.update { it.copy(selected = template, selectedMedia = emptyMap(), name = template.name, error = false) }
    }
    fun picked(templatePath: String?, slotId: String?, uri: Uri?) {
        val current = _ui.value
        val selected = current.selected ?: return
        if (uri == null || slotId == null || current.busy || selected.path != templatePath ||
            selected.slots.none { it.mediaId == slotId }) return
        _ui.update { it.copy(selectedMedia = it.selectedMedia + (slotId to uri)) }
    }
    fun backToLibrary() {
        if (!_ui.value.busy) _ui.update { it.copy(selected = null, selectedMedia = emptyMap(), readyPath = null) }
    }
    fun dismissError() = _ui.update { it.copy(error = false) }
    fun pickerUnavailable() = _ui.update { it.copy(error = true) }
    fun cancel() { if (_ui.value.canCancel) operation?.cancel() }

    fun save() {
        val current = _ui.value
        val source = current.sourcePath ?: return
        if (current.busy || current.name.isBlank()) return
        _ui.update { it.copy(busy = true, error = false) }
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    withSource(source) { library.save(source, current.name.trim(), current.slotIds) }
                }
                _ui.update { it.copy(sourcePath = null, sourceMedia = emptyList(), slotIds = emptySet(), name = "") }
                val templates = library.list()
                _ui.update { it.copy(templates = templates) }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { _ui.update { it.copy(error = true) } }
            finally { _ui.update { it.copy(busy = false) } }
        }
    }

    fun create() {
        val current = _ui.value
        val template = current.selected ?: return
        if (current.busy || current.name.isBlank() || current.readyPath != null ||
            template.slots.any { it.mediaId !in current.selectedMedia }) return
        _ui.update { it.copy(busy = true, canCancel = true, error = false) }
        operation = viewModelScope.launch {
            var copied: File? = null
            var retained = false
            val operationName = "bkcut-template-" + UUID.randomUUID().toString()
            val project = File(app.projectsDir, operationName)
            try {
                val fills = withContext(Dispatchers.IO) {
                    val directory = File(app.mediaDir, operationName)
                    check(directory.mkdir())
                    copied = directory
                    template.slots.mapIndexed { index, slot ->
                        coroutineContext.ensureActive()
                        val uri = current.selectedMedia.getValue(slot.mediaId)
                        val display = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null } ?: "media"
                        // Native probing uses the leaf filename as the display name.
                        // Each slot owns a directory, so equal names never collide.
                        val file = TemplateSlotFiles.create(directory, index, display)
                        val stream = app.contentResolver.openInputStream(uri) ?: error("Media unavailable")
                        stream.use { input -> file.outputStream().use { output ->
                            val buffer = ByteArray(1 shl 20)
                            while (true) {
                                coroutineContext.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                            output.fd.sync()
                        } }
                        check(file.length() > 0)
                        slot.mediaId to file.absolutePath
                    }.toMap()
                }
                coroutineContext.ensureActive()
                _ui.update { it.copy(canCancel = false) }
                // Once native publication begins, finish or inspect the result.
                // Rotation never cancels this transaction or removes its media.
                withContext(NonCancellable) {
                    try {
                        library.create(template, app.projectsDir.absolutePath, operationName, fills)
                        retained = true
                        _ui.update { it.copy(readyPath = project.absolutePath) }
                        app.api.rename(project.absolutePath, current.name.trim())
                        app.api.close(project.absolutePath, save = false)
                    } catch (error: Exception) {
                        // A lost reply after publication is not permission to
                        // delete the media of a complete, recoverable project.
                        if (project.isDirectory) {
                            retained = true
                            app.api.open(project.absolutePath)
                            _ui.update { it.copy(readyPath = project.absolutePath) }
                            app.api.close(project.absolutePath, save = false)
                        }
                        throw error
                    }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { _ui.update { it.copy(error = true) } }
            finally {
                if (!retained) withContext(NonCancellable + Dispatchers.IO) { copied?.deleteRecursively() }
                _ui.update { it.copy(busy = false, canCancel = false) }
            }
        }
    }
}

@Composable
fun TemplatesScreen(
    entryToken: String, sourcePath: String?, sourceName: String,
    onBack: () -> Unit, onOpen: (String) -> Unit,
    model: TemplatesViewModel = viewModel(),
) {
    val ui by model.ui.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    var pendingSlot by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingTemplate by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        model.picked(pendingTemplate, pendingSlot, uri)
        pendingSlot = null
        pendingTemplate = null
    }
    LaunchedEffect(entryToken) { model.enter(entryToken, sourcePath, sourceName) }
    val goBack: () -> Unit = {
        if (ui.canCancel) model.cancel()
        else if (!ui.busy) {
            if (ui.selected != null && ui.readyPath == null) model.backToLibrary() else onBack()
        }
    }
    BackHandler(onBack = goBack)
    Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = goBack, enabled = !ui.busy) { Text(locale.text("phone.back")) }
            Text(locale.text("mediaPane.templates"), style = ConcatType.title, color = ConcatColors.fg)
        }
        if (ui.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(locale.text("bkcut.templates.working"), style = ConcatType.body, color = ConcatColors.fgMuted)
            if (ui.canCancel) TextButton(onClick = model::cancel) { Text(locale.text("common.cancel")) }
        }
        val selected = ui.selected
        val ready = ui.readyPath
        if (ready != null) {
            Spacer(Modifier.height(16.dp))
            TextButton(onClick = { onOpen(ready) }, enabled = !ui.busy) { Text(locale.text("start.openProject")) }
        } else if (ui.sourcePath != null) {
            OutlinedTextField(ui.name, model::name, enabled = !ui.busy, singleLine = true,
                label = { Text(locale.text("common.name")) }, modifier = Modifier.fillMaxWidth())
            Text(locale.text("bkcut.templates.sourceHelp"), color = ConcatColors.fgMuted,
                modifier = Modifier.padding(vertical = 12.dp))
            LazyColumn(Modifier.weight(1f)) {
                items(ui.sourceMedia, key = { it.id }) { media ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !ui.busy) { model.slot(media.id, media.id !in ui.slotIds) }
                        .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(media.id in ui.slotIds, { model.slot(media.id, it) }, enabled = !ui.busy)
                        Text(media.name, color = ConcatColors.fg, modifier = Modifier.weight(1f))
                    }
                }
            }
            TextButton(onClick = model::save, enabled = !ui.busy && ui.name.isNotBlank()) {
                Text(locale.text("studio.saveAsTemplate"))
            }
        } else if (selected != null) {
            OutlinedTextField(ui.name, model::name, enabled = !ui.busy, singleLine = true,
                label = { Text(locale.text("common.name")) }, modifier = Modifier.fillMaxWidth())
            Text(locale.text("bkcut.templates.fillHelp"), color = ConcatColors.fgMuted,
                modifier = Modifier.padding(vertical = 12.dp))
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(selected.slots, key = { it.mediaId }) { slot ->
                    Column {
                        Text(slot.name, color = ConcatColors.fg, style = ConcatType.title)
                        Text(secondsLabel(slot.seconds), color = ConcatColors.fgMuted)
                        TextButton(enabled = !ui.busy && pendingSlot == null, onClick = {
                            pendingSlot = slot.mediaId
                            pendingTemplate = selected.path
                            try {
                                picker.launch(arrayOf(when(slot.kind) {
                                    "video" -> "video/*"
                                    "image" -> "image/*"
                                    "audio" -> "audio/*"
                                    else -> "*/*"
                                }))
                            } catch (_: Exception) {
                                pendingSlot = null
                                pendingTemplate = null
                                model.pickerUnavailable()
                            }
                        }) {
                            Text(if (slot.mediaId in ui.selectedMedia) locale.text("bkcut.templates.selected")
                                else locale.text("bkcut.templates.choose"))
                        }
                    }
                }
            }
            TextButton(onClick = model::create, enabled = !ui.busy && ui.name.isNotBlank() &&
                selected.slots.all { it.mediaId in ui.selectedMedia }) { Text(locale.text("start.create")) }
        } else {
            if (ui.templates.isEmpty() && !ui.busy) {
                Text(locale.text("bkcut.templates.empty"), style = ConcatType.body, color = ConcatColors.fgMuted,
                    modifier = Modifier.padding(vertical = 24.dp))
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(ui.templates, key = { it.path }) { template ->
                    Column(Modifier.fillMaxWidth().background(ConcatColors.launchPanel)
                        .clickable(enabled = !ui.busy) { model.select(template) }.padding(16.dp)) {
                        Text(template.name, color = ConcatColors.fg, style = ConcatType.title)
                        Text("${template.width} × ${template.height}", color = ConcatColors.fgMuted)
                        Text(locale.text("bkcut.templates.slots", template.slots.size.toString()), color = ConcatColors.fgMuted)
                    }
                }
            }
        }
    }
    if (ui.error) AlertDialog(
        onDismissRequest = model::dismissError,
        text = { Text(locale.text("bkcut.templates.failed")) },
        confirmButton = { TextButton(onClick = model::dismissError) { Text(locale.text("bkcut.mobile.ok")) } },
    )
}

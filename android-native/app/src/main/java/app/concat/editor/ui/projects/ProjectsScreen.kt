// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.projects

import app.concat.editor.ui.material.visibleVideoProject
import android.app.Application
import app.concat.editor.quickcut.projectCards
import android.content.Intent
import app.concat.editor.R
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.LinearProgressIndicator
import app.concat.editor.engine.InitialProjectAccess
import app.concat.editor.engine.InitialProjectMedia
import app.concat.editor.settings.LocalMobileLocale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import app.concat.editor.settings.openedTimeText
import android.text.format.DateUtils
import app.concat.editor.ui.material.MaterialActionSheet
import app.concat.editor.ui.material.SheetOptionRow
import app.concat.editor.ui.material.SheetDivider
import android.text.format.Formatter
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.concat.editor.api.ProjectInfo
import app.concat.editor.concat
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.material.MaterialPickerPanel
import app.concat.editor.ui.secondsLabel
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One project's card: its recents entry, its frame and its length when the editor left them, and what its folder takes on the phone. */
data class ProjectCard(val info: ProjectInfo, val thumbnail: ImageBitmap?, val duration: Double?, val bytes: Long?)

// A fresh identity on reload invalidates a visible tile even if only its cover changed.
class ProjectEntry(val info: ProjectInfo)

data class ProjectsUi(
    val projects: List<ProjectEntry> = emptyList(),
    val loading: Boolean = true,
    val message: String? = null,
    val fake: Boolean = false,
    val importingMedia: Boolean = false,
    val prepared: InitialImportResult? = null,
)

data class InitialImportResult(val path: String, val skipped: Int)

/** The aspect choices for a new project, as frame sizes. */
enum class Aspect(val label: String, val width: Int, val height: Int) {
    Portrait("9:16", 1080, 1920),
    Landscape("16:9", 1920, 1080),
    Square("1:1", 1080, 1080),
}

private const val THUMBNAIL = ".concat-thumb.png"
private const val CARD = ".concat-card.json"

class ProjectsViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.concat
    private val _ui = MutableStateFlow(ProjectsUi())
    val ui: StateFlow<ProjectsUi> = _ui

    private var reloadJob: kotlinx.coroutines.Job? = null

    fun reload() {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            try {
                try {
                    app.quickProjects.initialize()
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    _ui.update { it.copy(message = "创建快剪示例失败，稍后重试。") }
                }
                val list = app.api.listProjects()
                app.quickProjects.refresh(list)
                val cards = withContext(Dispatchers.IO) {
                    projectCards(list, app.quickProjects.entries.value).filter { app.visibleVideoProject(it) }.map(::ProjectEntry)
                }
                _ui.update { it.copy(projects = cards, loading = false, fake = app.api.engine.isFake) }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                _ui.update { it.copy(loading = false, message = error.message) }
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val cardIO = Dispatchers.IO.limitedParallelism(2)

    // Shared by the edit grid and quick list for this workbench only.
    private val covers = ProjectCoverCache<ImageBitmap>()

    fun cachedCover(path: String) = covers.peek(path)

    suspend fun cover(info: ProjectInfo): ImageBitmap? = withContext(cardIO) {
        val folder = File(info.path)
        val thumb = File(folder, THUMBNAIL)
        if (!thumb.exists() && app.api.engine.isFake) {
            try {
                app.api.previewFrameTo(info.path, 0.5, thumb.absolutePath, 270, (270.0 * info.height / info.width.coerceAtLeast(1)).toInt())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
        }
        covers.load(info.path, thumb) {
            try {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
                BitmapFactory.decodeFile(thumb.absolutePath, opts)
                opts.inJustDecodeBounds = false
                val edge = maxOf(opts.outWidth, opts.outHeight)
                while (edge / opts.inSampleSize > 512) opts.inSampleSize *= 2
                BitmapFactory.decodeFile(thumb.absolutePath, opts)?.asImageBitmap()
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun details(info: ProjectInfo, image: ImageBitmap?): ProjectCard = withContext(cardIO) {
        val folder = File(info.path)
        val duration = try {
            File(folder, CARD).takeIf { it.exists() }?.let { JSONObject(it.readText()).optDouble("duration").takeIf { d -> !d.isNaN() && d > 0 } }
        } catch (_: Exception) {
            null
        }
        val context = currentCoroutineContext()
        val bytes = try {
            folder.walkTopDown().sumOf {
                context.ensureActive()
                if (it.isFile) it.length() else 0L
            }
        } catch (_: SecurityException) { null }
        ProjectCard(info, image, duration, bytes)
    }

    /** Copy only user-selected content into the app's media store, preserving
     * picker order. The native transaction probes before creating a project. */
    fun createFromMedia(uris: List<Uri>, title: String) {
        if (uris.isEmpty() || _ui.value.importingMedia || _ui.value.prepared != null) return
        val locale = app.mobileLocales.state.value
        val access = app.api.engine as? InitialProjectAccess
        if (access == null || uris.size > 50) {
            _ui.update { it.copy(message = locale.text("mobile.importLimit")) }
            return
        }
        _ui.update { it.copy(importingMedia = true, message = null) }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val copied = mutableListOf<InitialProjectMedia>()
                    var copyFailures = 0
                    var nativeStarted = false
                    try {
                        for (uri in uris) {
                            coroutineContext.ensureActive()
                            var target: File? = null
                            try {
                                val originalDisplay = app.contentResolver.query(
                                    uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
                                )?.use { if (it.moveToFirst()) it.getString(0) else null }
                                val display = originalDisplay ?: locale.text("common.media")
                                val safe = (originalDisplay ?: "media").replace(Regex("[^A-Za-z0-9_.-]"), "_").takeLast(120)
                                val file = File.createTempFile("picked-", "-" + safe, app.mediaDir)
                                target = file
                                val input = app.contentResolver.openInputStream(uri) ?: error("Media unavailable")
                                input.use { stream ->
                                    file.outputStream().use { output ->
                                        val buffer = ByteArray(1 shl 20)
                                        while (true) {
                                            coroutineContext.ensureActive()
                                            val n = stream.read(buffer)
                                            if (n < 0) break
                                            output.write(buffer, 0, n)
                                        }
                                        output.fd.sync()
                                    }
                                }
                                if (file.length() == 0L) error("Empty media")
                                copied.add(InitialProjectMedia(file.absolutePath, display))
                            } catch (cancel: CancellationException) {
                                target?.delete()
                                throw cancel
                            } catch (_: Exception) {
                                target?.delete()
                                copyFailures++
                            }
                        }
                        if (copied.isEmpty()) return@withContext null
                        val stamp = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date())
                        val name = title + " " + stamp + "-" + UUID.randomUUID().toString().take(8)
                        coroutineContext.ensureActive()
                        nativeStarted = true
                        val reply = JSONObject(access.createFromMedia(
                            app.projectsDir.absolutePath, name, copied,
                        ))
                        val rejected = reply.getJSONArray("rejected")
                        val indices = (0 until rejected.length()).map { rejected.getInt(it) }.toSet()
                        check(indices.size == rejected.length() && indices.all { it in copied.indices })
                        val path = if (reply.isNull("path")) null else reply.getString("path")
                        if (path == null) check(indices.size == copied.size)
                        indices.forEach { File(copied[it].path).delete() }
                        if (path == null) null else InitialImportResult(path, copyFailures + indices.size)
                    } finally {
                        // An ambiguous native result may have published a
                        // complete project. Never delete its copied media.
                        if (!nativeStarted) copied.forEach { File(it.path).delete() }
                    }
                }
                if (result == null) {
                    _ui.update { it.copy(message = locale.text("mobile.importNoMedia")) }
                } else {
                    _ui.update { it.copy(prepared = result) }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                _ui.update { it.copy(message = locale.text("mobile.importFailed")) }
                reload()
            } finally {
                _ui.update { it.copy(importingMedia = false) }
            }
        }
    }

    fun takePrepared(result: InitialImportResult): String? {
        if (_ui.value.prepared != result) return null
        _ui.update { it.copy(prepared = null) }
        return result.path
    }

    /** Creates a new native project directly from local Material Library file paths. */
    fun createFromLocalPaths(paths: List<String>, title: String) {
        val valid = paths.filter { File(it).isFile }
        if (valid.isEmpty() || _ui.value.importingMedia || _ui.value.prepared != null) return
        val locale = app.mobileLocales.state.value
        val access = app.api.engine as? InitialProjectAccess
        if (access == null || valid.size > 50) {
            _ui.update { it.copy(message = locale.text("mobile.importLimit")) }
            return
        }
        _ui.update { it.copy(importingMedia = true, message = null) }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val items = valid.map { p -> InitialProjectMedia(p, File(p).name) }
                    val stamp = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date())
                    val name = "$title $stamp-${UUID.randomUUID().toString().take(8)}"
                    val reply = JSONObject(access.createFromMedia(app.projectsDir.absolutePath, name, items))
                    val rejected = reply.getJSONArray("rejected")
                    val path = if (reply.isNull("path")) null else reply.getString("path")
                    if (path == null) null else InitialImportResult(path, rejected.length())
                }
                if (result == null) _ui.update { it.copy(message = locale.text("mobile.importNoMedia")) }
                else _ui.update { it.copy(prepared = result) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                _ui.update { it.copy(message = locale.text("mobile.importFailed")) }
                reload()
            } finally {
                _ui.update { it.copy(importingMedia = false) }
            }
        }
    }

    fun create(name: String, aspect: Aspect, onOpen: (String) -> Unit) {
        viewModelScope.launch {
            try {
                val path = app.api.createProject(app.projectsDir.absolutePath, name.trim(), aspect.width, aspect.height, 30)
                onOpen(path)
            } catch (error: Exception) {
                _ui.update { it.copy(message = error.message) }
            }
        }
    }

    /** A new name: open, `project.save` with the name, close. */
    fun rename(project: ProjectInfo, name: String) {
        viewModelScope.launch {
            try {
                check(app.quickProjects.entry(project.path)?.builtIn != true) { "内置快剪不能重命名" }
                app.api.open(project.path)
                try {
                    app.api.rename(project.path, name.trim())
                } finally {
                    app.api.close(project.path, save = false)
                }
                app.api.refreshRecentName(project.path)
                app.quickProjects.refresh(listOf(project.copy(name = name.trim())))
            } catch (error: Exception) {
                _ui.update { it.copy(message = error.message) }
            }
            reload()
        }
    }

    /** The native transaction publishes a complete, independently identified copy. */
    fun duplicate(project: ProjectInfo) {
        viewModelScope.launch {
            try {
                val name = uniqueName(app.mobileLocales.state.value.text("bkcut.mobile.projectCopyName", project.name))
                app.api.duplicateProject(project.path, name)
            } catch (error: Exception) {
                _ui.update { it.copy(message = error.message ?: app.mobileLocales.state.value.text("bkcut.mobile.projectCopyFailed")) }
            }
            reload()
        }
    }

    /** The project packed into a template, as the window's Save as template does: open, `template.save`, close. */
    fun saveTemplate(project: ProjectInfo) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            try {
                app.api.open(project.path)
                val saved = try {
                    app.api.saveTemplate(project.path, project.name)
                } finally {
                    app.api.close(project.path, save = false)
                }
                _ui.update {
                    it.copy(
                        message = if (saved.slots.isEmpty()) context.getString(R.string.phoneTemplates_savedNoSlots, saved.name)
                        else context.getString(R.string.studio_savedTemplate, saved.name),
                    )
                }
            } catch (error: Exception) {
                _ui.update { it.copy(message = error.message) }
            }
        }
    }

    private fun uniqueName(base: String): String {
        val taken = _ui.value.projects.map { it.info.name }.toSet()
        if (base !in taken) return base
        var n = 2
        while ("$base $n" in taken) n++
        return "$base $n"
    }

    fun cancelQuick(project: ProjectInfo) {
        viewModelScope.launch {
            try {
                app.quickProjects.cancel(project.path)
                _ui.update { it.copy(message = "已取消快剪，原工程已保留") }
                reload()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(message = e.message ?: "无法取消快剪") }
            }
        }
    }

    fun delete(project: ProjectInfo) {
        viewModelScope.launch {
            try {
                app.quickProjects.deleteOrdinary(project.path)
                covers.forget(project.path)
            } catch (error: Exception) {
                _ui.update { it.copy(message = error.message) }
            }
            reload()
        }
    }

    fun dismissMessage() = _ui.update { it.copy(message = null) }
}

/** Two project cards beside each other on a phone held upright, more as the window is wider. */
@Composable
private fun tileColumns() = (LocalConfiguration.current.screenWidthDp / 200).coerceAtLeast(2)

/**
 * Home: a big New project card, quick actions, and the projects as a grid
 * of cards with their frames, lengths and dates. A long press on a card
 * renames, duplicates or deletes it.
 */
@Composable
fun ProjectsScreen(
    onOpen: (path: String, tool: String?) -> Unit,
    onSettings: (() -> Unit)? = null,
    onSecondaryPageChange: (Boolean) -> Unit = {},
    externalOpenTemplatesToken: String? = null,
    onExternalTemplatesConsumed: () -> Unit = {},
    model: ProjectsViewModel = viewModel(),
) {
    val ui by model.ui.collectAsStateWithLifecycle()
    val locale = LocalMobileLocale.current
    val appContext = LocalContext.current.concat
    val quickEntries by appContext.quickProjects.entries.collectAsStateWithLifecycle()
    val importer = appContext.legacyImports
    val importState by importer.ui.collectAsStateWithLifecycle()
    val pendingImports by importer.pending.collectAsStateWithLifecycle()
    val importPicker by importer.picker.collectAsStateWithLifecycle()
    // Save only opaque request associations, never source URIs or grants.
    // These are restored before the launchers register their result callbacks.
    var oldProjectTreeToken by rememberSaveable { mutableStateOf<String?>(null) }
    var oldProjectFileToken by rememberSaveable { mutableStateOf<String?>(null) }
    // These launchers stay registered in the same composition slots across
    // rotation and across all importer phases.
    val oldProjectFolder = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val token = oldProjectTreeToken
        oldProjectTreeToken = null
        importer.treeSelected(token, it.resultCode, it.data)
    }
    val oldProjectFile = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val token = oldProjectFileToken
        oldProjectFileToken = null
        importer.fileSelected(token, it.resultCode, it.data)
    }
    LaunchedEffect(importPicker, oldProjectTreeToken, oldProjectFileToken) {
        val request = importPicker
        if (request != null && oldProjectTreeToken == null && oldProjectFileToken == null &&
            importer.takePickerRequest(request)) {
            try {
                if (request.reference == null) {
                    oldProjectTreeToken = request.token
                    oldProjectFolder.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                } else {
                    oldProjectFileToken = request.token
                    oldProjectFile.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                }
            } catch (_: Exception) {
                if (oldProjectTreeToken == request.token) oldProjectTreeToken = null
                if (oldProjectFileToken == request.token) oldProjectFileToken = null
                importer.pickerUnavailable(request.token)
            }
        }
    }
    LaunchedEffect(Unit) { importer.discoverPending() }
    val album = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        model.createFromMedia(uris, locale.text("common.untitledProject"))
    }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        model.createFromMedia(uris, locale.text("common.untitledProject"))
    }
    val prepared = ui.prepared
    LaunchedEffect(prepared, ui.importingMedia) {
        if (!ui.importingMedia && prepared != null && prepared.skipped == 0) {
            model.takePrepared(prepared)?.let { onOpen(it, null) }
        }
    }
    if (ui.importingMedia) {
        BackHandler { }
        Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(locale.text("import.title"), color = ConcatColors.fg, style = ConcatType.title)
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        return
    }
    var templatesVisible by rememberSaveable { mutableStateOf(false) }
    var templateEntry by rememberSaveable { mutableStateOf("") }
    var templateSource by rememberSaveable { mutableStateOf<String?>(null) }
    var templateSourceName by rememberSaveable { mutableStateOf("") }
    var materialPickerOpen by remember { mutableStateOf(false) }

    LaunchedEffect(externalOpenTemplatesToken) {
        if (!externalOpenTemplatesToken.isNullOrBlank()) {
            templateSource = null
            templateSourceName = ""
            templateEntry = externalOpenTemplatesToken
            templatesVisible = true
            onExternalTemplatesConsumed()
        }
    }
    LaunchedEffect(templatesVisible, importState != null, prepared != null) {
        onSecondaryPageChange(templatesVisible || importState != null || prepared != null)
    }
    if (prepared != null) {
        BackHandler { }
        Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.Center) {
            Text(locale.text(if (prepared.skipped > 0) "mobile.importPartial" else "import.title",
                prepared.skipped.toString()), color = ConcatColors.fg)
            TextButton(onClick = { model.takePrepared(prepared)?.let { onOpen(it, null) } }) {
                Text(locale.text("start.openProject"))
            }
        }
        return
    }
    val activeImport = importState
    if (activeImport != null) {
        LegacyProjectImportScreen(
            state = activeImport,
            onBack = { importer.back(); model.reload() },
            onCancel = importer::cancel,
            onImport = importer::publish,
            onChooseDependency = importer::requestFilePicker,
            onCheckRecovery = importer::checkRecovery,
            onCheckCurrent = importer::checkCurrent,
            onChooseProjectAgain = importer::requestProjectPicker,
            onOpen = { importer.takeCompletedPath()?.let { model.reload(); onOpen(it, null) } },
        )
        return
    }
    if (templatesVisible) {
        TemplatesScreen(
            entryToken = templateEntry, sourcePath = templateSource, sourceName = templateSourceName,
            onBack = { templatesVisible = false; model.reload() },
            onOpen = { path -> templatesVisible = false; onOpen(path, null) },
        )
        return
    }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var creating by remember { mutableStateOf<String?>(null) }
    var templates by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<ProjectInfo?>(null) }
    var deleting by remember { mutableStateOf<ProjectInfo?>(null) }
    var cloudVisible by remember { mutableStateOf(false) }
    var cloudTarget by remember { mutableStateOf<CloudTarget?>(null) }
    if (cloudVisible) CloudProjects(cloudTarget, onChanged = model::reload, dismiss = {
        cloudVisible = false
        cloudTarget = null
    })
    LaunchedEffect(Unit) { model.reload() }
    app.concat.editor.startup.ReportHomeReady(
        ready = !ui.loading && ui.message == null && !ui.importingMedia && ui.prepared == null,
    )
    val shown = ui.projects.filter { query.isBlank() || it.info.name.contains(query.trim(), ignoreCase = true) }

    Box(Modifier.fillMaxSize().background(ConcatColors.page)) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(tileColumns()),
        modifier = Modifier.fillMaxSize().background(ConcatColors.page),
        contentPadding = PaddingValues(horizontal = Spacing.lg, vertical = Spacing.md),
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("BK CUT", style = ConcatType.display, color = ConcatColors.fg, modifier = Modifier.weight(1f))
                    if (!ui.fake) TextButton(onClick = { cloudVisible = true }) { Text("云同步") }
                    IconAction(if (searching) ConcatIcons.Close else ConcatIcons.Search, if (searching) locale.text("bkcut.mobile.stopSearching") else locale.text("start.searchProjects"), {
                        searching = !searching
                        if (!searching) query = ""
                    }, size = 20.dp)
                    if (onSettings != null) {
                        IconAction(ConcatIcons.Settings, app.concat.editor.settings.LocalMobileLocale.current.text("common.settings"), onSettings)
                    }
                }
                if (ui.fake) {
                    Text(locale.text("bkcut.mobile.fakeEngineWarning"), style = ConcatType.caption, color = ConcatColors.fgDim)
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            NewProjectCard { album.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    HomeCompactPill(ConcatIcons.Import, locale.text("bkcut.home.fromMaterials"), Modifier.weight(1f)) {
                        materialPickerOpen = true
                    }
                    HomeCompactPill(ConcatIcons.Folder, locale.text("bkcut.home.localFiles"), Modifier.weight(1f)) {
                        files.launch(arrayOf("image/*", "video/*", "audio/*"))
                    }
                    HomeCompactPill(ConcatIcons.Clock, locale.text("bkcut.home.legacyProject"), Modifier.weight(1f)) {
                        importer.requestProjectPicker()
                    }
                }
                if (pendingImports.isNotEmpty()) {
                    TextButton(onClick = importer::showPending) {
                        Text(locale.text("bkcut.mobile.importOldProjectRecover"))
                    }
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                QuickAction(ConcatIcons.Rows, locale.text("mediaPane.autoCaptions"), Modifier.weight(1f)) { creating = "captions" }
                QuickAction(ConcatIcons.Waveform, locale.text("speech.textToSpeech"), Modifier.weight(1f)) { creating = "speech" }
                QuickAction(ConcatIcons.Slot, locale.text("mediaPane.templates"), Modifier.weight(1f)) {
                    templateSource = null
                    templateSourceName = ""
                    templateEntry = UUID.randomUUID().toString()
                    templatesVisible = true
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(Modifier.padding(top = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                Text(locale.text("bkcut.mobile.projects"), style = ConcatType.title, color = ConcatColors.fg)
                if (ui.projects.isNotEmpty()) {
                    Text("  ${ui.projects.size}", style = ConcatType.label, color = ConcatColors.fgDim)
                }
            }
        }
        if (searching) {
            item(span = { GridItemSpan(maxLineSpan) }) { SearchField(query) { query = it } }
        }
        if (!ui.loading && shown.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    if (ui.projects.isEmpty()) locale.text("bkcut.mobile.noProjectsYet") else locale.text("start.noMatches", query),
                    style = ConcatType.body,
                    color = ConcatColors.fgMuted,
                    modifier = Modifier.padding(vertical = Spacing.xl),
                )
            }
        }
        items(shown, key = { it.info.path }) { entry ->
            val card = visibleCard(model, entry)
            val quick = quickEntries.firstOrNull { it.project.path == card.info.path }
            ProjectTile(
                card, quick,
                onOpen = { onOpen(card.info.path, null) },
                onRename = { renaming = card.info },
                onDuplicate = { model.duplicate(card.info) },
                onCloud = if (ui.fake || quick?.builtIn == true) null else { upload ->
                    cloudTarget = CloudTarget(card.info.path, card.info.name, upload)
                    cloudVisible = true
                },
                onSaveQuick = {
                    if (quick != null) model.cancelQuick(card.info)
                    else {
                        val message = if (appContext.quickProjects.add(card.info)) "已保存为快剪，点击将新建项目" else "工程正在删除"
                        android.widget.Toast.makeText(appContext, message, android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
                onSaveTemplate = {
                    templateSource = card.info.path
                    templateSourceName = card.info.name
                    templateEntry = UUID.randomUUID().toString()
                    templatesVisible = true
                },
                onDelete = { deleting = card.info },
            )
        }
    }
    if (materialPickerOpen) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).clickable { materialPickerOpen = false })
        Box(Modifier.align(Alignment.BottomCenter)) {
            MaterialPickerPanel(
                audioOnlyDefault = false,
                onPickGallery = { album.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                onPickFiles = { files.launch(arrayOf("image/*", "video/*", "audio/*")) },
                onConfirmFiles = { paths ->
                    model.createFromLocalPaths(paths, locale.text("common.untitledProject"))
                },
                onClose = { materialPickerOpen = false },
            )
        }
    }
    }

    creating?.let { tool ->
        NewProjectDialog(
            onDismiss = { creating = null },
            onCreate = { name, aspect ->
                creating = null
                model.create(name, aspect) { path -> onOpen(path, tool.ifEmpty { null }) }
            },
        )
    }
    renaming?.let { project ->
        NameDialog(locale.text("bkcut.mobile.renameProject"), project.name, locale.text("bkcut.mobile.rename"), onDismiss = { renaming = null }) {
            model.rename(project, it)
            renaming = null
        }
    }
    deleting?.let { project ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            containerColor = ConcatColors.launchRaised,
            title = { Text(locale.text("bkcut.mobile.deleteNamedProject", project.name), style = ConcatType.title) },
            text = { Text(locale.text("bkcut.mobile.deleteProjectHelp"), style = ConcatType.body, color = ConcatColors.fgMuted) },
            confirmButton = {
                TextButton(onClick = {
                    model.delete(project)
                    deleting = null
                }) { Text(app.concat.editor.settings.LocalMobileLocale.current.text("common.delete"), color = ConcatColors.danger) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(app.concat.editor.settings.LocalMobileLocale.current.text("common.cancel")) } },
        )
    }
    if (templates) {
        TemplatesSheet(onDismiss = { templates = false }, onOpen = { path ->
            templates = false
            model.reload()
            onOpen(path, null)
        })
    }
    ui.message?.let { message ->
        AlertDialog(
            onDismissRequest = model::dismissMessage,
            containerColor = ConcatColors.launchRaised,
            confirmButton = { TextButton(onClick = model::dismissMessage) { Text(locale.text("bkcut.mobile.ok")) } },
            text = { Text(message) },
        )
    }
}

@Composable
private fun NewProjectCard(onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(104.dp).clip(RoundedCornerShape(Radii.xl))
            .background(ConcatColors.launchRaised)
            .border(1.dp, ConcatColors.line, RoundedCornerShape(Radii.xl))
            .clickable(onClickLabel = app.concat.editor.settings.LocalMobileLocale.current.text("start.newProject"), onClick = onClick),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.xl), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(52.dp).clip(CircleShape).background(ConcatColors.accent), contentAlignment = Alignment.Center) {
                ConcatIcon(ConcatIcons.Plus, tint = ConcatColors.onAccent, size = 26.dp)
            }
            Spacer(Modifier.width(Spacing.lg))
            Text(
                app.concat.editor.settings.LocalMobileLocale.current.text("start.newProject"),
                style = ConcatType.title.copy(fontSize = ConcatType.title.fontSize * 1.15f),
                color = ConcatColors.fg,
                modifier = Modifier.weight(1f),
            )
            ConcatIcon(ConcatIcons.ChevronRight, tint = ConcatColors.fgDim, size = 18.dp)
        }
    }
}

@Composable
private fun HomeCompactPill(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier
            .height(38.dp)
            .clip(RoundedCornerShape(19.dp))
            .background(ConcatColors.launchPanel)
            .border(1.dp, ConcatColors.line, RoundedCornerShape(19.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        ConcatIcon(icon, tint = ConcatColors.fgMuted, size = 15.dp)
        Spacer(Modifier.width(5.dp))
        Text(label, style = ConcatType.caption, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun QuickAction(icon: ImageVector, label: String, modifier: Modifier, note: String? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Column(
        modifier.height(88.dp).clip(RoundedCornerShape(Radii.lg)).background(ConcatColors.launchPanel)
            .clickable(enabled = enabled, onClick = onClick).padding(Spacing.md),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(32.dp).clip(CircleShape).background(ConcatColors.raised), contentAlignment = Alignment.Center) {
                ConcatIcon(icon, tint = if (enabled) ConcatColors.accent else ConcatColors.fgDim, size = 18.dp)
            }
            Spacer(Modifier.weight(1f))
            if (note != null) {
                Text(note, style = ConcatType.badge, color = ConcatColors.fgDim,
                    modifier = Modifier.clip(RoundedCornerShape(Radii.xs)).background(ConcatColors.raised).padding(horizontal = 5.dp, vertical = 2.dp))
            }
        }
        Text(label, style = ConcatType.label, color = if (enabled) ConcatColors.fg else ConcatColors.fgDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit) {
    BasicTextField(
        value = query,
        onValueChange = onChange,
        singleLine = true,
        textStyle = ConcatType.body.copy(color = ConcatColors.fg),
        cursorBrush = SolidColor(ConcatColors.accent),
        decorationBox = { field ->
            Row(
                Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(Radii.md)).background(ConcatColors.launchField).padding(horizontal = Spacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ConcatIcon(ConcatIcons.Search, tint = ConcatColors.fgDim, size = 18.dp)
                Spacer(Modifier.width(Spacing.sm))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text(app.concat.editor.settings.LocalMobileLocale.current.text("start.searchProjects"), style = ConcatType.body, color = ConcatColors.fgDim)
                    field()
                }
            }
        },
    )
}

// Keep the last image across refreshes. Never reuse it for another project.
@Composable
private fun visibleCard(model: ProjectsViewModel, entry: ProjectEntry, withDetails: Boolean = true): ProjectCard {
    val info = entry.info
    var card by remember(model, info.path) {
        mutableStateOf(ProjectCard(info, model.cachedCover(info.path), null, null))
    }
    LaunchedEffect(model, entry, withDetails) {
        val cover = model.cover(info)
        card = card.copy(info = info, thumbnail = cover)
        if (withDetails) card = model.details(info, cover)
    }
    return card.copy(info = info)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProjectTile(card: ProjectCard, quick: app.concat.editor.quickcut.QuickEntry?, onOpen: () -> Unit, onRename: () -> Unit, onDuplicate: () -> Unit, onCloud: ((Boolean) -> Unit)?, onSaveQuick: () -> Unit, onSaveTemplate: () -> Unit, onDelete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val project = card.info
    Column(
        Modifier.clip(RoundedCornerShape(Radii.lg)).combinedClickable(
            onClick = onOpen,
            onLongClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                menu = true
            },
            onLongClickLabel = app.concat.editor.settings.LocalMobileLocale.current.text("phone.more"),
        ),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(0.92f).clip(RoundedCornerShape(Radii.lg)).background(ConcatColors.launchPanel)) {
            if (card.thumbnail != null) {
                Image(card.thumbnail, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Box(
                    Modifier.fillMaxSize().background(ConcatColors.launchRaised),
                    contentAlignment = Alignment.Center,
                ) { ConcatIcon(ConcatIcons.Film, tint = ConcatColors.fgMuted, size = 28.dp) }
            }
            card.duration?.let {
                Text(
                    secondsLabel(it),
                    style = ConcatType.badge.copy(fontFeatureSettings = "tnum"),
                    color = Color.White,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(Spacing.sm)
                        .clip(RoundedCornerShape(Radii.xs)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
            if (card.bytes != null) Text(
                Formatter.formatShortFileSize(LocalContext.current, card.bytes),
                style = ConcatType.badge,
                color = Color.White.copy(alpha = 0.85f),
                modifier = Modifier.align(Alignment.TopStart).padding(Spacing.sm)
                    .clip(RoundedCornerShape(Radii.xs)).background(Color.Black.copy(alpha = 0.45f)).padding(horizontal = 5.dp, vertical = 2.dp),
            )
            if (quick != null) Text(
                if (quick.builtIn) "内置快剪" else "快剪",
                modifier = Modifier.align(Alignment.BottomStart).padding(Spacing.sm)
                    .clip(RoundedCornerShape(Radii.xs)).background(ConcatColors.accent).padding(6.dp, 2.dp),
                style = ConcatType.badge, color = ConcatColors.onAccent,
            )
            Box(Modifier.align(Alignment.TopEnd)) {
                IconAction(ConcatIcons.More, app.concat.editor.settings.LocalMobileLocale.current.text("phone.more"), { menu = true }, tint = if (card.thumbnail == null) ConcatColors.fg else Color.White, size = 18.dp, box = 36.dp)
                if (menu) {
                    val locale = app.concat.editor.settings.LocalMobileLocale.current
                    val detail = listOfNotNull(card.bytes?.let { Formatter.formatShortFileSize(LocalContext.current, it) },
                        locale.openedTimeText(project.openedAt)).joinToString(" · ")
                    MaterialActionSheet(title = project.name, subtitle = detail, thumbnail = card.thumbnail,
                        onDismiss = { menu = false }) {
                        if (onCloud != null) {
                            SheetOptionRow("上传工程", ConcatIcons.Export, accent = true) {
                                menu = false
                                onCloud(true)
                            }
                            SheetOptionRow("下载工程", ConcatIcons.Import, accent = true) {
                                menu = false
                                onCloud(false)
                            }
                        }
                        if (quick?.builtIn != true) SheetOptionRow(locale.text("bkcut.mobile.rename"), ConcatIcons.TextMark) {
                            menu = false
                            onRename()
                        }
                        SheetOptionRow(locale.text("phone.duplicate"), ConcatIcons.Copy) {
                            menu = false
                            onDuplicate()
                        }
                        if (quick?.builtIn != true) SheetOptionRow(if (quick == null) "保存为快剪" else "取消快剪",
                            ConcatIcons.Sparkle) { menu = false; onSaveQuick() }
                        SheetOptionRow(locale.text("studio.saveAsTemplate"), ConcatIcons.Slot) {
                            menu = false
                            onSaveTemplate()
                        }
                        if (quick == null) {
                            SheetDivider()
                            SheetOptionRow(locale.text("common.delete"), ConcatIcons.Trash, danger = true) {
                                menu = false
                                onDelete()
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(project.name, style = ConcatType.label.copy(fontSize = ConcatType.body.fontSize), color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp))
        Text(app.concat.editor.settings.LocalMobileLocale.current.openedTimeText(project.openedAt), style = ConcatType.caption, color = ConcatColors.fgDim, modifier = Modifier.padding(horizontal = 2.dp, vertical = 1.dp))
    }
}

@Composable
private fun NewProjectDialog(onDismiss: () -> Unit, onCreate: (String, Aspect) -> Unit) {
    val locale = app.concat.editor.settings.LocalMobileLocale.current
    // A name of its own by default: a second "Untitled" would be refused as a folder that exists.
    var name by remember { mutableStateOf(locale.text("bkcut.mobile.projectNameAt", SimpleDateFormat("MMM d HH.mm", Locale.forLanguageTag(locale.code)).format(Date()))) }
    var aspect by remember { mutableStateOf(Aspect.Portrait) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ConcatColors.launchRaised,
        title = { Text(app.concat.editor.settings.LocalMobileLocale.current.text("start.newProject"), style = ConcatType.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text(app.concat.editor.settings.LocalMobileLocale.current.text("common.name")) })
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    for (option in Aspect.entries) {
                        ChoiceChip(option.label, selected = aspect == option, onClick = { aspect = option })
                    }
                }
                Text("30 fps", style = ConcatType.caption, color = ConcatColors.fgDim)
            }
        },
        confirmButton = { TextButton(onClick = { onCreate(name.ifBlank { locale.text("common.untitledProject") }, aspect) }) { Text(app.concat.editor.settings.LocalMobileLocale.current.text("start.create")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(app.concat.editor.settings.LocalMobileLocale.current.text("common.cancel")) } },
    )
}

@Composable
private fun NameDialog(title: String, current: String, action: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var name by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ConcatColors.launchRaised,
        title = { Text(title, style = ConcatType.title) },
        text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
        confirmButton = { TextButton(onClick = { onDone(name) }, enabled = name.isNotBlank()) { Text(action) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(app.concat.editor.settings.LocalMobileLocale.current.text("common.cancel")) } },
    )
}


@Composable
fun QuickProjectsScreen(onOpen: (String) -> Unit, onCompose: () -> Unit, model: ProjectsViewModel = viewModel()) {
    val context = LocalContext.current
    val store = context.concat.quickProjects
    val rows by store.entries.collectAsStateWithLifecycle()
    val ui by model.ui.collectAsStateWithLifecycle()
    var favorites by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf<ProjectInfo?>(null) }
    LaunchedEffect(Unit) { model.reload() }
    LaunchedEffect(ui.message) {
        ui.message?.let {
            android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show()
            model.dismissMessage()
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("快剪", Modifier.weight(1f), style = ConcatType.title, color = ConcatColors.fg)
            ChoiceChip("批量创建", selected = false, onClick = onCompose)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceChip("全部", selected = !favorites, onClick = { favorites = false })
            ChoiceChip("收藏", selected = favorites, onClick = { favorites = true })
        }
        Spacer(Modifier.height(12.dp))
        Text("点击快剪新建项目，原快剪保持不变", color = ConcatColors.fgMuted, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        val visible = rows.filter { !favorites || it.favorite }
        val byPath = remember(ui.projects) { ui.projects.associateBy { it.info.path } }
        if (visible.isEmpty() && !ui.loading) Text(if (favorites) "还没有收藏的快剪" else "在剪辑工程的 ⋯ 菜单中选择「保存为快剪」", color = ConcatColors.fgMuted)
        androidx.compose.foundation.lazy.LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(visible.size, key = { visible[it].project.path }) { index ->
                val row = visible[index]
                val info = row.project
                var menu by remember { mutableStateOf(false) }
                val present = app.concat.editor.quickcut.hasProjectManifest(File(info.path))
                val card = byPath[info.path]?.let { visibleCard(model, it, withDetails = false) }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(ConcatColors.launchPanel)
                    .clickable(enabled = present) { onOpen(info.path) }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(64.dp).clip(RoundedCornerShape(9.dp)).background(ConcatColors.launchRaised), contentAlignment = Alignment.Center) {
                        if (card?.thumbnail != null) Image(card.thumbnail, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        else ConcatIcon(ConcatIcons.Film, tint = ConcatColors.fgMuted, size = 26.dp)
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(info.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = ConcatColors.fg, style = ConcatType.label)
                        Spacer(Modifier.height(5.dp))
                        Text(if (!present) "工程文件不可用" else (if (row.pinned) "置顶 · " else "") + "${info.width} × ${info.height}",
                            style = ConcatType.caption, color = ConcatColors.fgMuted)
                    }
                    Text(if (row.favorite) "★" else "☆", Modifier.clickable { store.change(row.copy(favorite = !row.favorite)) }.padding(10.dp),
                        color = if (row.favorite) ConcatColors.accent else ConcatColors.fgMuted, fontSize = 24.sp)
                    Box {
                        IconAction(ConcatIcons.More, "更多", { menu = true }, tint = ConcatColors.fg, size = 20.dp, box = 40.dp)
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = ConcatColors.launchRaised) {
                            val i = rows.indexOf(row)
                            DropdownMenuItem(text = { Text(if (row.pinned) "取消置顶" else "置顶") },
                                leadingIcon = { ConcatIcon(ConcatIcons.AlignTop, size = 20.dp) }, onClick = { menu = false; store.change(row.copy(pinned = !row.pinned)) })
                            for (delta in listOf(-1, 1)) DropdownMenuItem(text = { Text(if (delta < 0) "上移" else "下移") },
                                leadingIcon = { ConcatIcon(if (delta < 0) ConcatIcons.ChevronUp else ConcatIcons.ChevronDown, size = 20.dp) },
                                enabled = rows.getOrNull(i + delta)?.pinned == row.pinned && !favorites,
                                onClick = { menu = false; store.move(row, delta) })
                            if (!row.builtIn) DropdownMenuItem(text = { Text("重命名") },
                                leadingIcon = { ConcatIcon(ConcatIcons.TextMark, size = 20.dp) }, enabled = present, onClick = { menu = false; rename = info })
                            if (!row.builtIn) DropdownMenuItem(text = { Text("取消快剪") },
                                leadingIcon = { ConcatIcon(ConcatIcons.Close, size = 20.dp) }, onClick = {
                                menu = false
                                model.cancelQuick(info)
                            })
                        }
                    }
                }
            }
        }
    }
    rename?.let { p -> NameDialog("重命名", p.name, "保存", { rename = null }) { model.rename(p, it); rename = null } }
}

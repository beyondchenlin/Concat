// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.settings

import app.concat.editor.settings.captionModelChoice
import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.concat.editor.BuildConfig
import app.concat.editor.api.ModelInfo
import app.concat.editor.api.VersionInfo
import app.concat.editor.concat
import app.concat.editor.models.sizeLabel
import app.concat.editor.profile.ProfileTransferActivity
import app.concat.editor.profile.ProfileTransferText
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.settings.modelLabelText
import app.concat.editor.ui.Palette
import app.concat.editor.ui.editor.AssistantWarmup
import app.concat.editor.ui.editor.ModelFacts
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.Appearance
import app.concat.editor.ui.theme.ConcatColors
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.concat
    val models = app.models
    val fake get() = app.api.engine.isFake
    private val _version = MutableStateFlow<VersionInfo?>(null)
    val version: StateFlow<VersionInfo?> = _version

    fun loadVersion() {
        viewModelScope.launch {
            _version.value = try {
                app.api.version()
            } catch (_: Exception) {
                null
            }
        }
    }
}

private enum class Page { Home, Appearance, Providers, Sync, Network, Captions, Speech, Downloads, About }

@Composable
fun SettingsScreen(onBack: () -> Unit, model: SettingsViewModel = viewModel()) {
    val locale = LocalMobileLocale.current
    val context = LocalContext.current
    var captionChoice by remember { mutableStateOf(context.captionModelChoice) }
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    val back: () -> Unit = { if (page == Page.Home) onBack() else page = Page.Home }
    if (page == Page.Sync) {
        app.concat.editor.ui.projects.CloudProjects(null, onChanged = {}, dismiss = back)
        return
    }
    if (page == Page.Network) {
        Column(Modifier.fillMaxSize().background(Palette.background).safeDrawingPadding()) {
            app.concat.editor.generation.NetworkPane(onBack = back)
        }
        return
    }
    if (page == Page.Providers) {
        ModelConnectionsScreen(onBack = back)
        return
    }
    val captions = locale.text("phoneSettings.captionsModels")
    val speech = locale.text("phoneSettings.readAloudModels")
    val title = when (page) {
        Page.Appearance -> locale.text("settings.appearance")
        Page.Captions -> captions
        Page.Speech -> speech
        Page.Downloads -> locale.text("settings.downloads")
        Page.About -> locale.text("settings.about")
        else -> locale.text("common.settings")
    }
    val models by model.models.state.collectAsStateWithLifecycle()
    val version by model.version.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf<ModelInfo?>(null) }
    LaunchedEffect(page) {
        when (page) {
            // The hub displays cached counts. Only a local model page should
            // request the native catalogue, which verifies the speech backend.
            Page.Captions -> model.models.refreshModels()
            Page.Speech -> model.models.refresh()
            Page.About -> model.loadVersion()
            else -> Unit
        }
    }
    BackHandler(onBack = back)

    Column(Modifier.fillMaxSize().background(Palette.background).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) {
                Icon(
                    if (LocalLayoutDirection.current == LayoutDirection.Rtl) ConcatIcons.ChevronRight else ConcatIcons.ChevronLeft,
                    contentDescription = locale.text("mobile.back"),
                    tint = Palette.text,
                )
            }
            Text(title, color = Palette.text, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        }
        val home = androidx.compose.foundation.lazy.rememberLazyListState()
        val detail = androidx.compose.runtime.key(page) { androidx.compose.foundation.lazy.rememberLazyListState() }
        fun installed(list: List<ModelInfo>) = if (models.loaded)
            "${list.count { it.downloaded }} / ${list.size}" else ""
        LazyColumn(
            state = if (page == Page.Home) home else detail,
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (page) {
                Page.Home -> {
                    item { Heading(locale.text("settings.general")) }
                    item {
                        Group {
                            MobileLanguageRow()
                            Rule()
                            Setting(ConcatIcons.Sun, locale.text("settings.appearance"),
                                locale.text(if (Appearance.mode == "automatic") "bkcut.mobile.followSystem" else "settings.${Appearance.mode}"), swatch = true) { page = Page.Appearance }
                        }
                    }
                    item { Heading(locale.text("settings.models")) }
                    item {
                        Group {
                            Setting(ConcatIcons.Sparkle, locale.text("modelSettings.title")) { page = Page.Providers }
                            Rule()
                            Setting(ConcatIcons.CloudSync, "同步连接", "局域网电脑或云端 · 工程和素材") { page = Page.Sync }
                            Rule()
                            Setting(ConcatIcons.Link, "模型中心与网络服务", "LocalAI、桌面语音与任务记录") { page = Page.Network }
                            Rule()
                            AssistantPreloadRow()
                            Rule()
                            Setting(ConcatIcons.Waveform, captions, installed(models.info.transcribers)) { page = Page.Captions }
                            Rule()
                            Setting(ConcatIcons.Mic, speech, installed(models.info.speech)) { page = Page.Speech }
                            Rule()
                            Setting(ConcatIcons.Import, locale.text("bkcut.mobile.downloadSource")) { page = Page.Downloads }
                        }
                    }
                    item { Heading(locale.text("bkcut.mobile.projects")) }
                    item {
                        // The recovery catalogue reads three assets. Only load it when
                        // this group is composed, without blocking navigation.
                        val profileText = produceState<ProfileTransferText?>(null, locale.code) {
                            value = withContext(Dispatchers.IO) { ProfileTransferText(context) }
                        }.value
                        Group {
                            Setting(ConcatIcons.Folder, if (profileText == null) "…" else profileText.text("title")) {
                                context.startActivity(Intent(context, ProfileTransferActivity::class.java))
                            }
                            Rule()
                            Setting(ConcatIcons.Lock, if (profileText == null) "…" else profileText.text("reauthorizeProjects")) {
                                context.concat.legacyImports.requestProjectPicker()
                                onBack()
                            }
                        }
                    }
                    item {
                        Group {
                            Setting(ConcatIcons.Info, locale.text("settings.about"), "BK CUT  ${BuildConfig.VERSION_NAME}") { page = Page.About }
                        }
                    }
                }
                Page.Appearance -> item { AppearanceSettings() }
                Page.Downloads -> item { DownloadPreferencesRow() }
                Page.Captions, Page.Speech -> {
                    val list = if (page == Page.Captions) models.info.transcribers else models.info.speech
                    if (!models.loaded) item { Text(locale.text("mobile.loading"), color = Palette.muted) }
                    items(list, key = { it.id }) { info ->
                        ModelRow(info, models.downloads[info.id], onDownload = { model.models.download(info) },
                            onDelete = { deleting = info }, onPause = { model.models.pause(info.id) },
                            selected = captionChoice == info.id,
                            select = if (page == Page.Captions && info.downloaded) ({
                                captionChoice = if (captionChoice == info.id) null else info.id
                                context.captionModelChoice = captionChoice
                            }) else null)
                    }
                }
                Page.Providers, Page.Network, Page.Sync -> Unit
                Page.About -> {
                    item {
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Palette.surface).padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            About(locale.text("sysinfo.application"), "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                            About(locale.text("sysinfo.engine"), version?.concat ?: "...")
                            About("API", version?.apiVersion ?: "...")
                            About(locale.text("bkcut.mobile.runsOn"), if (model.fake) locale.text("bkcut.mobile.fakeEngine") else locale.text("mobile.nativeEngine"))
                            if (!version?.capabilities.isNullOrEmpty()) About(locale.text("bkcut.mobile.capabilities"), version?.capabilities.orEmpty().joinToString(", "))
                        }
                    }
                    item {
                        var noLog by remember { mutableStateOf(false) }
                        OutlinedButton(onClick = { noLog = !shareLatestLog(context) }, modifier = Modifier.fillMaxWidth()) {
                            Text(locale.text("mobile.shareLog"))
                        }
                        if (noLog) Text(locale.text("mobile.noLog"), color = Palette.muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }

    deleting?.let { info ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            confirmButton = {
                TextButton(onClick = {
                    model.models.delete(info)
                    deleting = null
                }) { Text(locale.text("common.delete")) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(locale.text("common.cancel")) } },
            text = { Text(locale.text("bkcut.mobile.deleteModelHelp", locale.modelLabelText(info.id, info.label), sizeLabel(info.sizeBytes, locale))) },
        )
    }
    models.error?.let { message ->
        AlertDialog(
            onDismissRequest = model.models::dismissError,
            confirmButton = { TextButton(onClick = model.models::dismissError) { Text(locale.text("bkcut.mobile.ok")) } },
            text = { Text(message) },
        )
    }
}

@Composable
private fun AssistantPreloadRow() {
    val context = LocalContext.current
    // Read preferences outside the first layout. Preserve the row and hit target
    // geometry while loading, and never expose an invented default to accessibility.
    var enabled by remember(context) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(context) {
        enabled = withContext(Dispatchers.IO) { AssistantWarmup.enabled(context) }
    }
    val current = enabled
    val toggle = if (current == null) Modifier else Modifier.toggleable(current, role = Role.Switch) {
        AssistantWarmup.setEnabled(context, it)
        enabled = it
    }
    Row(Modifier.fillMaxWidth().then(toggle).heightIn(min = 54.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(ConcatIcons.Clock, null, Modifier.size(20.dp), tint = Palette.muted)
        Text(LocalMobileLocale.current.text("bkcut.mobile.preloadAssistant"),
            Modifier.weight(1f).padding(horizontal = 14.dp), color = Palette.text, fontSize = 15.sp)
        if (current == null) Spacer(Modifier.size(52.dp, 32.dp))
        else Switch(checked = current, onCheckedChange = null)
    }
}

@Composable
internal fun Group(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Palette.surface), content = content)
}

@Composable
internal fun Rule() = HorizontalDivider(Modifier.padding(start = 50.dp), color = ConcatColors.line)

@Composable
internal fun Setting(icon: ImageVector, name: String, value: String = "", swatch: Boolean = false,
                     enabled: Boolean = true, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = click)
        .heightIn(min = 54.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(20.dp), tint = Palette.muted)
        Spacer(Modifier.width(14.dp))
        Text(name, Modifier.weight(1f), color = Palette.text, fontSize = 15.sp)
        if (swatch) Box(Modifier.padding(horizontal = 6.dp).size(11.dp)
            .background(Palette.accent, androidx.compose.foundation.shape.CircleShape))
        if (value.isNotBlank()) Text(value, Modifier.widthIn(max = 130.dp), maxLines = 1,
            overflow = TextOverflow.Ellipsis, fontSize = 13.sp, color = Palette.muted)
        Spacer(Modifier.width(6.dp))
        Icon(if (LocalLayoutDirection.current == LayoutDirection.Rtl) ConcatIcons.ChevronLeft else ConcatIcons.ChevronRight,
            null, Modifier.size(16.dp), tint = ConcatColors.fgDim)
    }
}

@Composable
private fun LanguageChoice(name: String, chosen: Boolean, onClick: () -> Unit) =
    Text(
        name,
        color = if (chosen) Palette.accent else Palette.text,
        fontSize = 15.sp,
        fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp),
    )

@Composable
private fun Heading(text: String) =
    Text(text, color = Palette.muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp))

@Composable
private fun About(label: String, value: String) {
    Row {
        Text(label, color = Palette.muted, fontSize = 13.sp, modifier = Modifier.width(88.dp))
        Text(value, color = Palette.text, fontSize = 13.sp)
    }
}

@Composable
private fun ModelRow(info: ModelInfo, download: app.concat.editor.models.ModelDownload?, onDownload: () -> Unit, onDelete: () -> Unit, onPause: () -> Unit,
                     selected: Boolean, select: (() -> Unit)?) {
    val progress = download?.fraction
    val locale = LocalMobileLocale.current
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Palette.surface).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(locale.modelLabelText(info.id, info.label), color = Palette.text, fontWeight = FontWeight.Medium)
                ModelFacts(info)
            }
            when {
                download != null && app.concat.editor.models.SpeechModel.find(info.id) != null ->
                    TextButton(onClick = onPause) {
                        Text(download.pauseLabel(locale.code.startsWith("zh")))
                    }
                progress != null -> Text("${(progress * 100).toInt()}%", color = Palette.accent, fontSize = 12.sp)
                info.downloaded && info.sizeBytes > 0 -> TextButton(onClick = onDelete) { Text(locale.text("common.delete")) }
                info.downloaded -> Text(locale.text("settings.modelReady"), color = Palette.muted, fontSize = 12.sp)
                else -> androidx.compose.material3.FilledTonalButton(onClick = onDownload) { Text(locale.text("settings.download")) }
            }
        }
        if (select != null) TextButton(onClick = select) {
            val zh = locale.code.startsWith("zh")
            Text(if (selected) (if (zh) "✓ 已选用 · 恢复自动推荐" else "✓ Selected · Use automatic")
                else (if (zh) "选用" else "Select"), color = if (selected) Palette.accent else Palette.text)
        }
        if (progress == null && info.partialBytes > 0) {
            TextButton(onClick = onDelete) {
                Text(locale.text("common.delete") + " · " + sizeLabel(info.partialBytes, locale))
            }
        }
        if (progress != null) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
    }
}

/**
 * Hands this run's log - the newest file in the engine's log folder - to
 * the share sheet, for a bug report. False when there is none.
 */
private fun shareLatestLog(context: Context): Boolean {
    val folder = File(context.filesDir, "${app.concat.editor.BuildConfig.PRODUCT_DATA_DIRECTORY}/logs")
    val newest = folder.listFiles { file -> file.isFile && file.name.endsWith(".log") }
        ?.maxByOrNull { it.lastModified() }
        ?: return false
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", newest)
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, "BK CUT log ${newest.name}")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // The chooser reads the file too, for its preview; the grant reaches
    // it through the clip.
    send.clipData = ClipData.newRawUri(newest.name, uri)
    context.startActivity(Intent.createChooser(send, context.concat.mobileLocales.state.value.text("mobile.shareLog")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    return true
}

@Composable
private fun MobileLanguageRow() {
    val locale = LocalMobileLocale.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    Setting(ConcatIcons.Book, locale.text("settings.language"), locale.languages[locale.code] ?: locale.code,
        enabled = !working) { choosing = true }
    fun select(code: String) {
        choosing = false
        working = true
        error = false
        scope.launch {
            try {
                error = !context.concat.mobileLocales.select(code)
                if (!error && context is Activity) AppLanguage.pick(context, code)
            }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { error = true }
            finally { working = false }
        }
    }
    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false }, confirmButton = {},
        title = { Text(locale.text("settings.language")) },
        text = {
            LazyColumn {
                items(locale.languages.entries.toList()) { (code, name) ->
                    LanguageChoice(name, locale.code == code) { select(code) }
                }
            }
        },
    )
    if (error) Text(locale.text("mobile.languageFailed"), color = Palette.muted)
}

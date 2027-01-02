// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.material.MaterialItem
import app.concat.editor.quickcut.CopyFileParser
import app.concat.editor.quickcut.CopyImportResult
import app.concat.editor.quickcut.CopyPack
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.quickcut.BgmLibrarySheet
import app.concat.editor.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal enum class MaterialSection(val label: String) { Video("视频"), Bgm("BGM"), Copy("文案") }

@Composable
private fun RowScope.SectionTabs(section: MaterialSection, choose: (MaterialSection) -> Unit) {
    MaterialSection.entries.forEach { item ->
        val active = section == item
        Column(Modifier.weight(1f).heightIn(min = 44.dp).selectable(active, role = Role.Tab, onClick = { choose(item) }),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(item.label, style = ConcatType.body, color = if (active) ConcatColors.accent else ConcatColors.fgMuted,
                maxLines = 1)
            Spacer(Modifier.height(4.dp))
            Box(Modifier.width(20.dp).height(2.dp).background(if (active) ConcatColors.accent else ConcatColors.page))
        }
    }
}

@Composable
internal fun MaterialHeader(section: MaterialSection, onSection: (MaterialSection) -> Unit,
                            overlay: Boolean, toggleOverlay: () -> Unit, more: () -> Unit) {
    val locale = LocalMobileLocale.current
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = Spacing.md, bottom = Spacing.xs)) {
        val twoRows = maxWidth < 324.dp * LocalDensity.current.fontScale || !locale.code.startsWith("zh")
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(locale.text("bkcut.material.title"), style = ConcatType.display, color = ConcatColors.fg,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = if (twoRows) Modifier.weight(1f) else Modifier.padding(end = 8.dp))
                if (!twoRows) SectionTabs(section, onSection)
                IconAction(ConcatIcons.Frame, locale.text(if (overlay) "bkcut.material.overlayOn" else "bkcut.material.overlayOff"),
                    onClick = toggleOverlay, tint = if (overlay) ConcatColors.accent else ConcatColors.fg)
                IconAction(ConcatIcons.More, "素材工具", onClick = more)
            }
            if (twoRows) Row(Modifier.fillMaxWidth()) { SectionTabs(section, onSection) }
        }
    }
}

private fun Context.documentName(uri: Uri, fallback: String) = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }
}.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback

@Composable
internal fun MaterialMusic(onBack: () -> Unit, use: (String) -> Unit) {
    val context = LocalContext.current
    val library = context.concat.bgmLibrary
    val scope = rememberCoroutineScope()
    val tracks by library.tracks.collectAsStateWithLifecycle()
    var remove by remember { mutableStateOf<String?>(null) }
    fun save(import: () -> Boolean) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching(import).getOrDefault(false) }
            Toast.makeText(context, if (ok) "已保存到常用 BGM" else "无法导入音频", Toast.LENGTH_SHORT).show()
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) save {
            val name = context.documentName(uri, "bgm.m4a")
            val ext = name.substringAfterLast('.', "").takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) } ?: "m4a"
            val temp = File.createTempFile("music-", ".$ext", context.cacheDir)
            try {
                context.contentResolver.openInputStream(uri)?.use { input -> temp.outputStream().use { input.copyTo(it) } }
                library.importFile(temp, name) != null
            } finally { temp.delete() }
        }
    }
    BgmLibrarySheet(tracks, activePath = null, embedded = true,
        onSelect = { path ->
            if (path != null && File(path).length() > 0) use(path)
            else Toast.makeText(context, "音频已失效，请重新导入", Toast.LENGTH_SHORT).show()
        },
        onImportAudio = { picker.launch(arrayOf("audio/*")) },
        onSaveExtractedToLibrary = { path, title -> save { library.importFile(File(path), title, "素材库音频") != null } },
        onTogglePin = library::togglePin, onToggleFavorite = library::toggleFavorite,
        onMoveUp = library::moveUp, onMoveDown = library::moveDown,
        onCycleVolume = library::cycleVolume, onToggleFade = library::toggleFadeOut,
        onDelete = { remove = it }, onClose = onBack)
    tracks.firstOrNull { it.id == remove }?.let { track ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("移出常用 BGM？") },
            text = { Text(track.name + " 将从列表移除。保留音频文件，已使用它的工程仍可播放。") },
            confirmButton = { TextButton(onClick = { remove = null; library.deleteTrack(track.id) }) { Text("移除") } },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("取消") } })
    }
}

@Composable
internal fun MaterialWriting(works: List<MaterialItem>, use: (String) -> Unit) {
    val context = LocalContext.current
    val library = context.concat.copyLibrary
    val packs by library.packs.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var filter by rememberSaveable { mutableIntStateOf(0) }
    // A provider can supply multi-megabyte lines. Keep oversized content out of saved state.
    var draft by remember { mutableStateOf<String?>(null) }
    var opened by remember { mutableStateOf<CopyPack?>(null) }
    var removing by remember { mutableStateOf<CopyPack?>(null) }
    var cloud by remember { mutableStateOf(false) }
    if (cloud) app.concat.editor.ui.projects.LibraryTransfers(null, writing = true, singleText = draft?.trim()) {
        cloud = false
        filter = 0
    }
    val studies = remember(works) { works.filter { it.studyDraft.isNotBlank() } }
    fun notice(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    fun save(title: String, lines: List<String>) {
        if (packs.size >= 40) { notice("文案包已满，请先整理已有文案"); return }
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) title else "$title ($it)" }
            .first { name -> packs.none { it.name == name } }
        library.savePack(name, lines)
        filter = 0
        draft = null
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val pack = withContext(Dispatchers.IO) {
                runCatching {
                    val name = context.documentName(uri, "文案.txt")
                    context.contentResolver.openInputStream(uri)?.use { CopyFileParser.read(name, it) }
                }.getOrNull() as? CopyImportResult.TextPack
            }
            if (pack == null || pack.lines.isEmpty()) notice("请选择包含文案的 TXT 文件")
            else if (pack.lines.any { it.length > 2000 }) notice("单条文案超过 2000 字，请分段后导入")
            else save(pack.name, pack.lines)
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("${packs.size} 包", Modifier.weight(1f), style = ConcatType.caption, color = ConcatColors.fgMuted)
        TextButton(onClick = { cloud = true }) { Text("云同步") }
        TextButton(onClick = { picker.launch(arrayOf("text/plain")) }) { Text("导入 TXT") }
        Button(onClick = { draft = "" }) { Text("写文案") }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("全部", "收藏", "视频学习稿").forEachIndexed { i, name ->
            ChoiceChip(name, filter == i, { filter = i })
        }
    }
    val shown = if (filter == 1) packs.filter { it.favorite } else packs
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (filter == 2) {
            if (studies.isEmpty()) item { SheetNote("在视频工具中提取文案并保存学习稿后，可在这里查看。") }
            items(studies, key = { it.key }) { item ->
                CopyCard(item.title, item.studyDraft, { draft = item.studyDraft }) {}
            }
        } else {
            if (shown.isEmpty()) item { SheetNote(if (filter == 1) "暂无收藏的文案" else "写一段文案或导入 TXT，选中后即可用于快剪。") }
            items(shown, key = { it.id }) { pack ->
                CopyCard(pack.name, pack.lines.firstOrNull().orEmpty(), { opened = pack }) {
                    Text("${pack.lines.size} 条", style = ConcatType.caption, color = ConcatColors.fgMuted)
                    IconAction(ConcatIcons.MaskStar, if (pack.favorite) "取消收藏" else "收藏",
                        { library.toggleFavoritePack(pack.id) }, tint = if (pack.favorite) ConcatColors.accent else ConcatColors.fgMuted)
                }
            }
        }
    }
    opened?.let { pack ->
        MaterialActionSheet(title = pack.name, subtitle = "点一条文案查看或用于快剪", onDismiss = { opened = null }, scrollable = false) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { library.togglePinPack(pack.id); opened = null }) { Text(if (pack.pinned) "取消置顶" else "置顶") }
                TextButton(onClick = { removing = pack; opened = null }) { Text("删除文案包") }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(pack.lines) { line ->
                    Text(line, Modifier.fillMaxWidth().clickable { opened = null; draft = line }.padding(vertical = 12.dp),
                        maxLines = 4, overflow = TextOverflow.Ellipsis, color = ConcatColors.fg)
                    SheetDivider()
                }
            }
        }
    }
    removing?.let { pack ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("删除文案包？") },
            text = { Text("将删除「${pack.name}」中的 ${pack.lines.size} 条文案。") },
            confirmButton = { TextButton(onClick = { library.deletePack(pack.id); removing = null }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("取消") } })
    }
    draft?.let { text ->
        val ready = text.isNotBlank() && text.length <= 2000
        AlertDialog(onDismissRequest = { draft = null }, title = { Text("文案") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(text, { draft = it }, Modifier.fillMaxWidth(), minLines = 4, maxLines = 9,
                        placeholder = { Text("在这里输入或粘贴文案") }, isError = text.length > 2000,
                        supportingText = { Text(if (text.length > 2000) "超过 2000 字，请分段使用" else "${text.length} / 2000") })
                    TextButton(enabled = ready, onClick = {
                        val body = text.trim()
                        save(body.lineSequence().first().take(20), listOf(body))
                    }) { Text("存为新文案") }
                    TextButton(enabled = ready, onClick = { cloud = true }) { Text("上传此条") }
                }
            },
            confirmButton = { Button(enabled = ready, onClick = { draft = null; use(text.trim()) }) { Text("用于快剪") } },
            dismissButton = { TextButton(onClick = { draft = null }) { Text("关闭") } })
    }
}

@Composable
private fun CopyCard(title: String, body: String, open: () -> Unit, actions: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(ConcatColors.launchPanel)
        .clickable(onClick = open).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = ConcatType.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = ConcatColors.fg)
            Text(body, style = ConcatType.body, maxLines = 2, overflow = TextOverflow.Ellipsis, color = ConcatColors.fgMuted)
        }
        actions()
    }
}

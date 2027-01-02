// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.concat.editor.concat
import app.concat.editor.material.CatalogPlan
import app.concat.editor.material.DownloadJob
import app.concat.editor.material.DownloadPhase
import app.concat.editor.material.Intake
import app.concat.editor.material.IntakeAudit
import app.concat.editor.material.MaterialItem
import app.concat.editor.material.MaterialSite
import app.concat.editor.material.MaterialSourceParser
import app.concat.editor.material.MaterialStore
import app.concat.editor.material.MaterialTransferService
import app.concat.editor.material.MaterialWorkTable
import app.concat.editor.material.Origins
import app.concat.editor.material.PersonalPackage
import app.concat.editor.material.age
import app.concat.editor.material.audit
import app.concat.editor.material.execute
import app.concat.editor.material.organize
import app.concat.editor.material.prepare
import app.concat.editor.material.recover
import app.concat.editor.material.sizeText
import app.concat.editor.material.space
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import java.io.File
import app.concat.editor.material.limitUnits
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** Shared by the library card overflow menu and the player tools. */
@Composable
internal fun MaterialWorkToolsSheet(
    item: MaterialItem,
    job: DownloadJob?,
    restricted: Boolean,
    onDismiss: () -> Unit,
    onToggleFavorite: () -> Unit,
    onOpenLabels: () -> Unit,
    onShareItem: () -> Unit,
    onOpenSource: () -> Unit,
    audioMode: Boolean = false,
    onEdit: (VideoAction) -> Unit,
    onDownloadOrTask: () -> Unit,
    onPickAlbumPages: () -> Unit,
    onAnalyzeSpeech: () -> Unit,
    onExtractOrOpenAudio: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenCreator: () -> Unit,
    onViewCover: () -> Unit,
    onShowDetails: () -> Unit,
    onCompleteMetadata: (forceRefresh: Boolean, restoreCover: Boolean) -> Unit,
    onOpenClean: () -> Unit,
) {
    val locale = LocalMobileLocale.current
    val isLiveTask = job?.live == true || job?.ready != null
    val canBrowser = !item.downloaded && !item.isAlbum && item.site != MaterialSite.LOCAL &&
        item.row.optString("mediaType") !in setOf("单图", "图集", "图文", "轮播") &&
        !item.row.optString("url").contains("/note/")
    val downloadLabel = when {
        isLiveTask -> "查看任务"
        item.isClearedMedia -> "重新下载原片"
        restricted -> "联网下载原片"
        else -> "下载原片"
    }
    var more by remember(item.key) { mutableStateOf(false) }
    var choosingSplit by remember(item.key, audioMode, item.isAlbum) { mutableStateOf(false) }
    var cloud by remember(item.key) { mutableStateOf(false) }
    var repair by remember(item.key) { mutableStateOf(false) }
    if (cloud) {
        SingleMaterialSheet(item, onDismiss)
        return
    }
    if (repair) {
        RepairShareSheet(item, onDismiss)
        return
    }
    val cover = rememberBoundedImageBitmap((item.thumbFile ?: item.coverFile)?.absolutePath, 160)
    MaterialActionSheet(title = item.title, thumbnail = cover,
        subtitle = listOf(item.site.labelZh, item.durationBadge, if (item.downloaded) "已下载" else "未下载")
            .filter { it.isNotBlank() }.joinToString(" · "), onDismiss = onDismiss) {
        SheetShortcutRow(buildList {
            add(SheetShortcut(ConcatIcons.MaskStar,
                locale.text(if (item.favorite) "bkcut.material.unfavorite" else "bkcut.material.favorite"),
                active = item.favorite) { onDismiss(); onToggleFavorite() })
            add(SheetShortcut(ConcatIcons.Tag, "标签分类") { onDismiss(); onOpenLabels() })
            add(SheetShortcut(ConcatIcons.Export, "分享清单") { onDismiss(); onShareItem() })
            if (item.site != MaterialSite.LOCAL)
                add(SheetShortcut(ConcatIcons.ArrowUpRight, "打开来源") { onDismiss(); onOpenSource() })
        })
        val quick = item.isAlbum || audioMode
        SheetShortcutRow(listOf(
            SheetShortcut(if (quick) ConcatIcons.Razor else ConcatIcons.Film, VideoAction.EDIT.title, accentBg = true) {
                onDismiss(); onEdit(VideoAction.EDIT)
            },
            if (quick) SheetShortcut(ConcatIcons.Sparkle, "送快剪", active = true) {
                onDismiss(); onEdit(VideoAction.QUICK)
            } else SheetShortcut(ConcatIcons.Split, "分割", active = true) { choosingSplit = true },
        ))
        if (!item.downloaded) SheetOptionRow(downloadLabel, icon = ConcatIcons.Import, accent = true) {
            onDismiss(); onDownloadOrTask()
        }
        SheetDivider()
        val actions = buildList {
            if (item.isAlbum && item.downloaded) add(SheetShortcut(ConcatIcons.Image, "图集选页") { onDismiss(); onPickAlbumPages() })
            if (!item.isAlbum && item.downloaded) add(SheetShortcut(ConcatIcons.Book, "提取文案") { onDismiss(); onAnalyzeSpeech() })
            if (!item.isAlbum && (item.downloaded || item.audioLocalPath.isNotEmpty())) {
                add(SheetShortcut(ConcatIcons.Music, if (item.audioLocalPath.isEmpty()) "分离音频" else "打开音频") {
                    onDismiss(); onExtractOrOpenAudio()
                })
            }
            if (item.hasPreview) add(SheetShortcut(ConcatIcons.Image, locale.text("bkcut.material.viewCover")) { onDismiss(); onViewCover() })
            if (item.hasKnownCreator) add(SheetShortcut(ConcatIcons.MaskCircle, "博主主页") { onDismiss(); onOpenCreator() })
            add(SheetShortcut(ConcatIcons.Info, "作品详情") { onDismiss(); onShowDetails() })
            if (item.site != MaterialSite.LOCAL) {
                val restore = item.isClearedCover
                add(SheetShortcut(ConcatIcons.Sparkle, if (restore) "重新获取封面" else "补全资料") {
                    onDismiss(); onCompleteMetadata(restore, restore)
                })
            }
            if (canBrowser) add(SheetShortcut(ConcatIcons.Search, "浏览器识别") { onDismiss(); onOpenBrowser() })
            if (canBrowser && item.site == MaterialSite.KS && !isLiveTask)
                add(SheetShortcut(ConcatIcons.Link, "补充分享链接") { repair = true })
        }
        for (row in actions.chunked(if (actions.size == 4) 2 else 3)) SheetShortcutRow(row)
        SheetDivider()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = !isLiveTask, onClick = { cloud = true }) { Text("云同步") }
            TextButton(onClick = { more = !more }) { Text(if (more) "收起管理" else "更多管理", color = ConcatColors.fg) }
        }
        if (more) {
            if (item.site != MaterialSite.LOCAL && !item.isClearedCover)
                SheetOptionRow("刷新资料", icon = ConcatIcons.Reset) { onDismiss(); onCompleteMetadata(true, false) }
            SheetOptionRow("清理", icon = ConcatIcons.Trash, danger = true) { onDismiss(); onOpenClean() }
        }
    }
    if (choosingSplit) {
        MaterialSplitDialog(onDismiss = { choosingSplit = false }) { action ->
            choosingSplit = false
            onDismiss()
            onEdit(action)
        }
    }
}

/** Batch selection tools sheet triggered from "已选 N ⋯". */
@Composable
internal fun MaterialBatchToolsSheet(
    items: List<MaterialItem>,
    restricted: Boolean,
    isTrash: Boolean,
    onDismiss: () -> Unit,
    onDownloadSelected: () -> Unit,
    onCompleteMetadata: (forceRefresh: Boolean) -> Unit,
    onToggleFavorite: (star: Boolean) -> Unit,
    onOpenLabels: () -> Unit,
    onShareSelected: () -> Unit,
    onSendToQuickCut: (() -> Unit)? = null,
    onSendToEdit: (() -> Unit)? = null,
    onOpenClean: () -> Unit,
) {
    val allStar = items.isNotEmpty() && items.all { it.favorite }
    val downloadedCount = items.count { it.downloaded && it.editableMediaPaths.isNotEmpty() }
    MaterialActionSheet(title = "已选 ${items.size} 条", onDismiss = onDismiss) {
        if (!isTrash) {
            if (downloadedCount < items.size) {
                SheetNote("还有 ${items.size - downloadedCount} 条原片不可用，请下载所选或返回调整选择")
            }
            if (downloadedCount == items.size && downloadedCount > 0 && (onSendToEdit != null || onSendToQuickCut != null)) {
                val shortcuts = buildList {
                    if (onSendToEdit != null) {
                        add(SheetShortcut(ConcatIcons.Razor, "批量剪辑 ($downloadedCount)", accentBg = true) {
                            onDismiss(); onSendToEdit()
                        })
                    }
                    if (onSendToQuickCut != null) {
                        add(SheetShortcut(ConcatIcons.Sparkle, "批量快剪 ($downloadedCount)", active = true) {
                            onDismiss(); onSendToQuickCut()
                        })
                    }
                }
                SheetShortcutRow(shortcuts)
                SheetDivider()
            }
            SheetOptionRow(if (restricted) "联网下载所选" else "下载所选", icon = ConcatIcons.Import, accent = true) {
                onDismiss(); onDownloadSelected()
            }
            SheetOptionRow("补全资料", icon = ConcatIcons.Sparkle) {
                onDismiss(); onCompleteMetadata(false)
            }
            SheetOptionRow("刷新资料", icon = ConcatIcons.Reset) {
                onDismiss(); onCompleteMetadata(true)
            }
            SheetDivider()
            SheetOptionRow(if (allStar) "取消本地收藏" else "本地收藏", icon = ConcatIcons.MaskStar) {
                onDismiss(); onToggleFavorite(!allStar)
            }
            SheetOptionRow("标签和分类", icon = ConcatIcons.Tag) {
                onDismiss(); onOpenLabels()
            }
            SheetOptionRow("分享清单", icon = ConcatIcons.Export) {
                onDismiss(); onShareSelected()
            }
        }
        SheetOptionRow(if (isTrash) "恢复或删除并留档" else "清理", icon = ConcatIcons.Trash, danger = true) {
            onDismiss(); onOpenClean()
        }
    }
}

/** Single/batch label, category and private note organizer (LibraryActions.labels parity). */
@Composable
internal fun MaterialLabelEditSheet(
    items: List<MaterialItem>,
    store: MaterialStore,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val single = items.singleOrNull()
    var label by remember(items) { mutableStateOf(single?.personal?.optString("label").orEmpty()) }
    var category by remember(items) { mutableStateOf(single?.personal?.optString("category").orEmpty()) }
    var note by remember(items) { mutableStateOf(single?.personal?.optString("note").orEmpty()) }
    var busy by remember { mutableStateOf(false) }

    MaterialActionSheet(
        title = if (single != null) "整理作品" else "批量整理 · ${items.size} 条",
        subtitle = if (single == null) "留空的字段保持不变" else single.title,
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SheetConfirmFooter(
                confirmLabel = if (busy) "保存中…" else "保存",
                confirmEnabled = !busy,
                onCancel = { if (!busy) onDismiss() },
                onConfirm = {
                    busy = true
                    scope.launch {
                        val msg = runCatching {
                            withContext(Dispatchers.IO) {
                                val map = buildMap {
                                    if (single != null || label.isNotBlank()) put("label", label)
                                    if (single != null || category.isNotBlank()) put("category", category)
                                    if (single != null) put("note", note)
                                }
                                if (map.isNotEmpty()) store.organize(items, map)
                            }
                            "已保存整理信息"
                        }.getOrElse { it.message ?: "保存失败" }
                        busy = false
                        onDone(msg)
                        onDismiss()
                    }
                },
            )
        },
    ) {
        OutlinedTextField(
            value = label,
            onValueChange = { label = it.take(2000) },
            label = { Text("个人标签") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        OutlinedTextField(
            value = category,
            onValueChange = { category = it.take(2000) },
            label = { Text("分类") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        if (single != null) {
            if(single.personal.optString("review")=="conflict"){
                var backup by remember(single.key){mutableStateOf("")}
                TextButton(onClick={scope.launch {
                    backup=withContext(Dispatchers.IO){
                        File(store.syncState.dir,"conflict-backups").listFiles()?.filter {
                            it.isFile && it.name.startsWith(single.key+"-") && it.extension=="txt"
                        }?.maxByOrNull{it.lastModified()}?.readText() ?: "请在发生冲突的设备上查看完整副本"
                    }
                }}){Text("查看同步冲突副本")}
                if(backup.isNotBlank())androidx.compose.foundation.text.selection.SelectionContainer {Text(backup)}
            }
            OutlinedTextField(
                value = note,
                onValueChange = { note = it.limitUnits() },
                label = { Text("个人笔记") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            )
        }
    }
}

/**
 * Grained cleanup / trash / restore sheet with BK CUT project reference protection.
 */
@Composable
internal fun MaterialCleanSheet(
    items: List<MaterialItem>,
    isTrash: Boolean,
    store: MaterialStore,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<CatalogPlan?>(null) }
    var error by remember { mutableStateOf("") }

    fun prepareAction(action: String) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                val plan = store.prepare(action, items)
                if (plan.rows.isEmpty()) error = plan.summary
                else preview = plan
            } catch (e: Exception) {
                error = e.message ?: "核对失败"
            } finally {
                busy = false
            }
        }
    }

    val activePlan = preview
    if (activePlan != null) {
        val explain = when (activePlan.action) {
            "移入回收站" -> "保留记录与学习稿，30 天内可离线恢复。被剪辑工程引用的文件已自动保护跳过。"
            "恢复" -> "仅恢复记录和现存文件，不自动联网。"
            "删除并留档" -> "删除库内文件、收藏和学习稿。网络作品保留链接、资料和可用缩略图，可在「已删除」中重新下载。本地导入文件没有网络链接，删除后无法恢复。"
            "仅原片" -> "删除本地视频/图集原片，保留封面、资料与学习稿，可在「已删除」中查找。被工程引用的文件已自动跳过。"
            "仅封面" -> "删除独立封面与缩略图，保留原片、资料与学习稿。"
            "仅留资料" -> "删除原片与封面，保留缩略图、链接和学习稿，可在「已删除」中查找。"
            else -> "仅清理可从独立封面重建的缩略图缓存。"
        }
        MaterialActionSheet(
            title = "确认${activePlan.action}",
            onDismiss = { if (!busy) preview = null },
            footer = {
                SheetConfirmFooter(
                    confirmLabel = if (busy) "处理中…" else activePlan.action,
                    confirmEnabled = !busy,
                    onCancel = { if (!busy) preview = null },
                    onConfirm = {
                        busy = true
                        scope.launch {
                            val result = runCatching { store.execute(activePlan) }
                                .getOrElse { it.message ?: "处理失败" }
                            busy = false
                            onDone(result)
                            onDismiss()
                        }
                    },
                )
            },
        ) {
            SheetNote(activePlan.summary)
            SheetNote(explain)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
        }
        return
    }

    val singleTrashSubtitle = if (isTrash && items.size == 1) "已入回收站 ${items.first().age()} 天 · 满 30 天可集中清理" else "已选 ${items.size} 条 · 清理前自动核对剪辑工程引用"
    MaterialActionSheet(
        title = if (isTrash) "管理回收站作品" else "清理空间",
        subtitle = singleTrashSubtitle,
        onDismiss = { if (!busy) onDismiss() },
    ) {
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
            SheetNote("正在核对本机文件与工程引用…")
        }
        if (error.isNotBlank()) SheetNote(error)
        if (isTrash) {
            SheetOptionRow("恢复作品", icon = ConcatIcons.Reset, accent = true, enabled = !busy) { prepareAction("恢复") }
            SheetOptionRow("删除并留档", icon = ConcatIcons.Trash, danger = true, enabled = !busy) { prepareAction("删除并留档") }
        } else {
            SheetOptionRow("删除原片（保留封面与学习稿）", icon = ConcatIcons.Film, enabled = !busy) { prepareAction("仅原片") }
            SheetOptionRow("仅删封面与缩略图（保留原片）", icon = ConcatIcons.Image, enabled = !busy) { prepareAction("仅封面") }
            SheetOptionRow("保留缩略图和资料（删原片与封面）", icon = ConcatIcons.Book, enabled = !busy) { prepareAction("仅留资料") }
            SheetDivider()
            SheetOptionRow("移入回收站", icon = ConcatIcons.Trash, danger = true, enabled = !busy) { prepareAction("移入回收站") }
        }
    }
}

private data class StorageStats(
    val total: Long = 0L,
    val video: Long = 0L,
    val album: Long = 0L,
    val preview: Long = 0L,
    val cache: Long = 0L,
    val trash: Long = 0L,
    val audios: Int = 0,
    val largeList: List<MaterialItem> = emptyList(),
    val oldList: List<MaterialItem> = emptyList(),
    val unstarredList: List<MaterialItem> = emptyList(),
    val cacheList: List<MaterialItem> = emptyList(),
    val spaceByKey: Map<String, Long> = emptyMap(),
)

/**
 * 1:1 port of material-library-android 0.9.26 StoragePanel + BK CUT storage recovery audit.
 * All disk stat() and SHA-256 scans execute off the main thread.
 */
@Composable
internal fun MaterialStorageSheet(
    store: MaterialStore,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit,
) {
    val ui by store.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var scanning by remember { mutableStateOf(false) }
    var duplicateGroups by remember { mutableStateOf<List<Pair<String, MaterialItem>>?>(null) }
    var pickingList by remember { mutableStateOf<Pair<String, List<Pair<String, MaterialItem>>>?>(null) }
    var cleaningItems by remember { mutableStateOf<Pair<List<MaterialItem>, Boolean>?>(null) }
    var confirmClearThumb by remember { mutableStateOf(false) }
    var audit by remember { mutableStateOf<IntakeAudit?>(null) }
    var showRecovery by remember { mutableStateOf(false) }

    val statsState by produceState<StorageStats?>(initialValue = null, key1 = ui.allWorks, key2 = ui.trash) {
        value = withContext(Dispatchers.IO) {
            var videoBytes = 0L
            var albumBytes = 0L
            var previewBytes = 0L
            var cacheBytes = 0L
            var trashBytes = 0L
            var publicAudioCount = 0
            val large = mutableListOf<MaterialItem>()
            val old = mutableListOf<MaterialItem>()
            val unstarred = mutableListOf<MaterialItem>()
            val rebuildableCache = mutableListOf<MaterialItem>()
            val spaces = HashMap<String, Long>(ui.allWorks.size + ui.trash.size)
            val cutoff = System.currentTimeMillis() - 30L * 86_400_000L

            for (item in ui.allWorks) {
                coroutineContext.ensureActive()
                if (item.audioLocalPath.isNotEmpty() && File(item.audioLocalPath).isFile) publicAudioCount++
                val mediaLen = if (item.isAlbum) item.albumFiles.sumOf { it.length() } else item.localFile?.length() ?: 0L
                if (item.isAlbum) albumBytes += mediaLen else videoBytes += mediaLen
                val coverLen = item.coverFile?.length() ?: 0L
                val thumbLen = item.thumbFile?.length() ?: 0L
                val avatarLen = item.avatarFile?.length() ?: 0L
                previewBytes += coverLen + avatarLen + if (coverLen == 0L) thumbLen else 0L
                if (coverLen > 0L && thumbLen > 0L) {
                    cacheBytes += thumbLen
                    rebuildableCache += item
                }
                val itemBytes = mediaLen + coverLen + thumbLen + avatarLen
                spaces[item.key] = itemBytes
                if (itemBytes >= 50L * 1024 * 1024) large += item
                if (item.downloaded && !item.favorite) unstarred += item
                val viewed = item.personal.optLong("viewed", item.savedAt)
                if (viewed in 1 until cutoff) old += item
            }
            for (item in ui.trash) {
                coroutineContext.ensureActive()
                // Exclude separately stored public/mirrored audio from trash library bytes (parity with active count)
                val tBytes = (item.localFile?.length() ?: 0L) +
                    item.albumFiles.sumOf { it.length() } +
                    (item.coverFile?.length() ?: 0L) +
                    (item.thumbFile?.length() ?: 0L) +
                    (item.avatarFile?.length() ?: 0L)
                spaces[item.key] = tBytes
                trashBytes += tBytes
            }
            StorageStats(
                total = videoBytes + albumBytes + previewBytes + cacheBytes + trashBytes,
                video = videoBytes,
                album = albumBytes,
                preview = previewBytes,
                cache = cacheBytes,
                trash = trashBytes,
                audios = publicAudioCount,
                largeList = large.sortedByDescending { spaces[it.key] ?: 0L },
                oldList = old.sortedByDescending { spaces[it.key] ?: 0L },
                unstarredList = unstarred.sortedByDescending { spaces[it.key] ?: 0L },
                cacheList = rebuildableCache,
                spaceByKey = spaces,
            )
        }
    }

    val stats = statsState
    val busy = scanning || stats == null

    MaterialActionSheet(title = "存储管理", onDismiss = onDismiss) {
        if (stats == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
            SheetNote("正在统计本机素材空间…")
        } else {
            SheetNote(
                "素材总占用 · ${sizeText(stats.total)}\n" +
                    "视频 ${sizeText(stats.video)}   图文 ${sizeText(stats.album)}\n" +
                    "封面与头像 ${sizeText(stats.preview)}   可重建缩略图 ${sizeText(stats.cache)}\n" +
                    "回收站 ${sizeText(stats.trash)}   公共音频 ${stats.audios} 份（另存）",
            )
            if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
            SheetDivider()
            SheetOptionRow("大文件 ≥ 50 MB · ${stats.largeList.size}", icon = ConcatIcons.Film, enabled = !busy) {
                if (stats.largeList.isEmpty()) onToast("没有 ≥ 50 MB 的作品")
                else pickingList = "大文件 ≥ 50 MB" to stats.largeList.map { "" to it }
            }
            SheetOptionRow("核对重复原片（按内容哈希）", icon = ConcatIcons.Copy, enabled = !busy) {
                scanning = true
                scope.launch {
                    val found = withContext(Dispatchers.IO) {
                        fun mediaFiles(m: MaterialItem): List<File> = buildList {
                            m.localFile?.takeIf { it.isFile }?.let(::add)
                            m.albumFiles.filter { it.isFile }.forEach(::add)
                        }
                        val bySize = ui.allWorks.filter { it.downloaded }
                            .mapNotNull { m ->
                                val files = mediaFiles(m)
                                if (files.isEmpty()) null else Triple(m, files, files.sumOf { it.length() })
                            }
                            .groupBy { it.third }
                            .filterValues { it.size > 1 }
                        val out = mutableListOf<Pair<String, MaterialItem>>()
                        val buf = ByteArray(65536)
                        var groupIdx = 0
                        for (same in bySize.values) {
                            coroutineContext.ensureActive()
                            val byHash = linkedMapOf<String, MutableList<MaterialItem>>()
                            for ((item, files, _) in same) {
                                coroutineContext.ensureActive()
                                val digest = runCatching {
                                    val sb = StringBuilder()
                                    for (file in files) {
                                        coroutineContext.ensureActive()
                                        val md = MessageDigest.getInstance("SHA-256")
                                        FileInputStream(file).use { input ->
                                            while (true) {
                                                coroutineContext.ensureActive()
                                                val n = input.read(buf)
                                                if (n <= 0) break
                                                md.update(buf, 0, n)
                                            }
                                        }
                                        sb.append(Base64.getEncoder().encodeToString(md.digest()))
                                    }
                                    sb.toString()
                                }.getOrNull().orEmpty()
                                if (digest.isNotEmpty()) byHash.getOrPut(digest) { mutableListOf() }.add(item)
                            }
                            for (grp in byHash.values) {
                                if (grp.size > 1) {
                                    groupIdx++
                                    grp.forEach { out += "第 $groupIdx 组" to it }
                                }
                            }
                        }
                        out
                    }
                    scanning = false
                    if (found.isEmpty()) onToast("未发现完全相同的重复原片")
                    else duplicateGroups = found
                }
            }
            SheetOptionRow("30 天未查看 · ${stats.oldList.size}", icon = ConcatIcons.Clock, enabled = !busy) {
                if (stats.oldList.isEmpty()) onToast("没有 30 天未查看的作品")
                else pickingList = "30 天未查看" to stats.oldList.map { "" to it }
            }
            SheetOptionRow("已下载未收藏 · ${stats.unstarredList.size}", icon = ConcatIcons.MaskStar, enabled = !busy) {
                if (stats.unstarredList.isEmpty()) onToast("没有已下载未收藏的作品")
                else pickingList = "已下载未收藏" to stats.unstarredList.map { "" to it }
            }
            SheetOptionRow("回收站 · ${ui.trash.size}", icon = ConcatIcons.Trash, enabled = !busy) {
                if (ui.trash.isEmpty()) onToast("回收站为空")
                else pickingList = "回收站" to ui.trash.map { "入站 ${it.age()} 天" to it }
            }
            SheetOptionRow("清理可重建缩略图 · 最多 ${sizeText(stats.cache)}", icon = ConcatIcons.Eraser, enabled = !busy) {
                if (stats.cacheList.isEmpty()) onToast("没有可清理的缩略图缓存")
                else confirmClearThumb = true
            }
            SheetDivider()
            SheetOptionRow("存储核对与清理恢复", icon = ConcatIcons.Reset, detail = "重试上次中断的清理任务并核对工程引用", enabled = !busy) {
                scanning = true
                scope.launch {
                    audit = withContext(Dispatchers.IO) { store.audit() }
                    scanning = false
                    showRecovery = true
                }
            }
        }
    }

    if (confirmClearThumb && stats != null) {
        MaterialActionSheet(
            title = "清理缩略图缓存",
            onDismiss = { if (!scanning) confirmClearThumb = false },
            footer = {
                SheetConfirmFooter(
                    confirmLabel = if (scanning) "清理中…" else "确认清理",
                    confirmEnabled = !scanning,
                    onCancel = { if (!scanning) confirmClearThumb = false },
                    onConfirm = {
                        scanning = true
                        scope.launch {
                            val msg = runCatching {
                                val plan = store.prepare("缩略图", stats.cacheList)
                                if (plan.rows.isEmpty()) plan.summary else store.execute(plan)
                            }.getOrElse { it.message ?: "清理失败" }
                            scanning = false
                            confirmClearThumb = false
                            onToast(msg)
                        }
                    },
                )
            },
        ) {
            SheetNote("只清理可从独立封面重建的缩略图，最多释放 ${sizeText(stats.cache)}，不影响原片与学习稿。")
            if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
        }
    }

    val activePicker = duplicateGroups?.let { "重复原片" to it } ?: pickingList
    activePicker?.let { (title, rows) ->
        var chosen by remember(title, rows) { mutableStateOf(emptySet<String>()) }
        val isTrashList = title == "回收站"
        MaterialActionSheet(
            title = title,
            subtitle = "已选 ${chosen.size} / ${rows.size}",
            scrollable = false,
            onDismiss = {
                duplicateGroups = null
                pickingList = null
            },
            footer = {
                SheetConfirmFooter(
                    confirmLabel = "管理所选 (${chosen.size})",
                    confirmEnabled = chosen.isNotEmpty(),
                    onCancel = {
                        duplicateGroups = null
                        pickingList = null
                    },
                    onConfirm = {
                        val selected = rows.map { it.second }.filter { it.key in chosen }
                        duplicateGroups = null
                        pickingList = null
                        cleaningItems = selected to isTrashList
                    },
                )
            },
        ) {
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = 420.dp)) {
                items(rows, key = { (p, m) -> "$p:${m.key}" }) { (prefix, item) ->
                    val isChecked = item.key in chosen
                    val bytes = stats?.spaceByKey?.get(item.key) ?: 0L
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Radii.sm))
                            .clickable { chosen = if (isChecked) chosen - item.key else chosen + item.key }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = isChecked, onCheckedChange = { chosen = if (it) chosen + item.key else chosen - item.key })
                        Spacer(Modifier.width(6.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (prefix.isNotBlank()) "[$prefix] ${item.title}" else item.title,
                                style = ConcatType.body,
                                color = ConcatColors.fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text("${item.site.labelZh} · ${sizeText(bytes)} · ${item.author}", style = ConcatType.caption, color = ConcatColors.fgDim)
                        }
                    }
                }
            }
        }
    }

    cleaningItems?.let { (list, isTrashList) ->
        MaterialCleanSheet(
            items = list,
            isTrash = isTrashList,
            store = store,
            onDismiss = { cleaningItems = null },
            onDone = { onToast(it) },
        )
    }

    if (showRecovery) {
        val currentAudit = audit
        var recovering by remember { mutableStateOf(false) }
        MaterialActionSheet(
            title = "存储恢复",
            onDismiss = { if (!recovering) showRecovery = false },
            footer = {
                SheetConfirmFooter(
                    confirmLabel = if (recovering) "处理中…" else "确认重试",
                    confirmEnabled = !recovering && currentAudit?.let { it.gone.isNotEmpty() || it.retry.isNotEmpty() } == true,
                    onCancel = { if (!recovering) showRecovery = false },
                    onConfirm = {
                        val a = currentAudit ?: return@SheetConfirmFooter
                        recovering = true
                        scope.launch {
                            val msg = runCatching { withContext(Dispatchers.IO) { store.recover(a) } }
                                .getOrElse { it.message ?: "恢复失败" }
                            recovering = false
                            showRecovery = false
                            onToast(msg)
                        }
                    },
                )
            },
        ) {
            SheetNote(currentAudit?.summary ?: "暂无待恢复记录")
            SheetNote("仅重试清理日志中的文件，重新核对工程与共享引用。")
        }
    }
}

/** Pending short links, unresolved tasks, and creator profiles management sheet (PendingLinks parity). */
@Composable
internal fun MaterialPendingLinksSheet(
    store: MaterialStore,
    onDismiss: () -> Unit,
    onOpenProfileProbe: (String) -> Unit,
    onOpenBrowser: (String) -> Unit,
    onToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val jobs by store.downloads.jobs.collectAsStateWithLifecycle()
    val ui by store.state.collectAsStateWithLifecycle()
    val pendingJobs = remember(jobs) {
        jobs.values.filter { it.key.isBlank() || it.phase == DownloadPhase.FAILED || it.phase == DownloadPhase.INTERRUPTED || it.phase == DownloadPhase.PAUSED }
            .sortedBy { it.position }
    }
    val savedLinks = remember(ui.pendingLinks, jobs) { ui.pendingLinks - jobs.values.map { it.link }.toSet() }
    val profiles = remember(ui.allWorks) {
        ui.allWorks.mapNotNull { item ->
            item.profileUrl.takeIf { it.isNotBlank() }?.let { url -> Triple(item.author, item.site.labelZh, url) }
        }.distinctBy { it.third }
    }
    var tab by remember { mutableStateOf(0) } // 0 = 待解析与异常任务, 1 = 已收录博主主页

    MaterialActionSheet(
        title = "待解析与博主主页",
        subtitle = "待处理链接 ${pendingJobs.size + savedLinks.size} 条 · 博主主页 ${profiles.size} 个",
        scrollable = false,
        onDismiss = onDismiss,
    ) {
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostButton("待解析链接 (${pendingJobs.size + savedLinks.size})", onClick = { tab = 0 }, height = 34.dp, modifier = Modifier.weight(1f))
            GhostButton("博主主页 (${profiles.size})", onClick = { tab = 1 }, height = 34.dp, modifier = Modifier.weight(1f))
        }
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = 420.dp)) {
            if (tab == 0) {
                items(savedLinks.toList(), key = { it }) { link ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            SheetOptionRow("重新解析", detail = link, icon = ConcatIcons.Link) {
                                MaterialTransferService.submitLink(context, link)
                            }
                        }
                        TextButton(onClick = { MaterialTransferService.dismissPendingLink(context, link) }) {
                            Text("移除", color = ConcatColors.fgDim)
                        }
                    }
                }
                if (pendingJobs.isEmpty() && savedLinks.isEmpty()) {
                    item { SheetNote("当前没有待解析短链或中断任务。") }
                } else {
                    items(pendingJobs, key = { it.id }) { job ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .clip(RoundedCornerShape(Radii.md))
                                .background(ConcatColors.launchRaised)
                                .padding(Spacing.md),
                        ) {
                            Text(
                                job.link.ifBlank { job.key.ifBlank { "未记录链接" } },
                                style = ConcatType.body,
                                color = ConcatColors.fg,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text("${job.kind.label} · ${job.status}", style = ConcatType.caption, color = ConcatColors.fgMuted)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (job.retryable) {
                                    TextButton(onClick = { MaterialTransferService.retry(context, listOf(job)); onToast("已重新提交解析") }) {
                                        Text("重试解析", color = ConcatColors.accent)
                                    }
                                }
                                if (job.link.isNotBlank() && job.key.isNotBlank()) {
                                    TextButton(onClick = { onDismiss(); onOpenBrowser(job.link) }) {
                                        Text("浏览器识别", color = ConcatColors.fg)
                                    }
                                }
                                TextButton(enabled = !job.live && job.ready == null, onClick = { MaterialTransferService.dismiss(context, job.id) }) {
                                    Text("移除", color = ConcatColors.fgDim)
                                }
                            }
                        }
                    }
                }
            } else {
                if (profiles.isEmpty()) {
                    item { SheetNote("暂未记录博主主页链接。粘贴任意抖音/快手/小红书/Ins 主页链接即可探测。") }
                } else {
                    items(profiles, key = { it.third }) { (author, siteLabel, url) ->
                        SheetOptionRow(
                            label = "$author · $siteLabel",
                            detail = url,
                            icon = ConcatIcons.MaskCircle,
                            onLongClick = {
                                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("主页链接", url))
                                onToast("已复制主页链接")
                            },
                        ) {
                            onDismiss()
                            onOpenProfileProbe(url)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Batch link collection, multi-file/legacy library import, and .bkmat personal backup sheet
 * merged from old CatalogScreen/IntakePanel into Home "素材工具" (Decision 7A).
 */
@Composable
internal fun MaterialBatchIntakeSheet(
    store: MaterialStore,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
) {
    val downloadPrompt = rememberDownloadPrompt()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var links by remember { mutableStateOf("") }
    var batch by remember { mutableStateOf("") }
    var keyword by remember { mutableStateOf("") }
    var order by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<Intake?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    fun runIO(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message?.take(180) ?: "处理失败"
            } finally {
                busy = false
            }
        }
    }

    val multiFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) runIO {
            pending = withContext(Dispatchers.IO) { Intake().also { it.load(context, uris) } }
        }
    }

    val activePending = pending
    if (activePending != null) {
        MaterialActionSheet(
            title = "确认批量收录",
            onDismiss = { if (!busy) pending = null },
            footer = {
                SheetConfirmFooter(
                    cancelLabel = "离线收录",
                    confirmLabel = if (busy) "处理中…" else "收录并联网下载",
                    confirmEnabled = !busy && activePending.links.isNotEmpty(),
                    onCancel = {
                        if (busy) return@SheetConfirmFooter
                        runIO {
                            val summary = withContext(Dispatchers.IO) { activePending.commit(store) }
                            pending = null
                            onDone("$summary · 未联网")
                            onDismiss()
                        }
                    },
                    onConfirm = {
                        downloadPrompt.request(activePending.links.size) { options ->
                            runIO {
                                val summary = withContext(Dispatchers.IO) { activePending.commit(store) }
                                MaterialTransferService.submitCollected(context, activePending, options)
                                pending = null
                                onDone("$summary · 已提交下载队列")
                                onDismiss()
                            }
                        }
                    },
                )
            },
        ) {
            SheetNote(activePending.preview(store))
            SheetNote("已有作品会合并来源，回收站记录将自动跳过。")
            if (error.isNotBlank()) SheetNote(error)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
        }
        return
    }

    MaterialActionSheet(
        title = "批量粘贴与旧库导入",
        subtitle = "一次最多收录 50 条链接，或导入 CSV / ZIP / materials.db / workbench.json",
        onDismiss = { if (!busy) onDismiss() },
        footer = {
            SheetConfirmFooter(
                cancelLabel = "选文件/旧库",
                confirmLabel = if (busy) "解析中…" else "预览收录",
                confirmEnabled = !busy && links.isNotBlank(),
                onCancel = { if (!busy) multiFilePicker.launch(arrayOf("*/*")) },
                onConfirm = {
                    runIO {
                        pending = withContext(Dispatchers.IO) { Intake().also { it.collect(links, batch, keyword, order) } }
                    }
                },
            )
        },
    ) {
        OutlinedTextField(
            value = links,
            onValueChange = { links = it.take(65536) },
            label = { Text("粘贴多个作品链接或分享文字") },
            minLines = 3,
            maxLines = 5,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        OutlinedTextField(
            value = batch,
            onValueChange = { batch = it.take(256) },
            label = { Text("批次（可选）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = keyword,
                onValueChange = { keyword = it.take(256) },
                label = { Text("关键词（可选）") },
                singleLine = true,
                modifier = Modifier.weight(1f).padding(vertical = 4.dp),
            )
            OutlinedTextField(
                value = order,
                onValueChange = { order = it.take(256) },
                label = { Text("来源排序（可选）") },
                singleLine = true,
                modifier = Modifier.weight(1f).padding(vertical = 4.dp),
            )
        }
        if (error.isNotBlank()) SheetNote(error)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
    }
}

/** .bkmat Personal Backup import/export sheet (Decision 7A). */
@Composable
internal fun MaterialPersonalBackupSheet(
    items: List<MaterialItem>,
    store: MaterialStore,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var batch by remember { mutableStateOf<PersonalPackage.Batch?>(null) }
    var error by remember { mutableStateOf("") }

    DisposableEffect(Unit) { onDispose { batch?.close() } }

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        error = ""
        scope.launch {
            var loaded: PersonalPackage.Batch? = null
            try {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri) ?: error("无法读取文件")
                    loaded = PersonalPackage.read(store, stream)
                }
                val result = requireNotNull(loaded)
                if (result.rows.isEmpty()) {
                    result.close()
                    onDone("全部记录已存在，未覆盖本机资料")
                    onDismiss()
                } else {
                    batch = result
                    loaded = null
                }
            } catch (e: Exception) {
                loaded?.close()
                error = e.message ?: "读取个人包失败"
            } finally {
                busy = false
            }
        }
    }

    val savePackage = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val msg = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        PersonalPackage.write(items, out)
                    } ?: error("无法创建文件")
                }
                "已导出 ${items.size} 条个人备份（含私人学习稿，请妥善保管）"
            }.getOrElse { it.message ?: "导出失败" }
            busy = false
            onDone(msg)
            onDismiss()
        }
    }

    val pendingBatch = batch
    if (pendingBatch != null) {
        MaterialActionSheet(
            title = "导入个人备份包",
            onDismiss = { if (!busy) { batch?.close(); batch = null } },
            footer = {
                SheetConfirmFooter(
                    confirmLabel = if (busy) "导入中…" else "确认导入",
                    confirmEnabled = !busy,
                    onCancel = { if (!busy) { batch?.close(); batch = null } },
                    onConfirm = {
                        busy = true
                        val toCommit = pendingBatch
                        scope.launch {
                            val msg = runCatching {
                                toCommit.use {
                                    withContext(Dispatchers.IO) { it.commit(store) }
                                    "已离线导入 ${it.rows.size} 条作品与个人学习稿"
                                }
                            }.getOrElse { it.message ?: "导入失败" }
                            batch = null
                            busy = false
                            onDone(msg)
                            onDismiss()
                        }
                    },
                )
            },
        ) {
            SheetNote("将离线导入 ${pendingBatch.rows.size} 条作品、${pendingBatch.files.size} 个本地文件，已跳过重复记录。")
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
        }
        return
    }

    MaterialActionSheet(
        title = "个人备份迁移 (.bkmat)",
        subtitle = "包含原件、个人分类标签与私人学习稿，请勿公开分享",
        onDismiss = { if (!busy) onDismiss() },
    ) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
        if (error.isNotBlank()) SheetNote(error)
        SheetOptionRow("导入个人备份包 (.bkmat)", icon = ConcatIcons.Import, enabled = !busy) {
            importPicker.launch(arrayOf("*/*"))
        }
        SheetOptionRow(
            "导出当前范围个人备份 (${items.size} 条)",
            icon = ConcatIcons.Export,
            enabled = !busy && items.isNotEmpty(),
        ) {
            savePackage.launch("BK-CUT-backup-${items.size}.bkmat")
        }
    }
}

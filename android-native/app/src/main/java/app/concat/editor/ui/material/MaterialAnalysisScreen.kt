// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.widget.VideoView
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.rememberLazyListState
import app.concat.editor.api.ProjectInfo
import app.concat.editor.quickcut.BgmTrack
import app.concat.editor.quickcut.QuickCutStyleConfig
import app.concat.editor.quickcut.TextLayoutFormatter
import app.concat.editor.quickcut.TextWrapMode
import app.concat.editor.quickcut.TransparentTextPreset
import app.concat.editor.settings.LocalMobileLocale
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.concat.editor.api.Commands
import app.concat.editor.api.ConcatApi
import app.concat.editor.concat
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.ChoiceChip
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

private data class Segment(val start: Long, val end: Long, val text: String)
private fun JSONObject.rows(key: String): List<Segment> {
    val list = optJSONArray(key) ?: return emptyList()
    return List(list.length()) {
        val row = list.getJSONObject(it)
        Segment(row.getLong("start"), row.getLong("end"), row.getString("text"))
    }
}

private fun clock(ms: Long) = String.format(Locale.ROOT, "%02d:%02d:%02d,%03d",
    ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)

private fun document(rows: List<Segment>, type: String) = buildString {
    if (type == "csv") append("\uFEFF镜头,开始毫秒,结束毫秒,文案\r\n")
    rows.forEachIndexed { i, s ->
        when (type) {
            "srt" -> {
                append("${i + 1}\r\n${clock(s.start)} --> ${clock(s.end)}\r\n")
                append(s.text.trim().replace(Regex("\\s+"), " ")).append("\r\n\r\n")
            }
            "csv" -> {
                append("${i + 1},${s.start},${s.end},\"")
                if (s.text.trimStart().firstOrNull() in listOf('=', '+', '-', '@')) append("'")
                append(s.text.replace("\"", "\"\"")).append("\"\r\n")
            }
            else -> appendLine(s.text.trim())
        }
    }
}

private data class ShotSetup(
    val label: String, val width: Int, val height: Int, val style: QuickCutStyleConfig,
    val track: BgmTrack? = null, val beats: Boolean = false,
)

private suspend fun ConcatApi.addShotStyle(path: String, setup: ShotSetup, copy: String, seconds: Double) {
    setup.track?.let { bgm ->
        val imported = import(path, bgm.path)
        val id = imported.createdId ?: error("无法导入配乐")
        val length = imported.media.firstOrNull { it.id == id }?.duration ?: error("无法读取配乐时长")
        val end = minOf(seconds, length)
        if (setup.beats) apply(path, Commands.setMediaBeats(id, "every"))
        val lane = apply(path, Commands.addTrack(bottom = true)).createdId ?: error("无法建立配乐轨道")
        val clip = apply(path, JSONObject().put("op", "addMediaClipExact").put("kind", "audio")
            .put("trackId", lane).put("mediaId", id).put("start", 0.0)
            .put("sourceStart", 0.0).put("sourceEnd", end)).createdId ?: error("无法添加配乐")
        apply(path, Commands.updateClip(clip, JSONObject().put("volume", bgm.defaultVolume)
            .put("fadeOut", minOf(bgm.fadeOutSec, end / 2))))
    }
    val style = setup.style
    // Keep words intact for space-delimited copy. The ordinary formatter handles CJK punctuation.
    val lines = copy.trim().lines().flatMap { paragraph ->
        if (style.wrapMode == TextWrapMode.AUTO && paragraph.all { it.code < 128 }) {
            val words = paragraph.trim().split(Regex("\\s+"))
            val result = mutableListOf<String>()
            var line = ""
            for (word in words) {
                if (line.isNotEmpty() && line.length + 1 + word.length > 24) {
                    result += line
                    line = ""
                }
                line = if (line.isEmpty()) word else "$line $word"
            }
            result + line
        } else TextLayoutFormatter.format(paragraph, style.wrapMode, style.fixedCharsPerLine).lines()
    }.filter { it.isNotBlank() }
    val pages = lines.chunked(3)
    if (pages.isEmpty()) return
    val frames = kotlin.math.floor(seconds * 30 + 1e-6).toLong()
    require(pages.size <= minOf(120L, frames.coerceAtLeast(1L))) { "学习稿过长，请精简后再套用快剪配置" }
    val lane = apply(path, Commands.addTrack(bottom = false)).createdId ?: error("无法创建文字轨道")
    pages.forEachIndexed { index, page ->
        val at = (frames * index / pages.size) / 30.0
        val end = if (index == pages.lastIndex) seconds else (frames * (index + 1) / pages.size) / 30.0
        val text = page.joinToString("\n")
        val id = apply(path, Commands.addTextClip(at, style.toWireTextStyle(text), duration = end - at, trackId = lane))
            .createdId ?: error("无法创建文字轨道")
        apply(path, Commands.setClipTransform(id, 1.0, style.offsetX, style.offsetY, 0.0))
    }
}

private suspend fun ConcatApi.createShots(
    root: String, mediaDir: File, source: String, result: JSONObject, picks: List<Int>,
    existing: String?, quick: Boolean, work: String, setup: ShotSetup?, copy: String,
): String = withContext(Dispatchers.IO + NonCancellable) {
    require(setup?.track?.let { File(it.path).isFile } != false) { "配乐文件已离线，请更换方案或选择原片直剪" }
    val rows = result.rows("shots")
    require(picks.isNotEmpty() && picks.all { it in rows.indices }) { "请重新选择镜头" }
    require(picks.size <= 1023) { "一次最多选择 1023 个镜头，请分批创建工程" }
    // MaterialStore owns its downloads and can delete them. Keep one verified
    // original in the editor's media directory, shared across all its cuts.
    val original = File(source)
    val suffix = original.extension.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,10}")) } ?: "mp4"
    val safe = File(mediaDir, "study-${result.getString("stamp")}.$suffix")
    if (!safe.isFile || safe.length() != original.length()) {
        val temp = File.createTempFile("origin-", ".part", mediaDir)
        try {
            original.copyTo(temp, overwrite = true)
            val verified = request(JSONObject().put("method", "material.analyze").put("action", "read")
                .put("task", UUID.randomUUID().toString()).put("path", temp.absolutePath)
                .put("stamp", result.getString("stamp"))) as JSONObject
            check(verified.getString("stamp") == result.getString("stamp") && temp.renameTo(safe)) { "无法保存工程原片" }
        } finally {
            temp.delete()
        }
    }
    val previous = existing?.let { open(it) }
    val prefix = if (quick) "镜头快剪" else "镜头剪辑"
    val path = existing ?: createProject(root, "$prefix-${System.currentTimeMillis()}",
        setup?.width ?: result.getInt("width"), setup?.height ?: result.getInt("height"), 30)
    var save = false
    try {
        val media = previous?.media?.firstOrNull { it.path == safe.absolutePath }?.id
            ?: import(path, safe.absolutePath).createdId ?: error("无法导入原片")
        val track = apply(path, Commands.addTrack(bottom = true)).createdId ?: error("无法创建轨道")
        var start = 0L
        val commands = JSONArray()
        picks.forEach {
            val s = rows[it]
            commands.put(JSONObject().put("op", "addMediaClipExact").put("kind", "video")
                .put("mediaId", media).put("trackId", track).put("start", (previous?.duration ?: 0.0) + start / 1000.0)
                .put("sourceStart", s.start / 1000.0).put("sourceEnd", s.end / 1000.0))
            start += s.end - s.start
        }
        apply(path, JSONObject().put("op", "batch").put("commands", commands))
        if (setup != null) addShotStyle(path, setup, copy, start / 1000.0)
        save = true
    } finally {
        close(path, save)
    }
    request(JSONObject().put("method", "material.analyze").put("action", "bind")
        .put("task", UUID.randomUUID().toString()).put("project", path)
        .put("work", work).put("path", safe.absolutePath))
    path
}

@Composable
internal fun MaterialAnalysisScreen(
    key: String,
    initialModel: String,
    initialTime: Long,
    initialTab: Int = 0,
    localUri: android.net.Uri? = null,
    onBack: () -> Unit,
    onProject: (String) -> Unit,
) {
    val context = LocalContext.current
    val app = context.concat
    val item = remember(key) { if (key.isBlank()) null else app.materials.state.value.allWorks.find { it.key == key } }
    var stagedLocalFile by remember(localUri) { mutableStateOf<File?>(null) }
    var stagingError by remember(localUri) { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    var exportingClips by remember { mutableStateOf(false) }

    // Always intercept Back before any early return so system Back never exits MainActivity during staging/errors
    BackHandler { if (!creating && !exportingClips) onBack() }

    LaunchedEffect(localUri) {
        if (localUri == null) return@LaunchedEffect
        try {
            val out = withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "local-video-analysis").apply { mkdirs() }
                val cutoff = System.currentTimeMillis() - 86_400_000L
                dir.listFiles()?.forEach { f -> if (f.isFile && f.lastModified() < cutoff) f.delete() }
                val mime = context.contentResolver.getType(localUri)
                val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                    ?.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,8}")) } ?: "mp4"
                val target = File(dir, "pick-${UUID.randomUUID()}.$ext")
                try {
                    val input = context.contentResolver.openInputStream(localUri) ?: error("无法读取所选视频")
                    val buf = ByteArray(65536)
                    input.use { src ->
                        target.outputStream().use { dst ->
                            while (true) {
                                ensureActive()
                                val n = src.read(buf)
                                if (n <= 0) break
                                dst.write(buf, 0, n)
                            }
                        }
                    }
                    check(target.isFile && target.length() > 0L) { "所选视频为空" }
                    target
                } catch (t: Throwable) {
                    target.delete()
                    throw t
                }
            }
            stagedLocalFile = out
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            stagingError = e.message ?: "无法读取所选视频"
        }
    }
    DisposableEffect(stagedLocalFile) {
        val temp = stagedLocalFile
        onDispose { if (localUri != null && !exportingClips) temp?.delete() }
    }

    if (localUri != null && stagedLocalFile == null) {
        Column(
            Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GhostButton("返回", onBack, height = 36.dp)
            Text(stagingError ?: "正在准备本地视频…", style = ConcatType.body, color = if (stagingError != null) ConcatColors.danger else ConcatColors.fgMuted)
            if (stagingError == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
        }
        return
    }

    val source = stagedLocalFile?.absolutePath ?: item?.primaryMediaPath
    val displayTitle = item?.title ?: stagedLocalFile?.let { "本地视频分析" }.orEmpty()
    val effectiveWorkKey = item?.key.orEmpty()
    if (source == null || (item != null && item.isAlbum)) {
        LaunchedEffect(key, localUri) { onBack() }
        return
    }
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf(JSONObject()) }
    var shots by remember(initialTab) { mutableStateOf(initialTab == 1) }
    val listState = rememberLazyListState()
    var targets by remember { mutableStateOf<List<ProjectInfo>?>(null) }
    val locale = LocalMobileLocale.current
    val profiles by app.copyLibrary.profiles.collectAsState()
    val tracks by app.bgmLibrary.tracks.collectAsState()
    val setups = profiles.map { p ->
        ShotSetup(p.name, p.canvasWidth, p.canvasHeight, p.toStyleConfig(),
            p.bgmPath?.takeIf { it.isNotBlank() }?.let { file ->
                tracks.find { it.path == file } ?: BgmTrack("source", File(file).name, file)
            }, p.beatSync)
    } + TransparentTextPreset.entries.map {
        ShotSetup(locale.text(it.nameKey), 1080, 1920, QuickCutStyleConfig().withPreset(it))
    }
    var chosen by remember { mutableStateOf<ShotSetup?>(null) }
    var showSetups by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var alternate by remember { mutableStateOf(listOf<Int>()) }
    var stopped by remember { mutableStateOf(false) }
    var picks by remember { mutableStateOf(listOf<Int>()) }
    var task by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    val busy = task.isNotEmpty()
    val model = data.optString("model")
    val rows = remember(data, shots) { data.rows(if (shots) "shots" else "lines") }
    val player = remember(source) { VideoView(context) }
    var playing by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Segment?>(null) }

    fun cancel() {
        val token = task
        if (token.isEmpty() || creating) return
        stopped = true
        app.scope.launch {
            runCatching { app.api.request(JSONObject().put("method", "material.analyze")
                .put("task", token).put("action", "cancel")) }
        }
    }
    DisposableEffect(source) {
        onDispose { cancel(); player.stopPlayback() }
    }
    LaunchedEffect(preview, playing) {
        if (!playing) return@LaunchedEffect
        val end = preview?.end ?: return@LaunchedEffect
        while (isActive && player.currentPosition < end) delay(35)
        player.pause()
        preview = null
    }
    fun analyze(action: String, index: Int = 0, text: String = "", engine: String = model) {
        if (task.isNotEmpty()) return
        player.pause()
        preview = null
        task = UUID.randomUUID().toString()
        creating = action in listOf("create", "append", "quick")
        val switch = action == "algorithm"
        notice = when (action) {
            "speech" -> "正在识别原片中的口播…"
            "shots" -> "正在识别画面切换…"
            "create", "quick" -> "正在创建工程…"
            "append" -> "正在追加镜头…"
            else -> "正在读取…"
        }
        val request = JSONObject().put("method", "material.analyze").put("path", source).put("work", effectiveWorkKey)
            .put("action", if (creating || switch) "read" else action).put("task", task)
            .put("advanced", if (switch) !advanced else advanced)
            .put("stamp", data.optString("stamp")).put("model", engine).put("index", index).put("text", text)
        scope.launch {
            try {
                val result = app.api.request(request) as JSONObject
                data = result
                if (switch) {
                    val saved = picks
                    picks = alternate
                    alternate = saved
                    advanced = !advanced
                    listState.scrollToItem(0)
                }
                if (creating) {
                    val copyText = if (effectiveWorkKey.isNotEmpty()) {
                        app.materials.itemByKey(effectiveWorkKey)?.studyDraft.orEmpty()
                            .ifBlank { item?.originalCaption.orEmpty().ifBlank { displayTitle } }
                    } else ""
                    val path = app.api.createShots(app.projectsDir.absolutePath, app.mediaDir, source, result, picks,
                        text.takeIf { action == "append" }, action == "quick", effectiveWorkKey,
                        chosen.takeIf { action == "quick" },
                        copyText)
                    if (action == "quick") {
                        val entry = app.api.listProjects().firstOrNull { it.path == path }
                            ?: ProjectInfo(path, File(path).name, result.getInt("width"), result.getInt("height"), 30, 1, System.currentTimeMillis())
                        app.quickProjects.add(entry)
                    }
                    onProject(path)
                }
                notice = if (action == "fix") "校对已保存" else ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice = e.message ?: "处理失败"
            } finally {
                task = ""
                creating = false
            }
        }
    }
    LaunchedEffect(source) { analyze("read", engine = initialModel) }
    var located by remember { mutableStateOf(false) }
    LaunchedEffect(rows) {
        if (!located && !shots && initialTime >= 0 && rows.isNotEmpty()) {
            located = true
            val index = rows.indexOfFirst { it.start == initialTime }
            if (index >= 0) {
                listState.scrollToItem(index)
                player.seekTo(initialTime.toInt())
            }
        }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null || task.isNotEmpty() || picks.isEmpty()) return@rememberLauncherForActivityResult
        player.pause()
        preview = null
        stopped = false
        exportingClips = true
        task = UUID.randomUUID().toString()
        val token = task
        val selected = picks
        val batch = System.currentTimeMillis()
        val request = JSONObject().put("method", "material.analyze").put("action", "mp4")
            .put("task", token).put("work", effectiveWorkKey).put("path", source).put("model", model)
            .put("advanced", advanced).put("stamp", data.getString("stamp"))
        scope.launch {
            var done = 0
            try {
                val resolver = context.contentResolver
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                for (index in selected) {
                    if (stopped) break
                    notice = "正在导出 ${done + 1}/${selected.size} · 镜头 ${index + 1}"
                    val name = "BK-CUT-$batch-${(done + 1).toString().padStart(4, '0')}-shot-${index + 1}.mp4"
                    withContext(Dispatchers.IO + NonCancellable) {
                        val result = app.api.request(request.put("index", index)) as JSONObject
                        val file = File(result.getString("file"))
                        try {
                            if (!stopped) {
                                val uri = DocumentsContract.createDocument(resolver, parent, "video/mp4", name)
                                    ?: error("无法创建输出文件")
                                try {
                                    val output = resolver.openOutputStream(uri, "wt") ?: error("无法写入目标目录")
                                    val size = output.use { sink -> file.inputStream().use { it.copyTo(sink) } }
                                    check(size == file.length()) { "复制未完成" }
                                    done++
                                } catch (e: Exception) {
                                    runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                                    throw e
                                }
                            }
                        } finally {
                            file.delete()
                            file.parentFile?.delete()
                        }
                    }
                }
                notice = (if (stopped) "已停止，" else "") + "已导出 $done 个独立 MP4"
            } catch (e: Exception) {
                notice = "已保存 $done 个镜头 · ${e.message ?: "导出中断"}"
            } finally {
                task = ""
                exportingClips = false
            }
        }
    }

    if (showSetups) AlertDialog(
        onDismissRequest = { showSetups = false },
        title = { Text("快剪配置") },
        text = {
            LazyColumn(Modifier.heightIn(max = 350.dp)) {
                item { TextButton(onClick = { chosen = null; showSetups = false }) { Text("原片直剪") } }
                itemsIndexed(setups) { _, setup ->
                    TextButton(onClick = {
                        if (setup.track?.let { File(it.path).isFile } == false) {
                            notice = "配乐文件已离线，请更换方案或选择原片直剪"
                        } else {
                            chosen = setup
                        }
                        showSetups = false
                    }) {
                        Text("${setup.label} · ${setup.width}×${setup.height}", Modifier.fillMaxWidth())
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showSetups = false }) { Text("返回") } },
    )

    if (targets != null) AlertDialog(
        onDismissRequest = { targets = null },
        title = { Text("追加到工程末尾") },
        text = {
            val projects = targets.orEmpty()
            if (projects.isEmpty()) Text("没有可用工程，请先新建剪辑。")
            else LazyColumn(Modifier.heightIn(max = 350.dp)) {
                itemsIndexed(projects) { _, project ->
                    TextButton(onClick = {
                        targets = null
                        analyze("append", text = project.path)
                    }) {
                        Text(project.name, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { targets = null }) { Text("返回") } },
    )


    var pending by remember { mutableStateOf("") }
    val writer = rememberLauncherForActivityResult(CreateDocument("*/*")) { uri ->
        val output = pending
        pending = ""
        if (uri != null && output.isNotEmpty()) scope.launch {
            notice = runCatching {
                withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入")
                    stream.bufferedWriter().use { it.write(output) }
                }
                "导出成功"
            }.getOrElse { it.message ?: "导出失败" }
        }
    }
    fun export(type: String) {
        pending = document(rows, type)
        writer.launch("BK-CUT-${System.currentTimeMillis()}.$type")
    }

    Column(
        Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding().imePadding().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GhostButton("返回", onBack, enabled = !creating, height = 36.dp)
            Text(displayTitle, style = ConcatType.body, color = ConcatColors.fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        AndroidView(factory = {
            player.apply {
                setOnPreparedListener { mp ->
                    mp.setOnSeekCompleteListener { if (preview != null) { start(); playing = true } }
                    seekTo(1)
                }
                setOnCompletionListener { preview = null }
                setOnErrorListener { _, _, _ -> notice = "系统播放器无法预览此格式"; preview = null; true }
                setVideoPath(source)
            }
        }, modifier = Modifier.fillMaxWidth().heightIn(max = 144.dp).weight(0.32f))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceChip("提取文案", !shots, { shots = false; notice = "" }, enabled = !busy)
            ChoiceChip("镜头分割", shots, { shots = true; notice = "" }, enabled = !busy)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (shots) GhostButton(if (advanced) "TransNetV2" else "快速分镜",
                { analyze("algorithm") }, enabled = !busy)
            if (!shots) GhostButton(model.ifBlank { "未安装模型" }, {
                val models = data.optJSONArray("models") ?: JSONArray()
                val ids = List(models.length()) { models.getString(it) }
                if (ids.size < 2) notice = "可在设置中安装其他字幕识别模型"
                else analyze("read", engine = ids[(ids.indexOf(model) + 1) % ids.size])
            }, enabled = !busy)
            AccentButton(if (busy) "取消任务" else if (shots) "开始分割" else "开始提取",
                { if (busy) cancel() else analyze(if (shots) "shots" else "speech") },
                Modifier.weight(1f), enabled = !creating)
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConcatColors.accent)
        Text(notice.ifBlank {
            when {
                rows.isNotEmpty() && shots -> "共 ${rows.size} 个镜头，按点选顺序加入工程"
                rows.isNotEmpty() -> "共 ${rows.size} 段口播，修改后请逐段保存"
                shots && advanced -> "首次分割下载 TransNetV2 模型（31 MB），已下载后可离线使用"
                shots -> "点击快速分镜可切换 TransNetV2，选好镜头后按顺序剪辑"
                data.optBoolean("heard") -> "没有识别到口播"
                model.isBlank() -> "请先在设置中安装字幕识别模型"
                else -> "在本机提取口播，可逐段校对和导出字幕"
            }
        }, style = ConcatType.caption, color = ConcatColors.fgDim, maxLines = 3)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(rows, key = { i, _ -> "$shots-$model-$i" }) { i, s ->
                var edit by remember(s.text) { mutableStateOf(s.text) }
                val order = picks.indexOf(i)
                Column(Modifier.fillMaxWidth().background(ConcatColors.launchRaised, RoundedCornerShape(12.dp)).padding(10.dp)) {
                    Text("${i + 1}   ${clock(s.start)} – ${clock(s.end)}", style = ConcatType.caption, color = ConcatColors.fgDim)
                    if (shots) {
                        if (s.text.isNotBlank()) Text(s.text, color = ConcatColors.fg, style = ConcatType.body)
                    } else {
                        OutlinedTextField(edit, { edit = it }, Modifier.fillMaxWidth(), enabled = !busy, maxLines = 5,
                            textStyle = ConcatType.body.copy(color = ConcatColors.fg))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        GhostButton(if (preview == s) "暂停" else "回放", {
                            player.pause()
                            playing = false
                            if (preview == s) preview = null else {
                                preview = s
                                player.seekTo(s.start.toInt())
                            }
                        }, enabled = !busy, height = 34.dp)
                        if (shots) ChoiceChip(if (order < 0) "选择" else "已选 ${order + 1}", order >= 0, {
                            picks = if (order < 0) picks + i else picks - i
                        }, enabled = !busy)
                        else GhostButton("保存", { analyze("fix", i, edit) }, enabled = !busy && edit.isNotBlank() && edit != s.text, height = 34.dp)
                    }
                }
            }
        }
        if (shots && rows.isNotEmpty()) {
            ChoiceChip("快剪配置 · ${chosen?.label ?: "原片直剪"}", chosen != null,
                { showSetups = true }, enabled = !busy)
        }
        if (shots && rows.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            GhostButton("全选", { picks = rows.indices.toList() }, enabled = !busy)
            GhostButton("批量 MP4", { folderPicker.launch(null) }, enabled = !busy && picks.isNotEmpty())
            GhostButton("送快剪", { analyze("quick") }, enabled = !busy && picks.isNotEmpty())
            GhostButton("追加工程", {
                scope.launch {
                    runCatching { app.api.listProjects() + app.quickProjects.entries.value.map { it.project } }
                        .onSuccess { targets = it.distinctBy { p -> p.path } }
                        .onFailure { notice = it.message ?: "无法读取工程列表" }
                }
            }, enabled = !busy && picks.isNotEmpty())
        }
        if (rows.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (shots) {
                GhostButton("镜头表", { export("csv") }, enabled = !busy)
                GhostButton("清空", { picks = emptyList() }, enabled = !busy)
                AccentButton("创建剪辑 · ${picks.size}", { analyze("create") }, enabled = !busy && picks.isNotEmpty())
            } else {
                GhostButton("TXT", { export("txt") }, enabled = !busy)
                GhostButton("SRT", { export("srt") }, enabled = !busy)
                if (effectiveWorkKey.isNotEmpty()) {
                    AccentButton("追加到学习稿", {
                        val old = app.materials.state.value.allWorks.find { it.key == effectiveWorkKey }?.studyDraft.orEmpty()
                        val next = "${old.trimEnd()}\n\n${document(rows, "txt")}".trim()
                        if (next.length > 20000) notice = "超过学习稿长度限制，请导出 TXT"
                        else notice = if (app.materials.saveStudyDraft(effectiveWorkKey, next)) "已追加到学习稿"
                            else "未追加，导入未完成，请检查剩余空间并重启应用"
                    }, enabled = !busy)
                }
            }
        }
    }
}

// The query is local. Only active entries are sent to the native cache reader.
@Composable
internal fun MaterialSpeechSearch(onBack: () -> Unit, onHit: (MaterialRoute.Analysis) -> Unit) {
    val app = LocalContext.current.concat
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf(listOf<JSONObject>()) }
    var message by remember { mutableStateOf("搜索已提取的口播，包含保存的校对") }
    var searching by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onBack,
        title = { Text("全库口播") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, label = { Text("输入关键词") }, singleLine = true)
                Text(message, style = ConcatType.caption)
                LazyColumn(Modifier.heightIn(max = 330.dp)) {
                    itemsIndexed(results) { _, hit ->
                        val line = hit.getJSONObject("line")
                        TextButton(onClick = {
                            onHit(MaterialRoute.Analysis(hit.getString("key"), hit.getString("model"), line.getLong("start")))
                        }) {
                            Column(Modifier.fillMaxWidth()) {
                                Text("${clock(line.getLong("start"))} · ${hit.optString("title")}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(line.getString("text"), maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = query.isNotBlank() && !searching, onClick = {
                val term = query.trim()
                searching = true
                scope.launch {
                    try {
                        results = withContext(Dispatchers.IO) {
                            val sources = JSONArray()
                            app.materials.state.value.downloadedWorks.filterNot { it.isAlbum }.forEach { m ->
                                val file = m.primaryMediaPath ?: return@forEach
                                sources.put(JSONObject().put("key", m.key).put("path", file).put("title", m.title))
                            }
                            val response = app.api.request(JSONObject().put("method", "material.analyze")
                                .put("action", "search").put("task", UUID.randomUUID().toString())
                                .put("text", term).put("sources", sources)) as JSONObject
                            val list = response.getJSONArray("hits")
                            List(list.length()) { list.getJSONObject(it) }
                        }
                        message = "找到 ${results.size} 句 · 点击定位原片"
                    } catch (e: Exception) {
                        message = e.message ?: "搜索失败"
                    } finally {
                        searching = false
                    }
                }
            }) { Text(if (searching) "查找中…" else "查找") }
        },
        dismissButton = { TextButton(onClick = onBack) { Text("返回") } },
    )
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.media.MediaMetadataRetriever
import android.util.Log
import app.concat.editor.ConcatApplication
import app.concat.editor.api.*
import app.concat.editor.material.MaterialDiagnostics
import app.concat.editor.quickcut.QUICK_HEIGHT
import app.concat.editor.quickcut.QUICK_WIDTH
import app.concat.editor.quickcut.quickTextStyle
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs

enum class VideoAction(val title: String, val quick: Boolean = false) {
    QUICK("一键剪辑", true), SPLIT_QUICK("普通分割", true), SPLIT_ADVANCED("高级分割", true),
    EDIT("剪辑"), SPLIT("视频分割");

    val splitQuick get() = this == SPLIT_QUICK || this == SPLIT_ADVANCED
}

data class VideoRequest(val paths: List<String>, val action: VideoAction, val work: String = "")
internal data class Shot(val start: Long, val end: Long)

internal fun JSONObject.selectedShots(indices: List<Int>? = null): List<Shot> =
    readShots(indices, limit = 1023)

internal fun JSONObject.sourceShots(): List<Shot> = readShots(null, limit = Int.MAX_VALUE)

private fun JSONObject.readShots(indices: List<Int>?, limit: Int): List<Shot> {
    val rows = getJSONArray("shots")
    val order = indices ?: (0 until rows.length()).toList()
    require(order.isNotEmpty()) { "没有可用镜头，请重新识别" }
    require(order.size <= limit) { "超过 1023 段，请在高级选镜中分批创建" }
    val cuts = order.map {
        val row = rows.getJSONObject(it)
        Shot(row.getLong("start"), row.getLong("end"))
    }
    require(cuts.all { it.start >= 0 && it.end - it.start >= 17 }) { "镜头边界异常，请使用原片或重新选镜" }
    if (indices == null) require(cuts.first().start == 0L && cuts.zipWithNext().all { it.first.end == it.second.start }) {
        "镜头不连续，请重新识别"
    }
    return cuts
}

// Allow a short audio tail in the container, as in material export validation.
private fun endTolerance(fps: Double) = maxOf(0.15, 2.0 / fps)

internal fun Shot.fitSource(duration: Double, fps: Double): Shot {
    require(end / 1000.0 - duration <= endTolerance(fps)) { "镜头与原片时长不符，请重新识别" }
    val bounded = minOf(end, (duration * 1000).toLong())
    require(start >= 0 && bounded - start >= 17) { "镜头超出视频范围或过短，请重新选镜" }
    return if (bounded == end) this else copy(end = bounded)
}

// Split the whole imported clip right to left. The editor keeps the head ID and
// the exact final tick, even when the source duration is between milliseconds.
internal fun splitBatch(cuts: List<Shot>, clip: String, duration: Double, fps: Double): JSONObject {
    require(abs(cuts.last().end / 1000.0 - duration) <= endTolerance(fps)) { "镜头与原片时长不符，请重新识别" }
    val commands = JSONArray()
    for (cut in cuts.drop(1).asReversed()) {
        require(duration - cut.start / 1000.0 >= 1.0 / 60) { "末段过短，请重新识别" }
        commands.put(Commands.splitClips(listOf(clip), cut.start / 1000.0))
    }
    return JSONObject().put("op", "batch").put("commands", commands)
}

internal fun shotBatch(cuts: List<Shot>, media: String, track: String, offset: Double = 0.0): JSONObject {
    var cursor = 0L
    val commands = JSONArray()
    for (cut in cuts) {
        commands.put(JSONObject().put("op", "addMediaClipExact").put("kind", "video")
            .put("mediaId", media).put("trackId", track).put("start", offset + cursor / 1000.0)
            .put("sourceStart", cut.start / 1000.0).put("sourceEnd", cut.end / 1000.0))
        cursor += cut.end - cut.start
    }
    return JSONObject().put("op", "batch").put("commands", commands)
}

internal suspend fun ConcatApi.analyzeMaterial(payload: JSONObject): JSONObject = withContext(Dispatchers.IO) {
    val task = payload.optString("task")
    val action = payload.optString("action")
    val detector = if (action != "shots") "none" else if (payload.optBoolean("advanced")) "TransNetV2" else "fast"
    val start = System.nanoTime()
    MaterialDiagnostics.event("analysis.start", "task=$task action=$action work=${payload.optString("work")} detector=$detector")
    try {
        val result = request(payload) as JSONObject
        val rows = result.optJSONArray("shots")
        MaterialDiagnostics.event("analysis.done", "task=$task elapsed_ms=${(System.nanoTime()-start)/1000000} " +
            "stamp=${result.optString("stamp")} shots=${rows?.length() ?: 0} size=${result.optInt("width")}x${result.optInt("height")}")
        if (action == "shots" && rows != null) {
            (0 until rows.length()).chunked(100).forEach { indices ->
                val bounds = indices.joinToString(",") {
                    val row = rows.getJSONObject(it)
                    "${row.getLong("start")}-${row.getLong("end")}"
                }
                MaterialDiagnostics.event("analysis.cuts", "task=$task first=${indices.first()} intervals_ms=$bounds")
            }
        }
        result
    } catch (e: Exception) {
        MaterialDiagnostics.failure("analysis.$task", e)
        throw e
    }
}

internal suspend fun ConcatApi.videoStudy(file: String, action: String = "read",
    task: String = UUID.randomUUID().toString(), stamp: String = "", work: String = "", project: String = "",
    advanced: Boolean = false) =
    analyzeMaterial(JSONObject().put("method", "material.analyze").put("action", action)
        .put("advanced", advanced)
        .put("task", task).put("path", file).put("stamp", stamp).put("work", work).put("project", project))

internal suspend fun ConcatApi.cancelStudy(task: String) {
    runCatching { videoStudy("", "cancel", task) }
}

private suspend fun ConcatApi.keepSource(root: File, file: File, stamp: String): File {
    require(stamp.matches(Regex("[A-Za-z0-9_-]+"))) { "无效的素材指纹" }
    val suffix = file.extension.takeIf { it.matches(Regex("[a-zA-Z0-9]{1,10}")) } ?: "mp4"
    val safe = File(root, "study-$stamp.$suffix")
    if (safe.isFile && safe.length() == file.length()) {
        check(videoStudy(safe.path, stamp = stamp).getString("stamp") == stamp)
        return safe
    }
    check(!safe.exists()) { "工程原片已损坏，请检查媒体目录" }
    check(file.isFile && file.length() > 0 && root.usableSpace > file.length()) { "原片不可用或存储空间不足" }
    val temp = File.createTempFile("import-", ".$suffix", root)
    try {
        file.inputStream().use { input ->
            temp.outputStream().use { output ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                }
            }
        }
        check(videoStudy(temp.path, stamp = stamp).getString("stamp") == stamp && temp.renameTo(safe)) { "无法保存工程原片" }
        return safe
    } finally { temp.delete() }
}

internal fun ProjectView.verifyVideo(count: Int, seconds: Double) {
    val video = clips.filter { it.kind == ClipKind.Video }.sortedBy { it.start }
    check(video.size == count && video.isNotEmpty() && video.map { it.trackId }.distinct().size == 1 &&
        video.first().start == 0.0 && video.all { it.duration > 0 && mediaOf(it)?.let { m -> File(m.path).let { file -> file.isFile && file.canRead() && file.length() > 0 } } == true } &&
        video.zipWithNext().all { (a,b) -> abs(a.end - b.start) < 0.001 } &&
        abs(video.last().end - seconds) <= 1.0 / fps) { "工程视频校验失败，请检查源文件和镜头范围" }
}

private fun writeCard(folder: File, view: ProjectView) {
    File(folder, ".concat-card.json").writeText(JSONObject().put("duration", view.duration).toString())
    val first = view.clips.filter { it.kind == ClipKind.Video }.minBy { it.start }
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(view.mediaOf(first)!!.path)
        val width = 270
        val height = (width * view.height / view.width.coerceAtLeast(1)).coerceIn(1, 640)
        val at = (first.sourceStart * 1e6).toLong()
        val frame = if (Build.VERSION.SDK_INT >= 27) {
            retriever.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST, width, height)
        } else retriever.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST)
        checkNotNull(frame) { "无法生成封面" }
        val card = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val fit = Matrix().apply {
                setRectToRect(RectF(0f, 0f, frame.width.toFloat(), frame.height.toFloat()),
                    RectF(0f, 0f, width.toFloat(), height.toFloat()), Matrix.ScaleToFit.CENTER)
            }
            card.eraseColor(android.graphics.Color.BLACK)
            Canvas(card).drawBitmap(frame, fit, Paint(Paint.FILTER_BITMAP_FLAG))
            File(folder, ".concat-thumb.png").outputStream().use {
                check(card.compress(Bitmap.CompressFormat.PNG, 95, it)) { "无法保存封面" }
            }
        } finally {
            frame.recycle()
            card.recycle()
        }
    } finally { retriever.release() }
}

// Recovery never opens a project while this process is still committing it.
private val activeImports = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

internal data class VideoResult(val path: String, val noCuts: Boolean, val warning: String?)

// Analyze and copy before opening a document. Only the short commit phase owns a native session.
internal suspend fun ConcatApplication.buildVideoProject(
    input: VideoRequest, task: String, selected: List<Shot>? = null, stamp: String = "",
    append: String? = null, decorate: (suspend (String, Double) -> Unit)? = null,
    canvas: Pair<Int, Int>? = null, onCommit: () -> Unit = {},
): VideoResult {
    require(input.paths.isNotEmpty() && input.paths.size <= 1023) { "请选择 1 到 1023 段素材" }
    require(append == null || !input.action.quick) { "追加镜头不能覆盖已有工程布局" }
    require(canvas == null || (input.action.quick && canvas.first > 0 && canvas.second > 0)) { "快剪画幅无效" }
    val split = input.action.splitQuick
    require(!split || (selected == null && input.paths.size == 1)) { "自动分镜仅支持单条原片" }
    val quick = input.action.quick
    val (data, sources) = withContext(Dispatchers.IO) {
        val results = input.paths.mapIndexed { i, source ->
            val study = api.videoStudy(source, if (split) "shots" else "read", if (i == 0) task else UUID.randomUUID().toString(), stamp, input.work,
                advanced = input.action == VideoAction.SPLIT_ADVANCED)
            require(study.getInt("width") > 0 && study.getInt("height") > 0) { "视频没有可用画面" }
            study to api.keepSource(mediaDir, File(source), study.getString("stamp"))
        }
        results.first().first to results.map { it.second }
    }
    val cuts = selected ?: if (split) data.selectedShots() else null
    val count = cuts?.size ?: sources.size
    require(count in 1..1023) { "一次最多添加 1023 段，请分批创建" }
    val multi = split || count > 1
    val title = if (!quick) "素材剪辑" else if (multi) "快剪二" else "快剪一"
    val name = "$title-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(6)}"
    currentCoroutineContext().ensureActive()
    onCommit()
    activeImports.add(name)
    try {
        return withContext(NonCancellable + Dispatchers.IO) {
            val target = append?.let { quickProjects.editablePath(it) }
            val previous = target?.let { api.open(it) }
            // Record the intent before native creation, which immediately publishes a blank
            // manifest. A process death before the marker moves must not expose that manifest.
            val intent = File(projectsDir, ".$name.video-import")
            val path = target ?: run {
                check(intent.createNewFile()) { "无法创建导入记录" }
                intent.writeText(JSONObject().put("quick", quick).put("name", name).put("count", count)
                    .put("work", input.work).put("source", sources.singleOrNull()?.path.orEmpty()).toString())
                api.createProject(projectsDir.path, name,
                    canvas?.first ?: if (quick) QUICK_WIDTH else data.getInt("width"),
                    canvas?.second ?: if (quick) QUICK_HEIGHT else data.getInt("height"), 30)
            }
            val dir = File(path)
            val marker = File(dir, ".video-import-pending")
            var committed = false
            var seconds = 0.0
            var warning: String? = null
            try {
                if (append == null) {
                    check(dir.parentFile == projectsDir && dir.name == name && intent.renameTo(marker)) {
                        "无法保存导入记录"
                    }
                }
                val ids = sources.map { file ->
                    api.get(path).media.firstOrNull { it.path == file.path }?.id ?: run {
                        val imported = api.import(path, file.path)
                        imported.media.firstOrNull { it.path == file.path }?.id ?: imported.createdId ?: error("无法导入原片")
                    }
                }
                val base = api.get(path)
                val lane = if (previous == null && base.tracks.isNotEmpty()) base.tracks.first().id else
                    api.apply(path, Commands.addTrack(bottom = true)).createdId ?: error("无法建立主轨")
                val offset = previous?.duration ?: 0.0
                val full = ids.sumOf { id -> base.media.first { it.id == id }.duration ?: error("无法读取视频时长") }
                val fitted = selected?.map { it.fitSource(full, base.fps) }
                seconds = fitted?.sumOf { it.end - it.start }?.div(1000.0) ?: full
                MaterialDiagnostics.event("video.import", "task=$task mode=${input.action} source_s=$full max_cut_ms=${cuts?.maxOf { it.end }} timeline_s=$seconds fps=${base.fps} clips=$count")
                if (previous == null) {
                    val receipt = JSONObject(marker.readText()).put("seconds", seconds)
                    marker.writeText(receipt.toString())
                }
                val initial = api.apply(path, if (fitted == null) Commands.addClipsInSequence(ids, offset, lane)
                    else shotBatch(fitted, ids.single(), lane, offset))
                val placed = if (split) {
                    val batch = splitBatch(checkNotNull(cuts), initial.clips.single().id, full, base.fps)
                    if (count == 1) initial else api.apply(path, batch)
                } else initial
                if (previous == null) placed.verifyVideo(count, seconds)
                else check(placed.clips.size == previous.clips.size + count)
                if (quick) {
                    for (track in placed.tracks.filter { it.id != lane })
                        api.apply(path, JSONObject().put("op","removeTrack").put("trackId",track.id))
                    api.apply(path, Commands.addTrack(bottom = false))
                    val caption = checkNotNull(api.apply(path, Commands.addTrack(bottom = false)).createdId)
                    api.apply(path, Commands.setCaptionLook(caption, JSONObject()
                        .put("style", quickTextStyle("", false)).put("offsetY", 0.28)))
                    repeat(2) { api.apply(path, Commands.addTrack(bottom = true)) }
                    api.apply(path, checkNotNull(quickProjects.fontCommand("BK Heavy")))
                    decorate?.invoke(path, seconds)
                }
                if (quick) File(dir, ".quick-title.json").writeText(quickTextStyle("", true).toString())
                api.save(path)
                committed = true
            } finally {
                val closed = runCatching { api.close(path, save = false) }
                if (!committed && append == null && closed.isSuccess && dir.parentFile == projectsDir &&
                    dir.name == name && (marker.isFile || intent.isFile)) {
                    if (dir.deleteRecursively()) intent.delete()
                }
                closed.getOrThrow()
            }
            if (previous == null) {
                val saved = api.open(path)
                try {
                    saved.verifyVideo(count, seconds)
                } finally { api.close(path, save = false) }
                try {
                    finishVideoImport(dir, saved)
                } catch (error: Exception) {
                    Log.w("VideoProjects", "Saved project needs a registration retry", error)
                    warning = "工程已保存，打开剪辑列表时将重新检查封面和关联"
                }
            } else {
                val saved = api.open(path)
                try { check(saved.clips.size == previous.clips.size + count) }
                finally { api.close(path, save = false) }
                runCatching { api.videoStudy(sources.single().path, "bind", work = input.work, project = path) }
                    .onFailure { warning = "已追加镜头，来源关联失败" }
            }
            MaterialDiagnostics.event("video.saved", "task=$task mode=${input.action} clips=$count seconds=$seconds")
            VideoResult(path, split && count == 1, warning)
        }
    } finally { activeImports.remove(name) }
}

// Interrupted imports are identified by their own receipt, never by project size or missing art.
private suspend fun ConcatApplication.finishVideoImport(dir: File, verified: ProjectView? = null) {
    val marker = File(dir, ".video-import-pending")
    val receipt = JSONObject(marker.readText())
    check(dir.parentFile == projectsDir && dir.name == receipt.getString("name"))
    val saved = verified ?: withContext(NonCancellable) {
        api.open(dir.path).also { api.close(dir.path, save = false) }
    }
    // Once opened in the editor the user can legitimately change the number of clips.
    // Only an unverified import must still match the original request.
    val checked = File(dir, ".video-import-verified")
    if (!checked.exists()) {
        saved.verifyVideo(receipt.getInt("count"), receipt.optDouble("seconds", saved.duration))
        if (receipt.getBoolean("quick")) quickProjects.add(ProjectInfo(dir.path, saved.name, saved.width,
            saved.height, saved.rateNum, saved.rateDen, System.currentTimeMillis()))
        check(checked.createNewFile())
    }
    val card = runCatching { if (saved.clips.any { it.kind == ClipKind.Video }) writeCard(dir, saved) }
    val source = receipt.optString("source")
    if (source.isNotEmpty() && saved.media.any { it.path == source }) {
        api.videoStudy(source, "bind", work = receipt.optString("work"), project = dir.path)
    }
    card.getOrThrow()
    if (marker.delete()) checked.delete()
}

internal suspend fun ConcatApplication.visibleVideoProject(project: ProjectInfo): Boolean {
    val dir = File(project.path)
    if (!dir.isDirectory || dir.name in activeImports) return false
    val marker = File(dir, ".video-import-pending")
    if (dir.parentFile != projectsDir) return true
    if (!marker.exists()) return !File(projectsDir, ".${dir.name}.video-import").exists()
    if (!activeImports.add(dir.name)) return false
    return try {
        finishVideoImport(dir)
        true
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.w("VideoProjects", "Could not recover pending import", error)
        // Keep valid edits visible even if the cover or source binding could not be refreshed.
        File(dir, ".video-import-verified").isFile
    } finally {
        activeImports.remove(dir.name)
    }
}

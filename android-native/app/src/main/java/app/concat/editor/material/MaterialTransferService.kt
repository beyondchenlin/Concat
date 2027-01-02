// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.ServiceCompat
import app.concat.editor.MainActivity
import app.concat.editor.R
import app.concat.editor.concat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors

internal fun verifyVideo(file: File, info: JSONObject) {
    val probe = MediaMetadataRetriever()
    try {
        probe.setDataSource(file.absolutePath)
        fun number(key: Int) = probe.extractMetadata(key)?.toLongOrNull() ?: 0L
        val w = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        val h = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        val ms = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
        if (w <= 0 || h <= 0 || ms <= 0) throw MaterialInvalidMediaException("视频信息不完整")
        val frame = if (Build.VERSION.SDK_INT >= 27) {
            probe.getScaledFrameAtTime(ms * 500L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 256)
        } else probe.getFrameAtTime(ms * 500L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        if (frame == null) throw MaterialInvalidMediaException("视频画面无法解码")
        frame.recycle()
        info.put("width", w).put("height", h).put("duration", ms)
        MaterialWorkTable.captureTechnical(info, probe, ms)
        MaterialDiagnostics.event("decode.ok", "actual=${w}x$h duration_ms=$ms bytes=${file.length()}")
    } catch (_: RuntimeException) {
        throw MaterialInvalidMediaException("手机无法读取平台返回的视频")
    } finally {
        runCatching { probe.release() }
    }
}

/**
 * Foreground dataSync service executing single-link downloads, batch profile downloads,
 * persisted backfill queues (with pause/resume), and lossless M4A audio extraction.
 */
class MaterialTransferService : Service() {
    private val executor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val audioKey = intent?.getStringExtra(EXTRA_AUDIO_KEY)
        val group = intent?.getStringExtra(EXTRA_GROUP)
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID,
            buildNotification(this, if (audioKey != null) "正在无损分离音频" else "正在收录素材"),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        executor.execute {
            val store = try {
                applicationContext.concat.materials
            } catch (failure: IllegalStateException) {
                mainToast(failure.message.orEmpty())
                stopSelf(startId)
                return@execute
            }
            try {
                if (audioKey != null) extractAudio(store, audioKey)
                else if (group != null) runGroup(store, group)
            } catch (e: Exception) {
                MaterialDiagnostics.failure("transfer", e)
                val msg = describe(e)
                store.updateTransferStatus(false, "", result = msg)
                mainToast(msg)
            } finally {
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun runGroup(store: MaterialStore, group: String) {
        val queue = store.downloads
        val jobs = queue.jobs.value.values.filter { it.group == group && it.phase == DownloadPhase.QUEUED }
        if (jobs.isEmpty()) return
        val streak = mutableMapOf<MaterialSite, Int>()
        var saved = 0
        var failed = 0
        var skipped = 0
        var result = ""
        var browser: String? = null
        for ((index, job) in jobs.withIndex()) {
            var source: MaterialSourceParser? = null
            try {
                val request = queue.begin(job.id) ?: continue
                MaterialDiagnostics.event("download.start", "task=${traceId(job.trace)} attempt=${job.attempt+1} url=${job.link}")
                val parser = request.source.apply { options = job.options }
                source = parser
                val label = if (jobs.size == 1) parser.site.labelZh else
                    "${job.kind.label} ${index + 1}/${jobs.size}"
                fun progress(text: String, pct: Int) {
                    queue.progress(job.id, text, pct)
                    store.updateTransferStatus(true, text, pct)
                }
                progress("$label · 正在解析作品链接…", -1)
                if (job.key.isNotEmpty() && store.itemByKey(job.key)?.hasCompleteOriginal() == true) {
                    queue.complete(job.id, job.key)
                    result = "原片已在素材库中"
                    streak.remove(parser.site)
                    skipped++
                    continue
                }
                val elapsed = if (request.forceYtDlp && request.player == null && parser.site.supportsYtDlp && !parser.isProfile) {
                    if (parser.workKey.isNotEmpty()) queue.bind(job.id, parser)
                    progress("$label · 正在通过内置引擎（yt-dlp）解析…", -1)
                    downloadViaYtDlp(store, parser, job.id, label, ::progress)
                } else {
                    try {
                        if (request.player != null) parser.selectPlayer(request.player, store.itemByKey(parser.workKey))
                        else if (!request.resolved) parser.resolve { queue.bind(job.id, parser) }
                        if (parser.isProfile) {
                            queue.complete(job.id)
                            store.setPendingProfile(parser.page.toString())
                            result = "已识别博主主页"
                            continue
                        }
                        queue.bind(job.id, parser)
                        if (store.itemByKey(parser.workKey)?.hasCompleteOriginal() == true) {
                            queue.complete(job.id, parser.workKey)
                            result = "原片已在素材库中"
                            streak.remove(parser.site)
                            skipped++
                            continue
                        }
                        downloadResolved(store, parser, job.id, label, ::progress)
                    } catch (primaryError: Exception) {
                        if (request.player != null || parser.isProfile || parser.slides.isNotEmpty() ||
                            !YtDlpFallbackEngine.shouldTrigger(parser.site, primaryError)) {
                            throw primaryError
                        }
                        // Clean any leftover Scheme A stage directory before Scheme B prepares a fresh stage.
                        DownloadFiles(store.mediaRoot, job.id).discardStage()
                        MaterialDiagnostics.event(
                            "ytdlp.fallback",
                            "task=${traceId(job.trace)} site=${parser.site.code} work=${parser.workKey} cause=${primaryError.javaClass.simpleName}",
                        )
                        if (parser.workKey.isNotEmpty()) queue.bind(job.id, parser)
                        if (parser.workKey.isNotEmpty() && store.itemByKey(parser.workKey)?.hasCompleteOriginal() == true) {
                            queue.complete(job.id, parser.workKey)
                            result = "原片已在素材库中"
                            streak.remove(parser.site)
                            skipped++
                            continue
                        }
                        progress("$label · 切换内置引擎（yt-dlp）兜底解析…", -1)
                        try {
                            downloadViaYtDlp(store, parser, job.id, label, ::progress)
                        } catch (fallbackError: Exception) {
                            val primaryPause = primaryError is MaterialReasonException && primaryError.pauseSite
                            if (primaryPause && fallbackError is MaterialReasonException && !fallbackError.pauseSite) {
                                throw MaterialReasonException(fallbackError.message ?: primaryError.message.orEmpty(), pauseSite = true)
                            }
                            throw fallbackError
                        }
                    }
                }
                val finalKey = queue.jobs.value[job.id]?.key ?: parser.workKey
                MaterialDiagnostics.event("download.done", "task=${traceId(job.trace)} work=$finalKey elapsed_ms=$elapsed")
                result = "已收录 ${parser.site.labelZh}作品 · ${(elapsed / 100) / 10.0}s"
                streak.remove(parser.site)
                saved++
            } catch (e: Exception) {
                MaterialDiagnostics.failure("download.item.${traceId(job.trace)}", e)
                result = describe(e)
                val current = queue.jobs.value[job.id]
                if (current == null) {
                    skipped++
                    continue
                }
                if (current.ready != null) result = "保存中断，请在下载任务中核对原片"
                else {
                    queue.failed(job.id, result)
                    if (source != null) streak[source.site] = (streak[source.site] ?: 0) + 1
                    when {
                        e is UnknownHostException || e is MaterialReasonException && e.pauseBatch ->
                            queue.pause(setOf(group), reason = "已暂停 · $result")
                        e is MaterialReasonException && e.pauseSite && source != null ->
                            queue.pause(setOf(group), source.site, "同平台任务已暂停 · $result")
                        source != null && (streak[source.site] ?: 0) >= 3 ->
                            queue.pause(setOf(group),source.site,"同平台连续失败 3 次，已暂停")
                    }
                    browser = source?.takeIf { store.itemByKey(it.workKey)?.downloaded != true }?.browserLink
                }
                failed++
            }
        }
        val paused = queue.jobs.value.values.count { it.group == group && it.phase == DownloadPhase.PAUSED }
        if (jobs.size > 1 || paused > 0) {
            result = "已收录 $saved 条" + (if (skipped > 0) " · 已跳过 $skipped 条" else "") +
                (if (failed > 0) " · 失败 $failed 条" else "") + (if (paused > 0) " · 暂停 $paused 条" else "")
            browser = null
        }
        store.updateTransferStatus(false, "", result = result, browserRetry = browser)
        if (failed > 0) mainToast(result)
    }

    private fun downloadResolved(
        store: MaterialStore, parser: MaterialSourceParser, id: String, prefixLabel: String,
        report: (String, Int) -> Unit,
    ): Long {
        val started = SystemClock.elapsedRealtime()
        val key = parser.workKey
        val dir = store.mediaRoot
        val info = JSONObject(parser.facts.toString())
        info.put("title", parser.title)
        info.put("author", parser.author)
        info.put("site", parser.site.labelZh)
        info.put("id", parser.workId)
        info.put("url", if (parser.site == MaterialSite.KS || parser.site == MaterialSite.IG) parser.publicDownloadLink()
            else parser.site.canonicalWorkUrl(parser.workId, album = parser.slides.isNotEmpty()))

        // Image caches are optional. Keep the prior image on download,
        // decode or write failure, including when it came from a package.
        fun cache(kind: String, write: (File) -> Unit): Boolean = runCatching {
            PersonalPackage.replaceImage(dir, key, info, kind) { file ->
                write(file)
                verifyImage(file)
            }
        }.isSuccess

        val files = DownloadFiles(dir, id)
        files.prepare()
        try {
            if (parser.slides.isNotEmpty()) {
                // Album / single image / mixed carousel
                var budget = MaterialSourceParser.MAX_WORK_BYTES
                val albumMeta = JSONArray()
                val downloadedFiles = ArrayList<File>()
                var totalBytes = 0L
                var imgCount = 0
                try {
                    for ((idx, slide) in parser.slides.withIndex()) {
                        val pct = ((idx * 100) / parser.slides.size).coerceIn(0, 99)
                        report("$prefixLabel · 图集 ${idx + 1}/${parser.slides.size}", pct)
                        val ext = if (slide.isVideo) "mp4" else "img"
                        val f = File(files.stage, "p${idx + 1}.$ext")
                        downloadedFiles.add(f)
                        val bytes = parser.downloadSlide(slide, f, budget) { page ->
                            if (slide.isVideo) verifyVideo(page, JSONObject()) else verifyImage(page)
                        }
                        if (!slide.isVideo) imgCount++
                        budget -= bytes
                        totalBytes += bytes
                        albumMeta.put(JSONObject().put("file", "${files.target.name}/${f.name}").put("video", slide.isVideo).put("bytes", bytes))
                    }
                } catch (e: Exception) {
                    downloadedFiles.forEach { it.delete() }
                    throw e
                }
                if (downloadedFiles.isNotEmpty()) {
                    cache("thumb") { thumb ->
                        if (parser.slides[0].isVideo) store.writeThumbnailFromVideo(downloadedFiles[0], thumb)
                        else store.writeThumbnailFromImage(downloadedFiles[0], thumb)
                    }
                }
                info.put("album", albumMeta)
                info.put("bytes", totalBytes)
                info.put("mediaType", if (parser.slides.size == 1 && !parser.slides[0].isVideo) "单图" else "图集")
                info.put("imageCount", imgCount)
                info.put("pageCount", parser.slides.size)
            } else {
                // Video work
                val temp = File(files.stage, "video.mp4")
                val sha = parser.downloadVerified(temp, { attempt, total, pct ->
                    val route = if (total > 1) " · 线路 $attempt/$total" else ""
                    val progress = if (pct >= 0) " · $pct%" else ""
                    report("$prefixLabel$route$progress", pct)
                }) { file ->
                    report("$prefixLabel · 正在验证视频", -1)
                    verifyVideo(file, info)
                }
                info.put("file", "${files.target.name}/${temp.name}")
                info.put("bytes", temp.length())
                info.put("sha256", sha)
                info.put("mediaType", "视频")
                info.put("pageCount", 0)
                info.put("imageCount", 0)
                cache("thumb") { store.writeThumbnailFromVideo(temp, it) }
            }

            // Best-effort cover & creator avatar cache
            if (parser.options.cover && parser.coverUrl.isNotEmpty()) {
                val saved = cache("cover") { coverFile ->
                    val index = parser.slides.indexOfFirst { !it.isVideo && parser.coverUrl in it.mirrors }
                    if (index >= 0) {
                        val image = File(files.stage, "p${index + 1}.img")
                        store.writeThumbnailFromImage(image, coverFile)
                    } else parser.downloadSmallImage(parser.coverUrl, coverFile, portrait = false)
                }
                if (saved) info.put("cover", "$key.cover")
            }
            if (parser.avatarUrl.isNotEmpty()) {
                cache("avatar") { parser.downloadSmallImage(parser.avatarUrl, it, portrait = true) }
            }
        } catch (e: Exception) {
            files.discardStage()
            throw e
        }
        val elapsed = SystemClock.elapsedRealtime() - started
        info.put("time", System.currentTimeMillis())
        info.put("elapsed", elapsed)
        store.publishDownload(id, key, info)
        return elapsed
    }

    private fun downloadViaYtDlp(
        store: MaterialStore,
        parser: MaterialSourceParser,
        id: String,
        prefixLabel: String,
        report: (String, Int) -> Unit,
    ): Long {
        val started = SystemClock.elapsedRealtime()
        val dir = store.mediaRoot
        val files = DownloadFiles(dir, id)
        files.discardStage()
        files.prepare()
        val temp = File(files.stage, "video.mp4")
        val targetLink = parser.fallbackLink
        val info = JSONObject(parser.facts.toString())
        val resolvedParser: MaterialSourceParser
        val key: String
        try {
            val outcome = YtDlpFallbackEngine.downloadVideo(
                context = applicationContext,
                site = parser.site,
                link = targetLink,
                stageDir = files.stage,
                targetFile = temp,
                standard = parser.options.standard,
            ) { pct ->
                val progress = if (pct >= 0) " · $pct%" else ""
                report("$prefixLabel · 内置引擎$progress", pct)
            }

            // Short links may reach Scheme B before workId was resolved; derive canonical identity from yt-dlp info.
            resolvedParser = if (parser.workKey.isNotEmpty()) {
                if (parser.site == MaterialSite.XHS && outcome.extractedId != parser.workId)
                    throw MaterialReasonException("跳转后作品不一致，已停止")
                parser
            } else {
                val candidateUrl = outcome.webpageUrl.takeIf { it.isNotBlank() }
                    ?: outcome.extractedId.takeIf { it.isNotBlank() }?.let { parser.site.canonicalWorkUrl(it, album = false) }
                    ?: throw MaterialReasonException("未能识别作品编号，请粘贴完整作品链接后重试")
                val derived = runCatching { MaterialSourceParser(candidateUrl) }.getOrNull()
                    ?.takeIf { it.site == parser.site && it.workKey.isNotEmpty() }
                    ?: throw MaterialReasonException("未能确认作品编号，请粘贴完整作品链接后重试")
                store.downloads.bind(id, derived)
                derived
            }
            key = resolvedParser.workKey
            if (store.itemByKey(key)?.hasCompleteOriginal() == true) {
                files.discardStage()
                store.downloads.complete(id, key)
                return SystemClock.elapsedRealtime() - started
            }

            report("$prefixLabel · 正在验证视频", -1)
            verifyVideo(temp, info)

            info.put("title", outcome.title.ifBlank { resolvedParser.title.ifBlank { "${resolvedParser.site.labelZh}作品" } })
            info.put("author", outcome.author.ifBlank { resolvedParser.author.ifBlank { "未识别博主" } })
            if (outcome.description.isNotBlank()) info.put("description", outcome.description)
            if (outcome.uploaderId.isNotBlank()) info.put("authorId", outcome.uploaderId)
            if (outcome.likes >= 0L) info.put("likes", outcome.likes)
            if (outcome.comments >= 0L) info.put("comments", outcome.comments)
            if (outcome.views >= 0L) info.put("views", outcome.views)
            info.put("site", resolvedParser.site.labelZh)
            info.put("id", resolvedParser.workId)
            info.put("url", if (resolvedParser.site == MaterialSite.KS || resolvedParser.site == MaterialSite.IG) resolvedParser.publicDownloadLink()
                else resolvedParser.site.canonicalWorkUrl(resolvedParser.workId, album = false))
            info.put("file", "${files.target.name}/${temp.name}")
            info.put("bytes", temp.length())
            info.put("sha256", outcome.sha256)
            info.put("mediaType", "视频")
            info.put("pageCount", 0)
            info.put("imageCount", 0)

            fun cache(kind: String, write: (File) -> Unit): Boolean = runCatching {
                PersonalPackage.replaceImage(dir, key, info, kind) { file ->
                    write(file)
                    verifyImage(file)
                }
            }.isSuccess

            cache("thumb") { store.writeThumbnailFromVideo(temp, it) }
            val cover = outcome.coverUrl.ifBlank { resolvedParser.coverUrl }
            if (parser.options.cover && cover.isNotBlank()) {
                val saved = cache("cover") { resolvedParser.downloadSmallImage(cover, it, portrait = false) }
                if (saved) info.put("cover", "$key.cover")
            }
        } catch (e: Exception) {
            files.discardStage()
            throw e
        }

        val elapsed = SystemClock.elapsedRealtime() - started
        info.put("time", System.currentTimeMillis())
        info.put("elapsed", elapsed)
        store.publishDownload(id, key, info)
        return elapsed
    }

    private fun verifyImage(file: File) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth !in 2..16384 || opts.outHeight !in 2..16384)
            throw MaterialInvalidMediaException("图集图片尺寸无效")
        val edge = maxOf(opts.outWidth, opts.outHeight)
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(file)) { decoder, _, _ ->
                    decoder.setTargetSampleSize(maxOf(1, edge / 480))
                    decoder.setOnPartialImageListener { false }
                }.recycle()
            } catch (_: android.graphics.ImageDecoder.DecodeException) {
                throw MaterialInvalidMediaException("图集图片不完整")
            }
        } else {
            opts.inJustDecodeBounds = false
            opts.inSampleSize = maxOf(1, edge / 480)
            val image = BitmapFactory.decodeFile(file.absolutePath, opts) ?: throw MaterialInvalidMediaException("图片无法解码")
            image.recycle()
        }
    }

    private fun extractAudio(store: MaterialStore, key: String) {
        val item = store.itemByKey(key) ?: throw MaterialReasonException("未找到该作品")
        if (item.isAlbum) throw MaterialReasonException("图文作品不支持分离音频")
        // Multiple taps can queue before the foreground service publishes its first result.
        if (item.audioLocalPath.isNotEmpty()) {
            store.updateTransferStatus(false, "", result = "已分离，可从已分离音频中打开")
            return
        }
        val video = item.localFile ?: throw MaterialReasonException("当前作品没有本地视频文件")
        store.updateTransferStatus(busy = true, text = "正在无损分离 AAC 音轨…", progress = -1)
        val safeName = "${item.site.code}-${item.workId}".replace(Regex("[^a-zA-Z0-9_-]"), "_").take(100)
        val exported = MaterialAudioExport.extract(contentResolver, video, safeName, store.audioMirrorDir)
        store.recordAudio(key, exported.publicUri.toString(), exported.localCopy.absolutePath)
        store.updateTransferStatus(busy = false, text = "", result = "已分离音轨至 Music/BK CUT/")
        mainToast("音频已保存至 Music/BK CUT/，剪辑页可直接选用")
    }

    private fun mainToast(message: String) {
        android.os.Handler(mainLooper).post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 4101
        private const val CHANNEL_ID = "bkcut_material_transfer"
        private const val EXTRA_GROUP = "download_group"
        private const val EXTRA_AUDIO_KEY = "audio_key"
        private val commands = Executors.newSingleThreadExecutor()
        private val commandDispatcher = commands.asCoroutineDispatcher()

        private fun describe(e: Exception) = when (e) {
            is MaterialReasonException, is MaterialInvalidMediaException -> e.message ?: "无法处理该链接"
            is UnknownHostException -> "无法连接平台，请检查手机网络"
            is SocketTimeoutException -> "连接超时，请稍后再试"
            else -> "无法读取作品 · ${e.javaClass.simpleName}"
        }

        private fun command(context: Context, action: (MaterialStore) -> Unit) {
            val app = context.applicationContext
            commands.execute {
                try {
                    action(app.concat.materials)
                } catch (e: Exception) {
                    MaterialDiagnostics.failure("download.command", e)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        Toast.makeText(app, describe(e), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        private fun enqueue(context: Context, store: MaterialStore, kind: DownloadKind, inputs: List<DownloadRequest>,
                            options: DownloadOptions = DownloadOptions.defaults(context)) {
            val queue = store.downloads
            for (request in inputs) {
                val source = request.source
                if (source.site != MaterialSite.XHS || source.workKey.isEmpty() || source.xhsShare != null ||
                    source.page.query != null || request.player != null || request.resolved) continue
                val row = store.itemByKey(source.workKey)?.row ?: continue
                MaterialWorkTable.shareLink(row)?.let(source::restoreXhsShare)
            }
            val accepted = queue.admit(kind, inputs, options)
            if (accepted.isEmpty()) throw MaterialReasonException("没有可加入的任务，请查看下载队列")
            try {
                context.startForegroundService(Intent(context, MaterialTransferService::class.java)
                    .putExtra(EXTRA_GROUP, accepted.first().group))
            } catch (e: Exception) {
                accepted.forEach { queue.failed(it.id, "服务未启动，请回到前台重试") }
                throw MaterialReasonException("服务未启动，请回到前台重试")
            }
        }

        fun submitLink(context: Context, text: String, options: DownloadOptions = DownloadOptions.defaults(context)): Boolean =
            submit(context, text, null, options)

        internal suspend fun repair(context: Context, key: String, text: String, options: DownloadOptions): String? {
            val app = context.applicationContext
            return try {
                // Network lookup must not block pause, retry or other queue controls.
                val source = withContext(Dispatchers.IO) {
                    MaterialSourceParser(text).also { it.resolveRepair(key) }
                }
                withContext(commandDispatcher) {
                    val store = app.concat.materials
                    val item = store.itemByKey(key)
                    if (item == null || item.downloaded || item.personal.has("trashed"))
                        throw MaterialReasonException("作品状态已变化，请刷新")
                    enqueue(app, store, DownloadKind.SINGLE,
                        listOf(DownloadRequest(source, expectedKey = key, resolved = true)), options)
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MaterialDiagnostics.failure("download.repair", e)
                describe(e)
            }
        }

        fun submitWithYtDlp(context: Context, text: String): Boolean {
            return try {
                val request = DownloadRequest(MaterialSourceParser(text), forceYtDlp = true)
                command(context) { enqueue(context, it, DownloadKind.SINGLE, listOf(request)) }
                true
            } catch (e: Exception) {
                Toast.makeText(context, describe(e), Toast.LENGTH_LONG).show()
                false
            }
        }

        internal fun submit(context: Context, text: String, player: String?, options: DownloadOptions = DownloadOptions.defaults(context)): Boolean {
            return try {
                val request = DownloadRequest(MaterialSourceParser(text), player = player)
                val kind = if (player == null) DownloadKind.SINGLE else DownloadKind.PLAYER
                command(context) { enqueue(context, it, kind, listOf(request), options) }
                true
            } catch (e: Exception) {
                Toast.makeText(context, describe(e), Toast.LENGTH_LONG).show()
                false
            }
        }

        internal fun submitCollected(context: Context, batch: Intake, options: DownloadOptions = DownloadOptions.defaults(context)) = command(context) { store ->
            val blocked = store.state.value.trash.mapTo(hashSetOf()) { it.key }
            val requests=batch.links.values.map { link -> DownloadRequest(MaterialSourceParser(link),origin=batch.origin.toString(),batch=batch.taskBatch) }
                .filter { it.source.workKey.isBlank() || (it.source.workKey !in blocked && store.itemByKey(it.source.workKey)?.downloaded!=true) }
            if(requests.isNotEmpty())enqueue(context,store,DownloadKind.TABLE,requests,options)
        }

        internal fun submitProfile(context: Context, cards: List<MaterialProfileScan.Card>, download:Boolean=true, options: DownloadOptions = DownloadOptions.defaults(context)) = command(context) { store ->
            val parsed = MaterialWorkTable.ParsedWorkList()
            val trace = cards.firstOrNull()?.batch ?: return@command
            val batch="主页-"+System.currentTimeMillis()
            val inputs = cards.mapIndexed { index,card ->
                parsed.origins[card.key]=mutableListOf(Origins.manual(batch,order=card.row.optInt("rank",index+1).toString()))
                parsed.items[card.key] = card.row
                DownloadRequest(MaterialSourceParser(card.url), expectedKey = card.key, position = card.row.optInt("rank",index+1), batch = trace)
            }
            store.commitImport(parsed, queueMissing = false)
            store.captureEvent(TaskEvent.CAPTURE,inputs.first().source.site.code,cards.size,"主页收录",trace)
            if(download) enqueue(context, store, DownloadKind.PROFILE, inputs.filter { store.state.value.trash.none { m -> m.key==it.expectedKey } }, options)
        }

        fun startBackfill(context: Context, keys: List<String>? = null, options: DownloadOptions = DownloadOptions.defaults(context)) = command(context) { store ->
            val inputs = (keys ?: store.pendingQueueKeys()).mapNotNull { key ->
                if (key in store.state.value.pendingLinks && MaterialWorkTable.shortPath(key) != null)
                    return@mapNotNull DownloadRequest(MaterialSourceParser(key))
                val url = store.pendingUrlForKey(key)
                if (url.isBlank()) return@mapNotNull null
                DownloadRequest(MaterialSourceParser(url), expectedKey = key)
            }
            enqueue(context, store, DownloadKind.TABLE, inputs, options)
        }

        internal fun retry(context: Context, selected: List<DownloadJob>) = command(context) { store ->
            val jobs = selected.filter { it.retryable }.sortedWith(compareBy({ it.batch },{ it.position }))
            if (jobs.isEmpty()) return@command
            val works = store.state.value.allWorks.associateBy { it.key }
            val inputs = jobs.map { it.retryRequest(works[it.key]?.row) }
            // An expired player selection can only start a fresh, normal page lookup.
            val kind = jobs.first().kind.let { if (it == DownloadKind.PLAYER) DownloadKind.SINGLE else it }
            enqueue(context, store, kind, inputs)
        }

        internal fun pause(context: Context, groups: Set<String>) =
            command(context) { it.downloads.pause(groups) }

        internal fun pauseSelected(context: Context, jobs: List<DownloadJob>) = command(context) {
            it.downloads.pause(jobs.map { job -> job.group }.toSet(), reason = "手动暂停",
                ids = jobs.map { job -> job.id }.toSet())
        }

        internal fun dismiss(context: Context, id: String) = command(context) { it.downloads.dismiss(id) }
        internal fun dismissPendingLink(context: Context, link: String) = command(context) { it.dismissPendingLink(link) }

        internal fun reconcile(context: Context, id: String) = command(context) {
            try {
                it.downloads.reconcile(id)
            } catch (_: Exception) {
                throw MaterialReasonException("原片未能通过核对，请检查存储设备与剩余空间")
            }
        }

        fun startAudioExtract(context: Context, key: String) {
            val intent = Intent(context, MaterialTransferService::class.java)
                .putExtra(EXTRA_AUDIO_KEY, key)
            context.startForegroundService(intent)
        }

        fun buildNotification(context: Context, text: String): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                nm?.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "BK CUT 素材收录", NotificationManager.IMPORTANCE_LOW),
                )
            }
            val open = PendingIntent.getActivity(
                context, 41,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.bk_cut_launcher)
                .setContentTitle("BK CUT")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .build()
        }
    }
}

internal fun MaterialItem.hasCompleteOriginal(): Boolean {
    if (!downloaded) return false
    if (localFile != null) return localFile.completeOriginal(bytes)
    val pages = row.optJSONArray("album") ?: return false
    return albumFiles.isNotEmpty() && pages.length() == albumFiles.size && albumFiles.indices.all {
        albumFiles[it].completeOriginal(pages.optJSONObject(it)?.optLong("bytes") ?: 0L)
    }
}

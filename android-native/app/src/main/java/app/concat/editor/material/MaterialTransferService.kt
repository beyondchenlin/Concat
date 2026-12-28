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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
        val store = applicationContext.concat.materials
        val audioKey = intent?.getStringExtra(EXTRA_AUDIO_KEY)
        val link = intent?.getStringExtra(EXTRA_LINK)
        val batchLinks = intent?.getStringArrayListExtra(EXTRA_BATCH_LINKS)
        val runBackfill = intent?.getBooleanExtra(EXTRA_RUN_BACKFILL, false) == true

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(this, if (audioKey != null) "正在无损分离音频" else "正在收录素材"),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )

        executor.execute {
            val started = SystemClock.elapsedRealtime()
            try {
                when {
                    audioKey != null -> extractAudio(store, audioKey)
                    runBackfill -> runBackfillQueue(store)
                    batchLinks != null -> runBatch(store, batchLinks)
                    !link.isNullOrBlank() -> runSingle(store, link)
                }
            } catch (e: Exception) {
                MaterialDiagnostics.failure("transfer", e)
                val msg = when (e) {
                    is MaterialReasonException -> e.message ?: "无法处理该链接"
                    is UnknownHostException -> "无法连接平台，请检查手机网络"
                    is SocketTimeoutException -> "连接超时，请稍后再试"
                    else -> "无法读取作品 · ${e.javaClass.simpleName}"
                }
                store.updateTransferStatus(busy = false, text = "", result = msg)
                mainToast(msg)
            } finally {
                MaterialDiagnostics.event("transfer.end", "ms=${SystemClock.elapsedRealtime() - started}")
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun runSingle(store: MaterialStore, rawText: String) {
        store.updateTransferStatus(busy = true, text = "正在解析作品链接…", progress = -1)
        val parser = MaterialSourceParser(rawText)
        if (parser.isProfile) {
            store.updateTransferStatus(busy = false, text = "", result = "已识别博主主页")
            store.setPendingProfile(parser.page.toString())
            return
        }
        parser.resolve()
        if (parser.isProfile) {
            store.updateTransferStatus(busy = false, text = "", result = "已识别博主主页")
            store.setPendingProfile(parser.page.toString())
            return
        }
        val elapsed = downloadResolved(store, parser, prefixLabel = parser.site.labelZh)
        store.updateTransferStatus(
            busy = false,
            text = "",
            progress = 100,
            result = "已收录 ${parser.site.labelZh}作品 · ${(elapsed / 100) / 10.0}s",
        )
    }

    private fun runBatch(store: MaterialStore, links: List<String>) {
        var saved = 0
        var failed = 0
        for ((index, raw) in links.withIndex()) {
            val label = "${index + 1}/${links.size}"
            store.updateTransferStatus(busy = true, text = "正在批量收录 ($label)…", progress = -1)
            try {
                val parser = MaterialSourceParser(raw)
                if (parser.isProfile) continue
                parser.resolve()
                if (parser.isProfile) continue
                downloadResolved(store, parser, prefixLabel = "${parser.site.labelZh} · $label")
                saved++
            } catch (e: Exception) {
                MaterialDiagnostics.failure("batch.item", e)
                failed++
            }
        }
        val summary = "批量收录完成：成功 $saved 条" + if (failed > 0) "，失败 $failed 条" else ""
        store.updateTransferStatus(busy = false, text = "", result = summary)
        mainToast(summary)
    }

    private fun runBackfillQueue(store: MaterialStore) {
        backfillRunning.set(true)
        backfillPaused.set(false)
        store.updateBackfillState(running = true, pausing = false)
        var saved = 0
        var failed = 0
        try {
            val keys = store.pendingQueueKeys()
            for ((index, key) in keys.withIndex()) {
                if (backfillPaused.get()) break
                val url = store.pendingUrlForKey(key)
                if (url.isEmpty()) {
                    store.dequeueKey(key)
                    continue
                }
                if (store.itemByKey(key)?.downloaded == true) {
                    store.dequeueKey(key)
                    continue
                }
                val label = "补下载 ${index + 1}/${keys.size}"
                store.updateTransferStatus(busy = true, text = "$label…", progress = -1)
                try {
                    val parser = MaterialSourceParser(url)
                    parser.resolve()
                    downloadResolved(store, parser, prefixLabel = label)
                    store.dequeueKey(key)
                    saved++
                } catch (e: Exception) {
                    MaterialDiagnostics.failure("backfill.item", e)
                    failed++
                }
            }
            val summary = when {
                backfillPaused.get() -> "已暂停补下载（已完成 $saved 条）"
                else -> "补下载完成：成功 $saved 条" + if (failed > 0) "，失败 $failed 条" else ""
            }
            store.updateTransferStatus(busy = false, text = "", result = summary)
        } finally {
            backfillRunning.set(false)
            backfillPaused.set(false)
            store.updateBackfillState(running = false, pausing = false)
            store.reload()
        }
    }

    private fun downloadResolved(store: MaterialStore, parser: MaterialSourceParser, prefixLabel: String): Long {
        val started = SystemClock.elapsedRealtime()
        val key = parser.workKey
        val dir = store.mediaRoot
        val info = JSONObject(parser.facts.toString())
        info.put("title", parser.title)
        info.put("author", parser.author)
        info.put("site", parser.site.labelZh)
        info.put("id", parser.workId)
        info.put("url", parser.site.canonicalWorkUrl(parser.workId, album = parser.slides.isNotEmpty()))

        // Projects reference these files by path. Refresh metadata without invalidating
        // existing edits, and keep any surviving pages when repairing a partial album.
        val current = store.itemByKey(key)
        if (current?.downloaded == true &&
            ((parser.slides.isEmpty() && current.localFile?.let { it.isFile && it.length() > 0L } == true) ||
                (parser.slides.isNotEmpty() && current.albumFiles.size == parser.slides.size &&
                    current.albumFiles.all { it.isFile && it.length() > 0L }))) {
            store.recordDownloadedItem(key, info)
            return SystemClock.elapsedRealtime() - started
        }
        val downloadId = UUID.randomUUID().toString()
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
                    store.updateTransferStatus(busy = true, text = "$prefixLabel · 图集 ${idx + 1}/${parser.slides.size}", progress = pct)
                    val ext = if (slide.isVideo) "mp4" else "img"
                    val f = File(dir, "$key-$downloadId-p${idx + 1}.$ext")
                    downloadedFiles.add(f)
                    val bytes = parser.downloadSlide(slide, f, budget)
                    if (!slide.isVideo) {
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(f.absolutePath, opts)
                        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                            throw MaterialInvalidMediaException("图集第 ${idx + 1} 页无法解码")
                        }
                        imgCount++
                    }
                    budget -= bytes
                    totalBytes += bytes
                    albumMeta.put(JSONObject().put("file", f.name).put("video", slide.isVideo).put("bytes", bytes))
                }
            } catch (e: Exception) {
                downloadedFiles.forEach { it.delete() }
                throw e
            }
            if (downloadedFiles.isNotEmpty()) {
                val thumb = File(dir, "$key.thumb")
                if (parser.slides[0].isVideo) store.writeThumbnailFromVideo(downloadedFiles[0], thumb)
                else store.writeThumbnailFromImage(downloadedFiles[0], thumb)
            }
            info.put("album", albumMeta)
            info.put("bytes", totalBytes)
            info.put("mediaType", if (parser.slides.size == 1 && !parser.slides[0].isVideo) "单图" else "图集")
            info.put("imageCount", imgCount)
            info.put("pageCount", parser.slides.size)
        } else {
            // Video work
            val candidates = parser.candidates()
            if (candidates.isEmpty()) throw MaterialReasonException("未找到可用视频源")
            val target = File(dir, "$key-$downloadId.mp4")
            val temp = File(dir, "$key-$downloadId.part")
            var sha = ""
            var lastError: Exception? = null
            for (cand in candidates) {
                try {
                    sha = parser.downloadVideo(temp, cand) { pct ->
                        store.updateTransferStatus(busy = true, text = "$prefixLabel · $pct%", progress = pct)
                    }
                    val probe = MediaMetadataRetriever()
                    try {
                        probe.setDataSource(temp.absolutePath)
                        val w = probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                        val h = probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                        val ms = probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                        if (w <= 0 || h <= 0) throw MaterialInvalidMediaException("视频画面无法解码")
                        info.put("width", w).put("height", h).put("duration", ms)
                        MaterialWorkTable.captureTechnical(info, probe, ms)
                    } finally {
                        runCatching { probe.release() }
                    }
                    lastError = null
                    break
                } catch (e: MaterialInvalidMediaException) {
                    temp.delete()
                    lastError = e
                } catch (e: Exception) {
                    temp.delete()
                    throw e
                }
            }
            if (lastError != null) throw lastError
            if (!temp.renameTo(target)) {
                try {
                    temp.copyTo(target)
                } catch (e: Exception) {
                    target.delete()
                    throw e
                } finally {
                    temp.delete()
                }
            }
            info.put("file", target.name)
            info.put("bytes", target.length())
            info.put("sha256", sha)
            info.put("mediaType", "视频")
            info.put("pageCount", 0)
            info.put("imageCount", 0)
            store.writeThumbnailFromVideo(target, File(dir, "$key.thumb"))
        }

        // Best-effort cover & creator avatar cache
        if (parser.coverUrl.isNotEmpty()) {
            val coverFile = File(dir, "$key.cover")
            runCatching {
                parser.downloadSmallImage(parser.coverUrl, coverFile, portrait = false)
                info.put("cover", coverFile.name)
            }
        }
        if (parser.avatarUrl.isNotEmpty()) {
            runCatching { parser.downloadSmallImage(parser.avatarUrl, File(dir, "$key.avatar"), portrait = true) }
        }
        val elapsed = SystemClock.elapsedRealtime() - started
        info.put("time", System.currentTimeMillis())
        info.put("elapsed", elapsed)
        store.recordDownloadedItem(key, info)
        return elapsed
    }

    private fun extractAudio(store: MaterialStore, key: String) {
        val item = store.itemByKey(key) ?: throw MaterialReasonException("未找到该作品")
        val video = item.localFile ?: throw MaterialReasonException("当前作品没有本地视频文件")
        store.updateTransferStatus(busy = true, text = "正在无损分离 AAC 音轨…", progress = -1)
        val safeName = "${item.site.code}-${item.workId}"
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
        const val EXTRA_LINK = "link"
        const val EXTRA_BATCH_LINKS = "batch_links"
        const val EXTRA_AUDIO_KEY = "audio_key"
        const val EXTRA_RUN_BACKFILL = "run_backfill"

        private val backfillRunning = AtomicBoolean(false)
        private val backfillPaused = AtomicBoolean(false)

        fun isBackfillRunning(): Boolean = backfillRunning.get()
        fun isBackfillPausing(): Boolean = backfillRunning.get() && backfillPaused.get()
        fun pauseBackfill(context: Context? = null) {
            backfillPaused.set(true)
            context?.applicationContext?.concat?.materials?.updateBackfillState(running = backfillRunning.get(), pausing = true)
        }

        fun submitLink(context: Context, text: String): Boolean {
            return try {
                val parsed = MaterialSourceParser(text)
                val intent = Intent(context, MaterialTransferService::class.java)
                    .putExtra(EXTRA_LINK, parsed.page.toString())
                context.startForegroundService(intent)
                true
            } catch (e: Exception) {
                val msg = (e as? MaterialReasonException)?.message ?: "无法识别链接，请检查后重试"
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                false
            }
        }

        fun submitBatch(context: Context, links: List<String>) {
            if (links.isEmpty()) return
            val intent = Intent(context, MaterialTransferService::class.java)
                .putStringArrayListExtra(EXTRA_BATCH_LINKS, ArrayList(links))
            context.startForegroundService(intent)
        }

        fun startAudioExtract(context: Context, key: String) {
            val intent = Intent(context, MaterialTransferService::class.java)
                .putExtra(EXTRA_AUDIO_KEY, key)
            context.startForegroundService(intent)
        }

        fun startBackfill(context: Context) {
            val intent = Intent(context, MaterialTransferService::class.java)
                .putExtra(EXTRA_RUN_BACKFILL, true)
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

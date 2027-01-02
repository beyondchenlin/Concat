// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Scheme B fallback engine powered by `youtubedl-android` (embedded yt-dlp + FFmpeg).
 * Lazily initialized on first fallback or manual engine update so cold startup stays unaffected.
 * Synchronizes downloads (readLock) vs binary self-update (writeLock) to prevent ETXTBSY races.
 */
object YtDlpFallbackEngine {
    data class DownloadOutcome(
        val videoFile: File,
        val sha256: String,
        val title: String,
        val author: String,
        val description: String,
        val coverUrl: String,
        val likes: Long,
        val comments: Long,
        val views: Long,
        val uploaderId: String,
        val extractedId: String = "",
        val webpageUrl: String = "",
    )

    private const val BUNDLED_YTDLP_VERSION = "2026.12.12"
    private val engineLock = ReentrantReadWriteLock()

    @Volatile
    private var initialized = false

    /**
     * Policy determining whether a Scheme A failure should automatically fall back to Scheme B.
     * Pure Kotlin so it is directly verified in JVM unit tests.
     */
    fun shouldTrigger(site: MaterialSite, error: Throwable): Boolean {
        if (!site.supportsYtDlp) return false
        if (error is UnknownHostException) return false
        if (error is MaterialReasonException) {
            if (error.pauseBatch) return false
            if (site == MaterialSite.XHS && error.pauseSite) return false
            val msg = error.message.orEmpty()
            if (msg.contains("带水印") || msg.contains("不一致") || msg.contains("已在下载队列") ||
                msg.contains("超过 512 MiB") || msg.contains("存储空间不足") || msg.contains("作品页不可用（404）") ||
                msg.contains("429") || msg.contains("限流") || msg.contains("稍后重试") ||
                msg.contains("未提供完整图集") || msg.contains("超过 100 页") || msg.contains("图片或图集过大")) {
                return false
            }
        }
        return true
    }

    private fun cookieCacheDir(context: Context): File = File(context.applicationContext.cacheDir, "ytdlp-cookies")

    @Synchronized
    fun ensureInitialized(context: Context) {
        val app = context.applicationContext
        PlatformCookieCodec.sweepTempCookies(cookieCacheDir(app))
        if (initialized) return
        val started = System.nanoTime()
        YoutubeDL.getInstance().init(app)
        FFmpeg.getInstance().init(app)
        initialized = true
        val ver = runCatching { YoutubeDL.getInstance().version(app).orEmpty() }.getOrDefault("")
            .ifBlank { BUNDLED_YTDLP_VERSION }
        MaterialDiagnostics.event("ytdlp.init", "version=$ver elapsed_ms=${(System.nanoTime() - started) / 1_000_000}")
    }

    fun engineVersion(context: Context): String {
        val lock = engineLock.readLock()
        lock.lock()
        return try {
            runCatching {
                ensureInitialized(context)
                YoutubeDL.getInstance().version(context.applicationContext).orEmpty().ifBlank { BUNDLED_YTDLP_VERSION }
            }.getOrDefault(BUNDLED_YTDLP_VERSION)
        } finally {
            lock.unlock()
        }
    }

    fun updateEngine(context: Context): String {
        val lock = engineLock.writeLock()
        if (!lock.tryLock()) {
            return "当前有下载任务正在使用解析引擎，请完成后再更新"
        }
        return try {
            ensureInitialized(context)
            val status = YoutubeDL.getInstance().updateYoutubeDL(
                context.applicationContext,
                YoutubeDL.UpdateChannel.STABLE,
            )
            val ver = runCatching { YoutubeDL.getInstance().version(context.applicationContext).orEmpty() }.getOrDefault("")
                .ifBlank { BUNDLED_YTDLP_VERSION }
            MaterialDiagnostics.event("ytdlp.update", "status=$status version=$ver")
            when (status) {
                YoutubeDL.UpdateStatus.DONE -> "解析引擎已更新至 $ver"
                YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "解析引擎已是最新（$ver）"
                else -> "解析引擎检查完成（$ver）"
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * Downloads and merges/remuxes best MP4 into `targetFile` inside `stageDir`, passing aligned Desktop UA
     * and temporary Netscape cookies stored in private cache (wiped in `finally` and swept on init).
     */
    fun downloadVideo(
        context: Context,
        site: MaterialSite,
        link: String,
        stageDir: File,
        targetFile: File,
        standard: Boolean = false,
        onProgress: (Int) -> Unit,
    ): DownloadOutcome {
        if (!site.supportsYtDlp) {
            throw MaterialReasonException("${site.labelZh}不支持内置兜底引擎，请使用浏览器识别")
        }
        val freeSpace = (stageDir.parentFile ?: stageDir).usableSpace
        if (freeSpace < MaterialSourceParser.MIN_FREE_SPACE) {
            throw MaterialReasonException("手机存储空间不足", pauseBatch = true)
        }
        val lock = engineLock.readLock()
        lock.lock()
        try {
            ensureInitialized(context)
            stageDir.mkdirs()
            val cookieFile = PlatformCookieCodec.exportSiteCookiesFile(site, cookieCacheDir(context))
            val outputTemplate = File(stageDir, "ytdlp_out.%(ext)s")
            val infoFile = File(stageDir, "ytdlp_out.info.json")
            val started = System.nanoTime()
            MaterialDiagnostics.event("ytdlp.start", "site=${site.code} cookies=${cookieFile != null}")
            try {
                val request = YoutubeDLRequest(link).apply {
                    addOption("--user-agent", PlatformSession.desktopUserAgent())
                    addOption("--referer", site.homePage)
                    addOption("--no-playlist")
                    addOption("--playlist-items", "1")
                    addOption("--no-warnings")
                    addOption("--max-filesize", "512M")
                    addOption("--format", if (standard)
                        "bestvideo[height<=720]+bestaudio/bestvideo[width<=720]+bestaudio/best[height<=720]/best[width<=720]/worstvideo+bestaudio/worst"
                    else "bestvideo+bestaudio/best")
                    addOption("--merge-output-format", "mp4")
                    addOption("--remux-video", "mp4")
                    addOption("--write-info-json")
                    addOption("-o", outputTemplate.absolutePath)
                    if (cookieFile != null) {
                        addOption("--cookies", cookieFile.absolutePath)
                    }
                }
                YoutubeDL.getInstance().execute(request) { progress, _, _ ->
                    if (progress >= 0f) onProgress(progress.toInt().coerceIn(0, 99))
                }
                val meta = parseInfoJson(infoFile)
                val produced = stageDir.listFiles()
                    ?.filter {
                        it.isFile && it.name.startsWith("ytdlp_out.") &&
                            !it.name.endsWith(".json") && !it.name.endsWith(".part") &&
                            it.length() > 0L
                    }
                    ?.maxByOrNull { it.length() }
                if (produced == null) {
                    if (meta.filesize > MaterialSourceParser.MAX_WORK_BYTES) {
                        throw MaterialReasonException("原片超过 512 MiB")
                    }
                    throw MaterialReasonException("内置引擎未产出可用视频，请尝试浏览器识别")
                }

                if (produced.absolutePath != targetFile.absolutePath) {
                    if (targetFile.exists()) targetFile.delete()
                    if (!produced.renameTo(targetFile)) {
                        produced.copyTo(targetFile, overwrite = true)
                        produced.delete()
                    }
                }
                if (targetFile.length() > MaterialSourceParser.MAX_WORK_BYTES) {
                    targetFile.delete()
                    throw MaterialReasonException("原片超过 512 MiB")
                }

                val sha = sha256(targetFile)
                MaterialDiagnostics.event(
                    "ytdlp.done",
                    "site=${site.code} bytes=${targetFile.length()} elapsed_ms=${(System.nanoTime() - started) / 1_000_000}",
                )
                return DownloadOutcome(
                    videoFile = targetFile,
                    sha256 = sha,
                    title = meta.title,
                    author = meta.author,
                    description = meta.description,
                    coverUrl = meta.coverUrl,
                    likes = meta.likes,
                    comments = meta.comments,
                    views = meta.views,
                    uploaderId = meta.uploaderId,
                    extractedId = meta.extractedId,
                    webpageUrl = meta.webpageUrl,
                )
            } catch (e: MaterialReasonException) {
                throw e
            } catch (e: Exception) {
                MaterialDiagnostics.failure("ytdlp", e)
                val raw = e.message.orEmpty()
                val gated = raw.contains("login", true) || raw.contains("cookies", true) ||
                    raw.contains("rate-limit", true) || raw.contains("429", true)
                val friendly = when {
                    gated -> "${site.labelZh}需要登录或触发限流，请在平台账号登录或导入 Cookie 后重试"
                    raw.contains("Unable to download", true) || raw.contains("timed out", true) ->
                        "内置引擎连接超时，请检查网络或切换浏览器识别"
                    else -> "内置引擎解析失败，请尝试浏览器识别"
                }
                throw MaterialReasonException(friendly, pauseSite = gated)
            } finally {
                cookieFile?.delete()
                infoFile.delete()
                stageDir.listFiles()?.filter { it.name.startsWith("ytdlp_out.") }?.forEach { it.delete() }
            }
        } finally {
            lock.unlock()
        }
    }

    internal data class ParsedInfo(
        val title: String = "",
        val author: String = "",
        val description: String = "",
        val coverUrl: String = "",
        val likes: Long = -1L,
        val comments: Long = -1L,
        val views: Long = -1L,
        val uploaderId: String = "",
        val extractedId: String = "",
        val webpageUrl: String = "",
        val filesize: Long = 0L,
    )

    internal fun parseInfoJson(file: File): ParsedInfo {
        if (!file.isFile || file.length() == 0L || file.length() > 4L * 1024 * 1024) return ParsedInfo()
        val obj = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return ParsedInfo()
        return parseInfoObject(obj)
    }

    internal fun parseInfoObject(obj: JSONObject): ParsedInfo {
        val desc = obj.optString("description").trim()
        val rawTitle = obj.optString("title").trim()
        val title = when {
            desc.isNotBlank() && (rawTitle.isBlank() || rawTitle.startsWith("Video by ")) ->
                desc.lineSequence().firstOrNull { it.isNotBlank() }?.take(120).orEmpty()
            else -> rawTitle.take(200)
        }
        val author = listOf("uploader", "channel", "creator").firstNotNullOfOrNull { k ->
            obj.optString(k).trim().takeIf { it.isNotBlank() && it != "null" }
        }.orEmpty()
        val cover = obj.optString("thumbnail").trim().takeIf { it.startsWith("https://") }.orEmpty()
        fun count(k: String) = if (obj.has(k) && !obj.isNull(k)) obj.optLong(k, -1L) else -1L
        val size = maxOf(count("filesize"), count("filesize_approx"), 0L)
        return ParsedInfo(
            title = title,
            author = author,
            description = desc.take(2000),
            coverUrl = cover,
            likes = count("like_count"),
            comments = count("comment_count"),
            views = count("view_count"),
            uploaderId = obj.optString("uploader_id").trim(),
            extractedId = obj.optString("id").trim().takeIf { it != "null" }.orEmpty(),
            webpageUrl = obj.optString("webpage_url").trim().takeIf { it.startsWith("https://") }.orEmpty(),
            filesize = size,
        )
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

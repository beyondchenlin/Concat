// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.net.Uri
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure Kotlin 4-platform share-link & public page parser (Douyin, Kuaishou, Xiaohongshu, Instagram).
 * Enforces HTTPS domain allowlists on every redirect, excludes watermarked variants, supports
 * videos, single images, albums and mixed carousels, and extracts the 40-column WorkTable snapshot.
 */
class MaterialSourceParser(rawText: String) {
    data class MediaCandidate(val url: String, val kind: String, val pixels: Long, val bitrate: Int)
    data class SlideCandidate(val url: String, val isVideo: Boolean, val width: Int = 0, val height: Int = 0)

    val site: MaterialSite
    var page: URL
        private set
    var workId: String
        private set
    val facts: JSONObject by lazy { JSONObject() }

    var author: String = ""
        private set
    var title: String = ""
        private set
    var mediaUrl: String = ""
        private set
    var coverUrl: String = ""
        private set
    var avatarUrl: String = ""
        private set

    val slides: MutableList<SlideCandidate> = ArrayList()
    private val ksSources = LinkedHashMap<String, MediaCandidate>()
    private var bestPixels: Long = -1L
    private var bestRate: Int = -1
    private var rejectedMarked: Boolean = false
    private var explicitAlbum: Boolean = false
    private var incompleteAlbum: Boolean = false
    private var visitedNodes: Int = 0

    init {
        if (rawText.length > 8192) throw MaterialReasonException("请复制一条作品或主页链接")
        val matches = LINK_RE.findAll(rawText).toList()
        if (matches.isEmpty()) throw MaterialReasonException("没有找到链接，请先复制作品链接")
        if (matches.size > 1) throw MaterialReasonException("请一次粘贴一条链接")
        val cleaned = matches[0].value.replaceFirst(Regex("[.,!)]+$"), "")
            .replaceFirst(Regex("(?i)^http:"), "https:")
        val parsed = try {
            URL(cleaned)
        } catch (_: MalformedURLException) {
            throw MaterialReasonException("链接格式不正确")
        }
        val detected = MaterialSite.entries.firstOrNull { MaterialSite.permitted(parsed, it.pageDomains) }
            ?: throw MaterialReasonException("仅支持抖音、快手、小红书和 Instagram")
        site = detected
        page = parsed
        workId = site.extractWorkId(page)
    }

    val isProfile: Boolean
        get() = workId.isEmpty() && site.isProfilePath(page.path ?: "")

    val workKey: String
        get() = if (workId.isEmpty()) "" else "${site.code}-$workId"

    fun resolve() {
        if (isProfile) return
        if (site == MaterialSite.DY && workId.isNotEmpty()) {
            val isNote = (page.path ?: "").matches(Regex(".*/(note|slides)/.*"))
            page = URL("https://www.iesdouyin.com/share/${if (isNote) "slides" else "video"}/$workId/")
        }
        val conn = open(page, video = false, allowed = site.pageDomains, portrait = false)
        val html = try {
            page = conn.url
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(32768)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > 6 * 1024 * 1024) throw MaterialReasonException("页面过大，未继续解析")
                    out.write(buf, 0, n)
                }
                MaterialDiagnostics.event("page.read", "${site.code} bytes=${out.size()}")
                out.toString(StandardCharsets.UTF_8.name())
            }
        } finally {
            conn.disconnect()
        }

        val path = page.path ?: ""
        if (path.startsWith("/404/") || path == "/404") {
            throw MaterialReasonException("作品页不可用（404），请重新复制完整分享链接")
        }
        if (path.matches(Regex("/(?:accounts/)?(?:login|signin)(?:/.*)?"))) {
            throw MaterialReasonException("请在平台账号中登录后重试")
        }
        val resolvedId = site.extractWorkId(page)
        if (workId.isNotEmpty() && workId != resolvedId) {
            throw MaterialReasonException("跳转后作品不一致，已停止")
        }
        workId = resolvedId
        if (workId.isEmpty()) {
            if (isProfile) return
            throw MaterialReasonException("未能确认作品，可能需要登录或链接已过期")
        }

        for (script in HtmlSnippet.scripts(html)) {
            val raw = script.data
            if (raw.length > 5_000_000) continue
            val begin = if (raw.startsWith("[")) 0 else raw.indexOf('{')
            if (begin < 0 || begin > 160) continue
            val prefix = raw.substring(0, begin)
            val interesting = prefix.isEmpty() ||
                prefix.contains("ROUTER_DATA") ||
                prefix.contains("INIT_STATE") ||
                prefix.contains("INITIAL_STATE") ||
                prefix.contains("APOLLO_STATE") ||
                prefix.contains("_sharedData")
            if (!interesting) continue
            try {
                val sanitized = raw.substring(begin).replace(Regex(":\\s*undefined\\s*([,}])"), ":null$1")
                val data = JSONTokener(sanitized).nextValue()
                scan(data, 0, null)
            } catch (_: JSONException) {
            }
            if (ready()) break
        }

        val canonicalRaw = HtmlSnippet.canonicalUrl(html)
        if (canonicalRaw.isNotEmpty()) {
            val canonUrl = runCatching { URL(page, canonicalRaw) }.getOrNull()
            if (canonUrl != null && (!MaterialSite.permitted(canonUrl, site.pageDomains) || workId != site.extractWorkId(canonUrl))) {
                throw MaterialReasonException("页面未确认同一作品，已停止")
            }
        }

        if (incompleteAlbum) throw MaterialReasonException("平台未提供完整图文，未入库")

        if (coverUrl.isEmpty() && canonicalRaw.isNotEmpty()) {
            val ogImage = HtmlSnippet.metaProperty(html, "og:image")
            if (ogImage.isNotEmpty()) considerImage(ogImage)
        }
        if (mediaUrl.isEmpty() && slides.isEmpty() && canonicalRaw.isNotEmpty() && site != MaterialSite.DY) {
            val ogVideo = HtmlSnippet.metaProperty(html, "og:video:secure_url", "og:video:url", "og:video")
            if (ogVideo.isNotEmpty()) considerVideo(ogVideo, 0, 0, 0, "meta")
        }

        if (slides.isNotEmpty() && mediaUrl.isNotEmpty() && site != MaterialSite.DY && !explicitAlbum) {
            slides.clear()
        }
        if (slides.isEmpty() && mediaUrl.isEmpty() && rejectedMarked) {
            throw MaterialReasonException("平台只返回带水印版本，未保存")
        }
        if (slides.isEmpty() && mediaUrl.isEmpty()) {
            throw MaterialReasonException("页面未提供可下载的图片或视频，请检查平台登录状态和链接")
        }
        if (title.isEmpty()) title = HtmlSnippet.title(html)
        if (title.isEmpty()) title = "${site.labelZh}作品"
        if (author.isEmpty()) author = "未识别博主"
    }

    fun candidates(): List<MediaCandidate> {
        if (site != MaterialSite.KS) {
            return if (mediaUrl.isNotEmpty()) listOf(MediaCandidate(mediaUrl, "primary", bestPixels, bestRate)) else emptyList()
        }
        val sorted = ksSources.values.sortedWith(
            compareByDescending<MediaCandidate> { it.pixels }.thenByDescending { it.bitrate },
        )
        val chosen = ArrayList(sorted.take(4))
        sorted.firstOrNull { it.kind == "direct" && it !in chosen }?.let { chosen.add(it) }
        return chosen
    }

    fun downloadVideo(file: File, candidate: MediaCandidate, onProgress: (Int) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val conn = open(URL(candidate.url), video = true, allowed = site.mediaDomains, portrait = false)
        var received = 0L
        var lastReport = 0L
        var lastPct = -1
        try {
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(file).use { output ->
                    val expected = conn.contentLengthLong
                    val fmt = sniffFormat(input)
                    val mime = mimeType(conn)
                    if (expected > MAX_WORK_BYTES) throw MaterialReasonException("原片超过 512 MiB")
                    if (fmt != "mp4" && fmt != "webm" && (fmt != "unknown" || mime.startsWith("text/") ||
                            mime.startsWith("image/") || mime.contains("json") || mime.contains("mpegurl"))) {
                        throw MaterialInvalidMediaException("平台未返回完整视频（$fmt）")
                    }
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        val free = file.parentFile?.usableSpace ?: 0L
                        if (received + n > MAX_WORK_BYTES || free < MIN_FREE_SPACE) {
                            throw MaterialReasonException("文件过大或存储空间不足")
                        }
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        received += n
                        val now = SystemClock.elapsedRealtime()
                        val pct = if (expected > 0) ((received * 100) / expected).toInt().coerceIn(0, 99) else -1
                        if (pct != lastPct && now - lastReport >= 200L) {
                            lastPct = pct
                            lastReport = now
                            onProgress(pct)
                        }
                    }
                    if (expected >= 0 && expected != received) {
                        throw MaterialInvalidMediaException("视频传输不完整")
                    }
                    output.fd.sync()
                }
            }
        } finally {
            conn.disconnect()
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun downloadSlide(slide: SlideCandidate, file: File, remainingBudget: Long): Long {
        val domains = if (slide.isVideo) site.mediaDomains else site.imageDomains
        val cap = if (slide.isVideo) remainingBudget else minOf(MAX_IMAGE_BYTES, remainingBudget)
        val conn = open(URL(slide.url), video = true, allowed = domains, portrait = false)
        var total = 0L
        try {
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(file).use { output ->
                    val expected = conn.contentLengthLong
                    if (expected > cap) throw MaterialReasonException("图片或图集过大")
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        val free = file.parentFile?.usableSpace ?: 0L
                        if (total > cap) throw MaterialReasonException("图片或图集过大")
                        if (free < MIN_FREE_SPACE) throw MaterialReasonException("手机存储空间不足")
                        output.write(buf, 0, n)
                    }
                    if (total == 0L || (expected >= 0 && total != expected)) {
                        throw MaterialInvalidMediaException("素材传输不完整")
                    }
                    output.fd.sync()
                }
            }
        } finally {
            conn.disconnect()
        }
        return total
    }

    fun downloadSmallImage(url: String, file: File, portrait: Boolean) {
        if (url.isBlank()) return
        val conn = open(URL(url), video = true, allowed = site.imageDomains, portrait = portrait)
        try {
            conn.inputStream.use { input ->
                FileOutputStream(file).use { output ->
                    val buf = ByteArray(16384)
                    var total = 0
                    val cap = (if (portrait) 2 else 12) * 1024 * 1024
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > cap) throw MaterialReasonException("图片过大")
                        output.write(buf, 0, n)
                    }
                    output.fd.sync()
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(start: URL, video: Boolean, allowed: List<String>, portrait: Boolean): HttpURLConnection {
        var current = start
        val maxHops = if (portrait) 1 else 6
        for (hop in 0..maxHops) {
            if (!MaterialSite.permitted(current, allowed)) {
                throw MaterialReasonException("平台返回了未支持的地址，未下载")
            }
            if (video && isWatermarked(current)) {
                throw MaterialReasonException("平台只返回带水印版本，未保存")
            }
            val conn = current.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            if (!video) PlatformSession.applyIfPermitted(site, current, conn)
            conn.connectTimeout = if (portrait) 2500 else 12000
            conn.readTimeout = if (portrait) 2500 else 18000
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/129.0.0.0 Mobile Safari/537.36",
            )
            if (video) conn.setRequestProperty("Referer", "https://${page.host}/")
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    if (!loc.isNullOrBlank()) {
                        current = URL(current, loc)
                        conn.disconnect()
                        continue
                    }
                }
                if (video && (code == 404 || code == 410)) {
                    throw MaterialInvalidMediaException("媒体地址已失效（$code）")
                }
                if (code != 200) {
                    throw MaterialReasonException("${if (video) "原片" else "作品页"}请求失败 HTTP $code")
                }
                return conn
            } catch (e: IOException) {
                conn.disconnect()
                throw e
            }
        }
        throw MaterialReasonException("链接跳转次数过多")
    }

    private fun ready(): Boolean = slides.isNotEmpty() || (mediaUrl.isNotEmpty() && !incompleteAlbum)

    private fun matchesWork(obj: JSONObject): Boolean {
        val key = when (site) {
            MaterialSite.DY -> firstNonBlank(obj, "aweme_id", "awemeId", "id")
            MaterialSite.KS -> firstNonBlank(obj, "photoId", "photo_id", "id")
            MaterialSite.XHS -> firstNonBlank(obj, "noteId", "note_id", "id")
            MaterialSite.IG -> firstNonBlank(obj, "shortcode", "code", "id")
        }
        if (workId == key) return true
        if (site == MaterialSite.KS && (page.path ?: "").startsWith("/fw/photo/") &&
            obj.optString("photoId").matches(Regex("[0-9]{10,24}")) &&
            (obj.has("mainMvUrls") || obj.has("photoType") || obj.has("ext_params"))) {
            val ref = obj.optString("share_info")
            if (ref.isNotEmpty() && ref.length <= 4096) {
                val ids = runCatching { Uri.parse("https://www.kuaishou.com/?$ref").getQueryParameters("photoId") }.getOrNull()
                if (ids != null && ids.size == 1 && ids[0] == workId) return true
            }
        }
        return false
    }

    private fun scan(node: Any?, depth: Int, parent: JSONObject?) {
        if (depth > 24 || ++visitedNodes > 40_000 || ready() || node == null) return
        when (node) {
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    if (ready()) break
                    scan(node.opt(i), depth + 1, null)
                }
            }
            is JSONObject -> {
                if (matchesWork(node)) {
                    extractWorkObject(node, parent)
                }
                val keys = node.keys()
                while (keys.hasNext() && !ready()) {
                    scan(node.opt(keys.next()), depth + 1, node)
                }
            }
        }
    }

    private fun extractWorkObject(o: JSONObject, parent: JSONObject?) {
        val who = o.optJSONObject("author") ?: o.optJSONObject("user") ?: o.optJSONObject("owner")
        val by = if (who == null) firstNonBlank(o, "userName", "authorName") else firstNonBlank(who, "nickname", "nickName", "username", "name")
        if (by.isNotEmpty()) author = by
        val desc = firstNonBlank(o, "desc", "title", "caption", "displayTitle")
        if (desc.isNotEmpty() && desc.length < 500) title = desc

        MaterialWorkTable.captureFacts(site, title, facts, o, who)
        if (o.optJSONObject("caption") != null) {
            val capDesc = facts.optString("description")
            if (capDesc.isNotEmpty()) title = capDesc
        }
        if (avatarUrl.isEmpty()) {
            val person = who ?: o
            val thumb = person.optJSONObject("avatar_thumb")?.optJSONArray("url_list")?.optString(0).orEmpty()
            val head = person.optJSONArray("headUrls")?.optJSONObject(0)?.optString("url").orEmpty()
            val candidate = thumb.ifEmpty { head }.ifEmpty {
                firstNonBlank(person, "profile_pic_url", "headUrl", "avatar", "avatarUrl")
            }
            if (candidate.startsWith("https://")) avatarUrl = candidate
        }

        parseAlbumSlides(o, parent)

        when (site) {
            MaterialSite.DY -> {
                val video = o.optJSONObject("video")
                if (video != null) {
                    parseVariants(video.optJSONArray("bit_rate"))
                    video.optJSONObject("cover")?.optJSONArray("url_list")?.optString(0)?.let(::considerImage)
                }
                video?.optJSONObject("play_addr")?.optJSONArray("url_list")?.let { urls ->
                    for (i in 0 until urls.length()) considerVideo(urls.optString(i), 0, 0, 0, "play_addr")
                }
            }
            MaterialSite.KS -> {
                o.optJSONArray("coverUrls")?.optJSONObject(0)?.optString("url")?.let(::considerImage)
                var manifest = o.optJSONObject("manifest")
                if (manifest == null && o.opt("manifest") is String) {
                    val text = o.optString("manifest")
                    if (text.length < 1_000_000) manifest = runCatching { JSONObject(text) }.getOrNull()
                }
                manifest?.optJSONArray("adaptationSet")?.let { sets ->
                    for (k in 0 until sets.length()) {
                        val set = sets.optJSONObject(k)
                        if (set != null && !isExcluded(set)) parseVariants(set.optJSONArray("representation"))
                    }
                }
                if (!isExcluded(o)) {
                    for (name in listOf("mainMvUrls", "photoUrl", "playUrl")) {
                        collectAddresses(o.opt(name), 0, 0, 0, "direct")
                    }
                }
            }
            MaterialSite.IG -> {
                considerImage(firstNonBlank(o, "display_url", "thumbnail_src"))
                parseVariants(o.optJSONArray("video_versions"))
                considerVideo(firstNonBlank(o, "video_url", "videoUrl"), 0, 0, 0, "ig")
            }
            MaterialSite.XHS -> {
                o.optJSONArray("imageList")?.optJSONObject(0)?.let { img ->
                    considerImage(firstNonBlank(img, "urlDefault", "url", "urlPre"))
                }
                val stream = o.optJSONObject("video")?.optJSONObject("media")?.optJSONObject("stream")
                if (stream != null) {
                    for (codec in listOf("h264", "h265", "av1")) {
                        parseVariants(stream.optJSONArray(codec))
                    }
                }
            }
        }
    }

    private fun parseAlbumSlides(o: JSONObject, parent: JSONObject?) {
        when (site) {
            MaterialSite.DY -> {
                val imgs = o.optJSONArray("images") ?: return
                if (imgs.length() == 0) return
                explicitAlbum = true
                for (i in 0 until minOf(imgs.length(), MAX_ALBUM_PAGES)) {
                    val item = imgs.optJSONObject(i) ?: continue
                    val u = item.optJSONArray("url_list")?.optString(0).orEmpty()
                    addImageSlide(u, item.optInt("width"), item.optInt("height"))
                }
            }
            MaterialSite.XHS -> {
                val noteType = o.optString("type")
                val hasVideo = o.optJSONObject("video")?.optJSONObject("media")?.optJSONObject("stream") != null
                if (noteType == "video" || hasVideo) return
                val imgs = o.optJSONArray("imageList") ?: return
                if (imgs.length() == 0) return
                explicitAlbum = true
                for (i in 0 until minOf(imgs.length(), MAX_ALBUM_PAGES)) {
                    val item = imgs.optJSONObject(i) ?: continue
                    val u = firstNonBlank(item, "urlDefault", "url", "urlPre")
                    addImageSlide(u, item.optInt("width"), item.optInt("height"))
                }
            }
            MaterialSite.KS -> {
                val atlas = o.optJSONObject("atlas") ?: parent?.optJSONObject("atlas")
                val list = atlas?.optJSONArray("list")
                if (list != null && list.length() > 0) {
                    explicitAlbum = true
                    val cdn = atlas.optJSONArray("cdnList")?.optJSONObject(0)?.optString("cdn").orEmpty()
                        .ifEmpty { atlas.optJSONArray("cdn")?.optString(0).orEmpty() }
                    for (i in 0 until minOf(list.length(), MAX_ALBUM_PAGES)) {
                        val rel = list.optString(i)
                        val full = if (rel.startsWith("http")) rel else if (cdn.isNotEmpty()) "https://$cdn$rel" else ""
                        addImageSlide(full, 0, 0)
                    }
                }
            }
            MaterialSite.IG -> {
                val carousel = o.optJSONArray("carousel_media")
                    ?: o.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
                if (carousel != null && carousel.length() > 0) {
                    explicitAlbum = true
                    for (i in 0 until minOf(carousel.length(), MAX_ALBUM_PAGES)) {
                        val entry = carousel.optJSONObject(i)?.let { it.optJSONObject("node") ?: it } ?: continue
                        val vUrl = entry.optJSONArray("video_versions")?.optJSONObject(0)?.optString("url").orEmpty()
                            .ifEmpty { firstNonBlank(entry, "video_url", "videoUrl") }
                        if (vUrl.isNotEmpty()) {
                            addVideoSlide(vUrl)
                        } else {
                            val iUrl = entry.optJSONObject("image_versions2")?.optJSONArray("candidates")
                                ?.optJSONObject(0)?.optString("url").orEmpty()
                                .ifEmpty { firstNonBlank(entry, "display_url", "thumbnail_src") }
                            addImageSlide(iUrl, 0, 0)
                        }
                    }
                }
            }
        }
    }

    private fun addImageSlide(raw: String, w: Int, h: Int) {
        if (raw.isBlank() || slides.size >= MAX_ALBUM_PAGES) return
        val normalized = raw.replaceFirst(Regex("^http:"), "https:")
        val url = runCatching { URL(normalized) }.getOrNull() ?: return
        if (!MaterialSite.permitted(url, site.imageDomains)) return
        if (slides.none { it.url == normalized }) {
            slides.add(SlideCandidate(normalized, isVideo = false, width = w, height = h))
            if (coverUrl.isEmpty()) coverUrl = normalized
        }
    }

    private fun addVideoSlide(raw: String) {
        if (raw.isBlank() || slides.size >= MAX_ALBUM_PAGES) return
        val normalized = raw.replaceFirst(Regex("^http:"), "https:")
        val url = runCatching { URL(normalized) }.getOrNull() ?: return
        if (!MaterialSite.permitted(url, site.mediaDomains) || isWatermarked(url)) return
        if (slides.none { it.url == normalized }) {
            slides.add(SlideCandidate(normalized, isVideo = true))
        }
    }

    private fun parseVariants(list: JSONArray?) {
        if (list == null) return
        for (i in 0 until list.length()) {
            val f = list.optJSONObject(i) ?: continue
            if (isExcluded(f)) continue
            val u = firstNonBlank(f, "url", "masterUrl", "master_url")
            val addr = f.optJSONObject("play_addr")
            val w = f.optInt("width", addr?.optInt("width") ?: 0)
            val h = f.optInt("height", addr?.optInt("height") ?: 0)
            val b = f.optInt("avgBitrate", f.optInt("videoBitrate", f.optInt("bit_rate", f.optInt("bitrate"))))
            addr?.optJSONArray("url_list")?.let { choices ->
                for (j in 0 until choices.length()) considerVideo(choices.optString(j), w, h, b, "variant")
            }
            considerVideo(u, w, h, b, "variant")
            if (site == MaterialSite.KS) {
                for (name in listOf("backupUrl", "backupUrls", "backup_url", "backup_urls")) {
                    collectAddresses(f.opt(name), w, h, b, "backup")
                }
            }
        }
    }

    private fun collectAddresses(value: Any?, w: Int, h: Int, b: Int, kind: String) {
        val arr = value as? JSONArray
        val count = if (arr == null) 1 else minOf(arr.length(), 96)
        for (i in 0 until count) {
            val entry = if (arr == null) value else arr.opt(i)
            when (entry) {
                is String -> considerVideo(entry, w, h, b, kind)
                is JSONObject -> if (!isExcluded(entry)) {
                    considerVideo(firstNonBlank(entry, "url", "masterUrl", "master_url"), w, h, b, kind)
                }
            }
        }
    }

    private fun considerVideo(raw: String, width: Int, height: Int, bitrate: Int, kind: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 16384) return
        val area = width.coerceAtLeast(0).toLong() * height.coerceAtLeast(0).toLong()
        val better = area > bestPixels || (area == bestPixels && bitrate > bestRate)
        if (!better && site != MaterialSite.KS) return
        val normalized = runCatching {
            var u = URL(trimmed.replaceFirst(Regex("^http:"), "https:"))
            if (!MaterialSite.permitted(u, site.mediaDomains)) return
            if (site == MaterialSite.DY && (u.path ?: "").matches(Regex(".*/playwm/?$"))) {
                val p = u.path.replaceFirst(Regex("/playwm(/?)$"), "/play$1")
                u = URL("https", u.host, u.port, p + (u.query?.let { "?$it" } ?: ""))
            }
            u
        }.getOrNull() ?: return
        if (isWatermarked(normalized)) {
            rejectedMarked = true
            return
        }
        val key = normalized.toString()
        if (site == MaterialSite.KS) {
            val old = ksSources[key]
            if (old == null && ksSources.size >= 96) return
            if (old == null || area > old.pixels || (area == old.pixels && bitrate > old.bitrate)) {
                ksSources[key] = MediaCandidate(key, kind, area, bitrate)
            }
        }
        if (better) {
            mediaUrl = key
            bestPixels = area
            bestRate = bitrate
        }
    }

    private fun considerImage(raw: String) {
        if (coverUrl.isNotEmpty() || raw.isBlank()) return
        val u = runCatching { URL(raw.replaceFirst(Regex("^http:"), "https:")) }.getOrNull() ?: return
        if (MaterialSite.permitted(u, site.imageDomains)) coverUrl = u.toString()
    }

    private fun isExcluded(item: JSONObject): Boolean {
        if (item.optBoolean("mute") || item.optBoolean("hidden")) return true
        for (k in listOf("watermark", "hasWatermark", "has_watermark")) {
            if (item.optBoolean(k) || item.optInt(k) == 1) {
                rejectedMarked = true
                return true
            }
        }
        return firstNonBlank(item, "mimeType", "contentType", "type").lowercase(Locale.ROOT).startsWith("audio")
    }

    companion object {
        const val MAX_WORK_BYTES = 512L * 1024 * 1024
        const val MAX_IMAGE_BYTES = 48L * 1024 * 1024
        const val MAX_ALBUM_PAGES = 100
        const val MIN_FREE_SPACE = 128L * 1024 * 1024

        private val LINK_RE = Regex("https?://[a-zA-Z0-9_~.:%/?&=+#@!$'()*,-]+", RegexOption.IGNORE_CASE)
        private val MARKED_RE = Regex("(?:^|&)(?:watermark|water_mark|is_watermark|with_watermark|wm)=(?:1|true)(?:&|$)", RegexOption.IGNORE_CASE)

        fun isWatermarked(url: URL): Boolean {
            val path = (url.path ?: "").lowercase(Locale.ROOT)
            if (path.contains("/playwm") || path.contains("/watermark/")) return true
            val query = url.query ?: return false
            return MARKED_RE.containsMatchIn(query)
        }

        fun firstNonBlank(obj: JSONObject, vararg names: String): String {
            for (k in names) {
                if (!obj.isNull(k)) {
                    val v = obj.optString(k).trim()
                    if (v.isNotEmpty() && v != "null") return v
                }
            }
            return ""
        }

        private fun mimeType(c: HttpURLConnection): String {
            val raw = c.getHeaderField("Content-Type") ?: return "absent"
            return raw.substringBefore(';').trim().lowercase(Locale.ROOT)
        }

        fun sniffFormat(input: BufferedInputStream): String {
            input.mark(64)
            val head = ByteArray(48)
            var n = 0
            while (n < head.size) {
                val c = input.read(head, n, head.size - n)
                if (c <= 0) break
                n += c
            }
            input.reset()
            if (n == 0) return "empty"
            val raw = String(head, 0, n, StandardCharsets.ISO_8859_1)
            if (n >= 8 && raw.startsWith("ftyp", 4)) return "mp4"
            if (n >= 8 && (raw.startsWith("moof", 4) || raw.startsWith("styp", 4))) return "segment"
            if (n >= 12 && raw.startsWith("RIFF") && raw.startsWith("WEBP", 8)) return "webp"
            if (raw.startsWith("GIF8")) return "gif"
            if (n >= 4 && raw.startsWith("PNG", 1)) return "png"
            if (n >= 2 && (head[0].toInt() and 0xFF) == 0xFF && (head[1].toInt() and 0xFF) == 0xD8) return "jpeg"
            if (raw.startsWith("\u001aE\u00df\u00a3")) return "webm"
            val t = raw.trim()
            if (t.startsWith("<")) return "markup"
            if (t.startsWith("{") || t.startsWith("[")) return "json"
            if (t.startsWith("#EXTM3U")) return "playlist"
            return "unknown"
        }
    }
}

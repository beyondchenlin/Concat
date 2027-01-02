// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure Kotlin 4-platform share-link & public page parser (Douyin, Kuaishou, Xiaohongshu, Instagram).
 * Enforces HTTPS domain allowlists on every redirect, excludes watermarked variants, supports
 * videos, single images, albums and mixed carousels, and extracts the WorkTable snapshot.
 */
class MaterialSourceParser internal constructor(
    rawText: String,
    private val connect: (URL) -> HttpURLConnection,
    private val signedIn: (MaterialSite) -> Boolean,
) {
    constructor(rawText: String) : this(rawText, { it.openConnection() as HttpURLConnection }, PlatformSession::hasSession)

    internal var options = DownloadOptions()
    val site: MaterialSite
    var page: URL
        private set
    var workId: String
        private set
    // Keep the public short path so a retry can obtain fresh share parameters for the same note.
    internal var xhsShare: String? = null
        private set
    private var signedEntry: String? = null
    val facts: JSONObject by lazy { JSONObject() }

    var author: String = ""
        private set
    var title: String = ""
        private set
    var coverUrl: String = ""
        private set
    var avatarUrl: String = ""
        private set

    private var album: MaterialAlbum
    internal val slides get() = album.pages
    private val routes: MaterialVideoRoutes
    private var detailTried = false
    private var detailHost: String? = null
    private var optionalDetail = false
    private var rejectedMarked: Boolean = false
    private var visitedNodes: Int = 0
    private var instagramErrorPage = false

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
        checkIdentity(page)
        rememberEntry(page)
        if (site == MaterialSite.XHS && workId.isEmpty()) xhsShare = publicDownloadLink().ifEmpty { null }
        routes = MaterialVideoRoutes(site)
        album = MaterialAlbum(site)
    }

    val isProfile: Boolean
        get() = workId.isEmpty() && site.isProfilePath(page.path ?: "")

    val workKey: String
        get() = if (workId.isEmpty()) "" else "${site.code}-$workId"

    internal fun restoreXhsShare(link: String) {
        require(site == MaterialSite.XHS && workId.isNotEmpty() && MaterialSourceParser(link).xhsShare == link)
        xhsShare = link
    }

    // Only keep access parameters in this request, never in the queue or exported work.
    private fun rememberEntry(url: URL) {
        if (site != MaterialSite.XHS || workId.isBlank() || site.extractWorkId(url) != workId ||
            !site.workRegex.matches(url.path) || url.parameters("xsec_token").singleOrNull().isNullOrBlank()) return
        val query = url.query.split('&').filter { it.substringBefore('=') in setOf("xsec_token", "xsec_source") }
        if (query.isNotEmpty()) signedEntry = "https://${url.host}${url.path}?" + query.joinToString("&")
    }

    internal val fallbackLink: String
        get() = xhsShare ?: signedEntry ?: publicDownloadLink().ifBlank { page.toString() }

    internal val browserLink: String?
        get() = if (workId.isBlank() || slides.isNotEmpty() || album.incomplete || page.path.contains("/note/") ||
            page.path.contains("/slides/")) null else signedEntry ?: publicDownloadLink()

    internal fun sameVideoPage(raw: String?): Boolean {
        if (raw.isNullOrBlank() || browserLink == null) return false
        return runCatching {
            val url = URL(raw)
            checkIdentity(url)
            val sameHost = page.host.equals(url.host, true) ||
                (site == MaterialSite.KS && page.host.endsWith("chenzhongtech.com", true) &&
                    url.host.equals("www.kuaishou.com", true))
            MaterialSite.permitted(url, site.pageDomains) && sameHost &&
                site.workRegex.matches(url.path) && site.extractWorkId(url) == workId &&
                !url.path.contains("/note/") && !url.path.contains("/slides/")
        }.getOrDefault(false)
    }

    internal fun confirmedVideo(data: JSONObject): String? {
        if (!sameVideoPage(data.optString("page"))) return null
        val canonical = data.optString("canonical")
        if (canonical.isNotBlank() && !sameVideoPage(canonical)) return null
        val owner = data.optString("owner")
        val source = data.optString("source")
        if (owner.isNotBlank()) {
            if (owner != workId) return null
        } else if (canonical.isBlank() || data.optString("declared") != source) return null
        return source.takeIf { validPlayerSource(it) }
    }

    private fun validPlayerSource(raw: String) = raw.length in 1..16000 && runCatching {
        val url = URL(raw)
        MaterialSite.permitted(url, site.mediaDomains) && !isWatermarked(url)
    }.getOrDefault(false)

    internal fun selectPlayer(source: String, item: MaterialItem?) {
        if (!sameVideoPage(page.toString()) || !validPlayerSource(source) || routes.hasVideo ||
            (item != null && (item.key != workKey || item.isAlbum || item.downloaded)))
            throw MaterialReasonException("作品已变化，请重新打开")
        title = item?.title ?: "${site.labelZh}作品"
        author = item?.author ?: "未识别博主"
        detailTried = true
        routes.add(MaterialVideoRoutes.Candidate(source, "player", 0, 0, 0, 0, page.host))
    }

    private fun checkIdentity(url: URL) {
        val target = site.extractWorkId(url)
        if (site == MaterialSite.KS && url.path.startsWith("/fw/long-video/") &&
            url.parameters("photoId").any { it != target })
            throw MaterialReasonException("作品编号冲突，已停止")
        if (site == MaterialSite.DY && url.parameters("modal_id").any { it.isEmpty() || it != target })
            throw MaterialReasonException("作品编号冲突，已停止")
        if ((workId.isNotEmpty() && target.isNotEmpty() && target != workId) ||
            (detailHost != null && (!url.host.equals(detailHost, true) || target != workId)))
            throw MaterialReasonException("跳转后作品不一致，已停止")
    }

    internal fun resolveRepair(expected: String) {
        if (!expected.startsWith("KS-") || site != MaterialSite.KS || isProfile)
            throw MaterialReasonException("请使用同一条快手作品的分享链接")
        fun checkWork() {
            if (workKey != expected) throw MaterialReasonException("链接指向另一条作品，已保留原任务")
        }
        if (workKey.isNotEmpty()) checkWork()
        resolve(::checkWork)
        checkWork()
    }

    fun resolve(onIdentified: () -> Unit = {}) {
        if (isProfile) return
        // For a bound retry keep workId pinned through all redirects.
        if (workId.isNotEmpty()) xhsShare?.let { page = URL(it) }
        if (site == MaterialSite.DY && workId.isNotEmpty()) {
            val isNote = (page.path ?: "").matches(Regex(".*/(note|slides)/.*"))
            page = URL("https://www.iesdouyin.com/share/${if (isNote) "slides" else "video"}/$workId/")
        }
        readPage(onIdentified)
        if (isProfile || slides.isNotEmpty()) return
        if (!routes.hasVideo && rejectedMarked) throw MaterialReasonException("平台只返回带水印版本，未保存")
        if (!routes.hasVideo || site == MaterialSite.DY) tryDetail(optional = routes.hasVideo)
        // Old exports kept only the desktop URL. Probe one public mobile entry after a
        // valid but empty desktop document. readPage enforces the original work ID.
        if (site == MaterialSite.KS && !routes.hasVideo && slides.isEmpty() &&
            page.path.startsWith("/short-video/") && workId.isNotEmpty()) {
            MaterialDiagnostics.event("ks.retry", "work=$workKey desktop_empty=true entry=fw/photo")
            page = URL("https://v.m.chenzhongtech.com/fw/photo/$workId")
            visitedNodes = 0
            readPage()
            if (!routes.hasVideo && slides.isEmpty() && rejectedMarked)
                throw MaterialReasonException("平台只返回带水印版本，未保存")
        }
        if (site == MaterialSite.IG && !routes.hasVideo && slides.isEmpty()) {
            if (rejectedMarked) throw MaterialReasonException("平台只返回带水印版本，未保存")
            instagramLookup()
        }
        if (slides.isEmpty() && !routes.hasVideo)
            throw MaterialReasonException("页面未提供可下载的图片或视频，请尝试浏览器识别")
    }

    // Public lookups only. A thumbnail or a matching embed alone is never a video.
    private fun instagramLookup() {
        val id = workId
        val post = "https://www.instagram.com/p/$id/"
        val encoded = java.net.URLEncoder.encode(post, "UTF-8")
        val embed = instagramJson("oembed", "https://i.instagram.com/api/v1/oembed/?url=$encoded")
        val media = embed?.optString("media_id").orEmpty()
        if (!media.matches(Regex("[0-9]{5,24}(?:_[0-9]{1,24})?"))) {
            val reason = if (instagramErrorPage) "Ins 返回作品错误页" else "Ins 未提供视频地址"
            throw MaterialReasonException("$reason，请打开浏览器识别并确认作品能播放")
        }
        val detail = instagramJson("media", "https://i.instagram.com/api/v1/media/$media/info/")
        val items = detail?.optJSONArray("items")
        val item = items?.takeIf { it.length() == 1 }?.optJSONObject(0)
        if (item != null) {
            val code = firstNonBlank(item, "shortcode", "code")
            val pk = firstNonBlank(item, "pk", "id").substringBefore('_')
            if (code != id || (pk.isNotBlank() && pk != media.substringBefore('_'))) {
                throw MaterialReasonException("Ins 返回的作品编号不一致，已停止")
            }
            if (!isExcluded(item)) extractWorkObject(item, null)
            if (album.incomplete) throw MaterialReasonException("平台未提供完整图集，未入库")
            if (rejectedMarked && !routes.hasVideo) throw MaterialReasonException("平台只返回带水印版本，未保存")
        }
        MaterialDiagnostics.event("ig.result", "work=$workKey videos=${candidates().size} slides=${slides.size}")
        if (!routes.hasVideo && slides.isEmpty())
            throw MaterialReasonException("Ins 已找到作品，未提供视频地址。请用浏览器识别，按页面提示登录并播放")
    }

    private fun instagramJson(stage: String, address: String): JSONObject? {
        val conn = open(URL(address), video = false, allowed = listOf("i.instagram.com"),
            portrait = false, lookup = true)
        val body = try { readBody(conn) } finally { conn.disconnect() }
        val obj = try { JSONObject(body) } catch (_: JSONException) {
            checkAccess(body)
            MaterialDiagnostics.event("ig.$stage", "work=$workKey response=non-json")
            return null
        }
        val message = obj.optString("message")
        val gated = obj.optBoolean("require_login") || obj.has("challenge") ||
            message in listOf("login_required", "challenge_required", "checkpoint_required")
        val limited = message.contains("please wait", true) || message.contains("too many requests", true)
        MaterialDiagnostics.event("ig.$stage", "work=$workKey gated=$gated limited=$limited " +
            "mediaId=${obj.has("media_id")} items=${obj.optJSONArray("items")?.length() ?: 0}")
        if (limited) throw MaterialReasonException("Ins 要求稍后重试", pauseSite = true)
        if (gated) throw MaterialReasonException("Ins 要求登录或验证，请在平台账号中确认", pauseSite = true)
        return obj
    }

    /** The canonical page may add renditions, but must never change the work or erase a usable route. */
    private fun tryDetail(optional: Boolean): Boolean {
        if (detailTried || workId.isEmpty() || slides.isNotEmpty() || !signedIn(site)) return false
        val note = site == MaterialSite.DY && page.path.matches(Regex(".*/(note|slides)/.*"))
        if (note && optional) return false
        val target = URL(site.canonicalWorkUrl(workId, note))
        if (target.host.equals(page.host, true) && target.path.trimEnd('/') == page.path.trimEnd('/')) return false
        detailTried = true
        val extra = MaterialSourceParser(target.toString(), connect, signedIn)
        if (extra.workKey != workKey || !target.host.equals(URL(site.loginOrigin).host, true)) return false
        extra.detailHost = target.host
        extra.optionalDetail = optional
        try {
            extra.readPage()
        } catch (e: IOException) {
            if (!optional || e is MaterialReasonException) throw e
            MaterialDiagnostics.event("media.detail", "optional unavailable")
            return false
        }
        if (extra.workKey != workKey || (optional && extra.slides.isNotEmpty()))
            throw MaterialReasonException("详情页作品信息不一致，已停止")
        if (!routes.hasVideo) {
            album = extra.album
            if (extra.title.isNotBlank()) title = extra.title
            if (extra.author.isNotBlank()) author = extra.author
            extra.facts.keys().forEach { key -> facts.put(key, extra.facts.opt(key)) }
        }
        if (coverUrl.isBlank()) coverUrl = extra.coverUrl
        if (avatarUrl.isBlank()) avatarUrl = extra.avatarUrl
        routes.merge(extra.routes)
        return extra.routes.hasVideo || extra.slides.isNotEmpty()
    }

    private fun readBody(conn: HttpURLConnection): String =
        conn.inputStream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(32768)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > 6 * 1024 * 1024) {
                    if (optionalDetail) {
                        checkAccess(out.toString("UTF-8"))
                        throw IOException("Optional detail too large")
                    }
                    throw MaterialReasonException("页面过大，未继续解析")
                }
                out.write(buf, 0, n)
            }
            MaterialDiagnostics.event("page.read", "${site.code} bytes=${out.size()}")
            out.toString(StandardCharsets.UTF_8.name())
        }

    private fun readPage(onIdentified: () -> Unit = {}) {
        val conn = open(page, video = false, allowed = site.pageDomains, portrait = false)
        page = conn.url
        val html = try { readBody(conn) } finally { conn.disconnect() }

        checkHardAccess(html)
        val path = page.path ?: ""
        if (path.startsWith("/404/") || path == "/404") {
            throw MaterialReasonException("作品页不可用（404），请重新复制完整分享链接")
        }
        if (path.matches(Regex("/(?:accounts/)?(?:login|signin)(?:/.*)?"))) {
            throw MaterialReasonException("请在平台账号中登录后重试", pauseSite = true)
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

        onIdentified()
        val scripts = HtmlSnippet.scripts(html)
        if (site == MaterialSite.IG) {
            instagramErrorPage = html.contains("\"pageID\":\"httpErrorPage\"") ||
                html.contains("\"canonicalRouteName\":\"comet.igweb.PolarisErrorRoute\"")
            extractInstagramPolarisScripts(scripts)
        }
        if (!ready()) {
            for (script in scripts) {
                if (script.data.length > 5_000_000) continue
                val raw = if (site == MaterialSite.DY && script.id == "RENDER_DATA" && script.data.startsWith("%")) {
                    try { URLDecoder.decode(script.data.replace("+", "%2B"), "UTF-8") }
                    catch (_: IllegalArgumentException) { continue }
                } else script.data
                val begin = if (raw.startsWith("[")) 0 else raw.indexOf('{')
                if (begin < 0 || begin > 160) continue
                val prefix = raw.substring(0, begin)
                val interesting = prefix.isEmpty() ||
                    prefix.contains("ROUTER_DATA") ||
                    prefix.contains("INIT_STATE") ||
                    prefix.contains("INITIAL_STATE") ||
                    (site == MaterialSite.XHS && prefix.contains("__SETUP_SERVER_STATE__")) ||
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
        }

        val canonicalRaw = HtmlSnippet.canonicalUrl(html)
        MaterialDiagnostics.event("page.parse", "work=$workKey scripts=${scripts.size} visited=$visitedNodes " +
            "canonical=${canonicalRaw.isNotEmpty()} videos=${candidates().size} slides=${slides.size} " +
            "errorPage=$instagramErrorPage signedIn=${signedIn(site)}")
        if (canonicalRaw.isNotEmpty()) {
            val canonUrl = runCatching { URL(page, canonicalRaw) }.getOrNull()
            if (canonUrl == null || !MaterialSite.permitted(canonUrl, site.pageDomains) || workId != site.extractWorkId(canonUrl)) {
                throw MaterialReasonException("页面未确认同一作品，已停止")
            }
            checkIdentity(canonUrl)
        }

        if (album.incomplete) throw MaterialReasonException("平台未提供完整图集，未入库")
        if (site == MaterialSite.IG && !routes.hasVideo && slides.isEmpty() && canonicalRaw.isNotEmpty() &&
            page.path.contains("/p/")) {
            for (script in scripts.filter { it.type == "application/ld+json" }) {
                try { album.linkedImage(JSONObject(script.data), workId) } catch (_: JSONException) { continue }
                if (slides.isNotEmpty()) break
            }
        }
        if (coverUrl.isEmpty() && canonicalRaw.isNotEmpty()) {
            val ogImage = HtmlSnippet.metaProperty(html, "og:image")
            if (ogImage.isNotEmpty()) considerImage(ogImage)
        }
        if (!routes.hasVideo && slides.isEmpty() && canonicalRaw.isNotEmpty() && site != MaterialSite.DY && !rejectedMarked) {
            val ogVideo = HtmlSnippet.metaProperty(html, "og:video:secure_url", "og:video:url", "og:video")
            if (ogVideo.isNotEmpty()) considerVideo(ogVideo, 0, 0, 0, "meta")
        }
        if (!routes.hasVideo && slides.isEmpty()) checkSoftAccess(html)

        if (coverUrl.isEmpty()) coverUrl = slides.firstOrNull { !it.isVideo }?.url.orEmpty()
        if (title.isEmpty()) title = HtmlSnippet.title(html)
        if (title.isEmpty()) title = "${site.labelZh}作品"
        if (author.isEmpty()) author = "未识别博主"
    }

    internal fun candidates() = routes.ranked(options.standard)

    /** Only rendition failures permit another attempt. Storage errors and access refusals propagate. */
    internal fun downloadVerified(
        file: File,
        status: (attempt: Int, total: Int, percent: Int) -> Unit,
        verify: (File) -> Unit,
    ): String {
        val tried = hashSetOf<String>()
        var last = "未找到可用视频源"
        do {
            val pending = candidates().filterNot { it.url in tried }
            val total = tried.size + pending.size
            for (candidate in pending) {
                if (!tried.add(candidate.url)) continue
                val attempt = tried.size
                MaterialDiagnostics.event("download.attempt", site.code + " $attempt/$total source=" +
                    candidate.kind + " declared=" + candidate.width + "x" + candidate.height +
                    " requested=" + candidate.requested + " hint=" + candidate.hint + " rate=" + candidate.bitrate)
                var verified = false
                try {
                    status(attempt, total, -1)
                    val sha = downloadVideo(file, candidate) { status(attempt, total, it) }
                    verify(file)
                    verified = true
                    return sha
                } catch (e: MaterialInvalidMediaException) {
                    last = e.message ?: last
                    MaterialDiagnostics.failure("download.candidate", e)
                } catch (e: java.net.UnknownHostException) {
                    // The synthesized XHS origin is optional. The page may declare another CDN.
                    if (candidate.kind != "xhs_origin" || attempt == total) throw e
                    last = "原片域名不可用"
                } catch (e: SocketTimeoutException) {
                    if (site != MaterialSite.DY && attempt == total) throw e
                    last = "视频线路超时"
                } finally {
                    if (!verified) file.delete()
                }
            }
        } while (tryDetail(optional = true))
        throw MaterialReasonException(last + "，已尝试 " + tried.size + " 个地址，未入库")
    }

    private fun sizeLimit(): Nothing {
        if (site == MaterialSite.DY || candidates().size > 1) throw MaterialInvalidMediaException("当前视频版本超过 512 MiB")
        throw MaterialReasonException("原片超过 512 MiB")
    }

    private fun downloadVideo(file: File, candidate: MaterialVideoRoutes.Candidate, onProgress: (Int) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val conn = open(URL(candidate.url), video = true, allowed = site.mediaDomains, portrait = false,
            original = true, referer = candidate.referer, synthesized = candidate.kind == "xhs_origin")
        var received = 0L
        var lastReport = 0L
        var lastPct = -1
        try {
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(file).use { output ->
                    val expected = conn.contentLengthLong
                    val fmt = mediaRead { sniffFormat(input) }
                    val mime = mimeType(conn)
                    if (expected > MAX_WORK_BYTES) sizeLimit()
                    if (fmt == "markup" || fmt == "json" || (fmt == "unknown" &&
                            (mime.startsWith("text/") || mime.contains("json")))) {
                        checkAccess(input.bufferedReader().readChunk())
                    }
                    if (fmt != "mp4" && fmt != "webm" && (fmt != "unknown" || mime.startsWith("text/") ||
                            mime.startsWith("image/") || mime.contains("json") || mime.contains("mpegurl"))) {
                        throw MaterialInvalidMediaException("平台未返回完整视频（$fmt）")
                    }
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = mediaRead { input.read(buf) }
                        if (n < 0) break
                        val free = file.parentFile?.usableSpace ?: 0L
                        if (received + n > MAX_WORK_BYTES) sizeLimit()
                        if (free < MIN_FREE_SPACE) throw MaterialReasonException("手机存储空间不足", pauseBatch = true)
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        received += n
                        val now = System.nanoTime() / 1_000_000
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

    // Some HTTP clients throw before returning -1 on a truncated body. Scope the
    // conversion to reads so disk failures never cause another network attempt.
    private inline fun <T> mediaRead(block: () -> T): T = try {
        block()
    } catch (_: EOFException) {
        throw MaterialInvalidMediaException("素材传输不完整")
    } catch (_: ProtocolException) {
        throw MaterialInvalidMediaException("素材响应不完整")
    }

    internal fun downloadSlide(slide: MaterialAlbum.Page, file: File, remainingBudget: Long, verify: (File) -> Unit): Long {
        for (url in slide.mirrors) {
            try {
                val size = downloadPage(url, slide.isVideo, file, remainingBudget)
                verify(file)
                return size
            } catch (bad: MaterialInvalidMediaException) {
                file.delete()
                MaterialDiagnostics.failure("album.mirror", bad)
            } catch (timeout: SocketTimeoutException) {
                file.delete()
                if (url == slide.mirrors.last()) throw timeout
            }
        }
        throw MaterialInvalidMediaException("图集页面不可用或无法解码")
    }

    private fun downloadPage(url: String, movie: Boolean, file: File, remainingBudget: Long): Long {
        val domains = if (movie) site.mediaDomains else site.imageDomains
        val cap = if (movie) remainingBudget else minOf(MAX_IMAGE_BYTES, remainingBudget)
        val conn = open(URL(url), video = true, allowed = domains, portrait = false)
        var total = 0L
        try {
            BufferedInputStream(conn.inputStream).use { input ->
                if (mediaRead { sniffFormat(input) } in setOf("markup", "json")) {
                    checkAccess(input.bufferedReader().readChunk())
                    throw MaterialInvalidMediaException("平台未返回原片")
                }
                FileOutputStream(file).use { output ->
                    val expected = conn.contentLengthLong
                    if (expected > cap) throw MaterialReasonException("图片或图集过大")
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = mediaRead { input.read(buf) }
                        if (n < 0) break
                        total += n
                        val free = file.parentFile?.usableSpace ?: 0L
                        if (total > cap) throw MaterialReasonException("图片或图集过大")
                        if (free < MIN_FREE_SPACE) throw MaterialReasonException("手机存储空间不足", pauseBatch = true)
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

    private fun java.io.Reader.readChunk(): String {
        val sample = CharArray(32768)
        var n = 0
        while (n < sample.size) {
            val count = read(sample, n, sample.size - n)
            if (count <= 0) break
            n += count
        }
        return String(sample, 0, n)
    }

    private fun checkHardAccess(html: String) {
        val title = HtmlSnippet.title(html)
        if (GATE.containsMatchIn(title) || LOGIN_TITLE.matches(title) || LOGIN_FORM.containsMatchIn(html))
            throw MaterialReasonException("平台要求登录或验证，请在平台账号中确认", pauseSite = true)
    }

    private fun checkSoftAccess(html: String) {
        val visible = html.replace(SCRIPT_STYLE, " ").replace(TAG, " ").replace(SPACES, " ").trim()
        if (visible.length <= 1200 && GATE.containsMatchIn(visible))
            throw MaterialReasonException("平台要求登录或验证，请在平台账号中确认", pauseSite = true)
    }

    private fun checkAccess(html: String) {
        checkHardAccess(html)
        checkSoftAccess(html)
    }

    private fun open(start: URL, video: Boolean, allowed: List<String>, portrait: Boolean,
                     original: Boolean = false, referer: String = page.host, lookup: Boolean = false,
                     synthesized: Boolean = false): HttpURLConnection {
        var current = start
        var finalEdge = false
        val maxHops = if (portrait) 1 else 6
        for (hop in 0..maxHops) {
            if (!finalEdge && !MaterialSite.permitted(current, allowed)) {
                if (original && hop > 0) throw MaterialInvalidMediaException("视频跳转到未支持的地址")
                throw MaterialReasonException("平台返回了未支持的地址，未下载")
            }
            if (!video) {
                checkIdentity(current)
                if (LOGIN_PATH.matches(current.path)) throw MaterialReasonException("请在平台账号中登录后重试", pauseSite = true)
                if (workId.isEmpty()) workId = site.extractWorkId(current)
                rememberEntry(current)
            }
            if (video && isWatermarked(current)) {
                throw MaterialReasonException("平台只返回带水印版本，未保存")
            }
            val conn = connect(current)
            conn.instanceFollowRedirects = false
            val sendLookupSession = lookup && site == MaterialSite.IG && signedIn(site) && current.path.contains("/media/")
            if ((!video && !lookup) || sendLookupSession) PlatformSession.applyIfPermitted(site, current, conn)
            if (lookup) {
                conn.setRequestProperty("Accept", "application/json")
                if (sendLookupSession) conn.setRequestProperty("X-IG-App-ID", "936619743392459")
            }
            conn.connectTimeout = if (portrait) 2500 else 12000
            conn.readTimeout = if (portrait) 2500 else 18000
            conn.setRequestProperty("Accept-Encoding", "identity")
            val useDesktop = (!lookup || sendLookupSession) && !isMobileShareHost(current)
            if (!video && (site == MaterialSite.XHS || site == MaterialSite.KS)) {
                MaterialDiagnostics.event("page.route", "${site.code} host=${current.host} desktop=$useDesktop " +
                    "profile=${site.isProfilePath(current.path)} work=${site.extractWorkId(current).isNotEmpty()}")
            }
            conn.setRequestProperty("User-Agent", if (useDesktop) PlatformSession.desktopUserAgent() else PlatformSession.MOBILE_UA)
            if (sendLookupSession) {
                conn.setRequestProperty("Referer", "https://www.instagram.com/")
            } else if (!video && !lookup && useDesktop) {
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.8,zh-CN;q=0.6")
                conn.setRequestProperty("Sec-Fetch-Mode", "navigate")
            }
            if (video) conn.setRequestProperty("Referer", "https://$referer/")
            val stage = when {
                lookup && current.path.contains("/oembed/") -> "oembed"
                lookup -> "media"
                original -> "original"
                video -> "asset"
                else -> "page"
            }
            val started = System.nanoTime()
            val context = "${site.code} stage=$stage host=${current.host} redirect=$hop"
            MaterialDiagnostics.event("http.start", context)
            try {
                val code = conn.responseCode
                MaterialDiagnostics.event("http", "$context status=$code elapsed_ms=${(System.nanoTime()-started)/1000000} edge=$finalEdge")
                if (code == 429) throw MaterialReasonException("平台限流（HTTP 429），请稍后重试", pauseSite = true)
                if (lookup && (code == 401 || code == 403 || code in 300..399))
                    throw MaterialReasonException("Ins 未允许查看作品（HTTP $code），请在浏览器识别中确认登录", pauseSite = true)
                if (conn.getHeaderField("Retry-After") != null && code != 200)
                    throw MaterialReasonException("平台要求稍后重试（HTTP $code）", pauseSite = true)
                if (code in 300..399) {
                    if (finalEdge) throw MaterialInvalidMediaException("视频分发地址再次跳转")
                    val loc = conn.getHeaderField("Location")
                    if (!loc.isNullOrBlank()) {
                        val next = URL(current, loc)
                        finalEdge = site == MaterialSite.DY && original &&
                            MaterialVideoRoutes.delegatedVideo(current, code, next)
                        current = next
                        conn.disconnect()
                        continue
                    }
                }
                if (synthesized && (code == 401 || code == 403 || code == 404 || code == 410)) {
                    throw MaterialInvalidMediaException("无水印原片直链不可用（$code），尝试备选线路")
                }
                if (MaterialVideoRoutes.temporary(code) && (site == MaterialSite.DY && optionalDetail || video)) {
                    conn.errorStream?.bufferedReader()?.use { checkAccess(it.readChunk()) }
                    throw MaterialInvalidMediaException("媒体地址不可用（$code）")
                }
                if (code != 200) {
                    throw MaterialReasonException("${if (video) "原片" else "作品页"}请求失败 HTTP $code",
                        pauseSite = code == 401 || code == 403 || code == 429)
                }
                return conn
            } catch (e: IOException) {
                MaterialDiagnostics.event("http.error", "$context type=${e.javaClass.simpleName} elapsed_ms=${(System.nanoTime()-started)/1000000}")
                conn.disconnect()
                throw e
            }
        }
        throw MaterialReasonException("链接跳转次数过多")
    }

    private fun isMobileShareHost(url: URL): Boolean {
        val host = url.host.lowercase(Locale.ROOT)
        if (site == MaterialSite.XHS && (MaterialSite.permitted(url, listOf("xhslink.com", "xhslink.cn")) ||
                url.path.startsWith("/discovery/item/") || url.path.startsWith("/item/"))) return true
        // The desktop variant of the shared user page redirects to the live streaming shell.
        if (site == MaterialSite.KS && host == "c.kuaishou.com" && url.path.startsWith("/fw/user/")) return true
        return host == "v.douyin.com" || host == "v.kuaishou.com" ||
            host.endsWith("iesdouyin.com") || host.endsWith("chenzhongtech.com")
    }

    /**
     * Targeted extractor for Instagram's embedded Relay <script data-sjs> payloads
     * (`xig_polaris_media`, `xdt_api__v1__media__shortcode__web_info`, `xdt_shortcode_media`).
     * Visits every matching object across scripts and avoids the generic 40,000-node scan cap.
     */
    private fun extractInstagramPolarisScripts(scripts: List<HtmlSnippet.ScriptBlock>) {
        fun acceptItem(item: JSONObject?, parent: JSONObject?, tag: String): Boolean {
            if (item == null || !matchesWork(item) || isExcluded(item)) return false
            if (routes.hasVideo && !album.incomplete) collectRenditions(item)
            else extractWorkObject(item, parent)
            if (routes.hasVideo || slides.isNotEmpty()) {
                MaterialDiagnostics.event(tag, "work=$workKey videos=${candidates().size} slides=${slides.size}")
                return slides.isNotEmpty()
            }
            return false
        }
        for (script in scripts) {
            if (script.data.length > 5_000_000) continue
            val hasPolaris = script.data.contains("\"xig_polaris_media\"")
            val hasWebInfo = script.data.contains("\"xdt_api__v1__media__shortcode__web_info\"")
            val hasShortcode = script.data.contains("\"xdt_shortcode_media\"")
            if (!hasPolaris && !hasWebInfo && !hasShortcode) continue
            val parsed = try {
                JSONTokener(script.data).nextValue()
            } catch (_: JSONException) {
                continue
            }
            if (hasPolaris) {
                val matched = visitNamedObjects(parsed, "xig_polaris_media", 0) { polaris ->
                    acceptItem(polaris.optJSONObject("if_not_gated_logged_out") ?: polaris, polaris, "ig.polaris")
                }
                if (matched) return
            }
            if (hasWebInfo) {
                val matched = visitNamedObjects(parsed, "xdt_api__v1__media__shortcode__web_info", 0) { webInfo ->
                    val items = webInfo.optJSONArray("items") ?: return@visitNamedObjects false
                    for (i in 0 until items.length()) {
                        if (acceptItem(items.optJSONObject(i), webInfo, "ig.webinfo")) return@visitNamedObjects true
                    }
                    false
                }
                if (matched) return
            }
            if (hasShortcode) {
                val matched = visitNamedObjects(parsed, "xdt_shortcode_media", 0) { media ->
                    acceptItem(media, null, "ig.shortcode")
                }
                if (matched) return
            }
        }
    }

    private fun visitNamedObjects(node: Any?, targetKey: String, depth: Int, onFound: (JSONObject) -> Boolean): Boolean {
        if (node == null || depth > 32) return false
        when (node) {
            is JSONObject -> {
                node.optJSONObject(targetKey)?.let { if (onFound(it)) return true }
                val keys = node.keys()
                while (keys.hasNext()) {
                    if (visitNamedObjects(node.opt(keys.next()), targetKey, depth + 1, onFound)) return true
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    if (visitNamedObjects(node.opt(i), targetKey, depth + 1, onFound)) return true
                }
            }
        }
        return false
    }

    // Later scripts for the same work may contain the actual rendition ladder.
    private fun ready() = visitedNodes >= 40_000 || slides.isNotEmpty()

    private fun matchesWork(obj: JSONObject): Boolean {
        val key = when (site) {
            MaterialSite.LOCAL -> return false
            MaterialSite.DY -> firstNonBlank(obj, "aweme_id", "awemeId", "id")
            MaterialSite.KS -> firstNonBlank(obj, "photoId", "photo_id", "id")
            MaterialSite.XHS -> firstNonBlank(obj, "noteId", "note_id", "id")
            MaterialSite.IG -> firstNonBlank(obj, "shortcode", "code", "id")
        }
        if (workId == key) return true
        if (site == MaterialSite.KS && (page.path.startsWith("/fw/photo/") || page.path.startsWith("/fw/long-video/")) &&
            obj.optString("photoId").matches(Regex("[0-9]{10,24}")) &&
            (obj.has("mainMvUrls") || obj.has("photoType") || obj.has("ext_params"))) {
            val ref = obj.optString("share_info")
            if (ref.isNotEmpty() && ref.length <= 4096) {
                val ids = runCatching { URL("https://www.kuaishou.com/?$ref").parameters("photoId") }.getOrNull()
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
                if (matchesWork(node) && !isExcluded(node)) {
                    if (routes.hasVideo && !album.incomplete) collectRenditions(node)
                    else extractWorkObject(node, parent)
                }
                val keys = node.keys()
                while (keys.hasNext() && !ready()) {
                    scan(node.opt(keys.next()), depth + 1, node)
                }
            }
        }
    }

    private fun douyinVideo(video: JSONObject) {
        collectDouyinVideo(video, ::isExcluded) { raw, meta, kind ->
            considerVideo(raw, meta.width, meta.height, meta.rate, kind, meta.hint)
        }
        video.optJSONObject("cover")?.optJSONArray("url_list")?.optString(0)?.let(::considerImage)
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

        album.inspect(o, parent)
        collectRenditions(o)
    }

    private fun collectRenditions(o: JSONObject) {
        when (site) {
            MaterialSite.LOCAL -> return
            MaterialSite.DY -> o.optJSONObject("video")?.let(::douyinVideo)
            MaterialSite.KS -> {
                o.optJSONArray("coverUrls")?.optJSONObject(0)?.optString("url")?.let(::considerImage)
                considerImage(firstNonBlank(o, "coverUrl", "webpCoverUrl"))
                fun parseAdaptationSets(container: JSONObject?) {
                    container?.optJSONArray("adaptationSet")?.let { sets ->
                        for (k in 0 until sets.length()) {
                            val set = sets.optJSONObject(k)
                            if (set != null && !isExcluded(set)) parseVariants(set.optJSONArray("representation"))
                        }
                    }
                }
                var manifest = o.optJSONObject("manifest")
                if (manifest == null && o.opt("manifest") is String) {
                    val text = o.optString("manifest")
                    if (text.length < 1_000_000) manifest = runCatching { JSONObject(text) }.getOrNull()
                }
                parseAdaptationSets(manifest)
                val videoRes = o.optJSONObject("videoResource")?.optJSONObject("json")
                if (videoRes != null) {
                    parseAdaptationSets(videoRes.optJSONObject("h264"))
                    parseAdaptationSets(videoRes.optJSONObject("hevc"))
                }
                if (!isExcluded(o)) {
                    for (name in listOf("mainMvUrls", "photoUrl", "photoH265Url", "playUrl", "videoUrl")) {
                        collectAddresses(o.opt(name), 0, 0, 0, "direct")
                    }
                }
            }
            MaterialSite.IG -> {
                considerImage(firstNonBlank(o, "display_url", "thumbnail_src"))
                o.optJSONObject("image_versions2")?.optJSONArray("candidates")?.optJSONObject(0)
                    ?.optString("url")?.let(::considerImage)
                parseVariants(o.optJSONArray("video_versions"))
                considerVideo(firstNonBlank(o, "video_url", "videoUrl"), 0, 0, 0, "ig")
            }
            MaterialSite.XHS -> {
                o.optJSONArray("imageList")?.optJSONObject(0)?.let { img ->
                    considerImage(firstNonBlank(img, "urlDefault", "url", "urlPre"))
                }
                val videoObj = o.optJSONObject("video")
                val originKey = videoObj?.optJSONObject("consumer")?.let { firstNonBlank(it, "originVideoKey") }.orEmpty()
                if (originKey.isNotEmpty() && !originKey.contains("..") && !originKey.contains("://") &&
                    originKey.matches(Regex("[A-Za-z0-9_./-]{4,300}"))) {
                    considerVideo("https://sns-video-bd.xhscdn.com/${originKey.trimStart('/')}", 0, 0, 0, "xhs_origin", hint = 1080)
                }
                val stream = videoObj?.optJSONObject("media")?.optJSONObject("stream")
                if (stream != null) {
                    for (codec in listOf("h264", "h265", "av1")) {
                        parseVariants(stream.optJSONArray(codec))
                    }
                }
            }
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
            if (site == MaterialSite.KS || site == MaterialSite.XHS) {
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

    private fun considerVideo(raw: String, width: Int, height: Int, bitrate: Int, kind: String, hint: Int = 0) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 16384) return
        val normalized = runCatching {
            var u = URL(trimmed.replaceFirst(Regex("^http:"), "https:"))
            if (!MaterialSite.permitted(u, site.mediaDomains)) return
            if (site == MaterialSite.DY && (u.path ?: "").matches(Regex(".*/playwm/?$"))) {
                val p = u.path.replaceFirst(Regex("/playwm(/?)$"), "/play$1")
                u = URL("https", u.host, u.port, p + (u.query?.let { "?$it" } ?: ""))
            }
            u
        }.getOrNull() ?: return
        // Long-video manifests often list multiple HLS playlists ahead of the complete MP4.
        if (site == MaterialSite.KS && normalized.path.endsWith(".m3u8", ignoreCase = true)) {
            MaterialDiagnostics.event("download.skip", "KS source=$kind reason=playlist")
            return
        }
        if (isWatermarked(normalized)) {
            rejectedMarked = true
            return
        }
        routes.add(MaterialVideoRoutes.Candidate(normalized.toString(), kind, width.coerceAtLeast(0),
            height.coerceAtLeast(0), bitrate.coerceAtLeast(0), hint, page.host))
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
        private val SCRIPT_STYLE = Regex("""(?is)<(script|style)\b[^>]*>.*?</\1\s*>""")
        private val TAG = Regex("""<[^>]*>""")
        private val SPACES = Regex("""\s+""")
        private val GATE = Regex("(?i)请完成验证|安全验证|人机验证|访问受限|访问过于频繁|操作频繁|请先登录|登录后才能|验证后继续|请输入验证码|captcha|challenge_required|login_required|too many requests|sign in to continue|log in to continue")
        private val LOGIN_TITLE = Regex("""(?i)(登录|log ?in|sign ?in)(\s*[-|·].*)?""")
        private val LOGIN_FORM = Regex("""(?i)<iframe\b[^>]*src=[^>]*captcha|<input\b[^>]*type\s*=\s*["']?password\b""")
        private val LOGIN_PATH = Regex("""(?i)/(accounts/)?(login|signin|challenge|captcha)(/.*)?""")
        const val MAX_WORK_BYTES = 512L * 1024 * 1024
        const val MAX_IMAGE_BYTES = 48L * 1024 * 1024
        const val MAX_ALBUM_PAGES = 100
        const val MIN_FREE_SPACE = 128L * 1024 * 1024

        internal val LINK_RE = Regex("https?://[a-zA-Z0-9_~.:%/?&=+#@!$'()*,-]+", RegexOption.IGNORE_CASE)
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

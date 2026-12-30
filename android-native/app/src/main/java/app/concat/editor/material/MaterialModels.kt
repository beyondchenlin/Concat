// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.content.Context
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

/** Supported short-video & image platforms with strict HTTPS domain allowlists. */
enum class MaterialSite(
    val code: String,
    val labelZh: String,
    val labelEn: String,
    val pageDomains: List<String>,
    val mediaDomains: List<String>,
    val imageDomains: List<String>,
    val workRegex: Regex,
    val profileRegex: Regex,
    val loginOrigin: String,
    val loginDomains: List<String>,
    val defaultDesktopWeb: Boolean,
) {
    DY(
        code = "DY",
        labelZh = "抖音",
        labelEn = "Douyin",
        pageDomains = listOf("douyin.com", "iesdouyin.com"),
        mediaDomains = listOf("douyinvod.com", "zjcdn.com", "bytevcloudcdn.com", "amemv.com", "aweme.snssdk.com", "douyin.com"),
        imageDomains = listOf("douyinpic.com", "douyinstatic.com", "byteimg.com"),
        workRegex = Regex("^/(?:share/)?(?:video|note|slides)/(\\d{10,24})/?$"),
        profileRegex = Regex("^/(?:share/)?user/[^/]+/?$"),
        loginOrigin = "https://www.douyin.com/",
        loginDomains = listOf("douyin.com"),
        defaultDesktopWeb = true,
    ),
    KS(
        code = "KS",
        labelZh = "快手",
        labelEn = "Kuaishou",
        pageDomains = listOf("kuaishou.com", "chenzhongtech.com", "gifshow.com"),
        mediaDomains = listOf("kwaicdn.com", "kwimgs.com", "ndcimgs.com", "gifshow.com", "ksapisrv.com"),
        imageDomains = listOf("yximgs.com", "kwimgs.com", "kwaicdn.com"),
        workRegex = Regex("^/(?:short-video|photo|fw/photo|f)/([\\w-]{5,80})/?$"),
        profileRegex = Regex("^/(?:profile|user|fw/user)/[^/]+/?$"),
        loginOrigin = "https://www.kuaishou.com/",
        loginDomains = listOf("kuaishou.com"),
        defaultDesktopWeb = true,
    ),
    XHS(
        code = "XHS",
        labelZh = "小红书",
        labelEn = "Xiaohongshu",
        pageDomains = listOf("xiaohongshu.com", "xhslink.com"),
        mediaDomains = listOf("xhscdn.com"),
        imageDomains = listOf("xhscdn.com"),
        workRegex = Regex("^/(?:explore|discovery/item|item|user/profile/[^/]+)/([a-fA-F0-9]{16,32})/?$"),
        profileRegex = Regex("^/user/profile/[^/]+/?$"),
        loginOrigin = "https://www.xiaohongshu.com/explore",
        loginDomains = listOf("xiaohongshu.com"),
        defaultDesktopWeb = false,
    ),
    IG(
        code = "IG",
        labelZh = "Ins",
        labelEn = "Ins",
        pageDomains = listOf("instagram.com", "instagr.am"),
        mediaDomains = listOf("cdninstagram.com", "fbcdn.net"),
        imageDomains = listOf("cdninstagram.com", "fbcdn.net"),
        workRegex = Regex("^/(?:[^/]+/)?(?:reels?|p|tv)/([\\w-]{5,32})/?$"),
        profileRegex = Regex("^/(?!accounts/|explore/|direct/|reels/)[\\w.]{1,30}/?$"),
        loginOrigin = "https://www.instagram.com/accounts/login/",
        loginDomains = listOf("instagram.com"),
        defaultDesktopWeb = false,
    ),
    LOCAL("LOCAL", "本地", "Local", emptyList(), emptyList(), emptyList(),
        Regex("(?!)"), Regex("(?!)"), "", emptyList(), false);

    fun extractWorkId(url: URL): String {
        val path = url.path ?: ""
        if (this == IG && path.startsWith("/share/")) return ""
        if (this == DY && path.startsWith("/user/")) {
            val modal = url.parameters("modal_id").firstOrNull()
            if (modal != null && modal.matches(Regex("[0-9]{10,24}"))) return modal
        }
        return workRegex.matchEntire(path)?.groupValues?.getOrNull(1) ?: ""
    }

    fun isProfilePath(path: String): Boolean {
        if (!profileRegex.matches(path)) return false
        if (this == IG && path.matches(Regex("/(accounts|explore|direct|reels|share|stories|login)/?"))) return false
        return true
    }

    fun canonicalWorkUrl(id: String, album: Boolean = false): String = when (this) {
        LOCAL -> ""
        DY -> if (album) "https://www.douyin.com/note/$id" else "https://www.douyin.com/video/$id"
        KS -> "https://www.kuaishou.com/short-video/$id"
        XHS -> "https://www.xiaohongshu.com/explore/$id"
        IG -> "https://www.instagram.com/p/$id/"
    }

    fun profileUrl(handle: String): String {
        if (!handle.matches(Regex("[a-zA-Z0-9._-]{1,180}")) || handle == "." || handle == "..") return ""
        return when (this) {
            LOCAL -> ""
            DY -> "https://www.douyin.com/user/$handle"
            KS -> "https://www.kuaishou.com/profile/$handle"
            XHS -> "https://www.xiaohongshu.com/user/profile/$handle"
            IG -> "https://www.instagram.com/$handle"
        }
    }

    companion object {
        fun fromCode(raw: String): MaterialSite? = entries.firstOrNull {
            it.code.equals(raw, ignoreCase = true) ||
                it.labelZh == raw ||
                it.labelEn.equals(raw, ignoreCase = true) ||
                (it == IG && raw.equals("Instagram", ignoreCase = true))
        }

        fun permitted(url: URL, domains: List<String>): Boolean {
            if (url.protocol != "https" || url.userInfo != null || (url.port != -1 && url.port != 443)) return false
            val host = url.host.lowercase(Locale.ROOT)
            return domains.any { d -> host == d || host.endsWith(".$d") }
        }
    }
}

/** Older library entries may lack an expected size. Require an exact match whenever it is available. */
internal fun File.completeOriginal(expectedBytes: Long): Boolean {
    if (!isFile || !canRead()) return false
    val size = length()
    return size > 0L && (expectedBytes <= 0 || size == expectedBytes)
}

/** One slide inside an image album or mixed carousel work. */
data class AlbumSlide(
    val fileName: String,
    val isVideo: Boolean,
    val width: Int = 0,
    val height: Int = 0,
    val bytes: Long = 0L,
)

/** Unified local + metadata record backing the 40-column WorkTable and Library UI. */
data class MaterialItem(
    val key: String, // e.g. "DY-731234567890"
    val site: MaterialSite,
    val workId: String,
    val row: JSONObject,
    val localFile: File?, // primary video file if downloaded
    val albumFiles: List<File>, // ordered slide files if album/single image
    val thumbFile: File?,
    val coverFile: File?,
    val avatarFile: File?,
    val downloaded: Boolean,
    val favorite: Boolean,
    val studyDraft: String,
    val personal: JSONObject = JSONObject(),
) {
    val title: String
        get() {
            val raw = row.optString("title").trim().replace(Regex("\\s+"), " ")
            val plain = raw.replaceFirst(Regex("\\s+#.*$"), "").trim()
            return plain.ifEmpty { "${site.labelZh}作品" }
        }

    val author: String get() = row.optString("author").ifBlank { "未识别博主" }
    val profileUrl: String get() = row.optString("profile")
    val authorId: String get() = row.optString("authorId")
    val durationMs: Long get() = row.optLong("duration", 0L)
    val bytes: Long get() = row.optLong("bytes", 0L)
    val width: Int get() = row.optInt("width", 0)
    val height: Int get() = row.optInt("height", 0)
    val audioUri: String get() = row.optString("audio")
    val audioLocalPath: String get() = row.optString("audioPath").takeIf { it.isNotBlank() && File(it).let { f -> f.isFile && f.length() > 0 } }.orEmpty()
    val isAlbum: Boolean get() = albumFiles.isNotEmpty() || row.optInt("pageCount", 0) > 0
    val pageCount: Int get() = albumFiles.size.takeIf { it > 0 } ?: row.optInt("pageCount", 0)
    val likes: Long get() = row.optLong("likes", -1L)
    val views: Long get() = row.optLong("views", -1L)
    val comments: Long get() = row.optLong("comments", -1L)
    val favoritesCount: Long get() = row.optLong("favorites", -1L)
    val savedAt: Long get() = row.optLong("time", row.optLong("observed", 0L))

    /** Stable creator identity key: never merge different accounts by display nickname alone. */
    val creatorKey: String
        get() {
            val p = profileUrl.trim().substringBefore('?').substringBefore('#').trimEnd('/').lowercase(Locale.ROOT)
            if (p.isNotEmpty()) return "${site.code}:p:$p"
            val a = authorId.trim().lowercase(Locale.ROOT)
            if (a.isNotEmpty()) return "${site.code}:a:$a"
            return ""
        }

    val hasKnownCreator: Boolean get() = creatorKey.isNotEmpty()

    val primaryMediaPath: String?
        get() = when {
            localFile != null && localFile.isFile -> localFile.absolutePath
            albumFiles.isNotEmpty() -> albumFiles.first().absolutePath
            else -> null
        }

    val editableMediaPaths: List<String>
        get() = when {
            albumFiles.isNotEmpty() -> albumFiles.filter { it.isFile }.map { it.absolutePath }
            localFile != null && localFile.isFile -> listOf(localFile.absolutePath)
            else -> emptyList()
        }

    val originalCaption: String
        get() {
            var t = row.optString("title").trim()
            val d = row.optString("description").trim()
            if (t == "${site.labelZh}作品" || t.startsWith("{")) t = ""
            if (d.isEmpty() || t.contains(d)) return t
            if (t.isEmpty() || d.contains(t)) return d
            return "$t\n$d"
        }

    val durationBadge: String
        get() {
            if (isAlbum) return if (pageCount > 1) "图集 ${pageCount}页" else "单图"
            val sec = (durationMs / 1000L).coerceAtLeast(0L)
            return String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60)
        }

    companion object {
        fun formatMetric(value: Long): String {
            if (value < 0L) return "—"
            if (value >= 100_000_000L) return String.format(Locale.CHINA, "%.1f亿", value / 100_000_000.0)
            if (value >= 10_000L) return String.format(Locale.CHINA, "%.1f万", value / 10_000.0)
            return value.toString()
        }
    }
}

/** Lightweight, zero-dependency HTML snippet extractor replacing third-party HTML parsers. */
object HtmlSnippet {
    private val SCRIPT_RE = Pattern.compile("<script\\b([^>]*)>([\\s\\S]*?)</script>", Pattern.CASE_INSENSITIVE)
    private val META_RE = Pattern.compile("<meta\\b([^>]*)>", Pattern.CASE_INSENSITIVE)
    private val LINK_RE = Pattern.compile("<link\\b([^>]*)>", Pattern.CASE_INSENSITIVE)
    private val TITLE_RE = Pattern.compile("<title\\b[^>]*>([\\s\\S]*?)</title>", Pattern.CASE_INSENSITIVE)
    private val ATTR_RE = Pattern.compile("([a-zA-Z0-9_:-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))")

    data class ScriptBlock(val type: String, val data: String, val id: String)

    fun scripts(html: String): List<ScriptBlock> {
        val out = ArrayList<ScriptBlock>()
        val m = SCRIPT_RE.matcher(html)
        while (m.find()) {
            val attrs = parseAttrs(m.group(1).orEmpty())
            val body = m.group(2).orEmpty().trim()
            if (body.isNotEmpty()) {
                out.add(ScriptBlock(attrs["type"].orEmpty().lowercase(Locale.ROOT), body, attrs["id"].orEmpty()))
            }
        }
        return out
    }

    fun canonicalUrl(html: String): String {
        val lm = LINK_RE.matcher(html)
        while (lm.find()) {
            val attrs = parseAttrs(lm.group(1).orEmpty())
            if (attrs["rel"].equals("canonical", ignoreCase = true) && !attrs["href"].isNullOrBlank()) {
                return decodeEntities(attrs["href"].orEmpty())
            }
        }
        return metaProperty(html, "og:url")
    }

    fun metaProperty(html: String, vararg names: String): String {
        val wanted = names.map { it.lowercase(Locale.ROOT) }.toSet()
        val m = META_RE.matcher(html)
        while (m.find()) {
            val attrs = parseAttrs(m.group(1).orEmpty())
            val prop = (attrs["property"] ?: attrs["name"]).orEmpty().lowercase(Locale.ROOT)
            if (prop in wanted) {
                val content = attrs["content"].orEmpty().trim()
                if (content.isNotEmpty()) return decodeEntities(content)
            }
        }
        return ""
    }

    fun title(html: String): String {
        val m = TITLE_RE.matcher(html)
        return if (m.find()) decodeEntities(m.group(1).orEmpty()).replace(Regex("\\s+"), " ").trim() else ""
    }

    private fun parseAttrs(raw: String): Map<String, String> {
        val map = HashMap<String, String>()
        val m = ATTR_RE.matcher(raw)
        while (m.find()) {
            val k = m.group(1)?.lowercase(Locale.ROOT) ?: continue
            val v = m.group(2) ?: m.group(3) ?: m.group(4) ?: ""
            map[k] = v
        }
        return map
    }

    fun decodeEntities(input: String): String = input
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
}

/** Platform WebView CookieManager bridge scoped strictly to matching main HTTPS hosts. */
object PlatformSession {
    fun hasSession(site: MaterialSite): Boolean {
        val cookie = runCatching { CookieManager.getInstance().getCookie(site.loginOrigin) }.getOrNull().orEmpty()
        if (cookie.isBlank()) return false
        return when (site) {
            MaterialSite.LOCAL -> false
            MaterialSite.DY -> cookie.contains("sessionid") || cookie.contains("passport_csrf_token")
            MaterialSite.KS -> cookie.contains("userId=") || cookie.contains("kuaishou.server.web_st")
            MaterialSite.XHS -> cookie.contains("web_session=") || cookie.contains("a1=")
            MaterialSite.IG -> cookie.contains("sessionid=") || cookie.contains("ds_user_id=")
        }
    }

    fun applyIfPermitted(site: MaterialSite, url: URL, connection: HttpURLConnection) {
        if (!MaterialSite.permitted(url, site.loginDomains)) return
        val cookie = runCatching { CookieManager.getInstance().getCookie(url.toString()) }.getOrNull()
        if (!cookie.isNullOrBlank()) {
            connection.setRequestProperty("Cookie", cookie)
        }
    }
}

/** Privacy-safe bounded diagnostics logger merged into BK CUT log folder. */
object MaterialDiagnostics {
    private val random = SecureRandom()
    @Volatile private var logFile: File? = null

    fun init(context: Context) {
        val dir = File(context.filesDir, "${app.concat.editor.BuildConfig.PRODUCT_DATA_DIRECTORY}/logs").apply { mkdirs() }
        logFile = File(dir, "bkcut-material-events.log")
    }

    fun token(): String {
        val bytes = ByteArray(4)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    @Synchronized
    fun event(kind: String, detail: String) {
        val file = logFile ?: return
        runCatching {
            if (file.length() > 4L * 1024 * 1024) {
                val prev = File(file.parentFile, "bkcut-material-events.prev.log")
                if (prev.exists()) prev.delete()
                file.renameTo(prev)
            }
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())
            val safe = detail.replace(Regex("[\r\n]+"), " ").take(400)
            file.appendText("$stamp [$kind] $safe\n")
        }
    }

    fun failure(kind: String, error: Throwable) {
        // Transport exceptions may contain signed URLs or server response bodies.
        val reason = if (error is MaterialReasonException || error is MaterialInvalidMediaException) error.message else null
        event("$kind.error", error.javaClass.simpleName + reason?.let { ": " + it.take(160) }.orEmpty())
    }
}

class MaterialReasonException(
    message: String,
    val pauseSite: Boolean = false,
    val pauseBatch: Boolean = false,
) : IOException(message)
class MaterialInvalidMediaException(message: String) : IOException(message)

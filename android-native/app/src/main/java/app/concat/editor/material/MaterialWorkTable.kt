// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.content.ContentResolver
import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Full WorkTable model, UTF-8 CSV & Manifest ZIP codec (with strict privacy exclusions,
 * formula-injection protection, long-ID protection, zip-slip defense, and backward compatibility
 * with legacy material-library CSV/ZIP files).
 */
object MaterialWorkTable {
    val COLUMNS: List<String> = (
        "标题|博主|播放量|点赞|评论|收藏|分享|平台|发布日期|主页排序|下载状态|作品编号|作品链接|" +
            "博主主页|博主编号|粉丝|关注|博主获赞|博主作品数|认证|话题|音乐|音乐作者|作品描述|" +
            "画面宽|画面高|时长毫秒|文件字节|码率|帧率|格式|封面|音频|采集时间|下载时间|" +
            "下载耗时毫秒|SHA256|作品类型|图片数|总页数|分享短链"
        ).split("|")

    val KEYS: List<String> = (
        "title author views likes comments favorites shares site published rank state id url " +
            "profile authorId followers following totalLikes workCount verified tags music musician description " +
            "width height duration bytes bitrate fps mime cover audio observed time elapsed sha256 " +
            "mediaType imageCount pageCount shareLink"
        ).split(" ")

    private val LONG_ID_KEYS = setOf("id", "authorId")
    private val TIMESTAMP_KEYS = setOf("published", "observed", "time")
    private val EXCLUDED_PRIVACY_KEYS = setOf("cookie", "cookies", "token", "accessToken", "signedUrl", "studyDraft", "localPath", "audioPath")

    const val MAX_ITEMS = 5000
    const val MAX_ARCHIVE_BYTES = 8L * 1024 * 1024
    const val EXPORT_DOWNLOAD_DIR = "Download/BK CUT/"
    const val EXPORT_MUSIC_DIR = "Music/BK CUT/"

    data class ParsedWorkList(
        val items: LinkedHashMap<String, JSONObject> = LinkedHashMap(),
        val duplicates: Int = 0,
        val rejected: Int = 0,
        val issues: List<String> = emptyList(),
        val origins: MutableMap<String,MutableList<JSONObject>> = linkedMapOf(),
        val pendingLinks: Set<String> = emptySet(),
    )

    fun formatDate(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(millis))

    fun captureFacts(site: MaterialSite, title: String, target: JSONObject, work: JSONObject, author: JSONObject?) {
        fun copyFirst(name: String, from: JSONObject?, vararg keys: String) {
            if (from == null) return
            for (k in keys) {
                val v = from.opt(k)
                if ((v is String || v is Number) && v.toString().trim().isNotEmpty() && v.toString() != "null") {
                    target.put(name, v)
                    return
                }
            }
        }
        for (bucket in listOf("", "statistics", "counts", "interactInfo")) {
            val src = if (bucket.isEmpty()) work else work.optJSONObject(bucket)
            copyFirst("views", src, "play_count", "playCount", "viewCount", "video_view_count", "video_play_count", "view_count", "views")
            copyFirst("likes", src, "digg_count", "likeCount", "likedCount", "like_count", "likes")
            copyFirst("comments", src, "comment_count", "commentCount", "commentsCount", "comments_count")
            copyFirst("favorites", src, "collect_count", "collectedCount", "collectCount", "favoriteCount", "save_count")
            copyFirst("shares", src, "share_count", "shareCount", "sharedCount", "forwardCount")
        }
        copyFirst("published", work, "create_time", "createTime", "timestamp", "time", "taken_at_timestamp", "taken_at", "publishTime")
        copyFirst("description", work, "desc", "caption", "description")
        copyFirst("description", work.optJSONObject("caption"), "text")
        work.optJSONObject("edge_media_to_caption")?.optJSONArray("edges")?.optJSONObject(0)
            ?.optJSONObject("node")?.let { copyFirst("description", it, "text") }

        copyFirst("authorId", author, "unique_id", "userId", "uid", "username", "id")
        copyFirst("followers", author, "follower_count", "fansCount", "followers")
        copyFirst("following", author, "following_count", "follows")
        copyFirst("totalLikes", author, "total_favorited", "liked")
        copyFirst("workCount", author, "aweme_count", "photoCount", "media_count")
        copyFirst("verified", author, "custom_verify", "enterprise_verify_reason", "verification")
        copyFirst("music", work.optJSONObject("music"), "title", "name")
        copyFirst("musician", work.optJSONObject("music"), "author", "artist")
        if (site == MaterialSite.KS) copyFirst("authorId", work, "userEid", "userId")

        val handle = if (site == MaterialSite.KS) {
            MaterialSourceParser.firstNonBlank(work, "userEid")
        } else if (author != null) {
            MaterialSourceParser.firstNonBlank(author, "sec_uid", "userId", "username")
        } else ""
        val prof = site.profileUrl(handle)
        if (prof.isNotEmpty()) target.put("profile", prof)

        val tags = LinkedHashSet<String>()
        Regex("#[^\\s#]+").findAll(title).forEach { tags.add(it.value) }
        if (tags.isNotEmpty()) target.put("tags", tags.joinToString(" "))
    }

    fun captureTechnical(info: JSONObject, probe: MediaMetadataRetriever, durationMs: Long) {
        probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.let { info.put("bitrate", it) }
        probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)?.let { info.put("mime", it) }
        val frames = probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
        if (frames != null && durationMs > 0L && frames.matches(Regex("[0-9]{1,12}"))) {
            val fps = Math.round(100000.0 * frames.toLong() / durationMs) / 100.0
            info.put("fps", fps)
        }
    }

    fun cell(row: JSONObject, colIndex: Int): String {
        val key = KEYS.getOrNull(colIndex) ?: return ""
        if (key == "url") return cleanWorkUrl(row)
        if (key == "shareLink") return shareLink(row).orEmpty()
        val raw = row.opt(key) ?: return ""
        if (raw == JSONObject.NULL) return ""
        val str = raw.toString().trim()
        if (str.isEmpty()) return ""
        if (key in TIMESTAMP_KEYS) {
            val num = str.toLongOrNull()
            if (num != null && num > 0L) {
                val millis = if (num < 10_000_000_000L) num * 1000L else num
                return formatDate(millis)
            }
        }
        return str
    }

    // A public short path may refresh expired CDN URLs. Never transport its query, a
    // redirect target with credentials, or a link to a different platform.
    internal fun shortPath(raw: String, site: MaterialSite? = null): String? {
        if (raw.isBlank()) return null
        val source = runCatching { MaterialSourceParser(raw) }.getOrNull() ?: return null
        if (source.workKey.isNotEmpty() || source.isProfile || (site != null && source.site != site)) return null
        return source.publicDownloadLink().takeIf { it.isNotEmpty() && it == raw }
    }

    internal fun shareLink(row: JSONObject): String? {
        val raw = row.optString("shareLink")
        if (raw.isBlank()) return null
        val site = MaterialSite.fromCode(workKey(row).substringBefore('-')) ?: return null
        return shortPath(raw, site)
    }

    internal fun pendingRow(link: String) = JSONObject().put("url", link).put("state","待解析")
        .put("site", MaterialSourceParser(link).site.labelZh)

    private fun pendingLink(row: JSONObject): String? =
        if (row.optString("id").isBlank()) shortPath(row.optString("url")) else null

    fun cleanWorkUrl(row: JSONObject): String {
        val key = workKey(row)
        if (key.isEmpty()) return pendingLink(row).orEmpty()
        val site = MaterialSite.fromCode(key.substringBefore('-')) ?: return ""
        val id = key.substringAfter('-', "")
        if (id.isEmpty()) return ""
        if (site == MaterialSite.KS || site == MaterialSite.IG) {
            val source = runCatching { MaterialSourceParser(row.optString("url")) }.getOrNull()
            if (source?.workKey == key) return source.publicDownloadLink()
        }
        val isAlbum = row.optString("mediaType") in setOf("单图", "图集") || row.optInt("pageCount", 0) > 0
        return site.canonicalWorkUrl(id, album = isAlbum)
    }

    /** Legacy imports must not replace a verified mobile entry with the generic desktop URL. */
    internal fun importLink(local: JSONObject?, incoming: JSONObject): String {
        val link = cleanWorkUrl(incoming)
        val key = workKey(incoming)
        if (local == null || !key.startsWith("KS-") || key != workKey(local)) return link
        val previous = cleanWorkUrl(local)
        return if (previous.startsWith("https://v.m.chenzhongtech.com/fw/")) previous else link
    }

    fun workKey(row: JSONObject): String {
        val id = row.optString("id").trim()
        val site = MaterialSite.fromCode(row.optString("site").trim())
        if (site == MaterialSite.LOCAL) return ""
        if (site != null && id.isNotEmpty() && !id.contains("E+", ignoreCase = true) &&
            site.extractWorkId(java.net.URL(site.canonicalWorkUrl(id))) == id) return "${site.code}-$id"
        val url = row.optString("url").trim()
        if (url.isNotEmpty()) {
            val parsed = runCatching { MaterialSourceParser(url) }.getOrNull()
            if (parsed != null && parsed.workKey.isNotEmpty()) return parsed.workKey
        }
        return ""
    }

    /** Sanitizes a row for external sharing: strips all private, device-local and credential fields. */
    fun sanitizeForShare(row: JSONObject): JSONObject {
        val out = JSONObject()
        for (i in KEYS.indices) {
            val k = KEYS[i]
            if (k in EXCLUDED_PRIVACY_KEYS || k == "audio" || k == "cover") continue
            val v = when (k) {
                "url" -> cleanWorkUrl(row)
                "shareLink" -> shareLink(row)
                "profile" -> row.optString(k).takeIf { it.isNotBlank() }?.let { raw ->
                    val profile = runCatching { MaterialSourceParser(raw) }.getOrNull()
                    if (profile?.isProfile == true && profile.site.code == workKey(row).substringBefore('-'))
                        "https://${profile.page.host}${profile.page.path}" else null
                }
                else -> row.opt(k)
            }
            if (v != null && v != JSONObject.NULL && v.toString().isNotBlank()) {
                out.put(k, v)
            }
        }
        return out
    }

    fun writeCsv(rows: List<JSONObject>, output: OutputStream) {
        // UTF-8 BOM for clean Excel opening on Windows
        output.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
        val sb = StringBuilder()
        sb.append(COLUMNS.joinToString(",") { csvCell(it, protectLongId = false) }).append("\r\n")
        for (source in rows) {
            val row = sanitizeForShare(source)
            for (i in KEYS.indices) {
                if (i > 0) sb.append(',')
                val key = KEYS[i]
                val value = cell(row, i)
                sb.append(csvCell(value, protectLongId = key in LONG_ID_KEYS))
            }
            sb.append("\r\n")
        }
        output.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
        output.flush()
    }

    private fun csvCell(raw: String, protectLongId: Boolean): String {
        var v = raw
        if (protectLongId && v.length >= 12 && v.all { it.isDigit() }) {
            v = "\t$v"
        } else if (v.isNotEmpty() && v[0] in charArrayOf('=', '+', '-', '@')) {
            // Formula injection defense
            v = "'$v"
        }
        val needsQuote = v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuote) "\"${v.replace("\"", "\"\"")}\"" else v
    }

    fun writeSharePackage(rows: List<JSONObject>, target: File, asZip: Boolean) {
        if (rows.size > MAX_ITEMS) throw MaterialReasonException("单次最多分享 $MAX_ITEMS 条作品")
        val clean = rows.map(::sanitizeForShare)
        if (!asZip) {
            FileOutputStream(target).use { writeCsv(clean, it) }
            if (target.length() > MAX_ARCHIVE_BYTES) {
                target.delete()
                throw MaterialReasonException("导出文件超过 8 MiB 上限")
            }
            return
        }
        val manifest = JSONObject()
            .put("schema", 1)
            .put("brand", "BK CUT")
            .put("exportedAt", System.currentTimeMillis())
            .put("count", clean.size)
            .put("works", JSONArray().apply { clean.forEach { put(it) } })
        val manifestBytes = manifest.toString(2).toByteArray(StandardCharsets.UTF_8)
        val csvBytes = ByteArrayOutputStream().also { writeCsv(clean, it) }.toByteArray()
        if (manifestBytes.size > MAX_ARCHIVE_BYTES || csvBytes.size > MAX_ARCHIVE_BYTES) {
            throw MaterialReasonException("清单条目超过 8 MiB 上限")
        }
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifestBytes)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("作品表.csv"))
            zos.write(csvBytes)
            zos.closeEntry()
        }
    }

    fun readSharePackage(stream: InputStream): ParsedWorkList {
        val buffered = BufferedInputStream(stream)
        buffered.mark(4)
        val head = ByteArray(4)
        val read = buffered.read(head)
        buffered.reset()
        val isZip = read >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        return if (isZip) readZip(buffered) else readCsv(buffered)
    }

    private fun readZip(input: InputStream): ParsedWorkList {
        var manifestJson: String? = null
        var csvText: String? = null
        val seenEntries = HashSet<String>()
        var totalUnpacked = 0L
        ZipInputStream(input).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (name.contains("..") || name.startsWith("/") || name.startsWith("\\") || !seenEntries.add(name)) {
                    throw MaterialReasonException("清单压缩包包含不安全或重复路径")
                }
                if (entry.isDirectory) continue
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var entryBytes = 0L
                while (true) {
                    val n = zis.read(buf)
                    if (n < 0) break
                    entryBytes += n
                    totalUnpacked += n
                    if (entryBytes > MAX_ARCHIVE_BYTES || totalUnpacked > MAX_ARCHIVE_BYTES * 2) {
                        throw MaterialReasonException("清单压缩包超过 8 MiB 安全上限")
                    }
                    baos.write(buf, 0, n)
                }
                val text = baos.toString(StandardCharsets.UTF_8.name())
                if (name.equals("manifest.json", ignoreCase = true)) manifestJson = text
                else if (name.endsWith(".csv", ignoreCase = true) && csvText == null) csvText = text
            }
        }
        val manifest = manifestJson
        if (manifest != null) {
            val root = JSONObject(manifest)
            val arr = root.optJSONArray("works") ?: root.optJSONArray("items")
                ?: throw MaterialReasonException("清单 JSON 缺少 works 列表")
            val result = LinkedHashMap<String, JSONObject>()
            val pending = linkedSetOf<String>()
            val issues = ArrayList<String>()
            var dups = 0
            var rejected = 0
            if (arr.length() > MAX_ITEMS) throw MaterialReasonException("单次最多导入 $MAX_ITEMS 条作品")
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                if (obj == null) { rejected++; continue }
                val key = workKey(obj)
                if (key.isEmpty()) {
                    val link = pendingLink(obj)
                    if (link != null) {
                        if (!pending.add(link)) dups++
                        continue
                    }
                    rejected++
                    issues.add("第 ${i + 1} 条缺少有效平台和作品编号")
                    continue
                }
                if (result.containsKey(key)) { dups++; continue }
                val clean = sanitizeForShare(obj)
                clean.put("site", MaterialSite.fromCode(key.substringBefore('-'))?.labelZh ?: clean.optString("site"))
                clean.put("id", key.substringAfter('-'))
                result[key] = clean
            }
            return ParsedWorkList(result, dups, rejected, issues, pendingLinks = pending)
        }
        val csv = csvText ?: throw MaterialReasonException("压缩包中未找到 manifest.json 或作品表 CSV")
        return parseCsvText(csv)
    }

    private fun readCsv(input: InputStream): ParsedWorkList {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (baos.size() + n > MAX_ARCHIVE_BYTES) throw MaterialReasonException("CSV 文件超过 8 MiB 上限")
            baos.write(buf, 0, n)
        }
        return parseCsvText(baos.toString(StandardCharsets.UTF_8.name()))
    }

    fun parseCsvText(rawText: String): ParsedWorkList {
        val text = rawText.removePrefix("\uFEFF")
        val rows = parseCsvRecords(text)
        if (rows.isEmpty()) throw MaterialReasonException("CSV 文件为空")
        val headers = rows[0].map { it.trim() }
        val colToKey = HashMap<Int, String>()
        for ((idx, header) in headers.withIndex()) {
            val stdIdx = COLUMNS.indexOf(header)
            if (stdIdx >= 0) colToKey[idx] = KEYS[stdIdx]
            else if (header in KEYS) colToKey[idx] = header
            else Origins.column(header)?.let { colToKey[idx]=it }
        }
        if ("url" !in colToKey.values && !("site" in colToKey.values && "id" in colToKey.values)) {
            throw MaterialReasonException("CSV 至少需要“作品链接”列，或“平台”和“作品编号”两列")
        }
        val result = LinkedHashMap<String, JSONObject>()
        val pending = linkedSetOf<String>()
        val issues = ArrayList<String>()
        var dups = 0
        var rejected = 0
        val origins=linkedMapOf<String,MutableList<JSONObject>>()
        for (lineIdx in 1 until rows.size) {
            val fields = rows[lineIdx]
            if (fields.all { it.isBlank() }) continue
            val obj = JSONObject()
            for ((col, key) in colToKey) {
                var rawVal = fields.getOrNull(col)?.trim()?.removePrefix("\t") ?: ""
                if (rawVal.length >= 2 && rawVal[0] == '\'' && rawVal[1] in charArrayOf('=', '+', '-', '@')) {
                    rawVal = rawVal.substring(1)
                }
                if (rawVal.isNotEmpty()) obj.put(key, rawVal)
            }
            // Reject corrupted scientific notation IDs
            if(obj.optString("id").matches(Regex("'[0-9]{15,}")))obj.put("id",obj.getString("id").drop(1))
            val rawId = obj.optString("id")
            if (rawId.contains("E+", ignoreCase = true) && obj.optString("url").isBlank()) {
                rejected++
                issues.add("第 ${lineIdx + 1} 行：作品编号已被科学计数法损坏")
                continue
            }
            val key = workKey(obj)
            if (key.isEmpty()) {
                val link = pendingLink(obj)
                if (link != null) {
                    if (!pending.add(link)) dups++
                    continue
                }
                rejected++
                issues.add("第 ${lineIdx + 1} 行：未识别到有效作品链接或平台编号")
                continue
            }
            val origin=Origins.clean(obj)
            if (!Origins.valid(origin)) { rejected++;continue }
            origins.getOrPut(key){ mutableListOf() }.add(origin)
            if (result.containsKey(key)) { dups++; continue }
            val site = MaterialSite.fromCode(key.substringBefore('-'))!!
            obj.put("site", site.labelZh)
            obj.put("id", key.substringAfter('-'))
            obj.put("url", cleanWorkUrl(obj))
            result[key] = sanitizeForShare(obj)
        }
        return ParsedWorkList(result, dups, rejected, issues, origins, pending)
    }

    private fun parseCsvRecords(text: String): List<List<String>> {
        val records = ArrayList<List<String>>()
        var current = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            if (records.size > MAX_ITEMS || current.size >= 256) {
                throw MaterialReasonException("CSV 超过 $MAX_ITEMS 条作品或 256 列")
            }
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        cell.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        current.add(cell.toString())
                        cell.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < text.length && text[i + 1] == '\n') i++
                        current.add(cell.toString())
                        cell.setLength(0)
                        records.add(current)
                        current = ArrayList()
                    }
                    '\n' -> {
                        current.add(cell.toString())
                        cell.setLength(0)
                        records.add(current)
                        current = ArrayList()
                    }
                    else -> cell.append(ch)
                }
            }
            i++
        }
        if (inQuotes) throw MaterialReasonException("CSV 引号未闭合")
        if (cell.isNotEmpty() || current.isNotEmpty()) {
            current.add(cell.toString())
            records.add(current)
        }
        return records
    }

    fun exportCsvToDownloads(resolver: ContentResolver, rows: List<JSONObject>): Uri {
        if (rows.size > MAX_ITEMS) throw MaterialReasonException("单次最多导出 $MAX_ITEMS 条，请分批选择")
        val csv = ByteArrayOutputStream().also { writeCsv(rows, it) }
        if (csv.size() > MAX_ARCHIVE_BYTES) throw MaterialReasonException("CSV 超过 8 MiB，请分批选择")
        val stamp = formatDate(System.currentTimeMillis()).replace(":", "").replace(" ", "-")
        val filename = "BK-CUT-作品表-$stamp.csv"
        val collection = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Files.getContentUri("external")
        }
        return resolver.publishMaterial(collection, EXPORT_DOWNLOAD_DIR, filename, "text/csv") { csv.writeTo(it) }
    }
}

/** Before scoped storage, MediaStore needs an actual file path. Reserve a new file
 * so repeated exports never overwrite a previous public copy, even within one second. */
@Suppress("DEPRECATION")
private fun ContentResolver.publishMaterial(
    collection: Uri, directory: String, filename: String, mime: String, write: (OutputStream) -> Unit,
): Uri {
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
    }
    if (Build.VERSION.SDK_INT < 29) {
        val root = Environment.getExternalStoragePublicDirectory(directory.substringBefore('/'))
        val folder = File(root, directory.substringAfter('/'))
        if (!folder.mkdirs() && !folder.isDirectory) throw MaterialReasonException("无法创建目录 $directory")
        require(File(filename).name == filename)
        val preferred = File(folder, filename)
        val file = if (preferred.createNewFile()) preferred else
            File.createTempFile("${preferred.nameWithoutExtension}-", ".${preferred.extension}", folder)
        var published = false
        try {
            file.outputStream().use(write)
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            values.put(MediaStore.MediaColumns.DATA, file.absolutePath)
            values.put(MediaStore.MediaColumns.SIZE, file.length())
            val uri = insert(collection, values) ?: throw MaterialReasonException("无法登记文件到 $directory")
            published = true
            return uri
        } finally {
            if (!published) file.delete()
        }
    }
    values.put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
    values.put(MediaStore.MediaColumns.IS_PENDING, 1)
    val uri = insert(collection, values) ?: throw MaterialReasonException("无法在 $directory 创建文件")
    var published = false
    try {
        openOutputStream(uri)?.use(write) ?: throw MaterialReasonException("无法写入 $directory")
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        if (update(uri, values, null, null) != 1) throw MaterialReasonException("无法保存文件至 $directory")
        published = true
        return uri
    } finally {
        if (!published) runCatching { delete(uri, null, null) }
    }
}

/** Lossless AAC -> M4A audio track remuxer (no re-encoding) saving to Music/BK CUT/ + local mirror for editor. */
object MaterialAudioExport {
    data class ExportedAudio(val publicUri: Uri, val localCopy: File)

    fun extract(resolver: ContentResolver, input: File, baseName: String, localDir: File): ExportedAudio {
        val source = MediaExtractor()
        val localMirror = File(localDir, "$baseName.m4a")
        try {
            source.setDataSource(input.absolutePath)
            var selected = -1
            var hasAnyAudio = false
            for (i in 0 until source.trackCount) {
                val fmt = source.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) hasAnyAudio = true
                if (MediaFormat.MIMETYPE_AUDIO_AAC == mime) {
                    selected = i
                    break
                }
            }
            if (selected < 0) {
                throw MaterialReasonException(if (hasAnyAudio) "当前支持无损分离 AAC 音轨，原视频已保留" else "这条视频没有音轨")
            }
            source.selectTrack(selected)
            val trackFormat = source.getTrackFormat(selected)

            // Write verified local copy first so BK CUT editor can directly read a filesystem path
            localDir.mkdirs()
            val temp = File(localDir, "$baseName.tmp.m4a")
            try {
                val muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    val destTrack = muxer.addTrack(trackFormat)
                    muxer.start()
                    val buffer = ByteBuffer.allocateDirect(256 * 1024)
                    val info = MediaCodec.BufferInfo()
                    if (source.sampleTrackIndex != selected) throw MaterialReasonException("音轨为空")
                    val begin = source.sampleTime
                    do {
                        if ((Build.VERSION.SDK_INT >= 28 && source.sampleSize > buffer.capacity()) ||
                            (source.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                            throw MaterialReasonException("该音轨不支持直接分离")
                        }
                        buffer.clear()
                        val bytes = source.readSampleData(buffer, 0)
                        if (bytes <= 0) throw MaterialReasonException("音轨数据不完整")
                        info.set(0, bytes, (source.sampleTime - begin).coerceAtLeast(0L), MediaCodec.BUFFER_FLAG_KEY_FRAME)
                        muxer.writeSampleData(destTrack, buffer, info)
                    } while (source.advance())
                    muxer.stop()
                } finally {
                    runCatching { muxer.release() }
                }

                // Independent read-back verification
                val check = MediaExtractor()
                try {
                    check.setDataSource(temp.absolutePath)
                    if (check.trackCount != 1 || MediaFormat.MIMETYPE_AUDIO_AAC != check.getTrackFormat(0).getString(MediaFormat.KEY_MIME)) {
                        throw MaterialReasonException("导出音轨校验不匹配")
                    }
                    check.selectTrack(0)
                    if (check.readSampleData(ByteBuffer.allocateDirect(256 * 1024), 0) <= 0) {
                        throw MaterialReasonException("未读到音频数据")
                    }
                } finally {
                    runCatching { check.release() }
                }
                android.system.Os.rename(temp.absolutePath, localMirror.absolutePath)
            } catch (e: Exception) {
                temp.delete()
                throw e
            }

            val outputUri = resolver.publishMaterial(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, MaterialWorkTable.EXPORT_MUSIC_DIR,
                localMirror.name, "audio/mp4",
            ) { out ->
                val copied = localMirror.inputStream().use { it.copyTo(out) }
                if (copied == 0L || copied != localMirror.length()) throw MaterialReasonException("音频写入不完整")
            }
            return ExportedAudio(outputUri, localMirror)
        } finally {
            runCatching { source.release() }
        }
    }
}

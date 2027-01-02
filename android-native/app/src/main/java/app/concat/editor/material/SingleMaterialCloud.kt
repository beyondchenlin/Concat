// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.net.ConnectivityManager
import app.concat.editor.ui.projects.hasOriginalOnDisk
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

private val mediaFacts = setOf("width", "height", "duration", "bytes", "bitrate", "fps", "mime", "sha256",
    "mediaType", "imageCount", "pageCount")
private val pictures = setOf("jpg", "jpeg", "png", "webp")

internal data class CloudHead(val revision: Int, val tag: String, val media: Boolean, val privateText: Boolean,
    val mediaBytes: Long, val imageBytes: Long)

/** One work only. Does not enter the LAN change feed or publish a library-wide cursor. */
internal class SingleMaterialCloud(
    private val store: MaterialStore, private val origin: String, private val token: String, private val item: MaterialItem,
    private val allowMetered: Boolean,
    private val login: app.concat.editor.ui.projects.CloudLogin,
) {
    private val key = item.key.also { require(Regex("(DY|KS|IG|XHS|LOCAL)-[A-Za-z0-9_-]{1,180}").matches(it)) }

    private suspend fun request(
        path: String, body: ByteArray? = null, headers: Map<String, String> = emptyMap(),
        binary: Boolean = false, limit: Int = 1024 * 1024,
    ): ByteArray {
        currentCoroutineContext().ensureActive()
        check(allowMetered || store.context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == false) {
            "当前网络计费，已停止传输。请连接 Wi-Fi 或允许本次使用流量。"
        }
        val connection = login.open(store.context, URL("$origin/cloud/v1/projects/library/materials/$key/$path"))
        try {
            connection.apply {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 8000
                readTimeout = 30000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept-Encoding", "identity")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    requestMethod = if (binary) "PUT" else "POST"
                    doOutput = true
                    setRequestProperty("Content-Type", if (binary) "application/octet-stream" else "application/json")
                    setFixedLengthStreamingMode(body.size)
                    outputStream.use { it.write(body) }
                }
            }
            val status = connection.responseCode
            check(status == if (binary && body == null) 206 else 200) {
                when (status) {
                    401, 403 -> "请在首页云同步连接已获授权的本人设备"
                    404 -> "服务器未启用单条素材同步，或版本已不可用"
                    409 -> "云端版本已变化，请重新核对"
                    422 -> "云端和本机资料存在冲突，已保留两端内容，请核对后再上传"
                    507 -> "云端空间不足"
                    else -> "传输未完成，请重新核对（$status）"
                }
            }
            require(connection.contentLengthLong <= limit)
            return connection.inputStream.use { input ->
                val buffer = ByteArray(65536)
                val out = ByteArrayOutputStream()
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(out.size() + n <= limit)
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
        } finally { connection.disconnect() }
    }

    suspend fun head(): CloudHead {
        val json = JSONObject(request("head").decodeToString())
        val rev = json.getInt("revision")
        val tag = json.getString("tag")
        require(if (rev == 0) tag.isEmpty() else rev > 0 && hashPattern.matches(tag))
        return CloudHead(rev, tag, json.getBoolean("hasMedia"), json.getBoolean("hasPrivate"),
            json.getLong("mediaBytes"), json.getLong("imageBytes"))
    }

    private fun fresh() {
        val live = store.itemByKey(key)
        check(live != null && !live.personal.has("trashed") && !store.activeTransfer(key) &&
            live.row.toString() == item.row.toString() && live.personal.toString() == item.personal.toString() &&
            live.studyDraft == item.studyDraft) { "本机素材已变化，请重新打开" }
    }

    suspend fun upload(head: CloudHead, media: Boolean, personal: Boolean): Boolean {
        fresh()
        check(!media || item.hasCompleteOriginal()) { "本机原片不完整" }
        val files = mutableMapOf<String, File>()
        val parts = JSONArray()
        for ((role, file) in item.assets()) {
            if (role !in listOf("thumb", "cover") && !(media && role == "media")) continue
            require(file.canonicalFile.toPath().startsWith(store.mediaRoot.canonicalFile.toPath()))
            val info = MaterialSync.describe(file)
            val digest = info.getString("sha256")
            files[digest] = file
            if (info.getString("ext") !in pictures && info.getString("ext") !in setOf("mp4", "webm")) {
                error("暂不支持该文件格式")
            }
            parts.put(info.put("role", role).put("kind", "media").put("refId", "part-${parts.length()}"))
        }
        val fields = PersonalPackage.clean(item.row, item.site)
        if (!media) mediaFacts.forEach { fields.remove(it) }
        val snapshot = JSONObject().put("key", key).put("fields", fields)
            .put("assets", parts).put("label", item.personal.optString("label"))
            .put("category", item.personal.optString("category"))
        if (personal) snapshot.put("private", JSONObject().put("draft", item.studyDraft)
            .put("note", item.personal.optString("note")))
        val data = JSONObject().put("base", head.revision).put("baseTag", head.tag)
            .put("snapshot", snapshot).toString().toByteArray()
        val plan = JSONObject(request("prepare", data).decodeToString())
        require(plan.getInt("chunkBytes") == CHUNK)
        if (plan.optBoolean("unchanged")) return false
        for (missing in plan.getJSONArray("missing").objects()) {
            val digest = missing.getString("sha256")
            val file = files.getValue(digest)
            RandomAccessFile(file, "r").use { input ->
                val offset = missing.getLong("offset")
                require(offset in 0..input.length() && offset % CHUNK == 0L)
                input.seek(offset)
                while (input.filePointer < input.length()) {
                    val pos = input.filePointer
                    val block = ByteArray(minOf(CHUNK.toLong(), input.length() - pos).toInt())
                    input.readFully(block)
                    val checksum = block.inputStream().use { it.copyExact(null, block.size.toLong()) }
                    val response = request("uploads/$digest", block, mapOf(
                        "Upload-Offset" to pos.toString(), "Chunk-Sha256" to checksum), binary = true)
                    require(JSONObject(response.decodeToString()).getLong("offset") == input.filePointer)
                }
            }
        }
        fresh()
        request("commit", data)
        return true
    }

    suspend fun download(head: CloudHead, media: Boolean, personal: Boolean) {
        fresh()
        val original = media && !item.hasCompleteOriginal()
        fun checkOriginal() {
            check(!original || !item.row.hasOriginalOnDisk(store.mediaRoot)) {
                "本机仍有原片或图集文件，请先核对，或取消包含原片"
            }
        }
        checkOriginal()
        require(head.revision > 0)
        val path = "versions/${head.revision}"
        val headers = mapOf("If-Match" to head.tag, "Include-Private" to if (personal) "1" else "0")
        val snap = JSONObject(request(path, headers = headers).decodeToString())
        require(snap.getString("key") == key)
        val staged = mutableListOf<File>()
        val row = JSONObject(item.row.toString())
        val flags = JSONObject(item.personal.toString())
        val extra = PersonalPackage.clean(snap.getJSONObject("fields"), item.site)
        for (k in extra.keys()) if (row.optString(k).isBlank() && k !in mediaFacts && k !in listOf("site", "id", "profile", "url")) row.put(k, extra.get(k))
        val privateFields = if (personal) snap.optJSONObject("private") else null
        val draft = privateFields?.optString("draft").orEmpty()
        val note = privateFields?.optString("note").orEmpty()
        check(draft.isBlank() || item.studyDraft.isBlank() || draft == item.studyDraft) { "学习稿有冲突，已保留两端原稿" }
        check(note.isBlank() || flags.optString("note").isBlank() || note == flags.optString("note")) { "备注有冲突，已保留两端内容" }
        if (note.isNotBlank()) flags.put("note", note)
        for (k in listOf("label", "category")) {
            if (flags.optString(k).isBlank() && snap.optString(k).isNotBlank()) flags.put(k, snap.getString(k))
        }
        val album = JSONArray()
        var bytes = 0L
        val parts = snap.getJSONArray("assets").objects()
        require(parts.size <= 256)
        val singleVideo = original && parts.count { it.getString("role") == "media" } == 1 &&
            extra.optInt("pageCount") == 0 && parts.any { it.getString("role") == "media" && it.getString("ext") !in pictures }
        if (original) mediaFacts.forEach { row.remove(it) }
        try {
            for (part in parts) {
                val role = part.getString("role")
                when (role) {
                    "media" -> if (!original) continue
                    "thumb", "cover" -> if (PersonalPackage.image(store.mediaRoot, key, row, role) != null) continue
                    else -> error("无效的素材类型")
                }
                val ext = part.getString("ext")
                require(ext in pictures || role == "media" && ext in setOf("webm", "mp4", "mov", "m4v"))
                val digest = part.getString("sha256")
                val size = part.getLong("bytes")
                require(hashPattern.matches(digest) && size in 1L..(if (ext in pictures) 48L else 512L) * 1024 * 1024)
                check(store.mediaRoot.usableSpace > size + MaterialSourceParser.MIN_FREE_SPACE) { "本机空间不足" }
                if (role != "media") row.remove("importImage.$role")
                val name = if (role == "media") "asset-${UUID.randomUUID()}.$ext" else PersonalPackage.newImage(row, role)
                val file = File(store.mediaRoot, name)
                check(file.createNewFile())
                staged.add(file)
                file.outputStream().use { out ->
                    var pos = 0L
                    while (pos < size) {
                        val next = minOf(pos + CHUNK, size)
                        val data = request("$path/files/$digest", binary = true, limit = (next - pos).toInt(),
                            headers = headers + ("Range" to "bytes=$pos-${next - 1}"))
                        require(data.size.toLong() == next - pos)
                        out.write(data)
                        pos = next
                    }
                }
                require(file.syncHash() == digest)
                if (singleVideo && role == "media") verifyVideo(file, row)
                else MaterialSync.validate(file, if (ext in pictures) "image" else "video")
                if (role == "cover") flags.remove("noCover")
                if (role == "media") {
                    album.put(JSONObject().put("file", name).put("bytes", size).put("video", ext !in pictures).put("sha256", digest))
                    bytes += size
                }
            }
            if (original) {
                require(album.length() > 0)
                row.remove("file")
                row.remove("album")
                val first = album.getJSONObject(0)
                if (singleVideo) row.put("file", first.getString("file")).put("sha256", first.getString("sha256"))
                    .put("mediaType", "视频")
                else row.put("album", album).put("pageCount", album.length())
                    .put("imageCount", (0 until album.length()).count { !album.getJSONObject(it).getBoolean("video") })
                    .put("mediaType", if (album.length() > 1) "图集" else "单图")
                row.put("bytes", bytes)
                flags.remove("noMedia")
                flags.remove("offline")
                if (flags.optString("review") == "1") flags.remove("review")
                row.put("state", "已下载")
            }
            check(head == this.head()) { "云端版本已变化，请重新核对" }
            synchronized(store.downloads) { synchronized(store) {
                fresh()
                checkOriginal()
                store.imports.requireReady()
                val writer = store.prefs.edit().putString("personal:$key", flags.toString())
                    .putString("work:$key", row.toString()).putString("item:$key", row.toString())
                if (draft.isNotBlank()) writer.putInt(ImportJournal.STAMP, ImportJournal.PENDING)
                    .putString(ImportJournal.DRAFT + key, draft)
                try {
                    if (original) store.commitRestoredOriginal(key, writer) else store.commitImported(writer)
                } finally {
                    if (store.prefs.getString("item:$key", null) == row.toString()) staged.clear()
                }
            } }
        } finally { staged.forEach { it.delete() } }
    }
}

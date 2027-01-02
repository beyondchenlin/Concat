// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.content.Context
import android.net.ConnectivityManager
import app.concat.editor.quickcut.BgmTrack
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

private const val CHUNK = 4 * 1024 * 1024
private const val MAX_AUDIO = 512L * 1024 * 1024
private val audioDownload = Mutex()
private val digestFormat = Regex("[0-9a-f]{64}")
private val formats = setOf("m4a", "mp3", "wav", "aac", "flac")
private fun ByteArray.hexDigest() = joinToString("") { "%02x".format(it.toInt() and 255) }
private fun File.fingerprint(): String {
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().buffered().use { input ->
        val block = ByteArray(65536)
        while (true) {
            val n = input.read(block)
            if (n < 0) break
            hash.update(block, 0, n)
        }
    }
    return hash.digest().hexDigest()
}

internal fun BgmTrack.matchesCloudAudio(meta: JSONObject): Boolean {
    val file = File(path)
    val bytes = meta.getLong("size")
    return bytes in 1..MAX_AUDIO && file.isFile && file.length() == bytes &&
        runCatching { file.fingerprint() == meta.getString("sha") }.getOrDefault(false)
}

internal fun BgmTrack.sameCloudTrack(meta: JSONObject): Boolean =
    name == meta.getString("name") && favorite == meta.getBoolean("favorite") &&
    defaultVolume == meta.getDouble("volume") && fadeOutSec == meta.getDouble("fade") &&
    File(path).extension.lowercase() == meta.getString("ext") && matchesCloudAudio(meta)

internal class LibraryCloud(
    private val context: Context, private val login: CloudLogin, private val audio: Boolean,
    private val allowMetered: Boolean,
) {
    private val library = if (audio) "bgm" else "copies"

    // All paths are constants or validated SHA-256 identifiers, never remote filenames.
    private suspend fun exchange(path: String, data: ByteArray? = null, offset: Long? = null,
                                 range: LongRange? = null): ByteArray {
        currentCoroutineContext().ensureActive()
        check(allowMetered || context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == false) {
            "当前网络计费，已暂停。请连接 Wi-Fi 或允许本次使用流量。"
        }
        check(login.check.isEmpty()) { "请先在云同步完成设备授权" }
        val c = login.open(context, URL(login.origin + "/cloud/v1/projects/library/" + library + path))
        try {
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = 10000
            c.readTimeout = 90000
            c.setRequestProperty("Authorization", "Bearer " + login.token)
            c.setRequestProperty("Accept-Encoding", "identity")
            if (range != null) c.setRequestProperty("Range", "bytes=" + range.first + "-" + range.last)
            if (data != null) {
                c.requestMethod = if (offset == null) "POST" else "PUT"
                c.doOutput = true
                c.setFixedLengthStreamingMode(data.size)
                if (offset == null) c.setRequestProperty("Content-Type", "application/json")
                else {
                    c.setRequestProperty("Upload-Offset", offset.toString())
                    c.setRequestProperty("Chunk-Sha256", MessageDigest.getInstance("SHA-256").digest(data).hexDigest())
                }
                c.outputStream.use { it.write(data) }
            }
            check(c.responseCode == (if (range == null) 200 else 206)) {
                when (c.responseCode) {
                    401,403 -> "本机未获该库授权，请在服务器核对设备权限"
                    404 -> "未找到条目或服务器未升级"
                    409,410 -> "传输进度变化，请重试"
                    413,507 -> "超出服务器大小或容量限制"
                    else -> "服务器未完成请求，请检查内容和连接"
                }
            }
            val length = c.contentLengthLong
            require(length in 0L..CHUNK.toLong())
            if (range != null) require(length == range.last - range.first + 1)
            val bytes = ByteArray(length.toInt())
            c.inputStream.use { input -> java.io.DataInputStream(input).readFully(bytes) }
            return bytes
        } finally { c.disconnect() }
    }

    private suspend fun json(path: String, body: JSONObject? = null) =
        JSONObject(String(exchange(path, body?.toString()?.toByteArray()), Charsets.UTF_8))

    suspend fun list(): List<JSONObject> {
        val items = json("").getJSONArray("items")
        require(items.length() <= 500)
        return List(items.length()) { items.getJSONObject(it).also { row ->
            require(digestFormat.matches(row.getString("id")))
        } }
    }

    suspend fun saveCopy(item: JSONObject) = json("/save", item).getBoolean("existing")

    suspend fun read(id: String): JSONObject {
        require(digestFormat.matches(id))
        return json("/" + id)
    }

    suspend fun upload(track: BgmTrack): Boolean {
        val file = File(track.path)
        val size = file.length()
        check(file.isFile && size in 1..MAX_AUDIO && file.extension.lowercase() in formats) {
            "音频缺失、格式不支持或超过 512 MiB"
        }
        val sha = file.fingerprint()
        val item = JSONObject().put("name", track.name).put("sha", sha).put("size", size)
            .put("ext", file.extension.lowercase()).put("favorite", track.favorite)
            .put("volume", track.defaultVolume).put("fade", track.fadeOutSec)
        val plan = json("/prepare", item)
        if (plan.optBoolean("existing")) return true
        val missing = plan.getJSONArray("missing")
        if (missing.length() != 0) {
            val row = missing.getJSONObject(0)
            var pos = row.getLong("offset")
            require(row.getString("sha256") == sha && pos in 0 until size && pos % CHUNK == 0L)
            RandomAccessFile(file, "r").use { input ->
                input.seek(pos)
                while (pos < size) {
                    val chunk = ByteArray(minOf(size - pos, CHUNK.toLong()).toInt())
                    input.readFully(chunk)
                    val reply = JSONObject(String(exchange("/audio/" + sha, chunk, pos), Charsets.UTF_8))
                    pos += chunk.size
                    require(reply.getLong("offset") == pos)
                }
            }
        }
        return json("/save", item).getBoolean("existing")
    }

    suspend fun audioFile(item: JSONObject): File = audioDownload.withLock {
        val sha = item.getString("sha")
        val size = item.getLong("size")
        val ext = item.getString("ext")
        require(digestFormat.matches(sha) && ext in formats && size in 1..MAX_AUDIO)
        val cache = File(context.cacheDir, "bkcut-library")
        check(cache.isDirectory || cache.mkdirs()) { "无法创建音频暂存目录" }
        cache.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86400000L }
            ?.forEach { it.delete() }
        val part = File(cache, "$sha.part")
        RandomAccessFile(part, "rw").use { output ->
            var pos = resumableAudioOffset(output.length(), size)
            output.setLength(pos)
            output.seek(pos)
            while (pos < size) {
                val end = minOf(pos + CHUNK, size)
                output.write(exchange("/audio/" + sha, range = pos until end))
                pos = end
            }
        }
        if (part.fingerprint() != sha) {
            part.delete()
            error("音频校验失败，未导入")
        }
        val ready = File.createTempFile("bkcut-library-", "." + ext, context.cacheDir)
        if (!part.renameTo(ready)) {
            ready.delete()
            error("音频暂存失败")
        }
        ready
    }
}

internal fun resumableAudioOffset(bytes: Long, size: Long): Long =
    if (bytes !in 0..size) 0L else if (bytes == size) bytes else bytes - bytes % CHUNK

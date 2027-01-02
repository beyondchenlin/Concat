// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.security.MessageDigest
import java.util.UUID

// BKMT1 is separate from public work tables. Paths, queue data and account state are never transported.
internal object PersonalPackage {
    private val magic = "BKMT1\n".toByteArray()
    private val extensions = "mp4 mkv mov m4v webm jpg png jpeg webp gif heic avif bmp mp3 wav m4a flac aac ogg opus".split(" ")
    private val allowed = MaterialWorkTable.KEYS.minus(setOf("audio", "cover", "state"))
    private val privateFields = listOf("label", "category", "note", "noMedia", "noCover", "origins", "review")
    private val keyPattern = Regex("(DY|KS|IG|XHS|LOCAL)-[A-Za-z0-9_-]{1,180}")
    private fun transfer(input: InputStream, output: OutputStream?, size: Long): ByteArray {
        val checksum = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        var left = size
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            check(n > 0) { "包内文件提前结束" }
            checksum.update(buf, 0, n)
            output?.write(buf, 0, n)
            left -= n
        }
        return checksum.digest()
    }

    internal fun clean(fields: JSONObject, site: MaterialSite): JSONObject = JSONObject().apply {
        for (k in allowed) {
            if (!fields.has(k) || fields.isNull(k)) continue
            val v = fields.optString(k)
            when (k) {
                "shareLink" -> MaterialWorkTable.shortPath(v, site)?.let { put(k, it) }
                "profile", "url" -> {
                    val public = v.substringBefore('?').substringBefore('#')
                    if (runCatching { MaterialSite.permitted(java.net.URL(public), site.pageDomains) }.getOrDefault(false)) put(k, public)
                }
                else -> put(k, v)
            }
        }
    }

    fun write(items: List<MaterialItem>, stream: OutputStream) {
        require(items.size in 1..10000)
        var total = 0L
        var meta = 0
        DataOutputStream(stream.buffered()).use { out ->
            out.write(magic)
            for (m in items) {
                require(m.key.matches(keyPattern))
                val fields = clean(m.row, m.site)
                for (k in privateFields) if (m.personal.has(k)) fields.put(k, m.personal.getString(k))
                val parts = JSONArray()
                val files = m.assets()
                require(files.size <= 256)
                for ((kind, f) in files) {
                    val ext = when {
                        kind == "media" && f.extension.equals("img", ignoreCase = true) -> MaterialSync.imageExtension(f)
                        kind in listOf("media", "audio") -> f.extension.lowercase()
                        else -> "jpg"
                    }
                    require(ext in extensions && f.length() in 1L..2147483648L) { "文件类型或大小不支持迁移" }
                    total += f.length()
                    require(total <= 8589934592L) { "所选原件超过 8 GiB，请分批迁移" }
                    parts.put(JSONObject().put("kind", kind).put("size", f.length()).put("ext", ext))
                }
                val row = JSONObject().put("key", m.key).put("draft", m.studyDraft).put("star", m.favorite)
                    .put("fields", fields).put("parts", parts).toString().toByteArray()
                meta += row.size
                require(row.size <= 1048576 && meta <= 33554432)
                out.writeInt(row.size)
                out.write(row)
                files.forEachIndexed { i, entry ->
                    out.write(entry.second.inputStream().use { transfer(it, out, parts.getJSONObject(i).getLong("size")) })
                }
            }
            out.writeInt(0)
        }
    }

    data class Record(val key: String, val row: JSONObject, val flags: JSONObject, val draft: String, val star: Boolean)
    class Batch : Closeable {
        val rows = mutableListOf<Record>()
        val files = mutableListOf<File>()
        override fun close() { files.forEach { it.delete() }; files.clear() }
        fun commit(store: MaterialStore) = synchronized(store.downloads) { synchronized(store) {
            check(rows.none { store.activeTransfer(it.key) }) { "作品正在下载，请稍后导入" }
            store.imports.requireReady()
            val writer = store.prefs.edit()
            // Keep the private fields in the same durable commit as their material.
            for (r in rows) {
                check(!store.prefs.contains("item:"+r.key) && !store.prefs.contains("work:"+r.key)) { "素材库已变化，取消导入" }
                writer.putString("work:"+r.key, r.row.toString()).putString("item:"+r.key, r.row.toString())
                    .putString("personal:"+r.key, r.flags.toString())
                if (r.draft.isNotEmpty()) writer.putInt(ImportJournal.STAMP, ImportJournal.PENDING).putString(ImportJournal.DRAFT + r.key, r.draft)
                if (r.star) writer.putInt(ImportJournal.STAMP, ImportJournal.PENDING).putBoolean(ImportJournal.STAR + r.key, true)
            }
            store.commitImported(writer)
            files.clear()
            store.syncState.touch(rows.map {it.key},"publicRev","privateRev","draftRev","lifecycleRev")
        }}
    }

    // An interrupted preview must never reserve the next import's filename.
    // Only the committed row selects its images. Keep old fixed names readable.
    internal fun newImage(row: JSONObject, kind: String): String {
        require(kind in listOf("thumb", "cover", "avatar") && !row.has("importImage.$kind"))
        val name = "import-$kind-${UUID.randomUUID()}.jpg"
        row.put("importImage.$kind", name)
        return name
    }

    // Publish the replacement only after writing and validating it. The
    // download transaction merges this field into both the work and item.
    internal fun replaceImage(dir: File, key: String, data: JSONObject, kind: String, write: (File) -> Unit) {
        require(kind in listOf("thumb", "cover", "avatar") && key.matches(keyPattern))
        val temp = File.createTempFile("cache-", ".part", dir)
        try {
            write(temp)
            val target = File(dir, "$key.$kind")
            check(temp.length() > 0)
            java.nio.file.Files.move(temp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            data.put("importImage.$kind", target.name)
        } finally {
            temp.delete()
        }
    }

    internal fun image(dir: File, key: String, row: JSONObject, kind: String): File? {
        val name = row.optString("importImage.$kind", "$key.$kind")
        if (name != "$key.$kind" && !name.matches(Regex("import-$kind-[0-9a-f-]{36}[.]jpg"))) return null
        return File(dir, name).takeIf { it.isFile }
    }

    fun read(store: MaterialStore, stream: InputStream): Batch {
        val seen = hashSetOf<String>()
        val batch = Batch()
        var total = 0L
        var meta = 0
        try {
            DataInputStream(stream.buffered()).use { input ->
                check(ByteArray(6).also { input.readFully(it) }.contentEquals(magic)) { "请选择 BK CUT 个人迁移包" }
                while (true) {
                    val n = input.readInt()
                    if (n == 0) break
                    require(n in 1..1048576 && seen.size < 10000)
                    meta += n
                    require(meta <= 33554432)
                    val record = JSONObject(String(ByteArray(n).also { input.readFully(it) }, Charsets.UTF_8))
                    val key = record.getString("key")
                    require(key.matches(keyPattern) && seen.add(key))
                    val site = requireNotNull(MaterialSite.fromCode(key.substringBefore('-')))
                    val skip = store.prefs.contains("item:$key") || store.prefs.contains("work:$key")
                    val draft = record.getString("draft")
                    require(draft.length <= 20000)
                    val fields = record.getJSONObject("fields")
                    val row = clean(fields, site).put("site", site.labelZh).put("id", key.substringAfter('-'))
                    val flags = JSONObject().put("offline", "1")
                    for (k in privateFields) if (fields.has(k)) flags.put(k, fields.optString(k))
                    val parts = record.getJSONArray("parts")
                    require(parts.length() <= 256)
                    val media = JSONArray()
                    var bytes = 0L
                    for (i in 0 until parts.length()) {
                        val part = parts.getJSONObject(i)
                        val size = part.getLong("size")
                        val kind = part.getString("kind")
                        val ext = part.getString("ext")
                        require(kind in listOf("media", "audio", "thumb", "cover", "avatar") && ext in extensions)
                        require(size in 1L..2147483648L)
                        total += size
                        require(total <= 8589934592L)
                        val digest = if (skip) transfer(input, null, size) else {
                            val name = if (kind in listOf("media","audio")) "asset-"+UUID.randomUUID()+".$ext" else newImage(row, kind)
                            val f = File(store.mediaRoot, name)
                            check(f.createNewFile()) { "同名文件已存在，取消导入" }
                            batch.files.add(f)
                            if (kind == "media") { media.put(JSONObject().put("file", name).put("bytes", size)); bytes += size }
                            if (kind == "audio") { require(!row.has("audioPath")); row.put("audioPath", f.absolutePath) }
                            f.outputStream().use { transfer(input, it, size) }
                        }
                        require(digest.contentEquals(ByteArray(32).also { input.readFully(it) })) { "文件校验失败，未导入" }
                    }
                    if (skip) continue
                    if (media.length() > 0) {
                        row.put("bytes", bytes)
                        if (media.length() > 1 || row.optString("mediaType") in setOf("单图","图片","图集","轮播","图文"))
                            row.put("album", media).put("pageCount", media.length())
                        else row.put("file", media.getJSONObject(0).getString("file"))
                    }
                    batch.rows.add(Record(key, row, flags, draft, record.optBoolean("star")))
                }
                require(input.read() == -1 && seen.isNotEmpty())
            }
            return batch
        } catch (e: Throwable) { batch.close(); throw e }
    }
}

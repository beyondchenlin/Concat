// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONObject
import java.io.File
import java.util.UUID

/** One same-volume rename publishes all pages together. No path from a page or a manifest is executed. */
internal class DownloadFiles(private val root: File, id: String) {
    init { require(UUID.fromString(id).toString() == id) }
    val stage = File(root, ".pending-$id")
    val target = File(root, "original-$id")

    fun prepare() {
        if (target.exists() || !stage.mkdir()) throw MaterialReasonException("无法创建下载目录，请检查存储空间", pauseBatch = true)
    }

    fun discardStage() {
        if (!stage.isDirectory || stage.canonicalFile.parentFile != root.canonicalFile ||
            stage.canonicalFile.name != stage.name) return
        stage.listFiles()?.forEach {
            if (it.isFile && (
                it.name.matches(Regex("video[.]mp4|p(?:[1-9][0-9]?|100)[.](?:mp4|img)")) ||
                it.name.startsWith("ytdlp_out.") ||
                (it.name.startsWith("bkcut-cookies-") && it.name.endsWith(".txt"))
            )) it.delete()
        }
        stage.delete()
    }

    fun publish(key: String, item: JSONObject) {
        val site = MaterialSite.fromCode(item.getString("site"))
        require(site != null && key == site.code + "-" + item.getString("id"))
        require(stage.exists() != target.exists())
        val current = if (target.exists()) target else stage
        require(current.isDirectory && current.canonicalFile == File(root.canonicalFile, current.name))
        val pages = item.optJSONArray("album")
        val count = pages?.length() ?: 1
        require(count in 1..100 && (pages == null) == item.has("file"))
        require(pages == null || item.getInt("pageCount") == count)
        var total = 0L
        repeat(count) { index ->
            val row = pages?.getJSONObject(index) ?: item
            val ext = if (pages == null || row.getBoolean("video")) "mp4" else "img"
            val name = if (pages == null) "video.mp4" else "p${index + 1}.$ext"
            val bytes = row.getLong("bytes")
            val file = File(current, name)
            require(row.getString("file") == "${target.name}/$name" && bytes > 0 &&
                file.canonicalFile == File(current.canonicalFile, name) && file.completeOriginal(bytes))
            total += bytes
        }
        require(current.list()?.size == count && total == item.getLong("bytes"))
        if (current == stage && (target.exists() || !stage.renameTo(target)))
            throw MaterialReasonException("原片已验证，保存中断，请核对原片")
    }
}

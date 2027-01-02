// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import android.util.AtomicFile
import app.concat.editor.ConcatApplication
import app.concat.editor.material.*
import app.concat.editor.ui.editor.CopyBook
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal fun fullKey(flags: Set<Char>, direction: String): String {
    require(direction in setOf("upload","download","both"))
    val scope = "pcbmo".filter { it in flags && (it != 'o' || 'm' in flags) }
    require(scope.isNotEmpty())
    return "full:$scope:$direction"
}

internal fun CopyBook.privateDrafts(includeHistory: Boolean = true) = rows.filterNot {
    it.external || it.key in hidden || it.rowId in hidden || it.key in excluded ||
        (!includeHistory && it.automatic)
}

// Keep a partial album or damaged file for individual review.
internal fun JSONObject.hasOriginalOnDisk(root: File): Boolean {
    fun exists(name: String) = name.isNotBlank() && File(root, name).exists()
    if (exists(optString("file"))) return true
    val album = optJSONArray("album") ?: return false
    return (0 until album.length()).any { i ->
        exists(album.optJSONObject(i)?.optString("file") ?: album.optString(i))
    }
}

private fun ConcatApplication.inbox() = File(noBackupFilesDir, "copy-inbox")
internal fun ConcatApplication.finishInbox(id: String) {
    require(id.matches(Regex("[a-f0-9]{64}")))
    AtomicFile(File(inbox(), "$id.json")).delete()
}
internal fun ConcatApplication.inboxRows(): List<JSONObject> =
    inbox().listFiles().orEmpty().filter { it.name.matches(Regex("[a-f0-9]{64}\\.json")) }
        .sortedByDescending { it.lastModified() }.map { file ->
            val draft = JSONObject(file.readText())
            draft.put("id", file.nameWithoutExtension).put("name", draft.getString("text").take(64))
                .put("size",file.length()).put("inbox",true)
        }

internal suspend fun ConcatApplication.inventory(flags: String): JSONObject {
    val data = JSONObject()
    if ('c' in flags) {
        val copies = JSONArray()
        for (project in api.listProjects()) {
            val file = File(project.path, ".bkcut-copy-recent.json")
            if (!file.isFile) continue
            check(file.canonicalFile.parentFile == File(project.path).canonicalFile && file.length() <= 16L*1024*1024)
            CopyBook.decode(file.readText()).privateDrafts(includeHistory = false).forEach { d ->
                copies.put(JSONObject().put("text",d.text).put("group",d.group).put("episode",d.episode))
            }
        }
        // Pending copies are local-only and must never be forwarded to another server.
        data.put("c",copies)
        data.put("pending",JSONArray(inboxRows().map { it.getString("id") }))
    }
    if ('b' in flags) data.put("b",JSONArray().apply {
        bgmLibrary.tracks.value.forEach { t ->
            put(JSONObject().put("trackId",t.id).put("path",t.path).put("name",t.name).put("favorite",t.favorite)
                .put("volume",t.defaultVolume).put("fade",t.fadeOutSec))
        }
    })
    if ('m' in flags) data.put("m",JSONArray().apply {
        val root = materials.mediaRoot.canonicalFile.toPath()
        val state = materials.state.value
        val blocked = JSONArray(state.trash.map { it.key })
        state.allWorks.forEach { item ->
            if (item.personal.has("trashed") || materials.activeTransfer(item.key) ||
                ('o' in flags && !item.hasCompleteOriginal() &&
                    (item.isClearedMedia || item.row.hasOriginalOnDisk(materials.mediaRoot)))) {
                blocked.put(item.key)
                return@forEach
            }
            val files = JSONArray()
            if ('o' in flags && item.hasCompleteOriginal()) {
                for ((role,file) in item.assets()) if (role == "media") {
                    require(file.canonicalFile.toPath().startsWith(root))
                    files.put(file.absolutePath)
                }
            }
            // Keep paths, credentials and private fields out of the inventory.
            val fields = JSONObject()
            for (k in listOf("title","author","caption","duration","width","height","likes","comments","shares"))
                if (item.row.has(k)) fields.put(k,item.row.optString(k))
            put(JSONObject().put("key",item.key).put("fields",fields).put("files",files))
        }
        data.put("blockedMaterials", blocked)
    })
    return data
}

internal fun ConcatApplication.importAdditions(rows: JSONArray): String {
    var added=0
    var pending=0
    for (i in 0 until rows.length()) {
        try {
            val row=rows.getJSONObject(i)
            val id=row.getString("id")
            val data=row.getJSONObject("data")
            val files=row.getJSONArray("files")
            when(row.getString("kind")) {
                "c" -> {
                    require(id.matches(Regex("[a-f0-9]{64}")))
                    val dir=inbox().apply { mkdirs() }
                    val file=AtomicFile(File(dir,"$id.json"))
                    if(file.baseFile.isFile) continue
                    val out=file.startWrite()
                    try { out.write(data.toString().toByteArray());file.finishWrite(out) }
                    catch(e:Exception){file.failWrite(out);throw e}
                    pending++
                }
                "b" -> {
                    val tracks = bgmLibrary.tracks.value
                    val local = tracks.firstOrNull { it.id == "cloud-$id" }
                    if (local?.matchesCloudAudio(data) == true || tracks.any { it.sameCloudTrack(data) }) continue
                    val file = File(files.getString(0))
                    check(file.length() == data.getLong("size") && file.syncHash() == data.getString("sha"))
                    if (!bgmLibrary.restoreCloudTrack(id, file, data, local)) continue
                }
                "m" -> materials.addCloudMaterial(id,data,files,row.optBoolean("supplement"))
                else -> error("不可识别的类别")
            }
            added++
        } catch (_:Exception) { /* Keep successful entries. A fresh plan retries only missing entries. */ }
    }
    return "已新增 $added 项，跳过或失败 ${rows.length()-added} 项" +
        if(pending>0) "。其中 $pending 条文案已放入「文案 → 云同步 → 待导入」。" else ""
}

private fun MaterialStore.addCloudMaterial(key:String,data:JSONObject,files:JSONArray,supplement:Boolean) {
    check(data.getString("key")==key)
    val site=MaterialSite.entries.single { it.code==key.substringBefore('-') }
    val before=if(supplement) checkNotNull(itemByKey(key)) else null
    check(before==null || (!before.personal.has("trashed") && !before.isClearedMedia &&
        !before.row.hasOriginalOnDisk(mediaRoot) && files.length()>0))
    val row=JSONObject((before?.row ?: data.getJSONObject("fields")).toString())
        .put("site",site.labelZh).put("id",key.substringAfter('-')).put("key",key)
        .put("state","仅清单")
    val staged=mutableListOf<File>()
    try {
        val album=JSONArray()
        for (i in 0 until files.length()) {
            val source=File(files.getString(i))
            val ext=source.extension.lowercase()
            val video=ext in setOf("mp4","webm")
            require(video || ext in setOf("jpg","jpeg","png","webp"))
            MaterialSync.validate(source, if(video)"video" else "image")
            val file=File(mediaRoot,"asset-${UUID.randomUUID()}.$ext")
            staged.add(file)
            source.copyTo(file)
            album.put(JSONObject().put("file",file.name).put("bytes",file.length())
                .put("sha256",file.syncHash()).put("video",video))
        }
        if(staged.isNotEmpty()) {
            for (keyToRemove in listOf("file","album","sha256","pageCount","imageCount")) row.remove(keyToRemove)
            val first=album.getJSONObject(0)
            if(staged.size==1 && first.getBoolean("video"))
                row.put("file",first.getString("file")).put("sha256",first.getString("sha256")).put("mediaType","视频")
            else row.put("album",album).put("pageCount",album.length())
                .put("imageCount",(0 until album.length()).count { !album.getJSONObject(it).getBoolean("video") })
                .put("mediaType",if(album.length()==1)"单图" else "图集")
            row.put("bytes",staged.sumOf { it.length() }).put("state","已下载")
        }
        synchronized(downloads) { synchronized(this) {
            imports.requireReady()
            check(!activeTransfer(key))
            if(before!=null) check(itemByKey(key)===before && !before.personal.has("trashed") &&
                !before.isClearedMedia && !before.row.hasOriginalOnDisk(mediaRoot))
            else check(itemByKey(key)==null && !prefs.contains("work:$key") &&
                !prefs.contains("item:$key") && !prefs.contains("personal:$key"))
            val writer=prefs.edit().putString("work:$key",row.toString()).putString("item:$key",row.toString())
            if(before!=null) {
                val flags=JSONObject(before.personal.toString())
                flags.remove("noMedia")
                flags.remove("offline")
                writer.putString("personal:$key",flags.toString())
            }
            try { if(before!=null) commitRestoredOriginal(key,writer) else commitImported(writer) } finally {
                if (prefs.getString("item:$key",null)==row.toString()) staged.clear()
            }
        } }
    } finally { staged.forEach { it.delete() } }
}

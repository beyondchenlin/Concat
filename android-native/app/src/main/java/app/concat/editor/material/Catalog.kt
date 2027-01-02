// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import app.concat.editor.concat
import app.concat.editor.export.ExportState
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal fun MaterialItem.assets(): List<Pair<String,File>> = buildList {
    localFile?.let { add("media" to it) }
    albumFiles.forEach { add("media" to it) }
    coverFile?.let { add("cover" to it) }
    thumbFile?.let { add("thumb" to it) }
    avatarFile?.let { add("avatar" to it) }
    if (audioLocalPath.isNotEmpty()) add("audio" to File(audioLocalPath))
}
internal fun MaterialItem.space() = assets().sumOf { it.second.length() }
internal fun MaterialItem.age() = (System.currentTimeMillis() - personal.optLong("trashed", System.currentTimeMillis())).coerceAtLeast(0L) / 86400000L
internal fun sizeText(n: Long) = when {
    n < 1024 -> "$n B"
    n < 1048576 -> String.format(Locale.ROOT, "%.1f KB", n / 1024.0)
    else -> String.format(Locale.ROOT, "%.2f MB", n / 1048576.0)
}
internal val catalogSort = listOf("最近收录","下载","发布","点赞","收藏数","评论","播放","文件大小","本机占用","时长","最近查看")
private val metrics = mapOf("下载" to "time", "发布" to "published", "点赞" to "likes", "收藏" to "favorites", "收藏数" to "favorites",
    "评论" to "comments", "播放" to "views", "文件大小" to "bytes", "粉丝" to "followers", "分享" to "shares",
    "宽" to "width", "高" to "height", "帧率" to "fps")
private val comparison = Regex("(.+?)(>=|<=|=|>|<)(.+)")
internal fun MaterialItem.number(label: String): Double {
    val value = when (label) {
        "收录","最近收录" -> row.optDouble("observed", savedAt.toDouble())
        "最近查看" -> personal.optDouble("viewed",-1.0)
        "本机占用" -> space().toDouble()
        "时长" -> row.optDouble("duration",-1000.0) / 1000
        "分辨率" -> minOf(row.optDouble("height",-1.0),row.optDouble("width",-1.0))
        else -> row.optString(metrics[label] ?: "").replace(",","").toDoubleOrNull() ?: -1.0
    }
    return if (label in listOf("收录","最近收录","下载","发布","最近查看") && value > 0 && value < 1e11) value * 1000 else value
}
internal fun MaterialItem.matchesCatalog(scope: String, terms: String): Boolean {
    fun flag(name: String): Boolean? = when (name) {
        "有视频" -> downloaded && !isAlbum && row.optString("mediaType") != "音频"
        "图文", "图集" -> isAlbum || row.optString("mediaType") in setOf("图集","图文","轮播","单图","图片")
        "完整图集" -> isAlbum && downloaded && albumFiles.size==row.optInt("pageCount",albumFiles.size)
        "独立封面" -> coverFile != null
        "预览" -> thumbFile != null
        "曾查看" -> number("最近查看") > 0
        "公共音频" -> audioLocalPath.isNotEmpty() && File(audioLocalPath).isFile
        "有封面" -> coverFile != null || thumbFile != null
        "仅信息" -> !downloaded && space()==0L
        "待下载" -> !downloaded && site != MaterialSite.LOCAL && !personal.has("noMedia") && !personal.has("offline")
        "待核对" -> needsReview()
        "已清理" -> personal.has("noMedia") || personal.has("noCover")
        "已删原片" -> personal.has("noMedia")
        "已删除" -> !downloaded && isClearedMedia
        "已删封面" -> personal.has("noCover")
        "本地收藏", "收藏" -> favorite
        "学习稿" -> studyDraft.isNotBlank()
        "有笔记" -> personal.optString("note").isNotBlank()
        "有音频" -> audioLocalPath.isNotEmpty() || row.optString("mediaType")=="音频"
        "已下载" -> downloaded
        else -> null
    }
    if (flag(scope)==false) return false
    if (terms.isBlank()) return true
    val aspect = when { width<=0 || height<=0 -> ""; width>height -> "横屏"; height>width -> "竖屏"; else -> "方形" }
    val text = listOf(key, originalCaption, author, authorId, studyDraft, aspect, personal.optString("note"),
        personal.optString("label"),personal.optString("category"),row.optString("tags"),row.optString("state"),
        row.optString("music"),row.optString("mediaType"),row.optString("description")).joinToString(" ")
    val links = row.optString("url")+" "+profileUrl
    val components by lazy { links.split(Regex("[^\\p{L}\\p{N}_-]+")) }
    val words=terms.trim().split(Regex("\\s+"))
    if(!Origins.accepts(personal,words))return false
    return words.all { word ->
        if(Origins.term(word)!=null)return@all true
        val term=word.removePrefix("-")
        val test=comparison.matchEntire(term)
        val hit=if(test==null) flag(term) ?: (text.contains(term,true) || (links.contains(term,true) &&
            (term.any { it in "/.=" } || components.any { it.equals(term,true) }))) else {
            val (label,op,raw)=test.destructured
            var v=number(label)
            val day=if (raw.length==10 && '-' in raw) runCatching { java.time.LocalDate.parse(raw).toEpochDay() }.getOrNull() else null
            if(day!=null && v>=0) v=kotlin.math.floor((v+28800000)/86400000)
            val n=day?.toDouble() ?: raw.toDoubleOrNull() ?: Double.NaN
            if (raw=="?") v<0 else v>=0 && when(op) { ">=" -> v>=n; "<=" -> v<=n; ">" -> v>n; "<" -> v<n; else -> v==n }
        }
        hit != word.startsWith("-")
    }
}

internal data class CatalogPlan(val action:String, val rows:List<MaterialItem>, val files:Set<File>, val size:Long, val skipped:List<String>) {
    val summary: String get() = "$action · "+rows.size+" 条 · 可释放 "+sizeText(size)+" · 跳过 "+skipped.size+" 条 "+skipped.take(2).joinToString("、")
}

internal suspend fun MaterialStore.prepare(action:String, chosen:List<MaterialItem>):CatalogPlan = withContext(Dispatchers.IO) {
    val app = context.concat
    val root = mediaRoot.canonicalFile
    val all = state.value.allWorks + state.value.trash
    val counts = all.flatMap { it.assets() }.groupingBy { it.second.canonicalFile }.eachCount()
    val paths = app.api.listProjects().map { it.path } + app.quickProjects.entries.value.map { it.project.path }
    val music = app.bgmLibrary.tracks.value.map { File(it.path).canonicalFile }.toSet()
    val skip = mutableListOf<String>()
    val rows = mutableListOf<MaterialItem>()
    val files = linkedSetOf<File>()
    for (item in chosen) {
        if (downloads.jobs.value.values.any { it.key==item.key }) { skip += "有关联任务"; continue }
        val targets = item.assets().filter { (kind,_) ->
            when(action) {
                "仅原片" -> kind=="media"
                "仅封面" -> kind=="cover" || kind=="thumb"
                "仅留资料" -> kind in listOf("media","cover")
                "删除并留档" -> kind != "thumb" || item.site == MaterialSite.LOCAL
                "缩略图" -> kind=="thumb" && item.coverFile?.isFile==true
                "恢复" -> false
                else -> true
            }
        }.map { it.second }
        if (targets.isEmpty() && action !in listOf("移入回收站","彻底删除","删除并留档","恢复")) { skip+="无可清理文件";continue }
        if (targets.any { it.canonicalFile != it.absoluteFile || !it.canonicalFile.toPath().startsWith(root.toPath()) ||
                counts[it.canonicalFile]!=1 || it.canonicalFile in music }) { skip+="共享或外部文件"; continue }
        if (targets.isNotEmpty()) {
            val check = app.api.request(JSONObject().put("method","material.analyze").put("action","references")
                .put("task", java.util.UUID.randomUUID().toString()).put("files",JSONArray(targets.map { it.absolutePath }))
                .put("projects",JSONArray(paths)).put("root",app.projectsDir.absolutePath)) as JSONObject
            val used = check.getJSONArray("projects")
            if(used.length()>0){skip += "工程引用 "+used.getString(0);continue}
        }
        if (action!="移入回收站") files.addAll(targets)
        rows.add(item)
    }
    CatalogPlan(action,rows,files,files.sumOf { it.length() },skip)
}

private fun MaterialStore.keepThumbnail(item: MaterialItem): String? {
    item.thumbFile?.takeIf { it.isFile && it.length() > 0 }?.let { return it.name }
    val generated = JSONObject()
    for (file in listOfNotNull(item.coverFile, item.localFile, item.albumFiles.firstOrNull())) {
        val video = file == item.localFile || (file != item.coverFile &&
            (file.extension.lowercase() in setOf("mp4","webm","mov","m4v") ||
                item.row.optJSONArray("album")?.optJSONObject(0)?.optBoolean("video") == true))
        try {
            PersonalPackage.replaceImage(mediaRoot, item.key, generated, "thumb") { target ->
                if (video) writeThumbnailFromVideo(file, target) else writeThumbnailFromImage(file, target)
            }
            return generated.getString("importImage.thumb")
        } catch (_: Exception) {
            // A stale or unreadable cover can still be replaced from the original.
        }
    }
    return null
}

internal suspend fun MaterialStore.execute(plan: CatalogPlan): String = withContext(Dispatchers.IO) {
    val second = prepare(plan.action, plan.rows)
    check(second.rows.size==plan.rows.size && second.files==plan.files && second.size==plan.size) { "工程引用或文件发生变化，请重新检查" }
    synchronized(downloads) {
        synchronized(this@execute) {
            imports.requireReady()
            val ui = state.value
            check(!ui.busy && context.concat.exports.state.value !is ExportState.Running) { "有正在运行的任务，请稍后再试" }
            val live = (ui.allWorks + ui.trash).associateBy { it.key }
            val editor = prefs.edit()
            val drafts = studyPrefs.edit()
            val stars = favPrefs.edit()
            for (item in plan.rows) {
                val key = item.key
                check(live[key] === item && downloads.jobs.value.values.none { it.key==key }) { "作品已更新，请重新选择" }
                val flags = JSONObject(item.personal.toString())
                editor.remove("queue:$key")
                val archive = plan.action == "删除并留档" && item.site != MaterialSite.LOCAL
                val thumb = if (archive || plan.action in listOf("仅原片","仅留资料")) keepThumbnail(item) else null
                when (plan.action) {
                    "移入回收站" -> flags.put("trashed",System.currentTimeMillis())
                    "恢复" -> { flags.remove("trashed");flags.put("offline","1") }
                    "彻底删除", "删除并留档" -> {
                        editor.remove("item:$key").remove("work:$key").remove("personal:$key")
                        if (archive) {
                            val row = MaterialWorkTable.sanitizeForShare(item.row)
                            row.remove("cover")
                            thumb?.let { row.put("importImage.thumb", it) }
                            editor.putString("work:$key", row.toString())
                            editor.putString("personal:$key", JSONObject().put("noMedia","1").put("noCover","1")
                                .put("archivedLocal",true).toString())
                        }
                        editor.remove(ImportJournal.DRAFT + key).remove(ImportJournal.STAR + key)
                        drafts.remove(key)
                        stars.remove(key)
                        continue
                    }
                    else -> {
                        val clearMedia = plan.action in listOf("仅原片","仅留资料")
                        val clearCover = plan.action in listOf("仅封面","仅留资料")
                        if (clearMedia) flags.put("noMedia","1")
                        if (clearCover) flags.put("noCover","1")
                        for (prefix in listOf("item:","work:")) {
                            val row = JSONObject(prefs.getString(prefix+key,null) ?: continue)
                            if (clearMedia) {
                                row.remove("album");row.remove("file")
                                row.put("importImage.thumb",thumb)
                            }
                            if (clearCover) row.remove("importImage.cover")
                            if (plan.action in listOf("仅封面","缩略图")) row.remove("importImage.thumb")
                            editor.putString(prefix+key,row.toString())
                        }
                    }
                }
                editor.putString("personal:$key",flags.toString())
            }
            val pending=prefs.getStringSet("cleanup",emptySet()).orEmpty().toMutableSet()
            pending.addAll(plan.files.map { it.absolutePath })
            check(editor.putStringSet("cleanup",pending).commit()) { "无法提交索引，已保留文件" }
            if(plan.action in listOf("移入回收站","恢复","彻底删除","删除并留档"))syncState.touch(plan.rows.map{it.key},"lifecycleRev")
            val ok=drafts.commit() and stars.commit()
            var released=0L
            val remaining = pending.toMutableSet()
            for(f in plan.files) {
                val bytes=f.length()
                if(f.delete()) {released+=bytes;remaining.remove(f.absolutePath)}
            }
            prefs.edit().putStringSet("cleanup",remaining).commit()
            reload()
            check(ok) { "未能完整保存私人信息" }
            "已处理 "+plan.rows.size+" 条 · 跳过 "+plan.skipped.size+" 条 · 已释放 "+sizeText(released)+if(released<plan.size)" · 部分文件未清理" else ""
        }
    }
}
internal fun MaterialStore.organize(items:List<MaterialItem>,values:Map<String,String> = emptyMap(),star:Boolean? = null) = synchronized(this) {
    imports.requireReady()
    val editor=prefs.edit()
    for (m in items) {
        check(itemByKey(m.key)===m) { "作品已更新，请重新选择" }
        val flags=JSONObject(m.personal.toString())
        for((k,v) in values) if(items.size==1 || k!="note" && v.isNotBlank()) flags.put(k,v.trim().limitUnits(if(k=="note")20000 else 2000))
        editor.putString("personal:"+m.key,flags.toString())
        star?.let { editor.putInt(ImportJournal.STAMP,ImportJournal.PENDING).putBoolean(ImportJournal.STAR+m.key,it) }
    }
    commitImported(editor)
    syncState.touch(items.map {it.key},"privateRev")
}

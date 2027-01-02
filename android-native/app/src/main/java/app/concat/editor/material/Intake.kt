// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.OpenableColumns
import java.util.UUID
import android.util.Xml
import app.concat.editor.concat
import app.concat.editor.export.ExportState
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

internal object Origins {
    val labels = linkedMapOf("批次" to "batch","关键词" to "keyword","排序" to "order","方案" to "plan","任务" to "task",
        "推荐" to "recommended","评分" to "score","原因" to "reason","来源时间" to "at","文件" to "file")
    fun column(h:String):String? = when(h) {
        "batchId","来源批次" -> "batch"
        "命中关键词","matchedKeyword","matched_keyword" -> "keyword"
        "来源排序","排序来源","sortMode" -> "order"
        "planId" -> "plan"
        "taskId","taskName" -> "task"
        "sourceAt","来源采集时间","collectedAt" -> "at"
        "work_url","作品地址","分享链接","链接","视频链接" -> "url"
        "work_title" -> "title"
        "platform" -> "site"
        "作品ID","视频ID" -> "id"
        "creator_nickname","作者" -> "author"
        "profile_url" -> "profile"
        "标签" -> "tags"
        else -> (labels[h] ?: h.takeIf { it in labels.values })?.takeUnless { it=="file" }
    }
    fun valid(s:JSONObject):Boolean {
        if (s.optString("recommended") !in setOf("","true","false")) return false
        if (s.has("score") && s.optDouble("score") !in 0.0..100.0) return false
        return labels.values.all { key ->
            val v=s.optString(key)
            v.length<=256 && v.none { it.isISOControl() }
        }
    }
    fun read(flags:JSONObject):List<JSONObject> {
        val a=runCatching { JSONArray(flags.optString("origins","[]")) }.getOrNull() ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }
    fun manual(batch:String,keyword:String="",order:String="") = JSONObject()
        .put("batch",batch.trim()).put("keyword",keyword.trim()).put("order",order.trim())
    fun clean(s:JSONObject) = JSONObject().apply {
        for(k in labels.values) s.optString(k).trim().takeIf { it.isNotEmpty() }?.let { put(k,it) }
    }
    fun attach(flags:JSONObject,source:JSONObject) {
        val s=clean(source)
        require(valid(s)) { "来源字段或推荐评分无效" }
        val list=read(flags).toMutableList()
        val old=list.find { row -> listOf("batch","keyword","order","file").all { row.optString(it)==s.optString(it) } }
        if(old!=null) s.keys().forEach { old.put(it,s.getString(it)) }
        else {
            require(list.size<256) { "单条作品最多保留 256 条来源" }
            list.add(s)
        }
        flags.put("origins",JSONArray(list).toString())
    }
    fun term(t:String):Pair<String,String>? {
        if('=' !in t) return null
        val key=labels[t.substringBefore('=')] ?: return null
        val value=t.substringAfter('=')
        return key to when(value){"是","推荐"->"true";"否","不推荐"->"false";"未标记"->"";else->value}
    }
    fun accepts(flags:JSONObject, words:List<String>):Boolean {
        val q=words.mapNotNull(::term)
        return q.isEmpty() || read(flags).any { row ->
            q.all { (k,v) ->
                if(k=="batch" && row.optString(k).length==64 && v.length>=12) row.optString(k).startsWith(v,true)
                else if(k in setOf("batch","recommended","score")) row.optString(k).equals(v,true)
                else row.optString(k).contains(v,true)
            }
        }
    }
    fun describe(s:JSONObject,short:Boolean=false) = labels.mapNotNull { (label,key) ->
        s.optString(key).takeIf { it.isNotEmpty() }?.let {
            val value=if(short && key in setOf("file","batch") && it.length==64) it.take(12) else it
            "$label=$value"
        }
    }.joinToString(" ")
}

internal fun MaterialItem.needsReview() = personal.optString("review") in setOf("1","conflict") ||
    (!downloaded && !personal.has("noMedia") && (row.has("file") || row.has("album")))

internal class Intake {
    private data class Entry(val row:JSONObject,val flags:JSONObject,var draft:String,var star:Boolean)
    private data class Part(val name:String,val size:Long,val digest:String)
    private val expected=linkedMapOf<String,List<Part>>()
    private val media=linkedMapOf<String,Uri>()
    private val entries=linkedMapOf<String,Entry>()
    private fun expect(key:String,info:JSONObject) {
        val pages=info.optJSONArray("pages") ?: info.optJSONArray("album")
        val parts=if(pages!=null) {
            if(pages.length() !in 1..256) return
            (0 until pages.length()).map { i ->
                val p=pages.getJSONObject(i)
                val name=p.optString("file").ifBlank { (i+1).toString().padStart(3,'0')+"."+p.optString("ext") }
                Part(name.substringAfterLast('/'),p.optLong("bytes"),p.optString("sha256"))
            }
        } else {
            val recovery=info.optString("recovery")
            val name=info.optString("file").ifBlank {
                when {
                    recovery.length==8 -> "$key.restored-$recovery.mp4"
                    info.optBoolean("alternate") -> "$key.source.mp4"
                    else -> "$key.mp4"
                }
            }
            listOf(Part(name.replace('\\','/').substringAfterLast('/'),info.optLong("bytes"),info.optString("sha256")))
        }
        if(parts.all { it.size>0 }) expected[key]=parts
    }
    private fun attachable(store:MaterialStore):Map<String,List<Part>> {
        val all=store.state.value
        val live=all.allWorks.associateBy { it.key }
        val blocked=all.trash.map { it.key }.toSet()
        return expected.filter { (key,parts) ->
            val m=live[key]
            key in entries && key !in blocked && m?.downloaded!=true && m?.personal?.has("noMedia")!=true &&
                m?.row?.has("file")!=true && m?.row?.has("album")!=true &&
                entries[key]?.flags?.has("noMedia")!=true && parts.all { it.name in media }
        }
    }
    private fun copyParts(store:MaterialStore,parts:List<Part>,written:MutableList<File>,used:MutableSet<String>):JSONObject {
        val album=JSONArray()
        for(part in parts) {
            require(used.add(part.name)) { "同一原件匹配多个作品，请分批选择" }
            val file=File(store.mediaRoot,"asset-"+UUID.randomUUID()+"."+part.name.substringAfterLast('.').lowercase())
            check(file.createNewFile())
            written.add(file)
            val digest=MessageDigest.getInstance("SHA-256")
            val input=store.context.contentResolver.openInputStream(requireNotNull(media[part.name]))
            requireNotNull(input).use { src ->
                file.outputStream().use { dst ->
                    var total=0L
                    val buf=ByteArray(65536)
                    while(true) {
                        val n=src.read(buf)
                        if(n<0)break
                        total+=n
                        require(total<=part.size) { "原件大小超过记录值" }
                        digest.update(buf,0,n)
                        dst.write(buf,0,n)
                    }
                    require(total==part.size) { "旧原件不完整，未导入" }
                    dst.fd.sync()
                }
            }
            val hash=digest.digest().joinToString("") { "%02x".format(it) }
            require(part.digest.isEmpty() || hash.equals(part.digest,true)) { "旧原件摘要不匹配，未导入" }
            album.put(JSONObject().put("file",file.name).put("bytes",part.size))
        }
        val item=JSONObject().put("bytes",parts.sumOf { it.size })
        return if(parts.size==1 && parts[0].name.substringAfterLast('.').lowercase() !in setOf("jpg","jpeg","png","webp","gif","heic","avif","bmp"))
            item.put("file",album.getJSONObject(0).getString("file"))
        else item.put("album",album).put("pageCount",parts.size)
    }
    val taskBatch = java.util.UUID.randomUUID().toString()
    val links=linkedMapOf<String,String>()
    private var duplicates=0
    private var skipped=0
    private val keyPattern=Regex("(DY|KS|XHS|IG|LOCAL)-[a-zA-Z0-9_-]{1,180}")
    fun preview(store:MaterialStore):String {
        val all=store.state.value
        val known=(all.allWorks+all.trash).map { it.key }.toSet()
        val new=entries.keys-known
        val ready=attachable(store)
        val review=new.count { it !in ready && entries[it]?.flags?.has("review")==true }
        val short=links.keys.count { it !in entries }
        return "新增 "+new.size+" 条 · 已有 "+(entries.size-new.size)+" 条 · 重复 $duplicates 行 · 跳过 $skipped 条 · 待核对 $review 条 · 待解析 $short 条 · 匹配原件 "+ready.values.sumOf { it.size }+"/"+media.size+" 个"
    }
    private fun add(key:String,raw:JSONObject,file:String,personal:JSONObject=JSONObject(),draft:String="",review:Boolean=false,
                    sources:List<JSONObject> = emptyList()) {
        require(entries.size+duplicates+skipped<10000) { "请每次导入不超过一万条" }
        if(!key.matches(keyPattern) || personal.optLong("trash")>0 || personal.has("trashed") ||
            (raw.optString("id").isNotBlank() && raw.optString("id")!=key.substringAfter('-'))) {skipped++;return}
        val site=requireNotNull(MaterialSite.fromCode(key.substringBefore('-')))
        val row=MaterialWorkTable.sanitizeForShare(raw).put("site",site.labelZh).put("id",key.substringAfter('-'))
        for(k in listOf("cover","audio","state")) row.remove(k)
        if(site!=MaterialSite.LOCAL) row.put("url",MaterialWorkTable.cleanWorkUrl(row)) else row.remove("url")
        val old=entries[key]
        val e=old ?: Entry(row,JSONObject().put("offline","1"),draft,false)
        if(old!=null) {
            duplicates++
            row.keys().forEach { if (!e.row.has(it)) e.row.put(it,row.get(it)) }
        }
        if(draft.isNotEmpty()) e.draft=draft
        if(review) e.flags.put("review","1")
        e.star=e.star || personal.optBoolean("star")
        for(k in listOf("label","note","category","noCover","noMedia")) {
            val v=personal.optString(k)
            if(v!="" && v!="false") e.flags.put(k,if(v=="true")"1" else v)
        }
        val from=personal.optJSONArray("sources")
        if(from!=null) for(i in 0 until from.length()) Origins.attach(e.flags,from.getJSONObject(i))
        for(src in Origins.read(personal)) Origins.attach(e.flags,src)
        for(src in sources.ifEmpty { listOf(JSONObject()) }) {
            val s=Origins.clean(src)
            if(file.isNotEmpty()) {
                s.put("file",file)
                if(!s.has("batch")) s.put("batch",file)
            }
            if(s.length()>0) Origins.attach(e.flags,s)
        }
        entries[key]=e
    }
    fun collect(text:String,batch:String,keyword:String,order:String) {
        require(text.length<=65536)
        val tag=Origins.manual(batch.ifBlank { "采集-"+System.currentTimeMillis() },keyword,order)
            .put("at",System.currentTimeMillis().toString())
        for(match in MaterialSourceParser.LINK_RE.findAll(text)) {
            if(links.size==50) break
            val p=runCatching { MaterialSourceParser(match.value) }.getOrNull()
            if(p==null || p.isProfile || p.publicDownloadLink().isBlank()){skipped++;continue}
            val slot=p.workKey.ifBlank { p.publicDownloadLink() }
            if(links.containsKey(slot)){duplicates++;continue}
            links[slot]=p.page.toString()
            if(p.workKey.isNotEmpty()){
                val row=JSONObject().put("id",p.workId).put("site",p.site.labelZh).put("url",p.publicDownloadLink())
                    .put("title",p.site.labelZh+"作品 "+p.workId)
                add(p.workKey,row,"",sources=listOf(tag))
            }
        }
        require(links.isNotEmpty()) { "没有可收录的作品链接，主页请在平台窗口批选" }
        origin=tag
    }
    var origin=JSONObject()
        private set
    private fun table(data:ByteArray,file:String) {
        val parsed=MaterialWorkTable.readSharePackage(data.inputStream())
        for((key,row) in parsed.items) {
            add(key,row,file,sources=parsed.origins[key].orEmpty())
            if (key in entries) MaterialWorkTable.cleanWorkUrl(row).takeIf { it.isNotBlank() }?.let { links[key] = it }
        }
        for (link in parsed.pendingLinks) {
            if (links.put(link, link) != null) duplicates++
        }
        skipped+=parsed.rejected;duplicates+=parsed.duplicates
    }
    private fun database(context:Context,data:ByteArray,file:String) {
        val f=File.createTempFile("read-",".db",context.cacheDir)
        try {
            f.writeBytes(data)
            SQLiteDatabase.openDatabase(f.path,null,SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
                db.rawQuery("SELECT work_key,metadata,media,personal,draft,queued IS NOT NULL OR review IS NOT NULL FROM works LIMIT 10001",null).use { c ->
                    while(c.moveToNext()){
                        val row=JSONObject(c.getString(1) ?: "{}")
                        val media=JSONObject(c.getString(2) ?: "{}")
                        expect(c.getString(0),media)
                        media.keys().forEach { row.put(it,media.get(it)) }
                        add(c.getString(0),row,file,JSONObject(c.getString(3) ?: "{}"),c.getString(4).orEmpty(),c.getInt(5)!=0 || !c.isNull(2))
                    }
                }
            }
        }finally{ SQLiteDatabase.deleteDatabase(f) }
    }
    private fun xml(data:ByteArray,file:String) {
        val parser=Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL,false)
        parser.setInput(data.inputStream(),"UTF-8")
        val grouped=linkedMapOf<String,MutableMap<String,String>>()
        while(parser.next()!=XmlPullParser.END_DOCUMENT){
            if(parser.eventType!=XmlPullParser.START_TAG || parser.name!="string")continue
            val name=parser.getAttributeValue(null,"name") ?: continue
            val key=name.substringAfter(':')
            val kind=if(':' in name) name.substringBefore(':') else "draft"
            if(!key.matches(keyPattern)||kind !in setOf("work","item","draft","personal","missing","queue","review"))continue
            grouped.getOrPut(key){mutableMapOf()}[kind]=parser.nextText()
        }
        for((key,m) in grouped){
            val row=JSONObject(m["work"] ?: "{}")
            val media=JSONObject(m["item"] ?: "{}")
            expect(key,media)
            media.keys().forEach { row.put(it,media.get(it)) }
            add(key,row,file,JSONObject(m["personal"] ?: "{}"),m["draft"].orEmpty(),
                media.has("bytes")||media.has("file")||media.has("album")||m.keys.any { it in setOf("missing","queue","review") })
        }
    }
    private fun json(data:ByteArray,file:String) {
        val doc=JSONObject(String(data,Charsets.UTF_8).removePrefix("\uFEFF"))
        val rows=doc.optJSONArray("materials") ?: doc.optJSONArray("works") ?: doc.getJSONArray("items")
        val queue=doc.optJSONArray("download_queue") ?: JSONArray()
        val pending=(0 until queue.length()).map { queue.optString(it) }.toSet()
        for(i in 0 until rows.length()){
            val row=rows.getJSONObject(i)
            if(doc.has("materials")){
                val key=row.getString("key")
                val fields=row.optJSONObject("fields") ?: JSONObject()
                if(row.optString("local_path").isNotBlank()){
                    val part=JSONObject(fields.toString()).put("file",row.getString("local_path"))
                    val tail=row.optJSONArray("album_tail")
                    if(tail!=null && tail.length()>0){
                        val sizes=fields.optString("albumSizes").split(",")
                        val pages=JSONArray()
                        for(i in 0..tail.length())pages.put(JSONObject().put("file",if(i==0) row.getString("local_path") else tail.getString(i-1)).put("bytes",sizes.getOrNull(i)))
                        part.put("album",pages)
                    }
                    expect(key,part)
                }
                add(key,fields,file,JSONObject(fields.toString()).put("star",row.optBoolean("favorite")),
                    row.optString("study_draft"),row.optString("local_path").isNotBlank()||key in pending)
            } else add(MaterialWorkTable.workKey(row),row,file)
        }
    }
    fun load(context:Context,uris:List<Uri>) {
        require(uris.size in 1..288) { "每次最多 288 个文件" }
        var total=0
        for(uri in uris){
            val name=context.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                if(it.moveToFirst())it.getString(0).orEmpty() else ""
            }.orEmpty()
            if(name.substringAfterLast('.').lowercase() in setOf("mp4","mkv","m4v","mov","webm","jpg","jpeg","png","gif","webp","heic","avif","bmp","mp3","wav","m4a","aac","flac")){
                require(media.put(name,uri)==null) { "同名原件请分批选择" }
                continue
            }
            val data=requireNotNull(context.contentResolver.openInputStream(uri)).use { input->
                val out=java.io.ByteArrayOutputStream()
                val buf=ByteArray(65536)
                while(true){
                    val n=input.read(buf)
                    if(n<0)break
                    total+=n
                    require(out.size()+n<=33554432 && total<=67108864) { "单文件上限 32 MiB，请分批导入" }
                    out.write(buf,0,n)
                }
                out.toByteArray()
            }
            val file=MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            val head=String(data,0,minOf(100,data.size),Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
            when {
                head.startsWith("SQLite format 3")->database(context,data,file)
                head.startsWith("<")->xml(data,file)
                head.startsWith("{")->json(data,file)
                else->table(data,file)
            }
        }
        require(entries.isNotEmpty() || links.isNotEmpty()) { "没有可导入的作品" }
    }
    fun commit(store:MaterialStore):String=synchronized(store.downloads) { synchronized(store) {
        check(entries.keys.none {store.activeTransfer(it)}) {"请等待作品下载完成"}
        store.imports.requireReady()
        val all=store.state.value
        val live=all.allWorks.associateBy { it.key }
        val blocked=all.trash.map { it.key }.toSet()
        val index=store.prefs.edit()
        // collect() indexes anonymous links by their public path. Values may still
        // contain transient query parameters and must not be stored.
        val pending = links.keys.filter { it !in entries && MaterialWorkTable.shortPath(it) != null }
        store.savePendingLinks(index, pending)
        var added=0;var merged=0
        val ready=attachable(store)
        val written=mutableListOf<File>()
        val used=mutableSetOf<String>()
        var indexed=false
        var total=0L
        try {
        for((key,e) in entries){
            if(key in blocked) continue
            val m=live[key]
            if(m==null){
                index.putString("work:$key",e.row.toString())
                index.putString("personal:$key",e.flags.toString())
                added++
            }else{
                val flags=JSONObject(m.personal.toString())
                for(src in Origins.read(e.flags)) Origins.attach(flags,src)
                for(name in listOf("note","label","category")) if(!flags.has(name)&&e.flags.has(name)) flags.put(name,e.flags.get(name))
                index.putString("personal:$key",flags.toString())
                val row=JSONObject(store.prefs.getString("work:$key","{}")!!)
                MaterialWorkTable.shareLink(e.row)?.let { row.put("shareLink",it) }
                e.row.keys().forEach { if(!row.has(it)) row.put(it,e.row.get(it)) }
                index.putString("work:$key",row.toString())
                merged++
            }
            val parts=ready[key]
            if(parts!=null){
                for(part in parts){
                    require(part.size in 1..(8589934592L-total)) { "原件超过 8 GiB，请分批迁移" }
                    total+=part.size
                }
                val item=copyParts(store,parts,written,used)
                val flags=JSONObject(m?.personal?.toString() ?: e.flags.toString())
                if (flags.remove("archivedLocal") != null) store.syncState.resetPrivateBase(key)
                flags.remove("noMedia")
                for(src in Origins.read(e.flags))Origins.attach(flags,src)
                if(flags.optString("review")=="1") flags.remove("review")
                index.putString("personal:$key",flags.toString())
                index.putString("item:$key",item.toString())
            }
            if(e.star) index.putInt(ImportJournal.STAMP, ImportJournal.PENDING).putBoolean(ImportJournal.STAR + key,true)
            if(e.draft.isNotBlank() && m?.studyDraft.isNullOrBlank())index.putInt(ImportJournal.STAMP, ImportJournal.PENDING).putString(ImportJournal.DRAFT + key,e.draft)
        }
        indexed=true // commit failure can still publish the in-memory map later
        store.commitImported(index)
        val counts = ImportCounts(added,merged,duplicates,skipped+entries.size-added-merged,
            links.keys.count { it !in entries })
        store.captureEvent(TaskEvent.CAPTURE,"ALL",added+merged,"离线导入",taskBatch,counts)
        "已新增 $added 条 · 合并 $merged 条 · 待解析 ${pending.size} 条 · 复制 "+written.size+" 个原件"
        } finally {
            if(!indexed)written.forEach { it.delete() }
        }
    }}
}


internal fun MaterialStore.addOrigin(chosen:List<MaterialItem>,source:JSONObject) = synchronized(this) {
    require(chosen.isNotEmpty() && Origins.clean(source).length()>0) { "请选择作品并填写批次或关键词" }
    val edit=prefs.edit()
    val stamped=Origins.clean(source).put("at",System.currentTimeMillis().toString())
    for(m in chosen) {
        check(itemByKey(m.key)===m) { "作品已变化，请重选" }
        val flags=JSONObject(m.personal.toString())
        Origins.attach(flags,stamped)
        edit.putString("personal:"+m.key,flags.toString())
    }
    check(edit.commit()) { "无法保存来源" }
    reload()
}

internal data class IntakeAudit(val pending:Set<String>,val retry:Map<File,Pair<Long,Long>>,val gone:Set<String>,
                                val unknown:Int,val bytes:Long,val reviews:Int,val reserved:Long) {
    val summary get()="待核对 $reviews 条 · 未归档 $unknown 个（"+sizeText(bytes)+"，保留）\n可用空间 "+sizeText(reserved)+
        "\n清理日志 "+pending.size+" 条 · 已完成 "+gone.size+" 条 · 可重试 "+retry.size+" 个文件（"+sizeText(retry.values.sumOf { it.first })+"）"
}

internal suspend fun MaterialStore.audit():IntakeAudit {
    val app=context.concat
    val root=mediaRoot.canonicalFile
    val all=state.value.allWorks+state.value.trash
    val referenced=all.flatMap { it.assets() }.map { it.second.canonicalFile }.toMutableSet()
    for(m in all) {
        val row=m.row
        for(k in listOf("file","audioPath")) {
            val v=row.optString(k)
            if(v.isNotEmpty()) referenced+=if(k=="file") File(root,v).canonicalFile else File(v).canonicalFile
        }
        row.optJSONArray("album")?.let { a ->
            for(i in 0 until a.length()) {
                val v=a.optJSONObject(i)?.optString("file") ?: a.optString(i)
                if(v.isNotBlank())referenced+=File(root,v).canonicalFile
            }
        }
    }
    referenced.addAll(app.bgmLibrary.tracks.value.map { File(it.path).canonicalFile })
    val pending=prefs.getStringSet("cleanup",emptySet()).orEmpty().toSet()
    val gone=mutableSetOf<String>()
    val retry=mutableMapOf<File,Pair<Long,Long>>()
    val projects=app.api.listProjects().map { it.path } + app.quickProjects.entries.value.map { it.project.path }
    for(path in pending){
        val f=File(path)
        if(f.canonicalFile!=f.absoluteFile || !f.toPath().startsWith(root.toPath())) continue
        if(!f.exists()){gone+=path;continue}
        if(!f.isFile || f in referenced)continue
        val response=app.api.request(JSONObject().put("method","material.analyze").put("action","references")
            .put("task",java.util.UUID.randomUUID().toString()).put("files",JSONArray(listOf(path)))
            .put("projects",JSONArray(projects)).put("root",app.projectsDir.absolutePath)) as JSONObject
        if(response.getJSONArray("projects").length()==0)retry[f]=f.length() to f.lastModified()
    }
    var unknown=0
    var bytes=0L
    for(f in root.walkTopDown().onEnter { it.absoluteFile==it.canonicalFile && !it.name.startsWith(".pending-") }){
        if(f.isFile && f.canonicalFile !in referenced && f.absolutePath !in pending){unknown++;bytes+=f.length()}
    }
    return IntakeAudit(pending,retry,gone,unknown,bytes,all.count { it.needsReview() },root.usableSpace)
}

internal suspend fun MaterialStore.recover(check: IntakeAudit):String {
    val before=state.value
    val now=audit()
    return synchronized(downloads) {
    synchronized(this) {
        check(!state.value.busy && downloads.jobs.value.none { it.value.live || it.value.ready!=null } &&
            context.concat.exports.state.value !is ExportState.Running) { "有任务正在运行" }
        check(before===state.value){ "素材库发生变化，请重新核对" }
        check(now.pending==check.pending && now.gone==check.gone && now.retry==check.retry) { "文件或任务发生变化，请重新核对" }
        val keep=now.pending.toMutableSet()
        keep.removeAll(now.gone)
        var count=0
        for((f,stamp) in now.retry) {
            if(f.canonicalFile==f && (f.length() to f.lastModified())==stamp && f.delete()) {
                keep.remove(f.absolutePath)
                count++
            }
        }
        check(prefs.edit().putStringSet("cleanup",keep).commit()) { "未能保存恢复结果，请重新检查" }
        reload()
        "核销 "+now.gone.size+" 条 · 清理 $count 个文件 · 未归档文件已保留"
    }
}

}

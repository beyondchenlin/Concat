// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import app.concat.editor.generation.*
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

internal val workKey=Regex("(DY|KS|XHS|IG|LOCAL)-[A-Za-z0-9_-]{1,160}")
internal fun String.syncDigest()=sha().lowercase()
internal fun mergeText(local:String,remote:String,base:String):Pair<String,Boolean> = when {
    local==remote || remote.syncDigest()==base -> local to false
    local.syncDigest()==base -> remote to false
    else -> "<<<<<<< 本机\n$local\n=======\n$remote\n>>>>>>> 另一端" to true
}
internal val privateText=Regex("""(?i)(?:xsec_token|xsec_source|sessionid(?:_ss)?|passToken|web_session|cookie|authorization)\s*[:=]|https?://\S*[?#]|file://|content://|\b[a-z]:[\\/]|\\\\[^\\]|(?:^|\s)/(?:data|users|storage|mnt|home|var|private|sdcard)/""")
internal fun JSONObject.syncPublic(site:MaterialSite)=PersonalPackage.clean(this,site).also { fields ->
    fields.keys().asSequence().toList().forEach { k->
        val v=fields.optString(k)
        if(privateText.containsMatchIn(v) || k in listOf("noMedia","noCover","offline","sha256","bytes","albumSizes","state","audio","cover") ||
            v.contains("xsec_token=") || v.startsWith("/") || v.contains(":\\") ||
            (v.contains("://") && k !in setOf("url","profile")) ||
            (site==MaterialSite.LOCAL && k in setOf("url","profile")))fields.remove(k)
    }
}
internal fun JSONArray.objects()=List(length()){getJSONObject(it)}
internal fun MaterialItem.wire():JSONObject {
    val obj=JSONObject().put("key",key).put("public",row.syncPublic(site)).put("studyDraft",studyDraft)
        .put("favorite",favorite).put("trashed",personal.has("trashed"))
    if(privateText.containsMatchIn(studyDraft))obj.remove("studyDraft")
    for(k in listOf("label","category","note","origins","review")){
        val v=personal.optString(k,"")
        if(!privateText.containsMatchIn(v) && !v.contains(":\\") && !v.contains("://"))obj.put(k,v)
    }
    return obj
}
internal fun JSONObject.stableDigest():String = keys().asSequence().sorted().joinToString("\n"){key->
    key+"="+(optJSONObject(key)?.stableDigest()?:optString(key))
}.syncDigest()

internal fun verifyPages(pages:List<JSONObject>){
    require(pages.size in 1..100)
    var total=0L
    for((index,page) in pages.withIndex()){
        val size=page.getLong("bytes")
        require(size in 1..WORK && hashPattern.matches(page.getString("sha256")) && page.getInt("index")==index)
        if(page.str("ext") in setOf("jpg","jpeg","png","webp"))require(size<=48L*1024*1024)
        total+=size
        require(total<=WORK)
    }
}
// A retained cursor may expire without changing the library. Draft and note
// hashes are still the per-key merge bases for all surviving rows.
internal fun JSONObject.beginFullPull(library:String) {
    if(str("libraryId")!=library)put("bases",JSONObject())
}
internal class MaterialSync(val client:MaterialSyncClient){
    val store=client.g.app.materials
    private val sync=store.syncState
    private val id=client.pin+"-"+client.device.str("account")
    private val peer get()=sync.snapshot().child("devices").child(id)
    private fun savePeer(block:(JSONObject)->Unit)=sync.edit{block(it.child("devices").child(id))}
    private val stage=File(store.mediaRoot,".sync-stage").apply{mkdirs()}
    private fun all()=store.state.value.let {it.allWorks+it.trash}
    private fun previews(rows:List<JSONObject>):Map<String,File>{
        val local=all().associateBy {it.key}
        val hashes=rows.flatMap{row->
            val existing=local[row.str("key")]
            if (existing?.archivedLocally == true) return@flatMap emptyList<String>()
            val images=row.optJSONObject("previews")
            listOf("cover","thumb","avatar").mapNotNull{role->
                if(existing!=null && (existing.isClearedCover || PersonalPackage.image(store.mediaRoot,existing.key,existing.row,role)!=null))null
                else images?.optJSONObject(role)?.str("sha256")
            }
        }
            .filter{hashPattern.matches(it)}.distinct()
        val files=mutableMapOf<String,File>()
        try{for(batch in hashes.chunked(64)){
            try { client.previews(batch){hash,input,size->
                val file=File(stage,"$hash.preview")
                try {
                    val digest=file.outputStream().use{input.copyExact(it,size)}
                    if(digest==hash && runCatching{validate(file,"image")}.isSuccess)files[hash]=file
                }finally{if(!files.containsKey(hash))file.delete()}
            }}catch(e:Refusal){if(e.status!=404)throw e}
        }
        return files
        }catch(e:Exception){files.values.forEach{it.delete()};throw e}
    }
    private fun apply(rows:List<JSONObject>,db:JSONObject,seen:MutableSet<String>){
        val previews=previews(rows)
        val observed=rows.asSequence().flatMap{r->
            sequenceOf("publicRev","privateRev","draftRev","lifecycleRev","purgedRev")
                .mapNotNull{r.optJSONObject(it)}.map{HybridClock.read(it)}
        }.maxOrNull()
        val staged=mutableListOf<File>()
        try {
          synchronized(store.downloads){synchronized(store){
            store.imports.requireReady()
            val live=all().associateBy {it.key}
            if(observed!=null)sync.edit{state->
                if(observed>HybridClock.read(state.optJSONObject("clock")))state.put("clock",observed.json())
            }
            val state=sync.snapshot()
            state.child("devices").child(id).requireCurrentBases(db)
            val revisions=state.child("revisions")
            val publicToSend=mutableSetOf<String>()
            val writer=store.prefs.edit()
            var count=0
            for(r in rows){
                val key=r.getString("key")
                require(workKey.matches(key))
                check(!store.activeTransfer(key)){"下载中，稍后继续同步"}
                seen.add(key)
                val existing=live[key]
                if (existing?.archivedLocally == true) continue
                val base=db.child("bases").child(key)
                if(r.optBoolean("purged")){
                    if(existing!=null) {
                        db.child("blocked").put(key,existing.wire().stableDigest())
                        db.child("blockedEdit").put(key,state.child("userEdits").optString(key))
                        if(HybridClock.read(db.child("tombstoneAcked").optJSONObject(key))!=HybridClock.read(r.optJSONObject("purgedRev")))
                            db.child("purged").put(key,r.getJSONObject("purgedRev"))
                    }
                    base.put("baseRev",r.getLong("changeSeq"))
                    continue
                }
                db.child("blocked").remove(key)
                db.child("blockedEdit").remove(key)
                db.child("purged").remove(key)
                val site=MaterialSite.fromCode(key.substringBefore('-'))?:continue
                val row=existing?.row?.copyJson()?:JSONObject()
                val flags=existing?.personal?.copyJson()?:JSONObject()
                val rev=revisions.child(key)
                fun newer(tag:String)=HybridClock.read(r.optJSONObject(tag))>=HybridClock.read(rev.optJSONObject(tag))
                val public=r.getJSONObject("public").syncPublic(site)
                if(!newer("publicRev") && existing!=null && existing.row.syncPublic(site).stableDigest()!=public.stableDigest())publicToSend.add(key)
                for(k in public.keys()){
                    val v=public.str(k)
                    if(v.isNotEmpty() && (v!="未识别博主"||row.str(k).isBlank()) && (newer("publicRev")||row.str(k).isBlank()))row.put(k,v)
                }
                val backup=StringBuilder()
                fun text(field:String,local:String,tag:String):String {
                    if(privateText.containsMatchIn(local)||r.optBoolean(if(field=="studyDraft")"draftLocalOnly" else "noteLocalOnly"))return local
                    val remote=r.str(field)
                    val (full,conflict)=mergeText(local,remote,base.optString(tag,"".syncDigest()))
                    base.put(tag,remote.syncDigest())
                    if(conflict || full.length>20000){flags.put("review","conflict");backup.appendLine(field).appendLine(full)}
                    return full.limitUnits()
                }
                val draft=text("studyDraft",existing?.studyDraft.orEmpty(),"baseDraftSha")
                flags.put("note",text("note",flags.str("note"),"baseNoteSha"))
                if(backup.isNotEmpty()){
                    val dir=File(sync.dir,"conflict-backups").apply{mkdirs()}
                    File(dir,"$key-${now()}-${UUID.randomUUID()}.txt").outputStream().use{it.write(backup.toString().toByteArray());it.fd.sync()}
                }
                if(r.str("review")=="conflict")flags.put("review","conflict")
                if(newer("privateRev"))flags.put("category",r.str("category"))
                val favorite=when(HybridClock.read(r.optJSONObject("privateRev")).compareTo(HybridClock.read(rev.optJSONObject("privateRev"))).coerceIn(-1,1)){
                    0-> r.optBoolean("favorite") || existing?.favorite==true
                    1->r.optBoolean("favorite")
                    else->existing?.favorite==true
                }
                for(k in listOf("label","origins")){
                    val l=flags.str(k)
                    val other=r.str(k)
                    if(k=="origins" && (l.startsWith("[") || other.startsWith("["))){
                        fun origins(raw:String)=runCatching{JSONArray(raw).objects().associateBy{it.stableDigest()}}.getOrDefault(emptyMap())
                        val a=origins(l);val b=origins(other);val prior=origins(base.str(k))
                        val merged=(a+b).filterKeys{it !in prior || (it in a && it in b)}
                        flags.put(k,JSONArray(merged.values.toList()).toString())
                    }else{
                        fun split(v:String)=v.split(',','，','、','\n').filter{it.isNotBlank()}.toSet()
                        val a=split(l);val b=split(other);val prior=split(base.str(k))
                        flags.put(k,(a.union(b)-(prior-(a intersect b))).joinToString("、"))
                    }
                    base.put(k,other)
                }
                val dirty=existing!=null && existing.wire().stableDigest()!=base.str("local")
                if(r.optBoolean("trashed")){
                    if(!dirty && newer("lifecycleRev"))flags.put("trashed",now())
                }else if(newer("lifecycleRev")||r.optLong("changeSeq")>base.optLong("baseRev"))flags.remove("trashed")
                val files=r.getJSONObject("previews")
                for(kind in listOf("cover","thumb","avatar")){
                    if(flags.has("noCover")||PersonalPackage.image(store.mediaRoot,key,row,kind)!=null)continue
                    val src=previews[files.optJSONObject(kind)?.str("sha256")]?:continue
                    row.remove("importImage.$kind")
                    val dest=File(store.mediaRoot,PersonalPackage.newImage(row,kind))
                    staged.add(dest)
                    src.copyTo(dest)
                }
                writer.putString("work:$key",row.toString()).putString("item:$key",row.toString())
                    .putString("personal:$key",flags.toString())
                    .putInt(ImportJournal.STAMP,ImportJournal.PENDING)
                    .putString(ImportJournal.DRAFT+key,draft).putBoolean(ImportJournal.STAR+key,favorite)
                count++
                base.put("previews",r.getJSONObject("previews"))
                base.put("draftLocalOnly",r.optBoolean("draftLocalOnly")).put("noteLocalOnly",r.optBoolean("noteLocalOnly"))
                base.put("baseRev",r.getLong("changeSeq")).put("media",r.getJSONObject("media"))

            }
            if(count>0)store.commitImported(writer)
            staged.clear()
            val latest=all().associateBy{it.key}
            for(r in rows){
                val key=r.str("key")
                val item=latest[key]?:continue
                if (item.archivedLocally) continue
                val base=db.child("bases").child(key)
                val local=item.wire()
                // A row merged with unsent local edits must still be eligible for push.
                base.put("local",local.stableDigest())
                if(!r.optBoolean("purged")){
                    val expected=local.copyJson()
                    for(k in listOf("studyDraft","label","origins","category","note","favorite","trashed")){
                        if(k=="studyDraft" && r.optBoolean("draftLocalOnly") || k=="note" && r.optBoolean("noteLocalOnly"))continue
                        if(local.has(k))expected.put(k,r.opt(k))
                    }
                    base.put("local",if(key in publicToSend)"" else expected.stableDigest())
                }
            }
          }}
        }finally{
            if(store.imports.ready)staged.forEach {it.delete()}
            previews.values.forEach{it.delete()}
        }
    }
    private fun pull(reset:Boolean=false):Long{
        val db=peer
        val last=if(reset)0 else db.optLong("lastSyncedCursor")
        val previous=db.str("libraryId")
        val priorKeys=db.child("bases").keys().asSequence().toSet()
        val seen=mutableSetOf<String>()
        var after=0L
        var to=-1L
        do {
            val query="sync/changes?sinceCursor=$last&afterSeq=$after&limit=200"+
                (if(to>=0)"&toCursor=$to" else "")+(if(previous.isNotBlank()&&!reset)"&libraryId=$previous" else "")
            val page=client.call(query)
            val library=UUID.fromString(page.getString("libraryId")).toString()
            if(to<0){
                if(reset)db.beginFullPull(library)
                to=page.getLong("toCursor")
            }else require(db.str("libraryId")==library)
            require(to==page.getLong("toCursor"))
            val rows=page.getJSONArray("changes").objects()
            for(r in rows){val seq=r.getLong("changeSeq");require(seq>after && seq<=to);after=seq}
            require(rows.isNotEmpty() || !page.optBoolean("hasMore"))
            apply(rows,db,seen)
            db.put("libraryId",library)
        }while(page.optBoolean("hasMore"))
        val edits=if(reset)sync.snapshot().child("userEdits") else JSONObject()
        if(reset)for(item in all())if(item.key !in seen && item.key in priorKeys){
            db.child("blocked").put(item.key,item.wire().stableDigest())
            db.child("blockedEdit").put(item.key,edits.optString(item.key))
        }
        if(reset)for(k in priorKeys-seen)db.child("bases").remove(k)
        db.put("lastSyncedCursor",to)
        savePeer { p ->
            p.requireCurrentBases(db)
            for(k in listOf("libraryId","lastSyncedCursor","bases","blocked","blockedEdit","purged"))p.put(k,db.opt(k))
        }
        return to
    }
    private fun metadata() {
        try{pull()}catch(e:Refusal){if(e.status!=410)throw e;pull(true)}
    }
    private fun send(ops:List<JSONObject>){
        if(ops.isEmpty())return
        val db=peer
        val ack=client.call("sync/push",JSONObject().put("libraryId",db.str("libraryId"))
            .put("sinceCursor",db.optLong("lastSyncedCursor")).put("ops",JSONArray(ops)))
        val refused=ack.optJSONArray("trashRefused")?.objects().orEmpty()
        if(refused.isNotEmpty()){
            val sent=ops.associateBy{it.str("key")}
            synchronized(store.downloads){synchronized(store){
                store.imports.requireReady()
                val writer=store.prefs.edit()
                val rev=sync.snapshot().child("revisions")
                for(entry in refused){
                    val key=entry.str("key")
                    val request=sent[key]?:continue
                    val item=store.state.value.trash.firstOrNull{it.key==key}?:continue
                    if(!item.personal.has("trashed") || !request.optBoolean("trashed"))continue
                    val current=rev.child(key).optJSONObject("lifecycleRev")
                    if(current!=null && HybridClock.read(current)!=HybridClock.read(request.optJSONObject("lifecycleRev")))continue
                    val flags=item.personal.copyJson()
                    flags.remove("trashed")
                    writer.putString("personal:$key",flags.toString())
                }
                store.commitImported(writer)
            }}
            refusedTrash+=refused.size
        }
        val target=ack.getLong("cursor")
        awaitIndex{pull()>=target}
    }
    var refusedTrash=0
        private set
    private fun awaitIndex(ready:()->Boolean){
        val start=System.nanoTime()
        var wait=150L
        while(true){
            try{if(ready())return}catch(e:Refusal){if(e.status!=503 && e.status!=429)throw e}
            check(System.nanoTime()-start<120_000_000_000L){"等待电脑完成素材索引"}
            Thread.sleep(wait)
            wait=(wait*2).coerceAtMost(2000L)
        }
    }
    fun awaitOriginal(key:String)=synchronized(monitor){
        awaitIndex{
            metadata()
            (peer.child("bases").optJSONObject(key)?.optJSONObject("media")?.optJSONArray("pages")?.length()?:0)>0
        }
    }
    private fun op(item:MaterialItem,db:JSONObject,revisions:JSONObject):JSONObject?{
        val key=item.key
        if(!workKey.matches(key) || item.archivedLocally)return null
        val row=item.wire()
        val base=db.child("bases").child(key)
        if(base.optBoolean("draftLocalOnly"))row.remove("studyDraft")
        if(base.optBoolean("noteLocalOnly"))row.remove("note")
        val blocked=db.child("blocked")
        if(blocked.has(key)){
            if(blocked.str(key)==row.stableDigest() ||
                db.child("blockedEdit").optString(key)==sync.snapshot().child("userEdits").optString(key))return null
            row.put("revive",true)
        }
        val rev=revisions.child(key)
        for(k in listOf("publicRev","privateRev","draftRev","lifecycleRev"))row.put(k,rev.optJSONObject(k)?:HybridClock(0,0,id.take(16)).json())
        row.put("baseLabel",base.str("label")).put("baseOrigins",base.str("origins"))
        return row.put("baseRev",base.optLong("baseRev")).put("baseDraftSha",base.optString("baseDraftSha","".syncDigest()))
            .put("baseNoteSha",base.optString("baseNoteSha","".syncDigest()))
    }
    fun sync(manual:Boolean){
        synchronized(monitor){
            metadata()
            if(manual){
                val (state, items) = synchronized(store) { sync.snapshot() to all() }
                val db=state.child("devices").child(id)
                val rev=state.child("revisions")
                val batch=mutableListOf<JSONObject>()
                for(item in items){
                    if(!workKey.matches(item.key))continue
                    val base=db.child("bases").child(item.key)
                    val operation=op(item,db,rev)?:continue
                    val added=JSONObject()
                    for((role,file) in item.assets().filter{it.first in listOf("thumb","avatar","cover")}){
                        if(base.optJSONObject("previews")?.has(role)==true || file.length() !in 16..10485760 ||
                            !file.canonicalFile.toPath().startsWith(store.mediaRoot.canonicalFile.toPath()))continue
                        val info=describe(file).put("role",role)
                        if(info.str("ext") !in setOf("jpg","png","webp"))continue
                        client.upload(file,info)
                        added.put(role,info)
                    }
                    if(added.length()>0)operation.put("previews",added)
                    if(added.length()>0 || item.wire().stableDigest()!=base.str("local"))batch.add(operation)
                    if(batch.size==20){send(batch);batch.clear()}
                }
                send(batch)
            }
        }
    }

    private fun install(key:String,media:JSONObject){
        val pages=media.getJSONArray("pages").objects()
        if(pages.isEmpty())return
        verifyPages(pages)
        val files=pages.mapIndexed {i,page->
            val ext=page.getString("ext")
            require(i==page.getInt("index") && ext in setOf("mp4","webm","m4a","wav","aac","mp3","flac","png","jpg","jpeg","webp"))
            val kind=when {media.str("kind")=="audio"->"audio";page.optBoolean("isVideo")->"video";else->"image"}
            if(kind=="image")require(page.getLong("bytes")<=48L*1024*1024)
            client.receive(stage,page).also{validate(it,kind)}
        }
        // Prepare the entire object outside both locks. Only one directory rename publishes all pages.
        val name="original-"+UUID.randomUUID()
        val pending=File(stage,name)
        val target=File(store.mediaRoot,name)
        check(pending.mkdir())
        val album=JSONArray()
        try {
            files.forEachIndexed{i,file->
                val ext=pages[i].getString("ext")
                val child=File(pending,"$i.$ext")
                if(files.count{it==file}>1)file.copyTo(child) else check(file.renameTo(child))
                album.put(JSONObject().put("file","$name/"+child.name).put("video",pages[i].getBoolean("isVideo"))
                    .put("bytes",child.length()).put("sha256",pages[i].getString("sha256")))
            }
            synchronized(store.downloads){synchronized(store){
                val item=store.itemByKey(key)?:return
                if(store.activeTransfer(key)||item.hasCompleteOriginal()||item.archivedLocally)return
                store.imports.requireReady()
                val flags=item.personal.copyJson()
                flags.remove("noMedia")
                flags.remove("offline")
                val row=item.row.copyJson()
                row.remove("album")
                row.remove("file")
                if(pages.size==1 && media.str("kind")!="album")row.put("file",album.getJSONObject(0).getString("file"))
                    .put("sha256",pages[0].getString("sha256"))
                else row.put("album",album).put("pageCount",pages.size)
                row.put("bytes",pages.sumOf{it.getLong("bytes")})
                val editor=store.prefs.edit().putString("personal:$key",flags.toString())
                    .putString("work:$key",row.toString()).putString("item:$key",row.toString())
                check(pending.renameTo(target))
                try{store.commitImported(editor)}
                catch(e:Exception){if(store.prefs.getString("item:$key",null)!=row.toString())target.deleteRecursively();throw e}
            }}
        }finally{pending.deleteRecursively()}
    }
    private fun sendOriginal(item:MaterialItem){
        val db=peer
        val op=op(item,db,sync.snapshot().child("revisions"))?:return
        val pages=JSONArray()
        val files=item.assets().filter{it.first=="media"}.map{it.second}
        require(files.size in 1..100 && files.sumOf{it.length()}<=WORK)
        var kind=if(item.albumFiles.isNotEmpty())"album" else "video"
        for((i,file) in files.withIndex()){
            require(file.canonicalFile.toPath().startsWith(store.mediaRoot.canonicalFile.toPath()))
            val info=describe(file)
            require(info.str("ext") in setOf("jpg","jpeg","png","webp","mp4","webm","aac","wav","flac","m4a","mp3"))
            if(info.str("role")=="audio")kind="audio"
            client.upload(file,info)
            pages.put(info.put("index",i).put("isVideo",info.str("role")=="video"))
        }
        val media=JSONObject().put("kind",kind).put("pages",pages)
        op.put("media",media)
        val previews=JSONObject()
        for((role,f)in item.assets().filter{it.first in listOf("thumb","avatar","cover")}){
            if(f.length()>10485760||!f.canonicalFile.toPath().startsWith(store.mediaRoot.canonicalFile.toPath()))continue
            val info=describe(f).put("role",role)
            if(info.str("ext") !in setOf("jpg","jpeg","png","webp"))continue
            client.upload(f,info)
            previews.put(role,info)
        }
        send(listOf(op.put("previews",previews)))
    }
    suspend fun originals(mode:Int,selected:String){
        sync(true)
        val snapshot=all().filter{!it.archivedLocally && !it.personal.has("trashed") && (selected.isEmpty()||it.key==selected)}
        for(item in snapshot){
            val key=item.key
            if(!workKey.matches(key))continue
            val db=peer
            if(db.child("blocked").has(key))continue
            val manifest=db.child("bases").optJSONObject(key)?.optJSONObject("media")
            if(mode!=0 && item.hasCompleteOriginal()){
                if(manifest?.optJSONArray("pages")?.length().let{it==null||it==0})sendOriginal(item)
                if(mode==1){
                    // Release only after an independent pull has confirmed every hash, then recheck project references.
                    val ack=peer.child("bases").optJSONObject(key)?.optJSONObject("media")?.optJSONArray("pages")?.objects()?:continue
                    val fresh=store.itemByKey(key)?:continue
                    val local=fresh.assets().filter{it.first=="media"}.map{it.second}
                    if(ack.isNotEmpty() && local.map{it.syncHash()}==ack.map{it.str("sha256")})
                        store.execute(store.prepare("仅原片",listOf(fresh)))
                }
            }else if(mode!=1 && manifest!=null && !item.hasCompleteOriginal() && (!item.isClearedMedia || selected==key)){
                install(key,manifest)
            }
        }
    }
    fun pendingPurges()=peer.child("purged").length()
    suspend fun acknowledge(clear:Boolean){
        val records=peer.child("purged")
        val keys=records.keys().asSequence().toSet()
        if(clear){
            val candidates=all().filter{!it.archivedLocally && it.key in keys && it.wire().stableDigest()==peer.child("blocked").str(it.key)}
            if(candidates.isNotEmpty())store.execute(store.prepare("彻底删除",candidates))
        }
        savePeer{p->for(key in keys){
            p.child("tombstoneAcked").put(key,records.get(key))
            p.child("purged").remove(key)
        }}
    }
    companion object {
        internal fun imageExtension(f:File):String{
            val header=ByteArray(16)
            f.inputStream().use{require(it.read(header)==16)}
            return when {
                header[0]==(-1).toByte() && header[1]==(-40).toByte() && header[2]==(-1).toByte()->"jpg"
                header.copyOf(8).contentEquals(byteArrayOf(-119,80,78,71,13,10,26,10))->"png"
                String(header,0,4)=="RIFF" && String(header,8,4)=="WEBP"->"webp"
                else->f.extension.lowercase()
            }
        }
        fun describe(f:File):JSONObject{
            val ext=imageExtension(f)
            val role=when(ext){"jpg","jpeg","png","webp"->"image";"mp4","webm"->"video";else->"audio"}
            return JSONObject().put("sha256",f.syncHash()).put("bytes",f.length()).put("role",role).put("ext",ext)
        }
        private val monitor=Any()
        private val running=ConcurrentHashMap.newKeySet<String>()
        fun onHeartbeat(g:Generation,d:JSONObject,scope:CoroutineScope){
            val pin=d.str("pin")
            val cursor=g.syncCursors[pin]?:return
            if(MaterialSyncService.activePin==pin || g.app.wifiNetwork()==null || !running.add(pin))return
            scope.launch(Dispatchers.IO){
                try{
                    val db=g.app.materials.syncState.snapshot().child("devices").child(pin+"-"+d.str("account"))
                    if(cursor!=db.optLong("lastSyncedCursor",-1) || db.str("libraryId")!=d.getJSONObject("caps").optJSONObject("materialSync")?.str("libraryId"))
                        MaterialSync(MaterialSyncClient(g,d)).sync(false)
                }catch(e:CancellationException){throw e}
                catch(e:Exception){if(e is Refusal && e.status==403)g.message.value=e.message.orEmpty()}
                finally{running.remove(pin)}
            }
        }
        fun validate(file:File,kind:String){
            if(kind=="image"){
                val o=BitmapFactory.Options().apply{inJustDecodeBounds=true}
                BitmapFactory.decodeFile(file.path,o)
                require(o.outWidth in 2..16384 && o.outHeight in 2..16384)
                o.inJustDecodeBounds=false
                o.inSampleSize=max(1,max(o.outWidth,o.outHeight)/256)
                requireNotNull(BitmapFactory.decodeFile(file.path,o)).recycle()
            }else{
                val probe=MediaMetadataRetriever()
                try{
                    probe.setDataSource(file.path)
                    require((probe.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?:0)>0)
                    if(kind=="video")requireNotNull(probe.getFrameAtTime(0)).recycle()
                }finally{probe.release()}
            }
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.util.UUID
import org.json.JSONObject

internal fun String.limitUnits(n:Int=20000):String =
    if(length<=n) this else take(if(n>0 && this[n-1].isHighSurrogate()) n-1 else n)

internal data class HybridClock(val physicalMs:Long,val logical:Long,val nodeId:String):Comparable<HybridClock> {
    override fun compareTo(other:HybridClock)=compareValuesBy(this,other,HybridClock::physicalMs,HybridClock::logical,HybridClock::nodeId)
    fun json()=JSONObject().put("physicalMs",physicalMs).put("logical",logical).put("nodeId",nodeId)
    fun next(now:Long,node:String)=HybridClock(maxOf(now,physicalMs),if(now>physicalMs) 0L else (logical+1).coerceAtMost(4294967295L),node)
    companion object {
        fun read(obj:JSONObject?,now:Long=System.currentTimeMillis())=HybridClock(
            (obj?.optLong("physicalMs")?:0L).coerceIn(0,now+300000),
            (obj?.optLong("logical")?:0L).coerceIn(0,4294967295L),obj?.optString("nodeId").orEmpty())
    }
}
internal fun JSONObject.child(key:String):JSONObject = optJSONObject(key) ?: JSONObject().also {put(key,it)}

// A pull reads a peer snapshot before making network requests. A concurrent
// restore must invalidate that snapshot before it can merge or overwrite bases.
internal fun JSONObject.requireCurrentBases(snapshot: JSONObject) {
    check(optLong("baseGeneration") == snapshot.optLong("baseGeneration")) {
        "本机已恢复原片，请重新同步"
    }
}

internal fun JSONObject.resetArchivedBase(key: String) {
    val base = optJSONObject("bases")?.optJSONObject(key) ?: return
    base.remove("baseDraftSha")
    base.remove("baseNoteSha")
    base.remove("label")
    base.remove("origins")
    put("baseGeneration", optLong("baseGeneration") + 1)
}

// All instances share a file monitor. Never acquire the store or a network connection inside edit.
internal class SyncState(context:Context) {
    val dir=File(context.noBackupFilesDir,"sync")
    private val file=AtomicFile(File(dir,"sync-state.json"))
    private fun read()=try { JSONObject(file.readFully().decodeToString()) }
        catch (e:java.io.FileNotFoundException) { if(file.baseFile.exists())throw e else JSONObject() }
    fun snapshot()=synchronized(lock){read()}
    fun edit(change:(JSONObject)->Unit)=synchronized(lock) {
        val db=read()
        change(db)
        dir.mkdirs()
        val out=file.startWrite()
        try {out.write(db.toString().toByteArray());file.finishWrite(out)}
        catch(e:Throwable){file.failWrite(out);throw e}
    }
    // Archiving discards local private data. Re-downloading must not turn those
    // empty fields into deletions of desktop text, labels or origin records.
    fun resetPrivateBase(key: String) = edit { db ->
        val devices = db.child("devices")
        for (id in devices.keys()) devices.child(id).resetArchivedBase(key)
    }
    fun touch(keys:Collection<String>,vararg facets:String) {
        if(keys.isEmpty())return
        edit { db ->
            val node=db.optString("nodeId").ifBlank { UUID.randomUUID().toString().also{db.put("nodeId",it)} }
            val clock=HybridClock.read(db.optJSONObject("clock")).next(System.currentTimeMillis(),node).json()
            db.put("clock",clock)
            for(key in keys) {
                for(facet in facets)db.child("revisions").child(key).put(facet,clock)
                // Automatic metadata refresh must not resurrect a purged work.
                if(facets.any {it=="privateRev" || it=="draftRev"})
                    db.child("userEdits").put(key,clock)
            }
        }
    }
    companion object {private val lock=Any()}
}

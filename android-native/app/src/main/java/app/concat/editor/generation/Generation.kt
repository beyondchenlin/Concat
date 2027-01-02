// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import android.media.MediaMetadataRetriever
import android.util.AtomicFile
import app.concat.editor.ConcatApplication
import app.concat.editor.material.wifiNetwork
import app.concat.editor.api.CaptionSegment
import app.concat.editor.ui.editor.EditorViewModel
import app.concat.editor.settings.autoCaptionReview
import app.concat.editor.settings.SubtitleRules
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private class CancelRequested : IllegalStateException("正在取消")
private fun JSONObject.checkActive() {
    if(str("state")=="授权失效")throw LostAuthorization()
    if(optBoolean("cancel"))throw CancelRequested()
}
internal const val DAY = 86400000L
internal fun now() = System.currentTimeMillis()
internal fun JSONObject.str(k: String) = optString(k, "")
internal fun JSONObject.copyJson() = JSONObject(toString())
internal fun JSONObject.items() = keys().asSequence().mapNotNull { optJSONObject(it) }.toList()
internal fun JSONObject.historyByDate() = optJSONObject("jobs")?.items().orEmpty().sortedByDescending { it.optLong("created") }
internal fun JSONObject.taskId() = getString("request")
internal fun JSONObject.unfinished() = str("state") in listOf("准备", "提交中", "排队中", "计算中", "接收中", "待查询", "取消中")
internal fun JSONObject.sameSource(other: JSONObject) = str("project")==other.str("project") &&
    str("timeline")==other.str("timeline") && str("source")==other.str("source")

// History retains the original payload for proofreading, even when a provider
// returned malformed word metadata. Display only the timings we can also import.
internal fun JSONObject.validatedWords(): org.json.JSONArray? {
    val words = optJSONArray("words") ?: return null
    val text = opt("text") as? String ?: return null
    var cursor = optDouble("start")
    val end = optDouble("end")
    val original = optString("originalText", text)
    if (words.length() !in 1..1024 || (text != original && !has("boundaryGroup")) ||
        !cursor.isFinite() || !end.isFinite()) return null
    val joined = StringBuilder()
    for (i in 0 until words.length()) {
        val word = words.optJSONObject(i) ?: return null
        val start = word.optDouble("start")
        val stop = word.optDouble("end")
        val token = word.opt("text") as? String ?: return null
        if (!start.isFinite() || !stop.isFinite() || start < cursor || stop <= start || stop > end ||
            token.isBlank() || token.length > 4096 || word.optBoolean("estimated")) return null
        cursor = stop
        joined.append(token)
    }
    return words.takeIf { joined.toString().trim() == original }
}

internal fun validatedSegments(payload: JSONObject, duration: Double): List<CaptionSegment> {
    val raw = payload.getJSONArray("segments")
    require(raw.length() in 1..5000) { "未识别到带有效时间的语音，可尝试转文字" }
    var end = 0.0
    return List(raw.length()) { i ->
        val item = raw.getJSONObject(i)
        val a = item.getDouble("start")
        val b = item.getDouble("end")
        val text = item.getString("text")
        require(item.str("timing")=="original" && item.opt("text") is String && a.isFinite() && b.isFinite() &&
            a>=end && b>a && b<=duration && text.length<=4096) { "分段时间缺失、重叠或超出片段，请改用转文字" }
        end=b
        val original = item.optString("originalText", text)
        CaptionSegment(a, b, text, words = item.validatedWords(), originalText = original)
    }
}

internal class Generation(val app: ConcatApplication) {
    val syncCursors=ConcurrentHashMap<String,Long>()
    val reconnect = Reconnect(this)
    val dir = File(app.noBackupFilesDir,"generation").apply { mkdirs() }
    private val ledger = AtomicFile(File(dir,"ledger.json"))
    private var readable = true
    val state = MutableStateFlow(runCatching {
        if(ledger.baseFile.exists() || File(dir,"ledger.json.bak").exists()) JSONObject(String(ledger.readFully()))
        else JSONObject()
    }.getOrElse { readable=false; JSONObject() })
    val message = MutableStateFlow(if(!readable)"无法读取网络任务记录，请检查存储空间。已暂停网络写入。" else "")
    private val running = ConcurrentHashMap.newKeySet<String>()
    private val pairing = ConcurrentHashMap<String,Pair<JSONObject,Long>>()
    val devices get() = state.value.optJSONObject("devices")?.items().orEmpty()
    private val jobs get() = state.value.optJSONObject("jobs")?.items().orEmpty()
    val records get() = state.value.historyByDate()
    fun pending(pin:String,account:String) = jobs.any {
        it.str("pin")==pin && it.str("account")==account && (it.unfinished() || it.optBoolean("ack"))
    }
    fun device(id: String) = state.value.optJSONObject("devices")?.optJSONObject(id)
    fun record(id: String) = state.value.optJSONObject("jobs")?.optJSONObject(id)
    fun wave(id: String) = File(dir,"$id.wav")

    init {
        if(readable)cleanDownloads(dir,state.value)
        app.scope.launch(Dispatchers.IO) {
            while(isActive) {
                runCatching { expire() }
                delay(60000)
            }
        }
    }

    // Publish immutable snapshots only after the journal has reached private storage.
    @Synchronized private fun commit(change: (JSONObject)->Unit) {
        check(readable) { "任务记录不可读，已暂停网络写入" }
        val next=state.value.copyJson()
        listOf("devices","jobs","defaults").forEach { if(!next.has(it))next.put(it,JSONObject()) }
        change(next)
        val out=ledger.startWrite()
        try {
            out.write(next.toString().toByteArray())
            out.fd.sync()
            ledger.finishWrite(out)
        } catch(e:Exception) { ledger.failWrite(out); throw e }
        state.value=next
    }
    fun update(id:String, change:(JSONObject)->Unit) = commit { db -> change(db.getJSONObject("jobs").getJSONObject(id)) }
    private fun stage(id:String,label:String) = update(id) {
        it.checkActive()
        it.put("state",label).remove("error")
    }
    fun saveDevice(d:JSONObject) = commit { db ->
        val saved=db.getJSONObject("devices").getJSONObject(d.str("pin"))
        check(saved.str("account")==d.str("account")) { "设备授权已变化" }
        saved.put("name",d.str("name")).put("off",d.optBoolean("off"))
    }
    internal fun revoked(pin:String,account:String) = commit { db ->
        val saved=db.getJSONObject("devices").optJSONObject(pin)
        if(saved?.str("account")==account)saved.put("revoked",true)
        db.retire(pin,account)
    }
    fun default(kind:String) = state.value.optJSONObject("defaults")?.optJSONObject(kind)
    fun setDefault(kind:String,pin:String,model:String) = commit {
        val device=it.getJSONObject("devices").optJSONObject(pin)
        check(device!=null && !device.optBoolean("off") && !device.optBoolean("revoked")) { "请重新选择可用的电脑" }
        it.getJSONObject("defaults").put(kind,JSONObject().put("pin",pin).put("model",model))
    }
    fun forget(pin:String) = commit {
        val removed=it.getJSONObject("devices").remove(pin) as? JSONObject
        if(removed!=null)it.retire(pin,removed.str("account"))
        val defaults=it.getJSONObject("defaults")
        defaults.keys().asSequence().toList().filter { k -> defaults.getJSONObject(k).str("pin")==pin }.forEach(defaults::remove)
    }
    private fun client(d: JSONObject): Desktop {
        check(!d.optBoolean("off")) { "电脑已停用" }
        return Desktop(d.getString("host"),d.getString("pin"),Credentials.read(d),
            checkNotNull(app.wifiNetwork()) { "请先连接电脑所在的 Wi-Fi" })
    }
    private fun clientFor(t:JSONObject):Desktop {
        val d=device(t.str("pin"))
        if(d==null || d.str("account")!=t.str("account") || d.optBoolean("revoked"))throw LostAuthorization()
        return client(d)
    }
    suspend fun connect(host:String, pair:Boolean, expectedPin:String?=null):String = withContext(Dispatchers.IO) {
        pairing.entries.removeIf { it.value.second<=now() }
        val address=endpoint(host)
        require(!address.endsWith(":17423")) { "这是同步库地址，请在「同步连接」配对" }
        val network=checkNotNull(app.wifiNetwork()) { "请先连接电脑所在的 Wi-Fi" }
        val pin=Desktop(address,"",wifi=network).identify()
        check(expectedPin==null || expectedPin==pin) { "电脑证书与二维码不一致，已停止连接" }
        check(network==app.wifiNetwork()) { "Wi-Fi 已变化，请重新连接" }
        val prior=device(pin)
        if(prior!=null && !prior.optBoolean("revoked")) {
            try {
                test(prior.copyJson().put("host",address),previousHost=prior.str("host"))
                return@withContext ""
            } catch(e:Refusal) {
                if(!pair || !authorizationFailure(e))throw e
            }
        }
        check(pair) { "这台电脑尚未配对，请先核对身份" }
        val remote=Desktop(address,pin,wifi=network)
        val info=remote.call("info")
        check(info.getInt("version")==1) { "服务版本不兼容" }
        val secret=ByteArray(32).also { SecureRandom().nextBytes(it) }.hex()
        val digest=secret.sha()
        val name=android.os.Build.MODEL.replace(Regex("[^A-Za-z0-9 _.-]"),"_").take(32)
        val req=JSONObject().put("name",name).put("digest",digest)
        val nonce=remote.call("pair","POST",req.toString().toByteArray()).getString("nonce")
        val code=(pin+digest+nonce).sha().take(16)
        val d=JSONObject().put("pin",pin).put("host",address).put("name",info.getString("name").take(64))
            .put("account",digest).put("key",Credentials.wrap(pin,secret))
        pairing[code]=d to now()+120000
        code
    }
    suspend fun confirm(code:String) {
        val (d,deadline)=pairing[code] ?: error("请重新配对")
        check(now()<deadline) { "核对码已过期，请重新配对" }
        test(d,true)
        pairing.remove(code)
    }
    suspend fun test(d:JSONObject,fresh:Boolean=false,previousHost:String=d.str("host"),heartbeat:Boolean=false) = withContext(Dispatchers.IO) {
        val caps=try { client(d).call("capabilities",heartbeat=heartbeat) }
        catch(e:Refusal) {
            if(!fresh && authorizationFailure(e))revoked(d.str("pin"),d.str("account"))
            throw e
        }
        check(caps.speechService()) { "服务类型或版本不匹配" }
        ensureActive()
        val material=caps.optJSONObject("materialSync")
        val pin=d.str("pin")
        if(material!=null && material.has("cursor"))syncCursors[pin]=material.optLong("cursor")
        else syncCursors.remove(pin)
        caps.withoutCursor()
        // A healthy idle heartbeat needs no full journal copy, fsync or history recomposition.
        if(heartbeat && !fresh && device(d.str("pin"))?.connectionKey()==d.connectionKey() &&
            d.optJSONObject("caps")?.toString()==caps.toString()) return@withContext
        commit { db ->
            val list=db.getJSONObject("devices")
            val current=list.optJSONObject(d.str("pin"))
            if(fresh) {
                check(current==null || current.optBoolean("revoked")) { "设备已重新配对，请刷新" }
                if(current!=null)db.retire(d.str("pin"),current.str("account"))
            } else if(current==null || current.str("account")!=d.str("account") ||
                current.optBoolean("off") || current.optBoolean("revoked") || current.str("host")!=previousHost)return@commit
            val accepted=if(fresh)d.copyJson() else current!!
            list.put(d.str("pin"),accepted.put("host",d.str("host")).put("caps",caps).put("checked",now()))
        }
    }

    suspend fun snapshot(path:String,clip:String?,extract:String?=null,cancel:Boolean=false) =
        app.api.request(JSONObject().put("method","generation.snapshot").put("path",path)
            .put("clip",clip).put("extract",extract).put("cancel",cancel)) as JSONObject

    suspend fun submit(editor:EditorViewModel,d:JSONObject,kind:String,model:String,voice:String,text:String,
               clip:String?,preview:Boolean,at:Double,approved:JSONObject?=null,
               autoReview:Boolean=app.autoCaptionReview):String {
        val id=UUID.randomUUID().toString()
        val path=editor.path
        val script=if(kind=="tts")"" else when(app.api.locale.code) {
            "zh-Hans" -> "&script=Hans"
            "zh-Hant" -> "&script=Hant"
            else -> ""
        }
        val frozen=approved ?: snapshot(path,clip)
        val row=JSONObject().put("request",id).put("created",now()).put("state","准备").put("snapshot",frozen)
            .put("pin",d.str("pin")).put("account",d.str("account")).put("name",d.str("name"))
            .put("kind",kind).put("model",model).put("voice",voice).put("preview",preview)
            .put("autoReview",kind=="captions" && autoReview)
            .put("projectName",editor.ui.value.view?.name).put("path",path).put("at",at).put("clip",clip)
        launch(id,register={ commit { it.getJSONObject("jobs").put(id,row) } }) {
            var input:File?=null
            try {
                val remote=clientFor(row)
                val caps=remote.call("capabilities")
                val tts=kind=="tts"
                check(caps.speechService() && caps.str("execution")==d.getJSONObject("caps").str("execution")) { "服务类型或版本不匹配" }
                check(!caps.preparing()) { caps.preparationHint() }
                val resolved=caps.installed(tts,kind).resolveModel(model) ?: error("电脑缺少所选模型，请重新选择")
                if(d.getJSONObject("caps").installed(tts,kind).resolveModel(model)!=resolved)
                    error("电脑模型已变化，请刷新后重新确认")
                if(tts) {
                    val voices=caps.getJSONArray("voices")
                    check((0 until voices.length()).any {voices.optString(it)==voice}) { "请重新选择音色" }
                }
                check(tts || clip!=null) { "请先选择音频" }
                if(!tts) {
                    val media=snapshot(path,clip,id)
                    input=File(media.getString("wave"))
                    frozen.checkApproved(media)
                    check(input.length()<=caps.optLong("maxInput",32000044L)) { "所选音频超过服务上限，请缩短片段后重试" }
                }
                frozen.checkApproved(snapshot(path,clip))
                val body=if(tts)text.trim().replace(Regex("\\s+")," ").toByteArray() else null
                update(id) {
                    it.checkActive()
                    it.put("state","提交中").put("resolved",resolved)
                }
                // Pin even auto to the verified choice shown to the user before uploading.
                val query="jobs?request=$id&kind=$kind&model=$resolved$script&voice="+java.net.URLEncoder.encode(voice,"UTF-8")
                val receipt=clientFor(row).call(query,"POST",body,input)
                input?.delete()
                receive(id,receipt,editor)
            } finally { input?.delete() }
        }
        return id
    }
    private fun launch(id:String,register:()->Unit={},block:suspend ()->Unit) {
        if(!running.add(id))return
        try { register() } catch(e:Exception) { running.remove(id); throw e }
        app.scope.launch(Dispatchers.IO) worker@{
            try { block() }
            catch(e:Exception) {
                // Cancel may race a state transition or a completed download. The cancel
                // worker still owns the remote DELETE. Do not report success before it.
                if(e is CancelRequested)return@worker
                message.value=e.reason()
                if(authorizationFailure(e)) {
                    record(id)?.let { runCatching { revoked(it.str("pin"),it.str("account")) } }
                    return@worker
                }
                runCatching { update(id) { t ->
                    if(t.str("state")=="授权失效")return@update
                    if(t.unfinished()) t.put("state",when {
                        e is InvalidResult || e is org.json.JSONException || e is Refusal && e.status in 300..399 -> "结果无效"
                        t.optBoolean("cancel") -> if(e is Refusal && e.status==404)"已取消" else "取消中"
                        t.str("state")=="准备" || e is Refusal && e.status in listOf(400,404,409,410,413,422,429) -> "失败"
                        else -> "待查询"
                    })
                    t.put("error",e.reason())
                } }
            } finally { running.remove(id) }
        }
    }
    fun recover(device:JSONObject?=null) {
        jobs.forEach { t ->
            if(device!=null && (device.str("pin")!=t.str("pin") || device.str("account")!=t.str("account")))return@forEach
            if(t.optBoolean("ack") || t.unfinished()) retry(t.taskId())
        }
    }
    fun retry(id:String) = launch(id) {
        val t=record(id)?:return@launch
        if(t.str("state")=="准备") { stage(id,"准备中断");return@launch }
        if(t.optBoolean("ack")) ack(id)
        else if(t.unfinished()) receive(id,clientFor(t).call("requests/$id"),null)
    }
    fun cancel(id:String) {
        update(id) { check(it.unfinished()); it.put("cancel",true).put("state","取消中").remove("error") }
        app.scope.launch(Dispatchers.IO) {
            val t=record(id)?:return@launch
            if(t.has("clip"))runCatching { snapshot(t.str("path"),t.str("clip"),id,true) }
            while(id in running)delay(200)
            if(record(id)?.unfinished()==true)retry(id)
        }
    }

    private suspend fun receive(id:String,first:JSONObject,editor:EditorViewModel?) {
        val job=try { UUID.fromString(first.getString("jobId")).toString() }
            catch(e:IllegalArgumentException) {throw InvalidResult(e)}
        fun verify(t:JSONObject,reply:JSONObject) {
            val expected=t.expectedModel()
            if(reply.str("jobId")!=job || reply.str("requestId")!=id || reply.str("kind")!=t.str("kind") ||
                reply.str("model")!=expected || reply.str("language")!="zh" || t.has("job") && t.str("job")!=job)
                throw InvalidResult(IllegalStateException("任务或模型回执不匹配"))
        }
        update(id) {
            verify(it,first)
            it.put("job",job)
        }
        var reply=first
        while(true) {
            val t=record(id)?:return
            val remote=clientFor(t)
            if(t.optBoolean("cancel")) {
                remote.call("jobs/$job","DELETE")
                update(id) { it.put("state","已取消").remove("error") }
                return
            }
            verify(t,reply)
            when(reply.str("state")) {
                "queued","running" -> {
                    val label=if(reply.str("state")=="queued") "排队中" else "计算中"
                    if(t.str("state")!=label)stage(id,label)
                    delay(1300)
                    reply=remote.call("jobs/$job")
                }
                "ready" -> {
                    stage(id,"接收中")
                    download(t,remote,reply.getJSONObject("result"),reply.str("model"))
                    runCatching { ack(id) }.onFailure {
                        if(it is Refusal && authorizationFailure(it))revoked(t.str("pin"),t.str("account"))
                    }
                    if(editor!=null && !t.optBoolean("preview") && t.str("kind")=="tts") placeNow(editor,id,true)
                    return
                }
                else -> {
                    update(id) { it.put("state",when(reply.str("state")){
                        "cancelled"->"已取消";"expired"->"已过期";"interrupted"->"电脑计算中断";else->"失败"
                    }).put("error",reply.optString("error","")) }
                    return
                }
            }
        }
    }
    private suspend fun download(t:JSONObject,remote:Desktop,m:JSONObject,model:String) {
        val id=t.taskId()
        val tmp=File(dir,"$id.part")
        val speech=t.str("kind")=="tts"
        try {
            require(m.getInt("id")==1 && m.str("mime")==if(speech)"audio/wav" else "application/json") { "返回结果类型不符" }
            val limit=if(speech)67108864L else 2097152L
            require(m.getLong("bytes") in 1..limit) { "结果大小超限" }
            remote.call("jobs/"+t.str("job")+"/results/1",output=tmp,manifest=m)
            var payload:JSONObject?=null
            if(speech) {
                val meta=MediaMetadataRetriever()
                try {
                    meta.setDataSource(tmp.path)
                    val duration=meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?:0L
                    check(duration in 1L..180000L) { "配音文件无法播放" }
                } finally { meta.release() }
                if(!tmp.renameTo(wave(id)))throw java.io.IOException("保存配音失败")
            } else {
                payload=JSONObject(tmp.readText())
            }
            val duration=t.optJSONObject("snapshot")?.optJSONObject("source")?.optDouble("duration")?:0.0
            val state=receivedState(t.str("kind"),payload,duration)
            if (state == "待校对" && payload != null && app.autoCaptionReview) {
                payload = t.autoReviewPayload(payload, request = { query ->
                    // Recheck cancellation before each batch and respect a
                    // switch turned off while the computer was processing.
                    check(app.autoCaptionReview)
                    checkNotNull(record(id)).checkActive()
                    app.api.request(query)
                }, rules = { SubtitleRules.read(app) }, onReady = {
                    update(id) {
                        it.checkActive()
                        check(!it.optBoolean("reviewStarted"))
                        it.put("reviewStarted", true)
                    }
                })
            }
            update(id) {
                it.checkActive()
                if(state=="仅全文")it.put("error","没有可用的原始分段时间，已保留全文。")
                it.put("state",state)
                    .put("actual",model).put("expires",now()+DAY).put("manifest",m).put("payload",payload).put("ack",true)
            }
        } catch(e:IllegalArgumentException) { throw InvalidResult(e) }
        catch(e:IllegalStateException) {
            if(e is LostAuthorization || record(id)?.optBoolean("cancel")==true) throw e
            throw InvalidResult(e)
        } finally {
            tmp.delete()
            if(speech && record(id)?.has("manifest")!=true)wave(id).delete()
        }
    }
    private fun ack(id:String) {
        val t=record(id)?:return
        clientFor(t).call("jobs/"+t.str("job")+"/results/1/ack","POST")
        update(id) { it.remove("ack") }
    }
    private val pendingPlacement = ConcurrentHashMap.newKeySet<String>()
    fun place(editor:EditorViewModel,id:String) {
        // The result can already be visible while its receipt is still being
        // acknowledged. Keep the first tap, coalesce subsequent taps.
        if (!pendingPlacement.add(id)) return
        app.scope.launch(Dispatchers.IO) {
            try {
                while (id in running) delay(50)
                val t = record(id) ?: return@launch
                if (t.str("state") in listOf("待校对","已接收","已入库","待核对","待保存"))
                    launch(id) { placeNow(editor,id,false) }
            } finally { pendingPlacement.remove(id) }
        }
    }
    private suspend fun placeNow(editor:EditorViewModel,id:String,auto:Boolean) {
        val t=record(id)?:return
        if(t.optBoolean("cancel") || t.optBoolean("preview") || t.str("state")=="已保存")return
        withContext(Dispatchers.Main) { editor.placeGeneration(this@Generation,t,auto) }
    }
    fun edit(id:String,index:Int,text:String) = update(id) {
        check(it.str("state")=="待校对" && now()<it.getLong("expires"))
        it.clearBreaks(edited = index)
        val segment=it.getJSONObject("payload").getJSONArray("segments").getJSONObject(index)
        if(!segment.has("originalText"))segment.put("originalText",segment.str("text"))
        segment.put("text",text)
        it.put("expires",now()+DAY)
    }
    fun delete(id:String) {
        check(id !in running) { "任务仍在处理" }
        commit { it.getJSONObject("jobs").remove(id) }
        wave(id).delete()
    }
    internal fun expire() {
        jobs.filter { it.optLong("expires",Long.MAX_VALUE)<=now() && it.taskId() !in running }.forEach { t ->
            if(t.str("state") in listOf("待核对","已入库","待保存")) update(t.taskId()){ it.remove("payload");it.remove("expires") }
            else delete(t.taskId())
        }
    }
}

internal fun JSONObject.withoutCursor():JSONObject {
    optJSONObject("materialSync")?.remove("cursor")
    return this
}

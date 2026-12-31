// SPDX-License-Identifier: AGPL-3.0-or-later
// Debug probe for an isolated emulator only. Never include in the application.
package app.concat.editor.generation

import app.concat.editor.ConcatApplication
import app.concat.editor.api.Commands
import app.concat.editor.ui.editor.EditorViewModel
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.json.JSONArray

internal class Acceptance(private val app:ConcatApplication, private val log:(String)->Unit) {
    private val api=app.api
    private val g=app.generation
    private fun file(name:String)=File(app.filesDir,name)
    private suspend fun open(path:String):EditorViewModel {
        val editor=withContext(Dispatchers.Main) {EditorViewModel(app,path)}
        withTimeout(30000) { editor.ui.first {it.view!=null} }
        return editor
    }
    private suspend fun fresh():EditorViewModel {
        val path=api.createProject(app.projectsDir.path,"QA-"+UUID.randomUUID().toString().take(10),1080,1920,30)
        api.save(path)
        api.close(path,false)
        return open(path)
    }
    private suspend fun close(editor:EditorViewModel) {
        val done=CompletableDeferred<Unit>()
        withContext(Dispatchers.Main){ editor.close {done.complete(Unit)} }
        withTimeout(15000){ done.await() }
    }
    private suspend fun wait(id:String,expected:String,timeoutMs:Long=150000):JSONObject {
        withTimeout(timeoutMs) {
            g.state.first {
                val row=g.record(id)!!
                row.str("state")==expected || !row.unfinished()
            }
        }
        if(expected=="全文" || expected=="待校对") {
            withTimeoutOrNull(4000) {g.state.first {g.record(id)?.optBoolean("ack")!=true}}
        }
        delay(350)
        val row=g.record(id)!!
        check(row.str("state")==expected) { "Expected $expected, got "+row.str("state")+" "+row.str("error") }
        return row
    }
    private suspend fun paired(port:Int):JSONObject {
        val host="10.0.2.2:$port"
        val code=g.connect(host,true)
        if(code.isNotEmpty()) {
            check(port in 17501..17509) { "pair the real host manually first" }
            g.confirm(code)
        }
        return g.devices.single {it.str("host")==host}
    }
    suspend fun run(phase:String) {
        when(phase) {
            "dual" -> dual()
            "faults" -> faults()
            "restore" -> restore()
            "real" -> real()
            "bin","track","save" -> interrupt(phase)
            "bench","local","asr" -> bench(phase=="local",phase=="bench")
            "offline" -> offline()
            "guard" -> guard()
            "minute" -> minute()
            "reconnect" -> reconnect()
            "quality" -> quality()
            "soak" -> soak()
            "endurance" -> soak(endurance=true)
            "traffic" -> traffic()
            "flaps" -> flaps()
            "kill","fetch" -> kill(phase)
            else -> error("unknown phase")
        }
    }
    private suspend fun traffic() {
        val d=paired(17421)
        val editor=fresh()
        val path=editor.path
        val media=api.import(path,file("dual.mka").absolutePath).media.single().id
        val clip=api.apply(path,Commands.addClipsInSequence(listOf(media),0.0)).clips.single().id
        api.save(path)
        val previous=g.records.size
        val jobs=mutableSetOf<String>()
        val start=now()
        repeat(10) { n ->
            val begin=now()
            val kind=if(n%2==0)"text" else "captions"
            val id=g.submit(editor,d,kind,"tiny","","",clip,false,0.0)
            val t=wait(id,if(kind=="text")"全文" else "待校对")
            withTimeout(30000) { g.state.first { g.record(id)?.optBoolean("ack")!=true } }
            check(t.str("job").isNotBlank() && jobs.add(t.str("job")) && t.str("actual")=="tiny")
            check(t.str("account")==d.str("account") && t.str("pin")==d.str("pin"))
            check(t.getJSONObject("payload").str("text").isNotBlank())
            check(api.get(path).clips.single().id==clip && g.records.size==previous+n+1)
            check(g.dir.listFiles().orEmpty().none {it.extension=="part"})
            log("transfer=${n+1} kind=$kind ms=${now()-begin} unique=${jobs.size} ack=ok")
        }
        close(editor)
        check(api.open(path).clips.single().id==clip)
        api.close(path,false)
        log("traffic elapsedMs=${now()-start} no pending ACK, reopened with only original clip")
    }
    private suspend fun soak(endurance:Boolean=false) {
        val d=paired(17421)
        val editor=fresh()
        val path=editor.path
        val media=api.import(path,file("dual.mka").absolutePath).media.single().id
        val clip=api.apply(path,Commands.addClipsInSequence(listOf(media),0.0)).clips.single().id
        api.save(path)
        val count=g.records.size
        val jobs=mutableSetOf<String>()
        val start=now()
        suspend fun verify(id:String,state:String,model:String):JSONObject {
            // The Windows worker permits 15 minutes of compute per admitted job.
            val row=wait(id,state,960000)
            withTimeout(30000) { g.state.first { g.record(id)?.optBoolean("ack")!=true } }
            check(row.str("actual")==model && row.str("job").isNotEmpty() && jobs.add(row.str("job")))
            check(row.str("account")==d.str("account") && row.str("pin")==d.str("pin"))
            check(row.str("path")==path && row.taskId()==id)
            return row
        }
        val clock=android.os.SystemClock.elapsedRealtime()
        var n=0
        var recoveries=0
        if(endurance)log("START pid=${android.os.Process.myPid()} prior=$count")
        do {
            val begin=now()
            val tts=if(n%5==0 || n%5==4)"auto" else "qwen-06"
            val asr=listOf("auto","tiny","base","tiny","small")[n%5]
            val speech=g.submit(editor,d,"tts",tts,"Serena","清晨六点，第一班列车穿过山谷。",null,true,0.0)
            withTimeout(45000) {g.state.first {g.record(speech)?.has("job")==true}}
            val cancel=g.submit(editor,d,"tts","qwen-06","Dylan","测试取消。",null,true,0.0)
            withTimeout(45000) {g.state.first {g.record(cancel)?.has("job")==true}}
            g.cancel(cancel)
            val cancelled=wait(cancel,"已取消")
            check(jobs.add(cancelled.str("job")) && !g.wave(cancel).exists())
            val original=g.record(speech)!!.str("job")
            val interrupt=endurance && n%3==0 && g.record(speech)!!.str("state") in listOf("计算中","排队中")
            if(interrupt) {
                log("DROP ${n+1}")
                withTimeout(90000) {
                    g.state.first { g.record(speech)?.str("state")=="待查询" }
                }
                log("RESTORE ${n+1}")
                val resume=android.os.SystemClock.elapsedRealtime()
                // Only the app's normal monitor may initiate recovery.
                withTimeout(120000) {
                    g.state.first { g.record(speech)?.str("state") in listOf("计算中","排队中","接收中","已接收") }
                }
                check(g.record(speech)!!.str("job")==original)
                log("RESUMED ${n+1} ms=${android.os.SystemClock.elapsedRealtime()-resume}")
                recoveries++
            } else if(endurance) log("BACKGROUND ${n+1}")
            val other=g.submit(editor,d,"text",asr,"","",clip,false,0.0)
            val voice=verify(speech,"已接收",if(tts=="auto")"qwen-17" else tts)
            check(voice.str("job")==original && g.device(d.str("pin"))?.str("account")==d.str("account"))
            check(g.wave(speech).length()==voice.getJSONObject("manifest").getLong("bytes"))
            val text=verify(other,"全文",if(asr=="auto")"small" else asr)
            check(text.getJSONObject("payload").str("text").isNotBlank())
            val subtitle=g.submit(editor,d,"captions","tiny","","",clip,false,0.0)
            val cues=verify(subtitle,"待校对","tiny").getJSONObject("payload").getJSONArray("segments")
            check(cues.length()>0 && api.get(path).clips.single().id==clip)
            check(g.records.size==count+4*(n+1) && g.dir.listFiles().orEmpty().none {it.extension=="part"})
            val runtime=Runtime.getRuntime()
            log("round=${n+1} voice=${voice.str("actual")} asr=${text.str("actual")} captions=${cues.length()} cancelled=1 unique=${jobs.size} ms=${now()-begin} heapMiB=${(runtime.totalMemory()-runtime.freeMemory())/1048576}")
            n++
        } while(n<5 || (endurance && android.os.SystemClock.elapsedRealtime()-clock<1800000L))
        close(editor)
        check(api.open(path).clips.single().id==clip)
        api.close(path,false)
        if(endurance) {
            check(recoveries>=2 && jobs.size==4*n)
            log("END rounds=$n recovered=$recoveries elapsedMs=${android.os.SystemClock.elapsedRealtime()-clock}")
        }
        log("soak elapsedMs=${now()-start} reopened=1 no pending ACK or duplicate job")
    }

    private suspend fun flaps() {
        val d=paired(17421)
        val pin=d.str("pin")
        val count=g.records.size
        val manager=app.getSystemService(android.net.ConnectivityManager::class.java)
        val available=java.util.concurrent.atomic.AtomicLong()
        val listener=object:android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network:android.net.Network) {
                available.set(android.os.SystemClock.elapsedRealtime())
            }
        }
        manager.registerDefaultNetworkCallback(listener)
        g.reconnect.panels.value++
        try { repeat(10) { i ->
            withTimeout(30000) {g.reconnect.online.first {pin in it}}
            log("DROP ${i+1}")
            withTimeout(90000) {g.reconnect.failures.first {it.containsKey(g.device(pin)!!.connectionKey())}}
            val start=android.os.SystemClock.elapsedRealtime()
            log("RESTORE ${i+1}")
            withTimeout(45000) {g.reconnect.online.first {pin in it}}
            val end=android.os.SystemClock.elapsedRealtime()
            val link=available.get()
            if(link in start..end) log("LINK ${i+1} systemMs=${link-start} verifyMs=${end-link}")
            check(g.device(pin)!!.str("account")==d.str("account") && count==g.records.size)
            log("ONLINE ${i+1} ms=${end-start}")
        } } finally {
            g.reconnect.panels.value--
            manager.unregisterNetworkCallback(listener)
        }
    }
    private suspend fun reconnect() {
        val desktop=g.devices.single {it.str("host")=="10.0.2.2:17421" && it.enabledDevice()}
        val count=g.records.size
        val pin=desktop.str("pin")
        val account=desktop.str("account")
        suspend fun until(max:Long=120000,predicate:()->Boolean) {
            withTimeout(max){while(!predicate())delay(100)}
        }
        until { g.reconnect.failures.value.containsKey(desktop.connectionKey()) }
        log("OFFLINE start host now")
        until {pin in g.reconnect.online.value}
        check(g.records.size==count && g.device(pin)!!.str("account")==account)
        log("RECONNECTED without opening a panel or submitting")
        until {g.device(pin)!!.getJSONObject("caps").optBoolean("tts")}
        log("VERIFIED catalog became available")
        val editor=fresh()
        val id=g.submit(editor,g.device(pin)!!,"tts","qwen-06","Serena","清晨六点，第一班列车穿过山谷。",null,true,0.0)
        until {g.record(id)?.has("job")==true}
        val job=g.record(id)!!.str("job")
        log("ADMITTED disable Wi-Fi and mobile data now")
        until {g.record(id)?.str("state")=="待查询"}
        log("WAITING restore connectivity now")
        until(180000) {g.record(id)?.str("state")=="已接收"}
        check(g.record(id)!!.str("job")==job && g.wave(id).length()>44 && api.get(editor.path).clips.isEmpty())
        log("RECOVERED same job, no automatic placement, begin relay")
        until {g.device(pin)!!.str("host")!="10.0.2.2:17421"}
        val switched=g.device(pin)!!
        check(switched.str("account")==account && g.records.size==count+1)
        log("MOVED verified new address "+switched.str("host"))
        g.saveDevice(switched.copyJson().put("off",true))
        until {pin !in g.reconnect.online.value}
        delay(2000)
        check(g.device(pin)!!.optBoolean("off"))
        g.saveDevice(switched)
        until {pin in g.reconnect.online.value}
        check(g.connect("10.0.2.2:17421",false)=="")
        check(g.device(pin)!!.str("host")=="10.0.2.2:17421")
        close(editor)
        log("disabled and enabled, original authorization preserved")
    }
    private suspend fun quality() {
        // Re-enable the dedicated relay test device after an interrupted switch test.
        g.devices.singleOrNull {it.optBoolean("off") && it.str("host").startsWith("10.0.2.18:")}?.let {
            g.saveDevice(it.copyJson().put("off",false))
        }
        val known=paired(17421)
        withTimeout(120000) {while(g.device(known.str("pin"))!!.getJSONObject("caps").optBoolean("checking")) delay(200)}
        val d=g.device(known.str("pin"))!!
        val caps=d.getJSONObject("caps")
        log("installed "+caps.installed(true)+" "+caps.installed(false))
        check(caps.installed(false)==listOf("small","base","tiny"))
        val editor=fresh()
        val path=editor.path
        val media=api.import(path,file("dual.mka").absolutePath).media.single().id
        val c=api.apply(path,Commands.addClipsInSequence(listOf(media),0.0)).clips.single()
        for(model in listOf("auto","base","tiny")) {
            val id=g.submit(editor,d,"text",model,"","",c.id,false,0.0)
            val t=wait(id,"全文")
            check(t.str("actual")==if(model=="auto")"small" else model)
            log("ASR "+model+" -> "+t.str("actual")+" "+t.getJSONObject("payload").str("text"))
        }
        val voice=g.submit(editor,d,"tts","auto","Serena","清晨六点，第一班列车穿过山谷。",null,true,0.0)
        val voiceTask=wait(voice,"已接收")
        check(voiceTask.str("actual")==caps.installed(true).first() && g.wave(voice).length()>44)
        log("voice auto -> "+voiceTask.str("actual")+" "+g.wave(voice).length()+" bytes")
        check(api.get(path).clips.size==1)
        close(editor)
    }
    private suspend fun dual() {
        val editor=fresh()
        val path=editor.path
        val media=api.import(path,file("dual.mka").absolutePath).media.single().id
        val clip=api.apply(path,Commands.addClipsInSequence(listOf(media),2.0)).clips.single().id
        suspend fun verify(name:String) {
            val snap=g.snapshot(path,clip,UUID.randomUUID().toString())
            val wave=File(snap.getString("wave"))
            val pcm=wave.readBytes().drop(44).toByteArray()
            wave.delete()
            val ref=file(name).readBytes()
            val delta=(0 until minOf(pcm.size,ref.size)).indexOfFirst {pcm[it]!=ref[it]}
            check(pcm.contentEquals(ref)) { "$name size "+pcm.size+" expected "+ref.size+" first difference $delta" }
            log("$name exact PCM "+pcm.size+" bytes")
        }
        suspend fun stream(n:Int) { api.apply(path,Commands.updateClip(clip,JSONObject().put("audioStream",n))) }
        verify("first.raw")
        val initial=g.snapshot(path,clip)
        stream(1)
        check(!initial.sameSource(g.snapshot(path,clip)))
        api.apply(path,Commands.trimClip(clip,"start",0.5,false))
        api.apply(path,Commands.setClipSpeed(clip,2.0))
        verify("window.raw")
        val snap=g.snapshot(path,clip)
        val at=snap.getDouble("at")
        check(abs(snap.getJSONObject("source").getDouble("speed")-2.0)<0.001)
        val id=UUID.randomUUID().toString()
        val curve=JSONObject().put("op","setClipSpeedCurve").put("clipId",clip)
            .put("curve",JSONArray("""[{"at":0,"speed":1},{"at":0.5,"speed":2},{"at":1,"speed":1}]"""))
        api.apply(path,curve)
        check(runCatching { g.snapshot(path,clip,id) }.isFailure)
        api.undo(path)
        check(runCatching { stream(999); g.snapshot(path,clip,id) }.isFailure)
        if(!snap.sameSource(g.snapshot(path,clip)))api.undo(path)
        check(snap.sameSource(g.snapshot(path,clip)))
        log("curve and nonexistent stream blocked")
        val d=paired(17501)
        val request=g.submit(editor,d,"captions","tiny","","",clip,false,0.0,snap)
        val task=wait(request,"待校对")
        val items=task.getJSONObject("payload").getJSONArray("segments")
        check(items.length()==2)
        stream(0)
        suspend fun place()=withContext(Dispatchers.Main){editor.placeGeneration(g,task,false)}
        check(runCatching { place() }.isFailure && api.get(path).clips.size==1)
        api.undo(path)
        place()
        val titles=api.get(path).clips.filter {it.caption}.sortedBy {it.start}
        check(titles.size==2)
        val errors=titles.flatMapIndexed {i,c->
            val item=items.getJSONObject(i)
            listOf(abs(c.start-at-item.getDouble("start")/2),abs(c.end-at-item.getDouble("end")/2))
        }
        check(errors.max()<1.0/30)
        log("changed stream blocked, 2x max placement error "+errors.max()+" s")
        g.delete(request)
        close(editor)
        check(api.open(path).clips.count {it.caption}==2)
        api.close(path,false)
        file("qa.path").writeText(path)
        log("deleted record, both titles preserved on reopen")
    }
    private suspend fun faults() {
        val path=file("qa.path").readText()
        val editor=open(path)
        val clip=api.get(path).clips.single { !it.caption }.id
        val a=paired(17501)
        val b=paired(17502)
        check(a.str("name")==b.str("name") && a.str("pin")!=b.str("pin"))
        val mismatch=runCatching {g.test(a.copyJson().put("host",b.str("host")))}.exceptionOrNull()
        check(mismatch is javax.net.ssl.SSLException)
        check(g.device(a.str("pin"))!!.str("host")==a.str("host"))
        g.setDefault("text",b.str("pin"),"auto")
        val n=g.records.size
        g.saveDevice(b.copyJson().put("off",true))
        check(runCatching {g.test(g.device(b.str("pin"))!!)}.isFailure)
        g.saveDevice(b)
        check(g.records.size==n)
        log("same name distinct pins, wrong certificate blocked, disable and default sent no jobs")
        suspend fun send(port:Int,kind:String="text"):String {
            val d=paired(port)
            return g.submit(editor,d,kind,"auto","","",clip,false,0.0)
        }
        val first=send(17501)
        val second=send(17502)
        val left=wait(first,"全文")
        val right=wait(second,"全文")
        check(left.str("job")==right.str("job") && left.str("actual")=="tiny")
        check(left.getJSONObject("payload").str("text")!=right.getJSONObject("payload").str("text"))
        check(!left.getJSONObject("payload").has("segments"))
        val draft=send(17502,"captions")
        wait(draft,"待校对")
        g.edit(draft,0,"校对草稿保留")
        file("qa.ids").writeText(listOf(first,second,draft).joinToString(" "))
        log("same job/result id isolated, draft persisted")
        val broken=send(17503)
        wait(broken,"待查询")
        check(!File(g.dir,"$broken.part").exists())
        g.retry(broken)
        wait(broken,"全文")
        val ack=send(17504)
        wait(ack,"全文")
        check(g.record(ack)!!.optBoolean("ack"))
        g.retry(ack)
        withTimeout(10000){g.state.first {g.record(ack)?.has("ack")==false}}
        log("truncated GET and lost ACK recovered without resubmission")
        for((port,expected) in listOf(17505 to "结果无效",17506 to "仅全文",17507 to "结果无效",17508 to "结果无效")) {
            val id=send(port,"captions")
            wait(id,expected)
            log("fixture $port $expected")
        }
        check(api.get(path).clips.size==3)
        close(editor)
    }
    private suspend fun restore() {
        val (one,two,draft)=file("qa.ids").readText().split(" ")
        val l=g.record(one)!!
        val r=g.record(two)!!
        check(l.getJSONObject("payload").str("text")!=r.getJSONObject("payload").str("text"))
        check(g.record(draft)!!.getJSONObject("payload").getJSONArray("segments").getJSONObject(0).str("text")=="校对草稿保留")
        check(g.default("text")!!.str("pin")==r.str("pin"))
        g.forget(r.str("pin"))
        check(g.default("text")==null && g.record(draft)!=null)
        val new=paired(17502)
        check(new.str("account")!=r.str("account"))
        check(g.record(two)!!.str("account")==r.str("account"))
        g.update(draft) { it.put("expires",now()-1) }
        g.expire()
        check(g.record(draft)==null)
        log("cold restart restored both results and draft, account isolated, default and expired text removed")
        for(d in g.devices.filter { it.str("host").startsWith("10.0.2.2:1750") })g.forget(d.str("pin"))
    }
    private suspend fun real() {
        val d=paired(17421)
        val editor=fresh()
        val id=g.submit(editor,d,"tts","auto","Serena","清晨六点，第一班列车穿过山谷。",null,false,0.0)
        withTimeout(30000) { g.state.first { g.record(id)?.has("job")==true } }
        val queued=g.submit(editor,d,"tts","auto","Serena","取消第二个任务。",null,false,0.0)
        withTimeout(30000) { g.state.first { g.record(queued)?.has("job")==true } }
        g.cancel(queued)
        wait(queued,"已取消")
        close(editor)
        val other=fresh()
        val task=wait(id,"已接收")
        check(api.get(other.path).clips.isEmpty())
        check(runCatching { withContext(Dispatchers.Main) {other.placeGeneration(g,task,false)} }.isFailure)
        check(api.get(other.path).clips.isEmpty())
        close(other)
        val same=open(editor.path)
        check(api.get(editor.path).clips.isEmpty())
        val tmp=File(app.mediaDir,"bk-voice-$id.wav")
        check(tmp.createNewFile())
        tmp.writeText("unrelated")
        check(runCatching {withContext(Dispatchers.Main){same.placeGeneration(g,task,false)}}.isFailure)
        check(tmp.readText()=="unrelated" && api.get(editor.path).clips.isEmpty())
        tmp.delete()
        withContext(Dispatchers.Main) { same.placeGeneration(g,task,false) }
        check(api.get(editor.path).clips.size==1)
        close(same)
        log("real TTS, individual cancellation, project isolation, duplicate filename protected, retry succeeded")
    }
    private suspend fun interrupt(phase:String) {
        // Replay a received real voice from the isolated profile into a new, empty project.
        val marker=file("qa.interrupt")
        val target=if(phase=="bin")"已入库" else "待保存"
        val editor:EditorViewModel
        val task:JSONObject
        if(phase=="bin") {
            editor=fresh()
            val id=g.submit(editor,paired(17421),"tts","auto","Serena","清晨六点。",null,true,0.0)
            wait(id,"已接收")
            g.update(id) { it.put("preview",false) }
            task=g.record(id)!!
            marker.writeText(id+" "+task.str("job"))
        } else {
            val (id,job)=marker.readText().split(" ")
            task=g.record(id)!!
            check(task.str("job")==job)
            editor=open(task.str("path"))
            log("reopened "+task.str("state")+" with "+api.get(editor.path).clips.size+" clips")
        }
        val id=task.taskId()
        suspend fun place()=withContext(Dispatchers.Main){editor.placeGeneration(g,g.record(id)!!,false)}
        if(phase!="save") {
            coroutineScope {
                launch(Dispatchers.Unconfined,start=CoroutineStart.UNDISPATCHED) {
                    g.state.first {g.record(id)?.str("state")==target}
                    file("qa.checkpoint").writeText(target)
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
                place()
                error("missed checkpoint")
            }
        }
        val blocked=File(editor.path,"bkcut-save.pending.json")
        check(blocked.mkdir())
        try {check(runCatching { place() }.isFailure)}
        finally {check(blocked.delete())}
        check(g.record(id)!!.str("state")!="已保存")
        place()
        check(g.record(id)!!.str("state")=="已保存")
        close(editor)
        val view=api.open(editor.path)
        check(view.clips.size==1 && view.media.size==1)
        api.close(editor.path,false)
        log("process deaths at bin and placement, blocked project write, retry: original job and one clip")
    }
    private suspend fun offline() {
        val d=g.devices.single {it.str("host")=="10.0.2.2:17421"}
        val count=g.records.size
        val ex=runCatching {g.test(d)}.exceptionOrNull() ?: error("stop the test host")
        check(ex is java.io.IOException && ex.reason().contains("端口"))
        check(g.records.size==count)
        log("desktop offline: "+ex.reason())
    }
    private suspend fun guard() {
        val editor=fresh()
        val path=editor.path
        val media=api.import(path,file("dual.mka").absolutePath).media.single().id
        val clip=api.apply(path,Commands.addClipsInSequence(listOf(media),0.0)).clips.single().id
        api.save(path)
        close(editor)
        // Fixture only. Source at t=0 is 6 seconds, at t=6 it is zero.
        val doc=File(path,"project.concat")
        val before=doc.readText()
        val normal=""""media":{"media":"$media"}"""
        val reversed=""""media":{"media":"$media","time":{"linear":{"src_in":4233600000,"speed":{"num":-1,"den":1}}}}"""
        val changed=before.replace(normal,reversed)
        check(changed!=before)
        doc.writeText(changed)
        check(api.open(path).clips.single().id==clip)
        check(runCatching {g.snapshot(path,clip,UUID.randomUUID().toString())}.isFailure)
        api.close(path,false)
        log("reverse linear mapping rejected before upload")
        val bad=fresh()
        val raw=file("qa-broken.wav")
        raw.writeText("invalid")
        check(runCatching {
            val m=api.import(bad.path,raw.path).media.single().id
            val c=api.apply(bad.path,Commands.addClipsInSequence(listOf(m),0.0)).clips.single()
            g.snapshot(bad.path,c.id,UUID.randomUUID().toString())
        }.isFailure)
        close(bad)
        log("corrupt media blocked")
        val long=fresh()
        val m=api.import(long.path,file("over.wav").absolutePath).media.single().id
        val c=api.apply(long.path,Commands.addClipsInSequence(listOf(m),0.0)).clips.single()
        check(c.duration>1000 && runCatching {g.snapshot(long.path,c.id)}.isFailure)
        close(long)
        log("over 1000 seconds rejected before extraction")
    }
    private suspend fun minute() {
        val editor=fresh()
        val m=api.import(editor.path,file("minute.wav").absolutePath).media.single().id
        val clip=api.apply(editor.path,Commands.addClipsInSequence(listOf(m),0.0)).clips.single()
        val id=g.submit(editor,paired(17421),"captions","auto","","",clip.id,false,0.0)
        val t=wait(id,"待校对")
        val a=t.getJSONObject("payload").getJSONArray("segments")
        val last=a.getJSONObject(a.length()-1).getDouble("end")
        log("minute: "+a.length()+" segments, last end "+last+" seconds")
        check(a.length()>=8 && last>=54)
        close(editor)
    }
    private suspend fun bench(local:Boolean,voice:Boolean) {
        val editor=fresh()
        val path=editor.path
        val media=api.import(path,file("minute.wav").absolutePath).media.single().id
        val clip=api.apply(path,Commands.addClipsInSequence(listOf(media),0.0)).clips.single()
        check(abs(clip.duration-60)<.04)
        val d=if(local)null else paired(17421)
        repeat(2) { n ->
            if(voice) {
                val start=now()
                val t=g.submit(editor,d!!,"tts","qwen-06","Serena","清晨六点，第一班列车穿过山谷。",null,true,0.0)
                withTimeout(180000){g.state.first { g.record(t)?.unfinished()==false }}
                check(g.record(t)!!.str("state")=="已接收")
                log("tts $n "+(now()-start)+" ms "+g.wave(t).length()+" bytes")
            }
            val start=now()
            val text=if(d==null)coroutineScope {
                val events=async(start=CoroutineStart.UNDISPATCHED) {
                    withTimeout(240000){api.rawEvents.first {it.str("event") in listOf("captions.done","captions.failed")}}
                }
                val job=api.captionsTranscribe(path,clip.id,"tiny","zh")
                val reply=events.await()
                check(reply.str("job")==job && reply.str("event")=="captions.done")
                val parts=reply.getJSONArray("segments")
                (0 until parts.length()).joinToString(""){parts.getJSONObject(it).str("text")}
            } else {
                val a=g.submit(editor,d,"text","auto","","",clip.id,false,0.0)
                withTimeout(180000){g.state.first {g.record(a)?.unfinished()==false}}
                g.record(a)!!.getJSONObject("payload").str("text")
            }
            check(text.isNotBlank())
            log("asr $n "+(now()-start)+" ms "+text.replace(Regex("[^一-龥0-9]"),""))
            check(api.get(path).clips.size==1)
            delay(500)
        }
        close(editor)
    }
    private suspend fun kill(phase:String) {
        val marker=file("qa.kill")
        if(phase=="kill") {
            val editor=open(file("qa.path").readText())
            val clip=api.get(editor.path).clips.single { !it.caption }.id
            val id=g.submit(editor,paired(17509),"text","tiny","","",clip,false,0.0)
            marker.writeText(id)
            withTimeout(30000) {while(File(g.dir,"$id.part").length()<=0L)delay(10)}
            log("process ready for force-stop with partial result")
            delay(60000)
            error("force-stop was not issued")
        }
        val id=marker.readText()
        check(!File(g.dir,"$id.part").exists())
        g.retry(id)
        val t=wait(id,"全文")
        check(t.getJSONObject("payload").str("text")=="service-17509")
        log("after actual process termination orphan removed and original job downloaded")
    }
}

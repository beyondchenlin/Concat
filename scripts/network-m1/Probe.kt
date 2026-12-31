// SPDX-License-Identifier: AGPL-3.0-or-later
// Include ONLY in a staged x86_64 isolated debug build, never in product sources.
package app.concat.editor.generation

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import app.concat.editor.ConcatApplication
import app.concat.editor.api.Commands
import app.concat.editor.ui.editor.EditorViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject

class Probe: Instrumentation() {
    private var relay = false
    private var phase = ""
    override fun onCreate(arguments:Bundle?) {
        super.onCreate(arguments)
        relay=arguments?.getString("relay")=="yes"
        phase=arguments?.getString("phase").orEmpty()
        start()
    }
    private fun report(value:String) = sendStatus(1,Bundle().apply {putString("progress",value)})
    override fun onStart() {
        try {
            check(targetContext.packageName=="com.beyondchenlin.bkcut.synctest" && android.os.Build.HARDWARE.startsWith("ranchu"))
            val app=startActivitySync(Intent().setClassName(targetContext,"app.concat.editor.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).application as ConcatApplication
            runBlocking {
                withTimeout(30000) { while(!app.profileTransfers.hasStarted())delay(100) }
                val g=app.generation
                val api=app.api
                if(phase=="discover") {
                    repeat(10) {
                        val start=now()
                        withTimeout(12000) {
                            g.discover().first { found ->
                                found.name.startsWith("BKCutTest-") && found.host.isNotBlank() &&
                                    runCatching { g.connect(found.host,false) }.isSuccess &&
                                    g.devices.any { it.str("host")==found.host && !it.optBoolean("revoked") }
                            }
                        }
                        val elapsed=now()-start
                        report("NSD "+(it+1)+" "+elapsed+" ms")
                        delay(350)
                    }
                    check(g.connect("10.0.2.2:17421",false).isEmpty())
                    return@runBlocking
                }
                if(phase.startsWith("qa-")) {
                    Acceptance(app,::report).run(phase.removePrefix("qa-"))
                    return@runBlocking
                }
                val address=if(relay) {
                    val found=withTimeout(12000) {g.discover().first {it.name.startsWith("BKCutTest-") && it.host.isNotBlank()}}
                    report("NSD "+found.host)
                    found.host
                } else "10.0.2.2:17421"
                val code=g.connect(address,true)
                if(code.isNotEmpty()) {
                    report("compare $code")
                    java.io.File(app.filesDir,"probe.code").writeText(code)
                    withTimeout(90000) {
                        while(true) {
                            delay(800)
                            try {g.confirm(code);break} catch(e:Refusal){if(e.status!=401)throw e}
                        }
                    }
                }
                val d=g.devices.single { it.str("host")==address }
                check(d.getJSONObject("caps").getBoolean("tts") && d.getJSONObject("caps").getBoolean("asr"))
                report("paired, both models available")
                if(relay) {
                    check(g.connect("10.0.2.2:17421",false)=="")
                    check(g.device(d.str("pin"))?.str("host")=="10.0.2.2:17421")
                    report("address changed, same certificate")
                    return@runBlocking
                }
                if(phase=="lost" || phase=="recover") {
                    val prior=g.records.first {it.str("kind")=="captions" && it.str("state")=="已保存"}
                    val path=prior.str("path")
                    val editor=withContext(Dispatchers.Main) {EditorViewModel(app,path)}
                    withTimeout(30000) {editor.ui.first {it.view!=null}}
                    val marker=java.io.File(app.filesDir,"probe.lost")
                    if(phase=="lost") {
                        val id=g.submit(editor,d,"tts","auto","Serena","清晨六点，第一班列车穿过山谷。",null,true,0.0)
                        withTimeout(30000) {g.state.first {g.record(id)?.has("job")==true}}
                        val job=g.record(id)!!.str("job")
                        marker.writeText("$id $job")
                        // Recreate the durable state of a client that lost the HTTP receipt.
                        g.update(id) { it.remove("job");it.put("state","待查询") }
                        report("receipt removed after admission")
                    } else {
                        val (id,job)=marker.readText().split(" ")
                        g.recover()
                        withTimeout(90000) {g.state.first {g.record(id)?.str("state")=="已接收"}}
                        check(g.record(id)!!.str("job")==job && g.wave(id).isFile)
                        val before=api.get(path)
                        check(before.clips.size==2)
                        val clip=before.clips.first {it.id==prior.str("clip")}
                        val snapshot=g.snapshot(path,clip.id)
                        val cmd=Commands
                        api.apply(path,cmd.setClipSpeed(clip.id,2.0))
                        val fast=g.snapshot(path,clip.id)
                        check(!snapshot.sameSource(fast))
                        check(kotlin.math.abs(fast.getJSONObject("source").getDouble("speed")-2.0)<0.01)
                        check(api.undo(path).clips.size==2)
                        check(snapshot.sameSource(g.snapshot(path,clip.id)))
                        api.apply(path,cmd.trimClip(clip.id,"start",0.5,false))
                        val trimmed=g.snapshot(path,clip.id,java.util.UUID.randomUUID().toString())
                        check(!snapshot.sameSource(trimmed))
                        val wav=java.io.File(trimmed.getString("wave"))
                        check(wav.length() in 45L until g.wave(id).length()*2/3)
                        wav.delete()
                        api.undo(path)
                        report("same job recovered, speed and trim revalidated, undo restored source")
                    }
                    return@runBlocking
                }
                val path=api.createProject(app.projectsDir.path,"M1-"+now(),1080,1920,30)
                api.save(path)
                api.close(path,false)
                val editor=withContext(Dispatchers.Main) {EditorViewModel(app,path)}
                withTimeout(30000) {editor.ui.first {it.view!=null}}
                val text="清晨六点，第一班列车穿过山谷。"
                suspend fun waitFor(id:String,state:String):JSONObject=withTimeout(360000) {
                    val db=g.state.first {
                        val t=it.getJSONObject("jobs").getJSONObject(id)
                        t.str("state")==state || t.has("error") || t.str("state") in listOf("失败","待查询","电脑计算中断")
                    }
                    val t=db.getJSONObject("jobs").getJSONObject(id)
                    check(t.str("state")==state) {t.str("state")+" "+t.str("error")+" "+g.message.value}
                    report("$state "+t.str("kind")+" "+(now()-t.getLong("created"))+" ms")
                    t
                }
                val preview=g.submit(editor,d,"tts","auto","Serena",text,null,true,0.0)
                waitFor(preview,"已接收")
                check(api.get(path).clips.isEmpty() && g.wave(preview).length()>44)
                val speech=g.submit(editor,d,"tts","qwen-06","Serena",text,null,false,1.0)
                val done=waitFor(speech,"已保存")
                val placed=api.get(path).clips.single()
                check(placed.id==done.str("target") && kotlin.math.abs(placed.start-1.0)<.034)
                // Simulate the persisted project just before its final save: only the bin entry remains.
                check(api.undo(path).clips.isEmpty())
                g.update(speech) {it.put("state","待保存")}
                delay(400)
                g.place(editor,speech)
                check(waitFor(speech,"已保存").str("job")==done.str("job"))
                val clip=api.get(path).clips.single()
                check(kotlin.math.abs(clip.start-1.0)<.034)
                report("restored missing voice from bin, original job")
                g.place(editor,speech)
                delay(500)
                check(api.get(path).clips.size==1)
                val full=g.submit(editor,d,"text","tiny","","",clip.id,false,0.0)
                val captions=g.submit(editor,d,"captions","auto","","",clip.id,false,0.0)
                check(waitFor(full,"全文").getJSONObject("payload").str("text").isNotEmpty())
                val task=waitFor(captions,"待校对")
                val parts=task.getJSONObject("payload").getJSONArray("segments")
                check(parts.length()>0 && !parts.getJSONObject(0).has("words"))
                g.edit(captions,0,"清晨六点，第一班列车穿过山谷。")
                delay(700)
                g.place(editor,captions)
                val savedCaptions=waitFor(captions,"已保存")
                val count=api.get(path).clips.size
                check(count>1)
                check(api.undo(path).clips.size==1)
                g.update(captions) {it.put("state","待保存")}
                delay(400)
                g.place(editor,captions)
                check(waitFor(captions,"已保存").str("job")==savedCaptions.str("job"))
                check(api.get(path).clips.size==count)
                // A missing acknowledgement with the titles present must not replay.
                g.update(captions) {it.put("state","待保存")}
                delay(400)
                g.place(editor,captions)
                waitFor(captions,"已保存")
                check(api.get(path).clips.size==count)
                report("restored missing captions and verified existing titles without duplicate")
                val closed=CompletableDeferred<Unit>()
                withContext(Dispatchers.Main) {editor.close {closed.complete(Unit)}}
                withTimeout(15000) {closed.await()}
                val saved=api.open(path)
                check(saved.clips.size>1 && saved.clips.any {it.id==clip.id})
                api.close(path,false)
                report("saved and reopened, "+saved.clips.size+" clips")
            }
            finish(0,Bundle().apply {putString("result","PASS")})
        } catch(t:Throwable) {
            finish(1,Bundle().apply {putString("failure",t.stackTraceToString().take(1500))})
        }
    }
}

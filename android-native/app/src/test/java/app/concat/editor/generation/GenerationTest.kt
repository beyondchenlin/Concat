// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.generation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GenerationTest {
    @Test fun syncPermissionDoesNotRetireSpeechJobs() {
        assertTrue(authorizationFailure(Refusal(401)))
        assertFalse(authorizationFailure(Refusal(403)))
    }
    @Test fun historyKeepsOriginalReceiptsAndOrdersNewestFirst() {
        assertTrue(JSONObject().historyByDate().isEmpty())
        val earlier=JSONObject().put("created",1L)
        val latest=JSONObject().put("created",3L)
        val db=JSONObject().put("jobs",JSONObject().put("a",earlier).put("b",latest))
        val result=db.historyByDate()
        assertEquals(listOf(latest,earlier),result)
        assertSame(latest,db.getJSONObject("jobs").getJSONObject("b"))
    }

    @Test fun warmupBlocksCachedModelsAndAcceptsOlderServices() {
        val caps=JSONObject("""{"checking":true,"tts":true,"asr":true}""")
        assertTrue(caps.preparing())
        assertTrue(caps.installed(true).isEmpty())
        assertTrue(caps.installed(false).isEmpty())
        assertTrue(caps.preparationHint().contains("预热中"))
        caps.put("totalModels",5).put("checkedModels",3).put("checkingModel","qwen-17")
        assertTrue(caps.preparationHint().contains("1.7B（第 4/5 项）"))
        caps.put("checkingModel","unexpected")
        assertFalse(caps.preparationHint().contains("unexpected"))
        caps.put("checking",false).put("checkFailed",true)
        assertTrue(caps.installed(true).isEmpty())
        assertTrue(caps.preparationHint().contains("失败"))
        caps.remove("checkFailed")
        assertFalse(caps.preparing())
        assertEquals("qwen-06",caps.installed(true).resolveModel("auto"))
    }

    @Test fun chooseOnlyInstalledAndNeverSubstituteAnExplicitModel() {
        val caps=JSONObject("""{"tts":true,"asr":true,"ttsModels":["qwen-06","qwen-17"],"asrModels":["tiny","other","small"]}""")
        assertEquals("qwen-17",caps.installed(true).resolveModel("auto"))
        assertEquals("small",caps.installed(false).resolveModel("auto"))
        assertEquals("tiny",caps.installed(false).resolveModel("tiny"))
        assertNull(caps.installed(false).resolveModel("base"))
        assertNull(caps.installed(false).resolveModel("other"))
        assertTrue(caps.put("tts",false).installed(true).isEmpty())
        assertTrue(caps.put("asrModels",org.json.JSONArray()).installed(false).isEmpty())
    }
    @Test fun oldServiceAndOldReceiptsRemainReadable() {
        val caps=JSONObject("""{"asr":true,"tts":true}""")
        assertEquals(listOf("tiny"),caps.installed(false))
        assertEquals(listOf("qwen-06"),caps.installed(true))
        val t=JSONObject("""{"kind":"text","model":"auto"}""")
        assertEquals("tiny",t.expectedModel())
        assertEquals("small",t.put("resolved","small").expectedModel())
        assertEquals("base",t.put("model","base").expectedModel())
    }
    @Test fun connectionIdentityFollowsAccountAddressAndDeviceSwitches() {
        val d=JSONObject("""{"pin":"cert","account":"one","host":"10.0.2.2:17421","checked":100}""")
        assertTrue(d.enabledDevice())
        val key=d.connectionKey()
        for(field in listOf("pin","account","host","checked"))assertNotEquals(key,d.copyJson().put(field,"new").connectionKey())
        assertFalse(d.copyJson().put("off",true).enabledDevice())
        assertFalse(d.copyJson().put("revoked",true).enabledDevice())
        assertEquals(listOf(350L,900L,2000L,4000L,8000L,15000L,15000L),(1..7).map(::retryMillis))
    }
    @Test fun directConnectionIsLocalAndCannotInjectAUrl() {
        assertEquals("10.0.2.2:17421", endpoint("10.0.2.2"))
        assertEquals("172.31.0.1:7443", endpoint("172.31.0.1:7443"))
        for (value in listOf("https://10.0.0.1","10.0.0.1:123/foo","10.0.0.1:0","172.32.1.1",
            "8.8.8.8","192.168.1.7:81@host","10.1.2.03","127.0.0.1")) {
            assertTrue(value,runCatching {endpoint(value)}.isFailure)
        }
    }

    @Test fun rejectEstimatedOverlappingAndOutOfWindowSegments() {
        val data = JSONObject("""{"segments":[{"start":4,"end":6,"text":"清晨","timing":"original"}]}""")
        val clip = validatedSegments(data,8.0).single()
        assertEquals(12.0,10.0+clip.start/2,0.0)
        assertEquals(13.0,10.0+clip.end/2,0.0)
        assertNull(clip.words)
        assertTrue(runCatching { validatedSegments(data,5.5) }.isFailure)
        val items = data.getJSONArray("segments")
        items.getJSONObject(0).put("timing","estimated")
        assertTrue(runCatching { validatedSegments(data,8.0) }.isFailure)
        items.getJSONObject(0).put("timing","original")
        items.put(items.getJSONObject(0).copyJson().put("start",5.0))
        assertTrue(runCatching { validatedSegments(data,8.0) }.isFailure)
    }

    @Test fun keepOriginalWordTimesOnlyWhileTheyMatchTheLine() {
        val data = JSONObject("""{"segments":[{"start":0.1,"end":1,"text":"你好！","timing":"original","words":[{"start":0.1,"end":0.4,"text":"你"},{"start":0.5,"end":1,"text":"好！"}]}]}""")
        val line = data.getJSONArray("segments").getJSONObject(0)
        assertEquals(2, validatedSegments(data,1.0).single().words!!.length())
        line.put("originalText","你好！").put("text","大家好！")
        assertNull(validatedSegments(data,1.0).single().words)
        line.put("text","你好！").getJSONArray("words").getJSONObject(1).put("start",0.3)
        assertNull(validatedSegments(data,1.0).single().words)
    }

    @Test fun malformedWordDetailsDoNotPreventProofreadingOrShowUnsafeRows() {
        val data = JSONObject("""{"text":"早","segments":[{"start":0,"end":1,"text":"早","timing":"original","words":[null]}]}""")
        val line = data.getJSONArray("segments").getJSONObject(0)
        assertEquals("待校对", receivedState("captions", data, 1.0))
        assertNull(line.validatedWords())
        assertNull(validatedSegments(data, 1.0).single().words)
        val token = JSONObject("""{"start":0,"end":0.5,"text":"早","estimated":true}""")
        line.getJSONArray("words").put(0, token)
        assertNull(line.validatedWords())
        token.remove("estimated")
        assertSame(line.getJSONArray("words"), line.validatedWords())
    }

    @Test fun selectionFollowsNewSheetAndRejectsChangedSource() {
        assertEquals("B",initialCaptionClip(listOf("A","B"),"B","A"))
        assertEquals("B",initialCaptionClip(listOf("B"),null,"A"))
        val approved=JSONObject("""{"project":"p","timeline":"t","session":7,"at":3,"source":{"clip":"B","stream":1}}""")
        approved.checkApproved(approved.copyJson())
        listOf(approved.copyJson().put("session",8), approved.copyJson().put("at",8),
            approved.copyJson().also { it.getJSONObject("source").put("stream",2) }).forEach {
            assertTrue(runCatching { approved.checkApproved(it) }.isFailure)
        }
    }

    @Test fun revokeOnlyRetiresTheOldAccountAndPreservesReceivedResults() {
        val db=JSONObject("""{"jobs":{
          "a":{"state":"取消中","pin":"p","account":"a"},
          "b":{"state":"待查询","pin":"p","account":"b"},
          "c":{"state":"已接收","pin":"p","account":"a","ack":true}
        }}""")
        db.retire("p","a")
        val jobs=db.getJSONObject("jobs")
        assertFalse(jobs.getJSONObject("a").unfinished())
        assertTrue(jobs.getJSONObject("b").unfinished())
        assertFalse(jobs.getJSONObject("c").has("ack"))
        assertEquals("已接收",jobs.getJSONObject("c").str("state"))
    }

    @Test fun silenceTerminatesAndBadTimingKeepsOnlyFullText() {
        assertTrue(runCatching { receivedState("text",JSONObject().put("text"," "),0.0) }.isFailure)
        val data=JSONObject("""{"text":"早上好","segments":[{"start":1,"end":4,"text":"早上好","timing":"original"}]}""")
        assertEquals("仅全文",receivedState("captions",data,3.0))
        assertFalse(data.has("segments"))
        assertEquals("早上好",data.str("text"))
    }

    @Test fun missingTitlesCanBeReaddedButPartialOrUnrelatedTitlesAreNotReceipts() {
        val task=JSONObject("""{"target":"t","titles":["a","b"],"priorCaptions":[]}""")
        fun title(id:String)=app.concat.editor.api.Clip(id,"t","","",app.concat.editor.api.ClipKind.Text,
            1.0,2.0,0.0,1.0,1.0,null,caption=true)
        assertNull(recoverCaptionTrack(task,emptyList()))
        assertEquals("t",recoverCaptionTrack(task,listOf(title("a"),title("b"))))
        assertTrue(runCatching {recoverCaptionTrack(task,listOf(title("a")))}.isFailure)
        assertTrue(runCatching {recoverCaptionTrack(task,listOf(title("other").copy(caption=false)))}.isFailure)
    }

    @Test fun orphanCleanupProtectsJournaledWaves() {
        val folder=java.nio.file.Files.createTempDirectory("network-download").toFile()
        try {
            val id=java.util.UUID.randomUUID().toString()
            val partial=folder.resolve("$id.part").apply { createNewFile() }
            val orphan=folder.resolve(java.util.UUID.randomUUID().toString()+".wav").apply {createNewFile()}
            val complete=folder.resolve("$id.wav").apply { createNewFile() }
            cleanDownloads(folder,JSONObject("""{"jobs":{"$id":{"manifest":{}}}}"""))
            assertFalse(partial.exists())
            assertFalse(orphan.exists())
            assertTrue(complete.exists())
        } finally {folder.deleteRecursively()}
    }

    @Test fun revalidateSelectedStreamAndProject() {
        val task=JSONObject("""{"project":"p","timeline":"t","source":{"clip":"c","stream":2,"speed":2}}""")
        assertTrue(task.sameSource(task.copyJson().put("at",15)))
        assertFalse(task.sameSource(task.copyJson().put("project","q")))
        assertFalse(task.sameSource(task.copyJson().also { it.getJSONObject("source").put("stream",0) }))
        assertFalse(task.sameSource(task.copyJson().also { it.getJSONObject("source").put("speed",1) }))
    }
}

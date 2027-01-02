// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

class MaterialQueueTest {
    @get:Rule val folder = TemporaryFolder()
    private val stored = linkedMapOf<String, String>()
    private val published = linkedMapOf<String, JSONObject>()
    private var failAtCommit = false
    private val first = "https://www.douyin.com/video/7312345678901234567"
    private val second = "https://www.douyin.com/video/7312345678901234568"
    private val third = "https://www.douyin.com/video/7312345678901234569"
    private val short = "https://v.douyin.com/abcd/"
    private val queue by lazy { newQueue() }
    private fun newQueue() = MaterialDownloads({ folder.root }) { edit ->
        edit.publish?.let {
            if (failAtCommit) throw IOException("simulated disk failure")
            published[edit.clearPending] = it
        }
        edit.remove.forEach(stored::remove)
        edit.put.forEach { stored[it.id] = it.encode() }
    }.also { it.restore(stored.values.map(DownloadJob::decode)) }

    private fun input(url: String) = DownloadRequest(MaterialSourceParser(url))
    private fun submit(vararg urls: String) = queue.admit(DownloadKind.SINGLE, urls.map(::input))
    private fun retry(job: DownloadJob) = input(job.link).copy(previousId = job.id)
    private fun start(): DownloadJob = submit(first).single().also { assertNotNull(queue.begin(it.id)) }
    private fun video(job: DownloadJob): JSONObject {
        val files = DownloadFiles(folder.root, job.id)
        files.prepare()
        File(files.stage, "video.mp4").writeText("abc")
        return JSONObject().put("site", "抖音").put("id", job.key.substringAfter('-'))
            .put("file", "${files.target.name}/video.mp4").put("bytes", 3)
    }

    @Test fun interruptedXhsNoteCanRefreshItsShortLinkWithoutSavingQueryParameters() {
        val short = "https://xhslink.com/o/example"
        val canonical = "https://www.xiaohongshu.com/explore/1234567890abcdef12345678"
        val job = submit("$short?secret=1").single()
        queue.begin(job.id)
        val note = MaterialSourceParser("$canonical?xsec_token=secret")
        note.restoreXhsShare(short)
        queue.bind(job.id, note)
        assertFalse(stored.getValue(job.id).contains("secret"))
        val restarted = newQueue()
        val interrupted = restarted.jobs.value.getValue(job.id)
        val fresh = "https://xhslink.com/o/fresher"
        val local = JSONObject().put("site","小红书").put("id",note.workId).put("shareLink",fresh)
        assertEquals(fresh, interrupted.retryRequest(local).source.xhsShare)
        assertEquals(short, interrupted.retryRequest(local.put("id","aaaaaaaaaaaaaaaaaaaaaaaa")).source.xhsShare)
        val replacement = restarted.admit(DownloadKind.SINGLE, listOf(interrupted.retryRequest(null))).single()
        assertEquals(note.workKey, replacement.key)
        assertEquals(canonical, replacement.link)
        assertEquals(short, restarted.begin(replacement.id)!!.source.xhsShare)
        for (bad in listOf("$short?secret=1", "https://v.kuaishou.com/example", canonical)) {
            assertThrows(IllegalArgumentException::class.java) { note.restoreXhsShare(bad) }
        }
    }

    @Test fun xhsFallbackKeepsOnlyTheCurrentWorksAccessParametersInMemory() {
        val page = "https://www.xiaohongshu.com/discovery/item/1234567890abcdef12345678"
        val signed = "$page?xsec_token=private%2B123&xsec_source=app_share"
        val source = MaterialSourceParser("$signed&other=discard")
        assertEquals(signed, source.fallbackLink)
        assertEquals(signed, source.browserLink)
        assertTrue(source.sameVideoPage(signed))
        assertFalse(source.sameVideoPage(signed.replace("1234567890", "0987654321")))
        assertNull(MaterialSourceParser("https://xhslink.com/o/example").browserLink)
        assertFalse(source.publicDownloadLink().contains("private"))
    }

    @Test fun signedLinksAndPlayerSelectionsAreEphemeral() {
        val req = input("$first?token=secret#fragment").copy(player = "https://a.douyinvod.com/?sig=secret")
        val job = queue.admit(DownloadKind.PLAYER, listOf(req)).single()
        assertEquals(first, job.link)
        assertEquals(req.player, queue.begin(job.id)?.player)
        assertFalse(stored.values.any { "secret" in it || "douyinvod" in it })
        val restarted = newQueue()
        assertNull(restarted.begin(job.id))
        val replacement = restarted.admit(DownloadKind.SINGLE, listOf(retry(job))).single()
        assertNull(restarted.begin(replacement.id)?.player)
    }

    @Test fun historyRoundTripsResolvedAndPendingLinksWithoutCredentials() {
        val short = "https://xhslink.com/o/test123"
        val pending = "https://v.kuaishou.com/test123"
        val row = JSONObject().put("site", "小红书").put("id","1234567890abcdef12345678")
            .put("shareLink", short).put("state", "已删除").put("studyDraft", "secret")
            .put("profile","https://www.xiaohongshu.com/user/profile/example?xsec_token=secret")
            .put("cover","https://example.com/thumb?key=secret").put("audio","content://local/secret")
        val direct = java.io.ByteArrayOutputStream()
        MaterialWorkTable.writeCsv(listOf(row), direct)
        assertFalse(direct.toString("UTF-8").contains("secret"))
        for (zip in listOf(false, true)) {
            val file = folder.newFile()
            MaterialWorkTable.writeSharePackage(listOf(row, MaterialWorkTable.pendingRow(pending)), file, zip)
            val parsed = file.inputStream().use { MaterialWorkTable.readSharePackage(it) }
            val saved = parsed.items.getValue("XHS-1234567890abcdef12345678")
            assertEquals("已删除", saved.getString("state"))
            assertEquals(short, MaterialWorkTable.shareLink(saved))
            assertFalse(saved.toString().contains("secret"))
            assertEquals(setOf(pending), parsed.pendingLinks)
        }
        assertEquals(short, PersonalPackage.clean(row, MaterialSite.XHS).getString("shareLink"))
        for (bad in listOf("$short?xsec_token=secret", pending, "https://invalid.example/o/test123")) {
            assertFalse(MaterialWorkTable.sanitizeForShare(row.put("shareLink", bad)).has("shareLink"))
            assertFalse(PersonalPackage.clean(row, MaterialSite.XHS).has("shareLink"))
        }
    }

    @Test fun onlyRecognizedPublicShortPathsSurviveRestart() {
        for (url in listOf(short, "https://v.kuaishou.com/abc/", "https://xhslink.com/a/abc123",
            "https://www.instagram.com/share/reel/abc123/")) {
            val job = submit("$url?secret=1").single()
            assertEquals(url, job.link)
            assertEquals(job, DownloadJob.decode(stored.getValue(job.id)))
        }
        val unsafe = submit("https://www.douyin.com/unknown/session-data?secret=2").single()
        assertTrue(unsafe.link.isEmpty())
        assertFalse(stored.values.any { "secret" in it || "session-data" in it })
    }

    @Test fun concurrentEntryPointsHaveOneOwner() {
        val workers = Executors.newFixedThreadPool(4)
        try {
            val attempts = (1..30).map { index ->
                workers.submit<Int> {
                    queue.admit(DownloadKind.entries[index % 3], listOf(input("$first?share=$index"))).size
                }
            }
            assertEquals(1, attempts.sumOf { it.get() })
            assertEquals(1, stored.size)
        } finally { workers.shutdown() }
    }

    @Test fun bindingMovesReceiptAndRejectsDifferentOrBusyWork() {
        val job = submit(short).single()
        queue.begin(job.id)
        queue.bind(job.id, MaterialSourceParser(first))
        assertEquals(first, DownloadJob.decode(stored.getValue(job.id)).link)
        assertTrue(submit(first).isEmpty())
        assertThrows(MaterialReasonException::class.java) { queue.bind(job.id, MaterialSourceParser(second)) }
        val duplicate = submit(short).single()
        queue.begin(duplicate.id)
        assertThrows(MaterialReasonException::class.java) { queue.bind(duplicate.id, MaterialSourceParser(first)) }
        assertEquals(setOf(job.id), stored.keys)
    }

    @Test fun tableKeyMismatchCannotConsumeOtherJobs() {
        val job = submit(first).single()
        assertThrows(MaterialReasonException::class.java) {
            queue.admit(DownloadKind.TABLE, listOf(input(second).copy(expectedKey = job.key)))
        }
        assertEquals(setOf(job.id), stored.keys)
    }

    @Test fun pauseIsScopedAndDoesNotInterruptActiveWork() {
        val pair = queue.admit(DownloadKind.PROFILE, listOf(input(first), input(second), input(second)))
        assertEquals(2, pair.size)
        val other = submit(third).single()
        queue.begin(pair.first().id)
        queue.pause(setOf(pair.first().group))
        assertNull(queue.begin(pair.last().id))
        assertEquals(DownloadPhase.PAUSED, queue.jobs.value[pair.last().id]?.phase)
        assertNotNull(queue.begin(other.id))
        queue.complete(pair.first().id, pair.first().key)
        assertEquals(2, stored.size)
    }

    @Test fun platformGateLeavesOtherSitesRunnableWithinTheSameGroup() {
        val jobs = submit(first, second, "https://www.kuaishou.com/short-video/abc123")
        queue.begin(jobs[0].id)
        queue.failed(jobs[0].id, "需要登录")
        queue.pause(setOf(jobs[0].group), MaterialSite.DY, "需要登录")
        assertNull(queue.begin(jobs[1].id))
        assertEquals("需要登录", queue.jobs.value[jobs[1].id]?.status)
        assertNotNull(queue.begin(jobs[2].id))
    }

    @Test fun staleRetryAndDismissCannotRemoveReplacement() {
        val old = start()
        queue.failed(old.id, "线路超时")
        val again = queue.admit(DownloadKind.SINGLE, listOf(retry(old))).single()
        queue.dismiss(old.id)
        queue.dismiss(again.id)
        assertTrue(queue.admit(DownloadKind.SINGLE, listOf(retry(old))).isEmpty())
        queue.failed(again.id, "还未完成")
        queue.dismiss(again.id)
        assertTrue(stored.isEmpty())
    }

    @Test fun coldStartKeepsLastProgressAndOnlyCleansPrivateStage() {
        val job = start()
        video(job)
        val oldFile = folder.newFile("old.mp4").apply { writeText("old") }
        queue.progress(job.id, "模拟进度", 61)
        queue.progress(job.id, "模拟进度", 62)
        val after = newQueue()
        assertEquals(61, after.jobs.value[job.id]?.percent)
        assertEquals(DownloadPhase.INTERRUPTED, after.jobs.value[job.id]?.phase)
        assertFalse(DownloadFiles(folder.root, job.id).stage.exists())
        assertEquals("old", oldFile.readText())
        assertNull(after.begin(job.id))
        assertTrue(published.isEmpty())
    }

    @Test fun recoveryCompletesValidatedRenameOnceWithoutNetwork() {
        val job = start()
        val info = video(job)
        stored[job.id] = job.copy(phase = DownloadPhase.PUBLISHING, ready = info.toString()).encode()
        assertTrue(newQueue().jobs.value.isEmpty())
        assertEquals("abc", File(folder.root, published.getValue(job.key).getString("file")).readText())
        assertTrue(newQueue().jobs.value.isEmpty())
        assertEquals(1, published.size)
    }

    @Test fun indexFailureAfterRenameCanRecoverWithoutOverwriting() {
        val job = start()
        val info = video(job)
        failAtCommit = true
        assertThrows(IOException::class.java) { queue.publish(job.id, job.key, info) }
        queue.failed(job.id, "保存中断")
        assertTrue(submit(first).isEmpty())
        val original = File(folder.root, info.getString("file"))
        assertTrue(original.exists())
        failAtCommit = false
        newQueue()
        assertEquals("abc", original.readText())
        assertEquals(setOf(job.key), published.keys)
        assertTrue(stored.isEmpty())
    }

    @Test fun partialMixedAlbumNeverPublishesUntilEveryPageMatches() {
        val job = start()
        val files = DownloadFiles(folder.root, job.id)
        files.prepare()
        val pages = JSONArray()
        for (name in listOf("p1.img", "p2.mp4")) pages.put(JSONObject()
            .put("video", name.endsWith(".mp4")).put("file", "${files.target.name}/$name").put("bytes", 3))
        val info = JSONObject().put("site", "DY").put("id", job.key.substringAfter('-'))
            .put("album", pages).put("bytes", 6).put("pageCount", 2)
        File(files.stage, "p1.img").writeText("img")
        File(files.stage, "p2.mp4").writeText("xy")
        assertThrows(IllegalArgumentException::class.java) { queue.publish(job.id, job.key, info) }
        val after = newQueue()
        assertTrue(published.isEmpty())
        assertFalse(files.target.exists())
        File(files.stage, "p2.mp4").writeText("xyz")
        after.reconcile(job.id)
        assertTrue(files.target.exists())
        assertTrue(stored.isEmpty())
        assertEquals(2, published.getValue(job.key).getJSONArray("album").length())
    }

    @Test fun wrongTargetAndMismatchedOwnerCannotPublish() {
        val job = start()
        val info = video(job)
        val files = DownloadFiles(folder.root, job.id)
        assertThrows(IllegalArgumentException::class.java) { files.publish("DY-123", info) }
        assertThrows(IllegalArgumentException::class.java) { files.publish(job.key, info.put("file", "../old.mp4")) }
        assertFalse(files.target.exists())
    }
    @Test fun qualityAndCoverSurviveRestartRetryAndOldJobsDefaultToBest() {
        val prefs = DownloadOptions(standard = true, cover = false)
        val job = queue.admit(DownloadKind.TABLE, listOf(input(first)), prefs).single()
        val restarted = newQueue()
        val next = restarted.admit(DownloadKind.TABLE, listOf(retry(job))).single()
        assertEquals(prefs, next.options)
        val legacy = JSONObject(next.encode()).apply { remove("standard"); remove("cover") }
        assertEquals(DownloadOptions(), DownloadJob.decode(legacy.toString()).options)
    }

    @Test fun retryUsesImportedSameWorkMobileEntryWithoutLosingPreferences() {
        val url = "https://www.kuaishou.com/short-video/abc123"
        val mobile = "https://v.m.chenzhongtech.com/fw/long-video/abc123"
        val options = DownloadOptions(standard = true, cover = false)
        val old = queue.admit(DownloadKind.TABLE, listOf(input(url)), options).single()
        queue.failed(old.id, "empty")
        val different = JSONObject().put("url", mobile.replace("abc123","other123"))
        assertEquals(url, old.retryRequest(different).source.publicDownloadLink())
        val updated = old.retryRequest(JSONObject().put("url", "$mobile?shareToken=private"))
        val next = queue.admit(DownloadKind.TABLE, listOf(updated)).single()
        assertEquals(old.trace, next.trace)
        assertEquals(options, next.options)
        assertEquals(mobile, next.link)
        assertEquals(1, stored.size)
    }

    @Test fun restoredOriginalClearsOnlyItsOwnRetryAfterSuccessfulCommit() {
        val jobs = submit(first, second)
        val row = jobs.first()
        assertThrows(IllegalStateException::class.java) { queue.restoreOriginal(row.key) { fail() } }
        queue.failed(row.id, "empty")
        assertThrows(IOException::class.java) { queue.restoreOriginal(row.key) { throw IOException() } }
        assertTrue(row.id in queue.jobs.value)
        queue.restoreOriginal(row.key) { edit ->
            assertTrue(edit.complete)
            assertEquals(row.key, edit.clearPending)
            assertEquals(setOf(row.id), edit.remove)
        }
        assertEquals(setOf(jobs.last().id), queue.jobs.value.keys)
    }
}

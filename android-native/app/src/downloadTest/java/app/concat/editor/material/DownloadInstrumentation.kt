// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import app.concat.editor.MainActivity
import app.concat.editor.concat
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/** Runs only in the isolated debug test package. All platform responses are local fixtures. */
class DownloadInstrumentation : Instrumentation() {
    private var phase = ""
    private var sample: String? = null
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        phase = arguments?.getString("phase").orEmpty()
        sample = arguments?.getString("publicWork")
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(targetContext.packageName == "com.beyondchenlin.bkcut.synctest")
            if (phase == "package" || phase == "reopen") {
                checkWindowsPackage()
                result.putString("status", "passed-$phase")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (phase == "seed" || phase == "restore") {
                checkRestart()
                result.putString("status", "passed-$phase")
                finish(Activity.RESULT_OK, result)
                return
            }
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val store = targetContext.concat.materials
            val queue = store.downloads
            if (phase == "cookie-e2e") {
                val imported = PlatformCookieCodec.importIntoWebView(
                    MaterialSite.IG,
                    "# Netscape HTTP Cookie File\n.instagram.com\tTRUE\t/\tTRUE\t2147483647\tsessionid\temu_test_session\n.evil.com\tTRUE\t/\tTRUE\t0\tbad\tnope\n",
                )
                check(imported == 1) { "expected 1 imported cookie, got $imported" }
                check(PlatformSession.hasSession(MaterialSite.IG)) { "expected IG session after import" }
                val exportedFile = checkNotNull(PlatformCookieCodec.exportSiteCookiesFile(MaterialSite.IG, targetContext.cacheDir))
                val text = try { exportedFile.readText() } finally { exportedFile.delete() }
                check(text.contains("sessionid\temu_test_session") && !text.contains("evil.com")) { "unexpected export: $text" }
                PlatformCookieCodec.clearSiteCookies(MaterialSite.IG)
                check(!PlatformSession.hasSession(MaterialSite.IG)) { "expected IG session cleared" }
                result.putString("status", "passed-cookie-e2e")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (phase == "scheme-b" || phase == "fallback-ab" || phase == "fallback-after-download-fail") {
                val link = checkNotNull(sample) { "missing publicWork" }
                val source = MaterialSourceParser(link)
                val req = when (phase) {
                    "scheme-b" -> DownloadRequest(source, forceYtDlp = true)
                    "fallback-after-download-fail" -> {
                        // Resolve succeeds in Scheme A -> DownloadFiles.prepare() runs -> candidate download returns 404 -> must discard stage and fall back cleanly to Scheme B!
                        val clip = "https://instagram.fsac1-2.fna.fbcdn.net/broken-candidate.mp4"
                        val html = """<script data-sjs>{"xig_polaris_media":{"if_not_gated_logged_out":{"code":"${source.workId}","video_versions":[{"url":"$clip"}]}}}</script>"""
                        val failingDownloadA = MaterialSourceParser(link, { url ->
                            if (url.toString() == clip) Reply(url, ByteArray(0), status = 404)
                            else Reply(url, html.toByteArray())
                        }, { false })
                        DownloadRequest(failingDownloadA)
                    }
                    else -> {
                        // Force Scheme A to fail with an empty HTML page so MaterialTransferService triggers Scheme B automatically.
                        val failingA = MaterialSourceParser(link, { url ->
                            Reply(url, "<html><body>empty-page-force-fallback</body></html>".toByteArray())
                        }, { false })
                        DownloadRequest(failingA)
                    }
                }
                val job = queue.admit(DownloadKind.SINGLE, listOf(req)).single()
                activity.startForegroundService(Intent(activity, MaterialTransferService::class.java)
                    .putExtra("download_group", job.group))
                val deadline = SystemClock.elapsedRealtime() + 240000
                while (queue.jobs.value[job.id]?.live == true && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(250)
                }
                val pending = queue.jobs.value[job.id]
                check(pending == null) { pending?.status.orEmpty() }
                val saved = checkNotNull(store.itemByKey(source.workKey))
                check(saved.downloaded && saved.width > 0 && saved.height > 0 && saved.durationMs > 0)
                val ver = YtDlpFallbackEngine.engineVersion(targetContext)
                result.putString("status", "passed-$phase")
                result.putString("engineVersion", ver)
                result.putString("media", "${saved.key} ${saved.width}x${saved.height} ${saved.durationMs}ms ${saved.bytes}B author=${saved.author}")
                finish(Activity.RESULT_OK, result)
                return
            }
            if (phase == "onnx-native" || phase == "onnx-translated") {
                checkInference(phase == "onnx-translated")
                result.putString("status", "passed-$phase")
                finish(Activity.RESULT_OK, result)
                return
            }
            sample?.let { link ->
                val source = MaterialSourceParser(link)
                check(source.publicDownloadLink() == link && !source.isProfile)
                val job = queue.admit(DownloadKind.SINGLE, listOf(DownloadRequest(source))).single()
                activity.startForegroundService(Intent(activity, MaterialTransferService::class.java)
                    .putExtra("download_group", job.group))
                val deadline = SystemClock.elapsedRealtime() + 240000
                while (queue.jobs.value[job.id]?.live == true && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(250)
                }
                val pending = queue.jobs.value[job.id]
                check(pending == null) { pending?.status.orEmpty() }
                val saved = checkNotNull(store.itemByKey(source.workKey))
                check(saved.downloaded)
                result.putString("status", "passed-public-work")
                result.putString("media", "${saved.key} ${saved.width}x${saved.height} ${saved.durationMs}ms ${saved.bytes}B")
                finish(Activity.RESULT_OK, result)
                return
            }
            val seed = System.currentTimeMillis().toString()
            val movie = File(targetContext.cacheDir, "download-test.mp4").readBytes()
            val picture = ByteArrayOutputStream().apply {
                val image = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
                image.eraseColor(0xffab7733.toInt())
                check(image.compress(Bitmap.CompressFormat.PNG, 100, this))
                image.recycle()
            }.toByteArray()
            val bad = "https://v1.douyinvod.com/bad"
            val good = "https://v2.douyinvod.com/good"
            val pictureUrl = "https://a.douyinpic.com/slide"
            val media = mapOf(bad to "0000ftypisom-not-a-video".toByteArray(), good to movie, pictureUrl to picture)
            val seen = mutableListOf<String>()
            fun source(id: String, note: Boolean): DownloadRequest {
                val work = if (note) "note" else "video"
                val page = if (note) "slides" else "video"
                val html = if (note) {
                    val slide = """{"url_list":["$pictureUrl"]}"""
                    """<script>{"aweme_id":"$id","image_count":2,"images":[$slide,$slide]}</script>"""
                } else """<script>{"aweme_id":"$id","video":{"play_addr":{"url_list":["$bad","$good"]}}}</script>"""
                val parser = MaterialSourceParser("https://www.douyin.com/$work/$id", { url ->
                    val link = url.toString()
                    seen.add(link)
                    val data = if (link == "https://www.iesdouyin.com/share/$page/$id/") html.toByteArray()
                        else media[link] ?: error("Unexpected HTTP request")
                    Reply(url, data)
                }, { false })
                return DownloadRequest(parser)
            }
            val inputs = listOf(source(seed + "01", false), source(seed + "02", true))
            val jobs = queue.admit(DownloadKind.PROFILE, inputs)
            check(jobs.size == 2)
            activity.startForegroundService(Intent(activity, MaterialTransferService::class.java)
                .putExtra("download_group", jobs.first().group))
            val deadline = SystemClock.elapsedRealtime() + 90000
            while (jobs.any { queue.jobs.value[it.id]?.live == true } && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(150)
            }
            jobs.forEach { task ->
                val remaining = queue.jobs.value[task.id]
                check(remaining == null) { remaining?.status.orEmpty() }
            }
            check(seen.indexOf(bad) >= 0 && seen.indexOf(bad) < seen.indexOf(good))
            check(seen.count { it == pictureUrl } == 2)
            val restored = MaterialStore(targetContext)
            val video = checkNotNull(restored.itemByKey(jobs.first().key))
            check(video.downloaded && video.width == 320 && video.height == 180 && video.durationMs > 0)
            check(video.localFile!!.readBytes().contentEquals(movie))
            val album = checkNotNull(restored.itemByKey(jobs.last().key))
            check(album.downloaded && album.albumFiles.size == 2 && album.albumFiles.distinct().size == 2)
            check(album.albumFiles.all { it.readBytes().contentEquals(picture) })
            result.putString("checks", "foreground,invalid-video-fallback,320x180,album-two-pages,index-reopen")
            result.putString("status", "passed")
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            android.util.Log.e("DownloadTest", "Failed", error)
            result.putString("failure", error.toString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    // Use a fresh isolated install. A cached analysis must never stand in
    // for creating a real session or testing the native bridge guard.
    private fun checkInference(translated: Boolean) = kotlinx.coroutines.runBlocking {
        val clip = File(targetContext.cacheDir, "story.mp4")
        check(clip.isFile)
        val model = File(targetContext.filesDir, "app.concat.editor/material-models/transnetv2.onnx")
        check(model.length() == 31248056L)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(model.readBytes())
        check(digest.joinToString("") { "%02x".format(it) } ==
            "336870e6f49bf6aaefacbc1277dcc03ef20dda4ce6377b28df92f26d7a1645b2")
        val api = targetContext.concat.api
        val request = JSONObject().put("method", "material.analyze").put("path", clip.absolutePath)
            .put("task", "onnx-probe").put("action", "read")
        for (advanced in if (translated) listOf(true, false) else listOf(true)) {
            val prior = api.request(request.put("advanced", advanced)) as JSONObject
            check(prior.getJSONArray("shots").length() == 0) {
                "Cached shots (advanced=$advanced). Reinstall the isolated app before this probe."
            }
        }
        request.put("action", "shots").put("advanced", true)
        val answer = runCatching { api.request(request) as JSONObject }
        if (translated) {
            check(answer.exceptionOrNull()?.message?.contains("x86_64") == true) {
                "ARM64 translation should return an actionable model error: $answer"
            }
            // Even after that request, the editor's non-ONNX detector works.
            check((api.request(request.put("advanced", false)) as JSONObject)
                .getJSONArray("shots").length() == 4)
        } else {
            check(answer.getOrThrow().getJSONArray("shots").length() == 4)
        }
    }

    // Input comes from the Windows private_package_device test. Use an
    // isolated profile and two processes so an in-memory write cannot pass.
    private fun checkWindowsPackage() {
        val store = targetContext.concat.materials
        val input = File(targetContext.cacheDir, "Windows.bkmat")
        val keys = listOf("DY-6666666666666666666", "XHS-12345678901234567890abcd")
        val probe = targetContext.getSharedPreferences("download-test-only", 0)
        if (phase == "package") {
            check(keys.none { store.itemByKey(it) != null })
            val before = store.mediaRoot.list().orEmpty().toSet()
            val corrupt = input.readBytes()
            // Damage the last attachment digest, before the four-byte terminator.
            corrupt[corrupt.size - 5] = (corrupt[corrupt.size - 5].toInt() xor 1).toByte()
            check(runCatching { PersonalPackage.read(store, corrupt.inputStream()).use { } }.isFailure)
            check(store.mediaRoot.list().orEmpty().toSet() == before)
            PersonalPackage.read(store, input.inputStream()).use { batch ->
                check(batch.rows.map { it.key } == keys)
                batch.commit(store)
            }
            check(probe.edit().putInt("import-pid", android.os.Process.myPid()).commit())
        } else {
            check(probe.contains("import-pid") && probe.getInt("import-pid", -1) != android.os.Process.myPid())
        }
        val rows = keys.map { checkNotNull(store.itemByKey(it)) }
        check(rows.all { it.downloaded && it.favorite && it.studyDraft == "城市漫步 · 私人学习稿" })
        check(rows.all { it.personal.getString("label") == "旅行" && it.personal.getString("note") == "地铁口" })
        check(rows.first().localFile?.isFile == true && rows.last().albumFiles.size == 2)
        check(store.prefs.all.keys.none { it.startsWith(ImportJournal.DRAFT) || it.startsWith(ImportJournal.STAR) })
        PersonalPackage.read(store, input.inputStream()).use { check(it.rows.isEmpty() && it.files.isEmpty()) }
        if (phase == "reopen") {
            PersonalPackage.write(rows, File(targetContext.cacheDir, "Android.bkmat").outputStream())
        }
    }

    // Two separate instrumentation launches prove cold-start behavior using real SharedPreferences.
    private fun checkRestart() {
        val prefs = targetContext.getSharedPreferences("download-test-only", 0)
        val store = targetContext.concat.materials
        val queue = store.downloads
        if (phase == "seed") {
            check(queue.jobs.value.isEmpty())
            val seed = System.currentTimeMillis()
            val jobs = queue.admit(DownloadKind.TABLE, listOf(1, 2, 3).map {
                DownloadRequest(MaterialSourceParser("https://www.douyin.com/video/$seed$it"))
            })
            val active = jobs.first()
            queue.begin(active.id)
            queue.progress(active.id, "下载测试", 45)
            val partial = DownloadFiles(store.mediaRoot, active.id)
            partial.prepare()
            File(partial.stage, "video.mp4").writeText("partial")
            val ready = jobs.last()
            val files = DownloadFiles(store.mediaRoot, ready.id)
            files.prepare()
            val file = File(files.stage, "video.mp4")
            File(targetContext.cacheDir, "download-test.mp4").copyTo(file)
            val info = JSONObject().put("site", "DY").put("id", ready.key.substringAfter('-'))
                .put("file", "${files.target.name}/video.mp4").put("bytes", file.length())
            val staged = ready.copy(phase = DownloadPhase.PUBLISHING, ready = info.toString())
            // The legacy group must stay byte-identical after activation.
            check(store.prefs.edit()
                .putString("download:" + ready.id, staged.encode()).commit())
            check(prefs.edit().putString("id", active.id).putString("key", ready.key)
                .putInt("process", android.os.Process.myPid()).commit())
        } else {
            check(prefs.getInt("process", -1) != android.os.Process.myPid())
            val id = checkNotNull(prefs.getString("id", null))
            check(queue.jobs.value.size == 2)
            check(queue.jobs.value.values.all { it.phase == DownloadPhase.INTERRUPTED })
            check(queue.jobs.value[id]?.percent == 45)
            check(!DownloadFiles(store.mediaRoot, id).stage.exists())
            val row = checkNotNull(store.itemByKey(checkNotNull(prefs.getString("key", null))))
            check(row.downloaded && row.localFile!!.readBytes().contentEquals(
                File(targetContext.cacheDir, "download-test.mp4").readBytes()))
            check(!store.state.value.busy)
            queue.jobs.value.keys.toList().forEach { queue.dismiss(it) }
            check(queue.jobs.value.isEmpty() && row.localFile!!.isFile)
        }
    }

    private class Reply(url: URL, private val data: ByteArray, private val status: Int = 200) : HttpURLConnection(url) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getHeaderField(name: String?): String? = null
        override fun getContentLengthLong() = data.size.toLong()
        override fun getInputStream() = data.inputStream()
        override fun getErrorStream() = data.inputStream()
    }
}

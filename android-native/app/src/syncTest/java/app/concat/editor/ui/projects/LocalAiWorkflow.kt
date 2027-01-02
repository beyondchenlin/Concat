// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import app.concat.editor.ConcatApplication
import app.concat.editor.generation.*
import app.concat.editor.profile.ProfileStartupResult
import app.concat.editor.ui.editor.EditorViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Isolated emulator fixture. Pair only with the test host on loopback. */
internal suspend fun checkLocalAiWorkflow(app: ConcatApplication, mode: String, report: (String) -> Unit) {
    check(app.packageName == "com.beyondchenlin.bkcut.synctest" && android.os.Build.HARDWARE.startsWith("ranchu"))
    app.prepareNative()
    check(app.prepareProfileStartup() is ProfileStartupResult.Ready)
    val saved = CloudLogin.load(app)
    val g = app.generation
    val address = "10.0.2.2:17425"
    val code = g.connect(address, true)
    if (code.isNotEmpty()) {
        report("compare $code")
        withTimeout(60000) {
            while (true) {
                delay(800)
                try { g.confirm(code); break } catch (e: Refusal) { if (e.status != 401) throw e }
            }
        }
    }
    val device = g.devices.single { it.str("host") == address && !it.optBoolean("revoked") }
    check(device.getJSONObject("caps").localAi())
    val api = app.api
    val path = api.createProject(app.projectsDir.path, "LocalAI-" + now(), 1080, 1920, 30)
    api.save(path)
    api.close(path, false)
    val editor = withContext(Dispatchers.Main) { EditorViewModel(app, path) }
    withTimeout(30000) { editor.ui.first { it.view != null } }
    suspend fun waitFor(id: String, state: String) = withTimeout(600000) {
        g.state.first {
            val t = it.getJSONObject("jobs").getJSONObject(id)
            t.str("state") in listOf(state, "失败", "待查询", "电脑计算中断") || t.has("error")
        }
        val t = checkNotNull(g.record(id))
        check(t.str("state") == state) { t.str("state") + " " + t.str("error") + " " + g.message.value }
        report(t.str("kind") + " " + state)
        t
    }
    val speech = g.submit(editor, device, "tts", "omnivoice", "default", "清晨六点，第一班列车穿过山谷。", null, false, 1.0)
    val result = waitFor(speech, "已保存")
    val clip = api.get(path).clips.single()
    check(clip.id == result.str("target") && kotlin.math.abs(clip.start - 1.0) < .034)
    if (mode == "all" || mode == "qwen") {
        val model = if (mode == "qwen") "qwen3-asr" else "seaco-paraformer"
        val text = g.submit(editor, device, "text", model, "", "", clip.id, false, 0.0)
        val plain = waitFor(text, "全文")
        val body = plain.getJSONObject("payload")
        check(body.str("text").isNotBlank() && body.isNull("segments"))
        report("text bytes=" + plain.getJSONObject("manifest").getInt("bytes"))
        val captions = g.submit(editor, device, "captions", model, "", "", clip.id, false, 0.0)
        val receipt = waitFor(captions, "待校对")
        val payload = receipt.getJSONObject("payload")
        val lines = payload.getJSONArray("segments")
        check(lines.length() > 0)
        val words = (0 until lines.length()).sumOf { lines.getJSONObject(it).optJSONArray("words")?.length() ?: 0 }
        check(words > 0)
        if (mode == "all") {
            // This is a fixed, synthetic sample, never a user recording.
            check(body.str("text").contains("列车") && payload.str("text").contains("山谷"))
        }
        report("captions bytes=" + receipt.getJSONObject("manifest").getInt("bytes") +
            " lines=" + lines.length() + " words=" + words)
        g.place(editor, captions)
        waitFor(captions, "已保存")
        check(api.get(path).clips.any { it.caption })
        api.close(path, false)
        val reopened = api.open(path)
        check(reopened.clips.any { it.caption } && reopened.clips.any { it.id == clip.id })
        report("reopened audio and subtitles")
        api.close(path, false)
    }
    val after = CloudLogin.load(app)
    check(saved?.token == after?.token && saved?.origin == after?.origin && saved?.certificate == after?.certificate)
    report("sync unchanged")
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import app.concat.editor.ui.material.*
import app.concat.editor.api.ApiEvent
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import app.concat.editor.api.ModelsInfo
import app.concat.editor.concat
import app.concat.editor.ConcatNative
import app.concat.editor.ui.editor.EditorViewModel
import app.concat.editor.ui.editor.SpeechViewModel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking

/** Opt-in isolated device test. Pass -e model kokoro-zh, qwen-06 or qwen-17. */
class SpeechInstrumentation : Instrumentation() {
    private lateinit var args: Bundle
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        args = arguments ?: Bundle()
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(targetContext.packageName == "com.beyondchenlin.bkcut.synctest")
            val local = targetContext.concat.localSpeech
            if (args.getString("model") == "adaptive") {
                runBlocking { withTimeout(480_000) { adaptiveCheck(result) } }
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("model") == "session") {
                runBlocking { withTimeout(1_800_000) { sessionCheck(result) } }
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("model") == "tuning") {
                runBlocking { withTimeout(300000) { checkTuning(result) } }
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("model") == "sense") {
                runBlocking { withTimeout(120000) {
                    val app = targetContext.concat
                    ConcatNative.init(app, app.filesDir.absolutePath)
                    app.prepareProfileStartup()
                    val media = File(app.cacheDir, "asr-check.wav")
                    val response = app.api.request(org.json.JSONObject()
                        .put("method","material.analyze").put("task", java.util.UUID.randomUUID().toString())
                        .put("path",media.path).put("action","speech").put("model","sensevoice-small-int8")) as org.json.JSONObject
                    val lines = response.getJSONArray("lines")
                    check(lines.length() > 0)
                    result.putString("timed",lines.toString())
                } }
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("model") == "video") {
                runBlocking { withTimeout(180000) { videoCheck(result) } }
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("model") == "review-seeds") {
                runBlocking { withTimeout(480000) { reviewSeeds(result) } }
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("model") == "review") {
                runBlocking { withTimeout(480000) { reviewPack(result) } }
                finish(Activity.RESULT_OK, result)
                return
            }
            if (args.getString("model") == "editor") {
                runBlocking { withTimeout(180000) { editorCheck(result) } }
                finish(Activity.RESULT_OK, result)
                return
            }
            val model = requireNotNull(SpeechModel.find(args.getString("model")))
            runBlocking {
                val gpu = args.getString("gpu")?.toBooleanStrictOrNull()
                val preload = args.getString("preload")
                val available = model.isQwen && local.gpuAvailable()
                result.putBoolean("gpuAvailable", available)
                var fallback = false
                if (model in SpeechModel.downloads) local.download(model, true) {}
                val catalog = local.append(ModelsInfo.EMPTY, true)
                check(catalog.speech.single { it.id == model.id }.downloaded)
                val id = args.getString("speaker")?.toInt()
                val choices = VoiceCatalog.forFamily(catalog.voices, model.family)
                val voices = if (id == null) choices else {
                    val resolved = if (model.family == "qwen") VoiceCatalog.equivalentVoice(choices, id) else id
                    listOf(choices.single { it.id == resolved })
                }
                if (model.isQwen) result.putString("sampling", QwenSampling.recommended(model).name)
                check(voices.isNotEmpty())
                for (voice in voices.take(args.getString("voices")?.toInt() ?: 1)) {
                    val output = File(targetContext.filesDir, model.id + "-" + (id ?: voice.id) + ".wav")
                    val probeText = args.getString("text") ?: if (args.getString("batch") == "true")
                        "你好。" + " ".repeat(90) + "春天来了！" else "清晨六点，第一班列车穿过山谷。你听，春天来了！"
                    val speed = args.getString("speed")?.toFloat() ?: 1f
                    val pitch = args.getString("pitch")?.toFloat() ?: 0f
                    val selected = SystemClock.elapsedRealtime()
                    val ready = CompletableDeferred<Unit>()
                    val prepare = if (preload == null) null else launch {
                        local.preload(model, gpu ?: available) { ready.complete(Unit) }
                        if (!ready.isCompleted) ready.completeExceptionally(IllegalStateException("Could not preload"))
                    }
                    if (preload == "ready") withTimeout(125000) { ready.await() }
                    else if (preload != null) kotlinx.coroutines.delay(preload.toLong())
                    val start = SystemClock.elapsedRealtime()
                    var warm = false
                    var execution: SpeechExecution? = null
                    try {
                        local.render(model, voice.id, probeText, speed, pitch, output, true, gpu,
                            { fallback = true }, { warm = true }, onExecution = { execution = it }) {}
                    } finally {
                        prepare?.cancelAndJoin()
                    }
                    result.putBoolean("usedPreload", warm)
                    val active = requireNotNull(execution)
                    result.putString("actualDevice", active.device.name)
                    result.putBoolean("reportedPreload", active.fromPreload)
                    val expectGpu = (gpu ?: available) && !fallback && model.isQwen
                    check(active.device == if (expectGpu) SpeechDevice.GPU else SpeechDevice.CPU)
                    result.putLong("preloadMs", start - selected)
                    result.putLong("totalMs", SystemClock.elapsedRealtime() - selected)
                    result.putBoolean("cpuFallback", fallback)
                    result.putLong("firstMs", SystemClock.elapsedRealtime() - start)
                    // A short user prompt (or a higher playback rate) can last less than one second.
                    // Retain the longer smoke-test threshold only for the standard script.
                    val minFrames = if (args.getString("text") == null && speed == 1f) 24000 else 2400
                    java.io.RandomAccessFile(output, "r").use { wav ->
                        check(wav.readInt() == 0x52494646)
                        wav.seek(40)
                        val pcmBytes = Integer.reverseBytes(wav.readInt())
                        check(pcmBytes.toLong() == wav.length() - 44L && pcmBytes >= minFrames * 2) {
                            "Invalid WAV or too short for probe: $pcmBytes PCM bytes"
                        }
                    }
                    result.putLong(output.name, output.length())
                    if (args.getString("speedProbe") == "true") {
                        require(model.isQwen && speed == 1f && pitch == 0f)
                        val repeat = File.createTempFile("retune", ".wav", targetContext.cacheDir)
                        try {
                            val replay = SystemClock.elapsedRealtime()
                            execution = null
                            local.render(model, voice.id, probeText, speed, pitch, repeat, true, (gpu ?: available) && !fallback,
                                onExecution = { execution = it }) {}
                            check(execution?.device == SpeechDevice.CACHE)
                            result.putLong("repeatMs", SystemClock.elapsedRealtime() - replay)
                            check(output.readBytes().contentEquals(repeat.readBytes()))
                            val retune = SystemClock.elapsedRealtime()
                            execution = null
                            local.render(model, voice.id, probeText, 1.25f, 2f, repeat, true, (gpu ?: available) && !fallback,
                                onExecution = { execution = it }) {}
                            check(execution?.device == SpeechDevice.CACHE)
                            result.putLong("retuneMs", SystemClock.elapsedRealtime() - retune)
                            check(repeat.length() in 46L until output.length())
                        } finally {
                            repeat.delete()
                        }
                    }
                }
            }
            result.putString("recommended", local.recommendation().id)
            finish(Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            result.putString("failure", e.stackTraceToString().take(1800))
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private suspend fun videoCheck(result: Bundle) {
        val app = targetContext.concat
        ConcatNative.init(app, app.filesDir.absolutePath)
        app.prepareProfileStartup()
        val raw = File(app.cacheDir, "timeline-check.mp4")
        app.assets.open("quickcut/day.mp4").use { input -> raw.outputStream().use { input.copyTo(it) } }
        val api = app.api
        fun task() = java.util.UUID.randomUUID().toString()
        if (args.getString("motion") == "true") {
            val store = app.materials
            val product = File(app.cacheDir, "product.mp4")
            val eof = File(app.cacheDir, "eof.mp4")
            check(product.isFile && eof.isFile)
            for (action in listOf(VideoAction.SPLIT_QUICK, VideoAction.SPLIT_ADVANCED)) {
                val built = app.buildVideoProject(VideoRequest(listOf(product.path), action), task())
                val saved = api.open(built.path)
                try {
                    result.putInt("motion_${action.name}", saved.clips.size)
                    saved.verifyVideo(2, 4.0)
                    check(kotlin.math.abs(saved.clips.maxOf { it.start } - 3.0) < 0.05)
                } finally { api.close(built.path, false) }
            }
            val built = app.buildVideoProject(VideoRequest(listOf(eof.path), VideoAction.SPLIT_QUICK), task())
            val saved = api.open(built.path)
            try {
                saved.verifyVideo(2, 89.722)
                check(kotlin.math.abs(saved.duration - saved.media.single().duration!!) < 0.000001)
                result.putDouble("eofSeconds", saved.duration)
            } finally { api.close(built.path, false) }
            val reverse = app.buildVideoProject(VideoRequest(listOf(eof.path), VideoAction.EDIT), task(),
                listOf(Shot(3000, 89722), Shot(0, 3000)))
            val reordered = api.open(reverse.path)
            try {
                reordered.verifyVideo(2, 89.7)
                check(reordered.clips.minBy { it.start }.sourceStart == 3.0)
                result.putDouble("reorderedSeconds", reordered.duration)
            } finally { api.close(reverse.path, false) }
            val log = store.buildDiagnosticsText()
            check("detector=TransNetV2" in log && "intervals_ms=" in log && "video.saved" in log)
            result.putBoolean("logged", true)
        }
        val shots = (0 until 24).map { Shot(it * 320L, (it + 1) * 320L) }
        for (action in listOf(VideoAction.EDIT, VideoAction.QUICK, VideoAction.SPLIT_QUICK)) {
            val request = VideoRequest(listOf(raw.path), action)
            val built = app.buildVideoProject(request, task())
            val view = api.open(built.path)
            view.verifyVideo(if (action == VideoAction.SPLIT_QUICK) view.clips.size else 1, 8.0)
            if (action.quick) check(view.tracks.size == 5)
            result.putInt(action.name, view.clips.size)
            api.close(built.path, false)
        }
        val req = VideoRequest(listOf(raw.path), VideoAction.QUICK)
        val picked = app.buildVideoProject(req, task(), shots.reversed())
        val saved = api.open(picked.path)
        saved.verifyVideo(24, 7.68)
        check(kotlin.math.abs(saved.clips.minBy { it.start }.sourceStart - 7.36) < 0.001)
        api.close(picked.path, false)
        result.putInt("reopened", saved.clips.size)
        // Advanced selection must preserve explicit layout. Simulate both interruption
        // windows using only this probe's own project, including an existing card.
        val custom = app.buildVideoProject(req, task(), shots.take(2), canvas = 640 to 360)
        val customView = api.open(custom.path)
        check(customView.width == 640 && customView.height == 360)
        customView.verifyVideo(2, 0.64)
        api.close(custom.path, false)
        result.putBoolean("customCanvas", true)
        val project = api.listProjects().first { it.path == custom.path }
        val dir = File(custom.path)
        val intent = File(app.projectsDir, "." + dir.name + ".video-import")
        val marker = File(dir, ".video-import-pending")
        val receipt = org.json.JSONObject().put("quick", true).put("name", dir.name)
            .put("count", 3).put("seconds", 0.64)
        check(File(dir, ".concat-card.json").isFile)
        intent.writeText(receipt.toString())
        check(!app.visibleVideoProject(project))
        check(intent.renameTo(marker))
        check(!app.visibleVideoProject(project))
        marker.writeText(receipt.put("count", 2).toString())
        check(app.visibleVideoProject(project) && !marker.exists())
        check(app.quickProjects.entries.value.count { it.project.path == custom.path } == 1)
        result.putBoolean("recovery", true)
        val before = api.listProjects().map { it.path }.toSet()
        check(runCatching { app.buildVideoProject(req, task(), listOf(Shot(0, 999000))) }.isFailure)
        check(api.listProjects().none { it.path !in before && File(it.path).isDirectory })
        check(runCatching {
            app.buildVideoProject(req.copy(action = VideoAction.EDIT), task(), listOf(Shot(0, 999000)), append = custom.path)
        }.isFailure)
        api.open(custom.path).verifyVideo(2, 0.64)
        api.close(custom.path, false)
        result.putBoolean("appendRollback", true)
        result.putBoolean("rollback", true)
        val movie = File(app.cacheDir, "cuts.mp4")
        if (movie.isFile) {
            val multi = app.buildVideoProject(VideoRequest(listOf(movie.path, raw.path), VideoAction.QUICK), task())
            api.open(multi.path).verifyVideo(2, 96.0)
            api.close(multi.path, false)
            result.putBoolean("multiple", true)
            val quick = app.buildVideoProject(VideoRequest(listOf(movie.path), VideoAction.SPLIT_QUICK), task())
            val split = api.open(quick.path)
            split.verifyVideo(split.clips.size, 88.0)
            if (args.getString("export") == "true") coroutineScope {
                val output = File(app.cacheDir, "verified-cut.mp4")
                val done = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    api.events.first { it is ApiEvent.Done || it is ApiEvent.Failed }
                }
                val job = api.exportRun(quick.path, output.path, 180, 320, 28, "ultrafast", 30)
                val event = done.await()
                check(event.job == job && event is ApiEvent.Done) { event.toString() }
                result.putLong("exportBytes", output.length())
            }
            api.close(quick.path, false)
            result.putInt("autoShots", split.clips.size)
            if (args.getString("seed") == "true") {
                val store = app.materials
                val sample = File(store.mediaRoot, "timeline-probe.mp4")
                movie.copyTo(sample, overwrite = true)
                val item = org.json.JSONObject().put("title","画面切换和字幕同步测试，拖动进度条验证片尾。")
                    .put("author","BK CUT").put("file",sample.name).put("bytes",sample.length()).put("duration",88000)
                check(store.prefs.edit().putString("item:DY-3101",item.toString()).commit())
            }
            val plain = app.buildVideoProject(VideoRequest(listOf(movie.path), VideoAction.SPLIT), task())
            withContext(Dispatchers.Main) {
                val editor = EditorViewModel(app, plain.path)
                editor.ui.first { it.view != null }
                editor.splitOriginal(task()) {}
                editor.ui.value.view!!.verifyVideo(split.clips.size, 88.0)
                check(split.clips.size > 1) { "Test movie must contain scene changes" }
                editor.undo()
                editor.ui.first { it.view?.clips?.size == 1 }.view!!.verifyVideo(1, 88.0)
                result.putBoolean("undo", true)
                val closed = CompletableDeferred<Unit>()
                editor.close { closed.complete(Unit) }
                closed.await()
            }
        }
    }

    private suspend fun reviewSeeds(result: Bundle) {
        val local = targetContext.concat.localSpeech
        val text = VoiceCatalog.byId.getValue(47).sample
        val output = File.createTempFile("review-seeds-", ".wav", targetContext.cacheDir)
        val generated = mutableMapOf<Int, ByteArray>()
        try {
            for (voice in listOf(1000, 47, 1000, 47)) {
                var device: SpeechDevice? = null
                local.render(SpeechModel.Q17, voice, text, 1f, 0f, output, true, useGpu = false,
                    onExecution = { device = it.device }) {}
                val previous = generated[voice]
                check(device == if (previous == null) SpeechDevice.CPU else SpeechDevice.CACHE) { "$voice $device" }
                val bytes = output.readBytes()
                check(bytes.size > 44)
                if (previous == null) generated[voice] = bytes else check(bytes.contentEquals(previous))
            }
            check(!generated.getValue(1000).contentEquals(generated.getValue(47)))
            result.putBoolean("separateAuditionSeeds", true)
        } finally {
            output.delete()
        }
    }

    private suspend fun adaptiveCheck(result: Bundle) = coroutineScope {
        val app = targetContext.concat
        ConcatNative.init(app, app.filesDir.absolutePath)
        app.prepareProfileStartup()
        val local = app.localSpeech
        val model = SpeechModel.BASE06
        val info = local.append(ModelsInfo.EMPTY, true)
        check(info.speech.single { it.id == model.id }.downloaded && local.gpuAvailable())
        val prefs = targetContext.getSharedPreferences("speech", 0)
        val saved = prefs.getString("model", null)
        val view = withContext(Dispatchers.Main) {
            SpeechViewModel(app, "").also { it.chooseModel(model.id, info) }
        }
        val race = args.getString("race") == "true"
        val start = SystemClock.elapsedRealtime()
        val lease = launch(Dispatchers.Main) { view.prepareQwen(model, true, true) }
        try {
            val line = "夜深了，早点休息，明天见。"
            withContext(Dispatchers.Main) {
                for (n in 1..line.length) {
                    view.setText(line.take(n))
                    kotlinx.coroutines.delay(40)
                }
            }
            var id: String? = null
            if (race) {
                check(local.readingWeights())
                result.putBoolean("renderDuringRead", true)
            } else {
                view.ui.first { it.preloaded }
                val readyAt = SystemClock.elapsedRealtime()
                result.putLong("typedReadyMs", readyAt - start)
                id = checkNotNull(local.activeWorker())
                if (args.getString("idle") == "true") {
                    view.ui.first { !it.preloaded }
                    result.putLong("idleMs", SystemClock.elapsedRealtime() - readyAt)
                    check(local.activeWorker() == null)
                    kotlinx.coroutines.delay(1500)
                    check(local.activeWorker() == null)
                    val edit = SystemClock.elapsedRealtime()
                    withContext(Dispatchers.Main) { view.setText(line + " "); view.setText(line) }
                    view.ui.first { it.preloaded }
                    result.putLong("editReloadMs", SystemClock.elapsedRealtime() - edit)
                    val next = checkNotNull(local.activeWorker())
                    check(id != next)
                    id = next
                }
            }
            val render = SystemClock.elapsedRealtime()
            val file = File(app.filesDir, "adaptive.wav")
            local.render(model, 6100, view.ui.value.text, 1f, 0f, file, true, true,
                onExecution = {
                    result.putLong("dispatchMs", SystemClock.elapsedRealtime() - render)
                    result.putBoolean("fromPreload", it.fromPreload)
                    check(it.device == SpeechDevice.GPU && it.fromPreload != race)
                }) {}
            result.putLong("renderMs", SystemClock.elapsedRealtime() - render)
            result.putLong("wavBytes", file.length())
            check(file.length() > 48000)
            val retained = checkNotNull(local.activeWorker())
            check(id == null || id == retained)
            view.ui.first { it.preloaded }
            check(local.activeWorker() == retained && !local.readingWeights())
            result.putBoolean("retained", true)
        } finally {
            lease.cancelAndJoin()
            prefs.edit().putString("model", saved).apply()
        }
        check(local.activeWorker() == null && !local.readingWeights() && !view.ui.value.preloaded)
        result.putBoolean("panelReleased", true)
    }

    // Opt-in validation of the private 45-voice pack, without downloading any model.
    private suspend fun sessionCheck(result: Bundle) = coroutineScope {
        val local = targetContext.concat.localSpeech
        val model = args.getString("engine")?.let { requireNotNull(SpeechModel.find(it)) } ?: SpeechModel.BASE06
        require(model.isClone)
        result.putString("engine", model.id)
        val gpu = args.getString("gpu") != "false"
        val started = SystemClock.elapsedRealtime()
        fun elapsed() = SystemClock.elapsedRealtime() - started
        if (args.getString("cancelInstall") == "true") {
            require(model == SpeechModel.BASE06)
            val dir = File(targetContext.noBackupFilesDir, "speech/${model.id}")
            val initialSize = File(dir, "base.gguf").length()
            check(initialSize > CompactBase.SIZE)
            val cancelled = launch {
                local.download(model, true) { update ->
                    if (update.compacting && update.fraction > .1f) coroutineContext[kotlinx.coroutines.Job]!!.cancel()
                }
            }
            cancelled.join()
            check(cancelled.isCancelled && !File(dir, "base.fp16.tmp").exists())
            check(local.append(ModelsInfo.EMPTY, true).speech.single { it.id == model.id }.let {
                it.downloaded && it.sizeBytes == initialSize
            })
            result.putBoolean("originalPreserved", true)
        }
        if (args.getString("install") == "true") {
            var progress = 0f
            local.download(model, true) { update ->
                if (update.compacting) {
                    check(update.fraction >= progress)
                    progress = update.fraction
                }
            }
            if (model == SpeechModel.BASE06) {
                check(progress == 1f)
                check(local.append(ModelsInfo.EMPTY, true).speech.single { it.id == model.id }.sizeBytes == CompactBase.SIZE)
                result.putFloat("compactProgress", progress)
            }
            result.putLong("installMs", elapsed())
        }
        check(local.append(ModelsInfo.EMPTY, true).speech.any { it.id == model.id && it.downloaded })
        if (args.getString("compact") == "true") {
            check(model == SpeechModel.BASE06)
            var completed = 0f
            check(local.compactBase { fraction ->
                check(fraction >= completed)
                completed = fraction
            })
            check(completed == 1f || args.getString("cancelInstall") != "true")
            result.putFloat("compactProgress", completed)
            check(local.append(ModelsInfo.EMPTY, true).speech.single { it.id == model.id }.sizeBytes == CompactBase.SIZE)
            result.putLong("compactMs", elapsed())
        }
        check(!gpu || local.gpuAvailable())
        val ready = CompletableDeferred<Unit>()
        val before = elapsed()
        val lease = launch { local.preload(model, gpu) { ready.complete(Unit) } }
        try {
            withTimeout(150000) { ready.await() }
            result.putLong("loadMs", elapsed() - before)
            val id = checkNotNull(local.activeWorker())
            val workerDir = File(targetContext.noBackupFilesDir, "speech/${model.id}/$id")
            check(workerDir.isDirectory)
            val voice = 6100
            val line = "夜深了，早点休息，明天见。"
            val quick = SpeechTuning(fastPreview = true, streamPreview = true)
            suspend fun generate(name: String, text: String, preview: Boolean, stream: Boolean, role: Int = voice) {
                val file = File(targetContext.filesDir, "session-$name.wav")
                var execution: SpeechExecution? = null
                var first = -1L
                var chunks = 0
                val start = elapsed()
                val player = SpeechPreviewPlayer(model, role, 1f, 0f) { first = elapsed() - start }
                try {
                    val sink: (suspend (ByteArray) -> Unit)? = if (!stream) null else { data ->
                        chunks++
                        player.feed(data)
                    }
                    local.render(model, role, text, 1f, 0f, file, true, useGpu = gpu,
                        tuning = if (name == "cached") SpeechTuning() else quick,
                        preview = preview, onPcm = sink, onExecution = { execution = it }) {}
                    val took = elapsed() - start
                    result.putLong(name + "Ms", took)
                    check(file.length() > 10000)
                    if (name == "cached") check(execution?.device == SpeechDevice.CACHE) else {
                        check(execution?.device == if (gpu) SpeechDevice.GPU else SpeechDevice.CPU)
                        check(execution?.fromPreload == true && local.activeWorker() == id)
                    }
                    if (stream) {
                        result.putString("actualDevice", execution?.device?.name)
                        val early = local.streamedBeforeCompletion()
                        result.putBoolean("pcmBeforeCompletion", early)
                        check(early)
                        result.putInt("streamReads", chunks)
                        result.putLong("firstPcmMs", first)
                        check(first in 0 until took && chunks >= 2 && player.finish())
                    }
                } finally { player.close() }
            }
            generate("quick", line, true, true)
            generate("export", line, false, false)
            generate("cached", line, false, false)
            check(File(targetContext.filesDir, "session-export.wav").readBytes().contentEquals(
                File(targetContext.filesDir, "session-cached.wav").readBytes()))
            generate("next", "雨停了，我们一起去河边走走吧。", false, false)
            generate("other", "门开了，可走廊里一个人也没有。", false, false, 6101)
            result.putBoolean("oneSession", true)
            check(local.activeWorker() == id)
            lease.cancelAndJoin()
            check(local.activeWorker() == null && !workerDir.exists())
            result.putBoolean("panelReleased", true)
        } finally {
            lease.cancelAndJoin()
        }
        val again = CompletableDeferred<Unit>()
        val second = launch { local.preload(model, gpu) { again.complete(Unit) } }
        try {
            withTimeout(150000) { again.await() }
            val active = checkNotNull(local.activeWorker())
            val inFlight = CompletableDeferred<Unit>()
            val cancel = launch {
                local.render(model, 6100, "这次生成要取消。", 1f, 0f,
                    File(targetContext.cacheDir, "cancel-session.wav"), true, useGpu = gpu,
                    onExecution = { inFlight.complete(Unit) }) {}
            }
            withTimeout(10000) { inFlight.await() }
            kotlinx.coroutines.delay(120)
            check(cancel.isActive)
            cancel.cancelAndJoin()
            check(local.activeWorker() == null)
            check(!File(targetContext.noBackupFilesDir, "speech/${model.id}/$active").exists())
            result.putBoolean("cancelReleased", true)
        } finally {
            second.cancelAndJoin()
        }
    }

    private suspend fun checkTuning(result: Bundle) {
        val app = targetContext.concat
        ConcatNative.init(app, app.filesDir.absolutePath)
        app.prepareProfileStartup()
        val catalog = app.localSpeech.append(ModelsInfo.EMPTY, true)
        val prefs = targetContext.getSharedPreferences("speech", 0)
        val saved = prefs.all.filterKeys { it == "favorites" || it == "sharedFavoritesMigrated" ||
            it == "model" || it.startsWith("voice.") ||
            it.startsWith("sampling.") || it.startsWith("tuning.") }
        val view = withContext(Dispatchers.Main) { SpeechViewModel(app, "") }
        try {
            withContext(Dispatchers.Main) {
                view.chooseModel(SpeechModel.KOKORO.id, catalog)
                for ((preset, alias) in listOf(1003 to 6120, 1011 to 6104, 50 to 50)) {
                    view.chooseVoice(preset)
                    for (model in listOf(SpeechModel.Q06, SpeechModel.Q17)) {
                        view.chooseModel(model.id, catalog)
                        check(view.ui.value.voice == alias)
                    }
                    view.chooseModel(SpeechModel.KOKORO.id, catalog)
                    check(view.ui.value.voice == preset)
                }
                result.putBoolean("presetRoundTrip", true)
                view.chooseModel(SpeechModel.BASE17.id, catalog)
                view.chooseVoice(6101)
                view.chooseModel(SpeechModel.KOKORO.id, catalog)
                check(view.ui.value.voice == 1027)
                val kokoro = VoiceCatalog.forFamily(catalog.voices, SpeechModel.KOKORO.family)
                val mapped = kokoro.single { it.id == 1027 }
                check(VoiceCatalog.displayProfile(mapped).id == 6101)
                check(VoiceCatalog.matches(mapped, VoiceCategory.EXPLAIN, emptySet(), "kokoro"))
                check(!VoiceCatalog.matches(mapped, VoiceCategory.REPLICA, emptySet(), "kokoro"))
                result.putInt("sharedKokoroCards", kokoro.count { it.sharedRoleId != null })
                view.audition(1027)
                check(view.ui.value.samplePlaying)
                view.setText("新的文案。")
                check(!view.ui.value.previewing && !view.ui.value.samplePlaying)
                result.putBoolean("editStopsSample", true)
                view.chooseModel(SpeechModel.NEU.id, catalog)
                check(view.ui.value.voice == 6101)
                view.chooseVoice(6100)
                view.chooseModel(SpeechModel.KOKORO.id, catalog)
                val reopened = SpeechViewModel(app, "")
                reopened.restore(catalog)
                reopened.chooseModel(SpeechModel.Q06.id, catalog)
                check(reopened.ui.value.voice == 6100)
                result.putBoolean("fallbackRoundTrip", true)
                if (1003 in view.ui.value.saved) view.toggleSaved(1003)
                view.toggleSaved(1003)
                view.chooseModel(SpeechModel.Q06.id, catalog)
                check(6120 in view.ui.value.saved)
                view.toggleSaved(6120)
                check(1003 !in SpeechViewModel(app, "").ui.value.saved)
                result.putBoolean("favoriteRoundTrip", true)
                view.chooseModel(SpeechModel.NEU.id, catalog)
                view.chooseVoice(6100)
                view.tune(SpeechTuning(steps = 8, voice = 45))
                for (model in listOf(SpeechModel.BASE06, SpeechModel.BASE17, SpeechModel.Q06, SpeechModel.Q17)) {
                    check(catalog.speech.any { it.id == model.id })
                    view.chooseModel(model.id, catalog)
                    check(view.ui.value.voice == 6100)
                    view.tune(SpeechTuning(seed = 37, temperature = 65), custom = true)
                    check(view.ui.value.sampling == QwenSampling.CUSTOM)
                }
                view.chooseModel(SpeechModel.NEU.id, catalog)
                check(view.ui.value.voice == 6100 && view.ui.value.tuning.steps == 8)
                val restored = SpeechViewModel(app, "")
                restored.restore(catalog)
                check(restored.ui.value.tuning.voice == 45 && restored.ui.value.voice == 6100)
                restored.chooseModel(SpeechModel.Q06.id, catalog)
                check(restored.ui.value.tuning.seed == 37 && restored.ui.value.sampling == QwenSampling.CUSTOM)
                result.putBoolean("roleAndSettings", true)
                view.preview()
                check(view.ui.value.previewing && view.ui.value.running)
                view.setText("另一句文案。")
                check(!view.ui.value.previewing)
            }
            withTimeout(10000) {
                while (view.ui.value.running) kotlinx.coroutines.delay(30)
            }
            check(view.ui.value.text == "另一句文案。" && view.ui.value.error == null && !view.ui.value.previewing)
            result.putBoolean("editCancelsPreview", true)
            val hashes = mutableSetOf<List<Byte>>()
            for (config in listOf(SpeechTuning.originalNeu, SpeechTuning(), SpeechTuning(steps = 8))) {
                val output = File(app.filesDir, "steps-${config.steps}.wav")
                app.localSpeech.render(SpeechModel.NEU, 6100, "夜深了，早点休息，明天见。", 1f, 0f,
                    output, true, tuning = config) {}
                check(output.length() > 20000)
                hashes += java.security.MessageDigest.getInstance("SHA-256").digest(output.readBytes()).toList()
            }
            check(hashes.size == 3)
            result.putInt("distinctStepRenders", hashes.size)
        } finally {
            val editor = prefs.edit().remove("model").remove("favorites").remove("sharedFavoritesMigrated")
                .remove("voice.preferred")
            for (model in SpeechModel.entries) {
                editor.remove("voice." + model.family).remove("sampling." + model.id).remove("tuning." + model.id)
            }
            for ((k, v) in saved) when (v) {
                is Int -> editor.putInt(k, v)
                is String -> editor.putString(k, v)
                is Boolean -> editor.putBoolean(k, v)
                is Set<*> -> editor.putStringSet(k, v.filterIsInstance<String>().toSet())
            }
            editor.commit()
        }
    }

    private suspend fun reviewPack(result: Bundle) {
        val local = targetContext.concat.localSpeech
        val catalog = local.append(ModelsInfo.EMPTY, true)
        check(catalog.speech.single { it.recommended }.id == SpeechModel.NEU.id)
        val neu = VoiceCatalog.forFamily(catalog.voices, SpeechModel.NEU.family)
        check(neu.map { it.id }.toSet() == (6100..6144).toSet() + (6000..6002).toSet())
        check(VoiceCatalog.resolveVoice(neu, -1) == 6100)
        val assets = targetContext.assets
        val previews = SpeechModel.entries.flatMap { model ->
            VoiceCatalog.forFamily(catalog.voices, model.family).map {
                VoiceCatalog.byId.getValue(it.id).sampleAsset(model)
            }
        }
        check(previews.distinct().size == 198)
        for (path in previews) {
            val media = android.media.MediaExtractor()
            try {
                assets.openFd(path).use { media.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
                check(media.trackCount == 1) { path }
                val track = media.getTrackFormat(0)
                check(track.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { path }
                media.selectTrack(0)
                check(media.sampleTime >= 0) { path }
            } finally {
                media.release()
            }
        }
        result.putInt("previewTracks", previews.size)
        result.putInt("neuVoices", neu.size)
        result.putString("defaultModel", catalog.speech.single { it.recommended }.id)
        val scratch = File.createTempFile("neu-review-", ".tmp", targetContext.cacheDir)
        check(scratch.delete() && scratch.mkdir())
        try {
            val index = NeuWorker.readIndex(assets)
            NeuWorker.prepare(assets, scratch, index)
            val voice = File(scratch, "voice-6144.mtv")
            val originalVoice = voice.readBytes()
            check(originalVoice.size > 1)
            voice.writeBytes(byteArrayOf(0))
            NeuWorker.prepare(assets, scratch, index)
            check(voice.readBytes().contentEquals(originalVoice))
            result.putBoolean("truncatedVoiceRestored", true)
        } finally {
            scratch.deleteRecursively()
        }
        if (args.getString("quick") == "true") return
        val qwen = catalog.speech.firstOrNull { it.id == SpeechModel.Q06.id && it.downloaded }
        if (qwen == null) {
            result.putString("sampling", "Q06 unavailable")
            return
        }
        val output = File(targetContext.cacheDir, "review-sampling.wav")
        val original = mutableMapOf<QwenSampling, ByteArray>()
        try {
            for (mode in listOf(QwenSampling.DEFAULT, QwenSampling.A, QwenSampling.B, QwenSampling.DEFAULT)) {
                for (repeat in 0..1) {
                    var device: SpeechDevice? = null
                    local.render(SpeechModel.Q06, 45, "早上好，今天见。", 1f, 0f, output, true, useGpu = false,
                        sampling = mode, onExecution = { device = it.device }) {}
                    check(device == if (repeat == 0) SpeechDevice.CPU else SpeechDevice.CACHE) { "$mode $device" }
                    val wav = output.readBytes()
                    check(wav.size > 44)
                    if (repeat == 0) original[mode] = wav
                    else check(wav.contentEquals(original.getValue(mode)))
                }
            }
            check(original.values.map { it.contentHashCode() }.distinct().size == 3)
            result.putString("sampling", "CPU + cache passed for default/A/B/default")
        } finally {
            output.delete()
        }
    }

    private suspend fun editorCheck(result: Bundle) = withContext(Dispatchers.Main) {
        val app = targetContext.concat
        ConcatNative.init(app, app.filesDir.absolutePath)
        withContext(Dispatchers.IO) { app.prepareProfileStartup() }
        val path = app.api.createProject(app.projectsDir.absolutePath, "TTS-" + System.currentTimeMillis(), 720, 1280, 30)
        val editor = EditorViewModel(app, path)
        editor.ui.first { it.view != null }
        app.models.refresh()
        val catalog = app.models.state.first { it.loaded }.info
        val speech = SpeechViewModel(app, path)
        speech.chooseModel("kokoro-zh", catalog)
        speech.chooseVoice(46)
        val restored = SpeechViewModel(app, path)
        restored.restore(catalog)
        check(restored.ui.value.voice == 46 && !restored.ui.value.automatic)
        restored.chooseModel(null, catalog)
        check(restored.ui.value.automatic && catalog.speech.single { it.recommended }.id == restored.ui.value.model)
        val initial = restored.ui.value.model
        val other = catalog.speech.first { it.id != initial }
        restored.restore(catalog.copy(speech = catalog.speech.map { it.copy(recommended = it.id == other.id) }))
        check(restored.ui.value.model == initial)
        result.putBoolean("stableRecommendation", true)
        speech.setText("……！！！")
        speech.preview()
        check(!speech.ui.value.running && speech.ui.value.error != null)
        speech.speak(editor) { error("Punctuation was placed") }
        check(!speech.ui.value.running && editor.ui.value.view!!.clips.isEmpty())
        result.putBoolean("punctuationRejected", true)
        // System TTS initializes asynchronously after the local catalog first becomes available.
        val phone = kotlinx.coroutines.withTimeoutOrNull(15_000) {
            app.models.state.first { state -> state.info.speech.any { it.id == "system-voice" && it.downloaded } }.info
        }
        if (phone != null) {
            speech.chooseModel("system-voice", phone)
            check(speech.ui.value.model == "system-voice")
            speech.setText("立即取消系统语音")
            speech.speak(editor) { error("Cancelled speech reached the timeline") }
            check(speech.ui.value.running)
            speech.cancel()
            check(!speech.ui.value.running)
            kotlinx.coroutines.delay(1000)
            check(editor.ui.value.view!!.clips.isEmpty())
            result.putBoolean("cancelledSystemStart", true)
            speech.chooseModel("kokoro-zh", catalog)
        }
        if (args.getString("cancelOnly") == "true") {
            check(phone != null) { "System voice was unavailable" }
            speech.chooseModel(null, catalog)
            editor.close {}
            return@withContext
        }
        val neu = args.getString("engine") == SpeechModel.NEU.id
        if (catalog.speech.any { it.id == "qwen-06" && it.downloaded }) {
            speech.chooseVoice(1003)
            for (model in listOf("qwen-06", "qwen-17", "kokoro-zh", "qwen-06")) {
                speech.chooseModel(model, catalog)
                val renamed = model != "kokoro-zh" && catalog.voices.any { it.id == 6120 && it.family == "neutts" }
                check(speech.ui.value.model == model && speech.ui.value.voice == (if (renamed) 6120 else 1003))
            }
            result.putBoolean("sharedRole", true)
        }
        if (neu || catalog.speech.any { it.id == "qwen-06" && it.downloaded }) {
            if (neu) speech.chooseModel(SpeechModel.NEU.id, catalog)
            speech.setText("试听取消测试")
            speech.preview()
            kotlinx.coroutines.delay(if (neu) 100L else 2000L)
            check(speech.ui.value.running) { speech.ui.value.error.orEmpty() }
            speech.cancel()
            speech.ui.first { !it.running }
            check(speech.ui.value.error == null && editor.ui.value.view!!.clips.isEmpty())
            result.putBoolean("cancelledPreview", true)
        }
        val selectedVoice = if (neu) args.getString("speaker")?.toInt() ?: 6000 else 45
        if (neu) {
            check(initial == SpeechModel.NEU.id)
            result.putInt("neuVoices", catalog.voices.count { it.family == SpeechModel.NEU.family })
        }
        speech.chooseModel(if (neu) SpeechModel.NEU.id else SpeechModel.KOKORO.id, catalog)
        speech.chooseVoice(selectedVoice)
        val script = if (neu) "今天带你去海边看日落。" else "清晨六点，第一班列车穿过山谷。"
        speech.setText(script)
        speech.audition(selectedVoice)
        check(speech.ui.value.samplePlaying && speech.ui.value.text == script)
        speech.preview()
        val playing = speech.ui.first { !it.running }
        check(playing.previewing && !playing.samplePlaying) { playing.error.orEmpty() }
        check(playing.timing?.execution?.device == SpeechDevice.CPU && playing.timing.ended != null)
        speech.audition(selectedVoice)
        check(!speech.ui.value.previewing && !speech.ui.value.samplePlaying)
        result.putBoolean("stoppedTypedPreview", true)
        speech.setText(if (neu) "周末一起去逛公园吧。" else "清晨六点，第一班列车穿过山谷。你听，春天来了！")
        speech.setSpeed(1.25f)
        speech.setPitch(2f)
        speech.speak(editor) {}
        val done = speech.ui.first { !it.running }
        check(done.error == null && done.text.isEmpty()) { done.error.orEmpty() }
        check(done.timing?.execution?.device == SpeechDevice.CPU && done.timing.ended != null)
        val view = editor.ui.first { it.view?.clips?.isNotEmpty() == true || it.message != null }
        check(view.view!!.clips.size == 1) { view.message.orEmpty() }
        val duration = requireNotNull(view.view).duration
        check(duration in (if (neu) 0.8..3.0 else 4.5..5.4)) { duration.toString() }
        result.putDouble("timelineSeconds", duration)
        speech.chooseModel(null, catalog)
        val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
        editor.close { closed.complete(Unit) }
        closed.await()
        check(!editor.placeSound("unavailable.wav", 0.0, "closed"))
        result.putBoolean("closedRejectsSpeech", true)
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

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
                val voices = VoiceCatalog.forFamily(catalog.voices, model.family).filter { id == null || it.id == id }
                check(voices.isNotEmpty())
                for (voice in voices.take(args.getString("voices")?.toInt() ?: 1)) {
                    val output = File(targetContext.filesDir, model.id + "-" + voice.id + ".wav")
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
                    check(output.length() > 48000)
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

    // Opt-in validation of the private 45-voice pack, without downloading any model.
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
                check(speech.ui.value.model == model && speech.ui.value.voice == 1003)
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

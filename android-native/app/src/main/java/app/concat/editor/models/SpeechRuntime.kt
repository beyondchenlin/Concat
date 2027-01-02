// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.pow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import sonic.Sonic

internal fun hasSpeechContent(text: String) = text.any { it.isLetterOrDigit() || it.isHighSurrogate() }

// The pinned Mandarin lexicon reads standalone 弹 as dàn and 曲 as qū.
// Restrict homophone substitutions to unambiguous phrases in the input to Kokoro.
internal fun kokoroPronunciation(text: String) = text
    .replace("杯盖就弹开", "杯盖就谈开")
    .replace("弹完这一曲", "谈完这一取")

internal fun speechChunks(text: String, limit: Int = 90): List<String> {
    require(limit >= 40)
    val chunks = mutableListOf<String>()
    val stops = "。？！!?；\n，, .;：:、…".toCharArray()
    var start = 0
    while (start < text.length) {
        var end = minOf(start + limit, text.length)
        if (end < text.length) {
            if (text[end - 1].isHighSurrogate()) end--
            // Keep punctuation runs with a spoken character at the 90-unit boundary.
            val stop = (end - 1 downTo start + 35).firstOrNull {
                text[it] in stops && text[it + 1] !in stops
            }
            if (stop != null) end = stop + 1
            else if (text[end] in stops && !text[end].isWhitespace()) {
                var boundary = end
                while (boundary > start && text[boundary - 1] in stops) boundary--
                if (boundary > start + 12) {
                    // Leave enough context for a natural final phrase.
                    end = boundary - 12
                    // Backing up over the first pair would leave the cursor
                    // unchanged, looping forever on a long punctuation run.
                    if (text[end].isLowSurrogate()) end += if (end == start + 1) 1 else -1
                }
            }
        }
        val chunk = text.substring(start, end).trim()
        if (hasSpeechContent(chunk)) chunks += chunk
        start = end
        while (start < text.length && text[start].isWhitespace()) start++
    }
    return chunks
}

enum class QwenSampling(val temperature: String?) {
    DEFAULT(null), A("0.70"), B("0.80"), CUSTOM(null);

    companion object {
        fun from(value: String?) = entries.firstOrNull { it.name == value } ?: DEFAULT
        fun recommended(model: SpeechModel?) = if (model == SpeechModel.Q06 || model?.isClone == true) B else DEFAULT
    }
}

// Roles with a shared speaker can still use different seeds for their audition scripts.
internal fun qwenSeed(model: SpeechModel, voice: Int, text: String, sampling: QwenSampling, tuning: SpeechTuning): Int {
    if (model != SpeechModel.Q17 || sampling != QwenSampling.DEFAULT ||
        !tuning.useDemoSeed || tuning.seed != 42) return tuning.seed
    val demo = VoiceCatalog.byId.getValue(voice).demoFor(model.family)
    return if (demo.id != 1016 && demo.id != 1002 && text == demo.sample) 73 else tuning.seed
}

internal fun qwenRequests(model: SpeechModel, chunks: List<String>, voice: Int,
                          sampling: QwenSampling = QwenSampling.DEFAULT,
                          tuning: SpeechTuning = SpeechTuning(), referenceDir: File? = null,
                          fastPreview: Boolean = false): JSONArray {
    val ref = if (model.isClone) {
        require(VoiceCatalog.byId[voice]?.isReplica == true)
        val file = File(requireNotNull(referenceDir), "references/voice-$voice.wav")
        val transcript = File(referenceDir, "voice-$voice.txt").readText().trim()
        require(file.isFile && transcript.isNotBlank())
        file.absolutePath to transcript
    } else null
    return JSONArray().apply {
        chunks.forEachIndexed { index, text ->
            val options = JSONObject()
            if (ref == null) options.put("speaker", QwenRoles.speaker(voice))
            else if (fastPreview) options.put("x_vector_only_mode", "true")
            if (sampling == QwenSampling.CUSTOM) {
                options.put("temperature", (tuning.temperature / 100.0).toString())
                    .put("top_p", (tuning.topP / 100.0).toString())
                    .put("top_k", tuning.topK.toString())
                    .put("subtalker_temperature", (tuning.subTemperature / 100.0).toString())
            }
            sampling.temperature?.let { temperature ->
                options.put("temperature", temperature).put("top_p", "0.92").put("subtalker_temperature", "0.80")
            }
            // Short prompts give the quantized 0.6B talker little context. Reduce
            // sampling variation to discourage extra interjections before the text.
            if (model == SpeechModel.Q06 && sampling != QwenSampling.CUSTOM && text.count { it.isLetterOrDigit() } <= 3) {
                options.put("temperature", "0.5")
            }
            val seed = qwenSeed(model, voice, text, sampling, tuning)
            put(JSONObject().put("id", "part-$index").put("text", text).put("language", "Chinese")
                .put("seed", seed).put("max_tokens", (text.length * 7 + 64).coerceIn(136, 768))
                .put("options", options).apply {
                    if (ref != null) {
                        put("voice_ref", ref.first)
                        if (!fastPreview) put("reference_text", ref.second)
                    }
                })
        }
    }
}

enum class SpeechDevice { CPU, GPU, CACHE, SYSTEM }

data class SpeechExecution(val device: SpeechDevice, val fromPreload: Boolean = false)

// Both packaged workers write canonical 44-byte headers. Validate before
// handing any part of the batch to Sonic or the reusable PCM cache.
internal fun readWorkerWave(wav: File, gpu: Boolean): ByteArray {
    fun invalid(): Nothing {
        val error = IllegalStateException("Invalid or silent 24 kHz speech output")
        if (gpu) throw QwenGpuFailure(error)
        throw error
    }
    val size = wav.length()
    if (size !in 46L..(4L shl 20) || size % 2 != 0L) invalid()
    val bytes = wav.readBytes()
    if (bytes.size.toLong() != size) invalid()
    val fields = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    if (fields.getInt(0) != 0x46464952 || fields.getInt(4) != bytes.size - 8 ||
        fields.getInt(8) != 0x45564157 || fields.getInt(12) != 0x20746d66 || fields.getInt(16) != 16 ||
        fields.getInt(20) != 65537 || fields.getInt(24) != 24000 || fields.getInt(28) != 48000 ||
        fields.getShort(32).toInt() != 2 || fields.getShort(34).toInt() != 16 ||
        fields.getInt(36) != 0x61746164 || fields.getInt(40) != bytes.size - 44 ||
        (44 until bytes.size).none { bytes[it] != 0.toByte() }) invalid()
    if (!wav.delete()) throw java.io.IOException("Could not remove temporary audio")
    return bytes
}

internal class SpeechRuntime(
    private val dir: File, private val worker: File, private val threads: Int,
    private val cache: QwenAudioCache, private val gpu: Boolean,
    private val onExecution: (SpeechExecution) -> Unit,
    private val sampling: QwenSampling, private val tuning: SpeechTuning, private val neuDir: File,
    private val fastPreview: Boolean, private val stream: (suspend (ByteArray) -> Unit)?,
    private val takeWarm: () -> QwenWorker?, private val onStart: (QwenWorker) -> Unit,
    private val onFailure: () -> Unit, private val checkMemory: () -> Unit,
) {
    private fun path(name: String) = File(dir, name).absolutePath
    private fun kokoro(table: String) = OfflineTts(config = OfflineTtsConfig(
        model = OfflineTtsModelConfig(numThreads = threads, kokoro = OfflineTtsKokoroModelConfig(
            model = path("model.int8.onnx"), voices = table, tokens = path("tokens.txt"),
            dataDir = path("espeak-ng-data"), lexicon = path("lexicon-us-en.txt") + "," + path("lexicon-zh.txt"),
        )),
        ruleFsts = listOf("phone-zh.fst", "date-zh.fst", "number-zh.fst").joinToString(",") { path(it) },
        silenceScale = 0.32f,
    ))

    private suspend fun qwen(model: SpeechModel, chunks: List<String>, voice: Int,
                             progress: (Int) -> Unit): List<ByteArray> {
        val requests = qwenRequests(model, chunks, voice, sampling, tuning, neuDir, fastPreview).toString()
        suspend fun synthesize(child: QwenWorker, prepared: Boolean): List<ByteArray> {
            try {
                onExecution(SpeechExecution(if (child.gpu) SpeechDevice.GPU else SpeechDevice.CPU, prepared))
                child.run(requests, chunks.size, prepared, stream, progress)
                return chunks.indices.map { index -> readWorkerWave(File(child.work, "part-$index.wav"), child.gpu) }
            } catch (e: Throwable) {
                onFailure()
                throw e
            }
        }
        suspend fun regular(): List<ByteArray> {
            checkMemory()
            currentCoroutineContext().ensureActive()
            val child = QwenWorker.start(model, gpu, dir, worker, threads)
            onStart(child)
            return synthesize(child, false)
        }
        currentCoroutineContext().ensureActive()
        val warm = takeWarm() ?: return regular()
        // Failure to reopen stdin does not imply a GPU failure.
        return usePreparedBatch({ synthesize(warm, true) }, { regular() })
    }

    suspend fun render(model: SpeechModel, voice: Int, text: String, speed: Float, pitch: Float,
                       output: File, progress: (Float) -> Unit) {
        // A quick or progressively decoded preview must never replace the offline export.
        val specialPreview = fastPreview || stream != null
        val chunks = if (model.isQwen && !specialPreview) cache.chunks(model, voice, text.trim())
            else speechChunks(text, if (model == SpeechModel.NEU) 54 else 90)
        if (stream != null) require(chunks.size == 1)
        require(chunks.isNotEmpty() && speed in 0.5f..2f && pitch in -6f..6f)
        val mix = if (model.isQwen && !model.isClone) QwenRoles.mix(voice) else null
        val stream = Sonic(24000, 1).apply {
            setSpeed(speed * (mix?.tempo ?: 1f))
            setPitch(2.0.pow((pitch + (mix?.semitones ?: 0f)) / 12.0).toFloat())
        }
        var engine: OfflineTts? = null
        val work = java.nio.file.Files.createTempDirectory(dir.toPath(), "render-").toFile()
        var sid = voice
        try {
            val profile = requireNotNull(VoiceCatalog.byId[voice])
            require(VoiceCatalog.supports(voice, model.family))
            if (!model.isQwen) {
                checkMemory()
                onExecution(SpeechExecution(SpeechDevice.CPU))
            }
            if (model == SpeechModel.KOKORO) {
                if (profile.isBlend) {
                    val blend = File(work, "mix.bin")
                    sid = KokoroBlend.renderTable(File(dir, "voices.bin"), blend, profile)
                }
                engine = kokoro(if (profile.isBlend) File(work, "mix.bin").absolutePath else path("voices.bin"))
            }
            RandomAccessFile(output, "rw").use { out ->
                out.setLength(0)
                val buffer = ByteArray(16384)
                fun drain() {
                    while (true) {
                        val count = stream.readBytesFromStream(buffer, buffer.size)
                        if (count <= 0) break
                        out.write(buffer, 0, count)
                    }
                }
                // audio.cpp retains results for the batch. Bound memory while reusing the model.
                val batchSize = tuning.batch
                val backbone = if (model == SpeechModel.NEU)
                    neuBackbone(File(dir, "neutts-backbone-q8_0.gguf"), work, tuning) else null
                var reported = 0
                fun report(done: Int) {
                    if (done > reported) {
                        reported = done
                        progress(done.toFloat() / chunks.size)
                    }
                }
                var batch = emptyList<ByteArray>()
                for ((index, chunk) in chunks.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val part = index % batchSize
                    val bytes = if (model == SpeechModel.NEU) {
                        NeuWorker.speak(worker, dir, work, voice, chunk, threads, checkNotNull(backbone), tuning.seed)
                    } else if (engine != null) {
                        val wav = File(work, "part.wav")
                        val audio = engine.generate(kokoroPronunciation(chunk), sid, 1f)
                        check(audio.samples.isNotEmpty() && audio.save(wav.absolutePath)) { "Kokoro · WAV" }
                        readWorkerWave(wav, gpu = false)
                    } else {
                        if (part == 0) {
                            val texts = chunks.subList(index, minOf(index + batchSize, chunks.size))
                            var cached = true
                            batch = if (specialPreview) {
                                cached = false
                                qwen(model, texts, voice) { report(index + it) }
                            } else cache.resolve(model, voice, texts) { missing ->
                                cached = false
                                qwen(model, missing, voice) { report(index + it) }
                            }
                            // Keep the device of the last real inference for mixed batches.
                            if (index == 0 && cached) onExecution(SpeechExecution(SpeechDevice.CACHE))
                        }
                        batch[part]
                    }
                    currentCoroutineContext().ensureActive()
                    if (index == 0) out.write(bytes, 0, 44)
                    var offset = 44
                    while (offset < bytes.size) {
                        val n = minOf(bytes.size - offset, buffer.size)
                        bytes.copyInto(buffer, 0, offset, offset + n)
                        stream.writeBytesToStream(buffer, n)
                        drain()
                        offset += n
                    }
                    if (part == batch.lastIndex) batch = emptyList()
                    report(index + 1)
                }
                stream.flushStream()
                drain()
                check(out.length() in 46L..Int.MAX_VALUE.toLong())
                out.seek(4)
                out.writeInt(Integer.reverseBytes(out.length().toInt() - 8))
                out.seek(40)
                out.writeInt(Integer.reverseBytes(out.length().toInt() - 44))
            }
        } finally {
            try { engine?.release() } finally { work.deleteRecursively() }
        }
    }
}

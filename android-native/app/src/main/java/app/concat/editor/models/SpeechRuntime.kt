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
                    if (text[end].isLowSurrogate()) end--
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
    DEFAULT(null), A("0.70"), B("0.80");

    companion object {
        fun from(value: String?) = entries.firstOrNull { it.name == value } ?: DEFAULT
    }
}

// Roles with a shared speaker can still use different seeds for their audition scripts.
internal fun qwenSeed(model: SpeechModel, voice: Int, text: String): Int =
    if (model == SpeechModel.Q17 && voice != 1016 && voice != 1002 &&
        text == VoiceCatalog.byId[voice]?.sample) 73 else 42

internal fun qwenRequests(model: SpeechModel, chunks: List<String>, voice: Int,
                          sampling: QwenSampling = QwenSampling.DEFAULT): JSONArray {
    val speaker = QwenRoles.speaker(voice)
    return JSONArray().apply {
        chunks.forEachIndexed { index, text ->
            val options = JSONObject().put("speaker", speaker)
            sampling.temperature?.let { temperature ->
                options.put("temperature", temperature).put("top_p", "0.92").put("subtalker_temperature", "0.80")
            }
            // Short prompts give the quantized 0.6B talker little context. Reduce
            // sampling variation to discourage extra interjections before the text.
            if (model == SpeechModel.Q06 && text.count { it.isLetterOrDigit() } <= 3) {
                options.put("temperature", "0.5")
            }
            val seed = qwenSeed(model, voice, text)
            put(JSONObject().put("id", "part-$index").put("text", text).put("language", "Chinese")
                .put("seed", seed).put("max_tokens", (text.length * 7 + 64).coerceIn(136, 768))
                .put("options", options))
        }
    }
}

enum class SpeechDevice { CPU, GPU, CACHE, SYSTEM }

data class SpeechExecution(val device: SpeechDevice, val fromPreload: Boolean = false)

internal class SpeechRuntime(
    private val dir: File, private val worker: File, private val threads: Int,
    private val cache: QwenAudioCache, private val gpu: Boolean,
    private val onExecution: (SpeechExecution) -> Unit,
    private val sampling: QwenSampling,
    private val takeWarm: () -> QwenWorker?, private val checkMemory: () -> Unit,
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
        val requests = qwenRequests(model, chunks, voice, sampling).toString()
        suspend fun synthesize(child: QwenWorker, prepared: Boolean) = child.use {
            // Report the actual worker we acquired, independent of the saved preference.
            onExecution(SpeechExecution(if (it.gpu) SpeechDevice.GPU else SpeechDevice.CPU, prepared))
            it.run(requests, chunks.size, progress)
            chunks.indices.map { index -> readWave(File(it.work, "part-$index.wav")) }
        }
        suspend fun regular(): List<ByteArray> {
            checkMemory()
            currentCoroutineContext().ensureActive()
            return synthesize(QwenWorker.start(model, gpu, dir, worker, threads, requests), false)
        }
        currentCoroutineContext().ensureActive()
        val warm = takeWarm() ?: return regular()
        // Failure to reopen stdin does not imply a GPU failure.
        return usePreparedBatch({ synthesize(warm, true) }, { regular() })
    }

    private fun readWave(wav: File): ByteArray {
        // The 768-token cap at 12.5 Hz permits less than 3 MiB per Qwen segment.
        check(wav.length() in 46L..(4L shl 20)) { "Invalid audio length" }
        val bytes = wav.readBytes()
        val fields = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        check(fields.getInt(20) == 65537 && fields.getInt(24) == 24000 &&
            fields.getShort(34).toInt() == 16 && fields.getInt(36) == 0x61746164 &&
            fields.getInt(40) == bytes.size - 44) { "Invalid PCM WAV" }
        check(wav.delete()) { "Could not remove temporary audio" }
        return bytes
    }

    suspend fun render(model: SpeechModel, voice: Int, text: String, speed: Float, pitch: Float,
                       output: File, progress: (Float) -> Unit) {
        val chunks = if (model.isQwen) cache.chunks(model, voice, text.trim()) else speechChunks(text, if (model == SpeechModel.NEU) 54 else 90)
        require(chunks.isNotEmpty() && speed in 0.5f..2f && pitch in -6f..6f)
        val mix = if (model.isQwen) QwenRoles.mixes[voice] else null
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
                val batchSize = 12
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
                        NeuWorker.speak(worker, dir, work, voice, chunk, threads)
                    } else if (engine != null) {
                        val wav = File(work, "part.wav")
                        val audio = engine.generate(kokoroPronunciation(chunk), sid, 1f)
                        check(audio.samples.isNotEmpty() && audio.save(wav.absolutePath)) { "Kokoro · WAV" }
                        readWave(wav)
                    } else {
                        if (part == 0) {
                            val texts = chunks.subList(index, minOf(index + batchSize, chunks.size))
                            var cached = true
                            batch = cache.resolve(model, voice, texts) { missing ->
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

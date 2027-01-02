// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class QwenPreloadFailure(cause: Exception) : Exception(cause)

internal fun <T> launchQwenBackend(gpu: Boolean, launch: () -> T): T = try {
    launch()
} catch (e: IOException) {
    if (gpu) throw QwenGpuFailure(e)
    throw e
}

internal suspend fun <T> usePreparedBatch(prepared: suspend () -> T, regular: suspend () -> T): T =
    try {
        prepared()
    } catch (_: QwenPreloadFailure) {
        currentCoroutineContext().ensureActive()
        regular()
    }

/** Single reader, one batch at a time. Session and voice prompts stay in the child.
 * The pipe reaches EOF if the editor exits, so a waiting child cannot outlive it. */
internal class QwenWorker private constructor(
    val model: SpeechModel, val gpu: Boolean, val work: File, private val child: Process,
) : Closeable {
    companion object {
        fun start(model: SpeechModel, gpu: Boolean, dir: File, worker: File, threads: Int): QwenWorker {
            val work = java.nio.file.Files.createTempDirectory(dir.toPath(), "qwen-").toFile()
            try {
                val weights = when {
                    model.isClone -> File(dir, "base.gguf")
                    model == SpeechModel.Q17 -> File(dir, "q17.gguf")
                    else -> dir
                }
                val args = mutableListOf(worker.absolutePath, "--task", "tts", "--family", "qwen3_tts",
                    "--model", weights.absolutePath, "--backend", if (gpu) "vulkan" else "cpu",
                    "--threads", threads.toString(), "--out-dir", work.absolutePath)
                args += listOf("--session-option", "qwen3_tts.kv_cache_type=f16",
                    "--session-option", "qwen3_tts.conv_weight_type=f16")
                if (model == SpeechModel.Q06) {
                    args += listOf("--session-option", "qwen3_tts.talker_weight_type=q8_0")
                }
                val requests = File(work, "requests.json")
                requests.createNewFile()
                args += listOf("--request-sequence", requests.absolutePath)
                val builder = ProcessBuilder(args).directory(work).redirectErrorStream(true)
                    .redirectOutput(File("/dev/null"))
                builder.environment()["BKCUT_SESSION_V1"] = "1"
                return QwenWorker(model, gpu, work, launchQwenBackend(gpu) { builder.start() })
            } catch (e: Exception) {
                work.deleteRecursively()
                throw e
            }
        }
    }

    val alive get() = child.isAlive
    var pcmBeforeCompletion = false
        private set
    fun loaded() = File(work, "ready").length() > 0
    var lastUsed = android.os.SystemClock.elapsedRealtime()
        private set
    fun markReady() { lastUsed = android.os.SystemClock.elapsedRealtime() }

    private fun failed(reason: String): Nothing {
        val error = IllegalStateException(reason)
        if (gpu) throw QwenGpuFailure(error)
        throw error
    }

    suspend fun run(requests: String, count: Int, prepared: Boolean,
                    stream: (suspend (ByteArray) -> Unit)?, progress: (Int) -> Unit) {
        val done = File(work, "complete")
        val pcm = File(work, "preview.pcm")
        val input = File(work, "requests.json")
        check(!done.exists() && !pcm.exists())
        currentCoroutineContext().ensureActive()
        input.writeText(requests)
        try {
            // Only send a short command over the pipe. The payload can exceed its capacity.
            child.outputStream.write((if (stream == null) "render\n" else "stream\n").encodeToByteArray())
            child.outputStream.flush()
        } catch (e: IOException) {
            if (prepared) throw QwenPreloadFailure(e)
            failed("Qwen worker unavailable")
        }
        var start = System.nanoTime()
        var completed = 0
        var offset = 0L
        pcmBeforeCompletion = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val finished = done.length() > 0
            if (stream != null && pcm.length() > offset) {
                RandomAccessFile(pcm, "r").use { audio ->
                    val end = audio.length() and -2L
                    check(end <= (4L shl 20))
                    audio.seek(offset)
                    while (offset < end) {
                        val bytes = ByteArray(minOf(32768L, end - offset).toInt())
                        audio.readFully(bytes)
                        if (offset == 0L) pcmBeforeCompletion = !done.exists()
                        stream(bytes)
                        offset += bytes.size
                    }
                }
            }
            if (finished) break
            if (!alive) {
                if (work.usableSpace < (4L shl 20)) throw IOException("Qwen3-TTS · insufficient storage")
                if (prepared && !loaded()) throw QwenPreloadFailure(IOException("Preload exited"))
                failed("Qwen3-TTS · " + child.exitValue())
            }
            if (completed < count - 1 && File(work, "part-$completed.wav").length() > 44) {
                progress(++completed)
                start = System.nanoTime()
            }
            val timeout = if (gpu && !model.isClone) 3L else 20L
            if (System.nanoTime() - start >= TimeUnit.MINUTES.toNanos(timeout)) failed("Qwen3-TTS timeout")
            child.waitFor(if (stream == null) 100L else 30L, TimeUnit.MILLISECONDS)
        }
        check(done.delete() && (!pcm.exists() || pcm.delete()) && input.delete())
        lastUsed = android.os.SystemClock.elapsedRealtime()
    }

    override fun close() {
        try {
            if (alive) { child.destroyForcibly(); child.waitFor() }
            runCatching { child.outputStream.close() }
        } finally {
            work.deleteRecursively()
        }
    }
}

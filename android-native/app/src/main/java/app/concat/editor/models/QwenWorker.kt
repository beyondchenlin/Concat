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

internal suspend fun <T> usePreparedBatch(prepared: suspend () -> T, regular: suspend () -> T): T =
    try {
        prepared()
    } catch (_: QwenPreloadFailure) {
        currentCoroutineContext().ensureActive()
        regular()
    }

/** One batch per child. The CLI constructs the session before reading its JSON.
 * The pipe reaches EOF if the editor exits, so a waiting child cannot outlive it. */
internal class QwenWorker private constructor(
    val model: SpeechModel, val gpu: Boolean, val work: File, private val child: Process,
    private val waitingForInput: Boolean,
) : Closeable {
    companion object {
        fun start(model: SpeechModel, gpu: Boolean, dir: File, worker: File, threads: Int,
                  requests: String? = null): QwenWorker {
            val work = java.nio.file.Files.createTempDirectory(dir.toPath(), "qwen-").toFile()
            try {
                val weights = if (model == SpeechModel.Q17) File(dir, "q17.gguf") else dir
                val args = mutableListOf(worker.absolutePath, "--task", "tts", "--family", "qwen3_tts",
                    "--model", weights.absolutePath, "--backend", if (gpu) "vulkan" else "cpu",
                    "--threads", threads.toString(), "--out-dir", work.absolutePath)
                if (model == SpeechModel.Q06) {
                    args += listOf("--session-option", "qwen3_tts.talker_weight_type=q8_0")
                }
                if (requests == null) {
                    args += listOf("--request-sequence", "/proc/self/fd/0", "--load-progress", "1",
                        "--log-file", File(work, "load.log").absolutePath)
                } else {
                    val file = File(work, "requests.json")
                    file.writeText(requests)
                    args += listOf("--request-sequence", file.absolutePath)
                }
                val process = ProcessBuilder(args).directory(work).redirectErrorStream(true)
                    .redirectOutput(File("/dev/null")).start()
                return QwenWorker(model, gpu, work, process, requests == null)
            } catch (e: Exception) {
                work.deleteRecursively()
                throw e
            }
        }
    }

    val alive get() = child.isAlive
    private var ready = false
    fun loaded(): Boolean {
        if (ready) return true
        val log = File(work, "load.log")
        if (!log.isFile) return false
        RandomAccessFile(log, "r").use { file ->
            val tail = ByteArray(minOf(2048L, file.length()).toInt())
            file.seek(file.length() - tail.size)
            file.readFully(tail)
            ready = tail.decodeToString().contains("runtime.load.phase loaded")
        }
        return ready
    }

    private suspend fun send(requests: String) {
        val start = System.nanoTime()
        try {
            // Keep cancellation responsive even for a large batch on a small pipe.
            while (alive && !loaded()) {
                currentCoroutineContext().ensureActive()
                if (System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(90)) throw IOException("Qwen preload timeout")
                child.waitFor(100, TimeUnit.MILLISECONDS)
            }
            currentCoroutineContext().ensureActive()
            if (!alive) throw IOException("Qwen preload exited")
            File(work, "load.log").delete()
            child.outputStream.use { it.write(requests.toByteArray()) }
        } catch (e: IOException) {
            throw QwenPreloadFailure(e)
        }
    }

    private fun failed(reason: String): Nothing {
        val error = IllegalStateException(reason)
        if (gpu) throw QwenGpuFailure(error)
        throw error
    }

    suspend fun run(requests: String, count: Int, progress: (Int) -> Unit) {
        if (waitingForInput) send(requests)
        var start = System.nanoTime()
        var completed = 0
        while (!child.waitFor(150, TimeUnit.MILLISECONDS)) {
            currentCoroutineContext().ensureActive()
            if (completed < count - 1 && File(work, "part-$completed.wav").length() > 44) {
                progress(++completed)
                start = System.nanoTime()
            }
            val timeout = if (gpu) 3L else 20L
            if (System.nanoTime() - start >= TimeUnit.MINUTES.toNanos(timeout)) failed("Qwen3-TTS timeout")
        }
        if (child.exitValue() != 0) {
            if (work.usableSpace < (4L shl 20)) throw IOException("Qwen3-TTS · insufficient storage")
            failed("Qwen3-TTS · " + child.exitValue())
        }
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

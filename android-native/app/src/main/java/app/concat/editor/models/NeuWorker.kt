// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import android.content.res.AssetManager
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** Bundled in Beta and opt-in isolated builds. The official CLI runs in a cancellable child process. */
internal object NeuWorker {
    fun parseIndex(manifest: String): Map<String, String> {
        val files = JSONObject(manifest)
        val digest = Regex("[a-f0-9]{64}")
        val index = files.keys().asSequence().sorted().associateWith { path ->
            require(path.split('/').all { it.isNotBlank() && it != "." && it != ".." && '\\' !in it })
            files.getString(path).also { require(digest.matches(it)) }
        }
        require(index.keys.containsAll(listOf("neutts-backbone-q8_0.gguf", "neutts-decoder-q8_0.gguf",
            "data/zh_g2p.bin", "data/base/acronyms.txt", "jun.mtv", "jun.txt", "lin.mtv", "lin.txt",
            "wei.mtv", "wei.txt")))
        return index
    }

    fun readIndex(assets: AssetManager): Map<String, String> {
        val manifest = assets.open("neutts/index.json").bufferedReader().use { it.readText() }
        val index = parseIndex(manifest)
        val directories = mutableMapOf<String, Set<String>>()
        for (path in index.keys) {
            val name = "neutts/$path"
            val entries = directories.getOrPut(name.substringBeforeLast('/')) {
                assets.list(name.substringBeforeLast('/')).orEmpty().toSet()
            }
            require(name.substringAfterLast('/') in entries) { "Missing NeuTTS file: $path" }
        }
        return index
    }

    // Check the state recorded after SHA-256 verification without hashing all weights per preview.
    private fun state(dir: File, index: Map<String, String>): String = buildString {
        for ((path, hash) in index) {
            val file = File(dir, path)
            appendLine("$path $hash ${file.length()} ${file.lastModified()}")
        }
    }

    suspend fun prepare(assets: AssetManager, dir: File, index: Map<String, String>) {
        val stamp = File(dir, ".ready")
        val saved = try { stamp.readText() } catch (_: IOException) { null }
        if (saved != null && saved == state(dir, index)) return
        stamp.delete()
        for ((path, expected) in index) {
            val file = File(dir, path)
            file.parentFile!!.mkdirs()
            val hash = MessageDigest.getInstance("SHA-256")
            assets.open("neutts/$path").use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        hash.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
            check(file.length() > 0 && hash.digest().joinToString("") { "%02x".format(it) } == expected) {
                "NeuTTS · $path"
            }
        }
        stamp.writeText(state(dir, index))
    }

    suspend fun speak(worker: File, dir: File, work: File, voice: Int, text: String, threads: Int,
                      backbone: File, seed: Int): ByteArray {
        val name = if (VoiceCatalog.byId.getValue(voice).isReplica) "voice-$voice"
            else NeuPreview.Speaker.forVoice(voice).name.lowercase()
        // Keep user text out of argv and avoid interpreting a leading @ as a file reference.
        File(work, "input.txt").writeText(text)
        val wav = File(work, "part.wav")
        val log = File(work, "load.log")
        val proc = ProcessBuilder(worker.absolutePath,
            "--backbone", backbone.absolutePath, "--decoder", "$dir/neutts-decoder-q8_0.gguf",
            "--voice", "$dir/$name.mtv", "--voice-text", "@$dir/$name.txt", "--voice-lang", "zh",
            "--data", "$dir/data", "--text", "@input.txt", "--lang", "zh", "--out", wav.absolutePath,
            "--threads", threads.toString(), "--seed", seed.toString(), "--neural-engine", "off")
            .directory(work).redirectErrorStream(true).redirectOutput(log).start()
        try {
            val started = System.nanoTime()
            while (!proc.waitFor(100, TimeUnit.MILLISECONDS)) {
                currentCoroutineContext().ensureActive()
                check(System.nanoTime() - started < 180_000_000_000L) { "NeuTTS · timeout" }
            }
            currentCoroutineContext().ensureActive()
            check(proc.exitValue() == 0 && wav.length() in 62L..(8L shl 20)) { "NeuTTS · synthesis failed" }
            check(!log.readText().contains("stopped at the 30 s limit", ignoreCase = true)) { "NeuTTS · incomplete audio" }
            return pcm(wav.readBytes()).also { wav.delete() }
        } finally {
            if (proc.isAlive) { proc.destroyForcibly(); proc.waitFor() }
        }
    }

    // The 2.1.0 CLI writes a mono float WAV with an 18-byte fmt and a fact chunk.
    fun pcm(source: ByteArray): ByteArray {
        val input = ByteBuffer.wrap(source).order(LITTLE_ENDIAN)
        val size = source.size - 58
        require(size > 0 && size % 4 == 0 && input.getInt(0) == 0x46464952 &&
            input.getInt(16) == 18 && input.getInt(20) == 0x00010003 && input.getInt(24) == 24000 &&
            input.getInt(50) == 0x61746164 && input.getInt(54) == size)
        val out = ByteBuffer.allocate(44 + size / 2).order(LITTLE_ENDIAN)
        out.putInt(0x46464952).putInt(out.capacity() - 8).putInt(0x45564157).putInt(0x20746d66)
        out.putInt(16).putInt(0x00010001).putInt(24000).putInt(48000).putShort(2).putShort(16)
        out.putInt(0x61746164).putInt(size / 2)
        input.position(58)
        while (input.hasRemaining()) {
            val sample = input.float
            require(sample.isFinite())
            out.putShort((sample.coerceIn(-1f, 1f) * 32767).roundToInt().toShort())
        }
        return out.array()
    }
}

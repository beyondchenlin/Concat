// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

/** Store hundredths as integers so slider steps, persisted settings and cache keys agree. */
data class SpeechTuning(
    val steps: Int = 6, val noise: Int = 30, val voice: Int = 40, val text: Int = 100,
    val rhythm: Int = 95, val seed: Int = 42, val temperature: Int = 80, val topP: Int = 92,
    val subTemperature: Int = 80, val topK: Int = 50, val batch: Int = 4,
    val useDemoSeed: Boolean = true,
    val fastPreview: Boolean = false, val streamPreview: Boolean = false,
) {
    init {
        require(steps in listOf(4, 6, 8) && noise in 20..40 && voice in 20..60 && text in 90..115)
        require(rhythm in 80..110 && seed in 0..100 && temperature in 50..110 && topP in 80..100)
        require(subTemperature in 50..110 && topK in 10..100 && batch in 1..12)
    }

    fun encode() = listOf(steps, noise, voice, text, rhythm, seed, temperature, topP,
        subTemperature, topK, batch, if (useDemoSeed) 1 else 0,
        if (fastPreview) 1 else 0, if (streamPreview) 1 else 0).joinToString(",")

    companion object {
        val originalNeu = SpeechTuning(steps = 4, voice = 30, rhythm = 100)
        fun decode(saved: String?): SpeechTuning = runCatching {
            val n = requireNotNull(saved).split(',').map { it.toInt() }
            require(n.size in setOf(11, 12, 14) && n.drop(11).all { it in 0..1 })
            SpeechTuning(n[0], n[1], n[2], n[3], n[4], n[5], n[6], n[7], n[8], n[9], n[10],
                useDemoSeed = n.getOrNull(11) != 0, fastPreview = n.getOrNull(12) == 1,
                streamPreview = n.getOrNull(13) == 1)
        }.getOrDefault(SpeechTuning())
    }
}

/** The pinned 2.1.0 CLI gets generation parameters from the GGUF header at model open.
 * Keep the verified pack immutable. Only one scratch copy per render, shared by its segments.
 * Require the full GGUF string length, key, type and original scalar before changing anything.
 */
internal fun neuBackbone(source: File, work: File, settings: SpeechTuning): File {
    if (settings.steps == 4 && settings.noise == 30 && settings.voice == 30 &&
        settings.text == 100 && settings.rhythm == 100) return source
    val target = File(work, "tuned.gguf")
    val header = ByteArray(65536)
    RandomAccessFile(source, "r").use { it.readFully(header) }
    val bytes = ByteBuffer.wrap(header).order(LITTLE_ENDIAN)
    require(bytes.getInt(0) == 0x46554747)
    fun scalar(name: String, original: Number, value: Number) {
        val key = "minitts.settings.$name".encodeToByteArray()
        val index = (8..header.size - key.size - 12).single { pos ->
            header[pos] == key[0] && bytes.getLong(pos - 8) == key.size.toLong() &&
                key.indices.all { header[pos + it] == key[it] }
        } + key.size
        if (original is Int) {
            require(bytes.getInt(index) == 4 && bytes.getInt(index + 4) == original)
            bytes.putInt(index + 4, value.toInt())
        } else {
            require(bytes.getInt(index) == 12 && bytes.getDouble(index + 4) == original.toDouble())
            bytes.putDouble(index + 4, value.toDouble())
        }
    }
    scalar("steps", 4, settings.steps)
    scalar("temp", 0.30, settings.noise / 100.0)
    scalar("voice", 0.30, settings.voice / 100.0)
    scalar("text", 1.0, settings.text / 100.0)
    scalar("event_temp", 1.0, settings.rhythm / 100.0)
    source.inputStream().use { input ->
        input.channel.position(header.size.toLong())
        target.outputStream().use { output ->
            output.write(header)
            input.copyTo(output, 128 * 1024)
        }
    }
    return target
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Layout of the pinned Kokoro v1.0 multilingual voices.bin: 54 × 510 × 256 float32. */
internal object KokoroBlend {
    const val ROW_BYTES = 510 * 256 * 4
    const val TABLE_BYTES = 54L * ROW_BYTES

    fun renderTable(source: File, target: File, voice: VoiceProfile): Int {
        require(voice.isBlend && source.length() == TABLE_BYTES)
        val speaker = voice.id - 1000
        val mandarin = (if (voice.female) 45 else 49) + speaker % 4
        val data = ByteArray(ROW_BYTES)
        val base = ByteArray(ROW_BYTES)
        RandomAccessFile(source, "r").use { input ->
            input.seek(speaker.toLong() * ROW_BYTES)
            input.readFully(data)
            input.seek(mandarin.toLong() * ROW_BYTES)
            input.readFully(base)
        }
        val style = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val chinese = ByteBuffer.wrap(base).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        for (i in 0 until style.limit()) {
            // Retain the source timbre, but favor Mandarin timing and intonation.
            val weight = if (i % 256 < 128) 0.75f else 0.125f
            style.put(i, style.get(i) * weight + chinese.get(i) * (1f - weight))
        }
        // Sherpa validates the full table length. A private sparse file only needs
        // to store the one selected row. Never modify the verified download.
        RandomAccessFile(target, "rw").use { out ->
            out.setLength(0)
            out.setLength(TABLE_BYTES)
            out.seek(speaker.toLong() * ROW_BYTES)
            out.write(data)
        }
        return speaker
    }
}

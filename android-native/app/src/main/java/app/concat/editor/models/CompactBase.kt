// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.DigestOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only the pinned Base 0.6B GGUF has this tensor directory. All changes are
 * staged next to the original and the result must exactly match the tested pack. */
internal object CompactBase {
    const val SOURCE = "c7d0e6c9485a25ae1f6a4c0796f0023230a0051c44cbd2bd05d73770f2cce637"
    const val HASH = "2e027b5de538db5631fbbce1347175e024c9bd7a80a4fc2dca4d66276aee29f5"
    const val SIZE = 1650506112L
    private const val ORIGINAL = 1991217728L
    private const val HEADER = 4644384
    private const val TABLE = 4575810
    private data class Tensor(val pos: Int, val offset: Int, val count: Int)

    fun installed(dir: File) = File(dir, "base.gguf").length() == SIZE &&
        runCatching { File(dir, ".mixed-ready").readText() == HASH }.getOrDefault(false)

    // IEEE binary16, round to nearest with ties to even. The input pack has only finite weights.
    internal fun half(bits: Int): Short {
        val sign = (bits ushr 16) and 0x8000
        val magnitude = bits and Int.MAX_VALUE
        val exp = magnitude ushr 23
        if (exp < 102) return sign.toShort()
        require(exp <= 142)
        val rounded = if (exp >= 113) {
            (magnitude - 0x38000000 + 4095 + ((magnitude ushr 13) and 1)) ushr 13
        } else {
            val mantissa = (bits and 0x7fffff) or 0x800000
            val shift = 126 - exp
            (mantissa + (1 shl (shift - 1)) - 1 + ((mantissa ushr shift) and 1)) ushr shift
        }
        return (sign or rounded).toShort()
    }

    private fun rewrite(header: ByteArray): List<Tensor> {
        val b = ByteBuffer.wrap(header).order(LITTLE_ENDIAN)
        require(b.int == 0x46554747 && b.int == 3 && b.long == 974L && b.long == 16L)
        b.position(TABLE)
        val rows = List(974) {
            val nameBytes = b.long
            require(nameBytes in 1..1024)
            b.position(b.position() + nameBytes.toInt())
            val rank = b.int
            require(rank in 1..4)
            var count = 1L
            repeat(rank) { count = Math.multiplyExact(count, b.long) }
            val pos = b.position()
            val narrow = b.int == 0 && rank >= 2
            val offset = b.long
            require(count in 1..Int.MAX_VALUE.toLong() && offset in 0 until ORIGINAL - HEADER)
            Tensor(pos, offset.toInt(), if (narrow) count.toInt() else 0)
        }.sortedBy { it.offset }
        var offset = 0L
        for ((i, row) in rows.withIndex()) {
            b.putLong(row.pos + 4, offset)
            val bytes = (rows.getOrNull(i + 1)?.offset?.toLong() ?: (ORIGINAL - HEADER)) - row.offset
            require(bytes > 0 && bytes % 32 == 0L)
            if (row.count > 0) {
                require(bytes - 4L * row.count in 0L..31L)
                b.putInt(row.pos, 1)
                offset += (row.count * 2L + 31) and -32L
            } else offset += bytes
        }
        require(offset + HEADER == SIZE && rows.first().offset == 0)
        return rows
    }

    suspend fun convert(dir: File, sourceHash: String, progress: (Float) -> Unit = {}): Boolean {
        val source = File(dir, "base.gguf")
        if (sourceHash != SOURCE || source.length() != ORIGINAL || dir.usableSpace < SIZE + (128L shl 20)) return false
        val temp = File(dir, "base.fp16.tmp")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(256 * 1024)
            val b = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
            val zeros = ByteArray(32)
            DataInputStream(source.inputStream().buffered(bytes.size)).use { input ->
                val header = ByteArray(HEADER)
                input.readFully(header)
                val rows = rewrite(header)
                DigestOutputStream(temp.outputStream().buffered(bytes.size), digest).use { out ->
                    out.write(header)
                    for ((i, row) in rows.withIndex()) {
                        val end = rows.getOrNull(i + 1)?.offset ?: (ORIGINAL.toInt() - HEADER)
                        var left = end - row.offset
                        val padding = if (row.count > 0) left - 4 * row.count else 0
                        left -= padding
                        while (left > 0) {
                            currentCoroutineContext().ensureActive()
                            val n = minOf(left, bytes.size)
                            input.readFully(bytes, 0, n)
                            if (row.count > 0) {
                                for (j in 0 until n step 4) b.putShort(j / 2, half(b.getInt(j)))
                                out.write(bytes, 0, n / 2)
                            } else out.write(bytes, 0, n)
                            left -= n
                        }
                        if (padding != 0) input.readFully(bytes, 0, padding)
                        if (row.count > 0) out.write(zeros, 0, (-2 * row.count) and 31)
                        // Reserve completion for the verified, atomically installed pack.
                        progress(((HEADER + end).toFloat() / ORIGINAL).coerceAtMost(.999f))
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            check(hash == HASH && temp.length() == SIZE) { "Base 0.6B FP16 verification failed" }
            currentCoroutineContext().ensureActive()
            File(dir, ".mixed-ready").writeText(hash)
            Files.move(temp.toPath(), source.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            progress(1f)
            return true
        } finally {
            temp.delete()
        }
    }
}

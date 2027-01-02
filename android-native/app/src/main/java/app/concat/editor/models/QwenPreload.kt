// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// The OS threshold is reserved for Android. Re-evaluate the remaining headroom
// while the worker is idle, including after other editor tools allocate memory.
internal fun qwenIdleMs(total: Long, available: Long, threshold: Long, lowMemory: Boolean): Long {
    val spare = (available - threshold) shr 20
    return when {
        lowMemory || total < (6L shl 30) || spare < 256 -> 0L
        spare < 1024 -> 15_000L
        spare < 3072 -> 60_000L
        else -> 120_000L
    }
}

private const val WINDOW = 16 shl 20

// Probe short, aligned ranges, including for files larger than 2 GiB. Never
// map an entire model or keep its pages pinned after the sheet closes.
private class PageCache {
    private val page = Os.sysconf(OsConstants._SC_PAGESIZE).toInt().also { require(it > 0 && WINDOW % it == 0) }
    private val pages = ByteArray(WINDOW / page)

    fun resident(input: FileInputStream, offset: Long, length: Int): Boolean {
        val size = length.toLong()
        val address = Os.mmap(0L, size, OsConstants.PROT_READ, OsConstants.MAP_PRIVATE, input.fd, offset)
        try {
            Os.mincore(address, size, pages)
            val count = (length + page - 1) / page
            // Metadata and alignment gaps can stay cold even after a full load.
            var missing = 0
            for (i in 0 until count) {
                if (pages[i].toInt() and 1 == 0 && ++missing > count / 10) return false
            }
            return true
        } finally {
            Os.munmap(address, size)
        }
    }
}

internal suspend fun readQwenWeights(files: List<File>, canContinue: () -> Boolean,
                                     cached: (FileInputStream, Long, Int) -> Boolean = PageCache()::resident): Long {
    val context = currentCoroutineContext()
    val buffer by lazy { ByteArray(1 shl 20) }
    var bytes = 0L
    for (file in files) {
        FileInputStream(file).use { input ->
            val size = input.channel.size()
            // A warm GGUF can have a few unused tensor ranges. Only start I/O
            // when the cold windows together cover at least 5% of this file.
            val cold = mutableListOf<Long>()
            var missing = 0L
            for (offset in 0L until size step WINDOW.toLong()) {
                context.ensureActive()
                if (offset % (64L shl 20) == 0L && !canContinue()) return bytes
                val length = minOf(size - offset, WINDOW.toLong()).toInt()
                if (!cached(input, offset, length)) {
                    cold.add(offset)
                    missing += length
                }
            }
            if (missing < size / 20) return@use
            for ((index, offset) in cold.withIndex()) {
                context.ensureActive()
                if (index % 4 == 0 && !canContinue()) return bytes
                if (input.channel.position() != offset) input.channel.position(offset)
                var left = minOf(size - offset, WINDOW.toLong()).toInt()
                while (left > 0) {
                    context.ensureActive()
                    val n = input.read(buffer, 0, minOf(buffer.size, left))
                    if (n <= 0) throw IOException("Short weight file")
                    left -= n
                    bytes += n
                }
            }
        }
    }
    return bytes
}

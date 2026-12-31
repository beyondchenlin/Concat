// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.media

import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import app.concat.editor.api.ConcatApi
import app.concat.editor.api.Peaks
import app.concat.editor.ui.material.decodeBoundedImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** One strip as asked for: the file, the stretch of it, how many pictures and how tall. */
data class StripKey(val file: String, val from: Double, val to: Double, val count: Int, val height: Int, val still: Boolean = false) {
    /** The same strip at any count: what stands in while the right count loads. */
    val range get() = RangeKey(file, from, to, height)
}

/** The rendered count is part of the image, even while another zoom level loads. */
data class TimelineStrip(val bitmap: ImageBitmap, val count: Int)

data class RangeKey(val file: String, val from: Double, val to: Double, val height: Int)

/**
 * The timeline's pictures and sound outlines (`media.filmstrip`,
 * `media.peaks`), fetched once and kept in memory, least recently used
 * first out. Reads come from drawing code on the main thread and never
 * block: a miss starts the request and returns what it has, and
 * [version] changes when something lands so whatever drew it draws again.
 */
class MediaCache(private val api: ConcatApi, private val scope: CoroutineScope) {
    /** Read by whatever draws from the cache, so a load redraws it. */
    var version by mutableIntStateOf(0)
        private set

    private val strips = object : LruCache<StripKey, TimelineStrip>(STRIP_BYTES) {
        override fun sizeOf(key: StripKey, value: TimelineStrip) = value.bitmap.width * value.bitmap.height * 4
    }
    private val nearest = object : LruCache<RangeKey, TimelineStrip>(STRIP_BYTES / 4) {
        override fun sizeOf(key: RangeKey, value: TimelineStrip) = value.bitmap.width * value.bitmap.height * 4
    }
    private val peaks = LruCache<String, Peaks>(48)
    private val pending = HashSet<Any>()
    private val refused = HashSet<Any>()
    // Keep one slot for getting a picture on screen, even when a waveform
    // or another clip's full strip is still decoding.
    private val firstFrame = Semaphore(1)
    private val gate = Semaphore(1)

    private suspend fun load(key: StripKey): TimelineStrip? = withContext(Dispatchers.Default) {
        // A still has no duration to sample. Reuse one bounded tile across all trim lengths.
        if (key.still) {
            decodeBoundedImageBitmap(key.file, key.height * 2)?.let {
                return@withContext TimelineStrip(it, 1)
            }
        }
        val bytes = api.mediaFilmstrip(key.file, key.from, key.to, key.count, key.height)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { TimelineStrip(it.asImageBitmap(), key.count) }
    }

    /** The strip for [key], or the nearest one held for the same stretch, or null while it loads. */
    fun strip(key: StripKey): TimelineStrip? {
        strips.get(key)?.let { return it }
        if (key !in pending && key !in refused) {
            pending += key
            scope.launch(Dispatchers.Main) {
                try {
                    if (key.to - key.from >= 1.0 && nearest.get(key.range) == null) {
                        // A one-frame window at the cut, not the midpoint of
                        // the whole file. Failure here must not reject the strip.
                        try {
                            firstFrame.withPermit {
                                if (nearest.get(key.range) == null) {
                                    load(key.copy(to = key.from, count = 1))?.let {
                                        nearest.put(key.range, it)
                                        version++
                                    }
                                }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) { /* try the regular strip below */ }
                    }
                    // Covers and sub-second cuts already have a tiny window.
                    val queue = if (key.to - key.from < 1.0) firstFrame else gate
                    val image = queue.withPermit { load(key) }
                    if (image != null) {
                        strips.put(key, image)
                        nearest.put(key.range, image)
                        version++
                    } else {
                        refused += key
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    // An engine without the method, a file that will not decode:
                    // the clip keeps its plain colour.
                    Log.w(TAG, "no filmstrip for ${key.file}: ${error.message}")
                    refused += key
                } finally {
                    pending -= key
                }
            }
        }
        return nearest.get(key.range)
    }

    /** [file]'s sound outline, or null while it loads. */
    fun peaks(projectPath: String?, file: String): Peaks? {
        peaks.get(file)?.let { return it }
        val key = "peaks:$file"
        if (key !in pending && key !in refused) {
            pending += key
            scope.launch(Dispatchers.Main) {
                try {
                    val outline = gate.withPermit { api.mediaPeaks(projectPath, file, PER_SECOND) }
                    peaks.put(file, outline)
                    version++
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    Log.w(TAG, "no peaks for $file: ${error.message}")
                    refused += key
                } finally {
                    pending -= key
                }
            }
        }
        return null
    }

    companion object {
        private const val TAG = "concat-media"
        private const val STRIP_BYTES = 24 * 1024 * 1024
        const val PER_SECOND = 20

        /** The strip counts asked for: a few sizes, so zooming reuses strips rather than asking anew at every step. */
        private val COUNTS = intArrayOf(1, 2, 3, 4, 6, 8, 12, 16, 24, 32, 48, 60)

        fun bucket(wanted: Int): Int = COUNTS.firstOrNull { it >= wanted } ?: COUNTS.last()
    }
}

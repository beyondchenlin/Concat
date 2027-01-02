// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.models

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.Closeable
import kotlin.math.pow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import sonic.Sonic

/** Owned by one typed preview. All writes run off the UI thread, including Sonic. */
internal class SpeechPreviewPlayer(
    model: SpeechModel, voice: Int, speed: Float, pitch: Float,
    private val onFirstAudio: () -> Unit,
) : Closeable {
    private val mix = if (model.isClone) null else QwenRoles.mix(voice)
    private val sonic = Sonic(24000, 1).apply {
        setSpeed(speed * (mix?.tempo ?: 1f))
        setPitch(2.0.pow((pitch + (mix?.semitones ?: 0f)) / 12.0).toFloat())
    }
    private val buffer = ByteArray(8192)
    private var track: AudioTrack? = null
    private var frames = 0
    private var failed = false
    private fun open(): AudioTrack {
        val minimum = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(minimum * 2, 16384))
            .setTransferMode(AudioTrack.MODE_STREAM).build().also {
                track = it
                it.play()
            }
    }

    suspend fun feed(data: ByteArray) {
        if (failed) return
        try {
            if (data.isEmpty()) sonic.flushStream() else sonic.writeBytesToStream(data, data.size)
            while (true) {
                val size = sonic.readBytesFromStream(buffer, buffer.size)
                if (size == 0) break
                val audio = track ?: open()
                var offset = 0
                val written = withTimeoutOrNull(5000) {
                    while (offset < size) {
                        currentCoroutineContext().ensureActive()
                        val n = audio.write(buffer, offset, size - offset, AudioTrack.WRITE_NON_BLOCKING)
                        check(n >= 0)
                        if (n == 0) delay(10)
                        else {
                            if (frames == 0) onFirstAudio()
                            frames += n / 2
                            offset += n
                        }
                    }
                    true
                }
                check(written == true)
            }
        } catch (e: RuntimeException) {
            currentCoroutineContext().ensureActive()
            failed = true
            close()
        }
    }

    suspend fun finish(): Boolean {
        feed(ByteArray(0))
        val audio = track ?: return false
        return withTimeoutOrNull(4000) {
            while (audio.playbackHeadPosition < frames) delay(15)
            true
        } == true
    }

    override fun close() {
        val audio = track ?: return
        track = null
        runCatching { audio.pause(); audio.flush() }
        audio.release()
    }
}

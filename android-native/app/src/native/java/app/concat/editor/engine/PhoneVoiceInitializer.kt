// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import app.concat.editor.startup.StartupTrace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Speech is optional and starts only when the model/reading UI requests it.
 * All platform construction, registration and shutdown happen on Main. There
 * is no worker-to-main wait and no Activity reference. A timeout or failure can
 * be retried explicitly; generation checks reject late callbacks from old TTS.
 */
internal class PhoneVoiceInitializer(context: Context) {
    private val application = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lifecycle = PhoneVoiceLifecycle()
    private val current = MutableStateFlow(PhoneVoiceLifecycle.Phase.NOT_REQUESTED)
    val state: StateFlow<PhoneVoiceLifecycle.Phase> = current
    private var voice: AndroidPhoneVoice? = null
    private var timeout: Runnable? = null

    fun start() {
        if (Looper.myLooper() == Looper.getMainLooper()) startOnMain()
        else if (!main.post(::startOnMain)) {
            Log.w(TAG, "Phone voice initialization could not be queued")
        }
    }

    private fun startOnMain() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val attempt = lifecycle.begin()
        if (attempt == 0L) return
        current.value = lifecycle.phase()
        StartupTrace.mark(StartupTrace.Event.PHONE_VOICE_BEGIN)
        val expiry = Runnable { finish(attempt, voice, false) }
        timeout = expiry
        if (!main.postDelayed(expiry, INITIALIZATION_TIMEOUT_MS)) {
            finish(attempt, null, false)
            return
        }
        try {
            voice = AndroidPhoneVoice(application) { source, ready ->
                // Always enqueue, including an immediate/synchronous callback:
                // construction must finish before any access to its TTS field.
                main.post { finish(attempt, source, ready) }
            }
        } catch (_: Exception) {
            finish(attempt, null, false)
        }
    }

    private fun finish(attempt: Long, source: AndroidPhoneVoice?, ready: Boolean) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!lifecycle.isActive(attempt)) {
            // Duplicate callbacks of the registered voice must not close it.
            if (source !== voice) runCatching { source?.close() }
            return
        }
        if (source != null && source !== voice) {
            runCatching { source.close() }
            return
        }
        val registered = ready && source != null && runCatching { source.register() }.isSuccess
        if (!lifecycle.complete(attempt, registered)) return
        timeout?.let(main::removeCallbacks)
        timeout = null
        if (!registered) {
            runCatching { voice?.close() }
            voice = null
            Log.w(TAG, "Phone voice unavailable; the next explicit request can retry")
        }
        current.value = lifecycle.phase()
        StartupTrace.mark(if (registered) StartupTrace.Event.PHONE_VOICE_READY else StartupTrace.Event.PHONE_VOICE_UNAVAILABLE)
    }

    private companion object {
        const val TAG = "concat-speech"
        const val INITIALIZATION_TIMEOUT_MS = 15_000L
    }
}

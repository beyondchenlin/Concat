// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.startup

import android.os.Process
import android.os.SystemClock
import android.util.Log
import app.concat.editor.BuildConfig

/** Fixed event names and monotonic timing only. No user content, paths or errors. */
internal object StartupTrace {
    enum class Event(val label: String) {
        ACTIVITY_CREATE("activity.onCreate.enter"),
        NATIVE_BOOTSTRAP_BEGIN("native.bootstrap.begin"),
        NATIVE_BOOTSTRAP_END("native.bootstrap.result"),
        ENGINE_LIBRARY_BEGIN("engine.library.begin"),
        ENGINE_LIBRARY_END("engine.library.loaded"),
        CAPTION_LIBRARY_BEGIN("captions.library.begin"),
        CAPTION_LIBRARY_READY("captions.library.ready"),
        CAPTION_LIBRARY_FAILED("captions.library.unavailable"),
        LANGUAGE_BEGIN("language.read.begin"),
        LANGUAGE_END("language.read.end"),
        ENGINE_BEGIN("engine.initialize.begin"),
        ENGINE_END("engine.initialize.end"),
        NATIVE_API_BEGIN("engine.nativeApi.begin"),
        NATIVE_API_END("engine.nativeApi.end"),
        CONTENT_BEGIN("content.install.begin"),
        CONTENT_END("content.install.end"),
        MONITOR_BEGIN("network.monitor.begin"),
        MONITOR_END("network.monitor.end"),
        HOME_LOADED("projects.home.loaded"),
        FULLY_DRAWN("activity.fullyDrawn"),
        PHONE_VOICE_BEGIN("phone.voice.initialize.begin"),
        PHONE_VOICE_READY("phone.voice.ready"),
        PHONE_VOICE_UNAVAILABLE("phone.voice.unavailable"),
    }

    fun mark(event: Event) {
        if (BuildConfig.STARTUP_TRACE) {
            Log.i("BKCutStartup", "event=${event.label} elapsedRealtimeNanos=${SystemClock.elapsedRealtimeNanos()} tid=${Process.myTid()}")
        }
    }
}

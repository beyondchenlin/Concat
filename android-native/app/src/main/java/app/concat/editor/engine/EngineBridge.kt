// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.engine

import android.content.Context
import android.view.Surface
import app.concat.editor.concat
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The editor as the app holds it: the API's one JSON call, its events, and
 * a preview per open project. Only NativeEngineBridge (src/native/java)
 * over the generated native EditorApi is shipped. The old simulator is
 * retired; the runtime still refuses any bridge that claims to be simulated.
 *
 * Every method but [events] may block; call them off the main thread.
 * Surface attachment is coalesced on the preview surface worker. The
 * SurfaceHolder destruction callback must wait for that worker's detach fence.
 */
interface EngineBridge {
    /** True for the in-memory stand-in. */
    val isFake: Boolean

    /** Every event the API raises, as its JSON object. */
    val events: SharedFlow<String>

    /** One request, `{"method": ...}`, and its reply: `{"result": ...}` or `{"error": ...}`. */
    fun call(request: String): String

    /** The picture and sound of an open project. */
    fun preview(projectPath: String): PreviewBridge
}

/** Optional phone speech is requested by the model/reading UI, not editor startup. */
interface PhoneVoiceAccess {
    val phoneVoiceState: StateFlow<PhoneVoiceLifecycle.Phase>
    fun preparePhoneVoice()
}

/** Product-owned native operations, not generic model-accessible requests. */
interface ProductPreferencesAccess {
    fun downloadSettings(): String
    fun saveDownloadSettings(revision: String, source: String, base: String): String
}
/** One selected source: the owned storage path and its original display name.
 * The display name is metadata only, never a path to read or write. */
data class InitialProjectMedia(val path: String, val displayName: String)

interface InitialProjectAccess {
    fun createFromMedia(location: String, name: String, files: List<InitialProjectMedia>): String
}

/** One project's picture and sound. */
interface PreviewBridge {
    /** Draws on [surface]; `mode` is "vulkan", "gl" or "cpu". */
    fun attachSurface(surface: Surface, width: Int, height: Int, mode: String)

    /** Returns once nothing draws on the surface any more. */
    fun detachSurface()

    /** Reads the edit again: after every change sent through the API. */
    fun refresh()
    /** Temporary slider or title edit. Returns painted bounds for titles. */
    fun previewDraft(command: String?): String
    fun play()
    fun pause()
    fun seek(seconds: Double)
    fun position(): Double
    fun duration(): Double
    fun isPlaying(): Boolean

    /** Lets the preview's device and audio stream go. */
    fun release()

    /**
     * Whether the preview moved to a slower way of drawing because the
     * phone's graphics failed under it; the editor says so.
     */
    fun slower(): Boolean = false
}

/** Why a release build has no engine: it shows this rather than run on the stand-in. */
class EngineUnavailable(message: String, cause: Throwable) : RuntimeException(message, cause)

/**
 * Every candidate requires the actual native bridge. No debug or release
 * fallback may simulate successful editing. It throws [EngineUnavailable].
 */
object EngineFactory {
    fun create(context: Context): EngineBridge {
        try {
            val native = Class.forName("app.concat.editor.engine.NativeEngineBridge")
            val bridge = native.getConstructor(Context::class.java).newInstance(context) as EngineBridge
            check(!bridge.isFake) { "A simulated engine cannot open an isolated sync project" }
            return bridge
        } catch (error: Throwable) {
            val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
            throw EngineUnavailable(context.concat.mobileLocales.state.value.text("bkcut.mobile.engineUnavailable"), cause)
        }
    }
}


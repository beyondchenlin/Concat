package app.concat.editor

import android.content.Context
import android.view.Surface
import app.concat.editor.startup.StartupTrace

/**
 * The two JNI entry points UniFFI cannot carry (src/crates/concat-mobile/src/jni.rs).
 * Loading the library here, through System.loadLibrary, is also what runs it
 * once before JNA opens the same .so for the UniFFI calls.
 */
object ConcatNative {
    init {
        StartupTrace.mark(StartupTrace.Event.ENGINE_LIBRARY_BEGIN)
        System.loadLibrary("concat_mobile")
        StartupTrace.mark(StartupTrace.Event.ENGINE_LIBRARY_END)
    }

    /**
     * The log - a file in [files], which Settings shares, and logcat - and
     * the JavaVM + Context that cpal's AAudio host reads.
     */
    @JvmStatic fun init(context: Context, files: String) {
        check(context.packageName == BuildConfig.APPLICATION_ID) {
            "BK CUT application identity does not match this build"
        }
        check(files == context.filesDir.absolutePath) {
            "BK CUT requires this application's private files directory"
        }
        // A distinct JNI name rejects an old or mismatched prebuilt library
        // before native logging, environment setup, or data-directory access.
        initForIdentity(context, files, context.packageName)
    }

    @JvmStatic private external fun initForIdentity(context: Context, files: String, applicationId: String)

    /** Native runtime callbacks registered; does not launch the agent. */
    @JvmStatic external fun runtimeHostAvailable(): Boolean

    /** Independent of editor dispatch. Call from an IO worker only. */
    @JvmStatic external fun cloudSyncChecked(
        request: String,
        unmeteredOnly: android.net.ConnectivityManager?,
    ): String

    /** The Surface's ANativeWindow with one reference acquired; 0 for none. */
    @JvmStatic external fun windowFromSurface(surface: Surface): Long
}

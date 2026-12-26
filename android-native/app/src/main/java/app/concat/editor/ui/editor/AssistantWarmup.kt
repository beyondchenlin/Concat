// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.webkit.WebSettings
import app.concat.editor.settings.MobileLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal object AssistantWarmup {
    private val started = AtomicBoolean()

    private fun prefs(context: Context) =
        context.getSharedPreferences("bkcut-mobile-ui", Context.MODE_PRIVATE)

    fun enabled(context: Context) = prefs(context).getBoolean("preloadAssistant", true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("preloadAssistant", enabled).apply()
    }

    suspend fun prepare(app: Application, locale: MobileLocale) = withContext(Dispatchers.IO) {
        if (!enabled(app)) return@withContext
        val manager = app.getSystemService(ActivityManager::class.java) ?: return@withContext
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        if (manager.isLowRamDevice || memory.lowMemory) return@withContext
        locale.nativeWords()
        if (!started.compareAndSet(false, true)) return@withContext
        // Resolve the local provider without constructing a WebView or
        // loading a document. The real view still uses BKCatRuntime's policy.
        try {
            WebSettings.getDefaultUserAgent(app)
        } catch (_: RuntimeException) {
            // Missing WebView must not prevent manual editing.
        }
    }
}

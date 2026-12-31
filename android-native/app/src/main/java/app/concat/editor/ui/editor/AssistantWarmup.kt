// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import app.concat.editor.settings.MobileLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object AssistantWarmup {
    private fun prefs(context: Context) =
        context.getSharedPreferences("bkcut-mobile-ui", Context.MODE_PRIVATE)

    fun enabled(context: Context) = prefs(context).getBoolean("preloadAssistant", true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("preloadAssistant", enabled).apply()
    }

    suspend fun prepare(app: Application, locale: MobileLocale) = withContext<Unit>(Dispatchers.IO) {
        if (!enabled(app)) return@withContext
        val manager = app.getSystemService(ActivityManager::class.java) ?: return@withContext
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        if (manager.isLowRamDevice || memory.lowMemory) return@withContext
        // Even a user-agent lookup on IO starts Chromium on the UI thread.
        // Warm the cached dictionary only. BKCatRuntime starts on explicit open.
        locale.nativeWords()
    }
}

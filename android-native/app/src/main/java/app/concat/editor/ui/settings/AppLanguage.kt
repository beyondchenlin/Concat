// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.settings

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * The app's language: the phone's own unless one is picked in Settings.
 *
 * On Android 13 and later the pick is the system's per-app language, the same
 * one the phone's Settings › Apps › Concat › Language shows, and the system
 * keeps it. Before 13 the app keeps it and lays it over each context it is
 * given, so the screens and the strings read off the app's context agree.
 */
object AppLanguage {
    private const val PREFS = "app.concat.editor.language"
    private const val KEY = "tag"

    /** The picked language's tag (`de`, `pt-BR`), or null for the phone's language. */
    fun picked(context: Context): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java).applicationLocales
                .takeUnless { it.isEmpty }?.get(0)?.toLanguageTag()
        } else {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        }

    /** Picks [tag], or the phone's language for null, and redraws [activity] in it. */
    fun pick(activity: Activity, tag: String?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val manager = activity.getSystemService(LocaleManager::class.java)
            val wasFallback = manager.applicationLocales.isEmpty
            val next = if (tag == null) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
            if (next == manager.applicationLocales) return
            manager.applicationLocales = next
            // Attach or drop our legacy language override only at the boundary.
            // Android handles subsequent language changes on the live activity.
            if (wasFallback != next.isEmpty) activity.recreate()
            return
        }
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, tag).apply()
        apply(activity.applicationContext)
        activity.recreate()
    }

    /** [base] in the picked language, for attachBaseContext before Android 13. */
    fun wrap(base: Context): Context {
        // Existing BK CUT installs have a language before Android has an app-level pick.
        // Use that choice for Android resources as well as the native catalogue.
        val fallback = base.getSharedPreferences("bkcut-mobile-ui", Context.MODE_PRIVATE)
            .getString("language", "zh-Hans") ?: "zh-Hans"
        val selected = picked(base)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && selected != null) return base
        val locales = LocaleList.forLanguageTags(selected ?: fallback)
        // Override only language. Copying the whole configuration also pins
        // night mode and font scale to their values at activity creation.
        val config = Configuration().apply { setLocales(locales) }
        return base.createConfigurationContext(config)
    }

    /** Lays the pick over the app's own context, whose resources were made before it. */
    @Suppress("DEPRECATION")
    private fun apply(app: Context) {
        // No pick: the phone's own languages, as the system has them.
        val locales = chosenLocales(app) ?: android.content.res.Resources.getSystem().configuration.locales
        Locale.setDefault(locales[0])
        val config = Configuration(app.resources.configuration).apply { setLocales(locales) }
        app.resources.updateConfiguration(config, app.resources.displayMetrics)
    }

    private fun chosenLocales(context: Context): LocaleList? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?.let { LocaleList.forLanguageTags(it) }
}

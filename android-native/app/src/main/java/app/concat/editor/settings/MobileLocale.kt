// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.settings

import android.content.Context
import app.concat.editor.ui.settings.AppLanguage
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Effective strings generated from the reviewed desktop catalogue. */
data class MobileLocale(
    val code: String,
    val languages: Map<String, String>,
    private val words: Map<String, String>,
    private val english: Map<String, String>,
) {
    /** Same effective local dictionary used by the native approval renderer. */
    private val encoded by lazy { JSONObject(english + words).toString() }
    fun nativeWords(): String = encoded

    fun text(key: String, vararg args: String): String {
        val source = words[key] ?: english[key] ?: key
        if (args.isEmpty() || '{' !in source) return source
        return ARGUMENT.replace(source) { match ->
            args.getOrNull(match.groupValues[1].toIntOrNull() ?: -1) ?: match.value
        }
    }

    private companion object {
        val ARGUMENT = Regex("""\{(0|[1-9][0-9]*)\}""")
    }
}

val LocalMobileLocale = staticCompositionLocalOf<MobileLocale> {
    error("Mobile locale not installed")
}

/** App-private language preference. Never infers language from the phone. */
class MobileLocaleStore(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("bkcut-mobile-ui", Context.MODE_PRIVATE)
    private val change = Mutex()
    private fun read(name: String): Map<String, String> {
        val data = app.assets.open("bkcut-locales/$name.json").bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        return data.keys().asSequence().associateWith { data.getString(it) }
    }
    private val languages = read("index")
    private val english = read("en")
    private fun load(code: String) = MobileLocale(code, languages, if (code == "en") english else read(code), english)
    private val initial = AppLanguage.picked(app)?.takeIf(languages::containsKey)
        ?: prefs.getString("language", "zh-Hans")?.takeIf(languages::containsKey) ?: "zh-Hans"
    private val current = MutableStateFlow(load(initial))
    val state: StateFlow<MobileLocale> = current

    suspend fun select(code: String): Boolean = change.withLock {
        if (code !in languages) return@withLock false
        if (code == current.value.code) return@withLock true
        val next = withContext(Dispatchers.IO) {
            val locale = load(code)
            if (prefs.edit().putString("language", code).commit()) locale else null
        } ?: return@withLock false
        current.value = next
        true
    }
}


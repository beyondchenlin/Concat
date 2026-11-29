// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.profile

import android.content.Context
import org.json.JSONObject

/** Recovery can render before the application's lazy locale or engine exists. */
class ProfileTransferText(context: Context) {
    private val app = context.applicationContext
    val language: String
    private val words: JSONObject
    private val english = read("en")
    init {
        val index = app.assets.open("bkcut-locales/index.json").bufferedReader().use { JSONObject(it.readText()) }
        language = app.getSharedPreferences("bkcut-mobile-ui", Context.MODE_PRIVATE)
            .getString("language", "zh-Hans")?.takeIf(index::has) ?: "zh-Hans"
        words = try { read(language) } catch (_: java.io.FileNotFoundException) { english }
    }
    private fun read(code: String) = app.assets.open("bkcut-profile-locales/$code.json")
        .bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    fun text(key: String, vararg values: String): String {
        var value = words.optString(key, english.optString(key, key))
        values.forEachIndexed { index, replacement -> value = value.replace("{$index}", replacement) }
        return value
    }
}

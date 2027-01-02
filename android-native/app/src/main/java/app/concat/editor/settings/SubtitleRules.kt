// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.settings

import android.content.Context
import org.json.JSONArray

/** Literal pairs. Never trim even an all-space replacement. */
internal class SubtitleRules private constructor(
    val source: String,
    val enabled: Boolean,
    val pairs: Map<String, String>,
    val error: String?,
) {
    val active get() = enabled && error == null && pairs.isNotEmpty()
    private val byFirst by lazy { pairs.keys.sortedByDescending { it.length }.groupBy { it.first() } }

    // A literal exception can match even when the replacement is identical.
    fun matches(text: String) = active && text.indices.any { i ->
        byFirst[text[i]]?.any { text.startsWith(it, i) } == true
    }

    // Map each source boundary in Unicode scalars. A single prefix/suffix
    // diff would move or erase styling between two separate matches.
    fun replace(text: String, offsets: IntArray? = null): String {
        if (!active) return text
        return buildString {
            var i = 0
            var source = 0
            var target = 0
            while (i < text.length) {
                val key = byFirst[text[i]]?.firstOrNull { text.startsWith(it, i) }
                if (key == null) {
                    val cp = text.codePointAt(i)
                    appendCodePoint(cp)
                    i += Character.charCount(cp)
                    if (offsets != null) offsets[++source] = ++target
                } else {
                    val value = pairs.getValue(key)
                    append(value)
                    i += key.length
                    if (offsets != null) {
                        val count = key.codePointCount(0, key.length)
                        val width = value.codePointCount(0, value.length)
                        for (k in 1..count) offsets[++source] = target + (k.toLong() * width / count).toInt()
                        target += width
                    }
                }
            }
        }
    }

    fun wire() = JSONArray().apply {
        if (active) for ((word, value) in pairs) put(JSONArray().put(word).put(value))
    }

    fun save(context: Context) {
        require(error == null)
        prefs(context).edit().putString("source", source).putBoolean("enabled", enabled).apply()
    }

    companion object {
        private fun prefs(context: Context) = context.getSharedPreferences("subtitle-rules", Context.MODE_PRIVATE)
        fun read(context: Context) = prefs(context).let {
            parse(it.getString("source", "").orEmpty(), it.getBoolean("enabled", true))
        }

        fun parse(source: String, enabled: Boolean = true): SubtitleRules {
            val pairs = linkedMapOf<String, String>()
            for ((i, row) in source.lineSequence().withIndex()) {
                if (row.isBlank()) continue
                val at = row.indexOfAny(charArrayOf('=', '＝'))
                fun invalid(why: String) = SubtitleRules(source, enabled, emptyMap(), "第${i + 1}行$why")
                if (at < 0) return invalid("缺少等号")
                val key = row.take(at)
                if (key.isBlank()) return invalid("没有原词")
                if (key in pairs) return invalid("的原词重复了")
                if (at == row.lastIndex) return invalid("没有替换内容，可输入空格")
                pairs[key] = row.substring(at + 1)
            }
            return SubtitleRules(source, enabled, pairs, null)
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.theme

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

/** App-private visual settings. Changing them never reopens the project or its preview. */
object Appearance {
    val presets = linkedMapOf(
        "lime" to 0xCBF53F, "sky" to 0x63BCFF, "violet" to 0xB39AFF,
        "rose" to 0xFF88AD, "amber" to 0xFFB94F, "mint" to 0x55DFB4,
    )
    val modes = listOf("dark", "light", "automatic")
    private const val FILE = "bkcut-appearance"
    private var systemDark by mutableStateOf(true)
    var mode by mutableStateOf("dark")
        private set
    var choice by mutableStateOf("lime")
        private set
    var custom by mutableIntStateOf(0x548AFF)
        private set
    val dark get() = mode == "dark" || (mode == "automatic" && systemDark)
    val accent by derivedStateOf { readable(presets[choice] ?: custom, dark) }

    fun initialize(context: Context) {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        mode = prefs.getString("mode", null)?.takeIf { it in modes } ?: "dark"
        choice = prefs.getString("accent", null)?.takeIf { it in presets || it == "custom" } ?: "lime"
        custom = prefs.getInt("custom", custom) and 0xFFFFFF
        systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    fun followSystem(value: Boolean) { systemDark = value }

    fun select(context: Context, theme: String = mode, color: String = choice, rgb: Int = custom) {
        require(theme in modes && (color in presets || color == "custom") && rgb in 0..0xFFFFFF)
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString("mode", theme).putString("accent", color).putInt("custom", rgb).apply()
        mode = theme
        choice = color
        custom = rgb
    }

    // Preserve the chosen hue, adjusting luminance when the accent is also text.
    private fun readable(rgb: Int, dark: Boolean): Color {
        val seed = Color(rgb or 0xFF000000.toInt())
        val target = if (dark) Color.White else Color.Black
        for (step in 0..32) {
            val tone = lerp(seed, target, step / 32f)
            if (if (dark) tone.luminance() >= 0.32f else tone.luminance() <= 0.13f) return tone
        }
        return target
    }
}

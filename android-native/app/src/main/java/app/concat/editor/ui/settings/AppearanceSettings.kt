// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.ui.Palette
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.Appearance

@Composable
internal fun AppearanceSettings() {
    val locale = LocalMobileLocale.current
    val context = LocalContext.current
    var editing by rememberSaveable { mutableStateOf(false) }
    var hex by rememberSaveable { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(locale.text("settings.theme"), color = Palette.muted, fontSize = 13.sp)
        Group {
            Column(Modifier.selectableGroup()) {
                Appearance.modes.forEachIndexed { i, mode ->
                    if (i > 0) Rule()
                    val selected = mode == Appearance.mode
                    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) {
                        Appearance.select(context, theme = mode)
                    }.heightIn(min = 52.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        val icon = when (mode) {
                            "dark" -> ConcatIcons.Moon
                            "light" -> ConcatIcons.Sun
                            else -> ConcatIcons.Settings
                        }
                        Icon(icon, null, Modifier.size(20.dp), tint = Palette.muted)
                        Text(locale.text(if (mode == "automatic") "bkcut.mobile.followSystem" else "settings.$mode"),
                            Modifier.weight(1f).padding(horizontal = 14.dp), color = Palette.text)
                        if (selected) Icon(ConcatIcons.Check, null, Modifier.size(20.dp), tint = Palette.accent)
                    }
                }
            }
        }
        Text(locale.text("settings.accent"), color = Palette.muted, fontSize = 13.sp)
        Group {
            Column(Modifier.selectableGroup().padding(8.dp)) {
                Appearance.presets.keys.chunked(3).forEach { line ->
                    Row(Modifier.fillMaxWidth()) {
                        line.forEach { key ->
                            val selected = key == Appearance.choice
                            Column(Modifier.weight(1f).selectable(selected, role = Role.RadioButton) {
                                Appearance.select(context, color = key)
                            }.padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.size(34.dp).background(Color(Appearance.presets.getValue(key) or 0xFF000000.toInt()), CircleShape),
                                    contentAlignment = Alignment.Center) {
                                    if (selected) Icon(ConcatIcons.Check, null, Modifier.size(21.dp), tint = Color.Black)
                                }
                                Spacer(Modifier.height(6.dp))
                                val label = when (key) {
                                    "lime" -> locale.text("settings.lime")
                                    "sky" -> locale.text("settings.sky")
                                    "violet" -> locale.text("settings.violet")
                                    "rose" -> locale.text("settings.rose")
                                    "amber" -> locale.text("settings.amber")
                                    "mint" -> locale.text("settings.mint")
                                    else -> key
                                }
                                Text(label, color = if (selected) Palette.accent else Palette.text, fontSize = 13.sp)
                            }
                        }
                    }
                }
            }
            Rule()
            Setting(ConcatIcons.Pipette, locale.text("common.custom"),
                if (Appearance.choice == "custom") "#%06X".format(Appearance.custom) else "",
                swatch = Appearance.choice == "custom") {
                hex = "%06X".format(Appearance.custom)
                editing = true
            }
        }
    }
    if (editing) {
        val rgb = hex.takeIf { it.length == 6 }?.toIntOrNull(16)
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(locale.text("common.color")) },
            text = {
                OutlinedTextField(hex, { value ->
                    val next = value.trim().removePrefix("#")
                    if (next.length <= 6 && next.all { it in "0123456789abcdefABCDEF" }) hex = next.uppercase()
                }, singleLine = true, textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                    label = { Text("#RRGGBB") }, trailingIcon = {
                        if (rgb != null) Box(Modifier.size(24.dp).background(Color(rgb or 0xFF000000.toInt()), CircleShape))
                    })
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text(locale.text("common.cancel")) } },
            confirmButton = {
                TextButton(enabled = rgb != null, onClick = {
                    if (rgb != null) Appearance.select(context, color = "custom", rgb = rgb)
                    editing = false
                }) { Text(locale.text("common.apply")) }
            },
        )
    }
}

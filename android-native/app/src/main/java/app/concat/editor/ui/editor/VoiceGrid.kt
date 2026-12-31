// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.concat.editor.R
import app.concat.editor.api.VoiceItem
import app.concat.editor.models.VoiceCatalog
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.icons.ConcatIcons

/** Portraits follow speaker ids, even when the visible list is filtered. */
@Composable
internal fun VoiceGrid(voices: List<VoiceItem>, ui: SpeechUi, zh: Boolean, onSave: (Int) -> Unit, onClick: (Int) -> Unit) {
    val original = ImageBitmap.imageResource(R.drawable.tts_portraits)
    val women = ImageBitmap.imageResource(R.drawable.tts_women)
    val men = ImageBitmap.imageResource(R.drawable.tts_men)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = (maxWidth.value / 86).toInt().coerceIn(3, 6)
        Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (row in voices.chunked(columns)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (voice in row) {
                        val profile = VoiceCatalog.byId.getValue(voice.id)
                        val portrait = profile.portrait
                        val atlas = when { portrait < 16 -> original; portrait < 41 -> women; else -> men }
                        val index = when { portrait < 16 -> portrait; portrait < 41 -> portrait - 16; else -> portrait - 41 }
                        val cells = if (portrait < 16) 4 else 5
                        val saved = voice.id in ui.saved
                        val picked = ui.voice == voice.id
                        val playing = picked && ui.previewing && !ui.running
                        val shape = RoundedCornerShape(14.dp)
                        val name = voice.name
                        val action = if (playing) (if (zh) "停止试听" else "Stop")
                            else (if (zh) "选择并试听" else "Select and play sample")
                        Column(Modifier.weight(1f).semantics { selected = picked }
                            .clickable(enabled = !ui.running, role = Role.Button, onClickLabel = action) { onClick(voice.id) },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(shape)
                                .then(if (picked) Modifier.border(2.dp, Palette.accent, shape) else Modifier)) {
                                Canvas(Modifier.fillMaxSize()) {
                                    val w = atlas.width.toFloat() / cells
                                    val h = atlas.height.toFloat() / cells
                                    drawImage(atlas,
                                        srcOffset = IntOffset(((index % cells) * w).toInt() + 3, ((index / cells) * h).toInt() + 3),
                                        srcSize = IntSize(w.toInt() - 6, h.toInt() - 6),
                                        dstSize = IntSize(size.width.toInt(), size.height.toInt()))
                                }
                                // Compose expands small tap targets. Keep the expanded star away from the face.
                                Box(Modifier.align(Alignment.TopEnd).size(28.dp)
                                    .semantics {
                                        contentDescription = (if (saved) (if (zh) "取消收藏 " else "Unsave ")
                                            else (if (zh) "收藏 " else "Save ")) + name
                                    }.clickable(role = Role.Button) { onSave(voice.id) }, contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(23.dp).background(Color.Black.copy(alpha = .48f), CircleShape),
                                        contentAlignment = Alignment.Center) {
                                        Text(if (saved) "★" else "☆", color = if (saved) Palette.accent else Color.White,
                                            fontSize = 15.sp, lineHeight = 17.sp)
                                    }
                                }
                                Box(Modifier.align(Alignment.BottomEnd).padding(6.dp).size(23.dp)
                                    .background(if (picked) Palette.accent else Color.Black.copy(alpha = 0.58f), CircleShape),
                                    contentAlignment = Alignment.Center) {
                                    ConcatIcon(if (playing) ConcatIcons.Pause else ConcatIcons.Play,
                                        tint = if (picked) Color.Black else Color.White, size = 13.dp)
                                }
                            }
                            Text(name, color = if (picked) Palette.accent else Palette.text, fontSize = 13.sp,
                                fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (zh) (profile.scene ?: profile.category).zh + " · " + profile.secondary.zh else (profile.scene ?: profile.category).en,
                                color = Palette.muted, fontSize = 10.sp, lineHeight = 12.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

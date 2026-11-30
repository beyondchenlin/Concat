// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.concat.editor.ui.theme.ConcatColors
import kotlin.math.roundToInt

/** The old phone launcher: one entry, physical left by default, movable
 * within the safe viewport. Drag and tap are distinct gestures. */
@Composable
internal fun AssistantLauncher(
    viewportWidth: Dp,
    viewportHeight: Dp,
    defaultY: Dp,
    xFraction: Float,
    yFraction: Float,
    label: String,
    enabled: Boolean,
    onPosition: (Float, Float) -> Unit,
    onOpen: () -> Unit,
) {
    val size = minOf(52.dp, viewportWidth, viewportHeight)
    if (size < 24.dp) return
    val density = LocalDensity.current
    val maxX = with(density) { (viewportWidth - size).toPx() }.coerceAtLeast(0f)
    val maxY = with(density) { (viewportHeight - size).toPx() }.coerceAtLeast(0f)
    val x = AssistantOverlayGeometry.position(xFraction, maxX, with(density) { 12.dp.toPx() })
    val y = AssistantOverlayGeometry.position(yFraction, maxY, with(density) { (defaultY - size / 2f).toPx() })
    val currentX by rememberUpdatedState(x)
    val currentY by rememberUpdatedState(y)
    val currentXF by rememberUpdatedState(xFraction)
    val currentYF by rememberUpdatedState(yFraction)
    val move by rememberUpdatedState(onPosition)
    val open by rememberUpdatedState(onOpen)
    Box(
        Modifier.absoluteOffset { IntOffset(x.roundToInt(), y.roundToInt()) }
            .size(size).clip(CircleShape).background(ConcatColors.raised)
            .border(1.dp, ConcatColors.accent, CircleShape)
            .testTag("bkcut.assistant.launcher")
            .semantics { contentDescription = label }
            .alpha(if (enabled) 1f else 0.5f)
            .pointerInput(maxX, maxY, enabled) {
                if (!enabled) return@pointerInput
                var dragX = 0f
                var dragY = 0f
                detectDragGestures(onDragStart = {
                    dragX = currentX
                    dragY = currentY
                }) { change, amount ->
                    change.consume()
                    dragX = AssistantOverlayGeometry.clamp(dragX + amount.x, maxX)
                    dragY = AssistantOverlayGeometry.clamp(dragY + amount.y, maxY)
                    move(AssistantOverlayGeometry.fraction(dragX, maxX, currentXF),
                        AssistantOverlayGeometry.fraction(dragY, maxY, currentYF))
                }
            }
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label) { open() },
        contentAlignment = Alignment.Center,
    ) {
        Text("AI", color = ConcatColors.accent, fontWeight = FontWeight.Bold, fontSize = 16.sp)
    }
}

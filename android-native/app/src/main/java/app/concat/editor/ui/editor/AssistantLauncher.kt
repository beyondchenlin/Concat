// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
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
            .size(size) // Keep the full drag and tap target around the smaller badge.
            .testTag("bkcut.assistant.launcher")
            .semantics {
                contentDescription = label
                role = Role.Button
                if (!enabled) disabled()
                onClick(label = label) { if (enabled) { open(); true } else false }
            }
            .alpha(if (enabled) 1f else 0.5f)
            .onKeyEvent { event ->
                if (enabled && (event.key == Key.Enter || event.key == Key.Spacebar)) {
                    if (event.type == KeyEventType.KeyUp) open()
                    true
                } else false
            }
            .focusable(enabled)
            .pointerInput(maxX, maxY, enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (down.isConsumed) return@awaitEachGesture
                    down.consume()
                    val gesture = AssistantLauncherGesture(viewConfiguration.touchSlop)
                    val originX = currentX
                    val originY = currentY
                    val oldXF = currentXF
                    val oldYF = currentYF
                    // Absolute pointer coordinates are not stable as this
                    // composable moves. Accumulate each physical delta instead.
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (event.changes.any { it.id != down.id && it.pressed } || change.isConsumed) {
                            gesture.cancel()
                            break
                        }
                        val delta = change.position - change.previousPosition
                        val dragging = gesture.move(delta.x, delta.y)
                        change.consume()
                        if (dragging) {
                            move(AssistantOverlayGeometry.fraction(originX + gesture.x(), maxX, oldXF),
                                AssistantOverlayGeometry.fraction(originY + gesture.y(), maxY, oldYF))
                        }
                        if (!change.pressed) {
                            val inside = change.position.x >= 0f && change.position.y >= 0f &&
                                change.position.x <= this@pointerInput.size.width && change.position.y <= this@pointerInput.size.height
                            if (gesture.release(inside)) open()
                            break
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(minOf(size, 42.dp)).clip(CircleShape).background(ConcatColors.raised)
                .border(1.dp, ConcatColors.accent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text("AI", color = ConcatColors.accent, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        }
    }
}

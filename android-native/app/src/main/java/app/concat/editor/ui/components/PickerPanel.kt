// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.components

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

internal fun pickerHeight(available: Float, level: Int): Float {
    val fraction = when (level) { 0 -> .50f; 2 -> .92f; else -> .75f }
    return (available * fraction).coerceAtLeast(370f).coerceAtMost(available)
}

/** The caller supplies an inset-aware editor surface and a dismiss scrim. */
@Composable
internal fun PickerPanel(
    title: String, onClose: () -> Unit,
    actions: @Composable () -> Unit,
    content: @Composable ColumnScope.(compact: Boolean) -> Unit,
) {
    var level by rememberSaveable { mutableIntStateOf(1) }
    var distance by remember { mutableFloatStateOf(0f) }
    val threshold = with(LocalDensity.current) { 22.dp.toPx() }
    BoxWithConstraints(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) {
        val panelHeight by animateDpAsState(pickerHeight(maxHeight.value, level).dp, label = "pickerHeight")
        val side = maxWidth > maxHeight && maxWidth > 600.dp
        val compact = panelHeight < 400.dp
        val handle = Modifier.fillMaxWidth().height(if (compact) 12.dp else 24.dp)
            .draggable(rememberDraggableState { distance += it }, Orientation.Vertical,
                onDragStarted = { distance = 0f },
                onDragStopped = { velocity ->
                    level = when {
                        distance < -threshold || velocity < -800 -> (level + 1).coerceAtMost(2)
                        distance > threshold || velocity > 800 -> (level - 1).coerceAtLeast(0)
                        else -> level
                    }
                })
            .clickable(onClickLabel = if (app.concat.editor.settings.LocalMobileLocale.current.code.startsWith("zh")) "切换面板高度" else "Change panel height") { level = (level + 1) % 3 }
        ToolPanel(title, onClose, modifier = Modifier.align(Alignment.BottomEnd)
            .fillMaxWidth(if (side) .63f else 1f).height(panelHeight),
            scroll = false, handle = handle, actions = actions) { content(compact) }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.concat.editor.ui.components.AccentButton
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.GhostButton
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing

/** Off-main-thread bounded image loader shared across all Material Library screens. */
@Composable
internal fun rememberBoundedImageBitmap(path: String?, maxDim: Int = 480): ImageBitmap? {
    val bmp by produceState<ImageBitmap?>(initialValue = null, key1 = path, key2 = maxDim) {
        value = if (path.isNullOrBlank()) null
        else withContext(Dispatchers.IO) { decodeBoundedImageBitmap(path, maxDim) }
    }
    return bmp
}

/**
 * Unified bottom ActionSheet matching material-library-android 0.9.26 layout & ergonomics
 * (compact screen scroll, large-font wrapping, consistent header/divider/footer) styled in BK CUT's theme.
 */
@Composable
internal fun MaterialActionSheet(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    scrollable: Boolean = true,
    footer: (@Composable () -> Unit)? = null,
    thumbnail: androidx.compose.ui.graphics.ImageBitmap? = null,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val maxSheetHeight = (LocalConfiguration.current.screenHeightDp * 0.84f).dp.coerceAtMost(660.dp)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true),
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect {
            dialogWindow?.apply {
                setGravity(Gravity.BOTTOM)
                setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
                setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
                setDimAmount(0.56f)
            }
        }
        Box(
            Modifier.fillMaxWidth(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .clip(RoundedCornerShape(topStart = Radii.xl, topEnd = Radii.xl))
                    .background(ConcatColors.launchPanel)
                    .border(1.dp, ConcatColors.line, RoundedCornerShape(topStart = Radii.xl, topEnd = Radii.xl))
                    .imePadding()
                    .padding(top = 8.dp, bottom = Spacing.md),
            ) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(Modifier.width(36.dp).height(4.dp).clip(CircleShape).background(ConcatColors.lineStrong))
                }
                Spacer(Modifier.height(Spacing.xs))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = Spacing.lg, end = Spacing.sm, top = 4.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (thumbnail != null) {
                        androidx.compose.foundation.Image(thumbnail, contentDescription = null,
                            modifier = Modifier.size(50.dp).clip(RoundedCornerShape(10.dp)),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            style = ConcatType.title,
                            color = ConcatColors.fg,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                subtitle,
                                style = ConcatType.caption,
                                color = ConcatColors.fgMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    headerAction?.invoke()
                    IconAction(ConcatIcons.Close, "关闭", onClick = onDismiss, size = 20.dp, box = 40.dp)
                }

                val bodyMod = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg)
                Column(if (scrollable) bodyMod.verticalScroll(rememberScrollState()) else bodyMod) {
                    content()
                }

                if (footer != null) {
                    Spacer(Modifier.height(Spacing.sm))
                    Box(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg)) {
                        footer()
                    }
                }
            }
        }
    }
}

internal data class SheetShortcut(
    val icon: ImageVector,
    val label: String,
    val active: Boolean = false,
    val accentBg: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
internal fun SheetShortcutRow(items: List<SheetShortcut>) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (item in items) {
            val bg = when {
                item.accentBg -> ConcatColors.accent
                item.active -> ConcatColors.accentSoft
                else -> ConcatColors.launchRaised
            }
            val fg = when {
                item.accentBg -> ConcatColors.onAccent
                item.active -> ConcatColors.accent
                else -> ConcatColors.fg
            }
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(Radii.md))
                    .background(bg)
                    .border(
                        width = if (item.active && !item.accentBg) 1.dp else 0.dp,
                        color = if (item.active && !item.accentBg) ConcatColors.accent else Color.Transparent,
                        shape = RoundedCornerShape(Radii.md),
                    )
                    .clickable(onClick = item.onClick)
                    .padding(horizontal = 4.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                ConcatIcon(item.icon, tint = fg, size = 20.dp)
                Text(
                    item.label,
                    style = ConcatType.caption.copy(fontWeight = if (item.accentBg) FontWeight.SemiBold else FontWeight.Medium),
                    color = fg,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SheetOptionRow(
    label: String,
    icon: ImageVector? = null,
    detail: String? = null,
    danger: Boolean = false,
    accent: Boolean = false,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    onClick: (() -> Unit)?,
) {
    val tint = when {
        !enabled -> ConcatColors.fgDim
        danger -> ConcatColors.danger
        accent -> ConcatColors.accent
        else -> ConcatColors.fg
    }
    val clickMod = when {
        !enabled || onClick == null -> Modifier
        onLongClick != null -> Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
        else -> Modifier.clickable(onClick = onClick)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 46.dp)
            .clip(RoundedCornerShape(Radii.md))
            .then(clickMod)
            .alpha(if (enabled) 1f else 0.45f)
            .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            ConcatIcon(icon, tint = tint, size = 19.dp)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(label, style = ConcatType.body.copy(fontSize = 15.sp), color = tint)
            if (!detail.isNullOrBlank()) {
                Text(detail, style = ConcatType.caption, color = ConcatColors.fgDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun SheetDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 6.dp),
        thickness = 0.5.dp,
        color = ConcatColors.line,
    )
}

@Composable
internal fun SheetNote(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = ConcatType.body.copy(lineHeight = 20.sp),
        color = ConcatColors.fgMuted,
        modifier = modifier.fillMaxWidth().padding(vertical = 6.dp),
    )
}

@Composable
internal fun SheetConfirmFooter(
    cancelLabel: String = "取消",
    confirmLabel: String,
    confirmEnabled: Boolean = true,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        GhostButton(cancelLabel, onClick = onCancel, modifier = Modifier.weight(1f), height = 42.dp)
        AccentButton(confirmLabel, onClick = onConfirm, enabled = confirmEnabled, modifier = Modifier.weight(1.3f), height = 42.dp)
    }
}

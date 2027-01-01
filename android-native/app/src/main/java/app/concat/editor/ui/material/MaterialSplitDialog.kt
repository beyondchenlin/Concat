// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.material

import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.components.IconAction
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatType

internal fun splitDialogWidthDp(available: Int) = (available - 40).coerceIn(0, 320)

// A separate centered window keeps the choice independent of the player rail,
// the bottom sheet's window gravity, and the sheet's scroll position.
@Composable
internal fun MaterialSplitDialog(onDismiss: () -> Unit, onChoose: (VideoAction) -> Unit) {
    val width = splitDialogWidthDp(LocalConfiguration.current.screenWidthDp).dp
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // A floating Android window otherwise centers between the status and
        // navigation bars, whose different heights shift it down the screen.
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        if (android.os.Build.VERSION.SDK_INT >= 30 && window != null) {
            SideEffect {
                val params = window.attributes
                val allowCutout = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                if (params.fitInsetsTypes != 0 || params.layoutInDisplayCutoutMode != allowCutout) {
                    params.setFitInsetsTypes(0)
                    params.layoutInDisplayCutoutMode = allowCutout
                    window.attributes = params
                }
            }
        }
        val shape = RoundedCornerShape(20.dp)
        Column(
            Modifier.width(width).clip(shape).background(ConcatColors.launchPanel)
                .border(1.dp, ConcatColors.lineStrong, shape).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("选择分割方式", Modifier.weight(1f), color = ConcatColors.fg, style = ConcatType.title)
                IconAction(ConcatIcons.Close, "关闭", onClick = onDismiss, size = 18.dp, box = 44.dp)
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (action in listOf(VideoAction.SPLIT_ADVANCED, VideoAction.SPLIT_QUICK)) {
                    val tile = RoundedCornerShape(13.dp)
                    Column(
                        Modifier.weight(1f).fillMaxHeight().clip(tile).background(ConcatColors.launchField)
                            .border(1.dp, ConcatColors.line, tile)
                            .clickable(role = Role.Button) { onChoose(action) }
                            .padding(horizontal = 6.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                    ) {
                        ConcatIcon(if (action == VideoAction.SPLIT_ADVANCED) ConcatIcons.Sparkle else ConcatIcons.Split,
                            size = 25.dp, tint = ConcatColors.accent)
                        Text(action.title, style = ConcatType.body, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                            color = ConcatColors.fg, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.startup

import androidx.activity.compose.ReportDrawnAfter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first

/**
 * Keep first display and usable home separate. Register on the ordinary home
 * before its real project list (including an empty list) finishes loading.
 * A failed load never qualifies as a successful fully loaded home.
 */
@Composable
internal fun ReportHomeReady(ready: Boolean) {
    // Hold one reporter across recompositions. A separate LaunchedEffect can
    // run after the framework has already announced that the home is drawn.
    val latestReady = rememberUpdatedState(ready)
    ReportDrawnAfter {
        snapshotFlow { latestReady.value }.first { it }
        StartupTrace.mark(StartupTrace.Event.HOME_LOADED)
    }
}

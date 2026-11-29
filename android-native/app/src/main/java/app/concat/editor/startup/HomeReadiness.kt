// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.startup

import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

/**
 * Keep first display and usable home separate. Register on the ordinary home
 * before its real project list (including an empty list) finishes loading.
 * A failed load never qualifies as a successful fully loaded home.
 */
@Composable
internal fun ReportHomeReady(ready: Boolean) {
    ReportDrawnWhen { ready }
    LaunchedEffect(ready) {
        if (ready) StartupTrace.mark(StartupTrace.Event.HOME_LOADED)
    }
}

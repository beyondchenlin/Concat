// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.settings

import android.text.TextUtils
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import java.util.Locale

/** Text and navigation direction follow the app language without changing the phone locale. */
@Composable
fun ProvideMobileLocale(locale: MobileLocale, content: @Composable () -> Unit) {
    val direction = remember(locale.code) {
        if (TextUtils.getLayoutDirectionFromLocale(Locale.forLanguageTag(locale.code)) == View.LAYOUT_DIRECTION_RTL) {
            LayoutDirection.Rtl
        } else {
            LayoutDirection.Ltr
        }
    }
    CompositionLocalProvider(
        LocalMobileLocale provides locale,
        LocalLayoutDirection provides direction,
        content = content,
    )
}

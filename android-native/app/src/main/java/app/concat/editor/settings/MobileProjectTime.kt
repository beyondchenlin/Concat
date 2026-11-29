// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.settings

import android.icu.text.RelativeDateTimeFormatter
import android.icu.text.RelativeDateTimeFormatter.AbsoluteUnit
import android.icu.text.RelativeDateTimeFormatter.Direction
import android.icu.text.RelativeDateTimeFormatter.RelativeUnit
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

private val relativeTimeFormatters = ConcurrentHashMap<String, RelativeDateTimeFormatter>()

/** Render recency in the explicitly selected app language, without changing the phone locale. */
fun MobileLocale.openedTimeText(openedAt: Long, nowMillis: Long = System.currentTimeMillis()): String {
    if (openedAt <= 0L) return ""
    // Native projects store seconds; the in-memory engine uses milliseconds.
    val millis = if (openedAt < 100_000_000_000L) openedAt * 1000L else openedAt
    val delta = millis.toDouble() - nowMillis.toDouble()
    val distance = abs(delta)
    val locale = Locale.forLanguageTag(code)
    val formatter = relativeTimeFormatters.getOrPut(code) {
        RelativeDateTimeFormatter.getInstance(locale)
    }
    if (distance < 60_000.0) return formatter.format(Direction.PLAIN, AbsoluteUnit.NOW)
    val (unit, scale) = when {
        distance < 3_600_000.0 -> RelativeUnit.MINUTES to 60_000.0
        distance < 86_400_000.0 -> RelativeUnit.HOURS to 3_600_000.0
        distance < 604_800_000.0 -> RelativeUnit.DAYS to 86_400_000.0
        else -> return DateFormat.getDateInstance(DateFormat.MEDIUM, locale).format(Date(millis))
    }
    val direction = if (delta < 0.0) Direction.LAST else Direction.NEXT
    // The quantity/direction overload is available before the app's minimum Android API.
    return formatter.format((distance / scale).toLong().toDouble(), direction, unit)
}

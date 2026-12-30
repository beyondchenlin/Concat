// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.editor

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.concat.editor.models.SpeechDevice
import app.concat.editor.models.SpeechExecution
import app.concat.editor.ui.Palette
import kotlinx.coroutines.delay

/** Monotonic, from the user's tap until the audio is ready. Preloading before
 * that tap and subsequent playback or timeline insertion are excluded. */
data class SpeechTiming(
    val started: Long,
    val execution: SpeechExecution? = null,
    val fallback: Boolean = false,
    val ended: Long? = null,
) {
    fun elapsed(now: Long) = ((ended ?: now) - started).coerceAtLeast(0L)

    fun label(zh: Boolean): String = when (execution?.device) {
        SpeechDevice.GPU -> "GPU · Vulkan"
        SpeechDevice.CPU -> if (fallback) "GPU → CPU" else "CPU"
        SpeechDevice.CACHE -> if (zh) "复用缓存" else "Cached"
        SpeechDevice.SYSTEM -> if (zh) "系统语音" else "System voice"
        null -> if (zh) "准备中" else "Preparing"
    }
}

internal fun speechDuration(ms: Long, zh: Boolean, finished: Boolean): String {
    if (finished && ms < 1000) return if (zh) "$ms 毫秒" else "$ms ms"
    val seconds = "${ms / 1000}.${ms / 100 % 10}"
    return if (zh) "$seconds 秒" else "$seconds s"
}

// Only this small text updates. Do not send timer ticks through the editor state
// or rely on inference callbacks, which can be silent for an entire sentence.
@Composable
private fun SpeechClock(timing: SpeechTiming, zh: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val elapsed by produceState(timing.elapsed(SystemClock.elapsedRealtime()), lifecycle, timing.started, timing.ended) {
        val end = timing.ended
        if (end != null) {
            value = timing.elapsed(end)
        } else {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    value = timing.elapsed(SystemClock.elapsedRealtime())
                    delay(100)
                }
            }
        }
    }
    val finished = timing.ended != null
    val prefix = if (!zh) "" else if (finished) "耗时 " else "已用 "
    Text(prefix + speechDuration(elapsed, zh, finished), color = Palette.text,
        fontWeight = FontWeight.Medium, fontSize = 13.sp, maxLines = 1)
}

@Composable
internal fun SpeechMeter(timing: SpeechTiming, zh: Boolean, modifier: Modifier = Modifier, compact: Boolean = false) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val color = if (timing.fallback) app.concat.editor.ui.theme.ConcatColors.warn else Palette.accent
        Text(timing.label(zh), color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.background(color.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp))
        if (!compact) {
            val hint = if (timing.execution?.fromPreload == true) {
                if (zh) "已用预加载模型" else "Preloaded"
            } else ""
            Text(hint, color = Palette.muted, modifier = Modifier.weight(1f), fontSize = 12.sp, maxLines = 1)
        }
        SpeechClock(timing, zh)
    }
}

/** Keep a running job visible if the panel is dismissed. Briefly retain the
 * final reading for fast cache hits and when placement closes the panel. */
@Composable
internal fun SpeechOverlay(speech: SpeechViewModel, zh: Boolean, modifier: Modifier) {
    val ui by speech.ui.collectAsStateWithLifecycle()
    val timing = ui.timing ?: return
    if (ui.previewing) return
    if (!ui.running) {
        val end = timing.ended ?: return
        val visible by produceState(true, end) {
            delay((end + 4000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            value = false
        }
        if (!visible) return
    }
    SpeechMeter(timing, zh, modifier.background(Palette.raised, RoundedCornerShape(12.dp))
        .padding(horizontal = 12.dp, vertical = 7.dp), compact = true)
}

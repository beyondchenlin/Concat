// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.models

import android.util.Log
import androidx.compose.runtime.Composable
import app.concat.editor.R
import androidx.compose.ui.res.stringResource
import app.concat.editor.api.ConcatApi
import app.concat.editor.api.ModelInfo
import app.concat.editor.api.ModelsInfo
import app.concat.editor.api.errorMessage
import app.concat.editor.engine.PhoneVoiceAccess
import app.concat.editor.engine.PhoneVoiceLifecycle
import app.concat.editor.settings.MobileLocale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

/** How far one model's download is. */
data class ModelDownload(val received: Long, val total: Long, val unpacking: Boolean, val compacting: Boolean = false) {
    val fraction: Float get() = if (total > 0) (received.toFloat() / total).coerceIn(0f, 1f) else 0f
    fun pauseLabel(zh: Boolean): String {
        val label = if (compacting) {
            if (zh) "取消精简" else "Cancel optimization"
        } else if (zh) "暂停下载" else "Pause"
        return "$label ${(fraction * 100).toInt()}%"
    }
}

data class ModelsState(
    val info: ModelsInfo = ModelsInfo.EMPTY,
    val loaded: Boolean = false,
    /** Running downloads, by model id. */
    val downloads: Map<String, ModelDownload> = emptyMap(),
    val error: String? = null,
    val phoneVoice: PhoneVoiceLifecycle.Phase = PhoneVoiceLifecycle.Phase.NOT_REQUESTED,
)

/**
 * The speech models as every screen sees them: `models.list`, and the
 * downloads running, from `models.progress` / `models.done` /
 * `models.failed`. Lives in the application, so a download started on the
 * captions sheet carries on when it closes and shows in Settings.
 */
class ModelStore(private val api: ConcatApi, private val scope: CoroutineScope, private val local: LocalSpeech) {
    private val localJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val phoneVoice = api.engine as? PhoneVoiceAccess
    private val refreshGeneration = AtomicLong()
    private val _state = MutableStateFlow(ModelsState())
    val state: StateFlow<ModelsState> = _state

    init {
        scope.launch { api.rawEvents.collect(::handle) }
        phoneVoice?.let { phone ->
            scope.launch {
                phone.phoneVoiceState.collect { phase ->
                    _state.update { it.copy(phoneVoice = phase) }
                    // A sheet already on screen must see the newly ready voice.
                    // This refresh never starts/retries initialization recursively.
                    if (phase == PhoneVoiceLifecycle.Phase.READY) refreshModels()
                }
            }
        }
    }

    private fun handle(event: JSONObject) {
        val id = event.optString("id")
        when (event.optString("event")) {
            "models.progress" -> _state.update {
                it.copy(downloads = it.downloads + (id to ModelDownload(event.optLong("received"), event.optLong("total"), event.optBoolean("unpacking"))))
            }
            "models.done" -> {
                _state.update { it.copy(downloads = it.downloads - id) }
                refreshModels()
            }
            "models.failed" -> _state.update { it.copy(downloads = it.downloads - id, error = event.errorMessage(api.locale)) }
        }
    }

    fun refresh() {
        phoneVoice?.preparePhoneVoice()
        refreshModels()
    }

    /** Refresh installed models without binding Android TextToSpeech on the main looper. */
    internal fun refreshModels() {
        val generation = refreshGeneration.incrementAndGet()
        scope.launch {
            try {
                val info = local.append(api.models(), api.locale.code.startsWith("zh"))
                _state.update {
                    if (refreshGeneration.get() == generation) it.copy(info = info, loaded = true) else it
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "models.list failed", error)
                _state.update {
                    if (refreshGeneration.get() == generation) it.copy(loaded = true, error = error.message) else it
                }
            }
        }
    }

    /** "transcriber" for a captions model, "speech" for a reading one. */
    fun kindOf(model: ModelInfo): String = if (_state.value.info.transcribers.any { it.id == model.id }) "transcriber" else "speech"

    fun download(model: ModelInfo) {
        if (model.id in _state.value.downloads) return
        SpeechModel.find(model.id)?.let { speech ->
            if (model.downloaded) return
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    local.download(speech, api.locale.code.startsWith("zh")) { progress ->
                        _state.update { it.copy(downloads = it.downloads + (model.id to progress)) }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    ensureActive()
                    _state.update { it.copy(error = error.message ?: model.label) }
                } finally {
                    refreshModels()
                }
            }
            if (localJobs.putIfAbsent(model.id, job) != null) { job.cancel(); return }
            _state.update { it.copy(error = null, downloads = it.downloads + (model.id to ModelDownload(0, model.sizeBytes, false))) }
            job.invokeOnCompletion {
                _state.update { it.copy(downloads = it.downloads - model.id) }
                localJobs.remove(model.id, job)
            }
            job.start()
            return
        }
        _state.update { it.copy(downloads = it.downloads + (model.id to ModelDownload(0, model.sizeBytes, false))) }
        scope.launch {
            try {
                api.modelsDownload(kindOf(model), model.id)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(downloads = it.downloads - model.id, error = error.message) }
            }
        }
    }

    fun pause(id: String) { localJobs[id]?.cancel() }

    fun delete(model: ModelInfo) {
        if (model.id in localJobs.keys) return
        scope.launch {
            try {
                val speech = SpeechModel.find(model.id)
                if (speech != null) local.delete(speech) else api.modelsDelete(kindOf(model), model.id)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(error = error.message) }
            }
            refreshModels()
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    private companion object {
        const val TAG = "concat-models"
    }
}

/** "142 MB". */
fun sizeLabel(bytes: Long, locale: MobileLocale): String = when {
    bytes <= 0 -> locale.text("bkcut.mobile.builtIn")
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
    else -> "${(bytes / 1_000_000).coerceAtLeast(1)} MB"
}


@Composable
fun sizeLabel(bytes: Long): String = when {
    bytes <= 0 -> stringResource(R.string.phoneModels_builtIn)
    bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
    else -> "${(bytes / 1_000_000).coerceAtLeast(1)} MB"
}

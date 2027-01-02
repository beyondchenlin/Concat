// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import android.media.MediaPlayer
import android.os.SystemClock
import app.concat.editor.models.SpeechDevice
import app.concat.editor.models.SpeechExecution
import app.concat.editor.models.SpeechPreviewPlayer
import java.io.File
import app.concat.editor.models.SpeechModel
import app.concat.editor.models.QwenSampling
import app.concat.editor.models.QwenRoles
import app.concat.editor.models.SpeechTuning as VoiceTuning
import app.concat.editor.models.NeuPreview
import app.concat.editor.models.speechPreviewText
import app.concat.editor.models.hasSpeechContent
import app.concat.editor.api.ModelsInfo
import androidx.compose.material3.TextButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import app.concat.editor.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.horizontalScroll
import app.concat.editor.models.VoiceCatalog
import app.concat.editor.models.VoiceCategory
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.icons.ConcatIcons
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.api.JobTracker
import app.concat.editor.api.errorMessage
import app.concat.editor.api.wasCancelled
import app.concat.editor.concat
import app.concat.editor.settings.speechStageText
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

data class SpeechUi(
    val text: String = "",
    val model: String? = null,
    val automatic: Boolean = true,
    val gpuAvailable: Boolean? = null,
    val gpuEnabled: Boolean = false,
    val sampling: QwenSampling = QwenSampling.DEFAULT,
    val tuning: VoiceTuning = VoiceTuning(),
    val gpuFallback: Boolean = false,
    val preloaded: Boolean = false,
    val canCompact: Boolean = false,
    val pitch: Float = 0f,
    val previewing: Boolean = false,
    val samplePlaying: Boolean = false,
    val neuPreview: NeuPreview? = null,
    val saved: Set<Int> = emptySet(),
    val voice: Int? = null,
    val speed: Float = 1f,
    val running: Boolean = false,
    val placing: Boolean = false,
    val stage: String = "",
    val fraction: Float = 0f,
    val timing: SpeechTiming? = null,
    val error: String? = null,
)

/**
 * Text read aloud: `speech.speak` as a job, then the file it wrote
 * imported and placed at the playhead as it was when Speak was pressed.
 */
class SpeechViewModel(application: Application, private val path: String) : AndroidViewModel(application) {
    private val api = application.concat.api
    private val local = application.concat.localSpeech
    private val prefs = application.getSharedPreferences("speech", 0)
    private val _ui = MutableStateFlow(SpeechUi(model = prefs.getString("model", null), automatic = !prefs.contains("model"),
        saved = prefs.getStringSet("favorites", null).orEmpty().mapNotNull { it.toIntOrNull() }
            .flatMapTo(mutableSetOf(), VoiceCatalog::roleIds)))
    // A temporary fallback on an engine without this role must not become a user choice.
    private var preferredVoice = prefs.getInt("voice.preferred", -1).takeIf { it >= 0 }
    private var synthesis: Job? = null
    private var player: MediaPlayer? = null
    private var previewFile: File? = null
    val ui: StateFlow<SpeechUi> = _ui
    private var tracker: JobTracker? = null
    private var editor: EditorViewModel? = null
    private var at = 0.0
    private var finished: (() -> Unit)? = null

    init {
        viewModelScope.launch { api.rawEvents.collect { tracker?.offer(it) } }
    }

    private fun handle(event: JSONObject) {
        if (tracker?.job != event.optString("job")) return
        when (event.optString("event")) {
            "speech.progress" -> _ui.update { it.copy(stage = event.optString("stage"), fraction = event.optDouble("fraction", 0.0).toFloat()) }
            "speech.done" -> {
                tracker = null
                place(event.optString("file"))
            }
            "speech.failed" -> {
                tracker = null
                finished = null
                _ui.update { it.copy(running = false, timing = null, error = if (event.wasCancelled()) null else event.errorMessage(getApplication<Application>().getString(R.string.phoneJobs_didNotWork))) }
            }
        }
    }

    private var freeDraft: String? = null
    private var textClipId: String? = null
    private var textTimeline: String? = null

    internal fun prepareText(clip: app.concat.editor.api.Clip?, timeline: String?) {
        textTimeline = timeline
        textClipId = clip?.id
        if (clip == null) {
            freeDraft?.let(::setText)
            freeDraft = null
        } else {
            if (freeDraft == null) freeDraft = ui.value.text
            setText(clip.text?.optString("content", clip.name) ?: clip.name)
        }
    }

    internal fun speechPosition(state: EditorUi): Double? {
        val id = textClipId ?: return state.position
        if (state.view?.timelineId != textTimeline) return null
        return state.view?.clip(id)?.takeIf { it.kind == app.concat.editor.api.ClipKind.Text }?.start
    }

    @Volatile private var lastSpeechEdit = 0L

    fun setText(text: String) {
        if (text != ui.value.text) {
            stopAudition()
            if (text.isNotBlank()) lastSpeechEdit = SystemClock.elapsedRealtime()
        }
        _ui.update { it.copy(text = text, error = null) }
    }

    private fun readable(text: String): Boolean {
        if (hasSpeechContent(text)) return true
        val zh = api.locale.code.startsWith("zh")
        _ui.update { it.copy(error = if (zh) "请输入可朗读的文字" else "Enter text that can be read aloud.") }
        return false
    }

    @Volatile private var preparation: Any? = null

    suspend fun prepareQwen(model: SpeechModel, downloaded: Boolean, preferGpu: Boolean) {
        val owner = Any()
        preparation = owner
        _ui.update { it.copy(preloaded = false) }
        try {
            val available = local.gpuAvailable()
            if (preparation !== owner || ui.value.model != model.id) return
            _ui.update { it.copy(gpuAvailable = available) }
            if (!downloaded) return
            // Start immediately for an existing script. Keep this job across edits
            // so typing never restarts file reads or a running native session.
            local.preload(model, preferGpu && available, debounceMs = if (ui.value.text.isBlank()) 150 else 0,
                lastEdit = { lastSpeechEdit },
                onIdle = { if (preparation === owner) _ui.update { it.copy(preloaded = false) } }) {
                if (preparation === owner) _ui.update { it.copy(preloaded = it.model == model.id) }
            }
        } finally {
            if (preparation === owner) {
                preparation = null
                _ui.update { it.copy(preloaded = false) }
            }
        }
    }

    fun compactBase() {
        if (ui.value.running || !ui.value.canCompact) return
        stopPreview()
        _ui.update { it.copy(running = true, stage = "compact", fraction = 0f, error = null, timing = null) }
        synthesis = viewModelScope.launch {
            try {
                val ok = local.compactBase { fraction -> _ui.update { it.copy(fraction = fraction) } }
                check(ok) {
                    if (api.locale.code.startsWith("zh")) "精简需要约 1.8 GB 临时空间，原模型仍可用"
                    else "Compaction needs 1.8 GB of free space. Original model retained."
                }
                getApplication<Application>().concat.models.refresh()
                _ui.update { it.copy(canCompact = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(error = e.message) }
            } finally {
                _ui.update { it.copy(running = false, stage = "", fraction = 0f) }
            }
        }
    }

    fun toggleGpu() {
        val state = ui.value
        if (state.running || state.gpuAvailable != true) return
        val model = SpeechModel.find(state.model) ?: return
        if (!model.isQwen) return
        stopPreview()
        prefs.edit().putBoolean("gpu." + model.id, !state.gpuEnabled).apply()
        _ui.update { it.copy(gpuEnabled = !state.gpuEnabled, gpuFallback = false) }
    }

    fun selectSampling(sampling: QwenSampling) {
        val state = ui.value
        if (state.running || SpeechModel.find(state.model)?.isQwen != true || state.sampling == sampling) return
        stopPreview()
        prefs.edit().putString("sampling." + state.model, sampling.name).apply()
        _ui.update { it.copy(sampling = sampling) }
    }

    fun tune(value: VoiceTuning, custom: Boolean = false) {
        val state = ui.value
        if (state.running) return
        val model = SpeechModel.find(state.model) ?: return
        stopPreview()
        val mode = if (custom && model.isQwen) QwenSampling.CUSTOM else state.sampling
        prefs.edit().putString("tuning." + model.id, value.encode())
            .putString("sampling." + model.id, mode.name).apply()
        _ui.update { it.copy(tuning = value, sampling = mode) }
    }

    fun toggleSaved(id: Int) {
        val current = ui.value.saved
        val ids = VoiceCatalog.roleIds(id)
        val saved = if (id in current) current - ids else current + ids
        _ui.update { it.copy(saved = saved) }
        prefs.edit().putStringSet("favorites", saved.map { it.toString() }.toSet()).apply()
    }
    fun restore(info: ModelsInfo, recompute: Boolean = false) {
        if (info.speech.isEmpty() || ui.value.running) return
        val saved = prefs.getString("model", null)
        val stored = info.speech.firstOrNull { it.id == saved }
        val previous = ui.value
        // Free memory varies while loading models. Keep the current recommendation
        // stable for this editor session unless the user asks to recompute it.
        val current = info.speech.firstOrNull { !recompute && previous.automatic && it.id == previous.model }
        val selected = stored ?: current ?: info.speech.firstOrNull { it.recommended } ?: info.speech.first()
        val voices = VoiceCatalog.forFamily(info.voices, selected.family)
        val localModel = SpeechModel.find(selected.id) != null
        val role = if (localModel) preferredVoice?.let { VoiceCatalog.equivalentVoice(voices, it) } else null
        val key = "voice." + selected.family
        val voice = role ?: previous.voice?.takeIf { previous.model == selected.id } ?: prefs.getInt(key, -1)
        val resolved = VoiceCatalog.resolveVoice(voices, voice)
        if (localModel && preferredVoice == null) preferredVoice = resolved
        if (previous.previewing && (previous.model != selected.id || previous.voice != resolved)) stopPreview()
        val fallback = previous.gpuFallback && selected.id == previous.model
        val gpu = SpeechModel.find(selected.id)?.isQwen == true && !fallback && prefs.getBoolean("gpu." + selected.id, true)
        _ui.update { it.copy(model = selected.id, automatic = stored == null, voice = resolved,
            canCompact = selected.id == SpeechModel.BASE06.id && selected.downloaded &&
                selected.sizeBytes > app.concat.editor.models.CompactBase.SIZE,
            tuning = VoiceTuning.decode(prefs.getString("tuning." + selected.id, null)),
            sampling = QwenSampling.from(prefs.getString("sampling." + selected.id,
                QwenSampling.recommended(SpeechModel.find(selected.id)).name)),
            gpuEnabled = gpu, gpuFallback = fallback) }
    }

    fun chooseModel(id: String?, info: ModelsInfo) {
        if (ui.value.running) return
        stopPreview()
        prefs.edit().putString("model", id).apply()
        _ui.update { it.copy(error = null) }
        restore(info, recompute = true)
    }

    fun chooseVoice(id: Int) {
        if (ui.value.running) return
        stopPreview()
        SpeechModel.find(ui.value.model)?.let {
            preferredVoice = id
            prefs.edit().putInt("voice." + it.family, id).putInt("voice.preferred", id).apply()
        }
        _ui.update { it.copy(voice = id) }
    }

    fun setPitch(pitch: Float) {
        _ui.update { it.copy(pitch = pitch) }
        updateDelivery()
    }

    fun setSpeed(speed: Float) {
        _ui.update { it.copy(speed = speed) }
        updateDelivery()
    }

    // A generated take already contains the settings used for synthesis.
    private var renderedSpeed = 1f
    private var renderedPitch = 0f

    private fun updateDelivery() {
        val audio = player ?: return
        val state = ui.value
        if (!state.previewing) return
        try {
            if (!audio.isPlaying) return
            audio.playbackParams = android.media.PlaybackParams()
                .setSpeed(state.speed / renderedSpeed)
                .setPitch(Math.pow(2.0, (state.pitch - renderedPitch) / 12.0).toFloat())
        } catch (_: RuntimeException) {
            // A preparing/released player or an unsupported rate on this device.
        }
    }

    private fun stopPreview() {
        player?.release()
        player = null
        previewFile?.delete()
        previewFile = null
        _ui.update { it.copy(previewing = false, samplePlaying = false, neuPreview = null,
            timing = if (it.previewing) null else it.timing) }
    }

    /** Packaged, model-specific excerpts let the user compare voices before downloading weights. */
    fun audition(id: Int) {
        val state = ui.value
        if (state.running) return
        val model = SpeechModel.find(state.model) ?: return
        if (state.previewing && state.voice == id) { stopPreview(); return }
        chooseVoice(id)
        playSample(VoiceCatalog.byId.getValue(id).sampleAsset(model))
    }

    fun auditionNeu(sample: NeuPreview) {
        if (ui.value.running) return
        val stop = ui.value.neuPreview == sample
        stopPreview()
        if (!stop) playSample(sample.asset, sample)
    }

    private fun playSample(asset: String, neuPreview: NeuPreview? = null) {
        val app = getApplication<Application>()
        val audio = MediaPlayer()
        player = audio
        fun failed() {
            if (player != audio) return
            stopPreview()
            _ui.update { it.copy(error = app.getString(R.string.phoneSpeech_didNotStart)) }
        }
        try {
            app.assets.openFd(asset).use { fd ->
                audio.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
            }
            audio.setOnCompletionListener { if (player === it) stopPreview() }
            audio.setOnErrorListener { _, _, _ -> failed(); true }
            audio.setOnPreparedListener {
                if (player === it) {
                    try {
                        renderedSpeed = 1f
                        renderedPitch = 0f
                        it.start()
                        if (neuPreview == null) updateDelivery()
                    } catch (_: RuntimeException) { failed() }
                }
            }
            _ui.update { it.copy(previewing = true, samplePlaying = true, neuPreview = neuPreview, error = null) }
            audio.prepareAsync()
        } catch (_: Exception) { failed() }
    }

    private fun play(file: File) {
        previewFile = file
        val audio = MediaPlayer()
        player = audio
        audio.setOnCompletionListener { if (player === it) stopPreview() }
        audio.setOnErrorListener { p, _, _ -> if (player === p) stopPreview(); true }
        audio.setDataSource(file.absolutePath)
        audio.prepare()
        audio.start()
    }

    fun preview() {
        if (ui.value.running) return
        if (ui.value.previewing && !ui.value.samplePlaying) { cancel(); return }
        if (ui.value.text.isBlank()) {
            ui.value.voice?.let(::audition)
            return
        }
        if (ui.value.samplePlaying) stopPreview()
        if (ui.value.previewing) { cancel(); return }
        val model = SpeechModel.find(ui.value.model) ?: return
        generate(model, true)
    }

    private fun place(path: String, pendingTake: File? = null): Boolean {
        val app = getApplication<Application>()
        val readyAt = SystemClock.elapsedRealtime()
        _ui.update { it.copy(placing = true, timing = it.timing?.copy(ended = readyAt)) }
        fun complete(placed: Boolean) {
            val done = finished
            finished = null
            _ui.update { state ->
                if (placed) state.copy(placing = false, running = false, text = "")
                else state.copy(placing = false, running = false, timing = null, error = app.getString(R.string.phoneJobs_didNotWork))
            }
            if (placed) done?.invoke()
        }
        val accepted = editor?.placeSound(path, at, app.getString(R.string.phoneSpeech_readAloud), ::complete, pendingTake) == true
        if (!accepted) complete(false)
        return accepted
    }

    private fun generate(model: SpeechModel, preview: Boolean) {
        val now = ui.value
        val voice = now.voice ?: return
        val app = getApplication<Application>().concat
        val zh = api.locale.code.startsWith("zh")
        val text = if (preview) speechPreviewText(model, now.text.trim()) else now.text.trim()
        if (preview && !readable(text)) return
        val timing = SpeechTiming(SystemClock.elapsedRealtime())
        _ui.update { it.copy(running = true, previewing = preview, stage = "starting",
            timing = timing, fraction = 0f, error = null) }
        synthesis = viewModelScope.launch {
            var output: File? = null
            var live: SpeechPreviewPlayer? = null
            try {
                val file = local.newTake()
                output = file
                val chunks: (suspend (ByteArray) -> Unit)? =
                    if (!preview || !model.isQwen || !now.tuning.streamPreview) null else { bytes ->
                        val audio = live ?: SpeechPreviewPlayer(model, voice, now.speed, now.pitch) {
                            _ui.update { it.copy(stage = "stream") }
                        }.also { live = it }
                        audio.feed(bytes)
                    }
                local.render(model, voice, text, now.speed, now.pitch, file, zh,
                    sampling = now.sampling, tuning = now.tuning,
                    preview = preview, onPcm = chunks,
                    useGpu = if (now.gpuEnabled) null else false, onFallback = {
                        live?.close()
                        live = null
                        _ui.update { it.copy(gpuEnabled = false, gpuFallback = true, fraction = 0f,
                            stage = "starting", timing = it.timing?.copy(execution = null, fallback = true)) }
                    }, onExecution = { actual ->
                        _ui.update { it.copy(stage = "reading", timing = it.timing?.copy(execution = actual)) }
                    }) { fraction ->
                    _ui.update { it.copy(fraction = fraction) }
                }
                ensureActive()
                if (preview) {
                    val readyAt = SystemClock.elapsedRealtime()
                    _ui.update { it.copy(timing = it.timing?.copy(ended = readyAt)) }
                    renderedSpeed = now.speed
                    renderedPitch = now.pitch
                    if (kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { live?.finish() } != true) {
                        play(file)
                        output = null
                    }
                } else if (place(File(app.mediaDir, file.name).absolutePath, file)) {
                    // The queued edit promotes the completed take just before import.
                    output = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                stopPreview()
                _ui.update { it.copy(timing = null, error = e.message ?: app.getString(R.string.phoneSpeech_didNotStart)) }
            } finally {
                live?.close()
                output?.delete()
                if (!ui.value.placing) {
                    finished = null
                    _ui.update { it.copy(running = false, previewing = player != null,
                        timing = it.timing?.takeIf { run -> run.ended != null }) }
                }
            }
        }
    }

    fun speak(editor: EditorViewModel, done: () -> Unit) {
        val now = _ui.value
        val model = now.model ?: return
        val voice = now.voice ?: 0
        if (now.running || !readable(now.text)) return
        stopPreview()
        this.editor = editor
        at = speechPosition(editor.ui.value) ?: run {
            _ui.update { it.copy(error = "原文字片段已删除，请重新选择") }
            return
        }
        finished = done
        SpeechModel.find(model)?.let { generate(it, false); return }
        val timing = SpeechTiming(SystemClock.elapsedRealtime(), SpeechExecution(SpeechDevice.SYSTEM))
        _ui.update { it.copy(running = true, stage = "starting", timing = timing, fraction = 0f, error = null) }
        val request = JobTracker("speech", ::handle).apply { expect() }
        tracker = request
        viewModelScope.launch {
            try {
                val job = api.speechSpeak(path, now.text.trim(), model, voice, now.speed.toDouble())
                // Cancel can arrive while waiting for the job ID. Never replay buffered
                // completion events from a cancelled request into a newer editor job.
                if (tracker === request) request.start(job) else api.speechCancel(job)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (tracker !== request) return@launch
                tracker = null
                finished = null
                _ui.update { it.copy(running = false, timing = null, error = error.message ?: getApplication<Application>().getString(R.string.phoneSpeech_didNotStart)) }
            }
        }
    }

    fun cancel() {
        if (ui.value.previewing) stopPreview()
        synthesis?.takeIf { it.isActive }?.let { it.cancel(); return }
        val request = tracker ?: return
        val job = request.job
        tracker = null
        request.stop()
        finished = null
        _ui.update { it.copy(running = false, timing = null) }
        if (job == null) return
        viewModelScope.launch {
            try {
                api.speechCancel(job)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // The job may already be complete. Its events are detached.
            }
        }
    }

    /** The sheet closed: what finishes still lands, the sheet just is not there to close. */
    fun detach() {
        finished = null
        if (ui.value.previewing) cancel()
    }

    fun stopAudition() { if (ui.value.previewing) cancel() }

    override fun onCleared() { stopPreview() }
}

private enum class Delivery(val zh: String, val english: String, val speed: Float, val pitch: Float) {
    NATURAL("自然", "Natural", 1f, 0f),
    NARRATE("沉稳旁白", "Narration", 0.9f, -2f),
    EXPLAIN("清晰解说", "Commentary", 1.1f, 0f),
    BRIGHT("活力口播", "Upbeat", 1.15f, 2f),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpeechSheet(speech: SpeechViewModel, editor: EditorViewModel, onDismiss: () -> Unit) {
    val locale = app.concat.editor.settings.LocalMobileLocale.current
    val ui by speech.ui.collectAsStateWithLifecycle()
    var network by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    if (network) {
        ToolPanel("网络生成 · 配音", onClose = onDismiss, scroll = false) {
            app.concat.editor.generation.NetworkPane({ network=false }, editor, true, ui.text, speech::setText,
                speechPosition = { speech.speechPosition(editor.ui.value) })
        }
        return
    }
    val store = editor.models
    val models by store.state.collectAsStateWithLifecycle()
    val model = models.info.speech.firstOrNull { it.id == ui.model }
    val voices = VoiceCatalog.forFamily(models.info.voices, model?.family)
    val zh = locale.code.startsWith("zh")
    val offline = SpeechModel.find(ui.model) != null

    LaunchedEffect(Unit) { store.refresh() }
    LaunchedEffect(models.info, ui.running) { speech.restore(models.info) }
    androidx.compose.runtime.DisposableEffect(speech) { onDispose { speech.detach() } }
    val close = {
        speech.detach()
        onDismiss()
    }

    var page by remember { mutableStateOf(VoicePage.Voices) }
    var searching by remember(ui.model) { mutableStateOf(false) }
    var search by remember(ui.model) { mutableStateOf("") }
    var lastTab by remember(ui.model) { mutableStateOf(VoiceCategory.ALL) }
    fun visible(tab: VoiceCategory) = tab == VoiceCategory.SAVED || voices.any {
        VoiceCatalog.matches(it, tab, ui.saved, model?.family)
    }
    val category = lastTab.takeIf { visible(it) } ?: VoiceCategory.ALL
    val editing = WindowInsets.isImeVisible
    val focus = LocalFocusManager.current
    fun show(next: VoicePage) {
        focus.clearFocus()
        if (next != page) speech.stopAudition()
        page = next
    }
    fun clearSearch() {
        focus.clearFocus()
        search = ""
        searching = false
    }
    val engine = SpeechModel.find(ui.model)
    val ready = model?.downloaded == true
    val shortName = when (engine) {
        SpeechModel.KOKORO -> "Kokoro v1.0"
        SpeechModel.Q06 -> "Qwen 0.6B"
        SpeechModel.Q17 -> "Qwen 1.7B"
        SpeechModel.BASE06 -> if (zh) "千问 0.6B 复刻" else "Qwen 0.6B Base"
        SpeechModel.BASE17 -> if (zh) "千问 1.7B 复刻" else "Qwen 1.7B Base"
        SpeechModel.NEU -> engine.label
        null -> if (zh) "切换模型" else "Model"
    }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(lifecycle, speech, engine, ready, ui.gpuEnabled) {
        if (engine != null && engine.isQwen) {
            lifecycle.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                speech.prepareQwen(engine, ready, ui.gpuEnabled)
            }
        }
    }
    DisposableEffect(lifecycle, speech) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) speech.stopAudition()
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    androidx.activity.compose.BackHandler(enabled = page != VoicePage.Voices && !editing) {
        show(VoicePage.Voices)
    }

    androidx.activity.compose.BackHandler(enabled = searching && page == VoicePage.Voices && !editing) {
        clearSearch()
    }
    ToolPanel(stringResource(R.string.speech_textToSpeech), onClose = close, scroll = false,
        actions = {
            Row(Modifier.padding(end = 8.dp).clip(RoundedCornerShape(20.dp)).background(Palette.raised)
                .clickable(enabled = !ui.running) { clearSearch(); show(if (page == VoicePage.Models) VoicePage.Voices else VoicePage.Models) }
                .padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (offline) shortName + " · " + voices.size else shortName, color = Palette.text, fontSize = 13.sp, maxLines = 1)
                Spacer(Modifier.width(6.dp))
                ConcatIcon(if (page == VoicePage.Models) ConcatIcons.ChevronUp else ConcatIcons.ChevronDown,
                    tint = Palette.muted, size = 15.dp)
            }
        }, padding = PaddingValues(0.dp)) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            if (page == VoicePage.Models) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionLabel(stringResource(R.string.common_model))
                    Spacer(Modifier.weight(1f))
                    TextButton(enabled = !ui.running, onClick = {
                        speech.chooseModel(null, models.info)
                        show(VoicePage.Voices)
                    }) {
                        Text(if (ui.automatic) (if (zh) "✓ 自动推荐" else "✓ Automatic")
                            else (if (zh) "恢复自动推荐" else "Use recommendation"))
                    }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    OutlinedButton(onClick = { speech.stopAudition(); network=true },
                        enabled = !ui.running, modifier = Modifier.fillMaxWidth()) { Text(if (zh) "网络生成 · 局域网电脑" else "Network · Local computer") }
                    ModelPicker(models.info.speech, ui.model, models.downloads,
                        { speech.chooseModel(it.id, models.info); show(VoicePage.Voices) },
                        { if (it.id != ui.model) speech.chooseModel(it.id, models.info); store.download(it) },
                        enabled = !ui.running, onPause = store::pause, allowSampleSelection = true)
                    NeuSamples(zh, ui, models.info.speech.any { it.id == SpeechModel.NEU.id }, speech::stopAudition) { sample ->
                        editor.pause()
                        speech.auditionNeu(sample)
                    }
                    val hasBase = models.info.speech.any { SpeechModel.find(it.id)?.isClone == true }
                    val shared = models.info.speech.any { it.family == "qwen" } &&
                        models.info.voices.any { it.family == "neutts" && it.id in QwenRoles.shared }
                    Text(buildString {
                        if (hasBase) append(if (zh) "想保留同一参考音色，请选千问 Base。" else "Base uses the original reference. ")
                        if (shared) append(if (zh) "CustomVoice 是同名近似预设。" else "CustomVoice approximates shared roles. ")
                        append(if (zh) "点头像播放预录样音，输入文字试听当前模型。" else "Tap a portrait for a demo. Type text to test the selected model.")
                    },
                        color = Palette.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 12.dp))
                    models.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
                }
                TextButton(onClick = { show(VoicePage.Voices) }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (zh) "返回音色" else "Back to voices")
                }
                return@Column
            }

            val gridScroll = rememberScrollState()
            LaunchedEffect(category, ui.model, page, search) { gridScroll.scrollTo(0) }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                // On short screens the text field and tabs scroll with the cards.
                val compact = maxHeight < 300.dp
                Column(if (compact) Modifier.fillMaxSize().verticalScroll(gridScroll) else Modifier.fillMaxSize()) {
                    if (searching && page == VoicePage.Voices && offline) {
                        val request = remember { androidx.compose.ui.focus.FocusRequester() }
                        LaunchedEffect(request) { request.requestFocus() }
                        OutlinedTextField(
                            value = search, onValueChange = { search = it },
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp).focusRequester(request),
                            placeholder = { Text(if (zh) "搜音色、用途或示例台词" else "Voice, use or sample line") },
                            trailingIcon = { TextButton(onClick = { clearSearch() }) { Text(if (zh) "返回" else "Back") } },
                            keyboardOptions = KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { focus.clearFocus() }),
                            shape = RoundedCornerShape(12.dp), singleLine = true,
                        )
                    } else OutlinedTextField(
                        value = ui.text, onValueChange = speech::setText,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        placeholder = { Text(stringResource(R.string.phoneSpeech_hint)) },
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        shape = RoundedCornerShape(12.dp), maxLines = if (editing) 4 else 2, enabled = !ui.running,
                    )
                    if (editing && !searching) {
                        TextButton(onClick = { focus.clearFocus() }, modifier = Modifier.align(Alignment.End)) {
                            Text(if (zh) "完成" else "Done")
                        }
                    }
                    if (offline) {
                        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (voices.size > 8) {
                                androidx.compose.material3.IconButton(enabled = !ui.running, onClick = {
                                    if (searching) clearSearch() else {
                                        show(VoicePage.Voices)
                                        lastTab = VoiceCategory.ALL
                                        searching = true
                                    }
                                }) {
                                    androidx.compose.material3.Icon(ConcatIcons.Search,
                                        contentDescription = if (zh) "搜索音色" else "Search voices",
                                        tint = if (searching) Palette.accent else Palette.text, modifier = Modifier.size(19.dp))
                                }
                            }
                            val tabScroll = rememberScrollState()
                            LaunchedEffect(ui.model, searching) { if (category == VoiceCategory.ALL) tabScroll.scrollTo(0) }
                            Row(Modifier.weight(1f).horizontalScroll(tabScroll)) {
                                for (tab in VoiceCategory.entries) {
                                    if (!visible(tab)) continue
                                    val active = page == VoicePage.Voices && category == tab
                                    Box(Modifier.fillMaxHeight().clickable {
                                        if (tab != category) speech.stopAudition()
                                        lastTab = tab
                                        show(VoicePage.Voices)
                                    }.padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
                                        Text(if (zh) tab.zh else tab.en, color = if (active) Palette.text else Palette.muted,
                                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal, fontSize = 15.sp)
                                        if (active) Spacer(Modifier.align(Alignment.BottomCenter).padding(bottom = 5.dp)
                                            .size(22.dp, 3.dp).background(Palette.accent, CircleShape))
                                    }
                                }
                            }
                            Spacer(Modifier.padding(horizontal = 8.dp).size(1.dp, 16.dp).background(Palette.raised))
                            val tuning = page == VoicePage.Tune
                            Row(Modifier.fillMaxHeight().clickable(enabled = !ui.running) {
                                clearSearch()
                                show(if (tuning) VoicePage.Voices else VoicePage.Tune)
                            }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                val color = if (tuning) Palette.accent else Palette.text
                                ConcatIcon(ConcatIcons.Waveform, size = 17.dp, tint = color)
                                Text(if (zh) "调节" else "Adjust", fontSize = 14.sp, color = color)
                            }
                        }
                    }
                    Column(if (compact) Modifier.fillMaxWidth() else Modifier.weight(1f).fillMaxWidth().verticalScroll(gridScroll)) {
                        if (!models.loaded) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        } else if (page == VoicePage.Tune || !offline) {
                            if (voices.isNotEmpty() && !offline) {
                                ChoiceChips(voices.map { it.id }, ui.voice ?: -1,
                                    { id -> voiceName(voices.first { it.id == id }.name) }, speech::chooseVoice)
                            }
                            SpeechTuning(offline, zh, ui, speech)
                        } else if (voices.isNotEmpty()) {
                            val filtered = VoiceCatalog.browse(voices, category, ui.saved, model?.family, search)
                            if (filtered.isEmpty()) {
                                Text(if (search.isNotBlank()) {
                                    if (zh) "当前分类没有匹配的音色，试试其他关键词或切回全部。" else "No matches. Try All or another search."
                                } else if (zh) "点头像右上角的星标，收藏喜欢的音色" else "Tap the star on a portrait to save a voice.",
                                    color = Palette.muted, fontSize = 14.sp, modifier = Modifier.padding(vertical = 22.dp))
                            }
                            VoiceGrid(filtered, ui, zh, speech::toggleSaved) { id ->
                                editor.pause()
                                focus.clearFocus()
                                speech.audition(id)
                            }
                        }
                    }

                    if (offline && !editing && !ui.running) {
                        VoiceCatalog.byId[ui.voice]?.let { voice ->
                            val source = voice.sourceFor(model?.family)
                            val shared = if (engine == SpeechModel.KOKORO)
                                VoiceCatalog.sharedName(models.info.voices, voice.id) else null
                            val label = shared?.name ?: if (zh) voice.zh else voice.en
                            val sourceLabel = when {
                                shared != null -> if (zh) "近似预设 · ${voice.zh}" else "Preset · ${voice.en}"
                                voice.isReplica && engine?.isClone == true ->
                                    when (voice.id) {
                                        in 6100..6109 -> if (zh) "火山示例 · NeuTTS 样音" else "Volc · NeuTTS demo"
                                        in 6110..6130 -> if (zh) "按 ID 匹配 · NeuTTS 样音" else "ID match · NeuTTS demo"
                                        else -> if (zh) "仅同名参考 · NeuTTS 样音" else "Name only · NeuTTS demo"
                                    }
                                voice.isReplica && engine?.isQwen == true ->
                                    if (zh) "同名近似 · 非复刻" else "Preset approximation"
                                voice.id in 6100..6109 -> if (zh) "火山示例复刻" else "Volc demo clone"
                                voice.id in 6110..6130 -> if (zh) "按 ID 匹配复刻" else "ID-matched clone"
                                voice.id in 6131..6144 -> if (zh) "仅同名参考" else "Name match only"
                                else -> if (zh) source.zh else source.en
                            }
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Palette.raised)
                                .clickable(onClickLabel = if (zh) "试听示例" else "Play sample") {
                                    editor.pause()
                                    speech.audition(voice.id)
                                }.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ConcatIcon(if (ui.samplePlaying) ConcatIcons.Pause else ConcatIcons.Play,
                                    tint = Palette.accent, size = 14.dp)
                                Column {
                                    Text(label, color = Palette.accent, fontSize = 12.sp, lineHeight = 15.sp)
                                    Text(sourceLabel, color = Palette.muted, fontSize = 10.sp, lineHeight = 13.sp)
                                }
                                val example = voice.demoFor(model?.family).sample
                                Text(example, color = Palette.text, fontSize = 12.sp, lineHeight = 16.sp,
                                    modifier = Modifier.weight(1f))
                                if (ui.text.isBlank() && !searching) {
                                    Text(if (zh) "用这句" else "Use", color = Palette.accent, fontSize = 12.sp,
                                        modifier = Modifier.clickable {
                                            speech.stopAudition()
                                            speech.setText(example)
                                        }.padding(vertical = 6.dp, horizontal = 4.dp))
                                }
                            }
                        }
                    }
                }
            }
            if (ui.gpuFallback) {
                Text(if (zh) "GPU 不可用，已自动切回 CPU" else "GPU unavailable. Switched to CPU.",
                    color = ConcatColors.warn, fontSize = 12.sp)
            }
            (ui.error ?: models.error)?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp, maxLines = 2) }
            if (ui.running || (ui.previewing && !ui.samplePlaying)) {
                ui.timing?.let { SpeechMeter(it, zh, Modifier.fillMaxWidth().padding(vertical = 6.dp)) }
            }
            if (ui.running) {
                val stage = when {
                    ui.stage == "compact" -> if (zh) "正在精简并校验模型" else "Optimizing and verifying model"
                    ui.stage == "stream" -> if (zh) "正在边生成边试听" else "Streaming preview"
                    ui.placing -> if (zh) "正在添加到时间线" else "Adding to timeline"
                    ui.timing?.execution?.device == SpeechDevice.CACHE -> if (zh) "正在处理音频" else "Processing audio"
                    else -> locale.speechStageText(ui.stage)
                }
                JobProgress(stage, ui.fraction)
                OutlinedButton(enabled = !ui.placing, onClick = speech::cancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.common_cancel)) }
            } else if (searching && page == VoicePage.Voices) {
                OutlinedButton(onClick = { clearSearch() }, modifier = Modifier.fillMaxWidth()) {
                    Text(if (zh) "返回配音文案" else "Back to script")
                }
            } else if (model != null && !ready) {
                val download = models.downloads[model.id]
                Button(modifier = Modifier.fillMaxWidth(), onClick = {
                    if (download == null) store.download(model) else store.pause(model.id)
                }) {
                    Text(if (download == null) (if (zh) "下载模型后生成配音" else "Download for synthesis") +
                        " · " + app.concat.editor.models.sizeLabel(model.sizeBytes, locale)
                        else download.pauseLabel(zh))
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (offline) {
                        val stop = ui.previewing && (!ui.samplePlaying || ui.text.isBlank())
                        OutlinedButton(onClick = { focus.clearFocus(); editor.pause(); speech.preview() },
                            enabled = !searching && ready && ui.voice != null, modifier = Modifier.height(48.dp).weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp)) {
                            ConcatIcon(if (stop) ConcatIcons.Pause else ConcatIcons.Play, tint = Palette.text, size = 15.dp)
                            Spacer(Modifier.width(5.dp))
                            Text(when {
                                stop -> if (zh) "停止试听" else "Stop"
                                ui.text.isBlank() -> if (zh) "试听音色" else "Sample"
                                ui.text.trim().length > 32 -> if (zh) "试听开头" else "Preview start"
                                else -> if (zh) "试听文案" else "Preview"
                            }, color = Palette.text)
                        }
                    }
                    Button(onClick = { focus.clearFocus(); editor.pause(); speech.speak(editor, onDismiss) },
                        enabled = !searching && ui.text.isNotBlank() && ready && (!offline || ui.voice != null),
                        modifier = Modifier.height(48.dp).weight(1.5f)) {
                        Text(if (zh) "生成并加入时间线" else "Add voiceover", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun NeuSamples(zh: Boolean, ui: SpeechUi, available: Boolean, stop: () -> Unit, play: (NeuPreview) -> Unit) {
    var line by remember { mutableStateOf(NeuPreview.Line.TRAVEL) }
    Text(if (available) (if (zh) "NeuTTS · 预制样音对比" else "NeuTTS · Recorded samples") else "NeuTTS Mini 1", color = Palette.text, fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(top = 12.dp))
    if (!available) Text(if (zh) "本安装包未检测到可用的 NeuTTS 引擎或模型。以下为预制样音。" else "Recorded previews only. On-device synthesis is unavailable.",
        color = Palette.muted, fontSize = 12.sp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(line.text, color = Palette.text, modifier = Modifier.weight(1f), fontSize = 14.sp)
        TextButton(enabled = !ui.running, onClick = {
            stop()
            val lines = NeuPreview.Line.entries
            line = lines[(line.ordinal + 1) % lines.size]
        }) { Text(if (zh) "换一句" else "Next line") }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (speaker in NeuPreview.Speaker.entries) {
            val sample = NeuPreview(speaker, line)
            val playing = sample == ui.neuPreview
            FilterChip(selected = playing, enabled = !ui.running, onClick = { play(sample) },
                label = { Text((if (playing) (if (zh) "停止 " else "Stop ") else "▶ ") + speaker.name) })
        }
    }
}

private enum class VoicePage { Voices, Models, Tune }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeechTuning(offline: Boolean, zh: Boolean, ui: SpeechUi, speech: SpeechViewModel) {
    if (SpeechModel.find(ui.model)?.isQwen == true) {
        if (ui.canCompact) {
            TextButton(enabled = !ui.running, onClick = speech::compactBase) {
                Text(if (zh) "精简已下载的模型 · 节省约 341 MB" else "Compact downloaded model · save 341 MB")
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (SpeechModel.find(ui.model)?.isClone == true) {
                FilterChip(selected = ui.tuning.fastPreview, enabled = !ui.running,
                    onClick = { speech.tune(ui.tuning.copy(fastPreview = !ui.tuning.fastPreview)) },
                    label = { Text(if (zh) "快速试听" else "Quick preview") })
            }
            FilterChip(selected = ui.tuning.streamPreview, enabled = !ui.running,
                onClick = { speech.tune(ui.tuning.copy(streamPreview = !ui.tuning.streamPreview)) },
                label = { Text(if (zh) "流式试听 · 试验" else "Stream preview · Beta") })
        }
        if (ui.tuning.fastPreview || ui.tuning.streamPreview) {
            Text(if (zh) "仅用于文字试听。快速模式只提取音色，流式播放可能停顿。加入时间线使用完整生成。"
                else "Typed previews only. Quick mode uses speaker features. Streaming may pause. Timeline uses full synthesis.",
                color = Palette.muted, fontSize = 12.sp)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QwenSampling.entries.forEach { mode ->
                FilterChip(enabled = !ui.running, selected = ui.sampling == mode,
                    onClick = { speech.selectSampling(mode) },
                    label = { Text(when (mode) {
                        QwenSampling.DEFAULT -> if (zh) "原参数" else "Default"
                        QwenSampling.A -> if (zh) "方案 A · 0.70" else "A · 0.70"
                        QwenSampling.B -> if (zh) "方案 B · 0.80" else "B · 0.80"
                        QwenSampling.CUSTOM -> if (zh) "自定义" else "Custom"
                    }) })
            }
        }
        Text(if (zh) "采样参数仅影响输入文字后的试听和生成" else "Sampling applies to typed previews and generation.",
            color = Palette.muted, fontSize = 12.sp)
        if (ui.model == SpeechModel.Q06.id) {
            Text(if (zh) "每段最多 3 个字（含字母和数字，不计标点）时，原参数、A、B 温度均为 0.50。"
                else "For up to 3 letters or digits, Default, A and B use 0.50.",
                color = Palette.muted, fontSize = 12.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(enabled = !ui.running && ui.gpuAvailable == true,
                selected = ui.gpuEnabled && ui.gpuAvailable == true, onClick = speech::toggleGpu,
                label = { Text(if (zh) "GPU 加速 · 试验" else "GPU · Beta") })
            Text(when (ui.gpuAvailable) {
                null -> if (zh) "正在检测 Vulkan…" else "Checking Vulkan…"
                false -> if (zh) "未检测到可用的 Vulkan GPU" else "No compatible Vulkan GPU"
                true -> if (ui.gpuEnabled) {
                    if (ui.preloaded) {
                        if (zh) "已启用 Vulkan，模型已就绪" else "Vulkan enabled. Model ready."
                    } else if (zh) "已启用 Vulkan，失败时切回 CPU" else "Vulkan enabled with CPU fallback"
                } else if (zh) "当前使用 CPU，部分手机开启后更快" else "CPU active. GPU speed varies by device."
            }, color = Palette.muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
        }
    }
    if (offline) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (style in Delivery.entries) {
                FilterChip(enabled = !ui.running,
                    selected = kotlin.math.abs(ui.speed - style.speed) < 0.01f && ui.pitch == style.pitch,
                    onClick = { speech.setSpeed(style.speed); speech.setPitch(style.pitch) },
                    label = { Text(if (zh) style.zh else style.english) })
            }
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        SectionLabel(stringResource(R.string.common_speed))
        Spacer(Modifier.weight(1f))
        Text("%.2fx".format(ui.speed), color = Palette.accent, fontSize = 13.sp)
    }
    Slider(value = ui.speed, onValueChange = speech::setSpeed, valueRange = 0.5f..2f, steps = 29, enabled = !ui.running)
    if (offline) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel(if (zh) "音调" else "Pitch")
            Spacer(Modifier.weight(1f))
            Text("%+.0f".format(ui.pitch) + (if (zh) " 半音" else " st"), color = Palette.accent, fontSize = 13.sp)
        }
        Slider(value = ui.pitch, onValueChange = speech::setPitch, valueRange = -6f..6f, steps = 11, enabled = !ui.running)
        val engine = SpeechModel.find(ui.model)
        if (engine != null && (engine == SpeechModel.NEU || engine.isQwen)) {
            AdvancedSpeech(engine, ui, zh, speech)
        }
    }
}

/**
 * A voice's name as a person says it: "bf_ruth" is Ruth (the prefix is
 * its accent and gender), the phone's voice is the phone's.
 */
@Composable
internal fun voiceName(name: String): String = when (name) {
    "system_default" -> stringResource(R.string.phoneSpeech_phoneDefault)
    "chatterbox_clone" -> stringResource(R.string.speech_theSelectedClipsVoice)
    else -> name.substringAfter('_').replaceFirstChar { it.uppercase() }
}


@Composable
private fun AdvancedSpeech(model: SpeechModel, ui: SpeechUi, zh: Boolean, speech: SpeechViewModel) {
    var expanded by remember(model) { mutableStateOf(false) }
    val tuning = ui.tuning
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { expanded = !expanded }) {
            Text((if (zh) "高级设置" else "Advanced") + if (expanded) "  ▴" else "  ▾")
        }
        Spacer(Modifier.weight(1f))
        if (expanded) TextButton(enabled = !ui.running, onClick = {
            speech.tune(VoiceTuning())
            if (model.isQwen) speech.selectSampling(QwenSampling.recommended(model))
        }) { Text(if (zh) "恢复推荐值" else "Reset") }
    }
    if (!expanded) return
    Text(if (zh) "按模型自动保存。输入文字试听可听到改动，预录样音保持不变。"
        else "Saved for this model. Type text to hear changes. Recorded demos stay unchanged.",
        color = Palette.muted, fontSize = 12.sp)
    if (model == SpeechModel.NEU) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel(if (zh) "生成步数" else "Steps")
            Spacer(Modifier.weight(1f))
            for (steps in listOf(4, 6, 8)) {
                FilterChip(selected = tuning.steps == steps, enabled = !ui.running,
                    onClick = { speech.tune(tuning.copy(steps = steps)) },
                    label = { Text(steps.toString()) }, modifier = Modifier.padding(start = 6.dp))
            }
        }
        Text(if (zh) "步数越多，生成越慢。建议先试 6 步。" else "More steps take longer. Start at 6.",
            color = Palette.muted, fontSize = 12.sp)
        TuneSlider(if (zh) "生成温度" else "Temperature", tuning.noise, 20..40, 5, ui) {
            speech.tune(tuning.copy(noise = it))
        }
        TuneSlider(if (zh) "音色引导" else "Voice guidance", tuning.voice, 20..60, 5, ui) {
            speech.tune(tuning.copy(voice = it))
        }
        TuneSlider(if (zh) "文本引导" else "Text guidance", tuning.text, 90..115, 5, ui) {
            speech.tune(tuning.copy(text = it))
        }
        TuneSlider(if (zh) "节奏温度" else "Rhythm temperature", tuning.rhythm, 80..110, 5, ui) {
            speech.tune(tuning.copy(rhythm = it))
        }
        TextButton(enabled = !ui.running, onClick = { speech.tune(VoiceTuning.originalNeu) }) {
            Text(if (zh) "使用原版 4 步参数" else "Use original 4-step settings")
        }
    } else {
        Text(if (zh) "千问按语音序列生成。调节采样滑块会切换为自定义模式。"
            else "Changing a sampling slider selects Custom mode.", fontSize = 12.sp, color = Palette.muted)
        val current = when (ui.sampling) {
            QwenSampling.DEFAULT -> tuning.copy(temperature = 90, subTemperature = 90, topP = 100, topK = 50)
            QwenSampling.A -> tuning.copy(temperature = 70, subTemperature = 80, topP = 92, topK = 50)
            QwenSampling.B -> tuning.copy(temperature = 80, subTemperature = 80, topP = 92, topK = 50)
            QwenSampling.CUSTOM -> tuning
        }
        TuneSlider(if (zh) "生成温度" else "Temperature", current.temperature, 50..110, 5, ui) {
            speech.tune(current.copy(temperature = it), true)
        }
        TuneSlider("Top P", current.topP, 80..100, 1, ui) {
            speech.tune(current.copy(topP = it), true)
        }
        TuneSlider("Top K", current.topK, 10..100, 5, ui, true) {
            speech.tune(current.copy(topK = it), true)
        }
        TuneSlider(if (zh) "子模型温度" else "Subtalker temperature", current.subTemperature, 50..110, 5, ui) {
            speech.tune(current.copy(subTemperature = it), true)
        }
        TuneSlider(if (zh) "每批段数" else "Segments per batch", tuning.batch, 1..12, 1, ui, true) {
            speech.tune(tuning.copy(batch = it))
        }
    }
    if (model == SpeechModel.Q17 && ui.sampling == QwenSampling.DEFAULT) {
        FilterChip(selected = tuning.useDemoSeed && tuning.seed == 42, enabled = !ui.running,
            onClick = { speech.tune(tuning.copy(seed = 42, useDemoSeed = !tuning.useDemoSeed || tuning.seed != 42)) },
            label = { Text(if (zh) "示例台词沿用预录种子（42 或 73）" else "Use demo seeds for sample lines (42 or 73)") })
    }
    TuneSlider(if (zh) "随机种子" else "Seed", tuning.seed, 0..100, 1, ui, true) {
        speech.tune(tuning.copy(seed = it, useDemoSeed = false))
    }
}

@Composable
private fun TuneSlider(label: String, value: Int, range: IntRange, step: Int, ui: SpeechUi,
                       integer: Boolean = false, change: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SectionLabel(label)
        Spacer(Modifier.weight(1f))
        Text(if (integer) value.toString() else "%.2f".format(value / 100.0),
            color = Palette.accent, fontSize = 13.sp)
    }
    Slider(value = value.toFloat(), onValueChange = {
        val next = (kotlin.math.round(it / step).toInt() * step).coerceIn(range)
        if (next != value) change(next)
    }, valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = (range.last - range.first) / step - 1, enabled = !ui.running)
}

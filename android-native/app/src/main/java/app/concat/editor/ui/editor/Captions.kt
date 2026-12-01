// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.api.CaptionSegment
import app.concat.editor.api.Clip
import app.concat.editor.api.ProjectView
import app.concat.editor.api.JobTracker
import app.concat.editor.api.errorMessage
import app.concat.editor.api.wasCancelled
import app.concat.editor.concat
import app.concat.editor.settings.captionStageText
import app.concat.editor.settings.captionPlacementText
import app.concat.editor.settings.clipKindText
import app.concat.editor.ui.Palette
import app.concat.editor.ui.components.ToolPanel
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.timecode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

/** The languages offered; null is "find it by ear". */
val CAPTION_LANGUAGES: List<String?> = listOf(
    null, "en", "es", "fr", "de", "pt", "it", "nl", "ar", "hi", "ur", "tr", "ru", "ja", "ko", "zh",
)

enum class CaptionsStep { Setup, Hearing, Review }

/** Recognition is bound to the source window, not just a clip name.
 * A move is allowed; replacement, trim, speed or sequence changes are not. */
internal data class CaptionSource(
    val timelineId: String, val clipId: String, val mediaId: String,
    val sourceStart: Double, val duration: Double, val speed: Double,
) {
    fun matches(view: ProjectView): Boolean {
        val clip = view.clip(clipId) ?: return false
        return view.timelineId == timelineId && clip.mediaId == mediaId &&
            clip.sourceStart == sourceStart && clip.duration == duration && clip.speed == speed
    }

    companion object {
        fun capture(view: ProjectView?, id: String?): CaptionSource? {
            val clip = view?.clip(id) ?: return null
            return CaptionSource(view.timelineId, clip.id, clip.mediaId,
                clip.sourceStart, clip.duration, clip.speed)
        }
    }
}

data class CaptionsUi(
    val step: CaptionsStep = CaptionsStep.Setup,
    val clipId: String? = null,
    val model: String? = null,
    val language: String? = null,
    val placement: String = "bottom",
    val size: String = "medium",
    val stage: String = "",
    val fraction: Float = 0f,
    val segments: List<CaptionSegment> = emptyList(),
    val error: String? = null,
    val placing: Boolean = false,
    val importing: Boolean = false,
)

/**
 * Captions for one project: `captions.transcribe` as a job, its words
 * held for correcting, then `captions.place` through the editor, one undo
 * step. The job outlives the sheet: close it while hearing and open it
 * again to find it still going.
 */
class CaptionsViewModel(application: Application, private val path: String) : AndroidViewModel(application) {
    private val api = application.concat.api
    private val _ui = MutableStateFlow(CaptionsUi(
        language = if (api.locale.code.startsWith("zh", ignoreCase = true)) "zh" else null,
    ))
    private var source: CaptionSource? = null
    private var importedPlaybackTime = false
    private var requestEpoch = 0L
    val ui: StateFlow<CaptionsUi> = _ui
    private val tracker = JobTracker("captions", ::handle)

    init {
        viewModelScope.launch { api.rawEvents.collect { tracker.offer(it) } }
    }

    private fun handle(event: JSONObject) {
        when (event.optString("event")) {
            "captions.progress" -> _ui.update { it.copy(stage = event.optString("stage"), fraction = event.optDouble("fraction", 0.0).toFloat()) }
            "captions.done" -> {
                tracker.stop()
                val segments = CaptionSegment.list(event.optJSONArray("segments")).mapNotNull { segment ->
                    val display = CaptionDisplayText.clean(segment.text)
                    if (display.isBlank()) null else segment.copy(text = display, originalText = segment.text)
                }
                _ui.update {
                    it.copy(
                        step = if (segments.isEmpty()) CaptionsStep.Setup else CaptionsStep.Review,
                        segments = segments,
                        error = if (segments.isEmpty()) api.locale.text("captions.nothingSaidClip") else null,
                    )
                }
            }
            "captions.failed" -> {
                tracker.stop()
                _ui.update { it.copy(step = CaptionsStep.Setup, error = if (event.wasCancelled()) null else event.errorMessage(api.locale)) }
            }
        }
    }

    fun chooseClip(id: String) = _ui.update {
        if (it.step == CaptionsStep.Setup && !it.importing) it.copy(clipId = id) else it
    }
    fun chooseModel(id: String) = _ui.update { it.copy(model = id) }
    fun chooseLanguage(code: String?) = _ui.update { it.copy(language = code) }
    fun choosePlacement(value: String) = _ui.update { it.copy(placement = value) }
    fun chooseSize(value: String) = _ui.update { it.copy(size = value) }
    fun dismissError() = _ui.update { it.copy(error = null) }

    fun transcribe(view: ProjectView?) {
        val now = _ui.value
        if (now.step != CaptionsStep.Setup || now.importing) return
        val clip = now.clipId ?: return
        val model = now.model ?: return
        val captured = CaptionSource.capture(view, clip) ?: return
        if (view?.clip(clip)?.kind?.hasSound != true) return
        source = captured
        importedPlaybackTime = false
        val epoch = ++requestEpoch
        _ui.update { it.copy(step = CaptionsStep.Hearing, stage = "starting", fraction = 0f, error = null) }
        tracker.expect()
        viewModelScope.launch {
            try {
                val job = api.captionsTranscribe(path, clip, model, now.language)
                if (epoch == requestEpoch) tracker.start(job) else api.captionsCancel(job)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (epoch == requestEpoch) {
                    tracker.stop()
                    _ui.update { it.copy(step = CaptionsStep.Setup, error = error.message ?: api.locale.text("bkcut.mobile.captionsStartFailed")) }
                }
            }
        }
    }

    fun cancel() {
        val job = tracker.job
        if (job == null) {
            requestEpoch++
            tracker.stop()
            _ui.update { it.copy(step = CaptionsStep.Setup) }
            return
        }
        viewModelScope.launch {
            try {
                api.captionsCancel(job)
            } catch (error: Exception) {
                tracker.stop()
                _ui.update { it.copy(step = CaptionsStep.Setup) }
            }
        }
    }

    fun editSegment(index: Int, text: String) = _ui.update { ui ->
        if (ui.placing) ui else ui.copy(segments = ui.segments.mapIndexed { i, segment ->
            if (i == index) segment.copy(text = text) else segment
        })
    }

    fun discard() {
        if (_ui.value.placing || _ui.value.importing) return
        source = null
        _ui.update { it.copy(step = CaptionsStep.Setup, segments = emptyList(), error = null) }
    }

    /** Read the chosen file without a model download or raw storage permission. */
    fun importSubtitles(uri: Uri, view: ProjectView?) {
        val now = _ui.value
        if (now.step != CaptionsStep.Setup || now.importing) return
        val captured = CaptionSource.capture(view, now.clipId) ?: return
        _ui.update { it.copy(importing = true, error = null) }
        viewModelScope.launch {
            try {
                val parsed = withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    resolver.openInputStream(uri)?.use { MobileSubtitleFile.read(it) }
                        ?: throw java.io.IOException("empty subtitle stream")
                }
                val segments = parsed.map { CaptionSegment(it.start, it.end, it.text) }
                if (segments.isEmpty()) {
                    _ui.update { it.copy(importing = false, error = api.locale.text("captions.noSubtitlesInFile")) }
                } else {
                    source = captured
                    importedPlaybackTime = true
                    _ui.update { it.copy(importing = false, step = CaptionsStep.Review, segments = segments) }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                _ui.update { it.copy(importing = false, error = api.locale.text("captions.couldNotReadSubtitles",
                    error.message ?: api.locale.text("bkcut.mobile.operationFailed"))) }
            }
        }
    }

    /** Only a verified native receipt clears the editable recognition draft. */
    fun place(editor: EditorViewModel, done: () -> Unit) {
        val now = _ui.value
        val captured = source ?: return
        if (now.step != CaptionsStep.Review || now.placing) return
        val segments = now.segments.mapNotNull { segment ->
            MobileSubtitleFile.fit(MobileSubtitleFile.Cue(segment.start, segment.end, segment.text),
                captured.duration, captured.speed, importedPlaybackTime)
                ?.let { segment.copy(start = it.start, end = it.end, text = it.text) }
        }
        if (segments.isEmpty()) {
            _ui.update { it.copy(error = api.locale.text("captions.nothingToCaptionYet")) }
            return
        }
        _ui.update { it.copy(placing = true, error = null) }
        editor.placeCaptionTrack(captured, segments, now.placement, now.size,
            autoLayout = !importedPlaybackTime,
            onSuccess = {
                source = null
                _ui.update { it.copy(step = CaptionsStep.Setup, segments = emptyList(), placing = false) }
                done()
            },
            onFailure = { message ->
                val locale = api.locale.code
                val row = Regex("caption (\\d+):").find(message)?.groupValues?.getOrNull(1)
                val explain = if (message.contains("caption exceeds two lines")) when (locale) {
                    "zh-Hans" -> (row?.let { "第${it}条字幕超出两行。" } ?: "有字幕超出两行。") +
                        "请缩短该条字幕，或选择较小字号，再添加。"
                    "zh-Hant" -> (row?.let { "第${it}條字幕超出兩行。" } ?: "有字幕超出兩行。") +
                        "請縮短該條字幕，或選擇較小字號，再新增。"
                    else -> message
                } else message
                _ui.update { it.copy(placing = false, error = explain) }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CaptionsSheet(captions: CaptionsViewModel, editor: EditorViewModel, preferClip: String?, onDismiss: () -> Unit) {
    val locale = app.concat.editor.settings.LocalMobileLocale.current
    val ui by captions.ui.collectAsStateWithLifecycle()
    val editorUi by editor.ui.collectAsStateWithLifecycle()
    val store = editor.models
    val models by store.state.collectAsStateWithLifecycle()
    val view = editorUi.view
    val sound: List<Clip> = view?.clips?.filter { it.kind.hasSound } ?: emptyList()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) captions.importSubtitles(uri, view)
    }
    // English-only weights must never silently become the Chinese/default-auto model.
    val localChinese = "paraformer-zh-timed-int8"
    val transcribers = models.info.transcribers.filter {
        (!it.englishOnly || ui.language == "en") &&
            (it.id != localChinese || ui.language in listOf(null, "auto", "zh", "en"))
    }.sortedWith(compareBy({ if (ui.language == "zh") when (it.id) {
        localChinese -> 0; "small" -> 1; "base" -> 2; "tiny" -> 3; else -> 4
    } else 0 }, { it.sizeBytes }))

    LaunchedEffect(Unit) { store.refresh() }
    LaunchedEffect(preferClip, sound.size) {
        val wanted = preferClip?.takeIf { id -> sound.any { it.id == id } } ?: ui.clipId?.takeIf { id -> sound.any { it.id == id } }
        (wanted ?: sound.firstOrNull()?.id)?.let(captions::chooseClip)
    }
    LaunchedEffect(transcribers, ui.language, ui.step) {
        if (ui.step == CaptionsStep.Setup && transcribers.none { it.id == ui.model && it.downloaded }) {
            val preferred = if (ui.language == "zh")
                listOf(localChinese, "small", "base", "tiny").firstNotNullOfOrNull { id ->
                    transcribers.firstOrNull { it.id == id && it.downloaded }
                } else null
            (preferred ?: transcribers.firstOrNull { it.downloaded })?.let { captions.chooseModel(it.id) }
        }
    }

    ToolPanel(app.concat.editor.settings.LocalMobileLocale.current.text("mediaPane.autoCaptions"),
        onClose = { if (!ui.placing && !ui.importing) onDismiss() }, scroll = false,
        padding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        actions = {
            // The review list can be taller than the entire timeline panel.
            // Put the commit action in the fixed header, never below that list.
            if (ui.step == CaptionsStep.Review) Button(
                onClick = { captions.place(editor, onDismiss) },
                enabled = !ui.placing && !editorUi.busy && ui.segments.any { it.text.isNotBlank() },
            ) { Text(locale.text("captions.addCaptions")) }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
            when (ui.step) {
                CaptionsStep.Setup -> Column(
                    Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (sound.isEmpty()) {
                        SectionLabel(locale.text("bkcut.mobile.captionsNeedSpeech"))
                    } else {
                        SectionLabel(locale.text("bkcut.mobile.clip"))
                        ChoiceChips(sound.map { it.id }, ui.clipId ?: "", { id ->
                            val clip = sound.first { it.id == id }
                            locale.text("bkcut.mobile.clipAtTime", clip.name.ifBlank { locale.clipKindText(clip.kind.name) }.take(18), timecode(clip.start, view?.fps ?: 30.0))
                        }, captions::chooseClip)
                    }
                    OutlinedButton(
                        onClick = { picker.launch(arrayOf("*/*")) },
                        enabled = !ui.importing && ui.clipId != null && sound.any { it.id == ui.clipId },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(locale.text("captions.importSrt")) }
                    SectionLabel(app.concat.editor.settings.LocalMobileLocale.current.text("captions.language"))
                    ChoiceChips(CAPTION_LANGUAGES, ui.language, { code ->
                        if (code == null) locale.text("common.auto")
                        else java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale.forLanguageTag(locale.code))
                    }, captions::chooseLanguage)
                    SectionLabel(locale.text("bkcut.mobile.speechModel"))
                    ModelPicker(transcribers, ui.model, models.downloads, { captions.chooseModel(it.id) }, store::download)
                    SectionLabel(app.concat.editor.settings.LocalMobileLocale.current.text("captions.placement"))
                    ChoiceChips(listOf("top", "middle", "bottom"), ui.placement, { locale.captionPlacementText(it) }, captions::choosePlacement)
                    SectionLabel(app.concat.editor.settings.LocalMobileLocale.current.text("common.size"))
                    ChoiceChips(listOf("small", "medium", "large"), ui.size, { when (it) { "small" -> locale.text("common.small"); "medium" -> locale.text("common.medium"); else -> locale.text("common.large") } }, captions::chooseSize)
                    Button(
                        onClick = { captions.transcribe(view) },
                        enabled = !ui.importing && sound.any { it.id == ui.clipId } &&
                            transcribers.any { it.id == ui.model && it.downloaded },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(locale.text("captions.transcribeClipVoice")) }
                }
                CaptionsStep.Hearing -> {
                    JobProgress(locale.captionStageText(ui.stage), ui.fraction)
                    SectionLabel(locale.text("bkcut.mobile.continuesAfterPanelClose"))
                    OutlinedButton(onClick = captions::cancel, modifier = Modifier.fillMaxWidth()) { Text(app.concat.editor.settings.LocalMobileLocale.current.text("common.cancel")) }
                }
                CaptionsStep.Review -> {
                    SectionLabel(locale.text("bkcut.mobile.captionsDetected", ui.segments.size.toString()))
                    ChoiceChips(listOf("small", "medium", "large"), ui.size, { when (it) {
                        "small" -> locale.text("common.small"); "medium" -> locale.text("common.medium"); else -> locale.text("common.large")
                    } }, { if (!ui.placing) captions.chooseSize(it) })
                    OutlinedButton(onClick = captions::discard, enabled = !ui.placing,
                        modifier = Modifier.fillMaxWidth()) { Text(locale.text("bkcut.mobile.discard")) }
                    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        itemsIndexed(ui.segments) { index, segment ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    timecode(segment.start, view?.fps ?: 30.0),
                                    color = Palette.muted,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(end = 8.dp),
                                )
                                OutlinedTextField(
                                    value = segment.text,
                                    onValueChange = { captions.editSegment(index, it) },
                                    enabled = !ui.placing,
                                    modifier = Modifier.weight(1f),
                                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                                    maxLines = 3,
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.navigationBarsPadding().padding(bottom = 8.dp))
        }
    }
}

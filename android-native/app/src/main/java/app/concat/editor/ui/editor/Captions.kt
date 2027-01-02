// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import app.concat.editor.settings.captionModelChoice
import app.concat.editor.settings.autoCaptionReview
import app.concat.editor.settings.DEFAULT_CAPTION_REVIEW
import android.app.Application
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.graphics.BitmapFactory
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import app.concat.editor.R
import app.concat.editor.api.CaptionSegment
import app.concat.editor.api.CaptionStyleCard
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

/** The languages offered; null is "find it by ear". */
val CAPTION_LANGUAGES: List<String?> = listOf(
    null, "en", "es", "fr", "de", "pt", "it", "nl", "ar", "hi", "ur", "tr", "ru", "ja", "ko", "zh",
)

@Composable
internal fun CaptionLineLimit(value: Int, change: (Int) -> Unit) {
    val locale = app.concat.editor.settings.LocalMobileLocale.current
    app.concat.editor.ui.components.ValueSlider(
        locale.text("textPanel.captionLineChars"), value.toFloat(), 6f..24f,
        { it.roundToInt().toString() }, { change(it.roundToInt()) }, steps = 17,
    )
}

@Composable
internal fun CaptionToggle(key: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(app.concat.editor.settings.LocalMobileLocale.current.text(key), Modifier.weight(1f), color = ConcatColors.fg)
        androidx.compose.material3.Switch(checked = checked, onCheckedChange = change)
    }
}

@Composable
internal fun AutoCaptionReviewToggle(enabled: Boolean, change: (Boolean) -> Unit) {
    CaptionToggle("textPanel.captionSemantic", enabled, change)
    if (enabled) Text("已配置 AI 时自动检查中文断点，每处仅发送左右各最多 6 个汉字，最多移动 2 字。可能产生模型费用。未配置或调用失败时自动跳过。",
        color = ConcatColors.fgMuted, fontSize = 12.sp)
}

// Preserve an isolated decimal point until the shared engine can validate
// both adjacent intervals. The original text is also needed for ".3%" and "6.".
internal fun reviewCaptions(raw: List<CaptionSegment>, ui: CaptionsUi): List<CaptionSegment> {
    val auto = ui.style == "concat.classic" && ui.layout == "style"
    return raw.mapIndexedNotNull { i, segment ->
        val text = segment.text.trim()
        val decimal = auto && ui.protectNumbers && (text == "." || text == "．") &&
            raw.getOrNull(i - 1)?.text?.trimEnd()?.lastOrNull()?.isDigit() == true &&
            raw.getOrNull(i + 1)?.text?.trimStart()?.firstOrNull()?.isDigit() == true
        val display = if (decimal || (auto && !ui.hidePunctuation)) text else CaptionDisplayText.clean(text)
        if (display.isBlank()) null else segment.copy(text = display, originalText = segment.text)
    }
}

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

/** The built-in caption styles' names here, by the key the engine gives; a hub-made style brings its own. */
private val CAPTION_STYLE_NAMES: Map<String, Int> = mapOf(
    "captionStyle.classic" to R.string.captionStyle_classic, "captionStyle.highlight" to R.string.captionStyle_highlight,
    "captionStyle.box" to R.string.captionStyle_box, "captionStyle.pop" to R.string.captionStyle_pop,
    "captionStyle.subtle" to R.string.captionStyle_subtle, "captionStyle.karaoke" to R.string.captionStyle_karaoke,
    "captionStyle.flash" to R.string.captionStyle_flash,
)

/** Words on screen: the style's own layout, or one of three laid over it, as `captions.place`'s `layout`. */
val CAPTION_LAYOUTS: List<Pair<String, Int>> = listOf(
    "style" to R.string.captions_asTheStyle, "short" to R.string.captions_splitShort,
    "twoLines" to R.string.captions_splitTwoLines, "oneWord" to R.string.captions_splitOneWord,
)

/** The layout a words-on-screen choice lays over the style's; null keeps the style's. */
fun captionLayout(choice: String): JSONObject? = when (choice) {
    "short" -> JSONObject().put("charsPerLine", 32).put("linesPerScreen", 1).put("wordsPerLine", 0)
    "twoLines" -> JSONObject().put("charsPerLine", 42).put("linesPerScreen", 2).put("wordsPerLine", 0)
    "oneWord" -> JSONObject().put("charsPerLine", 32).put("linesPerScreen", 1).put("wordsPerLine", 1)
    else -> null
}

data class CaptionsUi(
    val step: CaptionsStep = CaptionsStep.Setup,
    val clipId: String? = null,
    val model: String? = null,
    val language: String? = null,
    val placement: String = "bottom",
    val size: String = "medium",
    val layout: String = "style",
    val lineChars: Int = 12,
    val hidePunctuation: Boolean = true,
    val protectNumbers: Boolean = true,
    val semantic: Boolean = DEFAULT_CAPTION_REVIEW,
    val boundaryReport: String? = null,
    val suggestedLines: Set<Int> = emptySet(),
    val style: String = "concat.classic",
    val styles: List<CaptionStyleCard> = emptyList(),
    val stage: String = "",
    val fraction: Float = 0f,
    val segments: List<CaptionSegment> = emptyList(),
    val error: String? = null,
    val placing: Boolean = false,
    val importing: Boolean = false,
)

internal fun JobTracker.stopCaptionJob(): String? = job.also { stop() }

internal fun CaptionsUi.resized(limit: Int): CaptionsUi {
    val cap = limit.coerceIn(6, 24)
    if (placing || cap == lineChars) return this
    if (suggestedLines.isEmpty()) return copy(lineChars = cap)
    return copy(lineChars = cap, suggestedLines = emptySet(), boundaryReport = null,
        segments = segments.mapIndexed { index, cue ->
            if (index in suggestedLines) cue.copy(text = cue.text.replace("\n", "")) else cue
        })
}

/**
 * Captions for one project: `captions.transcribe` as a job, its words
 * held for correcting, then `captions.place` through the editor, one undo
 * step. The job outlives the sheet: close it while hearing and open it
 * again to find it still going.
 */
class CaptionsViewModel(application: Application, private val path: String) : AndroidViewModel(application) {
    private val api = application.concat.api
    private var boundaryJob: kotlinx.coroutines.Job? = null
    private val _ui = MutableStateFlow(CaptionsUi(
        model = application.captionModelChoice,
        semantic = application.autoCaptionReview,
        language = if (api.locale.code.startsWith("zh", ignoreCase = true)) "zh" else null,
    ))
    private var source: CaptionSource? = null
    var importedPlaybackTime = false
        private set
    private var requestEpoch = 0L
    val ui: StateFlow<CaptionsUi> = _ui
    private val tracker = JobTracker("captions", ::handle)

    init {
        viewModelScope.launch { api.rawEvents.collect { tracker.offer(it) } }
        viewModelScope.launch {
            val language = getApplication<Application>().resources.configuration.locales[0].toLanguageTag()
            val styles = runCatching { api.captionStyles(language) }.getOrDefault(emptyList())
            _ui.update { it.copy(styles = styles) }
        }
    }

    private fun handle(event: JSONObject) {
        when (event.optString("event")) {
            "captions.progress" -> _ui.update { it.copy(stage = event.optString("stage"), fraction = event.optDouble("fraction", 0.0).toFloat()) }
            "captions.done" -> {
                tracker.stop()
                val options = _ui.value
                val segments = reviewCaptions(CaptionSegment.list(event.optJSONArray("segments")), options)
                if (segments.isNotEmpty() && options.semantic && options.style == "concat.classic" && options.layout == "style") {
                    val epoch = requestEpoch
                    boundaryJob = viewModelScope.launch {
                        val result = automaticCaptionReview(options.semantic, api::request, segments,
                            options.lineChars, { app.concat.editor.settings.SubtitleRules.read(getApplication<Application>()) }) {
                            _ui.update { it.copy(stage = "boundaries") }
                        }
                        if (epoch == requestEpoch) _ui.update { it.copy(step = CaptionsStep.Review,
                            segments = result.first, boundaryReport = result.second, error = null,
                            suggestedLines = result.first.indices.filterTo(mutableSetOf()) { i ->
                                '\n' in result.first[i].text && result.first[i].text != segments[i].text
                            }) }
                    }
                } else {
                    _ui.update {
                        it.copy(
                            step = if (segments.isEmpty()) CaptionsStep.Setup else CaptionsStep.Review,
                            segments = segments, boundaryReport = null, suggestedLines = emptySet(),
                            error = if (segments.isEmpty()) api.locale.text("captions.nothingSaidClip") else null,
                        )
                    }
                }
            }
            "captions.failed" -> {
                tracker.stop()
                _ui.update { it.copy(step = CaptionsStep.Setup, error = if (event.wasCancelled()) null else event.errorMessage(api.locale)) }
            }
        }
    }

    private fun t(@StringRes id: Int): String = getApplication<Application>().getString(id)

    fun chooseClip(id: String) = _ui.update {
        if (it.step == CaptionsStep.Setup && !it.importing) it.copy(clipId = id) else it
    }
    fun chooseModel(id: String, explicit: Boolean = false) {
        if (explicit) getApplication<Application>().captionModelChoice = id
        _ui.update { it.copy(model = id) }
    }
    fun chooseLanguage(code: String?) = _ui.update { it.copy(language = code) }
    fun choosePlacement(value: String) = _ui.update { it.copy(placement = value) }
    fun chooseSize(value: String) = _ui.update { it.copy(size = value) }
    fun lineChars(value: Int) = _ui.update { it.resized(value) }
    fun hidePunctuation(value: Boolean) = _ui.update { it.copy(hidePunctuation = value) }
    fun semantic(value: Boolean) {
        getApplication<Application>().autoCaptionReview = value
        _ui.update { it.copy(semantic = value) }
    }
    fun protectNumbers(value: Boolean) = _ui.update { it.copy(protectNumbers = value) }
    fun chooseLayout(value: String) = _ui.update { it.copy(layout = value) }
    fun chooseStyle(value: String) = _ui.update { it.copy(style = value) }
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
        // Stop delivery before suspending. A queued done event must never
        // start a model request after cancellation or replace the next draft.
        requestEpoch++
        val job = tracker.stopCaptionJob()
        boundaryJob?.cancel()
        _ui.update { it.copy(step = CaptionsStep.Setup) }
        if (job != null) viewModelScope.launch {
            try {
                api.captionsCancel(job)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // The native job may already have finished.
            }
        }
    }

    fun editSegment(index: Int, text: String) = _ui.update { ui ->
        if (ui.placing) ui else ui.copy(suggestedLines = ui.suggestedLines - index, segments = ui.segments.mapIndexed { i, segment ->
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
                    _ui.update { it.copy(importing = false, step = CaptionsStep.Review, segments = segments, boundaryReport = null, suggestedLines = emptySet()) }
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
        val automatic = !importedPlaybackTime && now.style == "concat.classic" && now.layout == "style"
        val layout = if (automatic) JSONObject().put("charsPerLine", now.lineChars)
            .put("protectNumbers", now.protectNumbers).put("hidePunctuation", now.hidePunctuation)
            else captionLayout(now.layout)
        editor.placeCaptionTrack(captured, segments, now.placement, now.size,
            autoLayout = automatic, style = now.style, layout = layout,
            onSuccess = {
                source = null
                _ui.update { it.copy(step = CaptionsStep.Setup, segments = emptyList(), placing = false) }
                done()
            },
            onFailure = { message ->
                val locale = api.locale.code
                val row = Regex("caption (\\d+):").find(message)?.groupValues?.getOrNull(1)
                val explain = if (message.contains("caption exceeds")) when (locale) {
                    "zh-Hans" -> (row?.let { "第${it}条字幕超出可用行数。" } ?: "有字幕超出可用行数。") +
                        "请增加每行字数、缩短该条字幕或选择较小字号，再添加。"
                    "zh-Hant" -> (row?.let { "第${it}條字幕超出可用行數。" } ?: "有字幕超出可用行數。") +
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
    val sense = "sensevoice-small-int8"
    val transcribers = models.info.transcribers.filter {
        (!it.englishOnly || ui.language == "en") &&
            (it.id !in listOf(localChinese, sense) || ui.language in listOf(null, "auto", "zh", "en"))
    }.sortedWith(compareBy({ if (ui.language == "zh") when (it.id) {
        localChinese -> 0; sense -> 1; "small" -> 2; "base" -> 3; "tiny" -> 4; else -> 5
    } else 0 }, { it.sizeBytes }))

    // Timeline timestamps are absolute. Clip imports go through review above.
    val pickSubtitles = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            editor.importSubtitles(uri, ui.placement, ui.size)
            onDismiss()
        }
    }
    var network by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    // A new sheet follows the editor selection. Navigating inside the sheet
    // or returning from device settings preserves the user's explicit choice.
    var initialized by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val ids=sound.map { it.id }
    LaunchedEffect(ids,ui.step) {
        if (!initialized && ui.step==CaptionsStep.Setup && ids.isNotEmpty()) {
            app.concat.editor.generation.initialCaptionClip(ids,preferClip,ui.clipId)?.let(captions::chooseClip)
            initialized=true
        }
    }
    if (network) {
        ToolPanel("网络生成 · 语音识别", onClose = onDismiss, scroll = false) {
            app.concat.editor.generation.NetworkPane({ network=false }, editor,
                clip = ui.clipId?.takeIf { initialized && it in ids },
                autoReview = ui.semantic, changeAutoReview = captions::semantic) {
                SectionLabel(locale.text("bkcut.mobile.clip"))
                ChoiceChips(sound.map { it.id }, ui.clipId ?: "", { id ->
                    val clip = sound.first { it.id == id }
                    locale.text("bkcut.mobile.clipAtTime",clip.name.take(18),timecode(clip.start,view?.fps ?: 30.0))
                }, captions::chooseClip)
            }
        }
        return
    }
    LaunchedEffect(Unit) { store.refreshModels() }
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
            when (ui.step) {
                CaptionsStep.Setup -> Column(
                    Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ui.error?.let { Text(it, color = ConcatColors.warn, fontSize = 12.sp) }
                    if (sound.isEmpty()) {
                        SectionLabel(locale.text("bkcut.mobile.captionsNeedSpeech"))
                    } else {
                        SectionLabel(locale.text("bkcut.mobile.clip"))
                        ChoiceChips(sound.map { it.id }, ui.clipId ?: "", { id ->
                            val clip = sound.first { it.id == id }
                            locale.text("bkcut.mobile.clipAtTime", clip.name.ifBlank { locale.clipKindText(clip.kind.name) }.take(18), timecode(clip.start, view?.fps ?: 30.0))
                        }, captions::chooseClip)
                    }
                    SectionLabel(locale.text("captions.importSrt"))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { picker.launch(arrayOf("*/*")) },
                            enabled = !ui.importing && !editorUi.busy && sound.any { it.id == ui.clipId },
                            modifier = Modifier.weight(1f),
                        ) { Text(locale.text("bkcut.mobile.clip")) }
                        OutlinedButton(
                            onClick = { pickSubtitles.launch(arrayOf("*/*")) },
                            enabled = !ui.importing && !editorUi.busy && view != null,
                            modifier = Modifier.weight(1f),
                        ) { Text(locale.text("paneSwitcher.timeline")) }
                    }
                    SectionLabel(app.concat.editor.settings.LocalMobileLocale.current.text("captions.language"))
                    ChoiceChips(CAPTION_LANGUAGES, ui.language, { code ->
                        if (code == null) locale.text("common.auto")
                        else java.util.Locale.forLanguageTag(code).getDisplayLanguage(java.util.Locale.forLanguageTag(locale.code))
                    }, captions::chooseLanguage)
                    SectionLabel(stringResource(R.string.textPanel_style))
                    CaptionStyleCards(ui.styles, ui.style, captions::chooseStyle)
                    SectionLabel(stringResource(R.string.captions_wordsOnScreen))
                    ChoiceChips(CAPTION_LAYOUTS, CAPTION_LAYOUTS.first { it.first == ui.layout }, { stringResource(it.second) }) { captions.chooseLayout(it.first) }
                    if (ui.style == "concat.classic" && ui.layout == "style") {
                        CaptionLineLimit(ui.lineChars, captions::lineChars)
                        CaptionToggle("textPanel.captionHidePunctuation", ui.hidePunctuation, captions::hidePunctuation)
                        CaptionToggle("textPanel.captionProtectNumbers", ui.protectNumbers, captions::protectNumbers)
                        AutoCaptionReviewToggle(ui.semantic, captions::semantic)
                    }
                    SectionLabel(locale.text("bkcut.mobile.speechModel"))
                    OutlinedButton(onClick = { network=true }, enabled = !ui.importing, modifier=Modifier.fillMaxWidth()) {
                        Text("网络生成 · 局域网电脑")
                    }
                    ModelPicker(transcribers, ui.model, models.downloads, { captions.chooseModel(it.id, explicit = true) }, store::download)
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
                    JobProgress(if (ui.stage == "boundaries") "正在检查字幕断点" else locale.captionStageText(ui.stage), ui.fraction)
                    SectionLabel(locale.text("bkcut.mobile.continuesAfterPanelClose"))
                    OutlinedButton(onClick = captions::cancel, modifier = Modifier.fillMaxWidth()) { Text(app.concat.editor.settings.LocalMobileLocale.current.text("common.cancel")) }
                }
                CaptionsStep.Review -> {
                    // Keep all review controls scrollable. On short screens fixed
                    // controls used to leave zero height for the editable cues.
                    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ui.error?.let { error -> item { Text(error, color = ConcatColors.warn, fontSize = 12.sp) } }
                        item { SectionLabel(locale.text("bkcut.mobile.captionsDetected", ui.segments.size.toString())) }
                        if (!captions.importedPlaybackTime && ui.style == "concat.classic" && ui.layout == "style") {
                            item { CaptionLineLimit(ui.lineChars, captions::lineChars) }
                        }
                        ui.boundaryReport?.let { report -> item { Text(report, color = ConcatColors.fgMuted, fontSize = 12.sp) } }
                        item {
                            ChoiceChips(listOf("small", "medium", "large"), ui.size, { when (it) {
                                "small" -> locale.text("common.small"); "medium" -> locale.text("common.medium"); else -> locale.text("common.large")
                            } }, { if (!ui.placing) captions.chooseSize(it) })
                        }
                        item {
                            OutlinedButton(onClick = captions::discard, enabled = !ui.placing,
                                modifier = Modifier.fillMaxWidth()) { Text(locale.text("bkcut.mobile.discard")) }
                        }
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

/**
 * The caption styles as cards: each the engine's own picture of the style,
 * so what is picked here is what the video shows.
 */
@Composable
private fun CaptionStyleCards(styles: List<CaptionStyleCard>, picked: String, onPick: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (style in styles) {
            val chosen = style.id == picked
            Column(
                Modifier.width(128.dp).clip(RoundedCornerShape(10.dp)).clickable { onPick(style.id) },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val frame = Modifier.width(128.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp))
                    .border(if (chosen) 2.dp else 1.dp, if (chosen) ConcatColors.accent else ConcatColors.line, RoundedCornerShape(10.dp))
                CaptionCardPicture(style, playing = chosen, modifier = frame)
                Text(
                    style.nameKey?.let(CAPTION_STYLE_NAMES::get)?.let { stringResource(it) } ?: style.name,
                    color = if (chosen) ConcatColors.fg else ConcatColors.fgMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/**
 * A caption style's card: the engine's still of it, and while [playing] its
 * line said word by word, each word coming in as the style brings it - the
 * same curves the engine moves a caption's words by, so the card moves as
 * the captions will.
 */
@Composable
private fun CaptionCardPicture(style: CaptionStyleCard, playing: Boolean, modifier: Modifier) {
    val still = remember(style.preview) { style.preview?.let { BitmapFactory.decodeFile(it)?.asImageBitmap() } }
    val frames = remember(style.frames) {
        style.frames.map { frame ->
            Triple(
                BitmapFactory.decodeFile(frame.base)?.asImageBitmap(),
                frame.word?.let { BitmapFactory.decodeFile(it)?.asImageBitmap() },
                frame.focus,
            )
        }
    }
    var step by remember { mutableIntStateOf(0) }
    val progress = remember { Animatable(1f) }
    LaunchedEffect(playing, frames) {
        step = 0
        if (!playing || frames.isEmpty()) return@LaunchedEffect
        while (true) {
            progress.snapTo(0f)
            launch {
                progress.animateTo(1f, tween((maxOf(style.motionSeconds, 0.22) * 1000).toInt(), easing = LinearEasing))
            }
            delay(520)
            step = (step + 1) % frames.size
        }
    }
    val now = frames.getOrNull(step)?.takeIf { playing }
    val base = now?.first ?: still
    Box(modifier.background(ConcatColors.launchRaised)) {
        if (base != null) {
            Image(base, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        }
        val word = now?.second
        val focus = now?.third
        if (word != null && focus != null && focus.size == 4) {
            val p = progress.value
            val motion = style.motion
            fun easeOut(x: Float) = 1 - (1 - x) * (1 - x)
            fun easeIn(x: Float) = x * x
            fun ease(x: Float) = x * x * (3 - 2 * x)
            val grow = if (motion != "pop") 1f
                else if (p < 0.6f) 0.7f + 0.38f * easeOut(p / 0.6f)
                else 1.08f - 0.08f * ease((p - 0.6f) / 0.4f)
            val drop = when (motion) {
                "bounce" -> when {
                    p < 0.5f -> -0.45f * (1 - easeIn(p / 0.5f))
                    p < 0.75f -> -0.135f * easeOut((p - 0.5f) / 0.25f)
                    else -> -0.135f * (1 - easeIn((p - 0.75f) / 0.25f))
                }
                "rise" -> 0.35f * (1 - easeOut(p))
                else -> 0f
            }
            val shown = if (motion == "rise" || motion == "fade") easeOut(p) else 1f
            Image(
                word,
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = grow
                    scaleY = grow
                    transformOrigin = TransformOrigin(focus[0] + focus[2] / 2, focus[1] + focus[3] / 2)
                    translationY = drop * focus[3] * size.height
                    alpha = shown
                },
            )
        }
    }
}

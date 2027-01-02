// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.ui.editor

import android.app.Application
import androidx.annotation.StringRes
import app.concat.editor.R
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import android.view.Surface
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.concat.editor.generation.*
import app.concat.editor.api.AppliedEffect
import app.concat.editor.api.ApiException
import app.concat.editor.api.Clip
import app.concat.editor.api.ClipBounds
import app.concat.editor.api.CaptionSegment
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.api.JobTracker
import app.concat.editor.api.ProjectView
import app.concat.editor.api.ShapeCard
import app.concat.editor.api.clipBounds
import app.concat.editor.api.errorMessage
import app.concat.editor.api.wasCancelled
import app.concat.editor.concat
import app.concat.editor.engine.PreviewBridge
import app.concat.editor.engine.PreviewSurfaceCoordinator
import app.concat.editor.export.ExportChoice
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import app.concat.editor.settings.SubtitleRules
import app.concat.editor.ui.material.videoStudy
import app.concat.editor.ui.material.cancelStudy
import app.concat.editor.ui.material.selectedShots
import app.concat.editor.ui.material.sourceShots
import app.concat.editor.ui.material.splitBatch
import app.concat.editor.ui.material.verifyVideo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Only a native refusal proves the bin did not acquire the take. A lost reply
// or cancellation can happen after a successful import, so retain it then.
internal suspend fun <T> importSpeechTake(pending: File, target: File, add: suspend () -> T): T {
    try {
        java.nio.file.Files.move(pending.toPath(), target.toPath())
    } catch (error: IOException) {
        pending.delete()
        throw error
    }
    return try {
        add()
    } catch (error: ApiException) {
        target.delete()
        throw error
    }
}

data class EditorUi(
    val view: ProjectView? = null,
    val selected: String? = null,
    val controlsRevision: Long = 0,
    /** Caption edits are linked by default for each timeline and lane in this session. */
    val singleCaptionEdits: Set<Pair<String, String>> = emptySet(),
    val position: Double = 0.0,
    val playing: Boolean = false,
    val playPending: Boolean = false,
    val previewReady: Boolean = false,
    val previewFailed: Boolean = false,
    /** The preview draws the slower way: the phone's graphics failed under it. */
    val previewSlower: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
    /** The clip a reverse is being written for, and how far it is (0..1). */
    val reversing: Pair<String, Float>? = null,
    /** Each title's and shape's block as the engine painted it, for the transform box. */
    val bounds: Map<String, ClipBounds> = emptyMap(),
    /** The Stickers page's cards, once the engine has said them. */
    val stickers: List<ShapeCard> = emptyList(),
    /** The cover the project names, painted; none while it names none (the timeline shows its first frame). */
    val cover: Bitmap? = null,
) {
    fun captionsLinked(trackId: String): Boolean =
        view != null && (view.timelineId to trackId) !in singleCaptionEdits

    fun withCaptionsLinked(trackId: String, linked: Boolean): EditorUi {
        val project = view ?: return this
        if (project.tracks.none { it.id == trackId && it.captions != null }) return this
        val key = project.timelineId to trackId
        return copy(singleCaptionEdits = if (linked) singleCaptionEdits - key else singleCaptionEdits + key)
    }
}

/**
 * One open project: its state as the API last replied, the playhead, the
 * selection and the preview. Every edit is `edit.apply` (or undo/redo),
 * then `preview.refresh()`, and the reply is the new state, so the screen
 * never guesses. Engine calls run on the IO dispatcher, one edit at a time.
 */
class EditorViewModel(application: Application, val path: String) : AndroidViewModel(application) {
    private val app = application.concat
    private val api = app.api
    private val _ui = MutableStateFlow(EditorUi())
    val ui: StateFlow<EditorUi> = _ui
    private val copyStore = lazy { ProjectCopies(path, viewModelScope) }
    internal val copies by copyStore
    // Both copy pickers belong to this open project. Closing one must not lose typed text.
    internal val quickCopyDraft = androidx.compose.runtime.mutableStateOf("")
    internal var initialTitle: JSONObject? = null
        private set
    val exports get() = app.exports
    val models get() = app.models

    @Volatile private var preview: PreviewBridge? = null
    private val previewState = Any()
    private val surfaces = PreviewSurfaceCoordinator<Surface> { error ->
        Log.w(TAG, "preview surface operation failed", error)
    }
    private val edits = Mutex()
    private val textPaint = Channel<Unit>(Channel.CONFLATED)
    private var pendingText: TextDraft? = null
    // Only the preview overlay needs to recompose while the text box resizes.
    private val draftBounds = MutableStateFlow<Map<String, ClipBounds>?>(null)
    internal val textPreviewBounds: StateFlow<Map<String, ClipBounds>?> = draftBounds
    // Conflate the desired transport state, not separate play/seek streams:
    // a late seek to the end must never land after a restart from zero.
    private val playback = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var transportRevision = 0L
    private var appliedRevision = 0L
    private var pendingSeek: Double? = null
    @Volatile private var closed = false
    private var closing = false
    /**
     * The app out of sight, from ON_STOP to ON_START: an edit that lands
     * then - one already on its way when the app went - is written as it
     * lands, since nothing else would write it before the process may be
     * frozen or killed. Read and set on the main thread.
     */
    private var hidden = false
    /** The write waiting for the edits to pause; see [saveSoon]. */
    private var saving: Job? = null

    init {
        viewModelScope.launch {
            try {
                val view = api.open(path)
                initialTitle = withContext(Dispatchers.IO) {
                    val file = File(path, ".quick-title.json")
                    if (file.isFile && file.length() in 1..8192) runCatching { JSONObject(file.readText()) }.getOrNull() else null
                }
                _ui.update { it.copy(view = view) }
                // Native Preview::open already refreshes the document. Hold the edit
                // queue until publication so no concurrent edit can miss its refresh.
                val made = edits.withLock {
                    val opened = withContext(Dispatchers.IO) {
                        val created = api.engine.preview(path)
                        var transferred = false
                        try {
                            transferred = surfaces.activate(object : PreviewSurfaceCoordinator.Renderer<Surface> {
                                override fun attach(surface: Surface, width: Int, height: Int) =
                                    created.attachSurface(surface, width, height, MODE)
                                override fun detach() = created.detachSurface()
                                override fun release() {
                                    try { created.pause() } finally { created.release() }
                                }
                            })
                            if (transferred) created else null
                        } finally {
                            // Registration transfers ownership before this cancellable
                            // coroutine returns to the UI. A closed editor rejects it.
                            if (!transferred) created.release()
                        }
                    }
                    synchronized(previewState) { if (!closed) preview = opened }
                    opened
                }
                if (made != null && !closed) {
                    _ui.update { it.copy(previewReady = true) }
                    runPlayback(made)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(playPending = false, previewFailed = true) }
                Log.e(TAG, "could not open $path", error)
                say(error.message ?: api.locale.text("bkcut.mobile.projectOpenFailed"))
            }
        }
        // Never queue a drag's intermediate values behind a slow paint.
        // Publish the bounds of each completed frame, then paint the latest.
        viewModelScope.launch {
            for (signal in textPaint) edits.withLock { paintText(pendingText) }
        }
        // The painted blocks of the titles and shapes, again whenever the
        // project changes, so the transform box sits on what is drawn.
        viewModelScope.launch {
            ui.map { it.view }.distinctUntilChanged().collectLatest { view ->
                if (view == null) return@collectLatest
                try {
                    val bounds = api.bounds(path)
                    _ui.update { it.copy(bounds = bounds) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "clips.bounds failed", error)
                }
            }
        }
        // The cover, painted again when the document names another.
        viewModelScope.launch {
            ui.map { it.view?.cover?.toString() }.distinctUntilChanged().collectLatest { named ->
                if (named == null) {
                    _ui.update { it.copy(cover = null) }
                    return@collectLatest
                }
                try {
                    val file = File(getApplication<Application>().cacheDir, "cover-${path.hashCode()}.png")
                    api.projectCover(path, file.absolutePath, COVER_SIDE, COVER_SIDE)
                    val painted = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(file.absolutePath) }
                    _ui.update { it.copy(cover = painted) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "project.cover failed", error)
                }
            }
        }
        viewModelScope.launch {
            try {
                val cards = api.shapes()
                _ui.update { it.copy(stickers = cards) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "shapes.list failed", error)
            }
        }
        // The playhead, from the engine's clock while it plays.
        viewModelScope.launch {
            while (!closed) {
                val shown = preview
                val revision = transportRevision
                if (shown != null && revision == appliedRevision) {
                    val (at, playing, slower) = withContext(Dispatchers.IO) {
                        Triple(shown.position(), shown.isPlaying(), shown.slower())
                    }
                    synchronized(previewState) {
                        if (!closed && preview === shown && revision == transportRevision) {
                            _ui.update { ui ->
                                // A delayed final frame can leave the preview clock past the end.
                                val end = ui.view?.duration ?: 0.0
                                ui.copy(position = at.coerceIn(0.0, end), playing = playing, previewSlower = slower)
                            }
                        }
                    }
                }
                // Wake immediately on play. A fixed idle/scrub delay can hide
                // most of a short clip's progress. Revisions reject stale reads.
                if (_ui.value.playing) delay(33)
                else withTimeoutOrNull(250) { ui.first { it.playing } }
            }
        }
    }

    // -- the preview's surface, from the SurfaceHolder callbacks (main thread) --

    fun surfaceChanged(surface: Surface, width: Int, height: Int) {
        surfaces.surfaceChanged(surface, width, height)
    }

    fun surfaceDestroyed() {
        // Includes an in-flight attach and its detach before Android reclaims it.
        surfaces.surfaceDestroyed()
    }

    // -- transport --

    fun togglePlay() {
        val state = _ui.value
        if (closed || closing || hidden || state.previewFailed || state.playPending) return
        if (state.playing) return pause()
        _ui.update { it.copy(playPending = true) }
        requestTransport()
    }

    private fun requestTransport() {
        transportRevision++
        playback.trySend(Unit)
    }

    fun pause() {
        _ui.update { it.copy(playing = false, playPending = false) }
        requestTransport()
    }

    private suspend fun runPlayback(shown: PreviewBridge) {
        for (signal in playback) {
            if (closed || preview !== shown) return
            val revision = transportRevision
            if (revision == appliedRevision) continue
            val play = _ui.value.playPending
            val seek = pendingSeek
            try {
                if (play) {
                    // Wait for an import's committed preview and an attached renderer.
                    // An app pause or scrub can supersede this request while waiting.
                    edits.withLock { /* wait for the current refresh */ }
                    val attached = withTimeoutOrNull(10_000) {
                        while (revision == transportRevision && !surfaces.isAttached()) delay(16)
                        surfaces.isAttached()
                    }
                    if (revision != transportRevision || closed || closing || hidden) continue
                    check(attached == true) { "Preview surface unavailable" }
                }
                val playing = withContext(Dispatchers.IO) {
                    if (closed || revision != transportRevision) return@withContext false
                    if (!play && shown.isPlaying()) shown.pause()
                    if (seek != null) shown.seek(seek)
                    // A slow seek may have yielded to ON_PAUSE or a new drag.
                    if (play && !closed && revision == transportRevision) shown.play()
                    shown.isPlaying()
                }
                if (closed || preview !== shown || revision != transportRevision) continue
                pendingSeek = null
                appliedRevision = revision
                _ui.update { it.copy(playing = playing, playPending = false) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (closed || revision != transportRevision) continue
                appliedRevision = revision
                _ui.update { it.copy(playPending = false) }
                Log.w(TAG, "preview transport failed", error)
                say(api.locale.text("bkcut.mobile.operationFailed"))
            }
        }
    }

    /** Move the playhead now, and ask the engine to draw the new frame. */
    fun scrubTo(seconds: Double) {
        val duration = _ui.value.view?.duration ?: 0.0
        val at = seconds.coerceIn(0.0, duration)
        pendingSeek = at
        _ui.update { it.copy(position = at, playing = false, playPending = false) }
        requestTransport()
    }

    /** A fling from a previous gesture must not cancel a newer play tap. */
    fun coastTo(seconds: Double) {
        val state = _ui.value
        if (!state.playing && !state.playPending && !closed && !closing && !hidden) scrubTo(seconds)
    }

    fun select(clipId: String?) = _ui.update { it.copy(selected = clipId) }

    // -- edits --

    private fun change(label: String, resetControls: Boolean = false, keepVisible: String? = null, body: suspend () -> ProjectView?) {
        if (closed || closing) return
        pendingSlider = null
        viewModelScope.launch {
            edits.withLock {
                _ui.update { it.copy(busy = true) }
                try {
                    val view = body()
                    if (view != null) {
                        withContext(Dispatchers.IO) { preview?.refresh() }
                        sliderShown = false
                        val before = _ui.value
                        val seek = if (keepVisible != null && before.selected == keepVisible) {
                            trimmedPlayhead(before.view?.clip(keepVisible), view.clip(keepVisible), before.position)
                        } else null
                        _ui.update { ui ->
                            ui.copy(
                                view = view,
                                controlsRevision = if (resetControls) ui.controlsRevision + 1 else ui.controlsRevision,
                                selected = ui.selected?.takeIf { view.clip(it) != null },
                                position = seek ?: ui.position.coerceAtMost(view.duration),
                            )
                        }
                        if (seek != null) scrubTo(seek)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (sliderShown || resetControls) _ui.update { it.copy(controlsRevision = it.controlsRevision + 1) }
                    Log.w(TAG, "$label failed", error)
                    say(error.message ?: api.locale.text("bkcut.mobile.namedActionFailed", label))
                } finally {
                    // Refused edits must also remove their temporary picture/mix.
                    if (sliderShown) restoreSlider()
                    _ui.update { it.copy(busy = false) }
                    saveSoon()
                }
            }
        }
    }

    /** Only a verified native agent edit receipt triggers this refresh.
     * Reuse the manual edit queue and the original preview update path. */
    fun refreshFromAssistant() = change(api.locale.text("agent.assistant")) { api.get(path) }

    private suspend fun apply(command: JSONObject) = api.apply(path, command)

    /** Commit network results under the normal editor lock. A failed save retries
     * only the save. An ambiguous edit is reconciled against the current project. */
    internal suspend fun placeGeneration(g: Generation, task: JSONObject, automatic: Boolean) = edits.withLock {
        check(!closed && !closing) { "请重新打开原工程" }
        val id = task.taskId()
        val frozen = task.getJSONObject("snapshot")
        val clip = task.str("clip").ifEmpty { null }
        val current = g.snapshot(path, clip)
        check(frozen.sameSource(current)) { "工程、时间线或音频选段已变更，请回原工程核对" }
        if (automatic) check(current.str("session")==frozen.str("session") && path==task.str("path")) {
            "工程已切换，请确认后添加"
        }
        check(task.str("state") in listOf("已接收","待校对","已入库","待核对","待保存"))
        var view = api.get(path)
        var target = task.str("target")
        fun receipt(state: String, key: String, value: String) = g.update(id) {
            it.put("state",state).put(key,value).remove("error")
        }
        _ui.update { it.copy(busy=true) }
        try {
            if (clip==null) {
                val file = File(app.mediaDir,"bk-voice-$id.wav")
                val sha = task.getJSONObject("manifest").getString("sha256")
                withContext(Dispatchers.IO) {
                    if (!file.exists()) {
                        val tmp = File(app.mediaDir,"bk-voice-$id.tmp")
                        g.wave(id).copyTo(tmp,overwrite=true)
                        check(tmp.renameTo(file)) { "无法导入，请检查磁盘空间" }
                    }
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { input ->
                        val buf=ByteArray(32768)
                        while(true) {
                            val n=input.read(buf)
                            if(n<0) break
                            digest.update(buf,0,n)
                        }
                    }
                    check(digest.digest().hex()==sha) { "配音文件已改变，请核对" }
                }
                fun media():String? {
                    val matches=view.media.filter { File(it.path).absolutePath==file.absolutePath }
                    check(matches.size<=1) { "媒体库有多个匹配项，请手动核对" }
                    return matches.singleOrNull()?.id
                }
                if(target.isNotEmpty() && view.clips.none { it.id==target }) {
                    check(!automatic) { "请确认是否补加配音" }
                    target=""
                }
                var mediaId=media()
                if(mediaId==null) {
                    check(target.isEmpty() && view.media.none { it.id==task.str("media") }) {
                        "请核对原工程中的配音片段"
                    }
                    receipt("待核对","file",file.path)
                    view=api.import(path,file.path)
                    mediaId=media() ?: view.createdId ?: error("请核对媒体库中的配音")
                }
                val matches=view.clips.filter { it.mediaId==mediaId }
                if(matches.isEmpty()) {
                    check(target.isEmpty()) { "原片段已移除，请手动核对" }
                    g.update(id) {
                        it.remove("target")
                        it.put("state","已入库").put("media",mediaId).remove("error")
                    }
                    api.save(path)
                    receipt("待核对","intent","place")
                    view=apply(Commands.addClipsInSequence(listOf(mediaId),task.getDouble("at")))
                }
                val placed=view.clips.singleOrNull { it.mediaId==mediaId }
                check(placed!=null && (target.isEmpty() || target==placed.id)) { "请手动核对配音片段" }
                target=placed.id
            } else {
                target=recoverCaptionTrack(task,view.clips).orEmpty()
                if(target.isEmpty()) {
                    check(task.has("payload")) { "校对草稿已到期，请重新识别" }
                    val segments=validatedSegments(task.getJSONObject("payload"),frozen.getJSONObject("source").getDouble("duration"))
                        .filter { it.text.isNotBlank() }
                    check(segments.isNotEmpty()) { "字幕不能为空" }
                    // PlaceCaptions may reuse a visible empty top lane. Verify the new titles, not a new lane.
                    val before=view.clips.filter { it.caption }.map { it.id }
                    g.update(id) {
                        it.remove("target")
                        it.remove("titles")
                        it.put("state","待核对").put("priorCaptions",org.json.JSONArray(before))
                    }
                    view = try {
                        api.captionsPlace(path, clip, segments, "bottom", "medium", "concat.classic",
                            layout = task.captionOptions(), autoLayout = true, replacements = SubtitleRules.read(app).wire())
                    } catch (error: ApiException) {
                        if (error.code != "invalid") throw error
                        g.update(id) { it.resumeCaptionReview(task.str("state"), error.code) }
                        if (error.message.contains("caption exceeds")) {
                            throw IllegalStateException("字幕超过可用行数，请增加每行字数或缩短字幕后重试", error)
                        }
                        throw IllegalStateException(error.message, error)
                    }
                    val added=view.clips.filter { it.caption && it.id !in before }
                    target=added.map { it.trackId }.distinct().singleOrNull() ?: error("请核对新字幕轨")
                    check(view.createdId==null || view.createdId==target) { "字幕轨回执不一致" }
                    g.update(id) {
                        it.put("titles",org.json.JSONArray(added.map { c -> c.id }))
                            .put("state","待保存").put("target",target).remove("error")
                    }
                }
            }
            if(clip==null || task.has("titles"))receipt("待保存","target",target)
            _ui.update { it.copy(view=view) }
            api.save(path)
            val revision=g.snapshot(path,clip).getLong("revision")
            g.update(id) { it.put("state","已保存").put("revision",revision).remove("error") }
            runCatching { withContext(Dispatchers.IO) { preview?.refresh() } }
        } finally { _ui.update { it.copy(busy=false) } }
    }

    /**
     * An edit another screen's model makes (captions placed, a file read
     * aloud): run in turn with every other edit, its reply shown and the
     * preview refreshed, as [change] does.
     */
    fun edit(label: String, body: suspend () -> ProjectView?) = change(label, body = body)

    /** Native caption placement is a single undoable operation. Publish the
     * committed document first; a preview refresh failure cannot turn it into
     * a false failure and tempt the user to place the same subtitles twice. */
    internal fun placeCaptionTrack(
        source: CaptionSource, segments: List<CaptionSegment>, placement: String, size: String,
        autoLayout: Boolean, style: String, layout: JSONObject?,
        onSuccess: () -> Unit, onFailure: (String) -> Unit,
    ) {
        val failed = { api.locale.text("bkcut.mobile.namedActionFailed", api.locale.text("captions.addCaptions")) }
        if (closed || closing) { onFailure(failed()); return }
        viewModelScope.launch {
            edits.withLock {
                _ui.update { it.copy(busy = true) }
                try {
                    val before = api.get(path)
                    if (!source.matches(before)) {
                        onFailure(api.locale.text("captions.clipNoLongerTimeline"))
                        return@withLock
                    }
                    val committed = api.captionsPlace(path, source.clipId, segments, placement, size, style, layout, autoLayout = autoLayout,
                        replacements = SubtitleRules.read(app).wire())
                    saveSoon()
                    val oldTitles = before.clips.mapTo(mutableSetOf()) { it.id }
                    val newIds = committed.clips.filter { it.caption && it.id !in oldTitles }
                        .map { it.trackId }.distinct()
                    val lane = committed.createdId?.takeIf { it in newIds } ?: newIds.singleOrNull()
                    val titles = committed.clips.filter { it.trackId == lane && it.kind == ClipKind.Text }
                    if (titles.isEmpty()) {
                        _ui.update { it.copy(view = committed) }
                        onFailure(failed())
                        return@withLock
                    }
                    val first = titles.minBy { it.start }
                    _ui.update { it.copy(view = committed, selected = first.id,
                        position = first.start.coerceIn(0.0, committed.duration)) }
                    // A failure to paint is separate from the verified native edit.
                    try {
                        withContext(Dispatchers.IO) { preview?.refresh() }
                        scrubTo(first.start)
                    } catch (error: CancellationException) { throw error }
                    catch (error: Exception) { Log.w(TAG, "caption preview refresh failed", error) }
                    say(api.locale.text("captions.addedCaptions", titles.size.toString()))
                    onSuccess()
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    Log.w(TAG, "caption placement failed", error)
                    onFailure(error.message ?: failed())
                } finally { _ui.update { it.copy(busy = false) } }
            }
        }
    }

    /**
     * A clip dragged to [start] on [target]: `moveClips`, or onto a new lane
     * `moveClipsToNewTrack`, which makes the lane and moves the clip in one
     * undo step.
     */
    fun move(clipId: String, start: Double, target: LaneTarget) {
        val at = start.coerceAtLeast(0.0)
        change(api.locale.text("bkcut.mobile.moveClip")) {
            when (target) {
                is LaneTarget.Existing -> apply(Commands.moveClips(listOf(Triple(clipId, at, target.trackId))))
                LaneTarget.NewTop, LaneTarget.NewBottom ->
                    apply(Commands.moveClipsToNewTrack(listOf(clipId to at), bottom = target == LaneTarget.NewBottom))
            }
        }
    }

    /** Commit the trim and any following shot movement as one undoable edit. */
    fun trim(clipId: String, edge: String, delta: Double, ripple: Boolean) {
        change(api.locale.text("bkcut.mobile.trimClip"), keepVisible = clipId) { apply(Commands.trimClip(clipId, edge, delta, ripple)) }
    }

    /** A sound file (read aloud, recorded) into the bin and onto the timeline at [at]. */
    fun placeSound(file: String, at: Double, label: String, onPlaced: (Boolean) -> Unit = {},
                   pendingTake: File? = null): Boolean {
        if (closed || closing) return false
        change(label) {
            var placed = false
            try {
                val after = if (pendingTake == null) api.import(path, file)
                    else importSpeechTake(pendingTake, File(file)) { api.import(path, file) }
                val id = after.createdId ?: after.media.firstOrNull { it.path == file || File(it.path).name == File(file).name }?.id
                    ?: return@change after
                val view = apply(Commands.addClipsInSequence(listOf(id), at))
                view.createdId?.let { created -> _ui.update { it.copy(selected = created) } }
                placed = true
                view
            } finally {
                onPlaced(placed)
            }
        }
        return true
    }

    // -- effects, filters, transitions --

    /**
     * A package from the catalogue onto the selected clip: an effect or a
     * filter at the end of its picture chain (`updateClip` with the whole
     * `videoEffects`), a sound effect at the end of its sound chain
     * (`filters`). A transition is a clip of its own, centred on the cut
     * into the selected clip, or at the playhead with nothing selected.
     */
    // displayName is only an action label; name remains the value saved by native commands.
    fun applyPackage(kind: String, packageId: String, name: String, displayName: String = name) {
        if (kind == "transition") {
            val clip = selectedClip()
            if (clip?.kind == ClipKind.Transition) {
                // A transition clip selected: this one in its place, at its
                // defaults, one undo step. A transition's package is the clip.
                change(api.locale.text("mediaPane.transitions")) {
                    val view = apply(
                        Commands.batch(
                            listOf(
                                Commands.removeClips(listOf(clip.id), ripple = false),
                                Commands.addTransitionClip(packageId, name, clip.start, clip.duration, clip.trackId),
                            ),
                        ),
                    )
                    view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
                    view
                }
                return
            }
            val at = clip?.start ?: _ui.value.position
            val start = (at - 0.5).coerceAtLeast(0.0)
            change(api.locale.text("mediaPane.transitions")) {
                val view = apply(Commands.addTransitionClip(packageId, name, start, duration = 1.0))
                view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
                view
            }
            return
        }
        val clip = selectedClip() ?: return say(api.locale.text("bkcut.mobile.selectClipFirst"))
        val field = if (kind == "audio") "filters" else "videoEffects"
        val chain = (if (kind == "audio") clip.filters else clip.videoEffects).map { it.raw }
        change(displayName) { apply(Commands.setChain(clip.id, field, chain + AppliedEffect.fresh(packageId))) }
    }

    private class SliderDraft(val clipId: String, val soundOnly: Boolean, val command: (Clip) -> JSONObject?)
    private val sliderPaint = Channel<Unit>(Channel.CONFLATED)
    private var pendingSlider: SliderDraft? = null
    private var sliderShown = false

    init {
        viewModelScope.launch {
            for (signal in sliderPaint) edits.withLock {
                if (closed || closing) return@withLock
                val shown = preview ?: return@withLock
                val draft = pendingSlider ?: return@withLock
                val clip = _ui.value.view?.clip(draft.clipId)
                if (clip == null || _ui.value.selected != clip.id) {
                    restoreSlider()
                    return@withLock
                }
                try {
                    sliderShown = true
                    withContext(Dispatchers.IO) {
                        val edit = draft.command(clip) ?: return@withContext
                        val request = JSONObject().put("slider", edit).put("soundOnly", draft.soundOnly)
                        shown.previewDraft(request.toString())
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "slider preview failed", error)
                    restoreSlider()
                }
            }
        }
    }

    private suspend fun restoreSlider() {
        if (!sliderShown) return
        try {
            withContext(Dispatchers.IO) { preview?.refresh() }
            sliderShown = false
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "restoring slider preview failed", error)
        }
    }

    fun cancelSlider() {
        if (pendingSlider == null) return
        pendingSlider = null
        viewModelScope.launch { edits.withLock { restoreSlider() } }
    }

    // Build against the latest committed clip under edits, so back-to-back
    // gestures on separate effects cannot overwrite each other's parameters.
    private fun slider(clipId: String, label: String, commit: Boolean, soundOnly: Boolean = false,
                       command: (Clip) -> JSONObject?) {
        if (closed || closing || clipId != _ui.value.selected) return
        if (commit) {
            change(label) {
                val clip = _ui.value.view?.clip(clipId) ?: return@change null
                command(clip)?.let { apply(it) }
            }
        } else {
            pendingSlider = SliderDraft(clipId, soundOnly, command)
            sliderPaint.trySend(Unit)
        }
    }

    // Only materialize the winning sample, using the current link so a quick
    // follow-up gesture preserves the preceding edit and any keyframes.
    fun setLink(
        clipId: String,
        field: String,
        index: Int,
        packageId: String,
        commit: Boolean,
        update: (AppliedEffect) -> JSONObject,
    ) {
        slider(clipId, field, commit) { clip ->
            if (clip.kind == ClipKind.Transition) return@slider null
            val links = if (field == "filters") clip.filters else clip.videoEffects
            if (links.getOrNull(index)?.id != packageId) return@slider null
            val chain = links.mapIndexed { i, link -> if (i == index) update(link) else link.raw }
            Commands.setChain(clipId, field, chain)
        }
    }

    fun removeLink(clipId: String, field: String, index: Int) {
        val clip = _ui.value.view?.clip(clipId) ?: return
        val chain = (if (field == "filters") clip.filters else clip.videoEffects).map { it.raw }.toMutableList()
        if (index !in chain.indices) return
        chain.removeAt(index)
        change(api.locale.text("common.remove")) { apply(Commands.setChain(clipId, field, chain)) }
    }

    /** Several links off one clip at once, (field, index) each: one undo step. */
    fun removeLinks(clipId: String, links: List<Pair<String, Int>>) {
        val clip = _ui.value.view?.clip(clipId) ?: return
        if (links.isEmpty()) return
        val commands = listOf("videoEffects", "filters").mapNotNull { field ->
            val gone = links.filter { it.first == field }.map { it.second }.toSet()
            if (gone.isEmpty()) return@mapNotNull null
            val chain = (if (field == "filters") clip.filters else clip.videoEffects).map { it.raw }
            Commands.setChain(clipId, field, chain.filterIndexed { i, _ -> i !in gone })
        }
        change(api.locale.text("common.remove")) { apply(if (commands.size == 1) commands[0] else Commands.batch(commands)) }
    }

    fun undo() = change(api.locale.text("phone.undo"), resetControls = true) { api.undo(path) }
    fun redo() = change(api.locale.text("phone.redo"), resetControls = true) { api.redo(path) }

    internal fun cancelVideoSplit(task: String) {
        app.scope.launch { api.cancelStudy(task) }
    }

    internal suspend fun splitSelectedShots(clip: Clip, task: String, committing: () -> Unit) {
        val before = api.get(path)
        val media = checkNotNull(before.mediaOf(clip)) { "请先重新关联视频文件" }
        val file = File(media.path)
        check(!media.placeholder && file.isFile && file.length() > 0) { "请先替换占位素材或重新关联视频文件" }
        val modified = file.lastModified()
        val length = file.length()
        suspend fun checkTarget(view: ProjectView): Boolean {
            check(!closed && !closing && _ui.value.selected == clip.id && view.timelineId == before.timelineId &&
                view.clip(clip.id)?.sameShotSource(clip) == true && view.mediaOf(clip) == media &&
                file.lastModified() == modified && file.length() == length) { "视频已变化，请重新选择" }
            val document = api.request(JSONObject().put("method", "project.document").put("path", path)) as JSONObject
            val source = document.getJSONObject("items").getJSONObject(clip.id)
                .getJSONObject("content").getJSONObject("media")
            check(!source.has("time") || source.optJSONObject("time")?.has("linear") == true) {
                "曲线变速片段暂不支持按镜头分割，请先恢复匀速"
            }
            return (source.optJSONObject("time")?.optJSONObject("linear")?.optJSONObject("speed")?.optInt("num") ?: 1) < 0
        }
        val reverse = checkTarget(before)
        val result = api.videoStudy(media.path, "shots", task, advanced = true)
        currentCoroutineContext().ensureActive()
        val points = clip.shotTimes(result.sourceShots(), reverse)
        require(points.size <= 1023) { "所选片段镜头过多，请先分段再识别" }
        if (points.isEmpty()) {
            say("所选片段内没有检测到镜头切换")
            return
        }
        val batch = Commands.batch(points.asReversed().map { Commands.splitClips(listOf(clip.id), it) })
        edits.withLock {
            val live = api.get(path)
            check(checkTarget(live) == reverse) { "视频方向已变化，请重新选择" }
            currentCoroutineContext().ensureActive()
            committing()
            withContext(NonCancellable) {
                val view = apply(batch)
                val added = view.clips.size - live.clips.size
                try {
                    check(added == points.size && view.matchesShots(clip, points)) { "分割结果与镜头不一致，请检查视频或轨道" }
                    api.save(path)
                } catch (failure: Exception) {
                    if (added > 0) {
                        val restored = api.undo(path)
                        _ui.update { it.copy(view = restored) }
                    }
                    throw failure
                }
                _ui.update { it.copy(view = view, selected = null) }
                runCatching { withContext(Dispatchers.IO) { preview?.refresh() }; scrubTo(_ui.value.position) }
                    .onFailure { Log.w(TAG, "Refresh after shot detection", it) }
                say("已分割为 ${added + 1} 个镜头，可一次撤销")
            }
        }
    }

    internal suspend fun splitOriginal(task: String, committing: () -> Unit) {
        pause()
        val before = api.get(path)
        val original = before.clips.single()
        val file = checkNotNull(before.mediaOf(original)).path
        val result = api.videoStudy(file, "shots", task)
        currentCoroutineContext().ensureActive()
        val cuts = result.selectedShots()
        val batch = splitBatch(cuts, original.id, original.duration, before.fps)
        if (cuts.size == 1) {
            say("未检测到切换，已保留完整视频")
            return
        }
        edits.withLock {
            check(!closed && !closing && api.get(path).clips.singleOrNull() == original) { "原片已更改，请重新分割" }
            currentCoroutineContext().ensureActive()
            committing()
            withContext(NonCancellable) {
                val view = apply(batch)
                try {
                    view.verifyVideo(cuts.size, original.duration)
                    api.save(path)
                } catch (failure: Exception) {
                    if (view.clips.size > 1) {
                        val restored = api.undo(path)
                        _ui.update { it.copy(view = restored) }
                    }
                    throw failure
                }
                _ui.update { it.copy(view = view, selected = null, position = 0.0) }
                runCatching { withContext(Dispatchers.IO) { preview?.refresh() }; scrubTo(0.0) }
                    .onFailure { Log.w(TAG, "Refresh after split", it) }
                say("已分割为 ${cuts.size} 个镜头")
            }
        }
    }

    /** A single native edit moves the sound, including its mix and trim, to a free lane. */
    fun detachAudio() {
        val clip = selectedClip()?.takeIf { it.kind == ClipKind.Video } ?: return
        if (_ui.value.busy) return
        pause()
        change("音频分离") {
            val current = selectedClip()?.takeIf { it.id == clip.id && it.kind == ClipKind.Video }
                ?: return@change null
            val before = _ui.value.view ?: return@change null
            val command = try {
                withContext(Dispatchers.IO) {
                    val document = api.request(JSONObject().put("method", "project.document").put("path", path))
                    detachAudioEdit(before, current, document as JSONObject)
                }
            } catch (e: IllegalArgumentException) {
                say(e.message ?: "无法分离当前视频的原声")
                return@change null
            }
            val view = apply(command)
            val sound = view.clip(view.createdId)?.takeIf { it.kind == ClipKind.Audio }
            if (sound == null) say("没有可分离的音频，请检查视频原声或关联片段")
            else _ui.update { it.copy(selected = sound.id, message = "音频已分离到独立轨道") }
            view
        }
    }

    fun split() {
        val clip = selectedClip() ?: return
        change(api.locale.text("phone.split")) { apply(Commands.splitClips(listOf(clip.id), _ui.value.position)) }
    }

    fun delete() {
        val clip = selectedClip() ?: return
        _ui.update { it.copy(selected = null) }
        change(api.locale.text("common.delete")) { apply(Commands.removeClips(listOf(clip.id), ripple = true)) }
    }

    /**
     * A copy of the whole clip right after it, on its lane, in one undo
     * step: the edit model's own `duplicateClips`.
     */
    fun duplicate() {
        val clip = selectedClip() ?: return
        change(api.locale.text("phone.duplicate")) {
            val view = apply(Commands.duplicateClips(listOf(clip.id)))
            view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
            view
        }
    }

    /**
     * The picture under the playhead held for a second: `clips.freeze`, the
     * hold left selected. The playhead has to be inside the clip.
     */
    fun freeze() {
        val clip = selectedClip() ?: return
        val at = _ui.value.position
        val edge = 1.0 / (_ui.value.view?.fps ?: 30.0)
        if (at <= clip.start + edge || at >= clip.end - edge) return say(api.locale.text("bkcut.mobile.freezePlayheadHint"))
        change(api.locale.text("timelinePane.freeze")) {
            val view = api.clipsFreeze(path, clip.id, at)
            view.clips.firstOrNull { it.trackId == clip.trackId && kotlin.math.abs(it.start - at) < 1e-6 }
                ?.let { hold -> _ui.update { it.copy(selected = hold.id) } }
            view
        }
    }

    /** A picker result must still belong to the project, timeline, clip and source it opened for. */
    fun replacementTarget(): String? {
        val ui = _ui.value
        val view = ui.view ?: return null
        val clip = view.clip(ui.selected) ?: return null
        if (clip.kind != ClipKind.Audio && clip.kind != ClipKind.Video && clip.kind != ClipKind.Image) return null
        return org.json.JSONArray(listOf(path, view.timelineId, clip.id, clip.mediaId, clip.kind.name)).toString()
    }

    fun replace(target: String?, uri: Uri? = null, local: String? = null) {
        if (target == null || (uri == null && local == null)) return
        change(api.locale.text("export.replace"), keepVisible = _ui.value.selected) {
            check(replacementTarget() == target) { "所选片段已变化" }
            val clip = checkNotNull(selectedClip())
            val audio = clip.kind == ClipKind.Audio
            val file = withContext(Dispatchers.IO) {
                val picked = if (uri != null) copyIn(uri) else File(checkNotNull(local))
                var keepPicked = false
                try {
                    require(picked.isFile && picked.length() > 0) { "素材文件不可用" }
                    // The provider's extension and MIME type can disagree with the actual streams.
                    val kind = api.probeKind(picked.absolutePath)
                    require(ReplacementMedia.accepts(kind, audio)) { "请选择匹配的素材类型" }
                    check(replacementTarget() == target) { "所选片段已变化" }
                    when {
                        kind == "image" && (picked.extension.lowercase() in listOf("jpg", "jpeg") ||
                            uri?.let { app.contentResolver.getType(it) } == "image/jpeg") -> previewStill(picked)
                        uri != null -> picked.also { keepPicked = true }
                        else -> ReplacementMedia.store(picked, app.mediaDir)
                    }
                } finally {
                    if (uri != null && !keepPicked) picked.delete()
                }
            }
            check(replacementTarget() == target) { "所选片段已变化" }
            api.clipsReplace(path, clip.id, file.absolutePath, isMainPicture(checkNotNull(_ui.value.view), clip))
        }
    }

    // The Android preview decoder can show a blank MJPEG still although export decodes it.
    private fun previewStill(file: File): File {
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.path, options)
        while (options.outWidth.toLong() * options.outHeight / options.inSampleSize.coerceAtLeast(1) /
            options.inSampleSize.coerceAtLeast(1) > 16_000_000L) {
            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        }
        options.inJustDecodeBounds = false
        val image = if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(file)) { decoder, _, _ ->
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(options.inSampleSize.coerceAtLeast(1))
            }
        } else BitmapFactory.decodeFile(file.path, options) ?: error("无法读取图片")
        val output = File.createTempFile("still-", ".png", app.mediaDir)
        try {
            output.outputStream().use { check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            return output
        } catch (e: Exception) {
            output.delete()
            throw e
        } finally {
            image.recycle()
        }
    }

    private val reverses = JobTracker("reverse", ::onReverse)

    init {
        viewModelScope.launch { api.rawEvents.collect { reverses.offer(it) } }
    }

    /**
     * The selected clip's span written backwards (`clips.reverse`, a job),
     * then shown from the copy (`clips.useReversed`) as one undo step.
     */
    fun reverse() {
        val clip = selectedClip() ?: return
        if (_ui.value.reversing != null) return say(t(R.string.phoneEditor_reverseRunning))
        _ui.update { it.copy(reversing = clip.id to 0f) }
        reverses.expect()
        viewModelScope.launch {
            try {
                reverses.start(api.clipsReverse(path, clip.id))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reverses.stop()
                _ui.update { it.copy(reversing = null) }
                say(error.message ?: api.locale.text("bkcut.mobile.reverseStartFailed"))
            }
        }
    }

    fun cancelReverse() {
        val job = reverses.job ?: return
        viewModelScope.launch {
            try {
                api.reverseCancel(job)
            } catch (error: Exception) {
                Log.w(TAG, "reverse cancel failed", error)
            }
        }
    }

    private fun onReverse(event: JSONObject) {
        when (event.optString("event")) {
            "reverse.progress" -> _ui.update { ui ->
                ui.copy(reversing = ui.reversing?.copy(second = event.optDouble("fraction", 0.0).toFloat()))
            }
            "reverse.done" -> {
                reverses.stop()
                _ui.update { it.copy(reversing = null) }
                change(api.locale.text("common.reverse")) { api.clipsUseReversed(path, event) }
            }
            "reverse.failed" -> {
                reverses.stop()
                _ui.update { it.copy(reversing = null) }
                if (!event.wasCancelled()) say(event.errorMessage(api.locale))
            }
        }
    }

    fun setSpeed(speed: Double, commit: Boolean) {
        val id = _ui.value.selected ?: return
        slider(id, api.locale.text("common.speed"), commit) { Commands.setClipSpeed(id, speed) }
    }

    fun setVolume(volume: Double, commit: Boolean) {
        val id = _ui.value.selected ?: return
        slider(id, api.locale.text("clipInspector.volumeLevel"), commit, soundOnly = true) {
            Commands.updateClip(id, JSONObject().put("volume", volume))
        }
    }

    fun setOpacity(opacity: Double, commit: Boolean) {
        val state = _ui.value
        val target = state.view?.clip(state.selected) ?: return
        val linked = commit && target.caption && state.captionsLinked(target.trackId)
        slider(target.id, api.locale.text("common.opacity"), commit) { clip ->
            val view = _ui.value.view ?: return@slider null
            if (view.timelineId != state.view.timelineId || clip.trackId != target.trackId) return@slider null
            view.opacityEdit(clip, opacity, linked)
        }
    }

    fun setFades(fadeIn: Double, fadeOut: Double, commit: Boolean) {
        val id = _ui.value.selected ?: return
        slider(id, api.locale.text("bkcut.mobile.fade"), commit, soundOnly = true) {
            Commands.updateClip(id, JSONObject().put("fadeIn", fadeIn).put("fadeOut", fadeOut))
        }
    }

    fun setLook(@StringRes label: Int, patch: JSONObject, commit: Boolean) {
        val id = _ui.value.selected ?: return
        slider(id, t(label), commit) { Commands.updateClip(id, patch) }
    }

    fun toggleMute() {
        val clip = selectedClip() ?: return
        change(if (clip.muted) api.locale.text("bkcut.mobile.unmute") else api.locale.text("studio.mute")) { apply(Commands.updateClip(clip.id, JSONObject().put("muted", !clip.muted))) }
    }

    /** The main track's own sound off or on, every clip on it in one undo step. */
    fun setTrackSoundMuted(trackId: String, muted: Boolean) {
        val clips = _ui.value.view?.clips?.filter { it.trackId == trackId && it.kind == ClipKind.Video }.orEmpty()
        if (clips.isEmpty()) return
        change(if (muted) api.locale.text("studio.mute") else api.locale.text("bkcut.mobile.unmute")) {
            apply(Commands.batch(clips.map { Commands.updateClip(it.id, JSONObject().put("muted", muted)) }))
        }
    }

    /** The selected clip's file made a template's slot, or back: the file a person's own replaces when the template is used. */
    fun toggleSlot() {
        val clip = selectedClip() ?: return
        val media = _ui.value.view?.media?.firstOrNull { it.id == clip.mediaId } ?: return
        change(t(R.string.phoneTemplates_slot)) { apply(Commands.setMediaPlaceholder(media.id, !media.placeholder)) }
    }

    fun flip() {
        val clip = selectedClip() ?: return
        change(api.locale.text("clipInspector.flipHorizontal")) { apply(Commands.updateClip(clip.id, JSONObject().put("flipH", !clip.flipH))) }
    }

    fun setCaptionsLinked(trackId: String, linked: Boolean) {
        _ui.update { it.withCaptionsLinked(trackId, linked) }
    }

    fun setTransform(clipId: String, scale: Double, offsetX: Double, offsetY: Double, rotation: Double) {
        val snapshot = _ui.value
        val view = snapshot.view ?: return
        val clip = view.clip(clipId) ?: return
        if (view.captionLane(clip) == null) {
            change(api.locale.text("clipInspector.transform")) { apply(Commands.setClipTransform(clipId, scale, offsetX, offsetY, rotation)) }
            return
        }
        val linked = snapshot.captionsLinked(clip.trackId)
        val moved = kotlin.math.abs(offsetX - clip.offsetX) > 1e-6 || kotlin.math.abs(offsetY - clip.offsetY) > 1e-6
        val newScale = scale.takeIf { kotlin.math.abs(it - clip.scale) > 1e-6 }
        val newRotation = rotation.takeIf { kotlin.math.abs(it - clip.rotation) > 1e-6 }
        if (!moved && newScale == null && newRotation == null) return
        change(api.locale.text("clipInspector.transform")) {
            // Revalidate the actual native lane inside the serialized edit.
            val current = api.get(path)
            require(current.timelineId == view.timelineId &&
                current.clip(clipId)?.let { it.caption && it.trackId == clip.trackId } == true &&
                current.tracks.any { it.id == clip.trackId && it.captions != null }) {
                api.locale.text("bkcut.mobile.operationFailed")
            }
            apply(current.captionTransform(clip, linked, moved, offsetX, offsetY, newScale, newRotation))
        }
    }

    fun resetTransform() {
        val clip = selectedClip() ?: return
        setTransform(clip.id, 1.0, 0.0, 0.0, 0.0)
    }

    /**
     * The keyframe diamond: the selected clip's placement and opacity keyed
     * where the playhead is, or those keys taken off when it already sits
     * on one.
     */
    fun toggleKeyframe() {
        val clip = selectedClip() ?: return
        if (clip.duration <= 0) return
        val at = ((_ui.value.position - clip.start) / clip.duration).coerceIn(0.0, 1.0)
        val tolerance = 0.5 / ((_ui.value.view?.fps ?: 30.0) * clip.duration)
        val properties = listOf(
            "scale" to clip.scale, "offsetX" to clip.offsetX, "offsetY" to clip.offsetY,
            "rotation" to clip.rotation, "opacity" to clip.opacity,
        )
        if (clip.keyedAt(at, tolerance)) {
            val commands = clip.keys.flatMap { (property, ats) ->
                ats.filter { kotlin.math.abs(it - at) <= tolerance }.map { Commands.clearClipKey(clip.id, property, it) }
            }
            change(api.locale.text("common.keyframes")) { apply(Commands.batch(commands)) }
        } else {
            change(api.locale.text("common.keyframes")) { apply(Commands.batch(properties.map { (name, value) -> Commands.setClipKey(clip.id, name, at, value) })) }
        }
    }

    /** The frame's shape: `project.setVideo`, the rate kept. */
    fun setAspect(width: Int, height: Int) {
        val view = _ui.value.view ?: return
        if (view.width == width && view.height == height) return
        change(api.locale.text("bkcut.mobile.aspectRatio")) { api.setVideo(path, width, height, view.rateNum, view.rateDen) }
    }

    fun setBackground(background: JSONObject) {
        val view = _ui.value.view ?: return
        change(api.locale.text("configPane.background")) { apply(Commands.setTimelineBackground(view.timelineId, background)) }
    }

    private var renamed = false

    fun rename(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        change(api.locale.text("bkcut.mobile.rename")) {
            api.rename(path, clean)
            renamed = true
            api.get(path)
        }
    }

    /** The clip under the playhead on [trackId], selected: the Edit tool. */
    fun selectAtPlayhead(trackId: String?) {
        val view = _ui.value.view ?: return
        val at = _ui.value.position
        val clip = view.clips.firstOrNull { (trackId == null || it.trackId == trackId) && at >= it.start && at < it.end }
            ?: view.clips.filter { trackId == null || it.trackId == trackId }.minByOrNull { kotlin.math.abs(it.start - at) }
        select(clip?.id)
    }

    internal fun previewText(draft: TextDraft?) {
        if (closed) return
        if (draft != null) {
            val state = _ui.value
            val clip = state.view?.clip(draft.clipId)
            // Playback may have left the cue since the panel opened.
            when {
                clip != null && (state.position < clip.start || state.position >= clip.end) -> scrubTo(clip.start)
                draft.clipId == null && state.position != draft.start -> scrubTo(draft.start)
                state.playing || state.playPending -> pause()
            }
        }
        pendingText = draft
        textPaint.trySend(Unit)
    }

    /** Under the same lock as confirm, undo and preview refresh. */
    private suspend fun paintText(draft: TextDraft?) {
        val shown = preview ?: return
        val state = _ui.value
        if (closed || closing || (draft == null && draftBounds.value == null)) return
        try {
            val view = state.view ?: return
            val bounds = withContext(Dispatchers.IO) {
                val command = draft?.command(view, app.quickProjects::fontCommand, preview = true)
                org.json.JSONArray(shown.previewDraft(command?.toString())).clipBounds()
            }
            draftBounds.value = bounds.takeIf { draft != null }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "text preview failed", error)
            withContext(Dispatchers.IO) { shown.refresh() }
            draftBounds.value = null
        }
    }

    internal fun applySubtitleRules(snapshot: ProjectView, commands: List<JSONObject>) {
        if (commands.isEmpty()) return
        change("字幕违禁词") {
            if (_ui.value.view !== snapshot) return@change null
            apply(Commands.batch(commands))
        }
    }

    internal fun saveText(draft: TextDraft) {
        if (draft.content.isBlank()) return
        val state = _ui.value
        val target = state.view?.clip(draft.clipId)
        val linked = target?.caption == true && state.captionsLinked(target.trackId)
        pendingText = null
        change(api.locale.text("common.text")) {
            val current = _ui.value.view ?: return@change null
            if (draft.clipId != null && (current.timelineId != state.view?.timelineId || target == null ||
                    current.clip(draft.clipId)?.trackId != target.trackId)) return@change null
            val command = withContext(Dispatchers.IO) {
                draft.command(current, app.quickProjects::fontCommand, linkCaptions = linked)
            }
            val view = apply(command)
            if (draft.clipId == null) view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
            draftBounds.value = null
            view
        }
    }

    // -- cover --

    /** The frame under the playhead as the cover. */
    fun setCoverFrame() {
        val at = _ui.value.position
        change(api.locale.text("bkcut.mobile.cover")) { apply(Commands.setCover(time = at)) }
    }

    /** A picture from the phone as the cover, copied in so the project keeps it. */
    fun setCoverPicture(uri: Uri?) {
        if (uri == null) return
        change(api.locale.text("bkcut.mobile.cover")) {
            val file = withContext(Dispatchers.IO) { copyIn(uri) }
            apply(Commands.setCover(picture = file.absolutePath))
        }
    }

    /** Back to a frame early in the edit. */
    fun resetCover() {
        if (_ui.value.view?.cover == null) return
        change(api.locale.text("bkcut.mobile.cover")) { apply(Commands.setCover()) }
    }

    /** A sticker from the Stickers page at the playhead, over the picture, and selected. */
    fun addSticker(card: ShapeCard, name: String) {
        change(api.locale.text("mediaPane.stickers")) {
            val view = apply(Commands.addShapeClip(_ui.value.position, card.style, name))
            view.createdId?.let { id -> _ui.update { it.copy(selected = id) } }
            view
        }
    }

    /**
     * Picked files copied into the app's storage (the engine reads paths),
     * imported one by one in the order picked, then laid down as one run:
     * pictures after the last picture, sound at the playhead.
     */
    internal fun importAssistantMedia(uris: List<Uri>, done: (List<String>, String?) -> Unit) {
        if (closed || closing || uris.isEmpty()) { done(emptyList(), null); return }
        viewModelScope.launch {
            val ids = mutableListOf<String>()
            var failure: String? = null
            edits.withLock {
                if (closed || closing) { done(emptyList(), api.locale.text("agent.projectChanged")); return@withLock }
                _ui.update { it.copy(busy = true) }
                try {
                    for (uri in uris.take(50)) {
                        val file = withContext(Dispatchers.IO) { copyIn(uri) }
                        try {
                            val after = api.import(path, file.absolutePath)
                            val id = after.createdId?.takeIf { value -> after.media.any { it.id == value } }
                                ?: after.media.firstOrNull { it.path == file.absolutePath }?.id
                                ?: throw IOException(api.locale.text("agent.mediaMissing"))
                            ids += id
                            _ui.update { it.copy(view = after) }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            // Do not delete a file if the native import may
                            // already have committed; report the real failure.
                            failure = api.locale.text("bkcut.mobile.operationFailed")
                            Log.w(TAG, "assistant media import failed", e)
                            break
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    failure = api.locale.text("bkcut.mobile.operationFailed")
                    Log.w(TAG, "assistant media selection failed", e)
                } finally { _ui.update { it.copy(busy = false) } }
                done(ids.distinct(), failure)
            }
        }
    }

    // The plus button belongs to the picture lane even when audio sits below it.
    private fun appendMedia(view: ProjectView?, ids: List<String>, audio: Boolean): JSONObject {
        if (audio) return Commands.addClipsInSequence(ids, _ui.value.position)
        return pictureAppend(view, ids)
    }

    private fun pictureFile(file: File) =
        if (file.extension.lowercase() in listOf("jpg", "jpeg")) previewStill(file) else file

    fun import(uris: List<Uri>, audio: Boolean) {
        if (uris.isEmpty()) return
        change(api.locale.text("mediaPane.import")) {
            var view: ProjectView? = null
            val ids = mutableListOf<String>()
            for (uri in uris) {
                val file = withContext(Dispatchers.IO) { copyIn(uri).let { if (audio) it else pictureFile(it) } }
                val after = api.import(path, file.absolutePath)
                view = after
                val id = after.createdId ?: after.media.firstOrNull { it.path == file.absolutePath || File(it.path).name == file.name }?.id
                if (id != null) ids += id
            }
            if (ids.isEmpty()) return@change view
            apply(appendMedia(view, ids, audio))
        }
    }

    /** Imports local filesystem paths (from BK CUT Material Library / extracted M4A audio) directly into the project. */
    fun importLocalFiles(paths: List<String>, audio: Boolean, overlay: Boolean = false) {
        val valid = paths.filter { File(it).isFile }
        if (valid.isEmpty()) return
        change(api.locale.text(if (overlay) "bkcut.mobile.overlay" else "mediaPane.import")) {
            var view: ProjectView? = null
            val ids = mutableListOf<String>()
            for (original in valid) {
                val filePath = withContext(Dispatchers.IO) {
                    val source = File(original)
                    val picked = if (audio) source else pictureFile(source)
                    if (picked == source) ReplacementMedia.store(source, app.mediaDir).path else picked.path
                }
                val after = api.import(path, filePath)
                view = after
                val id = after.createdId ?: after.media.firstOrNull { it.path == filePath || File(it.path).name == File(filePath).name }?.id
                if (id != null) ids += id
            }
            if (ids.isEmpty()) return@change view
            if (overlay) {
                for (id in ids) {
                    val lane = apply(Commands.addTrack(bottom = false))
                    val trackId = lane.createdId ?: lane.tracks.last().id
                    view = apply(Commands.addClip(id, trackId, _ui.value.position, ripple = false))
                    view.createdId?.let { created -> _ui.update { it.copy(selected = created) } }
                }
                view
            } else {
                apply(appendMedia(view, ids, audio))
            }
        }
    }

    /**
     * Picked pictures over the main track: each onto a new lane on top, at
     * the playhead.
     */
    fun importOverlay(uris: List<Uri>) {
        if (uris.isEmpty()) return
        change(api.locale.text("bkcut.mobile.overlay")) {
            var view: ProjectView? = null
            for (uri in uris) {
                val file = withContext(Dispatchers.IO) { copyIn(uri) }
                val after = api.import(path, file.absolutePath)
                val id = after.createdId ?: after.media.firstOrNull { it.path == file.absolutePath || File(it.path).name == file.name }?.id
                    ?: continue
                val lane = apply(Commands.addTrack(bottom = false))
                val trackId = lane.createdId ?: lane.tracks.last().id
                view = apply(Commands.addClip(id, trackId, _ui.value.position, ripple = false))
                view.createdId?.let { created -> _ui.update { it.copy(selected = created) } }
            }
            view
        }
    }

    /** Place a SubRip file at its timeline times in one undo step. */
    fun importSubtitles(uri: Uri, placement: String, size: String) {
        change(t(R.string.captions_captions)) {
            withContext(Dispatchers.IO) {
                val bytes = app.contentResolver.openInputStream(uri)?.use { MobileSubtitleFile.timelineBytes(it) }
                    ?: throw IOException(api.locale.text("bkcut.mobile.providerOpenFailed", uri.toString()))
                val file = File.createTempFile("timeline-", ".srt", app.cacheDir)
                try {
                    file.writeBytes(bytes)
                    api.captionsImport(path, file.absolutePath, placement, size, SubtitleRules.read(app).wire())
                } finally {
                    file.delete()
                }
            }
        }
    }

    private fun copyIn(uri: Uri): File {
        val resolver = getApplication<Application>().contentResolver
        var name = "picked-${System.currentTimeMillis()}"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(0) ?: name
        }
        // Each pick its own file: two picks of one name are two files.
        val target = File.createTempFile("picked-", "-${name.replace('/', '_')}", app.mediaDir)
        try {
            val input = resolver.openInputStream(uri) ?: throw IOException(api.locale.text("bkcut.mobile.providerOpenFailed", uri.toString()))
            input.use { stream -> target.outputStream().use { stream.copyTo(it, 1 shl 20) } }
            return target
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }

    // -- export --

    fun export(choice: ExportChoice) {
        val view = _ui.value.view ?: return
        pause()
        viewModelScope.launch {
            // The document on disk first: what renders is what was saved.
            try {
                api.save(path)
            } catch (error: Exception) {
                Log.w(TAG, "save before export failed", error)
                say(error.message ?: t(R.string.phoneEditor_exportNotStarted))
                return@launch
            }
            exports.start(path, view.name.ifBlank { "BK CUT" }, view.width, view.height, choice)
                .onFailure { say(it.message ?: t(R.string.phoneEditor_exportNotStarted)) }
        }
    }

    // -- lifecycle --

    /**
     * The app gone out of sight (ON_STOP): the project written now, not
     * after the edits' pause. Once out of sight the process may be frozen
     * or killed at any moment - swiped away in the recent apps, or for
     * memory - so this may be the last write there is. It does not wait
     * for an edit still on its way (a file being copied in can take
     * seconds): that edit writes itself when it lands.
     */
    fun stopped() {
        hidden = true
        saving?.cancel()
        save()
    }

    /** The app back in sight (ON_START): edits are written at the next stop again. */
    fun started() {
        hidden = false
    }

    /**
     * An edit landed: written once the edits pause for [SAVE_PAUSE_MS], so
     * a crash with the app in use loses a moment's work and not everything
     * since it was last put away, and a slider dragged writes once; at once
     * when the app is out of sight.
     */
    private fun saveSoon() {
        saving?.cancel()
        if (hidden) return save()
        saving = viewModelScope.launch {
            delay(SAVE_PAUSE_MS)
            save()
        }
    }

    /**
     * Writes the project as the engine holds it, at once: straight onto an
     * IO thread, on the application's scope, so the screen going with the
     * app cannot cancel it. The engine writes before it replies, and keeps
     * the newest of two writes that cross.
     */
    fun save() {
        if (closed || closing) return
        app.scope.launch(Dispatchers.IO) {
            try {
                api.save(path)
            } catch (error: Exception) {
                Log.w(TAG, "save failed", error)
            }
        }
    }

    private fun stopPreviewWorkers() {
        playback.close()
        sliderPaint.close()
        pendingSlider = null
        textPaint.close()
        pendingText = null
    }

    /** Back: finish accepted edits and save before releasing the preview. */
    fun close(done: () -> Unit) {
        // A repeated tap must not navigate away while the first save is pending.
        if (closed || closing) return
        closing = true
        pause()
        viewModelScope.launch {
            var previewReleaseFailed = false
            var savedAndClosed = false
            try {
                // A failed project.open created no session to save. A failed
                // preview, by contrast, still owns a real editable document.
                val initial = ui.first { it.view != null || it.previewFailed }
                if (initial.view == null) {
                    closed = true
                    stopPreviewWorkers()
                    surfaces.closeAsync()
                    done()
                    return@launch
                }
                edits.withLock {
                    withContext(NonCancellable + Dispatchers.IO) {
                        try {
                            preview?.pause()
                        } catch (error: Exception) {
                            previewReleaseFailed = true
                            Log.w(TAG, "preview pause failed before project save", error)
                        }
                        writeCard()
                        // The native close saves before removing the session. If
                        // saving fails, keep the editor and its preview available.
                        api.close(path, save = true)
                        savedAndClosed = true
                        synchronized(previewState) {
                            closed = true
                            preview = null
                        }
                        // The activity retains a separate ViewModel per session.
                        // Stop the old transport workers once closing has committed.
                        stopPreviewWorkers()
                        surfaces.closeAsync()
                        try {
                            surfaces.awaitClosed()
                        } catch (error: Exception) {
                            previewReleaseFailed = true
                            Log.w(TAG, "preview release failed after project save", error)
                        }
                        if (renamed) {
                            runCatching { api.refreshRecentName(path) }
                                .onFailure { Log.w(TAG, "could not refresh renamed project in recents", it) }
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "save and close failed", error)
                say(error.message ?: api.locale.text("bkcut.mobile.editorRejected"))
            } finally {
                closing = false
            }
            if (savedAndClosed) {
                if (copyStore.isInitialized()) copies.retire()
                if (previewReleaseFailed) {
                    // A toast remains visible across the return to the projects page.
                    Toast.makeText(getApplication<Application>(),
                        api.locale.text("bkcut.mobile.namedActionFailed", api.locale.text("common.preview")),
                        Toast.LENGTH_LONG).show()
                }
                done()
            }
        }
    }

    /**
     * The projects screen's card for this project: a frame from the edit
     * (`preview.frame` to a PNG in the folder) and its length, written as
     * the editor closes.
     */
    private suspend fun writeCard() {
        val view = _ui.value.view ?: return
        val folder = File(path)
        try {
            File(folder, CARD).writeText(
                JSONObject().put("duration", view.duration).put("clips", view.clips.size)
                    .put("savedAt", System.currentTimeMillis()).toString(),
            )
        } catch (error: Exception) {
            Log.w(TAG, "no card for $path", error)
        }
        if (view.clips.isEmpty()) {
            File(folder, THUMBNAIL).delete()
            return
        }
        val tall = view.height >= view.width
        val width = if (tall) 270 else 480
        val height = (width * view.height.toDouble() / view.width.coerceAtLeast(1)).toInt()
        try {
            api.projectCover(path, File(folder, THUMBNAIL).absolutePath, width, height)
        } catch (error: Exception) {
            Log.w(TAG, "no thumbnail for $path: ${error.message}")
        }
    }

    override fun onCleared() {
        synchronized(previewState) {
            closed = true
            preview = null
        }
        surfaces.closeAsync()
    }

    fun dismissMessage() = _ui.update { it.copy(message = null) }
    private fun t(@StringRes id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)
    private fun say(message: String) = _ui.update { it.copy(message = message) }
    private fun selectedClip() = _ui.value.view?.clip(_ui.value.selected)

    companion object {
        private const val TAG = "concat-editor"
        // On the x86_64 Android emulator SwiftShader can accept the surface
        // but present only black frames, so the normal GPU fallback never runs.
        private val MODE = if (Build.HARDWARE == "ranchu" && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64") {
            "cpu"
        } else {
            "vulkan"
        }
        /** The projects screen's card for a project: its frame and its facts, in its folder. */
        const val THUMBNAIL = ".concat-thumb.png"
        const val CARD = ".concat-card.json"
        /** The timeline's cover square, painted at this many pixels a side. */
        private const val COVER_SIDE = 160
        /** How long the edits pause before they are written, as on the desktop. */
        private const val SAVE_PAUSE_MS = 1500L
    }
}

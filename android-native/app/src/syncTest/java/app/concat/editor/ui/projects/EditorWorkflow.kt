// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ui.projects

import app.concat.editor.ConcatApplication
import app.concat.editor.api.ClipKind
import app.concat.editor.api.Commands
import app.concat.editor.profile.ProfileStartupResult
import app.concat.editor.quickcut.QuickCutProjectBuilder
import app.concat.editor.quickcut.QuickCutSessionPrefs
import app.concat.editor.quickcut.QuickCutStyleConfig
import app.concat.editor.ui.editor.EditorViewModel
import app.concat.editor.ui.editor.SpeechViewModel
import app.concat.editor.ui.editor.shotTimes
import app.concat.editor.ui.material.sourceShots
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import kotlin.math.abs

/** Optional isolated AVD scenario. Requires qa-cuts.mp4 (three two-second shots),
 * installed local speech and shot models and the sync probe's silent BGM. */
internal suspend fun checkEditorWorkflow(app: ConcatApplication, passed: (String) -> Unit) = withTimeout(300_000) {
    app.prepareNative()
    check(app.prepareProfileStartup() is ProfileStartupResult.Ready)
    val api = app.api
    val video = File(app.mediaDir, "qa-cuts.mp4")
    check(video.length() > 0)
    val library = app.bgmLibrary
    val source = File(library.tracks.value.first { it.name == "probe" }.path)
    val bad = File(app.cacheDir, "invalid.mp3").apply { writeText("not audio") }
    val size = library.tracks.value.size
    check(library.importFile(bad, "broken.mp3") == null)
    check(library.importFile(video, "silent-video.mp4") == null)
    check(library.tracks.value.size == size && bad.exists() && video.exists())
    passed("invalid audio rejected")
    val copy = source.copyTo(File(app.cacheDir, "review.wav"), overwrite = true)
    val track = checkNotNull(library.importFile(copy, "Review.wav"))
    check(track.durationMs > 0)
    app.copyLibrary.saveLastSession(QuickCutSessionPrefs(bgmPath = track.path))
    val path = QuickCutProjectBuilder.buildSingleProject(api, app.projectsDir, "Review", 480, 320,
        listOf(video.path), track.path, false, "Sample", QuickCutStyleConfig())
    library.deleteTrack(track.id)
    library.reload()
    check(library.tracks.value.none { it.id == track.id } && app.copyLibrary.loadLastSession().bgmPath == null)
    val original = api.open(path)
    val music = original.clips.single { it.kind == ClipKind.Audio }
    check(original.mediaOf(music)?.path == track.path && File(track.path).isFile && api.probeKind(track.path) == "audio")
    passed("BGM removed and referenced audio reopens")
    val first = original.clips.single { it.kind == ClipKind.Video }
    api.apply(path, Commands.addClip(first.mediaId, first.trackId, 6.0, false))
    val more = api.get(path).clips.single { it.kind == ClipKind.Video && it.start == 6.0 }
    val trimmed = api.apply(path, Commands.splitClips(listOf(more.id), 8.5))
    val tail = trimmed.clips.single { it.start == 8.5 }
    api.apply(path, Commands.setClipSpeed(tail.id, 2.0))
    val srt = File(app.cacheDir, "sample.srt").apply { writeText("1\n00:00:01,250 --> 00:00:02,750\n你好世界\n") }
    val saved = api.captionsImport(path, srt.path, "bottom", "medium")
    check(saved.clips.any { it.caption })
    api.close(path, true)
    passed("second video trimmed, speed changed, captions imported")
    withContext(Dispatchers.Main) {
        val editor = EditorViewModel(app, path)
        val before = editor.ui.first { it.view != null }.view!!
        val target = before.clip(tail.id)!!
        check(target.sourceStart == 2.5 && target.speed == 2.0)
        val shots = JSONArray()
        repeat(1100) { shots.put(JSONObject().put("start", it * 1000L).put("end", (it + 1) * 1000L)) }
        val points = target.shotTimes(JSONObject().put("shots", shots).sourceShots())
        check(points == listOf(8.75, 9.25, 9.75)) { "points=$points" }
        passed("long source filtered to trimmed range")
        editor.select(target.id)
        editor.splitSelectedShots(target, UUID.randomUUID().toString()) {}
        val split = editor.ui.value.view!!
        check(split.clips.size == before.clips.size + 1)
        check(split.clips.any { abs(it.start - 9.25) < 0.00001 })
        check(before.clips.filter { it.id != target.id }.all { split.clip(it.id)?.start == it.start && split.clip(it.id)?.duration == it.duration })
        editor.undo()
        withTimeout(15000) { editor.ui.first { it.view?.clips?.size == before.clips.size } }
        passed("TransNetV2 selected segment, unrelated clips intact, single undo")
        val caption = before.clips.single { it.caption }
        val normal = before.clips.first { it.kind == ClipKind.Text && !it.caption }
        val speech = SpeechViewModel(app, path)
        speech.setText("free draft")
        speech.prepareText(normal, before.timelineId)
        check(speech.ui.value.text == "Sample")
        speech.prepareText(caption, before.timelineId)
        check(speech.ui.value.text == "你好世界")
        editor.select(caption.id)
        editor.scrubTo(4.0)
        check(speech.speechPosition(editor.ui.value) == 1.25)
        check(speech.speechPosition(editor.ui.value.copy(view = before.copy(timelineId = "other"))) == null)
        speech.prepareText(null, before.timelineId)
        check(speech.ui.value.text == "free draft" && speech.speechPosition(editor.ui.value) == 4.0)
        passed("text, caption, draft restore and stale timeline")
        speech.prepareText(caption, before.timelineId)
        app.models.refresh()
        val catalog = app.models.state.first { it.loaded }.info
        speech.chooseModel("kokoro-zh", catalog)
        speech.chooseVoice(46)
        val added = CompletableDeferred<Unit>()
        speech.speak(editor) { added.complete(Unit) }
        withTimeout(120000) {
            while (!added.isCompleted) {
                check(speech.ui.value.error == null) { speech.ui.value.error.orEmpty() }
                delay(200)
            }
        }
        val placed = editor.ui.value.view!!.clips.single { it.kind == ClipKind.Audio && it.id != music.id }
        check(placed.start == 1.25 && placed.duration > 0.0) { "placement=${placed.start}" }
        val closed = CompletableDeferred<Unit>()
        editor.close { closed.complete(Unit) }
        closed.await()
        passed("offline TTS generated on selected caption at 1.25s despite moving to 4s")
    }
    val reopened = api.open(path)
    check(reopened.clips.count { it.kind == ClipKind.Audio } == 2)
    api.close(path, false)
    val store = app.materials
    val key = "LOCAL-review"
    val asset = video.copyTo(File(store.mediaRoot, "review.mp4"), overwrite = true)
    store.recordWork(key, JSONObject().put("title", "Review clip"), "已下载")
    check(store.prefs.edit().putString("item:" + key, JSONObject().put("file", asset.name)
        .put("bytes", asset.length()).put("duration", 6).toString()).commit())
    store.reload()
    check(store.itemByKey(key)?.downloaded == true)
    passed("reopened saved project and prepared local material")
}

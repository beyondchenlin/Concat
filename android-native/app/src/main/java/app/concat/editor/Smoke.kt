// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor

import android.graphics.BitmapFactory
import android.util.Log
import app.concat.editor.api.Commands
import app.concat.editor.export.ExportChoice
import app.concat.editor.export.ExportQuality
import app.concat.editor.export.ExportState
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Isolated native acceptance only. Each run retains its own project,
 * preview and export. It does not delete earlier evidence, read production
 * packages or publish to the public gallery.
 */
object Smoke {
    private const val TAG = "concat"
    private var ran = false

    /** Once a process, from the activity's first start. */
    fun run(app: ConcatApplication) {
        if (!BuildConfig.SMOKE || ran) return
        ran = true
        if (!BuildConfig.ISOLATED_SYNC_BUILD ||
            app.packageName != "com.beyondchenlin.bkcut.synctest") {
            Log.e(TAG, "smoke: the export run failed: not an isolated sync candidate")
            return
        }
        val folders = listOfNotNull(
            File(app.filesDir, "smoke-fixtures"),
            app.getExternalFilesDir(null),
            app.externalMediaDirs.firstOrNull(),
        ).distinctBy { it.absolutePath }
        val clips = folders.flatMap { folder ->
            folder.listFiles()?.filter {
                it.isFile && it.nameWithoutExtension == "smoke-export" &&
                    it.canonicalFile.parentFile == folder.canonicalFile
            } ?: emptyList()
        }.distinctBy { it.canonicalPath }
        if (clips.isEmpty()) {
            Log.i(TAG, "smoke: no isolated smoke-export fixture; an ordinary launch")
            return
        }
        if (clips.size != 1) {
            Log.e(TAG, "smoke: the export run failed: ambiguous fixture")
            return
        }
        val clip = clips.single()
        app.scope.launch {
            try {
                check(app.engineFailure == null) { "real engine unavailable" }
                val run = "smoke-" + UUID.randomUUID().toString()
                val expected = File(app.projectsDir, run).canonicalFile
                check(!expected.exists()) { "fresh fixture project already exists" }
                Log.i(TAG, "smoke: exporting ${clip.absolutePath}")
                val path = app.api.createProject(app.projectsDir.absolutePath, run, 1080, 1920, 30)
                check(File(path).canonicalFile == expected) { "unexpected native project folder" }
                val imported = app.api.import(path, clip.absolutePath)
                val media = imported.media.singleOrNull { File(it.path).canonicalFile == clip.canonicalFile }
                    ?: error("native import did not return the requested fixture")
                val edited = app.api.apply(path, Commands.addClipsInSequence(listOf(media.id), 0.0))
                check(edited.clips.any { it.mediaId == media.id && it.duration > 0.0 }) { "native edit missing" }
                check(edited.duration > 0.0) { "empty timeline" }
                app.api.save(path)
                app.api.close(path, true)
                val reopened = app.api.open(path)
                check(reopened.clips == edited.clips) { "saved timeline differs after reopen" }
                val proof = File(app.filesDir, "smoke-evidence/$run").apply {
                    check(mkdirs()) { "could not create fresh evidence directory" }
                }
                val preview = File(proof, "preview.png")
                app.api.previewFrameTo(path, reopened.duration / 2.0, preview.absolutePath, 180, 320)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(preview.absolutePath, bounds)
                check(preview.isFile && preview.length() > 0 && bounds.outWidth == 180 &&
                    bounds.outHeight == 320) { "native preview could not be decoded" }
                app.exports.start(path, run, 1080, 1920, ExportChoice(720, null, ExportQuality.Smaller)).getOrThrow()
                when (val end = app.exports.state.first { it is ExportState.Done || it is ExportState.Failed }) {
                    is ExportState.Done -> {
                        check(end.file.isFile && end.file.length() > 0 && end.published == null) {
                            "native export file missing or escaped the isolated app"
                        }
                        val report = JSONObject()
                            .put("run", run)
                            .put("project", path)
                            .put("fixture", clip.absolutePath)
                            .put("clipCount", reopened.clips.size)
                            .put("duration", reopened.duration)
                            .put("preview", preview.absolutePath)
                            .put("export", end.file.absolutePath)
                            .put("exportBytes", end.file.length())
                            .put("native", true)
                        File(proof, "result.json").writeText(report.toString())
                        Log.i(TAG, "smoke: evidence $report")
                        Log.i(TAG, "smoke: export finished: ${end.file} (${end.file.length()} bytes)")
                    }
                    is ExportState.Failed -> Log.e(TAG, "smoke: the export run failed: ${end.message}")
                    else -> error("missing terminal export state")
                }
            } catch (error: Exception) {
                Log.e(TAG, "smoke: the export run failed: ${error.message}", error)
            }
        }
    }
}

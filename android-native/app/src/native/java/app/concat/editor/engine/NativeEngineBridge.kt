// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor.engine

import android.content.Context
import android.util.Log
import android.view.Surface
import app.concat.editor.ConcatNative
import app.concat.editor.concat
import java.io.File
import app.concat.editor.startup.StartupTrace
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import app.concat.editor.settings.ModelSettingsAccess
import app.concat.editor.settings.ModelSettingsBridge
import uniffi.concat_mobile.MobileModelSettings
import uniffi.concat_mobile.MobileAssistant
import uniffi.concat_mobile.ApiEvents
import uniffi.concat_mobile.EditorApi
import uniffi.concat_mobile.KeepAwake
import uniffi.concat_mobile.Preview
import uniffi.concat_mobile.setKeepAwake

/**
 * The engine itself, through the UniFFI bindings build-rust.sh generates.
 * Compiled only when they exist (app/build.gradle.kts); [EngineFactory]
 * finds it by name, so nothing in src/main names it.
 */
@Suppress("unused") // Made by reflection in EngineFactory.
class NativeEngineBridge(context: Context) : EngineBridge, ModelSettingsAccess, AssistantAccess, ProductPreferencesAccess, InitialProjectAccess, LegacyProjectImportAccess, PhoneVoiceAccess {
    override val isFake = false

    private val _events = MutableSharedFlow<String>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<String> = _events

    private val api: EditorApi
    private val application = context.applicationContext

    // Only trusted Android context-derived roots enter the native constructor.
    // Individual import requests cannot change either directory.
    private val legacyImports: LegacyProjectImportAccess by lazy {
        NativeLegacyProjectImports(
            api,
            File(application.filesDir, "legacy-project-imports").absolutePath,
            application.concat.projectsDir.absolutePath,
        )
    }

    /** The process owns speech, but construction never waits for the main looper. */
    private val phoneVoice by lazy { PhoneVoiceInitializer(application) }
    override val phoneVoiceState get() = phoneVoice.state
    override fun preparePhoneVoice() = phoneVoice.start()

    init {
        // Loads the library, and hands it the JavaVM and Context first.
        ConcatNative.init(context.applicationContext, context.filesDir.absolutePath)
        // Settings, recents, templates and models in one folder, the one the
        // Slint app used (its XDG bases were the files folder, under the
        // host's identifier), so an update over it keeps every project in
        // recents, the downloaded models and the settings.
        val selected = context.applicationContext.concat.profileTransfers.selectedForEngine()
        val fonts = java.io.File(selected.config, "fonts")
        fonts.mkdirs()
        for (name in listOf("bold.otf", "black.otf", "song.otf", "kai.ttf")) {
            val dest = java.io.File(fonts, "quick-v1-$name")
            if (!dest.isFile) {
                val temp = java.io.File(fonts, "$name.tmp")
                context.assets.open("quickcut/$name").use { input -> temp.outputStream().use { input.copyTo(it) } }
                check(temp.renameTo(dest))
            }
        }
        StartupTrace.mark(StartupTrace.Event.NATIVE_API_BEGIN)
        api = EditorApi(
            selected.config.absolutePath,
            selected.data.absolutePath,
            object : ApiEvents {
                // On whichever engine thread raised it; the flow takes it from any.
                override fun event(json: String) {
                    _events.tryEmit(json)
                }
            },
        )
        StartupTrace.mark(StartupTrace.Event.NATIVE_API_END)
        setKeepAwake(object : KeepAwake {
            override fun stayAwake(on: Boolean) {
                Wakefulness.held.value = on
            }
        })
    }

    // Lazily opened only by the native model settings page.
    override val modelSettings: ModelSettingsBridge by lazy { NativeModelSettings(MobileModelSettings()) }

    // Same real native EditorApi. Construction does not start the runtime.
    override val assistant: AssistantBridge by lazy { NativeAssistant(api) }

    override fun downloadSettings() = api.downloadSettings()
    override fun saveDownloadSettings(revision: String, source: String, base: String) =
        api.saveDownloadSettings(revision, source, base)
    override fun createFromMedia(location: String, name: String, files: List<InitialProjectMedia>) =
        api.createFromMedia(location, name, files.map {
            uniffi.concat_mobile.InitialMediaSource(it.path, it.displayName)
        })

    override fun beginLegacyImport() = legacyImports.beginLegacyImport()
    override fun inspectLegacyImport(jobId: String) = legacyImports.inspectLegacyImport(jobId)
    override fun publishLegacyImport(jobId: String, request: LegacyImportRequest) =
        legacyImports.publishLegacyImport(jobId, request)
    override fun readBackLegacyImport(jobId: String) = legacyImports.readBackLegacyImport(jobId)
    override fun cancelLegacyImport(jobId: String) = legacyImports.cancelLegacyImport(jobId)
    override fun recoverLegacyImports() = legacyImports.recoverLegacyImports()
    override fun finishLegacyImport(jobId: String) = legacyImports.finishLegacyImport(jobId)

    override fun call(request: String): String = api.call(request)

    override fun preview(projectPath: String): PreviewBridge = NativePreview(api.preview(projectPath))
}

private class NativePreview(private val preview: Preview) : PreviewBridge {
    private val access = PreviewAccessGate()

    override fun attachSurface(surface: Surface, width: Int, height: Int, mode: String) = access.runIfOpen {
        // Acquire the native window only after admission; a queued closed call
        // must not leak a new window reference or touch the destroyed handle.
        val window = ConcatNative.windowFromSurface(surface)
        check(window != 0L) { "The preview surface has no native window" }
        try {
            val described = preview.attachSurface(window.toULong(), width.toUInt(), height.toUInt(), mode)
            Log.i("concat-preview", "attached ${width}x$height: $described")
        } catch (error: Exception) {
            Log.e("concat-preview", "the surface would not attach", error)
            // Ownership of a nonzero window was already handed to native code.
            throw error
        }
    }

    override fun detachSurface() = access.runIfOpen { preview.detachSurface() }

    override fun refresh() = access.runIfOpen {
        try {
            preview.refresh()
        } catch (error: Exception) {
            Log.e("concat-preview", "refresh failed", error)
        }
    }

    override fun previewDraft(command: String?): String =
        access.readOr("[]") { preview.previewText(command) }

    override fun play() = access.runIfOpen { preview.play() }
    override fun pause() = access.runIfOpen { preview.pause() }
    override fun seek(seconds: Double) = access.runIfOpen { preview.seek(seconds) }
    override fun position(): Double = access.readOr(0.0) { preview.position() }
    override fun duration(): Double = access.readOr(0.0) { preview.duration() }
    override fun isPlaying(): Boolean = access.readOr(false) { preview.isPlaying() }
    override fun slower(): Boolean = access.readOr(false) { preview.stats().fallbacks > 0uL }
    override fun release() = access.closeOnce {
        var detachFailure: Throwable? = null
        try {
            preview.detachSurface()
        } catch (error: Throwable) {
            detachFailure = error
            throw error
        } finally {
            // All admitted accesses have finished and no queued access can run.
            // A failed detach must still release the handle and keep its error.
            val primary = detachFailure
            if (primary == null) {
                preview.close()
            } else {
                try { preview.close() } catch (cleanup: Throwable) { primary.addSuppressed(cleanup) }
            }
        }
    }
}

/** Delegates to the shared Rust service without generic JSON credential transport. */
private class NativeModelSettings(private val service: MobileModelSettings) : ModelSettingsBridge {
    override fun providers() = service.providers()
    override fun snapshot() = service.snapshot()
    override fun details(version: ULong, id: String) = service.details(version, id)
    override fun saveConnection(version: ULong, id: String, provider: String, label: String, protocol: String,
                                endpoint: String, model: String, timeoutMs: UInt, outputTokens: UInt, credential: ByteArray) =
        service.saveConnection(version, id, provider, label, protocol, endpoint, model, timeoutMs, outputTokens, credential)
    override fun setCredential(version: ULong, id: String, bytes: ByteArray) = service.setCredential(version, id, bytes)
    override fun deleteCredential(version: ULong, id: String) = service.deleteCredential(version, id)
    override fun deleteConnection(version: ULong, id: String) = service.deleteConnection(version, id)
    override fun selectModel(version: ULong, id: String, model: String) = service.selectModel(version, id, model)
    override fun setContextCapacity(version: ULong, id: String, model: String, capacity: UInt?) =
        service.setContextCapacity(version, id, model, capacity)
    override fun networkEpoch() = service.networkEpoch()
    override fun requestNetwork(version: ULong, id: String, action: String, model: String, epoch: ULong) =
        service.requestNetwork(version, id, action, model, epoch)
    override fun cancel() = service.cancel()
}

/** Callback only signals a conflated state invalidation. Never re-enter
 * native code from an approval/owner callback. No idle polling. */
private class NativeAssistant(api: EditorApi) : AssistantBridge {
    private val signal = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val changes: SharedFlow<Unit> = signal
    private val service = MobileAssistant(api, object : ApiEvents {
        override fun event(json: String) { signal.tryEmit(Unit) }
    })
    override fun connect(path: String, language: String, words: String, lockedTracks: List<String>) =
        service.connect(path, language, words, lockedTracks)
    override fun snapshot() = service.snapshot()
    override fun models() = service.models()
    override fun send(input: String, edit: Boolean, connection: String, version: ULong, references: List<String>) =
        service.send(input, edit, connection, version, references)
    override fun decideTool(id: String, approve: Boolean) = service.decideTool(id, approve)
    override fun setToolMode(mode: Int) = service.setToolMode(mode)
    override fun confirmRecovery(id: String, decision: String) = service.confirmRecovery(id, decision)
    override fun inspectRecovery() = service.inspectRecovery()
    override fun stop() = service.stop()
    override fun manuscript() = service.manuscript()
    override fun editManuscript(text: String) = service.editManuscript(text)
    override fun saveManuscript() = service.saveManuscript()
    override fun selectVersion(version: ULong) = service.selectVersion(version)
    override fun acceptCandidate(id: String) = service.acceptCandidate(id)
    override fun reloadManuscript(discard: Boolean) = service.reloadManuscript(discard)
    override fun history() = service.history()
    override fun versionText(version: ULong) = service.versionText(version)
    override fun candidateText(id: String) = service.candidateText(id)
    override fun generate(instruction: String, rewrite: Boolean, connection: String, version: ULong) =
        service.generate(instruction, rewrite, connection, version)
}


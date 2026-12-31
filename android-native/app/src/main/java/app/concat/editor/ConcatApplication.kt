// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor

import android.app.Application
import android.content.Context
import app.concat.editor.api.ConcatApi
import app.concat.editor.engine.EngineBridge
import app.concat.editor.engine.EngineFactory
import app.concat.editor.export.ExportManager
import app.concat.editor.material.MaterialStore
import app.concat.editor.media.MediaCache
import app.concat.editor.models.ModelStore
import app.concat.editor.quickcut.BgmLibraryStore
import app.concat.editor.quickcut.CopyLibraryStore
import app.concat.editor.settings.MobileLocaleStore
import app.concat.editor.ui.projects.LegacyProjectImportController
import app.concat.editor.ui.settings.AppLanguage
import java.io.File
import app.concat.editor.profile.ProfileTransferManager
import app.concat.editor.profile.ProfileStartupResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

/** One editor per process: the API, and the export that outlives any screen. */
class ConcatApplication : Application() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(AppLanguage.wrap(base))

    /** Work that belongs to the process, not to a screen: an export, a save on the way out. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Main and profile recovery may both be recreated while the .so is loading.
    // Never wait on the class initializer or native log setup on the UI thread.
    private val nativeStartup by lazy {
        runCatching { ConcatNative.init(this, filesDir.absolutePath) }
    }
    internal suspend fun prepareNative() = withContext(Dispatchers.IO) { nativeStartup.getOrThrow() }

    val profileTransfers by lazy { ProfileTransferManager(this) }
    suspend fun prepareProfileStartup(): ProfileStartupResult = profileTransfers.prepareStartup()

    private val engine: Result<EngineBridge> by lazy { runCatching { EngineFactory.create(this) } }

    /** Why the engine could not start, or null. A release build shows this and nothing else. */
    val engineFailure: Throwable? get() = engine.exceptionOrNull()

    val mobileLocales by lazy { MobileLocaleStore(this) }
    val api: ConcatApi by lazy { ConcatApi(engine.getOrThrow(), mobileLocales) }
    val exports: ExportManager by lazy { ExportManager(this, api, scope) }
    internal val generation by lazy { app.concat.editor.generation.Generation(this) }
    val localSpeech by lazy { app.concat.editor.models.LocalSpeech(this) }
    val models: ModelStore by lazy { ModelStore(api, scope, localSpeech) }
    internal val legacyImports by lazy { LegacyProjectImportController(this) }
    /** The timeline's filmstrips and waveforms, cached in memory. */
    val media: MediaCache by lazy { MediaCache(api, scope) }
    // Cache failures too: a failed SharedPreferences commit may still mutate its in-memory map.
    private val workbench by lazy { runCatching { WorkbenchStorage.open(this) } }

    internal fun requireWorkbench() = workbench.getOrElse {
        throw IllegalStateException("工作台格式不兼容或备份失败，已停止写入。请检查剩余空间并使用匹配的版本恢复。", it)
    }

    val materials: MaterialStore by lazy { MaterialStore(this) }
    val copyLibrary: CopyLibraryStore by lazy { CopyLibraryStore(this) }
    val quickProjects by lazy { app.concat.editor.quickcut.QuickProjects(this) }
    val bgmLibrary: BgmLibraryStore by lazy { BgmLibraryStore(this) }

    /**
     * New projects in this candidate use only its own package directory.
     * Do not read, adopt or move another application's files.
     */
    val projectsDir: File get() = File(getExternalFilesDir(null) ?: filesDir, "BK CUT").apply { mkdirs() }

    /** Where picked files are copied: the engine reads paths, not content URIs. */
    val mediaDir: File get() = File(filesDir, "media").apply { mkdirs() }
}

val Context.concat: ConcatApplication get() = applicationContext as ConcatApplication

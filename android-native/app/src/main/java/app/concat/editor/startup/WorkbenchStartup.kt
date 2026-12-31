// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.startup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.concat.editor.ConcatApplication
import app.concat.editor.engine.EngineUnavailable
import app.concat.editor.profile.ProfileStartupResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A configuration relaunch replaces the window, but must not restart the engine or profile gate. */
internal class WorkbenchStartup : ViewModel() {
    private val progress = MutableStateFlow<StartupStage>(StartupStage.Preparing)
    val stage = progress.asStateFlow()
    private var started = false
    private val visible = MutableStateFlow(false)

    fun setVisible(value: Boolean) {
        visible.value = value
    }

    // Only called on the main thread after the first traversal. Capture no Activity or View.
    fun start(app: ConcatApplication) {
        if (started) return
        started = true
        viewModelScope.launch {
            StartupTrace.mark(StartupTrace.Event.NATIVE_BOOTSTRAP_BEGIN)
            val nativeBootstrap = try {
                Result.success(app.prepareNative())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                Result.failure<Unit>(failure)
            }
            StartupTrace.mark(StartupTrace.Event.NATIVE_BOOTSTRAP_END)
            if (nativeBootstrap.isSuccess) {
                val profile = app.prepareProfileStartup()
                when (profile) {
                    is ProfileStartupResult.Ready -> Unit
                    is ProfileStartupResult.RecoveryRequired -> {
                        progress.value = StartupStage.RecoveryRequired
                        return@launch
                    }
                }
            }
            withContext(Dispatchers.IO) {
                StartupTrace.mark(StartupTrace.Event.LANGUAGE_BEGIN)
                app.mobileLocales.state.value
                StartupTrace.mark(StartupTrace.Event.LANGUAGE_END)
            }
            val initialized = initializeWithContent(
                initialize = {
                    nativeBootstrap.exceptionOrNull()?.let {
                        throw EngineUnavailable(
                            app.mobileLocales.state.value.text("bkcut.mobile.engineUnavailable"),
                            it,
                        )
                    }
                    StartupTrace.mark(StartupTrace.Event.ENGINE_BEGIN)
                    app.engineFailure?.let { throw it }
                    app.requireWorkbench()
                    // WorkbenchShell observes this store on its first frame. Restore the
                    // download journal and index local files on the startup IO worker.
                    app.materials
                    StartupTrace.mark(StartupTrace.Event.ENGINE_END)
                },
                installContent = { progress.value = StartupStage.Content(null) },
            )
            progress.value = StartupStage.Content(initialized)
            if (initialized.isSuccess) {
                withContext(Dispatchers.IO) {
                    visible.collectLatest { active ->
                        if (!active) return@collectLatest
                        StartupTrace.mark(StartupTrace.Event.MONITOR_BEGIN)
                        try {
                            app.generation.reconnect.monitor()
                        } finally {
                            StartupTrace.mark(StartupTrace.Event.MONITOR_END)
                        }
                    }
                }
            }
        }
    }
}

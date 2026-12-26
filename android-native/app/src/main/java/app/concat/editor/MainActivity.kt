// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor

import android.content.Context
import android.os.Bundle
import android.content.Intent
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.concat.editor.settings.ProvideMobileLocale
import app.concat.editor.profile.ProfileStartupResult
import app.concat.editor.profile.ProfileTransferActivity
import app.concat.editor.engine.EngineUnavailable
import app.concat.editor.engine.Wakefulness
import app.concat.editor.startup.StartupTrace
import app.concat.editor.startup.initializeWithContent
import app.concat.editor.ui.EngineFailedScreen
import app.concat.editor.ui.editor.EditorScreen
import app.concat.editor.ui.projects.ProjectsScreen
import app.concat.editor.ui.settings.SettingsScreen
import app.concat.editor.ui.settings.AppLanguage
import app.concat.editor.ui.theme.ConcatTheme
import app.concat.editor.ui.theme.Appearance
import androidx.core.view.WindowCompat
import app.concat.editor.ui.theme.ConcatColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Three screens: the projects, the editor on one of them, and settings. */
class MainActivity : ComponentActivity() {
    private var fullyDrawnReported = false
    private var startupResult by mutableStateOf<Result<Unit>?>(null)

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguage.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        StartupTrace.mark(StartupTrace.Event.ACTIVITY_CREATE)
        Appearance.initialize(applicationContext)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // For a run driven over adb: --es open <project folder> [--es tool captions|speech]
        val opening = intent.getStringExtra("open")
        val openingTool = intent.getStringExtra("tool")
        // Keep the existing one-time native environment/log bootstrap before
        // the first composition or worker initialization. It mutates process
        // environment state; moving that bootstrap concurrently is not safe.
        StartupTrace.mark(StartupTrace.Event.NATIVE_BOOTSTRAP_BEGIN)
        val nativeBootstrap = runCatching {
            ConcatNative.init(applicationContext, filesDir.absolutePath)
        }
        StartupTrace.mark(StartupTrace.Event.NATIVE_BOOTSTRAP_END)
        // The application still owns the existing lazy, one-per-process engine.
        // Its remaining file reads and editor construction run on a worker.
        // The platform loading view keeps Compose/theme class loading out of
        // the first loading frame while language/native classes initialize.
        // It is only a loading frame; home readiness is reported separately.
        val loading = FrameLayout(this).apply {
            setBackgroundColor(0xFF0E0E10.toInt())
            addView(ProgressBar(this@MainActivity), FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ))
        }
        setContentView(loading)
        // The screen stays on while the engine runs a job (#695).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Wakefulness.held.collect { held ->
                    if (held) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }
        }
        lifecycleScope.launch {
            if (nativeBootstrap.isSuccess) {
                // Resolve a queued profile switch before either lazy language
                // state or the application-owned engine can bind to a profile.
                val profile = concat.prepareProfileStartup()
                if (isFinishing || isDestroyed) return@launch
                when (profile) {
                    is ProfileStartupResult.Ready -> Unit
                    is ProfileStartupResult.RecoveryRequired -> {
                        // Recovery owns no editor or database runtime and stays
                        // available even when the pending transfer cannot run.
                        startActivity(Intent(this@MainActivity, ProfileTransferActivity::class.java))
                        finish()
                        return@launch
                    }
                }
            }
            withContext(Dispatchers.IO) {
                // Resolve the persisted language before the first composition.
                StartupTrace.mark(StartupTrace.Event.LANGUAGE_BEGIN)
                concat.mobileLocales.state.value
                StartupTrace.mark(StartupTrace.Event.LANGUAGE_END)
            }
            if (isFinishing || isDestroyed) return@launch
            val initialized = initializeWithContent(
                initialize = {
                    nativeBootstrap.exceptionOrNull()?.let {
                        throw EngineUnavailable(
                            concat.mobileLocales.state.value.text("bkcut.mobile.engineUnavailable"), it,
                        )
                    }
                    StartupTrace.mark(StartupTrace.Event.ENGINE_BEGIN)
                    concat.engineFailure?.let { throw it }
                    StartupTrace.mark(StartupTrace.Event.ENGINE_END)
                },
                installContent = {
                    // Install the one composition while the engine worker is
                    // running, rather than putting both on the critical path.
                    StartupTrace.mark(StartupTrace.Event.CONTENT_BEGIN)
                    showEditorUi(opening, openingTool)
                    StartupTrace.mark(StartupTrace.Event.CONTENT_END)
                },
            )
            // Cancellation belongs to this activity; the application lazy
            // engine remains the same instance across activity recreation.
            if (isFinishing || isDestroyed) return@launch
            if (initialized.isSuccess) {
                if (ConcatNative.runtimeHostAvailable()) {
                    runCatching {
                        BKCatRuntime.installInitialized(
                            this@MainActivity,
                            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
                        )
                    }.onFailure {
                        android.util.Log.w("concat", "Runtime lifecycle observer unavailable")
                    }
                }
                Smoke.run(concat)
            }
            // Only the real outcome admits the home or its existing error page.
            // The home retains its own project-list readiness reporter.
            startupResult = initialized
        }
    }

    override fun reportFullyDrawn() {
        super.reportFullyDrawn()
        if (!fullyDrawnReported) {
            fullyDrawnReported = true
            StartupTrace.mark(StartupTrace.Event.FULLY_DRAWN)
        }
    }

    private fun showEditorUi(opening: String?, openingTool: String?) {
        setContent {
            val locale by concat.mobileLocales.state.collectAsStateWithLifecycle()
            ProvideMobileLocale(locale) {
                ConcatTheme {
                    val dark = Appearance.dark
                    androidx.compose.runtime.LaunchedEffect(dark) {
                        WindowCompat.getInsetsController(window, window.decorView).apply {
                            isAppearanceLightStatusBars = !dark
                            isAppearanceLightNavigationBars = !dark
                        }
                    }
                    val initialized = startupResult
                    val failure = initialized?.exceptionOrNull()
                    if (initialized == null) {
                        // A loading frame has no home readiness signal.
                        Box(
                            Modifier.fillMaxSize().background(ConcatColors.page),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(color = ConcatColors.accent)
                        }
                    } else if (failure != null) {
                        EngineFailedScreen(failure)
                    } else {
                        var open by rememberSaveable { mutableStateOf(opening) }
                        var tool by rememberSaveable { mutableStateOf(openingTool) }
                        // A new editor each time a project opens, even the same one again.
                        var session by rememberSaveable { mutableIntStateOf(0) }
                        var settings by rememberSaveable { mutableStateOf(false) }
                        val path = open
                        if (path == null && settings) {
                            SettingsScreen(onBack = { settings = false })
                        } else if (path == null) {
                            ProjectsScreen(
                                onOpen = { project, startTool ->
                                    session += 1
                                    tool = startTool
                                    open = project
                                },
                                onSettings = { settings = true },
                            )
                        } else {
                            EditorScreen(path, session, onClosed = {
                                open = null
                                tool = null
                            }, startTool = tool)
                        }
                    }
                }
            }
        }
    }
}


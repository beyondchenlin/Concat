// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Jareer Abdullah

package app.concat.editor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.core.view.WindowCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.concat.editor.engine.Wakefulness
import app.concat.editor.profile.ProfileTransferActivity
import app.concat.editor.quickcut.QuickCutProjectBuilder
import app.concat.editor.quickcut.QuickCutStyleConfig
import app.concat.editor.settings.LocalMobileLocale
import app.concat.editor.settings.ProvideMobileLocale
import app.concat.editor.startup.StartupStage
import app.concat.editor.startup.StartupTrace
import app.concat.editor.startup.WorkbenchStartup
import app.concat.editor.startup.attachWorkbench
import app.concat.editor.ui.EngineFailedScreen
import app.concat.editor.ui.components.ConcatIcon
import app.concat.editor.ui.editor.EditorScreen
import app.concat.editor.ui.icons.ConcatIcons
import app.concat.editor.ui.material.MaterialCreatorScreen
import app.concat.editor.ui.material.MaterialBrowserScreen
import app.concat.editor.ui.material.MaterialFeedScreen
import app.concat.editor.ui.material.MaterialImportListScreen
import app.concat.editor.ui.material.MaterialLibraryScreen
import app.concat.editor.ui.material.MaterialLoginScreen
import app.concat.editor.ui.material.MaterialProfileProbeScreen
import app.concat.editor.ui.material.MaterialAnalysisScreen
import app.concat.editor.ui.material.VideoAction
import app.concat.editor.ui.material.VideoRequest
import app.concat.editor.ui.material.VideoLaunch
import app.concat.editor.ui.material.FeedResume
import app.concat.editor.ui.material.MaterialRoute
import app.concat.editor.ui.material.MaterialShareListScreen
import app.concat.editor.ui.material.MaterialTableScreen
import app.concat.editor.ui.me.MeHubScreen
import app.concat.editor.ui.projects.ProjectsScreen
import app.concat.editor.ui.quickcut.QuickCutScreen
import app.concat.editor.ui.quickcut.QuickCutDraft
import app.concat.editor.ui.projects.QuickProjectsScreen
import app.concat.editor.ui.settings.AppLanguage
import app.concat.editor.ui.settings.SettingsScreen
import app.concat.editor.ui.theme.Appearance
import app.concat.editor.ui.theme.ConcatColors
import app.concat.editor.ui.theme.ConcatTheme
import app.concat.editor.ui.theme.ConcatType
import app.concat.editor.ui.theme.Radii
import app.concat.editor.ui.theme.Spacing
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

private enum class WorkbenchTab { Edit, QuickCut, Material, Me }

/** BK CUT 4-tab workbench (Edit / Quick Cut / Materials / Me) plus Editor and unchanged Settings. */
class MainActivity : ComponentActivity() {
    private val startup by viewModels<WorkbenchStartup>()
    private var fullyDrawnReported = false
    private var startupResult by mutableStateOf<Result<Unit>?>(null)
    private var pendingSharedLink by mutableStateOf<String?>(null)
    private var pendingImportUri by mutableStateOf<Uri?>(null)

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguage.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        StartupTrace.mark(StartupTrace.Event.ACTIVITY_CREATE)
        Appearance.initialize(applicationContext)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
        // For a run driven over adb: --es open <project folder> [--es tool captions|speech]
        val opening = intent.getStringExtra("open")
        val openingTool = intent.getStringExtra("tool")
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Wakefulness.held.collect { held ->
                    if (held) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        // A recreated window can attach the saved route immediately. Never cover
        // a ready workbench with another native loading view on configuration changes.
        if (startup.stage.value == StartupStage.Preparing) showStartupSpinner()
        lifecycleScope.launch {
            startup.stage.attachWorkbench(
                recover = {
                    if (isFinishing || isDestroyed) return@attachWorkbench
                    startActivity(Intent(this@MainActivity, ProfileTransferActivity::class.java))
                    finish()
                },
                install = { result ->
                    if (isFinishing || isDestroyed) return@attachWorkbench
                    startupResult = result
                    StartupTrace.mark(StartupTrace.Event.CONTENT_BEGIN)
                    showEditorUi(opening, openingTool)
                    StartupTrace.mark(StartupTrace.Event.CONTENT_END)
                },
                complete = { result ->
                    if (isFinishing || isDestroyed) return@attachWorkbench
                    startupResult = result
                    if (result.isSuccess) bindWorkbench()
                },
            )
        }
    }

    private fun showStartupSpinner() {
        val loading = FrameLayout(this).apply {
            setBackgroundColor(0xFF0E0E10.toInt())
            addView(
                ProgressBar(this@MainActivity),
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
        }
        setContentView(loading)
        // Give RenderThread the first traversal before the engine takes the native
        // loader lock. EGL initialization also needs that lock, even for a spinner.
        loading.doOnPreDraw {
            loading.post {
                if (!isFinishing && !isDestroyed) startup.start(concat)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        startup.setVisible(true)
    }

    override fun onStop() {
        // The replacement window inherits the same monitor. A real background
        // transition still stops discovery and receipt queries immediately.
        if (!isChangingConfigurations) startup.setVisible(false)
        super.onStop()
    }

    private fun bindWorkbench() {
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val type = intent.type.orEmpty()
                if (type.startsWith("text/plain")) {
                    val shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                    if (!shared.isNullOrBlank()) pendingSharedLink = shared
                } else {
                    val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                        ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
                    if (uri != null) pendingImportUri = uri
                }
            }
            Intent.ACTION_VIEW -> {
                intent.data?.let { pendingImportUri = it }
            }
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
                    LaunchedEffect(dark) {
                        WindowCompat.getInsetsController(window, window.decorView).apply {
                            isAppearanceLightStatusBars = !dark
                            isAppearanceLightNavigationBars = !dark
                        }
                    }
                    val initialized = startupResult
                    val failure = initialized?.exceptionOrNull()
                    if (initialized == null) {
                        Box(
                            Modifier.fillMaxSize().background(ConcatColors.page),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(color = ConcatColors.accent)
                        }
                    } else if (failure != null) {
                        EngineFailedScreen(failure)
                    } else {
                        WorkbenchShell(
                            initialOpen = opening,
                            initialTool = openingTool,
                            sharedLink = pendingSharedLink,
                            onSharedLinkConsumed = { pendingSharedLink = null },
                            importUri = pendingImportUri,
                            onImportUriConsumed = { pendingImportUri = null },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkbenchShell(
    initialOpen: String?,
    initialTool: String?,
    sharedLink: String?,
    onSharedLinkConsumed: () -> Unit,
    importUri: Uri?,
    onImportUriConsumed: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = context.concat
    val materialUi by app.materials.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var open by rememberSaveable { mutableStateOf(initialOpen) }
    var speechSeed by rememberSaveable { mutableStateOf<String?>(null) }
    var tool by rememberSaveable { mutableStateOf(initialTool) }
    var openAssistant by rememberSaveable { mutableStateOf(false) }
    var session by rememberSaveable { mutableIntStateOf(0) }
    var settings by rememberSaveable { mutableStateOf(false) }
    // PRD D06: normal cold start always stays on Edit (Projects) tab
    var activeTab by rememberSaveable { mutableStateOf(WorkbenchTab.Edit) }
    var projectsSecondaryOpen by remember { mutableStateOf(false) }
    var externalTemplatesToken by rememberSaveable { mutableStateOf<String?>(null) }

    val materialBackStack = remember { mutableStateListOf<MaterialRoute>() }
    var composingQuick by remember { mutableStateOf(false) }
    val quickState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    var quickDraft by remember { mutableStateOf(QuickCutDraft()) }
    fun finishQuick() {
        composingQuick = false
        quickState.removeState("compose")
        quickDraft = QuickCutDraft()
    }
    var quickCutSeedMedia by remember { mutableStateOf<List<String>>(emptyList()) }
    var quickCutSeedCopy by remember { mutableStateOf<String?>(null) }
    var quickCutSeedPreset by remember { mutableStateOf<String?>(null) }
    var quickCutSeedBgm by remember { mutableStateOf<String?>(null) }
    var quickCutOpenBgmSheet by remember { mutableStateOf(false) }
    var prefillMaterialLink by remember { mutableStateOf<String?>(null) }

    fun pushMaterialRoute(route: MaterialRoute) {
        materialBackStack.add(route)
    }

    fun popMaterialRoute() {
        if (materialBackStack.isNotEmpty()) materialBackStack.removeAt(materialBackStack.lastIndex)
    }

    // Keep the editor mounted until its normal save-and-close has succeeded.
    LaunchedEffect(sharedLink, open) {
        if (open == null && !sharedLink.isNullOrBlank()) {
            tool = null
            openAssistant = false
            prefillMaterialLink = sharedLink
            activeTab = WorkbenchTab.Material
            materialBackStack.clear()
            settings = false
            onSharedLinkConsumed()
        }
    }
    LaunchedEffect(importUri, open) {
        if (open == null && importUri != null) {
            tool = null
            openAssistant = false
            activeTab = WorkbenchTab.Material
            materialBackStack.clear()
            materialBackStack.add(MaterialRoute.ImportList(importUri))
            settings = false
            onImportUriConsumed()
        }
    }

    fun openEditor(projectPath: String, startTool: String? = null, launchAssistant: Boolean = false) {
        session += 1
        tool = startTool
        openAssistant = launchAssistant
        open = projectPath
    }

    fun createAndOpenFromMaterial(paths: List<String>, startTool: String? = null, copyLine: String? = null) {
        scope.launch {
            try {
                val stamp = SimpleDateFormat("MM-dd HH.mm", Locale.ROOT).format(Date())
                val path = QuickCutProjectBuilder.buildSingleProject(
                    api = app.api,
                    projectsDir = app.projectsDir,
                    projectName = "素材剪辑 $stamp",
                    width = 1080,
                    height = 1920,
                    mediaPaths = paths,
                    bgmPath = null,
                    beatSync = false,
                    copyLine = if (startTool == "speech") "" else copyLine.orEmpty(),
                    style = QuickCutStyleConfig(),
                )
                speechSeed = copyLine.takeIf { startTool == "speech" }
                materialBackStack.clear()
                openEditor(path, startTool = startTool, launchAssistant = false)
            } catch (e: Exception) {
                Toast.makeText(context, e.message ?: "无法创建工程", Toast.LENGTH_LONG).show()
            }
        }
    }

    var launchVideo by remember { mutableStateOf<VideoRequest?>(null) }
    val feedResume = remember(materialBackStack.lastOrNull()) { FeedResume() }
    fun startVideo(input: VideoRequest) {
        if (launchVideo == null && open == null) launchVideo = input
    }
    launchVideo?.let { request ->
        VideoLaunch(request, dismiss = { launchVideo = null }, retry = { launchVideo = it }) { project ->
            launchVideo = null
            openEditor(project, if (request.action == VideoAction.SPLIT) "split-video" else null)
        }
    }

    val path = open
    var checkedPath by remember(path, session) { mutableStateOf(false) }
    if (path != null && !checkedPath) {
        // Resolve before mounting EditorScreen. Neither its autosave nor an
        // automatically launched assistant can ever bind to the template.
        LaunchedEffect(path, session) {
            try {
                val copy = app.quickProjects.editablePath(path)
                if (copy == path) checkedPath = true
                else {
                    open = copy
                    Toast.makeText(context, "已新建项目，原快剪保持不变", Toast.LENGTH_SHORT).show()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                open = null
                openAssistant = false
                tool = null
                speechSeed = null
                Toast.makeText(context, e.message ?: "无法从快剪新建项目", Toast.LENGTH_LONG).show()
            }
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = ConcatColors.accent)
                Spacer(Modifier.height(16.dp))
                Text("正在打开项目", color = ConcatColors.fg)
            }
        }
        return
    }
    if (path != null) {
        EditorScreen(
            path = path,
            session = session,
            onClosed = {
                open = null
                speechSeed = null
                tool = null
                openAssistant = false
            },
            startTool = tool,
            speechSeed = speechSeed,
            openAssistantOnStart = openAssistant,
        )
        return
    }
    if (settings) {
        SettingsScreen(onBack = { settings = false })
        return
    }
    // Fullscreen Material secondary routes automatically hide bottom/rail nav
    val activeMaterialRoute = materialBackStack.lastOrNull()
    if (activeMaterialRoute != null) {
        when (activeMaterialRoute) {
            is MaterialRoute.Analysis -> MaterialAnalysisScreen(
                initialModel = activeMaterialRoute.model,
                initialTime = activeMaterialRoute.at,
                initialTab = activeMaterialRoute.initialTab,
                localUri = activeMaterialRoute.localUri,
                key = activeMaterialRoute.key,
                onBack = ::popMaterialRoute,
                onProject = { path -> materialBackStack.clear(); openEditor(path) },
            )
            is MaterialRoute.Feed -> MaterialFeedScreen(
                    onVideo = ::startVideo,
                    resume = feedResume, preparing = launchVideo != null,
                onAnalyze = { workKey, tabKind -> pushMaterialRoute(MaterialRoute.Analysis(key = workKey, initialTab = tabKind)) },
                route = activeMaterialRoute,
                onBack = ::popMaterialRoute,
                onOpenCreator = { creatorKey, anchor -> pushMaterialRoute(MaterialRoute.Creator(creatorKey, anchor)) },
                onOpenBrowser = { link -> pushMaterialRoute(MaterialRoute.Browser(link)) },
                onShareItem = { workKey -> pushMaterialRoute(MaterialRoute.ShareList(singleKey = workKey)) },
                onAudioQuick = { bgm ->
                    materialBackStack.clear()
                    quickCutSeedMedia = emptyList()
                    quickCutSeedCopy = null
                    quickCutSeedPreset = null
                    quickCutSeedBgm = bgm
                    composingQuick = true
                    activeTab = WorkbenchTab.QuickCut
                },
                onSendToQuickCut = { paths, copy, bgm ->
                    materialBackStack.clear()
                    quickCutSeedMedia = paths
                    quickCutSeedCopy = copy
                    quickCutSeedPreset = null
                    quickCutSeedBgm = bgm
                    composingQuick = true
                    activeTab = WorkbenchTab.QuickCut
                },
                onOneTapEdit = { paths, _ -> createAndOpenFromMaterial(paths, startTool = null, copyLine = null) },
                onSendToSpeech = { paths, draft -> createAndOpenFromMaterial(paths, startTool = "speech", copyLine = draft) },
            )
            is MaterialRoute.Creator -> MaterialCreatorScreen(
                creatorKey = activeMaterialRoute.creatorKey,
                anchorKey = activeMaterialRoute.anchorKey,
                onBack = ::popMaterialRoute,
                onOpenFeed = { feed -> pushMaterialRoute(feed) },
                onOpenProfileProbe = { url -> pushMaterialRoute(MaterialRoute.ProfileProbe(url)) },
                onOpenTableSelect = { filterState ->
                    pushMaterialRoute(MaterialRoute.WorkTable(initialFilter = filterState, startSelecting = true))
                },
                onShareCreator = { pushMaterialRoute(MaterialRoute.ShareList(creatorKey = activeMaterialRoute.creatorKey)) },
            )
            is MaterialRoute.ProfileProbe -> MaterialProfileProbeScreen(
                profileUrl = activeMaterialRoute.url,
                onBack = ::popMaterialRoute,
                onOpenLogin = { site -> pushMaterialRoute(MaterialRoute.Login(site)) },
            )
            is MaterialRoute.Login -> MaterialLoginScreen(
                site = activeMaterialRoute.site,
                onDone = ::popMaterialRoute,
            )
            is MaterialRoute.Browser -> MaterialBrowserScreen(
                link = activeMaterialRoute.link,
                onBack = ::popMaterialRoute,
                onLogin = { pushMaterialRoute(MaterialRoute.Login(it)) },
            )
            is MaterialRoute.WorkTable -> MaterialTableScreen(
                    onVideo = ::startVideo,
                initialFilter = activeMaterialRoute.initialFilter,
                startSelecting = activeMaterialRoute.startSelecting,
                onBrowser = { pushMaterialRoute(MaterialRoute.Browser(it)) },
                onBack = ::popMaterialRoute,
                onOpenShare = { keys -> pushMaterialRoute(MaterialRoute.ShareList(selectedKeys = keys)) },
                onOpenImport = { uri -> pushMaterialRoute(MaterialRoute.ImportList(uri)) },
                onOpenProfileProbe = { url -> pushMaterialRoute(MaterialRoute.ProfileProbe(url)) },
                onSendToQuickCut = { paths, copy, bgm ->
                    materialBackStack.clear()
                    quickCutSeedMedia = paths
                    quickCutSeedCopy = copy
                    quickCutSeedPreset = null
                    quickCutSeedBgm = bgm
                    composingQuick = true
                    activeTab = WorkbenchTab.QuickCut
                },
                onSendToEdit = { paths, copy ->
                    createAndOpenFromMaterial(paths, startTool = null, copyLine = copy)
                },
            )
            is MaterialRoute.ShareList -> MaterialShareListScreen(
                route = activeMaterialRoute,
                onBack = ::popMaterialRoute,
            )
            is MaterialRoute.ImportList -> MaterialImportListScreen(
                uri = activeMaterialRoute.uri,
                onDone = { openTable ->
                    popMaterialRoute()
                    if (openTable && materialBackStack.lastOrNull() !is MaterialRoute.WorkTable) {
                        pushMaterialRoute(MaterialRoute.WorkTable())
                    }
                },
            )
        }
        return
    }

    val wideLayout = LocalConfiguration.current.screenWidthDp >= 600
    val showPrimaryNav = !projectsSecondaryOpen
    val downloadJobs by app.materials.downloads.jobs.collectAsStateWithLifecycle()
    val materialBadge = materialUi.busy || materialUi.pendingQueueKeys.isNotEmpty() || downloadJobs.isNotEmpty()

    BackHandler(enabled = activeTab != WorkbenchTab.Edit && showPrimaryNav) {
        activeTab = WorkbenchTab.Edit
    }

    BackHandler(enabled = activeTab == WorkbenchTab.QuickCut && composingQuick) { finishQuick() }
    val tabContent: @Composable (Modifier) -> Unit = { contentModifier ->
        Box(contentModifier) {
            when (activeTab) {
                WorkbenchTab.Edit -> ProjectsScreen(
                    onOpen = { project, startTool -> openEditor(project, startTool) },
                    onSettings = null, // Settings entry lives in Tab 4 ("Me") per PRD D05
                    onSecondaryPageChange = { projectsSecondaryOpen = it },
                    externalOpenTemplatesToken = externalTemplatesToken,
                    onExternalTemplatesConsumed = { externalTemplatesToken = null },
                )
                WorkbenchTab.QuickCut -> if (!composingQuick) {
                    QuickProjectsScreen(onOpen = { openEditor(it) }, onCompose = { composingQuick = true })
                } else quickState.SaveableStateProvider("compose") {
                    QuickCutScreen(
                        draft = quickDraft,
                        seedMediaPaths = quickCutSeedMedia,
                        seedCopyText = quickCutSeedCopy,
                        seedPresetId = quickCutSeedPreset,
                        seedBgmPath = quickCutSeedBgm,
                        seedOpenBgmSheet = quickCutOpenBgmSheet,
                        onSeedConsumed = {
                            quickCutSeedMedia = emptyList()
                            quickCutSeedCopy = null
                            quickCutSeedPreset = null
                            quickCutSeedBgm = null
                            quickCutOpenBgmSheet = false
                        },
                        onOpenProject = { p, launchAssistant -> finishQuick(); openEditor(p, launchAssistant = launchAssistant) },
                        onBatchCreated = { finishQuick(); activeTab = WorkbenchTab.Edit },
                    )
                }
                WorkbenchTab.Material -> MaterialLibraryScreen(
                    onVideo = ::startVideo,
                    incomingLink = prefillMaterialLink,
                    onIncomingLinkConsumed = { prefillMaterialLink = null },
                    onOpenRoute = ::pushMaterialRoute,
                    onSendToQuickCut = { paths, copy, bgm ->
                        quickCutSeedMedia = paths
                        quickCutSeedCopy = copy
                        quickCutSeedPreset = null
                        quickCutSeedBgm = bgm
                        composingQuick = true
                        activeTab = WorkbenchTab.QuickCut
                    },
                    onSendToEdit = { paths, copy ->
                        createAndOpenFromMaterial(paths, startTool = null, copyLine = copy)
                    },
                )
                WorkbenchTab.Me -> MeHubScreen(
                    onOpenSettings = { settings = true },
                    onOpenTemplates = {
                        externalTemplatesToken = UUID.randomUUID().toString()
                        activeTab = WorkbenchTab.Edit
                    },
                    onOpenProject = { p -> openEditor(p) },
                    onJumpToMaterials = { activeTab = WorkbenchTab.Material },
                    onJumpToEdit = { activeTab = WorkbenchTab.Edit },
                    onSendToQuickCut = { paths, copy, presetId, bgm ->
                        quickCutSeedMedia = paths
                        quickCutSeedCopy = copy
                        quickCutSeedPreset = presetId
                        quickCutSeedBgm = bgm
                        quickCutOpenBgmSheet = false
                        composingQuick = true
                        activeTab = WorkbenchTab.QuickCut
                    },
                    onOpenBgmLibrary = {
                        quickCutOpenBgmSheet = true
                        composingQuick = true
                        activeTab = WorkbenchTab.QuickCut
                    },
                    onOpenMaterialRoute = ::pushMaterialRoute,
                )
            }
        }
    }

    // Responsive 4-tab layout: left NavigationRail on >= 600dp tablets/wide, bottom bar on phones
    if (wideLayout) {
        Row(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
            if (showPrimaryNav) {
                WorkbenchRail(activeTab, materialBadge) { activeTab = it }
            }
            tabContent(Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        Column(Modifier.fillMaxSize().background(ConcatColors.page).safeDrawingPadding()) {
            tabContent(Modifier.weight(1f).fillMaxWidth())
            if (showPrimaryNav) {
                WorkbenchBottomBar(activeTab, materialBadge) { activeTab = it }
            }
        }
    }
}

private data class NavTabSpec(val tab: WorkbenchTab, val labelKey: String, val icon: ImageVector)

private val WORKBENCH_TABS = listOf(
    NavTabSpec(WorkbenchTab.Edit, "bkcut.nav.edit", ConcatIcons.Razor),
    NavTabSpec(WorkbenchTab.QuickCut, "bkcut.nav.quickcut", ConcatIcons.Sparkle),
    NavTabSpec(WorkbenchTab.Material, "bkcut.nav.material", ConcatIcons.Import),
    NavTabSpec(WorkbenchTab.Me, "bkcut.nav.me", ConcatIcons.MaskCircle),
)

@Composable
private fun WorkbenchBottomBar(
    active: WorkbenchTab,
    materialBadge: Boolean,
    onSelect: (WorkbenchTab) -> Unit,
) {
    val locale = LocalMobileLocale.current
    Column(Modifier.fillMaxWidth().background(ConcatColors.launchPanel)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(ConcatColors.line))
        Row(
            Modifier.fillMaxWidth().height(60.dp).padding(horizontal = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (spec in WORKBENCH_TABS) {
                val selected = spec.tab == active
                val tint = if (selected) ConcatColors.accent else ConcatColors.fgDim
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(Radii.md))
                        .clickable { onSelect(spec.tab) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box {
                        ConcatIcon(spec.icon, tint = tint, size = 21.dp)
                        if (spec.tab == WorkbenchTab.Material && materialBadge) {
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(ConcatColors.accent),
                            )
                        }
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(locale.text(spec.labelKey), style = ConcatType.badge, color = tint, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun WorkbenchRail(
    active: WorkbenchTab,
    materialBadge: Boolean,
    onSelect: (WorkbenchTab) -> Unit,
) {
    val locale = LocalMobileLocale.current
    Row(Modifier.fillMaxHeight().background(ConcatColors.launchPanel)) {
        Column(
            Modifier.width(76.dp).fillMaxHeight().padding(vertical = Spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            for (spec in WORKBENCH_TABS) {
                val selected = spec.tab == active
                val tint = if (selected) ConcatColors.accent else ConcatColors.fgDim
                Column(
                    Modifier
                        .width(62.dp)
                        .clip(RoundedCornerShape(Radii.md))
                        .background(if (selected) ConcatColors.accentSoft else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable { onSelect(spec.tab) }
                        .padding(vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box {
                        ConcatIcon(spec.icon, tint = tint, size = 21.dp)
                        if (spec.tab == WorkbenchTab.Material && materialBadge) {
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(ConcatColors.accent),
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(locale.text(spec.labelKey), style = ConcatType.badge, color = tint, maxLines = 1)
                }
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(ConcatColors.line))
    }
}

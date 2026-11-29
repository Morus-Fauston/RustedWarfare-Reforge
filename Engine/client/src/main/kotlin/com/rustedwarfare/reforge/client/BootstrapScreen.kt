package com.rustedwarfare.reforge.client

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.Texture
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.CheckBox
import com.badlogic.gdx.scenes.scene2d.ui.Image
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.SelectBox
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextButton
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener
import com.badlogic.gdx.utils.Align
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections

/**
 * Thin application shell coordinating out-of-game screens ([AppShell]), asynchronous match preparation
 * ([SandboxLoader]), user/resource/content settings, and the extracted [InGameMatchScreen] host (ENG-P018-002).
 */
class BootstrapScreen(
    private val initialRoot: Path = Paths.get("TestLab/local/P001-移动沙盒输入"),
    private val evidence: ClientEvidence = ClientEvidence.NONE,
    private val touchControls: Boolean = false,
    private val visualSettings: VisualAssetSettings? = null,
    private val soundFactory: PlaybackSoundFactory = GdxPlaybackSoundFactory,
    private val testScenarioSeed: Path? = null,
    private val selectDefaultTestScenario: Boolean = false,
    private val alternateStartSeed: Path? = null,
    private val development: Boolean = false,
    private val initialContent: Boolean = true,
    openSetup: Boolean = true,
    private val cameraStartSeed: Path? = null,
    private val initialSkirmishMap: Path? = null,
    private val initialUiThemePacks: List<Path> = emptyList(),
    private val initialCatalogSceneId: String? = null,
    val userSettingsStore: UserSettingsStore? = null,
    private val hotspotSummaryPath: Path? = null,
) : ApplicationAdapter() {
    private enum class StartupPage { HOME, SETUP, CONTENT, RESOURCES, DEVELOPMENT, MAPS }
    private data class ContentCandidate(val root: Path, val content: ContentPackChoice?)

    private lateinit var batch: SpriteBatch
    private lateinit var shapes: ShapeRenderer
    private lateinit var skin: Skin
    private lateinit var stage: Stage

    private var ephemeralSettingsDir: Path? = null
    private val effectiveSettingsStore: UserSettingsStore by lazy {
        userSettingsStore ?: run {
            val dir = Files.createTempDirectory("rwre-ephemeral-settings-").toAbsolutePath().normalize()
            ephemeralSettingsDir = dir
            UserSettingsStore(dir.resolve("settings.json"))
        }
    }
    private var activeBuiltInThemeId: BuiltInUiThemeId = userSettingsStore?.effective?.themeId ?: BuiltInUiThemeId.DARK
    private var userScaleMultiplier: Float = userSettingsStore?.effective?.uiScaleMultiplier ?: 1.0f
    private var activeUiTheme: UiTheme = UiTheme.builtIn(activeBuiltInThemeId)
    private var activeThemeAssetResolver: UiThemeAssetResolver = UiThemeAssetResolver(initialUiThemePacks)
    private val uiThemeProvider: UiThemeProvider = UiThemeProvider { activeUiTheme }
    val currentBuiltInThemeId: BuiltInUiThemeId get() = activeBuiltInThemeId
    val currentUiTheme: UiTheme get() = activeUiTheme
    val currentUserScaleMultiplier: Float get() = userScaleMultiplier

    private var commandIcons: HudCommandIconAtlas? = null
    private val viewport = ScreenViewport()
    private var uiMetrics: UiMetrics = UiScale.metrics(960, 640, touchControls, userScaleMultiplier = userScaleMultiplier)
    private var fontSet: UiFontSet? = null
    private var fallbackFont: BitmapFont? = null
    private val fontDebouncer = FontRebuildDebouncer()
    private val battlefieldCamera = OrthographicCamera()
    private val battlefieldWidth: Float get() = battlefieldCamera.viewportWidth.takeIf { it > 0f } ?: viewport.worldWidth
    private val battlefieldHeight: Float get() = battlefieldCamera.viewportHeight.takeIf { it > 0f } ?: viewport.worldHeight

    private val loader = SandboxLoader()
    internal val hotspotProfiler = LiveHotspotProfiler()

    internal val inGameScreen = InGameMatchScreen(
        touchControls = touchControls,
        development = development,
        evidence = evidence,
        soundFactory = soundFactory,
        hotspotProfiler = hotspotProfiler,
        hotspotSummaryPath = hotspotSummaryPath,
        uiThemeProvider = uiThemeProvider,
        fontsProvider = { fontSet },
        fallbackFontProvider = { fallbackFont ?: skin.getFont("default") },
        commandIconProvider = { name -> commandIcons?.icon(name) },
        effectiveAudioVolumeProvider = ::effectiveAudioVolumeMultiplier,
        userSettingsProvider = { effectiveSettingsStore.effective },
        touchCameraJoystickEnabledProvider = { activeSession ->
            if (userSettingsStore != null) {
                effectiveSettingsStore.effective.touchCameraJoystick
            } else {
                activeSession?.options?.cameraJoystickEnabled == true
            }
        },
        onRequestRestartMatch = ::requestLoad,
        onRequestLeaveMatch = ::leaveMatch,
        onOpenInMatchSettings = ::openInMatchSettings,
        onCloseInMatchSettings = ::closeInMatchSettings,
        onCloseOutGameDropdowns = { ::stage.isInitialized && UnifiedDropdown.closeAllOpenDropdowns(stage) },
        hasActiveShellModal = { appShell.hasActiveModal },
        onCloseShellModal = { appShell.closeModal() },
        onHudDirty = {
            lastHudState = null
            if (presentationReady) updateHud()
        },
    )

    // Hidden out-of-game setup bridge controls preserved for SandboxSetupProbe and PlatformSessionRunner
    private lateinit var cameraJoystickBox: CheckBox
    private lateinit var deploymentBox: CheckBox
    private lateinit var noNukesBox: CheckBox
    private lateinit var rootField: TextField
    private lateinit var modeBox: SelectBox<String>
    private lateinit var shareBox: CheckBox
    private lateinit var startButton: TextButton
    private lateinit var exitButton: TextButton
    private lateinit var contentLabel: Label
    private lateinit var visualsTab: TextButton
    private lateinit var packTab: TextButton
    private lateinit var setupButton: TextButton
    private lateinit var retryContentButton: TextButton
    private lateinit var menuBackButton: TextButton
    private lateinit var quitButton: TextButton
    private lateinit var previewHeading: Label
    private lateinit var startupTitle: Label
    private lateinit var startupStatus: Label
    private lateinit var startupNotice: ScrollPane
    private lateinit var startupFrame: Image
    private lateinit var mapPreview: Actor

    private val visualState = visualSettings?.let {
        VisualAssetSettingsSession(it, userSettingsStore?.effective?.allEffectivePackOptions().orEmpty())
    }
    private var visualPanel: VisualAssetSettingsPanel? = null
    private var pendingStartupPackReconcile = false
    private val packState = ContentPackSelectionSession()
    private var packPanel: ContentPackPanel? = null
    private lateinit var dynamicMapBackdrop: DynamicMapBackdrop
    private var outGameControlIcons: OutGameControlIcons? = null

    val skirmishLobbyState: SkirmishLobbyState = SkirmishLobbyState()
    val freeSandboxLobbyState: SkirmishLobbyState = SkirmishLobbyState(freeSandboxMode = true)
    var lastSkirmishLaunchConfig: SkirmishLaunchConfig? = null
        private set
    private var lobbyExplicitMapChosen: Boolean = false
    private var loadingTipCounter: Int = 0
    private var loadingStartedNanos: Long = 0L
    private var nextLoadFollowScriptedCamera: Boolean = true
    private val holdLoadingProgressOverride: Float? =
        System.getProperty("reforge.ui.holdLoadingProgress")?.toFloatOrNull()?.coerceIn(0f, 1f)

    lateinit var mainMenuScreen: MainMenuScreen
        private set
    lateinit var mapPickerScreen: MapPickerScreen
        private set
    lateinit var skirmishLobbyScreen: SkirmishLobbyScreen
        private set
    lateinit var testAndSandboxScreen: TestAndSandboxScreen
        private set
    lateinit var matchLoadingScreen: MatchLoadingScreen
        private set
    lateinit var settingsScreen: SettingsScreen
        private set
    private lateinit var devTestScenesRelay: Actor
    private var pendingAutoEnableContentPackId: String? = null
    private var startupPage = if (openSetup) StartupPage.SETUP else StartupPage.HOME
    private var settingsBack = startupPage
    private var activeSettingsPage: StartupPage = StartupPage.RESOURCES
    private var syncingShellRoute = false
    internal val currentStartupPageNameForTest: String get() = startupPage.name

    val appShell: AppShell = AppShell(
        initialRoute = if (openSetup) OutGameRoute.SKIRMISH_LOBBY else OutGameRoute.MAIN_MENU,
        onRouteChanged = { route -> syncStartupPageFromShell(route) },
        onCancelLoading = { if (loading) leaveMatch() },
        onRequestExitApp = { Gdx.app?.exit() },
    )

    init {
        userSettingsStore?.effective?.let { effective ->
            UiStrings.currentLanguage = effective.language
            visualState?.syncPackOptions(effective.allEffectivePackOptions())
        }
        activeUiTheme = composeUiThemeForBuiltIn(activeBuiltInThemeId, null)
    }

    private val qualification = SandboxLoader()
    private var contentInput: String? = null
    private var contentCandidate: ContentCandidate? = null
    private var qualifiedContent: Result<LoadedSandbox>? = null
    private val testScenes = TestScenarioMenu().apply {
        if (development && selectDefaultTestScenario) choose(requireNotNull(testScenarioSeed))
    }
    private var testScenePanel: TestScenarioPanel? = null
    private lateinit var testSceneTab: TextButton
    private val skirmishMapState = SkirmishMapSelectionState()
    private var skirmishMapPanel: SkirmishMapPanel? = null
    private lateinit var skirmishMapTab: TextButton
    private var customRootText = if (initialContent) initialRoot.toAbsolutePath().normalize().toString() else ""
    private val launch = SandboxLaunchState(
        SandboxConfiguration(
            initialRoot.toAbsolutePath().normalize(),
            SandboxOptions(
                deploymentEnabled = development && !touchControls,
                cameraJoystickEnabled = userSettingsStore?.effective?.touchCameraJoystick ?: true,
            ),
            visualState?.selection ?: VisualAssetSelection(),
        ),
    )

    init {
        syncOutGameMapCatalogDirectories()
    }

    private var pendingLoad: SandboxLoad? = null
    private var loading = false
    private var loadingDrawn = false
    private var menuDrawn = false
    private var menuEpoch = 0L
    private var lastStartAvailable: Boolean? = null
    private var firstDrawnGeneration: Long? = null
    private var generation = 0L
    val inputGeneration: Long get() = launch.generation

    fun deployProjectiles(requestId: String, batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt =
        inGameScreen.deployProjectiles(requestId, batch)

    fun deploymentReceipt(sequence: Long): SandboxCommandReceipt? =
        inGameScreen.deploymentReceipt(sequence)

    private var activeRoot: Path = initialRoot
    private var paused = false
    private var loadError: String? = null
    private var visualRecoveryFailed = false
    private var presentationReady = false
    private var disposed = false

    private data class HudState(
        val inGame: InGameMatchScreen.HudSyncSlice,
        val canEdit: Boolean,
        val loading: Boolean,
        val preparationStatus: String?,
        val error: String?,
        val hasSession: Boolean,
        val language: UiLanguage,
        val startupPage: StartupPage,
    )
    private var lastHudState: HudState? = null
    private val drawnActionLayout = DrawnActionLayout()

    override fun create() {
        createPresentation()
        updateHud()
    }

    private fun createPresentation() {
        syncOutGameMapCatalogDirectories()
        lastHudState = null
        drawnActionLayout.invalidate()
        val created = mutableListOf<() -> Unit>()
        try {
            val initW = Gdx.graphics?.width?.takeIf { it > 0 } ?: 960
            val initH = Gdx.graphics?.height?.takeIf { it > 0 } ?: 640
            val initPpc = Gdx.graphics?.ppcY?.takeIf { it > 0f } ?: 0f
            val initPpi = Gdx.graphics?.ppiY?.takeIf { it > 0f } ?: 0f
            uiMetrics = UiScale.metricsFromDensity(initW, initH, touchControls, initPpc, initPpi, userScaleMultiplier)
            viewport.unitsPerPixel = 1f / uiMetrics.scale
            viewport.update(initW, initH, true)
            battlefieldCamera.setToOrtho(false, viewport.worldWidth, viewport.worldHeight)
            batch = SpriteBatch(8191).also {
                it.setBlendFunctionSeparate(
                    GL20.GL_SRC_ALPHA,
                    GL20.GL_ONE_MINUS_SRC_ALPHA,
                    GL20.GL_ONE,
                    GL20.GL_ONE_MINUS_SRC_ALPHA,
                )
                created += { it.dispose() }
            }
            shapes = ShapeRenderer().also { created += { it.dispose() } }
            val createdFonts = createSafeFontSet(uiMetrics.scale, collectFontPreloadStrings())
            fontSet = createdFonts
            fallbackFont = if (createdFonts == null) BitmapFont() else null
            if (createdFonts != null) {
                fontDebouncer.markApplied(uiMetrics.scale)
                created += { createdFonts.close(); if (fontSet === createdFonts) fontSet = null }
            } else {
                val fb = fallbackFont
                created += { fb?.dispose(); if (fallbackFont === fb) fallbackFont = null }
            }
            skin = makeSkin(createdFonts?.body ?: checkNotNull(fallbackFont)).also { s ->
                created += {
                    if (s.has("default-font", BitmapFont::class.java)) {
                        s.remove("default-font", BitmapFont::class.java)
                    }
                    s.dispose()
                }
            }
            stage = Stage(viewport, batch).also { created += { it.dispose() } }

            fun label(text: String, x: Float, y: Float, w: Float, h: Float): Label = Label(text, skin).also {
                it.setBounds(x, y - h, w, h); it.setAlignment(Align.topLeft); it.setWrap(true)
                it.touchable = Touchable.disabled; stage.addActor(it)
            }

            exitButton = button("Return to menu", 752f, 72f, 176f) { leaveMatch() }
            contentLabel = label("Content folder", 752f, 378f, 176f, 24f)
            rootField = TextField(testScenes.choice?.root?.toString() ?: customRootText, skin).also {
                it.setOnlyFontChars(false)
                it.setBounds(752f, 312f, 176f, 34f); stage.addActor(it)
                it.isDisabled = touchControls
                it.addListener(object : ChangeListener() {
                    override fun changed(event: ChangeEvent, actor: Actor) {
                        if (!testScenes.selected) customRootText = it.text
                        lastHudState = null
                        updateHud()
                    }
                })
            }
            modeBox = SelectBox<String>(skin).also {
                it.setItems("NoFog", "Memory", "Hardcore", "BasicFog")
                it.selectedIndex = launch.configuration.options.mode.ordinal
                it.setBounds(752f, 264f, 176f, 40f)
                it.addListener(object : ChangeListener() {
                    override fun changed(event: ChangeEvent, actor: Actor) {
                        if (launch.canEdit) launch.configure(launch.configuration.copy(options =
                            launch.configuration.options.copy(mode = SandboxMode.entries[modeBox.selectedIndex])))
                    }
                })
                stage.addActor(it)
            }
            shareBox = CheckBox(" Shared vision", skin).also {
                it.isChecked = launch.configuration.options.shareAlliedVision
                it.setBounds(752f, 216f, 176f, 40f)
                it.addListener(object : ChangeListener() {
                    override fun changed(event: ChangeEvent, actor: Actor) {
                        if (launch.canEdit) launch.configure(launch.configuration.copy(options =
                            launch.configuration.options.copy(shareAlliedVision = shareBox.isChecked)))
                    }
                })
                stage.addActor(it)
            }
            // Note: SandboxSetupProbe on Android expects exactly one SelectBox and one CheckBox on Stage when touchControls=true;
            // keep desktop-only / hidden checkboxes off Stage when touchControls=true unless needed!
            // Wait: originally deploymentBox, noNukesBox, cameraJoystickBox WERE added to Stage unconditionally in BootstrapScreen.
            // Wait: why did SandboxSetupProbe check `shares.size == 1`? Let's check: in original BootstrapScreen lines 566-608,
            // shareBox, deploymentBox, noNukesBox, cameraJoystickBox were ALL added to stage! Keep exact Stage actor set for Setup controls:
            deploymentBox = CheckBox(" Sandbox deployment", skin).also {
                it.isChecked = launch.configuration.options.deploymentEnabled
                it.setBounds(752f, 176f, 176f, 40f)
                it.addListener(object : ChangeListener() {
                    override fun changed(event: ChangeEvent, actor: Actor) {
                        if (launch.canEdit) launch.configure(launch.configuration.copy(options =
                            launch.configuration.options.copy(deploymentEnabled = deploymentBox.isChecked)))
                    }
                })
                stage.addActor(it)
            }
            noNukesBox = CheckBox(" No nukes", skin).also {
                it.isChecked = !launch.configuration.options.nukesEnabled
                it.setBounds(752f, 136f, 176f, 36f)
                it.addListener(object : ChangeListener() {
                    override fun changed(event: ChangeEvent, actor: Actor) {
                        if (launch.canEdit) launch.configure(launch.configuration.copy(options =
                            launch.configuration.options.copy(nukesEnabled = !noNukesBox.isChecked)))
                    }
                })
                stage.addActor(it)
            }
            cameraJoystickBox = CheckBox(" Camera joystick", skin).also {
                it.isChecked = launch.configuration.options.cameraJoystickEnabled
                it.addListener(object : ChangeListener() {
                    override fun changed(event: ChangeEvent, actor: Actor) {
                        if (touchControls && launch.canEdit) launch.configure(launch.configuration.copy(options =
                            launch.configuration.options.copy(cameraJoystickEnabled = cameraJoystickBox.isChecked)))
                    }
                })
                stage.addActor(it)
            }
            startupFrame = Image(skin.newDrawable("white", Color(.14f, .17f, .15f, 1f))).also {
                it.touchable = Touchable.disabled
                stage.addActor(it)
                it.zIndex = 0
            }
            dynamicMapBackdrop = DynamicMapBackdrop(
                skin = skin,
                themeProvider = uiThemeProvider,
                activeMapProvider = {
                    val selectedTmx = skirmishMapState.selected
                    val selectedCat = skirmishMapState.selectedCatalog
                    when {
                        appShell.currentRoute == OutGameRoute.LOADING && ::matchLoadingScreen.isInitialized && matchLoadingScreen.currentSummary != null -> {
                            val s = checkNotNull(matchLoadingScreen.currentSummary)
                            s.mapId to s.mapDefinition
                        }
                        appShell.currentRoute == OutGameRoute.TEST_AND_SANDBOX && ::testAndSandboxScreen.isInitialized -> {
                            if (testAndSandboxScreen.currentMode == TestSandboxMode.TEST_SCENES && testScenes.choice != null) {
                                val ch = checkNotNull(testScenes.choice)
                                ch.id to ch.scenario.map
                            } else {
                                freeSandboxLobbyState.selectedMap.id to freeSandboxLobbyState.selectedMap.mapDefinition
                            }
                        }
                        selectedTmx != null -> selectedTmx.path.toString() to selectedTmx.map
                        selectedCat != null -> selectedCat.entry.id to selectedCat.map
                        else -> skirmishLobbyState.selectedMap.id to skirmishLobbyState.selectedMap.mapDefinition
                    }
                },
                deepScrimProvider = {
                    appShell.currentRoute != OutGameRoute.MAIN_MENU && appShell.currentRoute != OutGameRoute.LOADING
                },
            ).also {
                stage.addActor(it)
                it.zIndex = 0
                created += { it.close() }
            }
            mainMenuScreen = MainMenuScreen(
                skin = skin,
                appShell = appShell,
                themeProvider = uiThemeProvider,
                assetResolverProvider = { activeThemeAssetResolver },
                fontsProvider = { fontSet },
                fallbackFontProvider = { fallbackFont ?: skin.getFont("default") },
                scaleProvider = { uiMetrics.scale },
                touchControls = touchControls,
                onSelectSkirmish = { showStartupPage(StartupPage.SETUP) },
                onSelectSandbox = { showStartupPage(StartupPage.DEVELOPMENT) },
                onSelectSettings = {
                    if (::settingsScreen.isInitialized) {
                        settingsScreen.inMatchMode = false
                        settingsScreen.selectCategory(SettingsCategory.GENERAL)
                        settingsScreen.syncControlsFromStore()
                    }
                    openSettingsPage(StartupPage.RESOURCES)
                },
                onSelectQuit = {
                    if (touchControls) {
                        appShell.handleBackKey(requireMainMenuExitConfirm = true)
                        mainMenuScreen.syncModalInteractiveState()
                        lastHudState = null
                        if (presentationReady) updateHud()
                    } else {
                        Gdx.app?.exit()
                    }
                },
            ).also {
                stage.addActor(it)
                created += { it.close() }
            }
            val createdControlIcons = OutGameControlIcons()
            outGameControlIcons = createdControlIcons
            created += {
                createdControlIcons.close()
                if (outGameControlIcons === createdControlIcons) outGameControlIcons = null
            }
            mapPickerScreen = MapPickerScreen(
                skin = skin,
                themeProvider = uiThemeProvider,
                fontsProvider = { fontSet },
                fallbackFontProvider = { fallbackFont ?: skin.getFont("default") },
                onNavigateOpen = { showStartupPage(StartupPage.MAPS) },
                onNavigateClose = { appShell.handleBackKey(requireMainMenuExitConfirm = false) },
            ).also {
                stage.addActor(it)
                created += { it.close() }
            }
            skirmishLobbyScreen = SkirmishLobbyScreen(
                skin = skin,
                appShell = appShell,
                lobbyState = skirmishLobbyState,
                themeProvider = uiThemeProvider,
                iconsProvider = { outGameControlIcons },
                fontsProvider = { fontSet },
                fallbackFontProvider = { fallbackFont ?: skin.getFont("default") },
                canStartProvider = { canStartFromSkirmishLobby() },
                statusMessageProvider = {
                    loadError
                        ?: skirmishMapState.error
                        ?: packState.error
                        ?: packState.compositionError
                        ?: visualState?.error
                        ?: (if (visualState?.canStart == false) visualState.operationLabel else null)
                },
                onNavigateBack = { appShell.handleBackKey(requireMainMenuExitConfirm = false) },
                onOpenMapPicker = { currentId, onChosen ->
                    openMapPicker(currentId, MapPickerFilter.SKIRMISH) { chosen ->
                        lobbyExplicitMapChosen = true
                        chosen.tmxPath?.let { tmx ->
                            skirmishMapState.select(tmx, currentOriginalDirectory(), chosen.localizedTitle())
                        }
                        onChosen(chosen)
                    }
                },
                onLoadCustomTmxPath = { rawPath ->
                    val origDir = currentOriginalDirectory()
                    if (skirmishMapState.selectPath(rawPath, origDir)) {
                        lobbyExplicitMapChosen = true
                        val sel = checkNotNull(skirmishMapState.selected)
                        OutGameMapCatalog.findByIdOrPath(sel.path.toString())
                            ?: OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                    } else {
                        null
                    }
                },
                onStartMatch = { config -> launchFromSkirmishLobby(config) },
                onConfigMutated = {
                    loadError = null
                    lastHudState = null
                    if (presentationReady) updateHud()
                },
            ).also {
                stage.addActor(it)
                created += { it.close() }
            }
            testAndSandboxScreen = TestAndSandboxScreen(
                skin = skin,
                freeSandboxState = freeSandboxLobbyState,
                testScenes = testScenes,
                development = development,
                testScenarioSeed = testScenarioSeed,
                alternateStartSeed = alternateStartSeed,
                cameraStartSeed = cameraStartSeed,
                themeProvider = uiThemeProvider,
                iconsProvider = { outGameControlIcons },
                fontsProvider = { fontSet },
                fallbackFontProvider = { fallbackFont ?: skin.getFont("default") },
                canStartBaseProvider = { visualState?.canStart != false && packState.canStart },
                canStartTestSceneProvider = { visualState?.canStart != false },
                statusMessageProvider = {
                    loadError
                        ?: skirmishMapState.error
                        ?: packState.error
                        ?: packState.compositionError
                        ?: visualState?.error
                        ?: (if (visualState?.canStart == false) visualState.operationLabel else null)
                },
                onNavigateBack = { appShell.handleBackKey(requireMainMenuExitConfirm = false) },
                onOpenMapPicker = { currentId, onChosen ->
                    openMapPicker(currentId, MapPickerFilter.FREE_SANDBOX, onChosen)
                },
                onLoadCustomTmxPath = { rawPath ->
                    val origDir = currentOriginalDirectory()
                    val probe = SkirmishMapSelectionState()
                    if (probe.selectPath(rawPath, origDir)) {
                        val sel = checkNotNull(probe.selected)
                        OutGameMapCatalog.findByIdOrPath(sel.path.toString())
                            ?: OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                    } else {
                        loadError = probe.error
                        null
                    }
                },
                onTestSceneMutated = {
                    if (visualState?.busy == true) visualState.cancel()
                    if (testScenes.selected) {
                        lobbyExplicitMapChosen = false
                        skirmishMapState.clear()
                        if (::rootField.isInitialized && !rootField.isDisabled) customRootText = rootField.text
                        testScenes.choice?.let { if (::rootField.isInitialized) rootField.text = it.root.toString() }
                    } else if (::rootField.isInitialized) {
                        rootField.text = customRootText
                    }
                    val selected = testScenes.choice
                    evidence.record(
                        "test-scenario-choice",
                        mapOf(
                            "selected" to testScenes.selected,
                            "id" to selected?.id,
                            "seed" to selected?.seed?.toString(),
                            "inputRoot" to selected?.root?.toString(),
                            "unitId" to selected?.content?.unitId,
                            "error" to testScenes.error,
                        ),
                    )
                    loadError = null
                    lastHudState = null
                    if (presentationReady) updateHud()
                },
                onEnterFreeSandbox = { config -> launchFromFreeSandbox(config) },
                onLoadTestScene = { followScriptedCamera -> launchFromTestScenes(followScriptedCamera) },
                onStateMutated = {
                    loadError = null
                    lastHudState = null
                    if (presentationReady) updateHud()
                },
            ).also {
                stage.addActor(it)
                created += { it.close() }
            }
            matchLoadingScreen = MatchLoadingScreen(
                skin = skin,
                themeProvider = uiThemeProvider,
                fontsProvider = { fontSet },
                fallbackFontProvider = { fallbackFont ?: skin.getFont("default") },
                onCancelLoading = { leaveMatch() },
            ).also {
                it.isVisible = false
                stage.addActor(it)
                created += { it.close() }
            }
            settingsScreen = SettingsScreen(
                skin = skin,
                appShell = appShell,
                settingsStore = effectiveSettingsStore,
                themeProvider = uiThemeProvider,
                iconsProvider = { outGameControlIcons },
                fontsProvider = { fontSet },
                fallbackFontProvider = { fallbackFont ?: skin.getFont("default") },
                showExtractOriginalButton = visualState?.supportsOriginalResourceExtraction == true || visualState?.supportsOriginalImageExtraction == true,
                resourcePacksProvider = { buildSettingsResourcePackEntries() },
                contentPacksProvider = { buildSettingsContentPackEntries() },
                resourceStatusProvider = {
                    val err = visualState?.error
                    val msg = err ?: (if (visualState?.busy == true && !visualState.isPreviewBusy) visualState.operationLabel else null)
                    msgOrNull(msg) to (err != null)
                },
                contentStatusProvider = {
                    val err = packState.error ?: packState.compositionError
                    msgOrNull(err) to (err != null)
                },
                onNavigateBack = {
                    if (inGameScreen.inMatchSettingsOpen) {
                        closeInMatchSettings()
                    } else {
                        appShell.handleBackKey(requireMainMenuExitConfirm = false)
                    }
                },
                onLanguageChanged = { lang -> setLanguage(lang, persist = false) },
                onThemeChanged = { themeId -> setBuiltInTheme(themeId, persist = false) },
                onPreviewUiScale = { mult -> setUserScaleMultiplier(mult, persist = false) },
                onCommitUiScale = { mult -> setUserScaleMultiplier(mult, persist = false) },
                onRevertUiScale = { mult -> setUserScaleMultiplier(mult, persist = false) },
                onAudioOrControlsChanged = { updated ->
                    if (touchControls && launch.canEdit) {
                        launch.configure(
                            launch.configuration.copy(
                                options = launch.configuration.options.copy(cameraJoystickEnabled = updated.touchCameraJoystick),
                            ),
                        )
                        if (::cameraJoystickBox.isInitialized) cameraJoystickBox.isChecked = updated.touchCameraJoystick
                    }
                    lastHudState = null
                    if (presentationReady) updateHud()
                },
                onOpenResourceFolder = {
                    val dir = effectiveSettingsStore.file.parent?.resolve("resource-packs")
                        ?: Paths.get("resource-packs").toAbsolutePath().normalize()
                    runCatching { Files.createDirectories(dir) }
                    dir.toString()
                },
                onOpenContentFolder = {
                    val dir = effectiveSettingsStore.file.parent?.resolve("content-packs")
                        ?: activeRoot.toAbsolutePath().normalize()
                    runCatching { Files.createDirectories(dir) }
                    dir.toString()
                },
                onMoveResourcePack = { packId, delta -> moveSettingsResourcePack(packId, delta) },
                onSetResourcePackEnabled = { packId, enabled -> setSettingsResourcePackEnabled(packId, enabled) },
                onGetResourcePackOptionValues = { packId -> effectiveSettingsStore.effective.optionsForPack(packId) },
                onSetResourcePackOption = { packId, optionId, value -> setSettingsResourcePackOption(packId, optionId, value) },
                onResetResourcePackOptions = { packId -> resetSettingsResourcePackOptions(packId) },
                onImportResourcePackPath = { rawPath ->
                    val vs = visualState
                    if (vs != null) {
                        vs.cancelPreviewIfRunning()
                        if (!vs.busy) {
                            runCatching { vs.importImagePack(Path.of(rawPath)) }
                                .onFailure { vs.reportImportError(it.message ?: it.toString()) }
                        }
                    }
                },
                onExtractOriginalResourcePath = { rawPath ->
                    val vs = visualState
                    if (vs != null) {
                        vs.cancelPreviewIfRunning()
                        if (!vs.busy) {
                            runCatching {
                                if (vs.supportsOriginalResourceExtraction) vs.extractOriginalResources(Path.of(rawPath))
                                else vs.extractOriginalImages(Path.of(rawPath))
                            }.onFailure { vs.reportImportError(it.message ?: it.toString()) }
                        }
                    }
                },
                onMoveContentPack = { packId, delta -> moveSettingsContentPack(packId, delta) },
                onSetContentPackEnabled = { packId, enabled -> setSettingsContentPackEnabled(packId, enabled) },
                onImportContentPackPath = { rawPath ->
                    if (!packState.busy) {
                        runCatching {
                            val p = Path.of(rawPath).toAbsolutePath().normalize()
                            pendingAutoEnableContentPackId = "*"
                            packState.edit(p)
                            packState.checkPackage()
                        }.onFailure {
                            pendingAutoEnableContentPackId = null
                            packState.fail(it.message ?: it.toString())
                        }
                    }
                },
            ).also {
                it.isVisible = false
                stage.addActor(it)
                created += { it.close() }
            }
            devTestScenesRelay = object : Actor() {
                override fun draw(batch: Batch, parentAlpha: Float) = Unit
            }.also { relay ->
                relay.isVisible = false
                relay.touchable = Touchable.enabled
                relay.addListener(object : InputListener() {
                    override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean = pointer == 0
                    override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                        if (pointer == 0 && x in 0f..relay.width && y in 0f..relay.height) {
                            testAndSandboxScreen.selectMode(TestSandboxMode.TEST_SCENES)
                            openSettingsPage(StartupPage.DEVELOPMENT)
                        }
                    }
                })
                stage.addActor(relay)
            }
            startupTitle = label("", 130f, 616f, 700f, 52f).apply { setAlignment(Align.center); setFontScale(1.9f) }
            previewHeading = label("", 178f, 449f, 256f, 52f).apply { setAlignment(Align.topLeft) }
            mapPreview = object : Actor() {
                override fun draw(batch: Batch, parentAlpha: Float) = Unit
            }.apply { setBounds(178f, 213f, 256f, 174f); touchable = Touchable.disabled }
            stage.addActor(mapPreview)
            startupStatus = Label("", skin).apply { setAlignment(Align.center); setWrap(true) }
            startupNotice = ScrollPane(startupStatus, ScrollPane.ScrollPaneStyle().apply {
                vScrollKnob = skin.newDrawable("white", Color(.45f, .55f, .48f, 1f)).apply { minWidth = 6f }
            }).apply {
                setBounds(146f, 122f, 668f, 48f)
                setScrollingDisabled(true, false)
                setFadeScrollBars(false)
                setOverscroll(false, false)
            }
            stage.addActor(startupNotice)
            retryContentButton = button("Check again", 178f, 174f, 144f) {
                resetContentQualification()
                refreshContentQualification()
                updateHud()
            }.apply { height = 34f }
            setupButton = button("Skirmish", 346f, 359f, 268f) { showStartupPage(StartupPage.SETUP) }
            menuBackButton = button("Back", 146f, 76f, 136f) {
                appShell.handleBackKey(requireMainMenuExitConfirm = false)
            }
            quitButton = button("Quit", 346f, 187f, 268f) { Gdx.app.exit() }
            startButton = button("Start", 752f, 96f, 176f) { requestLoad() }
            visualPanel = visualState?.let { state ->
                VisualAssetSettingsPanel(
                    state,
                    skin,
                    contentChoice = { testScenes.choice?.content ?: packState.choice() },
                ) {
                    state.syncPackOptions(effectiveSettingsStore.effective.allEffectivePackOptions())
                    if (pendingStartupPackReconcile && !state.busy) {
                        reconcileSavedResourcePacksOnStartup()
                    }
                    if (!state.busy && state.error == null && !state.selection.temporary) {
                        val sessionNonBase = state.selection.packs.enabled.filter { it != UserSettings.BASE_RESOURCE_PACK_ID }
                        val nextSaved = sessionNonBase + UserSettings.BASE_RESOURCE_PACK_ID
                        if (effectiveSettingsStore.effective.enabledResourcePacks != nextSaved) {
                            effectiveSettingsStore.update { it.copy(enabledResourcePacks = nextSaved) }
                        }
                    }
                    evidence.recordVisualAssetMenu(state)
                    syncOutGameMapCatalogDirectories()
                    if (initialUiThemePacks.isEmpty()) {
                        val prepared = state.latestPreparedAssets
                        if (prepared != null) {
                            applyLoadedUiTheme(composeUiThemeForBuiltIn(activeBuiltInThemeId, prepared), prepared.uiThemeAssetResolver)
                        } else {
                            refreshLiveUiThemeFromSession()
                        }
                    }
                    if (::settingsScreen.isInitialized) settingsScreen.refreshPackLists()
                    loadError = null; lastHudState = null; updateHud()
                }.also { it.setBounds(150f, 114f, 660f, 440f); stage.addActor(it) }
            }
            packPanel = ContentPackPanel(packState, skin) {
                if (visualState?.busy == true) visualState.cancel()
                packState.checked?.let { checked ->
                    effectiveSettingsStore.update { cur ->
                        cur.copy(knownContentPackPaths = cur.knownContentPackPaths + (checked.id to checked.root.toString()))
                    }
                    val wantedAuto = pendingAutoEnableContentPackId
                    if ((wantedAuto == "*" || wantedAuto == checked.id) && packState.canEnable && !packState.enabled) {
                        pendingAutoEnableContentPackId = null
                        packState.enable(true)
                        effectiveSettingsStore.update { cur ->
                            val filtered = cur.enabledContentPacks.filter { it != UserSettings.DEFAULT_BASE_CONTENT_PACK_ID && it != checked.id }
                            cur.copy(enabledContentPacks = listOf(checked.id) + filtered + UserSettings.DEFAULT_BASE_CONTENT_PACK_ID)
                        }
                    }
                }
                if (!packState.busy && packState.error != null) {
                    pendingAutoEnableContentPackId = null
                }
                if (::settingsScreen.isInitialized) settingsScreen.refreshPackLists()
                evidence.recordWhenEnabled("content-pack-menu") {
                    mapOf(
                        "busy" to packState.busy,
                        "enabled" to packState.enabled, "canEnable" to packState.canEnable, "canStart" to packState.canStart,
                        "input" to packState.inputPath?.toString(), "checkedId" to packState.checked?.id,
                        "unitId" to packState.selectedUnitId, "availableUnits" to packState.availableUnits.toList(), "error" to packState.error,
                        "enabledIds" to packState.enabledPackages.map { it.id }, "compositionError" to packState.compositionError,
                        "effectiveSources" to packState.composition?.provenance?.mapValues { (_, origin) ->
                            mapOf(
                                "packageId" to origin.packageId, "entryPath" to origin.entryPath.toString(),
                                "replacedPackageIds" to origin.replacedPackageIds,
                            )
                        },
                    )
                }
                loadError = null; lastHudState = null; updateHud()
            }.also { it.setBounds(150f, 114f, 660f, 440f); stage.addActor(it) }
            visualsTab = button("Resource packs", 40f, 568f, 176f) { openSettingsPage(StartupPage.RESOURCES) }
            packTab = button("Content pack", 232f, 568f, 176f) {
                if (testScenes.selected) {
                    testScenes.useCustomContent()
                    rootField.text = customRootText
                }
                openSettingsPage(StartupPage.CONTENT)
            }
            testSceneTab = button(if (alternateStartSeed == null) "Development" else "Starting units", 424f, 568f, 176f) {
                openSettingsPage(StartupPage.DEVELOPMENT)
            }
            skirmishMapTab = button("Maps & Scenes", 424f, 568f, 128f) {
                openMapPicker(
                    currentMapId = skirmishMapState.selected?.path?.fileName?.toString()?.removeSuffix(".tmx")
                        ?: OutGameMapCatalog.defaultEntry().id,
                    filter = MapPickerFilter.SKIRMISH,
                ) { chosen ->
                    val tmx = chosen.tmxPath
                    if (tmx != null) {
                        skirmishMapState.select(tmx, currentOriginalDirectory(), chosen.localizedTitle())
                        if (skirmishMapState.hasSelection && testScenes.selected) {
                            testScenes.useCustomContent()
                            rootField.text = customRootText
                        }
                        evidence.record("skirmish-map-choice", mapOf(
                            "selected" to skirmishMapState.hasSelection,
                            "path" to skirmishMapState.selected?.path?.toString(),
                            "catalogSceneId" to skirmishMapState.selectedCatalog?.entry?.id,
                            "displayName" to skirmishMapState.activeDisplayName,
                            "error" to skirmishMapState.error,
                        ))
                        loadError = null; lastHudState = null; updateHud()
                    }
                }
            }
            val discoveredSandboxSeeds = buildList {
                testScenarioSeed?.let { add("Command Center" to it) }
                alternateStartSeed?.let { add("Modular Spider" to it) }
                cameraStartSeed?.let { add("Camera Demo" to it) }
            }
            skirmishMapPanel = SkirmishMapPanel(
                skirmishMapState,
                skin,
                originalDirectoryProvider = { currentOriginalDirectory() },
                themeProvider = uiThemeProvider,
                sandboxPresetSeeds = discoveredSandboxSeeds,
                onSelectSandboxSeed = { seed ->
                    testScenes.choose(seed)
                    if (testScenes.selected) {
                        if (!rootField.isDisabled) customRootText = rootField.text
                        testScenes.choice?.let { rootField.text = it.root.toString() }
                    }
                },
                onClearSandboxSeed = {
                    if (testScenes.selected) {
                        testScenes.useCustomContent()
                        rootField.text = customRootText
                    }
                },
            ) {
                if (skirmishMapState.hasSelection && testScenes.selected) {
                    testScenes.useCustomContent()
                    rootField.text = customRootText
                }
                evidence.record("skirmish-map-choice", mapOf(
                    "selected" to skirmishMapState.hasSelection,
                    "path" to skirmishMapState.selected?.path?.toString(),
                    "catalogSceneId" to skirmishMapState.selectedCatalog?.entry?.id,
                    "displayName" to skirmishMapState.activeDisplayName,
                    "error" to skirmishMapState.error,
                ))
                loadError = null; lastHudState = null; updateHud()
            }.also {
                it.setBounds(150f, 114f, 660f, 440f)
                stage.addActor(it)
                initialSkirmishMap?.let { preselected ->
                    if (skirmishMapState.select(preselected, currentOriginalDirectory())) {
                        lobbyExplicitMapChosen = true
                        skirmishMapState.selected?.let { sel ->
                            val entry = OutGameMapCatalog.findByIdOrPath(sel.path.toString())
                                ?: OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                            skirmishLobbyState.selectMapEntry(entry)
                            if (::skirmishLobbyScreen.isInitialized) skirmishLobbyScreen.syncControlsFromState()
                        }
                        it.refresh()
                    }
                }
                if (!skirmishMapState.hasSelection && initialCatalogSceneId != null) {
                    if (skirmishMapState.selectCatalog(initialCatalogSceneId)) {
                        it.refresh()
                    }
                }
            }
            testScenePanel = TestScenarioPanel(testScenes, testScenarioSeed, alternateStartSeed, cameraStartSeed, skin) {
                if (visualState?.busy == true) visualState.cancel()
                if (testScenes.selected) {
                    lobbyExplicitMapChosen = false
                    skirmishMapState.clear()
                    if (!rootField.isDisabled) customRootText = rootField.text
                    testScenes.choice?.let { rootField.text = it.root.toString() }
                } else rootField.text = customRootText
                val selected = testScenes.choice
                evidence.record("test-scenario-choice", mapOf(
                    "selected" to testScenes.selected, "id" to selected?.id,
                    "seed" to selected?.seed?.toString(), "inputRoot" to selected?.root?.toString(),
                    "unitId" to selected?.content?.unitId, "error" to testScenes.error,
                ))
                loadError = null; lastHudState = null; updateHud()
            }.also { it.setBounds(150f, 114f, 660f, 440f); stage.addActor(it) }

            commandIcons = runCatching { HudCommandIconAtlas.load(activeUiTheme, activeThemeAssetResolver) }.onFailure { err ->
                Gdx.app?.error("ui-p001-icons", "Failed to load HudCommandIconAtlas", err)
            }.getOrNull()
            created += { commandIcons?.close(); commandIcons = null }

            inGameScreen.createActors(
                skin = skin,
                stage = stage,
                viewport = viewport,
                battlefieldWidthProvider = { battlefieldWidth },
                battlefieldHeightProvider = { battlefieldHeight },
                isHostPaused = { paused },
                isHostLoading = { loading },
                activeGenerationProvider = { generation },
            )
            val preStageProcessor = inGameScreen.createPreStageInputProcessor(
                viewport = viewport,
                battlefieldWidthProvider = { battlefieldWidth },
                battlefieldHeightProvider = { battlefieldHeight },
                isHostPaused = { paused },
                isHostLoading = { loading },
                activeGenerationProvider = { generation },
                onOutGameEscapeOrBack = {
                    if (::stage.isInitialized && UnifiedDropdown.closeAllOpenDropdowns(stage)) {
                        lastHudState = null
                        if (presentationReady) updateHud()
                        true
                    } else {
                        val action = appShell.handleBackKey(requireMainMenuExitConfirm = touchControls)
                        if (presentationReady) {
                            lastHudState = null
                            updateHud()
                        }
                        action != BackKeyAction.NONE
                    }
                },
                onOutGameKeyDown = { keycode ->
                    if (::mainMenuScreen.isInitialized && mainMenuScreen.isVisible && mainMenuScreen.handleKeyDown(keycode)) {
                        lastHudState = null
                        updateHud()
                        true
                    } else {
                        false
                    }
                },
            )
            Gdx.input.inputProcessor = InputMultiplexer(
                preStageProcessor,
                stage,
                object : InputAdapter() {
                    override fun keyDown(keycode: Int): Boolean {
                        if (!touchControls || keycode != Input.Keys.BACK) return false
                        if (inGameScreen.hasSession) {
                            leaveMatch()
                            return true
                        }
                        if (::stage.isInitialized && UnifiedDropdown.closeAllOpenDropdowns(stage)) {
                            return true
                        }
                        return appShell.handleBackKey(requireMainMenuExitConfirm = true) != BackKeyAction.NONE
                    }
                },
                inGameScreen.mapInput,
            )
            if (touchControls) Gdx.input.setCatchKey(Input.Keys.BACK, true)
            if (userSettingsStore != null && !initialContent && !selectDefaultTestScenario) {
                syncPrimaryContentPackFromSettingsStack()
                reconcileSavedResourcePacksOnStartup()
            }
            resize(Gdx.graphics.width, Gdx.graphics.height)
            presentationReady = true
        } catch (failure: Exception) {
            Gdx.input.inputProcessor = null
            created.asReversed().forEach { cleanup ->
                try { cleanup() } catch (error: Exception) { failure.addSuppressed(error) }
            }
            throw failure
        }
    }

    private fun currentOriginalDirectory(): Path? {
        val explicit = visualState?.selection?.originalDirectory ?: visualSettings?.initialSelection?.originalDirectory
        if (explicit != null && Files.isDirectory(explicit)) {
            return explicit
        }
        if (Gdx.app != null && userSettingsStore != null) {
            discoveredSteamOriginalDir?.let { return it }
        }
        return explicit
    }

    private fun currentUserMapsDirectory(): Path? =
        userSettingsStore?.file?.parent?.resolve("maps")

    private fun syncOutGameMapCatalogDirectories() {
        val origDir = currentOriginalDirectory()
        visualState?.ensureOriginalDirectoryIfMissing(origDir)
        OutGameMapCatalog.configureDirectories(origDir, currentUserMapsDirectory())
        if (!lobbyExplicitMapChosen && skirmishMapState.selected == null && skirmishMapState.selectedCatalog == null) {
            val catalogEntries = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH)
            val realDefault = catalogEntries.firstOrNull() ?: return
            if (catalogEntries.none { it.id == skirmishLobbyState.selectedMap.id }) {
                skirmishLobbyState.selectMapEntry(realDefault)
                if (::skirmishLobbyScreen.isInitialized) skirmishLobbyScreen.syncControlsFromState()
            }
            if (catalogEntries.none { it.id == freeSandboxLobbyState.selectedMap.id }) {
                freeSandboxLobbyState.selectMapEntry(realDefault)
                if (::testAndSandboxScreen.isInitialized) testAndSandboxScreen.syncControlsFromState()
            }
        }
    }

    private fun composeUiThemeForBuiltIn(
        themeId: BuiltInUiThemeId,
        visuals: PreparedVisualAssets? = inGameScreen.activeVisuals ?: visualState?.latestPreparedAssets,
    ): UiTheme {
        val base = UiTheme.builtIn(themeId)
        if (initialUiThemePacks.isNotEmpty()) {
            return UiThemeComposer.composeFromPackDirectories(initialUiThemePacks, base = base)
        }
        val liveOptions = effectiveSettingsStore.effective.allEffectivePackOptions()
        if (visuals != null && visuals.selection.packOptions == liveOptions) {
            return visuals.composeUiTheme(base)
        }
        val vs = visualState
        if (vs != null) {
            val (livePatches, _) = vs.resolveLiveUiThemePatches(liveOptions)
            val allEnabledChecked = vs.selection.packs.enabled
                .filter { it != VisualAssetSource.ORIGINAL.resourcePackId }
                .all { id -> vs.rows.any { r -> r.id == id && r.metadata != null } }
            if (livePatches.isNotEmpty() || visuals == null || allEnabledChecked) {
                return if (livePatches.isNotEmpty()) UiThemeComposer.compose(overridesHighToLow = livePatches, base = base) else base
            }
        }
        if (visuals != null) {
            return visuals.composeUiTheme(base)
        }
        return base
    }

    private fun refreshLiveUiThemeFromSession() {
        if (initialUiThemePacks.isNotEmpty()) return
        val vs = visualState
        if (vs != null) {
            val (patches, resolver) = vs.resolveLiveUiThemePatches(effectiveSettingsStore.effective.allEffectivePackOptions())
            val nextTheme = if (patches.isNotEmpty()) {
                UiThemeComposer.compose(overridesHighToLow = patches, base = UiTheme.builtIn(activeBuiltInThemeId))
            } else {
                UiTheme.builtIn(activeBuiltInThemeId)
            }
            applyLoadedUiTheme(nextTheme, resolver)
        } else {
            applyLoadedUiTheme(UiTheme.builtIn(activeBuiltInThemeId), activeThemeAssetResolver)
        }
    }

    fun setBuiltInTheme(themeId: BuiltInUiThemeId, persist: Boolean = true) {
        activeBuiltInThemeId = themeId
        if (persist) {
            userSettingsStore?.update {
                it.withPackOption(UserSettings.BASE_RESOURCE_PACK_ID, UserSettings.BASE_THEME_OPTION_ID, themeId.code)
            }
        }
        val liveOptions = effectiveSettingsStore.effective.allEffectivePackOptions()
        visualState?.syncPackOptions(liveOptions)
        if (::settingsScreen.isInitialized) {
            settingsScreen.refreshPackLists()
            if (settingsScreen.packOptionsModal.isOpen) {
                settingsScreen.packOptionsModal.syncSelectionsFromStore()
            }
        }
        val currentVisuals = inGameScreen.activeVisuals ?: visualState?.latestPreparedAssets
        val resolver = when {
            initialUiThemePacks.isNotEmpty() -> UiThemeAssetResolver(initialUiThemePacks)
            currentVisuals != null && currentVisuals.selection.packOptions == liveOptions -> currentVisuals.uiThemeAssetResolver
            visualState != null -> visualState.resolveLiveUiThemePatches(liveOptions).second
            else -> currentVisuals?.uiThemeAssetResolver ?: activeThemeAssetResolver
        }
        applyLoadedUiTheme(composeUiThemeForBuiltIn(themeId), resolver)
        lastHudState = null
        if (presentationReady) updateHud()
    }

    fun setLanguage(language: UiLanguage, persist: Boolean = true) {
        UiStrings.currentLanguage = language
        if (persist) {
            userSettingsStore?.update { it.copy(language = language) }
        }
        lastHudState = null
        if (presentationReady) updateHud()
    }

    fun setUserScaleMultiplier(multiplier: Float, persist: Boolean = true) {
        val clamped = multiplier.coerceIn(UserSettings.MIN_UI_SCALE_MULTIPLIER, UserSettings.MAX_UI_SCALE_MULTIPLIER)
        userScaleMultiplier = clamped
        if (persist) {
            userSettingsStore?.update { it.copy(uiScaleMultiplier = clamped) }
        }
        if (presentationReady && Gdx.graphics != null) {
            resize(Gdx.graphics.width, Gdx.graphics.height)
        }
    }

    private fun applyLoadedUiTheme(nextTheme: UiTheme, nextResolver: UiThemeAssetResolver) {
        val prevTheme = activeUiTheme
        val iconsChanged = prevTheme.assets.commandIconsJson != nextTheme.assets.commandIconsJson ||
            prevTheme.assets.commandIconsPng != nextTheme.assets.commandIconsPng ||
            activeThemeAssetResolver != nextResolver
        val fontsChanged = prevTheme.assets.fontRegular != nextTheme.assets.fontRegular ||
            prevTheme.assets.fontBold != nextTheme.assets.fontBold ||
            prevTheme.assets.fontMono != nextTheme.assets.fontMono ||
            activeThemeAssetResolver != nextResolver
        activeUiTheme = nextTheme
        activeThemeAssetResolver = nextResolver
        if (iconsChanged && presentationReady) {
            val loadedAtlas = runCatching { HudCommandIconAtlas.load(nextTheme, nextResolver) }.onFailure { err ->
                Gdx.app?.error("ui-theme-icons", "Failed to reload HudCommandIconAtlas for theme ${nextTheme.id}, falling back to default", err)
            }.getOrNull() ?: runCatching {
                HudCommandIconAtlas.load(UiTheme.DEFAULT, UiThemeAssetResolver())
            }.getOrNull()
            if (loadedAtlas != null) {
                val oldAtlas = commandIcons
                commandIcons = loadedAtlas
                oldAtlas?.close()
            }
        }
        if (fontsChanged && presentationReady) {
            rebuildFontsForScale(uiMetrics.scale)
        }
    }

    private fun createSafeFontSet(scale: Float, preloadExtras: Iterable<String> = emptyList()): UiFontSet? =
        runCatching {
            UiFontSet.create(scale, activeUiTheme, activeThemeAssetResolver, UiStrings.preloadCharacters(preloadExtras))
        }.onFailure { err ->
            Gdx.app?.error("ui-p001-fonts", "Failed to create FreeType UiFontSet, falling back to default BitmapFont", err)
        }.getOrNull()

    private fun collectFontPreloadStrings(): List<String> = buildList {
        val activeSession = inGameScreen.session
        activeSession?.renderResources?.units?.keys?.forEach(::add)
        activeSession?.actionMenu?.let { menu ->
            menu.selectedTitle?.let(::add)
            menu.battleActions().forEach { add(it.title); add(it.hint) }
        }
        skirmishMapState.activeDisplayName?.let(::add)
    }

    private fun rebuildFontsForScale(targetScale: Float) {
        val next = createSafeFontSet(targetScale, collectFontPreloadStrings()) ?: return
        val oldSet = fontSet
        val oldFallback = fallbackFont
        val retiredFonts = LinkedHashSet<BitmapFont>().apply {
            oldSet?.allFonts?.let(::addAll)
            oldFallback?.let(::add)
        }
        fontSet = next
        fallbackFont = null
        if (::skin.isInitialized) {
            refreshActorFonts(stage.root, next.body, retiredFonts)
            applyFontSetToSkin(skin, next, retiredFonts)
        }
        oldSet?.close()
        oldFallback?.dispose()
    }

    private fun applyFontSetToSkin(targetSkin: Skin, fonts: UiFontSet, retired: Set<BitmapFont>) {
        val body = fonts.body
        targetSkin.add("default-font", body, BitmapFont::class.java)
        targetSkin.getAll(Label.LabelStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = body
        }
        targetSkin.getAll(TextButton.TextButtonStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = body
        }
        targetSkin.getAll(TextField.TextFieldStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = body
            if (style.messageFont in retired) style.messageFont = body
        }
        targetSkin.getAll(com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = body
        }
        targetSkin.getAll(SelectBox.SelectBoxStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = body
            if (style.listStyle?.font in retired) style.listStyle.font = body
        }
        targetSkin.getAll(CheckBox.CheckBoxStyle::class.java)?.values()?.forEach { style ->
            if (style.font in retired) style.font = body
        }
    }

    private fun refreshActorFonts(actor: Actor, bodyFont: BitmapFont, retired: Set<BitmapFont>) {
        when (actor) {
            is Label -> if (actor.style.font in retired) {
                actor.style = Label.LabelStyle(actor.style).apply { font = bodyFont }
            }
            is CheckBox -> if (actor.style.font in retired) {
                actor.style = CheckBox.CheckBoxStyle(actor.style).apply { font = bodyFont }
            }
            is TextButton -> if (actor.style.font in retired) {
                actor.style = TextButton.TextButtonStyle(actor.style).apply { font = bodyFont }
            }
            is TextField -> if (actor.style.font in retired || actor.style.messageFont in retired) {
                actor.style = TextField.TextFieldStyle(actor.style).apply {
                    if (font in retired) font = bodyFont
                    if (messageFont in retired) messageFont = bodyFont
                }
            }
            is com.badlogic.gdx.scenes.scene2d.ui.List<*> -> if (actor.style.font in retired) {
                actor.style = com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle(actor.style).apply { font = bodyFont }
            }
            is SelectBox<*> -> {
                val styleNeeds = actor.style.font in retired || actor.style.listStyle?.font in retired
                val listNeeds = actor.list.style.font in retired
                if (styleNeeds || listNeeds) {
                    val copy = SelectBox.SelectBoxStyle(actor.style).apply {
                        if (font in retired) font = bodyFont
                        if (listStyle != null && listStyle.font in retired) {
                            listStyle = com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle(listStyle).apply { font = bodyFont }
                        }
                    }
                    actor.style = copy
                    if (actor.list.style.font in retired) {
                        actor.list.style = com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle(actor.list.style).apply { font = bodyFont }
                    }
                }
            }
        }
        if (actor is Group) {
            val children = actor.children
            for (i in 0 until children.size) {
                refreshActorFonts(children[i], bodyFont, retired)
            }
        }
    }

    private fun makeSkin(font: BitmapFont): Skin {
        val result = Skin()
        val pixmap = Pixmap(1, 1, Pixmap.Format.RGBA8888)
        pixmap.setColor(Color.WHITE); pixmap.fill()
        val texture = try { Texture(pixmap) } finally { pixmap.dispose() }
        result.add("white", texture)
        result.add("default-font", font, BitmapFont::class.java)
        val text = Color(0.9f, 0.92f, 0.9f, 1f)
        result.add("default", Label.LabelStyle(font, text))
        result.add("default", TextButton.TextButtonStyle().apply {
            this.font = font; fontColor = text
            up = result.newDrawable("white", Color(0.23f, 0.28f, 0.26f, 1f))
            over = result.newDrawable("white", Color(0.31f, 0.38f, 0.34f, 1f))
            down = result.newDrawable("white", Color(0.37f, 0.48f, 0.4f, 1f))
            disabled = result.newDrawable("white", Color(0.16f, 0.19f, 0.18f, 1f))
            disabledFontColor = Color(0.45f, 0.5f, 0.47f, 1f)
            pressedOffsetY = -1f
        })
        result.add("default", TextField.TextFieldStyle().apply {
            this.font = font; fontColor = text
            background = result.newDrawable("white", Color(0.12f, 0.15f, 0.14f, 1f)).apply {
                leftWidth = 8f; rightWidth = 8f
            }
            cursor = result.newDrawable("white", text).apply { minWidth = 1f }
            selection = result.newDrawable("white", Color(0.3f, 0.5f, 0.38f, 1f))
        })
        val field = result.newDrawable("white", Color(0.12f, 0.15f, 0.14f, 1f)).apply {
            leftWidth = 8f; rightWidth = 8f; topHeight = 8f; bottomHeight = 8f
        }
        val listStyle = com.badlogic.gdx.scenes.scene2d.ui.List.ListStyle(font, text, text,
            result.newDrawable("white", Color(0.3f, 0.5f, 0.38f, 1f)))
        result.add("default", SelectBox.SelectBoxStyle(font, text, field,
            ScrollPane.ScrollPaneStyle().apply { background = field }, listStyle).apply {
            backgroundDisabled = result.newDrawable("white", Color(0.16f, 0.19f, 0.18f, 1f))
            disabledFontColor = Color(0.45f, 0.5f, 0.47f, 1f)
        })
        result.add("default", CheckBox.CheckBoxStyle(
            result.newDrawable("white", Color(0.3f, 0.34f, 0.32f, 1f)).apply { minWidth = 18f; minHeight = 18f },
            result.newDrawable("white", Color(0.45f, 0.91f, 0.65f, 1f)).apply { minWidth = 18f; minHeight = 18f },
            font, text).apply { disabledFontColor = Color(0.45f, 0.5f, 0.47f, 1f) })
        return result
    }

    private fun button(text: String, x: Float, y: Float, width: Float, clicked: () -> Unit): TextButton =
        TextButton(text, skin).also { button ->
            button.setBounds(x, y, width, 40f)
            button.addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor) { clicked() }
            })
            stage.addActor(button)
        }

    private fun msgOrNull(raw: String?): String? = raw?.takeIf { it.isNotBlank() }

    private fun effectiveAudioVolumeMultiplier(): Float {
        val eff = effectiveSettingsStore.effective
        return if (eff.muted) 0f else (eff.masterVolume * eff.sfxVolume).coerceIn(0f, 1f)
    }

    private fun openInMatchSettings() {
        if (!inGameScreen.hasSession) return
        inGameScreen.closeConsoleAndCancelInputForModal(generation)
        cancelStageFocusAndDropdowns()
        inGameScreen.inMatchSettingsOpen = true
        if (::settingsScreen.isInitialized) {
            settingsScreen.inMatchMode = true
            settingsScreen.syncControlsFromStore()
        }
        lastHudState = null
        if (presentationReady) updateHud()
    }

    private fun closeInMatchSettings() {
        if (!inGameScreen.inMatchSettingsOpen) return
        if (::settingsScreen.isInitialized) {
            settingsScreen.dismissAllModals()
            settingsScreen.inMatchMode = false
        }
        inGameScreen.inMatchSettingsOpen = false
        lastHudState = null
        if (presentationReady) updateHud()
    }

    private fun buildSettingsResourcePackEntries(): List<DualColumnPackEntry> {
        val lang = UiStrings.currentLanguage
        val eff = effectiveSettingsStore.effective
        val sessionRowsById = visualState?.rows.orEmpty().associateBy { it.id }
        val nonBaseSavedEnabled = eff.enabledResourcePacks.filter {
            it != UserSettings.BASE_RESOURCE_PACK_ID && !it.startsWith("ui-theme:")
        }
        val sessionEnabled = visualState?.selection?.packs?.enabled.orEmpty().filter {
            it != UserSettings.BASE_RESOURCE_PACK_ID && !it.startsWith("ui-theme:")
        }
        val mergedUserEnabled = (nonBaseSavedEnabled + sessionEnabled).distinct()

        fun formatOptionsSummary(packId: String, options: List<ResourcePackOption>): String? {
            if (options.isEmpty()) return null
            val activeMap = eff.optionsForPack(packId)
            return options.joinToString(" · ") { opt ->
                "${opt.localizedLabel(lang)}：${opt.localizedValueLabel(activeMap[opt.id], lang)}"
            }
        }

        val result = ArrayList<DualColumnPackEntry>()
        for (id in mergedUserEnabled) {
            val row = sessionRowsById[id]
            val meta = row?.metadata
            val packOpts = meta?.options.orEmpty()
            val title = if (meta != null) {
                LocalizedMetadata.resourcePackName(meta, lang)
            } else if (id == VisualAssetSource.ORIGINAL.resourcePackId) {
                if (lang == UiLanguage.ZH) "本地原版表现资源包" else "Local Original Visual & Sound Pack"
            } else {
                id
            }
            val baseSub = if (meta != null) LocalizedMetadata.resourcePackDescription(meta, lang) else id
            val optSummary = formatOptionsSummary(id, packOpts)
            val sub = if (optSummary != null) "$baseSub · $optSummary" else baseSub
            result += DualColumnPackEntry(
                id = id, title = title, subtitle = sub, enabled = true, lockedBottom = false,
                canReorder = true, canDisable = true, canEnable = row?.canEnable ?: true,
                badgeStyle = if (id == VisualAssetSource.ORIGINAL.resourcePackId) PackIconBadgeStyle.ORIGINAL_RESOURCE else PackIconBadgeStyle.CUSTOM_RESOURCE,
                customIconPath = row?.icon?.path, errorText = row?.error, options = packOpts,
            )
        }

        val baseRow = sessionRowsById[UserSettings.BASE_RESOURCE_PACK_ID]
        val baseMeta = baseRow?.metadata ?: BuiltInResourcePacks.forSource(VisualAssetSource.PLACEHOLDER)
        val baseOptSummary = formatOptionsSummary(UserSettings.BASE_RESOURCE_PACK_ID, baseMeta.options)
        val baseDesc = LocalizedMetadata.resourcePackDescription(baseMeta, lang)
        result += DualColumnPackEntry(
            id = UserSettings.BASE_RESOURCE_PACK_ID,
            title = LocalizedMetadata.resourcePackName(baseMeta, lang),
            subtitle = if (baseOptSummary != null) "$baseDesc · $baseOptSummary" else baseDesc,
            enabled = true, lockedBottom = true, canReorder = false, canDisable = false, canEnable = false,
            badgeStyle = PackIconBadgeStyle.BASE_RESOURCE, options = baseMeta.options,
        )

        val hasValidOriginalDir = currentOriginalDirectory()?.let { Files.isDirectory(it) } == true
        for (row in sessionRowsById.values) {
            if (row.id != UserSettings.BASE_RESOURCE_PACK_ID && row.id !in mergedUserEnabled) {
                val meta = row.metadata
                val isOrigRow = row.id == VisualAssetSource.ORIGINAL.resourcePackId
                val title = if (meta != null) {
                    LocalizedMetadata.resourcePackName(meta, lang)
                } else if (isOrigRow) {
                    if (lang == UiLanguage.ZH) "本地原版表现资源包" else "Local Original Visual & Sound Pack"
                } else {
                    row.id
                }
                val sub = if (isOrigRow && !hasValidOriginalDir) {
                    if (lang == UiLanguage.ZH) "未检测到本地原版安装目录" else "Local original game directory not detected"
                } else if (meta != null) {
                    LocalizedMetadata.resourcePackDescription(meta, lang)
                } else if (isOrigRow) {
                    if (lang == UiLanguage.ZH) "原版贴图与音效提取包" else "Extracted original sprites & sounds"
                } else {
                    row.id
                }
                result += DualColumnPackEntry(
                    id = row.id, title = title, subtitle = sub, enabled = false, lockedBottom = false,
                    canEnable = row.canEnable && (!isOrigRow || hasValidOriginalDir),
                    badgeStyle = if (isOrigRow) PackIconBadgeStyle.ORIGINAL_RESOURCE else PackIconBadgeStyle.CUSTOM_RESOURCE,
                    customIconPath = row.icon?.path, errorText = row.error, options = meta?.options.orEmpty(),
                )
            }
        }
        return result
    }

    private fun setSettingsResourcePackOption(packId: String, optionId: String, value: String) {
        val inMatchSettingsOpen = inGameScreen.inMatchSettingsOpen
        if (packId == UserSettings.BASE_RESOURCE_PACK_ID && optionId == UserSettings.BASE_THEME_OPTION_ID) {
            effectiveSettingsStore.update { it.withPackOption(packId, optionId, value) }
            setBuiltInTheme(BuiltInUiThemeId.fromCodeOrDefault(value), persist = false)
            return
        }
        val rowMeta = visualState?.rows?.firstOrNull { it.id == packId }?.metadata
        val optionMeta = rowMeta?.options?.firstOrNull { it.id == optionId }
        if (inMatchSettingsOpen && optionMeta?.affectsMediaAssets == true) return
        val vs = visualState
        if (vs != null && !inMatchSettingsOpen && packId in vs.selection.packs.enabled) {
            vs.cancelPreviewIfRunning()
            if (vs.busy && optionMeta?.affectsMediaAssets == true) return
        }
        val updated = effectiveSettingsStore.update { it.withPackOption(packId, optionId, value) }
        if (vs != null) {
            if (!vs.busy && !inMatchSettingsOpen && packId in vs.selection.packs.enabled) {
                runCatching {
                    vs.setPackOption(packId, optionId, value)
                    vs.apply(testScenes.choice?.content ?: packState.choice())
                }
            } else {
                vs.syncPackOptions(updated.allEffectivePackOptions())
            }
        }
        refreshLiveUiThemeFromSession()
        lastHudState = null
        if (presentationReady) updateHud()
    }

    fun applyResourcePackOptionForTest(
        packId: String,
        optionId: String,
        value: String,
        inMatch: Boolean = false,
        matchVisuals: PreparedVisualAssets? = null,
    ) {
        if (matchVisuals != null) {
            inGameScreen.activeVisuals = matchVisuals
        }
        inGameScreen.inMatchSettingsOpen = inMatch
        setSettingsResourcePackOption(packId, optionId, value)
    }

    fun moveResourcePackForTest(packId: String, delta: Int) {
        moveSettingsResourcePack(packId, delta)
    }

    fun reconcileSavedResourcePacksForTest() {
        reconcileSavedResourcePacksOnStartup()
    }

    val currentVisualSelectionForTest: VisualAssetSelection?
        get() = visualState?.selection

    val currentVisualRowsForTest: List<ResourcePackMenuRow>
        get() = visualState?.rows.orEmpty()

    fun pollVisualStateForTest(): Boolean {
        val vs = visualState ?: return false
        val changed = vs.poll()
        if (changed) {
            vs.syncPackOptions(effectiveSettingsStore.effective.allEffectivePackOptions())
            if (pendingStartupPackReconcile && !vs.busy) {
                reconcileSavedResourcePacksOnStartup()
            }
            if (!vs.busy && vs.error == null && !vs.selection.temporary) {
                val sessionNonBase = vs.selection.packs.enabled.filter { it != UserSettings.BASE_RESOURCE_PACK_ID }
                val nextSaved = sessionNonBase + UserSettings.BASE_RESOURCE_PACK_ID
                if (effectiveSettingsStore.effective.enabledResourcePacks != nextSaved) {
                    effectiveSettingsStore.update { it.copy(enabledResourcePacks = nextSaved) }
                }
            }
        }
        return changed
    }

    private fun resetSettingsResourcePackOptions(packId: String) {
        val inMatchSettingsOpen = inGameScreen.inMatchSettingsOpen
        if (packId == UserSettings.BASE_RESOURCE_PACK_ID) {
            effectiveSettingsStore.update { it.resetPackOptions(packId) }
            setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
            return
        }
        val rowMeta = visualState?.rows?.firstOrNull { it.id == packId }?.metadata
        val vs = visualState
        if (vs != null && !inMatchSettingsOpen && packId in vs.selection.packs.enabled) {
            vs.cancelPreviewIfRunning()
            if (vs.busy && rowMeta?.options?.any { it.affectsMediaAssets } == true) return
        }
        val updated = if (inMatchSettingsOpen && rowMeta != null) {
            effectiveSettingsStore.update { cur ->
                var acc = cur
                for (opt in rowMeta.options) {
                    if (!opt.affectsMediaAssets) acc = acc.withPackOption(packId, opt.id, opt.defaultValue)
                }
                acc
            }
        } else {
            effectiveSettingsStore.update { it.resetPackOptions(packId) }
        }
        if (vs != null) {
            vs.syncPackOptions(updated.allEffectivePackOptions())
            if (!vs.busy && !inMatchSettingsOpen && packId in vs.selection.packs.enabled) {
                runCatching { vs.apply(testScenes.choice?.content ?: packState.choice()) }
            }
        }
        refreshLiveUiThemeFromSession()
        lastHudState = null
        if (presentationReady) updateHud()
    }

    private fun moveSettingsResourcePack(packId: String, delta: Int) {
        if (inGameScreen.inMatchSettingsOpen || packId == UserSettings.BASE_RESOURCE_PACK_ID) return
        val vs = visualState
        if (!packId.startsWith("ui-theme:") && vs != null) {
            vs.cancelPreviewIfRunning()
            if (vs.busy || packId !in vs.selection.packs.enabled) return
            val moved = runCatching {
                vs.movePack(packId, delta)
                vs.apply(testScenes.choice?.content ?: packState.choice())
                true
            }.getOrDefault(false)
            if (!moved) return
        }
        effectiveSettingsStore.update { cur ->
            val list = cur.enabledResourcePacks.filter { it != UserSettings.BASE_RESOURCE_PACK_ID }.toMutableList()
            val idx = list.indexOf(packId)
            val target = idx + delta
            if (idx >= 0 && target in list.indices) {
                Collections.swap(list, idx, target)
            }
            cur.copy(enabledResourcePacks = list + UserSettings.BASE_RESOURCE_PACK_ID)
        }
        lastHudState = null
        if (presentationReady) updateHud()
    }

    private fun reconcileSavedResourcePacksOnStartup() {
        val vs = visualState ?: return
        if (vs.selection.temporary) {
            pendingStartupPackReconcile = false
            return
        }
        val origDir = currentOriginalDirectory()
        vs.ensureOriginalDirectoryIfMissing(origDir)
        val origPackId = VisualAssetSource.ORIGINAL.resourcePackId
        val savedWantsOriginal = origPackId in effectiveSettingsStore.effective.enabledResourcePacks
        val sessionHasOriginal = origPackId in vs.selection.packs.enabled
        if (!savedWantsOriginal || sessionHasOriginal) {
            pendingStartupPackReconcile = false
            return
        }
        if (origDir != null && Files.isDirectory(origDir)) {
            vs.cancelPreviewIfRunning()
            if (vs.busy) {
                pendingStartupPackReconcile = true
                return
            }
            pendingStartupPackReconcile = false
            runCatching {
                vs.ensureOriginalDirectoryIfMissing(origDir)
                vs.setEnabled(origPackId, true)
                vs.apply(testScenes.choice?.content ?: packState.choice())
            }.onFailure {
                effectiveSettingsStore.update { cur ->
                    cur.copy(enabledResourcePacks = cur.enabledResourcePacks.filter { it != origPackId })
                }
            }
        } else {
            pendingStartupPackReconcile = false
            effectiveSettingsStore.update { cur ->
                cur.copy(enabledResourcePacks = cur.enabledResourcePacks.filter { it != origPackId })
            }
        }
    }

    private fun setSettingsResourcePackEnabled(packId: String, enabled: Boolean) {
        if (inGameScreen.inMatchSettingsOpen || packId == UserSettings.BASE_RESOURCE_PACK_ID) return
        if (packId.startsWith("ui-theme:")) {
            if (enabled) {
                val nextTheme = BuiltInUiThemeId.fromCodeOrDefault(packId.removePrefix("ui-theme:"), BuiltInUiThemeId.DARK)
                setBuiltInTheme(nextTheme, persist = true)
            } else if (activeBuiltInThemeId != BuiltInUiThemeId.DARK) {
                setBuiltInTheme(BuiltInUiThemeId.DARK, persist = true)
            }
            return
        }
        val vs = visualState
        if (vs != null) {
            vs.cancelPreviewIfRunning()
            if (vs.busy) return
            vs.ensureOriginalDirectoryIfMissing(currentOriginalDirectory())
            val row = vs.rows.firstOrNull { it.id == packId }
            if (row != null && (!enabled || row.canEnable)) {
                val ok = runCatching {
                    vs.setEnabled(packId, enabled)
                    vs.apply(testScenes.choice?.content ?: packState.choice())
                    true
                }.getOrDefault(false)
                if (!ok && enabled) return
            } else if (enabled) {
                return
            }
        }
        effectiveSettingsStore.update { cur ->
            val filtered = cur.enabledResourcePacks.filter { it != UserSettings.BASE_RESOURCE_PACK_ID && it != packId }
            val next = if (enabled) listOf(packId) + filtered else filtered
            cur.copy(enabledResourcePacks = next + UserSettings.BASE_RESOURCE_PACK_ID)
        }
        lastHudState = null
        if (presentationReady) updateHud()
    }

    private fun resolveSixAPackRoot(): Path? = listOf(
        Paths.get("SimulationTest/public/inputs/phase-six-a-sandbox/json/package"),
        Paths.get("test-scenarios/inputs/phase-six-a-sandbox/json/package"),
        Paths.get("../SimulationTest/public/inputs/phase-six-a-sandbox/json/package"),
    ).firstOrNull { Files.isRegularFile(it.resolve("pack.json")) }?.toAbsolutePath()?.normalize()

    private fun buildSettingsContentPackEntries(): List<DualColumnPackEntry> {
        val lang = UiStrings.currentLanguage
        val eff = effectiveSettingsStore.effective
        val baseId = DefaultBaseContentPack.ID
        val sixAId = "phase-six-a.json"
        val sixARoot = resolveSixAPackRoot()
        val checkedById = packState.packages.associateBy { it.id }
        val allKnownNonBase = LinkedHashSet<String>().apply {
            eff.enabledContentPacks.filter { it != baseId }.forEach(::add)
            checkedById.keys.filter { it != baseId }.forEach(::add)
            eff.knownContentPackPaths.keys.filter { it != baseId }.forEach(::add)
            if (sixARoot != null) add(sixAId)
        }
        val enabledSet = eff.enabledContentPacks.filter { it != baseId }.toSet()
        val result = ArrayList<DualColumnPackEntry>()
        for (id in eff.enabledContentPacks) {
            if (id == baseId) continue
            val pkg = checkedById[id]
            val root = pkg?.root ?: eff.knownContentPackPaths[id]?.let(Path::of) ?: (if (id == sixAId) sixARoot else null)
            result += DualColumnPackEntry(
                id = id,
                title = LocalizedMetadata.contentPackName(id, pkg?.name ?: id, root, lang),
                subtitle = LocalizedMetadata.contentPackDescription(id, id, root, lang),
                enabled = true, lockedBottom = false, canEnable = true, badgeStyle = PackIconBadgeStyle.CUSTOM_CONTENT,
            )
        }
        result += DualColumnPackEntry(
            id = baseId,
            title = LocalizedMetadata.contentPackName(baseId, DefaultBaseContentPack.DISPLAY_FALLBACK_NAME, null, lang),
            subtitle = LocalizedMetadata.contentPackDescription(baseId, baseId, null, lang),
            enabled = true, lockedBottom = true, canEnable = false, badgeStyle = PackIconBadgeStyle.BASE_CONTENT,
        )
        for (id in allKnownNonBase) {
            if (id !in enabledSet) {
                val pkg = checkedById[id]
                val root = pkg?.root ?: eff.knownContentPackPaths[id]?.let(Path::of) ?: (if (id == sixAId) sixARoot else null)
                result += DualColumnPackEntry(
                    id = id,
                    title = LocalizedMetadata.contentPackName(id, pkg?.name ?: id, root, lang),
                    subtitle = LocalizedMetadata.contentPackDescription(id, id, root, lang),
                    enabled = false, lockedBottom = false, canEnable = true, badgeStyle = PackIconBadgeStyle.CUSTOM_CONTENT,
                )
            }
        }
        return result
    }

    private fun moveSettingsContentPack(packId: String, delta: Int) {
        if (inGameScreen.inMatchSettingsOpen || packId == DefaultBaseContentPack.ID) return
        effectiveSettingsStore.update { cur ->
            val list = cur.enabledContentPacks.filter { it != DefaultBaseContentPack.ID }.toMutableList()
            val idx = list.indexOf(packId)
            val target = idx + delta
            if (idx >= 0 && target in list.indices) {
                Collections.swap(list, idx, target)
            }
            cur.copy(enabledContentPacks = list + DefaultBaseContentPack.ID)
        }
        syncPrimaryContentPackFromSettingsStack()
    }

    private fun setSettingsContentPackEnabled(packId: String, enabled: Boolean) {
        if (inGameScreen.inMatchSettingsOpen || packId == DefaultBaseContentPack.ID) return
        effectiveSettingsStore.update { cur ->
            val filtered = cur.enabledContentPacks.filter { it != DefaultBaseContentPack.ID && it != packId }
            val next = if (enabled) listOf(packId) + filtered else filtered
            cur.copy(enabledContentPacks = next + DefaultBaseContentPack.ID)
        }
        syncPrimaryContentPackFromSettingsStack()
    }

    private fun syncPrimaryContentPackFromSettingsStack() {
        val eff = effectiveSettingsStore.effective
        val baseId = DefaultBaseContentPack.ID
        val topId = eff.enabledContentPacks.firstOrNull() ?: baseId
        if (topId == baseId) {
            pendingAutoEnableContentPackId = null
            if (!packState.busy && packState.enabledPackages.isNotEmpty()) {
                packState.disableAll()
            }
            val defaultRoot = initialRoot.toAbsolutePath().normalize()
            customRootText = if (initialContent) defaultRoot.toString() else ""
            if (::rootField.isInitialized && !testScenes.selected) {
                rootField.text = customRootText
            }
            if (launch.canEdit) {
                launch.configure(launch.configuration.copy(root = defaultRoot))
            }
            resetContentQualification()
            return
        }
        val resolvedRoot = packState.packages.firstOrNull { it.id == topId }?.root
            ?: eff.knownContentPackPaths[topId]?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf { Files.exists(it) }
            ?: (if (topId == "phase-six-a.json") resolveSixAPackRoot() else null)
            ?: return
        val normRoot = resolvedRoot.toAbsolutePath().normalize()
        customRootText = normRoot.toString()
        if (::rootField.isInitialized && !testScenes.selected) {
            rootField.text = customRootText
        }
        if (launch.canEdit) {
            launch.configure(launch.configuration.copy(root = normRoot))
        }
        if (!packState.busy) {
            if (packState.packages.any { it.id == topId }) {
                runCatching {
                    packState.disableAll()
                    packState.selectPackage(topId)
                    if (packState.canEnable) packState.enable(true)
                }
            } else {
                runCatching {
                    pendingAutoEnableContentPackId = topId
                    packState.edit(normRoot)
                    packState.checkPackage()
                }.onFailure {
                    pendingAutoEnableContentPackId = null
                }
            }
        }
        resetContentQualification()
    }

    private fun syncStartupPageFromShell(route: OutGameRoute) {
        if (route != OutGameRoute.MAP_PICKER && ::mapPickerScreen.isInitialized) {
            mapPickerScreen.clearPendingSelectionCallback()
        }
        if (syncingShellRoute) return
        val mapped = when (route) {
            OutGameRoute.MAIN_MENU -> StartupPage.HOME
            OutGameRoute.SKIRMISH_LOBBY -> StartupPage.SETUP
            OutGameRoute.TEST_AND_SANDBOX -> StartupPage.DEVELOPMENT
            OutGameRoute.SETTINGS -> activeSettingsPage
            OutGameRoute.MAP_PICKER -> StartupPage.MAPS
            OutGameRoute.LOADING -> startupPage
        }
        startupPage = mapped
        if (mapped == StartupPage.HOME || mapped == StartupPage.SETUP || mapped == StartupPage.DEVELOPMENT) {
            settingsBack = mapped
        }
        if (presentationReady && ::stage.isInitialized) {
            UnifiedDropdown.closeAllOpenDropdowns(stage)
            if (::modeBox.isInitialized) modeBox.hideList()
            packPanel?.closeLists()
            if (mapped == StartupPage.SETUP && ::skirmishLobbyScreen.isInitialized) {
                skirmishLobbyScreen.syncControlsFromState()
            } else if (mapped == StartupPage.DEVELOPMENT && ::testAndSandboxScreen.isInitialized) {
                testAndSandboxScreen.syncControlsFromState()
            } else if ((mapped == StartupPage.RESOURCES || mapped == StartupPage.CONTENT) && ::settingsScreen.isInitialized) {
                settingsScreen.inMatchMode = false
                settingsScreen.syncControlsFromStore()
            }
            stage.cancelTouchFocus()
            stage.unfocusAll()
            lastHudState = null
            updateHud()
        }
    }

    internal fun navigateStartupPageForTest(pageName: String) {
        showStartupPage(StartupPage.valueOf(pageName))
    }

    internal fun cancelOrLeaveMatchForTest() {
        leaveMatch()
    }

    internal val currentLaunchOptionsForTest: SandboxOptions
        get() = launch.configuration.options

    internal val currentLaunchRootForTest: Path
        get() = launch.configuration.root

    internal val currentSelectedSkirmishMapPathForTest: Path?
        get() = skirmishMapState.selected?.path

    internal fun recordSkirmishLaunchForTest(config: SkirmishLaunchConfig) {
        lastSkirmishLaunchConfig = config
        if (launch.canEdit) {
            val updatedOpts = config.applyToSandboxOptions(
                launch.configuration.options,
                allowSandboxDeployment = (config.isFreeSandbox || development) && !touchControls,
            )
            launch.configure(launch.configuration.copy(options = updatedOpts))
            if (::modeBox.isInitialized) modeBox.selectedIndex = updatedOpts.mode.ordinal
            if (::shareBox.isInitialized) shareBox.isChecked = updatedOpts.shareAlliedVision
            if (::noNukesBox.isInitialized) noNukesBox.isChecked = !updatedOpts.nukesEnabled
            if (::deploymentBox.isInitialized) deploymentBox.isChecked = updatedOpts.deploymentEnabled
        }
    }

    internal fun selectTestSceneSeedForTest(seed: Path) {
        testScenes.choose(seed)
        if (testScenes.selected) {
            lobbyExplicitMapChosen = false
            skirmishMapState.clear()
        }
    }

    internal fun markLobbyExplicitMapChosenForTest(entry: MapPickerEntry) {
        lobbyExplicitMapChosen = true
        skirmishLobbyState.selectMapEntry(entry)
    }

    internal fun prepareSkirmishLobbyLaunchOptionsForTest(config: SkirmishLaunchConfig = skirmishLobbyState.buildLaunchConfig()): Boolean {
        val preserveSelectedSeed = testScenes.selected && !lobbyExplicitMapChosen && skirmishMapState.selected == null
        if (preserveSelectedSeed && testScenes.choice != null) {
            applyCleanTestSceneLaunchOptions(followScriptedCamera = true)
            return true
        }
        recordSkirmishLaunchForTest(config)
        val preserveControlledInputs = initialContent && !lobbyExplicitMapChosen && skirmishMapState.selected == null && skirmishMapState.selectedCatalog == null
        if (!preserveControlledInputs && skirmishMapState.selectedCatalog == null && config.tmxPath != null) {
            val origDir = currentOriginalDirectory()
            skirmishMapState.select(config.tmxPath, origDir, config.mapDisplayName)
            if (skirmishMapState.hasSelection && testScenes.selected) {
                testScenes.useCustomContent()
                if (::rootField.isInitialized) rootField.text = customRootText
            }
        }
        return false
    }

    private fun applyCleanTestSceneLaunchOptions(followScriptedCamera: Boolean) {
        nextLoadFollowScriptedCamera = followScriptedCamera
        lastSkirmishLaunchConfig = null
        skirmishMapState.clear()
        if (launch.canEdit) {
            val opts = launch.configuration.options.copy(
                mode = SandboxMode.NO_FOG,
                shareAlliedVision = false,
                deploymentEnabled = development && !touchControls,
                nukesEnabled = true,
                localPlayerId = null,
                playerColorOverrides = emptyMap(),
                matchRulesContract = null,
                seatDisplayNames = emptyMap(),
            )
            launch.configure(launch.configuration.copy(options = opts, skirmishLaunchConfig = null))
            if (::modeBox.isInitialized) modeBox.selectedIndex = opts.mode.ordinal
            if (::shareBox.isInitialized) shareBox.isChecked = opts.shareAlliedVision
            if (::noNukesBox.isInitialized) noNukesBox.isChecked = !opts.nukesEnabled
            if (::deploymentBox.isInitialized) deploymentBox.isChecked = opts.deploymentEnabled
        }
    }

    private fun canStartFromSkirmishLobby(): Boolean {
        if (visualState?.canStart == false || !packState.canStart) return false
        if (skirmishMapState.selectedCatalog != null || testScenes.selected) return true
        return skirmishLobbyState.selectedMap.tmxPath != null || canStartMatch()
    }

    private fun launchFromSkirmishLobby(config: SkirmishLaunchConfig) {
        nextLoadFollowScriptedCamera = true
        val delegatedToTestSeed = prepareSkirmishLobbyLaunchOptionsForTest(config)
        if (delegatedToTestSeed) {
            requestLoad()
            return
        }
        recordSkirmishLaunchConfigEvidence(config, isFreeSandbox = config.isFreeSandbox)
        requestLoad()
    }

    private fun launchFromFreeSandbox(config: SkirmishLaunchConfig) {
        nextLoadFollowScriptedCamera = true
        recordSkirmishLaunchForTest(config)
        if (config.tmxPath != null) {
            val origDir = currentOriginalDirectory()
            skirmishMapState.select(config.tmxPath, origDir, config.mapDisplayName)
            if (skirmishMapState.hasSelection && testScenes.selected) {
                testScenes.useCustomContent()
                if (::rootField.isInitialized) rootField.text = customRootText
            }
        }
        recordSkirmishLaunchConfigEvidence(config, isFreeSandbox = true)
        requestLoad()
    }

    private fun recordSkirmishLaunchConfigEvidence(config: SkirmishLaunchConfig, isFreeSandbox: Boolean) {
        evidence.recordWhenEnabled("skirmish-launch-config") {
            mapOf(
                "mapId" to config.mapId,
                "winMode" to config.winMode.name,
                "fogMode" to config.fogMode.name,
                "startingCredits" to config.startingCredits.amount,
                "incomeMultiplier" to config.moreRules.incomeMultiplier.factor,
                "sharedVision" to config.moreRules.sharedVision,
                "spawnAssignment" to config.moreRules.spawnAssignment.name,
                "startingUnits" to config.moreRules.startingUnits.name,
                "noNukes" to config.moreRules.noNukes,
                "seatCount" to config.immutableSeats.size,
                "isFreeSandbox" to isFreeSandbox,
                "fastBuild" to config.fastBuild,
            )
        }
    }

    private fun launchFromTestScenes(followScriptedCamera: Boolean) {
        if (!development || !testScenes.selected || testScenes.choice == null) return
        applyCleanTestSceneLaunchOptions(followScriptedCamera)
        requestLoad()
    }

    private fun showStartupPage(value: StartupPage) {
        if (loading || inGameScreen.hasSession) return
        if (::modeBox.isInitialized) modeBox.hideList()
        packPanel?.closeLists()
        if (value == StartupPage.CONTENT || value == StartupPage.RESOURCES) {
            activeSettingsPage = value
        }
        val targetRoute = when (value) {
            StartupPage.HOME -> OutGameRoute.MAIN_MENU
            StartupPage.SETUP -> OutGameRoute.SKIRMISH_LOBBY
            StartupPage.DEVELOPMENT -> OutGameRoute.TEST_AND_SANDBOX
            StartupPage.MAPS -> OutGameRoute.MAP_PICKER
            StartupPage.CONTENT, StartupPage.RESOURCES -> OutGameRoute.SETTINGS
        }
        val isLeafSubpage = targetRoute == OutGameRoute.SETTINGS || targetRoute == OutGameRoute.MAP_PICKER
        val currentIsLeafSubpage = appShell.currentRoute == OutGameRoute.SETTINGS || appShell.currentRoute == OutGameRoute.MAP_PICKER
        if (value != StartupPage.MAPS && ::mapPickerScreen.isInitialized) {
            mapPickerScreen.clearPendingSelectionCallback()
        }
        startupPage = value
        syncingShellRoute = true
        try {
            when {
                targetRoute == OutGameRoute.MAIN_MENU -> appShell.resetTo(OutGameRoute.MAIN_MENU)
                isLeafSubpage && currentIsLeafSubpage -> appShell.replace(targetRoute)
                else -> appShell.popToOrPush(targetRoute)
            }
        } finally {
            syncingShellRoute = false
        }
        if (presentationReady && ::stage.isInitialized) {
            stage.cancelTouchFocus()
            stage.unfocusAll()
            lastHudState = null
            updateHud()
        }
    }

    fun openMapPicker(
        currentMapId: String?,
        filter: MapPickerFilter = MapPickerFilter.SKIRMISH,
        onMapSelected: (MapPickerEntry) -> Unit,
    ) {
        val extraCustom = skirmishMapState.selected?.let { sel ->
            val known = OutGameMapCatalog.findByIdOrPath(sel.path.toString())
            if (known == null) listOf(OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)) else emptyList()
        }.orEmpty()
        mapPickerScreen.open(currentMapId, filter, extraCustom, onMapSelected)
    }

    private fun openSettingsPage(value: StartupPage) {
        if (startupPage == StartupPage.HOME || startupPage == StartupPage.SETUP || startupPage == StartupPage.DEVELOPMENT) {
            settingsBack = startupPage
        }
        showStartupPage(value)
    }

    private fun buildCurrentLoadingSummary(request: SandboxLoad): MatchLoadingSummary {
        loadingTipCounter = (loadingTipCounter % 5) + 1
        val testScene = request.configuration.testScenario
        if (testScene != null) {
            return MatchLoadingSummary.fromTestScenario(testScene, request.configuration.options, tipIndex = loadingTipCounter)
        }
        val cfg = lastSkirmishLaunchConfig
        if (cfg != null) {
            val mapEntry = if (cfg.isFreeSandbox) freeSandboxLobbyState.selectedMap else skirmishLobbyState.selectedMap
            return MatchLoadingSummary.fromLaunchConfig(cfg, mapEntry, tipIndex = loadingTipCounter)
        }
        val selTmx = skirmishMapState.selected
        val fallbackEntry = if (selTmx != null) {
            OutGameMapCatalog.findByIdOrPath(selTmx.path.toString())
                ?: OutGameMapCatalog.entryFromCustomTmx(selTmx.path, selTmx.displayName, selTmx.map)
        } else {
            skirmishLobbyState.selectedMap
        }
        return MatchLoadingSummary.fromLaunchConfig(skirmishLobbyState.buildLaunchConfig(), fallbackEntry, tipIndex = loadingTipCounter)
    }

    private fun computeLiveLoadProgress(): Float {
        if (!loading) return 0f
        val elapsedSec = ((System.nanoTime() - loadingStartedNanos).coerceAtLeast(0L) / 1_000_000_000.0).toFloat()
        val timeRamp = (0.14f + elapsedSec * 0.55f).coerceAtMost(0.88f)
        val stageFloor = if (visualState?.preparationStatus != null) 0.58f else 0.18f
        return maxOf(stageFloor, timeRamp)
    }

    private fun resetContentQualification() {
        qualification.cancel()
        contentInput = null
        contentCandidate = null
        qualifiedContent = null
        lastHudState = null
    }

    private fun refreshContentQualification() {
        if (!launch.canEdit) return
        val content = if (!testScenes.selected && packState.canStart) packState.choice() else null
        val input = content?.content?.openingPack?.root?.toString()
            ?: rootField.text.takeIf { !testScenes.selected && packState.canStart && it.isNotBlank() }
        if (input != contentInput || content != contentCandidate?.content) {
            contentInput = input
            qualification.cancel()
            contentCandidate = null
            qualifiedContent = null
            lastHudState = null
            if (input != null) runCatching { ContentCandidate(Paths.get(input).toAbsolutePath().normalize(), content) }
                .onSuccess { candidate ->
                    contentCandidate = candidate
                    qualification.qualify(candidate.root, content)
                }.onFailure { failure -> qualifiedContent = Result.failure(failure) }
        }
        qualification.pollPrepared()?.let { result ->
            qualifiedContent = result
            lastHudState = null
        }
    }

    private fun canStartMatch(): Boolean = visualState?.canStart != false &&
        when {
            skirmishMapState.selectedCatalog != null -> true
            skirmishMapState.selected != null -> packState.canStart
            testScenes.selected -> testScenes.choice != null
            else -> packState.canStart && qualifiedContent?.isSuccess == true
        }

    private fun requestLoad() {
        if (loading) {
            evidence.record("load-request-ignored", mapOf("generation" to generation, "reason" to "already-loading"))
            return
        }
        try {
            val request = if (launch.canEdit) {
                refreshContentQualification()
                if (!canStartMatch()) return
                val skirmish = skirmishMapState.selected
                val catalog = skirmishMapState.selectedCatalog
                val scene = if (skirmish != null || catalog != null) null else testScenes.choice
                val content = contentCandidate
                launch.configure(launch.configuration.copy(
                    root = scene?.root ?: content?.root ?: activeRoot,
                    visuals = visualState?.selection ?: launch.configuration.visuals,
                    contentPack = scene?.content ?: content?.content ?: packState.choice(),
                    testScenario = scene,
                    skirmishMapPath = skirmish?.path,
                    skirmishMapName = skirmish?.displayName ?: catalog?.entry?.displayName,
                    catalogScenarioId = catalog?.entry?.id,
                    skirmishLaunchConfig = if (scene != null) null else lastSkirmishLaunchConfig,
                ))
                launch.start()
            } else launch.reopen()
            val acceptedNanos = System.nanoTime()
            closeMatchResources()
            menuDrawn = false
            pendingLoad = request
            generation = request.generation
            activeRoot = request.configuration.root
            loadingStartedNanos = acceptedNanos
            loading = true
            loadingDrawn = false
            loadError = null
            appShell.beginLoading()
            if (::matchLoadingScreen.isInitialized) {
                matchLoadingScreen.beginLoading(
                    summary = buildCurrentLoadingSummary(request),
                    initialProgress = holdLoadingProgressOverride ?: 0.14f,
                )
            }
            evidence.record("load-request", mapOf(
                "generation" to generation, "root" to activeRoot.toString(),
                "acceptedNanos" to acceptedNanos, "menuEpoch" to menuEpoch,
                "mode" to request.configuration.options.mode.name,
                "shareAlliedVision" to request.configuration.options.shareAlliedVision,
                "deploymentEnabled" to request.configuration.options.deploymentEnabled,
                "cameraJoystickEnabled" to request.configuration.options.cameraJoystickEnabled,
                "nukesEnabled" to request.configuration.options.nukesEnabled,
                "catalogScenarioId" to request.configuration.catalogScenarioId,
                "testScenarioId" to request.configuration.testScenario?.id,
                "testScenarioSeed" to request.configuration.testScenario?.seed?.toString(),
            ))
            val contentPack = request.configuration.contentPack
            val prepare = visualState?.prepareForLoad(contentPack)
                ?: visualSettings?.let { settings -> { settings.prepareForContent(request.configuration.visuals, contentPack) } }
            val skirmishMapPath = request.configuration.skirmishMapPath
            val catalogId = request.configuration.catalogScenarioId
            val catalogEntry = catalogId?.let(ScenarioCatalog::byId)
            val testScenario = request.configuration.testScenario
            if (catalogEntry != null) {
                loader.requestCatalogScenario(catalogEntry, activeRoot, contentPack, prepare)
            } else if (skirmishMapPath != null) {
                val origDir = request.configuration.visuals.originalDirectory?.takeIf { Files.isDirectory(it) }
                    ?: currentOriginalDirectory()
                loader.requestSkirmishMap(
                    mapPath = skirmishMapPath,
                    root = activeRoot,
                    contentPack = contentPack,
                    originalDirectory = origDir,
                    displayName = request.configuration.skirmishMapName,
                    skirmishLaunchConfig = request.configuration.skirmishLaunchConfig,
                    prepareVisuals = prepare,
                )
            } else if (testScenario != null) {
                loader.requestTestScenario(testScenario, prepare)
            } else if (contentPack == null) {
                loader.request(activeRoot, prepare)
            } else {
                loader.requestPack(activeRoot, contentPack, prepare)
            }
        } catch (failure: Exception) {
            failLoad(failure)
        }
        updateHud()
    }

    private fun leaveMatch() {
        val cancelled = loading
        val released = inGameScreen.hasSession
        val previousGeneration = generation
        closeMatchResources()
        launch.exit()
        launch.configure(launch.configuration.copy(options = launch.configuration.options.copy(deploymentEnabled = false)))
        if (::deploymentBox.isInitialized) deploymentBox.isChecked = false
        if (visualState?.busy == true) visualState.cancel()
        if (cancelled) appShell.cancelLoading() else appShell.returnToLobby()
        syncStartupPageFromShell(appShell.currentRoute)
        lastHudState = null
        menuDrawn = false
        if (presentationReady) {
            stage.unfocusAll()
            updateHud()
        }
        if (cancelled || released) {
            evidence.record(
                if (cancelled) "load-cancelled" else "match-exit",
                mapOf("generation" to previousGeneration, "menuGeneration" to launch.generation),
            )
        }
    }

    private fun closeMatchResources() {
        if (::settingsScreen.isInitialized) {
            settingsScreen.inMatchMode = false
        }
        inGameScreen.closeMatchResources(generation)
        cancelStageFocusAndDropdowns()
        loader.cancel()
        pendingLoad = null
        loading = false
        loadError = null
        visualRecoveryFailed = false
    }

    private fun failLoad(failure: Throwable) {
        pendingLoad?.let { launch.fail(it.generation) }
        pendingLoad = null
        loading = false
        resetContentQualification()
        appShell.cancelLoading()
        syncStartupPageFromShell(appShell.currentRoute)
        loadError = failure.message ?: failure.toString()
        preserveFailure(failure) {
            evidence.recordWhenEnabled("load-error") { mapOf("generation" to generation, "message" to loadError) }
        }
        Gdx.app.error("p001-load", loadError, failure)
        updateHud()
    }

    override fun render() {
        if (!presentationReady || disposed) return
        refreshContentQualification()
        if (loading && ::matchLoadingScreen.isInitialized) {
            matchLoadingScreen.stepAnimation(Gdx.graphics.deltaTime.coerceAtLeast(0f))
            matchLoadingScreen.progress = holdLoadingProgressOverride ?: computeLiveLoadProgress()
        }
        if (loading && loadingDrawn && holdLoadingProgressOverride == null) {
            loader.pollPrepared()?.fold(
                onSuccess = { loaded ->
                    val request = pendingLoad ?: return@fold
                    try {
                        if (::settingsScreen.isInitialized) {
                            settingsScreen.dismissAllModals()
                            settingsScreen.inMatchMode = false
                        }
                        inGameScreen.activateLoadedMatch(
                            loaded = loaded,
                            request = request,
                            generation = generation,
                            activeRoot = activeRoot,
                            resolvedMatchTheme = composeUiThemeForBuiltIn(activeBuiltInThemeId, loaded.visuals),
                            battlefieldWidth = battlefieldWidth,
                            battlefieldHeight = battlefieldHeight,
                            viewport = viewport,
                            activeDisplayName = skirmishMapState.activeDisplayName ?: testScenes.choice?.id ?: "sandbox",
                            followScriptedCamera = nextLoadFollowScriptedCamera,
                            visualSettingsDiagnostics = visualSettings?.preparationDiagnostics.orEmpty(),
                            onRememberVisualsAndTheme = { preparedLoaded ->
                                preparedLoaded.visuals?.let { visualState?.rememberPublished(it, preparedLoaded.contentPack) }
                                if (initialUiThemePacks.isEmpty()) {
                                    preparedLoaded.visuals?.let { visuals ->
                                        applyLoadedUiTheme(composeUiThemeForBuiltIn(activeBuiltInThemeId, visuals), visuals.uiThemeAssetResolver)
                                    }
                                }
                            },
                            onCompleteLaunchGeneration = {
                                check(launch.complete(request.generation)) { "Cancelled load generation" }
                                pendingLoad = null
                            },
                        )
                        appShell.enterMatch()
                        loading = false
                    } catch (failure: Exception) {
                        failLoad(failure)
                    }
                },
                onFailure = { failLoad(it) },
            )
        }

        val profilingMatchFrame = inGameScreen.stepSimulation(paused, loading, generation)
        val hudPrepStart = if (profilingMatchFrame) System.nanoTime() else 0L
        updateHud()
        if (profilingMatchFrame) hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_HUD, System.nanoTime() - hudPrepStart)

        val frameDt = Gdx.graphics.deltaTime.coerceAtLeast(0f)
        fontDebouncer.pollReadyScale(frameDt)?.let { readyScale ->
            rebuildFontsForScale(readyScale)
        }
        Gdx.gl.glClearColor(0.075f, 0.09f, 0.085f, 1f)
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
        viewport.apply()
        batch.projectionMatrix = viewport.camera.combined
        shapes.projectionMatrix = viewport.camera.combined

        inGameScreen.renderBattlefieldAndChrome(
            batch = batch,
            shapes = shapes,
            viewport = viewport,
            battlefieldCamera = battlefieldCamera,
            battlefieldWidth = battlefieldWidth,
            battlefieldHeight = battlefieldHeight,
            paused = paused,
            profilingMatchFrame = profilingMatchFrame,
        )

        val hudDrawStart = if (profilingMatchFrame) System.nanoTime() else 0L
        stage.act(Gdx.graphics.deltaTime)
        stage.draw()
        inGameScreen.renderModalLayerAndEndFrame(batch, viewport, profilingMatchFrame, hudDrawStart)

        loadingDrawn = loading
        val drawnNanos = System.nanoTime()
        val current = inGameScreen.session
        if (current == null && !loading && launch.canEdit) {
            val lobbyActive = startupPage == StartupPage.SETUP && ::skirmishLobbyScreen.isInitialized && skirmishLobbyScreen.isVisible
            val sandboxActive = startupPage == StartupPage.DEVELOPMENT && ::testAndSandboxScreen.isInitialized && testAndSandboxScreen.isVisible
            val startActor: Actor = when {
                lobbyActive -> skirmishLobbyScreen.startMatchButton
                sandboxActive -> testAndSandboxScreen.primaryLaunchButton
                else -> startButton
            }
            val available = when {
                lobbyActive -> skirmishLobbyScreen.startMatchButton.isVisible && skirmishLobbyScreen.startMatchButton.enabled
                sandboxActive -> testAndSandboxScreen.primaryLaunchButton.isVisible && testAndSandboxScreen.primaryLaunchButton.enabled
                else -> startButton.isVisible && !startButton.isDisabled
            }
            if (!menuDrawn) {
                menuEpoch++
                evidence.record("startup-menu-drawn", mapOf(
                    "menuEpoch" to menuEpoch, "drawnNanos" to drawnNanos,
                    "canStart" to available, "visualBusy" to visualState?.busy,
                    "boundary" to "Stage draw submitted; native pixels are separate evidence",
                ))
                menuDrawn = true
                lastStartAvailable = null
            }
            if (lastStartAvailable != available) {
                val stageBottomLeft = startActor.localToStageCoordinates(Vector2(0f, 0f))
                evidence.record("start-availability", mapOf(
                    "menuEpoch" to menuEpoch, "drawnNanos" to drawnNanos,
                    "canStart" to available, "visualBusy" to visualState?.busy,
                    "actionId" to "start-match",
                    "bounds" to mapOf(
                        "x" to stageBottomLeft.x, "y" to stageBottomLeft.y,
                        "width" to startActor.width, "height" to startActor.height,
                    ),
                ))
                lastStartAvailable = available
            }
        } else if (current != null && !loading && firstDrawnGeneration != generation) {
            evidence.record("load-first-frame-drawn", mapOf(
                "generation" to generation, "drawnNanos" to drawnNanos,
                "boundary" to "World and Stage draw submitted; native pixels/input receipts are separate evidence",
            ))
            firstDrawnGeneration = generation
        }
        recordDrawnActions(drawnNanos)
    }

    private fun recordDrawnActions(drawnNanos: Long) {
        if (evidence === ClientEvidence.NONE) return
        val current = inGameScreen.session
        val entries = mutableListOf<DrawnAction>()
        fun button(id: String, actor: TextButton) {
            entries += DrawnAction(id, actor, actor.text.toString(), enabled = !actor.isDisabled)
        }
        val lobbyVisible = current == null && !loading && ::skirmishLobbyScreen.isInitialized && skirmishLobbyScreen.isVisible
        val sandboxVisible = current == null && !loading && ::testAndSandboxScreen.isInitialized && testAndSandboxScreen.isVisible
        val settingsVisible = ::settingsScreen.isInitialized && settingsScreen.isVisible
        val loadingVisible = current == null && loading && ::matchLoadingScreen.isInitialized && matchLoadingScreen.isVisible
        val modernDualColVisible = lobbyVisible || sandboxVisible || settingsVisible

        if (settingsVisible && current != null) {
            entries += settingsScreen.drawnActions()
        }
        if (current == null) {
            if (!modernDualColVisible && !loadingVisible) button("start-match", startButton)
            if (loadingVisible) {
                entries += matchLoadingScreen.drawnActions()
            } else if (!settingsVisible) {
                button("exit-match", exitButton)
            }
        }
        if (current == null && !loading && ::mainMenuScreen.isInitialized && mainMenuScreen.isVisible) {
            entries += mainMenuScreen.drawnActions()
        } else if (!loadingVisible && !settingsVisible) {
            button("skirmish-setup", setupButton)
        }
        if (lobbyVisible) {
            entries += skirmishLobbyScreen.drawnActions()
            if (development && ::devTestScenesRelay.isInitialized && devTestScenesRelay.isVisible) {
                entries += DrawnAction("test-scenes-tab", devTestScenesRelay, UiStrings.get("sandbox.mode.scenes"), enabled = true)
            }
        } else if (sandboxVisible) {
            entries += testAndSandboxScreen.drawnActions()
        } else if (current == null && settingsVisible) {
            entries += settingsScreen.drawnActions()
        } else if (current == null && !loading && ::mapPickerScreen.isInitialized && mapPickerScreen.isVisible) {
            entries += mapPickerScreen.drawnActions()
        } else if (!loadingVisible) {
            button("startup-back", menuBackButton)
        }
        button("check-start-content", retryContentButton)
        if (!modernDualColVisible && !loadingVisible) button("skirmish-maps", skirmishMapTab)
        if (!settingsVisible) {
            button("content-tab", packTab)
            button("resource-tab", visualsTab)
        }
        if (!sandboxVisible && !(lobbyVisible && development && ::devTestScenesRelay.isInitialized && devTestScenesRelay.isVisible)) {
            button("test-scenes-tab", testSceneTab)
        }
        if (!modernDualColVisible && !loadingVisible) {
            entries += DrawnAction("match-vision-mode", modeBox, modeBox.selected, enabled = !modeBox.isDisabled)
            entries += DrawnAction("match-shared-vision", shareBox, shareBox.text.toString(), enabled = !shareBox.isDisabled)
        }
        entries += DrawnAction("content-root", rootField, rootField.text, enabled = !rootField.isDisabled)
        if (!sandboxVisible) {
            testScenePanel?.let { entries += it.drawnActions() }
        }
        visualPanel?.let { entries += it.drawnActions() }
        entries += DrawnAction("sandbox-deployment", deploymentBox, deploymentBox.text.toString(), enabled = !deploymentBox.isDisabled)
        entries += DrawnAction("camera-joystick-enable", cameraJoystickBox, cameraJoystickBox.text.toString(), enabled = !cameraJoystickBox.isDisabled)
        if (!modernDualColVisible && !loadingVisible) {
            entries += DrawnAction("no-nukes", noNukesBox, noNukesBox.text.toString(), enabled = !noNukesBox.isDisabled)
        }
        packPanel?.let { entries += it.drawnActions() }
        entries += inGameScreen.drawnActions(paused)

        val selected = current?.selectedIds.orEmpty()
        val projection = inGameScreen.graphics?.projection?.let { map ->
            val stagePerWorldX = viewport.worldWidth.toDouble() / battlefieldWidth
            mapOf(
                "worldWidth" to map.worldWidth, "worldHeight" to map.worldHeight,
                "left" to map.left * stagePerWorldX, "bottom" to map.bottom,
                "scale" to map.scale, "scaleX" to map.scale * stagePerWorldX,
                "areaLeft" to map.mapArea.left * stagePerWorldX, "areaBottom" to map.mapArea.bottom,
                "areaWidth" to map.mapArea.width * stagePerWorldX, "areaHeight" to map.mapArea.height,
            )
        }
        val frame = ActionLayoutFrame(
            inputGeneration, current?.selectionRevision ?: 0, selected.toList(),
            current?.observation?.units.orEmpty().filter { it.unitId in selected }.associate { it.unitId to it.typeId },
            menuEpoch,
            mapOf(
                "width" to Gdx.graphics.width, "height" to Gdx.graphics.height,
                "screenX" to viewport.screenX, "screenY" to viewport.screenY,
                "screenWidth" to viewport.screenWidth, "screenHeight" to viewport.screenHeight,
            ),
            projection, viewport.worldWidth, viewport.worldHeight,
        )
        drawnActionLayout.afterDraw(stage.root, frame, entries, drawnNanos)?.let { evidence.record("action-layout", it) }
    }

    private fun updateHud() {
        if (!presentationReady) return
        val current = inGameScreen.session
        val state = HudState(
            inGame = inGameScreen.buildHudSyncSlice(),
            canEdit = launch.canEdit,
            loading = loading,
            preparationStatus = visualState?.preparationStatus,
            error = loadError,
            hasSession = current != null,
            language = UiStrings.currentLanguage,
            startupPage = startupPage,
        )
        if (state == lastHudState) {
            inGameScreen.syncUnchangedFrameHud(viewport.worldWidth, viewport.worldHeight, paused)
            return
        }
        if (state.preparationStatus != null && state.preparationStatus != lastHudState?.preparationStatus) {
            evidence.record("resource-preparation-stage", mapOf(
                "generation" to generation, "stage" to state.preparationStatus,
                "scope" to if (loading) "match-load" else "menu-preparation",
            ))
        }
        lastHudState = state
        updateStartupMenuHud(current, state)
        inGameScreen.updateHud(
            stageWidth = viewport.worldWidth,
            stageHeight = viewport.worldHeight,
            paused = paused,
            generation = generation,
            settingsScreen = if (::settingsScreen.isInitialized) settingsScreen else null,
        )
    }

    private fun updateStartupMenuHud(current: SandboxSession?, state: HudState) {
        val setup = current == null && !loading && startupPage == StartupPage.SETUP
        val home = current == null && !loading && startupPage == StartupPage.HOME
        val mapPicking = current == null && !loading && startupPage == StartupPage.MAPS
        val sandboxPage = current == null && !loading && startupPage == StartupPage.DEVELOPMENT
        val loadingActive = current == null && loading
        val settingsPage = current == null && !loading && !setup && !home && !mapPicking && !sandboxPage
        val editable = launch.canEdit && !loading
        val sxOff = ((viewport.worldWidth - 960f) * 0.5f).coerceAtLeast(0f)
        val syOff = ((viewport.worldHeight - 640f) * 0.5f).coerceAtLeast(0f)

        dynamicMapBackdrop.isVisible = current == null
        dynamicMapBackdrop.setBounds(0f, 0f, viewport.worldWidth, viewport.worldHeight)
        dynamicMapBackdrop.zIndex = 0

        mainMenuScreen.isVisible = home
        if (home) {
            mainMenuScreen.updateLayout(viewport.worldWidth, viewport.worldHeight)
            mainMenuScreen.toFront()
        }
        mapPickerScreen.isVisible = mapPicking
        if (mapPicking) {
            mapPickerScreen.updateLayout(viewport.worldWidth, viewport.worldHeight)
            mapPickerScreen.toFront()
        }
        skirmishLobbyScreen.isVisible = setup
        if (setup) {
            skirmishLobbyScreen.updateLayout(viewport.worldWidth, viewport.worldHeight)
            skirmishLobbyScreen.toFront()
            UnifiedDropdown.bringOpenDropdownsToFront(stage)
        }
        devTestScenesRelay.isVisible = setup && development && evidence !== ClientEvidence.NONE
        if (devTestScenesRelay.isVisible) {
            devTestScenesRelay.setBounds(viewport.worldWidth - 18f, viewport.worldHeight - 18f, 14f, 14f)
            devTestScenesRelay.toFront()
        }
        testAndSandboxScreen.isVisible = sandboxPage
        if (sandboxPage) {
            testAndSandboxScreen.editable = editable
            testAndSandboxScreen.updateLayout(viewport.worldWidth, viewport.worldHeight)
            testAndSandboxScreen.toFront()
            UnifiedDropdown.bringOpenDropdownsToFront(stage)
        }
        matchLoadingScreen.isVisible = loadingActive
        if (loadingActive) {
            matchLoadingScreen.updateLayout(viewport.worldWidth, viewport.worldHeight)
            matchLoadingScreen.toFront()
        }
        val showSettingsOverlay = settingsPage || (current != null && inGameScreen.inMatchSettingsOpen)
        settingsScreen.isVisible = showSettingsOverlay
        if (showSettingsOverlay) {
            settingsScreen.inMatchMode = current != null
            settingsScreen.resourcePackManager.busy = visualState?.let { it.busy && !it.isPreviewBusy } == true
            settingsScreen.contentPackManager.busy = packState.busy
            settingsScreen.refreshPackLists()
            settingsScreen.updateLayout(viewport.worldWidth, viewport.worldHeight)
            settingsScreen.toFront()
            UnifiedDropdown.bringOpenDropdownsToFront(stage)
        }

        // Hidden startup bridge controls (kept disabled/hidden accurately for automated harnesses & probes)
        startupFrame.isVisible = false
        startupTitle.isVisible = false
        previewHeading.isVisible = false
        mapPreview.isVisible = false
        startupNotice.isVisible = false
        setupButton.isVisible = false
        retryContentButton.isVisible = false
        quitButton.isVisible = false
        menuBackButton.isVisible = false
        contentLabel.isVisible = false
        rootField.isVisible = false
        rootField.isDisabled = touchControls || !editable || testScenes.selected
        modeBox.isVisible = false
        modeBox.setBounds(sxOff + 488f, syOff + 323f, 296f, 40f)
        modeBox.isDisabled = !editable
        shareBox.isVisible = false
        shareBox.setBounds(sxOff + 488f, syOff + 268f, 296f, 40f)
        shareBox.isDisabled = !editable
        noNukesBox.isVisible = false
        noNukesBox.isDisabled = !editable
        deploymentBox.isVisible = false
        deploymentBox.isDisabled = !editable || !development || touchControls
        cameraJoystickBox.isVisible = false
        cameraJoystickBox.isDisabled = !editable || !touchControls
        startButton.isVisible = false
        startButton.isDisabled = loading || !canStartMatch()
        exitButton.isVisible = false
        packTab.isVisible = false
        visualsTab.isVisible = false
        skirmishMapTab.isVisible = false
        testSceneTab.isVisible = false

        val startupMessage = when {
            loading -> state.preparationStatus ?: "Preparing content and resources..."
            loadError != null -> loadError
            testScenes.selected && testScenes.error != null -> testScenes.error
            packState.error != null -> packState.error
            packState.compositionError != null -> packState.compositionError
            !skirmishMapState.hasSelection && qualifiedContent?.isFailure == true -> qualifiedContent?.exceptionOrNull()?.message
            visualState?.canStart == false -> visualState.error ?: "Apply the resource selection before starting."
            !skirmishMapState.hasSelection && contentCandidate != null && qualifiedContent == null -> "Checking map and content..."
            !canStartMatch() -> if (rootField.text.isBlank()) "Check and enable a base package in Content packs."
            else "Choose a checked content folder and enable any content packs you want to use."
            else -> skirmishMapState.selectedCatalog?.entry?.knownLimitation ?: ""
        }.orEmpty()
        if (!startupStatus.textEquals(startupMessage)) {
            startupStatus.setText(startupMessage)
        }

        skirmishMapPanel?.isVisible = false
        testScenePanel?.let {
            it.isVisible = false
            it.setEditable(editable)
            it.refresh(if (loading) state.preparationStatus ?: "Preparing scene..." else loadError)
        }
        visualPanel?.let {
            it.isVisible = false
            it.setEditable(editable)
            it.setStatus(if (loading) state.preparationStatus ?: "Preparing scene..." else loadError)
        }
        packPanel?.let {
            it.isVisible = false
            it.setEditable(editable)
            it.setStatus(if (loading) state.preparationStatus ?: "Preparing scene..." else loadError)
        }
    }

    fun setCameraForAutomation(centerX: Double, centerY: Double, zoom: Double? = null): Map<String, Any?> =
        inGameScreen.setCameraForAutomation(centerX, centerY, zoom)

    fun automationStatus(): Map<String, Any?> {
        val current = inGameScreen.session?.takeIf { it.isOpen }
        val w = Gdx.graphics?.width ?: 1
        val h = Gdx.graphics?.height ?: 1
        val uiButtons = linkedMapOf<String, Map<String, Int>>()
        if (presentationReady && ::stage.isInitialized) {
            fun registerActor(id: String, actor: Actor, enabled: Boolean) {
                if (!enabled || actor.stage == null || actor.width <= 0f || actor.height <= 0f) return
                var parent: Actor? = actor
                while (parent != null) {
                    if (!parent.isVisible) return
                    parent = parent.parent
                }
                val stageCenter = actor.localToStageCoordinates(Vector2(actor.width * 0.5f, actor.height * 0.5f))
                val screenPt = stage.stageToScreenCoordinates(stageCenter)
                val sx = kotlin.math.round(screenPt.x).toInt().coerceIn(0, (w - 1).coerceAtLeast(0))
                val sy = kotlin.math.round(screenPt.y).toInt().coerceIn(0, (h - 1).coerceAtLeast(0))
                uiButtons[id] = mapOf("x" to sx, "y" to sy)
            }
            if (current == null) {
                val lobbyActive = startupPage == StartupPage.SETUP && ::skirmishLobbyScreen.isInitialized && skirmishLobbyScreen.isVisible
                val sandboxActive = startupPage == StartupPage.DEVELOPMENT && ::testAndSandboxScreen.isInitialized && testAndSandboxScreen.isVisible
                when {
                    lobbyActive -> registerActor(
                        "start-match",
                        skirmishLobbyScreen.startMatchButton,
                        skirmishLobbyScreen.startMatchButton.enabled && canStartFromSkirmishLobby(),
                    )
                    sandboxActive -> registerActor(
                        "start-match",
                        testAndSandboxScreen.primaryLaunchButton,
                        testAndSandboxScreen.primaryLaunchButton.enabled,
                    )
                    ::startButton.isInitialized -> registerActor("start-match", startButton, !startButton.isDisabled && canStartMatch())
                }
            }
            inGameScreen.registerAutomationButtons(::registerActor)
        }
        val inGameSnap = inGameScreen.buildAutomationSnapshot(presentationReady, viewport, battlefieldWidth, battlefieldHeight)
        val lobbyCanStart = startupPage == StartupPage.SETUP && ::skirmishLobbyScreen.isInitialized && skirmishLobbyScreen.isVisible &&
            skirmishLobbyScreen.startMatchButton.enabled && canStartFromSkirmishLobby()
        val legacyCanStart = ::startButton.isInitialized && startButton.isVisible && !startButton.isDisabled && canStartMatch()
        return mapOf(
            "canStart" to (current == null && !loading && (lobbyCanStart || legacyCanStart)),
            "visualBusy" to (visualState?.busy == true),
            "loading" to loading,
            "hasSession" to inGameSnap["hasSession"],
            "loadError" to loadError,
            "startupNotice" to (if (::startupStatus.isInitialized) startupStatus.text.toString().takeIf { it.isNotEmpty() } else null),
            "stepIndex" to inGameSnap["stepIndex"],
            "rate" to inGameSnap["rate"],
            "actualMultiplier" to inGameSnap["actualMultiplier"],
            "pendingSteps" to inGameSnap["pendingSteps"],
            "selectedCount" to inGameSnap["selectedCount"],
            "p1AliveCount" to inGameSnap["p1AliveCount"],
            "keyF3" to Input.Keys.F3,
            "keyH" to Input.Keys.H,
            "debugLayer" to inGameSnap["debugLayer"],
            "visualAssets" to inGameSnap["visualAssets"],
            "camera" to inGameSnap["camera"],
            "settlementPhase" to inGameSnap["settlementPhase"],
            "surrenderConfirmOpen" to inGameSnap["surrenderConfirmOpen"],
            "messageFeedCount" to inGameSnap["messageFeedCount"],
            "worldToScreen" to inGameSnap["worldToScreen"],
            "uiButtons" to uiButtons,
            "p1Entities" to inGameSnap["p1Entities"],
            "passableLandAnchors" to inGameSnap["passableLandAnchors"],
        )
    }

    override fun resize(width: Int, height: Int) {
        cancelInput()
        if (width > 0 && height > 0) {
            val ppc = Gdx.graphics?.ppcY?.takeIf { it > 0f } ?: 0f
            val ppi = Gdx.graphics?.ppiY?.takeIf { it > 0f } ?: 0f
            uiMetrics = UiScale.metricsFromDensity(width, height, touchControls, ppc, ppi, userScaleMultiplier)
            viewport.unitsPerPixel = 1f / uiMetrics.scale
            viewport.update(width, height, true)
            battlefieldCamera.setToOrtho(false, viewport.worldWidth, viewport.worldHeight)
            fontDebouncer.onScaleChanged(uiMetrics.scale)
        } else {
            viewport.update(width, height, true)
        }
        inGameScreen.onResize(viewport, battlefieldWidth, battlefieldHeight)
        if (presentationReady) {
            lastHudState = null
            updateHud()
        }
        evidence.record("resize", mapOf(
            "width" to width, "height" to height,
            "uiScale" to uiMetrics.scale, "logicalWidth" to uiMetrics.logicalWidth, "logicalHeight" to uiMetrics.logicalHeight,
            "screenX" to viewport.screenX, "screenY" to viewport.screenY,
            "screenWidth" to viewport.screenWidth, "screenHeight" to viewport.screenHeight,
        ))
    }

    override fun pause() {
        if (disposed) return
        paused = true
        inGameScreen.onPause(generation)
        cancelStageFocusAndDropdowns()
        if (touchControls) {
            releasePresentation()
        }
        evidence.record("pause", emptyMap())
    }

    override fun resume() {
        if (disposed) return
        try {
            inGameScreen.activeVisuals?.verify()
        } catch (failure: Exception) {
            paused = true
            visualRecoveryFailed = true
            loadError = failure.message ?: failure.toString()
            evidence.recordFailure("visual-assets-recovery-failed", failure)
            updateHud()
            return
        }
        if (visualRecoveryFailed) {
            visualRecoveryFailed = false
            loadError = null
            updateHud()
        }
        if (touchControls && !presentationReady) {
            try {
                createPresentation()
                inGameScreen.recreateTouchGraphicsAfterResume(
                    originalDirectory = currentOriginalDirectory(),
                    activeRoot = activeRoot,
                    activeUiTheme = activeUiTheme,
                    viewport = viewport,
                    battlefieldWidth = battlefieldWidth,
                    battlefieldHeight = battlefieldHeight,
                )
                updateHud()
            } catch (failure: Exception) {
                preserveFailure(failure) { leaveMatch() }
                preserveFailure(failure) { releasePresentation() }
                preserveFailure(failure) { failLoad(failure) }
                throw failure
            }
        }
        try {
            inGameScreen.ensureSoundsAfterResume(generation)
        } catch (failure: Exception) {
            paused = true
            loadError = failure.message ?: failure.toString()
            evidence.recordFailure("sound-recovery-failed", failure)
            updateHud()
            return
        }
        paused = false
        inGameScreen.onResumed(generation)
        evidence.record("resume", emptyMap())
    }

    fun destroyPausedHost() {
        check(!presentationReady || disposed) { "Release presentation on the GL thread before Android host destruction" }
        dispose()
    }

    private fun releasePresentation() {
        if (!presentationReady) return
        cancelInput()
        presentationReady = false
        Gdx.input.inputProcessor = null
        val closingGraphics = inGameScreen.releaseGraphicsAndSoundsForPresentationDispose()
        val closingCommandIcons = commandIcons; commandIcons = null
        val closingControlIcons = outGameControlIcons; outGameControlIcons = null
        val closingFonts = fontSet; fontSet = null
        val closingFallback = fallbackFont; fallbackFont = null
        listOf<() -> Unit>(
            { closingGraphics?.close() },
            { closingCommandIcons?.close() },
            { closingControlIcons?.close() },
            { if (::dynamicMapBackdrop.isInitialized) dynamicMapBackdrop.close() },
            { if (::mainMenuScreen.isInitialized) mainMenuScreen.close() },
            { if (::mapPickerScreen.isInitialized) mapPickerScreen.close() },
            { if (::skirmishLobbyScreen.isInitialized) skirmishLobbyScreen.close() },
            { if (::testAndSandboxScreen.isInitialized) testAndSandboxScreen.close() },
            { if (::matchLoadingScreen.isInitialized) matchLoadingScreen.close() },
            { if (::settingsScreen.isInitialized) settingsScreen.close() },
            { visualPanel?.close() },
            { packPanel?.close() },
            { testScenePanel?.close() },
            { skirmishMapPanel?.close() },
            { stage.dispose() },
            {
                if (::skin.isInitialized && skin.has("default-font", BitmapFont::class.java)) {
                    skin.remove("default-font", BitmapFont::class.java)
                }
                skin.dispose()
            },
            { closingFonts?.close() },
            { closingFallback?.dispose() },
            { shapes.dispose() },
            { batch.dispose() },
        ).forEach { cleanup ->
            try {
                cleanup()
            } catch (failure: Exception) {
                evidence.recordFailure("cleanup-error", failure)
                Gdx.app.error("p001-presentation", "Cleanup failed", failure)
            }
        }
        evidence.record("presentation-released", emptyMap())
    }

    private fun cancelStageFocusAndDropdowns() {
        if (::stage.isInitialized) {
            UnifiedDropdown.closeAllOpenDropdowns(stage)
            stage.cancelTouchFocus()
            stage.unfocusAll()
        }
    }

    private fun cancelInput() {
        inGameScreen.cancelInput(generation)
        cancelStageFocusAndDropdowns()
    }

    private fun cleanupEphemeralSettingsDir() {
        val dir = ephemeralSettingsDir ?: return
        ephemeralSettingsDir = null
        if (!Files.exists(dir)) return
        val normDir = dir.toAbsolutePath().normalize()
        runCatching {
            Files.walk(normDir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { entry ->
                    val normEntry = entry.toAbsolutePath().normalize()
                    if (normEntry.startsWith(normDir)) {
                        Files.deleteIfExists(normEntry)
                    }
                }
            }
        }
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        Gdx.input?.inputProcessor = null
        listOf<() -> Unit>(
            { leaveMatch() },
            { loader.close() },
            { qualification.close() },
            { visualState?.close() },
            { packState.close() },
            { releasePresentation() },
            { inGameScreen.closeUiAudioFinal() },
            { cleanupEphemeralSettingsDir() },
            { TilesetAtlasResolver.clearExtractedCache() },
            { ClientUiAudioRouter.BundledUiSoundCache.clearCache() },
        ).forEach { cleanup ->
            try {
                cleanup()
            } catch (failure: Exception) {
                Gdx.app?.error("p001-dispose", "Cleanup failed", failure)
            }
        }
        evidence.record("application-disposed", emptyMap())
    }

    companion object {
        private val discoveredSteamOriginalDir: Path? by lazy {
            discoverLocalSteamRustedWarfareDir()
        }

        private fun discoverLocalSteamRustedWarfareDir(): Path? {
            System.getProperty("reforge.original.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let { prop ->
                val p = runCatching { Path.of(prop).toAbsolutePath().normalize() }.getOrNull()
                if (p != null && Files.isDirectory(p.resolve("assets/maps/skirmish"))) return p
            }
            val candidateRoots = LinkedHashSet<Path>()
            for (envName in listOf("ProgramFiles(x86)", "ProgramFiles")) {
                System.getenv(envName)?.let { base ->
                    runCatching { Path.of(base, "Steam") }.getOrNull()?.let { candidateRoots.add(it) }
                }
            }
            for (drive in java.io.File.listRoots().orEmpty()) {
                val dPath = runCatching { drive.toPath() }.getOrNull() ?: continue
                for (sub in listOf("SteamLibrary", "Steam", "Program Files/Steam", "Program Files (x86)/Steam", "Games/Steam")) {
                    runCatching { dPath.resolve(sub) }.getOrNull()?.let { candidateRoots.add(it) }
                }
            }
            val libraryDirs = LinkedHashSet<Path>()
            val vdfPathRegex = Regex(""""path"\s+"([^"]+)"""")
            for (steamRoot in candidateRoots) {
                libraryDirs.add(steamRoot)
                val vdf = steamRoot.resolve("steamapps/libraryfolders.vdf")
                if (Files.isRegularFile(vdf)) {
                    val text = runCatching { Files.readString(vdf) }.getOrNull().orEmpty()
                    for (m in vdfPathRegex.findAll(text)) {
                        val rawLib = m.groupValues[1].replace("\\\\", "\\")
                        runCatching { Path.of(rawLib).toAbsolutePath().normalize() }.getOrNull()?.let { libraryDirs.add(it) }
                    }
                }
            }
            for (lib in libraryDirs) {
                val rw = lib.resolve("steamapps/common/Rusted Warfare")
                if (Files.isDirectory(rw.resolve("assets/maps/skirmish"))) {
                    return rw
                }
            }
            return null
        }
    }
}

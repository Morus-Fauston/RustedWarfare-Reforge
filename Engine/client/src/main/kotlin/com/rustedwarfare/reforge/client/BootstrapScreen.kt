package com.rustedwarfare.reforge.client

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Thin application shell coordinating out-of-game screens ([AppShell], [OutGameShellModule]),
 * theme & font lifecycle ([ClientThemeAndFontController]), pack settings ([PackSettingsController]),
 * asynchronous match launch ([MatchLaunchCoordinator]), and the in-game host ([InGameMatchScreen]).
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
    val isAndroidPlatform: Boolean = touchControls,
    private val initialCatalogEntryOverride: com.rustedwarfare.reforge.core.sim.ScenarioCatalogEntry? = null,
) : ApplicationAdapter() {
    @Volatile
    private var externalPointerOrKeyboardConnected: Boolean = false

    @Volatile
    private var platformDeviceFormFactor: DeviceFormFactor =
        if (isAndroidPlatform) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP

    @Volatile
    private var rawDisplayInsetsPx: RawDisplayInsetsPx = RawDisplayInsetsPx.ZERO

    var displaySafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO
        private set

    /**
     * Runtime effective touch-controls flag (`ENG-P024-009` / `ADR-020`):
     * separates static [isAndroidPlatform] from live input mode (`AUTO` / `FORCE_TOUCH` / `FORCE_DESKTOP`)
     * so attaching an external mouse/keyboard on Android immediately hides all touch UI.
     */
    val effectiveTouchControls: Boolean
        get() = effectiveSettingsStore.effective.inputControlMode.resolveTouchControls(
            isAndroidPlatform = isAndroidPlatform,
            hasExternalPointerOrKeyboard = externalPointerOrKeyboardConnected,
        )

    /**
     * Runtime effective screen form factor (`UI-P006-008` / `ADR-023` §6):
     * - `DESKTOP` whenever `effectiveTouchControls == false` (PC or Android with external mouse/keyboard);
     * - `TABLET` on Android touch devices with `smallestScreenWidthDp >= 600`;
     * - `PHONE` on Android touch devices with `smallestScreenWidthDp < 600`.
     */
    val effectiveDeviceFormFactor: DeviceFormFactor
        get() = if (!effectiveTouchControls) DeviceFormFactor.DESKTOP else platformDeviceFormFactor

    /** Thread-safe hook invoked by `AndroidLauncher` on launch and `onConfigurationChanged` (foldables). */
    fun setPlatformDeviceFormFactor(factor: DeviceFormFactor) {
        val resolved = if (isAndroidPlatform) factor else DeviceFormFactor.DESKTOP
        if (platformDeviceFormFactor == resolved) return
        platformDeviceFormFactor = resolved
        if (outGameShell.screensInitialized) {
            settingsScreen.syncControlsFromStore()
        }
        if (presentationReady) {
            if (Gdx.graphics != null && Gdx.graphics.width > 0 && Gdx.graphics.height > 0) {
                resize(Gdx.graphics.width, Gdx.graphics.height)
            } else {
                outGameShell.invalidate()
                updateHud()
            }
        }
    }

    /** Thread-safe hook invoked by `AndroidLauncher` (`OnApplyWindowInsetsListener`) with raw physical cutout & corner radii. */
    fun setRawDisplayInsetsPx(raw: RawDisplayInsetsPx) {
        if (rawDisplayInsetsPx == raw) return
        rawDisplayInsetsPx = raw
        val nextSafe = recomputeDisplaySafeInsets()
        if (presentationReady && nextSafe && inGameScreen.hasSession) {
            inGameScreen.onResize(viewport, battlefieldWidth, battlefieldHeight)
            updateHud()
        }
    }

    private fun recomputeDisplaySafeInsets(): Boolean {
        val next = if (effectiveSettingsStore.effective.displaySafeAreaAvoidance) {
            DisplaySafeInsets.fromPhysicalPixels(rawDisplayInsetsPx, uiMetrics.scale)
        } else {
            DisplaySafeInsets.ZERO
        }
        if (next == displaySafeInsets) return false
        displaySafeInsets = next
        return true
    }

    /** Thread-safe hook invoked by `AndroidLauncher` (`InputDeviceListener`) on device attach/detach. */
    fun setExternalPointerOrKeyboardConnected(connected: Boolean) {
        if (externalPointerOrKeyboardConnected == connected) return
        val prevEffective = effectiveTouchControls
        externalPointerOrKeyboardConnected = connected
        val nextEffective = effectiveTouchControls
        if (prevEffective != nextEffective) {
            inGameScreen.clearTouchPreviewIfReady()
            if (launch.canEdit) {
                launch.configure(
                    launch.configuration.copy(
                        options = launch.configuration.options.copy(
                            deploymentEnabled = development,
                            cameraJoystickEnabled = effectiveSettingsStore.effective.touchCameraJoystick,
                        ),
                    ),
                )
            }
            if (outGameShell.screensInitialized) {
                mainMenuScreen.syncModalInteractiveState()
                settingsScreen.syncControlsFromStore()
            }
            outGameShell.invalidate()
            if (presentationReady) {
                if (Gdx.graphics != null && Gdx.graphics.width > 0 && Gdx.graphics.height > 0) {
                    resize(Gdx.graphics.width, Gdx.graphics.height)
                }
                updateHud()
            }
        }
    }

    private enum class StartupPage { HOME, SETUP, CONTENT, RESOURCES, DEVELOPMENT, MAPS }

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

    private val visualState = visualSettings?.let {
        VisualAssetSettingsSession(it, userSettingsStore?.effective?.allEffectivePackOptions().orEmpty())
    }
    private val packState = ContentPackSelectionSession()
    private var outGameControlIcons: OutGameControlIcons? = null

    internal val hotspotProfiler = LiveHotspotProfiler()
    internal val outGameShell = OutGameShellModule()
    internal val uiAudio: ClientUiAudioRouter = ClientUiAudioRouter(
        soundFactory = soundFactory,
        effectiveVolumeProvider = { effectiveAudioVolumeMultiplier() },
        evidence = evidence,
    )
    private val outGameSoundSink: UiSoundSink = uiAudio.asSoundSink()

    private val viewport = ScreenViewport()
    private val battlefieldCamera = OrthographicCamera()
    private val battlefieldWidth: Float get() = battlefieldCamera.viewportWidth.takeIf { it > 0f } ?: viewport.worldWidth
    private val battlefieldHeight: Float get() = battlefieldCamera.viewportHeight.takeIf { it > 0f } ?: viewport.worldHeight

    private var paused = false
    private var presentationReady = false
    private var disposed = false
    private var menuDrawn = false
    private var menuEpoch = 0L
    private var lastStartAvailable: Boolean? = null
    private var firstDrawnGeneration: Long? = null
    private var lastReportedPreparationStatus: String? = null
    private val drawnActionLayout = DrawnActionLayout()

    val skirmishLobbyState: SkirmishLobbyState = SkirmishLobbyState()
    val freeSandboxLobbyState: SkirmishLobbyState = SkirmishLobbyState(freeSandboxMode = true)
    private val testScenes = TestScenarioMenu().apply {
        if (development && selectDefaultTestScenario) choose(requireNotNull(testScenarioSeed))
    }
    private val skirmishMapState = SkirmishMapSelectionState()
    private var customRootText = if (initialContent) initialRoot.toAbsolutePath().normalize().toString() else ""
    private val launch = SandboxLaunchState(
        SandboxConfiguration(
            initialRoot.toAbsolutePath().normalize(),
            SandboxOptions(
                deploymentEnabled = development,
                cameraJoystickEnabled = effectiveSettingsStore.effective.touchCameraJoystick,
            ),
            visualState?.selection ?: VisualAssetSelection(),
        ),
    )

    internal val hostPort: ClientHostPort = object : ClientHostPort {
        override val touchControls: Boolean get() = this@BootstrapScreen.effectiveTouchControls
        override val deviceFormFactor: DeviceFormFactor get() = this@BootstrapScreen.effectiveDeviceFormFactor
        override val isAndroidPlatform: Boolean get() = this@BootstrapScreen.isAndroidPlatform
        override val development: Boolean get() = this@BootstrapScreen.development
        override val evidence: ClientEvidence get() = this@BootstrapScreen.evidence
        override val soundFactory: PlaybackSoundFactory get() = this@BootstrapScreen.soundFactory
        override val uiAudio: ClientUiAudioRouter get() = this@BootstrapScreen.uiAudio
        override val hotspotProfiler: LiveHotspotProfiler get() = this@BootstrapScreen.hotspotProfiler
        override val hotspotSummaryPath: Path? get() = this@BootstrapScreen.hotspotSummaryPath
        override val isHostPaused: Boolean get() = paused
        override val isHostLoading: Boolean get() = launchCoordinator.loading
        override val activeGeneration: Long get() = launchCoordinator.generation

        override fun currentUiTheme(): UiTheme = themeController.activeUiTheme
        override fun currentFonts(): UiFontSet? = themeController.fontSet
        override fun fallbackFont(): BitmapFont = themeController.fallbackFont ?: skin.getFont("default")
        override fun commandIcon(name: String): com.badlogic.gdx.graphics.g2d.TextureRegion? = themeController.commandIcons?.icon(name)
        override fun effectiveAudioVolume(): Float = effectiveAudioVolumeMultiplier()
        override fun currentUserSettings(): UserSettings = effectiveSettingsStore.effective
        override fun currentSafeInsets(): DisplaySafeInsets = this@BootstrapScreen.displaySafeInsets
        override fun isTouchCameraJoystickEnabled(activeSession: SandboxSession?): Boolean =
            effectiveTouchControls && (
                if (userSettingsStore != null) {
                    effectiveSettingsStore.effective.touchCameraJoystick
                } else {
                    activeSession?.options?.cameraJoystickEnabled == true
                }
            )
        override fun inMatchSettingsActor(): Actor? =
            if (outGameShell.screensInitialized) outGameShell.settingsScreen else null
        override fun requestRestartMatch() = launchCoordinator.requestLoad()
        override fun requestLeaveMatch() = launchCoordinator.leaveMatch()
        override fun openInMatchSettings() = this@BootstrapScreen.openInMatchSettings()
        override fun closeInMatchSettings() = this@BootstrapScreen.closeInMatchSettings()
        override fun closeOutGameDropdowns(): Boolean =
            ::stage.isInitialized && UnifiedDropdown.closeAllOpenDropdowns(stage)
        override fun hasActiveShellModal(): Boolean = appShell.hasActiveModal
        override fun closeShellModal() {
            appShell.closeModal()
        }
        override fun notifyHudStateMutated() {
            outGameShell.invalidate()
            if (presentationReady) updateHud()
        }
    }

    internal val inGameScreen = InGameMatchScreen(hostPort)

    private val themeController = ClientThemeAndFontController(
        userSettingsStore = userSettingsStore,
        effectiveSettingsStoreProvider = { effectiveSettingsStore },
        visualState = visualState,
        initialUiThemePacks = initialUiThemePacks,
        activeVisualsProvider = { inGameScreen.activeVisuals },
    )

    private var uiMetrics: UiMetrics =
        UiScale.metrics(
            960,
            640,
            effectiveTouchControls,
            userScaleMultiplier = themeController.userScaleMultiplier,
            formFactor = effectiveDeviceFormFactor,
        )

    val currentBuiltInThemeId: BuiltInUiThemeId get() = themeController.activeBuiltInThemeId
    val currentUiTheme: UiTheme get() = themeController.activeUiTheme
    val currentUserScaleMultiplier: Float get() = themeController.userScaleMultiplier

    val mainMenuScreen: MainMenuScreen get() = outGameShell.mainMenuScreen
    val mapPickerScreen: MapPickerScreen get() = outGameShell.mapPickerScreen
    val skirmishLobbyScreen: SkirmishLobbyScreen get() = outGameShell.skirmishLobbyScreen
    val testAndSandboxScreen: TestAndSandboxScreen get() = outGameShell.testAndSandboxScreen
    val matchLoadingScreen: MatchLoadingScreen get() = outGameShell.matchLoadingScreen
    val settingsScreen: SettingsScreen get() = outGameShell.settingsScreen

    private var startupPage = if (openSetup) StartupPage.SETUP else StartupPage.HOME
    private var settingsBack = startupPage
    private var activeSettingsPage: StartupPage = StartupPage.RESOURCES
    private var syncingShellRoute = false
    internal val currentStartupPageNameForTest: String get() = startupPage.name

    val appShell: AppShell = AppShell(
        initialRoute = if (openSetup) OutGameRoute.SKIRMISH_LOBBY else OutGameRoute.MAIN_MENU,
        onRouteChanged = { route -> syncStartupPageFromShell(route) },
        onCancelLoading = { if (launchCoordinator.loading) launchCoordinator.leaveMatch() },
        onRequestExitApp = { Gdx.app?.exit() },
    )

    private val launchCoordinator: MatchLaunchCoordinator = MatchLaunchCoordinator(
        initialRoot = initialRoot,
        initialContent = initialContent,
        development = development,
        touchControlsProvider = { effectiveTouchControls },
        evidence = evidence,
        visualSettings = visualSettings,
        visualState = visualState,
        packState = packState,
        testScenes = testScenes,
        skirmishMapState = skirmishMapState,
        skirmishLobbyState = skirmishLobbyState,
        freeSandboxLobbyState = freeSandboxLobbyState,
        initialUiThemePacks = initialUiThemePacks,
        appShell = appShell,
        outGameShell = outGameShell,
        inGameScreen = inGameScreen,
        launch = launch,
        currentOriginalDirectory = { packSettings.currentOriginalDirectory() },
        getCustomRootText = { customRootText },
        getMenuEpoch = { menuEpoch },
        resetMenuDrawn = { menuDrawn = false },
        cancelStageFocusAndDropdowns = { cancelStageFocusAndDropdowns() },
        syncStartupPageFromShell = { route -> syncStartupPageFromShell(route) },
        composeUiThemeForVisuals = { visuals ->
            themeController.composeUiThemeForBuiltIn(themeController.activeBuiltInThemeId, visuals)
        },
        onApplyLoadedMatchVisualTheme = { visuals ->
            themeController.applyLoadedUiTheme(
                nextTheme = themeController.composeUiThemeForBuiltIn(themeController.activeBuiltInThemeId, visuals),
                nextResolver = visuals.uiThemeAssetResolver,
                presentationReady = presentationReady,
                currentScale = uiMetrics.scale,
                stage = if (::stage.isInitialized) stage else null,
                skin = if (::skin.isInitialized) skin else null,
                preloadStringsProvider = { collectFontPreloadStrings() },
            )
        },
        isPresentationReady = { presentationReady },
        unfocusStageIfReady = { if (::stage.isInitialized) stage.unfocusAll() },
        updateHud = { updateHud() },
    )

    private val packSettings: PackSettingsController = PackSettingsController(
        userSettingsStore = userSettingsStore,
        effectiveSettingsStoreProvider = { effectiveSettingsStore },
        visualSettings = visualSettings,
        visualState = visualState,
        packState = packState,
        initialRoot = initialRoot,
        initialContent = initialContent,
        initialUiThemePacks = initialUiThemePacks,
        testScenes = testScenes,
        skirmishMapState = skirmishMapState,
        skirmishLobbyState = skirmishLobbyState,
        freeSandboxLobbyState = freeSandboxLobbyState,
        launch = launch,
        outGameShell = outGameShell,
        inGameScreen = inGameScreen,
        getLobbyExplicitMapChosen = { launchCoordinator.lobbyExplicitMapChosen },
        setCustomRootText = { customRootText = it },
        onSetBuiltInTheme = { themeId, persist ->
            if (!persist || themeId != themeController.activeBuiltInThemeId) {
                setBuiltInTheme(themeId, persist = persist)
            }
        },
        onRefreshLiveUiTheme = {
            themeController.refreshLiveUiThemeFromSession(
                presentationReady = presentationReady,
                currentScale = uiMetrics.scale,
                stage = if (::stage.isInitialized) stage else null,
                skin = if (::skin.isInitialized) skin else null,
                preloadStringsProvider = { collectFontPreloadStrings() },
            )
        },
        onApplyPreparedUiTheme = { prepared ->
            themeController.applyLoadedUiTheme(
                nextTheme = themeController.composeUiThemeForBuiltIn(themeController.activeBuiltInThemeId, prepared),
                nextResolver = prepared.uiThemeAssetResolver,
                presentationReady = presentationReady,
                currentScale = uiMetrics.scale,
                stage = if (::stage.isInitialized) stage else null,
                skin = if (::skin.isInitialized) skin else null,
                preloadStringsProvider = { collectFontPreloadStrings() },
            )
        },
        onResetContentQualification = { launchCoordinator.resetContentQualification() },
        onClearLoadErrorAndRefreshHud = {
            launchCoordinator.loadError = null
            outGameShell.invalidate()
            if (presentationReady) updateHud()
        },
        onInvalidateAndRefreshHud = {
            outGameShell.invalidate()
            if (presentationReady) updateHud()
        },
    )

    init {
        packSettings.syncOutGameMapCatalogDirectories()
    }

    val lastSkirmishLaunchConfig: SkirmishLaunchConfig?
        get() = launchCoordinator.lastSkirmishLaunchConfig

    val inputGeneration: Long get() = launch.generation

    fun deployProjectiles(requestId: String, batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt =
        inGameScreen.deployProjectiles(requestId, batch)

    fun deploymentReceipt(sequence: Long): SandboxCommandReceipt? =
        inGameScreen.deploymentReceipt(sequence)

    override fun create() {
        createPresentation()
        updateHud()
    }

    private fun createPresentation() {
        packSettings.syncOutGameMapCatalogDirectories()
        outGameShell.invalidate()
        lastReportedPreparationStatus = null
        drawnActionLayout.invalidate()
        val created = mutableListOf<() -> Unit>()
        try {
            val initW = Gdx.graphics?.width?.takeIf { it > 0 } ?: 960
            val initH = Gdx.graphics?.height?.takeIf { it > 0 } ?: 640
            val initPpc = Gdx.graphics?.ppcY?.takeIf { it > 0f } ?: 0f
            val initPpi = Gdx.graphics?.ppiY?.takeIf { it > 0f } ?: 0f
            uiMetrics = UiScale.metricsFromDensity(
                initW,
                initH,
                effectiveTouchControls,
                initPpc,
                initPpi,
                themeController.userScaleMultiplier,
                formFactor = effectiveDeviceFormFactor,
            )
            recomputeDisplaySafeInsets()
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
            skin = themeController.initializePresentationFontsAndSkin(
                scale = uiMetrics.scale,
                preloadStrings = collectFontPreloadStrings(),
                createdCleanups = created,
            )
            stage = Stage(viewport, batch).also { created += { it.dispose() } }

            buildOutGameScreensAndPanels(created)
            themeController.loadInitialCommandIcons(created)

            inGameScreen.createActors(
                skin = skin,
                stage = stage,
                viewport = viewport,
                battlefieldWidthProvider = { battlefieldWidth },
                battlefieldHeightProvider = { battlefieldHeight },
                isHostPaused = { paused },
                isHostLoading = { launchCoordinator.loading },
                activeGenerationProvider = { launchCoordinator.generation },
            )
            val preStageProcessor = inGameScreen.createPreStageInputProcessor(
                viewport = viewport,
                battlefieldWidthProvider = { battlefieldWidth },
                battlefieldHeightProvider = { battlefieldHeight },
                isHostPaused = { paused },
                isHostLoading = { launchCoordinator.loading },
                activeGenerationProvider = { launchCoordinator.generation },
                onOutGameEscapeOrBack = {
                    if (::stage.isInitialized && UnifiedDropdown.closeAllOpenDropdowns(stage)) {
                        uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                        outGameShell.invalidate()
                        if (presentationReady) updateHud()
                        true
                    } else {
                        val action = appShell.handleBackKey(requireMainMenuExitConfirm = isAndroidPlatform)
                        playOutGameBackKeySound(action)
                        if (presentationReady) {
                            outGameShell.invalidate()
                            updateHud()
                        }
                        action != BackKeyAction.NONE
                    }
                },
                onOutGameKeyDown = { keycode ->
                    if (outGameShell.screensInitialized && mainMenuScreen.isVisible && mainMenuScreen.handleKeyDown(keycode)) {
                        outGameShell.invalidate()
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
                        if (!isAndroidPlatform || keycode != Input.Keys.BACK) return false
                        // Never bypass InGameShortcutRouter to leave a match abruptly on BACK (`UI-P006-005`).
                        if (inGameScreen.hasSession) {
                            return true
                        }
                        if (::stage.isInitialized && UnifiedDropdown.closeAllOpenDropdowns(stage)) {
                            uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                            return true
                        }
                        val action = appShell.handleBackKey(requireMainMenuExitConfirm = true)
                        playOutGameBackKeySound(action)
                        return action != BackKeyAction.NONE
                    }
                },
                inGameScreen.mapInput,
            )
            if (isAndroidPlatform) Gdx.input.setCatchKey(Input.Keys.BACK, true)
            if (userSettingsStore != null && !initialContent && !selectDefaultTestScenario) {
                packSettings.syncPrimaryContentPackFromSettingsStack()
                packSettings.reconcileSavedResourcePacksOnStartup()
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

    private fun buildOutGameScreensAndPanels(created: MutableList<() -> Unit>) {
        outGameShell.createEarlyBridgeActors(
            skin = skin,
            stage = stage,
            touchControlsProvider = { effectiveTouchControls },
            initialRootFieldText = testScenes.choice?.root?.toString() ?: customRootText,
            initialOptions = launch.configuration.options,
            canEditLaunch = { launch.canEdit },
            onConfigureOptions = { transform ->
                launch.configure(launch.configuration.copy(options = transform(launch.configuration.options)))
            },
            onRootFieldEdited = { text ->
                if (!testScenes.selected) customRootText = text
                outGameShell.invalidate()
                updateHud()
            },
            onLeaveMatch = { launchCoordinator.leaveMatch() },
        )
        outGameShell.dynamicMapBackdrop = DynamicMapBackdrop(
            skin = skin,
            themeProvider = themeController.uiThemeProvider,
            activeMapProvider = {
                val selectedTmx = skirmishMapState.selected
                val selectedCat = skirmishMapState.selectedCatalog
                when {
                    appShell.currentRoute == OutGameRoute.LOADING && outGameShell.screensInitialized && matchLoadingScreen.currentSummary != null -> {
                        val s = checkNotNull(matchLoadingScreen.currentSummary)
                        s.mapId to s.mapDefinition
                    }
                    appShell.currentRoute == OutGameRoute.TEST_AND_SANDBOX && outGameShell.screensInitialized -> {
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
        outGameShell.mainMenuScreen = MainMenuScreen(
            skin = skin,
            appShell = appShell,
            themeProvider = themeController.uiThemeProvider,
            assetResolverProvider = { themeController.activeThemeAssetResolver },
            fontsProvider = { themeController.fontSet },
            fallbackFontProvider = { themeController.fallbackFont ?: skin.getFont("default") },
            scaleProvider = { uiMetrics.scale },
            touchControlsProvider = { effectiveTouchControls },
            touchPresetChosenProvider = { effectiveSettingsStore.effective.touchPresetChosen },
            onChooseTouchPreset = { preset ->
                val updated = effectiveSettingsStore.update { it.withTouchPreset(preset, markChosen = true) }
                if (outGameShell.screensInitialized) {
                    settingsScreen.syncControlsFromStore()
                    mainMenuScreen.syncModalInteractiveState()
                }
                if (effectiveTouchControls && launch.canEdit) {
                    launch.configure(
                        launch.configuration.copy(
                            options = launch.configuration.options.copy(cameraJoystickEnabled = updated.touchCameraJoystick),
                        ),
                    )
                }
                outGameShell.invalidate()
                if (presentationReady) updateHud()
            },
            onSelectSkirmish = { showStartupPage(StartupPage.SETUP) },
            onSelectSandbox = { showStartupPage(StartupPage.DEVELOPMENT) },
            onSelectSettings = {
                if (outGameShell.screensInitialized) {
                    settingsScreen.inMatchMode = false
                    settingsScreen.selectCategory(SettingsCategory.GENERAL)
                    settingsScreen.syncControlsFromStore()
                }
                openSettingsPage(StartupPage.RESOURCES)
            },
            onSelectQuit = {
                if (effectiveTouchControls) {
                    appShell.handleBackKey(requireMainMenuExitConfirm = true)
                    mainMenuScreen.syncModalInteractiveState()
                    outGameShell.invalidate()
                    if (presentationReady) updateHud()
                } else {
                    Gdx.app?.exit()
                }
            },
            soundSink = outGameSoundSink,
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
        outGameShell.mapPickerScreen = MapPickerScreen(
            skin = skin,
            themeProvider = themeController.uiThemeProvider,
            fontsProvider = { themeController.fontSet },
            fallbackFontProvider = { themeController.fallbackFont ?: skin.getFont("default") },
            onNavigateOpen = { showStartupPage(StartupPage.MAPS) },
            onNavigateClose = { appShell.handleBackKey(requireMainMenuExitConfirm = false) },
            onLoadCustomTmxPath = { rawPath ->
                val origDir = packSettings.currentOriginalDirectory()
                if (skirmishMapState.selectPath(rawPath, origDir)) {
                    launchCoordinator.lobbyExplicitMapChosen = true
                    val sel = checkNotNull(skirmishMapState.selected)
                    OutGameMapCatalog.findByIdOrPath(sel.path.toString())
                        ?: OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                } else {
                    null
                }
            },
            customTmxErrorProvider = { skirmishMapState.error ?: currentLobbyStatusMessage() },
            visualsProvider = { inGameScreen.activeVisuals ?: visualState?.latestPreparedAssets },
            originalDirectoryProvider = { packSettings.currentOriginalDirectory() },
            soundSink = outGameSoundSink,
        ).also {
            stage.addActor(it)
            created += { it.close() }
        }
        outGameShell.skirmishLobbyScreen = SkirmishLobbyScreen(
            skin = skin,
            appShell = appShell,
            lobbyState = skirmishLobbyState,
            themeProvider = themeController.uiThemeProvider,
            iconsProvider = { outGameControlIcons },
            fontsProvider = { themeController.fontSet },
            fallbackFontProvider = { themeController.fallbackFont ?: skin.getFont("default") },
            canStartProvider = { launchCoordinator.canStartFromSkirmishLobby() },
            statusMessageProvider = { currentLobbyStatusMessage() },
            onNavigateBack = { appShell.handleBackKey(requireMainMenuExitConfirm = false) },
            onOpenMapPicker = { currentId, onChosen ->
                openMapPicker(currentId, MapPickerFilter.SKIRMISH) { chosen ->
                    launchCoordinator.lobbyExplicitMapChosen = true
                    chosen.tmxPath?.let { tmx ->
                        skirmishMapState.select(tmx, packSettings.currentOriginalDirectory(), chosen.localizedTitle())
                    }
                    onChosen(chosen)
                }
            },
            onLoadCustomTmxPath = { rawPath ->
                val origDir = packSettings.currentOriginalDirectory()
                if (skirmishMapState.selectPath(rawPath, origDir)) {
                    launchCoordinator.lobbyExplicitMapChosen = true
                    val sel = checkNotNull(skirmishMapState.selected)
                    OutGameMapCatalog.findByIdOrPath(sel.path.toString())
                        ?: OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                } else {
                    null
                }
            },
            onStartMatch = { config -> launchCoordinator.launchFromSkirmishLobby(config) },
            onConfigMutated = {
                launchCoordinator.loadError = null
                outGameShell.invalidate()
                if (presentationReady) updateHud()
            },
            visualsProvider = { inGameScreen.activeVisuals ?: visualState?.latestPreparedAssets },
            originalDirectoryProvider = { packSettings.currentOriginalDirectory() },
            soundSink = outGameSoundSink,
        ).also {
            stage.addActor(it)
            created += { it.close() }
        }
        outGameShell.testAndSandboxScreen = TestAndSandboxScreen(
            skin = skin,
            freeSandboxState = freeSandboxLobbyState,
            testScenes = testScenes,
            development = development,
            testScenarioSeed = testScenarioSeed,
            alternateStartSeed = alternateStartSeed,
            cameraStartSeed = cameraStartSeed,
            themeProvider = themeController.uiThemeProvider,
            iconsProvider = { outGameControlIcons },
            fontsProvider = { themeController.fontSet },
            fallbackFontProvider = { themeController.fallbackFont ?: skin.getFont("default") },
            canStartBaseProvider = { visualState?.canStart != false && packState.canStart },
            canStartTestSceneProvider = { visualState?.canStart != false },
            statusMessageProvider = { currentLobbyStatusMessage() },
            onNavigateBack = { appShell.handleBackKey(requireMainMenuExitConfirm = false) },
            onOpenMapPicker = { currentId, onChosen ->
                openMapPicker(currentId, MapPickerFilter.FREE_SANDBOX, onChosen)
            },
            onLoadCustomTmxPath = { rawPath ->
                val origDir = packSettings.currentOriginalDirectory()
                val probe = SkirmishMapSelectionState()
                if (probe.selectPath(rawPath, origDir)) {
                    val sel = checkNotNull(probe.selected)
                    OutGameMapCatalog.findByIdOrPath(sel.path.toString())
                        ?: OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                } else {
                    launchCoordinator.loadError = probe.error
                    null
                }
            },
            onTestSceneMutated = { onTestSceneSelectionChanged() },
            onEnterFreeSandbox = { config -> launchCoordinator.launchFromFreeSandbox(config) },
            onLoadTestScene = { followScriptedCamera -> launchCoordinator.launchFromTestScenes(followScriptedCamera) },
            onStateMutated = {
                launchCoordinator.loadError = null
                outGameShell.invalidate()
                if (presentationReady) updateHud()
            },
            visualsProvider = { inGameScreen.activeVisuals ?: visualState?.latestPreparedAssets },
            originalDirectoryProvider = { packSettings.currentOriginalDirectory() },
            soundSink = outGameSoundSink,
        ).also {
            stage.addActor(it)
            created += { it.close() }
        }
        outGameShell.matchLoadingScreen = MatchLoadingScreen(
            skin = skin,
            themeProvider = themeController.uiThemeProvider,
            fontsProvider = { themeController.fontSet },
            fallbackFontProvider = { themeController.fallbackFont ?: skin.getFont("default") },
            onCancelLoading = { launchCoordinator.leaveMatch() },
            visualsProvider = { inGameScreen.activeVisuals ?: visualState?.latestPreparedAssets },
            originalDirectoryProvider = { packSettings.currentOriginalDirectory() },
            soundSink = outGameSoundSink,
        ).also {
            it.isVisible = false
            stage.addActor(it)
            created += { it.close() }
        }
        outGameShell.settingsScreen = SettingsScreen(
            skin = skin,
            appShell = appShell,
            settingsStore = effectiveSettingsStore,
            themeProvider = themeController.uiThemeProvider,
            iconsProvider = { outGameControlIcons },
            fontsProvider = { themeController.fontSet },
            fallbackFontProvider = { themeController.fallbackFont ?: skin.getFont("default") },
            showExtractOriginalButton = visualState?.supportsOriginalResourceExtraction == true || visualState?.supportsOriginalImageExtraction == true,
            resourcePacksProvider = { packSettings.buildSettingsResourcePackEntries() },
            contentPacksProvider = { packSettings.buildSettingsContentPackEntries() },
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
                if (launch.canEdit) {
                    launch.configure(
                        launch.configuration.copy(
                            options = launch.configuration.options.copy(
                                deploymentEnabled = development,
                                cameraJoystickEnabled = updated.touchCameraJoystick,
                            ),
                        ),
                    )
                    if (outGameShell.bridgeControlsInitialized) outGameShell.cameraJoystickBox.isChecked = updated.touchCameraJoystick
                }
                inGameScreen.clearTouchPreviewIfReady()
                if (outGameShell.screensInitialized) {
                    mainMenuScreen.syncModalInteractiveState()
                }
                outGameShell.invalidate()
                recomputeDisplaySafeInsets()
                if (presentationReady) {
                    if (Gdx.graphics != null && Gdx.graphics.width > 0 && Gdx.graphics.height > 0) {
                        resize(Gdx.graphics.width, Gdx.graphics.height)
                    }
                    updateHud()
                }
            },
            onOpenResourceFolder = {
                val dir = effectiveSettingsStore.file.parent?.resolve("resource-packs")
                    ?: Paths.get("resource-packs").toAbsolutePath().normalize()
                runCatching { Files.createDirectories(dir) }
                dir.toString()
            },
            onOpenContentFolder = {
                val dir = effectiveSettingsStore.file.parent?.resolve("content-packs")
                    ?: launchCoordinator.activeRoot.toAbsolutePath().normalize()
                runCatching { Files.createDirectories(dir) }
                dir.toString()
            },
            onMoveResourcePack = { packId, delta -> packSettings.moveSettingsResourcePack(packId, delta) },
            onSetResourcePackEnabled = { packId, enabled -> packSettings.setSettingsResourcePackEnabled(packId, enabled) },
            onGetResourcePackOptionValues = { packId -> effectiveSettingsStore.effective.optionsForPack(packId) },
            onSetResourcePackOption = { packId, optionId, value -> packSettings.setSettingsResourcePackOption(packId, optionId, value) },
            onResetResourcePackOptions = { packId -> packSettings.resetSettingsResourcePackOptions(packId) },
            onImportResourcePackPath = { rawPath -> packSettings.importResourcePackPath(rawPath) },
            onExtractOriginalResourcePath = { rawPath -> packSettings.extractOriginalResourcePath(rawPath) },
            onMoveContentPack = { packId, delta -> packSettings.moveSettingsContentPack(packId, delta) },
            onSetContentPackEnabled = { packId, enabled -> packSettings.setSettingsContentPackEnabled(packId, enabled) },
            onImportContentPackPath = { rawPath -> packSettings.importContentPackPath(rawPath) },
            touchControlsProvider = { effectiveTouchControls },
            formFactorProvider = { effectiveDeviceFormFactor },
            soundSink = outGameSoundSink,
        ).also {
            it.isVisible = false
            stage.addActor(it)
            created += { it.close() }
        }
        outGameShell.createLateBridgeActors(
            skin = skin,
            stage = stage,
            alternateStartSeedPresent = alternateStartSeed != null,
            onOpenDevTestScenes = {
                testAndSandboxScreen.selectMode(TestSandboxMode.TEST_SCENES)
                openSettingsPage(StartupPage.DEVELOPMENT)
            },
            onRetryContentQualification = {
                launchCoordinator.resetContentQualification()
                launchCoordinator.refreshContentQualification()
                updateHud()
            },
            onOpenSetup = { showStartupPage(StartupPage.SETUP) },
            onNavigateBack = { appShell.handleBackKey(requireMainMenuExitConfirm = false) },
            onQuitApp = { Gdx.app.exit() },
            onStartMatch = { launchCoordinator.requestLoad() },
            onOpenResourcesTab = { openSettingsPage(StartupPage.RESOURCES) },
            onOpenContentTab = {
                if (testScenes.selected) {
                    testScenes.useCustomContent()
                    outGameShell.rootField.text = customRootText
                }
                openSettingsPage(StartupPage.CONTENT)
            },
            onOpenDevelopmentTab = { openSettingsPage(StartupPage.DEVELOPMENT) },
            onOpenSkirmishMapsTab = {
                openMapPicker(
                    currentMapId = skirmishMapState.selected?.path?.fileName?.toString()?.removeSuffix(".tmx")
                        ?: OutGameMapCatalog.defaultEntry().id,
                    filter = MapPickerFilter.SKIRMISH,
                ) { chosen ->
                    val tmx = chosen.tmxPath
                    if (tmx != null) {
                        skirmishMapState.select(tmx, packSettings.currentOriginalDirectory(), chosen.localizedTitle())
                        if (skirmishMapState.hasSelection && testScenes.selected) {
                            testScenes.useCustomContent()
                            outGameShell.rootField.text = customRootText
                        }
                        recordSkirmishMapChoiceEvidence()
                        launchCoordinator.loadError = null
                        outGameShell.invalidate()
                        updateHud()
                    }
                }
            },
        )
        outGameShell.visualPanel = visualState?.let { state ->
            VisualAssetSettingsPanel(
                state,
                skin,
                contentChoice = { testScenes.choice?.content ?: packState.choice() },
            ) {
                packSettings.onVisualPanelChanged(state, evidence)
            }.also { it.setBounds(150f, 114f, 660f, 440f); stage.addActor(it) }
        }
        outGameShell.packPanel = ContentPackPanel(packState, skin) {
            packSettings.onContentPackPanelChanged(evidence)
        }.also { it.setBounds(150f, 114f, 660f, 440f); stage.addActor(it) }
        val discoveredSandboxSeeds = buildList {
            testScenarioSeed?.let { add("Command Center" to it) }
            alternateStartSeed?.let { add("Modular Spider" to it) }
            cameraStartSeed?.let { add("Camera Demo" to it) }
        }
        outGameShell.skirmishMapPanel = SkirmishMapPanel(
            skirmishMapState,
            skin,
            originalDirectoryProvider = { packSettings.currentOriginalDirectory() },
            themeProvider = themeController.uiThemeProvider,
            sandboxPresetSeeds = discoveredSandboxSeeds,
            onSelectSandboxSeed = { seed ->
                testScenes.choose(seed)
                if (testScenes.selected) {
                    if (!outGameShell.rootField.isDisabled) customRootText = outGameShell.rootField.text
                    testScenes.choice?.let { outGameShell.rootField.text = it.root.toString() }
                }
            },
            onClearSandboxSeed = {
                if (testScenes.selected) {
                    testScenes.useCustomContent()
                    outGameShell.rootField.text = customRootText
                }
            },
            onChanged = {
                if (skirmishMapState.hasSelection && testScenes.selected) {
                    testScenes.useCustomContent()
                    outGameShell.rootField.text = customRootText
                }
                recordSkirmishMapChoiceEvidence()
                launchCoordinator.loadError = null
                outGameShell.invalidate()
                updateHud()
            },
            visualsProvider = { inGameScreen.activeVisuals ?: visualState?.latestPreparedAssets },
        ).also {
            it.setBounds(150f, 114f, 660f, 440f)
            stage.addActor(it)
            initialSkirmishMap?.let { preselected ->
                if (skirmishMapState.select(preselected, packSettings.currentOriginalDirectory())) {
                    launchCoordinator.lobbyExplicitMapChosen = true
                    skirmishMapState.selected?.let { sel ->
                        val entry = OutGameMapCatalog.findByIdOrPath(sel.path.toString())
                            ?: OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                        skirmishLobbyState.selectMapEntry(entry)
                        if (outGameShell.screensInitialized) skirmishLobbyScreen.syncControlsFromState()
                    }
                    it.refresh()
                }
            }
            if (!skirmishMapState.hasSelection && initialCatalogEntryOverride != null) {
                if (skirmishMapState.selectCatalog(initialCatalogEntryOverride)) {
                    it.refresh()
                }
            } else if (!skirmishMapState.hasSelection && initialCatalogSceneId != null) {
                if (skirmishMapState.selectCatalog(initialCatalogSceneId)) {
                    it.refresh()
                }
            }
        }
        outGameShell.testScenePanel = TestScenarioPanel(testScenes, testScenarioSeed, alternateStartSeed, cameraStartSeed, skin) {
            onTestSceneSelectionChanged()
        }.also { it.setBounds(150f, 114f, 660f, 440f); stage.addActor(it) }
    }

    private fun currentLobbyStatusMessage(): String? =
        launchCoordinator.loadError
            ?: skirmishMapState.error
            ?: packState.error
            ?: packState.compositionError
            ?: visualState?.error
            ?: (if (visualState?.canStart == false) visualState.operationLabel else null)

    private fun onTestSceneSelectionChanged() {
        if (visualState?.busy == true) visualState.cancel()
        if (testScenes.selected) {
            launchCoordinator.lobbyExplicitMapChosen = false
            skirmishMapState.clear()
            if (outGameShell.bridgeControlsInitialized && !outGameShell.rootField.isDisabled) {
                customRootText = outGameShell.rootField.text
            }
            testScenes.choice?.let { if (outGameShell.bridgeControlsInitialized) outGameShell.rootField.text = it.root.toString() }
        } else if (outGameShell.bridgeControlsInitialized) {
            outGameShell.rootField.text = customRootText
        }
        val selected = testScenes.choice
        evidence.record("test-scenario-choice") {
            mapOf(
                "selected" to testScenes.selected,
                "id" to selected?.id,
                "seed" to selected?.seed?.toString(),
                "inputRoot" to selected?.root?.toString(),
                "unitId" to selected?.content?.unitId,
                "error" to testScenes.error,
            )
        }
        launchCoordinator.loadError = null
        outGameShell.invalidate()
        if (presentationReady) updateHud()
    }

    private fun recordSkirmishMapChoiceEvidence() {
        evidence.record("skirmish-map-choice") {
            mapOf(
                "selected" to skirmishMapState.hasSelection,
                "path" to skirmishMapState.selected?.path?.toString(),
                "catalogSceneId" to skirmishMapState.selectedCatalog?.entry?.id,
                "displayName" to skirmishMapState.activeDisplayName,
                "error" to skirmishMapState.error,
            )
        }
    }

    fun setBuiltInTheme(themeId: BuiltInUiThemeId, persist: Boolean = true) {
        themeController.setBuiltInTheme(
            themeId = themeId,
            persist = persist,
            presentationReady = presentationReady,
            currentScale = uiMetrics.scale,
            stage = if (::stage.isInitialized) stage else null,
            skin = if (::skin.isInitialized) skin else null,
            preloadStringsProvider = { collectFontPreloadStrings() },
            onSettingsRefresh = {
                if (outGameShell.screensInitialized) {
                    settingsScreen.refreshPackLists()
                    if (settingsScreen.packOptionsModal.isOpen) {
                        settingsScreen.packOptionsModal.syncSelectionsFromStore()
                    }
                }
            },
            onInvalidated = {
                outGameShell.invalidate()
                if (presentationReady) updateHud()
            },
        )
    }

    fun setLanguage(language: UiLanguage, persist: Boolean = true) {
        UiStrings.currentLanguage = language
        if (persist) {
            userSettingsStore?.update { it.copy(language = language) }
        }
        outGameShell.invalidate()
        if (presentationReady) updateHud()
    }

    fun setUserScaleMultiplier(multiplier: Float, persist: Boolean = true) {
        themeController.setUserScaleMultiplier(multiplier, persist = persist) {
            if (presentationReady && Gdx.graphics != null) {
                resize(Gdx.graphics.width, Gdx.graphics.height)
            }
        }
    }

    private fun collectFontPreloadStrings(): List<String> = buildList {
        val activeSession = inGameScreen.session
        activeSession?.renderResources?.units?.keys?.forEach(::add)
        activeSession?.actionMenu?.let { menu ->
            menu.selectedTitle?.let(::add)
            menu.battleActions().forEach { add(it.title); add(it.hint) }
        }
        skirmishMapState.activeDisplayName?.let(::add)
    }

    private fun msgOrNull(raw: String?): String? = raw?.takeIf { it.isNotBlank() }

    private fun effectiveAudioVolumeMultiplier(): Float {
        val eff = effectiveSettingsStore.effective
        return if (eff.muted) 0f else (eff.masterVolume * eff.sfxVolume).coerceIn(0f, 1f)
    }

    private fun playOutGameBackKeySound(action: BackKeyAction) {
        when (action) {
            BackKeyAction.CLOSED_MODAL,
            BackKeyAction.POPPED_ROUTE,
            BackKeyAction.CANCELLED_LOADING -> uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
            BackKeyAction.PROMPTED_EXIT_CONFIRM -> uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
            BackKeyAction.NONE, BackKeyAction.EXIT_APP -> Unit
        }
    }

    private fun openInMatchSettings() {
        if (!inGameScreen.hasSession) return
        inGameScreen.closeConsoleAndCancelInputForModal(launchCoordinator.generation)
        cancelStageFocusAndDropdowns()
        inGameScreen.inMatchSettingsOpen = true
        if (outGameShell.screensInitialized) {
            settingsScreen.inMatchMode = true
            settingsScreen.syncControlsFromStore()
        }
        outGameShell.invalidate()
        if (presentationReady) updateHud()
    }

    private fun closeInMatchSettings() {
        if (!inGameScreen.inMatchSettingsOpen) return
        if (outGameShell.screensInitialized) {
            settingsScreen.dismissAllModals()
            settingsScreen.inMatchMode = false
        }
        inGameScreen.inMatchSettingsOpen = false
        outGameShell.invalidate()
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
        packSettings.setSettingsResourcePackOption(packId, optionId, value)
    }

    fun moveResourcePackForTest(packId: String, delta: Int) {
        packSettings.moveSettingsResourcePack(packId, delta)
    }

    fun reconcileSavedResourcePacksForTest() {
        packSettings.reconcileSavedResourcePacksOnStartup()
    }

    val currentVisualSelectionForTest: VisualAssetSelection?
        get() = visualState?.selection

    val currentVisualRowsForTest: List<ResourcePackMenuRow>
        get() = visualState?.rows.orEmpty()

    fun pollVisualStateForTest(): Boolean = packSettings.pollVisualStateForTest()

    private fun syncStartupPageFromShell(route: OutGameRoute) {
        if (route != OutGameRoute.MAP_PICKER && outGameShell.screensInitialized) {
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
            if (outGameShell.bridgeControlsInitialized) outGameShell.modeBox.hideList()
            outGameShell.packPanel?.closeLists()
            if (mapped == StartupPage.SETUP && outGameShell.screensInitialized) {
                skirmishLobbyScreen.syncControlsFromState()
            } else if (mapped == StartupPage.DEVELOPMENT && outGameShell.screensInitialized) {
                testAndSandboxScreen.syncControlsFromState()
            } else if ((mapped == StartupPage.RESOURCES || mapped == StartupPage.CONTENT) && outGameShell.screensInitialized) {
                settingsScreen.inMatchMode = false
                settingsScreen.syncControlsFromStore()
            }
            stage.cancelTouchFocus()
            stage.unfocusAll()
            outGameShell.invalidate()
            updateHud()
        }
    }

    internal fun navigateStartupPageForTest(pageName: String) {
        showStartupPage(StartupPage.valueOf(pageName))
    }

    internal fun cancelOrLeaveMatchForTest() {
        launchCoordinator.leaveMatch()
    }

    internal val currentLaunchOptionsForTest: SandboxOptions
        get() = launch.configuration.options

    internal val currentLaunchRootForTest: Path
        get() = launch.configuration.root

    internal val currentSelectedSkirmishMapPathForTest: Path?
        get() = skirmishMapState.selected?.path

    internal val currentSelectedCatalogIdForTest: String?
        get() = skirmishMapState.selectedCatalog?.entry?.id

    internal fun launchFromFreeSandboxForTest(config: SkirmishLaunchConfig = freeSandboxLobbyState.buildLaunchConfig()) {
        launchCoordinator.launchFromFreeSandbox(config)
    }

    internal fun syncOutGameMapCatalogDirectoriesForTest() {
        packSettings.syncOutGameMapCatalogDirectories()
    }

    internal fun recordSkirmishLaunchForTest(config: SkirmishLaunchConfig) {
        launchCoordinator.recordSkirmishLaunch(config)
    }

    internal fun selectTestSceneSeedForTest(seed: Path) {
        testScenes.choose(seed)
        if (testScenes.selected) {
            launchCoordinator.lobbyExplicitMapChosen = false
            skirmishMapState.clear()
        }
    }

    internal fun markLobbyExplicitMapChosenForTest(entry: MapPickerEntry) {
        launchCoordinator.lobbyExplicitMapChosen = true
        skirmishLobbyState.selectMapEntry(entry)
    }

    internal fun prepareSkirmishLobbyLaunchOptionsForTest(
        config: SkirmishLaunchConfig = skirmishLobbyState.buildLaunchConfig(),
    ): Boolean = launchCoordinator.prepareSkirmishLobbyLaunchOptions(config)

    private fun showStartupPage(value: StartupPage) {
        if (launchCoordinator.loading || inGameScreen.hasSession) return
        if (outGameShell.bridgeControlsInitialized) outGameShell.modeBox.hideList()
        outGameShell.packPanel?.closeLists()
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
        if (value != StartupPage.MAPS && outGameShell.screensInitialized) {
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
            outGameShell.invalidate()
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

    override fun render() {
        if (!presentationReady || disposed) return
        launchCoordinator.refreshContentQualification()
        launchCoordinator.stepLoadingAndPollActivation(
            deltaSeconds = Gdx.graphics.deltaTime,
            viewport = viewport,
            battlefieldWidth = battlefieldWidth,
            battlefieldHeight = battlefieldHeight,
        )

        val profilingMatchFrame = inGameScreen.stepSimulation(paused, launchCoordinator.loading, launchCoordinator.generation)
        val hudPrepStart = if (profilingMatchFrame) System.nanoTime() else 0L
        updateHud()
        if (profilingMatchFrame) hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_HUD, System.nanoTime() - hudPrepStart)

        val frameDt = Gdx.graphics.deltaTime.coerceAtLeast(0f)
        themeController.pollFontRebuild(
            frameDt = frameDt,
            stage = if (::stage.isInitialized) stage else null,
            skin = if (::skin.isInitialized) skin else null,
            preloadStringsProvider = { collectFontPreloadStrings() },
        )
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

        launchCoordinator.loadingDrawn = launchCoordinator.loading
        recordPostFrameEvidence(System.nanoTime())
    }

    private fun recordPostFrameEvidence(drawnNanos: Long) {
        val current = inGameScreen.session
        val isLoading = launchCoordinator.loading
        val activeGen = launchCoordinator.generation
        if (current == null && !isLoading && launch.canEdit && outGameShell.screensInitialized && outGameShell.bridgeControlsInitialized) {
            val lobbyActive = startupPage == StartupPage.SETUP && skirmishLobbyScreen.isVisible
            val sandboxActive = startupPage == StartupPage.DEVELOPMENT && testAndSandboxScreen.isVisible
            val startActor: Actor = when {
                lobbyActive -> skirmishLobbyScreen.startMatchButton
                sandboxActive -> testAndSandboxScreen.primaryLaunchButton
                else -> outGameShell.startButton
            }
            val available = when {
                lobbyActive -> skirmishLobbyScreen.startMatchButton.isVisible && skirmishLobbyScreen.startMatchButton.enabled
                sandboxActive -> testAndSandboxScreen.primaryLaunchButton.isVisible && testAndSandboxScreen.primaryLaunchButton.enabled
                else -> outGameShell.startButton.isVisible && !outGameShell.startButton.isDisabled
            }
            if (!menuDrawn) {
                menuEpoch++
                evidence.record("startup-menu-drawn") {
                    mapOf(
                        "menuEpoch" to menuEpoch, "drawnNanos" to drawnNanos,
                        "canStart" to available, "visualBusy" to visualState?.busy,
                        "boundary" to "Stage draw submitted; native pixels are separate evidence",
                    )
                }
                menuDrawn = true
                lastStartAvailable = null
            }
            if (lastStartAvailable != available) {
                val stageBottomLeft = startActor.localToStageCoordinates(Vector2(0f, 0f))
                evidence.record("start-availability") {
                    mapOf(
                        "menuEpoch" to menuEpoch, "drawnNanos" to drawnNanos,
                        "canStart" to available, "visualBusy" to visualState?.busy,
                        "actionId" to "start-match",
                        "bounds" to mapOf(
                            "x" to stageBottomLeft.x, "y" to stageBottomLeft.y,
                            "width" to startActor.width, "height" to startActor.height,
                        ),
                    )
                }
                lastStartAvailable = available
            }
        } else if (current != null && !isLoading && firstDrawnGeneration != activeGen) {
            evidence.record("load-first-frame-drawn") {
                mapOf(
                    "generation" to activeGen, "drawnNanos" to drawnNanos,
                    "boundary" to "World and Stage draw submitted; native pixels/input receipts are separate evidence",
                )
            }
            firstDrawnGeneration = activeGen
        }
        recordDrawnActions(drawnNanos)
    }

    private fun recordDrawnActions(drawnNanos: Long) {
        if (evidence === ClientEvidence.NONE) return
        val current = inGameScreen.session
        val entries = mutableListOf<DrawnAction>()
        outGameShell.collectDrawnActions(
            entries = entries,
            currentSession = current,
            loading = launchCoordinator.loading,
            development = development,
        )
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
        val selectedTypes = if (current != null && selected.isNotEmpty()) {
            buildMap(selected.size) {
                for (id in selected) {
                    current.unitById(id)?.typeId?.let { put(id, it) }
                }
            }
        } else {
            emptyMap()
        }
        val frame = ActionLayoutFrame(
            inputGeneration, current?.selectionRevision ?: 0, selected.toList(),
            selectedTypes,
            menuEpoch,
            mapOf(
                "width" to Gdx.graphics.width, "height" to Gdx.graphics.height,
                "screenX" to viewport.screenX, "screenY" to viewport.screenY,
                "screenWidth" to viewport.screenWidth, "screenHeight" to viewport.screenHeight,
            ),
            projection, viewport.worldWidth, viewport.worldHeight,
        )
        drawnActionLayout.afterDraw(stage.root, frame, entries, drawnNanos)?.let { layoutFields ->
            evidence.record("action-layout") { layoutFields }
        }
    }

    private fun updateHud() {
        if (!presentationReady) return
        val current = inGameScreen.session
        val prepStatus = visualState?.preparationStatus
        if (prepStatus != null && prepStatus != lastReportedPreparationStatus) {
            lastReportedPreparationStatus = prepStatus
            evidence.record("resource-preparation-stage") {
                mapOf(
                    "generation" to launchCoordinator.generation, "stage" to prepStatus,
                    "scope" to if (launchCoordinator.loading) "match-load" else "menu-preparation",
                )
            }
        } else if (prepStatus == null) {
            lastReportedPreparationStatus = null
        }

        val shellPage = when (startupPage) {
            StartupPage.HOME -> OutGameShellModule.Page.HOME
            StartupPage.SETUP -> OutGameShellModule.Page.SETUP
            StartupPage.CONTENT -> OutGameShellModule.Page.CONTENT
            StartupPage.RESOURCES -> OutGameShellModule.Page.RESOURCES
            StartupPage.DEVELOPMENT -> OutGameShellModule.Page.DEVELOPMENT
            StartupPage.MAPS -> OutGameShellModule.Page.MAPS
        }
        outGameShell.syncIfNeeded(
            stage = stage,
            stageWidth = viewport.worldWidth,
            stageHeight = viewport.worldHeight,
            currentSession = current,
            inMatchSettingsOpen = inGameScreen.inMatchSettingsOpen,
            canEdit = launch.canEdit,
            loading = launchCoordinator.loading,
            preparationStatus = prepStatus,
            loadError = launchCoordinator.loadError,
            language = UiStrings.currentLanguage,
            page = shellPage,
            themeIdentity = System.identityHashCode(themeController.activeUiTheme),
            fontsIdentity = System.identityHashCode(themeController.fontSet),
            touchControls = effectiveTouchControls,
            development = development,
            evidenceEnabled = evidence !== ClientEvidence.NONE,
            testScenes = testScenes,
            packState = packState,
            visualState = visualState,
            skirmishMapState = skirmishMapState,
            qualifiedFailureMessage = launchCoordinator.qualifiedFailureMessage,
            checkingContentInFlight = launchCoordinator.checkingContentInFlight,
            canStartMatch = launchCoordinator.canStartMatch(),
            deviceFormFactor = effectiveDeviceFormFactor,
        )
        inGameScreen.syncHud(
            stageWidth = viewport.worldWidth,
            stageHeight = viewport.worldHeight,
        )
    }

    fun setCameraForAutomation(centerX: Double, centerY: Double, zoom: Double? = null): Map<String, Any?> =
        inGameScreen.setCameraForAutomation(centerX, centerY, zoom)

    fun beginGlobalBlueprintPlacementForAutomation(typeId: String): Boolean =
        inGameScreen.beginGlobalBlueprintPlacementForAutomation(typeId)

    fun pushMessageFeedForAutomation(bodyText: String, worldPos: com.rustedwarfare.reforge.core.sim.Position? = null) {
        inGameScreen.pushMessageFeedForAutomation(bodyText, worldPos)
    }

    fun worldToScreenForAutomation(worldX: Double, worldY: Double): Pair<Int, Int>? =
        inGameScreen.worldToScreenForAutomation(worldX, worldY)

    val activeMatchSession: SandboxSession?
        get() = inGameScreen.session

    fun resetHudPerfCounters() {
        inGameScreen.resetHudPerfCountersForTest()
    }

    fun hudPerfCounters(): Map<String, Long> = mapOf(
        "hudLayoutRecomputes" to (if (inGameScreen.hasSession) inGameScreen.hudOverlay.layoutRecomputeCountForTest else 0L),
        "actionLayoutRecomputes" to (if (inGameScreen.hasSession) inGameScreen.hudActionPanel.layoutRecomputeCountForTest else 0L),
        "tooltipConstructions" to HudActionTooltipModel.constructedCountForTest,
        "toFrontCalls" to inGameScreen.toFrontCallCountForTest,
        "outGameSyncs" to outGameShell.syncRecomputeCountForTest,
    )

    fun pushMatchFeedEntry(
        bodyText: String,
        category: MatchFeedCategory,
        worldJump: com.rustedwarfare.reforge.core.sim.Position? = null,
        isAlert: Boolean = false,
        language: UiLanguage = UiStrings.currentLanguage,
    ) {
        val stepIdx = inGameScreen.session?.observation?.stepIndex ?: 0L
        inGameScreen.messageStreamState.pushEntry(
            stepIndex = stepIdx,
            bodyText = bodyText,
            category = category,
            worldJump = worldJump,
            isAlert = isAlert,
            language = language,
        )
    }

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
            if (current == null && outGameShell.screensInitialized && outGameShell.bridgeControlsInitialized) {
                val mainMenuActive = appShell.currentRoute == OutGameRoute.MAIN_MENU && mainMenuScreen.isVisible
                val lobbyActive = startupPage == StartupPage.SETUP && skirmishLobbyScreen.isVisible
                val sandboxActive = startupPage == StartupPage.DEVELOPMENT && testAndSandboxScreen.isVisible
                when {
                    mainMenuActive -> {
                        for (da in mainMenuScreen.drawnActions()) {
                            if (da.button != "left") continue
                            registerActor(da.actionId, da.actor, da.enabled)
                        }
                    }
                    lobbyActive -> {
                        for (da in skirmishLobbyScreen.drawnActions()) {
                            if (da.actionId == "start-match" || da.button != "left") continue
                            registerActor(da.actionId, da.actor, da.enabled)
                        }
                        registerActor(
                            "start-match",
                            skirmishLobbyScreen.startMatchButton,
                            skirmishLobbyScreen.startMatchButton.enabled && launchCoordinator.canStartFromSkirmishLobby(),
                        )
                    }
                    sandboxActive -> {
                        for (da in testAndSandboxScreen.drawnActions()) {
                            if (da.actionId == "start-match" || da.button != "left") continue
                            registerActor(da.actionId, da.actor, da.enabled)
                        }
                        registerActor(
                            "start-match",
                            testAndSandboxScreen.primaryLaunchButton,
                            testAndSandboxScreen.primaryLaunchButton.enabled,
                        )
                    }
                    appShell.currentRoute == OutGameRoute.SETTINGS && settingsScreen.isVisible -> {
                        for (da in settingsScreen.drawnActions()) {
                            if (da.button != "left") continue
                            registerActor(da.actionId, da.actor, da.enabled)
                        }
                    }
                    else -> registerActor("start-match", outGameShell.startButton, !outGameShell.startButton.isDisabled && launchCoordinator.canStartMatch())
                }
            }
            inGameScreen.registerAutomationButtons(::registerActor)
        }
        val inGameSnap = inGameScreen.buildAutomationSnapshot(presentationReady, viewport, battlefieldWidth, battlefieldHeight)
        val lobbyCanStart = startupPage == StartupPage.SETUP && outGameShell.screensInitialized && skirmishLobbyScreen.isVisible &&
            skirmishLobbyScreen.startMatchButton.enabled && launchCoordinator.canStartFromSkirmishLobby()
        val legacyCanStart = outGameShell.bridgeControlsInitialized && outGameShell.startButton.isVisible &&
            !outGameShell.startButton.isDisabled && launchCoordinator.canStartMatch()
        return mapOf(
            "canStart" to (current == null && !launchCoordinator.loading && (lobbyCanStart || legacyCanStart)),
            "visualBusy" to (visualState?.busy == true),
            "loading" to launchCoordinator.loading,
            "hasSession" to inGameSnap["hasSession"],
            "loadError" to launchCoordinator.loadError,
            "startupNotice" to (if (outGameShell.bridgeControlsInitialized) outGameShell.startupStatus.text.toString().takeIf { it.isNotEmpty() } else null),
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
            "commandConsoleOpen" to inGameSnap["commandConsoleOpen"],
            "effectiveDeveloperMode" to inGameSnap["effectiveDeveloperMode"],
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
            uiMetrics = UiScale.metricsFromDensity(
                width,
                height,
                effectiveTouchControls,
                ppc,
                ppi,
                themeController.userScaleMultiplier,
                formFactor = effectiveDeviceFormFactor,
            )
            recomputeDisplaySafeInsets()
            viewport.unitsPerPixel = 1f / uiMetrics.scale
            viewport.update(width, height, true)
            battlefieldCamera.setToOrtho(false, viewport.worldWidth, viewport.worldHeight)
            themeController.onScaleChanged(uiMetrics.scale)
        } else {
            viewport.update(width, height, true)
        }
        inGameScreen.onResize(viewport, battlefieldWidth, battlefieldHeight)
        if (presentationReady) {
            outGameShell.invalidate()
            updateHud()
        }
        evidence.record("resize") {
            mapOf(
                "width" to width, "height" to height,
                "uiScale" to uiMetrics.scale, "logicalWidth" to uiMetrics.logicalWidth, "logicalHeight" to uiMetrics.logicalHeight,
                "screenX" to viewport.screenX, "screenY" to viewport.screenY,
                "screenWidth" to viewport.screenWidth, "screenHeight" to viewport.screenHeight,
            )
        }
    }

    override fun pause() {
        if (disposed) return
        paused = true
        inGameScreen.onPause(launchCoordinator.generation)
        cancelStageFocusAndDropdowns()
        if (isAndroidPlatform) {
            releasePresentation()
        }
        evidence.record("pause") { emptyMap() }
    }

    override fun resume() {
        if (disposed) return
        try {
            inGameScreen.activeVisuals?.verify()
        } catch (failure: Exception) {
            paused = true
            launchCoordinator.visualRecoveryFailed = true
            launchCoordinator.loadError = failure.message ?: failure.toString()
            evidence.recordFailure("visual-assets-recovery-failed", failure)
            updateHud()
            return
        }
        if (launchCoordinator.visualRecoveryFailed) {
            launchCoordinator.visualRecoveryFailed = false
            launchCoordinator.loadError = null
            updateHud()
        }
        if (isAndroidPlatform && !presentationReady) {
            try {
                createPresentation()
                inGameScreen.recreateTouchGraphicsAfterResume(
                    originalDirectory = packSettings.currentOriginalDirectory(),
                    activeRoot = launchCoordinator.activeRoot,
                    activeUiTheme = themeController.activeUiTheme,
                    viewport = viewport,
                    battlefieldWidth = battlefieldWidth,
                    battlefieldHeight = battlefieldHeight,
                )
                updateHud()
            } catch (failure: Exception) {
                preserveFailure(failure) { launchCoordinator.leaveMatch() }
                preserveFailure(failure) { releasePresentation() }
                preserveFailure(failure) { launchCoordinator.failLoad(failure) }
                throw failure
            }
        }
        try {
            inGameScreen.ensureSoundsAfterResume(launchCoordinator.generation)
        } catch (failure: Exception) {
            paused = true
            launchCoordinator.loadError = failure.message ?: failure.toString()
            evidence.recordFailure("sound-recovery-failed", failure)
            updateHud()
            return
        }
        paused = false
        inGameScreen.onResumed(launchCoordinator.generation)
        evidence.record("resume") { emptyMap() }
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
        val closingThemeRes = themeController.detachPresentationResources()
        val closingControlIcons = outGameControlIcons
        outGameControlIcons = null
        val closingVisualPanel = outGameShell.visualPanel
        val closingPackPanel = outGameShell.packPanel
        val closingTestScenePanel = outGameShell.testScenePanel
        val closingSkirmishMapPanel = outGameShell.skirmishMapPanel
        outGameShell.resetForPresentationDispose()
        listOf<() -> Unit>(
            { closingGraphics?.close() },
            { closingThemeRes.commandIcons?.close() },
            { closingControlIcons?.close() },
            { if (outGameShell.screensInitialized) outGameShell.dynamicMapBackdrop.close() },
            { if (outGameShell.screensInitialized) mainMenuScreen.close() },
            { if (outGameShell.screensInitialized) mapPickerScreen.close() },
            { if (outGameShell.screensInitialized) skirmishLobbyScreen.close() },
            { if (outGameShell.screensInitialized) testAndSandboxScreen.close() },
            { if (outGameShell.screensInitialized) matchLoadingScreen.close() },
            { if (outGameShell.screensInitialized) settingsScreen.close() },
            { closingVisualPanel?.close() },
            { closingPackPanel?.close() },
            { closingTestScenePanel?.close() },
            { closingSkirmishMapPanel?.close() },
            { stage.dispose() },
            {
                if (::skin.isInitialized && skin.has("default-font", BitmapFont::class.java)) {
                    skin.remove("default-font", BitmapFont::class.java)
                }
                skin.dispose()
            },
            { closingThemeRes.fontSet?.close() },
            { closingThemeRes.fallbackFont?.dispose() },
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
        evidence.record("presentation-released") { emptyMap() }
    }

    private fun cancelStageFocusAndDropdowns() {
        if (::stage.isInitialized) {
            UnifiedDropdown.closeAllOpenDropdowns(stage)
            stage.cancelTouchFocus()
            stage.unfocusAll()
        }
    }

    private fun cancelInput() {
        inGameScreen.cancelInput(launchCoordinator.generation)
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
            { launchCoordinator.leaveMatch() },
            { launchCoordinator.close() },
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
        evidence.record("application-disposed") { emptyMap() }
    }
}

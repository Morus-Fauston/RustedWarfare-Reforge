package com.rustedwarfare.reforge.client

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommand
import com.rustedwarfare.reforge.core.sim.SandboxCommandReceipt
import com.rustedwarfare.reforge.core.sim.ScenarioCatalogEntry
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
    private val initialCatalogEntryOverride: ScenarioCatalogEntry? = null,
) : ApplicationAdapter() {
    internal enum class StartupPage { HOME, SETUP, CONTENT, RESOURCES, DEVELOPMENT, MAPS }

    internal val clientEvidence: ClientEvidence get() = evidence
    internal val developmentFlag: Boolean get() = development
    internal val initialContentFlag: Boolean get() = initialContent
    internal val selectDefaultTestScenarioFlag: Boolean get() = selectDefaultTestScenario
    internal val testScenarioSeedPath: Path? get() = testScenarioSeed
    internal val alternateStartSeedPath: Path? get() = alternateStartSeed
    internal val cameraStartSeedPath: Path? get() = cameraStartSeed
    internal val initialSkirmishMapPath: Path? get() = initialSkirmishMap
    internal val initialCatalogSceneIdValue: String? get() = initialCatalogSceneId
    internal val initialCatalogEntryOverrideValue: ScenarioCatalogEntry? get() = initialCatalogEntryOverride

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
     * Runtime effective touch-controls flag: separates static [isAndroidPlatform] from live input
     * mode (`AUTO` / `FORCE_TOUCH` / `FORCE_DESKTOP`) so attaching an external mouse/keyboard on
     * Android immediately hides touch UI.
     */
    val effectiveTouchControls: Boolean
        get() = effectiveSettingsStore.effective.inputControlMode.resolveTouchControls(
            isAndroidPlatform = isAndroidPlatform,
            hasExternalPointerOrKeyboard = externalPointerOrKeyboardConnected,
        )

    /** Runtime effective screen form factor (`DESKTOP`, `TABLET`, or `PHONE`). */
    val effectiveDeviceFormFactor: DeviceFormFactor
        get() = if (!effectiveTouchControls) DeviceFormFactor.DESKTOP else platformDeviceFormFactor

    /** Thread-safe hook invoked by Android host on launch and configuration changes (foldables). */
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

    /** Thread-safe hook invoked by Android host with raw physical cutout and corner radii. */
    fun setRawDisplayInsetsPx(raw: RawDisplayInsetsPx) {
        if (rawDisplayInsetsPx == raw) return
        rawDisplayInsetsPx = raw
        val nextSafe = recomputeDisplaySafeInsets()
        if (presentationReady && nextSafe && inGameScreen.hasSession) {
            inGameScreen.onResize(viewport, battlefieldWidth, battlefieldHeight)
            updateHud()
        }
    }

    internal fun recomputeDisplaySafeInsets(): Boolean {
        val next = if (effectiveSettingsStore.effective.displaySafeAreaAvoidance) {
            DisplaySafeInsets.fromPhysicalPixels(rawDisplayInsetsPx, uiMetrics.scale)
        } else {
            DisplaySafeInsets.ZERO
        }
        if (next == displaySafeInsets) return false
        displaySafeInsets = next
        return true
    }

    internal var lastObservedTouchControls: Boolean? = null

    internal fun cleanupInputStateOnControlModeSwitch() {
        inGameScreen.clearTouchPreviewIfReady()
        cancelStageFocusAndDropdowns()
        if (::stage.isInitialized) {
            stage.mouseMoved(-9999, -9999)
            stage.act(0f)
        }
    }

    /** Thread-safe hook invoked by Android host on live input event-source transitions or device detach. */
    fun setExternalPointerOrKeyboardConnected(connected: Boolean) {
        if (externalPointerOrKeyboardConnected == connected) {
            if (lastObservedTouchControls == null) lastObservedTouchControls = effectiveTouchControls
            return
        }
        val prevEffective = effectiveTouchControls
        externalPointerOrKeyboardConnected = connected
        val nextEffective = effectiveTouchControls
        lastObservedTouchControls = nextEffective
        if (prevEffective != nextEffective) {
            cleanupInputStateOnControlModeSwitch()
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

    internal lateinit var batch: SpriteBatch
    internal lateinit var shapes: ShapeRenderer
    internal lateinit var skin: Skin
    internal lateinit var stage: Stage
    internal fun isStageInitialized(): Boolean = ::stage.isInitialized
    internal fun isSkinInitialized(): Boolean = ::skin.isInitialized

    internal var ephemeralSettingsDir: Path? = null
    internal val effectiveSettingsStore: UserSettingsStore by lazy {
        userSettingsStore ?: run {
            val dir = Files.createTempDirectory("rwre-ephemeral-settings-").toAbsolutePath().normalize()
            ephemeralSettingsDir = dir
            UserSettingsStore(dir.resolve("settings.json"))
        }
    }

    internal val visualState = visualSettings?.let {
        VisualAssetSettingsSession(it, userSettingsStore?.effective?.allEffectivePackOptions().orEmpty())
    }
    internal val packState = ContentPackSelectionSession()
    internal var outGameControlIcons: OutGameControlIcons? = null

    internal val hotspotProfiler = LiveHotspotProfiler()
    internal val outGameShell = OutGameShellModule()
    internal val uiAudio: ClientUiAudioRouter = ClientUiAudioRouter(
        soundFactory = soundFactory,
        effectiveVolumeProvider = { effectiveAudioVolumeMultiplier() },
        evidence = evidence,
    )
    internal val outGameSoundSink: UiSoundSink = uiAudio.asSoundSink()

    internal val viewport = ScreenViewport()
    internal val battlefieldCamera = OrthographicCamera()
    internal val battlefieldWidth: Float get() = battlefieldCamera.viewportWidth.takeIf { it > 0f } ?: viewport.worldWidth
    internal val battlefieldHeight: Float get() = battlefieldCamera.viewportHeight.takeIf { it > 0f } ?: viewport.worldHeight

    internal var paused = false
    internal var presentationReady = false
    private var disposed = false
    internal var menuDrawn = false
    internal var menuEpoch = 0L
    internal var lastStartAvailable: Boolean? = null
    internal var firstDrawnGeneration: Long? = null
    internal var lastReportedPreparationStatus: String? = null
    internal val drawnActionLayout = DrawnActionLayout()

    val skirmishLobbyState: SkirmishLobbyState = SkirmishLobbyState()
    val freeSandboxLobbyState: SkirmishLobbyState = SkirmishLobbyState(freeSandboxMode = true)
    internal val testScenes = TestScenarioMenu().apply {
        if (development && selectDefaultTestScenario) choose(requireNotNull(testScenarioSeed))
    }
    internal val skirmishMapState = SkirmishMapSelectionState()
    internal var customRootText = if (initialContent) initialRoot.toAbsolutePath().normalize().toString() else ""
    internal val launch = SandboxLaunchState(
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
        override fun updateUserSettings(transform: (UserSettings) -> UserSettings) {
            effectiveSettingsStore.update(transform)
        }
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

    internal val themeController = ClientThemeAndFontController(
        userSettingsStore = userSettingsStore,
        effectiveSettingsStoreProvider = { effectiveSettingsStore },
        visualState = visualState,
        initialUiThemePacks = initialUiThemePacks,
        activeVisualsProvider = { inGameScreen.activeVisuals },
    )

    internal var uiMetrics: UiMetrics =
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

    internal var startupPage = if (openSetup) StartupPage.SETUP else StartupPage.HOME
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

    internal val launchCoordinator: MatchLaunchCoordinator = MatchLaunchCoordinator(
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

    internal val packSettings: PackSettingsController = PackSettingsController(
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

    internal val outGameFactory = BootstrapOutGameFactory(this)
    private val evidenceAndAutomation = BootstrapEvidenceAndAutomation(this)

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
        evidenceAndAutomation.createPresentation()
        updateHud()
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

    internal fun collectFontPreloadStrings(): List<String> = buildList {
        val activeSession = inGameScreen.session
        activeSession?.renderResources?.units?.keys?.forEach(::add)
        activeSession?.actionMenu?.let { menu ->
            menu.selectedTitle?.let(::add)
            menu.battleActions().forEach { add(it.title); add(it.hint) }
        }
        skirmishMapState.activeDisplayName?.let(::add)
    }

    private fun effectiveAudioVolumeMultiplier(): Float {
        val eff = effectiveSettingsStore.effective
        return if (eff.muted) 0f else (eff.masterVolume * eff.sfxVolume).coerceIn(0f, 1f)
    }

    internal fun playOutGameBackKeySound(action: BackKeyAction) {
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

    internal fun closeInMatchSettings() {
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

    internal fun showStartupPage(value: StartupPage) {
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
    ) = outGameFactory.openMapPicker(currentMapId, filter, onMapSelected)

    internal fun openSettingsPage(value: StartupPage) {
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
        evidenceAndAutomation.recordPostFrameEvidence(System.nanoTime())
    }

    internal fun updateHud() {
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

    fun pushMessageFeedForAutomation(bodyText: String, worldPos: Position? = null) {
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
        worldJump: Position? = null,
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

    fun automationStatus(): Map<String, Any?> = evidenceAndAutomation.automationStatus()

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
            evidenceAndAutomation.releasePresentation()
        }
        evidence.record("pause") { emptyMap() }
    }

    override fun resume() {
        if (disposed) return
        evidenceAndAutomation.resumeHost()
    }

    fun destroyPausedHost() {
        check(!presentationReady || disposed) { "Release presentation on the GL thread before Android host destruction" }
        dispose()
    }

    private fun cancelStageFocusAndDropdowns() {
        if (::stage.isInitialized) {
            UnifiedDropdown.closeAllOpenDropdowns(stage)
            stage.cancelTouchFocus()
            stage.unfocusAll()
        }
    }

    internal fun cancelInput() {
        inGameScreen.cancelInput(launchCoordinator.generation)
        cancelStageFocusAndDropdowns()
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
            { evidenceAndAutomation.releasePresentation() },
            { inGameScreen.closeUiAudioFinal() },
            { evidenceAndAutomation.cleanupEphemeralSettingsDir() },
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

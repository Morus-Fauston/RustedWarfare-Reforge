package com.rustedwarfare.reforge.client
import com.rustedwarfare.reforge.client.save.*

import com.badlogic.gdx.ApplicationAdapter
import com.rustedwarfare.reforge.client.render.FrameGlCounters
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
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Thin application shell coordinating out-of-game screens ([AppShell], [OutGameShellModule]),
 * theme & font lifecycle ([ClientThemeAndFontController]), pack settings ([PackSettingsController]),
 * asynchronous match launch ([MatchLaunchCoordinator]), and the in-game host ([InGameMatchScreen]).
 */
class BootstrapScreen(
    private val initialRoot: Path = Paths.get("SimulationTest/public/inputs/content-movement-knowledge/P001-移动沙盒输入"),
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
    memoryTelemetry: RuntimeMemoryTelemetry? = null,
    internal val diagnosticsDirectory: Path? = null,
    private var initialReplay: Path? = null,
    internal val environment: Environment = desktopEnvironment(),
    benchmarkPack: () -> ContentPackChoice = ::builtInSavePack,
) : ApplicationAdapter() {
    class Environment(os: String, device: String, chip: String) {
        val osVersion = cleanHardwareText(os)
        val deviceModel = cleanHardwareText(device)
        val socModel = cleanHardwareText(chip)
        companion object {
            fun isBundleName(name: String): Boolean = DiagnosticNames.matches(name)
        }
    }

    class StartupTransition(chinese: Boolean) : AutoCloseable {
        private val renderer = StartupTransitionRenderer(chinese)
        fun draw(failed: Boolean) = renderer.draw(failed)
        override fun close() = renderer.close()
    }
    internal enum class StartupPage { HOME, SETUP, CONTENT, RESOURCES, DEVELOPMENT, MAPS }

    internal val clientEvidence: ClientEvidence get() = evidence
    internal val developmentFlag: Boolean get() = development
    internal val soundFactoryForHost: PlaybackSoundFactory get() = soundFactory
    internal val hotspotSummaryPathForHost: Path? get() = hotspotSummaryPath
    internal val initialContentFlag: Boolean get() = initialContent
    internal val selectDefaultTestScenarioFlag: Boolean get() = selectDefaultTestScenario
    internal val testScenarioSeedPath: Path? get() = testScenarioSeed
    internal val alternateStartSeedPath: Path? get() = alternateStartSeed
    internal val cameraStartSeedPath: Path? get() = cameraStartSeed
    internal val initialSkirmishMapPath: Path? get() = initialSkirmishMap
    internal val initialCatalogSceneIdValue: String? get() = initialCatalogSceneId
    internal val initialCatalogEntryOverrideValue: ScenarioCatalogEntry? get() = initialCatalogEntryOverride

    internal val displayInput = BootstrapDisplayAndInputController(this)
    internal val bgmController = ClientBgmController(musicFactory = GdxPlaybackMusicFactory)
    private var lastMusicContent: com.rustedwarfare.reforge.core.content.LoadedContentSet? = null
    private var lastBgmCatalogSignature: Pair<List<String>, Map<String, String>>? = null

    internal val platformDeviceFormFactor: DeviceFormFactor get() = displayInput.platformDeviceFormFactor
    internal val activeDisplaySafeInsets: DisplaySafeInsets get() = displayInput.activeDisplaySafeInsets
    internal val displaySafeInsets: DisplaySafeInsets get() = displayInput.displaySafeInsets

    val effectiveTouchControls: Boolean get() = displayInput.effectiveTouchControls
    val effectiveDeviceFormFactor: DeviceFormFactor get() = displayInput.effectiveDeviceFormFactor

    fun setPlatformDeviceFormFactor(factor: DeviceFormFactor) = displayInput.setPlatformDeviceFormFactor(factor)
    fun setRawDisplayInsetsPx(raw: RawDisplayInsetsPx) = displayInput.setRawDisplayInsetsPx(raw)
    internal fun recomputeDisplaySafeInsets(): Boolean = displayInput.recomputeDisplaySafeInsets()

    internal var lastObservedTouchControls: Boolean?
        get() = displayInput.lastObservedTouchControls
        set(value) { displayInput.lastObservedTouchControls = value }

    internal fun cleanupInputStateOnControlModeSwitch() = displayInput.cleanupInputStateOnControlModeSwitch()
    fun setExternalPointerOrKeyboardConnected(connected: Boolean) = displayInput.setExternalPointerOrKeyboardConnected(connected)

    internal lateinit var batch: SpriteBatch
    internal lateinit var shapes: ShapeRenderer
    internal lateinit var skin: Skin
    internal lateinit var stage: Stage
    internal fun isStageInitialized(): Boolean = ::stage.isInitialized
    internal fun isSkinInitialized(): Boolean = ::skin.isInitialized
    internal fun hasExternalSettingsStore(): Boolean = userSettingsStore != null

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
    var chooseExternalFile: () -> Unit = {}
    internal val imports = BootstrapImports(this, visualSettings)
    /** The import worker opens streams without exposing platform URIs or paths to pack readers. */
    class ExternalDocument(
        val name: String, val open: () -> java.io.InputStream, val thumbnail: (() -> java.io.InputStream?)? = null,
    )
    fun receiveExternalFile(open: () -> ExternalDocument) = imports.enqueue(open)

    internal val encyclopedia = UnitEncyclopediaScreen(this)
    internal val safeRecovery = SafeRecoveryModal(this)
    internal val offline = OfflineDiagnostics(this)
    var openLogDirectory: ((Path) -> Unit)? = null
    fun logException(error: Throwable) = offline.failure(error)
    internal val packState = ContentPackSelectionSession()
    internal var outGameControlIcons: OutGameControlIcons? = null

    internal val hotspotProfiler = memoryTelemetry?.let { LiveHotspotProfiler(telemetry = it) } ?: LiveHotspotProfiler()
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

    internal val skirmishLobbyState: SkirmishLobbyState = SkirmishLobbyState()
    internal val freeSandboxLobbyState: SkirmishLobbyState = SkirmishLobbyState(freeSandboxMode = true)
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

    internal val hostPort: ClientHostPort = BootstrapHostPortAdapter(
        screen = this,
        effectiveAudioVolumeProvider = { effectiveAudioVolumeMultiplier() },
        onOpenInMatchSettings = { openInMatchSettings() },
    )

    internal val inGameScreen = InGameMatchScreen(hostPort).also { game ->
        game.exportRecording = {
            replayAction(true)
            exportNotice != null
        }
        game.watchCurrentMatchReplay = { watchCurrentMatchReplay() }
    }
    internal val saveControls = SaveControls(this).also { inGameScreen.saveControls = it }
    internal val replayControls = com.rustedwarfare.reforge.client.replay.ReplayManagerControls(this)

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

    internal val mainMenuScreen: MainMenuScreen get() = outGameShell.mainMenuScreen
    internal val mapPickerScreen: MapPickerScreen get() = outGameShell.mapPickerScreen
    internal val skirmishLobbyScreen: SkirmishLobbyScreen get() = outGameShell.skirmishLobbyScreen
    internal val testAndSandboxScreen: TestAndSandboxScreen get() = outGameShell.testAndSandboxScreen
    internal val matchLoadingScreen: MatchLoadingScreen get() = outGameShell.matchLoadingScreen
    internal val settingsScreen: SettingsScreen get() = outGameShell.settingsScreen

    internal var startupPage = if (openSetup) StartupPage.SETUP else StartupPage.HOME
    internal var settingsBack = startupPage
    internal var activeSettingsPage: StartupPage = StartupPage.RESOURCES
    internal var syncingShellRoute = false
    internal val currentStartupPageNameForTest: String get() = startupPage.name

    internal val appShell: AppShell = AppShell(
        initialRoute = if (openSetup) OutGameRoute.SKIRMISH_LOBBY else OutGameRoute.MAIN_MENU,
        onRouteChanged = { route -> syncStartupPageFromShell(route) },
        onCancelLoading = { if (launchCoordinator.loading) launchCoordinator.leaveMatch() },
        onRequestExitApp = { Gdx.app?.exit() },
    )

    internal val launchCoordinator: MatchLaunchCoordinator = MatchLaunchCoordinator(
        benchmarkPack = benchmarkPack,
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
            refreshBgmCatalog(force = true)
        },
        onResetContentQualification = {
            offline.stackPublished()
            launchCoordinator.resetContentQualification()
        },
        onClearLoadErrorAndRefreshHud = {
            launchCoordinator.loadError = null
            refreshBgmCatalog()
            outGameShell.invalidate()
            if (presentationReady) updateHud()
        },
        onInvalidateAndRefreshHud = {
            refreshBgmCatalog()
            outGameShell.invalidate()
            if (presentationReady) updateHud()
        },
    )

    internal val outGameFactory = BootstrapOutGameFactory(this)
    private val evidenceAndAutomation = BootstrapEvidenceAndAutomation(this)

    init {
        MatchPlayerColors.colorblindModeEnabled = effectiveSettingsStore.effective.colorblindPalette
        packSettings.syncOutGameMapCatalogDirectories()
    }

    internal val lastSkirmishLaunchConfig: SkirmishLaunchConfig?
        get() = launchCoordinator.lastSkirmishLaunchConfig

    val inputGeneration: Long get() = launch.generation

    fun deployProjectiles(requestId: String, batch: SandboxCommand.ProjectileBatch): SandboxCommandReceipt =
        inGameScreen.deployProjectiles(requestId, batch)

    fun deploymentReceipt(sequence: Long): SandboxCommandReceipt? =
        inGameScreen.deploymentReceipt(sequence)

    override fun create() {
        offline.start()
        evidenceAndAutomation.createPresentation()
        refreshBgmCatalog(force = true)
        updateHud()
    }

    internal fun refreshBgmCatalog(force: Boolean = false) {
        val eff = effectiveSettingsStore.effective
        MatchPlayerColors.colorblindModeEnabled = eff.colorblindPalette
        bgmController.applySettings(eff)
        val extraPaths = LinkedHashMap<String, Path>()
        visualState?.rows?.forEach { row ->
            row.manifest?.let { extraPaths[row.id] = it }
        }
        val mergedEnabled = if (visualState != null) {
            val sessionEnabled = visualState.selection.packs.enabled
                .filter { it != UserSettings.BASE_RESOURCE_PACK_ID }
            val fallbackSaved = if (sessionEnabled.isEmpty() && !visualState.selection.temporary) {
                eff.enabledResourcePacks.filter { it != UserSettings.BASE_RESOURCE_PACK_ID }
            } else {
                emptyList()
            }
            (sessionEnabled + fallbackSaved).distinct() + UserSettings.BASE_RESOURCE_PACK_ID
        } else {
            eff.enabledResourcePacks
        }
        val pathMap = LinkedHashMap<String, Path>(eff.knownResourcePackPaths.size + extraPaths.size)
        for ((id, raw) in eff.knownResourcePackPaths) {
            runCatching { Paths.get(raw) }.getOrNull()?.let { pathMap[id] = it }
        }
        pathMap.putAll(extraPaths)
        val sig = mergedEnabled to pathMap.mapValues { it.value.toString() }
        val content = packState.composition
        if (!force && sig == lastBgmCatalogSignature && content === lastMusicContent) return
        offline.event("resources=$mergedEnabled content=${content?.packages?.map { it.id } ?: listOf("reforge:core")}")
        lastMusicContent = content
        lastBgmCatalogSignature = sig
        val base = ResourceBgmComposer.loadFromEnabledPacks(mergedEnabled, pathMap)
        bgmController.applyCatalog(ResourceBgmComposer.withContent(base, content))
    }

    internal fun syncBgmFrame(deltaSeconds: Float) {
        val current = inGameScreen.session
        val targetScene = when {
            current == null || !current.isOpen -> BgmScene.SHELL
            inGameScreen.actorsInitialized -> when (inGameScreen.settlementOverlay.currentBannerTone) {
                SettlementBannerTone.VICTORY -> BgmScene.SETTLEMENT_VICTORY
                SettlementBannerTone.DEFEAT, SettlementBannerTone.ELIMINATED -> BgmScene.SETTLEMENT_DEFEAT
                SettlementBannerTone.DRAW, SettlementBannerTone.SPECTATOR_END -> BgmScene.SETTLEMENT_NEUTRAL
                null -> BgmScene.MATCH
            }
            else -> BgmScene.MATCH
        }
        bgmController.setScene(targetScene)
        bgmController.update(deltaSeconds)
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
        if (persist) userSettingsStore?.update { it.copy(language = language, externalLanguageCode = null) }
        val hadPack = UiStrings.activePack != null
        UiStrings.currentLanguage = language
        refreshLanguage(hadPack)
    }

    internal fun refreshLanguage(rebuild: Boolean = true) {
        if (rebuild && presentationReady) {
            themeController.rebuildFontsForScale(uiMetrics.scale, stage, skin, collectFontPreloadStrings())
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

    internal fun collectFontPreloadStrings(): List<String> = displayInput.collectFontPreloadStrings()

    private fun effectiveAudioVolumeMultiplier(): Float {
        val eff = effectiveSettingsStore.effective
        return if (eff.muted) 0f else (eff.masterVolume * eff.sfxVolume).coerceIn(0f, 1f)
    }

    internal fun playOutGameBackKeySound(action: BackKeyAction) = displayInput.playOutGameBackKeySound(action)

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

    internal val currentVisualRowsForTest: List<ResourcePackMenuRow>
        get() = visualState?.rows.orEmpty()

    fun pollVisualStateForTest(): Boolean = packSettings.pollVisualStateForTest()

    private fun syncStartupPageFromShell(route: OutGameRoute) =
        BootstrapStartupRouter.syncStartupPageFromShell(this, route)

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

    internal fun showStartupPage(value: StartupPage) =
        BootstrapStartupRouter.showStartupPage(this, value)

    internal fun openMapPicker(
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

    internal var exportNotice: String? = null

    var shareDiagnostics: ((Path) -> Unit)? = null
    var shareReplay: ((Path) -> Unit)? = null
    var shareCamSidecar: ((Path) -> Unit)? = null
    internal val benchmark = BenchmarkController(this)

    internal fun watchCurrentMatchReplay() {
        val active = inGameScreen.session ?: return
        if (active.isReplaySession || active.nextStep <= 0L) return
        val rawTape = active.recorder?.snapshot() ?: return
        val tape = if (rawTape.identity.mapId.startsWith("map:") || rawTape.identity.mapId.startsWith("tmx:")) {
            runCatching { rawTape.withEmbeddedScenario(active.scenario) }.getOrDefault(rawTape)
        } else rawTape
        val willFlushOnLeave = diagnosticsDirectory != null && hotspotProfiler.totalMatchFrames > 0L
        val preStored = if (!willFlushOnLeave) {
            runCatching { replayControls.archive().storeDirect(tape) }.getOrNull()
        } else null
        try {
            launchCoordinator.replayCurrentMatch(tape, sourcePath = preStored)
        } catch (failure: Exception) {
            launchCoordinator.loadError = UiStrings.get("replay.unavailable")
            Gdx.app?.error("replay", "Unable to start current match replay", failure)
            outGameShell.invalidate()
        }
    }
    fun requestBenchmark(original: Boolean, seed: Long, steps: Int, fps: Int, receipt: (Path?) -> Unit) {
        benchmark.request(SeaBenchmark(original, seed, steps, UserSettings.FrameRateLimit.entries.single { it.fps == fps }, receipt))
    }

    var thermalStatus: Int? = null
    val frameRateLimit: UserSettings.FrameRateLimit get() = benchmark.userSettings().frameRateLimit
    var applyDesktopLimit: ((Int) -> Unit)? = null
    private var lastLimit: UserSettings.FrameRateLimit? = null
    private val avoidance = AvoidancePolicy(isAndroidPlatform, Runtime.getRuntime().availableProcessors())
    private var frameGl: FrameGlCounters? = null

    override fun render() {
        if (!presentationReady || disposed) return
        imports.poll()
        packSettings.pollContent(clientEvidence)
        offline.observe()
        initialReplay?.let {
            initialReplay = null
            replayAction(false, it)
        }
        launchCoordinator.refreshContentQualification()
        benchmark.beginIfReady()
        launchCoordinator.stepLoadingAndPollActivation(
            deltaSeconds = Gdx.graphics.deltaTime,
            viewport = viewport,
            battlefieldWidth = battlefieldWidth,
            battlefieldHeight = battlefieldHeight,
        )

        if (frameRateLimit != lastLimit) {
            lastLimit = frameRateLimit
            applyDesktopLimit?.invoke(frameRateLimit.fps)
        }
        benchmark.beforeFrame()
        hotspotProfiler.sampleThermal(thermalStatus)
        inGameScreen.session?.avoidanceThreads = if (applyDesktopLimit != null) 1 else
            avoidance.threads(platformDeviceFormFactor == DeviceFormFactor.TABLET, thermalStatus, System.nanoTime())
        val profilingMatchFrame = try {
            inGameScreen.stepSimulation(paused || saveControls.open || replayControls.open, launchCoordinator.loading, launchCoordinator.generation)
        } catch (failure: com.rustedwarfare.reforge.core.sim.ModExecutionFailure) {
            launchCoordinator.leaveMatch()
            launchCoordinator.loadError = UiStrings.get(if (failure is com.rustedwarfare.reforge.core.sim.UnsafeModSpawn) "mod.unsafeSpawn" else "mod.statFault")
            Gdx.app.error("mod", failure.message, failure)
            return
        } catch (failure: com.rustedwarfare.reforge.core.sim.replay.ReplayFailure) {
            launchCoordinator.leaveMatch()
            launchCoordinator.loadError = UiStrings.get("replay.unavailable")
            Gdx.app.error("replay", failure.message, failure)
            return
        }
        if (profilingMatchFrame) {
            val raw = Gdx.gl
            val raw20 = Gdx.gl20
            val counter = frameGl?.takeIf { it.raw === raw } ?: FrameGlCounters(raw).also { frameGl = it }
            counter.begin()
            try {
                Gdx.gl = counter
                Gdx.gl20 = counter
                drawFrame(true)
            } finally {
                Gdx.gl = raw
                Gdx.gl20 = raw20
            }
        } else drawFrame(false)
        saveControls.draw()
        replayControls.draw()
        imports.draw()
        benchmark.afterFrame()
        benchmark.overlay.draw()
        encyclopedia.draw()
        safeRecovery.draw()
        launchCoordinator.loadingDrawn = launchCoordinator.loading
        evidenceAndAutomation.recordPostFrameEvidence(System.nanoTime())
    }

    private fun drawFrame(profilingMatchFrame: Boolean) {
        val hudPrepStart = if (profilingMatchFrame) System.nanoTime() else 0L
        updateHud()
        if (profilingMatchFrame) hotspotProfiler.addClientStageNanos(HotspotStage.RENDER_HUD, System.nanoTime() - hudPrepStart)

        val frameDt = Gdx.graphics.deltaTime.coerceAtLeast(0f)
        syncBgmFrame(frameDt)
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
        if (outGameShell.screensInitialized && mapPickerScreen.isVisible) mapPickerScreen.prepareFrame()
        stage.draw()
        inGameScreen.renderModalLayerAndEndFrame(batch, viewport, profilingMatchFrame, hudDrawStart)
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
            activeDisplaySafeInsets = activeDisplaySafeInsets,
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

    val activeMatchSession: SandboxSession? get() = inGameScreen.session

    fun resetHudPerfCounters() {
        inGameScreen.resetHudPerfCountersForTest()
    }

    fun hudPerfCounters(): Map<String, Long> = collectHudPerfCounters()

    internal fun pushMatchFeedEntry(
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
        offline.event("pause")
        benchmark.cancel()
        paused = true
        bgmController.onHostPause()
        inGameScreen.onPause(launchCoordinator.generation)
        cancelStageFocusAndDropdowns()
        if (isAndroidPlatform) {
            evidenceAndAutomation.releasePresentation()
        }
        evidence.record("pause") { emptyMap() }
    }

    override fun resume() {
        if (disposed) return
        offline.event("resume")
        evidenceAndAutomation.resumeHost()
    }

    fun destroyPausedHost() {
        check(!presentationReady || disposed) { "Release presentation on the GL thread before Android host destruction" }
        dispose()
    }

    internal fun cancelStageFocusAndDropdownsInternal() = cancelStageFocusAndDropdowns()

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
            { imports.close() },
            { launchCoordinator.leaveMatch() },
            { launchCoordinator.close() },
            { visualState?.close() },
            { packState.close(); packSettings.stopLoading(); OutGameMapCatalog.mountContent(null) },
            { evidenceAndAutomation.releasePresentation() },
            { inGameScreen.closeUiAudioFinal() },
            { bgmController.close() },
            { evidenceAndAutomation.cleanupEphemeralSettingsDir() },
            { TilesetAtlasResolver.clearExtractedCache() },
            { ClientUiAudioRouter.BundledUiSoundCache.clearCache() },
        ).forEach { cleanup ->
            try {
                cleanup()
            } catch (failure: Exception) {
                offline.failure(failure)
                Gdx.app?.error("p001-dispose", "Cleanup failed", failure)
            }
        }
        offline.close()
        evidence.record("application-disposed") { emptyMap() }
    }
}

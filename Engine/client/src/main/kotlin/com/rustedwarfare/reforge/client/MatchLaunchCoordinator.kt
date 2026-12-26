package com.rustedwarfare.reforge.client
import com.rustedwarfare.reforge.client.save.*
import com.rustedwarfare.reforge.client.replay.*

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * 深模块：封装内容资格异步预检、开局/重开/退出加载状态机、以及遭遇战/自由沙盒/测试场景起局配置映射。
 * 属于 ENG-P024-006 对 [BootstrapScreen] 的深模块拆解产物。
 */
internal class MatchLaunchCoordinator(
    private val benchmarkPack: () -> ContentPackChoice,
    private val initialRoot: Path,
    private val initialContent: Boolean,
    private val development: Boolean,
    private val touchControlsProvider: () -> Boolean,
    private val evidence: ClientEvidence,
    private val visualSettings: VisualAssetSettings?,
    private val visualState: VisualAssetSettingsSession?,
    private val packState: ContentPackSelectionSession,
    private val testScenes: TestScenarioMenu,
    private val skirmishMapState: SkirmishMapSelectionState,
    private val skirmishLobbyState: SkirmishLobbyState,
    private val freeSandboxLobbyState: SkirmishLobbyState,
    private val initialUiThemePacks: List<Path>,
    private val appShell: AppShell,
    private val outGameShell: OutGameShellModule,
    private val inGameScreen: InGameMatchScreen,
    val launch: SandboxLaunchState,
    private val currentOriginalDirectory: () -> Path?,
    private val getCustomRootText: () -> String,
    private val getMenuEpoch: () -> Long,
    private val resetMenuDrawn: () -> Unit,
    private val cancelStageFocusAndDropdowns: () -> Unit,
    private val syncStartupPageFromShell: (OutGameRoute) -> Unit,
    private val composeUiThemeForVisuals: (PreparedVisualAssets?) -> UiTheme,
    private val onApplyLoadedMatchVisualTheme: (PreparedVisualAssets) -> Unit,
    private val isPresentationReady: () -> Boolean,
    private val unfocusStageIfReady: () -> Unit,
    private val updateHud: () -> Unit,
) {
    private val touchControls: Boolean get() = touchControlsProvider()

    private data class ContentCandidate(val root: Path, val content: ContentPackChoice?)

    private val loader = SandboxLoader()
    private val qualification = SandboxLoader()
    private var contentInput: String? = null
    private var contentCandidate: ContentCandidate? = null
    private var qualifiedContent: Result<LoadedSandbox>? = null

    var lastSkirmishLaunchConfig: SkirmishLaunchConfig? = null
        private set
    var lobbyExplicitMapChosen: Boolean = false
    private var catalogSelectedByFreeSandbox: Boolean = false

    private var loadingTipCounter: Int = 0
    private var loadingStartedNanos: Long = 0L
    private var nextLoadFollowScriptedCamera: Boolean = true
    private val holdLoadingProgressOverride: Float? =
        System.getProperty("reforge.ui.holdLoadingProgress")?.toFloatOrNull()?.coerceIn(0f, 1f)

    private var pendingLoad: SandboxLoad? = null
    var loading: Boolean = false
        private set
    var loadingDrawn: Boolean = false
    var generation: Long = 0L
        private set
    var activeRoot: Path = initialRoot
        private set
    var loadError: String? = null
    var visualRecoveryFailed: Boolean = false

    val qualifiedFailureMessage: String?
        get() = if (qualifiedContent?.isFailure == true) qualifiedContent?.exceptionOrNull()?.message else null

    val checkingContentInFlight: Boolean
        get() = contentCandidate != null && qualifiedContent == null

    fun resetContentQualification() {
        qualification.cancel()
        contentInput = null
        contentCandidate = null
        qualifiedContent = null
        outGameShell.invalidate()
    }

    fun refreshContentQualification() {
        if (!launch.canEdit) return
        val content = if (!testScenes.selected && packState.canStart) packState.choice() else null
        val rootText = if (outGameShell.bridgeControlsInitialized) outGameShell.rootField.text else getCustomRootText()
        val input = content?.content?.openingPack?.root?.toString()
            ?: rootText.takeIf { !testScenes.selected && packState.canStart && it.isNotBlank() }
        if (input != contentInput || content != contentCandidate?.content) {
            contentInput = input
            qualification.cancel()
            contentCandidate = null
            qualifiedContent = null
            outGameShell.invalidate()
            if (input != null) {
                runCatching { ContentCandidate(Paths.get(input).toAbsolutePath().normalize(), content) }
                    .onSuccess { candidate ->
                        contentCandidate = candidate
                        qualification.qualify(candidate.root, content)
                    }
                    .onFailure { failure -> qualifiedContent = Result.failure(failure) }
            }
        }
        qualification.pollPrepared()?.let { result ->
            qualifiedContent = result
            outGameShell.invalidate()
        }
    }

    fun canStartMatch(): Boolean = visualState?.canStart != false && !packState.reloading &&
        when {
            skirmishMapState.selectedCatalog != null -> true
            skirmishMapState.selected != null -> packState.canStart
            testScenes.selected -> testScenes.choice != null
            else -> packState.canStart && qualifiedContent?.isSuccess == true
        }

    fun canStartFromSkirmishLobby(): Boolean {
        if (visualState?.canStart == false || !packState.canStart) return false
        if (skirmishMapState.selectedCatalog != null || testScenes.selected) return true
        return skirmishLobbyState.selectedMap.tmxPath != null || canStartMatch()
    }

    fun recordSkirmishLaunch(config: SkirmishLaunchConfig) {
        lastSkirmishLaunchConfig = config
        if (launch.canEdit) {
            val updatedOpts = config.applyToSandboxOptions(
                launch.configuration.options,
                allowSandboxDeployment = config.isFreeSandbox || config.moreRules.developerMode,
            )
            launch.configure(launch.configuration.copy(options = updatedOpts))
            outGameShell.syncBridgeOptions(updatedOpts)
        }
    }

    fun prepareSkirmishLobbyLaunchOptions(config: SkirmishLaunchConfig = skirmishLobbyState.buildLaunchConfig()): Boolean {
        val preserveSelectedSeed = testScenes.selected && !lobbyExplicitMapChosen && skirmishMapState.selected == null
        if (preserveSelectedSeed && testScenes.choice != null) {
            applyCleanTestSceneLaunchOptions(followScriptedCamera = true)
            return true
        }
        recordSkirmishLaunch(config)
        if (catalogSelectedByFreeSandbox && config.catalogSceneId == null && config.tmxPath != null) {
            skirmishMapState.clear()
            catalogSelectedByFreeSandbox = false
        }
        val preserveControlledInputs = initialContent && !lobbyExplicitMapChosen && skirmishMapState.selected == null && skirmishMapState.selectedCatalog == null
        if (!preserveControlledInputs && skirmishMapState.selectedCatalog == null && config.tmxPath != null) {
            val origDir = currentOriginalDirectory()
            skirmishMapState.select(config.tmxPath, origDir, config.mapDisplayName)
            if (skirmishMapState.hasSelection && testScenes.selected) {
                testScenes.useCustomContent()
                if (outGameShell.bridgeControlsInitialized) outGameShell.rootField.text = getCustomRootText()
            }
        }
        return false
    }

    fun applyCleanTestSceneLaunchOptions(followScriptedCamera: Boolean) {
        nextLoadFollowScriptedCamera = followScriptedCamera
        lastSkirmishLaunchConfig = null
        catalogSelectedByFreeSandbox = false
        skirmishMapState.clear()
        if (launch.canEdit) {
            val opts = launch.configuration.options.copy(
                mode = SandboxMode.NO_FOG,
                shareAlliedVision = false,
                deploymentEnabled = development,
                developerMode = true,
                nukesEnabled = true,
                localPlayerId = null,
                playerColorOverrides = emptyMap(),
                matchRulesContract = null,
                seatDisplayNames = emptyMap(),
                seatAiDifficulties = emptyMap(),
                seatAiPersonalities = emptyMap(),
            )
            launch.configure(launch.configuration.copy(options = opts, skirmishLaunchConfig = null))
            outGameShell.syncBridgeOptions(opts)
        }
    }

    private var beforeBenchmark: SandboxConfiguration? = null
    private var previousLobby: SkirmishLaunchConfig? = null

    fun startBenchmark(config: SkirmishLaunchConfig) {
        check(launch.canEdit && !loading)
        val pack = benchmarkPack()
        val current = launch.configuration
        val request = SandboxConfiguration(
            root = pack.pack.root, contentPack = pack, visuals = visualState?.selection ?: current.visuals,
            options = config.applyToSandboxOptions(SandboxOptions()), skirmishMapPath = config.tmxPath,
            catalogScenarioId = config.catalogSceneId, skirmishMapName = config.mapDisplayName, skirmishLaunchConfig = config,
        )
        previousLobby = lastSkirmishLaunchConfig
        beforeBenchmark = current
        requestLoad(null, replay = request)
    }

    fun endBenchmark() {
        val prior = beforeBenchmark ?: return
        if (loading || inGameScreen.hasSession) leaveMatch()
        if (launch.canEdit) launch.configure(prior)
        activeRoot = prior.root
        lastSkirmishLaunchConfig = previousLobby
        previousLobby = null
        beforeBenchmark = null
    }

    fun launchFromSkirmishLobby(config: SkirmishLaunchConfig) {
        nextLoadFollowScriptedCamera = true
        val delegatedToTestSeed = prepareSkirmishLobbyLaunchOptions(config)
        if (delegatedToTestSeed) {
            requestLoad()
            return
        }
        recordSkirmishLaunchConfigEvidence(config, isFreeSandbox = config.isFreeSandbox)
        requestLoad()
    }

    fun launchFromFreeSandbox(config: SkirmishLaunchConfig) {
        nextLoadFollowScriptedCamera = true
        recordSkirmishLaunch(config)
        if (config.catalogSceneId != null) {
            skirmishMapState.selectCatalog(config.catalogSceneId)
            catalogSelectedByFreeSandbox = skirmishMapState.selectedCatalog != null
            if (skirmishMapState.hasSelection && testScenes.selected) {
                testScenes.useCustomContent()
                if (outGameShell.bridgeControlsInitialized) outGameShell.rootField.text = getCustomRootText()
            }
        } else if (config.tmxPath != null) {
            catalogSelectedByFreeSandbox = false
            val origDir = currentOriginalDirectory()
            skirmishMapState.select(config.tmxPath, origDir, config.mapDisplayName)
            if (skirmishMapState.hasSelection && testScenes.selected) {
                testScenes.useCustomContent()
                if (outGameShell.bridgeControlsInitialized) outGameShell.rootField.text = getCustomRootText()
            }
        }
        recordSkirmishLaunchConfigEvidence(config, isFreeSandbox = true)
        requestLoad()
    }

    fun launchFromTestScenes(followScriptedCamera: Boolean) {
        if (!development || !testScenes.selected || testScenes.choice == null) return
        applyCleanTestSceneLaunchOptions(followScriptedCamera)
        requestLoad()
    }

    private var rebuildGeneration: Long? = null

    fun launchReloadedSandbox(choice: ContentPackChoice, config: SkirmishLaunchConfig) {
        if (!launch.canEdit || loading || !config.isFreeSandbox || visualState?.canStart == false || !packState.canStart) return
        if (packState.enabledPackages.isNotEmpty() && packState.composition !== choice.content) return
        if (config.catalogSceneId != null) {
            if (!skirmishMapState.selectCatalog(config.catalogSceneId)) return
            catalogSelectedByFreeSandbox = true
        } else {
            if (!skirmishMapState.select(config.tmxPath ?: return, currentOriginalDirectory(), config.mapDisplayName)) return
            catalogSelectedByFreeSandbox = false
        }
        if (testScenes.selected) testScenes.useCustomContent()
        nextLoadFollowScriptedCamera = true
        recordSkirmishLaunch(config)
        recordSkirmishLaunchConfigEvidence(config, isFreeSandbox = true)
        requestLoad(choice)
    }

    fun requestLoad() = requestLoad(null)

    fun replay(path: Path) {
        check(launch.canEdit && !loading)
        replay(ReplayArchive.load(path), sourcePath = path)
    }

    fun replay(tape: com.rustedwarfare.reforge.core.sim.replay.ReplayTape, sourcePath: Path? = null) {
        check(launch.canEdit && !loading)
        val selected = if (packState.canStart) packState.choice() else null
        val pack = selected?.takeIf { it.content.fingerprint == tape.identity.contentHash } ?: benchmarkPack()
        val maps = listOf(skirmishLobbyState.selectedMap, freeSandboxLobbyState.selectedMap) +
            OutGameMapCatalog.entries(MapPickerFilter.ALL)
        val config = launch.configuration.forReplay(
            tape = tape,
            pack = pack,
            maps = maps,
            selection = visualState?.selection ?: launch.configuration.visuals,
            sourcePath = sourcePath,
        )
        requestLoad(null, replay = config)
    }

    /**
     * Transitions directly from a finished live/spectator match into replay playback of the exact
     * same match (settlement "Watch Replay" direct path).
     */
    fun replayCurrentMatch(tape: com.rustedwarfare.reforge.core.sim.replay.ReplayTape, sourcePath: Path? = null) {
        if (loading) return
        inGameScreen.lifecycleController.lastStoredReplayPath = null
        if (inGameScreen.hasSession) {
            leaveMatch()
        }
        val resolvedPath = sourcePath ?: inGameScreen.lifecycleController.lastStoredReplayPath
        inGameScreen.lifecycleController.lastStoredReplayPath = null
        replay(tape, sourcePath = resolvedPath)
    }

    // Keep the current world, generation and controls until the loader has rechecked
    // all sources and prepared the replacement. A failed load must leave a playable game.
    private var replacement: SandboxLoad? = null
    private val expectedLoad get() = replacement ?: pendingLoad
    internal var postActivationFailure: Throwable? = null
        private set
    val preparingReplacement get() = replacement != null

    fun resumeSave(game: SavedGame) {
        check(!loading)
        if (!inGameScreen.hasSession) return requestLoad(null, game)
        try {
            val config = resumeConfiguration(game)
            replacement = launch.planReplacement(config, game)
            loading = true
            loadingDrawn = false
            prepare(config)
        } catch (failure: Exception) {
            if (replacement == null) game.close() else cancelReplacement()
            throw failure
        }
    }

    fun cancelReplacement() {
        val cancelled = replacement ?: return
        replacement = null
        launch.cancelReplacement(cancelled)
        loader.cancel()
        cancelled.resume?.close()
        loading = false
        loadingDrawn = false
    }

    private fun prepare(config: SandboxConfiguration) {
        val contentPack = config.contentPack
        val prepare = visualState?.prepareForLoad(contentPack)
            ?: visualSettings?.let { settings -> { settings.prepareForContent(config.visuals, contentPack) } }
        val skirmishMapPath = config.skirmishMapPath
        val catalogId = config.catalogScenarioId
        val catalogEntry = skirmishMapState.selectedCatalog?.entry?.takeIf { it.id == catalogId }
            ?: catalogId?.let(ScenarioCatalog::byId)
        val testScenario = config.testScenario
        if (catalogEntry != null) {
            loader.requestCatalogScenario(catalogEntry, config.root, contentPack, prepare, config.skirmishLaunchConfig)
        } else if (skirmishMapPath != null) {
            val origDir = config.visuals.originalDirectory?.takeIf { Files.isDirectory(it) }
                ?: currentOriginalDirectory()
            loader.requestSkirmishMap(
                mapPath = skirmishMapPath,
                root = config.root,
                contentPack = contentPack,
                originalDirectory = origDir,
                displayName = config.skirmishMapName,
                skirmishLaunchConfig = config.skirmishLaunchConfig,
                prepareVisuals = prepare,
                embeddedTerrain = config.embeddedTerrain,
                embeddedMapPackage = config.embeddedMapPackage,
            )
        } else if (testScenario != null) {
            loader.requestTestScenario(testScenario, prepare)
        } else if (contentPack == null) {
            loader.request(config.root, prepare)
        } else {
            loader.requestPack(config.root, contentPack, prepare)
        }
    }

    private fun resumeConfiguration(game: SavedGame): SandboxConfiguration {
        val config = game.launch
        val options = config.applyToSandboxOptions(
            launch.configuration.options, allowSandboxDeployment = requireNotNull(game.match.host).deploymentEnabled,
        )
        return launch.configuration.copy(
            root = game.pack.pack.root, options = options,
            visuals = visualState?.selection ?: launch.configuration.visuals,
            contentPack = game.pack, testScenario = null,
            skirmishMapPath = config.tmxPath, skirmishMapName = config.mapDisplayName,
            catalogScenarioId = config.catalogSceneId, skirmishLaunchConfig = config, resumedMap = game.entry, replay = null, embeddedTerrain = null, embeddedMapPackage = null,
        )
    }

    private fun resumeRequest(game: SavedGame): SandboxLoad {
        qualification.cancel()
        lastSkirmishLaunchConfig = game.launch
        launch.configure(resumeConfiguration(game))
        return launch.start().copy(resume = game)
    }

    private fun requestLoad(rebuilt: ContentPackChoice?, resume: SavedGame? = null, replay: SandboxConfiguration? = null) {
        if (loading) {
            evidence.record("load-request-ignored") { mapOf("generation" to generation, "reason" to "already-loading") }
            return
        }
        try {
            val request = if (replay != null) {
                qualification.cancel()
                launch.configure(replay)
                launch.start()
            } else if (resume != null) {
                resumeRequest(resume)
            } else if (launch.canEdit) {
                if (rebuilt == null) refreshContentQualification() else qualification.cancel()
                if (!canStartMatch()) return
                val skirmish = skirmishMapState.selected
                val catalog = skirmishMapState.selectedCatalog
                val scene = if (skirmish != null || catalog != null) null else testScenes.choice
                val content = contentCandidate.takeIf { rebuilt == null }
                launch.configure(launch.configuration.copy(
                    root = rebuilt?.pack?.root ?: scene?.root ?: content?.root ?: activeRoot,
                    visuals = visualState?.selection ?: launch.configuration.visuals,
                    contentPack = rebuilt ?: scene?.content ?: content?.content ?: packState.choice(),
                    testScenario = scene,
                    skirmishMapPath = skirmish?.path,
                    skirmishMapName = skirmish?.displayName ?: catalog?.entry?.displayName,
                    catalogScenarioId = catalog?.entry?.id,
                    skirmishLaunchConfig = if (scene != null) null else lastSkirmishLaunchConfig,
                    resumedMap = null, replay = null, replaySourcePath = null, embeddedTerrain = null, embeddedMapPackage = null,
                ))
                launch.start()
            } else {
                launch.reopen()
            }
            val acceptedNanos = System.nanoTime()
            if (inGameScreen.hasSession) {
                replacement = request
            } else {
                pendingLoad = request
                generation = request.generation
                activeRoot = request.configuration.root
                resetMenuDrawn()
                appShell.beginLoading()
            }
            rebuildGeneration = request.generation.takeIf { rebuilt != null }
            loadingStartedNanos = acceptedNanos
            loading = true
            loadingDrawn = false
            loadError = null
            if (outGameShell.screensInitialized) {
                outGameShell.matchLoadingScreen.beginLoading(
                    summary = buildCurrentLoadingSummary(request),
                    initialProgress = holdLoadingProgressOverride ?: 0.14f,
                )
            }
            outGameShell.invalidate()
            evidence.record("load-request") {
                mapOf(
                    "generation" to request.generation, "root" to request.configuration.root.toString(),
                    "acceptedNanos" to acceptedNanos, "menuEpoch" to getMenuEpoch(),
                    "mode" to request.configuration.options.mode.name,
                    "shareAlliedVision" to request.configuration.options.shareAlliedVision,
                    "deploymentEnabled" to request.configuration.options.deploymentEnabled,
                    "cameraJoystickEnabled" to request.configuration.options.cameraJoystickEnabled,
                    "nukesEnabled" to request.configuration.options.nukesEnabled,
                    "catalogScenarioId" to request.configuration.catalogScenarioId,
                    "testScenarioId" to request.configuration.testScenario?.id,
                    "testScenarioSeed" to request.configuration.testScenario?.seed?.toString(),
                )
            }
            prepare(request.configuration)
        } catch (failure: Exception) {
            if (pendingLoad == null) resume?.close()
            failLoad(failure)
        }
        updateHud()
    }

    fun stepLoadingAndPollActivation(
        deltaSeconds: Float,
        viewport: ScreenViewport,
        battlefieldWidth: Float,
        battlefieldHeight: Float,
    ) {
        if (loading && !preparingReplacement && outGameShell.screensInitialized) {
            outGameShell.matchLoadingScreen.stepAnimation(deltaSeconds.coerceAtLeast(0f))
            outGameShell.matchLoadingScreen.progress = holdLoadingProgressOverride ?: computeLiveLoadProgress()
        }
        if (loading && loadingDrawn && holdLoadingProgressOverride == null) {
            val request = expectedLoad ?: return
            val loaded = loader.pollPrepared()?.getOrElse { failure ->
                if (request === expectedLoad) failLoad(failure)
                return
            } ?: return
            try {
                val prepared = inGameScreen.lifecycleController.prepare(
                    loaded = if (beforeBenchmark == null || loaded.catalogEntry !== ScenarioCatalog.crossSea) loaded else {
                        val seed = requireNotNull(request.configuration.skirmishLaunchConfig).combatSeed
                        val contract = requireNotNull(loaded.scenario.combatContract)
                        loaded.copy(scenario = loaded.scenario.copy(combatContract = contract.copy(worldSeed = seed)))
                    },
                    request = request,
                    generation = request.generation,
                    activeRoot = request.configuration.root,
                    resolvedMatchTheme = composeUiThemeForVisuals(loaded.visuals),
                    battlefieldWidth = battlefieldWidth,
                    battlefieldHeight = battlefieldHeight,
                    viewport = viewport,
                    activeDisplayName = beforeBenchmark?.let { request.configuration.skirmishMapName }
                        ?: request.configuration.resumedMap?.let { request.configuration.skirmishMapName }
                        ?: request.configuration.testScenario?.takeIf { it.isPackScene }?.name
                        ?: skirmishMapState.activeDisplayName ?: testScenes.choice?.id ?: "sandbox",
                    followScriptedCamera = nextLoadFollowScriptedCamera,
                    visualSettingsDiagnostics = visualSettings?.preparationDiagnostics.orEmpty(),
                    prepareTheme = {
                        if (generation == request.generation && initialUiThemePacks.isEmpty()) {
                            loaded.visuals?.let(onApplyLoadedMatchVisualTheme)
                        }
                    },
                    onInstalled = {
                        generation = request.generation
                        activeRoot = request.configuration.root
                        lastSkirmishLaunchConfig = request.configuration.skirmishLaunchConfig
                        replacement = null
                        pendingLoad = null
                        loading = false
                        loadingDrawn = false
                        postActivationFailure = null
                    },
                    onActivated = { finishActivation(request, loaded) },
                )
                launch.activate(expectedLoad?.generation, prepared)
            } catch (failure: Exception) {
                when {
                    request === expectedLoad -> failLoad(failure)
                    generation == request.generation && inGameScreen.hasSession -> {
                        // The new session is already owned by the screen. Never take the pending-load failure path.
                        postActivationFailure = failure
                        Gdx.app?.error("match-activation", "Post-activation work failed for generation $generation", failure)
                    }
                }
            }
        }
    }

    private fun finishActivation(request: SandboxLoad, loaded: LoadedSandbox) {
        qualification.cancel()
        cancelStageFocusAndDropdowns()
        appShell.enterMatch()
        val activated = loaded.contentPack
        val replayTape = request.configuration.replay
        if (replayTape != null) {
            val validWorlds = loaded.scenario.effectiveSubWorlds().mapTo(LinkedHashSet()) { it.worldId }
            val sourcePath = request.configuration.replaySourcePath
            val contentDigest = sourcePath
                ?.takeIf { java.nio.file.Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                ?.let { runCatching { com.rustedwarfare.reforge.core.sim.replay.ReplayTape.contentDigestSha256(it) }.getOrNull() }
                ?: replayTape.contentDigestSha256()
            inGameScreen.directorController.bindForReplay(
                replayFile = sourcePath,
                replayHeader = replayTape.header,
                validWorldIds = validWorlds,
                replayContentDigest = contentDigest,
                firstSeekStep = replayTape.firstSeekStep,
            )
        } else {
            inGameScreen.directorController.reset()
        }
        if (request.configuration.replay == null && beforeBenchmark == null) inGameScreen.saveControls?.activated(request, activated)
        if (outGameShell.screensInitialized) {
            outGameShell.settingsScreen.dismissAllModals()
            outGameShell.settingsScreen.inMatchMode = false
            outGameShell.settingsScreen.contentPackManager.activeFingerprint = activated?.content?.fingerprint
        }
        loaded.visuals?.let { visualState?.rememberPublished(it, activated) }
        outGameShell.invalidate()
        if (activated != null && (request.generation == rebuildGeneration ||
                request.configuration.testScenario?.isPackScene == true)
        ) {
            evidence.record("sandbox-content-rebuild") {
                mapOf("generation" to request.generation, "scenario" to loaded.scenario.scenarioId,
                    "fingerprint" to activated.content.fingerprint, "unitId" to activated.unitId)
            }
        }
    }

    fun leaveMatch() {
        val cancelled = loading
        val released = inGameScreen.hasSession
        if (released && !cancelled && beforeBenchmark == null) inGameScreen.saveControls?.auto(leaving = true)
        val previousGeneration = generation
        closeMatchResources()
        if (catalogSelectedByFreeSandbox && beforeBenchmark == null) {
            skirmishMapState.clear()
            catalogSelectedByFreeSandbox = false
        }
        launch.exit()
        launch.configure(launch.configuration.copy(replay = null, replaySourcePath = null, embeddedTerrain = null, embeddedMapPackage = null, options = launch.configuration.options.copy(deploymentEnabled = false)))
        if (outGameShell.bridgeControlsInitialized) outGameShell.deploymentBox.isChecked = false
        if (visualState?.busy == true) visualState.cancel()
        if (cancelled && !released) appShell.cancelLoading() else appShell.returnToLobby()
        syncStartupPageFromShell(appShell.currentRoute)
        outGameShell.invalidate()
        resetMenuDrawn()
        if (isPresentationReady()) {
            unfocusStageIfReady()
            updateHud()
        }
        if (cancelled || released) {
            evidence.record(if (cancelled) "load-cancelled" else "match-exit") {
                mapOf("generation" to previousGeneration, "menuGeneration" to launch.generation)
            }
        }
    }

    fun closeMatchResources() {
        cancelReplacement()
        if (outGameShell.screensInitialized) {
            outGameShell.settingsScreen.inMatchMode = false
        }
        inGameScreen.saveControls?.release()
        inGameScreen.closeMatchResources(generation)
        cancelStageFocusAndDropdowns()
        loader.cancel()
        pendingLoad?.resume?.close()
        pendingLoad = null
        loading = false
        loadError = null
        visualRecoveryFailed = false
        outGameShell.invalidate()
    }

    fun failLoad(failure: Throwable) {
        if (preparingReplacement) {
            cancelReplacement()
            inGameScreen.saveControls?.preparationFailed(failure)
            return
        }
        pendingLoad?.resume?.close()
        pendingLoad?.let { launch.fail(it.generation) }
        pendingLoad = null
        loading = false
        resetContentQualification()
        appShell.cancelLoading()
        syncStartupPageFromShell(appShell.currentRoute)
        loadError = failure.message ?: failure.toString()
        preserveFailure(failure) {
            evidence.record("load-error") { mapOf("generation" to generation, "message" to loadError) }
        }
        Gdx.app.error("p001-load", loadError, failure)
        outGameShell.invalidate()
        updateHud()
    }

    fun close() {
        cancelReplacement()
        loader.close()
        qualification.close()
    }

    private fun buildCurrentLoadingSummary(request: SandboxLoad): MatchLoadingSummary {
        loadingTipCounter = (loadingTipCounter % 5) + 1
        val testScene = request.configuration.testScenario
        if (testScene != null) {
            return MatchLoadingSummary.fromTestScenario(testScene, request.configuration.options, tipIndex = loadingTipCounter)
        }
        val cfg = request.configuration.skirmishLaunchConfig ?: lastSkirmishLaunchConfig
        if (cfg != null) {
            val mapEntry = request.configuration.resumedMap?.takeIf { it.id == cfg.mapId }
                ?: if (cfg.isFreeSandbox) freeSandboxLobbyState.selectedMap else skirmishLobbyState.selectedMap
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

    private fun recordSkirmishLaunchConfigEvidence(config: SkirmishLaunchConfig, isFreeSandbox: Boolean) {
        evidence.record("skirmish-launch-config") {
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
}

package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import java.nio.file.Files
import java.nio.file.Paths
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.MatchPlayerColors

/**
 * Out-of-game screen/panel construction, map picker opening, and lobby status/selection helpers
 * extracted from [BootstrapScreen].
 */
internal class BootstrapOutGameFactory(private val screen: BootstrapScreen) {
    fun buildOutGameScreensAndPanels(created: MutableList<() -> Unit>) {
        val shell = screen.outGameShell
        val category = if (shell.screensInitialized) shell.settingsScreen.currentCategory else null
        val pending = if (shell.screensInitialized && screen.appShell.currentRoute == OutGameRoute.MAP_PICKER) {
            shell.mapPickerScreen.pendingSelection()
        } else null
        buildPrimaryOutGameScreens(created)
        buildSandboxLoadingAndSettingsScreens(created)
        buildLegacyBridgePanels()
        category?.let(screen.settingsScreen::selectCategory)
        pending?.let(screen.mapPickerScreen::restore)
    }

    private fun buildPrimaryOutGameScreens(created: MutableList<() -> Unit>) {
        screen.outGameShell.createEarlyBridgeActors(
            skin = screen.skin,
            stage = screen.stage,
            touchControlsProvider = { screen.effectiveTouchControls },
            initialRootFieldText = screen.testScenes.choice?.root?.toString() ?: screen.customRootText,
            initialOptions = screen.launch.configuration.options,
            canEditLaunch = { screen.launch.canEdit },
            onConfigureOptions = { transform ->
                screen.launch.configure(screen.launch.configuration.copy(options = transform(screen.launch.configuration.options)))
            },
            onRootFieldEdited = { text ->
                if (!screen.testScenes.selected) screen.customRootText = text
                screen.outGameShell.invalidate()
                screen.updateHud()
            },
            onLeaveMatch = { screen.launchCoordinator.leaveMatch() },
        )
        screen.outGameShell.dynamicMapBackdrop = DynamicMapBackdrop(
            skin = screen.skin,
            themeProvider = screen.themeController.uiThemeProvider,
            activeMapProvider = {
                val selectedTmx = screen.skirmishMapState.selected
                val selectedCat = screen.skirmishMapState.selectedCatalog
                when {
                    screen.appShell.currentRoute == OutGameRoute.LOADING && screen.outGameShell.screensInitialized && screen.matchLoadingScreen.currentSummary != null -> {
                        val s = checkNotNull(screen.matchLoadingScreen.currentSummary)
                        s.mapId to s.mapDefinition
                    }
                    screen.appShell.currentRoute == OutGameRoute.TEST_AND_SANDBOX && screen.outGameShell.screensInitialized -> {
                        if (screen.testAndSandboxScreen.currentMode == TestSandboxMode.TEST_SCENES && screen.testScenes.choice != null) {
                            val ch = checkNotNull(screen.testScenes.choice)
                            ch.id to ch.scenario.map
                        } else {
                            screen.freeSandboxLobbyState.selectedMap.id to screen.freeSandboxLobbyState.selectedMap.mapDefinition
                        }
                    }
                    selectedTmx != null -> selectedTmx.path.toString() to selectedTmx.map
                    selectedCat != null -> selectedCat.entry.id to selectedCat.map
                    else -> screen.skirmishLobbyState.selectedMap.id to screen.skirmishLobbyState.selectedMap.mapDefinition
                }
            },
            deepScrimProvider = {
                screen.appShell.currentRoute != OutGameRoute.MAIN_MENU && screen.appShell.currentRoute != OutGameRoute.LOADING
            },
        ).also {
            screen.stage.addActor(it)
            it.zIndex = 0
            created += { it.close() }
        }
        screen.outGameShell.mainMenuScreen = MainMenuScreen(
            skin = screen.skin,
            appShell = screen.appShell,
            themeProvider = screen.themeController.uiThemeProvider,
            assetResolverProvider = { screen.themeController.activeThemeAssetResolver },
            fontsProvider = { screen.themeController.fontSet },
            fallbackFontProvider = { screen.themeController.fallbackFont ?: screen.skin.getFont("default") },
            scaleProvider = { screen.uiMetrics.scale },
            touchControlsProvider = { screen.effectiveTouchControls },
            touchPresetChosenProvider = { screen.effectiveSettingsStore.effective.touchPresetChosen },
            onChooseTouchPreset = { preset ->
                val updated = screen.effectiveSettingsStore.update { it.withTouchPreset(preset, markChosen = true) }
                if (screen.outGameShell.screensInitialized) {
                    screen.settingsScreen.syncControlsFromStore()
                    screen.mainMenuScreen.syncModalInteractiveState()
                }
                if (screen.effectiveTouchControls && screen.launch.canEdit) {
                    screen.launch.configure(
                        screen.launch.configuration.copy(
                            options = screen.launch.configuration.options.copy(cameraJoystickEnabled = updated.touchCameraJoystick),
                        ),
                    )
                }
                screen.outGameShell.invalidate()
                if (screen.presentationReady) screen.updateHud()
            },
            onSelectSkirmish = { screen.showStartupPage(BootstrapScreen.StartupPage.SETUP) },
            onSelectSandbox = { screen.showStartupPage(BootstrapScreen.StartupPage.DEVELOPMENT) },
            onSelectSettings = {
                if (screen.outGameShell.screensInitialized) {
                    screen.settingsScreen.inMatchMode = false
                    screen.settingsScreen.selectCategory(SettingsCategory.GENERAL)
                    screen.settingsScreen.syncControlsFromStore()
                }
                screen.openSettingsPage(BootstrapScreen.StartupPage.RESOURCES)
            },
            onSelectQuit = {
                if (screen.effectiveTouchControls) {
                    screen.appShell.handleBackKey(requireMainMenuExitConfirm = true)
                    screen.mainMenuScreen.syncModalInteractiveState()
                    screen.outGameShell.invalidate()
                    if (screen.presentationReady) screen.updateHud()
                } else {
                    Gdx.app?.exit()
                }
            },
            soundSink = screen.outGameSoundSink,
        ).also {
            screen.stage.addActor(SafePageLayer(it))
            created += { it.close() }
        }
        val createdControlIcons = OutGameControlIcons()
        screen.outGameControlIcons = createdControlIcons
        created += {
            createdControlIcons.close()
            if (screen.outGameControlIcons === createdControlIcons) screen.outGameControlIcons = null
        }
        screen.outGameShell.mapPickerScreen = MapPickerScreen(
            warning = screen.imports.modal,
            skin = screen.skin,
            themeProvider = screen.themeController.uiThemeProvider,
            fontsProvider = { screen.themeController.fontSet },
            fallbackFontProvider = { screen.themeController.fallbackFont ?: screen.skin.getFont("default") },
            onNavigateOpen = { screen.showStartupPage(BootstrapScreen.StartupPage.MAPS) },
            onNavigateClose = { screen.appShell.handleBackKey(requireMainMenuExitConfirm = false) },
            onImportFile = screen.hostPort::chooseExternalFile,
            onLoadCustomTmxPath = { rawPath ->
                val origDir = screen.packSettings.currentOriginalDirectory()
                val probe = SkirmishMapSelectionState()
                if (probe.selectPath(rawPath, origDir)) {
                    val sel = checkNotNull(probe.selected)
                    OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                } else {
                    screen.launchCoordinator.loadError = probe.error
                    null
                }
            },
            customTmxErrorProvider = { screen.skirmishMapState.error ?: currentLobbyStatusMessage() },
            visualsProvider = { screen.inGameScreen.activeVisuals ?: screen.visualState?.latestPreparedAssets },
            originalDirectoryProvider = { screen.packSettings.currentOriginalDirectory() },
            soundSink = screen.outGameSoundSink,
        ).also {
            screen.stage.addActor(SafePageLayer(it))
            created += { it.close() }
        }
        screen.outGameShell.skirmishLobbyScreen = SkirmishLobbyScreen(
            warning = screen.imports.modal,
            skin = screen.skin,
            appShell = screen.appShell,
            lobbyState = screen.skirmishLobbyState,
            themeProvider = screen.themeController.uiThemeProvider,
            iconsProvider = { screen.outGameControlIcons },
            fontsProvider = { screen.themeController.fontSet },
            fallbackFontProvider = { screen.themeController.fallbackFont ?: screen.skin.getFont("default") },
            canStartProvider = { screen.launchCoordinator.canStartFromSkirmishLobby() },
            statusMessageProvider = { currentLobbyStatusMessage() },
            onNavigateBack = { screen.appShell.handleBackKey(requireMainMenuExitConfirm = false) },
            // Resolve the destination on return. SAF may have disposed the actor that opened this picker.
            onOpenMapPicker = { currentId, _ ->
                openMapPicker(currentId, MapPickerFilter.SKIRMISH) { chosen ->
                    screen.launchCoordinator.lobbyExplicitMapChosen = true
                    chosen.tmxPath?.let { tmx ->
                        screen.skirmishMapState.select(tmx, screen.packSettings.currentOriginalDirectory(), chosen.localizedTitle())
                    }
                    screen.skirmishLobbyScreen.applySelectedMap(chosen)
                }
            },
            onStartMatch = { config ->
                screen.launchCoordinator.launchFromSkirmishLobby(config)
                screen.skirmishLobbyState.beginNextGame()
            },
            onConfigMutated = {
                screen.launchCoordinator.loadError = null
                screen.outGameShell.invalidate()
                if (screen.presentationReady) screen.updateHud()
            },
            visualsProvider = { screen.inGameScreen.activeVisuals ?: screen.visualState?.latestPreparedAssets },
            originalDirectoryProvider = { screen.packSettings.currentOriginalDirectory() },
            soundSink = screen.outGameSoundSink,
        ).also {
            it.onLoadMatch = { screen.saveControls.show(false) }
            it.onOpenReplays = { screen.replayControls.show() }
            screen.stage.addActor(SafePageLayer(it))
            created += { it.close() }
        }
    }

    private fun buildSandboxLoadingAndSettingsScreens(created: MutableList<() -> Unit>) {
        screen.outGameShell.testAndSandboxScreen = TestAndSandboxScreen(
            warning = screen.imports.modal,
            skin = screen.skin,
            freeSandboxState = screen.freeSandboxLobbyState,
            testScenes = screen.testScenes,
            development = screen.developmentFlag,
            testScenarioSeed = screen.testScenarioSeedPath,
            alternateStartSeed = screen.alternateStartSeedPath,
            cameraStartSeed = screen.cameraStartSeedPath,
            themeProvider = screen.themeController.uiThemeProvider,
            iconsProvider = { screen.outGameControlIcons },
            fontsProvider = { screen.themeController.fontSet },
            fallbackFontProvider = { screen.themeController.fallbackFont ?: screen.skin.getFont("default") },
            canStartBaseProvider = { screen.visualState?.canStart != false && screen.packState.canStart },
            canStartTestSceneProvider = { screen.visualState?.canStart != false && !screen.packState.busy },
            statusMessageProvider = { currentLobbyStatusMessage() ?: screen.exportNotice },
            onNavigateBack = { screen.appShell.handleBackKey(requireMainMenuExitConfirm = false) },
            // Resolve the destination on return. SAF may have disposed the actor that opened this picker.
            onOpenMapPicker = { currentId, _ ->
                openMapPicker(currentId, MapPickerFilter.FREE_SANDBOX) { screen.testAndSandboxScreen.applySelectedMap(it) }
            },
            onImportFile = screen.hostPort::chooseExternalFile,
            onLoadCustomTmxPath = { rawPath ->
                val origDir = screen.packSettings.currentOriginalDirectory()
                val probe = SkirmishMapSelectionState()
                if (probe.selectPath(rawPath, origDir)) {
                    val sel = checkNotNull(probe.selected)
                    OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                } else {
                    screen.launchCoordinator.loadError = probe.error
                    null
                }
            },
            onTestSceneMutated = { onTestSceneSelectionChanged() },
            onBenchmark = { screen.benchmark.request(SeaBenchmark(original = it, fps = screen.frameRateLimit)) },
            hasShore = { screen.packSettings.currentOriginalDirectory()?.resolve("assets/maps/skirmish/[p6]Shore to Shore (6p).tmx")
                ?.let { java.nio.file.Files.isRegularFile(it) } == true },
            onReplayAction = { screen.replayAction(it) },
            onEnterFreeSandbox = { config ->
                screen.launchCoordinator.launchFromFreeSandbox(config)
                screen.freeSandboxLobbyState.beginNextGame()
            },
            canRebuild = {
                screen.launch.canEdit && !screen.packState.busy &&
                    screen.visualState?.canStart != false
            },
            rebuilding = { screen.packSettings.reload.rebuilding && screen.packState.reloading },
            cancelRebuild = { screen.packSettings.cancelReload() },
            onRebuild = { config ->
                screen.packSettings.rebuildFree(config, screen.launchCoordinator::launchReloadedSandbox)
            },
            onLoadTestScene = { followScriptedCamera -> screen.launchCoordinator.launchFromTestScenes(followScriptedCamera) },
            onStateMutated = {
                screen.packSettings.reload.cancelIfLeft()
                screen.launchCoordinator.loadError = null
                screen.outGameShell.invalidate()
                if (screen.presentationReady) screen.updateHud()
            },
            visualsProvider = { screen.inGameScreen.activeVisuals ?: screen.visualState?.latestPreparedAssets },
            originalDirectoryProvider = { screen.packSettings.currentOriginalDirectory() },
            soundSink = screen.outGameSoundSink,
        ).also {
            screen.stage.addActor(SafePageLayer(it))
            created += { it.close() }
        }
        screen.outGameShell.matchLoadingScreen = MatchLoadingScreen(
            skin = screen.skin,
            themeProvider = screen.themeController.uiThemeProvider,
            fontsProvider = { screen.themeController.fontSet },
            fallbackFontProvider = { screen.themeController.fallbackFont ?: screen.skin.getFont("default") },
            onCancelLoading = { screen.launchCoordinator.leaveMatch() },
            visualsProvider = { screen.inGameScreen.activeVisuals ?: screen.visualState?.latestPreparedAssets },
            originalDirectoryProvider = { screen.packSettings.currentOriginalDirectory() },
            soundSink = screen.outGameSoundSink,
        ).also {
            it.isVisible = false
            screen.stage.addActor(SafePageLayer(it))
            created += { it.close() }
        }
        screen.lastObservedTouchControls = screen.effectiveTouchControls
        screen.outGameShell.settingsScreen = SettingsScreen(
            environment = screen.environment,
            mobile = screen.isAndroidPlatform,
            credits = { screen.bgmController.credits },
            copySummary = screen.offline::copy,
            openDirectory = screen.offline::openLogs,
            skin = screen.skin,
            appShell = screen.appShell,
            settingsStore = screen.effectiveSettingsStore,
            themeProvider = screen.themeController.uiThemeProvider,
            iconsProvider = { screen.outGameControlIcons },
            fontsProvider = { screen.themeController.fontSet },
            fallbackFontProvider = { screen.themeController.fallbackFont ?: screen.skin.getFont("default") },
            showExtractOriginalButton = screen.visualState?.supportsOriginalResourceExtraction == true ||
                screen.visualState?.supportsOriginalImageExtraction == true,
            resourcePacksProvider = { screen.packSettings.buildSettingsResourcePackEntries() },
            contentPacksProvider = { screen.packSettings.buildSettingsContentPackEntries() },
            resourceStatusProvider = {
                val err = screen.visualState?.error
                val msg = err ?: (if (screen.visualState?.busy == true && !screen.visualState.isPreviewBusy) screen.visualState.operationLabel else null)
                msgOrNull(msg) to (err != null)
            },
            contentStatusProvider = { screen.packSettings.contentNotice() },
            contentBusyProvider = { screen.packState.busy },
            onReloadContent = {
                if (screen.packState.reloading) screen.packSettings.cancelReload()
                else screen.packSettings.reloadEnabled()
            },
            onNavigateBack = {
                if (screen.inGameScreen.inMatchSettingsOpen) {
                    screen.closeInMatchSettings()
                } else {
                    screen.appShell.handleBackKey(requireMainMenuExitConfirm = false)
                }
            },
            onLanguageChanged = { screen.refreshLanguage(screen.effectiveSettingsStore.languagePacks.isNotEmpty()) },
            onThemeChanged = { themeId -> screen.setBuiltInTheme(themeId, persist = false) },
            onPreviewUiScale = { mult -> screen.setUserScaleMultiplier(mult, persist = false) },
            onCommitUiScale = { mult -> screen.setUserScaleMultiplier(mult, persist = false) },
            onRevertUiScale = { mult -> screen.setUserScaleMultiplier(mult, persist = false) },
            onAudioOrControlsChanged = { updated ->
                MatchPlayerColors.colorblindModeEnabled = updated.colorblindPalette
                screen.bgmController.applySettings(updated)
                val nowTouch = screen.effectiveTouchControls
                val touchModeFlipped = screen.lastObservedTouchControls != null && screen.lastObservedTouchControls != nowTouch
                screen.lastObservedTouchControls = nowTouch
                if (screen.launch.canEdit) {
                    screen.launch.configure(
                        screen.launch.configuration.copy(
                            options = screen.launch.configuration.options.copy(
                                deploymentEnabled = screen.developmentFlag,
                                cameraJoystickEnabled = updated.touchCameraJoystick,
                            ),
                        ),
                    )
                    if (screen.outGameShell.bridgeControlsInitialized) screen.outGameShell.cameraJoystickBox.isChecked = updated.touchCameraJoystick
                }
                if (touchModeFlipped) {
                    screen.cleanupInputStateOnControlModeSwitch()
                } else {
                    screen.inGameScreen.clearTouchPreviewIfReady()
                }
                if (screen.outGameShell.screensInitialized) {
                    screen.mainMenuScreen.syncModalInteractiveState()
                }
                screen.outGameShell.invalidate()
                screen.recomputeDisplaySafeInsets()
                if (screen.presentationReady) {
                    if (Gdx.graphics != null && Gdx.graphics.width > 0 && Gdx.graphics.height > 0) {
                        screen.resize(Gdx.graphics.width, Gdx.graphics.height)
                    }
                    screen.updateHud()
                }
            },
            onOpenResourceFolder = {
                val dir = screen.effectiveSettingsStore.file.parent?.resolve("resource-packs")
                    ?: Paths.get("resource-packs").toAbsolutePath().normalize()
                runCatching { Files.createDirectories(dir) }
                dir.toString()
            },
            onOpenContentFolder = {
                val dir = screen.effectiveSettingsStore.file.parent?.resolve("content-packs")
                    ?: screen.launchCoordinator.activeRoot.toAbsolutePath().normalize()
                runCatching { Files.createDirectories(dir) }
                dir.toString()
            },
            onMoveResourcePack = { packId, delta -> screen.packSettings.moveSettingsResourcePack(packId, delta) },
            onSetResourcePackEnabled = { packId, enabled -> screen.packSettings.setSettingsResourcePackEnabled(packId, enabled) },
            onGetResourcePackOptionValues = { packId -> screen.effectiveSettingsStore.effective.optionsForPack(packId) },
            onSetResourcePackOption = { packId, optionId, value -> screen.packSettings.setSettingsResourcePackOption(packId, optionId, value) },
            onResetResourcePackOptions = { packId -> screen.packSettings.resetSettingsResourcePackOptions(packId) },
            onImportFile = screen.hostPort::chooseExternalFile,
            onBenchmark = { screen.benchmark.request(SeaBenchmark(fps = screen.frameRateLimit)) },
            onImportResourcePackPath = { rawPath -> screen.packSettings.importResourcePackPath(rawPath) },
            onExtractOriginalResourcePath = { rawPath -> screen.packSettings.extractOriginalResourcePath(rawPath) },
            onMoveContentPack = { packId, delta -> screen.packSettings.moveSettingsContentPack(packId, delta) },
            onSetContentPackEnabled = { packId, enabled -> screen.packSettings.setSettingsContentPackEnabled(packId, enabled) },
            onImportContentPackPath = { rawPath -> screen.packSettings.importContentPackPath(rawPath) },
            touchControlsProvider = { screen.effectiveTouchControls },
            formFactorProvider = { screen.effectiveDeviceFormFactor },
            soundSink = screen.outGameSoundSink,
        ).also {
            it.isVisible = false
            screen.stage.addActor(SafePageLayer(it))
            created += { it.close() }
        }
    }

    private fun buildLegacyBridgePanels() {
        screen.outGameShell.createLateBridgeActors(
            skin = screen.skin,
            stage = screen.stage,
            alternateStartSeedPresent = screen.alternateStartSeedPath != null,
            onOpenDevTestScenes = {
                screen.testAndSandboxScreen.selectMode(TestSandboxMode.TEST_SCENES)
                screen.openSettingsPage(BootstrapScreen.StartupPage.DEVELOPMENT)
            },
            onRetryContentQualification = {
                screen.launchCoordinator.resetContentQualification()
                screen.launchCoordinator.refreshContentQualification()
                screen.updateHud()
            },
            onOpenSetup = { screen.showStartupPage(BootstrapScreen.StartupPage.SETUP) },
            onNavigateBack = { screen.appShell.handleBackKey(requireMainMenuExitConfirm = false) },
            onQuitApp = { Gdx.app.exit() },
            onStartMatch = { screen.launchCoordinator.requestLoad() },
            onOpenResourcesTab = { screen.openSettingsPage(BootstrapScreen.StartupPage.RESOURCES) },
            onOpenContentTab = {
                if (screen.testScenes.selected) {
                    screen.testScenes.useCustomContent()
                    screen.outGameShell.rootField.text = screen.customRootText
                }
                screen.openSettingsPage(BootstrapScreen.StartupPage.CONTENT)
            },
            onOpenDevelopmentTab = { screen.openSettingsPage(BootstrapScreen.StartupPage.DEVELOPMENT) },
            onOpenSkirmishMapsTab = {
                openMapPicker(
                    currentMapId = screen.skirmishMapState.selected?.path?.fileName?.toString()?.removeSuffix(".tmx")
                        ?: OutGameMapCatalog.defaultEntry().id,
                    filter = MapPickerFilter.SKIRMISH,
                ) { chosen ->
                    val tmx = chosen.tmxPath
                    if (tmx != null) {
                        screen.skirmishMapState.select(tmx, screen.packSettings.currentOriginalDirectory(), chosen.localizedTitle())
                        if (screen.skirmishMapState.hasSelection && screen.testScenes.selected) {
                            screen.testScenes.useCustomContent()
                            screen.outGameShell.rootField.text = screen.customRootText
                        }
                        recordSkirmishMapChoiceEvidence()
                        screen.launchCoordinator.loadError = null
                        screen.outGameShell.invalidate()
                        screen.updateHud()
                    }
                }
            },
        )
        screen.outGameShell.visualPanel = screen.visualState?.let { state ->
            VisualAssetSettingsPanel(
                state,
                screen.skin,
                contentChoice = { screen.testScenes.choice?.content ?: screen.packState.choice() },
            ) {
                screen.packSettings.onVisualPanelChanged(state, screen.clientEvidence)
            }.also { it.setBounds(150f, 114f, 660f, 440f); screen.stage.addActor(it) }
        }
        screen.outGameShell.packPanel = ContentPackPanel(screen.packState, screen.skin) {
            screen.packSettings.onContentPackPanelChanged(screen.clientEvidence)
        }.also { it.setBounds(150f, 114f, 660f, 440f); screen.stage.addActor(it) }
        screen.outGameShell.packPanel?.onEncyclopedia = screen.encyclopedia::open
        screen.skirmishLobbyScreen.onEncyclopedia = screen.encyclopedia::open
        screen.settingsScreen.onEncyclopedia = screen.encyclopedia::open
        val discoveredSandboxSeeds = buildList {
            screen.testScenarioSeedPath?.let { add("Command Center" to it) }
            screen.alternateStartSeedPath?.let { add("Modular Spider" to it) }
            screen.cameraStartSeedPath?.let { add("Camera Demo" to it) }
        }
        screen.outGameShell.skirmishMapPanel = SkirmishMapPanel(
            screen.skirmishMapState,
            screen.skin,
            originalDirectoryProvider = { screen.packSettings.currentOriginalDirectory() },
            themeProvider = screen.themeController.uiThemeProvider,
            sandboxPresetSeeds = discoveredSandboxSeeds,
            onSelectSandboxSeed = { seed ->
                screen.testScenes.choose(seed)
                if (screen.testScenes.selected) {
                    if (!screen.outGameShell.rootField.isDisabled) screen.customRootText = screen.outGameShell.rootField.text
                    screen.testScenes.choice?.let { screen.outGameShell.rootField.text = it.root.toString() }
                }
            },
            onClearSandboxSeed = {
                if (screen.testScenes.selected) {
                    screen.testScenes.useCustomContent()
                    screen.outGameShell.rootField.text = screen.customRootText
                }
            },
            onChanged = {
                if (screen.skirmishMapState.hasSelection && screen.testScenes.selected) {
                    screen.testScenes.useCustomContent()
                    screen.outGameShell.rootField.text = screen.customRootText
                }
                recordSkirmishMapChoiceEvidence()
                screen.launchCoordinator.loadError = null
                screen.outGameShell.invalidate()
                screen.updateHud()
            },
            visualsProvider = { screen.inGameScreen.activeVisuals ?: screen.visualState?.latestPreparedAssets },
        ).also {
            it.setBounds(150f, 114f, 660f, 440f)
            screen.stage.addActor(it)
            screen.initialSkirmishMapPath?.let { preselected ->
                val probe = SkirmishMapSelectionState()
                if (probe.select(preselected, screen.packSettings.currentOriginalDirectory())) {
                    val sel = checkNotNull(probe.selected)
                    val entry = OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map)
                    screen.imports.modal.select(entry) {
                        screen.skirmishMapState.accept(sel)
                        screen.launchCoordinator.lobbyExplicitMapChosen = true
                        screen.skirmishLobbyState.selectMapEntry(entry)
                        if (screen.outGameShell.screensInitialized) screen.skirmishLobbyScreen.syncControlsFromState()
                        it.refresh()
                    }
                } else screen.launchCoordinator.loadError = probe.error
            }
            val overrideEntry = screen.initialCatalogEntryOverrideValue
            val sceneId = screen.initialCatalogSceneIdValue
            if (!screen.skirmishMapState.hasSelection && overrideEntry != null) {
                if (screen.skirmishMapState.selectCatalog(overrideEntry)) {
                    it.refresh()
                }
            } else if (!screen.skirmishMapState.hasSelection && sceneId != null) {
                if (screen.skirmishMapState.selectCatalog(sceneId)) {
                    it.refresh()
                }
            }
        }
        screen.outGameShell.testScenePanel = TestScenarioPanel(
            screen.testScenes,
            screen.testScenarioSeedPath,
            screen.alternateStartSeedPath,
            screen.cameraStartSeedPath,
            screen.skin,
        ) {
            onTestSceneSelectionChanged()
        }.also { it.setBounds(150f, 114f, 660f, 440f); screen.stage.addActor(it) }
    }

    fun openMapPicker(
        currentMapId: String?,
        filter: MapPickerFilter = MapPickerFilter.SKIRMISH,
        onMapSelected: (MapPickerEntry) -> Unit,
    ) {
        val extraCustom = screen.skirmishMapState.selected?.let { sel ->
            listOf(OutGameMapCatalog.entryFromCustomTmx(sel.path, sel.displayName, sel.map))
        }.orEmpty()
        screen.mapPickerScreen.open(currentMapId, filter, extraCustom, onMapSelected)
    }

    private fun currentLobbyStatusMessage(): String? =
        screen.launchCoordinator.loadError
            ?: screen.skirmishMapState.error
            ?: screen.packState.reloadError?.let { screen.packSettings.reload.failureDetail().substringBefore('\n') }
            ?: screen.packState.error
            ?: screen.packState.compositionError
            ?: screen.visualState?.error
            ?: (if (screen.visualState?.canStart == false) screen.visualState.operationLabel else null)

    private fun onTestSceneSelectionChanged() {
        if (screen.visualState?.busy == true) screen.visualState.cancel()
        if (screen.testScenes.selected) {
            screen.launchCoordinator.lobbyExplicitMapChosen = false
            screen.skirmishMapState.clear()
            if (screen.outGameShell.bridgeControlsInitialized && !screen.outGameShell.rootField.isDisabled) {
                screen.customRootText = screen.outGameShell.rootField.text
            }
            screen.testScenes.choice?.let { if (screen.outGameShell.bridgeControlsInitialized) screen.outGameShell.rootField.text = it.root.toString() }
        } else if (screen.outGameShell.bridgeControlsInitialized) {
            screen.outGameShell.rootField.text = screen.customRootText
        }
        val selected = screen.testScenes.choice
        screen.clientEvidence.record("test-scenario-choice") {
            mapOf(
                "selected" to screen.testScenes.selected,
                "id" to selected?.id,
                "seed" to selected?.seed?.toString(),
                "inputRoot" to selected?.root?.toString(),
                "unitId" to selected?.content?.unitId,
                "error" to screen.testScenes.error,
            )
        }
        screen.launchCoordinator.loadError = null
        screen.outGameShell.invalidate()
        if (screen.presentationReady) screen.updateHud()
    }

    private fun recordSkirmishMapChoiceEvidence() {
        screen.clientEvidence.record("skirmish-map-choice") {
            mapOf(
                "selected" to screen.skirmishMapState.hasSelection,
                "path" to screen.skirmishMapState.selected?.path?.toString(),
                "catalogSceneId" to screen.skirmishMapState.selectedCatalog?.entry?.id,
                "displayName" to screen.skirmishMapState.activeDisplayName,
                "error" to screen.skirmishMapState.error,
            )
        }
    }

    private fun msgOrNull(raw: String?): String? = raw?.takeIf { it.isNotBlank() }
}

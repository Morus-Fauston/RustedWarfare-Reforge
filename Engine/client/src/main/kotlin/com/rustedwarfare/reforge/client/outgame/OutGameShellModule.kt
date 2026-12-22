package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.scenes.scene2d.Actor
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
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Encapsulates out-of-game screen visibility/layout reconciliation and hidden setup/automation
 * bridge controls (`ENG-P023-004` H-07).
 *
 * Key invariant:
 * - Preserves the exact Stage actor identities and order required by Android `SandboxSetupProbe`
 *   and PC/Android `DrawnAction` / `automationStatus` contracts;
 * - Uses [OutGameSyncKey] so that during an active match (`hasSession == true`), hidden menu
 *   controls and out-game screens are reconciled once on match entry and skipped in `O(1)` on all
 *   steady-state gameplay frames (eliminating 30+ hidden widget updates per frame).
 */
internal class OutGameShellModule {
    internal enum class Page { HOME, SETUP, CONTENT, RESOURCES, DEVELOPMENT, MAPS }

    lateinit var dynamicMapBackdrop: DynamicMapBackdrop
    lateinit var mainMenuScreen: MainMenuScreen
    lateinit var mapPickerScreen: MapPickerScreen
    lateinit var skirmishLobbyScreen: SkirmishLobbyScreen
    lateinit var testAndSandboxScreen: TestAndSandboxScreen
    lateinit var matchLoadingScreen: MatchLoadingScreen
    lateinit var settingsScreen: SettingsScreen

    // Hidden out-of-game setup bridge controls preserved for SandboxSetupProbe and PlatformSessionRunner
    lateinit var cameraJoystickBox: CheckBox
    lateinit var deploymentBox: CheckBox
    lateinit var noNukesBox: CheckBox
    lateinit var rootField: TextField
    lateinit var modeBox: SelectBox<String>
    lateinit var shareBox: CheckBox
    lateinit var startButton: TextButton
    lateinit var exitButton: TextButton
    lateinit var contentLabel: Label
    lateinit var visualsTab: TextButton
    lateinit var packTab: TextButton
    lateinit var setupButton: TextButton
    lateinit var retryContentButton: TextButton
    lateinit var menuBackButton: TextButton
    lateinit var quitButton: TextButton
    lateinit var previewHeading: Label
    lateinit var startupTitle: Label
    lateinit var startupStatus: Label
    lateinit var startupNotice: ScrollPane
    lateinit var startupFrame: Image
    lateinit var mapPreview: Actor
    lateinit var devTestScenesRelay: Actor
    lateinit var testSceneTab: TextButton
    lateinit var skirmishMapTab: TextButton

    var visualPanel: VisualAssetSettingsPanel? = null
    var packPanel: ContentPackPanel? = null
    var skirmishMapPanel: SkirmishMapPanel? = null
    var testScenePanel: TestScenarioPanel? = null

    val screensInitialized: Boolean
        get() = ::mainMenuScreen.isInitialized &&
            ::mapPickerScreen.isInitialized &&
            ::skirmishLobbyScreen.isInitialized &&
            ::testAndSandboxScreen.isInitialized &&
            ::matchLoadingScreen.isInitialized &&
            ::settingsScreen.isInitialized &&
            ::dynamicMapBackdrop.isInitialized

    val bridgeControlsInitialized: Boolean
        get() = ::startButton.isInitialized && ::modeBox.isInitialized && ::rootField.isInitialized

    internal data class OutGameSyncKey(
        val hasSession: Boolean,
        val inMatchSettingsOpen: Boolean,
        val canEdit: Boolean,
        val loading: Boolean,
        val preparationStatus: String?,
        val error: String?,
        val language: UiLanguage,
        val page: Page,
        val stageWidth: Float,
        val stageHeight: Float,
        val themeIdentity: Int,
        val fontsIdentity: Int,
        val touchControls: Boolean,
        val deviceFormFactor: DeviceFormFactor = if (touchControls) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP,
        val testSceneSelected: Boolean,
        val testSceneError: String?,
        val packBusy: Boolean,
        val packError: String?,
        val packCompositionError: String?,
        val visualBusy: Boolean,
        val visualPreviewBusy: Boolean,
        val visualCanStart: Boolean,
        val visualError: String?,
        val canStartMatch: Boolean,
        val rootFieldBlank: Boolean,
        val skirmishHasSelection: Boolean,
        val catalogKnownLimitation: String?,
    )

    private var lastSyncKey: OutGameSyncKey? = null
    internal var syncRecomputeCountForTest: Long = 0L
        private set

    fun invalidate() {
        lastSyncKey = null
    }

    fun resetForPresentationDispose() {
        lastSyncKey = null
        visualPanel = null
        packPanel = null
        skirmishMapPanel = null
        testScenePanel = null
    }

    fun createEarlyBridgeActors(
        skin: Skin,
        stage: Stage,
        touchControlsProvider: () -> Boolean,
        initialRootFieldText: String,
        initialOptions: SandboxOptions,
        canEditLaunch: () -> Boolean,
        onConfigureOptions: ((SandboxOptions) -> SandboxOptions) -> Unit,
        onRootFieldEdited: (String) -> Unit,
        onLeaveMatch: () -> Unit,
    ) {
        exitButton = createStageButton(skin, stage, "Return to menu", 752f, 72f, 176f, onLeaveMatch)
        contentLabel = createStageLabel(skin, stage, "Content folder", 752f, 378f, 176f, 24f)
        rootField = TextField(initialRootFieldText, skin).also {
            it.setOnlyFontChars(false)
            it.setBounds(752f, 312f, 176f, 34f)
            stage.addActor(it)
            it.isDisabled = touchControlsProvider()
            it.addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor) {
                    onRootFieldEdited(it.text)
                }
            })
        }
        modeBox = SelectBox<String>(skin).also {
            it.setItems("NoFog", "Memory", "Hardcore", "BasicFog")
            it.selectedIndex = initialOptions.mode.ordinal
            it.setBounds(752f, 264f, 176f, 40f)
            it.addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor) {
                    if (canEditLaunch()) {
                        onConfigureOptions { opts -> opts.copy(mode = SandboxMode.entries[modeBox.selectedIndex]) }
                    }
                }
            })
            stage.addActor(it)
        }
        shareBox = CheckBox(" Shared vision", skin).also {
            it.isChecked = initialOptions.shareAlliedVision
            it.setBounds(752f, 216f, 176f, 40f)
            it.addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor) {
                    if (canEditLaunch()) {
                        onConfigureOptions { opts -> opts.copy(shareAlliedVision = shareBox.isChecked) }
                    }
                }
            })
            stage.addActor(it)
        }
        deploymentBox = CheckBox(" Sandbox deployment", skin).also {
            it.isChecked = initialOptions.deploymentEnabled
            it.setBounds(752f, 176f, 176f, 40f)
            it.addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor) {
                    if (canEditLaunch()) {
                        onConfigureOptions { opts -> opts.copy(deploymentEnabled = deploymentBox.isChecked) }
                    }
                }
            })
            stage.addActor(it)
        }
        noNukesBox = CheckBox(" No nukes", skin).also {
            it.isChecked = !initialOptions.nukesEnabled
            it.setBounds(752f, 136f, 176f, 36f)
            it.addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor) {
                    if (canEditLaunch()) {
                        onConfigureOptions { opts -> opts.copy(nukesEnabled = !noNukesBox.isChecked) }
                    }
                }
            })
            stage.addActor(it)
        }
        cameraJoystickBox = CheckBox(" Camera joystick", skin).also {
            it.isChecked = initialOptions.cameraJoystickEnabled
            it.addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor) {
                    if (touchControlsProvider() && canEditLaunch()) {
                        onConfigureOptions { opts -> opts.copy(cameraJoystickEnabled = cameraJoystickBox.isChecked) }
                    }
                }
            })
            stage.addActor(it)
        }
        startupFrame = Image(skin.newDrawable("white", Color(.14f, .17f, .15f, 1f))).also {
            it.touchable = Touchable.disabled
            stage.addActor(it)
            it.zIndex = 0
        }
    }

    fun createLateBridgeActors(
        skin: Skin,
        stage: Stage,
        alternateStartSeedPresent: Boolean,
        onOpenDevTestScenes: () -> Unit,
        onRetryContentQualification: () -> Unit,
        onOpenSetup: () -> Unit,
        onNavigateBack: () -> Unit,
        onQuitApp: () -> Unit,
        onStartMatch: () -> Unit,
        onOpenResourcesTab: () -> Unit,
        onOpenContentTab: () -> Unit,
        onOpenDevelopmentTab: () -> Unit,
        onOpenSkirmishMapsTab: () -> Unit,
    ) {
        devTestScenesRelay = object : Actor() {
            override fun draw(batch: Batch, parentAlpha: Float) = Unit
        }.also { relay ->
            relay.isVisible = false
            relay.touchable = Touchable.enabled
            relay.addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean = pointer == 0
                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer == 0 && x in 0f..relay.width && y in 0f..relay.height) {
                        onOpenDevTestScenes()
                    }
                }
            })
            stage.addActor(relay)
        }
        startupTitle = createStageLabel(skin, stage, "", 130f, 616f, 700f, 52f).apply {
            setAlignment(Align.center)
            setFontScale(1.9f)
        }
        previewHeading = createStageLabel(skin, stage, "", 178f, 449f, 256f, 52f).apply {
            setAlignment(Align.topLeft)
        }
        mapPreview = object : Actor() {
            override fun draw(batch: Batch, parentAlpha: Float) = Unit
        }.apply {
            setBounds(178f, 213f, 256f, 174f)
            touchable = Touchable.disabled
        }
        stage.addActor(mapPreview)
        startupStatus = Label("", skin).apply {
            setAlignment(Align.center)
            setWrap(true)
        }
        startupNotice = ScrollPane(
            startupStatus,
            ScrollPane.ScrollPaneStyle().apply {
                vScrollKnob = skin.newDrawable("white", Color(.45f, .55f, .48f, 1f)).apply { minWidth = 6f }
            },
        ).apply {
            setBounds(146f, 122f, 668f, 48f)
            setScrollingDisabled(true, false)
            setFadeScrollBars(false)
            setOverscroll(false, false)
        }
        stage.addActor(startupNotice)
        retryContentButton = createStageButton(skin, stage, "Check again", 178f, 174f, 144f, onRetryContentQualification).apply {
            height = 34f
        }
        setupButton = createStageButton(skin, stage, "Skirmish", 346f, 359f, 268f, onOpenSetup)
        menuBackButton = createStageButton(skin, stage, "Back", 146f, 76f, 136f, onNavigateBack)
        quitButton = createStageButton(skin, stage, "Quit", 346f, 187f, 268f, onQuitApp)
        startButton = createStageButton(skin, stage, "Start", 752f, 96f, 176f, onStartMatch)

        visualsTab = createStageButton(skin, stage, "Resource packs", 40f, 568f, 176f, onOpenResourcesTab)
        packTab = createStageButton(skin, stage, "Content pack", 232f, 568f, 176f, onOpenContentTab)
        testSceneTab = createStageButton(
            skin,
            stage,
            if (!alternateStartSeedPresent) "Development" else "Starting units",
            424f,
            568f,
            176f,
            onOpenDevelopmentTab,
        )
        skirmishMapTab = createStageButton(skin, stage, "Maps & Scenes", 424f, 568f, 128f, onOpenSkirmishMapsTab)
    }

    fun syncBridgeOptions(options: SandboxOptions) {
        if (::modeBox.isInitialized) modeBox.selectedIndex = options.mode.ordinal
        if (::shareBox.isInitialized) shareBox.isChecked = options.shareAlliedVision
        if (::noNukesBox.isInitialized) noNukesBox.isChecked = !options.nukesEnabled
        if (::deploymentBox.isInitialized) deploymentBox.isChecked = options.deploymentEnabled
        if (::cameraJoystickBox.isInitialized) cameraJoystickBox.isChecked = options.cameraJoystickEnabled
    }

    fun syncIfNeeded(
        activeDisplaySafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO,
        stage: Stage,
        stageWidth: Float,
        stageHeight: Float,
        currentSession: SandboxSession?,
        inMatchSettingsOpen: Boolean,
        canEdit: Boolean,
        loading: Boolean,
        preparationStatus: String?,
        loadError: String?,
        language: UiLanguage,
        page: Page,
        themeIdentity: Int,
        fontsIdentity: Int,
        touchControls: Boolean,
        development: Boolean,
        evidenceEnabled: Boolean,
        testScenes: TestScenarioMenu,
        packState: ContentPackSelectionSession,
        visualState: VisualAssetSettingsSession?,
        skirmishMapState: SkirmishMapSelectionState,
        qualifiedFailureMessage: String?,
        checkingContentInFlight: Boolean,
        canStartMatch: Boolean,
        deviceFormFactor: DeviceFormFactor = if (touchControls) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP,
    ) {
        if (!screensInitialized || !bridgeControlsInitialized) return
        val hasSession = currentSession != null
        // While in an active match (without in-match settings open), out-of-game bridge/menu diagnostics do not change
        // gameplay visuals; collapse volatile out-game fields so OutGameSyncKey stays O(1) invariant across match steps.
        val key = if (hasSession && !inMatchSettingsOpen) {
            OutGameSyncKey(
                hasSession = true,
                inMatchSettingsOpen = false,
                canEdit = false,
                loading = false,
                preparationStatus = null,
                error = null,
                language = language,
                page = page,
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                themeIdentity = themeIdentity,
                fontsIdentity = fontsIdentity,
                touchControls = touchControls,
                deviceFormFactor = deviceFormFactor,
                testSceneSelected = false,
                testSceneError = null,
                packBusy = false,
                packError = null,
                packCompositionError = null,
                visualBusy = false,
                visualPreviewBusy = false,
                visualCanStart = true,
                visualError = null,
                canStartMatch = false,
                rootFieldBlank = false,
                skirmishHasSelection = false,
                catalogKnownLimitation = null,
            )
        } else {
            OutGameSyncKey(
                hasSession = hasSession,
                inMatchSettingsOpen = inMatchSettingsOpen,
                canEdit = canEdit,
                loading = loading,
                preparationStatus = preparationStatus,
                error = loadError,
                language = language,
                page = page,
                stageWidth = stageWidth,
                stageHeight = stageHeight,
                themeIdentity = themeIdentity,
                fontsIdentity = fontsIdentity,
                touchControls = touchControls,
                deviceFormFactor = deviceFormFactor,
                testSceneSelected = testScenes.selected,
                testSceneError = testScenes.error,
                packBusy = packState.busy,
                packError = packState.error,
                packCompositionError = packState.compositionError,
                visualBusy = visualState?.busy == true,
                visualPreviewBusy = visualState?.isPreviewBusy == true,
                visualCanStart = visualState?.canStart != false,
                visualError = visualState?.error,
                canStartMatch = canStartMatch,
                rootFieldBlank = rootField.text.isBlank(),
                skirmishHasSelection = skirmishMapState.hasSelection,
                catalogKnownLimitation = skirmishMapState.selectedCatalog?.entry?.knownLimitation,
            )
        }
        if (key == lastSyncKey) return
        lastSyncKey = key
        syncRecomputeCountForTest++

        val setup = !hasSession && !loading && page == Page.SETUP
        val home = !hasSession && !loading && page == Page.HOME
        val mapPicking = !hasSession && !loading && page == Page.MAPS
        val sandboxPage = !hasSession && !loading && page == Page.DEVELOPMENT
        val loadingActive = !hasSession && loading
        val settingsPage = !hasSession && !loading && !setup && !home && !mapPicking && !sandboxPage
        val editable = canEdit && !loading
        val sxOff = ((stageWidth - 960f) * 0.5f).coerceAtLeast(0f)
        val syOff = ((stageHeight - 640f) * 0.5f).coerceAtLeast(0f)

        dynamicMapBackdrop.isVisible = !hasSession
        if (!hasSession) {
            dynamicMapBackdrop.setBounds(0f, 0f, stageWidth, stageHeight)
            dynamicMapBackdrop.zIndex = 0
        }

        fun layout(pageActor: Actor, update: (Float, Float) -> Unit) {
            val layer = pageActor.parent as? SafePageLayer
            if (layer != null) {
                layer.fit(stageWidth, stageHeight, activeDisplaySafeInsets)
                update(layer.width, layer.height)
                layer.toFront()
            } else {
                update(stageWidth, stageHeight)
                pageActor.toFront()
            }
        }

        mainMenuScreen.isVisible = home
        if (home) {
            layout(mainMenuScreen, mainMenuScreen::updateLayout)
        }
        if (!mapPicking && mapPickerScreen.isVisible) mapPickerScreen.close()
        mapPickerScreen.isVisible = mapPicking
        if (mapPicking) {
            layout(mapPickerScreen, mapPickerScreen::updateLayout)
        }
        skirmishLobbyScreen.isVisible = setup
        if (setup) {
            layout(skirmishLobbyScreen, skirmishLobbyScreen::updateLayout)
            UnifiedDropdown.bringOpenDropdownsToFront(stage)
        }
        devTestScenesRelay.isVisible = setup && development && evidenceEnabled
        if (devTestScenesRelay.isVisible) {
            devTestScenesRelay.setBounds(stageWidth - activeDisplaySafeInsets.right - 18f, stageHeight - activeDisplaySafeInsets.top - 18f, 14f, 14f)
            devTestScenesRelay.toFront()
        }
        testAndSandboxScreen.isVisible = sandboxPage
        if (sandboxPage) {
            testAndSandboxScreen.editable = editable
            layout(testAndSandboxScreen, testAndSandboxScreen::updateLayout)
            UnifiedDropdown.bringOpenDropdownsToFront(stage)
        }
        matchLoadingScreen.isVisible = loadingActive
        if (loadingActive) {
            layout(matchLoadingScreen, matchLoadingScreen::updateLayout)
        }
        val showSettingsOverlay = settingsPage || (hasSession && inMatchSettingsOpen)
        settingsScreen.isVisible = showSettingsOverlay
        if (showSettingsOverlay) {
            settingsScreen.inMatchMode = hasSession
            settingsScreen.resourcePackManager.busy = visualState?.let { it.busy && !it.isPreviewBusy } == true
            settingsScreen.contentPackManager.busy = packState.busy
            settingsScreen.refreshPackLists()
            layout(settingsScreen, settingsScreen::updateLayout)
            if (!hasSession) {
                UnifiedDropdown.bringOpenDropdownsToFront(stage)
            }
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
        if (!hasSession) {
            modeBox.setBounds(sxOff + 488f, syOff + 323f, 296f, 40f)
        }
        modeBox.isDisabled = !editable
        shareBox.isVisible = false
        if (!hasSession) {
            shareBox.setBounds(sxOff + 488f, syOff + 268f, 296f, 40f)
        }
        shareBox.isDisabled = !editable
        noNukesBox.isVisible = false
        noNukesBox.isDisabled = !editable
        deploymentBox.isVisible = false
        deploymentBox.isDisabled = !editable || !development || touchControls
        cameraJoystickBox.isVisible = false
        cameraJoystickBox.isDisabled = !editable || !touchControls
        startButton.isVisible = false
        startButton.isDisabled = loading || !canStartMatch
        exitButton.isVisible = false
        packTab.isVisible = false
        visualsTab.isVisible = false
        skirmishMapTab.isVisible = false
        testSceneTab.isVisible = false

        if (!hasSession) {
            val startupMessage = when {
                loading -> preparationStatus ?: "Preparing content and resources..."
                loadError != null -> loadError
                testScenes.selected && testScenes.error != null -> testScenes.error
                packState.error != null -> packState.error
                packState.compositionError != null -> packState.compositionError
                !skirmishMapState.hasSelection && qualifiedFailureMessage != null -> qualifiedFailureMessage
                visualState?.canStart == false -> visualState.error ?: "Apply the resource selection before starting."
                !skirmishMapState.hasSelection && checkingContentInFlight -> "Checking map and content..."
                !canStartMatch -> if (rootField.text.isBlank()) "Check and enable a base package in Content packs."
                else "Choose a checked content folder and enable any content packs you want to use."
                else -> skirmishMapState.selectedCatalog?.entry?.knownLimitation ?: ""
            }.orEmpty()
            if (!startupStatus.textEquals(startupMessage)) {
                startupStatus.setText(startupMessage)
            }
        }

        skirmishMapPanel?.isVisible = false
        testScenePanel?.let {
            it.isVisible = false
            it.setEditable(editable)
            if (!hasSession) {
                it.refresh(if (loading) preparationStatus ?: "Preparing scene..." else loadError)
            }
        }
        visualPanel?.let {
            it.isVisible = false
            it.setEditable(editable)
            if (!hasSession) {
                it.setStatus(if (loading) preparationStatus ?: "Preparing scene..." else loadError)
            }
        }
        packPanel?.let {
            it.isVisible = false
            it.setEditable(editable)
            if (!hasSession) {
                it.setStatus(if (loading) preparationStatus ?: "Preparing scene..." else loadError)
            }
        }
    }

    fun collectDrawnActions(
        entries: MutableList<DrawnAction>,
        currentSession: SandboxSession?,
        loading: Boolean,
        development: Boolean,
    ) {
        if (!bridgeControlsInitialized) return
        fun button(id: String, actor: TextButton) {
            entries += DrawnAction(id, actor, actor.text.toString(), enabled = !actor.isDisabled)
        }
        val lobbyVisible = currentSession == null && !loading && ::skirmishLobbyScreen.isInitialized && skirmishLobbyScreen.isVisible
        val sandboxVisible = currentSession == null && !loading && ::testAndSandboxScreen.isInitialized && testAndSandboxScreen.isVisible
        val settingsVisible = ::settingsScreen.isInitialized && settingsScreen.isVisible
        val loadingVisible = currentSession == null && loading && ::matchLoadingScreen.isInitialized && matchLoadingScreen.isVisible
        val modernDualColVisible = lobbyVisible || sandboxVisible || settingsVisible

        if (settingsVisible && currentSession != null) {
            entries += settingsScreen.drawnActions()
        }
        if (currentSession == null) {
            if (!modernDualColVisible && !loadingVisible) button("start-match", startButton)
            if (loadingVisible) {
                entries += matchLoadingScreen.drawnActions()
            } else if (!settingsVisible) {
                button("exit-match", exitButton)
            }
        }
        if (currentSession == null && !loading && ::mainMenuScreen.isInitialized && mainMenuScreen.isVisible) {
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
        } else if (currentSession == null && settingsVisible) {
            entries += settingsScreen.drawnActions()
        } else if (currentSession == null && !loading && ::mapPickerScreen.isInitialized && mapPickerScreen.isVisible) {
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
    }

    private fun createStageLabel(skin: Skin, stage: Stage, text: String, x: Float, y: Float, w: Float, h: Float): Label =
        Label(text, skin).also {
            it.setBounds(x, y - h, w, h)
            it.setAlignment(Align.topLeft)
            it.setWrap(true)
            it.touchable = Touchable.disabled
            stage.addActor(it)
        }

    private fun createStageButton(skin: Skin, stage: Stage, text: String, x: Float, y: Float, width: Float, clicked: () -> Unit): TextButton =
        TextButton(text, skin).also { button ->
            button.setBounds(x, y, width, 40f)
            button.addListener(object : ChangeListener() {
                override fun changed(event: ChangeEvent, actor: Actor) {
                    clicked()
                }
            })
            stage.addActor(button)
        }
}

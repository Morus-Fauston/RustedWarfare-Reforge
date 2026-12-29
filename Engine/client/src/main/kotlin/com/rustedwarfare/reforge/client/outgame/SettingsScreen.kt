package com.rustedwarfare.reforge.client.outgame
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.GlyphLayout
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*

/**
 * Unified 8-category Settings screen supporting both out-of-game navigation (`inMatchMode = false`)
 * and in-match modal overlay (`inMatchMode = true`, locking resource & content pack mutation while
 * allowing instant live language, audio, theme, UI scale, video, controls, and keybinding updates).
 */
internal class SettingsScreen(
    private val skin: Skin,
    private val appShell: AppShell,
    val settingsStore: UserSettingsStore,
    private val themeProvider: UiThemeProvider,
    private val iconsProvider: () -> OutGameControlIcons? = { null },
    private val fontsProvider: () -> UiFontSet?,
    private val fallbackFontProvider: () -> BitmapFont,
    private val environment: BootstrapScreen.Environment = desktopEnvironment(),
    private val showExtractOriginalButton: Boolean = false,
    private val resourcePacksProvider: () -> List<DualColumnPackEntry> = { defaultBuiltInResourceEntries() },
    private val contentPacksProvider: () -> List<DualColumnPackEntry> = { defaultBuiltInContentEntries() },
    private val resourceStatusProvider: () -> Pair<String?, Boolean> = { null to false },
    private val contentBusyProvider: () -> Boolean = { false },
    private val onReloadContent: () -> Unit = {},
    private val contentStatusProvider: () -> Pair<String?, Boolean> = { null to false },
    private val onNavigateBack: () -> Unit,
    private val onLanguageChanged: (UiLanguage) -> Unit = {},
    private val onThemeChanged: (BuiltInUiThemeId) -> Unit = {},
    private val onPreviewUiScale: (Float) -> Unit = {},
    private val onCommitUiScale: (Float) -> Unit = {},
    private val onRevertUiScale: (Float) -> Unit = {},
    private val onAudioOrControlsChanged: (UserSettings) -> Unit = {},
    private val onOpenResourceFolder: () -> String? = { null },
    private val onOpenContentFolder: () -> String? = { null },
    private val onMoveResourcePack: (packId: String, delta: Int) -> Unit = { _, _ -> },
    private val onSetResourcePackEnabled: (packId: String, enabled: Boolean) -> Unit = { _, _ -> },
    private val onGetResourcePackOptionValues: (packId: String) -> Map<String, String> = { packId ->
        settingsStore.effective.optionsForPack(packId)
    },
    private val onSetResourcePackOption: (packId: String, optionId: String, value: String) -> Unit = { packId, optionId, value ->
        settingsStore.update { it.withPackOption(packId, optionId, value) }
        if (packId == UserSettings.BASE_RESOURCE_PACK_ID && optionId == UserSettings.BASE_THEME_OPTION_ID) {
            onThemeChanged(BuiltInUiThemeId.fromCodeOrDefault(value))
        }
    },
    private val onResetResourcePackOptions: (packId: String) -> Unit = { packId ->
        settingsStore.update { it.resetPackOptions(packId) }
        if (packId == UserSettings.BASE_RESOURCE_PACK_ID) {
            onThemeChanged(BuiltInUiThemeId.DARK)
        }
    },
    private val onBenchmark: () -> Unit = {},
    private val onImportFile: () -> Unit = {},
    private val onImportResourcePackPath: (rawPath: String) -> Unit = {},
    private val onExtractOriginalResourcePath: (rawPath: String) -> Unit = {},
    private val onMoveContentPack: (packId: String, delta: Int) -> Unit = { _, _ -> },
    private val onSetContentPackEnabled: (packId: String, enabled: Boolean) -> Unit = { _, _ -> },
    private val onImportContentPackPath: (rawPath: String) -> Unit = {},
    private val touchControlsProvider: () -> Boolean = { false },
    private val formFactorProvider: () -> DeviceFormFactor = {
        if (touchControlsProvider()) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP
    },
    private val soundSink: UiSoundSink = UiSoundSink.NONE,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : Group(), AutoCloseable {
    private val glyphLayout = GlyphLayout()

    var currentCategory: SettingsCategory = SettingsCategory.GENERAL
        private set

    var inMatchMode: Boolean = false
        set(value) {
            field = value
            resourcePackManager.inMatchMode = value
            contentPackManager.inMatchMode = value
            packOptionsModal.inMatchMode = value
            openFolderButton.enabled = !value
            encyclopedia.isVisible = currentCategory == SettingsCategory.CONTENT_PACKS && !value
        }

    private var committedScaleBaseline: Float = settingsStore.effective.uiScaleMultiplier
    private var folderFeedbackNotice: String? = null
    private var aboutDocModalTitleKey: String? = null
    private var aboutDocModalBodyKey: String? = null

    var onEncyclopedia: () -> Unit = {}
    private val encyclopedia = OutGameButton(
        skin, themeProvider, fontsProvider, fallbackFontProvider, { book("title") },
        OutGameButton.Variant.PRIMARY, soundSink = soundSink, onClick = { onEncyclopedia() },
    )

    val topBar = SubPageTopBar(
        skin = skin,
        titleKey = "settings.title",
        widthMode = OutGameWidthMode.SYMMETRIC_WIDE,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        soundSink = soundSink,
        onBack = {
            if (keyBindingsPanel.isCapturingOrModalOpen) {
                keyBindingsPanel.dismissCaptureAndConflict()
            } else if (uiScaleModal.isOpen) {
                uiScaleModal.revertAndClose()
            } else if (packOptionsModal.isOpen) {
                packOptionsModal.dismiss()
            } else if (aboutDocModalTitleKey != null) {
                closeAboutDocModal()
            } else {
                stage?.unfocusAll()
                onNavigateBack()
            }
        },
    )

    private val panelShell = OutGamePanelShell(
        skin = skin,
        widthMode = OutGameWidthMode.SYMMETRIC_WIDE,
        themeProvider = themeProvider,
    )

    private val navActors = SettingsCategory.entries.map { cat -> NavRowActor(cat) }

    internal val sectionControls = SettingsCategorySectionControls(
        skin = skin,
        settingsStore = settingsStore,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        formFactorProvider = formFactorProvider,
        soundSink = soundSink,
        clockMillis = clockMillis,
        onLanguageChanged = onLanguageChanged,
        onRefreshPackLists = ::refreshPackLists,
        onAudioOrControlsChanged = onAudioOrControlsChanged,
    )

    // Exposed section controls (delegated to sectionControls to keep stable public API).
    val languageDropdown get() = sectionControls.languageDropdown
    val languageSegmented: SegmentedControl<UiLanguage> get() = sectionControls.languageSegmented
    val masterVolumeSlider: OutGameSlider get() = sectionControls.masterVolumeSlider
    val sfxVolumeSlider: OutGameSlider get() = sectionControls.sfxVolumeSlider
    val bgmVolumeSlider: OutGameSlider get() = sectionControls.bgmVolumeSlider
    val muteSegmented: SegmentedControl<Boolean> get() = sectionControls.muteSegmented
    val hudLayoutDensitySegmented: SegmentedControl<HudLayoutDensity> get() = sectionControls.hudLayoutDensitySegmented
    val minimapDockSegmented: SegmentedControl<MinimapDockPosition> get() = sectionControls.minimapDockSegmented
    val displaySafeAreaAvoidanceSegmented: SegmentedControl<Boolean> get() = sectionControls.displaySafeAreaAvoidanceSegmented
    val healthBarModeSegmented: SegmentedControl<HealthBarDisplayMode> get() = sectionControls.healthBarModeSegmented
    val fogEffectModeSegmented: SegmentedControl<FogEffectMode> get() = sectionControls.fogEffectModeSegmented
    val showIdleBuilderBadgeSegmented: SegmentedControl<Boolean> get() = sectionControls.showIdleBuilderBadgeSegmented
    val colorblindPaletteSegmented: SegmentedControl<Boolean> get() = sectionControls.colorblindPaletteSegmented
    val inputControlModeSegmented: SegmentedControl<InputControlMode> get() = sectionControls.inputControlModeSegmented
    val touchPresetSegmented: SegmentedControl<TouchControlPreset> get() = sectionControls.touchPresetSegmented
    val touchSingleDragModeSegmented: SegmentedControl<TouchSingleDragMode> get() = sectionControls.touchSingleDragModeSegmented
    val touchZoomSliderSegmented: SegmentedControl<Boolean> get() = sectionControls.touchZoomSliderSegmented
    val touchJoystickSegmented: SegmentedControl<Boolean> get() = sectionControls.touchJoystickSegmented
    val edgeScrollSegmented: SegmentedControl<Boolean> get() = sectionControls.edgeScrollSegmented
    val panSensitivitySlider: OutGameSlider get() = sectionControls.panSensitivitySlider
    val zoomSensitivitySlider: OutGameSlider get() = sectionControls.zoomSensitivitySlider

    val keyBindingsPanel = KeyBindingsSettingsPanel(
        skin = skin,
        settingsStore = settingsStore,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        soundSink = soundSink,
        onBindingsChanged = onAudioOrControlsChanged,
    )

    // VIDEO UI scale segmented control paired with confirmation modal.
    val uiScaleSegmented: SegmentedControl<Float>

    val uiScaleModal: UiScaleConfirmModal = UiScaleConfirmModal(
        skin = skin,
        appShell = appShell,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        onConfirmKeep = { confirmed ->
            committedScaleBaseline = confirmed
            settingsStore.update { it.copy(uiScaleMultiplier = confirmed) }
            uiScaleSegmented.setSelectedSilently(nearestPresetScale(confirmed))
            onCommitUiScale(confirmed)
        },
        onRevertScale = { reverted ->
            committedScaleBaseline = reverted
            uiScaleSegmented.setSelectedSilently(nearestPresetScale(reverted))
            onRevertUiScale(reverted)
        },
        soundSink = soundSink,
    )

    init {
        uiScaleSegmented = SegmentedControl(
            skin = skin,
            themeProvider = themeProvider,
            fontsProvider = fontsProvider,
            fallbackFontProvider = fallbackFontProvider,
            options = UserSettings.STANDARD_UI_SCALE_PRESETS,
            initialSelected = nearestPresetScale(settingsStore.effective.uiScaleMultiplier),
            labelOf = { mult -> UiScaleConfirmModal.formatPercent(mult) },
            soundSink = soundSink,
            selectSound = null,
            onSelected = { nextScale ->
                val prev = committedScaleBaseline
                if (abs(nextScale - prev) <= 1e-3f) {
                    uiScaleModal.revertAndClose()
                } else {
                    onPreviewUiScale(nextScale)
                    uiScaleModal.open(previous = prev, proposed = nextScale)
                }
            },
        )
    }

    val packOptionsModal = ResourcePackOptionsModal(
        skin = skin,
        appShell = appShell,
        themeProvider = themeProvider,
        iconsProvider = iconsProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        optionValuesProvider = onGetResourcePackOptionValues,
        onSelectOption = { packId, optId, value ->
            onSetResourcePackOption(packId, optId, value)
            refreshPackLists()
        },
        onResetDefaults = { packId ->
            onResetResourcePackOptions(packId)
            refreshPackLists()
        },
        soundSink = soundSink,
    )

    // Dual-column pack managers + top-right folder button.
    private val benchmarkButton = OutGameButton(
        skin, themeProvider, fontsProvider, fallbackFontProvider, { UiStrings.get("bench.run") },
        soundSink = soundSink, onClick = onBenchmark,
    )
    private val importFileButton = OutGameButton(
        skin, themeProvider, fontsProvider, fallbackFontProvider, { UiStrings.get("import.button") },
        soundSink = soundSink, onClick = onImportFile,
    )
    val openFolderButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = {
            if (currentCategory == SettingsCategory.CONTENT_PACKS) {
                UiStrings.get("settings.packs.openContentDir")
            } else {
                UiStrings.get("settings.packs.openResourceDir")
            }
        },
        variant = OutGameButton.Variant.SECONDARY,
        soundSink = soundSink,
        disabledClickSound = ClientUiSoundCue.UI_ERROR,
        onClick = {
            if (!inMatchMode) {
                val activeMgr = if (currentCategory == SettingsCategory.CONTENT_PACKS) contentPackManager else resourcePackManager
                val nextShow = !activeMgr.showPathImportBar
                activeMgr.showPathImportBar = nextShow
                if (nextShow) {
                    val pathShown = if (currentCategory == SettingsCategory.CONTENT_PACKS) {
                        onOpenContentFolder()
                    } else {
                        onOpenResourceFolder()
                    }
                    if (!pathShown.isNullOrBlank()) {
                        folderFeedbackNotice = UiStrings.format("settings.packs.dirPathFormat", "PATH" to pathShown)
                    }
                } else {
                    folderFeedbackNotice = null
                }
                refreshPackLists()
            }
        },
    )

    val resourcePackManager = DualColumnPackManagerView(
        skin = skin,
        kind = PackManagerKind.RESOURCE_PACKS,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        showExtractOriginalButton = showExtractOriginalButton,
        onMovePriority = { id, delta ->
            onMoveResourcePack(id, delta)
            refreshPackLists()
        },
        onSetPackEnabled = { id, enabled ->
            onSetResourcePackEnabled(id, enabled)
            refreshPackLists()
        },
        onOpenPackOptions = { entry ->
            packOptionsModal.open(entry, inMatchMode)
            if (width > 0f && height > 0f) updateLayout(width, height)
        },
        onImportPath = { raw ->
            onImportResourcePackPath(raw)
            refreshPackLists()
        },
        onExtractOriginalPath = { raw ->
            onExtractOriginalResourcePath(raw)
            refreshPackLists()
        },
        soundSink = soundSink,
    )

    val contentPackManager = DualColumnPackManagerView(
        skin = skin,
        kind = PackManagerKind.CONTENT_PACKS,
        onReload = {
            folderFeedbackNotice = null
            if (!inMatchMode) onReloadContent()
            refreshPackLists()
        },
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        showExtractOriginalButton = false,
        onMovePriority = { id, delta ->
            folderFeedbackNotice = null
            onMoveContentPack(id, delta)
            refreshPackLists()
        },
        onSetPackEnabled = { id, enabled ->
            folderFeedbackNotice = null
            onSetContentPackEnabled(id, enabled)
            refreshPackLists()
        },
        onImportPath = { raw ->
            folderFeedbackNotice = null
            if (!inMatchMode) onImportContentPackPath(raw)
            refreshPackLists()
        },
        soundSink = soundSink,
    )

    // ABOUT buttons & viewer modal.
    val viewLicenseButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = { UiStrings.get("common.view") },
        variant = OutGameButton.Variant.SECONDARY,
        soundSink = soundSink,
        clickSound = null,
        onClick = { openAboutDocModal("settings.about.license", "settings.about.licenseBody") },
    )

    val viewThirdPartyButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = { UiStrings.get("common.view") },
        variant = OutGameButton.Variant.SECONDARY,
        soundSink = soundSink,
        clickSound = null,
        onClick = { openAboutDocModal("settings.about.thirdParty", "settings.about.thirdPartyBody") },
    )

    val closeAboutDocButton = OutGameButton(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        labelProvider = { UiStrings.get("common.confirm") },
        variant = OutGameButton.Variant.PRIMARY,
        soundSink = soundSink,
        clickSound = ClientUiSoundCue.UI_MODAL_CLOSE,
        onClick = { closeAboutDocModal() },
    )

    private var navRailW = 188f
    private var mainPadX = 26f
    private var mainInnerW = 600f
    private var paneHeaderBottomY = 0f
    private var currentRowH = 52f
    private val currentRowSpecs = ArrayList<Pair<String, Actor>>()

    private val inMatchBackdropActor = object : Actor() {
        init {
            val selfBackdrop = this
            touchable = Touchable.enabled
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean = inMatchMode
                override fun mouseMoved(event: InputEvent, x: Float, y: Float): Boolean {
                    if (inMatchMode) stage?.scrollFocus = selfBackdrop
                    return inMatchMode
                }
                override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean = inMatchMode
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            if (!inMatchMode) return
            val saved = batch.packedColor
            val theme = themeProvider.currentTheme()
            val white = skin.getRegion("white")
            OutGameDraw.fillRect(batch, white, 0f, 0f, width, height, theme.outGame.mapScrimDeep, parentAlpha)
            batch.packedColor = saved
        }
    }

    private val panelInteriorActor = object : Actor() {
        init {
            touchable = Touchable.disabled
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            SettingsScreenRenderer.drawPanelInterior(
                environment = environment,
                batch = batch,
                skin = skin,
                theme = themeProvider.currentTheme(),
                fontsProvider = fontsProvider,
                fallbackFontProvider = fallbackFontProvider,
                glyphLayout = glyphLayout,
                ox = x,
                oy = y,
                shW = panelShell.width,
                shH = panelShell.height,
                navRailW = navRailW,
                mainPadX = mainPadX,
                mainInnerW = mainInnerW,
                paneHeaderBottomY = paneHeaderBottomY,
                currentCategory = currentCategory,
                currentRowSpecs = currentRowSpecs,
                currentRowH = currentRowH,
                parentAlpha = parentAlpha,
            )
        }
    }

    private val aboutDocModalActor = object : Actor() {
        init {
            touchable = Touchable.enabled
            addListener(object : InputListener() {
                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean =
                    aboutDocModalTitleKey != null
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            val tKey = aboutDocModalTitleKey ?: return
            val bKey = aboutDocModalBodyKey ?: return
            SettingsScreenRenderer.drawAboutDocModal(
                batch = batch,
                skin = skin,
                theme = themeProvider.currentTheme(),
                fontsProvider = fontsProvider,
                fallbackFontProvider = fallbackFontProvider,
                glyphLayout = glyphLayout,
                titleKey = tKey,
                bodyKey = bKey,
                width = width,
                height = height,
                parentAlpha = parentAlpha,
            )
        }
    }

    init {
        setTransform(false)
        panelShell.addActor(panelInteriorActor)
        navActors.forEach(panelShell::addActor)
        sectionControls.attachTo(panelShell, uiScaleSegmented)
        panelShell.addActor(benchmarkButton)
        panelShell.addActor(importFileButton)
        panelShell.addActor(openFolderButton)
        panelShell.addActor(keyBindingsPanel)
        panelShell.addActor(resourcePackManager)
        panelShell.addActor(contentPackManager)
        panelShell.addActor(viewLicenseButton)
        panelShell.addActor(viewThirdPartyButton)

        addActor(inMatchBackdropActor)
        addActor(panelShell)
        addActor(topBar)
        addActor(encyclopedia)
        addActor(aboutDocModalActor)
        addActor(closeAboutDocButton)
        addActor(packOptionsModal)
        addActor(uiScaleModal)

        aboutDocModalActor.isVisible = false
        closeAboutDocButton.isVisible = false
        refreshPackLists()
        syncCategoryVisibility()
    }

    fun selectCategory(category: SettingsCategory) {
        if (currentCategory == category) return
        stage?.unfocusAll()
        folderFeedbackNotice = null
        keyBindingsPanel.dismissCaptureAndConflict()
        currentCategory = category
        refreshPackLists()
        syncCategoryVisibility()
        if (width > 0f && height > 0f) {
            updateLayout(width, height)
        }
    }

    fun handleKeyDown(keycode: Int): Boolean =
        currentCategory == SettingsCategory.KEYBINDINGS && keyBindingsPanel.handleKeyDown(keycode)

    fun syncControlsFromStore() {
        val eff = settingsStore.effective
        committedScaleBaseline = eff.uiScaleMultiplier
        if (!uiScaleModal.isOpen) {
            uiScaleSegmented.setOptionsAndSelection(UserSettings.STANDARD_UI_SCALE_PRESETS, nearestPresetScale(eff.uiScaleMultiplier))
        }
        if (packOptionsModal.isOpen) {
            packOptionsModal.syncSelectionsFromStore()
        }
        sectionControls.syncFromStore(eff, formFactorProvider())
        keyBindingsPanel.syncFromStore()
        refreshPackLists()
        syncCategoryVisibility()
    }

    fun refreshPackLists() {
        val (resMsg, resErr) = resourceStatusProvider()
        resourcePackManager.statusNotice = folderFeedbackNotice?.takeIf { currentCategory == SettingsCategory.RESOURCE_PACKS } ?: resMsg
        resourcePackManager.statusIsError = resErr
        resourcePackManager.setEntries(resourcePacksProvider())

        val (modMsg, modErr) = contentStatusProvider()
        contentPackManager.statusNotice = folderFeedbackNotice?.takeIf { currentCategory == SettingsCategory.CONTENT_PACKS } ?: modMsg
        contentPackManager.busy = contentBusyProvider()
        contentPackManager.statusIsError = modErr
        contentPackManager.setEntries(contentPacksProvider())
    }

    private fun openAboutDocModal(titleKey: String, bodyKey: String) {
        val wasOpen = aboutDocModalTitleKey != null
        aboutDocModalTitleKey = titleKey
        aboutDocModalBodyKey = bodyKey
        aboutDocModalActor.isVisible = true
        closeAboutDocButton.isVisible = true
        appShell.openModal("settings-about-doc") {
            aboutDocModalTitleKey = null
            aboutDocModalBodyKey = null
            aboutDocModalActor.isVisible = false
            closeAboutDocButton.isVisible = false
        }
        if (width > 0f && height > 0f) {
            updateLayout(width, height)
        }
        if (!wasOpen) {
            soundSink.play(ClientUiSoundCue.UI_MODAL_OPEN)
        }
    }

    private fun closeAboutDocModal() {
        if (aboutDocModalTitleKey == null) return
        appShell.closeModal("settings-about-doc")
    }

    fun dismissAllModals() {
        keyBindingsPanel.dismissCaptureAndConflict()
        if (uiScaleModal.isOpen) {
            uiScaleModal.revertAndClose()
        }
        if (packOptionsModal.isOpen) {
            packOptionsModal.dismiss()
        }
        if (aboutDocModalTitleKey != null) {
            closeAboutDocModal()
        }
    }

    private fun syncCategoryVisibility() {
        sectionControls.hideAll()
        uiScaleSegmented.isVisible = false
        benchmarkButton.isVisible = !inMatchMode && currentCategory == SettingsCategory.ABOUT
        importFileButton.isVisible = false
        openFolderButton.isVisible = false
        keyBindingsPanel.isVisible = false
        resourcePackManager.isVisible = false
        encyclopedia.isVisible = currentCategory == SettingsCategory.CONTENT_PACKS && !inMatchMode
        contentPackManager.isVisible = false
        viewLicenseButton.isVisible = false
        viewThirdPartyButton.isVisible = false
        currentRowSpecs.clear()

        when (currentCategory) {
            SettingsCategory.GENERAL,
            SettingsCategory.AUDIO,
            SettingsCategory.VIDEO,
            SettingsCategory.CONTROLS,
            -> sectionControls.activateCategoryRows(currentCategory, uiScaleSegmented, currentRowSpecs)
            SettingsCategory.KEYBINDINGS -> {
                keyBindingsPanel.isVisible = true
            }
            SettingsCategory.RESOURCE_PACKS -> {
                importFileButton.isVisible = !inMatchMode
                openFolderButton.isVisible = true
                openFolderButton.enabled = !inMatchMode
                resourcePackManager.isVisible = true
            }
            SettingsCategory.CONTENT_PACKS -> {
                importFileButton.isVisible = !inMatchMode
                openFolderButton.isVisible = true
                openFolderButton.enabled = !inMatchMode
                contentPackManager.isVisible = true
            }
            SettingsCategory.ABOUT -> {
                viewLicenseButton.isVisible = true
                viewThirdPartyButton.isVisible = true
            }
        }
    }

    fun updateLayout(stageWidth: Float, stageHeight: Float) {
        setBounds(0f, 0f, stageWidth, stageHeight)
        inMatchBackdropActor.isVisible = inMatchMode
        inMatchBackdropActor.setBounds(0f, 0f, stageWidth, stageHeight)

        topBar.updateBounds(stageWidth, stageHeight)
        encyclopedia.setBounds(topBar.x + topBar.backButtonActor.width + 10f, topBar.y + 2f, 192f, 32f)
        panelShell.updateShellBounds(stageWidth, stageHeight)
        packOptionsModal.updateModalBounds(stageWidth, stageHeight)
        uiScaleModal.updateModalBounds(stageWidth, stageHeight)

        aboutDocModalActor.setBounds(0f, 0f, stageWidth, stageHeight)
        if (aboutDocModalTitleKey != null) {
            val mw = min(560f, stageWidth - 64f)
            val mh = 220f
            val mx = ((stageWidth - mw) * 0.5f).roundToInt().toFloat()
            val my = ((stageHeight - mh) * 0.5f).roundToInt().toFloat()
            closeAboutDocButton.setBounds(mx + mw - 112f, my + 16f, 92f, 34f)
        }

        val shW = panelShell.width
        val shH = panelShell.height
        panelInteriorActor.setBounds(0f, 0f, shW, shH)

        navRailW = if (shW < 920f) 164f else 188f
        val navRowH = 44f
        var navCursorY = shH - 8f
        for (nav in navActors) {
            navCursorY -= navRowH
            nav.setBounds(1f, navCursorY, navRailW - 1f, navRowH)
        }

        mainPadX = if (shW < 920f) 18f else 26f
        val rightStartX = navRailW + mainPadX
        mainInnerW = max(240f, shW - navRailW - mainPadX * 2f)
        paneHeaderBottomY = shH - 54f

        if (currentRowSpecs.isNotEmpty()) {
            val availableH = (paneHeaderBottomY - 12f).coerceAtLeast(160f)
            val rowH = (availableH / currentRowSpecs.size.toFloat()).coerceIn(38f, 52f).roundToInt().toFloat()
            currentRowH = rowH
            val ctrlW = min(280f, mainInnerW * 0.48f).roundToInt().toFloat()
            val ctrlH = min(32f, rowH - 8f)
            var rowTopY = paneHeaderBottomY
            for ((_, ctrl) in currentRowSpecs) {
                val rowBottomY = rowTopY - rowH
                ctrl.setBounds(rightStartX + mainInnerW - ctrlW, rowBottomY + (rowH - ctrlH) * 0.5f, ctrlW, ctrlH)
                rowTopY = rowBottomY
            }
        } else if (currentCategory == SettingsCategory.KEYBINDINGS) {
            val kbBottomPad = 14f
            val kbTopY = paneHeaderBottomY - 12f
            val kbH = max(180f, kbTopY - kbBottomPad)
            keyBindingsPanel.updatePanelBounds(rightStartX, kbBottomPad, mainInnerW, kbH)
        } else if (currentCategory == SettingsCategory.RESOURCE_PACKS || currentCategory == SettingsCategory.CONTENT_PACKS) {
            val btnFont = fontsProvider()?.command ?: fallbackFontProvider()
            val folderLabel = openFolderButton.labelProvider()
            glyphLayout.setText(btnFont, folderLabel)
            val folderBtnW = max(124f, (glyphLayout.width + 26f).roundToInt().toFloat())
            glyphLayout.setText(btnFont, importFileButton.labelProvider())
            val importW = max(132f, glyphLayout.width + 30f)
            importFileButton.setBounds(rightStartX + mainInnerW - folderBtnW - importW - 8f, paneHeaderBottomY + 8f, importW, 30f)
            openFolderButton.setBounds(rightStartX + mainInnerW - folderBtnW, paneHeaderBottomY + 8f, folderBtnW, 30f)

            val mgrBottomPad = 16f
            val mgrTopY = paneHeaderBottomY - 12f
            val mgrH = max(160f, mgrTopY - mgrBottomPad)
            if (currentCategory == SettingsCategory.RESOURCE_PACKS) {
                resourcePackManager.setBounds(rightStartX, mgrBottomPad, mainInnerW, mgrH)
            } else {
                contentPackManager.setBounds(rightStartX, mgrBottomPad, mainInnerW, mgrH)
            }
        } else if (currentCategory == SettingsCategory.ABOUT) {
            benchmarkButton.setBounds(rightStartX + mainInnerW - 204f, paneHeaderBottomY + 8f, 204f, 32f)
            val kvH = SettingsScreenRenderer.aboutRowHeight(paneHeaderBottomY)
            val btnW = 72f
            val btnH = min(30f, kvH - 2f)
            val r2Bottom = paneHeaderBottomY - kvH * 5f
            val r3Bottom = paneHeaderBottomY - kvH * 6f
            viewLicenseButton.setBounds(rightStartX + mainInnerW - btnW, r2Bottom + (kvH - btnH) * 0.5f, btnW, btnH)
            viewThirdPartyButton.setBounds(rightStartX + mainInnerW - btnW, r3Bottom + (kvH - btnH) * 0.5f, btnW, btnH)
        }
    }

    internal fun drawnActions(): List<DrawnAction> {
        if (!isVisible) return emptyList()
        if (uiScaleModal.isOpen) {
            return uiScaleModal.drawnActions()
        }
        if (packOptionsModal.isOpen) {
            return packOptionsModal.drawnActions()
        }
        if (aboutDocModalTitleKey != null) {
            return listOf(DrawnAction("settings-about-doc-close", closeAboutDocButton, UiStrings.get("common.confirm"), enabled = true))
        }
        val out = ArrayList<DrawnAction>(36)
        out += topBar.drawnBackAction()
        if (encyclopedia.isVisible) out += DrawnAction("settings-encyclopedia", encyclopedia, book("title"), enabled = true)
        for (nav in navActors) {
            out += DrawnAction(nav.category.navActionId, nav, nav.category.localizedLabel(), enabled = true)
        }
        when (currentCategory) {
            SettingsCategory.GENERAL,
            SettingsCategory.AUDIO,
            SettingsCategory.VIDEO,
            SettingsCategory.CONTROLS,
            -> sectionControls.appendCategoryDrawnActions(currentCategory, uiScaleSegmented, out)
            SettingsCategory.KEYBINDINGS -> {
                keyBindingsPanel.appendDrawnActions(out)
            }
            SettingsCategory.RESOURCE_PACKS -> {
                if (importFileButton.isVisible) out += DrawnAction("settings-import-file", importFileButton, importFileButton.labelProvider(), enabled = true)
                out += DrawnAction("settings-open-resource-dir", openFolderButton, openFolderButton.labelProvider(), enabled = openFolderButton.enabled)
                out += resourcePackManager.drawnActions()
            }
            SettingsCategory.CONTENT_PACKS -> {
                if (importFileButton.isVisible) out += DrawnAction("settings-import-file", importFileButton, importFileButton.labelProvider(), enabled = true)
                out += DrawnAction("settings-open-content-dir", openFolderButton, openFolderButton.labelProvider(), enabled = openFolderButton.enabled)
                out += contentPackManager.drawnActions()
            }
            SettingsCategory.ABOUT -> {
                if (benchmarkButton.isVisible) out += DrawnAction("settings-benchmark", benchmarkButton, benchmarkButton.labelProvider(), enabled = true)
                out += DrawnAction("settings-view-license", viewLicenseButton, UiStrings.get("common.view"), enabled = true)
                out += DrawnAction("settings-view-third-party", viewThirdPartyButton, UiStrings.get("common.view"), enabled = true)
            }
        }
        return out
    }

    override fun close() {
        resourcePackManager.close()
        contentPackManager.close()
    }

    private inner class NavRowActor(val category: SettingsCategory) : Actor() {
        private var hovered = false
        private var pressed = false
        private var capturedPointer = -1

        init {
            touchable = Touchable.enabled
            addListener(object : InputListener() {
                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1) hovered = true
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hovered = false
                }

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (capturedPointer != -1) return false
                    capturedPointer = pointer
                    pressed = true
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (pointer != capturedPointer) return
                    val wasPressed = pressed
                    pressed = false
                    capturedPointer = -1
                    if (wasPressed && !event.isTouchFocusCancel && x in 0f..width && y in 0f..height) {
                        if (category != currentCategory) {
                            soundSink.play(ClientUiSoundCue.UI_TAB_SWITCH)
                        }
                        selectCategory(category)
                    }
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            val saved = batch.packedColor
            val theme = themeProvider.currentTheme()
            val white = skin.getRegion("white")
            val isActive = category == currentCategory

            when {
                isActive -> OutGameDraw.fillRect(batch, white, x, y, width, height, theme.colors.solid, parentAlpha)
                hovered || pressed -> OutGameDraw.fillRect(batch, white, x, y, width, height, theme.outGame.hoverSoft, parentAlpha)
            }
            OutGameDraw.fillRect(batch, white, x, y, width, 1f, theme.colors.hair, parentAlpha)
            if (isActive) {
                OutGameDraw.fillRect(batch, white, x, y, 3f, height, theme.colors.rust, parentAlpha)
            }

            val font = if (isActive) {
                fontsProvider()?.command ?: fontsProvider()?.body ?: fallbackFontProvider()
            } else {
                fontsProvider()?.body ?: fallbackFontProvider()
            }
            val label = category.localizedLabel()
            glyphLayout.setText(font, label)
            val prev = font.color.cpy()
            val fg = if (isActive || hovered) theme.colors.text else theme.colors.dim
            font.setColor(fg.r, fg.g, fg.b, fg.a * parentAlpha)
            font.draw(batch, label, x + 22f, y + (height + glyphLayout.height) * 0.5f)
            font.color = prev

            batch.packedColor = saved
        }
    }

    companion object {
        fun nearestPresetScale(raw: Float): Float =
            UserSettings.STANDARD_UI_SCALE_PRESETS.minByOrNull { abs(it - raw) } ?: 1.0f

        fun defaultBuiltInResourceEntries(language: UiLanguage = UiStrings.currentLanguage): List<DualColumnPackEntry> =
            SettingsScreenRenderer.defaultBuiltInResourceEntries(language)

        fun defaultBuiltInContentEntries(language: UiLanguage = UiStrings.currentLanguage): List<DualColumnPackEntry> =
            SettingsScreenRenderer.defaultBuiltInContentEntries(language)
    }
}

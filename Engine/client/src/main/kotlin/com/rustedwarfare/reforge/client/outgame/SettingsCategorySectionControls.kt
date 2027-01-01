package com.rustedwarfare.reforge.client.outgame
import com.rustedwarfare.reforge.client.UserSettings.FrameRateLimit
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import java.util.Locale
import kotlin.math.roundToInt
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Partitioned section control builders (General / Audio / Video / Controls) extracted from
 * [SettingsScreen] so each category can evolve independently without bloating the screen host.
 */
internal class SettingsCategorySectionControls(
    skin: Skin,
    private val settingsStore: UserSettingsStore,
    themeProvider: UiThemeProvider,
    fontsProvider: () -> UiFontSet?,
    fallbackFontProvider: () -> BitmapFont,
    private val formFactorProvider: () -> DeviceFormFactor,
    soundSink: UiSoundSink,
    clockMillis: () -> Long,
    private val mobile: Boolean,
    onLanguageChanged: (UiLanguage) -> Unit,
    onRefreshPackLists: () -> Unit,
    onAudioOrControlsChanged: (UserSettings) -> Unit,
) {
    // 1. GENERAL
    val languageSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = listOf(UiLanguage.ZH, UiLanguage.EN),
        initialSelected = settingsStore.effective.language,
        labelOf = { lang -> UiStrings.get(if (lang == UiLanguage.ZH) "settings.lang.zh" else "settings.lang.en") },
        soundSink = soundSink,
        onSelected = { lang ->
            settingsStore.chooseLanguage(lang.code)
            onLanguageChanged(settingsStore.effective.language)
            onRefreshPackLists()
        },
    )

    private fun languageOptions() = listOf("zh", "en") + settingsStore.languagePacks.keys
    private fun selectedLanguage() = settingsStore.effective.run { externalLanguageCode ?: language.code }
    val languageDropdown = UnifiedDropdown(
        skin, themeProvider, { null }, fontsProvider, fallbackFontProvider, languageOptions(), selectedLanguage(),
        labelOf = { code -> settingsStore.languagePacks[code]?.name ?: UiStrings.get("settings.lang.$code") },
        soundSink = soundSink,
        onSelected = { code ->
            settingsStore.chooseLanguage(code)
            onLanguageChanged(settingsStore.effective.language)
            onRefreshPackLists()
        },
    )
    private val languageControl: Actor
        get() = if (settingsStore.languagePacks.isEmpty()) languageSegmented else languageDropdown

    // 2. AUDIO
    val masterVolumeSlider = OutGameSlider(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        minValue = 0f,
        maxValue = 1f,
        stepSize = 0.05f,
        initialValue = settingsStore.effective.masterVolume,
        valueFormatter = { v -> "${(v * 100f).roundToInt()}%" },
        soundSink = soundSink,
        clockMillis = clockMillis,
        onValueChanged = { v ->
            val updated = settingsStore.update { it.copy(masterVolume = v) }
            onAudioOrControlsChanged(updated)
        },
    )

    val sfxVolumeSlider = OutGameSlider(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        minValue = 0f,
        maxValue = 1f,
        stepSize = 0.05f,
        initialValue = settingsStore.effective.sfxVolume,
        valueFormatter = { v -> "${(v * 100f).roundToInt()}%" },
        soundSink = soundSink,
        clockMillis = clockMillis,
        onValueChanged = { v ->
            val updated = settingsStore.update { it.copy(sfxVolume = v) }
            onAudioOrControlsChanged(updated)
        },
    )

    val bgmVolumeSlider = OutGameSlider(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        minValue = 0f,
        maxValue = 1f,
        stepSize = 0.05f,
        initialValue = settingsStore.effective.bgmVolume,
        valueFormatter = { v -> "${(v * 100f).roundToInt()}%" },
        soundSink = soundSink,
        clockMillis = clockMillis,
        onValueChanged = { v ->
            val updated = settingsStore.update { it.copy(bgmVolume = v) }
            onAudioOrControlsChanged(updated)
        },
    )

    val muteSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = listOf(false, true),
        initialSelected = settingsStore.effective.muted,
        labelOf = { muted -> UiStrings.get(if (muted) "common.on" else "common.off") },
        soundSink = soundSink,
        onSelected = { muted ->
            val updated = settingsStore.update { it.copy(muted = muted) }
            onAudioOrControlsChanged(updated)
        },
    )

    // 3. VIDEO (display options; uiScaleSegmented lives in SettingsScreen alongside uiScaleModal)
    val hudLayoutDensitySegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = HudLayoutDensity.entries,
        initialSelected = settingsStore.effective.effectiveHudLayoutDensity(formFactorProvider()),
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { density ->
            val updated = settingsStore.update { it.copy(hudLayoutDensity = density) }
            onAudioOrControlsChanged(updated)
        },
    )

    val minimapDockSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = MinimapDockPosition.entries,
        initialSelected = settingsStore.effective.effectiveMinimapDockPosition(formFactorProvider()),
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { dock ->
            val updated = settingsStore.update { it.copy(minimapDockPosition = dock) }
            onAudioOrControlsChanged(updated)
        },
    )

    private fun fpsLabel(limit: FrameRateLimit): String =
        if (limit.fps > 0) limit.fps.toString() else UiStrings.get("settings.nativeFps")

    internal val displayMode = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = UserSettings.DisplayMode.entries,
        initialSelected = settingsStore.effective.displayMode,
        labelOf = { UiStrings.get("settings.displayMode.${it.name}") },
        soundSink = soundSink,
        onSelected = { value -> settingsStore.update { it.withDisplayMode(value) } },
    )

    private val frameLimit = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = FrameRateLimit.entries,
        initialSelected = settingsStore.effective.frameRateLimit,
        labelOf = ::fpsLabel,
        soundSink = soundSink,
        onSelected = { value -> settingsStore.update { it.copy(frameRateLimit = value) } },
    )

    val displaySafeAreaAvoidanceSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = listOf(false, true),
        initialSelected = settingsStore.effective.displaySafeAreaAvoidance,
        labelOf = { on -> UiStrings.get(if (on) "common.on" else "common.off") },
        soundSink = soundSink,
        onSelected = { on ->
            val updated = settingsStore.update { it.copy(displaySafeAreaAvoidance = on) }
            onAudioOrControlsChanged(updated)
        },
    )

    val healthBarModeSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = HealthBarDisplayMode.entries,
        initialSelected = settingsStore.effective.healthBarDisplayMode,
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { mode ->
            val updated = settingsStore.update { it.copy(healthBarDisplayMode = mode) }
            onAudioOrControlsChanged(updated)
        },
    )

    val fogEffectModeSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = FogEffectMode.entries,
        initialSelected = settingsStore.effective.fogEffectMode,
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { mode ->
            val updated = settingsStore.update { it.copy(fogEffectMode = mode) }
            onAudioOrControlsChanged(updated)
        },
    )

    val showIdleBuilderBadgeSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = listOf(false, true),
        initialSelected = settingsStore.effective.showIdleBuilderBadge,
        labelOf = { on -> UiStrings.get(if (on) "common.on" else "common.off") },
        soundSink = soundSink,
        onSelected = { on ->
            val updated = settingsStore.update { it.copy(showIdleBuilderBadge = on) }
            onAudioOrControlsChanged(updated)
        },
    )

    val colorblindPaletteSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = listOf(false, true),
        initialSelected = settingsStore.effective.colorblindPalette,
        labelOf = { on -> UiStrings.get(if (on) "common.on" else "common.off") },
        soundSink = soundSink,
        onSelected = { on ->
            MatchPlayerColors.colorblindModeEnabled = on
            val updated = settingsStore.update { it.copy(colorblindPalette = on) }
            onAudioOrControlsChanged(updated)
        },
    )

    // 4. CONTROLS
    val inputControlModeSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = InputControlMode.entries,
        initialSelected = settingsStore.effective.inputControlMode,
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { mode ->
            val updated = settingsStore.update { it.copy(inputControlMode = mode) }
            onAudioOrControlsChanged(updated)
        },
    )

    val touchSingleDragModeSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = TouchSingleDragMode.entries,
        initialSelected = settingsStore.effective.touchSingleFingerDragMode,
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { dragMode ->
            val updated = settingsStore.update { it.copy(touchSingleFingerDragMode = dragMode) }
            onAudioOrControlsChanged(updated)
        },
    )

    val touchZoomSliderSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = listOf(false, true),
        initialSelected = settingsStore.effective.touchZoomSliderEnabled,
        labelOf = { on -> UiStrings.get(if (on) "common.on" else "common.off") },
        soundSink = soundSink,
        onSelected = { on ->
            val updated = settingsStore.update { it.copy(touchZoomSliderEnabled = on) }
            onAudioOrControlsChanged(updated)
        },
    )

    val touchPresetSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = TouchControlPreset.entries,
        initialSelected = settingsStore.effective.touchControlPreset,
        labelOf = { it.localizedLabel() },
        soundSink = soundSink,
        onSelected = { preset ->
            val updated = settingsStore.update { it.withTouchPreset(preset, markChosen = true) }
            touchSingleDragModeSegmented.setOptionsAndSelection(TouchSingleDragMode.entries, updated.touchSingleFingerDragMode)
            touchZoomSliderSegmented.setOptionsAndSelection(listOf(false, true), updated.touchZoomSliderEnabled)
            onAudioOrControlsChanged(updated)
        },
    )

    val touchJoystickSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = listOf(false, true),
        initialSelected = settingsStore.effective.touchCameraJoystick,
        labelOf = { on -> UiStrings.get(if (on) "common.on" else "common.off") },
        soundSink = soundSink,
        onSelected = { on ->
            val updated = settingsStore.update { it.copy(touchCameraJoystick = on) }
            onAudioOrControlsChanged(updated)
        },
    )

    val edgeScrollSegmented = SegmentedControl(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        options = listOf(false, true),
        initialSelected = settingsStore.effective.windowEdgeScroll,
        labelOf = { on -> UiStrings.get(if (on) "common.on" else "common.off") },
        soundSink = soundSink,
        onSelected = { on ->
            val updated = settingsStore.update { it.copy(windowEdgeScroll = on) }
            onAudioOrControlsChanged(updated)
        },
    )

    val panSensitivitySlider = OutGameSlider(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        minValue = UserSettings.MIN_SENSITIVITY,
        maxValue = UserSettings.MAX_SENSITIVITY,
        stepSize = 0.05f,
        initialValue = settingsStore.effective.cameraPanSensitivity,
        valueFormatter = { v -> String.format(Locale.ROOT, "%.2f×", v) },
        soundSink = soundSink,
        clockMillis = clockMillis,
        onValueChanged = { v ->
            val updated = settingsStore.update { it.copy(cameraPanSensitivity = v) }
            onAudioOrControlsChanged(updated)
        },
    )

    val zoomSensitivitySlider = OutGameSlider(
        skin = skin,
        themeProvider = themeProvider,
        fontsProvider = fontsProvider,
        fallbackFontProvider = fallbackFontProvider,
        minValue = UserSettings.MIN_SENSITIVITY,
        maxValue = UserSettings.MAX_SENSITIVITY,
        stepSize = 0.05f,
        initialValue = settingsStore.effective.cameraZoomSensitivity,
        valueFormatter = { v -> String.format(Locale.ROOT, "%.2f×", v) },
        soundSink = soundSink,
        clockMillis = clockMillis,
        onValueChanged = { v ->
            val updated = settingsStore.update { it.copy(cameraZoomSensitivity = v) }
            onAudioOrControlsChanged(updated)
        },
    )

    fun attachTo(parent: Group, uiScaleSegmented: Actor) {
        parent.addActor(languageSegmented)
        parent.addActor(languageDropdown)
        parent.addActor(masterVolumeSlider)
        parent.addActor(sfxVolumeSlider)
        parent.addActor(bgmVolumeSlider)
        parent.addActor(muteSegmented)
        parent.addActor(uiScaleSegmented)
        parent.addActor(hudLayoutDensitySegmented)
        parent.addActor(minimapDockSegmented)
        if (!mobile) parent.addActor(displayMode)
        parent.addActor(frameLimit)
        parent.addActor(displaySafeAreaAvoidanceSegmented)
        parent.addActor(healthBarModeSegmented)
        parent.addActor(fogEffectModeSegmented)
        parent.addActor(showIdleBuilderBadgeSegmented)
        parent.addActor(colorblindPaletteSegmented)
        parent.addActor(inputControlModeSegmented)
        parent.addActor(touchPresetSegmented)
        parent.addActor(touchSingleDragModeSegmented)
        parent.addActor(touchZoomSliderSegmented)
        parent.addActor(touchJoystickSegmented)
        parent.addActor(edgeScrollSegmented)
        parent.addActor(panSensitivitySlider)
        parent.addActor(zoomSensitivitySlider)
    }

    fun hideAll() {
        languageSegmented.isVisible = false
        languageDropdown.isVisible = false
        masterVolumeSlider.isVisible = false
        sfxVolumeSlider.isVisible = false
        bgmVolumeSlider.isVisible = false
        muteSegmented.isVisible = false
        hudLayoutDensitySegmented.isVisible = false
        minimapDockSegmented.isVisible = false
        displayMode.isVisible = false
        frameLimit.isVisible = false
        displaySafeAreaAvoidanceSegmented.isVisible = false
        healthBarModeSegmented.isVisible = false
        fogEffectModeSegmented.isVisible = false
        showIdleBuilderBadgeSegmented.isVisible = false
        colorblindPaletteSegmented.isVisible = false
        inputControlModeSegmented.isVisible = false
        touchPresetSegmented.isVisible = false
        touchSingleDragModeSegmented.isVisible = false
        touchZoomSliderSegmented.isVisible = false
        touchJoystickSegmented.isVisible = false
        edgeScrollSegmented.isVisible = false
        panSensitivitySlider.isVisible = false
        zoomSensitivitySlider.isVisible = false
    }

    fun syncFromStore(eff: UserSettings, activeFormFactor: DeviceFormFactor) {
        languageSegmented.setOptionsAndSelection(listOf(UiLanguage.ZH, UiLanguage.EN), eff.language)
        languageDropdown.setOptionsAndSelection(languageOptions(), selectedLanguage())
        masterVolumeSlider.setValueSilently(eff.masterVolume)
        sfxVolumeSlider.setValueSilently(eff.sfxVolume)
        bgmVolumeSlider.setValueSilently(eff.bgmVolume)
        muteSegmented.setOptionsAndSelection(listOf(false, true), eff.muted)
        hudLayoutDensitySegmented.setOptionsAndSelection(HudLayoutDensity.entries, eff.effectiveHudLayoutDensity(activeFormFactor))
        minimapDockSegmented.setOptionsAndSelection(MinimapDockPosition.entries, eff.effectiveMinimapDockPosition(activeFormFactor))
        displayMode.setOptionsAndSelection(UserSettings.DisplayMode.entries, eff.displayMode)
        frameLimit.setOptionsAndSelection(FrameRateLimit.entries, eff.frameRateLimit)
        displaySafeAreaAvoidanceSegmented.setOptionsAndSelection(listOf(false, true), eff.displaySafeAreaAvoidance)
        healthBarModeSegmented.setOptionsAndSelection(HealthBarDisplayMode.entries, eff.healthBarDisplayMode)
        fogEffectModeSegmented.setOptionsAndSelection(FogEffectMode.entries, eff.fogEffectMode)
        showIdleBuilderBadgeSegmented.setOptionsAndSelection(listOf(false, true), eff.showIdleBuilderBadge)
        colorblindPaletteSegmented.setOptionsAndSelection(listOf(false, true), eff.colorblindPalette)
        inputControlModeSegmented.setOptionsAndSelection(InputControlMode.entries, eff.inputControlMode)
        touchPresetSegmented.setOptionsAndSelection(TouchControlPreset.entries, eff.touchControlPreset)
        touchSingleDragModeSegmented.setOptionsAndSelection(TouchSingleDragMode.entries, eff.touchSingleFingerDragMode)
        touchZoomSliderSegmented.setOptionsAndSelection(listOf(false, true), eff.touchZoomSliderEnabled)
        touchJoystickSegmented.setOptionsAndSelection(listOf(false, true), eff.touchCameraJoystick)
        edgeScrollSegmented.setOptionsAndSelection(listOf(false, true), eff.windowEdgeScroll)
        panSensitivitySlider.setValueSilently(eff.cameraPanSensitivity)
        zoomSensitivitySlider.setValueSilently(eff.cameraZoomSensitivity)
    }

    fun activateCategoryRows(
        category: SettingsCategory,
        uiScaleSegmented: Actor,
        outRows: MutableList<Pair<String, Actor>>,
    ) {
        when (category) {
            SettingsCategory.GENERAL -> {
                languageControl.isVisible = true
                outRows += "settings.language" to languageControl
            }
            SettingsCategory.AUDIO -> {
                masterVolumeSlider.isVisible = true
                sfxVolumeSlider.isVisible = true
                bgmVolumeSlider.isVisible = true
                muteSegmented.isVisible = true
                outRows += "settings.masterVolume" to masterVolumeSlider
                outRows += "settings.sfxVolume" to sfxVolumeSlider
                outRows += "settings.bgmVolume" to bgmVolumeSlider
                outRows += "settings.mute" to muteSegmented
            }
            SettingsCategory.VIDEO -> {
                uiScaleSegmented.isVisible = true
                hudLayoutDensitySegmented.isVisible = true
                minimapDockSegmented.isVisible = true
                displayMode.isVisible = !mobile
                frameLimit.isVisible = true
                displaySafeAreaAvoidanceSegmented.isVisible = true
                healthBarModeSegmented.isVisible = true
                fogEffectModeSegmented.isVisible = true
                showIdleBuilderBadgeSegmented.isVisible = true
                colorblindPaletteSegmented.isVisible = true
                if (!mobile) outRows += "settings.displayMode" to displayMode
                outRows += "settings.uiScale" to uiScaleSegmented
                outRows += "settings.hudDensity" to hudLayoutDensitySegmented
                outRows += "settings.minimapDock" to minimapDockSegmented
                outRows += "settings.frameRateLimit" to frameLimit
                outRows += "settings.displaySafeAreaAvoidance" to displaySafeAreaAvoidanceSegmented
                outRows += "settings.healthBarMode" to healthBarModeSegmented
                outRows += "settings.fogEffect" to fogEffectModeSegmented
                outRows += "settings.showIdleBuilderBadge" to showIdleBuilderBadgeSegmented
                outRows += "settings.colorblindPalette" to colorblindPaletteSegmented
            }
            SettingsCategory.CONTROLS -> {
                inputControlModeSegmented.isVisible = true
                touchPresetSegmented.isVisible = true
                touchSingleDragModeSegmented.isVisible = true
                touchZoomSliderSegmented.isVisible = true
                touchJoystickSegmented.isVisible = true
                edgeScrollSegmented.isVisible = true
                panSensitivitySlider.isVisible = true
                zoomSensitivitySlider.isVisible = true
                outRows += "settings.inputControlMode" to inputControlModeSegmented
                outRows += "settings.touchPreset" to touchPresetSegmented
                outRows += "settings.touchDragMode" to touchSingleDragModeSegmented
                outRows += "settings.touchZoomSlider" to touchZoomSliderSegmented
                outRows += "settings.touchJoystick" to touchJoystickSegmented
                outRows += "settings.edgeScroll" to edgeScrollSegmented
                outRows += "settings.panSensitivity" to panSensitivitySlider
                outRows += "settings.zoomSensitivity" to zoomSensitivitySlider
            }
            else -> Unit
        }
    }

    fun appendCategoryDrawnActions(
        category: SettingsCategory,
        uiScaleSegmented: SegmentedControl<Float>,
        out: MutableList<DrawnAction>,
    ) {
        when (category) {
            SettingsCategory.GENERAL -> {
                out += DrawnAction("settings-language", languageControl, selectedLanguage(), enabled = true)
            }
            SettingsCategory.AUDIO -> {
                out += DrawnAction("settings-master-volume", masterVolumeSlider, "${(masterVolumeSlider.value * 100f).roundToInt()}%", enabled = true)
                out += DrawnAction("settings-sfx-volume", sfxVolumeSlider, "${(sfxVolumeSlider.value * 100f).roundToInt()}%", enabled = true)
                out += DrawnAction("settings-bgm-volume", bgmVolumeSlider, "${(bgmVolumeSlider.value * 100f).roundToInt()}%", enabled = true)
                out += DrawnAction("settings-mute", muteSegmented, UiStrings.get(if (muteSegmented.selected) "common.on" else "common.off"), enabled = true)
            }
            SettingsCategory.VIDEO -> {
                out += DrawnAction("settings-ui-scale", uiScaleSegmented, UiScaleConfirmModal.formatPercent(uiScaleSegmented.selected), enabled = true)
                out += DrawnAction("settings-hud-density", hudLayoutDensitySegmented, hudLayoutDensitySegmented.selected.localizedLabel(), enabled = true)
                out += DrawnAction("settings-minimap-dock", minimapDockSegmented, minimapDockSegmented.selected.localizedLabel(), enabled = true)
                if (!mobile) out += DrawnAction("settings-display-mode", displayMode, UiStrings.get("settings.displayMode.${displayMode.selected.name}"), enabled = true)
                out += DrawnAction("settings-frame-limit", frameLimit, fpsLabel(frameLimit.selected), enabled = true)
                out += DrawnAction("settings-display-safe-area-avoidance", displaySafeAreaAvoidanceSegmented, UiStrings.get(if (displaySafeAreaAvoidanceSegmented.selected) "common.on" else "common.off"), enabled = true)
                out += DrawnAction("settings-health-bar-mode", healthBarModeSegmented, healthBarModeSegmented.selected.localizedLabel(), enabled = true)
                out += DrawnAction("settings-fog-effect", fogEffectModeSegmented, fogEffectModeSegmented.selected.localizedLabel(), enabled = true)
                out += DrawnAction("settings-show-idle-builder-badge", showIdleBuilderBadgeSegmented, UiStrings.get(if (showIdleBuilderBadgeSegmented.selected) "common.on" else "common.off"), enabled = true)
                out += DrawnAction("settings-colorblind-palette", colorblindPaletteSegmented, UiStrings.get(if (colorblindPaletteSegmented.selected) "common.on" else "common.off"), enabled = true)
            }
            SettingsCategory.CONTROLS -> {
                out += DrawnAction("settings-input-control-mode", inputControlModeSegmented, inputControlModeSegmented.selected.localizedLabel(), enabled = true)
                out += DrawnAction("settings-touch-preset", touchPresetSegmented, touchPresetSegmented.selected.localizedLabel(), enabled = true)
                out += DrawnAction("settings-touch-drag-mode", touchSingleDragModeSegmented, touchSingleDragModeSegmented.selected.localizedLabel(), enabled = true)
                out += DrawnAction("settings-touch-zoom-slider", touchZoomSliderSegmented, UiStrings.get(if (touchZoomSliderSegmented.selected) "common.on" else "common.off"), enabled = true)
                out += DrawnAction("settings-touch-joystick", touchJoystickSegmented, UiStrings.get(if (touchJoystickSegmented.selected) "common.on" else "common.off"), enabled = true)
                out += DrawnAction("settings-edge-scroll", edgeScrollSegmented, UiStrings.get(if (edgeScrollSegmented.selected) "common.on" else "common.off"), enabled = true)
                out += DrawnAction("settings-pan-sensitivity", panSensitivitySlider, String.format(Locale.ROOT, "%.2f×", panSensitivitySlider.value), enabled = true)
                out += DrawnAction("settings-zoom-sensitivity", zoomSensitivitySlider, String.format(Locale.ROOT, "%.2f×", zoomSensitivitySlider.value), enabled = true)
            }
            else -> Unit
        }
    }
}

package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.ClientUiSoundCue
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Display safe-area insets, dynamic touch/desktop input switching, and font preload aggregation
 * extracted from [BootstrapScreen] to keep it well below the 950-line file guard.
 */
internal class BootstrapDisplayAndInputController(private val screen: BootstrapScreen) {
    @Volatile private var externalPointerOrKeyboardConnected: Boolean = false
    @Volatile var platformDeviceFormFactor: DeviceFormFactor =
        if (screen.isAndroidPlatform) DeviceFormFactor.PHONE else DeviceFormFactor.DESKTOP
        private set
    @Volatile private var rawDisplayInsetsPx: RawDisplayInsetsPx = RawDisplayInsetsPx.ZERO

    var activeDisplaySafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO
        private set
    var displaySafeInsets: DisplaySafeInsets = DisplaySafeInsets.ZERO
        private set
    var lastObservedTouchControls: Boolean? = null

    val effectiveTouchControls: Boolean
        get() = screen.effectiveSettingsStore.effective.inputControlMode.resolveTouchControls(
            isAndroidPlatform = screen.isAndroidPlatform,
            hasExternalPointerOrKeyboard = externalPointerOrKeyboardConnected,
        )

    val effectiveDeviceFormFactor: DeviceFormFactor
        get() = if (!effectiveTouchControls) DeviceFormFactor.DESKTOP else platformDeviceFormFactor

    fun setPlatformDeviceFormFactor(factor: DeviceFormFactor) {
        val resolved = if (screen.isAndroidPlatform) factor else DeviceFormFactor.DESKTOP
        if (platformDeviceFormFactor == resolved) return
        platformDeviceFormFactor = resolved
        if (screen.outGameShell.screensInitialized) {
            screen.settingsScreen.syncControlsFromStore()
        }
        if (screen.presentationReady) {
            if (Gdx.graphics != null && Gdx.graphics.width > 0 && Gdx.graphics.height > 0) {
                screen.resize(Gdx.graphics.width, Gdx.graphics.height)
            } else {
                screen.outGameShell.invalidate()
                screen.updateHud()
            }
        }
    }

    fun setRawDisplayInsetsPx(raw: RawDisplayInsetsPx) {
        if (rawDisplayInsetsPx == raw) return
        rawDisplayInsetsPx = raw
        val nextSafe = recomputeDisplaySafeInsets()
        if (screen.presentationReady && nextSafe) {
            screen.cancelStageFocusAndDropdownsInternal()
            if (screen.inGameScreen.hasSession) {
                screen.inGameScreen.onResize(screen.viewport, screen.battlefieldWidth, screen.battlefieldHeight)
            }
            screen.updateHud()
        }
    }

    fun recomputeDisplaySafeInsets(): Boolean {
        val avoidance = screen.effectiveSettingsStore.effective.displaySafeAreaAvoidance
        val next = if (avoidance) DisplaySafeInsets.fromPhysicalPixels(rawDisplayInsetsPx, screen.uiMetrics.scale) else DisplaySafeInsets.ZERO
        val shell = if (avoidance) DisplaySafeInsets.fromShellPixels(rawDisplayInsetsPx, screen.uiMetrics.scale) else DisplaySafeInsets.ZERO
        if (next == displaySafeInsets && shell == activeDisplaySafeInsets) return false
        activeDisplaySafeInsets = shell
        screen.outGameShell.invalidate()
        displaySafeInsets = next
        return true
    }

    fun cleanupInputStateOnControlModeSwitch() {
        screen.inGameScreen.clearTouchPreviewIfReady()
        screen.cancelStageFocusAndDropdownsInternal()
        if (screen.isStageInitialized()) {
            screen.stage.mouseMoved(-9999, -9999)
            screen.stage.act(0f)
        }
    }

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
            if (screen.launch.canEdit) {
                screen.launch.configure(
                    screen.launch.configuration.copy(
                        options = screen.launch.configuration.options.copy(
                            deploymentEnabled = screen.developmentFlag,
                            cameraJoystickEnabled = screen.effectiveSettingsStore.effective.touchCameraJoystick,
                        ),
                    ),
                )
            }
            if (screen.outGameShell.screensInitialized) {
                screen.mainMenuScreen.syncModalInteractiveState()
                screen.settingsScreen.syncControlsFromStore()
            }
            screen.outGameShell.invalidate()
            if (screen.presentationReady) {
                if (Gdx.graphics != null && Gdx.graphics.width > 0 && Gdx.graphics.height > 0) {
                    screen.resize(Gdx.graphics.width, Gdx.graphics.height)
                }
                screen.updateHud()
            }
        }
    }

    fun resize(width: Int, height: Int) = with(screen) {
        textFocus.install()
        textFocus.resetKeys()
        val field = if (isStageInitialized()) stage.keyboardFocus as? com.badlogic.gdx.scenes.scene2d.ui.TextField else null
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
            if (inGameScreen.actorsInitialized) {
                inGameScreen.hudConsole.relayout(viewport.worldWidth, viewport.worldHeight)
            }
        }
        if (field != null && field.stage === stage && field.isVisible) stage.keyboardFocus = field
        textFocus.sync()
    }

    fun collectFontPreloadStrings(): List<String> = buildList {
        addAll(PackReloadStrings.preload)
        addAll(screen.saveControls.preload())
        addAll(screen.replayControls.preload())
        val activeSession = screen.inGameScreen.session
        activeSession?.renderResources?.units?.keys?.forEach(::add)
        activeSession?.actionMenu?.let { menu ->
            menu.selectedTitle?.let(::add)
            menu.battleActions().forEach { add(it.title); add(it.hint) }
        }
        screen.skirmishMapState.activeDisplayName?.let(::add)
    }

    fun playOutGameBackKeySound(action: BackKeyAction) {
        when (action) {
            BackKeyAction.CLOSED_MODAL,
            BackKeyAction.POPPED_ROUTE,
            BackKeyAction.CANCELLED_LOADING -> screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
            BackKeyAction.PROMPTED_EXIT_CONFIRM -> screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
            BackKeyAction.NONE, BackKeyAction.EXIT_APP -> Unit
        }
    }
}

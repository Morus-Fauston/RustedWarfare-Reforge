package com.rustedwarfare.reforge.client.input
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.InputAdapter
import com.badlogic.gdx.InputProcessor
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Narrow internal seam decoupling [InGameShortcutRouter] from [InGameMatchScreen] internals (`ENG-P024-006`).
 */
internal interface InGameShortcutHost {
    val touchControls: Boolean
    /** Static host OS identity (`true` on Android even when an external mouse/keyboard hides touch UI, `ENG-P024-009`). */
    val isAndroidPlatform: Boolean get() = false
    val development: Boolean
    val actorsInitialized: Boolean
    val stage: Stage
    val session: SandboxSession?
    val graphics: SandboxGraphics?
    val stepClock: OfflineStepClock
    val hudMenuOpen: Boolean
    val inMatchSettingsOpen: Boolean
    val commandConsoleOpen: Boolean
    val debugLayerState: HudDebugLayerState
    val messageStreamState: MatchMessageStreamState
    val uiAudio: ClientUiAudioRouter
    val hudActionPanel: HudActionPanel
    val messageFeedOverlay: MatchMessageFeedOverlay
    val settlementOverlay: MatchSettlementOverlay
    val minimapActor: Actor
    val mapInput: SandboxInput
    val commandField: TextField
    fun cameraJoystickActive(paused: Boolean): Boolean
    fun clearCameraJoystick(event: String, generation: Long, systemPointer: Int? = null)
    fun clearAllTouchOwnershipOnSystemCancel(generation: Long) {}
    fun toggleDebugLayer(generation: Long)
    fun toggleDebugSubLayer(layer: String, generation: Long)
    fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean)
    fun closeCommandConsole(generation: Long)
    fun submitCommandConsoleLine()
    fun togglePauseInternal(generation: Long)
    fun setHudMenuOpen(open: Boolean)
    fun resumeFromPause(generation: Long)
    fun cancelInput(generation: Long = 0L)
    fun closeOutGameDropdowns(): Boolean
    fun hasActiveShellModal(): Boolean
    fun closeShellModal()
    fun closeInMatchSettings()
    fun toggleMinimapColorMode() = Unit
    fun jumpToRecentAlert(): Boolean = false
    fun cycleSubWorld(delta: Int): Boolean = false
    val cinemaModeEnabled: Boolean get() = false
    fun toggleCinemaMode() {}
    fun recordDirectorKeyframe() {}
    fun toggleDirectorFollow() {}
    fun jumpDirectorKeyframe(next: Boolean) {}
    fun selectRate(rate: OfflineRate, generation: Long) {
        stepClock.setRate(rate)
        notifyHudDirty()
    }
    fun notifyHudDirty()
}

/**
 * Deep module owning pre-stage input routing: hover scroll-focus arbitration, cursor world tracking,
 * `F3` / `F3+B/R/D/G/H` debug combos, `/` sandbox console trigger, `Space`/`T`/`Enter` shortcuts,
 * and `ESC`/`BACK` modal & target-mode stack pop (`ENG-P024-006`).
 */
internal class InGameShortcutRouter(
    internal val host: InGameShortcutHost,
    private val altPressedProvider: () -> Boolean = {
        Gdx.input != null &&
            (Gdx.input.isKeyPressed(Input.Keys.ALT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.ALT_RIGHT))
    },
) {
    private var f3Held = false
    private var f3ComboUsed = false
    var swallowNextSlashTyped = false
    var lastCursorWorld: Position? = null
        private set
    var lastMouseMovedScreenX: Int = -1
        private set
    var lastMouseMovedScreenY: Int = -1
        private set

    fun resetKeyState() {
        f3Held = false
        f3ComboUsed = false
    }

    fun resetPointerState() {
        lastMouseMovedScreenX = -1
        lastMouseMovedScreenY = -1
    }

    fun resetOnInputModeSwitch() {
        resetKeyState()
        resetPointerState()
        lastCursorWorld = null
    }

    fun resetForMatchClose() {
        resetKeyState()
        resetPointerState()
        lastCursorWorld = null
        swallowNextSlashTyped = false
    }

    fun createPreStageInputProcessor(
        viewport: ScreenViewport,
        battlefieldWidthProvider: () -> Float,
        battlefieldHeightProvider: () -> Float,
        isHostPaused: () -> Boolean,
        isHostLoading: () -> Boolean,
        activeGenerationProvider: () -> Long,
        onOutGameEscapeOrBack: () -> Boolean,
        onOutGameKeyDown: (Int) -> Boolean,
    ): InputProcessor = object : InputAdapter() {
        override fun touchCancelled(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
            val gen = activeGenerationProvider()
            if (host.cameraJoystickActive(isHostPaused())) {
                host.clearCameraJoystick("system-cancel", gen, pointer)
            }
            host.clearAllTouchOwnershipOnSystemCancel(gen)
            return false
        }

        override fun touchDown(screenX: Int, screenY: Int, pointer: Int, button: Int): Boolean {
            if (host.touchControls && host.actorsInitialized && host.hudActionPanel.hasTouchPreview) {
                val pt = host.stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
                if (host.hudActionPanel.isPointInTouchPreviewCard(pt.x, pt.y)) {
                    // Let Stage deliver the touch to interactive preview card controls (`- xx +`, Upgrade/Cancel)
                    return false
                }
                if (!host.hudActionPanel.isPointOnExclusiveKey(pt.x, pt.y)) {
                    host.hudActionPanel.clearTouchPreview()
                }
            }
            if (host.messageStreamState.historyOpen && button == Input.Buttons.LEFT && host.actorsInitialized) {
                val pt = host.stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
                if (host.messageFeedOverlay.hit(pt.x, pt.y, true) == null) {
                    host.messageStreamState.closeHistory()
                    host.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                    host.notifyHudDirty()
                }
            }
            if (!host.touchControls && host.session != null && pointer == 0) {
                host.graphics?.projection?.let { proj ->
                    val bfPt = battlefieldPoint(
                        screenX, screenY, Gdx.graphics.height,
                        viewport.screenX, viewport.screenY, viewport.screenWidth, viewport.screenHeight,
                        battlefieldWidthProvider().toDouble(), battlefieldHeightProvider().toDouble(),
                    )
                    if (bfPt != null) lastCursorWorld = proj.toWorld(bfPt.x, bfPt.y)
                }
            }
            return !host.hudMenuOpen && !host.inMatchSettingsOpen && !host.stepClock.isPaused &&
                !host.settlementOverlay.blocksBattlefieldInput &&
                pointer == 0 && button == Input.Buttons.RIGHT && host.mapInput.cancelSandboxPick()
        }

        override fun mouseMoved(screenX: Int, screenY: Int): Boolean {
            if (!host.touchControls && host.session != null && !host.inMatchSettingsOpen) {
                lastMouseMovedScreenX = screenX
                lastMouseMovedScreenY = screenY
                host.graphics?.projection?.let { proj ->
                    val bfPt = battlefieldPoint(
                        screenX, screenY, Gdx.graphics.height,
                        viewport.screenX, viewport.screenY, viewport.screenWidth, viewport.screenHeight,
                        battlefieldWidthProvider().toDouble(), battlefieldHeightProvider().toDouble(),
                    )
                    if (bfPt != null) lastCursorWorld = proj.toWorld(bfPt.x, bfPt.y)
                }
                if (!host.commandConsoleOpen) {
                    val point = host.stage.screenToStageCoordinates(Vector2(screenX.toFloat(), screenY.toFloat()))
                    val hit = host.stage.hit(point.x, point.y, true)
                    host.stage.scrollFocus = host.settlementOverlay.scrollTarget(hit)
                        ?: host.messageFeedOverlay.scrollTarget(hit)
                        ?: host.hudActionPanel.scrollTarget(hit)
                        ?: host.minimapActor.takeIf { hit === it }
                }
            }
            return false
        }

        override fun keyDown(keycode: Int): Boolean {
            val gen = activeGenerationProvider()
            if (host.development && !host.touchControls && host.session?.isOpen == true &&
                !isHostLoading() && !isHostPaused() && !host.hudMenuOpen && !host.inMatchSettingsOpen && !host.stepClock.isPaused
            ) {
                if (keycode == Input.Keys.F3) {
                    if (!f3Held) {
                        f3Held = true
                        f3ComboUsed = false
                    }
                    return true
                }
                val f3PressedNow = f3Held || Gdx.input.isKeyPressed(Input.Keys.F3)
                if (f3PressedNow && host.debugLayerState.enabled) {
                    when (keycode) {
                        Input.Keys.B -> { f3ComboUsed = true; host.toggleDebugSubLayer("boxes", gen); return true }
                        Input.Keys.R -> { f3ComboUsed = true; host.toggleDebugSubLayer("routes", gen); return true }
                        Input.Keys.D -> { f3ComboUsed = true; host.toggleDebugSubLayer("details", gen); return true }
                        Input.Keys.G -> { f3ComboUsed = true; host.toggleDebugSubLayer("grid", gen); return true }
                        Input.Keys.H -> { f3ComboUsed = true; host.toggleDebugSubLayer("hotspots", gen); return true }
                    }
                }
            }
            if (HudSandboxConsole.isConsoleOpenKey(keycode) && HudSandboxConsole.canOpenConsole(
                    development = host.development,
                    commandConsoleOpen = host.commandConsoleOpen,
                    appPaused = isHostPaused(),
                    loading = isHostLoading(),
                    hudMenuOpen = host.hudMenuOpen || host.inMatchSettingsOpen,
                    touchControls = host.touchControls,
                    canDeploy = host.session?.canDeploy == true,
                    textFieldFocused = host.stage.keyboardFocus is TextField,
                    matchDeveloperMode = host.session?.developerMode == true,
                )
            ) {
                host.openCommandConsole(gen, swallowKeyTyped = true)
                return true
            }
            if (!host.commandConsoleOpen) {
                if (!host.touchControls && host.session?.isOpen == true && !isHostLoading() && !isHostPaused() &&
                    !host.hudMenuOpen && !host.inMatchSettingsOpen && !host.settlementOverlay.blocksBattlefieldInput &&
                    host.stage.keyboardFocus !is TextField
                ) {
                    val delta = when (keycode) {
                        Input.Keys.EQUALS, Input.Keys.PLUS, Input.Keys.NUMPAD_ADD -> 1
                        Input.Keys.MINUS, Input.Keys.NUMPAD_SUBTRACT -> -1
                        else -> 0
                    }
                    if (delta != 0 && !host.stepClock.isPaused && host.session?.isMatchFinished != true &&
                        !host.messageStreamState.historyOpen && !host.hasActiveShellModal()
                    ) {
                        val rates = OfflineRate.entries
                        val i = (host.stepClock.rate.ordinal + delta).coerceIn(rates.indices)
                        host.selectRate(rates[i], gen)
                        return true
                    }
                    if (keycode == com.rustedwarfare.reforge.client.replay.ReplayDirectorHotkeys.TOGGLE_CINEMA_MODE &&
                        !host.hasActiveShellModal()
                    ) {
                        host.toggleCinemaMode()
                        return true
                    }
                    if (host.session?.isReplaySession == true && !host.hasActiveShellModal()) {
                        when (keycode) {
                            com.rustedwarfare.reforge.client.replay.ReplayDirectorHotkeys.ADD_DIRECTOR_KEYFRAME -> {
                                host.recordDirectorKeyframe()
                                return true
                            }
                            com.rustedwarfare.reforge.client.replay.ReplayDirectorHotkeys.TOGGLE_DIRECTOR_FOLLOW -> {
                                host.toggleDirectorFollow()
                                return true
                            }
                            com.rustedwarfare.reforge.client.replay.ReplayDirectorHotkeys.PREV_DIRECTOR_KEYFRAME -> {
                                host.jumpDirectorKeyframe(next = false)
                                return true
                            }
                            com.rustedwarfare.reforge.client.replay.ReplayDirectorHotkeys.NEXT_DIRECTOR_KEYFRAME -> {
                                host.jumpDirectorKeyframe(next = true)
                                return true
                            }
                        }
                    }
                    if (keycode == Input.Keys.SPACE && host.session?.isMatchFinished != true) {
                        host.togglePauseInternal(gen)
                        return true
                    }
                    if (keycode == Input.Keys.BACKSPACE) {
                        if (host.jumpToRecentAlert()) return true
                    }
                    if ((keycode == Input.Keys.PAGE_UP || keycode == Input.Keys.PAGE_DOWN) &&
                        !host.stepClock.isPaused && !host.messageStreamState.historyOpen && !host.hasActiveShellModal()
                    ) {
                        val worldDelta = if (keycode == Input.Keys.PAGE_DOWN) 1 else -1
                        if (host.cycleSubWorld(worldDelta)) return true
                    }
                    if (altPressedProvider() && keycode == Input.Keys.F) {
                        host.toggleMinimapColorMode()
                        return true
                    }
                    if ((keycode == Input.Keys.T || keycode == Input.Keys.ENTER) && !host.messageStreamState.historyOpen) {
                        host.messageStreamState.openHistory()
                        if (host.actorsInitialized) {
                            host.stage.scrollFocus = host.messageFeedOverlay.defaultScrollActor
                        }
                        host.uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
                        host.notifyHudDirty()
                        return true
                    }
                }
                if (keycode == Input.Keys.ESCAPE || (host.isAndroidPlatform || host.touchControls) && keycode == Input.Keys.BACK) {
                    if (host.session == null) {
                        return onOutGameEscapeOrBack()
                    }
                    if (host.inMatchSettingsOpen) {
                        if (host.closeOutGameDropdowns()) {
                            host.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                            host.notifyHudDirty()
                            return true
                        }
                        if (host.hasActiveShellModal()) {
                            host.closeShellModal()
                        } else {
                            host.closeInMatchSettings()
                        }
                        host.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                        host.notifyHudDirty()
                        return true
                    }
                    if (host.actorsInitialized && host.settlementOverlay.surrenderConfirmOpen) {
                        host.settlementOverlay.closeSurrenderConfirm()
                        host.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                        host.notifyHudDirty()
                        return true
                    }
                    if (host.actorsInitialized && host.settlementOverlay.phase == SettlementOverlayPhase.BANNER) {
                        host.settlementOverlay.skipBannerToExpanded()
                        host.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        host.notifyHudDirty()
                        return true
                    }
                    if (host.actorsInitialized && host.settlementOverlay.phase == SettlementOverlayPhase.EXPANDED) {
                        host.settlementOverlay.collapseToSpectate()
                        if (host.stage.scrollFocus === host.settlementOverlay.defaultScrollActor) {
                            host.stage.scrollFocus = null
                        }
                        host.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                        host.notifyHudDirty()
                        return true
                    }
                    if (host.messageStreamState.historyOpen) {
                        host.messageStreamState.closeHistory()
                        if (host.actorsInitialized && host.stage.scrollFocus === host.messageFeedOverlay.defaultScrollActor) {
                            host.stage.scrollFocus = null
                        }
                        host.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                        host.notifyHudDirty()
                        return true
                    }
                    if (host.hudMenuOpen) {
                        host.setHudMenuOpen(false)
                        host.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                        host.notifyHudDirty()
                        return true
                    }
                    if (host.cinemaModeEnabled) {
                        host.toggleCinemaMode()
                        return true
                    }
                    if (host.stepClock.isPaused) {
                        host.resumeFromPause(gen)
                        return true
                    }
                    if (host.touchControls && host.actorsInitialized && host.hudActionPanel.hasTouchPreview) {
                        host.hudActionPanel.clearTouchPreview()
                        host.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        host.notifyHudDirty()
                        return true
                    }
                    val hasActiveTargetMode = host.mapInput.hasActiveTargetState
                    if (hasActiveTargetMode && (host.isAndroidPlatform || host.touchControls) && keycode == Input.Keys.BACK) {
                        host.mapInput.cancel()
                        host.notifyHudDirty()
                        return true
                    }
                    if (!hasActiveTargetMode && host.mapInput.globalBuildPanelOpen) {
                        host.mapInput.closeGlobalBuildPanel()
                        host.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
                        host.notifyHudDirty()
                        return true
                    }
                    if (!hasActiveTargetMode && host.session?.selectedBlueprintId != null) {
                        host.session?.selectBlueprint(null)
                        host.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                        host.notifyHudDirty()
                        return true
                    }
                    if (!hasActiveTargetMode && (!host.actorsInitialized || host.settlementOverlay.phase != SettlementOverlayPhase.BANNER)) {
                        host.setHudMenuOpen(true)
                        host.cancelInput()
                        host.uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
                        host.notifyHudDirty()
                        return true
                    }
                    if ((host.isAndroidPlatform || host.touchControls) && keycode == Input.Keys.BACK) {
                        return true
                    }
                }
                if (host.session == null && !isHostLoading()) {
                    return onOutGameKeyDown(keycode)
                }
                return false
            }
            if (keycode == Input.Keys.ESCAPE || ((host.isAndroidPlatform || host.touchControls) && keycode == Input.Keys.BACK)) {
                host.closeCommandConsole(gen)
                host.notifyHudDirty()
                return true
            }
            if (keycode == Input.Keys.ENTER) {
                host.submitCommandConsoleLine()
                return true
            }
            return false
        }

        override fun keyUp(keycode: Int): Boolean {
            if (keycode == Input.Keys.F3 && f3Held) {
                val usedCombo = f3ComboUsed
                f3Held = false
                f3ComboUsed = false
                if (!usedCombo && host.development && !host.touchControls && host.session?.isOpen == true &&
                    !isHostLoading() && !isHostPaused() && !host.hudMenuOpen && !host.inMatchSettingsOpen && !host.stepClock.isPaused
                ) {
                    host.toggleDebugLayer(activeGenerationProvider())
                }
                return true
            }
            return false
        }

        override fun keyTyped(character: Char): Boolean {
            if (swallowNextSlashTyped) {
                swallowNextSlashTyped = false
                if (HudSandboxConsole.isConsoleOpenChar(character)) return true
            }
            if (HudSandboxConsole.isConsoleOpenChar(character) && HudSandboxConsole.canOpenConsole(
                    development = host.development,
                    commandConsoleOpen = host.commandConsoleOpen,
                    appPaused = isHostPaused(),
                    loading = isHostLoading(),
                    hudMenuOpen = host.hudMenuOpen || host.inMatchSettingsOpen,
                    touchControls = host.touchControls,
                    canDeploy = host.session?.canDeploy == true,
                    textFieldFocused = host.stage.keyboardFocus is TextField,
                    matchDeveloperMode = host.session?.developerMode == true,
                )
            ) {
                host.openCommandConsole(activeGenerationProvider(), swallowKeyTyped = false)
                return true
            }
            return host.commandConsoleOpen && (character == '\r' || character == '\n')
        }
    }
}

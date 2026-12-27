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
    val keyBindings: KeyBindings get() = KeyBindings.DEFAULT
    fun handleInMatchSettingsKeyDown(keycode: Int): Boolean = false
    val cinemaModeEnabled: Boolean get() = false
    fun toggleCinemaMode() {}
    fun jumpReplayRelativeSeconds(deltaSec: Int) {}
    fun cycleReplayPerspective(reverse: Boolean) {}
    fun toggleReplayChart() {}
    fun toggleDirectorDrawer() {}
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
 * `F3` / `F3+B/R/D/G/H` debug combos, `/` sandbox console trigger, dual-scope (`IN_MATCH` & `REPLAY`)
 * customizable keybindings, and `ESC`/`BACK` modal & target-mode stack pop (`ENG-P024-006`).
 */
internal class InGameShortcutRouter(
    internal val host: InGameShortcutHost,
    private val altPressedProvider: () -> Boolean = {
        Gdx.input != null &&
            (Gdx.input.isKeyPressed(Input.Keys.ALT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.ALT_RIGHT))
    },
    private val ctrlPressedProvider: () -> Boolean = {
        Gdx.input != null &&
            (Gdx.input.isKeyPressed(Input.Keys.CONTROL_LEFT) || Gdx.input.isKeyPressed(Input.Keys.CONTROL_RIGHT))
    },
    private val shiftPressedProvider: () -> Boolean = {
        Gdx.input != null &&
            (Gdx.input.isKeyPressed(Input.Keys.SHIFT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.SHIFT_RIGHT))
    },
) {
    private val heldModifierKeys = HashSet<Int>()
    private val modifierSuppressedKeys = HashSet<Int>()
    private val panSuppressedKeys = HashSet<Int>()
    private val activeModifierPanChords = HashMap<Int, KeyChord>()
    private var debugHoldKeycode: Int = KeyChord.UNBOUND_KEYCODE
    private var f3Held = false
    private var f3ComboUsed = false
    var swallowNextSlashTyped = false
    var lastCursorWorld: Position? = null
        private set
    var lastMouseMovedScreenX: Int = -1
        private set
    var lastMouseMovedScreenY: Int = -1
        private set

    fun isPanKeySuppressed(keycode: Int): Boolean = keycode in panSuppressedKeys

    fun lockedPanChordForKey(keycode: Int): KeyChord? = activeModifierPanChords[keycode]

    private fun isModifierFamilyStillHeld(
        leftKey: Int,
        rightKey: Int,
        releasingKeycode: Int,
        familyProvider: () -> Boolean,
    ): Boolean {
        if (releasingKeycode != leftKey && releasingKeycode != rightKey) {
            return familyProvider() || leftKey in heldModifierKeys || rightKey in heldModifierKeys
        }
        val siblingKey = if (releasingKeycode == leftKey) rightKey else leftKey
        return siblingKey in heldModifierKeys || (Gdx.input != null && Gdx.input.isKeyPressed(siblingKey))
    }

    fun resetKeyState() {
        heldModifierKeys.clear()
        modifierSuppressedKeys.clear()
        panSuppressedKeys.clear()
        activeModifierPanChords.clear()
        debugHoldKeycode = KeyChord.UNBOUND_KEYCODE
        f3Held = false
        f3ComboUsed = false
        swallowNextSlashTyped = false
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
            if (keycode in InGameHotkeyRegistry.reservedModifierKeys) {
                heldModifierKeys.add(keycode)
            }
            val gen = activeGenerationProvider()
            if (host.inMatchSettingsOpen && host.handleInMatchSettingsKeyDown(keycode)) {
                return true
            }
            val textFieldFocused = host.actorsInitialized && host.stage.keyboardFocus is TextField
            if (keycode in modifierSuppressedKeys && !host.commandConsoleOpen && !textFieldFocused) {
                return true
            }
            if (f3Held && keycode == debugHoldKeycode) {
                return true
            }
            val bindings = host.keyBindings
            val ctrlPressed = ctrlPressedProvider() ||
                Input.Keys.CONTROL_LEFT in heldModifierKeys || Input.Keys.CONTROL_RIGHT in heldModifierKeys
            val shiftPressed = shiftPressedProvider() ||
                Input.Keys.SHIFT_LEFT in heldModifierKeys || Input.Keys.SHIFT_RIGHT in heldModifierKeys
            val altPressed = altPressedProvider() ||
                Input.Keys.ALT_LEFT in heldModifierKeys || Input.Keys.ALT_RIGHT in heldModifierKeys
            val isReplay = host.session?.isReplaySession == true
            if (!host.commandConsoleOpen && host.session?.isOpen == true && !host.inMatchSettingsOpen &&
                !textFieldFocused && !host.hasActiveShellModal() &&
                (ctrlPressed || shiftPressed || altPressed) &&
                keycode !in InGameHotkeyRegistry.reservedModifierKeys &&
                keycode != Input.Keys.ESCAPE && keycode != Input.Keys.BACK
            ) {
                modifierSuppressedKeys.add(keycode)
                val activePanChord = InGameHotkeyRegistry.resolveActiveCameraPanChord(
                    keycode = keycode,
                    keyBindings = bindings,
                    ctrl = ctrlPressed,
                    shift = shiftPressed,
                    alt = altPressed,
                    suppressReplayBoundKeys = isReplay,
                )
                if (activePanChord == null) {
                    panSuppressedKeys.add(keycode)
                } else if (activePanChord.ctrl || activePanChord.shift || activePanChord.alt) {
                    activeModifierPanChords[keycode] = activePanChord
                }
            }
            val canRouteMatchHotkeys = !host.commandConsoleOpen &&
                !host.touchControls &&
                host.session?.isOpen == true &&
                !isHostLoading() &&
                !isHostPaused() &&
                !host.hudMenuOpen &&
                !host.inMatchSettingsOpen &&
                !textFieldFocused &&
                !host.hasActiveShellModal() &&
                (!host.actorsInitialized || !host.settlementOverlay.blocksBattlefieldInput)
            val canDispatchDebug = host.development && canRouteMatchHotkeys && !host.stepClock.isPaused
            // Active F3+B/R/D/G/H sub-layer chord while the debug hold key is already depressed
            if (canDispatchDebug && f3Held && host.debugLayerState.enabled) {
                when (keycode) {
                    Input.Keys.B -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("boxes", gen); return true }
                    Input.Keys.R -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("routes", gen); return true }
                    Input.Keys.D -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("details", gen); return true }
                    Input.Keys.G -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("grid", gen); return true }
                    Input.Keys.H -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("hotspots", gen); return true }
                }
            }
            // In replay sessions, REPLAY-scoped bindings strictly precede IN_MATCH debug F3 so custom or cross-scope bindings are never swallowed.
            if (canRouteMatchHotkeys && isReplay) {
                if (dispatchReplayScopedKeyDown(keycode, bindings, ctrlPressed, shiftPressed, altPressed, gen)) {
                    if (HudSandboxConsole.isConsoleOpenKey(keycode)) {
                        swallowNextSlashTyped = true
                    }
                    return true
                }
            }
            if (canDispatchDebug) {
                val debugChord = bindings.chordOf(KeyBindAction.TOGGLE_DEBUG)
                val allowDebugToggle = !isReplay || debugChord == KeyBindAction.TOGGLE_DEBUG.defaultChord
                if (allowDebugToggle && debugChord.matches(keycode, ctrlPressed, shiftPressed, altPressed)) {
                    if (HudSandboxConsole.isConsoleOpenKey(keycode)) {
                        swallowNextSlashTyped = true
                    }
                    if (!f3Held) {
                        f3Held = true
                        debugHoldKeycode = keycode
                        f3ComboUsed = false
                    }
                    return true
                }
                val f3PressedNow = f3Held ||
                    (allowDebugToggle && !debugChord.isUnbound && Gdx.input != null && Gdx.input.isKeyPressed(debugChord.keycode))
                if (f3PressedNow && host.debugLayerState.enabled) {
                    when (keycode) {
                        Input.Keys.B -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("boxes", gen); return true }
                        Input.Keys.R -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("routes", gen); return true }
                        Input.Keys.D -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("details", gen); return true }
                        Input.Keys.G -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("grid", gen); return true }
                        Input.Keys.H -> { panSuppressedKeys.add(keycode); f3ComboUsed = true; host.toggleDebugSubLayer("hotspots", gen); return true }
                    }
                }
            }
            if (HudSandboxConsole.isConsoleOpenKey(keycode)) {
                val slashClaimed = canRouteMatchHotkeys && isConsoleKeyClaimedByActiveScope(
                    keycode = keycode,
                    bindings = bindings,
                    ctrl = ctrlPressed,
                    shift = shiftPressed,
                    alt = altPressed,
                    isReplay = isReplay,
                )
                if (slashClaimed) {
                    swallowNextSlashTyped = true
                } else if (HudSandboxConsole.canOpenConsole(
                        development = host.development,
                        commandConsoleOpen = host.commandConsoleOpen,
                        appPaused = isHostPaused(),
                        loading = isHostLoading(),
                        hudMenuOpen = host.hudMenuOpen || host.inMatchSettingsOpen,
                        touchControls = host.touchControls,
                        canDeploy = host.session?.canDeploy == true,
                        textFieldFocused = textFieldFocused,
                        matchDeveloperMode = host.session?.developerMode == true,
                        claimedByExplicitBinding = false,
                    )
                ) {
                    host.openCommandConsole(gen, swallowKeyTyped = true)
                    return true
                }
            }
            if (!host.commandConsoleOpen) {
                if (!host.touchControls && host.session?.isOpen == true && !isHostLoading() && !isHostPaused() &&
                    !host.hudMenuOpen && !host.inMatchSettingsOpen && !host.settlementOverlay.blocksBattlefieldInput &&
                    host.stage.keyboardFocus !is TextField
                ) {
                    val speedDelta = if (!isReplay) resolveSpeedDelta(keycode, bindings, ctrlPressed, shiftPressed, altPressed) else 0
                    if (speedDelta != 0 && !host.stepClock.isPaused && host.session?.isMatchFinished != true &&
                        !host.messageStreamState.historyOpen && !host.hasActiveShellModal()
                    ) {
                        val rates = OfflineRate.entries
                        val i = (host.stepClock.rate.ordinal + speedDelta).coerceIn(rates.indices)
                        host.selectRate(rates[i], gen)
                        return true
                    }
                    if (!isReplay && !host.hasActiveShellModal() &&
                        bindings.matches(KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE, keycode, ctrlPressed, shiftPressed, altPressed) &&
                        !isClaimedByInMatchInput(keycode, bindings, ctrlPressed, shiftPressed, altPressed)
                    ) {
                        host.toggleCinemaMode()
                        return true
                    }
                    val pauseChord = bindings.chordOf(KeyBindAction.TOGGLE_PAUSE)
                    val exactPauseMatch = pauseChord.matches(keycode, ctrlPressed, shiftPressed, altPressed)
                    val loosePauseMatch = !exactPauseMatch &&
                        !bindings.hasExactMatchInScope(KeyBindingScope.IN_MATCH, keycode, ctrlPressed, shiftPressed, altPressed) &&
                        pauseChord.matches(keycode, ctrlPressed, shiftPressed, altPressed, ignoreOptionalShift = true)
                    if (!isReplay && host.session?.isMatchFinished != true && (exactPauseMatch || loosePauseMatch)) {
                        host.togglePauseInternal(gen)
                        return true
                    }
                    if (!isReplay &&
                        bindings.matches(KeyBindAction.JUMP_RECENT_ALERT, keycode, ctrlPressed, shiftPressed, altPressed) &&
                        !InGameHotkeyRegistry.shouldYieldKey67AlertJumpToDelete(
                            keycode, bindings, ctrlPressed, shiftPressed, altPressed, host.session,
                        )
                    ) {
                        if (host.jumpToRecentAlert()) return true
                    }
                    if (!host.stepClock.isPaused && !host.messageStreamState.historyOpen && !host.hasActiveShellModal()) {
                        val prevMatch = bindings.matches(KeyBindAction.PREV_SUB_WORLD, keycode, ctrlPressed, shiftPressed, altPressed)
                        val nextMatch = bindings.matches(KeyBindAction.NEXT_SUB_WORLD, keycode, ctrlPressed, shiftPressed, altPressed)
                        if (prevMatch || nextMatch) {
                            val worldDelta = if (nextMatch) 1 else -1
                            if (host.cycleSubWorld(worldDelta)) return true
                        }
                    }
                    if (!isReplay && bindings.matches(KeyBindAction.TOGGLE_MINIMAP_COLOR, keycode, ctrlPressed, shiftPressed, altPressed)) {
                        host.toggleMinimapColorMode()
                        return true
                    }
                    val openHistoryMatch = !isReplay && (
                        bindings.matches(KeyBindAction.OPEN_MESSAGE_HISTORY, keycode, ctrlPressed, shiftPressed, altPressed) ||
                            (!ctrlPressed && !shiftPressed && !altPressed && keycode == Input.Keys.ENTER &&
                                bindings.chordOf(KeyBindAction.OPEN_MESSAGE_HISTORY) == KeyBindAction.OPEN_MESSAGE_HISTORY.defaultChord &&
                                !bindings.isChordBoundInScope(KeyBindingScope.IN_MATCH, KeyChord(Input.Keys.ENTER)))
                        )
                    if (openHistoryMatch && !host.messageStreamState.historyOpen) {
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
                    if (host.cinemaModeEnabled) {
                        host.toggleCinemaMode()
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
            heldModifierKeys.remove(keycode)
            modifierSuppressedKeys.remove(keycode)
            panSuppressedKeys.remove(keycode)
            activeModifierPanChords.remove(keycode)
            if (keycode in InGameHotkeyRegistry.reservedModifierKeys && activeModifierPanChords.isNotEmpty()) {
                val ctrlNow = isModifierFamilyStillHeld(
                    Input.Keys.CONTROL_LEFT,
                    Input.Keys.CONTROL_RIGHT,
                    keycode,
                    ctrlPressedProvider,
                )
                val shiftNow = isModifierFamilyStillHeld(
                    Input.Keys.SHIFT_LEFT,
                    Input.Keys.SHIFT_RIGHT,
                    keycode,
                    shiftPressedProvider,
                )
                val altNow = isModifierFamilyStillHeld(
                    Input.Keys.ALT_LEFT,
                    Input.Keys.ALT_RIGHT,
                    keycode,
                    altPressedProvider,
                )
                val it = activeModifierPanChords.entries.iterator()
                while (it.hasNext()) {
                    val (primaryKey, lockedChord) = it.next()
                    val requiredHeld = (!lockedChord.ctrl || ctrlNow) &&
                        (!lockedChord.shift || shiftNow) &&
                        (!lockedChord.alt || altNow)
                    if (!requiredHeld) {
                        panSuppressedKeys.add(primaryKey)
                        it.remove()
                    }
                }
            }
            if (HudSandboxConsole.isConsoleOpenKey(keycode)) {
                swallowNextSlashTyped = false
            }
            if (f3Held && keycode == debugHoldKeycode) {
                val usedCombo = f3ComboUsed
                f3Held = false
                debugHoldKeycode = KeyChord.UNBOUND_KEYCODE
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
            if (HudSandboxConsole.isConsoleOpenChar(character)) {
                val bindings = host.keyBindings
                val ctrl = ctrlPressedProvider()
                val shift = shiftPressedProvider()
                val alt = altPressedProvider()
                val isReplay = host.session?.isReplaySession == true
                val slashClaimed = isConsoleKeyClaimedByActiveScope(Input.Keys.SLASH, bindings, ctrl, shift, alt, isReplay) ||
                    isConsoleKeyClaimedByActiveScope(Input.Keys.NUMPAD_DIVIDE, bindings, ctrl, shift, alt, isReplay)
                if (HudSandboxConsole.canOpenConsole(
                        development = host.development,
                        commandConsoleOpen = host.commandConsoleOpen,
                        appPaused = isHostPaused(),
                        loading = isHostLoading(),
                        hudMenuOpen = host.hudMenuOpen || host.inMatchSettingsOpen,
                        touchControls = host.touchControls,
                        canDeploy = host.session?.canDeploy == true,
                        textFieldFocused = host.stage.keyboardFocus is TextField,
                        matchDeveloperMode = host.session?.developerMode == true,
                        claimedByExplicitBinding = slashClaimed,
                    )
                ) {
                    host.openCommandConsole(activeGenerationProvider(), swallowKeyTyped = false)
                    return true
                }
            }
            return host.commandConsoleOpen && (character == '\r' || character == '\n')
        }
    }

    private fun dispatchReplayScopedKeyDown(
        keycode: Int,
        bindings: KeyBindings,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
        gen: Long,
    ): Boolean {
        // Pass 1: exact modifier match across all REPLAY actions so explicit Shift+Key / Alt+Key
        // bindings are never shadowed by unmodified single-key actions (e.g., Shift+Tab).
        val exactMatch = when {
            bindings.matches(KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE, keycode, ctrl, shift, alt) -> {
                host.toggleCinemaMode(); true
            }
            bindings.matches(KeyBindAction.REPLAY_TOGGLE_PAUSE, keycode, ctrl, shift, alt) -> {
                host.togglePauseInternal(gen); true
            }
            bindings.matches(KeyBindAction.REPLAY_BACK_10S, keycode, ctrl, shift, alt) -> {
                host.jumpReplayRelativeSeconds(-10); true
            }
            bindings.matches(KeyBindAction.REPLAY_FWD_10S, keycode, ctrl, shift, alt) -> {
                host.jumpReplayRelativeSeconds(10); true
            }
            bindings.matches(KeyBindAction.REPLAY_CYCLE_PERSPECTIVE, keycode, ctrl, shift, alt) -> {
                host.cycleReplayPerspective(reverse = false); true
            }
            bindings.matches(KeyBindAction.REPLAY_TOGGLE_TIMELINE_CHART, keycode, ctrl, shift, alt) -> {
                host.toggleReplayChart(); true
            }
            bindings.matches(KeyBindAction.REPLAY_TOGGLE_DIRECTOR_DRAWER, keycode, ctrl, shift, alt) -> {
                host.toggleDirectorDrawer(); true
            }
            bindings.matches(KeyBindAction.REPLAY_DIRECTOR_ADD_KEYFRAME, keycode, ctrl, shift, alt) -> {
                host.recordDirectorKeyframe(); true
            }
            bindings.matches(KeyBindAction.REPLAY_DIRECTOR_TOGGLE_FOLLOW, keycode, ctrl, shift, alt) -> {
                host.toggleDirectorFollow(); true
            }
            bindings.matches(KeyBindAction.REPLAY_DIRECTOR_PREV_KEYFRAME, keycode, ctrl, shift, alt) -> {
                host.jumpDirectorKeyframe(next = false); true
            }
            bindings.matches(KeyBindAction.REPLAY_DIRECTOR_NEXT_KEYFRAME, keycode, ctrl, shift, alt) -> {
                host.jumpDirectorKeyframe(next = true); true
            }
            else -> false
        }
        if (exactMatch) return true
        // Pass 2: optional Shift-reverse perspective cycle when no explicit REPLAY chord owns this key combo.
        if (bindings.matches(KeyBindAction.REPLAY_CYCLE_PERSPECTIVE, keycode, ctrl, shift, alt, ignoreOptionalShift = true)) {
            val chord = bindings.chordOf(KeyBindAction.REPLAY_CYCLE_PERSPECTIVE)
            host.cycleReplayPerspective(reverse = shift && !chord.shift)
            return true
        }
        return false
    }

    private fun resolveSpeedDelta(
        keycode: Int,
        bindings: KeyBindings,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
    ): Int {
        if (bindings.matches(KeyBindAction.SPEED_UP, keycode, ctrl, shift, alt)) return 1
        if (bindings.matches(KeyBindAction.SPEED_DOWN, keycode, ctrl, shift, alt)) return -1
        if (!ctrl && !shift && !alt && !bindings.isChordBoundInScope(KeyBindingScope.IN_MATCH, KeyChord(keycode))) {
            if (bindings.chordOf(KeyBindAction.SPEED_UP) == KeyBindAction.SPEED_UP.defaultChord &&
                (keycode == Input.Keys.PLUS || keycode == Input.Keys.NUMPAD_ADD)
            ) {
                return 1
            }
            if (bindings.chordOf(KeyBindAction.SPEED_DOWN) == KeyBindAction.SPEED_DOWN.defaultChord &&
                keycode == Input.Keys.NUMPAD_SUBTRACT
            ) {
                return -1
            }
        }
        return 0
    }

    private fun isConsoleKeyClaimedByActiveScope(
        keycode: Int,
        bindings: KeyBindings,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
        isReplay: Boolean,
    ): Boolean {
        if (isReplay) {
            return bindings.hasExactMatchInScope(KeyBindingScope.REPLAY, keycode, ctrl, shift, alt) ||
                bindings.matches(KeyBindAction.REPLAY_CYCLE_PERSPECTIVE, keycode, ctrl, shift, alt, ignoreOptionalShift = true) ||
                InGameHotkeyRegistry.isKeyActiveForCameraPan(keycode, bindings, ctrl, shift, alt, suppressReplayBoundKeys = true)
        }
        return isClaimedByInMatchInput(keycode, bindings, ctrl, shift, alt) ||
            bindings.matches(KeyBindAction.TOGGLE_PAUSE, keycode, ctrl, shift, alt, ignoreOptionalShift = true) ||
            bindings.matches(KeyBindAction.TOGGLE_DEBUG, keycode, ctrl, shift, alt) ||
            bindings.matches(KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE, keycode, ctrl, shift, alt)
    }

    private fun isClaimedByInMatchInput(
        keycode: Int,
        bindings: KeyBindings,
        ctrl: Boolean,
        shift: Boolean,
        alt: Boolean,
    ): Boolean {
        if (bindings.hasExactMatchInScope(KeyBindingScope.IN_MATCH, keycode, ctrl, shift, alt)) return true
        if (InGameHotkeyRegistry.resolveDiscreteAction(keycode, bindings, ctrl, shift, alt) != null) return true
        if (InGameHotkeyRegistry.resolveControlGroupIndex(
                keycode = keycode,
                keyBindings = bindings,
                ctrl = ctrl,
                shift = shift,
                alt = alt,
                isReplaySession = false,
            ) != null
        ) return true
        if (host.session?.isAllAiSpectator == true && (keycode == Input.Keys.GRAVE || keycode == Input.Keys.NUM_0)) {
            return true
        }
        if (resolveSpeedDelta(keycode, bindings, ctrl, shift, alt) != 0) return true
        if (bindings.isKeycodeUsedByCameraPan(keycode)) return true
        if (!ctrl && host.actorsInitialized) {
            when (host.mapInput.reconciledState()) {
                is TargetSelectionState.FormationDeploy -> if (keycode in FORMATION_SUBMODE_KEYS) return true
                is TargetSelectionState.RallyWait -> if (!alt && keycode in RALLY_SUBMODE_KEYS) return true
                else -> Unit
            }
        }
        return false
    }

    companion object {
        private val FORMATION_SUBMODE_KEYS: Set<Int> = setOf(
            Input.Keys.A,
            Input.Keys.P,
            Input.Keys.R,
            Input.Keys.TAB,
            Input.Keys.NUM_1,
            Input.Keys.NUM_2,
            Input.Keys.NUM_3,
            Input.Keys.M,
            Input.Keys.N,
        )

        private val RALLY_SUBMODE_KEYS: Set<Int> = setOf(
            Input.Keys.TAB,
            Input.Keys.V,
            Input.Keys.NUM_1,
            Input.Keys.NUM_2,
            Input.Keys.NUM_3,
        )
    }
}

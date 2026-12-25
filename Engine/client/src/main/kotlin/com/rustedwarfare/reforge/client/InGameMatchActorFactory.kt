package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.InputEvent
import com.badlogic.gdx.scenes.scene2d.InputListener
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Scene2D match actor assembly (HUD overlays, minimap, camera joystick, action panel, console,
 * and [SandboxInput] wiring) extracted from [InGameMatchScreen].
 */
internal class InGameMatchActorFactory(private val screen: InGameMatchScreen) {
    fun createActors(
        skin: Skin,
        stage: Stage,
        viewport: ScreenViewport,
        battlefieldWidthProvider: () -> Float,
        battlefieldHeightProvider: () -> Float,
        isHostPaused: () -> Boolean,
        isHostLoading: () -> Boolean,
        activeGenerationProvider: () -> Long,
    ) {
        screen.stage = stage
        screen.settlementOverlay = MatchSettlementOverlay(
            skin = skin,
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            onSpectateChosen = {
                val cur = screen.session
                if (cur != null && cur.isMatchFinished) {
                    cur.enterPostMatchFullMapReplay()
                }
                screen.onHudDirty()
            },
            onRestartMatch = {
                screen.settlementOverlay.reset()
                screen.onRequestRestartMatch()
            },
            onReturnToLobby = {
                screen.settlementOverlay.reset()
                screen.onRequestLeaveMatch()
            },
            onConfirmSurrender = {
                val cur = screen.session
                if (cur != null && cur.canSurrender) {
                    screen.closeCommandConsole(activeGenerationProvider())
                    screen.cancelInput(activeGenerationProvider())
                    cur.surrender()
                    screen.settlementOverlay.stepAndObserve(cur, 0f)
                    screen.onHudDirty()
                }
            },
            onUiClickSound = { screen.uiAudio.play(ClientUiSoundCue.UI_CLICK) },
            themeProvider = screen.uiThemeProvider,
            soundSink = screen.uiAudio.asSoundSink(),
        )
        screen.mapInput = SandboxInput(
            { screen.session },
            { screen.graphics?.projection },
            { x, y ->
                battlefieldPoint(
                    x, y, Gdx.graphics.height,
                    viewport.screenX, viewport.screenY, viewport.screenWidth, viewport.screenHeight,
                    battlefieldWidthProvider().toDouble(), battlefieldHeightProvider().toDouble(),
                )
            },
            {
                !isHostPaused() && screen.session != null && !screen.hudMenuOpen && !screen.inMatchSettingsOpen &&
                    !screen.stepClock.isPaused && !screen.settlementOverlay.blocksBattlefieldInput
            },
            { stage.keyboardFocus is TextField },
            { Gdx.input.isKeyPressed(it) },
            screen.onHudDirty,
            screen.evidence,
            screen.touchControls,
            { x, y ->
                val bottom = Gdx.graphics.height - y
                x >= viewport.screenX && x < viewport.screenX + viewport.screenWidth &&
                    bottom >= viewport.screenY && bottom < viewport.screenY + viewport.screenHeight
            },
            battlefieldAt = { x, y -> screen.battlefieldAt(x, y) },
            cameraTakeover = { reason -> screen.takeOverCamera(reason) },
            cameraFollowsUnit = { screen.scriptedCamera?.followsUnit == true },
            onGuardUnsupported = {
                screen.hudEvents.pushWarning(UiStrings.get("unsupported.guard"))
                screen.uiAudio.play(ClientUiSoundCue.UI_ERROR)
                screen.onHudDirty()
            },
            zoomSensitivityProvider = { screen.userSettingsProvider().cameraZoomSensitivity },
            touchControlsProvider = { screen.touchControls },
            onTogglePause = {
                if (isHostPaused() || isHostLoading() || screen.session?.isOpen != true || screen.session?.isMatchFinished == true) {
                    false
                } else {
                    screen.togglePauseInternal(activeGenerationProvider())
                    true
                }
            },
            onOpenMessageHistory = {
                if (!screen.messageStreamState.historyOpen) {
                    screen.messageStreamState.openHistory()
                    screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
                    screen.onHudDirty()
                    true
                } else {
                    false
                }
            },
            cameraActive = {
                !isHostPaused() && screen.session != null && !screen.hudMenuOpen && !screen.inMatchSettingsOpen &&
                    !screen.settlementOverlay.blocksBattlefieldInput
            },
            onPartialShortFunds = {
                screen.hudEvents.pushWarning(UiStrings.get("noFunds"))
                screen.onHudDirty()
            },
            onAudioCue = { cue -> screen.uiAudio.play(cue) },
            onOrderAttackCue = { screen.uiAudio.playOrderAttackAlternating() },
            touchOwnership = screen.touchOwnership,
            touchSettingsProvider = screen.userSettingsProvider,
            onPlacementWarning = { msg ->
                screen.hudEvents.pushWarning(msg)
                screen.onHudDirty()
            },
        )
        screen.hudOverlay = InGameHudOverlay(
            skin = skin,
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            unitIconProvider = { screen.graphics?.unitIcon(it) },
            commandIconProvider = screen.commandIconProvider,
            themeProvider = screen.uiThemeProvider,
            touchControlsProvider = { screen.touchControls },
            callbacks = createHudCallbacks(isHostPaused, isHostLoading, activeGenerationProvider),
        ).also(stage::addActor)

        screen.cameraJoystickArea = createCameraJoystickActor(stage, isHostPaused, activeGenerationProvider)
        screen.minimapActor = createMinimapActor(stage, isHostPaused)
        screen.minimapColorToggleActor = createMinimapColorToggleActor(skin, stage, isHostPaused)

        screen.hudDebugOverlay = HudDebugOverlay(
            environment = screen.environment,
            skin = skin,
            touchControlsProvider = { screen.touchControls },
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            onToggleBoxes = { screen.toggleDebugSubLayer("boxes", activeGenerationProvider()) },
            onToggleRoutes = { screen.toggleDebugSubLayer("routes", activeGenerationProvider()) },
            onToggleDetails = { screen.toggleDebugSubLayer("details", activeGenerationProvider()) },
            onToggleGrid = { screen.toggleDebugSubLayer("grid", activeGenerationProvider()) },
            onToggleHotspots = { screen.toggleDebugSubLayer("hotspots", activeGenerationProvider()) },
            themeProvider = screen.uiThemeProvider,
        ).also(stage::addActor)

        screen.hudGroupBar = createGroupBarActor(skin, stage, isHostPaused)
        screen.hudSubWorldBar = HudSubWorldSwitchBar(
            skin = skin,
            touchControlsProvider = { screen.touchControls },
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            onSelectWorld = { targetWorldId -> screen.switchActiveWorld(targetWorldId) },
            themeProvider = screen.uiThemeProvider,
            touchOwnership = screen.touchOwnership,
        ).also(stage::addActor)
        screen.hudReplayBar = com.rustedwarfare.reforge.client.replay.HudReplayControlBar(
            skin = skin,
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            themeProvider = screen.uiThemeProvider,
            onTogglePause = { screen.togglePauseInternal(activeGenerationProvider()) },
            onSelectSpeed = { spd -> screen.selectReplaySpeed(spd, activeGenerationProvider()) },
            onJumpRelativeSeconds = { sec -> screen.jumpReplayRelativeSeconds(sec) },
            onScrubEnded = { step -> screen.endReplayScrubInternal(step) },
            onDebouncedSeekApplied = { screen.onReplaySeekAppliedInternal() },
            onCyclePerspective = { rev -> screen.cycleReplayPerspective(rev) },
            onToggleTimelineChart = { screen.toggleReplayChartInternal() },
            isTimelineChartOpen = { screen.replayChartOpen },
        ).also(stage::addActor)
        screen.hudReplayChartOverlay = MatchTimelineChartPanel(
            skin = skin,
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            themeProvider = screen.uiThemeProvider,
            embedded = false,
            onScrubEnded = { step -> screen.endReplayScrubInternal(step) },
            onCloseRequested = {
                if (screen.replayChartOpen) screen.toggleReplayChartInternal()
            },
        ).also(stage::addActor)
        screen.messageFeedOverlay = createMessageFeedActor(skin, stage)
        stage.addActor(screen.settlementOverlay)

        screen.touchLeftControls = TouchHudLeftControls(
            skin = skin,
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            themeProvider = screen.uiThemeProvider,
            touchOwnership = screen.touchOwnership,
            gesturesProvider = { screen.mapInput.touchGestures },
            projectionProvider = { screen.graphics?.projection },
            cameraTakeover = { reason -> screen.takeOverCamera(reason) },
            onStateMutated = screen.onHudDirty,
        ).also(stage::addActor)

        screen.touchPlacementBar = TouchPlacementActionBar(
            skin = skin,
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            themeProvider = screen.uiThemeProvider,
            touchOwnership = screen.touchOwnership,
            onCancel = {
                screen.mapInput.cancelTouchPlacement()
                screen.onHudDirty()
            },
            onConfirm = {
                screen.mapInput.confirmTouchPlacement(keepMode = false)
                screen.onHudDirty()
            },
            onContinue = {
                screen.mapInput.confirmTouchPlacement(keepMode = true)
                screen.onHudDirty()
            },
            onToggleLine = {
                screen.mapInput.toggleTouchLinePlacement()
                screen.onHudDirty()
            },
            onClearRally = {
                screen.mapInput.clearTouchRally()
                screen.onHudDirty()
            },
            onFlip180 = {
                screen.mapInput.formationInput.flip180()
                screen.onHudDirty()
            },
            onCycleSpacing = {
                screen.mapInput.formationInput.cycleSpacing()
                screen.onHudDirty()
            },
            onCycleRallyTier = {
                screen.mapInput.formationInput.cycleRallyTier()
                screen.onHudDirty()
            },
        ).also(stage::addActor)

        screen.hudActionPanel = HudActionPanel(
            skin = skin,
            stage = stage,
            touchControlsProvider = { screen.touchControls },
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            unitIconProvider = { screen.graphics?.unitIcon(it) },
            commandIconProvider = screen.commandIconProvider,
            onCommonCommand = { cmdId ->
                val active = screen.session ?: return@HudActionPanel
                HudCommandDispatcher.dispatchCommonCommand(active, screen.mapInput, screen.hudEvents, cmdId, screen.uiAudio)
                screen.onHudDirty()
            },
            onExclusiveAction = { key, cancel ->
                val owner = screen.session ?: return@HudActionPanel
                HudCommandDispatcher.dispatchExclusiveAction(owner, screen.mapInput, screen.hudEvents, key, cancel, screen.uiAudio)
                screen.onHudDirty()
            },
            onDisabledFlash = { key ->
                screen.uiAudio.play(ClientUiSoundCue.UI_ERROR)
                when (key.state) {
                    HudActionKeyState.SHORT_FUNDS -> screen.hudEvents.pushWarning(UiStrings.get("noFunds"))
                    HudActionKeyState.DISABLED -> key.noteText?.let { screen.hudEvents.pushWarning(it) }
                    else -> {}
                }
            },
            onSelectSlot = { slotNum ->
                val owner = screen.session ?: return@HudActionPanel
                HudCommandDispatcher.dispatchSelectSlot(owner, screen.mapInput, slotNum)
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.onHudDirty()
            },
            themeProvider = screen.uiThemeProvider,
            activeGuard = {
                !isHostPaused() && !isHostLoading() && screen.session?.isOpen == true &&
                    !screen.hudMenuOpen && !screen.inMatchSettingsOpen && !screen.stepClock.isPaused &&
                    !screen.settlementOverlay.blocksBattlefieldInput
            },
            onSyncBeforeRelease = { screen.onHudDirty() },
            touchOwnership = screen.touchOwnership,
            onToggleBlueprintTier = {
                if (screen.mapInput.toggleBlueprintForceBaseTier()) {
                    screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                    screen.onHudDirty()
                }
            },
            onRebuildViewportRuins = {
                screen.mapInput.rebuildVisibleViewportRuins(forceBaseTier = screen.mapInput.blueprintForceBaseTier)
                screen.onHudDirty()
            },
        )

        screen.commandField = TextField("", skin).also {
            it.setOnlyFontChars(false)
            it.maxLength = 512
        }
        screen.hudConsole = HudSandboxConsole(
            skin = skin,
            field = screen.commandField,
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            onPickSpawnOnce = {
                screen.beginPickedCommand(
                    SandboxPick.parseSpawn(screen.commandField.text, repeat = false),
                    "Enter a unit type and player",
                    activeGenerationProvider(),
                )
            },
            onPickSpawnRepeat = {
                screen.beginPickedCommand(
                    SandboxPick.parseSpawn(screen.commandField.text, repeat = true),
                    "Enter a unit type and player",
                    activeGenerationProvider(),
                )
            },
            onPickDestroy = {
                screen.beginPickedCommand(SandboxPick.Destroy, "", activeGenerationProvider())
            },
            onPickHealth = {
                screen.beginPickedCommand(
                    SandboxPick.parseHealth(screen.commandField.text),
                    "Enter a signed health amount",
                    activeGenerationProvider(),
                )
            },
            themeProvider = screen.uiThemeProvider,
            touchControlsProvider = { screen.touchControls },
            onSubmitCommand = { screen.shortcutRouter.host.submitCommandConsoleLine() },
            onCloseConsole = { screen.closeCommandConsole(activeGenerationProvider()) },
        ).also(stage::addActor)

        screen.commandConsoleOpen = false
        screen.hudCoordinator.resetOnActorsCreated()
        screen.actorsInitialized = true
    }

    internal fun createHudCallbacks(
        isHostPaused: () -> Boolean,
        isHostLoading: () -> Boolean,
        activeGenerationProvider: () -> Long,
    ): InGameHudCallbacks = object : InGameHudCallbacks {
        override fun onToggleMenu() {
            if (isHostPaused() || isHostLoading() || screen.session?.isOpen != true || screen.settlementOverlay.blocksBattlefieldInput) return
            screen.hudMenuOpen = !screen.hudMenuOpen
            if (screen.hudMenuOpen) {
                screen.closeCommandConsole(activeGenerationProvider())
                screen.cancelInput()
            }
            screen.uiAudio.play(if (screen.hudMenuOpen) ClientUiSoundCue.UI_MODAL_OPEN else ClientUiSoundCue.UI_MODAL_CLOSE)
            screen.onHudDirty()
        }

        override fun onTogglePause() {
            if (isHostPaused() || isHostLoading() || screen.session?.isOpen != true || screen.settlementOverlay.blocksBattlefieldInput) return
            screen.togglePauseInternal(activeGenerationProvider())
        }

        override fun onSelectRate(rate: OfflineRate) {
            if (isHostPaused() || isHostLoading() || screen.session?.isOpen != true) return
            screen.selectRate(rate, activeGenerationProvider())
        }

        override fun onMenuResume() {
            screen.hudMenuOpen = false
            screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
            screen.onHudDirty()
        }

        override fun onMenuRestart() {
            screen.hudMenuOpen = false
            screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
            screen.onRequestRestartMatch()
        }

        override fun onMenuSurrender() {
            screen.hudMenuOpen = false
            if (screen.session?.canSurrender == true) {
                screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
                screen.settlementOverlay.openSurrenderConfirm()
            }
            screen.onHudDirty()
        }

        override fun onMenuBackToStart() {
            screen.hudMenuOpen = false
            screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_CLOSE)
            screen.onRequestLeaveMatch()
        }

        override fun hasSaveMenu() = screen.saveControls?.allowed == true
        override fun onSaveMenu(writing: Boolean) {
            screen.saveControls?.show(writing)
        }

        override fun onMenuSettings() {
            screen.hudMenuOpen = false
            screen.uiAudio.play(ClientUiSoundCue.UI_MODAL_OPEN)
            screen.onOpenInMatchSettings()
        }

        override fun onToggleDebug() {
            if (screen.effectiveDeveloperMode && screen.touchControls && screen.session?.isOpen == true &&
                !isHostLoading() && !isHostPaused() && !screen.hudMenuOpen && !screen.stepClock.isPaused
            ) {
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.toggleDebugLayer(activeGenerationProvider())
            }
        }

        override fun onToggleConsole() {
            val gen = activeGenerationProvider()
            if (!screen.effectiveDeveloperMode || !screen.touchControls || screen.session?.isOpen != true || screen.session?.canDeploy != true) return
            if (screen.commandConsoleOpen) {
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.closeCommandConsole(gen)
            } else if (HudSandboxConsole.canOpenConsole(
                    development = screen.effectiveDeveloperMode,
                    commandConsoleOpen = screen.commandConsoleOpen,
                    appPaused = isHostPaused(),
                    loading = isHostLoading(),
                    hudMenuOpen = screen.hudMenuOpen || screen.inMatchSettingsOpen,
                    touchControls = screen.touchControls,
                    canDeploy = screen.session?.canDeploy == true,
                    textFieldFocused = screen.stage.keyboardFocus is TextField,
                )
            ) {
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.openCommandConsole(gen, swallowKeyTyped = false)
            }
        }

        override fun onSelectPrimaryType(typeId: String) {
            val active = screen.session ?: return
            if (active.selectPrimaryByType(typeId)) {
                screen.mapInput.cancel()
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.onHudDirty()
            }
        }

        override fun onRetainSelectedType(typeId: String) {
            val active = screen.session ?: return
            if (active.retainSelectedType(typeId)) {
                screen.mapInput.cancel()
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.onHudDirty()
            }
        }

        override fun onRemoveSelectedType(typeId: String) {
            val active = screen.session ?: return
            if (active.removeSelectedType(typeId)) {
                screen.mapInput.cancel()
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.onHudDirty()
            }
        }

        override fun onSelectIdleBuilder() {
            val active = screen.session ?: return
            val pos = active.selectNextIdleBuilder() ?: return
            screen.mapInput.cancel()
            screen.graphics?.projection?.let { map ->
                screen.takeOverCamera("idle-builder")
                map.centerBattlefieldOn(pos)
            }
            screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
            screen.onHudDirty()
        }

        override fun onToggleGlobalBuildPanel() {
            if (screen.mapInput.toggleGlobalBuildPanel()) {
                screen.onHudDirty()
            }
        }

        override fun onClearSelection() {
            val active = screen.session ?: return
            active.clearSelection()
            screen.mapInput.cancel()
            screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
            screen.onHudDirty()
        }

        override fun onSelectAllCombatUnits() {
            val active = screen.session ?: return
            if (active.selectAllCombatUnits() > 0) {
                screen.mapInput.cancel()
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.onHudDirty()
            }
        }

        override fun onFocusBase() {
            val active = screen.session ?: return
            val pos = active.findHomeFocusPosition() ?: return
            screen.graphics?.projection?.let { map ->
                screen.takeOverCamera("home-focus")
                map.centerBattlefieldOn(pos)
            }
            screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
            screen.onHudDirty()
        }

        override fun onSelectSpectatorPerspective(playerId: String?) {
            val current = screen.session ?: return
            if (current.setSpectatorPerspective(playerId)) {
                screen.uiAudio.play(ClientUiSoundCue.UI_TAB_SWITCH)
                screen.onHudDirty()
            }
        }

        override fun onCancelQueueSlot(kind: HudQueueKind, slot: HudQueueSlot, slotIndex: Int) {
            val active = screen.session ?: return
            if (active.isAllAiSpectator) return
            val typeId = slot.typeId ?: return
            when (kind) {
                HudQueueKind.PRODUCTION -> {
                    active.cancelProduction(typeId, singleFactoryOnly = true)
                    screen.uiAudio.play(ClientUiSoundCue.UI_QUEUE_REMOVE)
                    screen.onHudDirty()
                }
                HudQueueKind.UPGRADE -> {
                    val key = slot.upgradeActionKey
                    if (key != null) {
                        active.cancelUpgrade(key, singleUnitOnly = true)
                        screen.uiAudio.play(ClientUiSoundCue.UI_QUEUE_REMOVE)
                        screen.onHudDirty()
                    }
                }
                HudQueueKind.BUILD -> {
                    screen.hudEvents.pushWarning(UiStrings.get("unsupported.cancelBuildQueue"))
                    screen.uiAudio.play(ClientUiSoundCue.UI_ERROR)
                    screen.hudOverlay.syncEventStream(screen.hudEvents)
                }
            }
        }
    }

    private fun createCameraJoystickActor(
        stage: Stage,
        isHostPaused: () -> Boolean,
        activeGenerationProvider: () -> Long,
    ): Actor = Actor().also { area ->
        area.setBounds(34f, 78f, 112f, 112f)
        area.addListener(object : InputListener() {
            private fun horizontal(x: Float) = 2.0 * x / area.width - 1.0
            private fun vertical(y: Float) = 2.0 * y / area.height - 1.0

            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (!screen.cameraJoystickActive(isHostPaused()) || button != Input.Buttons.LEFT) return false
                if (screen.cameraJoystick.pointer != null) return false
                if (!screen.touchOwnership.claim(pointer, TouchPointerOwner.JOYSTICK)) return false
                if (screen.cameraJoystick.press(pointer, horizontal(x), vertical(y))) {
                    screen.takeCameraFromJoystick()
                    screen.recordCameraJoystick("pressed", pointer, activeGenerationProvider())
                    return true
                }
                screen.touchOwnership.release(pointer)
                return false
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (screen.cameraJoystick.drag(pointer, horizontal(x), vertical(y))) {
                    screen.takeCameraFromJoystick()
                    screen.recordCameraJoystick("dragged", pointer, activeGenerationProvider())
                }
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (event.isTouchFocusCancel) screen.clearCameraJoystick("focus-cancel", activeGenerationProvider())
                else if (screen.cameraJoystick.release(pointer)) {
                    screen.touchOwnership.release(pointer)
                    screen.recordCameraJoystick("released", pointer, activeGenerationProvider())
                }
            }
        })
        stage.addActor(area)
    }

    private fun createMinimapActor(stage: Stage, isHostPaused: () -> Boolean): Actor = object : Actor() {
        override fun act(delta: Float) {
            super.act(delta)
            val dt = delta.takeIf { it.isFinite() && it > 0f } ?: 0f
            if (screen.minimapPulseElapsed >= 0f) {
                screen.minimapPulseElapsed += dt
                if (screen.minimapPulseElapsed >= InGameMatchScreen.MINIMAP_PULSE_DURATION_SEC) {
                    screen.minimapPulseElapsed = -1f
                    screen.minimapPulseWorld = null
                }
            }
            if (screen.touchControls &&
                screen.minimapCapturedPointer != -1 &&
                !screen.minimapTouchDragging &&
                !screen.minimapTouchLongPressFired
            ) {
                val world = screen.minimapTouchPressWorld
                if (world != null &&
                    !isHostPaused() && !screen.hudMenuOpen && !screen.inMatchSettingsOpen &&
                    !screen.stepClock.isPaused && stage.keyboardFocus !is TextField &&
                    !screen.settlementOverlay.blocksBattlefieldInput &&
                    !screen.mapInput.hasMinimapTargetAction &&
                    screen.mapInput.canDispatchMinimapLongPressOrder()
                ) {
                    screen.minimapTouchHoldElapsed += dt
                    if (screen.minimapTouchHoldElapsed >= InGameMatchScreen.MINIMAP_LONG_PRESS_SEC) {
                        screen.minimapTouchLongPressFired = true
                        if (screen.mapInput.dispatchMinimapLongPressOrder(world)) {
                            screen.triggerMinimapPulse(world)
                        }
                        screen.onHudDirty()
                    }
                } else {
                    screen.minimapTouchHoldElapsed = 0f
                }
            }
        }
    }.apply {
        val area = if (screen.touchControls) MapArea(752.0, 456.0, 176.0, 112.0) else SandboxGraphics.DESKTOP_MINIMAP_AREA
        setBounds(area.left.toFloat(), area.bottom.toFloat(), area.width.toFloat(), area.height.toFloat())
        addListener(object : InputListener() {
            private fun worldAt(x: Float, y: Float, dragging: Boolean): Position? {
                val g = screen.graphics ?: return null
                val areaRect = g.minimap.area
                return g.minimap.locate(areaRect.left + x, areaRect.bottom + y, dragging)
            }

            private fun locate(x: Float, y: Float, dragging: Boolean) {
                if (isHostPaused() || screen.hudMenuOpen || screen.inMatchSettingsOpen ||
                    stage.keyboardFocus is TextField || screen.settlementOverlay.blocksBattlefieldInput
                ) return
                val g = screen.graphics ?: return
                val target = worldAt(x, y, dragging) ?: return
                screen.takeOverCamera("minimap")
                g.projection.centerOn(target)
                screen.evidence.record("camera") {
                    mapOf("reason" to "minimap", "center" to g.projection.camera.center.fields(), "zoom" to g.projection.camera.zoom)
                }
            }

            override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                if (screen.session == null || isHostPaused()) return false
                if (button == Input.Buttons.LEFT) {
                    if (screen.minimapCapturedPointer != -1) return false
                    if (screen.touchControls) {
                        if (!screen.touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) return false
                        screen.minimapCapturedPointer = pointer
                        screen.minimapTouchPressX = x
                        screen.minimapTouchPressY = y
                        screen.minimapTouchHoldElapsed = 0f
                        screen.minimapTouchDragging = false
                        screen.minimapTouchLongPressFired = false
                        screen.minimapTouchPressWorld = worldAt(x, y, false)
                        return true
                    }
                    screen.minimapCapturedPointer = pointer
                    locate(x, y, false)
                    return true
                } else if (button == Input.Buttons.RIGHT && !screen.touchControls) {
                    val g = screen.graphics ?: return true
                    val areaRect = g.minimap.area
                    val target = g.minimap.locate(areaRect.left + x, areaRect.bottom + y, false)
                    if (target != null && !screen.hudMenuOpen && !screen.inMatchSettingsOpen &&
                        !screen.stepClock.isPaused && !screen.settlementOverlay.blocksBattlefieldInput
                    ) {
                        screen.mapInput.dispatchMinimapRightClick(target)
                        screen.onHudDirty()
                    }
                    return true
                }
                return false
            }

            override fun touchDragged(event: InputEvent, x: Float, y: Float, pointer: Int) {
                if (screen.minimapCapturedPointer != pointer) return
                if (!screen.touchControls) {
                    locate(x, y, true)
                    return
                }
                if (screen.minimapTouchLongPressFired) return
                if (!screen.minimapTouchDragging) {
                    val dx = x - screen.minimapTouchPressX
                    val dy = y - screen.minimapTouchPressY
                    if (dx * dx + dy * dy > InGameMatchScreen.MINIMAP_DRAG_CANCEL_SQ) {
                        screen.minimapTouchDragging = true
                        screen.minimapTouchHoldElapsed = 0f
                        locate(x, y, true)
                    }
                } else {
                    locate(x, y, true)
                }
            }

            override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                if (screen.minimapCapturedPointer == pointer) {
                    val shouldHandleTouchTap = screen.touchControls &&
                        !event.isTouchFocusCancel &&
                        !screen.minimapTouchDragging &&
                        !screen.minimapTouchLongPressFired &&
                        x in 0f..width &&
                        y in 0f..height
                    screen.resetMinimapTouchState()
                    if (screen.touchControls) screen.touchOwnership.release(pointer)
                    if (shouldHandleTouchTap) {
                        val world = worldAt(x, y, false)
                        if (world != null &&
                            !isHostPaused() && !screen.hudMenuOpen && !screen.inMatchSettingsOpen &&
                            !screen.stepClock.isPaused && stage.keyboardFocus !is TextField &&
                            !screen.settlementOverlay.blocksBattlefieldInput &&
                            screen.mapInput.hasMinimapTargetAction
                        ) {
                            if (screen.mapInput.dispatchMinimapTargetTap(world)) {
                                screen.triggerMinimapPulse(world)
                                screen.onHudDirty()
                            }
                        } else {
                            locate(x, y, false)
                        }
                    }
                }
                if ((x < 0f || x > width || y < 0f || y > height) && stage.scrollFocus === this@apply) {
                    stage.scrollFocus = null
                }
            }

            override fun scrolled(event: InputEvent, x: Float, y: Float, amountX: Float, amountY: Float): Boolean {
                if (!isHostPaused() && !screen.hudMenuOpen && !screen.inMatchSettingsOpen &&
                    stage.keyboardFocus !is TextField && !screen.settlementOverlay.blocksBattlefieldInput
                ) {
                    screen.mapInput.scrollMainBattlefieldCenter(amountY)
                }
                return true
            }
        })
    }.also(stage::addActor)

    private fun createMinimapColorToggleActor(
        skin: Skin,
        stage: Stage,
        isHostPaused: () -> Boolean,
    ): Actor = object : Actor() {
        private var hovered = false
        private var pressed = false
        private var capturedPointer = -1

        init {
            screen.cancelMinimapColorTogglePress = {
                val ptr = capturedPointer
                pressed = false
                capturedPointer = -1
                if (ptr != -1 && screen.touchControls) {
                    screen.touchOwnership.release(ptr)
                }
            }
            addListener(object : InputListener() {
                override fun enter(event: InputEvent, x: Float, y: Float, pointer: Int, fromActor: Actor?) {
                    if (pointer == -1) hovered = true
                }

                override fun exit(event: InputEvent, x: Float, y: Float, pointer: Int, toActor: Actor?) {
                    if (pointer == -1) hovered = false
                }

                override fun touchDown(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int): Boolean {
                    if (button != Input.Buttons.LEFT || screen.session == null || isHostPaused() ||
                        screen.hudMenuOpen || screen.inMatchSettingsOpen || screen.settlementOverlay.blocksBattlefieldInput
                    ) return false
                    if (capturedPointer != -1) return false
                    if (screen.touchControls && !screen.touchOwnership.claim(pointer, TouchPointerOwner.HUD_CONTROL)) {
                        return false
                    }
                    capturedPointer = pointer
                    pressed = true
                    event.stop()
                    return true
                }

                override fun touchUp(event: InputEvent, x: Float, y: Float, pointer: Int, button: Int) {
                    if (capturedPointer != pointer) return
                    val wasPressed = pressed
                    pressed = false
                    capturedPointer = -1
                    if (screen.touchControls) screen.touchOwnership.release(pointer)
                    event.stop()
                    if (wasPressed && !event.isTouchFocusCancel && x in 0f..width && y in 0f..height) {
                        screen.toggleMinimapColorMode()
                    }
                }
            })
        }

        override fun draw(batch: Batch, parentAlpha: Float) {
            if (!isVisible || width <= 0f || height <= 0f) return
            val saved = batch.packedColor
            val theme = screen.uiThemeProvider.currentTheme()
            val white = skin.getRegion("white")
            val isFriendFoe = screen.userSettingsProvider().minimapColorMode == MinimapColorMode.FRIEND_FOE
            val bg = if (pressed || hovered) theme.colors.cellHover else theme.colors.solid
            val border = if (isFriendFoe) theme.colors.rust else theme.colors.line
            batch.setColor(bg.r, bg.g, bg.b, 0.88f * parentAlpha)
            batch.draw(white, x, y, width, height)
            batch.setColor(border.r, border.g, border.b, 0.96f * parentAlpha)
            batch.draw(white, x, y, width, 1f)
            batch.draw(white, x, y + height - 1f, width, 1f)
            batch.draw(white, x, y, 1f, height)
            batch.draw(white, x + width - 1f, y, 1f, height)

            val pad = (width * 0.20f).coerceAtLeast(3f)
            val innerW = (width - pad * 2f).coerceAtLeast(4f)
            val innerH = (height - pad * 2f).coerceAtLeast(4f)
            if (isFriendFoe) {
                // 3 horizontal tactical bars: self green, ally blue, enemy red
                val barH = ((innerH - 2f) / 3f).coerceAtLeast(2f)
                val gap = ((innerH - barH * 3f) * 0.5f).coerceAtLeast(1f)
                batch.setColor(0.18f, 0.92f, 0.38f, parentAlpha)
                batch.draw(white, x + pad, y + pad + (barH + gap) * 2f, innerW, barH)
                batch.setColor(0.23f, 0.61f, 1.00f, parentAlpha)
                batch.draw(white, x + pad, y + pad + barH + gap, innerW, barH)
                batch.setColor(0.95f, 0.24f, 0.24f, parentAlpha)
                batch.draw(white, x + pad, y + pad, innerW, barH)
            } else {
                // 2x2 multi-faction color grid
                val cellW = ((innerW - 2f) * 0.5f).coerceAtLeast(2f)
                val cellH = ((innerH - 2f) * 0.5f).coerceAtLeast(2f)
                batch.setColor(0.95f, 0.75f, 0.25f, parentAlpha)
                batch.draw(white, x + pad, y + pad + cellH + 2f, cellW, cellH)
                batch.setColor(0.28f, 0.72f, 0.98f, parentAlpha)
                batch.draw(white, x + pad + cellW + 2f, y + pad + cellH + 2f, cellW, cellH)
                batch.setColor(0.84f, 0.42f, 0.92f, parentAlpha)
                batch.draw(white, x + pad, y + pad, cellW, cellH)
                batch.setColor(0.32f, 0.88f, 0.62f, parentAlpha)
                batch.draw(white, x + pad + cellW + 2f, y + pad, cellW, cellH)
            }
            batch.packedColor = saved
        }
    }.also(stage::addActor)

    private fun createGroupBarActor(skin: Skin, stage: Stage, isHostPaused: () -> Boolean): HudControlGroupBar =
        HudControlGroupBar(
            skin = skin,
            touchControlsProvider = { screen.touchControls },
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            onPcGroupClick = { index ->
                screen.mapInput.group(index)
                screen.onHudDirty()
            },
            onTouchGroupAction = { index, outcome ->
                val owner = screen.session ?: return@HudControlGroupBar
                val prevSelection = owner.selectedIds.toSet()
                screen.hudActionPanel.clearTouchPreview()
                when (outcome) {
                    TouchGroupReleaseOutcome.RECALL -> {
                        val additive = screen.mapInput.shift()
                        if (additive && screen.mapInput.touchGestures.queueActive) screen.mapInput.touchGestures.markQueueConsumed()
                        owner.recallGroup(index, additive = additive)?.let { center ->
                            screen.graphics?.projection?.let { map ->
                                screen.takeOverCamera("group")
                                map.centerBattlefieldOn(center)
                            }
                        }
                    }
                    TouchGroupReleaseOutcome.SAVE_EMPTY, TouchGroupReleaseOutcome.REPLACE -> owner.saveGroup(index)
                    TouchGroupReleaseOutcome.APPEND_AND_RECALL -> {
                        owner.appendGroup(index)
                        owner.recallGroup(index, additive = false)?.let { center ->
                            screen.graphics?.projection?.let { map ->
                                screen.takeOverCamera("group")
                                map.centerBattlefieldOn(center)
                            }
                        }
                    }
                    TouchGroupReleaseOutcome.NONE -> Unit
                }
                if (owner.selectedIds != prevSelection) screen.mapInput.cancel()
                screen.onHudDirty()
            },
            hasSelection = { screen.session?.selectedIds?.isNotEmpty() == true },
            allowTouchHold = {
                !isHostPaused() && !screen.hudMenuOpen && !screen.inMatchSettingsOpen && !screen.stepClock.isPaused &&
                    !screen.settlementOverlay.blocksBattlefieldInput && !screen.mapInput.hasActiveTargetState
            },
            themeProvider = screen.uiThemeProvider,
            touchOwnership = screen.touchOwnership,
        ).also(stage::addActor)

    private fun createMessageFeedActor(skin: Skin, stage: Stage): MatchMessageFeedOverlay =
        MatchMessageFeedOverlay(
            skin = skin,
            state = screen.messageStreamState,
            fontsProvider = screen.fontsProvider,
            fallbackFontProvider = screen.fallbackFontProvider,
            tileSizeProvider = { screen.session?.mapTileSizeForView ?: (20 to 20) },
            onJumpToWorld = { worldPos ->
                screen.graphics?.projection?.let { map ->
                    screen.takeOverCamera("message-feed-jump")
                    map.centerBattlefieldOn(worldPos)
                    screen.evidence.record("camera") {
                        mapOf("reason" to "message-feed-jump", "center" to map.camera.center.fields(), "zoom" to map.camera.zoom)
                    }
                }
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.onHudDirty()
            },
            themeProvider = screen.uiThemeProvider,
            touchControlsProvider = { screen.touchControls },
            touchOwnership = screen.touchOwnership,
            onHistoryToggled = {
                screen.uiAudio.play(ClientUiSoundCue.UI_CLICK)
                screen.onHudDirty()
            },
        ).also(stage::addActor)
}

package com.rustedwarfare.reforge.client.input

import com.badlogic.gdx.Input
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.utils.Array as GdxArray
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.replay.*
import com.rustedwarfare.reforge.client.save.SavePanel
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class EngP041009KeybindingDispatchAndCinemaGatingTest {

    private fun stubStageAndFont(): Triple<Skin, BitmapFont, Stage> = withHeadlessGdx {
        val skin = object : Skin() {
            override fun newDrawable(name: String?, tint: Color?): com.badlogic.gdx.scenes.scene2d.utils.Drawable =
                com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable()
        }.apply {
            add("white", TextureRegion(), TextureRegion::class.java)
            add("white", com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable(), com.badlogic.gdx.scenes.scene2d.utils.Drawable::class.java)
        }
        val font = BitmapFont(BitmapFont.BitmapFontData(), GdxArray.with(TextureRegion()), true).apply {
            data.missingGlyph = BitmapFont.Glyph().apply {
                id = '?'.code
                width = 8
                height = 12
                xadvance = 8
                page = 0
            }
            for (code in 32..126) {
                data.setGlyph(
                    code,
                    BitmapFont.Glyph().apply {
                        id = code
                        width = 8
                        height = 12
                        xadvance = 8
                        page = 0
                    },
                )
            }
        }
        val noJniCamera = object : OrthographicCamera() {
            override fun update() = Unit
            override fun update(updateFrustum: Boolean) = Unit
        }
        val viewport = object : ScreenViewport(noJniCamera) {
            override fun apply(centerCamera: Boolean) = Unit
            override fun update(screenWidth: Int, screenHeight: Int, centerCamera: Boolean) {
                setScreenBounds(0, 0, screenWidth, screenHeight)
                setWorldSize(screenWidth.toFloat(), screenHeight.toFloat())
            }
        }.apply {
            setScreenBounds(0, 0, 1280, 720)
            setWorldSize(1280f, 720f)
        }
        val stage = Stage(viewport, HeadlessNoOpBatch())
        Triple(skin, font, stage)
    }

    private fun buildPlayableScenario(): Scenario {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val total = 32 * 32
        val map = MapDefinition(
            widthTiles = 32,
            heightTiles = 32,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(32, 32, BooleanArray(total)),
            waterBlockingOverride = BlockingGrid(32, 32, BooleanArray(total) { true }),
            hoverBlockingOverride = BlockingGrid(32, 32, BooleanArray(total)),
            overCliffBlockingOverride = BlockingGrid(32, 32, BooleanArray(total)),
            overCliffWaterBlockingOverride = BlockingGrid(32, 32, BooleanArray(total)),
            mapProperties = mapOf("disableAi" to "true"),
        )
        val players = listOf(Player("p1", PlayerControl.LOCAL, "1"), Player("p2", PlayerControl.AI, "2"))
        return Scenario(
            scenarioId = "eng-p041-009-input-cinema",
            map = map,
            unitDefinitions = pack.units,
            players = players,
            units = emptyList(),
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            combatContract = CombatContract(41009, -1, emptyMap(), 50L),
            economyContract = EconomyContract(players.associate { it.playerId to 50_000L }),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(pack.units).associateWith {
                    pack.units.getValue(it).construction?.price ?: pack.units.getValue(it).build?.price ?: 500L
                },
            ),
        )
    }

    private inner class MultiplexerHarness(
        val session: SandboxSession,
        var bindings: KeyBindings = KeyBindings.DEFAULT,
        var development: Boolean = true,
    ) {
        val heldPhysicalKeys = LinkedHashSet<Int>()
        val projection = MapProjection(
            worldWidth = 2000.0,
            worldHeight = 2000.0,
            mapArea = MapArea(0.0, 0.0, 1280.0, 720.0),
            fillViewport = true,
            overscrollFence = true,
        )
        val stepClock = OfflineStepClock()
        val messageStreamState = MatchMessageStreamState()
        val uiAudio = ClientUiAudioRouter(PlaybackSoundFactory {
            object : PlaybackSound {
                override fun play(volume: Float, pitch: Float): Long = 1L
                override fun stop() = Unit
                override fun close() = Unit
            }
        }, { 0f })
        val triple = stubStageAndFont()
        val skin = triple.first
        val font = triple.second
        val stage = triple.third
        val hudActionPanel = withHeadlessGdx {
            HudActionPanel(
                skin = skin,
                stage = stage,
                touchControlsProvider = { false },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                unitIconProvider = { null },
                commandIconProvider = { null },
                onCommonCommand = {},
                onExclusiveAction = { _, _ -> },
                onDisabledFlash = {},
                onSelectSlot = {},
            )
        }
        val messageFeedOverlay = withHeadlessGdx {
            MatchMessageFeedOverlay(
                skin = skin,
                state = messageStreamState,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                tileSizeProvider = { 20 to 20 },
                onJumpToWorld = { pos -> projection.centerBattlefieldOn(pos) },
            )
        }
        val settlementOverlay = withHeadlessGdx {
            MatchSettlementOverlay(
                skin = skin,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onSpectateChosen = {},
                onRestartMatch = {},
                onReturnToLobby = {},
                onConfirmSurrender = {},
            )
        }
        val minimapActor = Actor()
        val commandField = withHeadlessGdx { TextField("", TextField.TextFieldStyle(font, Color.WHITE, null, null, null)) }

        var menuOpenState = false
        var settingsOpenState = false
        var consoleOpenState = false
        var debugState = HudDebugLayerState()
        var cinemaState = false

        var debugToggleCount = 0
        val debugSubLayers = ArrayList<String>()
        var cinemaToggleCount = 0
        var directorKeyframeRecordCount = 0
        var replayPerspectiveDelta = 0
        var alertJumpCount = 0

        val mapInput = SandboxInput(
            session = { session },
            projection = { projection },
            uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
            active = { !menuOpenState && !settingsOpenState && !stepClock.isPaused },
            editing = { consoleOpenState || stage.keyboardFocus is TextField },
            pressed = { it in heldPhysicalKeys },
            touchSettingsProvider = { UserSettings(keyBindings = bindings) },
            onTogglePause = {
                stepClock.setPaused(!stepClock.isPaused)
                true
            },
            onOpenMessageHistory = {
                if (!messageStreamState.historyOpen) {
                    messageStreamState.openHistory()
                    true
                } else {
                    false
                }
            },
        )

        val host = object : InGameShortcutHost {
            override val touchControls: Boolean get() = false
            override val development: Boolean get() = this@MultiplexerHarness.development
            override val actorsInitialized: Boolean get() = true
            override val stage: Stage get() = this@MultiplexerHarness.stage
            override val session: SandboxSession get() = this@MultiplexerHarness.session
            override val graphics: SandboxGraphics? get() = null
            override val stepClock: OfflineStepClock get() = this@MultiplexerHarness.stepClock
            override val hudMenuOpen: Boolean get() = menuOpenState
            override val inMatchSettingsOpen: Boolean get() = settingsOpenState
            override val commandConsoleOpen: Boolean get() = consoleOpenState
            override val debugLayerState: HudDebugLayerState get() = debugState
            override val messageStreamState: MatchMessageStreamState get() = this@MultiplexerHarness.messageStreamState
            override val uiAudio: ClientUiAudioRouter get() = this@MultiplexerHarness.uiAudio
            override val hudActionPanel: HudActionPanel get() = this@MultiplexerHarness.hudActionPanel
            override val messageFeedOverlay: MatchMessageFeedOverlay get() = this@MultiplexerHarness.messageFeedOverlay
            override val settlementOverlay: MatchSettlementOverlay get() = this@MultiplexerHarness.settlementOverlay
            override val minimapActor: Actor get() = this@MultiplexerHarness.minimapActor
            override val mapInput: SandboxInput get() = this@MultiplexerHarness.mapInput
            override val commandField: TextField get() = this@MultiplexerHarness.commandField
            override val keyBindings: KeyBindings get() = this@MultiplexerHarness.bindings
            override val cinemaModeEnabled: Boolean get() = cinemaState

            override fun cameraJoystickActive(paused: Boolean): Boolean = false
            override fun clearCameraJoystick(event: String, generation: Long, systemPointer: Int?) = Unit
            override fun toggleDebugLayer(generation: Long) {
                debugToggleCount++
                debugState = debugState.copy(enabled = !debugState.enabled)
            }
            override fun toggleDebugSubLayer(layer: String, generation: Long) {
                debugSubLayers += layer
            }
            override fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean) {
                consoleOpenState = true
                if (swallowKeyTyped) routerRef?.swallowNextSlashTyped = true
            }
            override fun closeCommandConsole(generation: Long) {
                consoleOpenState = false
            }
            override fun submitCommandConsoleLine() = Unit
            override fun togglePauseInternal(generation: Long) {
                stepClock.setPaused(!stepClock.isPaused)
            }
            override fun setHudMenuOpen(open: Boolean) {
                menuOpenState = open
            }
            override fun resumeFromPause(generation: Long) {
                stepClock.setPaused(false)
            }
            override fun cancelInput(generation: Long) {
                mapInput.cancel()
            }
            override fun closeOutGameDropdowns(): Boolean = false
            override fun hasActiveShellModal(): Boolean = false
            override fun closeShellModal() = Unit
            override fun closeInMatchSettings() {
                settingsOpenState = false
            }
            override fun jumpToRecentAlert(): Boolean {
                val target = messageStreamState.nextAlertJumpPosition() ?: return false
                projection.centerBattlefieldOn(target)
                alertJumpCount++
                return true
            }
            override fun toggleCinemaMode() {
                cinemaState = !cinemaState
                cinemaToggleCount++
            }
            override fun recordDirectorKeyframe() {
                directorKeyframeRecordCount++
            }
            override fun cycleReplayPerspective(reverse: Boolean) {
                replayPerspectiveDelta += if (reverse) -1 else 1
            }
            override fun notifyHudDirty() = Unit
        }

        private var routerRef: InGameShortcutRouter? = null

        val router = InGameShortcutRouter(
            host = host,
            altPressedProvider = { Input.Keys.ALT_LEFT in heldPhysicalKeys || Input.Keys.ALT_RIGHT in heldPhysicalKeys },
            ctrlPressedProvider = { Input.Keys.CONTROL_LEFT in heldPhysicalKeys || Input.Keys.CONTROL_RIGHT in heldPhysicalKeys },
            shiftPressedProvider = { Input.Keys.SHIFT_LEFT in heldPhysicalKeys || Input.Keys.SHIFT_RIGHT in heldPhysicalKeys },
        ).also { routerRef = it }

        val preStage = router.createPreStageInputProcessor(
            viewport = stage.viewport as ScreenViewport,
            battlefieldWidthProvider = { 1280f },
            battlefieldHeightProvider = { 720f },
            isHostPaused = { false },
            isHostLoading = { false },
            activeGenerationProvider = { 1L },
            onOutGameEscapeOrBack = { false },
            onOutGameKeyDown = { false },
        )

        val multiplexer = InputMultiplexer(preStage, stage, mapInput)

        fun <T> withHeadlessInput(block: () -> T): T = withHeadlessGdx {
            val prevInput = com.badlogic.gdx.Gdx.input
            com.badlogic.gdx.Gdx.input = java.lang.reflect.Proxy.newProxyInstance(
                Input::class.java.classLoader,
                arrayOf(Input::class.java),
            ) { _, method, args ->
                if (method.name == "isKeyPressed" && args != null && args.isNotEmpty()) {
                    (args[0] as Int) in heldPhysicalKeys
                } else {
                    when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        Long::class.javaPrimitiveType -> 0L
                        Float::class.javaPrimitiveType -> 0f
                        Double::class.javaPrimitiveType -> 0.0
                        else -> null
                    }
                }
            } as Input
            try {
                block()
            } finally {
                com.badlogic.gdx.Gdx.input = prevInput
            }
        }

        fun pressKey(keycode: Int): Boolean = withHeadlessGdx {
            heldPhysicalKeys.add(keycode)
            multiplexer.keyDown(keycode)
        }

        fun repeatKeyDownWhileHeld(keycode: Int): Boolean = withHeadlessGdx {
            multiplexer.keyDown(keycode)
        }

        fun releaseKey(keycode: Int): Boolean = withHeadlessGdx {
            heldPhysicalKeys.remove(keycode)
            multiplexer.keyUp(keycode)
        }

        fun tapKey(keycode: Int) {
            pressKey(keycode)
            releaseKey(keycode)
        }

        fun pollCameraPan(dtSec: Float = 1f / 60f): Pair<Double, Double> =
            InGameHotkeyRegistry.computeCameraPanDeltaUi(
                deltaSeconds = dtSec,
                panSensitivity = 1f,
                isKeyPressed = { it in heldPhysicalKeys },
                windowEdgeScrollEnabled = false,
                pointerScreenX = 640,
                pointerScreenY = 360,
                windowWidth = 1280,
                windowHeight = 720,
                allowEdgeScroll = false,
                keyBindings = bindings,
                suppressReplayBoundKeys = session.isReplaySession,
                isPanKeySuppressed = router::isPanKeySuppressed,
                lockedPanChordForKey = router::lockedPanChordForKey,
            )

        fun close() {
            uiAudio.close()
            skin.dispose()
            font.dispose()
        }
    }

    @Test
    fun `real InputMultiplexer prevents F3 replay preemption, ENTER history hijack, 1_0 group double-fire, and Shift+Arrow pan leak`() {
        val loaded = buildPlayableScenario()
        val combatType = loaded.unitDefinitions.entries.first { (_, d) ->
            d.movement.type == MovementType.LAND && d.combat != null
        }.key

        // 1) Replay session: REPLAY bindings take strict priority over development F3 (TOGGLE_DEBUG)
        val pack = ContentLoader.loadBuiltInCorePack().let { (it as ContentResult.Success).value }
        val repId = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "a".repeat(64), "pack")
        val tape = OfflineSandboxHost(loaded).use { host ->
            val rec = ReplayRecorder(host, repId, interval = 14_400)
            repeat(5) { s ->
                host.advance(Step(s.toLong(), 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        SandboxSession(loaded, playback = ReplayDriver(tape, loaded.map, loaded.unitDefinitions)).use { replaySession ->
            val h = MultiplexerHarness(replaySession, development = true)
            try {
                // 1a) Bind REPLAY_DIRECTOR_ADD_KEYFRAME to F3 -> tapping F3 in replay records keyframe, NEVER toggles debug!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.REPLAY_DIRECTOR_ADD_KEYFRAME,
                    KeyChord(Input.Keys.F3),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.tapKey(Input.Keys.F3)
                assertEquals(1, h.directorKeyframeRecordCount, "F3 bound in REPLAY scope must trigger REPLAY action, not F3 debug")
                assertEquals(0, h.debugToggleCount, "Development F3 must not preempt active REPLAY binding")

                // 1b) Rebind IN_MATCH TOGGLE_DEBUG to K while REPLAY_DIRECTOR_ADD_KEYFRAME is on default K -> tapping K in replay records keyframe!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.TOGGLE_DEBUG,
                    KeyChord(Input.Keys.K),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.tapKey(Input.Keys.K)
                assertEquals(2, h.directorKeyframeRecordCount, "IN_MATCH debug rebound to K must never swallow REPLAY K")
                assertEquals(0, h.debugToggleCount)

                // 1c) When F3 is unbound in REPLAY and TOGGLE_DEBUG is F3, tapping F3 still toggles debug overlay normally
                h.bindings = KeyBindings.DEFAULT
                h.tapKey(Input.Keys.F3)
                assertEquals(1, h.debugToggleCount)

                // 1d) Replay modifier-release repeat guard: pressing Shift+Tab (reverse perspective) then releasing
                // Shift while Tab is still held must swallow OS auto-repeat keyDown(TAB) without bouncing forward!
                assertEquals(0, h.replayPerspectiveDelta)
                h.pressKey(Input.Keys.SHIFT_LEFT)
                h.pressKey(Input.Keys.TAB)
                assertEquals(-1, h.replayPerspectiveDelta, "Shift+Tab in replay must cycle spectator perspective backward")
                h.releaseKey(Input.Keys.SHIFT_LEFT)
                h.repeatKeyDownWhileHeld(Input.Keys.TAB)
                assertEquals(
                    -1,
                    h.replayPerspectiveDelta,
                    "Releasing Shift while holding Tab in replay must not misfire unmodified forward Tab on auto-repeat",
                )
                h.releaseKey(Input.Keys.TAB)
                h.tapKey(Input.Keys.TAB)
                assertEquals(0, h.replayPerspectiveDelta, "Fresh unmodified Tab after keyUp must cycle forward normally")
            } finally {
                h.close()
            }
        }

        // 2) In-match session: ENTER rebind, 1..0 rebind vs control groups, and Shift+RIGHT vs unmodified pan polling
        SandboxSession(loaded, ClientEvidence.NONE, SandboxOptions(deploymentEnabled = true)).use { matchSession ->
            matchSession.submitSandboxBatch(
                SandboxCommand.SpawnBatch(
                    listOf(
                        SandboxCommand.Deployment("u_group1", SandboxCommand.Spawn(combatType, Position(120.0, 120.0), "p1")),
                        SandboxCommand.Deployment("u_active", SandboxCommand.Spawn(combatType, Position(220.0, 120.0), "p1")),
                    ),
                ),
            )
            matchSession.tick()
            val uGroup1 = matchSession.observation.units.first { it.ownerPlayerId == "p1" && it.position.x < 170.0 }
            val uActive = matchSession.observation.units.first { it.ownerPlayerId == "p1" && it.position.x > 170.0 }

            // Save uGroup1 into control group 1, then select uActive
            matchSession.selectBox(
                Position(uGroup1.position.x - 12.0, uGroup1.position.y - 12.0),
                Position(uGroup1.position.x + 12.0, uGroup1.position.y + 12.0),
            )
            assertEquals(setOf(uGroup1.unitId), matchSession.selectedIds)
            matchSession.saveGroup(1)

            matchSession.selectBox(
                Position(uActive.position.x - 12.0, uActive.position.y - 12.0),
                Position(uActive.position.x + 12.0, uActive.position.y + 12.0),
            )
            assertEquals(setOf(uActive.unitId), matchSession.selectedIds)

            val h = MultiplexerHarness(matchSession, development = true)
            try {
                // 2a) Bind STOP to ENTER (while OPEN_MESSAGE_HISTORY stays on default T):
                // Pressing ENTER must trigger STOP without opening message history!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.STOP,
                    KeyChord(Input.Keys.ENTER),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.mapInput.beginAttackMove()
                assertTrue(h.mapInput.attackMoveMode)
                h.tapKey(Input.Keys.ENTER)
                assertFalse(h.messageStreamState.historyOpen, "Hardcoded ENTER history alias must yield when ENTER is bound to STOP")
                assertFalse(h.mapInput.attackMoveMode, "STOP bound to ENTER must cancel target state & execute stop")

                // 2b) Bind CAMERA_RIGHT to NUM_1: holding NUM_1 pans camera right and NEVER recalls Control Group 1!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.CAMERA_RIGHT,
                    KeyChord(Input.Keys.NUM_1),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.pressKey(Input.Keys.NUM_1)
                val (panDx, panDy) = h.pollCameraPan()
                h.releaseKey(Input.Keys.NUM_1)
                assertEquals(setOf(uActive.unitId), matchSession.selectedIds, "CAMERA_RIGHT bound to '1' must not recall control group 1")
                assertTrue(panDx < 0.0, "CAMERA_RIGHT bound to '1' must pan camera right, got uiDx=$panDx")
                assertEquals(0.0, panDy, 1e-9)

                // 2c) Bind ATTACK_MOVE to explicit Shift+RIGHT while CAMERA_RIGHT remains on unmodified RIGHT:
                // Holding Shift+RIGHT triggers ATTACK_MOVE and produces ZERO camera pan!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.ATTACK_MOVE,
                    KeyChord(Input.Keys.RIGHT, shift = true),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.pressKey(Input.Keys.SHIFT_LEFT)
                h.pressKey(Input.Keys.RIGHT)
                val (shiftRightDx, shiftRightDy) = h.pollCameraPan()
                assertTrue(h.mapInput.attackMoveMode, "Explicit Shift+RIGHT must trigger ATTACK_MOVE")
                assertEquals(0.0, shiftRightDx, 1e-9, "Unmodified CAMERA_RIGHT must not pan when Shift+RIGHT is owned by ATTACK_MOVE")
                assertEquals(0.0, shiftRightDy, 1e-9)
                h.releaseKey(Input.Keys.RIGHT)
                h.releaseKey(Input.Keys.SHIFT_LEFT)
                h.mapInput.cancel()

                // Unmodified RIGHT alone still pans camera right normally!
                h.pressKey(Input.Keys.RIGHT)
                val (plainRightDx, _) = h.pollCameraPan()
                h.releaseKey(Input.Keys.RIGHT)
                assertTrue(plainRightDx < 0.0, "Unmodified RIGHT must still pan camera right")

                // 2d) Cross-scope REPLAY_TOGGLE_CINEMA_MODE bound to '1', 'Shift+A', 'Shift+UP', or 'ENTER'
                // must NEVER hijack control groups, RTS queue actions, camera pan, or message history in !isReplay!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE,
                    KeyChord(Input.Keys.NUM_1),
                ) as KeyRebindResult.Applied).bindings
                h.tapKey(Input.Keys.NUM_1)
                assertEquals(0, h.cinemaToggleCount, "Cross-scope REPLAY cinema on '1' must not hijack control group 1 in live match")
                assertEquals(setOf(uGroup1.unitId), matchSession.selectedIds, "Control group 1 must still recall uGroup1")

                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE,
                    KeyChord(Input.Keys.A, shift = true),
                ) as KeyRebindResult.Applied).bindings
                h.pressKey(Input.Keys.SHIFT_LEFT)
                h.tapKey(Input.Keys.A)
                h.releaseKey(Input.Keys.SHIFT_LEFT)
                assertEquals(0, h.cinemaToggleCount, "Cross-scope REPLAY cinema on Shift+A must not hijack RTS queue Attack-Move")
                assertTrue(h.mapInput.attackMoveMode, "Shift+A must still enter Attack-Move in live match")
                h.mapInput.cancel()

                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE,
                    KeyChord(Input.Keys.UP, shift = true),
                ) as KeyRebindResult.Applied).bindings
                h.pressKey(Input.Keys.SHIFT_LEFT)
                h.pressKey(Input.Keys.UP)
                val (_, shiftUpDy) = h.pollCameraPan()
                h.releaseKey(Input.Keys.UP)
                h.releaseKey(Input.Keys.SHIFT_LEFT)
                assertEquals(0, h.cinemaToggleCount, "Cross-scope REPLAY cinema on Shift+UP must not double-fire with camera pan")
                assertTrue(shiftUpDy < 0.0, "Shift+UP must still pan camera up")

                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE,
                    KeyChord(Input.Keys.ENTER),
                ) as KeyRebindResult.Applied).bindings
                h.tapKey(Input.Keys.ENTER)
                assertEquals(0, h.cinemaToggleCount, "Cross-scope REPLAY cinema on ENTER must yield to OPEN_MESSAGE_HISTORY alias")
                assertTrue(h.messageStreamState.historyOpen)
                h.messageStreamState.closeHistory()

                // 2e) Unbound Ctrl+S modifier-release repeat guard: issuing a move order, pressing Ctrl+S (unbound),
                // then releasing Ctrl while S is still depressed must swallow repeat keyDown(S) and NEVER misfire STOP!
                h.bindings = KeyBindings.DEFAULT
                matchSession.selectBox(
                    Position(uActive.position.x - 12.0, uActive.position.y - 12.0),
                    Position(uActive.position.x + 12.0, uActive.position.y + 12.0),
                )
                matchSession.move(Position(480.0, 120.0))
                repeat(20) { matchSession.tick() }
                val posBeforeCtrlS = matchSession.observation.units.first { it.unitId == uActive.unitId }.position
                assertTrue(posBeforeCtrlS.x > 221.0, "Unit must already be translating before Ctrl+S test: $posBeforeCtrlS")
                h.pressKey(Input.Keys.CONTROL_LEFT)
                h.pressKey(Input.Keys.S)
                h.releaseKey(Input.Keys.CONTROL_LEFT)
                h.repeatKeyDownWhileHeld(Input.Keys.S)
                h.releaseKey(Input.Keys.S)
                repeat(20) { matchSession.tick() }
                val posAfterCtrlS = matchSession.observation.units.first { it.unitId == uActive.unitId }.position
                assertTrue(
                    posAfterCtrlS.x > posBeforeCtrlS.x + 1.0,
                    "Releasing Ctrl while holding S after unbound Ctrl+S must not leak STOP to SandboxInput ($posBeforeCtrlS -> $posAfterCtrlS)",
                )
                // Positive control: a fresh unmodified 'S' tap immediately stops the moving unit
                h.tapKey(Input.Keys.S)
                repeat(10) { matchSession.tick() }
                val posStopped1 = matchSession.observation.units.first { it.unitId == uActive.unitId }.position
                repeat(15) { matchSession.tick() }
                val posStopped2 = matchSession.observation.units.first { it.unitId == uActive.unitId }.position
                assertEquals(posStopped1, posStopped2, "Fresh unmodified S tap must still dispatch STOP cleanly")

                assertTrue(pack.units.isNotEmpty())
            } finally {
                h.close()
            }
        }
    }

    @Test
    fun `physical keycode 67 centrally arbitrates blueprint deletion over alert jump, resists modifier-release repeat, and decouples on rebind`() {
        val loaded = buildPlayableScenario()
        val builderType = loaded.unitDefinitions.entries.first { (_, d) -> d.builder != null }.key
        val buildableType = loaded.unitDefinitions.entries.first { (_, d) -> d.building != null && d.construction != null }.key

        SandboxSession(loaded, ClientEvidence.NONE, SandboxOptions(deploymentEnabled = true)).use { session ->
            session.submitSandboxBatch(
                SandboxCommand.SpawnBatch(
                    listOf(SandboxCommand.Deployment("b1", SandboxCommand.Spawn(builderType, Position(120.0, 120.0), "p1"))),
                ),
            )
            session.tick()
            assertTrue(session.isBlueprintPlaceableType(buildableType))

            val h = MultiplexerHarness(session, development = false)
            try {
                fun placeAndSelectBlueprint(x: Double, y: Double): String {
                    val res = session.placeBlueprints(
                        listOf(BlueprintPlacementRequest(buildableType, Position(x, y), BlueprintRecruitmentScope.GLOBAL_PLAN)),
                    )
                    assertTrue(res is ActionResult.Accepted)
                    session.tick()
                    val bp = session.observation.constructionBlueprints.last { it.ownerPlayerId == "p1" }
                    session.selectBlueprint(bp.blueprintId)
                    assertEquals(bp.blueprintId, session.selectedBlueprintId)
                    return bp.blueprintId
                }

                // Push active alert jump coordinate at (420, 380) while camera starts at (160, 160)
                h.projection.centerBattlefieldOn(Position(160.0, 160.0))
                val initialCamCenter = h.projection.camera.center
                h.messageStreamState.pushEntry(
                    stepIndex = 1L,
                    bodyText = "Alert!",
                    category = MatchFeedCategory.ALERT_BASE_UNDER_ATTACK,
                    worldJump = Position(420.0, 380.0),
                    isAlert = true,
                )

                // 1) Default bindings + selected blueprint + active alert -> key 67 deletes blueprint and NEVER jumps camera!
                val bp1 = placeAndSelectBlueprint(240.0, 180.0)
                h.tapKey(Input.Keys.DEL) // Input.Keys.DEL == Input.Keys.BACKSPACE == 67
                session.tick()
                assertTrue(
                    session.observation.constructionBlueprints.none { it.blueprintId == bp1 },
                    "Key 67 must delete selected pending blueprint even when an active alert exists",
                )
                assertEquals(0, h.alertJumpCount, "Key 67 must not jump camera when deleting selected blueprint")
                assertEquals(initialCamCenter, h.projection.camera.center)

                // 2) Modifier-release auto-repeat guard: press Ctrl+67 (rejected), release Ctrl while holding 67, repeat keyDown(67) -> ZERO misfire!
                h.pressKey(Input.Keys.CONTROL_LEFT)
                h.pressKey(Input.Keys.DEL)
                assertEquals(0, h.alertJumpCount)
                h.releaseKey(Input.Keys.CONTROL_LEFT)
                h.repeatKeyDownWhileHeld(Input.Keys.DEL)
                assertEquals(0, h.alertJumpCount, "Releasing Ctrl while still holding 67 must not trigger alert jump on repeat")
                h.releaseKey(Input.Keys.DEL)

                // 3) Default bindings + NO deletable selection + active alert -> fresh key 67 jumps camera to alert!
                assertEquals(null, session.selectedBlueprintId)
                h.tapKey(Input.Keys.BACKSPACE)
                assertEquals(1, h.alertJumpCount, "Key 67 without deletable selection must jump to recent alert")
                assertNotEquals(initialCamCenter, h.projection.camera.center)

                // 4) Explicit rebind decoupling: rebind DELETE_SELECTED -> X while JUMP_RECENT_ALERT stays on BACKSPACE (67)
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.DELETE_SELECTED,
                    KeyChord(Input.Keys.X),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.projection.centerBattlefieldOn(Position(160.0, 160.0))
                val bp2 = placeAndSelectBlueprint(280.0, 180.0)
                // Pressing 67 now ONLY jumps to alert (leaving blueprint intact!), and pressing X ONLY deletes blueprint!
                h.tapKey(Input.Keys.BACKSPACE)
                session.tick()
                assertEquals(2, h.alertJumpCount, "After rebinding DELETE_SELECTED to X, key 67 must exclusively jump to alert")
                assertTrue(session.observation.constructionBlueprints.any { it.blueprintId == bp2 })
                val camAfterJump = h.projection.camera.center
                h.tapKey(Input.Keys.X)
                session.tick()
                assertTrue(session.observation.constructionBlueprints.none { it.blueprintId == bp2 }, "Rebound X must delete blueprint")
                assertEquals(2, h.alertJumpCount)
                assertEquals(camAfterJump, h.projection.camera.center)

                // 5) Explicit Shift+Backspace bound to CAMERA_RIGHT while DELETE_SELECTED & JUMP_RECENT_ALERT stay on defaults:
                // Holding Shift+Backspace with a selected blueprint must ONLY pan camera right and NEVER delete blueprint!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.CAMERA_RIGHT,
                    KeyChord(Input.Keys.BACKSPACE, shift = true),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                val bp3 = placeAndSelectBlueprint(320.0, 180.0)
                h.pressKey(Input.Keys.SHIFT_LEFT)
                h.pressKey(Input.Keys.BACKSPACE)
                val (shiftBsPanDx, _) = h.pollCameraPan()
                h.releaseKey(Input.Keys.BACKSPACE)
                h.releaseKey(Input.Keys.SHIFT_LEFT)
                session.tick()
                assertTrue(shiftBsPanDx < 0.0, "Shift+Backspace bound to CAMERA_RIGHT must pan camera right")
                assertTrue(
                    session.observation.constructionBlueprints.any { it.blueprintId == bp3 },
                    "Shift+Backspace bound to CAMERA_RIGHT must not double-fire DELETE_SELECTED alias",
                )
                assertEquals(2, h.alertJumpCount)

                // 6) Explicit Shift+Backspace bound to JUMP_RECENT_ALERT while DELETE_SELECTED stays on default FORWARD_DEL:
                // Pressing Shift+Backspace with an active alert AND selected blueprint must jump camera to alert (decoupled!),
                // while unmodified Backspace (67) deletes the blueprint!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.JUMP_RECENT_ALERT,
                    KeyChord(Input.Keys.BACKSPACE, shift = true),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.projection.centerBattlefieldOn(Position(160.0, 160.0))
                val preShiftBsCam = h.projection.camera.center
                h.pressKey(Input.Keys.SHIFT_LEFT)
                h.pressKey(Input.Keys.BACKSPACE)
                assertEquals(3, h.alertJumpCount, "Explicit Shift+Backspace JUMP_RECENT_ALERT must jump even when blueprint is selected")
                assertNotEquals(preShiftBsCam, h.projection.camera.center)
                // Release Shift FIRST while Backspace (67) is still depressed, then fire OS repeat keyDown(67):
                // modifierSuppressedKeys must swallow repeat keyDown(67) so SandboxInput NEVER deletes bp3!
                h.releaseKey(Input.Keys.SHIFT_LEFT)
                h.repeatKeyDownWhileHeld(Input.Keys.BACKSPACE)
                h.releaseKey(Input.Keys.BACKSPACE)
                session.tick()
                assertTrue(
                    session.observation.constructionBlueprints.any { it.blueprintId == bp3 },
                    "Releasing Shift while still holding Backspace after Shift+Backspace alert jump must NOT delete selected blueprint",
                )
                h.tapKey(Input.Keys.DEL)
                session.tick()
                assertTrue(
                    session.observation.constructionBlueprints.none { it.blueprintId == bp3 },
                    "Unmodified DEL (67) hardware alias must delete blueprint once JUMP_RECENT_ALERT moved to Shift+Backspace",
                )
                assertEquals(3, h.alertJumpCount)
            } finally {
                h.close()
            }
        }
    }

    @Test
    fun `dynamic UI keycap hints reflect live rebinds and Cinema Mode gates F3 collision boxes, bars, ripples, and wireframes with Esc priority`() {
        val (skin, font, _) = stubStageAndFont()
        try {
            // 1) Dynamic F10 / K / F5 / F9 UI hints follow KeyBindings in both ZH and EN
            var custom = (KeyBindings.DEFAULT.rebind(KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE, KeyChord(Input.Keys.F8), true) as KeyRebindResult.Applied).bindings
            custom = (custom.rebind(KeyBindAction.REPLAY_DIRECTOR_ADD_KEYFRAME, KeyChord(Input.Keys.J), true) as KeyRebindResult.Applied).bindings
            custom = (custom.rebind(KeyBindAction.QUICK_SAVE, KeyChord(Input.Keys.S, ctrl = true), true) as KeyRebindResult.Applied).bindings
            custom = (custom.rebind(KeyBindAction.QUICK_LOAD, KeyChord(Input.Keys.L, ctrl = true), true) as KeyRebindResult.Applied).bindings

            val corner = HudCinemaRestoreCorner(
                skin = skin,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onRestoreHud = {},
            )
            corner.update(true, 1280f, 720f, DisplaySafeInsets.ZERO, UiLanguage.ZH, keyBindings = custom)
            assertEquals("恢复界面 (F8)", corner.resolvedRestoreLabelForTest())
            corner.update(true, 1280f, 720f, DisplaySafeInsets.ZERO, UiLanguage.EN, keyBindings = custom)
            assertEquals("Restore HUD (F8)", corner.resolvedRestoreLabelForTest())

            val unboundCinema = (custom.rebind(KeyBindAction.REPLAY_TOGGLE_CINEMA_MODE, KeyChord.UNBOUND) as KeyRebindResult.Applied).bindings
            corner.update(true, 1280f, 720f, DisplaySafeInsets.ZERO, UiLanguage.ZH, keyBindings = unboundCinema)
            assertEquals("恢复界面 (Esc)", corner.resolvedRestoreLabelForTest())

            val drawer = HudReplayDirectorDrawer(
                skin = skin,
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onAddKeyframe = {},
                onPrevKeyframe = {},
                onNextKeyframe = {},
                onSelectMode = {},
                onDeleteKeyframe = {},
                onToggleFollow = {},
                onToggleCinema = {},
                onToggleHideMapText = {},
                onExportCam = {},
                onJumpToKeyframe = {},
                onCloseRequested = {},
            )
            drawer.update(
                visible = true,
                track = ReplayDirectorTrack.EMPTY,
                currentStep = 0L,
                followEnabled = false,
                hideMapText = false,
                sidebarLeft = 1040f,
                replayBarTopY = 56f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                lang = UiLanguage.ZH,
                keyBindings = custom,
            )
            val cinemaBtnLabelZh = drawer.drawnActions().first { it.actionId == "director-cinema-toggle" }.text
            assertEquals("纯净观影 F8", cinemaBtnLabelZh)
            assertTrue(drawer.resolvedEmptyHintForTest().contains("J"), "Empty hint must reflect rebound keyframe key 'J': ${drawer.resolvedEmptyHintForTest()}")
            assertFalse(drawer.resolvedEmptyHintForTest().contains("按 K"))

            assertEquals(
                "Ctrl+S 快存至槽位 1   /   Ctrl+L 读取最近的兼容存档",
                SavePanel.formatShortcutsHint(custom, UiLanguage.ZH),
            )
            assertEquals(
                "Ctrl+S Save to slot 1   /   Ctrl+L Load latest compatible save",
                SavePanel.formatShortcutsHint(custom, UiLanguage.EN),
            )

            // 2) Esc highest priority: exits Cinema Mode BEFORE message history or HUD system menu
            val loaded = buildPlayableScenario()
            val combatType = loaded.unitDefinitions.entries.first { (_, d) ->
                d.movement.type == MovementType.LAND && d.combat != null
            }.key
            SandboxSession(loaded, ClientEvidence.NONE, SandboxOptions(deploymentEnabled = true, developerMode = true)).use { session ->
                session.submitSandboxBatch(
                    SandboxCommand.SpawnBatch(
                        listOf(SandboxCommand.Deployment("u1", SandboxCommand.Spawn(combatType, Position(160.0, 160.0), "p1"))),
                    ),
                )
                session.tick()
                val unit = session.observation.units.last { it.ownerPlayerId == "p1" }
                // Damage unit so health bar is active even without ALWAYS mode, select it, and issue move order for ripple!
                session.submitSandboxCommand("/damage @e[limit=1,owner=p1] 15")
                session.tick()
                session.selectBox(
                    Position(unit.position.x - 16.0, unit.position.y - 16.0),
                    Position(unit.position.x + 16.0, unit.position.y + 16.0),
                )
                assertTrue(session.move(Position(260.0, 220.0)) is ActionResult.Accepted)
                assertTrue(session.activeOrderRipples().isNotEmpty())

                val h = MultiplexerHarness(session, development = true)
                try {
                    h.messageStreamState.openHistory()
                    h.menuOpenState = true
                    h.cinemaState = true
                    h.tapKey(Input.Keys.ESCAPE)
                    assertFalse(h.cinemaState, "First Esc must exit Cinema Mode at highest priority")
                    assertTrue(h.messageStreamState.historyOpen, "Message history must remain untouched on first Esc exiting Cinema Mode")
                    assertTrue(h.menuOpenState, "HUD menu must remain untouched on first Esc exiting Cinema Mode")

                    // 3) Render gating positive control vs Cinema Mode suppression across CollisionBoxView, health bars, ripples & wireframes!
                    val proj = MapProjection(2000.0, 2000.0, MapArea(0.0, 0.0, 1280.0, 720.0))
                    val projectedCollisionBoxes = CollisionBoxView.project(session, proj)
                    assertTrue(projectedCollisionBoxes.isNotEmpty(), "Positive control must have active CollisionBoxView primitives")

                    var spriteOverlayPasses = 0
                    var baseOverlayPasses = 0
                    var collisionBoxPrimitivesDrawn = 0

                    // Positive control (cinemaModeEnabled = false, F3+B enabled):
                    assertTrue(InGameMatchRenderPipeline.shouldRenderBattlefieldOverlays(cinemaModeEnabled = false))
                    InGameMatchRenderPipeline.renderTacticalSpriteOverlays(cinemaModeEnabled = false) {
                        spriteOverlayPasses += session.activeOrderRipples().size
                    }
                    InGameMatchRenderPipeline.renderTacticalAndDebugLinePass(
                        cinemaModeEnabled = false,
                        shapes = null,
                        session = session,
                        projection = proj,
                        theme = UiTheme.DEFAULT,
                        effectiveDeveloperMode = true,
                        debugLayerState = HudDebugLayerState(enabled = true, showBoxes = true, showRoutes = true, showDetails = true, showGrid = true),
                        drawBaseOverlay = { baseOverlayPasses++ },
                        onCollisionDebugPass = { collisionBoxPrimitivesDrawn += CollisionBoxView.project(session, proj).size },
                    )
                    assertTrue(spriteOverlayPasses > 0, "Positive control (cinema OFF) must render ripples & health bar fills")
                    assertEquals(1, baseOverlayPasses, "Positive control (cinema OFF) must render selection & wireframe pass")
                    assertTrue(collisionBoxPrimitivesDrawn > 0, "Positive control (cinema OFF + F3+B ON) must render CollisionBoxView")

                    // Cinema Mode ON (cinemaModeEnabled = true, F3+B STILL enabled!): ZERO draws across all tactical & debug passes!
                    assertFalse(InGameMatchRenderPipeline.shouldRenderBattlefieldOverlays(cinemaModeEnabled = true))
                    val prevSprite = spriteOverlayPasses
                    val prevBase = baseOverlayPasses
                    val prevCollision = collisionBoxPrimitivesDrawn
                    InGameMatchRenderPipeline.renderTacticalSpriteOverlays(cinemaModeEnabled = true) {
                        spriteOverlayPasses += 100
                    }
                    InGameMatchRenderPipeline.renderTacticalAndDebugLinePass(
                        cinemaModeEnabled = true,
                        shapes = null,
                        session = session,
                        projection = proj,
                        theme = UiTheme.DEFAULT,
                        effectiveDeveloperMode = true,
                        debugLayerState = HudDebugLayerState(enabled = true, showBoxes = true, showRoutes = true, showDetails = true, showGrid = true),
                        drawBaseOverlay = { baseOverlayPasses += 100 },
                        onCollisionDebugPass = { collisionBoxPrimitivesDrawn += 100 },
                    )
                    assertEquals(prevSprite, spriteOverlayPasses, "Cinema Mode ON must suppress health bars, ripples, and ghosts")
                    assertEquals(prevBase, baseOverlayPasses, "Cinema Mode ON must suppress selection rings, wireframes, and arrival markers")
                    assertEquals(prevCollision, collisionBoxPrimitivesDrawn, "Cinema Mode ON must suppress F3 CollisionBoxView")
                } finally {
                    h.close()
                }
            }
        } finally {
            skin.dispose()
            font.dispose()
        }
    }

    @Test
    fun `releasing modifier while keeping bound arrow held produces zero camera pan and slash rebind preempts console`() {
        val loaded = buildPlayableScenario()
        val combatType = loaded.unitDefinitions.entries.first { (_, d) ->
            d.movement.type == MovementType.LAND && d.combat != null
        }.key
        SandboxSession(loaded, ClientEvidence.NONE, SandboxOptions(deploymentEnabled = true)).use { session ->
            session.submitSandboxBatch(
                SandboxCommand.SpawnBatch(
                    listOf(
                        SandboxCommand.Deployment("u_main", SandboxCommand.Spawn(combatType, Position(220.0, 220.0), "p1")),
                    ),
                ),
            )
            session.tick()
            val h = MultiplexerHarness(session, development = true)
            try {
                val unit = session.observation.units.first { it.ownerPlayerId == "p1" && it.typeId == combatType }
                session.selectBox(
                    Position(unit.position.x - 14.0, unit.position.y - 14.0),
                    Position(unit.position.x + 14.0, unit.position.y + 14.0),
                )

                // 1) Bind ATTACK_MOVE to Shift+RIGHT while CAMERA_RIGHT stays on unmodified RIGHT:
                // Press Shift, press RIGHT, then release ONLY Shift while keeping RIGHT physically held for 10 frames!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.ATTACK_MOVE,
                    KeyChord(Input.Keys.RIGHT, shift = true),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.pressKey(Input.Keys.SHIFT_LEFT)
                h.pressKey(Input.Keys.RIGHT)
                assertTrue(h.mapInput.attackMoveMode, "Shift+RIGHT must trigger ATTACK_MOVE")
                h.releaseKey(Input.Keys.SHIFT_LEFT)
                repeat(10) { frameIdx ->
                    val (dx, dy) = h.pollCameraPan()
                    assertEquals(0.0, dx, 1e-9, "Frame $frameIdx after releasing Shift while holding RIGHT must produce 0 pan")
                    assertEquals(0.0, dy, 1e-9)
                }
                // Releasing RIGHT and pressing bare RIGHT fresh must restore normal camera pan!
                h.releaseKey(Input.Keys.RIGHT)
                h.mapInput.cancel()
                h.pressKey(Input.Keys.RIGHT)
                val (freshDx, _) = h.pollCameraPan()
                h.releaseKey(Input.Keys.RIGHT)
                assertTrue(freshDx < 0.0, "Fresh bare RIGHT press must pan camera right normally")

                // 1b) Rebind CAMERA_LEFT to Shift+RIGHT while keeping CAMERA_RIGHT on bare RIGHT:
                // Holding Shift+RIGHT pans LEFT (uiDx > 0); releasing ONLY Shift while keeping RIGHT held MUST produce
                // strictly 0 horizontal displacement across 10 consecutive frames (zero reverse bounce to CAMERA_RIGHT),
                // and releasing RIGHT then pressing bare RIGHT fresh pans RIGHT (uiDx < 0)!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.CAMERA_LEFT,
                    KeyChord(Input.Keys.RIGHT, shift = true),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.pressKey(Input.Keys.SHIFT_LEFT)
                h.pressKey(Input.Keys.RIGHT)
                val (comboPanDx, comboPanDy) = h.pollCameraPan()
                assertTrue(comboPanDx > 0.0, "Holding Shift+RIGHT bound to CAMERA_LEFT must pan camera left (uiDx > 0, got $comboPanDx)")
                assertEquals(0.0, comboPanDy, 1e-9)
                h.releaseKey(Input.Keys.SHIFT_LEFT)
                repeat(10) { frameIdx ->
                    val (dx, dy) = h.pollCameraPan()
                    assertEquals(0.0, dx, 1e-9, "Frame $frameIdx after releasing Shift from Shift+RIGHT pan combo must stay 0 (no fallback to bare RIGHT)")
                    assertEquals(0.0, dy, 1e-9)
                }
                h.releaseKey(Input.Keys.RIGHT)
                h.pressKey(Input.Keys.RIGHT)
                val (bareRightDx, _) = h.pollCameraPan()
                h.releaseKey(Input.Keys.RIGHT)
                assertTrue(bareRightDx < 0.0, "Fresh bare RIGHT press after releasing pan combo must pan camera right (uiDx < 0, got $bareRightDx)")

                // 1c) Dual-side modifier handoff across Shift, Ctrl, and Alt:
                // Holding Left-Mod + RIGHT, then pressing Right-Mod and releasing Left-Mod MUST keep panning continuously
                // while Right-Mod remains held, and only stop to 0 once Right-Mod (the last held side) is also released!
                val dualModifierCases = listOf(
                    Triple(KeyChord(Input.Keys.RIGHT, shift = true), Input.Keys.SHIFT_LEFT, Input.Keys.SHIFT_RIGHT),
                    Triple(KeyChord(Input.Keys.RIGHT, ctrl = true), Input.Keys.CONTROL_LEFT, Input.Keys.CONTROL_RIGHT),
                    Triple(KeyChord(Input.Keys.RIGHT, alt = true), Input.Keys.ALT_LEFT, Input.Keys.ALT_RIGHT),
                )
                for ((panLeftChord, leftModKey, rightModKey) in dualModifierCases) {
                    h.bindings = (KeyBindings.DEFAULT.rebind(
                        KeyBindAction.CAMERA_LEFT,
                        panLeftChord,
                        swapOnConflict = true,
                    ) as KeyRebindResult.Applied).bindings
                    h.pressKey(leftModKey)
                    h.pressKey(Input.Keys.RIGHT)
                    assertTrue(h.pollCameraPan().first > 0.0, "Initial $panLeftChord press must pan camera left")
                    h.pressKey(rightModKey)
                    h.releaseKey(leftModKey)
                    repeat(5) { frameIdx ->
                        val (handoffDx, handoffDy) = h.pollCameraPan()
                        assertTrue(
                            handoffDx > 0.0,
                            "Frame $frameIdx after releasing one modifier side while sibling $rightModKey stays held must continue panning left (got $handoffDx)",
                        )
                        assertEquals(0.0, handoffDy, 1e-9)
                    }
                    h.releaseKey(rightModKey)
                    repeat(10) { frameIdx ->
                        val (stoppedDx, stoppedDy) = h.pollCameraPan()
                        assertEquals(0.0, stoppedDx, 1e-9, "Frame $frameIdx after releasing final modifier $rightModKey must stay 0")
                        assertEquals(0.0, stoppedDy, 1e-9)
                    }
                    h.releaseKey(Input.Keys.RIGHT)
                    h.pressKey(Input.Keys.RIGHT)
                    val (resumedBareDx, _) = h.pollCameraPan()
                    h.releaseKey(Input.Keys.RIGHT)
                    assertTrue(resumedBareDx < 0.0, "Fresh bare RIGHT press after dual-modifier release must pan right")
                }

                // Consecutive unmodified ESCAPE presses without keyUp still pop modes cleanly
                h.mapInput.beginAttackMove()
                assertTrue(h.mapInput.attackMoveMode)
                withHeadlessGdx { h.multiplexer.keyDown(Input.Keys.ESCAPE) }
                assertFalse(h.mapInput.attackMoveMode)
                withHeadlessGdx { h.multiplexer.keyDown(Input.Keys.ESCAPE) }
                assertTrue(h.menuOpenState)
                withHeadlessGdx { h.multiplexer.keyDown(Input.Keys.ESCAPE) }
                assertFalse(h.menuOpenState)

                // 2) Developer mode + deploymentEnabled: default '/' opens console, but binding STOP to '/' preempts console across keyDown + keyTyped!
                h.bindings = KeyBindings.DEFAULT
                withHeadlessGdx {
                    h.multiplexer.keyDown(Input.Keys.SLASH)
                    h.multiplexer.keyTyped('/')
                    h.multiplexer.keyUp(Input.Keys.SLASH)
                }
                assertTrue(h.consoleOpenState, "Unbound '/' in developer mode must still open sandbox console")
                h.tapKey(Input.Keys.ESCAPE)
                assertFalse(h.consoleOpenState)

                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.STOP,
                    KeyChord(Input.Keys.SLASH),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.mapInput.beginAttackMove()
                assertTrue(h.mapInput.attackMoveMode)
                withHeadlessGdx {
                    h.multiplexer.keyDown(Input.Keys.SLASH)
                    h.multiplexer.keyTyped('/')
                    h.multiplexer.keyUp(Input.Keys.SLASH)
                }
                assertFalse(h.consoleOpenState, "'/' bound to STOP must NEVER open developer console on keyDown or keyTyped")
                assertFalse(h.mapInput.attackMoveMode, "'/' bound to STOP must dispatch STOP and cancel target mode")
                withHeadlessGdx { h.multiplexer.keyTyped('/') }
                assertFalse(h.consoleOpenState, "Standalone keyTyped('/') must also respect explicit '/' binding")

                // 3) While STOP is bound to '/', typing '/' inside an open sandbox console OR any focused Stage TextField
                //    (including in-match settings path field) MUST NOT be swallowed, and Ctrl+/ without keyTyped leaves zero stale flag!
                if (!h.commandField.hasParent()) {
                    h.stage.addActor(h.commandField)
                }
                h.consoleOpenState = true
                h.commandField.text = ""
                h.stage.keyboardFocus = h.commandField
                h.withHeadlessInput {
                    h.multiplexer.keyDown(Input.Keys.SLASH)
                    h.multiplexer.keyTyped('/')
                    h.multiplexer.keyUp(Input.Keys.SLASH)
                }
                assertEquals("/", h.commandField.text, "Open sandbox console TextField must receive '/' even when STOP is bound to '/'")

                h.consoleOpenState = false
                h.settingsOpenState = true
                h.commandField.text = "D:"
                h.commandField.cursorPosition = 2
                h.stage.keyboardFocus = h.commandField
                h.withHeadlessInput {
                    h.multiplexer.keyDown(Input.Keys.SLASH)
                    h.multiplexer.keyTyped('/')
                    h.multiplexer.keyUp(Input.Keys.SLASH)
                }
                assertEquals("D:/", h.commandField.text, "Focused settings TextField must receive '/' even when STOP is bound to '/'")
                h.settingsOpenState = false
                h.stage.keyboardFocus = null

                // Bind STOP to Ctrl+/ (no keyTyped generated by OS on Ctrl+/), press & release Ctrl+/, then type '/' into focused TextField!
                h.bindings = (KeyBindings.DEFAULT.rebind(
                    KeyBindAction.STOP,
                    KeyChord(Input.Keys.SLASH, ctrl = true),
                    swapOnConflict = true,
                ) as KeyRebindResult.Applied).bindings
                h.pressKey(Input.Keys.CONTROL_LEFT)
                h.pressKey(Input.Keys.SLASH)
                h.releaseKey(Input.Keys.SLASH)
                h.releaseKey(Input.Keys.CONTROL_LEFT)
                h.consoleOpenState = true
                h.commandField.text = ""
                h.stage.keyboardFocus = h.commandField
                h.withHeadlessInput {
                    h.multiplexer.keyDown(Input.Keys.SLASH)
                    h.multiplexer.keyTyped('/')
                    h.multiplexer.keyUp(Input.Keys.SLASH)
                }
                assertEquals("/", h.commandField.text, "Ctrl+/ without keyTyped must clear swallowNextSlashTyped on keyUp so subsequent '/' is typed")
            } finally {
                h.close()
            }
        }
    }
}

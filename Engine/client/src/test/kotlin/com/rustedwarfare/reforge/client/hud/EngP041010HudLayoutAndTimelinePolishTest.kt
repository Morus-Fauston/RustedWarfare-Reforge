package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.badlogic.gdx.utils.Array as GdxArray
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.diagnostics.LiveHotspotProfiler
import com.rustedwarfare.reforge.client.input.SandboxInput
import com.rustedwarfare.reforge.client.overlay.WorldTextOverlayRenderer
import com.rustedwarfare.reforge.client.render.MapArea
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.replay.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import com.rustedwarfare.reforge.core.sim.text.ScreenTextAnchor
import com.rustedwarfare.reforge.core.sim.text.WorldTextVisibility
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP041010HudLayoutAndTimelinePolishTest {

    private fun stubStageAndFont(): Triple<Skin, BitmapFont, Stage> = withHeadlessGdx {
        val skin = object : Skin() {
            override fun newDrawable(name: String?, tint: Color?): Drawable = BaseDrawable()
        }.apply {
            add("white", TextureRegion(), TextureRegion::class.java)
            add("white", BaseDrawable(), Drawable::class.java)
        }
        val font = BitmapFont(BitmapFont.BitmapFontData(), GdxArray.with(TextureRegion()), true).apply {
            data.lineHeight = 16f
            data.capHeight = 11f
            data.ascent = -11f
            data.descent = -3f
            data.missingGlyph = BitmapFont.Glyph().apply {
                id = '?'.code
                srcX = 0
                srcY = 0
                width = 10
                height = 12
                xadvance = 11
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

    private fun buildMultiWorldReplaySession(seatCount: Int, totalSteps: Int = 120): SandboxSession {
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
        val cmdType = pack.units.entries.first { (_, d) -> d.building != null }.key
        val players = (1..seatCount).map { idx ->
            Player("p$idx", PlayerControl.AI, idx.toString())
        }
        val spawns = players.mapIndexed { idx, p ->
            UnitSpawn(
                unitId = "hq_${p.playerId}",
                typeId = cmdType,
                ownerPlayerId = p.playerId,
                position = Position(80.0 + (idx % 5) * 90.0, 100.0 + (idx / 5) * 140.0),
                heading = 0.0,
                worldId = if (idx % 2 == 0) "surface" else "bunker",
            )
        }
        val subWorlds = listOf(
            ScenarioSubWorld("surface", map, wakeOnEnter = false, displayName = "地表主区"),
            ScenarioSubWorld("bunker", map, wakeOnEnter = false, displayName = "地下掩体"),
        )
        val scenario = Scenario(
            scenarioId = "eng-p041-010-mw-$seatCount",
            map = map,
            unitDefinitions = pack.units,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(10.0, 10.0),
            combatContract = CombatContract(
                worldSeed = 41010,
                initialFrameCounter = -1,
                unitObjectIds = spawns.withIndex().associate { (i, u) -> u.unitId to (i + 1L) },
                nextObjectId = spawns.size + 50L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 10_000L }),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(pack.units).associateWith {
                    pack.units.getValue(it).construction?.price ?: pack.units.getValue(it).build?.price ?: 500L
                },
            ),
            subWorlds = subWorlds,
            defaultWorldId = "surface",
        )
        val subWorldMapById = subWorlds.associate { it.worldId to it.map }
        val wakeMapById = subWorlds.associate { it.worldId to it.wakeOnEnter }
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "a".repeat(64), "pack")
        val tape = OfflineSandboxHost(scenario).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400)
            for (s in 0 until totalSteps) {
                host.advance(Step(s.toLong(), 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        return SandboxSession(
            scenario,
            playback = ReplayDriver(
                tape = tape,
                subWorldMaps = subWorldMapById,
                defaultWorldId = "surface",
                definitions = pack.units,
                wakeOnEnterByWorld = wakeMapById,
            ),
        )
    }

    @Test
    fun `V01 V02 V06 top-left objectives clear 2-seat and 10-seat scoreboard and subworld bar, message feed clears chart and director drawer, and replay hides top speed capsule`() {
        val (skin, font, stage) = stubStageAndFont()
        try {
            for (seatCount in listOf(2, 10)) {
                buildMultiWorldReplaySession(seatCount = seatCount, totalSteps = 360).use { session ->
                    session.replayController?.selectSpeed(ReplaySpeed.HALF)
                    val hudEvents = HudEventStream()
                    val coordinator = InGameHudCoordinator(
                        touchControlsProvider = { false },
                        developmentProvider = { false },
                        uiThemeProvider = UiThemeProvider { UiTheme.DEFAULT },
                        fontsProvider = { null },
                        hotspotProfiler = LiveHotspotProfiler(),
                        hudEvents = hudEvents,
                    )
                    val callbacks = object : InGameHudCallbacks {
                        override fun onToggleMenu() = Unit
                        override fun onTogglePause() = Unit
                        override fun onSelectRate(rate: OfflineRate) = Unit
                        override fun onMenuResume() = Unit
                        override fun onMenuRestart() = Unit
                        override fun onMenuBackToStart() = Unit
                        override fun onMenuSettings() = Unit
                    }
                    val hudOverlay = withHeadlessGdx {
                        InGameHudOverlay(
                            skin = skin,
                            fontsProvider = { null },
                            fallbackFontProvider = { font },
                            unitIconProvider = { null },
                            callbacks = callbacks,
                        ).also(stage::addActor)
                    }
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
                    val hudGroupBar = withHeadlessGdx {
                        HudControlGroupBar(
                            skin = skin,
                            touchControlsProvider = { false },
                            fontsProvider = { null },
                            fallbackFontProvider = { font },
                            onPcGroupClick = {},
                            onTouchGroupAction = { _, _ -> },
                            hasSelection = { false },
                            allowTouchHold = { false },
                        ).also(stage::addActor)
                    }
                    val hudDebugOverlay = withHeadlessGdx {
                        HudDebugOverlay(
                            environment = BootstrapScreen.Environment("win", "pc", "cpu"),
                            skin = skin,
                            touchControlsProvider = { false },
                            fontsProvider = { null },
                            fallbackFontProvider = { font },
                            onToggleBoxes = {},
                            onToggleRoutes = {},
                            onToggleDetails = {},
                            onToggleGrid = {},
                            onToggleHotspots = {},
                        ).also(stage::addActor)
                    }
                    val field = withHeadlessGdx { TextField("", TextField.TextFieldStyle(font, Color.WHITE, null, null, null)) }
                    val hudConsole = withHeadlessGdx {
                        HudSandboxConsole(
                            skin = skin,
                            field = field,
                            fontsProvider = { null },
                            fallbackFontProvider = { font },
                            onPickSpawnOnce = {},
                            onPickSpawnRepeat = {},
                            onPickDestroy = {},
                            onPickHealth = {},
                        ).also(stage::addActor)
                    }
                    val msgState = MatchMessageStreamState()
                    msgState.pushEntry(
                        stepIndex = 30L,
                        bodyText = "Player 2 surrendered!",
                        category = MatchFeedCategory.SEAT_STATUS,
                        worldJump = null,
                        isAlert = false,
                    )
                    val messageFeedOverlay = withHeadlessGdx {
                        MatchMessageFeedOverlay(
                            skin = skin,
                            state = msgState,
                            fontsProvider = { null },
                            fallbackFontProvider = { font },
                            tileSizeProvider = { 20 to 20 },
                            onJumpToWorld = {},
                        ).also(stage::addActor)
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
                        ).also(stage::addActor)
                    }
                    val minimapActor = Actor().also(stage::addActor)
                    val joystickActor = Actor().also(stage::addActor)
                    val hudSubWorldBar = withHeadlessGdx {
                        HudSubWorldSwitchBar(
                            skin = skin,
                            touchControlsProvider = { false },
                            fontsProvider = { null },
                            fallbackFontProvider = { font },
                            onSelectWorld = {},
                        ).also(stage::addActor)
                    }
                    val hudReplayBar = withHeadlessGdx {
                        HudReplayControlBar(
                            skin = skin,
                            fontsProvider = { null },
                            fallbackFontProvider = { font },
                            onTogglePause = {},
                            onSelectSpeed = {},
                            onJumpRelativeSeconds = {},
                            onScrubEnded = {},
                            onCyclePerspective = {},
                        ).also(stage::addActor)
                    }
                    val hudReplayChartOverlay = withHeadlessGdx {
                        MatchTimelineChartPanel(
                            skin = skin,
                            fontsProvider = { null },
                            fallbackFontProvider = { font },
                            embedded = false,
                            onSeekToStep = {},
                            onCloseRequested = {},
                        ).also(stage::addActor)
                    }
                    val hudReplayDirectorDrawer = withHeadlessGdx {
                        HudReplayDirectorDrawer(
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
                        ).also(stage::addActor)
                    }
                    val directorController = ReplayDirectorController().apply { toggleDrawer() }
                    val proj = MapProjection(640.0, 640.0, MapArea(0.0, 0.0, 1280.0, 720.0), fillViewport = true, overscrollFence = true)
                    val mapInput = SandboxInput(
                        session = { session },
                        projection = { proj },
                        uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
                        active = { true },
                        editing = { false },
                        pressed = { false },
                    )
                    val clock = OfflineStepClock().apply { setRate(OfflineRate.NORMAL, halfRateSubsteps = true) }

                    withHeadlessGdx {
                        coordinator.updateHud(
                            stage = stage,
                            stageWidth = 1280f,
                            stageHeight = 720f,
                            paused = false,
                            generation = 1L,
                            current = session,
                            graphics = null,
                            scriptedCamera = null,
                            stepClock = clock,
                            lastPacingFrame = OfflinePacingFrame(0, 0.0),
                            lastFrameMs = 16.6f,
                            maxFrameMsWindow = 16.6f,
                            lastCursorWorld = null,
                            activeMapId = "dual_front",
                            hudMenuOpen = false,
                            inMatchSettingsOpen = false,
                            commandConsoleOpen = false,
                            commandPickError = null,
                            debugLayerState = HudDebugLayerState(),
                            joystickActive = false,
                            hudOverlay = hudOverlay,
                            hudActionPanel = hudActionPanel,
                            hudGroupBar = hudGroupBar,
                            hudDebugOverlay = hudDebugOverlay,
                            hudConsole = hudConsole,
                            messageFeedOverlay = messageFeedOverlay,
                            settlementOverlay = settlementOverlay,
                            minimapActor = minimapActor,
                            cameraJoystickArea = joystickActor,
                            mapInput = mapInput,
                            settingsActor = null,
                            onCloseCommandConsole = {},
                            hudSubWorldBar = hudSubWorldBar,
                            hudReplayBar = hudReplayBar,
                            hudReplayChartOverlay = hudReplayChartOverlay,
                            replayChartOpen = true,
                            hudReplayDirectorDrawer = hudReplayDirectorDrawer,
                            directorController = directorController,
                        )
                    }

                    // V06: Replay session must hide top-bar integer speed capsule (zero set-speed:* in hudOverlay),
                    // keeping HudReplayControlBar as the sole speed control!
                    val topActions = hudOverlay.drawnActions().map { it.actionId }
                    assertTrue(topActions.none { it.startsWith("set-speed:") }, "Replay top bar must hide integer speed capsules: $topActions")
                    val bottomSpeedActions = hudReplayBar.drawnActions().filter { it.actionId.startsWith("replay-speed-") }
                    assertEquals(5, bottomSpeedActions.size, "Bottom replay control bar must expose sole 5-speed controls")

                    // Inject active objective + custom TOP_LEFT screen text and draw Frame 1
                    hudOverlay.screenTextOverlay.sync(
                        objectives = listOf(
                            ObjectiveEntry("obj_main", ObjectiveStatus.ACTIVE, "摧毁敌方指挥中心", RichTextParser.parseLenient("摧毁敌方指挥中心")),
                        ),
                        screenTexts = listOf(
                            ScreenTextObservation("tl_note", ScreenTextAnchor.TOP_LEFT, "子图状态：正常", RichTextParser.parseLenient("子图状态：正常"), null),
                        ),
                    )
                    val noopBatch = HeadlessNoOpBatch()
                    noopBatch.begin()
                    hudOverlay.draw(noopBatch, 1f)
                    noopBatch.end()

                    // V01: On Frame 1 (both 2-seat and 10-seat), subworld bar must sit cleanly below spectator scoreboard,
                    // and TOP_LEFT objective/screen text must sit strictly below BOTH scoreboard and subworld bar!
                    val scoreboardBottom = assertNotNull(hudOverlay.spectatorScoreboardBottomY, "Spectator scoreboard must be visible for $seatCount seats")
                    val subWorldRect = hudSubWorldBar.barBoundsForTest()
                    assertTrue(subWorldRect.height > 0f, "Multi-world bar must be visible")
                    assertTrue(
                        subWorldRect.y + subWorldRect.height <= scoreboardBottom + 0.01f,
                        "Subworld bar (${subWorldRect.y}..${subWorldRect.y + subWorldRect.height}) overlapped $seatCount-seat scoreboard bottom ($scoreboardBottom)",
                    )
                    val objRect = assertNotNull(hudOverlay.screenTextOverlay.lastPlacedRectsForTest["obj:obj_main"])
                    val lowestTopChromeY = minOf(scoreboardBottom, subWorldRect.y)
                    assertTrue(
                        objRect.y + objRect.height <= lowestTopChromeY - 4f,
                        "V01 failed for $seatCount seats: objective top (${objRect.y + objRect.height}) overlapped top-left chrome bottom ($lowestTopChromeY)",
                    )

                    // V02: Bottom-left message feed bottomClearanceY must clear BOTH open chart AND open director drawer!
                    val chartBounds = hudReplayChartOverlay.panelBoundsForTest()
                    val drawerBounds = hudReplayDirectorDrawer.panelBoundsForTest()
                    val highestBottomFloatingTop = maxOf(
                        hudReplayBar.barTopY,
                        chartBounds.y + chartBounds.height,
                        drawerBounds.y + drawerBounds.height,
                    )
                    assertTrue(chartBounds.height > 0f && drawerBounds.height > 0f)
                    assertTrue(
                        messageFeedOverlay.bottomClearanceYForTest >= highestBottomFloatingTop + 6f,
                        "V02 failed: feed bottom (${messageFeedOverlay.bottomClearanceYForTest}) < floating overlay top ($highestBottomFloatingTop)",
                    )

                    // Paused replay must suppress the center pause modal without hiding top bar, spectator scoreboard,
                    // multi-world switch bar, or top-left objectives!
                    clock.setPaused(true)
                    hudOverlay.screenTextOverlay.lastPlacedRectsForTest.clear()
                    withHeadlessGdx {
                        coordinator.updateHud(
                            stage = stage,
                            stageWidth = 1280f,
                            stageHeight = 720f,
                            paused = false,
                            generation = 1L,
                            current = session,
                            graphics = null,
                            scriptedCamera = null,
                            stepClock = clock,
                            lastPacingFrame = OfflinePacingFrame(0, 0.0),
                            lastFrameMs = 16.6f,
                            maxFrameMsWindow = 16.6f,
                            lastCursorWorld = null,
                            activeMapId = "dual_front",
                            hudMenuOpen = false,
                            inMatchSettingsOpen = false,
                            commandConsoleOpen = false,
                            commandPickError = null,
                            debugLayerState = HudDebugLayerState(),
                            joystickActive = false,
                            hudOverlay = hudOverlay,
                            hudActionPanel = hudActionPanel,
                            hudGroupBar = hudGroupBar,
                            hudDebugOverlay = hudDebugOverlay,
                            hudConsole = hudConsole,
                            messageFeedOverlay = messageFeedOverlay,
                            settlementOverlay = settlementOverlay,
                            minimapActor = minimapActor,
                            cameraJoystickArea = joystickActor,
                            mapInput = mapInput,
                            settingsActor = null,
                            onCloseCommandConsole = {},
                            hudSubWorldBar = hudSubWorldBar,
                            hudReplayBar = hudReplayBar,
                            hudReplayChartOverlay = hudReplayChartOverlay,
                            replayChartOpen = true,
                            hudReplayDirectorDrawer = hudReplayDirectorDrawer,
                            directorController = directorController,
                        )
                    }
                    val pausedActions = hudOverlay.drawnActions().map { it.actionId }
                    assertFalse("pause-resume" in pausedActions, "Paused replay must not expose center pause-modal resume button: $pausedActions")
                    assertTrue("spectator-scoreboard-toggle" in pausedActions, "Paused replay must keep spectator scoreboard visible: $pausedActions")
                    assertTrue(hudSubWorldBar.isVisible && hudSubWorldBar.barBoundsForTest().height > 0f, "Paused replay must keep sub-world bar visible")
                    hudOverlay.screenTextOverlay.sync(
                        objectives = listOf(
                            ObjectiveEntry("obj_main", ObjectiveStatus.ACTIVE, "摧毁敌方指挥中心", RichTextParser.parseLenient("摧毁敌方指挥中心")),
                        ),
                        screenTexts = listOf(
                            ScreenTextObservation("tl_note", ScreenTextAnchor.TOP_LEFT, "子图状态：正常", RichTextParser.parseLenient("子图状态：正常"), null),
                        ),
                    )
                    noopBatch.begin()
                    hudOverlay.draw(noopBatch, 1f)
                    noopBatch.end()
                    val pausedScoreboardBottom = assertNotNull(hudOverlay.spectatorScoreboardBottomY, "Paused replay scoreboard must stay active")
                    val pausedSubWorldRect = hudSubWorldBar.barBoundsForTest()
                    val pausedObjRect = assertNotNull(hudOverlay.screenTextOverlay.lastPlacedRectsForTest["obj:obj_main"], "Paused replay must keep drawing top-left objective")
                    assertTrue(
                        pausedObjRect.y + pausedObjRect.height <= minOf(pausedScoreboardBottom, pausedSubWorldRect.y) - 4f,
                        "Paused replay objective (${pausedObjRect.y + pausedObjRect.height}) overlapped top-left chrome for $seatCount seats",
                    )
                }
            }
        } finally {
            stage.dispose()
            skin.dispose()
            font.dispose()
        }
    }

    @Test
    fun `V03 V04 V05 tactical banner avoids world landmarks, action scroll snaps to complete rows, and settlement duration matches 60-step timeline with inset cross markers`() {
        val (skin, font, _) = stubStageAndFont()
        try {
            // V03: Active tactical banner rect reserves top-center space so WorldTextOverlayRenderer avoids overlap across zooms
            val banner = HudTacticalBannerOverlay()
            val feedState = MatchMessageStreamState()
            banner.sync(
                deltaSeconds = 0.016f,
                messages = listOf(
                    AuthoritativeMessageObservation(
                        messageId = 1L,
                        stepIndex = 10L,
                        channel = MatchMessageChannel.BANNER,
                        text = "西翼战区已解锁",
                        durationTicks = 300,
                        spans = RichTextParser.parseLenient("西翼战区已解锁"),
                    ),
                ),
                objectives = emptyList(),
                messageStreamState = feedState,
                sessionIdentity = 1,
            )
            banner.sync(
                deltaSeconds = 0.25f,
                messages = emptyList(),
                objectives = emptyList(),
                messageStreamState = feedState,
                sessionIdentity = 1,
            )
            val reserved = assertNotNull(
                banner.computeActiveBannerRect(
                    bodyFont = font,
                    boldFont = font,
                    stageWidth = 1280f,
                    stageHeight = 720f,
                    safeInsets = DisplaySafeInsets.ZERO,
                    isMultiWorld = false,
                ),
            )
            val worldRenderer = WorldTextOverlayRenderer()
            val batch = HeadlessNoOpBatch()
            for (zoom in listOf(0.8, 1.0, 1.4)) {
                val proj = MapProjection(2000.0, 2000.0, MapArea(0.0, 0.0, 1048.0, 720.0), fillViewport = true, overscrollFence = true)
                proj.centerBattlefieldOn(Position(1000.0, 1000.0))
                if (abs(zoom - 1.0) > 1e-6) {
                    proj.setCamera(Position(1000.0, 1000.0), zoom)
                }
                val bannerCenterWorld = assertNotNull(proj.toWorld(reserved.x + reserved.width * 0.5, reserved.y + reserved.height * 0.5))
                val landmark = WorldTextObservation(
                    id = "west_conveyor",
                    position = bannerCenterWorld,
                    text = "西翼传送带",
                    spans = RichTextParser.parseLenient("西翼传送带"),
                    visibility = WorldTextVisibility.ALWAYS,
                    colorRgb = 0x5CE0E8,
                    scale = 1.0,
                    offsetY = 0.0,
                )
                batch.begin()
                worldRenderer.draw(
                    batch = batch,
                    white = skin.getRegion("white"),
                    bodyFont = font,
                    boldFont = font,
                    projection = proj,
                    theme = UiTheme.DEFAULT,
                    worldTexts = listOf(landmark),
                    battlefieldWidth = 1280f,
                    battlefieldHeight = 720f,
                    reservedHudRect = reserved,
                )
                batch.end()
                val drawn = assertNotNull(worldRenderer.lastDrawnBoundsForTest["west_conveyor"])
                assertFalse(
                    drawn.overlaps(reserved),
                    "V03 failed at zoom=$zoom: world landmark $drawn overlapped tactical banner $reserved",
                )
                assertTrue(
                    drawn.y >= 4f && drawn.y + drawn.height <= 720f - 4f,
                    "V03 failed at zoom=$zoom: shifted world landmark $drawn clipped top/bottom battlefield edge",
                )
            }

            // V04: Exclusive action scroll height snaps to complete rows at 720p and 1.25x UI scale (zero half-sliced bottom row!)
            for (availH in listOf(201f, 185f, 145f, 120f)) {
                val grid = HudActionGridLayout.computeExclusiveGrid(
                    slotCount = 0,
                    keyCount = 12,
                    anchorWidth = 212f,
                    availForScroll = availH,
                    touchControls = false,
                )
                assertTrue(grid.needsScroll)
                val visibleBottomY = grid.gridContentHeight - grid.scrollHeight
                for (kb in grid.keyBounds) {
                    val fullyInside = kb.y >= visibleBottomY - 0.01f && kb.y + kb.height <= grid.gridContentHeight + 0.01f
                    val fullyOutside = kb.y + kb.height <= visibleBottomY + 0.01f
                    assertTrue(
                        fullyInside || fullyOutside,
                        "V04 failed for availForScroll=$availH (scrollH=${grid.scrollHeight}): key $kb was partially sliced at visibleBottomY=$visibleBottomY",
                    )
                }
            }

            // V05: Settlement header match duration converts 920 steps at 60 steps/sec -> "00:15" (matching chart X-axis),
            // and elimination cross markers at right/bottom plot boundaries stay strictly inside plotRect!
            buildMultiWorldReplaySession(seatCount = 2, totalSteps = 921).use { session ->
                val outcome = MatchOutcomeObservation(
                    winMode = MatchWinMode.ELIMINATION,
                    kind = MatchOutcomeKind.TEAM_VICTORY,
                    winningTeamId = "1",
                    winningPlayerIds = setOf("p1"),
                    finishedAtStep = 920L,
                    finishedAtTime = 920.0,
                    playerStats = emptyList(),
                )
                assertEquals(
                    "00:15",
                    SettlementReportFormatting.formatMatchDurationMmSs(session, outcome),
                    "V05 failed: 920 simulation ticks at 60 Hz must format as 00:15, not 15:20",
                )

                val chart = withHeadlessGdx {
                    MatchTimelineChartPanel(
                        skin = skin,
                        fontsProvider = { null },
                        fallbackFontProvider = { font },
                        embedded = false,
                    )
                }
                chart.updateFloatingOverlay(
                    visible = true,
                    session = session,
                    sidebarLeft = 1048f,
                    replayBarTopY = 56f,
                    stageHeight = 720f,
                    safeInsets = DisplaySafeInsets.ZERO,
                    lang = UiLanguage.ZH,
                )
                val plot = chart.plotRectForTest()
                assertTrue(plot.width > 100f && plot.height > 60f)
                // Verify both left-most (minStep), right-most (maxStep = 920), bottom (0), and top (yMax) marker extents fit inside plotRect!
                val crossOuterRadius = MatchTimelineChartPanel.ELIMINATION_CROSS_RADIUS + 1.0f
                for (step in listOf(0L, 920L)) {
                    for (v in listOf(0L, 10_000L)) {
                        val pt = chart.projectPlotPointForTest(step, minStep = 0L, maxStep = 920L, value = v, yMax = 10_000L)
                        assertTrue(
                            pt.first - crossOuterRadius >= plot.x + 0.5f &&
                                pt.first + crossOuterRadius <= plot.x + plot.width - 0.5f &&
                                pt.second - crossOuterRadius >= plot.y + 0.5f &&
                                pt.second + crossOuterRadius <= plot.y + plot.height - 0.5f,
                            "V05 failed: marker at step=$step val=$v projected to $pt protruding outside plotRect=$plot",
                        )
                    }
                }
            }
        } finally {
            skin.dispose()
            font.dispose()
        }
    }

    @Test
    fun `V03a V03b world landmarks clamp inside battlefield safe zone avoiding right sidebar banner and selected unit health bars`() {
        val (skin, font, _) = stubStageAndFont()
        try {
            val worldRenderer = WorldTextOverlayRenderer()
            val batch = HeadlessNoOpBatch()

            // 1) V03a: Landmark near right sidebar / credits bar boundary (sidebarLeft = 1040 in 1280x720, and 1.15x UI scale)
            for ((stageW, stageH, rightInset) in listOf(
                Triple(1280f, 720f, 240.0),
                Triple(1113f, 626f, 240.0),
            )) {
                val sidebarLeft = stageW - rightInset.toFloat()
                val proj = MapProjection(2000.0, 2000.0, MapArea(0.0, 0.0, stageW.toDouble(), stageH.toDouble()), fillViewport = true, overscrollFence = true)
                proj.updateViewportMetrics(stageW.toDouble(), stageH.toDouble(), rightInset = rightInset)
                proj.setCamera(Position(1000.0, 1000.0), 1.5)

                val eastAnchorWorld = assertNotNull(proj.toWorld((sidebarLeft - 4f).toDouble(), (stageH - 198f).toDouble()))
                val leftEdgeWorld = assertNotNull(proj.toWorld(10.0, 300.0))
                val landmarks = listOf(
                    WorldTextObservation(
                        id = "sign_portal_east",
                        position = eastAnchorWorld,
                        text = "东翼掩体出口",
                        spans = RichTextParser.parseLenient("[gold]东翼掩体出口"),
                        visibility = WorldTextVisibility.ALWAYS,
                        colorRgb = 0xE6B84D,
                        scale = 1.0,
                        offsetY = 0.0,
                    ),
                    WorldTextObservation(
                        id = "sign_west_edge",
                        position = leftEdgeWorld,
                        text = "西侧前哨边界站",
                        spans = RichTextParser.parseLenient("西侧前哨边界站"),
                        visibility = WorldTextVisibility.ALWAYS,
                        colorRgb = 0x5CE0E8,
                        scale = 1.0,
                        offsetY = 0.0,
                    ),
                )
                val creditsRect = com.badlogic.gdx.math.Rectangle(sidebarLeft, stageH - 218f, rightInset.toFloat(), 38f)
                val minimapRect = com.badlogic.gdx.math.Rectangle(sidebarLeft, stageH - 180f, rightInset.toFloat(), 180f)
                val safeBounds = com.badlogic.gdx.math.Rectangle(6f, 6f, sidebarLeft - 12f, stageH - 12f)
                batch.begin()
                worldRenderer.draw(
                    batch = batch,
                    white = skin.getRegion("white"),
                    bodyFont = font,
                    boldFont = font,
                    projection = proj,
                    theme = UiTheme.DEFAULT,
                    worldTexts = landmarks,
                    battlefieldWidth = stageW,
                    battlefieldHeight = stageH,
                    safeBattlefieldBounds = safeBounds,
                    hudObstacleRects = listOf(creditsRect, minimapRect),
                )
                batch.end()
                val eastBox = assertNotNull(worldRenderer.lastDrawnBoundsForTest["sign_portal_east"])
                assertTrue(
                    eastBox.x >= safeBounds.x && eastBox.x + eastBox.width <= sidebarLeft - 4f,
                    "V03a failed at stageW=$stageW: east landmark $eastBox protruded into right sidebar (>= $sidebarLeft)",
                )
                assertFalse(eastBox.overlaps(creditsRect), "V03a failed: east landmark $eastBox overlapped credits bar $creditsRect")
                assertFalse(eastBox.overlaps(minimapRect), "V03a failed: east landmark $eastBox overlapped minimap $minimapRect")

                val westBox = assertNotNull(worldRenderer.lastDrawnBoundsForTest["sign_west_edge"])
                assertTrue(
                    westBox.x >= safeBounds.x && westBox.x + westBox.width <= sidebarLeft - 4f,
                    "V03a failed at stageW=$stageW: west edge landmark $westBox clipped outside safe battlefield",
                )
            }

            // 2) V03b: Simultaneous top tactical banner + top-left HUD + selected builder (selection ring + overhead health bar) right below banner!
            for ((stageW, stageH) in listOf(1280f to 720f, 1113f to 626f)) {
                val sidebarLeft = stageW - 240f
                val proj = MapProjection(2000.0, 2000.0, MapArea(0.0, 0.0, stageW.toDouble(), stageH.toDouble()), fillViewport = true, overscrollFence = true)
                proj.updateViewportMetrics(stageW.toDouble(), stageH.toDouble(), rightInset = 240.0)
                proj.setCamera(Position(1000.0, 1000.0), 1.75)

                val safeBounds = com.badlogic.gdx.math.Rectangle(6f, 6f, sidebarLeft - 12f, stageH - 12f)
                val topLeftHud = com.badlogic.gdx.math.Rectangle(8f, stageH - 104f, 280f, 96f)
                val bannerRect = com.badlogic.gdx.math.Rectangle(245f, stageH - 168f, 540f, 168f)
                // Selected builder + green selection circle + overhead health bar directly below banner where simple downward flip used to land!
                val selectedBuilderBox = com.badlogic.gdx.math.Rectangle(346f, stageH - 228f, 58f, 56f)
                val anchorWorld = assertNotNull(proj.toWorld(412.0, (stageH - 96f).toDouble()))
                val westPortal = WorldTextObservation(
                    id = "sign_portal_west",
                    position = anchorWorld,
                    text = "西翼传送带 <-> 地下掩体",
                    spans = RichTextParser.parseLenient("[cyan]西翼传送带 <-> 地下掩体"),
                    visibility = WorldTextVisibility.ALWAYS,
                    colorRgb = 0x5CE0E8,
                    scale = 1.0,
                    offsetY = 0.0,
                )
                batch.begin()
                worldRenderer.draw(
                    batch = batch,
                    white = skin.getRegion("white"),
                    bodyFont = font,
                    boldFont = font,
                    projection = proj,
                    theme = UiTheme.DEFAULT,
                    worldTexts = listOf(westPortal),
                    battlefieldWidth = stageW,
                    battlefieldHeight = stageH,
                    reservedHudRect = bannerRect,
                    safeBattlefieldBounds = safeBounds,
                    hudObstacleRects = listOf(topLeftHud),
                    unitObstacleRects = listOf(selectedBuilderBox),
                )
                batch.end()
                val placed = assertNotNull(worldRenderer.lastDrawnBoundsForTest["sign_portal_west"])
                assertTrue(
                    placed.x >= safeBounds.x &&
                        placed.x + placed.width <= safeBounds.x + safeBounds.width &&
                        placed.y >= safeBounds.y &&
                        placed.y + placed.height <= safeBounds.y + safeBounds.height,
                    "V03b failed at stageW=$stageW: landmark $placed escaped safeBounds $safeBounds",
                )
                assertFalse(placed.overlaps(bannerRect), "V03b failed: landmark $placed overlapped tactical banner $bannerRect")
                assertFalse(placed.overlaps(topLeftHud), "V03b failed: landmark $placed overlapped top-left HUD $topLeftHud")
                assertFalse(
                    placed.overlaps(selectedBuilderBox),
                    "V03b failed at stageW=$stageW: landmark $placed overlapped selected builder & health bar $selectedBuilderBox",
                )
            }

            // 3) V03c: TOP_CENTER counter panel avoids full selected-builder health bar outer border at BOTH 720p (1.0x) & 1.15x UI scale!
            val screenTextOverlay = HudScreenTextOverlay()
            for ((stageW, stageH, bannerOffset, unitHealthRect) in listOf(
                // 720p (1.0x stage = 1280x720)
                listOf(1280f, 720f, 44f, com.badlogic.gdx.math.Rectangle(344f, 540f, 58f, 54f)),
                // 1.15x UI scale (stage = 1113.04 x 626.09) where nominal TOP_CENTER bottom-left grazed health bar right tip
                listOf(1113.04f, 626.09f, 44f, com.badlogic.gdx.math.Rectangle(296f, 428f, 54f, 52f)),
            )) {
                val sw = stageW as Float
                val sh = stageH as Float
                val bo = bannerOffset as Float
                val uRect = unitHealthRect as com.badlogic.gdx.math.Rectangle
                screenTextOverlay.reset()
                screenTextOverlay.sync(
                    objectives = listOf(
                        ObjectiveEntry("obj_west", ObjectiveStatus.ACTIVE, "经西翼传送带进入地下掩体", RichTextParser.parseLenient("经西翼传送带进入地下掩体")),
                    ),
                    screenTexts = listOf(
                        ScreenTextObservation(
                            id = "dual_front_counter",
                            anchor = ScreenTextAnchor.TOP_CENTER,
                            text = "双界前线 · 跨图传送计数: 0",
                            spans = RichTextParser.parseLenient("双界前线 · 跨图传送计数: 0"),
                            colorRgb = 0x5CE0E8,
                        ),
                    ),
                )
                screenTextOverlay.beginBattlefieldObstacleSync()
                screenTextOverlay.addBattlefieldObstacleStage(uRect.x, uRect.y, uRect.width, uRect.height)
                batch.begin()
                screenTextOverlay.draw(
                    batch = batch,
                    white = skin.getRegion("white"),
                    bodyFont = font,
                    boldFont = font,
                    theme = UiTheme.DEFAULT,
                    stageWidth = sw,
                    stageHeight = sh,
                    safeInsets = DisplaySafeInsets.ZERO,
                    isMultiWorld = true,
                    activeBannerHeightOffset = bo,
                    parentAlpha = 1f,
                )
                batch.end()
                val counterRect = assertNotNull(screenTextOverlay.lastPlacedRectsForTest["scr:dual_front_counter"])
                val objRect = assertNotNull(screenTextOverlay.lastPlacedRectsForTest["obj:obj_west"])
                assertFalse(
                    counterRect.overlaps(uRect),
                    "V03c failed at stage=${sw}x$sh: TOP_CENTER counter $counterRect overlapped selected unit/health bar $uRect",
                )
                assertFalse(
                    counterRect.overlaps(objRect),
                    "V03c failed at stage=${sw}x$sh: TOP_CENTER counter $counterRect overlapped TOP_LEFT objective $objRect",
                )
                val sidebarLeft = sw - UiTokens.SIDEBAR_WIDTH.coerceAtMost(sw * 0.34f)
                assertTrue(
                    counterRect.x >= 14f && counterRect.x + counterRect.width <= sidebarLeft - 14f,
                    "V03c failed at stage=${sw}x$sh: TOP_CENTER counter $counterRect escaped battlefield clearance [14, ${sidebarLeft - 14f}]",
                )
            }

            // 4) A04: Bottom replay bar 300px below anchor MUST NOT hijack Priority-1 UP placement; landmark stays closely paired to anchor!
            val projA04 = MapProjection(2000.0, 2000.0, MapArea(0.0, 0.0, 1280.0, 720.0), fillViewport = true, overscrollFence = true)
            projA04.updateViewportMetrics(1280.0, 720.0, rightInset = 240.0)
            projA04.setCamera(Position(1000.0, 1000.0), 1.0)
            val safeA04 = com.badlogic.gdx.math.Rectangle(6f, 6f, 1028f, 708f)
            val topObjA04 = com.badlogic.gdx.math.Rectangle(14f, 520f, 220f, 34f)
            val bottomReplayBarA04 = com.badlogic.gdx.math.Rectangle(0f, 0f, 1040f, 76f)
            val westAnchorWorld = assertNotNull(projA04.toWorld(270.0, 500.0))
            val westSignA04 = WorldTextObservation(
                id = "sign_west_a04",
                position = westAnchorWorld,
                text = "西翼传送带 <-> 地下掩体",
                spans = RichTextParser.parseLenient("西翼传送带 <-> 地下掩体"),
                visibility = WorldTextVisibility.ALWAYS,
                colorRgb = 0x5CE0E8,
                scale = 1.0,
                offsetY = 18.0,
            )
            batch.begin()
            worldRenderer.draw(
                batch = batch,
                white = skin.getRegion("white"),
                bodyFont = font,
                boldFont = font,
                projection = projA04,
                theme = UiTheme.DEFAULT,
                worldTexts = listOf(westSignA04),
                battlefieldWidth = 1280f,
                battlefieldHeight = 720f,
                safeBattlefieldBounds = safeA04,
                hudObstacleRects = listOf(topObjA04, bottomReplayBarA04),
            )
            batch.end()
            val placedA04 = assertNotNull(worldRenderer.lastDrawnBoundsForTest["sign_west_a04"])
            val anchorScreenX = projA04.x(westAnchorWorld.x)
            val anchorScreenY = projA04.y(westAnchorWorld.y)
            val nearX = anchorScreenX.coerceIn(placedA04.x, placedA04.x + placedA04.width)
            val nearY = anchorScreenY.coerceIn(placedA04.y, placedA04.y + placedA04.height)
            val edgeDist = kotlin.math.hypot(anchorScreenX - nearX, anchorScreenY - nearY)
            assertTrue(
                edgeDist <= 48f,
                "A04 failed: landmark $placedA04 drifted ${edgeDist}px from anchor ($anchorScreenX,$anchorScreenY) instead of staying tightly paired",
            )
            assertFalse(placedA04.overlaps(topObjA04))
            assertFalse(placedA04.overlaps(bottomReplayBarA04))

            // 5) B27 + A05: TOP_CENTER shifted horizontally must NEVER be overlapped by TOP_RIGHT (or any other anchor),
            //    and 500 dense selected-unit obstacles must stay pairwise collision-free in bounded linear time!
            val dummyLayout = RichTextRenderer.measure(RichTextParser.parseLenient("测试"), font, font, 1f)
            val b27Unit = com.badlogic.gdx.math.Rectangle(465f, 590f, 70f, 72f)
            val b27Placed = HudScreenTextOverlay.layoutItems(
                items = listOf(
                    HudScreenTextOverlay.MeasuredItem("scr:tc", ScreenTextAnchor.TOP_CENTER, false, null, null, 212f, 24f, dummyLayout),
                    HudScreenTextOverlay.MeasuredItem("scr:tr", ScreenTextAnchor.TOP_RIGHT, false, null, null, 340f, 24f, dummyLayout),
                ),
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = 0f,
                battlefieldObstacles = listOf(b27Unit),
            )
            val b27ByKey = b27Placed.associate { it.key to it.rect }
            val tcRect = assertNotNull(b27ByKey["scr:tc"])
            val trRect = assertNotNull(b27ByKey["scr:tr"])
            assertFalse(tcRect.overlaps(trRect), "B27 failed: TOP_CENTER $tcRect overlapped TOP_RIGHT $trRect")
            assertFalse(tcRect.overlaps(b27Unit), "B27 failed: TOP_CENTER $tcRect overlapped unit $b27Unit")
            assertFalse(trRect.overlaps(b27Unit), "B27 failed: TOP_RIGHT $trRect overlapped unit $b27Unit")

            // Multi-anchor 10-slot stress (both TOP_CENTER and TOP_RIGHT blocked by units at nominal spots)
            val multiObstacles = listOf(
                com.badlogic.gdx.math.Rectangle(465f, 590f, 70f, 72f),
                com.badlogic.gdx.math.Rectangle(820f, 595f, 80f, 65f),
                com.badlogic.gdx.math.Rectangle(480f, 340f, 90f, 60f),
            )
            val multiItems = listOf(
                HudScreenTextOverlay.MeasuredItem("obj:1", ScreenTextAnchor.TOP_LEFT, true, ObjectiveStatus.ACTIVE, null, 220f, 24f, dummyLayout),
                HudScreenTextOverlay.MeasuredItem("scr:tl2", ScreenTextAnchor.TOP_LEFT, false, null, null, 190f, 24f, dummyLayout),
                HudScreenTextOverlay.MeasuredItem("scr:tr1", ScreenTextAnchor.TOP_RIGHT, false, null, null, 300f, 24f, dummyLayout),
                HudScreenTextOverlay.MeasuredItem("scr:tr2", ScreenTextAnchor.TOP_RIGHT, false, null, null, 260f, 24f, dummyLayout),
                HudScreenTextOverlay.MeasuredItem("scr:tc1", ScreenTextAnchor.TOP_CENTER, false, null, null, 240f, 24f, dummyLayout),
                HudScreenTextOverlay.MeasuredItem("scr:tc2", ScreenTextAnchor.TOP_CENTER, false, null, null, 220f, 24f, dummyLayout),
                HudScreenTextOverlay.MeasuredItem("scr:c1", ScreenTextAnchor.CENTER, false, null, null, 260f, 28f, dummyLayout),
                HudScreenTextOverlay.MeasuredItem("scr:bc1", ScreenTextAnchor.BOTTOM_CENTER, false, null, null, 240f, 24f, dummyLayout),
            )
            val multiPlaced = HudScreenTextOverlay.layoutItems(
                items = multiItems,
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = 0f,
                battlefieldObstacles = multiObstacles,
            )
            assertEquals(multiItems.size, multiPlaced.size)
            for (i in multiPlaced.indices) {
                for (j in i + 1 until multiPlaced.size) {
                    assertFalse(
                        multiPlaced[i].rect.overlaps(multiPlaced[j].rect),
                        "Multi-anchor overlap between ${multiPlaced[i].key} (${multiPlaced[i].rect}) and ${multiPlaced[j].key} (${multiPlaced[j].rect})",
                    )
                }
                for (obs in multiObstacles) {
                    assertFalse(
                        multiPlaced[i].rect.overlaps(obs),
                        "Multi-anchor ${multiPlaced[i].key} (${multiPlaced[i].rect}) overlapped unit obstacle $obs",
                    )
                }
            }

            // A05: 500 dense + out-of-band selected units must complete cleanly in bounded time with zero overlap
            val dense500 = ArrayList<com.badlogic.gdx.math.Rectangle>(500)
            for (idx in 0 until 500) {
                val gx = (idx % 25) * 22f + (if (idx % 3 == 0) 1150f else 180f) // mix in-band cluster + out-of-band sidebar/offscreen
                val gy = (idx / 25) * 18f + 160f
                dense500.add(com.badlogic.gdx.math.Rectangle(gx, gy, 32f, 28f))
            }
            val densePlaced = HudScreenTextOverlay.layoutItems(
                items = multiItems.take(5),
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = 0f,
                battlefieldObstacles = dense500,
            )
            for (i in densePlaced.indices) {
                for (j in i + 1 until densePlaced.size) {
                    assertFalse(densePlaced[i].rect.overlaps(densePlaced[j].rect))
                }
            }

            // B27-R1 Counterexample A: BOTTOM_CENTER upward stack overflow must never intrude above topCenterStart
            // (active tactical banner / system top bar) and must escape horizontally inside [bottomStart, topCenterStart].
            val activeBannerRect = com.badlogic.gdx.math.Rectangle(320f, 594f, 400f, 42f)
            val bottomUnitCluster = com.badlogic.gdx.math.Rectangle(300f, 16f, 380f, 60f)
            val bottomOverflowItems = (1..8).map { idx ->
                HudScreenTextOverlay.MeasuredItem(
                    key = "scr:bc_$idx",
                    anchor = ScreenTextAnchor.BOTTOM_CENTER,
                    isObjective = false,
                    objectiveStatus = null,
                    accentRgb = 0x5CE0E8,
                    width = 320f,
                    height = 84f,
                    layout = dummyLayout,
                )
            }
            val bottomOverflowPlaced = HudScreenTextOverlay.layoutItems(
                items = bottomOverflowItems,
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = 50f, // topStart = 636 -> topCenterStart = 586
                battlefieldObstacles = listOf(activeBannerRect, bottomUnitCluster),
            )
            assertEquals(8, bottomOverflowPlaced.size)
            for (i in bottomOverflowPlaced.indices) {
                val r = bottomOverflowPlaced[i].rect
                assertTrue(r.y >= 16f - 0.01f, "BOTTOM_CENTER ${bottomOverflowPlaced[i].key} dropped below bottomStart: $r")
                assertTrue(
                    r.y + r.height <= 586f + 0.01f,
                    "BOTTOM_CENTER ${bottomOverflowPlaced[i].key} intruded above topCenterStart (586): $r",
                )
                assertFalse(r.overlaps(activeBannerRect), "BOTTOM_CENTER ${bottomOverflowPlaced[i].key} overlapped banner: $r")
                assertFalse(r.overlaps(bottomUnitCluster), "BOTTOM_CENTER ${bottomOverflowPlaced[i].key} overlapped bottom unit: $r")
                for (j in i + 1 until bottomOverflowPlaced.size) {
                    assertFalse(
                        r.overlaps(bottomOverflowPlaced[j].rect),
                        "BOTTOM_CENTER ${bottomOverflowPlaced[i].key} overlapped ${bottomOverflowPlaced[j].key}",
                    )
                }
            }

            // B27-R1 Counterexample B: TOP_LEFT compressed cursor (topLimit < bottomStart + h) must not under-filter
            // obstacles in [topLimit, bottomStart + h], and multi-item overflow must widen to full legal band.
            val trickyObstacle = com.badlogic.gdx.math.Rectangle(14f, 36f, 80f, 50f)
            val compressedTopLeft = HudScreenTextOverlay.layoutItems(
                items = listOf(
                    HudScreenTextOverlay.MeasuredItem(
                        key = "obj:compressed",
                        anchor = ScreenTextAnchor.TOP_LEFT,
                        isObjective = true,
                        objectiveStatus = ObjectiveStatus.ACTIVE,
                        accentRgb = null,
                        width = 220f,
                        height = 24f,
                        layout = dummyLayout,
                    ),
                ),
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = 0f,
                topLeftMaxTopY = 30f,
                battlefieldObstacles = listOf(trickyObstacle),
            )
            assertFalse(
                compressedTopLeft.single().rect.overlaps(trickyObstacle),
                "Compressed TOP_LEFT ${compressedTopLeft.single().rect} overlapped obstacle $trickyObstacle",
            )
            val tallTopLeftItems = (1..10).map { idx ->
                HudScreenTextOverlay.MeasuredItem(
                    key = "obj:tl_$idx",
                    anchor = ScreenTextAnchor.TOP_LEFT,
                    isObjective = true,
                    objectiveStatus = ObjectiveStatus.ACTIVE,
                    accentRgb = null,
                    width = 240f,
                    height = 68f,
                    layout = dummyLayout,
                )
            }
            val tallTopLeftPlaced = HudScreenTextOverlay.layoutItems(
                items = tallTopLeftItems,
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = 0f,
                battlefieldObstacles = listOf(trickyObstacle, com.badlogic.gdx.math.Rectangle(14f, 16f, 520f, 20f)),
            )
            for (i in tallTopLeftPlaced.indices) {
                val r = tallTopLeftPlaced[i].rect
                assertFalse(r.overlaps(trickyObstacle), "Tall TOP_LEFT #${i + 1} overlapped trickyObstacle: $r")
                for (j in i + 1 until tallTopLeftPlaced.size) {
                    assertFalse(r.overlaps(tallTopLeftPlaced[j].rect), "Tall TOP_LEFT #${i + 1} overlapped #${j + 1}")
                }
            }

            // 6) V03d: HudDebugOverlay exact pillBoundsStage (left rows incl. 'fog off' + LEGEND + right column)
            //    must keep both HudTacticalBannerOverlay and HudScreenTextOverlay 100% collision-free!
            val dbgOverlay = HudDebugOverlay(
                skin = skin,
                touchControlsProvider = { false },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onToggleBoxes = {},
                onToggleRoutes = {},
                onToggleGrid = {},
            )
            dbgOverlay.update(
                stageWidth = 1280f,
                stageHeight = 720f,
                systemBarBottomY = 684f,
                snap = HudDebugOverlaySnapshot(
                    leftLines = listOf(
                        "RustedWarfare-Reforge dev · development",
                        "Windows 11..0.0 (amd64) · Desktop PC · Intel64 Fam..nuineIntel",
                        "fps 81 · frame 1.7 ms (max 25.4)",
                        "sim step 22 · rate 1× · actual --× · backlog 0",
                        "map Dual Front Transfer · 48×32 tiles · fog off",
                        "camera 285, 220 · zoom 1.85",
                        "cursor world -- · tile -- · --",
                        "units visible 6 / 6 · projectiles 1",
                        "layers [B] boxes ON · [R] routes ON · [D] details off · [G] grid off",
                        "LEGEND",
                    ),
                    rightLines = listOf(
                        "selected sandbox:p1:11:2 · builder · p1",
                        "pos 185.0, 295.0 · heading 0.0° · speed 0.00",
                        "state idle · cmd idle",
                        "shape circle r 10.0 · coarse r 10.0 · mass 3000",
                        "contacts 0 · buffer 0",
                        "route 0 nodes · remaining 0.0 · target --",
                    ),
                    stacked = false,
                    showBoxes = true,
                    showRoutes = true,
                    showDetails = false,
                    showGrid = false,
                ),
            )
            assertEquals(16, dbgOverlay.pillBoundsStage.size, "10 left pills + 6 right pills must all be recorded")
            val bannerV03d = HudTacticalBannerOverlay()
            bannerV03d.sync(
                deltaSeconds = 0.3f,
                messages = listOf(
                    com.rustedwarfare.reforge.core.sim.AuthoritativeMessageObservation(
                        messageId = 1L,
                        stepIndex = 1L,
                        channel = com.rustedwarfare.reforge.core.sim.MatchMessageChannel.BANNER,
                        text = "双界前线: 穿越西翼传送带经地下掩体奇袭敌后!",
                        durationTicks = 240,
                        spans = RichTextParser.parseLenient("双界前线: 穿越西翼传送带经地下掩体奇袭敌后!"),
                    ),
                ),
                objectives = emptyList(),
            )
            bannerV03d.sync(deltaSeconds = 0.25f, messages = emptyList(), objectives = emptyList())
            bannerV03d.beginObstacleSync()
            screenTextOverlay.reset()
            screenTextOverlay.sync(
                objectives = listOf(
                    ObjectiveEntry("obj_west", ObjectiveStatus.ACTIVE, "经西翼传送带进入地下掩体", RichTextParser.parseLenient("经西翼传送带进入地下掩体")),
                ),
                screenTexts = listOf(
                    ScreenTextObservation(
                        id = "dual_front_counter",
                        anchor = ScreenTextAnchor.TOP_CENTER,
                        text = "双界前线 · 跨图传送计数: 0",
                        spans = RichTextParser.parseLenient("双界前线 · 跨图传送计数: 0"),
                        colorRgb = 0x5CE0E8,
                    ),
                ),
            )
            screenTextOverlay.beginBattlefieldObstacleSync()
            for (pill in dbgOverlay.pillBoundsStage) {
                bannerV03d.addObstacleStage(pill.x, pill.y, pill.width, pill.height)
                screenTextOverlay.addBattlefieldObstacleStage(pill.x, pill.y, pill.width, pill.height)
            }
            batch.begin()
            val v03dOffset = bannerV03d.draw(
                batch = batch,
                white = skin.getRegion("white"),
                bodyFont = font,
                boldFont = font,
                theme = UiTheme.DEFAULT,
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                parentAlpha = 1f,
            )
            assertTrue(bannerV03d.hasPlacedBannerForTest)
            val placedBannerV03d = com.badlogic.gdx.math.Rectangle(bannerV03d.lastPlacedRectForTest)
            screenTextOverlay.addBattlefieldObstacleStage(placedBannerV03d.x, placedBannerV03d.y, placedBannerV03d.width, placedBannerV03d.height)
            screenTextOverlay.draw(
                batch = batch,
                white = skin.getRegion("white"),
                bodyFont = font,
                boldFont = font,
                theme = UiTheme.DEFAULT,
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = v03dOffset,
                parentAlpha = 1f,
                topLeftMaxTopY = dbgOverlay.leftColumnBottomY - 8f,
            )
            batch.end()
            val placedCounterV03d = assertNotNull(screenTextOverlay.lastPlacedRectsForTest["scr:dual_front_counter"])
            val placedObjV03d = assertNotNull(screenTextOverlay.lastPlacedRectsForTest["obj:obj_west"])
            assertFalse(placedCounterV03d.overlaps(placedBannerV03d), "V03d counter overlapped banner")
            assertFalse(placedCounterV03d.overlaps(placedObjV03d), "V03d counter overlapped objective")
            for ((pIdx, pill) in dbgOverlay.pillBoundsStage.withIndex()) {
                assertFalse(placedBannerV03d.overlaps(pill), "V03d banner $placedBannerV03d overlapped debug pill #$pIdx $pill")
                assertFalse(placedCounterV03d.overlaps(pill), "V03d counter $placedCounterV03d overlapped debug pill #$pIdx $pill")
                assertFalse(placedObjV03d.overlaps(pill), "V03d objective $placedObjV03d overlapped debug pill #$pIdx $pill")
            }

            // A05-Banner: 500 dense units + 16 F3 debug pills on HudTacticalBannerOverlay must also converge cleanly
            bannerV03d.beginObstacleSync()
            for (pill in dbgOverlay.pillBoundsStage) {
                bannerV03d.addObstacleStage(pill.x, pill.y, pill.width, pill.height)
            }
            for (u in dense500) {
                bannerV03d.addObstacleStage(u.x, u.y, u.width, u.height)
            }
            batch.begin()
            bannerV03d.draw(
                batch = batch,
                white = skin.getRegion("white"),
                bodyFont = font,
                boldFont = font,
                theme = UiTheme.DEFAULT,
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                parentAlpha = 1f,
            )
            batch.end()
            val denseBannerRect = com.badlogic.gdx.math.Rectangle(bannerV03d.lastPlacedRectForTest)
            for ((pIdx, pill) in dbgOverlay.pillBoundsStage.withIndex()) {
                assertFalse(denseBannerRect.overlaps(pill), "A05 banner $denseBannerRect overlapped debug pill #$pIdx $pill")
            }
            for ((uIdx, u) in dense500.withIndex()) {
                assertFalse(denseBannerRect.overlaps(u), "A05 banner $denseBannerRect overlapped unit #$uIdx $u")
            }

            // 7) R5-B27 Input 1 & Input 2 + A05 separated 500-grid:
            //    Multi-column unit selections connected along a bottom row must NEVER collapse interior corridors
            //    or fall back onto colliding nominal coordinates (across arbitrary obstacle orderings).
            val r5CounterObs = ArrayList<com.badlogic.gdx.math.Rectangle>(34)
            for (i in 0 until 10) {
                r5CounterObs.add(com.badlogic.gdx.math.Rectangle(185f + 68f * i, 16f, 67f, 68f))
            }
            for (j in 1..8) {
                for (cx in intArrayOf(185, 525, 797)) {
                    r5CounterObs.add(com.badlogic.gdx.math.Rectangle(cx.toFloat(), 16f + 70f * j, 67f, 68f))
                }
            }
            val r5Shuffled1 = ArrayList(r5CounterObs).also { java.util.Collections.shuffle(it, java.util.Random(42L)) }
            for ((variant, obsSeq) in listOf("original" to r5CounterObs, "reversed" to r5CounterObs.asReversed(), "shuffled" to r5Shuffled1)) {
                val placedR5 = HudScreenTextOverlay.layoutItems(
                    items = listOf(
                        HudScreenTextOverlay.MeasuredItem("scr:r5_tc", ScreenTextAnchor.TOP_CENTER, false, null, null, 212f, 24f, dummyLayout),
                    ),
                    stageWidth = 1280f,
                    stageHeight = 720f,
                    safeInsets = DisplaySafeInsets.ZERO,
                    isMultiWorld = true,
                    activeBannerHeightOffset = 0f,
                    battlefieldObstacles = obsSeq,
                ).single().rect
                assertTrue(
                    placedR5.x >= 14f - 0.01f && placedR5.x + placedR5.width <= 1034f + 0.01f &&
                        placedR5.y >= 16f - 0.01f && placedR5.y + placedR5.height <= 644f + 0.01f,
                    "R5-B27 counter ($variant) out of legal bounds: $placedR5",
                )
                for ((oIdx, obs) in obsSeq.withIndex()) {
                    val padded = com.badlogic.gdx.math.Rectangle(obs.x - 3.99f, obs.y - 3.99f, obs.width + 7.98f, obs.height + 7.98f)
                    assertFalse(
                        placedR5.overlaps(padded),
                        "R5-B27 counter ($variant) $placedR5 overlapped/violated clearance of obstacle #$oIdx $obs",
                    )
                }
            }

            val r5BannerObs = ArrayList<com.badlogic.gdx.math.Rectangle>(24)
            for (i in 0 until 8) {
                r5BannerObs.add(com.badlogic.gdx.math.Rectangle(300f + 70f * i, 16f, 67f, 68f))
            }
            for (j in 1..8) {
                for (cx in intArrayOf(300, 790)) {
                    r5BannerObs.add(com.badlogic.gdx.math.Rectangle(cx.toFloat(), 16f + 70f * j, 67f, 68f))
                }
            }
            val r5Shuffled2 = ArrayList(r5BannerObs).also { java.util.Collections.shuffle(it, java.util.Random(99L)) }
            for ((variant, obsSeq) in listOf("original" to r5BannerObs, "reversed" to r5BannerObs.asReversed(), "shuffled" to r5Shuffled2)) {
                val rectR5Banner = assertNotNull(
                    bannerV03d.computeActiveBannerRect(
                        bodyFont = font,
                        boldFont = font,
                        stageWidth = 1280f,
                        stageHeight = 720f,
                        safeInsets = DisplaySafeInsets.ZERO,
                        isMultiWorld = true,
                        fullWidthCinema = false,
                        obstacles = obsSeq,
                    ),
                )
                assertTrue(
                    rectR5Banner.x >= 14f - 0.01f && rectR5Banner.x + rectR5Banner.width <= 1034f + 0.01f &&
                        rectR5Banner.y >= 16f - 0.01f && rectR5Banner.y + rectR5Banner.height <= 648f + 0.01f,
                    "R5-B27 banner ($variant) out of legal bounds: $rectR5Banner",
                )
                for ((oIdx, obs) in obsSeq.withIndex()) {
                    val padded = com.badlogic.gdx.math.Rectangle(obs.x - 3.99f, obs.y - 3.99f, obs.width + 7.98f, obs.height + 7.98f)
                    assertFalse(
                        rectR5Banner.overlaps(padded),
                        "R5-B27 banner ($variant) $rectR5Banner overlapped/violated clearance of obstacle #$oIdx $obs",
                    )
                }
            }

            // R5-A05: Separated 500-box grid (spacing 12px x 11px > 8px merge margin) + 500 random staggered boxes
            // must complete in O(K log K) operations (<< 100,000 vs 20,831,920 cubic comparisons) AND find exact carved pocket!
            val r5SepGrid500 = ArrayList<com.badlogic.gdx.math.Rectangle>(500)
            for (i in 0 until 500) {
                r5SepGrid500.add(com.badlogic.gdx.math.Rectangle(14f + 36f * (i % 28), 16f + 35f * (i / 28), 24f, 24f))
            }
            HudScreenTextOverlay.layoutItems(
                items = listOf(
                    HudScreenTextOverlay.MeasuredItem("scr:a05_full", ScreenTextAnchor.TOP_CENTER, false, null, null, 212f, 24f, dummyLayout),
                ),
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = 0f,
                battlefieldObstacles = r5SepGrid500,
            )
            assertTrue(
                HudScreenTextOverlay.lastSolverOpsForTest in 1..60_000,
                "R5-A05 separated 500-grid screen text solver ops too high: ${HudScreenTextOverlay.lastSolverOpsForTest}",
            )
            bannerV03d.computeActiveBannerRect(
                bodyFont = font,
                boldFont = font,
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                fullWidthCinema = false,
                obstacles = r5SepGrid500,
            )
            assertTrue(
                HudScreenTextOverlay.lastSolverOpsForTest in 1..60_000,
                "R5-A05 separated 500-grid banner solver ops too high: ${HudScreenTextOverlay.lastSolverOpsForTest}",
            )

            // Carve a single valid 230x36 pocket at x=[260, 490], y=[290, 326] inside the 500-box separated grid
            // and verify the O(K log K) 2D Segment Tree finds that exact interior pocket with zero overlap!
            val pocketZone = com.badlogic.gdx.math.Rectangle(256f, 286f, 238f, 44f)
            val r5GridWithPocket = r5SepGrid500.filterNot { it.overlaps(pocketZone) }
            val pocketPlaced = HudScreenTextOverlay.layoutItems(
                items = listOf(
                    HudScreenTextOverlay.MeasuredItem("scr:a05_pocket", ScreenTextAnchor.TOP_CENTER, false, null, null, 212f, 24f, dummyLayout),
                ),
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = 0f,
                battlefieldObstacles = r5GridWithPocket,
            ).single().rect
            for ((oIdx, obs) in r5GridWithPocket.withIndex()) {
                val padded = com.badlogic.gdx.math.Rectangle(obs.x - 3.99f, obs.y - 3.99f, obs.width + 7.98f, obs.height + 7.98f)
                assertFalse(
                    pocketPlaced.overlaps(padded),
                    "R5-A05 pocket placement $pocketPlaced overlapped obstacle #$oIdx $obs",
                )
            }
            assertTrue(HudScreenTextOverlay.lastSolverOpsForTest in 1..60_000)

            val rngStagger = java.util.Random(20261227L)
            val staggered500 = ArrayList<com.badlogic.gdx.math.Rectangle>(500)
            for (i in 0 until 500) {
                staggered500.add(
                    com.badlogic.gdx.math.Rectangle(
                        14f + rngStagger.nextFloat() * 960f,
                        16f + rngStagger.nextFloat() * 600f,
                        24f,
                        24f,
                    ),
                )
            }
            HudScreenTextOverlay.layoutItems(
                items = listOf(
                    HudScreenTextOverlay.MeasuredItem("scr:a05_stagger", ScreenTextAnchor.TOP_CENTER, false, null, null, 212f, 24f, dummyLayout),
                ),
                stageWidth = 1280f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                isMultiWorld = true,
                activeBannerHeightOffset = 0f,
                battlefieldObstacles = staggered500,
            )
            assertTrue(
                HudScreenTextOverlay.lastSolverOpsForTest in 1..120_000,
                "R5-A05 500 staggered random boxes solver ops too high: ${HudScreenTextOverlay.lastSolverOpsForTest}",
            )

            // IEEE-754 binary32 ULP Counterexample A: pre-filter across 2^10=1024 exponent boundary must never drop colliding obstacle
            val ulpObsA = listOf(com.badlogic.gdx.math.Rectangle(1024.5271f, 600f, 50f, 50f))
            val ulpSolA = assertNotNull(
                HudTacticalBannerOverlay.solveExactObstacleFreePlacement(
                    nomX = 809.87366f,
                    nomY = 616f,
                    w = 210.65352f,
                    h = 24f,
                    leftEdge = 14f,
                    rightEdge = 1020.52716f,
                    bandBottom = 16f,
                    bandTop = 640f,
                    obstacles = ulpObsA,
                    obstaclePad = 4f,
                ),
            )
            assertFalse(
                ulpSolA.x < 1024.5271f + 50f + 4f && ulpSolA.x + 210.65352f > 1024.5271f - 4f &&
                    ulpSolA.y < 600f + 50f + 4f && ulpSolA.y + 24f > 600f - 4f,
                "IEEE-754 ULP Counterexample A returned colliding placement: $ulpSolA",
            )
            val ulpPlacedA = listOf(
                HudScreenTextOverlay.PlacedSlot(
                    key = "scr:ulp_placed",
                    rect = com.badlogic.gdx.math.Rectangle(1025.5271f, 600f, 50f, 50f),
                    isObjective = false,
                    objectiveStatus = null,
                    accentRgb = null,
                    layout = dummyLayout,
                    centerLines = false,
                ),
            )
            val ulpSolPlacedA = assertNotNull(
                HudTacticalBannerOverlay.solveExactObstacleFreePlacement(
                    nomX = 809.87366f,
                    nomY = 616f,
                    w = 210.65352f,
                    h = 24f,
                    leftEdge = 14f,
                    rightEdge = 1020.52716f,
                    bandBottom = 16f,
                    bandTop = 640f,
                    obstacles = emptyList(),
                    obstaclePad = 4f,
                    placed = ulpPlacedA,
                    placedPad = 5f,
                ),
            )
            assertFalse(
                ulpSolPlacedA.x < 1025.5271f + 50f + 5f && ulpSolPlacedA.x + 210.65352f > 1025.5271f - 5f &&
                    ulpSolPlacedA.y < 600f + 50f + 5f && ulpSolPlacedA.y + 24f > 600f - 5f,
                "IEEE-754 ULP Counterexample A (placed) returned colliding placement: $ulpSolPlacedA",
            )

            // IEEE-754 binary32 ULP Counterexample B: exact float supremum must preserve 1-ULP narrow feasible point x* = 335.80167f
            val ulpObsB = listOf(
                com.badlogic.gdx.math.Rectangle(200f, 16f, 131.80167f, 624f),
                com.badlogic.gdx.math.Rectangle(958.16956f, 16f, 80f, 624f),
            )
            val ulpSolB = assertNotNull(
                HudTacticalBannerOverlay.solveExactObstacleFreePlacement(
                    nomX = 400f,
                    nomY = 616f,
                    w = 618.3679f,
                    h = 24f,
                    leftEdge = 14f,
                    rightEdge = 1034f,
                    bandBottom = 16f,
                    bandTop = 640f,
                    obstacles = ulpObsB,
                    obstaclePad = 4f,
                ),
                "IEEE-754 ULP Counterexample B missed valid feasible point 335.80167f",
            )
            for (o in ulpObsB) {
                assertFalse(
                    ulpSolB.x < o.x + o.width + 4f && ulpSolB.x + 618.3679f > o.x - 4f &&
                        ulpSolB.y < o.y + o.height + 4f && ulpSolB.y + 24f > o.y - 4f,
                    "IEEE-754 ULP Counterexample B collided with $o: $ulpSolB",
                )
            }

            // 300-trial randomized completeness oracle (including fractional Float glyph widths & coordinates):
            // solver returns null iff truly zero collision-free point exists
            val fuzzRng = java.util.Random(2026122702L)
            fun exactSafeSupremumForOracle(limit: Float, extent: Float): Float {
                val mid = 0.5 * (limit.toDouble() + java.lang.Math.nextUp(limit).toDouble())
                var v = (mid - extent.toDouble()).toFloat()
                var guard = 0
                while (v + extent > limit && guard < 16) {
                    v = java.lang.Math.nextDown(v)
                    guard++
                }
                guard = 0
                while (guard < 16) {
                    val up = java.lang.Math.nextUp(v)
                    if (!up.isFinite() || up + extent > limit) break
                    v = up
                    guard++
                }
                return v
            }
            for (trial in 0 until 300) {
                val k = 1 + fuzzRng.nextInt(14)
                val frac = (trial % 2 == 1)
                val w = 24f + fuzzRng.nextInt(140) + (if (frac) fuzzRng.nextFloat() else 0f)
                val h = 20f + fuzzRng.nextInt(48) + (if (frac) fuzzRng.nextFloat() else 0f)
                val left = 14f + (if (frac) fuzzRng.nextFloat() * 0.5f else 0f)
                val right = 980f + (if (frac) fuzzRng.nextFloat() * 60f else 0f)
                val bot = 16f
                val top = 320f
                val maxX = right - w
                val maxY = top - h
                val nomX = left + fuzzRng.nextFloat() * (maxX - left)
                val nomY = bot + fuzzRng.nextFloat() * (maxY - bot)
                val pad = 4f
                val obs = ArrayList<com.badlogic.gdx.math.Rectangle>(k)
                for (oi in 0 until k) {
                    obs.add(
                        com.badlogic.gdx.math.Rectangle(
                            fuzzRng.nextInt(960) + (if (frac) fuzzRng.nextFloat() else 0f),
                            fuzzRng.nextInt(300) + (if (frac) fuzzRng.nextFloat() else 0f),
                            18f + fuzzRng.nextInt(180) + (if (frac) fuzzRng.nextFloat() else 0f),
                            18f + fuzzRng.nextInt(95) + (if (frac) fuzzRng.nextFloat() else 0f),
                        ),
                    )
                }
                val sol = HudTacticalBannerOverlay.solveExactObstacleFreePlacement(
                    nomX = nomX,
                    nomY = nomY,
                    w = w,
                    h = h,
                    leftEdge = left,
                    rightEdge = right,
                    bandBottom = bot,
                    bandTop = top,
                    obstacles = obs,
                    obstaclePad = pad,
                    bannerScoring = (trial % 3 == 1),
                )
                fun collides(cx: Float, cy: Float): Boolean =
                    obs.any { o ->
                        cx < o.x + o.width + pad && cx + w > o.x - pad &&
                            cy < o.y + o.height + pad && cy + h > o.y - pad
                    }
                if (sol != null) {
                    assertTrue(sol.x in (left - 0.001f)..(maxX + 0.001f) && sol.y in (bot - 0.001f)..(maxY + 0.001f))
                    assertFalse(collides(sol.x, sol.y), "Fuzz trial #$trial returned colliding placement $sol")
                } else {
                    val cxs = ArrayList<Float>(2 * k + 3).apply {
                        add(left)
                        add(maxX)
                        add(nomX)
                        for (o in obs) {
                            add(exactSafeSupremumForOracle(o.x - pad, w).coerceIn(left, maxX))
                            add((o.x + o.width + pad).coerceIn(left, maxX))
                        }
                    }
                    val cys = ArrayList<Float>(2 * k + 3).apply {
                        add(bot)
                        add(maxY)
                        add(nomY)
                        for (o in obs) {
                            add(exactSafeSupremumForOracle(o.y - pad, h).coerceIn(bot, maxY))
                            add((o.y + o.height + pad).coerceIn(bot, maxY))
                        }
                    }
                    for (cx in cxs) {
                        for (cy in cys) {
                            assertTrue(collides(cx, cy), "Fuzz trial #$trial missed valid feasible point ($cx, $cy)")
                        }
                    }
                }
            }
        } finally {
            skin.dispose()
            font.dispose()
        }
    }
}

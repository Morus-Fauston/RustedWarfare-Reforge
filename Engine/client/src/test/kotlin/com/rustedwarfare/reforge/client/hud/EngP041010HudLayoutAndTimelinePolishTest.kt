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
        } finally {
            skin.dispose()
            font.dispose()
        }
    }
}

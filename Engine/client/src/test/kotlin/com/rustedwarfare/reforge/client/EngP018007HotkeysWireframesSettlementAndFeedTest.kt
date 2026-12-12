package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.scenes.scene2d.ui.TextField
import com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable
import com.badlogic.gdx.scenes.scene2d.utils.Drawable
import com.badlogic.gdx.utils.viewport.ScreenViewport
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

class EngP018007HotkeysWireframesSettlementAndFeedTest {

    private fun publicFixturesDir(): Path =
        System.getProperty("public.fixtures.dir")?.let(Path::of)?.toAbsolutePath()?.normalize()
            ?: listOf(
                Paths.get("../../SimulationTest/public/inputs"),
                Paths.get("../SimulationTest/public/inputs"),
                Paths.get("SimulationTest/public/inputs"),
            ).map { it.toAbsolutePath().normalize() }.first { Files.isDirectory(it) }

    private fun loadPhaseSevenPack(): LoadedContentPack {
        val packDir = publicFixturesDir().resolve("phase-seven-sandbox/json/package")
        val res = ContentLoader.loadContentPack(packDir)
        check(res is ContentResult.Success<LoadedContentPack>) { "Failed to load phase-seven pack: $res" }
        return res.value
    }

    private fun buildScenario(
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        players: List<Player> = listOf(
            Player("p1", PlayerControl.LOCAL, "1"),
            Player("p2", PlayerControl.NONE, "2"),
        ),
        winMode: MatchWinMode = MatchWinMode.SANDBOX,
    ): Scenario {
        val base = ControlledScenario.load(publicFixturesDir().resolve("production-combat/combat"))
        val objIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap()
        return base.copy(
            players = players,
            unitDefinitions = defs,
            units = spawns,
            combatContract = CombatContract(20261129, -1, objIds, (spawns.size + 1).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to 50_000L }),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(defs),
            matchRulesContract = MatchRulesContract(winMode = winMode, incomeMultiplier = 1.0f),
        )
    }

    @Test
    fun hotkeyRegistryHasZeroConflictsAndTargetSelectionStatePreservesShiftBuildQueueOnRightClickExit() {
        // 1. Static conflict check on unified hotkey registry
        val bindings = InGameHotkeyRegistry.bindingsSnapshot()
        assertEquals(21, bindings.size)
        assertFalse(Input.Keys.W in bindings.keys, "W must not be occupied")
        assertEquals(InGameHotkeyAction.HOLD_POSITION, bindings[Input.Keys.D], "D must bind to HOLD_POSITION")
        assertEquals(InGameHotkeyAction.TOGGLE_GLOBAL_BUILD_PANEL, bindings[Input.Keys.B], "B must bind to TOGGLE_GLOBAL_BUILD_PANEL")
        assertEquals(InGameHotkeyAction.BLUEPRINT_PIPETTE, bindings[Input.Keys.Q], "Q must bind to BLUEPRINT_PIPETTE")
        assertEquals(InGameHotkeyAction.BLUEPRINT_COPY_AREA, bindings[Input.Keys.C], "C must bind to BLUEPRINT_COPY_AREA")
        assertEquals(InGameHotkeyAction.BLUEPRINT_REBUILD_MODE, bindings[Input.Keys.R], "R must bind to BLUEPRINT_REBUILD_MODE")
        assertTrue(bindings.keys.intersect(InGameHotkeyRegistry.cameraPanKeys).isEmpty(), "Camera pan keys must not collide with discrete hotkeys")
        assertTrue(bindings.keys.intersect(InGameHotkeyRegistry.reservedModifierKeys).isEmpty(), "Shift/Ctrl/Alt modifiers must remain reserved")

        // Arrow keys + window edge scroll delta math
        val (dxRight, dyZero) = InGameHotkeyRegistry.computeCameraPanDeltaUi(
            deltaSeconds = 0.1f,
            panSensitivity = 1.5f,
            isKeyPressed = { it == Input.Keys.RIGHT },
            windowEdgeScrollEnabled = false,
            pointerScreenX = 480,
            pointerScreenY = 320,
            windowWidth = 960,
            windowHeight = 640,
            allowEdgeScroll = true,
        )
        assertTrue(dxRight < 0.0, "Right arrow must produce negative uiDx so MapProjection.panBy increases camera.center.x")
        assertEquals(0.0, dyZero, 1e-6)

        val (edgeDxLeft, _) = InGameHotkeyRegistry.computeCameraPanDeltaUi(
            deltaSeconds = 0.1f,
            panSensitivity = 1.0f,
            isKeyPressed = { false },
            windowEdgeScrollEnabled = true,
            pointerScreenX = 3,
            pointerScreenY = 320,
            windowWidth = 960,
            windowHeight = 640,
            allowEdgeScroll = true,
        )
        assertTrue(edgeDxLeft > 0.0, "Left window-edge hover must pan camera left")

        // 2. Explicit TargetSelectionState transitions, Shift+Alt orthogonality, double-click same-type, Tab cycle, H focus, and right-click Construction exit
        val pack = loadPhaseSevenPack()
        val spawns = listOf(
            UnitSpawn("cc-1", "p1", "commandCenter", Position(120.0, 120.0), 0.0),
            UnitSpawn("b-1", "p1", "builder", Position(200.0, 180.0), 0.0),
            UnitSpawn("t-1", "p1", "c_tank", Position(260.0, 180.0), 0.0),
            UnitSpawn("t-2", "p1", "c_tank", Position(300.0, 180.0), 0.0),
            UnitSpawn("t-far", "p1", "c_tank", Position(580.0, 380.0), 0.0),
            UnitSpawn("foe-1", "p2", "c_tank", Position(520.0, 320.0), 180.0),
        )
        var fakeClockMs = 1_000L
        val heldKeys = LinkedHashSet<Int>()
        var pausedToggled = 0
        var historyOpened = 0
        SandboxSession(buildScenario(pack.units, spawns)).use { session ->
            val map = MapProjection(600.0, 400.0, MapArea(0.0, 0.0, 960.0, 640.0), fillViewport = true)
            map.updateViewportMetrics(960.0, 640.0, rightInset = 232.0, pixelsPerUiUnit = 1.0)
            // Zoom in so (580, 380) is offscreen while (260, 180) and (300, 180) are inside viewport
            map.restoreCamera(MapCamera(Position(250.0, 180.0), zoom = 2.6))

            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { sx, sy -> Position(sx.toDouble(), sy.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { it in heldKeys },
                zoomSensitivityProvider = { 1.25f },
                onTogglePause = { pausedToggled++; true },
                onOpenMessageHistory = { historyOpened++; true },
                clockMillis = { fakeClockMs },
            )

            // Double-left-click t-1 -> selects t-1 and t-2 inside viewport, excluding offscreen t-far!
            val t1x = map.x(260.0).toInt()
            val t1y = map.y(180.0).toInt()
            input.touchDown(t1x, t1y, 0, Input.Buttons.LEFT)
            input.touchUp(t1x, t1y, 0, Input.Buttons.LEFT)
            assertEquals(setOf("t-1"), session.selectedIds)

            fakeClockMs += 150L
            input.touchDown(t1x, t1y, 0, Input.Buttons.LEFT)
            input.touchUp(t1x, t1y, 0, Input.Buttons.LEFT)
            assertEquals(setOf("t-1", "t-2"), session.selectedIds, "Double-click must select visible same-type own units only")

            // Add builder b-1 and press Tab -> cycles primary between c_tank and builder!
            session.select(Position(200.0, 180.0), SelectionMode.ADD)
            assertEquals("b-1", session.selectedId)
            assertTrue(input.keyDown(Input.Keys.TAB))
            input.keyUp(Input.Keys.TAB)
            assertTrue(session.selectedId in setOf("t-1", "t-2"))
            assertTrue(input.keyDown(Input.Keys.TAB))
            input.keyUp(Input.Keys.TAB)
            assertEquals("b-1", session.selectedId)

            // Press H -> centers main battlefield viewport (uiX=364, uiY=320) on commandCenter (120, 120)!
            assertTrue(input.keyDown(Input.Keys.H))
            input.keyUp(Input.Keys.H)
            assertEquals(364f, map.x(120.0), 0.5f)
            assertEquals(320f, map.y(120.0), 0.5f)

            // Space & T hotkeys
            assertTrue(input.keyDown(Input.Keys.SPACE))
            input.keyUp(Input.Keys.SPACE)
            assertEquals(1, pausedToggled)
            assertTrue(input.keyDown(Input.Keys.T))
            input.keyUp(Input.Keys.T)
            assertEquals(1, historyOpened)

            // Shift + Alt orthogonal Attack-Move queuing via A hotkey
            map.restoreCamera(MapCamera(Position(300.0, 200.0), zoom = 1.0))
            session.select(Position(200.0, 180.0))
            session.select(Position(260.0, 180.0), SelectionMode.ADD)
            assertTrue(input.keyDown(Input.Keys.A))
            input.keyUp(Input.Keys.A)
            assertTrue(input.targetState is TargetSelectionState.AttackMove)
            heldKeys += Input.Keys.SHIFT_LEFT
            heldKeys += Input.Keys.ALT_LEFT
            val gx1 = map.x(240.0).toInt()
            val gy1 = map.y(240.0).toInt()
            input.touchDown(gx1, gy1, 0, Input.Buttons.LEFT)
            input.touchUp(gx1, gy1, 0, Input.Buttons.LEFT)
            val gx2 = map.x(420.0).toInt()
            val gy2 = map.y(240.0).toInt()
            input.touchDown(gx2, gy2, 0, Input.Buttons.LEFT)
            input.touchUp(gx2, gy2, 0, Input.Buttons.LEFT)
            assertTrue(input.attackMoveMode, "Shift-click must keep AttackMove targeting active")
            val t1Tasks = session.observation.units.first { it.unitId == "t-1" }.tasks
            assertEquals(2, t1Tasks.size, "Shift + Alt clicks must append 2 queued Attack-Move tasks")
            assertTrue(t1Tasks.all { it.kind == UnitTaskKind.ATTACK_MOVE })
            heldKeys.clear()
            assertTrue(input.keyDown(Input.Keys.ESCAPE))
            assertEquals(TargetSelectionState.Idle, input.targetState)
            assertTrue(input.keyDown(Input.Keys.S))
            input.keyUp(Input.Keys.S)

            // Builder Shift-build queue: right-click exits ONLY Construction targeting while preserving queued Build tasks!
            session.select(Position(200.0, 180.0))
            map.centerBattlefieldOn(Position(260.0, 260.0))
            assertTrue(input.keyDown(Input.Keys.X))
            input.keyUp(Input.Keys.X)
            assertTrue(input.targetState is TargetSelectionState.Construction)

            heldKeys += Input.Keys.SHIFT_LEFT
            val bx1 = map.x(240.0).toInt()
            val by1 = map.y(280.0).toInt()
            input.touchDown(bx1, by1, 0, Input.Buttons.LEFT)
            input.touchUp(bx1, by1, 0, Input.Buttons.LEFT)
            val bx2 = map.x(320.0).toInt()
            val by2 = map.y(280.0).toInt()
            input.touchDown(bx2, by2, 0, Input.Buttons.LEFT)
            input.touchUp(bx2, by2, 0, Input.Buttons.LEFT)
            heldKeys.clear()

            val ghostsBeforeRightClick = session.queuedBuildGhostViews()
            assertEquals(2, ghostsBeforeRightClick.size, "Expected 2 Shift-queued build ghosts")
            assertTrue(input.constructionTypeId != null)

            // Anti-self-overlap: hovering cursor over first queued build ghost marks preview BLOCKED, and Shift-clicking it again is rejected!
            val overlapPreview = checkNotNull(session.previewConstruction("c_turret_t1", ghostsBeforeRightClick[0].position))
            assertEquals(PlacementState.BLOCKED, overlapPreview.state, "Own queued Build footprint must be marked BLOCKED to prevent self-overlap")
            heldKeys += Input.Keys.SHIFT_LEFT
            input.touchDown(bx1, by1, 0, Input.Buttons.LEFT)
            input.touchUp(bx1, by1, 0, Input.Buttons.LEFT)
            heldKeys.clear()
            assertEquals(2, session.queuedBuildGhostViews().size, "Shift-clicking an already queued Build site must be rejected")
            assertEquals("Cannot build here", session.playerFeedback)

            // Right-click exits Construction placement mode WITHOUT cancelling the 2 queued Build tasks
            assertTrue(input.touchDown(bx1, by1, 0, Input.Buttons.RIGHT))
            assertEquals(TargetSelectionState.Idle, input.targetState)
            assertNull(input.constructionTypeId)
            assertEquals(2, session.queuedBuildGhostViews().size, "Right-click exit from Construction must preserve Shift-queued builds")

            // Pressing S (Stop) clears the queued Build tasks
            assertTrue(input.keyDown(Input.Keys.S))
            assertEquals(0, session.queuedBuildGhostViews().size, "Stop must clear queued Build tasks")
        }
    }

    @Test
    fun cameraOverscrollFence350x350PixelRatioZoomAndMinimapRightClickWorkEndToEnd() {
        // 1. 350x350 tile huge map (7000x7000 world pixels) on 960x640 with 232 sidebar
        val hugeMap = MapProjection(7000.0, 7000.0, MapArea(0.0, 0.0, 960.0, 640.0), fillViewport = true)
        hugeMap.updateViewportMetrics(960.0, 640.0, rightInset = 232.0, pixelsPerUiUnit = 1.0)
        assertTrue(hugeMap.maxZoom > 30.0, "350x350 map must not be capped at zoom=4.0; got maxZoom=${hugeMap.maxZoom}")

        // Zoom all the way in -> 1 world pixel == 4.5 screen pixels
        hugeMap.zoomAt(364.0, 320.0, -200.0)
        assertEquals(4.5, hugeMap.scale * hugeMap.screenPixelsPerUiUnit, 1e-4)

        // Zoom all the way out -> entire 7000x7000 map fits inside (960 - 232) x 640 with ~8% outer margin
        hugeMap.zoomAt(364.0, 320.0, 200.0)
        assertTrue(hugeMap.width < 728.0 * 0.90 && hugeMap.height < 640.0 * 0.90, "Min zoom must fit whole map with fence margin")

        // Camera overscroll fence allows all 4 map corners/edges to sit at exact main-battlefield center (364.0, 320.0)
        hugeMap.restoreCamera(MapCamera(Position(3500.0, 3500.0), zoom = 2.0))
        for (corner in listOf(
            Position(0.0, 0.0),
            Position(7000.0, 0.0),
            Position(0.0, 7000.0),
            Position(7000.0, 7000.0),
        )) {
            hugeMap.centerBattlefieldOn(corner)
            assertEquals(364f, hugeMap.x(corner.x), 0.5f, "Edge X ${corner.x} must reach main battlefield center X=364")
            assertEquals(320f, hugeMap.y(corner.y), 0.5f, "Edge Y ${corner.y} must reach main battlefield center Y=320")
        }

        // 2. Minimap right-click pathfinding (normal Move + Shift + Alt + Attack-Move) & >6 range circle anti-clutter
        val pack = loadPhaseSevenPack()
        val eightTanks = (1..8).map { idx ->
            UnitSpawn("t-$idx", "p1", "c_tank", Position(120.0 + idx * 32.0, 180.0), 0.0)
        }
        val held = LinkedHashSet<Int>()
        SandboxSession(buildScenario(pack.units, eightTanks)).use { session ->
            // Range circle anti-clutter: <= 6 draws all, > 6 draws ONLY primary
            val six = session.observation.units.take(6)
            assertEquals(6, TacticalBattlefieldOverlay.filterRangeCircleUnits(six, "t-3").size)
            val eight = session.observation.units
            val filteredEight = TacticalBattlefieldOverlay.filterRangeCircleUnits(eight, "t-5")
            assertEquals(1, filteredEight.size)
            assertEquals("t-5", filteredEight.single().unitId)

            session.selectBox(Position(100.0, 140.0), Position(420.0, 220.0))
            assertEquals(8, session.selectedIds.size)

            val map = MapProjection(600.0, 400.0, MapArea(0.0, 0.0, 960.0, 640.0), fillViewport = true)
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { sx, sy -> Position(sx.toDouble(), sy.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { it in held },
            )
            // Minimap right-click Move
            assertTrue(input.dispatchMinimapRightClick(Position(480.0, 320.0)))
            assertEquals(UnitTaskKind.MOVE, session.observation.units.first { it.unitId == "t-1" }.tasks.single().kind)

            // Minimap right-click with Shift + Alt + active AttackMove
            assertTrue(input.beginAttackMove())
            held += Input.Keys.SHIFT_LEFT
            held += Input.Keys.ALT_LEFT
            assertTrue(input.dispatchMinimapRightClick(Position(520.0, 120.0)))
            val tasks = session.observation.units.first { it.unitId == "t-1" }.tasks
            assertEquals(2, tasks.size)
            assertEquals(UnitTaskKind.ATTACK_MOVE, tasks[1].kind)
            assertTrue(input.attackMoveMode, "Shift minimap right-click must keep AttackMove active")
            held.clear()
        }
    }

    @Test
    fun surrenderConfirmTwoSecondBannerThreeExitSettlement2v2FogIsolationAndLobbyConfigPreservation() {
        val pack = loadPhaseSevenPack()
        // 1. 2v2 scenario where p1 surrenders mid-match while ally p3 & enemies p2/p4 are still fighting
        val players2v2 = listOf(
            Player("p1", PlayerControl.LOCAL, "1"),
            Player("p3", PlayerControl.NONE, "1"),
            Player("p2", PlayerControl.NONE, "2"),
            Player("p4", PlayerControl.NONE, "2"),
        )
        val spawns2v2 = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(100.0, 100.0), 0.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", Position(260.0, 100.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(360.0, 300.0), 180.0),
            UnitSpawn("p4-cc", "p4", "commandCenter", Position(500.0, 300.0), 180.0),
        )
        withHeadlessGdx {
            val dummySkin = object : Skin() {
                override fun newDrawable(name: String?, tint: Color?): Drawable = BaseDrawable()
            }.apply {
                add("white", TextureRegion(), TextureRegion::class.java)
                add("white", BaseDrawable(), Drawable::class.java)
                add("default", TextField.TextFieldStyle().apply {
                    font = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
                    fontColor = Color.WHITE
                })
            }
            val fbFont = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)

            SandboxSession(
                buildScenario(pack.units, spawns2v2, players = players2v2, winMode = MatchWinMode.STANDARD),
                options = SandboxOptions(mode = SandboxMode.MEMORY, shareAlliedVision = false),
            ).use { session ->
                assertTrue(session.canSurrender)
                val hudSnap = HudSidebarProjection.project(session, menuOpen = true, simPaused = false, activeRate = OfflineRate.NORMAL)
                assertTrue(hudSnap.canSurrender, "HUD menu snapshot must expose Surrender in Standard mode")

                var spectateCalled = 0
                var restartCalled = 0
                var lobbyCalled = 0
                val overlay = MatchSettlementOverlay(
                    skin = dummySkin,
                    fontsProvider = { null },
                    fallbackFontProvider = { fbFont },
                    onSpectateChosen = {
                        spectateCalled++
                        if (session.isMatchFinished) session.enterPostMatchFullMapReplay()
                    },
                    onRestartMatch = { restartCalled++ },
                    onReturnToLobby = { lobbyCalled++ },
                    onConfirmSurrender = { session.surrender() },
                )
                overlay.updateLayout(960f, 640f, 604f, "Lake 2v2", session, UiLanguage.ZH)

                // Open surrender confirmation -> cancel keeps player alive
                overlay.openSurrenderConfirm()
                assertTrue(overlay.surrenderConfirmOpen)
                assertTrue(overlay.closeSurrenderConfirm())
                assertFalse(session.isLocalPlayerEliminated)

                // Confirm surrender -> p1 is eliminated mid-match, match is STILL ONGOING (p3 vs p2/p4)
                assertIsSuccess(session.surrender())
                session.tick()
                assertTrue(session.isLocalPlayerEliminated)
                assertFalse(session.isMatchFinished, "2v2 match must remain ongoing while ally p3 is alive")

                overlay.stepAndObserve(session, 0.5f)
                assertEquals(SettlementOverlayPhase.BANNER, overlay.phase)
                overlay.stepAndObserve(session, 1.6f)
                assertEquals(SettlementOverlayPhase.EXPANDED, overlay.phase, "Banner must auto-transition to EXPANDED after 2.0s")

                // Mid-match spectate MUST NOT unlock full-map replay (ADR-015)
                assertTrue(overlay.collapseToSpectate())
                assertEquals(SettlementOverlayPhase.COLLAPSED, overlay.phase)
                assertEquals(1, spectateCalled)
                assertFalse(session.isPostMatchFullMapReplay, "Mid-match eliminated spectate must strictly preserve fog lock")
                assertFalse(session.enterPostMatchFullMapReplay())

                // Destroy enemy p2 & p4 -> match finishes -> final banner triggers & post-match spectate unlocks full map!
                val oneVsOneSpawns = listOf(
                    UnitSpawn("p1-cc", "p1", "commandCenter", Position(100.0, 100.0), 0.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(500.0, 320.0), 180.0),
                )
                SandboxSession(
                    buildScenario(pack.units, oneVsOneSpawns, winMode = MatchWinMode.STANDARD),
                    options = SandboxOptions(mode = SandboxMode.MEMORY, deploymentEnabled = true),
                ).use { duel ->
                    duel.submitSandboxCommand("/destroy p2-cc")
                    duel.tick()
                    assertTrue(duel.isMatchFinished)
                    overlay.reset()
                    val overlayDuel = MatchSettlementOverlay(
                        skin = dummySkin,
                        fontsProvider = { null },
                        fallbackFontProvider = { fbFont },
                        onSpectateChosen = { if (duel.isMatchFinished) duel.enterPostMatchFullMapReplay() },
                        onRestartMatch = { restartCalled++ },
                        onReturnToLobby = { lobbyCalled++ },
                        onConfirmSurrender = {},
                    )
                    overlayDuel.stepAndObserve(duel, 0.2f)
                    assertEquals(SettlementOverlayPhase.BANNER, overlayDuel.phase)
                    overlayDuel.stepAndObserve(duel, 2.0f)
                    assertEquals(SettlementOverlayPhase.EXPANDED, overlayDuel.phase)
                    assertTrue(overlayDuel.collapseToSpectate())
                    assertTrue(duel.isPostMatchFullMapReplay, "Finished match spectate must unlock full-map replay")
                }

                // Verify R02 Settlement formatting contracts (team "team-a" -> "A", status strictly "已淘汰"/"作战中", 10-seat wheel scroll via Stage)
                val teamAStat = com.rustedwarfare.reforge.core.sim.PlayerMatchStats(
                    playerId = "p1",
                    teamId = "team-a",
                    status = com.rustedwarfare.reforge.core.sim.MatchPlayerStatus.ELIMINATED,
                    eliminationReason = com.rustedwarfare.reforge.core.sim.MatchEliminationReason.SURRENDERED,
                    totalIncomeCredits = 463.6,
                )
                assertEquals("A", overlay.formatTeamLabel(teamAStat, UiLanguage.ZH))
                assertEquals("已淘汰", overlay.formatPlayerStatus(session, teamAStat, UiLanguage.ZH).first)

                // 10-seat scenario -> verify Stage.scrolled scrolls MatchSettlementOverlay via scrollTarget(hit)!
                val tenPlayers = (1..10).map { i -> Player("p$i", if (i == 1) PlayerControl.LOCAL else PlayerControl.NONE, "$i") }
                val tenSpawns = (1..10).map { i ->
                    val col = (i - 1) % 5
                    val row = (i - 1) / 5
                    UnitSpawn("cc-$i", "p$i", "c_tank", Position(80.0 + col * 90.0, 100.0 + row * 160.0), 0.0)
                }
                SandboxSession(
                    buildScenario(pack.units, tenSpawns, players = tenPlayers, winMode = MatchWinMode.ELIMINATION),
                ).use { tenSession ->
                    assertIsSuccess(tenSession.surrender())
                    tenSession.tick()
                    val testStage = createHeadlessStage(960, 640)
                    val tenOverlay = MatchSettlementOverlay(
                        skin = dummySkin,
                        fontsProvider = { null },
                        fallbackFontProvider = { fbFont },
                        onSpectateChosen = {},
                        onRestartMatch = {},
                        onReturnToLobby = {},
                        onConfirmSurrender = {},
                    )
                    testStage.addActor(tenOverlay)
                    tenOverlay.updateLayout(960f, 640f, 604f, "10p FFA", tenSession, UiLanguage.ZH)
                    tenOverlay.stepAndObserve(tenSession, 2.5f)
                    assertEquals(SettlementOverlayPhase.EXPANDED, tenOverlay.phase)
                    val hit = testStage.hit(480f, 320f, true)
                    testStage.scrollFocus = tenOverlay.scrollTarget(hit)
                    assertEquals(0, tenOverlay.rowScrollIndexForTest)
                    assertTrue(testStage.scrolled(0f, 1f))
                    assertTrue(testStage.scrolled(0f, 1f))
                    assertEquals(2, tenOverlay.rowScrollIndexForTest, "Wheel scroll must advance 10-seat settlement table")
                }
            }
        }

        // 2. Return to lobby 100% preserves SkirmishLaunchConfig (map, seats, colors, teams, rules)
        val boot = BootstrapScreen(initialContent = false, openSetup = true)
        val customConfig = boot.skirmishLobbyState.let { st ->
            st.updateWinMode(SkirmishWinMode.ELIMINATION)
            st.fogMode = SkirmishFogMode.BASIC_TERRAIN
            st.startingCredits = SkirmishStartingCredits.CREDITS_10000
            st.moreRules = st.moreRules.copy(incomeMultiplier = SkirmishIncomeMultiplier.X2_0, noNukes = true, sharedVision = true)
            st.assignSeatColor(0, 4)
            st.assignSeatTeam(1, 1)
            st.buildLaunchConfig()
        }
        boot.recordSkirmishLaunchForTest(customConfig)
        boot.cancelOrLeaveMatchForTest()
        assertEquals(customConfig, boot.lastSkirmishLaunchConfig, "Returning to lobby must 100% preserve lastSkirmishLaunchConfig")
        assertEquals(OutGameRoute.SKIRMISH_LOBBY, boot.appShell.currentRoute)
        boot.dispose()
    }

    @Test
    fun messageFeedCoalescesJumpCoordinateAndAllNineClientUiAudioCuesRespectMuteAndCooldown() {
        // 1. Verify all 9 #22..#30 sound cues resolve from bundled sounds.json + WAVs, respect mute/volume, and throttle alerts
        var nowMs = 5_000L
        var volume = 0.8f
        val playedVoices = ArrayList<Pair<String, Float>>()
        val router = ClientUiAudioRouter(
            soundFactory = PlaybackSoundFactory { prep ->
                assertTrue(Files.isRegularFile(prep.path), "Expected extracted WAV file at ${prep.path}")
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long {
                        playedVoices += prep.path.fileName.toString() to volume
                        return 1L
                    }
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            },
            effectiveVolumeProvider = { volume },
            clockMillis = { nowMs },
        )
        router.use { r ->
            r.bindResolvedSounds(null)
            assertEquals(15, ClientUiSoundCue.entries.size)
            for (cue in ClientUiSoundCue.entries) {
                nowMs += 5_000L
                assertTrue(r.play(cue), "Expected cue ${cue.eventId} to play")
                assertEquals(1, r.playCountForTest(cue))
            }
            assertEquals(15, r.totalPlayedCountForTest)

            // Cooldown throttling: firing ALERT_WARNING, then firing again 100ms later is suppressed; after 2500ms it plays
            nowMs += 5_000L
            assertTrue(r.play(ClientUiSoundCue.ALERT_WARNING))
            nowMs += 100L
            assertFalse(r.play(ClientUiSoundCue.ALERT_WARNING), "Alert cooldown must suppress back-to-back blast")
            nowMs += 2_500L
            assertTrue(r.play(ClientUiSoundCue.ALERT_WARNING))

            // Mute (0f volume) suppresses all playback
            volume = 0f
            nowMs += 5_000L
            assertFalse(r.play(ClientUiSoundCue.UI_CLICK))
            volume = 1.0f

            // Android pause/resume re-entrancy: releaseLoadedSounds() must NOT permanently close router!
            r.releaseLoadedSounds()
            r.bindResolvedSounds(null)
            nowMs += 5_000L
            assertTrue(r.play(ClientUiSoundCue.UI_CLICK), "Audio router must remain playable after releaseLoadedSounds + bindResolvedSounds")
        }

        // 2. Message stream coalescing (3s production merge), T history Stage wheel scroll, and clickable [col, row] camera jump
        val state = MatchMessageStreamState()
        for (i in 1..3) {
            state.pushEntry(
                stepIndex = i.toLong(),
                bodyText = "轻型坦克 生产完成",
                category = MatchFeedCategory.MILESTONE_UNIT_PRODUCED,
                worldJump = Position(400.0, 260.0),
                unitTypeIdForMerge = "c_tank",
                unitBaseTitle = "轻型坦克",
                language = UiLanguage.ZH,
            )
            state.update(0.5f)
        }
        assertEquals(1, state.allEntries.size, "Same-type units produced within 3s must merge into a single line")
        assertEquals("轻型坦克 ×3 生产完成", state.allEntries.single().bodyText)
        assertEquals("[20, 13]", state.allEntries.single().coordinateLabel(20, 20))

        // Push 14 distinct messages so history exceeds HISTORY_VISIBLE_ROWS (10) and supports wheel scrolling!
        for (k in 1..14) {
            state.pushEntry(
                stepIndex = (10 + k).toLong(),
                bodyText = "炮塔 #$k 建造完成",
                category = MatchFeedCategory.MILESTONE_BUILDING_DONE,
                worldJump = Position(400.0, 260.0),
                language = UiLanguage.ZH,
            )
        }

        // Age past 6.0s -> fades out in live view, reappears at full alpha when T opens history!
        state.update(7.0f)
        assertTrue(state.visibleEntries().isEmpty(), "Entry older than 6s must hide from live feed")
        state.openHistory()
        assertTrue(state.historyOpen)
        assertEquals(10, state.visibleEntries().size)

        withHeadlessGdx {
            val dummySkin = object : Skin() {
                override fun newDrawable(name: String?, tint: Color?): Drawable = BaseDrawable()
            }.apply {
                add("white", TextureRegion(), TextureRegion::class.java)
                add("white", BaseDrawable(), Drawable::class.java)
            }
            val fbFont = BitmapFont(BitmapFont.BitmapFontData(), TextureRegion(), true)
            var jumpedTo: Position? = null
            val feedOverlay = MatchMessageFeedOverlay(
                skin = dummySkin,
                state = state,
                fontsProvider = { null },
                fallbackFontProvider = { fbFont },
                tileSizeProvider = { 20 to 20 },
                onJumpToWorld = { jumpedTo = it },
            )
            val testStage = createHeadlessStage(960, 640)
            testStage.addActor(feedOverlay)
            feedOverlay.updateLayout(960f, 640f, bottomClearanceY = 12f, sidebarLeftX = 728f, visible = true, lang = UiLanguage.ZH)
            val hit = testStage.hit(80f, 40f, true)
            testStage.scrollFocus = feedOverlay.scrollTarget(hit)
            assertEquals(0, state.historyScrollOffset)
            assertTrue(testStage.scrolled(0f, -1f), "Scrolling up in T history must scroll toward older messages")
            assertEquals(1, state.historyScrollOffset)
            val linkCenter = checkNotNull(feedOverlay.latestLinkCenterForTest())
            assertTrue(feedOverlay.clickCoordinateLinkForTest(linkCenter.first, linkCenter.second))
            assertEquals(Position(400.0, 260.0), jumpedTo)
            assertTrue(state.closeHistory())
            assertFalse(state.historyOpen)
        }
    }

    private fun createHeadlessStage(width: Int, height: Int): com.badlogic.gdx.scenes.scene2d.Stage {
        val viewport = object : com.badlogic.gdx.utils.viewport.Viewport() {
            override fun apply(centerCamera: Boolean) = Unit
            override fun update(screenWidth: Int, screenHeight: Int, centerCamera: Boolean) {
                setScreenBounds(0, 0, screenWidth, screenHeight)
            }
        }.apply {
            camera = object : OrthographicCamera() {
                override fun update() = Unit
                override fun update(updateFrustum: Boolean) = Unit
            }
            setWorldSize(width.toFloat(), height.toFloat())
            setScreenBounds(0, 0, width, height)
        }
        val colorVal = Color(1f, 1f, 1f, 1f)
        val matrixVal = com.badlogic.gdx.math.Matrix4()
        val batch = java.lang.reflect.Proxy.newProxyInstance(
            com.badlogic.gdx.graphics.g2d.Batch::class.java.classLoader,
            arrayOf(com.badlogic.gdx.graphics.g2d.Batch::class.java),
        ) { _, method, _ ->
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Float.TYPE -> 0f
                Color::class.java -> colorVal
                com.badlogic.gdx.math.Matrix4::class.java -> matrixVal
                else -> null
            }
        } as com.badlogic.gdx.graphics.g2d.Batch
        return com.badlogic.gdx.scenes.scene2d.Stage(viewport, batch)
    }

    private fun assertIsSuccess(result: ActionResult?) {
        assertTrue(result is ActionResult.Accepted, "Expected Accepted action result, got $result")
    }
}

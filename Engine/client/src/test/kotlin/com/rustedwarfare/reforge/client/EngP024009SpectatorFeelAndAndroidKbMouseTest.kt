package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.hud.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.overlay.*
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Automated verification suite for `ENG-P024-009` (`v0.8.8`):
 * 1. Pure all-AI offline spectator core gate (`observeSpectatorFullMap` / `observeSpectatorScoreboard`),
 *    perspective hot-switching (`` ` `` / `0` full-map vs `1-9` per-seat fog), `8×` elastic pacing,
 *    read-only inspection without order emission, AND strict `ADR-015` refusal on any human match.
 * 2. Skirmish lobby out-of-the-box 1v1 NORMAL AI default, one-click spectator toggle (2..10 AI seats),
 *    offline jargon de-noising (`移除` instead of `踢出`, custom `.tmx` tucked inside `MapPickerScreen`),
 *    and direct map-preview spawn pin click swapping.
 * 3. Battlefield feel: `Zoom-to-Cursor` 4 fixes (damped smooth zoom, `pointerPosition == null` live cursor
 *    fallback, symmetric `overscrollFence` anchor stability, right/bottom 1px inclusive boundary),
 *    0-frame contracting order ripples, dark-trough health bars + `Alt`/settings always-show toggle,
 *    and `SoundPlayback` cross-frame replay cooldown + per-event concurrency cap.
 * 4. Desktop-first + Android external keyboard/mouse live hot-swap (`InputControlMode` matrix,
 *    static `isAndroidPlatform` vs dynamic `effectiveTouchControls`, zero touch UI on desktop/KB+Mouse).
 */
class EngP024009SpectatorFeelAndAndroidKbMouseTest {

    @AfterTest
    fun resetLanguage() {
        UiStrings.currentLanguage = UiLanguage.DEFAULT
    }

    private fun headlessFont(): BitmapFont =
        BitmapFont(
            BitmapFont.BitmapFontData(),
            com.badlogic.gdx.utils.Array.with(com.badlogic.gdx.graphics.g2d.TextureRegion()),
            true,
        )

    private fun fixturesDir(): Path =
        System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: listOf(
                Path.of("../../SimulationTest/public/inputs"),
                Path.of("../SimulationTest/public/inputs"),
                Path.of("SimulationTest/public/inputs"),
            ).map { it.toAbsolutePath().normalize() }.first { Files.isDirectory(it) }

    private fun loadPhaseSevenPack(): LoadedContentPack {
        val root = fixturesDir().resolve("phase-seven-sandbox/json/package")
        return assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root)).value
    }

    private fun openMap(widthTiles: Int = 60, heightTiles: Int = 60): MapDefinition =
        MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(widthTiles * heightTiles),
            blocking = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
        )

    private fun buildFogScenario(
        units: Map<String, UnitDefinition>,
        players: List<Player>,
        spawns: List<UnitSpawn>,
        balances: Map<String, Long>,
    ): Scenario {
        val base = ControlledScenario.load(fixturesDir().resolve("production-combat/combat"))
        return base.copy(
            scenarioId = "eng-p024-009-spectator",
            map = openMap(),
            unitDefinitions = units,
            players = players,
            units = spawns,
            automaticVision = SandboxOptions(mode = SandboxMode.MEMORY).knowledgeRules(),
            combatContract = CombatContract(
                12345,
                -1,
                spawns.mapIndexed { i, u -> u.unitId to (i + 10L) }.toMap(),
                (spawns.size + 20).toLong(),
            ),
            economyContract = EconomyContract(balances),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(units),
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.STANDARD, incomeMultiplier = 1.0f),
        )
    }

    @Test
    fun `all-AI spectator enables real-time full-map, per-seat fog switch, 8x pacing and read-only guard while human match strictly throws ADR-015`() {
        val pack = loadPhaseSevenPack()
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(180.0, 180.0), 0.0),
            UnitSpawn("p1-tank", "p1", "c_tank", Position(240.0, 200.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(1020.0, 1020.0), 0.0),
            UnitSpawn("p2-tank", "p2", "c_tank", Position(960.0, 980.0), 0.0),
        )

        // 1. Human match MUST strictly reject observeSpectatorFullMap & observeSpectatorScoreboard (ADR-015)
        val humanScenario = buildFogScenario(
            units = pack.units,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "team-A"),
                Player("p2", PlayerControl.AI, "team-B"),
            ),
            spawns = spawns,
            balances = mapOf("p1" to 4000L, "p2" to 4000L),
        )
        val humanCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(humanScenario)).context
        try {
            assertFalse(humanCtx.isPureAiSpectatorScenario)
            val fullMapErr = assertFailsWith<IllegalStateException> {
                humanCtx.observeSpectatorFullMap(humanCtx.world)
            }
            assertTrue(fullMapErr.message.orEmpty().contains("ADR-015"), "Expected ADR-015 marker: ${fullMapErr.message}")
            val boardErr = assertFailsWith<IllegalStateException> {
                humanCtx.observeSpectatorScoreboard(humanCtx.world)
            }
            assertTrue(boardErr.message.orEmpty().contains("ADR-015"), "Expected ADR-015 marker: ${boardErr.message}")
        } finally {
            humanCtx.close()
        }

        SandboxSession(
            humanScenario,
            options = SandboxOptions(mode = SandboxMode.MEMORY, localPlayerId = "p1"),
        ).use { humanSession ->
            assertFalse(humanSession.isAllAiSpectator)
            assertFalse(humanSession.setSpectatorPerspective("p2"))
            assertTrue(humanSession.spectatorScoreboard.isEmpty())
        }

        // 2. Pure all-AI match unlocks full-map, per-seat fog switch, scoreboard, read-only inspection, and 8x clock
        val aiScenario = buildFogScenario(
            units = pack.units,
            players = listOf(
                Player("p1", PlayerControl.AI, "team-A"),
                Player("p2", PlayerControl.AI, "team-B"),
            ),
            spawns = spawns,
            balances = mapOf("p1" to 4200L, "p2" to 3800L),
        )
        SandboxSession(
            aiScenario,
            options = SandboxOptions(
                mode = SandboxMode.MEMORY,
                spectatorMode = true,
                seatDisplayNames = mapOf("p1" to "AI 1", "p2" to "AI 2"),
            ),
        ).use { session ->
            assertTrue(session.isAllAiSpectator)
            assertNull(session.spectatorViewPlayerId, "Spectator defaults to full-map no-fog")
            assertEquals(listOf("p1", "p2"), session.spectatorParticipantIds)
            assertFalse(session.hasAliveBuilder, "Spectator must never expose global build button")
            assertFalse(session.canDeploy, "Spectator must never allow sandbox deployment")
            assertFalse(session.canSurrender)

            // Full-map no-fog sees both far-apart bases simultaneously
            val fullIds = session.observation.units.map { it.unitId }.toSet()
            assertTrue("p1-cc" in fullIds && "p2-cc" in fullIds && "p1-tank" in fullIds && "p2-tank" in fullIds)
            assertNull(session.observation.vision)
            assertNull(session.observation.knowledge)

            // Scoreboard accurately reports per-seat credits, income, mobile units & buildings
            val board = session.spectatorScoreboard
            assertEquals(2, board.size)
            assertEquals(4200L, board[0].credits)
            assertEquals(3800L, board[1].credits)
            assertEquals(1, board[0].mobileUnitCount)
            assertEquals(1, board[0].buildingCount)
            assertFalse(board[0].eliminated)

            // Hotkey `1` switches to p1 effective fog (far p2 units hidden), `2` to p2 fog, `` ` `` / `0` back to full-map
            val proj = MapProjection(1200.0, 1200.0, MapArea(0.0, 0.0, 960.0, 640.0), fillViewport = true, overscrollFence = true)
            val input = SandboxInput(
                session = { session },
                projection = { proj },
                uiPoint = { x, y -> Position(x.toDouble(), 640.0 - y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
            )
            assertTrue(input.keyDown(Input.Keys.NUM_1))
            assertEquals("p1", session.spectatorViewPlayerId)
            val p1Visible = session.observation.units.map { it.unitId }.toSet()
            assertTrue("p1-cc" in p1Visible && "p1-tank" in p1Visible)
            assertFalse("p2-cc" in p1Visible, "Seat 1 effective vision must hide far p2 base in fog")

            assertTrue(input.keyDown(Input.Keys.NUM_2))
            assertEquals("p2", session.spectatorViewPlayerId)
            val p2Visible = session.observation.units.map { it.unitId }.toSet()
            assertTrue("p2-cc" in p2Visible)
            assertFalse("p1-cc" in p2Visible, "Seat 2 effective vision must hide far p1 base in fog")

            assertTrue(input.keyDown(Input.Keys.GRAVE))
            assertNull(session.spectatorViewPlayerId)
            assertTrue(session.observation.units.any { it.unitId == "p1-cc" } && session.observation.units.any { it.unitId == "p2-cc" })

            // Empty-selection HUD projection MUST still expose spectator chrome (8x, perspective bar, scoreboard, badge)
            assertTrue(session.selectedIds.isEmpty() && session.selectedId == null)
            val emptyFullHud = HudSidebarProjection.project(
                session = session,
                menuOpen = false,
                simPaused = false,
                activeRate = OfflineRate.OCTUPLE,
                language = UiLanguage.ZH,
            )
            assertTrue(emptyFullHud.isAllAiSpectator, "Empty selection in all-AI spectator must preserve isAllAiSpectator")
            assertNull(emptyFullHud.spectatorViewPlayerId)
            assertEquals(2, emptyFullHud.spectatorSeats.size)
            assertEquals(UiStrings.get("spectator.badge", UiLanguage.ZH), emptyFullHud.creditsText)
            assertFalse(emptyFullHud.showActionsSection)
            assertFalse(emptyFullHud.hasAliveBuilder)

            assertTrue(input.keyDown(Input.Keys.NUM_1))
            val emptySeat1Hud = HudSidebarProjection.project(
                session = session,
                menuOpen = false,
                simPaused = false,
                activeRate = OfflineRate.OCTUPLE,
                language = UiLanguage.ZH,
            )
            assertTrue(emptySeat1Hud.isAllAiSpectator)
            assertEquals("p1", emptySeat1Hud.spectatorViewPlayerId)
            assertEquals(2, emptySeat1Hud.spectatorSeats.size)
            assertEquals(HudSidebarProjection.formatCredits(4200L), emptySeat1Hud.creditsText)
            assertTrue(input.keyDown(Input.Keys.GRAVE))

            // Read-only inspection works for ANY faction unit, while gameplay commands are strictly blocked
            session.select(Position(960.0, 980.0))
            assertEquals("p2-tank", session.selectedId)
            val hudSnap = HudSidebarProjection.project(
                session = session,
                menuOpen = false,
                simPaused = false,
                activeRate = OfflineRate.OCTUPLE,
                language = UiLanguage.ZH,
            )
            assertTrue(hudSnap.isAllAiSpectator)
            assertEquals(2, hudSnap.spectatorSeats.size)
            assertNotNull(hudSnap.selectionCard)
            assertFalse(hudSnap.showActionsSection, "Spectator selection card must remain strictly read-only")
            assertEquals(HudSidebarProjection.formatCredits(3800L), hudSnap.creditsText)

            assertNull(session.command(Position(500.0, 500.0)), "Spectator must not issue move/attack orders")
            assertNull(session.placeBlueprints(listOf(BlueprintPlacementRequest("landFactory", Position(300.0, 300.0)))), "Spectator must not place blueprints")
            assertFalse(input.keyDown(Input.Keys.B), "Spectator must ignore global build hotkey")

            // 8x elastic pacing respects frame budget
            val clock = OfflineStepClock()
            clock.setRate(OfflineRate.OCTUPLE)
            assertEquals(8, clock.rate.multiplier)
            var fullRuns = 0
            val normalFrame = clock.advanceWithLastFlag(1.0 / 60.0) { fullRuns++ }
            assertEquals(8, normalFrame.executedSteps)
            assertEquals(8, fullRuns)

            var budgetedRuns = 0
            val budgetFrame = clock.advanceWithLastFlag(
                realSeconds = 1.0 / 60.0,
                canContinueFrame = { completed -> completed < 3 },
            ) { budgetedRuns++ }
            assertEquals(3, budgetFrame.executedSteps, "Frame budget guard must cap substeps without stalling render")
            assertEquals(3, budgetedRuns)
        }
    }

    @Test
    fun `lobby delivers 1v1 default, one-click spectator mode, offline de-noising, MapPicker custom tmx, and preview spawn clicks`() {
        val state = SkirmishLobbyState()
        // 1. Out-of-the-box 3-click-to-battle default: 1v1 NORMAL AI + $4,000 standard credits
        assertEquals(2, state.seats.size)
        assertEquals(MatchSeatKind.LOCAL_HUMAN, state.seats[0].kind)
        assertEquals(MatchSeatKind.AI, state.seats[1].kind)
        assertEquals(SkirmishAiDifficulty.NORMAL, state.seats[1].aiDifficulty)
        assertEquals(SkirmishStartingCredits.CREDITS_4000, state.startingCredits)
        assertFalse(state.spectatorMode)

        // 2. Direct preview spawn pin click swaps host spawn point cleanly
        assertEquals(1, state.seats[0].spawnPoint)
        assertEquals(2, state.seats[1].spawnPoint)
        assertTrue(state.clickSpawnPointOnPreview(2))
        assertEquals(2, state.seats[0].spawnPoint)
        assertEquals(1, state.seats[1].spawnPoint)

        // 3. One-click spectator toggle switches to 2..10 pure AI seats and enforces minimum 2 seats
        assertTrue(state.toggleSpectatorMode())
        assertTrue(state.spectatorMode)
        assertTrue(state.seats.all { it.kind == MatchSeatKind.AI })
        assertFalse(state.removeOrKickSeat(0), "Spectator mode must retain at least 2 AI seats")
        assertNotNull(state.addAiSeat(SkirmishAiDifficulty.HARD))
        assertNotNull(state.addAiSeat(SkirmishAiDifficulty.EASY))
        assertEquals(4, state.seats.size)
        state.applyFreeForAllTeams()
        val specConfig = state.buildLaunchConfig()
        assertTrue(specConfig.isAllAiSpectator)
        assertTrue(specConfig.spectatorMode)
        val opts = specConfig.applyToSandboxOptions(SandboxOptions(), allowSandboxDeployment = true)
        assertTrue(opts.spectatorMode)
        assertNull(opts.localPlayerId)
        assertFalse(opts.deploymentEnabled)

        // 4. Offline lobby UI: no `踢出` jargon, no permanent `.tmx` input on lobby, custom `.tmx` tucked in MapPickerScreen
        val skin = object : Skin() {
            override fun newDrawable(name: String?, tint: com.badlogic.gdx.graphics.Color?): com.badlogic.gdx.scenes.scene2d.utils.Drawable =
                com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable()
        }.apply {
            add("white", com.badlogic.gdx.graphics.g2d.TextureRegion(), com.badlogic.gdx.graphics.g2d.TextureRegion::class.java)
            add("white", com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable(), com.badlogic.gdx.scenes.scene2d.utils.Drawable::class.java)
        }
        val font = headlessFont()
        val shell = AppShell(initialRoute = OutGameRoute.SKIRMISH_LOBBY)
        try {
            val lobbyScreen = SkirmishLobbyScreen(
                skin = skin,
                appShell = shell,
                lobbyState = state,
                themeProvider = { UiTheme.DEFAULT },
                iconsProvider = { null },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onNavigateBack = {},
                onOpenMapPicker = { _, _ -> },
                onStartMatch = {},
            )
            lobbyScreen.updateLayout(1280f, 720f)
            val lobbyActions = lobbyScreen.drawnActions().associateBy { it.actionId }
            assertTrue("lobby-spectator-toggle" in lobbyActions)
            assertFalse("lobby-tmx-input" in lobbyActions, "External .tmx path input must be moved out of SkirmishLobbyScreen")
            assertFalse("lobby-tmx-load" in lobbyActions)
            assertEquals(UiStrings.get("lobby.startSpectate"), lobbyActions.getValue("start-match").text)
            assertTrue(lobbyActions.values.none { it.text == "踢出" }, "Offline lobby must never show online '踢出' label")

            // Map preview pin hit-testing locates every spawn pin deterministically without GL draw()
            val pins = lobbyScreen.previewActor.computeSpawnPinRects()
            assertTrue(pins.size >= 4)
            val pin3 = pins.first { it.spawnIndex == 3 }
            assertEquals(3, lobbyScreen.previewActor.hitSpawnPoint(pin3.localX + pin3.size * 0.5f, pin3.localY + pin3.size * 0.5f))

            // MapPickerScreen hosts the collapsible external .tmx loader
            var loadedCustom: MapPickerEntry? = null
            val picker = MapPickerScreen(
                skin = skin,
                themeProvider = { UiTheme.DEFAULT },
                fontsProvider = { null },
                fallbackFontProvider = { font },
                onNavigateOpen = {},
                onNavigateClose = {},
                onLoadCustomTmxPath = { OutGameMapCatalog.defaultEntry() },
            )
            picker.open(null) { loadedCustom = it }
            picker.updateLayout(1280f, 720f)
            val collapsedIds = picker.drawnActions().map { it.actionId }.toSet()
            assertTrue("map-picker-tmx-toggle" in collapsedIds)
            assertFalse("map-picker-tmx-input" in collapsedIds, "Custom .tmx input starts collapsed inside MapPickerScreen")

            picker.setCustomTmxExpanded(true)
            val expandedIds = picker.drawnActions().map { it.actionId }.toSet()
            assertTrue("map-picker-tmx-input" in expandedIds && "map-picker-tmx-load" in expandedIds)
            picker.customTmxPathInput.text = "custom/demo.tmx"
            assertTrue(picker.loadCustomTmxFromInput())
            assertNotNull(loadedCustom)
            picker.close()
            lobbyScreen.close()
        } finally {
            font.dispose()
            skin.dispose()
        }
    }

    @Test
    fun `zoom-to-cursor fixes, 0-frame ripples, health bar always-show and sound playback cooldown plus concurrency cap work`() {
        // 1. Zoom-to-Cursor: right/bottom 1px inclusive boundary + symmetric overscrollFence + smooth damping + live pointer fallback
        val map = MapProjection(2000.0, 2000.0, MapArea(0.0, 0.0, 960.0, 640.0), fillViewport = true, overscrollFence = true)
        map.updateViewportMetrics(960.0, 640.0, rightInset = 232.0, pixelsPerUiUnit = 1.0)
        assertNotNull(map.groundPoint(960.0, 0.0, inclusiveEdges = true), "Rightmost 1px and bottommost 1px must allow zoom")
        assertNotNull(map.groundPoint(0.0, 640.0, inclusiveEdges = true))
        val zoomBeforeEdge = map.camera.zoom
        map.zoomAt(960.0, 0.0, -1.0)
        assertTrue(map.camera.zoom > zoomBeforeEdge, "Scrolling on rightmost/bottommost 1px must zoom")
        assertNull(map.toWorld(960.0, 0.0), "toWorld preserves existing half-open click boundary contract")

        // Inside-map zoom preserves world anchor under cursor without drift
        map.restoreCamera(MapCamera(Position(1000.0, 1000.0), zoom = 2.0))
        val uiCursorX = 320.0
        val uiCursorY = 280.0
        val worldBefore = requireNotNull(map.toWorld(uiCursorX, uiCursorY))
        map.requestSmoothZoomAt(uiCursorX, uiCursorY, scroll = -2.0)
        assertTrue(map.hasPendingSmoothZoom)
        var steps = 0
        while (map.hasPendingSmoothZoom && steps < 60) {
            map.stepSmoothZoom(1.0 / 60.0)
            steps++
        }
        assertFalse(map.hasPendingSmoothZoom, "Smooth zoom must converge cleanly within 1s")
        assertTrue(steps > 1, "Smooth zoom must damp across multiple frames instead of snapping in 1 frame")
        assertTrue(abs(map.x(worldBefore.x) - uiCursorX) < 1.5, "Anchored world point must stay locked under cursor")
        assertTrue(abs(map.y(worldBefore.y) - uiCursorY) < 1.5)

        // ENG-P026-002: panBy keeps pending smooth zoom active and shifts its world anchor orthogonally (zero rubber-band)
        map.restoreCamera(MapCamera(Position(1000.0, 1000.0), zoom = 2.0))
        map.requestSmoothZoomAt(uiCursorX, uiCursorY, scroll = -3.0)
        var baseSteps = 0
        while (map.hasPendingSmoothZoom && baseSteps < 80) {
            map.stepSmoothZoom(1.0 / 60.0)
            baseSteps++
        }
        val zoomOnlyCenter = map.camera.center
        val zoomOnlyFinalZoom = map.camera.zoom

        map.restoreCamera(MapCamera(Position(1000.0, 1000.0), zoom = 2.0))
        map.requestSmoothZoomAt(uiCursorX, uiCursorY, scroll = -3.0)
        assertTrue(map.hasPendingSmoothZoom)
        val centerBeforePan = map.camera.center
        map.panBy(-48.0, 0.0)
        assertTrue(map.hasPendingSmoothZoom, "panBy must preserve pending smooth zoom")
        val panDeltaWorldX = map.camera.center.x - centerBeforePan.x
        assertTrue(panDeltaWorldX > 0.0, "panBy(-48, 0) must move camera center right")
        var panZoomSteps = 0
        while (map.hasPendingSmoothZoom && panZoomSteps < 80) {
            map.stepSmoothZoom(1.0 / 60.0)
            panZoomSteps++
        }
        assertFalse(map.hasPendingSmoothZoom, "Smooth zoom must finish cleanly after concurrent pan")
        assertTrue(abs(map.camera.zoom - zoomOnlyFinalZoom) < 1e-4, "Smooth zoom target must be reached identically despite panBy")
        assertTrue(
            abs(map.camera.center.x - (zoomOnlyCenter.x + panDeltaWorldX)) < 1e-3,
            "Final camera X must equal zoom-only center + pan delta with zero rubber-band " +
                "(expected=${zoomOnlyCenter.x + panDeltaWorldX}, actual=${map.camera.center.x})",
        )

        // SandboxInput.scrolled falls back to liveScreenPointerProvider when pointerPosition == null
        val pack = loadPhaseSevenPack()
        val scenario = buildFogScenario(
            units = pack.units,
            players = listOf(Player("p1", PlayerControl.LOCAL, "team-A"), Player("p2", PlayerControl.AI, "team-B")),
            spawns = listOf(
                UnitSpawn("tank-1", "p1", "c_tank", Position(300.0, 300.0), 0.0),
                UnitSpawn("fac-1", "p1", "landFactory", Position(220.0, 220.0), 0.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(900.0, 900.0), 0.0),
            ),
            balances = mapOf("p1" to 4000L, "p2" to 4000L),
        )
        SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG, localPlayerId = "p1")).use { session ->
            val zoomBefore = map.camera.zoom
            val input = SandboxInput(
                session = { session },
                projection = { map },
                uiPoint = { x, y -> Position(x.toDouble(), 640.0 - y.toDouble()) },
                active = { true },
                editing = { false },
                pressed = { false },
                liveScreenPointerProvider = { 300 to 300 },
                smoothZoomEnabled = false,
            )
            assertTrue(input.scrolled(0f, -1f), "Scroll must succeed even before any mouseMoved event")
            assertTrue(map.camera.zoom > zoomBefore)

            // Scrolling while cursor sits on the rightmost/bottommost 1px edge MUST succeed via SandboxInput.scrolled
            input.mouseMoved(960, 640)
            val zoomBeforeEdgeScroll = map.camera.zoom
            assertTrue(input.scrolled(0f, -1f), "Scroll at rightmost/bottommost 1px edge must not be rejected")
            assertTrue(map.camera.zoom > zoomBeforeEdgeScroll)

            // 2. 0-frame contracting order ripples emitted immediately on order dispatch (before tick())
            session.select(Position(300.0, 300.0))
            val t0 = 1_000_000_000L
            assertIs<ActionResult.Accepted>(session.move(Position(420.0, 320.0)))
            val moveRipples = session.activeOrderRipples()
            assertTrue(moveRipples.any { it.kind == OrderRippleKind.MOVE })
            assertIs<ActionResult.Accepted>(session.attackMove(Position(460.0, 340.0)))
            assertTrue(session.activeOrderRipples().any { it.kind == OrderRippleKind.ATTACK_MOVE })
            assertIs<ActionResult.Accepted>(session.guard(targetPosition = Position(360.0, 300.0)))
            assertTrue(session.activeOrderRipples().any { it.kind == OrderRippleKind.GUARD })

            // Manual expiration check
            session.emitOrderRipple(Position(500.0, 500.0), OrderRippleKind.RALLY, nowNanos = t0)
            assertTrue(session.activeOrderRipples(nowNanos = t0 + 100_000_000L).any { it.kind == OrderRippleKind.RALLY })
            assertTrue(session.activeOrderRipples(nowNanos = t0 + 1_000_000_000L).none { it.kind == OrderRippleKind.RALLY && it.createdAtNanos == t0 })
        }

        // 3. Health bar alwaysShow (Alt / HealthBarDisplayMode.ALWAYS) & UserSettingsStore JSON persistence
        assertFalse(MatchPlayerColors.shouldDrawHealthBar(alive = true, emptyAttachment = false, health = 100.0, maxHealth = 100.0, selected = false, alwaysShow = false))
        assertTrue(MatchPlayerColors.shouldDrawHealthBar(alive = true, emptyAttachment = false, health = 100.0, maxHealth = 100.0, selected = false, alwaysShow = true))

        val tmpDir = Files.createTempDirectory("p024-009-settings-")
        try {
            val settingsFile = tmpDir.resolve("settings.json")
            val store = UserSettingsStore(settingsFile)
            store.update {
                it.copy(
                    inputControlMode = InputControlMode.FORCE_DESKTOP,
                    healthBarDisplayMode = HealthBarDisplayMode.ALWAYS,
                )
            }
            val reloaded = UserSettingsStore(settingsFile).effective
            assertEquals(InputControlMode.FORCE_DESKTOP, reloaded.inputControlMode)
            assertEquals(HealthBarDisplayMode.ALWAYS, reloaded.healthBarDisplayMode)
        } finally {
            tmpDir.toFile().deleteRecursively()
        }

        // 4. SoundPlayback cross-frame replay cooldown & per-event concurrency cap (max 3 voices)
        val combatRoot = fixturesDir().resolve("production-combat/combat")
        val baseCombat = ControlledScenario.load(combatRoot)
        val templateUnitA = baseCombat.units.first { it.ownerPlayerId == "p1" }
        val templateUnitB = baseCombat.units.first { it.ownerPlayerId == "p2" }
        val volleySpawns = buildList {
            for (i in 0 until 5) {
                add(templateUnitA.copy(unitId = "va-$i", position = Position(150.0, 140.0 + i * 24.0)))
                add(templateUnitB.copy(unitId = "vb-$i", position = Position(210.0, 140.0 + i * 24.0)))
            }
        }
        val volleyScene = baseCombat.copy(
            units = volleySpawns,
            combatContract = CombatContract(
                12345,
                -1,
                volleySpawns.mapIndexed { i, u -> u.unitId to (i + 10L) }.toMap(),
                (volleySpawns.size + 20).toLong(),
            ),
        )
        val evId = ResourceId.parse("reforge:events/tank-fire")
        val soundIds = (1..5).map { ResourceId.parse("owned:sounds/shot$it") }
        val basePath = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()
        val preparedMap = soundIds.associateWith { rid ->
            PreparedResourceSound(basePath.resolve("${rid.value.substringAfterLast('/')}.wav"), 1, 22050, 10, 64, "a".repeat(64))
        }
        val resolved5 = ResolvedResourceSounds(
            listOf("owned:test"),
            preparedMap,
            mapOf(evId to ResourceSoundEvent(soundIds.map { ResourceSoundCandidate(it, 1) })),
            emptyMap(),
            emptyMap(),
        )
        val listener = SoundListener(Position(180.0, 200.0), 400f)
        SandboxSession(volleyScene).use { s ->
            var playCalls = 0
            val throttledReasons = mutableListOf<String>()
            var fakeNanos = 1_000_000_000L
            var ticketIdx = 0L
            val initialBatch = s.consumeSounds(listener)
            SoundPlayback(
                initial = initialBatch,
                resources = resolved5,
                factory = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long = (++playCalls).toLong()
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                },
                evidence = ClientEvidence { kind, fields ->
                    if (kind == "sound-play-throttled") throttledReasons += fields["reason"].toString()
                },
                drawTicket = { total -> (ticketIdx++) % total },
            ).use { player ->
                player.nowNanosProvider = { fakeNanos }
                // Wait for real volley step where >= 5 tanks fire simultaneously
                var volleyBatch: AuthorizedSoundBatch? = null
                repeat(400) {
                    s.tick()
                    val b = s.consumeSounds(listener)
                    if (b.sounds.size >= 5) {
                        volleyBatch = b
                        return@repeat
                    }
                }
                val firstVolley = assertNotNull(volleyBatch, "Expected simultaneous multi-tank volley batch")
                player.beginFrame()
                player.consume(firstVolley)
                assertEquals(3, playCalls, "Per-event concurrency cap must limit volley to 3 concurrent voices")
                assertTrue("concurrency-cap" in throttledReasons)

                // Single-file cross-frame cooldown check: adjacent-tick volley (< 3 frames, < 3 steps, < 45ms) is suppressed by cooldown
                val singleScene = baseCombat.copy(units = baseCombat.units.map {
                    if (it.unitId == "b") it.copy(position = Position(220.0, 210.0)) else it
                })
                SandboxSession(singleScene, options = SandboxOptions(deploymentEnabled = true)).use { s2 ->
                    var playCalls2 = 0
                    val throttled2 = mutableListOf<String>()
                    var fakeNs2 = 2_000_000_000L
                    val singleRes = ResolvedResourceSounds(
                        listOf("owned:test"),
                        mapOf(soundIds.first() to preparedMap.getValue(soundIds.first())),
                        mapOf(evId to ResourceSoundEvent(soundIds.first())),
                        emptyMap(),
                        emptyMap(),
                    )
                    SoundPlayback(
                        initial = s2.consumeSounds(listener),
                        resources = singleRes,
                        factory = PlaybackSoundFactory {
                            object : PlaybackSound {
                                override fun play(volume: Float, pitch: Float): Long = (++playCalls2).toLong()
                                override fun stop() = Unit
                                override fun close() = Unit
                            }
                        },
                        evidence = ClientEvidence { kind, fields ->
                            if (kind == "sound-play-throttled") throttled2 += fields["reason"].toString()
                        },
                        drawTicket = { 0L },
                    ).use { p2 ->
                        p2.nowNanosProvider = { fakeNs2 }
                        fun nextShotBatch(): AuthorizedSoundBatch {
                            repeat(600) {
                                s2.tick()
                                val b = s2.consumeSounds(listener)
                                if (b.sounds.isNotEmpty()) return b
                            }
                            error("No combat shot fired")
                        }
                        // Stagger two identical combat pairs by 1 tick so their first shots land 1 step apart (stepDelta == 1 < 3)
                        val tankType = templateUnitA.typeId
                        s2.submitSandboxBatch(
                            SandboxCommand.SpawnBatch(
                                listOf(
                                    SandboxCommand.Deployment("cd-a1", SandboxCommand.Spawn(tankType, Position(155.0, 240.0), "p1", 0.0)),
                                    SandboxCommand.Deployment("cd-b1", SandboxCommand.Spawn(tankType, Position(205.0, 240.0), "p2", 180.0)),
                                ),
                            ),
                        )
                        s2.tick()
                        s2.consumeSounds(listener)
                        s2.submitSandboxBatch(
                            SandboxCommand.SpawnBatch(
                                listOf(
                                    SandboxCommand.Deployment("cd-a2", SandboxCommand.Spawn(tankType, Position(155.0, 275.0), "p1", 0.0)),
                                    SandboxCommand.Deployment("cd-b2", SandboxCommand.Spawn(tankType, Position(205.0, 275.0), "p2", 180.0)),
                                ),
                            ),
                        )
                        p2.beginFrame()
                        val b1 = nextShotBatch()
                        p2.consume(b1)
                        assertEquals(1, playCalls2)

                        // Next frame (< 3 frames, < 3 steps, +16ms < 45ms) -> blocked by cooldown
                        p2.beginFrame()
                        fakeNs2 += 16_000_000L
                        val b2 = nextShotBatch()
                        assertTrue(
                            b2.stepIndex - b1.stepIndex < SoundPlayback.DEFAULT_MIN_REPLAY_COOLDOWN_STEPS,
                            "Expected staggered shots within cooldown steps, got delta=${b2.stepIndex - b1.stepIndex}",
                        )
                        p2.consume(b2)
                        assertEquals(1, playCalls2, "Cross-frame replay cooldown must suppress rapid same-file replay")
                        assertTrue("cooldown" in throttled2)

                        // After 3 frames & >= 45ms -> allowed again
                        repeat(3) { p2.beginFrame() }
                        fakeNs2 += 50_000_000L
                        p2.consume(nextShotBatch())
                        assertEquals(2, playCalls2)
                    }
                }
            }
        }
    }

    @Test
    fun `InputControlMode matrix and live touch-to-desktop hot-swap hide all touch UI and restore desktop UX`() {
        // 1. Complete resolution matrix
        assertFalse(InputControlMode.AUTO.resolveTouchControls(isAndroidPlatform = false, hasExternalPointerOrKeyboard = false))
        assertFalse(InputControlMode.AUTO.resolveTouchControls(isAndroidPlatform = false, hasExternalPointerOrKeyboard = true))
        assertTrue(InputControlMode.AUTO.resolveTouchControls(isAndroidPlatform = true, hasExternalPointerOrKeyboard = false))
        assertFalse(InputControlMode.AUTO.resolveTouchControls(isAndroidPlatform = true, hasExternalPointerOrKeyboard = true))
        assertTrue(InputControlMode.FORCE_TOUCH.resolveTouchControls(isAndroidPlatform = false, hasExternalPointerOrKeyboard = true))
        assertFalse(InputControlMode.FORCE_DESKTOP.resolveTouchControls(isAndroidPlatform = true, hasExternalPointerOrKeyboard = false))

        // 2. BootstrapScreen separates static isAndroidPlatform from live effectiveTouchControls & joystick enablement
        val tmpDir = Files.createTempDirectory("p024-009-android-kb-")
        try {
            val store = UserSettingsStore(tmpDir.resolve("settings.json"))
            val androidScreen = BootstrapScreen(
                touchControls = true,
                openSetup = false,
                userSettingsStore = store,
                isAndroidPlatform = true,
            )
            assertTrue(androidScreen.isAndroidPlatform)
            assertTrue(androidScreen.effectiveTouchControls)
            assertTrue(androidScreen.hostPort.touchControls)
            assertFalse(androidScreen.hostPort.isTouchCameraJoystickEnabled(null), "New-install joystick default is off per ADR-023")
            store.update { it.copy(touchCameraJoystick = true) }
            assertTrue(androidScreen.hostPort.isTouchCameraJoystickEnabled(null))

            // Attaching external mouse/keyboard immediately switches to desktop controls & hides joystick
            androidScreen.setExternalPointerOrKeyboardConnected(true)
            assertTrue(androidScreen.isAndroidPlatform, "Static Android platform flag must remain true")
            assertFalse(androidScreen.effectiveTouchControls)
            assertFalse(androidScreen.hostPort.touchControls)
            assertFalse(androidScreen.hostPort.isTouchCameraJoystickEnabled(null))

            // Settings override FORCE_TOUCH re-enables touch even with external device connected
            store.update { it.copy(inputControlMode = InputControlMode.FORCE_TOUCH) }
            assertTrue(androidScreen.effectiveTouchControls)
            assertTrue(androidScreen.hostPort.isTouchCameraJoystickEnabled(null))

            // Settings override FORCE_DESKTOP forces desktop even after disconnecting external device
            androidScreen.setExternalPointerOrKeyboardConnected(false)
            store.update { it.copy(inputControlMode = InputControlMode.FORCE_DESKTOP) }
            assertFalse(androidScreen.effectiveTouchControls)
            assertFalse(androidScreen.hostPort.isTouchCameraJoystickEnabled(null))

            // 3. HudControlGroupBar live hot-swap hides pinned 3 empty touch slots immediately
            var liveTouch = true
            val skin = object : Skin() {
            override fun newDrawable(name: String?, tint: com.badlogic.gdx.graphics.Color?): com.badlogic.gdx.scenes.scene2d.utils.Drawable =
                com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable()
        }.apply {
            add("white", com.badlogic.gdx.graphics.g2d.TextureRegion(), com.badlogic.gdx.graphics.g2d.TextureRegion::class.java)
            add("white", com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable(), com.badlogic.gdx.scenes.scene2d.utils.Drawable::class.java)
        }
            val font = headlessFont()
            try {
                val groupBar = HudControlGroupBar(
                    skin = skin,
                    touchControlsProvider = { liveTouch },
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    onPcGroupClick = {},
                    onTouchGroupAction = { _, _ -> },
                    hasSelection = { false },
                    allowTouchHold = { true },
                )
                groupBar.update(visible = true, joystickVisible = true, countOf = { 0 }, groupCountsRevision = 1L)
                assertTrue(groupBar.isVisible, "Touch mode pins 3 empty control-group slots")
                assertEquals(3, groupBar.drawnActions().size)

                liveTouch = false
                groupBar.update(visible = true, joystickVisible = false, countOf = { 0 }, groupCountsRevision = 1L)
                assertFalse(groupBar.isVisible, "Switching to keyboard/mouse must hide all pinned empty touch group slots")
                assertTrue(groupBar.drawnActions().isEmpty())
            } finally {
                font.dispose()
                skin.dispose()
            }
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `all-AI spectator read-only inspection exposes factory production queue for non-default seat while keeping action panel empty`() {
        val defs = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units
        val mapEntry = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH).first { it.slug == "ring_atoll" }
        val lobby = SkirmishLobbyState(initialMap = mapEntry, freeSandboxMode = false)
        assertTrue(lobby.setSpectatorMode(true))
        assertEquals(2, lobby.seats.size)
        val config = lobby.buildLaunchConfig().copy(fogMode = SkirmishFogMode.MEMORY, randomSeed = 202609L)
        val built = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = mapEntry.tmxPath ?: Path.of("ring_atoll.tmx"),
            map = mapEntry.mapDefinition,
            definitions = defs,
            launchConfig = config,
        )
        val options = config.applyToSandboxOptions(SandboxOptions()).copy(
            localPlayerId = built.localPlayerId,
            playerColorOverrides = built.playerColorOverrides,
            seatDisplayNames = built.seatDisplayNames,
            seatAiDifficulties = built.seatAiDifficulties,
            spectatorMode = true,
        )
        SandboxSession(built.scenario, options = options).use { session ->
            assertTrue(session.isAllAiSpectator)
            // Advance until p2 (non-default viewer seat) actively produces in any factory or commandCenter
            var p2QueueOwnerId: String? = null
            for (step in 1..1_800) {
                session.tick(publishRenderFrame = (step % 15 == 0))
                if (step % 15 != 0) continue
                val obs = session.observation
                val activeP2Queue = obs.factoryQueues.firstOrNull { fq ->
                    fq.items.isNotEmpty() && obs.units.any { u -> u.unitId == fq.factoryId && u.ownerPlayerId == "p2" && u.alive }
                }
                if (activeP2Queue != null) {
                    p2QueueOwnerId = activeP2Queue.factoryId
                    break
                }
            }
            val factoryId = assertNotNull(p2QueueOwnerId, "Expected p2 AI to enqueue production in full-map spectator view")
            val factoryUnit = assertNotNull(session.observation.units.firstOrNull { it.unitId == factoryId })
            // Select p2's factory in default full-map view (viewerPlayerId == null -> p1 default)
            session.select(factoryUnit.position)
            assertEquals(factoryId, session.selectedId)
            val snapFull = HudSidebarProjection.project(
                session = session,
                menuOpen = false,
                simPaused = false,
                activeRate = OfflineRate.NORMAL,
                language = UiLanguage.ZH,
            )
            val queueFull = assertNotNull(snapFull.queueSection, "Spectator full-map inspection must show p2 factory queue")
            assertEquals(HudQueueKind.PRODUCTION, queueFull.kind)
            assertTrue(queueFull.slots.any { it.typeId != null })
            assertTrue(HudActionProjection.projectActionList(session, language = UiLanguage.ZH).isEmpty)

            // Switch to p2 fog perspective -> queue remains visible and strictly read-only
            assertTrue(session.setSpectatorPerspective("p2"))
            val snapP2 = HudSidebarProjection.project(
                session = session,
                menuOpen = false,
                simPaused = false,
                activeRate = OfflineRate.NORMAL,
                language = UiLanguage.ZH,
            )
            val queueP2 = assertNotNull(snapP2.queueSection, "Spectator seat-2 inspection must show p2 factory queue")
            assertEquals(HudQueueKind.PRODUCTION, queueP2.kind)
            assertTrue(HudActionProjection.projectActionList(session, language = UiLanguage.ZH).isEmpty)
        }
    }

    @Test
    fun `Android external keyboard-mouse keeps BACK key in-match pop stack via static isAndroidPlatform`() = withHeadlessGdx {
        var menuOpen = true
        var dirtyCount = 0
        var outGameBackCalls = 0
        val skin = object : Skin() {
            override fun newDrawable(name: String?, tint: com.badlogic.gdx.graphics.Color?): com.badlogic.gdx.scenes.scene2d.utils.Drawable =
                com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable()
        }.apply {
            add("white", com.badlogic.gdx.graphics.g2d.TextureRegion(), com.badlogic.gdx.graphics.g2d.TextureRegion::class.java)
            add("white", com.badlogic.gdx.scenes.scene2d.utils.BaseDrawable(), com.badlogic.gdx.scenes.scene2d.utils.Drawable::class.java)
        }
        val font = headlessFont()
        val prevGl = com.badlogic.gdx.Gdx.gl
        val prevGl20 = com.badlogic.gdx.Gdx.gl20
        val glStub = java.lang.reflect.Proxy.newProxyInstance(
            com.badlogic.gdx.graphics.GL20::class.java.classLoader,
            arrayOf(com.badlogic.gdx.graphics.GL20::class.java),
        ) { _, method, _ ->
            when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Float::class.javaPrimitiveType -> 0f
                else -> null
            }
        } as com.badlogic.gdx.graphics.GL20
        com.badlogic.gdx.Gdx.gl = glStub
        com.badlogic.gdx.Gdx.gl20 = glStub
        val headlessViewport = object : com.badlogic.gdx.utils.viewport.Viewport() {
            override fun apply(centerCamera: Boolean) = Unit
            override fun update(screenWidth: Int, screenHeight: Int, centerCamera: Boolean) {
                setScreenBounds(0, 0, screenWidth, screenHeight)
            }
        }.apply {
            camera = com.badlogic.gdx.graphics.OrthographicCamera()
            setWorldSize(960f, 640f)
        }
        val fakeStage = com.badlogic.gdx.scenes.scene2d.Stage(
            headlessViewport,
            java.lang.reflect.Proxy.newProxyInstance(
                com.badlogic.gdx.graphics.g2d.Batch::class.java.classLoader,
                arrayOf(com.badlogic.gdx.graphics.g2d.Batch::class.java),
            ) { _, method, _ ->
                when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            } as com.badlogic.gdx.graphics.g2d.Batch,
        )
        try {
            val pack = loadPhaseSevenPack()
            val scenario = buildFogScenario(
                units = pack.units,
                players = listOf(Player("p1", PlayerControl.LOCAL, "team-A"), Player("p2", PlayerControl.AI, "team-B")),
                spawns = listOf(
                    UnitSpawn("p1-cc", "p1", "commandCenter", Position(180.0, 180.0), 0.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(900.0, 900.0), 0.0),
                ),
                balances = mapOf("p1" to 4000L, "p2" to 4000L),
            )
            SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG, localPlayerId = "p1")).use { session ->
                val mapProj = MapProjection(1200.0, 1200.0)
                val mapInput = SandboxInput(
                    session = { session },
                    projection = { mapProj },
                    uiPoint = { x, y -> Position(x.toDouble(), y.toDouble()) },
                    active = { true },
                    editing = { false },
                    pressed = { false },
                )
                val hudActionPanel = HudActionPanel(
                    skin = skin,
                    stage = fakeStage,
                    touchControlsProvider = { false },
                    fontsProvider = { null },
                    fallbackFontProvider = { font },
                    unitIconProvider = { null },
                    commandIconProvider = { null },
                    onCommonCommand = {},
                    onExclusiveAction = { _, _ -> },
                    onDisabledFlash = {},
                )
                val msgState = MatchMessageStreamState()
                val msgOverlay = MatchMessageFeedOverlay(skin, msgState, { null }, { font }, { 0 to 0 }, {})
                val settleOverlay = MatchSettlementOverlay(skin, { null }, { font }, {}, {}, {}, {})
                val tfStyle = com.badlogic.gdx.scenes.scene2d.ui.TextField.TextFieldStyle().apply { this.font = font; fontColor = com.badlogic.gdx.graphics.Color.WHITE }
                val cmdField = com.badlogic.gdx.scenes.scene2d.ui.TextField("", tfStyle)
                val host = object : InGameShortcutHost {
                    override val touchControls: Boolean = false
                    override val isAndroidPlatform: Boolean = true
                    override val development: Boolean = false
                    override val actorsInitialized: Boolean = false
                    override val stage = fakeStage
                    override val session: SandboxSession = session
                    override val graphics: SandboxGraphics? = null
                    override val stepClock = OfflineStepClock()
                    override val hudMenuOpen: Boolean get() = menuOpen
                    override val inMatchSettingsOpen: Boolean = false
                    override val commandConsoleOpen: Boolean = false
                    override val debugLayerState = HudDebugLayerState()
                    override val messageStreamState = msgState
                    override val uiAudio = ClientUiAudioRouter(
                        soundFactory = { error("unused") },
                        effectiveVolumeProvider = { 0f },
                    )
                    override val hudActionPanel = hudActionPanel
                    override val messageFeedOverlay = msgOverlay
                    override val settlementOverlay = settleOverlay
                    override val minimapActor = com.badlogic.gdx.scenes.scene2d.Actor()
                    override val mapInput = mapInput
                    override val commandField = cmdField
                    override fun cameraJoystickActive(paused: Boolean): Boolean = false
                    override fun clearCameraJoystick(event: String, generation: Long, systemPointer: Int?) {}
                    override fun toggleDebugLayer(generation: Long) {}
                    override fun toggleDebugSubLayer(layer: String, generation: Long) {}
                    override fun openCommandConsole(generation: Long, swallowKeyTyped: Boolean) {}
                    override fun closeCommandConsole(generation: Long) {}
                    override fun submitCommandConsoleLine() {}
                    override fun togglePauseInternal(generation: Long) {}
                    override fun setHudMenuOpen(open: Boolean) { menuOpen = open }
                    override fun resumeFromPause(generation: Long) {}
                    override fun cancelInput(generation: Long) {}
                    override fun closeOutGameDropdowns(): Boolean = false
                    override fun hasActiveShellModal(): Boolean = false
                    override fun closeShellModal() {}
                    override fun closeInMatchSettings() {}
                    override fun notifyHudDirty() { dirtyCount++ }
                }
                val router = InGameShortcutRouter(host)
                val processor = router.createPreStageInputProcessor(
                    viewport = com.badlogic.gdx.utils.viewport.ScreenViewport(),
                    battlefieldWidthProvider = { 960f },
                    battlefieldHeightProvider = { 640f },
                    isHostPaused = { false },
                    isHostLoading = { false },
                    activeGenerationProvider = { 1L },
                    onOutGameEscapeOrBack = { outGameBackCalls++; true },
                    onOutGameKeyDown = { false },
                )
                // Pressing Android BACK while external KB/Mouse is active (touchControls == false, isAndroidPlatform == true)
                // MUST pop the in-match menu rather than leaking to host leaveMatch!
                assertTrue(processor.keyDown(Input.Keys.BACK), "Android BACK must be handled in-match even under external KB/Mouse")
                assertFalse(menuOpen, "Android BACK must close in-match HUD menu")
                assertEquals(0, outGameBackCalls)
                assertTrue(dirtyCount > 0)

                for (rate in listOf(2, 4, 8, 8)) {
                    assertTrue(processor.keyDown(Input.Keys.EQUALS))
                    assertEquals(rate, host.stepClock.rate.multiplier)
                }
                for (rate in listOf(4, 2, 1, 1)) {
                    assertTrue(processor.keyDown(Input.Keys.MINUS))
                    assertEquals(rate, host.stepClock.rate.multiplier)
                }

                // Pressing Android BACK again while in target mode cancels target mode cleanly
                assertTrue(mapInput.beginBlueprintCopyArea())
                assertTrue(mapInput.hasActiveTargetState)
                assertTrue(processor.keyDown(Input.Keys.BACK))
                assertFalse(mapInput.hasActiveTargetState, "Android BACK must cancel active target mode under external KB/Mouse")
            }
        } finally {
            fakeStage.dispose()
            font.dispose()
            skin.dispose()
            com.badlogic.gdx.Gdx.gl = prevGl
            com.badlogic.gdx.Gdx.gl20 = prevGl20
        }
    }
}

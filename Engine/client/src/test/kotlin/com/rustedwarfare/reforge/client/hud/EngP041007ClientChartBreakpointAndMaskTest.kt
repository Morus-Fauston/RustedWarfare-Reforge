package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.session.SandboxMode
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.observeMatchTimelineSeries
import com.rustedwarfare.reforge.client.session.seekReplayTo
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import kotlin.test.*

class EngP041007ClientChartBreakpointAndMaskTest {
    private fun builtInPack(): ContentPackChoice {
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        return ContentPackChoice(loaded, loaded.units.keys.first())
    }

    private fun openMap(w: Int = 72, h: Int = 48): MapDefinition =
        MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h) { 1 },
            blocking = BlockingGrid(w, h, BooleanArray(w * h)),
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { true }),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h)),
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h)),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h)),
            mapProperties = mapOf("disableAi" to "true"),
        )

    private fun assertClientObservationsFieldEqual(a: PlayerObservation, b: PlayerObservation, msg: String) {
        assertEquals(a.playerId, b.playerId, "$msg: playerId")
        assertEquals(a.stepIndex, b.stepIndex, "$msg: stepIndex")
        assertEquals(a.simulationTime, b.simulationTime, "$msg: simulationTime")
        assertEquals(a.vision == null, b.vision == null, "$msg: hasVision")
        assertEquals(a.vision?.epoch, b.vision?.epoch, "$msg: vision.epoch")
        assertEquals(a.vision?.basicCells, b.vision?.basicCells, "$msg: vision.basicCells")
        assertEquals(a.vision?.effectiveCells, b.vision?.effectiveCells, "$msg: vision.effectiveCells")
        assertEquals(a.knowledge == null, b.knowledge == null, "$msg: hasKnowledge")
        assertEquals(a.knowledge?.revision, b.knowledge?.revision, "$msg: knowledge.revision")
        assertEquals(a.units, b.units, "$msg: units")
        assertEquals(a.events, b.events, "$msg: events")
        assertEquals(a.actionResults, b.actionResults, "$msg: actionResults")
        assertEquals(a.projectiles, b.projectiles, "$msg: projectiles")
        assertEquals(a.projectileEvents, b.projectileEvents, "$msg: projectileEvents")
        assertEquals(a.balance, b.balance, "$msg: balance")
        assertEquals(a.credits, b.credits, "$msg: credits")
        assertEquals(a.factoryQueues, b.factoryQueues, "$msg: factoryQueues")
        assertEquals(a.upgradeQueues, b.upgradeQueues, "$msg: upgradeQueues")
        assertEquals(a.weapons, b.weapons, "$msg: weapons")
        assertEquals(a.matchOutcome, b.matchOutcome, "$msg: matchOutcome")
        assertEquals(a.constructionBlueprints, b.constructionBlueprints, "$msg: constructionBlueprints")
        assertEquals(a.destroyedBuildings, b.destroyedBuildings, "$msg: destroyedBuildings")
        assertEquals(a.fogBuildingGhosts, b.fogBuildingGhosts, "$msg: fogBuildingGhosts")
        assertEquals(a.playableZone, b.playableZone, "$msg: playableZone")
        assertEquals(a.objectives, b.objectives, "$msg: objectives")
        assertEquals(a.worldTexts, b.worldTexts, "$msg: worldTexts")
        assertEquals(a.screenTexts, b.screenTexts, "$msg: screenTexts")
        for (row in 0 until a.mapHeightTiles) {
            for (col in 0 until a.mapWidthTiles) {
                assertEquals(a.isCellKnown(col, row), b.isCellKnown(col, row), "$msg: isCellKnown($col,$row)")
            }
        }
    }

    @Test
    fun midMatchEliminatedOverlayMasksForeignStatsUnderNormalAndDeveloperModeUntilMatchFinishes() {
        val pack = builtInPack()
        val defs = pack.content.units
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "team-A"),
            Player("p2", PlayerControl.AI, "team-A"),
            Player("p3", PlayerControl.AI, "team-B"),
        )
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(160.0, 200.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(160.0, 520.0), 0.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", Position(1200.0, 200.0), 180.0),
            UnitSpawn("p3-fac", "p3", "landFactory", Position(1200.0, 340.0), 180.0),
        )
        val base = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(defs))
        val scene = base.copy(
            scenarioId = "p041-007-client-mask",
            map = openMap(),
            players = players,
            units = spawns,
            unitDefinitions = defs,
            combatContract = CombatContract(
                worldSeed = 41007,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, u -> u.unitId to (idx + 10L) }.toMap(),
                nextObjectId = spawns.size + 30L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 6_000L }),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.STANDARD, incomeMultiplier = 1.0f),
        )

        for (devMode in listOf(false, true)) {
            val opts = SandboxOptions(
                mode = SandboxMode.MEMORY,
                shareAlliedVision = true,
                deploymentEnabled = devMode,
                developerMode = devMode,
                localPlayerId = "p1",
            )
            SandboxSession(scene, options = opts).use { sessionA ->
                SandboxSession(scene, options = opts).use { sessionB ->
                    // In sessionB, enemy p3 produces a tank inside black fog!
                    val ctxB = sessionB.commandContextInternal
                    assertIs<ActionResult.Accepted>(
                        ctxB.submit(ProduceAction("p3-prod", "p3", "p3-fac", "c_tank", "%032x".format(7), ctxB.world)),
                    )
                    repeat(620) {
                        sessionA.tick()
                        sessionB.tick()
                    }
                    // Fog observation & timeline query must be identical regardless of developerMode!
                    assertClientObservationsFieldEqual(sessionA.observation, sessionB.observation, "developerMode=$devMode")
                    assertTrue(sessionB.observeMatchTimelineSeries().samples.isEmpty())

                    // Local human p1 surrenders mid-2v2 while ally p2 vs enemy p3 remains ONGOING
                    assertIs<ActionResult.Accepted>(sessionA.surrender())
                    assertIs<ActionResult.Accepted>(sessionB.surrender())
                    sessionA.tick()
                    sessionB.tick()
                    val midOutB = assertNotNull(sessionB.matchOutcome)
                    assertFalse(midOutB.isFinished)
                    assertClientObservationsFieldEqual(sessionA.observation, sessionB.observation, "midMatch-elim-devMode=$devMode")
                    assertTrue(SettlementReportFormatting.shouldMaskMidMatchStats(sessionB, midOutB))
                    assertFalse(SettlementReportFormatting.shouldMaskMidMatchSeatRow(sessionB, midOutB, "p1"))
                    assertTrue(SettlementReportFormatting.shouldMaskMidMatchSeatRow(sessionB, midOutB, "p2"))
                    assertTrue(SettlementReportFormatting.shouldMaskMidMatchSeatRow(sessionB, midOutB, "p3"))

                    // Finish match -> masking turns off and p3's real produced unit count unlocks!
                    assertIs<ActionResult.Accepted>(ctxB.submit(SurrenderAction("p3-end", "p3", ctxB.world)))
                    sessionB.tick()
                    val endOutB = assertNotNull(sessionB.matchOutcome)
                    assertTrue(endOutB.isFinished)
                    assertFalse(SettlementReportFormatting.shouldMaskMidMatchStats(sessionB, endOutB))
                    assertFalse(SettlementReportFormatting.shouldMaskMidMatchSeatRow(sessionB, endOutB, "p3"))
                    assertTrue(endOutB.playerStats.single { it.playerId == "p3" }.unitsProduced >= 1)
                }
            }
        }
    }

    @Test
    fun chartDrawsExactStepBreakpointAtNon300EliminationAndCachesExpandedSeriesAcrossNonSampleReplayTicks() {
        val pack = builtInPack()
        val defs = pack.content.units
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "team-A"),
            Player("p2", PlayerControl.AI, "team-A"),
            Player("p3", PlayerControl.AI, "team-B"),
        )
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(160.0, 200.0), 0.0),
            UnitSpawn("p1-t1", "p1", "c_tank", Position(240.0, 200.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(160.0, 480.0), 0.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", Position(1200.0, 200.0), 180.0),
            UnitSpawn("neu-h", NeutralSeats.HOSTILE_ID, "c_tank", Position(600.0, 200.0), 0.0),
        )
        val base = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(defs))
        val scene = base.copy(
            scenarioId = "p041-007-chart-bp-cache",
            map = openMap(),
            players = players,
            units = spawns,
            unitDefinitions = defs,
            combatContract = CombatContract(
                worldSeed = 41008,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, u -> u.unitId to (idx + 10L) }.toMap(),
                nextObjectId = spawns.size + 30L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 4_000L }),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.ELIMINATION, incomeMultiplier = 1.0f),
        )

        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, scene.scenarioId)
        val tape = OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 101L)
            for (s in 0L..309L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            // At step 310, give p1 +600 credits & a hostile kill before eliminating p1 at step 320!
            host.submit(SandboxCommandRequest(1L, host.context.world, host.generation, "/credits p1 +600"))
            host.submit(SandboxCommandRequest(2L, host.context.world, host.generation, "/damage neu-h 99999 source=p1"))
            for (s in 310L..319L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            host.submit(SandboxCommandRequest(3L, host.context.world, host.generation, "/destroy p1-cc"))
            host.submit(SandboxCommandRequest(4L, host.context.world, host.generation, "/destroy p1-t1"))
            for (s in 320L..620L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }

        SandboxSession(scene, playback = ReplayDriver(tape, scene.map, defs)).use { replay ->
            val panel = MatchTimelineChartPanel(
                skin = Skin(),
                fontsProvider = { null },
                fallbackFontProvider = { error("headless test") },
                embedded = false,
            )
            // Seek to step 300 first (samples = [0, 300])
            assertNotNull(replay.seekReplayTo(300L))
            panel.updateFloatingOverlay(true, replay, 1020f, 72f, 720f, DisplaySafeInsets.ZERO, UiLanguage.ZH)
            val reloadsAt300 = panel.seriesReloadCountForTest
            assertEquals(1L, reloadsAt300)

            // Step through 301..319 (no new sample, no elimination): toSeries() / seriesReloadCount MUST NOT increase!
            val ctx300 = replay.commandContextInternal
            val toSeriesBefore301 = ctx300.matchTimelineSeriesMaterializationCount(ctx300.world)
            for (s in 301L..319L) {
                replay.tick()
                panel.refreshSeries(replay)
            }
            assertEquals(toSeriesBefore301, ctx300.matchTimelineSeriesMaterializationCount(ctx300.world))
            assertEquals(reloadsAt300, panel.seriesReloadCountForTest, "Non-sample replay ticks 301..319 must hit chart cache (0 rebuilds)")

            // Step 320 triggers p1 elimination -> seriesRevision increments once, cache reloads!
            replay.tick()
            panel.refreshSeries(replay)
            assertEquals(reloadsAt300 + 1L, panel.seriesReloadCountForTest, "Elimination at step 320 must refresh series cache once")

            // Step through 321..599 (279 ticks with no new 300-step sample): 0 additional toSeries() calls!
            val ctx320 = replay.commandContextInternal
            val toSeriesBefore321 = ctx320.matchTimelineSeriesMaterializationCount(ctx320.world)
            for (s in 321L..599L) {
                replay.tick()
                panel.refreshSeries(replay)
            }
            val toSeriesAt599 = ctx320.matchTimelineSeriesMaterializationCount(ctx320.world)
            assertEquals(toSeriesBefore321, toSeriesAt599, "279 non-sample ticks 321..599 must incur 0 toSeries() calls")
            assertEquals(reloadsAt300 + 1L, panel.seriesReloadCountForTest)

            // Advance step 600 -> reloads once on 300-step sample; steps 601..619 -> 0 reloads; step 620 (end of tape) -> viewerScope end transition!
            replay.tick()
            panel.refreshSeries(replay)
            assertEquals(reloadsAt300 + 2L, panel.seriesReloadCountForTest)
            for (s in 601L..619L) {
                replay.tick()
                panel.refreshSeries(replay)
            }
            assertEquals(reloadsAt300 + 2L, panel.seriesReloadCountForTest, "Non-sample ticks 601..619 must incur 0 reloads")
            replay.tick()
            panel.refreshSeries(replay)
            assertEquals(reloadsAt300 + 3L, panel.seriesReloadCountForTest)

            val series = replay.observeMatchTimelineSeries()
            val p1Idx = series.participantIds.indexOf("p1")
            assertTrue(p1Idx >= 0)
            val bp = assertNotNull(series.eliminationBreakpoints["p1"])
            assertEquals(320L, bp.stepIndex)

            // Verify UNIT_COUNT and ARMY_VALUE drop vertically at exact step 320 (NOT linearly interpolated across 300..600!)
            val unitMarker = assertNotNull(MatchTimelineChartPanel.resolveEliminationMarkerPoint(series, p1Idx, MatchTimelineMetric.UNIT_COUNT))
            assertEquals(320L to 0L, unitMarker, "Elimination cross for UNIT_COUNT must sit at exact (320, 0), not ~0.933*N interpolation")
            val unitPoints = MatchTimelineChartPanel.buildPlayerPlotPoints(series, p1Idx, MatchTimelineMetric.UNIT_COUNT)
            val u300 = series.samples.first { it.stepIndex == 300L }.players[p1Idx].unitCount.toLong()
            assertTrue(u300 >= 2L)
            assertTrue(unitPoints.contains(300L to u300))
            assertTrue(unitPoints.contains(320L to u300), "Pre-elimination count must hold horizontally until step 320")
            assertTrue(unitPoints.contains(320L to 0L), "Unit count must drop vertically to 0 at step 320")
            assertTrue(unitPoints.contains(600L to 0L), "Unit count must stay 0 horizontally at step 600")

            val armyMarker = assertNotNull(MatchTimelineChartPanel.resolveEliminationMarkerPoint(series, p1Idx, MatchTimelineMetric.ARMY_VALUE))
            assertEquals(320L to 0L, armyMarker)

            // Verify TOTAL_INCOME and KILL_VALUE step to exact elimination totals at step 320 and stay flat horizontal to 600!
            val incomeMarker = assertNotNull(MatchTimelineChartPanel.resolveEliminationMarkerPoint(series, p1Idx, MatchTimelineMetric.TOTAL_INCOME))
            assertEquals(320L to bp.totalIncomeCredits, incomeMarker)
            val incomePoints = MatchTimelineChartPanel.buildPlayerPlotPoints(series, p1Idx, MatchTimelineMetric.TOTAL_INCOME)
            assertTrue(incomePoints.contains(320L to bp.totalIncomeCredits))
            assertTrue(incomePoints.contains(600L to bp.totalIncomeCredits))

            val killMarker = assertNotNull(MatchTimelineChartPanel.resolveEliminationMarkerPoint(series, p1Idx, MatchTimelineMetric.KILL_VALUE))
            assertEquals(320L to bp.killValueCredits, killMarker)
            assertTrue(bp.killValueCredits > 0L)
            val killPoints = MatchTimelineChartPanel.buildPlayerPlotPoints(series, p1Idx, MatchTimelineMetric.KILL_VALUE)
            assertTrue(killPoints.contains(320L to bp.killValueCredits))
            assertTrue(killPoints.contains(600L to bp.killValueCredits))
        }
    }
}

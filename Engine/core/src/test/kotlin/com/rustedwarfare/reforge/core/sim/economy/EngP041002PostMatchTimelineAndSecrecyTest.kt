package com.rustedwarfare.reforge.core.sim.economy

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.replay.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class EngP041002PostMatchTimelineAndSecrecyTest {
    @TempDir lateinit var tempDir: Path

    private fun builtInPack(): LoadedContentPack =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value

    private fun openMap(
        w: Int = 80,
        h: Int = 60,
        poolTiles: List<Pair<Int, Int>> = emptyList(),
    ): com.rustedwarfare.reforge.core.content.MapDefinition {
        val pools = BooleanArray(w * h)
        for ((col, row) in poolTiles) {
            if (col in 0 until w && row in 0 until h) pools[row * w + col] = true
        }
        return com.rustedwarfare.reforge.core.content.MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h) { 1 },
            blocking = com.rustedwarfare.reforge.core.content.BlockingGrid(w, h, BooleanArray(w * h) { false }),
            waterBlockingOverride = com.rustedwarfare.reforge.core.content.BlockingGrid(w, h, BooleanArray(w * h) { false }),
            hoverBlockingOverride = com.rustedwarfare.reforge.core.content.BlockingGrid(w, h, BooleanArray(w * h) { false }),
            overCliffBlockingOverride = com.rustedwarfare.reforge.core.content.BlockingGrid(w, h, BooleanArray(w * h) { false }),
            overCliffWaterBlockingOverride = com.rustedwarfare.reforge.core.content.BlockingGrid(w, h, BooleanArray(w * h) { false }),
            resourcePoolsOverride = pools,
        )
    }

    private fun baseScenario(
        pack: LoadedContentPack,
        players: List<Player>,
        units: List<UnitSpawn>,
        winMode: MatchWinMode = MatchWinMode.ELIMINATION,
        initialBalances: Map<String, Long> = players.associate { it.playerId to 4_000L },
    ): Scenario {
        val base = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.units))
        val poolTiles = units
            .filter { it.typeId.startsWith("extractor") }
            .map { (it.position.x / 20.0).toInt() to (it.position.y / 20.0).toInt() }
        return base.copy(
            scenarioId = "p041-002-timeline-test",
            map = openMap(poolTiles = poolTiles),
            players = players,
            units = units,
            unitDefinitions = pack.units,
            combatContract = CombatContract(
                worldSeed = 41002,
                initialFrameCounter = -1,
                unitObjectIds = units.mapIndexed { idx, u -> u.unitId to (idx + 10L) }.toMap(),
                nextObjectId = units.size + 20L,
            ),
            economyContract = EconomyContract(initialBalances),
            matchRulesContract = MatchRulesContract(winMode = winMode, incomeMultiplier = 1.0f),
        )
    }

    @Test
    fun kernelSecrecyGateBlocksMidMatchEvenAfterLocalEliminationAndAllowsReplayFinishedAndPureAi() {
        val pack = builtInPack()
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "blue"),
            Player("p2", PlayerControl.AI, "blue"),
            Player("p3", PlayerControl.AI, "red"),
            Player(NeutralSeats.PASSIVE_ID, PlayerControl.AI, "neutral"),
            Player(NeutralSeats.HOSTILE_ID, PlayerControl.AI, "neutral"),
        )
        val units = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(300.0, 300.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(360.0, 300.0), 0.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", Position(1200.0, 300.0), 180.0),
            UnitSpawn("neu-p", NeutralSeats.PASSIVE_ID, "c_tank", Position(750.0, 300.0), 0.0),
            UnitSpawn("neu-h", NeutralSeats.HOSTILE_ID, "c_tank", Position(820.0, 300.0), 0.0),
        )
        val scene = baseScenario(pack, players, units)

        val ctx = SimulationContext()
        try {
            assertIs<InitResult.Accepted>(ctx.initialize(scene))
            for (s in 0L..320L) ctx.advance(Step(s, 1.0, "sim-tick"))

            // 1) Live ongoing match with human seat -> MUST hard-return empty!
            assertTrue(ctx.observeMatchTimeline(ctx.world).isEmpty(), "Mid-match human game must return empty timeline")
            assertTrue(ctx.observeMatchTimelineSeries(ctx.world).samples.isEmpty())

            // 2) Local human surrenders while teammate p2 vs p3 is still ongoing -> STILL hard-return empty!
            assertIs<ActionResult.Accepted>(ctx.submit(SurrenderAction("surr-p1", "p1", ctx.world)))
            assertEquals(MatchOutcomeKind.ONGOING, ctx.observe().matchOutcome?.kind)
            assertTrue(ctx.observeMatchTimeline(ctx.world).isEmpty(), "Eliminated local seat in ongoing team match must still be gated")

            // 3) Advance past step 600 and finish match -> timeline unlocks with exact neutral filtering & flat line for p1!
            for (s in 321L..620L) ctx.advance(Step(s, 1.0, "sim-tick"))
            assertIs<ActionResult.Accepted>(ctx.submit(SurrenderAction("surr-p3", "p3", ctx.world)))
            assertEquals(MatchOutcomeKind.TEAM_VICTORY, ctx.observe().matchOutcome?.kind)

            val series = ctx.observeMatchTimelineSeries(ctx.world)
            assertEquals(listOf("p1", "p2", "p3"), series.participantIds, "Neutral -3/-2 seats must be excluded from series")
            assertEquals(listOf(0L, 300L, 600L, 620L), series.samples.map { it.stepIndex })
            assertEquals(320L, series.eliminatedAtSteps["p1"])
            assertEquals(620L, series.eliminatedAtSteps["p3"])

            // Post-elimination p1 keeps flat horizontal line: armyValue=0, unitCount=0, constant income/kill
            val at300 = series.samples[1].players.single { it.playerId == "p1" }
            val at600 = series.samples[2].players.single { it.playerId == "p1" }
            val at620 = series.samples[3].players.single { it.playerId == "p1" }
            assertTrue(at300.unitCount > 0)
            assertEquals(0, at600.unitCount)
            assertEquals(0L, at600.armyValueCredits)
            assertEquals(0, at620.unitCount)
            assertEquals(0L, at620.armyValueCredits)
            assertEquals(at600.totalIncomeCredits, at620.totalIncomeCredits)
            assertEquals(at600.killValueCredits, at620.killValueCredits)
        } finally {
            ctx.close()
        }

        // 4) Pure all-AI spectator match -> unlocked live mid-match!
        val allAi = scene.copy(players = players.map { it.copy(control = PlayerControl.AI) })
        val aiCtx = SimulationContext()
        try {
            assertIs<InitResult.Accepted>(aiCtx.initialize(allAi))
            assertTrue(aiCtx.isPureAiSpectatorScenario)
            for (s in 0L..305L) aiCtx.advance(Step(s, 1.0, "sim-tick"))
            val samples = aiCtx.observeMatchTimeline(aiCtx.world)
            assertEquals(listOf(0L, 300L), samples.map { it.stepIndex })
        } finally {
            aiCtx.close()
        }

        // 5) Read-only replay of human match -> unlocked live mid-replay!
        val id = ReplayIdentity("v0.11.16", "f".repeat(64), "scene:p041-002")
        val tape = OfflineSandboxHost(scene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 9L)
            for (s in 0L..310L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        ReplayDriver(tape, scene.map, pack.units).use { driver ->
            for (s in 0L..305L) driver.advance(false)
            assertTrue(driver.host.context.isReplayWorld)
            assertEquals(listOf(0L, 300L), driver.host.context.observeMatchTimeline(driver.host.context.world).map { it.stepIndex })
        }
    }

    @Test
    fun fourMetricRulesExcludeRefundFarmingCreditHostileNeutralKillsAndAccumulateUpgradeCost() {
        val pack = builtInPack()
        val costTable = UnitCumulativeCostTable.build(pack.units)
        // Verify upgraded T2 extractor accumulates base + upgrade price!
        val t1Cost = costTable.costOf("extractorT1")
        val t2Cost = costTable.costOf("extractorT2")
        assertTrue(t1Cost > 0L, "extractorT1 base cost should be > 0")
        assertTrue(t2Cost > t1Cost, "extractorT2 cumulative cost ($t2Cost) must exceed extractorT1 ($t1Cost)")

        val tankCost = costTable.costOf("c_tank")
        assertTrue(tankCost > 0L)

        val players = listOf(
            Player("p1", PlayerControl.AI, "blue"),
            Player("p2", PlayerControl.AI, "red"),
        )
        val units = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(300.0, 300.0), 0.0),
            UnitSpawn("p1-fac", "p1", "landFactory", Position(380.0, 300.0), 0.0),
            UnitSpawn("p1-ext2", "p1", "extractorT2", Position(440.0, 300.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(1300.0, 300.0), 180.0),
            UnitSpawn("neu-hostile", NeutralSeats.HOSTILE_ID, "c_tank", Position(600.0, 300.0), 0.0),
            UnitSpawn("neu-passive", NeutralSeats.PASSIVE_ID, "c_tank", Position(660.0, 300.0), 0.0),
            UnitSpawn("p2-remove-target", "p2", "c_tank", Position(720.0, 300.0), 0.0),
        )
        val scene = baseScenario(pack, players, units)

        OfflineSandboxHost(scene, deploymentEnabled = true).use { host ->
            val ctx = host.context
            host.advance(Step(0L, 1.0, "sim-tick"))
            val sample0 = ctx.observeMatchTimeline(ctx.world).single()
            val p1At0 = sample0.players.single { it.playerId == "p1" }
            assertEquals(4_000L, p1At0.totalIncomeCredits, "Step 0 income should start at initial balance")
            assertEquals(
                costTable.costOf("commandCenter") + costTable.costOf("landFactory") + t2Cost,
                p1At0.armyValueCredits,
                "Living army value must accumulate T2 upgrade cost",
            )

            // Queue and immediately cancel production 3 times -> refund must NOT inflate cumulative income!
            repeat(3) { i ->
                val nonce = "%032x".format(i + 1)
                assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("q-$i", "p1", "p1-fac", "c_tank", nonce, ctx.world)))
                assertIs<ActionResult.Accepted>(ctx.submit(CancelProductionAction("c-$i", "p1", "p1-fac", "c_tank", ctx.world)))
            }
            val incomeBeforePrimitives = ctx.currentStepState.matchTimeline!!.cumulativeIncomeCredits[0]

            // Positive /credits +500 MUST count toward cumulative income; negative /credits -200 must NOT inflate it.
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/credits p1 +500")).status,
            )
            // Kill -2 hostile neutral with source=p1 -> MUST credit p1 killValue by tankCost!
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(2L, ctx.world, host.generation, "/damage neu-hostile 99999 source=p1")).status,
            )
            // Silent remove of enemy tank -> must NOT credit killValue!
            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(3L, ctx.world, host.generation, "/remove p2-remove-target")).status,
            )
            host.advance(Step(1L, 1.0, "sim-tick"))

            assertEquals(
                SandboxCommandStatus.QUEUED,
                host.submit(SandboxCommandRequest(4L, ctx.world, host.generation, "/credits p1 -200")).status,
            )
            host.advance(Step(2L, 1.0, "sim-tick"))

            // Advance to step 300 to take scheduled sample
            for (s in 3L..300L) host.advance(Step(s, 1.0, "sim-tick"), false)
            val s300 = ctx.observeMatchTimeline(ctx.world).last()
            val p1At300 = s300.players.single { it.playerId == "p1" }
            assertEquals(tankCost, p1At300.killValueCredits, "Killing -2 hostile neutral must credit kill value; silent remove must not")
            val trackerIncome = ctx.currentStepState.matchTimeline!!.cumulativeIncomeCredits[0]
            assertTrue(trackerIncome >= incomeBeforePrimitives + 500.0)
            assertTrue(
                p1At300.totalIncomeCredits < 4_000L + 500L + 3L * tankCost + 1_500L,
                "Cancelled production refunds must not inflate cumulative income",
            )
        }
    }

    @Test
    fun rwresaveV3PreservesFullTimelineSeriesAcrossMidMatchSaveAndRestoreAndZeroAllocFork() {
        val pack = builtInPack()
        val players = listOf(
            Player("p1", PlayerControl.AI, "blue"),
            Player("p2", PlayerControl.AI, "red"),
        )
        val units = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(300.0, 300.0), 0.0),
            UnitSpawn("p1-ext", "p1", "extractorT1", Position(360.0, 300.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(1300.0, 300.0), 180.0),
        )
        val scene = baseScenario(pack, players, units)

        // Straight uninterrupted run from 0..950 ending with surrender at step 950
        val live = SimulationContext()
        val straightSeries = try {
            assertIs<InitResult.Accepted>(live.initialize(scene))
            // Strictly assert double-buffered ping-pong reuses exactly 2 PostMatchTimelineTracker instances
            // and 0 array reallocations across all non-sample ticks (0 B/step steady state).
            val seenTrackers = java.util.IdentityHashMap<PostMatchTimelineTracker, Int>()
            val slotArrays = java.util.IdentityHashMap<PostMatchTimelineTracker, List<Any>>()
            for (s in 0L..950L) {
                live.advanceInternal(Step(s, 1.0, "sim-tick"), materializeObservation = false) {}
                val cur = assertNotNull(live.currentStepState.matchTimeline)
                if (s >= 2L) {
                    seenTrackers[cur] = (seenTrackers[cur] ?: 0) + 1
                }
                if (s in 3L..299L) {
                    val refs = listOf(
                        cur.sampleSteps,
                        cur.sampleTimes,
                        cur.incomeSeries,
                        cur.armyValueSeries,
                        cur.killValueSeries,
                        cur.unitCountSeries,
                    )
                    val prevRefs = slotArrays[cur]
                    if (prevRefs == null) {
                        slotArrays[cur] = refs
                    } else {
                        for (idx in refs.indices) {
                            assertSame(prevRefs[idx], refs[idx], "Non-sample tick $s must not reallocate backing array $idx")
                        }
                    }
                }
            }
            assertEquals(2, seenTrackers.size, "Double-buffered ping-pong must reuse exactly 2 tracker instances")
            assertEquals(2, slotArrays.size, "Both ping-pong slots must be exercised during non-sample window")
            assertIs<ActionResult.Accepted>(live.submit(SurrenderAction("end-p2", "p2", live.world)))
            live.observeMatchTimelineSeries(live.world)
        } finally {
            live.close()
        }
        assertEquals(listOf(0L, 300L, 600L, 900L, 950L), straightSeries.samples.map { it.stepIndex })

        // Split run: advance 0..650, save RWRESAVE v3, restore in fresh SimulationContext, finish 651..950 + surrender
        val saves = MatchSaveRepository(tempDir)
        val header = SaveSlotHeader(
            "slot-1", SaveMatchMode.SKIRMISH, scene.scenarioId, "Timeline",
            650L, 650.0 / 60.0, "1", 1_800_000_000_000L, "v0.11.16", "e".repeat(64), listOf("base"),
        )
        val rules = SaveRequirements(header.engineVersion, header.contentDigestSha256) { it == header.mapId }
        val firstHalf = SimulationContext()
        try {
            assertIs<InitResult.Accepted>(firstHalf.initialize(scene))
            for (s in 0L..650L) firstHalf.advance(Step(s, 1.0, "sim-tick"))
            saves.save(header) { writeWorld(firstHalf) }
        } finally {
            firstHalf.close()
        }
        val loaded = saves.load(header.slotId, rules) { readWorld(scene.map, scene.unitDefinitions) }
        val secondHalf = assertNotNull(loaded.value, loaded.status.toString()).context
        val restoredSeries = try {
            for (s in 651L..950L) secondHalf.advance(Step(s, 1.0, "sim-tick"))
            assertIs<ActionResult.Accepted>(secondHalf.submit(SurrenderAction("end-p2", "p2", secondHalf.world)))
            secondHalf.observeMatchTimelineSeries(secondHalf.world)
        } finally {
            secondHalf.close()
        }
        assertEquals(straightSeries, restoredSeries, "Save/restore at step 650 must produce 100% point-identical 4-metric timeline")
    }
}

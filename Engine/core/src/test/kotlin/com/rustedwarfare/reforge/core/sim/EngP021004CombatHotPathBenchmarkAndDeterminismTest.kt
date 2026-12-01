package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.UnitSkillPolicy
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.*

/**
 * ENG-P021-004: 10-player / 5-team `reforge:core` multi-turret battle determinism & micro-benchmark
 * (heavyBattleship, battleShip, heavyTank, c_experimentalTank, antiNukeLauncherC, 500+ active projectiles,
 *  plus high-frequency repeated `observePlayer` sampling).
 */
class EngP021004CombatHotPathBenchmarkAndDeterminismTest {

    private fun coastalMap(w: Int = 90, h: Int = 90): MapDefinition {
        // Left half (x < 45) is open land; right half (x >= 45) is open water.
        val landBlocked = BooleanArray(w * h) { idx -> (idx % w) >= 45 }
        val waterBlocked = BooleanArray(w * h) { idx -> (idx % w) < 45 }
        val hoverBlocked = BooleanArray(w * h) { false }
        val gids = IntArray(w * h) { 1 }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, hoverBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, hoverBlocked),
        )
    }

    private fun coreUnits(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.loadBuiltInCoreContentSet()).value.units

    private fun buildTenFactionMeleeScenario(defs: Map<String, UnitDefinition>): Scenario {
        val map = coastalMap()
        val players = (0 until 10).map { i ->
            Player("p$i", if (i == 0) PlayerControl.LOCAL else PlayerControl.NONE, teamId = "team${i % 5}")
        }
        val spawns = mutableListOf<UnitSpawn>()
        var seq = 0
        fun add(owner: String, typeId: String, x: Double, y: Double, heading: Double) {
            spawns += UnitSpawn("u-${seq++}-$owner-$typeId", owner, typeId, Position(x, y), heading)
        }

        // Two opposing battlelines 230px apart (long projectile flight time -> 500+ concurrent projectiles):
        // Even players (p0,p2,p4,p6,p8 -> teams 0..4) on the west/north line, odd players (p1,p3,p5,p7,p9 -> teams 1..4,0) on east/south.
        // Land zone: x in [220..760], y in [260..1460]; Sea zone: x in [1040..1620], y in [260..1460].
        for (p in 0 until 10) {
            val owner = "p$p"
            val side = if (p % 2 == 0) -1 else 1
            val lane = p / 2 // 0..4
            val baseY = 320.0 + lane * 230.0
            val heading = if (side < 0) 90.0 else 270.0

            // Land line: x = 480 + side * 120 (240px opposing gap)
            val landX = 480.0 + side * 120.0
            for (row in 0 until 3) {
                val y = baseY + (row - 1) * 44.0
                add(owner, "c_experimentalTank", landX, y, heading)
                add(owner, "heavyTank", landX + side * 28.0, y, heading)
                add(owner, "c_mammothTank", landX + side * 56.0, y, heading)
                add(owner, "heavyArtillery", landX + side * 86.0, y, heading)
                add(owner, "c_artillery", landX + side * 116.0, y, heading)
                if (row == 1) add(owner, "experimentalSpider", landX + side * 146.0, y, heading)
            }
            // Backline anti-nuke launchers (tests O(1) zero-nuke short-circuit)
            add(owner, "antiNukeLauncherC", 80.0 + p * 60.0, 100.0, 0.0)

            // Sea line: x = 1320 + side * 125 (250px opposing gap, all multi-turret salvo ships)
            val seaX = 1320.0 + side * 125.0
            for (row in 0 until 6) {
                val y = baseY + (row - 2.5) * 32.0
                add(owner, "heavyBattleship", seaX, y, heading)
                add(owner, "battleShip", seaX + side * 32.0, y, heading)
                add(owner, "missileShip", seaX + side * 64.0, y, heading)
                add(owner, "heavyMissileShip", seaX + side * 96.0, y, heading)
                add(owner, "missileShip", seaX + side * 128.0, y, heading)
            }
        }

        return Scenario(
            scenarioId = "eng-p021-004-ten-faction-melee",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 2026004,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
                nextObjectId = spawns.size + 40L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 50_000L }),
            automaticVision = KnowledgeRules(
                TerrainRetention.MEMORY,
                PathInformationSource.PLAYER_KNOWLEDGE,
                initialTerrainKnown = true,
                shareAlliedVision = true,
            ),
            nukesEnabled = true,
        )
    }

    private fun digestObservation(digest: MessageDigest, obs: Observation) {
        val buf = ByteBuffer.allocate(8)
        fun putLong(v: Long) {
            buf.clear(); buf.putLong(v); digest.update(buf.array(), 0, 8)
        }
        fun putDouble(v: Double) = putLong(java.lang.Double.doubleToRawLongBits(v))
        fun putStr(s: String?) {
            if (s == null) {
                digest.update(0)
            } else {
                val bytes = s.toByteArray(Charsets.UTF_8)
                putLong(bytes.size.toLong())
                digest.update(bytes)
            }
        }
        putLong(obs.stepIndex)
        putDouble(obs.simulationTime)
        putLong(obs.units.size.toLong())
        for (u in obs.units) {
            putStr(u.unitId)
            putStr(u.typeId)
            putDouble(u.position.x)
            putDouble(u.position.y)
            putDouble(u.heading)
            putDouble(u.height)
            putDouble(u.health ?: -999.0)
            putDouble(u.shield?.current?.toDouble() ?: -999.0)
            putStr(u.attackTargetId)
        }
        val weapons = obs.combat?.weapons.orEmpty()
        putLong(weapons.size.toLong())
        for (w in weapons) {
            putStr(w.unitId)
            putStr(w.weaponName)
            putDouble(w.turretHeading ?: -999.0)
            putDouble(w.cooldown)
            putDouble(w.warmup)
            putStr(w.targetUnitId)
        }
        putLong(obs.projectiles.size.toLong())
        for (p in obs.projectiles) {
            putLong(p.objectId)
            putStr(p.sourceUnitId)
            putStr(p.targetUnitId)
            putDouble(p.position.x)
            putDouble(p.position.y)
            putDouble(p.heading)
            putDouble(p.height)
            putDouble(p.remainingLife)
        }
        putLong(obs.events.size.toLong())
        for (e in obs.events) {
            putStr(e.kind)
            putStr(e.unitId)
        }
        putLong(obs.projectileEvents.size.toLong())
        for (pe in obs.projectileEvents) {
            putStr(pe.kind)
            putLong(pe.projectile.objectId)
            putDouble(pe.damage ?: -999.0)
        }
    }

    private fun threadAllocatedBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean()
        return if (bean is com.sun.management.ThreadMXBean && bean.isThreadAllocatedMemorySupported) {
            if (!bean.isThreadAllocatedMemoryEnabled) bean.isThreadAllocatedMemoryEnabled = true
            bean.getCurrentThreadAllocatedBytes()
        } else {
            -1L
        }
    }

    @Test
    fun ten_faction_multi_turret_melee_determinism_and_hot_path_benchmark() {
        val defs = coreUnits()
        val scenario = buildTenFactionMeleeScenario(defs)
        val context = SimulationContext()
        context.initialize(scenario)

        val digest = MessageDigest.getInstance("SHA-256")
        var maxActiveProjectiles = 0
        var totalFiredEvents = 0
        val warmupSteps = 20
        val measuredSteps = 120
        val stepTimesNs = LongArray(measuredSteps)
        var measuredStepAllocBytes = 0L
        var observeHitTimeNs = 0L
        var observeHitAllocBytes = 0L
        val observeRepeatsPerStep = 8

        for (stepIdx in 1..(warmupSteps + measuredSteps)) {
            val allocBefore = threadAllocatedBytes()
            val t0 = System.nanoTime()
            val obs = context.advance(Step(stepIdx.toLong(), 1.0, "sim-tick"))
            val t1 = System.nanoTime()
            val allocAfter = threadAllocatedBytes()

            if (obs.projectiles.size > maxActiveProjectiles) maxActiveProjectiles = obs.projectiles.size
            totalFiredEvents += obs.events.count { it.kind == "projectile-fired" }
            digestObservation(digest, obs)

            // Initial projection (cache miss)
            val firstPlayerObs = context.observePlayer(context.world, "p0")
            val obsAllocBefore = threadAllocatedBytes()
            val obsT0 = System.nanoTime()
            for (r in 0 until observeRepeatsPerStep) {
                val repeated = context.observePlayer(context.world, "p0")
                assertSame(firstPlayerObs, repeated)
            }
            val obsT1 = System.nanoTime()
            val obsAllocAfter = threadAllocatedBytes()

            if (stepIdx > warmupSteps) {
                val m = stepIdx - warmupSteps - 1
                stepTimesNs[m] = t1 - t0
                if (allocBefore >= 0L && allocAfter >= allocBefore) {
                    measuredStepAllocBytes += (allocAfter - allocBefore)
                }
                observeHitTimeNs += (obsT1 - obsT0)
                if (obsAllocBefore >= 0L && obsAllocAfter >= obsAllocBefore) {
                    observeHitAllocBytes += (obsAllocAfter - obsAllocBefore)
                }
            }
        }

        val finalHash = digest.digest().joinToString("") { "%02x".format(it) }
        val sortedTimes = stepTimesNs.sorted()
        val avgMs = stepTimesNs.average() / 1_000_000.0
        val p95Ms = sortedTimes[(sortedTimes.size * 95) / 100] / 1_000_000.0
        val allocKbPerStep = measuredStepAllocBytes / 1024.0 / measuredSteps
        val observeHitCount = measuredSteps * observeRepeatsPerStep
        val avgObsHitUs = observeHitTimeNs / 1_000.0 / observeHitCount
        val obsHitBytesPerCall = observeHitAllocBytes.toDouble() / observeHitCount

        println(
            "ENG-P021-004 BENCHMARK | hash=$finalHash | maxActiveProj=$maxActiveProjectiles | fired=$totalFiredEvents | " +
                "avgStepMs=${"%.3f".format(avgMs)} | p95StepMs=${"%.3f".format(p95Ms)} | allocKBPerStep=${"%.1f".format(allocKbPerStep)} | " +
                "obsHitUs=${"%.2f".format(avgObsHitUs)} | obsHitBytesPerCall=${"%.1f".format(obsHitBytesPerCall)} | " +
                "cacheHits=${context.projectorCacheHitsForTest("p0")} | fullProj=${context.projectorFullProjectionsForTest("p0")}",
        )

        assertEquals(
            "fca52cb2e9bb99f75cbaa49956d943488165faea441002c025c13df95619c7ae",
            finalHash,
            "140-step full combat state SHA-256 must match pre-refactor v0.6.37 golden baseline bit-for-bit",
        )
        assertTrue(maxActiveProjectiles >= 500, "Expected >= 500 peak active projectiles, got $maxActiveProjectiles (fired=$totalFiredEvents)")
        assertEquals((warmupSteps + measuredSteps).toLong() * observeRepeatsPerStep, context.projectorCacheHitsForTest("p0"))
        context.close()
    }

    @Test
    fun fixed_array_named_weapons_and_in_flight_nuke_count_rollback_atomically_on_step_failure() {
        val defs = coreUnits()
        val map = coastalMap(w = 70, h = 40)
        val spawns = listOf(
            UnitSpawn("ship-p1", "p1", "heavyBattleship", Position(980.0, 360.0), 90.0),
            UnitSpawn("ship-p2", "p2", "heavyBattleship", Position(1180.0, 360.0), 270.0),
            UnitSpawn("nuke-p1", "p1", "nukeLauncherC", Position(120.0, 200.0), 0.0),
            UnitSpawn("antinuke-p2", "p2", "antiNukeLauncherC", Position(420.0, 200.0), 0.0),
        )
        val scenario = Scenario(
            scenarioId = "eng-p021-004-rollback",
            map = map,
            unitDefinitions = defs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, teamId = "t1"),
                Player("p2", PlayerControl.LOCAL, teamId = "t2"),
            ),
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 20260041,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
                nextObjectId = 40L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 100_000L, "p2" to 100_000L)),
            nukesEnabled = true,
        )
        val ctx = SimulationContext()
        val initRes = ctx.initialize(scenario)
        assertIs<InitResult.Accepted>(initRes, "init failed: $initRes")

        // Stockpile and launch a real nuclear missile while multi-turret battleships engage
        assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("a-build-nuke", "p1", "nuke-p1", "buildNuke", ctx.world)))
        assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("a-build-anti", "p2", "antinuke-p2", "buildAntiNuke", ctx.world)))
        var step = 0L
        while (step < 4000) {
            ctx.advance(Step(++step, 1.0, "sim-tick"))
            if ((ctx.observe().units.first { it.unitId == "nuke-p1" }.unitActions?.stockpile ?: 0) > 0 &&
                (ctx.observe().units.first { it.unitId == "antinuke-p2" }.unitActions?.stockpile ?: 0) > 0
            ) break
        }
        assertEquals(0, ctx.currentStepState.inFlightNuclearCount, "No nuclear missile in flight before launch")
        assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("a-launch", "p1", "nuke-p1", "launchNuke", ctx.world, target = Position(420.0, 200.0))))
        var launched = false
        for (i in 0 until 300) {
            ctx.advance(Step(++step, 1.0, "sim-tick"))
            if (ctx.currentStepState.inFlightNuclearCount > 0) {
                launched = true
                break
            }
        }
        assertTrue(launched, "Nuclear missile must enter in-flight tracking")
        assertEquals(1, ctx.currentStepState.inFlightNuclearCount)

        // Capture full weapon slot & projectile snapshot before injecting step failure
        val beforeObs = ctx.observe()
        val beforeShip = ctx.units.getValue("ship-p1")
        val beforeSlots = assertNotNull(beforeShip.namedWeaponSlots).map { it.copy() }
        val beforeNukeCount = ctx.currentStepState.inFlightNuclearCount
        val beforeProjCount = ctx.projectiles.size

        assertFailsWith<IllegalStateException> {
            ctx.advanceInternal(Step(step + 1L, 1.0, "sim-tick"), materializeObservation = true, injectFailureAfterUpdate = true) {}
        }

        // Verify atomic rollback of fixed-array weapon slots and nuclear tracking
        assertSame(beforeObs, ctx.observe())
        assertEquals(beforeNukeCount, ctx.currentStepState.inFlightNuclearCount)
        assertEquals(beforeProjCount, ctx.projectiles.size)
        val afterShip = ctx.units.getValue("ship-p1")
        val afterSlots = assertNotNull(afterShip.namedWeaponSlots)
        assertEquals(beforeSlots.size, afterSlots.size)
        for (i in beforeSlots.indices) {
            assertEquals(beforeSlots[i], afterSlots[i], "Weapon slot $i must roll back atomically")
        }

        // Continue advancing until interceptor intercepts the nuke -> inFlightNuclearCount returns to 0
        var intercepted = false
        for (i in 0 until 400) {
            val obs = ctx.advance(Step(++step, 1.0, "sim-tick"))
            if (obs.projectileEvents.any { it.kind == "intercepted" }) {
                intercepted = true
                break
            }
        }
        assertTrue(intercepted, "Anti-nuke launcher must intercept enemy nuke")
        assertEquals(0, ctx.currentStepState.inFlightNuclearCount, "inFlightNuclearCount must return to 0 after interception")
        ctx.close()
    }

    @Test
    fun observe_player_cache_fast_path_invalidates_immediately_on_reclaim_and_match_outcome_and_skill_policies_trigger() {
        val defs = coreUnits()
        val map = coastalMap(w = 40, h = 40)
        val spawns = listOf(
            UnitSpawn("cc-p1", "p1", "commandCenter", Position(160.0, 200.0), 0.0),
            UnitSpawn("b-p1", "p1", "builder", Position(260.0, 200.0), 0.0),
            UnitSpawn("t-p1", "p1", "c_turret_t1", Position(320.0, 200.0), 0.0),
            UnitSpawn("cc-p2", "p2", "commandCenter", Position(560.0, 560.0), 0.0),
            UnitSpawn("tank-p2", "p2", "heavyTank", Position(480.0, 560.0), 180.0),
        )
        val scenario = Scenario(
            scenarioId = "eng-p021-004-observe-cache-and-policies",
            map = map,
            unitDefinitions = defs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, teamId = "t1"),
                Player("p2", PlayerControl.AI, teamId = "t2"),
            ),
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 20260042,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
                nextObjectId = 40L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 20_000L, "p2" to 20_000L)),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(defs).associateWith { id ->
                    val def = defs.getValue(id)
                    def.construction?.price ?: def.build?.price ?: 500L
                },
            ),
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD),
        )
        val ctx = SimulationContext()
        val initRes = ctx.initialize(scenario)
        assertIs<InitResult.Accepted>(initRes, "init failed: $initRes")

        // Register UnitSkillPolicy for p2 heavyTank and verify grouped lookup fires only for p2/heavyTank
        val invokedFor = mutableListOf<String>()
        ctx.registerUnitSkillPolicy(ctx.world, "p2", "heavyTank", UnitSkillPolicy { _, unit, _ ->
            invokedFor += unit.unitId
        })

        ctx.advance(Step(1L, 1.0, "sim-tick"))
        assertEquals(listOf("tank-p2"), invokedFor)

        val p1Initial = ctx.observePlayer(ctx.world, "p1")
        assertSame(p1Initial, ctx.observePlayer(ctx.world, "p1"), "Unchanged frame must hit fast cache")

        // Immediate reclaim command must invalidate observation cache cleanly
        assertIs<ActionResult.Accepted>(ctx.submit(ReclaimUnitAction("a-reclaim", "p1", "b-p1", "t-p1", ctx.world)))
        val p1AfterReclaim = ctx.observePlayer(ctx.world, "p1")
        assertNotSame(p1Initial, p1AfterReclaim, "Immediate action must invalidate cached PlayerObservation")

        // Immediate surrender changes matchOutcome -> observePlayer must immediately reflect terminal outcome
        val p2BeforeSurrender = ctx.observePlayer(ctx.world, "p2")
        assertSame(p2BeforeSurrender, ctx.observePlayer(ctx.world, "p2"))
        assertIs<ActionResult.Accepted>(ctx.submit(SurrenderAction("a-surrender", "p2", ctx.world)))
        val p2AfterSurrender = ctx.observePlayer(ctx.world, "p2")
        assertNotSame(p2BeforeSurrender, p2AfterSurrender, "Match outcome change must never return stale cached observation")
        assertEquals(MatchOutcomeKind.TEAM_VICTORY, p2AfterSurrender.matchOutcome?.kind)
        assertEquals("t1", p2AfterSurrender.matchOutcome?.winningTeamId)
        ctx.close()
    }
}

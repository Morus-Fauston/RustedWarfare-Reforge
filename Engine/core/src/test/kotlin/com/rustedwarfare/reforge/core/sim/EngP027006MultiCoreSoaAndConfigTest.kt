package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.BasicAiProfile
import com.rustedwarfare.reforge.core.ai.BasicSkirmishAiController
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.UnitContact
import java.lang.reflect.Modifier
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.benchmarks.*

/**
 * Fast mandatory PR contract suite for `ENG-P027-006`:
 * - 500-ship `Bench-A` & `Bench-B` bit-exact `1T == 2T == 4T == 8T` rolling `SHA-256` determinism and zero leaked workers;
 * - 1,000-step multi-seat fog combat skirmish `1T == 2T == 4T == 8T` bit-exact determinism;
 * - Orthogonal `KinematicsExperimentConfig` differentiation, bidirectional open-water neighbor preservation, and `STRICT_HARD_HULL` zero hull overlap;
 * - Runtime thread-count hot-switching & mid-step building terrain mutation determinism;
 * - Public `KinematicsExperimentConfig` / `EnvelopeMode` contract whitelist guard.
 *
 * Full 1,000-step 500-ship stress runs live in [EngP027006MultiCoreSoaHeavyStressTest] (`@Tag("heavy-bench")`).
 */
class EngP027006MultiCoreSoaAndConfigTest {

    @Test
    fun `500-ship Bench-A and Bench-B are bit-identical across 1 2 4 8 threads with zero leaked workers`() {
        val fastContractSteps = 160
        val threadCounts = listOf(1, 2, 4, 8)
        for (sceneId in listOf(MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A, MassNavBeachLandingBenchmark.SCENE_ID_BENCH_B)) {
            // Bench-B initializes two independent 250-ship cohorts (~77-tick fixed planning ramp-up before parallel threshold).
            val minExpectedParallelBatches =
                if (sceneId == MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A) 140L else 70L
            val base = EngP027006MultiCoreAuditSupport.runMassBench(
                sceneId,
                steps = fastContractSteps,
                config = KinematicsExperimentConfig(avoidanceThreads = 1),
            )
            assertEquals(500, base.aliveCount, "$sceneId must keep all 500 ships alive")
            assertTrue(base.movedCount >= 140, "$sceneId must advance substantially (moved=${base.movedCount}/500)")
            assertEquals(0L, base.parallelBatches, "Single-thread baseline must not launch parallel batches")

            for (threads in threadCounts.drop(1)) {
                val multi = EngP027006MultiCoreAuditSupport.runMassBench(
                    sceneId,
                    steps = fastContractSteps,
                    config = KinematicsExperimentConfig(avoidanceThreads = threads),
                )
                assertEquals(
                    base.perTickChainHash,
                    multi.perTickChainHash,
                    "$sceneId per-tick rolling SHA-256 chain diverged for avoidanceThreads=$threads",
                )
                assertEquals(
                    base.finalHash,
                    multi.finalHash,
                    "$sceneId final SHA-256 diverged for avoidanceThreads=$threads",
                )
                assertTrue(
                    multi.parallelBatches >= minExpectedParallelBatches,
                    "$sceneId threads=$threads must actually execute parallel batches (got ${multi.parallelBatches}, min=$minExpectedParallelBatches)",
                )
                val hitRate = if (multi.prepared > 0L) multi.hits.toDouble() / multi.prepared.toDouble() else 0.0
                assertTrue(
                    hitRate >= 0.90,
                    "$sceneId threads=$threads expected >=90% pre-solve hit rate (hits=${multi.hits}, prepared=${multi.prepared}, misses=${multi.misses}, firstMiss=${multi.firstMiss})",
                )
            }
        }
        assertTrue(
            EngP027006MultiCoreAuditSupport.liveAvoidanceWorkerThreads().isEmpty(),
            "Zero rw-avoid-worker-* threads may linger after SimulationContext.close(), found ${EngP027006MultiCoreAuditSupport.liveAvoidanceWorkerThreads()}",
        )
    }

    @Test
    fun `multi-seat fog combat skirmish is bit-identical across 1 2 4 8 threads over 1000 steps`() {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val defs = pack.units
        val w = 64
        val h = 48
        val blocked = BooleanArray(w * h) { idx ->
            val c = idx % w
            val r = idx / w
            (c == 31 || c == 32) && r in 16..39 && r !in 24..29
        }
        val map = MapDefinition(
            w, h, 20, 20,
            UnitExhibitionGallery.biomeTileSets(),
            IntArray(w * h) { 1 },
            BlockingGrid(w, h, blocked),
        )
        val spawns = mutableListOf<UnitSpawn>()
        spawns += UnitSpawn("p1_cc", "p1", "commandCenter", Position(140.0, 480.0), 90.0)
        spawns += UnitSpawn("p2_cc", "p2", "commandCenter", Position(1140.0, 480.0), 270.0)
        spawns += UnitSpawn("p3_cc", "p3", "commandCenter", Position(640.0, 100.0), 180.0)
        val armyTypes = listOf("c_tank", "heavyTank", "c_artillery", "hoverTank")
        for (i in 0 until 12) {
            val t = armyTypes[i % armyTypes.size]
            val row = i / 4
            val col = i % 4
            spawns += UnitSpawn("p1_u$i", "p1", t, Position(240.0 + col * 52.0, 400.0 + row * 56.0), 90.0)
            spawns += UnitSpawn("p2_u$i", "p2", t, Position(1040.0 - col * 52.0, 400.0 + row * 56.0), 270.0)
            spawns += UnitSpawn("p3_u$i", "p3", t, Position(540.0 + col * 52.0, 180.0 + row * 52.0), 180.0)
        }
        val maintPrices = MaintenanceContract.requiredBuildingTypeIds(defs).associateWith { id ->
            val def = defs.getValue(id)
            def.construction?.price ?: def.build?.price ?: 1000L
        }
        val base = TestContentFactory.openScenario()
        val scenario = base.copy(
            scenarioId = "eng-p027-006-multi-seat-skirmish",
            map = map,
            players = listOf(
                Player("p1", PlayerControl.AI, "team-1"),
                Player("p2", PlayerControl.AI, "team-2"),
                Player("p3", PlayerControl.AI, "team-3"),
            ),
            unitDefinitions = defs,
            units = spawns,
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false),
            combatContract = CombatContract(
                worldSeed = 2027006,
                initialFrameCounter = 0,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (spawns.size + 1).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to 3_000L, "p2" to 3_000L, "p3" to 3_000L)),
            maintenanceContract = MaintenanceContract(maintPrices),
            matchRulesContract = MatchRulesContract(winMode = MatchWinMode.ELIMINATION),
        )

        fun runSkirmish(threads: Int): Pair<String, String> {
            val init = SimulationContext.initialize(scenario, KinematicsExperimentConfig(avoidanceThreads = threads))
            val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
            try {
                ctx.registerAiController(ctx.world, "p1", BasicSkirmishAiController(BasicAiProfile.NORMAL))
                ctx.registerAiController(ctx.world, "p2", BasicSkirmishAiController(BasicAiProfile.NORMAL))
                ctx.registerAiController(ctx.world, "p3", BasicSkirmishAiController(BasicAiProfile.EASY))
                val chainMd = MessageDigest.getInstance("SHA-256")
                for (s in 0L until 1_000L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                    EngP027006MultiCoreAuditSupport.feedWorldState(chainMd, ctx)
                }
                return EngP027006MultiCoreAuditSupport.digestHex(chainMd) to EngP027006MultiCoreAuditSupport.worldStateSha256(ctx)
            } finally {
                assertEquals(CloseResult.Closed, ctx.close())
            }
        }

        val (baseChain, baseFinal) = runSkirmish(1)
        for (threads in listOf(2, 4, 8)) {
            val (chain, finalHash) = runSkirmish(threads)
            assertEquals(baseChain, chain, "Multi-seat fog skirmish per-tick SHA-256 chain diverged for threads=$threads")
            assertEquals(baseFinal, finalHash, "Multi-seat fog skirmish step-1000 SHA-256 diverged for threads=$threads")
        }
        assertTrue(EngP027006MultiCoreAuditSupport.liveAvoidanceWorkerThreads().isEmpty(), "Zero lingering worker threads after skirmish close")
    }

    @Test
    fun `orthogonal KinematicsExperimentConfig baselines adaptive neighbors and strict hull work cleanly on 500 ships`() {
        val configs = linkedMapOf(
            "ORCA+Soft(adaptive=true,K=24,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT,
            "ORCA+Soft(adaptive=false,K=24,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(adaptiveOpenWaterNeighbors = false),
            "ORCA+Soft(adaptive=false,K=16,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(adaptiveOpenWaterNeighbors = false, orcaMaxNeighbors = 16),
            "ORCA+Soft(adaptive=false,K=8,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(adaptiveOpenWaterNeighbors = false, orcaMaxNeighbors = 8),
            "ORCA-Only(1T)" to KinematicsExperimentConfig.ORCA_ONLY,
            "Soft-Only(1T)" to KinematicsExperimentConfig.SOFT_ONLY,
            "Flow-Only(1T)" to KinematicsExperimentConfig.FLOW_ONLY,
            "Strict-Hard-Hull(1T)" to KinematicsExperimentConfig.STRICT_HARD_HULL,
            "ORCA+Soft(congestion=false,1T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(enableFlowGateCongestion = false),
            "ORCA+Soft(adaptive=true,K=24,4T)" to KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(avoidanceThreads = 4),
        )

        val results = linkedMapOf<String, EngP027006MultiCoreAuditSupport.RunSummary>()
        for ((label, cfg) in configs) {
            val summary = EngP027006MultiCoreAuditSupport.runMassBench(
                MassNavBeachLandingBenchmark.SCENE_ID_BENCH_A,
                steps = 45,
                config = cfg,
            )
            assertEquals(500, summary.aliveCount, "$label must keep all 500 units alive")
            assertTrue(summary.movedCount >= 90, "$label must make real fleet progress (moved=${summary.movedCount}/500)")
            results[label] = summary
        }

        val full = results.getValue("ORCA+Soft(adaptive=true,K=24,1T)")
        val orcaOnly = results.getValue("ORCA-Only(1T)")
        val softOnly = results.getValue("Soft-Only(1T)")
        val flowOnly = results.getValue("Flow-Only(1T)")
        val strictHull = results.getValue("Strict-Hard-Hull(1T)")
        val nonAdaptive = results.getValue("ORCA+Soft(adaptive=false,K=24,1T)")
        val multi4 = results.getValue("ORCA+Soft(adaptive=true,K=24,4T)")

        assertEquals(full.perTickChainHash, multi4.perTickChainHash, "1T vs 4T must remain bit-identical in matrix run")
        assertEquals(0L, flowOnly.separationInterventions, "FLOW_ONLY must emit zero local-avoidance interventions")
        assertNotEquals(full.finalHash, orcaOnly.finalHash, "enableSoftSeparation=false must measurably affect trajectories")
        assertNotEquals(full.finalHash, softOnly.finalHash, "enableOrca=false must measurably affect trajectories")
        assertNotEquals(full.finalHash, flowOnly.finalHash, "FLOW_ONLY must differ from ORCA+Soft")
        assertNotEquals(orcaOnly.finalHash, strictHull.finalHash, "STRICT_HARD_HULL must differ from 3-tier shrunk core")
        assertNotEquals(full.finalHash, nonAdaptive.finalHash, "adaptiveOpenWaterNeighbors=true must actively scale unidirectional open-water K")

        // Open-water bidirectional flow-field crossing within opposing range must NOT falsely downscale K.
        val defs = EngP027006MultiCoreAuditSupport.coreDefinitions()
        val openWaterCrossMap = MapDefinition(
            40, 32, 20, 20,
            UnitExhibitionGallery.biomeTileSets(),
            IntArray(40 * 32) { 4 },
            BlockingGrid(40, 32, BooleanArray(40 * 32)),
        )
        val crossSpawns = mutableListOf<UnitSpawn>()
        for (i in 0 until 12) {
            val col = i % 2
            val row = i / 2
            crossSpawns += UnitSpawn("w$i", "p1", "gunBoat", Position(300.0 + col * 44.0, 200.0 + row * 44.0), 0.0)
            crossSpawns += UnitSpawn("e$i", "p2", "gunBoat", Position(440.0 + col * 44.0, 200.0 + row * 44.0), 180.0)
        }
        val crossScene = TestContentFactory.openScenario().copy(
            scenarioId = "eng-p027-006-open-water-opposing-crossing",
            map = openWaterCrossMap,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "ally"),
                Player("p2", PlayerControl.LOCAL, "ally"),
            ),
            unitDefinitions = mapOf("gunBoat" to defs.getValue("gunBoat")),
            units = crossSpawns,
            combatContract = CombatContract(
                worldSeed = 20270062,
                initialFrameCounter = -1,
                unitObjectIds = crossSpawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (crossSpawns.size + 1).toLong(),
            ),
        )
        fun runOpposingCross(adaptive: Boolean): String {
            val cfg = KinematicsExperimentConfig.ORCA_PLUS_SOFT.copy(adaptiveOpenWaterNeighbors = adaptive)
            val init = SimulationContext.initialize(crossScene, cfg)
            val c = assertIs<InitResult.Accepted>(init, init.toString()).context
            try {
                val westIds = (0 until 12).map { "w$it" }
                val eastIds = (0 until 12).map { "e$it" }
                val westPlan = checkNotNull(c.requestGroupMove("p1", westIds, Position(660.0, 310.0)))
                val eastPlan = checkNotNull(c.requestGroupMove("p2", eastIds, Position(140.0, 310.0)))
                for (id in westIds) assertIs<ActionResult.Accepted>(c.submitGroupMove(MoveAction("m-$id", "p1", id, Position(660.0, 310.0), c.world), westPlan))
                for (id in eastIds) assertIs<ActionResult.Accepted>(c.submitGroupMove(MoveAction("m-$id", "p2", id, Position(140.0, 310.0), c.world), eastPlan))
                val chainMd = MessageDigest.getInstance("SHA-256")
                for (s in 0L until 80L) {
                    c.advance(Step(s, 1.0, "sim-tick"))
                    EngP027006MultiCoreAuditSupport.feedWorldState(chainMd, c)
                }
                return EngP027006MultiCoreAuditSupport.digestHex(chainMd)
            } finally {
                assertEquals(CloseResult.Closed, c.close())
            }
        }
        assertEquals(
            runOpposingCross(adaptive = false),
            runOpposingCross(adaptive = true),
            "Bidirectional flow-field crossing in open water must preserve full orcaMaxNeighbors without false downscaling",
        )

        // Verify STRICT_HARD_HULL keeps 100% physical-hull separation for circle AND capsule units during head-on & side-by-side rotation.
        val openLandMap = MapDefinition(
            24, 16, 20, 20,
            UnitExhibitionGallery.biomeTileSets(),
            IntArray(24 * 16) { 1 },
            BlockingGrid(24, 16, BooleanArray(24 * 16)),
        )
        val openWaterMap = MapDefinition(
            24, 16, 20, 20,
            UnitExhibitionGallery.biomeTileSets(),
            IntArray(24 * 16) { 4 },
            BlockingGrid(24, 16, BooleanArray(24 * 16)),
        )
        val strictCases = listOf(
            "heavyTank" to openLandMap,
            "gunBoat" to openWaterMap,
        )
        for ((typeId, caseMap) in strictCases) {
            val unitDef = defs.getValue(typeId)
            val sideGap = unitDef.movementCollision.boundingRadius * 2.0 + 4.0
            val strictSpawns = listOf(
                UnitSpawn("a", "p1", typeId, Position(160.0, 140.0), 0.0),
                UnitSpawn("b", "p1", typeId, Position(260.0, 140.0), 180.0),
                UnitSpawn("r1", "p1", typeId, Position(210.0, 230.0), 90.0),
                UnitSpawn("r2", "p1", typeId, Position(210.0 + sideGap, 230.0), 90.0),
            )
            val strictScene = TestContentFactory.openScenario().copy(
                scenarioId = "eng-p027-006-strict-hull-$typeId",
                map = caseMap,
                players = listOf(Player("p1", PlayerControl.LOCAL, "t1")),
                unitDefinitions = mapOf(typeId to unitDef),
                units = strictSpawns,
                combatContract = CombatContract(
                    worldSeed = 20270063,
                    initialFrameCounter = -1,
                    unitObjectIds = strictSpawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(),
                    nextObjectId = (strictSpawns.size + 1).toLong(),
                ),
            )
            val strictInit = SimulationContext.initialize(strictScene, KinematicsExperimentConfig.STRICT_HARD_HULL)
            val strictCtx = assertIs<InitResult.Accepted>(strictInit, strictInit.toString()).context
            try {
                assertIs<ActionResult.Accepted>(strictCtx.submit(MoveAction("m-a", "p1", "a", Position(280.0, 140.0), strictCtx.world)))
                assertIs<ActionResult.Accepted>(strictCtx.submit(MoveAction("m-b", "p1", "b", Position(140.0, 140.0), strictCtx.world)))
                assertIs<ActionResult.Accepted>(strictCtx.submit(MoveAction("m-r1", "p1", "r1", Position(290.0, 230.0), strictCtx.world)))
                assertIs<ActionResult.Accepted>(strictCtx.submit(MoveAction("m-r2", "p1", "r2", Position(130.0, 230.0), strictCtx.world)))
                for (s in 0L until 180L) {
                    strictCtx.advance(Step(s, 1.0, "sim-tick"))
                    val allUnits = strictCtx.orderedUnits().toList()
                    for (i in allUnits.indices) {
                        for (j in i + 1 until allUnits.size) {
                            val uA = allUnits[i]
                            val uB = allUnits[j]
                            val clr = UnitContact.poseClearance(
                                unitDef.movementCollision, uA.position, uA.heading,
                                unitDef.movementCollision, uB.position, uB.heading,
                            )
                            assertTrue(
                                clr >= -0.05,
                                "STRICT_HARD_HULL must preserve 100% hull separation for $typeId pair (${uA.unitId},${uB.unitId}) at step=$s (clr=$clr)",
                            )
                        }
                    }
                }
            } finally {
                assertEquals(CloseResult.Closed, strictCtx.close())
            }
        }
        assertTrue(EngP027006MultiCoreAuditSupport.liveAvoidanceWorkerThreads().isEmpty())
    }

    @Test
    fun `runtime thread switching and mid-step building terrain mutation preserve determinism with zero leaked workers`() {
        val defs = EngP027006MultiCoreAuditSupport.coreDefinitions()
        val openMap = MapDefinition(
            32, 24, 20, 20,
            UnitExhibitionGallery.biomeTileSets(),
            IntArray(32 * 24) { 1 },
            BlockingGrid(32, 24, BooleanArray(32 * 24)),
        )
        val spawns = mutableListOf(
            UnitSpawn("b1", "p1", "builder", Position(260.0, 240.0), 90.0),
        )
        for (i in 0 until 8) {
            spawns += UnitSpawn("t$i", "p1", "c_tank", Position(120.0 + (i % 4) * 32.0, 180.0 + (i / 4) * 120.0), 90.0)
        }
        val scenario = TestContentFactory.openScenario().copy(
            scenarioId = "eng-p027-006-mid-step-building-determinism",
            map = openMap,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1")),
            unitDefinitions = defs,
            units = spawns,
            economyContract = EconomyContract(mapOf("p1" to 5_000L)),
            combatContract = CombatContract(
                worldSeed = 20270061,
                initialFrameCounter = 0,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (spawns.size + 1).toLong(),
            ),
        )

        fun runWithSchedule(threadSchedule: Map<Long, Int>): Pair<String, String> {
            val initialThreads = threadSchedule[0L] ?: 1
            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(scenario, KinematicsExperimentConfig(avoidanceThreads = initialThreads)),
            ).context
            try {
                val buildRes = ctx.submit(BuildAction("build-turret", "p1", "b1", "c_turret_t1", Position(310.0, 250.0), "a".repeat(32), ctx.world))
                assertIs<ActionResult.Accepted>(buildRes, buildRes.toString())
                for (i in 0 until 8) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submit(MoveAction("m-$i", "p1", "t$i", Position(520.0, 180.0 + (i / 4) * 120.0), ctx.world)),
                    )
                }
                val chainMd = MessageDigest.getInstance("SHA-256")
                for (s in 0L until 240L) {
                    threadSchedule[s]?.let { t ->
                        ctx.configureKinematics(ctx.kinematicsConfig.copy(avoidanceThreads = t))
                    }
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                    EngP027006MultiCoreAuditSupport.feedWorldState(chainMd, ctx)
                }
                assertTrue(
                    ctx.orderedUnits().any { it.typeId == "c_turret_t1" && it.alive },
                    "Mid-step building construction must actually materialize c_turret_t1 to exercise terrain mutation",
                )
                return EngP027006MultiCoreAuditSupport.digestHex(chainMd) to EngP027006MultiCoreAuditSupport.worldStateSha256(ctx)
            } finally {
                assertEquals(CloseResult.Closed, ctx.close())
            }
        }

        val (singleChain, singleFinal) = runWithSchedule(mapOf(0L to 1))
        val (multiChain, multiFinal) = runWithSchedule(mapOf(0L to 4))
        val (switchedChain, switchedFinal) = runWithSchedule(mapOf(0L to 1, 40L to 4, 120L to 2, 180L to 1))

        assertEquals(singleChain, multiChain, "Mid-step building terrain mutation must remain bit-identical across 1T vs 4T")
        assertEquals(singleFinal, multiFinal)
        assertEquals(singleChain, switchedChain, "Runtime thread-count switching (1->4->2->1) must remain bit-identical")
        assertEquals(singleFinal, switchedFinal)
        assertTrue(EngP027006MultiCoreAuditSupport.liveAvoidanceWorkerThreads().isEmpty(), "Zero lingering worker threads after runtime thread switches")
    }

    @Test
    fun `config validation rejects invalid ranges and public kinematics contract matches whitelist`() {
        assertFailsWith<IllegalArgumentException> { KinematicsExperimentConfig(orcaMaxNeighbors = 0) }
        assertFailsWith<IllegalArgumentException> { KinematicsExperimentConfig(orcaMaxNeighbors = 25) }
        assertFailsWith<IllegalArgumentException> { KinematicsExperimentConfig(avoidanceThreads = 0) }
        assertFailsWith<IllegalArgumentException> { KinematicsExperimentConfig(avoidanceThreads = -2) }

        val instanceFields = KinematicsExperimentConfig::class.java.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }
            .toSet()
        assertEquals(
            setOf(
                "enableOrca",
                "orcaMaxNeighbors",
                "adaptiveOpenWaterNeighbors",
                "enableSoftSeparation",
                "envelopeMode",
                "enableFlowGateCongestion",
                "avoidanceThreads",
            ),
            instanceFields,
            "KinematicsExperimentConfig must expose strictly the 7 documented neutral public fields",
        )
        assertEquals(
            listOf(EnvelopeMode.THREE_TIER_PROGRESSIVE, EnvelopeMode.STRICT_HARD_HULL),
            EnvelopeMode.entries,
            "EnvelopeMode must expose strictly the 2 documented neutral modes",
        )
    }
}

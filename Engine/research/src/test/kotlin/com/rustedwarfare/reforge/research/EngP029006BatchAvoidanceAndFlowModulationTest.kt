package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.DeterministicShardRunner
import com.rustedwarfare.reforge.core.navigation.FlowCostModulator
import com.rustedwarfare.reforge.core.navigation.FlowFieldModulationHost
import com.rustedwarfare.reforge.core.navigation.LocalAvoidanceOverride
import com.rustedwarfare.reforge.core.navigation.LocalAvoidancePolicy
import com.rustedwarfare.reforge.core.navigation.LocalAvoidanceRequest
import com.rustedwarfare.reforge.core.navigation.ReadOnlyNavSoAView
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Cross-module `:Engine:research` verification for batch local-avoidance hooks and
 * step-refresh flow-field modulation:
 * 1. `LocalAvoidanceOverride.lpSolved = false` suppresses false `totalLp2dCount` inflation, and
 *    single-unit SAM `computeVelocity` policies remain race-free & bit-exact across `1T == 4T == 8T`.
 * 2. Multi-stage parallel `LocalAvoidancePolicy.computeBatch` via `DeterministicShardRunner`
 *    handles mixed normal + `Alt` `COHORT_ESCORT` formations with zero `consume()` misses and
 *    100% bit-exact `1T == 4T == 8T` SHA-256.
 * 3. `FlowCostModulator.onStepRefresh` + `FlowFieldModulationHost.notifyCostChanged` operates with
 *    `enableFlowGateCongestion = false`, observes fresh frozen step-start SoA state, prevents
 *    sight-chord shortcut penetration through high-cost zones, restores gradients cleanly on toll
 *    removal, and rolls back cleanly on candidate-step failure.
 */
class EngP029006BatchAvoidanceAndFlowModulationTest {
    @Test
    fun observationReadDoesNotAlterAvoidanceOrderOrMotion() {
        val workload = Pt1BaselineMatrixRunner.buildPublicMirrorWorkloads().first { it.workloadId == "Bench-A-Mirror" }
        val config = Pt1BaselineMatrixRunner.standardPresets(8).first().config
        fun start(order: MutableList<String>): SimulationContext {
            val scenario = workload.scenarioFactory(2026003)
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario, config)).context
            ctx.setLocalAvoidancePolicy { request ->
                order.add(request.unitId)
                null
            }
            workload.orderIssuer(ctx)
            return ctx
        }

        val controlOrder = mutableListOf<String>()
        val sampledOrder = mutableListOf<String>()
        val control = start(controlOrder)
        val sampled = start(sampledOrder)
        try {
            var callbacks = 0
            for (index in 0L..376L) {
                controlOrder.clear()
                sampledOrder.clear()
                val step = Step(index, 1.0, "sim-tick")
                workload.onStep(control, index)
                val expected = control.advance(step)
                workload.onStep(sampled, index)
                val actual = sampled.advance(step)
                // Reading one frame can make its backing state eligible for reuse.
                if (index == 177L) assertEquals(500, actual.units.size)
                if (index > 177L) callbacks += controlOrder.size
                assertEquals(controlOrder.size, sampledOrder.size, "callback count at $index")
                controlOrder.forEachIndexed { slot, id ->
                    assertEquals(id, sampledOrder[slot], "callback $slot at $index")
                }
                if (index == 376L) assertEquals(expected.units, actual.units)
            }
            assertTrue(callbacks > 0)
        } finally {
            control.close()
            sampled.close()
        }
    }

    private fun coreDefinitions(): Map<String, UnitDefinition> =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    private fun buildOpenMarchScenario(
        scenarioId: String,
        widthTiles: Int,
        heightTiles: Int,
        spawns: List<UnitSpawn>,
    ): Scenario {
        val defs = coreDefinitions()
        val blocked = BooleanArray(widthTiles * heightTiles) { false }
        val map = MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(widthTiles * heightTiles),
            blocking = BlockingGrid(widthTiles, heightTiles, blocked),
        )
        val usedDefs = spawns.map { it.typeId }.distinct().associateWith { defs.getValue(it) }
        return Scenario(
            scenarioId = scenarioId,
            map = map,
            unitDefinitions = usedDefs,
            players = listOf(Player("p1", PlayerControl.LOCAL, "team-a")),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 2029006,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (spawns.size + 1).toLong(),
            ),
        )
    }

    @Test
    fun `non-LP policy with lpSolved false records zero totalLp2dCount and stateful SAM computeVelocity is bit-exact across 1T 4T 8T`() {
        val spawns = (0 until 8).map { i ->
            UnitSpawn("t$i", "p1", if (i % 2 == 0) "c_tank" else "heavyTank", Position(160.0 + (i % 4) * 38.0, 220.0 + (i / 4) * 42.0), 90.0)
        }
        val scenario = buildOpenMarchScenario("batch-lp-solved-telemetry", 80, 40, spawns)
        val unitIds = spawns.map { it.unitId }
        val goal = Position(1200.0, 400.0)

        fun runWithLpFlag(lpSolvedFlag: Boolean, threads: Int = 1): Pair<Long, String> {
            val cfg = KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads)
            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(scenario, cfg),
            ).context
            try {
                // Intentionally stateful instance scratch + non-atomic counter verifying sequential SAM dispatch.
                var calls = 0
                val scratch = DoubleArray(2)
                ctx.setLocalAvoidancePolicy(
                    LocalAvoidancePolicy { req ->
                        calls++
                        scratch[0] = req.desiredVelX
                        scratch[1] = req.desiredVelY
                        LocalAvoidanceOverride(
                            vx = scratch[0],
                            vy = scratch[1],
                            used3dFallback = false,
                            lpSolved = lpSolvedFlag,
                        )
                    },
                )
                val plan = checkNotNull(ctx.requestGroupMove("p1", unitIds, goal))
                for (id in unitIds) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submitGroupMove(MoveAction("m-$id", "p1", id, goal, ctx.world), plan),
                    )
                }
                for (s in 0L until 60L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                }
                assertTrue(calls > 200, "Custom policy must execute across active ticks (got $calls)")
                return ctx.totalLp2dCount to ResearchStateHash.simulationStateSha256(ctx)
            } finally {
                ctx.close()
            }
        }

        val (lpCountFalse, shaFalse1T) = runWithLpFlag(lpSolvedFlag = false, threads = 1)
        val (lpCountFalse4T, shaFalse4T) = runWithLpFlag(lpSolvedFlag = false, threads = 4)
        val (lpCountFalse8T, shaFalse8T) = runWithLpFlag(lpSolvedFlag = false, threads = 8)
        val (lpCountTrue, shaTrue) = runWithLpFlag(lpSolvedFlag = true, threads = 1)
        assertEquals(0L, lpCountFalse, "Non-LP policy setting lpSolved=false must report totalLp2dCount == 0")
        assertEquals(0L, lpCountFalse4T)
        assertEquals(0L, lpCountFalse8T)
        assertTrue(lpCountTrue > 200L, "Policy setting lpSolved=true must increment totalLp2dCount (got $lpCountTrue)")
        assertEquals(shaFalse1T, shaTrue, "lpSolved telemetry flag must not perturb physical trajectories")
        assertEquals(shaFalse1T, shaFalse4T, "Stateful SAM computeVelocity must be bit-identical on 1T vs 4T")
        assertEquals(shaFalse1T, shaFalse8T, "Stateful SAM computeVelocity must be bit-identical on 1T vs 8T")
    }

    @Test
    fun `multi-stage computeBatch with mixed regular and COHORT_ESCORT formations achieves zero consume misses and 1T eq 4T eq 8T bit-exact SHA-256`() {
        val regularSpawns = (0 until 12).map { i ->
            UnitSpawn(
                unitId = "reg-$i",
                ownerPlayerId = "p1",
                typeId = if (i % 2 == 0) "c_tank" else "c_artillery",
                position = Position(180.0 + (i % 4) * 44.0, 220.0 + (i / 4) * 44.0),
                heading = 90.0,
            )
        }
        val escortSpawns = (0 until 12).map { i ->
            UnitSpawn(
                unitId = "esc-$i",
                ownerPlayerId = "p1",
                typeId = if (i % 3 == 0) "heavyTank" else "c_tank",
                position = Position(180.0 + (i % 4) * 56.0, 560.0 + (i / 4) * 56.0),
                heading = 90.0,
            )
        }
        val scenario = buildOpenMarchScenario("batch-mixed-escort", 120, 60, regularSpawns + escortSpawns)
        val regIds = regularSpawns.map { it.unitId }
        val escIds = escortSpawns.map { it.unitId }
        val regGoal = Position(2050.0, 320.0)
        val escGoal = Position(2050.0, 680.0)

        data class BatchRunResult(
            val sha: String,
            val batchSteps: Int,
            val sawEscort: Boolean,
            val lp2dCount: Long,
            val hitCount: Long,
            val missCount: Long,
            val firstMiss: String?,
        )

        fun runBatch(threads: Int): BatchRunResult {
            val cfg = KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads)
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario, cfg)).context
            var batchSteps = 0
            val sawEscort = AtomicBoolean(false)
            val stage1ScratchX = DoubleArray(64)
            val stage1ScratchY = DoubleArray(64)

            val policy = object : LocalAvoidancePolicy {
                override fun computeVelocity(request: LocalAvoidanceRequest): LocalAvoidanceOverride? {
                    val st = ctx.shardedAvoidanceStats()
                    error(
                        "computeVelocity fallback invoked for unit=${request.unitId} " +
                            "(prepared=${st.preparedCount}, hits=${st.hitCount}, misses=${st.missCount}, firstMiss=${st.firstMissDiagnostic})",
                    )
                }

                override fun computeBatch(
                    stepIndex: Long,
                    delta: Double,
                    soa: ReadOnlyNavSoAView,
                    activeSlots: IntArray,
                    activeCount: Int,
                    requests: Array<LocalAvoidanceRequest?>,
                    outOverrides: Array<LocalAvoidanceOverride?>,
                    shards: DeterministicShardRunner,
                    config: KinematicsExperimentConfig,
                ): Boolean {
                    batchSteps++
                    for (k in 1 until activeCount) {
                        assertTrue(activeSlots[k] > activeSlots[k - 1], "activeSlots must be strictly ascending navSlot order")
                    }
                    // Stage 1 (parallel): compute pairwise separation force per active slot into disjoint indices
                    shards.runShards(activeCount) { start, end, _ ->
                        for (k in start until end) {
                            val slot = activeSlots[k]
                            val px = soa.posX(slot)
                            val py = soa.posY(slot)
                            var fx = 0.0
                            var fy = 0.0
                            for (m in 0 until activeCount) {
                                val other = activeSlots[m]
                                if (other == slot) continue
                                val dx = px - soa.posX(other)
                                val dy = py - soa.posY(other)
                                val d = hypot(dx, dy)
                                if (d in 1e-4..42.0) {
                                    val w = (42.0 - d) / 42.0
                                    fx += (dx / d) * w
                                    fy += (dy / d) * w
                                }
                            }
                            stage1ScratchX[slot] = fx
                            stage1ScratchY[slot] = fy
                        }
                    }
                    // Stage 2 (parallel): combine Stage 1 scratch with ReadOnlyNavSoAView clearance & escort flags
                    shards.runShards(activeCount) { start, end, _ ->
                        for (k in start until end) {
                            val slot = activeSlots[k]
                            val req = checkNotNull(requests[slot])
                            if (soa.isAltEscortActive(slot)) sawEscort.set(true)
                            val clear = soa.localClearanceWorld(slot)
                            val open = soa.isTerrainClearInRadius(slot, 35.0)
                            val gain = if (open && clear > 40.0) 0.18 else 0.08
                            val vxRaw = req.desiredVelX + stage1ScratchX[slot] * gain * req.maxSpeed
                            val vyRaw = req.desiredVelY + stage1ScratchY[slot] * gain * req.maxSpeed
                            val mag = hypot(vxRaw, vyRaw)
                            val limit = max(0.0, req.desiredSpeed)
                            val scale = if (mag > limit && mag > 1e-9) limit / mag else 1.0
                            outOverrides[slot] = LocalAvoidanceOverride(
                                vx = vxRaw * scale,
                                vy = vyRaw * scale,
                                used3dFallback = false,
                                lpSolved = false,
                            )
                        }
                    }
                    return true
                }
            }

            try {
                ctx.setLocalAvoidancePolicy(policy)
                val regPlan = checkNotNull(ctx.requestGroupMove("p1", regIds, regGoal, cohortEscort = false))
                for (id in regIds) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submitGroupMove(MoveAction("r-$id", "p1", id, regGoal, ctx.world), regPlan),
                    )
                }
                val escPlan = checkNotNull(ctx.requestGroupMove("p1", escIds, escGoal, cohortEscort = true))
                for (id in escIds) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submitGroupMove(MoveAction("e-$id", "p1", id, escGoal, ctx.world), escPlan),
                    )
                }
                for (s in 0L until 100L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                }
                val stats = ctx.shardedAvoidanceStats()
                return BatchRunResult(
                    sha = ResearchStateHash.simulationStateSha256(ctx),
                    batchSteps = batchSteps,
                    sawEscort = sawEscort.get(),
                    lp2dCount = ctx.totalLp2dCount,
                    hitCount = stats.hitCount,
                    missCount = stats.missCount,
                    firstMiss = stats.firstMissDiagnostic,
                )
            } finally {
                ctx.close()
            }
        }

        val r1 = runBatch(threads = 1)
        val r4 = runBatch(threads = 4)
        val r8 = runBatch(threads = 8)

        assertTrue(r1.batchSteps >= 90, "computeBatch must run on 1T (got ${r1.batchSteps})")
        assertTrue(r1.sawEscort, "Active COHORT_ESCORT units must be included in computeBatch activeSlots")
        assertEquals(0L, r1.lp2dCount, "Non-LP batch policy must record 0 totalLp2dCount")
        assertTrue(r1.hitCount > 1_000L, "Expected high consume() hits (got ${r1.hitCount})")
        assertEquals(0L, r1.missCount, "1T batch consume() must have 0 misses (firstMiss=${r1.firstMiss})")
        assertEquals(0L, r4.missCount, "4T batch consume() must have 0 misses (firstMiss=${r4.firstMiss})")
        assertEquals(0L, r8.missCount, "8T batch consume() must have 0 misses (firstMiss=${r8.firstMiss})")
        assertEquals(r1.sha, r4.sha, "1T vs 4T computeBatch SHA-256 must be 100% bit-identical")
        assertEquals(r1.sha, r8.sha, "1T vs 8T computeBatch SHA-256 must be 100% bit-identical")
    }

    @Test
    fun `FlowCostModulator onStepRefresh routes around dynamic toll band, restores gradients on removal, and rolls back cleanly`() {
        val spawns = (0 until 10).map { i ->
            UnitSpawn(
                unitId = "u$i",
                ownerPlayerId = "p1",
                typeId = "c_tank",
                position = Position(180.0 + (i % 2) * 32.0, 290.0 + (i / 2) * 32.0),
                heading = 90.0,
            )
        }
        val scenario = buildOpenMarchScenario("dynamic-flow-toll-modulation", 60, 36, spawns)
        val unitIds = spawns.map { it.unitId }
        val goal = Position(940.0, 360.0)
        val cfgNoGateCongestion = KinematicsExperimentConfig.DEFAULT.copy(enableFlowGateCongestion = false)

        // Baseline without modulator (units march straight along centerline y ~ 360)
        val baselineCenterCrossCount: Int
        val baseCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario, cfgNoGateCongestion)).context
        try {
            val plan = checkNotNull(baseCtx.requestGroupMove("p1", unitIds, goal))
            for (id in unitIds) {
                assertIs<ActionResult.Accepted>(baseCtx.submitGroupMove(MoveAction("b-$id", "p1", id, goal, baseCtx.world), plan))
            }
            var centerHits = 0
            for (s in 0L until 420L) {
                baseCtx.advance(Step(s, 1.0, "sim-tick"))
                val obs = baseCtx.observe()
                for (u in obs.units) {
                    if (u.position.x in 440.0..580.0 && u.position.y in 260.0..460.0) centerHits++
                }
            }
            baselineCenterCrossCount = centerHits
        } finally {
            baseCtx.close()
        }
        assertTrue(baselineCenterCrossCount > 50, "Baseline without modulator should march straight through center band (hits=$baselineCenterCrossCount)")

        // Modulated run: enableFlowGateCongestion == false, onStepRefresh activates high slowness band at step 12
        var refreshCalls = 0
        var sawActiveField = false
        var sawAuthTerrain = false
        var sawFlowDir = false
        var sawFiniteCost = false
        var sawFreshSoa = false
        var firstSeenU0X = Double.NaN
        var lastSeenU0X = Double.NaN
        val dirBuf = DoubleArray(2)
        var tollEnabled = false

        val dynamicModulator = object : FlowCostModulator {
            override fun additionalSlowness(
                ownerPlayerId: String,
                movementType: com.rustedwarfare.reforge.core.content.MovementType,
                clearanceBand: Int,
                col: Int,
                row: Int,
                baseSlowness: Float,
                congestionPenalty: Float,
            ): Float {
                if (!tollEnabled) return 0f
                // High-cost central band covering x in [420..600], y in [220..500]; north (row < 11) & south (row > 25) stay free.
                return if (col in 21..29 && row in 11..25) 350f else 0f
            }

            override fun onStepRefresh(
                stepIndex: Long,
                soa: ReadOnlyNavSoAView,
                host: FlowFieldModulationHost,
            ) {
                refreshCalls++
                assertEquals(spawns.size, soa.count, "onStepRefresh must observe fresh frozen SoA with all spawned units")
                val x0 = soa.posX(0)
                val y0 = soa.posY(0)
                assertTrue(x0.isFinite() && y0.isFinite(), "SoA positions in onStepRefresh must be finite")
                if (firstSeenU0X.isNaN()) firstSeenU0X = x0
                lastSeenU0X = x0
                if (lastSeenU0X > firstSeenU0X + 10.0) sawFreshSoa = true
                val fields = host.activeFields()
                if (fields.isEmpty()) return
                sawActiveField = true
                val f = fields.first()
                if (host.authorizedTerrain(f) != null) sawAuthTerrain = true
                if (host.sampleFlowDirection(f, 300.0, 360.0, dirBuf)) {
                    assertEquals(1.0, hypot(dirBuf[0], dirBuf[1]), 1e-6)
                    sawFlowDir = true
                }
                if (host.sampleCellCost(f, 25, 18).isFinite()) sawFiniteCost = true
                if (stepIndex == 12L) {
                    tollEnabled = true
                    host.notifyCostChanged(f, minChangedCost = 0f, modulatorTollActive = true)
                }
            }
        }

        val modCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario, cfgNoGateCongestion)).context
        var modulatedCenterHits = 0
        var maxCenterlineDetour = 0.0
        try {
            modCtx.setFlowCostModulator(dynamicModulator)
            val plan = checkNotNull(modCtx.requestGroupMove("p1", unitIds, goal))
            for (id in unitIds) {
                assertIs<ActionResult.Accepted>(modCtx.submitGroupMove(MoveAction("m-$id", "p1", id, goal, modCtx.world), plan))
            }
            for (s in 0L until 420L) {
                modCtx.advance(Step(s, 1.0, "sim-tick"))
                val obs = modCtx.observe()
                for (u in obs.units) {
                    if (u.position.x in 440.0..580.0 && u.position.y in 260.0..460.0) modulatedCenterHits++
                    if (u.position.x in 400.0..620.0) {
                        maxCenterlineDetour = max(maxCenterlineDetour, abs(u.position.y - 360.0))
                    }
                }
            }
        } finally {
            modCtx.close()
        }

        assertTrue(refreshCalls > 50, "onStepRefresh must execute even when enableFlowGateCongestion == false")
        assertTrue(sawFreshSoa, "onStepRefresh must receive up-to-date frozen SoA positions across steps")
        assertTrue(sawActiveField && sawAuthTerrain && sawFlowDir && sawFiniteCost, "FlowFieldModulationHost queries must return valid data")
        assertTrue(
            maxCenterlineDetour > 110.0,
            "Units must detour around modulated high-cost zone instead of cutting straight sight-chord (maxDetour=$maxCenterlineDetour)",
        )
        assertTrue(
            modulatedCenterHits < baselineCenterCrossCount / 3,
            "Sight-chord toll guard must prevent cutting through high-cost center band (mod=$modulatedCenterHits vs base=$baselineCenterCrossCount)",
        )

        // Toll removal recovery: removing a high-cost band with minChangedCost > 0 & modulatorTollActive = false
        // must recompute gradients cleanly instead of preserving stale detour directions via gradGuardMargin.
        val removeCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario, cfgNoGateCongestion)).context
        try {
            var removeTollActive = false
            var dirWhileTolledY = Double.NaN
            var dirAfterRemovalX = Double.NaN
            var dirAfterRemovalY = Double.NaN
            val probeDir = DoubleArray(2)
            removeCtx.setFlowCostModulator(
                object : FlowCostModulator {
                    override fun additionalSlowness(
                        ownerPlayerId: String,
                        movementType: com.rustedwarfare.reforge.core.content.MovementType,
                        clearanceBand: Int,
                        col: Int,
                        row: Int,
                        baseSlowness: Float,
                        congestionPenalty: Float,
                    ): Float = if (removeTollActive && col in 21..29 && row in 11..25) 350f else 0f

                    override fun onStepRefresh(stepIndex: Long, soa: ReadOnlyNavSoAView, host: FlowFieldModulationHost) {
                        val f = host.activeFields().firstOrNull() ?: return
                        if (stepIndex == 10L) {
                            removeTollActive = true
                            host.notifyCostChanged(f, minChangedCost = 0f, modulatorTollActive = true)
                        } else if (stepIndex == 30L) {
                            if (host.sampleFlowDirection(f, 380.0, 360.0, probeDir)) {
                                dirWhileTolledY = abs(probeDir[1])
                            }
                            val bandCost = host.sampleCellCost(f, 25, 18)
                            removeTollActive = false
                            host.notifyCostChanged(f, minChangedCost = bandCost, modulatorTollActive = false)
                        } else if (stepIndex == 55L) {
                            if (host.sampleFlowDirection(f, 380.0, 360.0, probeDir)) {
                                dirAfterRemovalX = probeDir[0]
                                dirAfterRemovalY = abs(probeDir[1])
                            }
                        }
                    }
                },
            )
            val plan = checkNotNull(removeCtx.requestGroupMove("p1", unitIds, goal))
            for (id in unitIds) {
                assertIs<ActionResult.Accepted>(removeCtx.submitGroupMove(MoveAction("rm-$id", "p1", id, goal, removeCtx.world), plan))
            }
            for (s in 0L until 60L) removeCtx.advance(Step(s, 1.0, "sim-tick"))
            assertTrue(dirWhileTolledY > 0.35, "Expected strong lateral detour gradient while toll active (|dy|=$dirWhileTolledY)")
            assertTrue(
                dirAfterRemovalX > 0.90 && dirAfterRemovalY < 0.25,
                "Removing high-cost band with minChangedCost > 0 must restore direct eastbound gradient (dx=$dirAfterRemovalX, |dy|=$dirAfterRemovalY)",
            )
        } finally {
            removeCtx.close()
        }

        // Rollback verification: if a candidate step fails AFTER notifyCostChanged, both field buffers and
        // `anyModulatorTollActive` roll back cleanly (verified with a passive 350f modulator that never calls notifyCostChanged).
        val cleanCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario, cfgNoGateCongestion)).context
        val faultCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario, cfgNoGateCongestion)).context
        try {
            fun setup(ctx: SimulationContext) {
                val plan = checkNotNull(ctx.requestGroupMove("p1", unitIds, goal))
                for (id in unitIds) {
                    assertIs<ActionResult.Accepted>(ctx.submitGroupMove(MoveAction("rb-$id", "p1", id, goal, ctx.world), plan))
                }
                for (s in 0L until 20L) ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            setup(cleanCtx)
            setup(faultCtx)
            assertEquals(ResearchStateHash.simulationStateSha256(cleanCtx), ResearchStateHash.simulationStateSha256(faultCtx))

            faultCtx.setFlowCostModulator(
                object : FlowCostModulator {
                    override fun additionalSlowness(
                        ownerPlayerId: String,
                        movementType: com.rustedwarfare.reforge.core.content.MovementType,
                        clearanceBand: Int,
                        col: Int,
                        row: Int,
                        baseSlowness: Float,
                        congestionPenalty: Float,
                    ): Float = if (col in 12..32 && row in 11..25) 350f else 0f

                    override fun onStepRefresh(stepIndex: Long, soa: ReadOnlyNavSoAView, host: FlowFieldModulationHost) {
                        if (stepIndex == 20L) {
                            host.activeFields().forEach { host.notifyCostChanged(it, 0f, modulatorTollActive = true) }
                            throw IllegalStateException("Injected post-notifyCostChanged fault")
                        }
                    }
                },
            )
            assertFailsWith<IllegalStateException> {
                faultCtx.advance(Step(20L, 1.0, "sim-tick"))
            }
            // Install a passive 350f modulator that never calls notifyCostChanged: if anyModulatorTollActive
            // leaked across rollback, segmentClearAndTollFree would inspect additionalSlowness and diverge from cleanCtx.
            val passiveTollMod = FlowCostModulator { _, _, _, col, row, _, _ ->
                if (col in 12..32 && row in 11..25) 350f else 0f
            }
            faultCtx.setFlowCostModulator(passiveTollMod)
            for (s in 20L until 140L) {
                cleanCtx.advance(Step(s, 1.0, "sim-tick"))
                faultCtx.advance(Step(s, 1.0, "sim-tick"))
            }
            assertEquals(
                ResearchStateHash.simulationStateSha256(cleanCtx),
                ResearchStateHash.simulationStateSha256(faultCtx),
                "Candidate-step failure after notifyCostChanged must roll back flow field & anyModulatorTollActive cleanly",
            )
        } finally {
            cleanCtx.close()
            faultCtx.close()
        }
    }
}

package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.AuthorizedNavigationTerrain
import com.rustedwarfare.reforge.core.navigation.FLOW_FIELD_BASE_STEP_COST
import com.rustedwarfare.reforge.core.navigation.FlowCostModulator
import com.rustedwarfare.reforge.core.navigation.KinematicGeometryPrimitives
import com.rustedwarfare.reforge.core.navigation.LocalAvoidanceOverride
import com.rustedwarfare.reforge.core.navigation.LocalAvoidancePolicy
import com.rustedwarfare.reforge.core.navigation.OrcaLine
import com.rustedwarfare.reforge.core.navigation.OrcaLinearProgram
import com.rustedwarfare.reforge.core.navigation.UnifiedCapsuleKernel
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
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
import com.rustedwarfare.reforge.core.sim.drainStepDiagnostics
import com.rustedwarfare.reforge.core.sim.enableStepDiagnostics
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.sun.management.ThreadMXBean
import java.lang.classfile.ClassFile
import java.lang.classfile.constantpool.StringEntry
import java.lang.management.ManagementFactory
import java.lang.ref.Reference
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Cross-module `:Engine:research` verification for Track A kinematics SDK completeness:
 * 1. Fog-of-war side-channel isolation (`isTerrainClearInRadius`, `localClearanceWorld`,
 *    `maxTurnSpeed`, `canTurnInPlace`) via hidden giant-hull A/B bit-exact equivalence (`0..300` ticks).
 * 2. Direct zero-reflection `:Engine:research` calls to `UnifiedCapsuleKernel`,
 *    `FLOW_FIELD_BASE_STEP_COST`, zero-allocation `OrcaLinearProgram.solvePrimitiveInto`,
 *    and stateless `KinematicGeometryPrimitives`.
 */
class EngP029005TrackASdkFogIsolationAndPrimitivesTest {
    // A first C2 request can resolve every string literal of the declaring class on the
    // calling thread, even for unreachable error branches. Read the compiled constants
    // so edits to those messages do not require a matching list of test literals.
    private fun pinAllocationTestLiterals(workload: Class<*>): List<String> {
        val reader = ClassFile.of()
        val owners = listOf(
            javaClass,
            workload,
            OrcaLinearProgram::class.java,
            UnifiedCapsuleKernel::class.java,
            KinematicGeometryPrimitives::class.java,
        )
        return buildList {
            fun pin(owner: Class<*>, resource: String) {
                val bytes = checkNotNull(owner.getResourceAsStream(resource)) {
                    "SP-3 unverified: missing allocation workload class $resource"
                }.use { it.readBytes() }
                for (entry in reader.parse(bytes).constantPool()) {
                    if (entry is StringEntry) add(entry.stringValue().intern())
                }
            }
            for (owner in owners) pin(owner, owner.name.substringAfterLast('.') + ".class")
            // Kotlin file facade for the top-level LP helpers.
            pin(OrcaLinearProgram::class.java, "LocomotionOrcaLpKt.class")
        }
    }

    private fun coreDefinitions(): Map<String, UnitDefinition> =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    private fun buildFogSideChannelScenario(withHiddenGiantEnemy: Boolean): Scenario {
        val defs = coreDefinitions()
        val w = 120
        val h = 120
        // Open sea map with a modest reef near west-shore maneuvers so clearance queries exercise both
        // O(1) ring fast-paths and boundary-band obstacle distance checks without blocking either shore.
        val blockedWater = BooleanArray(w * h) { idx ->
            val c = idx % w
            val r = idx / w
            (c in 22..24 && r in 18..20)
        }
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h),
            blocking = BlockingGrid(w, h, BooleanArray(w * h) { true }),
            waterBlockingOverride = BlockingGrid(w, h, blockedWater),
        )

        // Include both `canTurnInPlace == false` (`battleShip`) and `canTurnInPlace == true` (`gunBoat`, `missileShip`)
        val spawns = mutableListOf(
            UnitSpawn("p1-bs-0", "p1", "battleShip", Position(180.0, 180.0), 90.0),
            UnitSpawn("p1-bs-1", "p1", "battleShip", Position(180.0, 260.0), 90.0),
            UnitSpawn("p1-gb-0", "p1", "gunBoat", Position(260.0, 190.0), 90.0),
            UnitSpawn("p1-gb-1", "p1", "gunBoat", Position(260.0, 250.0), 90.0),
            UnitSpawn("p1-ms-0", "p1", "missileShip", Position(220.0, 220.0), 90.0),
        )
        val unitDefs = linkedMapOf(
            "battleShip" to defs.getValue("battleShip"),
            "gunBoat" to defs.getValue("gunBoat"),
            "missileShip" to defs.getValue("missileShip"),
        )
        if (withHiddenGiantEnemy) {
            // Giant unlit naval unit placed deep inside unexplored east-shore fog (2100, 2100).
            // Its oversized buffer radius perturbs global `frozenMaxBufferRadiusFor(SURFACE)` if read.
            val baseGiant = defs.getValue("heavyBattleship")
            val oversizedGiant = UnitDefinition(
                id = "hiddenGiantVessel",
                className = baseGiant.className,
                radius = 180.0,
                displayRadius = 180.0,
                totalFrames = 1,
                imagePath = baseGiant.imagePath,
                imageScale = 1.0,
                movement = baseGiant.movement,
                retainedUnconsumed = emptySet(),
            )
            unitDefs["hiddenGiantVessel"] = oversizedGiant
            spawns += UnitSpawn("p2-giant", "p2", "hiddenGiantVessel", Position(2100.0, 2100.0), 270.0)
        }

        return Scenario(
            scenarioId = if (withHiddenGiantEnemy) "fog-ab-hidden-giant" else "fog-ab-empty-east",
            map = map,
            unitDefinitions = unitDefs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "team-west"),
                Player("p2", PlayerControl.LOCAL, "team-east"),
            ),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = false,
            ),
            combatContract = CombatContract(
                worldSeed = 2029005,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (spawns.size + 1).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to 4000L, "p2" to 4000L)),
        )
    }

    private data class FogRunTrace(
        val poseBitsPerStep: List<LongArray>,
        val queryTrace: List<Long>,
        val sawOldSideChannelCount: Int,
        val sawTurnInPlaceFalse: Boolean,
        val sawTurnInPlaceTrue: Boolean,
        val sawPositiveTurnSpeed: Boolean,
        val sawLocalClearance: Boolean,
        val sawBothClearAndBlocked: Boolean,
        val observationSha: String,
    )

    private fun runFogIsolationTrial(withHiddenGiantEnemy: Boolean, record: Boolean = false): FogRunTrace {
        val scenario = buildFogSideChannelScenario(withHiddenGiantEnemy)
        val p1Ids = listOf("p1-bs-0", "p1-bs-1", "p1-gb-0", "p1-gb-1", "p1-ms-0")
        val init = SimulationContext.initialize(scenario, KinematicsExperimentConfig.DEFAULT)
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        val queryTrace = ArrayList<Long>(2048)
        var oldClearTrueCount = 0
        var sawTurnFalse = false
        var sawTurnTrue = false
        var sawTurnSpeed = false
        var sawClearance = false
        var sawClearTrue = false
        var sawClearFalse = false

        try {
            if (record) ctx.enableStepDiagnostics(ctx.world)
            val policy = LocalAvoidancePolicy { req ->
                val soa = req.soa
                val slot = req.navSlot
                val clearTight = soa.isTerrainClearInRadius(slot, 45.0)
                val clearWide = soa.isTerrainClearInRadius(slot, 220.0)
                if (clearTight) sawClearTrue = true else sawClearFalse = true
                if (clearWide) sawClearTrue = true else sawClearFalse = true

                // Record old `isAllConnectedInRadius` separately only to confirm our scenario actually
                // exercises the cross-fog global buffer-radius difference that `isTerrainClearInRadius` blocks.
                if (soa.isAllConnectedInRadius(slot, 60.0)) oldClearTrueCount++

                val localClear = soa.localClearanceWorld(slot)
                val maxTurn = soa.maxTurnSpeed(slot)
                val canTurn = soa.canTurnInPlace(slot)
                if (localClear > 0.0 && localClear.isFinite()) sawClearance = true
                if (maxTurn > 0.0 && maxTurn.isFinite()) sawTurnSpeed = true
                if (canTurn) sawTurnTrue = true else sawTurnFalse = true

                // Verify `canTurnInPlace` matches the unit's actual definition even on fast-start ticks.
                if (req.unitId.startsWith("p1-bs-")) {
                    assertFalse(canTurn, "battleShip (${req.unitId}) must keep canTurnInPlace == false")
                } else {
                    assertTrue(canTurn, "gunBoat/missileShip (${req.unitId}) must keep canTurnInPlace == true")
                }

                // Pack exact query bits into the recorded trace and apply a deterministic tiny perturbation
                // derived purely from these SDK scalars so any single-bit divergence cascades into pose bits.
                val packed = (if (clearTight) 1L else 0L) or
                    (if (clearWide) 2L else 0L) or
                    (if (canTurn) 4L else 0L)
                queryTrace += packed
                queryTrace += localClear.toRawBits()
                queryTrace += maxTurn.toRawBits()

                val bias = ((if (clearTight) 1.0 else -1.0) + (if (clearWide) 0.5 else -0.5)) * 0.015 * req.maxSpeed
                val turnBias = (maxTurn / 100.0) * (if (canTurn) 0.01 else -0.01) * req.maxSpeed
                val clearScale = (localClear / 400.0).coerceIn(0.0, 1.0) * 0.01 * req.maxSpeed
                val vx = (req.desiredVelX + bias + turnBias).coerceIn(-req.maxSpeed, req.maxSpeed)
                val vy = (req.desiredVelY + clearScale).coerceIn(-req.maxSpeed, req.maxSpeed)
                val mag = hypot(vx, vy)
                val scale = if (mag > req.maxSpeed && mag > 1e-9) req.maxSpeed / mag else 1.0
                LocalAvoidanceOverride(vx * scale, vy * scale, used3dFallback = false)
            }
            ctx.setLocalAvoidancePolicy(policy)

            // Issue group move triggering `pendingFlowStart` / fast-start on tick 0, then a second leg at tick 150.
            val goal1 = Position(700.0, 520.0)
            val plan1 = checkNotNull(ctx.requestGroupMove("p1", p1Ids, goal1))
            for (id in p1Ids) {
                assertIs<ActionResult.Accepted>(
                    ctx.submitGroupMove(MoveAction("m1-$id", "p1", id, goal1, ctx.world), plan1),
                )
            }

            val poseHistory = ArrayList<LongArray>(301)
            for (step in 0L..300L) {
                if (step == 150L) {
                    val goal2 = Position(320.0, 620.0)
                    val plan2 = checkNotNull(ctx.requestGroupMove("p1", p1Ids, goal2))
                    for (id in p1Ids) {
                        assertIs<ActionResult.Accepted>(
                            ctx.submitGroupMove(MoveAction("m2-$id", "p1", id, goal2, ctx.world), plan2),
                        )
                    }
                }
                ctx.advance(Step(step, 1.0, "sim-tick"))
                if (record) {
                    val frame = ctx.drainStepDiagnostics(ctx.world)
                    assertEquals(step, frame.step)
                    assertTrue("p2-giant" in frame.slots)
                }
                val obs = ctx.observePlayer(ctx.world, "p1")
                assertTrue(obs.units.none { it.unitId == "p2-giant" })
                val row = LongArray(p1Ids.size * 4)
                for (i in p1Ids.indices) {
                    val u = obs.units.first { it.unitId == p1Ids[i] }
                    row[i * 4] = u.position.x.toRawBits()
                    row[i * 4 + 1] = u.position.y.toRawBits()
                    row[i * 4 + 2] = u.heading.toRawBits()
                    row[i * 4 + 3] = u.speed.toRawBits()
                }
                poseHistory += row
            }

            val finalP1Obs = ctx.observePlayer(ctx.world, "p1")
            assertTrue(
                finalP1Obs.units.none { it.unitId == "p2-giant" },
                "Hidden east-shore giant vessel must remain completely unrevealed to p1 across ticks 0..300",
            )
            val p1Digest = finalP1Obs.units.sortedBy { it.unitId }.joinToString("|") { u ->
                "${u.unitId}:${u.position.x.toRawBits()}:${u.position.y.toRawBits()}:${u.heading.toRawBits()}:${u.speed.toRawBits()}"
            }
            return FogRunTrace(
                poseBitsPerStep = poseHistory,
                queryTrace = queryTrace,
                sawOldSideChannelCount = oldClearTrueCount,
                sawTurnInPlaceFalse = sawTurnFalse,
                sawTurnInPlaceTrue = sawTurnTrue,
                sawPositiveTurnSpeed = sawTurnSpeed,
                sawLocalClearance = sawClearance,
                sawBothClearAndBlocked = sawClearTrue && sawClearFalse,
                observationSha = p1Digest,
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `SP-2 hidden black-fog giant vessel causes zero bit drift in isTerrainClearInRadius and ReadOnlyNavSoAView`() {
        val emptyEast = runFogIsolationTrial(withHiddenGiantEnemy = false)
        val hiddenGiant = runFogIsolationTrial(withHiddenGiantEnemy = true)
        val recorded = runFogIsolationTrial(withHiddenGiantEnemy = true, record = true)
        assertEquals(hiddenGiant.queryTrace, recorded.queryTrace)
        assertEquals(hiddenGiant.observationSha, recorded.observationSha)
        hiddenGiant.poseBitsPerStep.forEachIndexed { i, pose ->
            assertTrue(pose.contentEquals(recorded.poseBitsPerStep[i]), "Host trace affected player pose at $i")
        }

        assertTrue(emptyEast.queryTrace.size > 300, "Policy must execute and record ReadOnlyNavSoAView queries")
        assertTrue(emptyEast.sawTurnInPlaceFalse, "Must observe battleShip canTurnInPlace == false")
        assertTrue(emptyEast.sawTurnInPlaceTrue, "Must observe gunBoat/missileShip canTurnInPlace == true")
        assertTrue(emptyEast.sawPositiveTurnSpeed, "Must observe positive finite maxTurnSpeed")
        assertTrue(emptyEast.sawLocalClearance, "Must observe positive finite localClearanceWorld")
        assertTrue(emptyEast.sawBothClearAndBlocked, "Test must exercise both clear=true and clear=false radii")

        // Prove the scenario genuinely would have leaked via the legacy global `frozenMaxBufferRadiusFor` path:
        assertTrue(
            emptyEast.sawOldSideChannelCount > hiddenGiant.sawOldSideChannelCount,
            "Legacy isAllConnectedInRadius should reflect hidden giant bufferRadius (empty=${emptyEast.sawOldSideChannelCount}, giant=${hiddenGiant.sawOldSideChannelCount}), proving the adversarial setup is non-vacuous",
        )

        // Strict bit-exact equality on all SDK queries & all p1 unit poses across steps 0..300:
        assertEquals(emptyEast.queryTrace, hiddenGiant.queryTrace, "All ReadOnlyNavSoAView query return bits must be 100% bit-identical across A/B fog trials")
        assertEquals(emptyEast.poseBitsPerStep.size, hiddenGiant.poseBitsPerStep.size)
        for (step in emptyEast.poseBitsPerStep.indices) {
            assertTrue(
                emptyEast.poseBitsPerStep[step].contentEquals(hiddenGiant.poseBitsPerStep[step]),
                "p1 unit pose/heading/speed Double.toRawBits() diverged at step $step under hidden black-fog enemy!",
            )
        }
        assertEquals(emptyEast.observationSha, hiddenGiant.observationSha, "p1 final observation SHA-256 must be 100% identical")
    }

    @Test
    fun `SP-3 cross-module direct UnifiedCapsuleKernel FLOW_FIELD_BASE_STEP_COST zero-alloc LP and geometry primitives`() {
        // 1. Direct FLOW_FIELD_BASE_STEP_COST & FlowCostModulator.BASE_STEP_COST contract
        assertEquals(10.0f, FLOW_FIELD_BASE_STEP_COST)
        assertEquals(FLOW_FIELD_BASE_STEP_COST, FlowCostModulator.BASE_STEP_COST)

        // 2. Direct UnifiedCapsuleKernel calls without reflection
        val out4 = DoubleArray(4)
        val circleClr = UnifiedCapsuleKernel.signedClearance(
            offX = 30.0, offY = 0.0,
            ax1 = 1.0, ay1 = 0.0, hs1 = 0.0, r1 = 10.0,
            ax2 = 1.0, ay2 = 0.0, hs2 = 0.0, r2 = 12.0,
        )
        assertEquals(8.0, circleClr, 1e-12)

        val crossClr = UnifiedCapsuleKernel.closestSpinePairInto(
            c1x = 0.0, c1y = 0.0, ax1 = 1.0, ay1 = 0.0, hs1 = 20.0, r1 = 6.0,
            c2x = 0.0, c2y = 0.0, ax2 = 0.0, ay2 = 1.0, hs2 = 20.0, r2 = 6.0,
            out4 = out4,
        )
        assertTrue(crossClr < -20.0, "Crossing capsules must report deep monotone penetration: $crossClr")
        assertEquals(16.0, UnifiedCapsuleKernel.transverseHalfWidth(1.0, 0.0, 10.0, 6.0, 1.0, 0.0), 1e-12)
        assertFailsWith<IllegalArgumentException> {
            UnifiedCapsuleKernel.closestSpinePairInto(
                0.0, 0.0, 1.0, 0.0, 5.0, 4.0,
                10.0, 0.0, 1.0, 0.0, 5.0, 4.0,
                DoubleArray(3),
            )
        }

        // 3. OrcaLinearProgram.solvePrimitiveInto mathematical parity vs List<OrcaLine> (both 2D feasible & 3D infeasible)
        val feasibleLines = listOf(
            OrcaLine.fromPointAndNormal(1.2, 0.0, -1.0, 0.0),
            OrcaLine.fromPointAndNormal(0.0, -0.4, 0.0, 1.0),
            OrcaLine.fromPointAndNormal(0.6, 0.6, -0.6, -0.8),
        )
        val infeasibleLines = listOf(
            // 1 fixed static wall: vx >= -0.5
            OrcaLine.fromPointAndNormal(-0.5, 0.0, 1.0, 0.0),
            // 3 mutually conflicting dynamic constraints forcing 3D fallback
            OrcaLine.fromPointAndNormal(1.4, 0.0, 1.0, 0.0),
            OrcaLine.fromPointAndNormal(-1.1, 0.0, -1.0, 0.0),
            OrcaLine.fromPointAndNormal(0.0, 1.2, 0.0, 1.0),
            OrcaLine.fromPointAndNormal(0.0, -1.2, 0.0, -1.0),
        )

        fun loadIntoArrays(lines: List<OrcaLine>, px: DoubleArray, py: DoubleArray, nx: DoubleArray, ny: DoubleArray, dx: DoubleArray, dy: DoubleArray): Int {
            for (i in lines.indices) {
                px[i] = lines[i].pointX
                py[i] = lines[i].pointY
                nx[i] = lines[i].normalX
                ny[i] = lines[i].normalY
                dx[i] = lines[i].directionX
                dy[i] = lines[i].directionY
            }
            return lines.size
        }

        val maxCap = 32
        val px = DoubleArray(maxCap); val py = DoubleArray(maxCap)
        val nx = DoubleArray(maxCap); val ny = DoubleArray(maxCap)
        val dx = DoubleArray(maxCap); val dy = DoubleArray(maxCap)
        val wPx = DoubleArray(maxCap); val wPy = DoubleArray(maxCap)
        val wNx = DoubleArray(maxCap); val wNy = DoubleArray(maxCap)
        val wDx = DoubleArray(maxCap); val wDy = DoubleArray(maxCap)
        val outVel = DoubleArray(2)

        val ref2d = OrcaLinearProgram.solve(feasibleLines, numFixed = 1, maxSpeed = 2.5, prefVx = 2.0, prefVy = 1.2)
        val n2d = loadIntoArrays(feasibleLines, px, py, nx, ny, dx, dy)
        val used3dOnFeasible = OrcaLinearProgram.solvePrimitiveInto(
            px, py, nx, ny, dx, dy, n2d, numFixed = 1, maxSpeed = 2.5, prefVx = 2.0, prefVy = 1.2,
            wPx, wPy, wNx, wNy, wDx, wDy, outVel,
        )
        assertFalse(used3dOnFeasible)
        assertEquals(ref2d.used3dFallback, used3dOnFeasible)
        assertEquals(ref2d.vx, outVel[0], 1e-12)
        assertEquals(ref2d.vy, outVel[1], 1e-12)

        val ref3d = OrcaLinearProgram.solve(infeasibleLines, numFixed = 1, maxSpeed = 2.5, prefVx = 0.4, prefVy = 0.3)
        val n3d = loadIntoArrays(infeasibleLines, px, py, nx, ny, dx, dy)
        val used3dOnInfeasible = OrcaLinearProgram.solvePrimitiveInto(
            px, py, nx, ny, dx, dy, n3d, numFixed = 1, maxSpeed = 2.5, prefVx = 0.4, prefVy = 0.3,
            wPx, wPy, wNx, wNy, wDx, wDy, outVel,
        )
        assertTrue(used3dOnInfeasible)
        assertEquals(ref3d.used3dFallback, used3dOnInfeasible)
        assertEquals(ref3d.vx, outVel[0], 1e-12)
        assertEquals(ref3d.vy, outVel[1], 1e-12)

        // Bounds checks on undersized scratch / output arrays
        assertFailsWith<IllegalArgumentException> {
            OrcaLinearProgram.solvePrimitiveInto(
                px, py, nx, ny, dx, dy, lineCount = 5, numFixed = 1, maxSpeed = 2.5, prefVx = 0.0, prefVy = 0.0,
                DoubleArray(2), wPy, wNx, wNy, wDx, wDy, outVel,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            OrcaLinearProgram.solvePrimitiveInto(
                px, py, nx, ny, dx, dy, lineCount = 5, numFixed = 1, maxSpeed = 2.5, prefVx = 0.0, prefVy = 0.0,
                wPx, wPy, wNx, wNy, wDx, wDy, DoubleArray(1),
            )
        }

        // 4. End-to-end KinematicGeometryPrimitives calls using authorizedTerrain from live ReadOnlyNavSoAView
        val capturedTerrain = arrayOfNulls<AuthorizedNavigationTerrain>(1)
        val scenario = buildFogSideChannelScenario(withHiddenGiantEnemy = false)
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(scenario, KinematicsExperimentConfig.DEFAULT),
        ).context
        try {
            ctx.setLocalAvoidancePolicy(
                LocalAvoidancePolicy { req ->
                    if (capturedTerrain[0] == null) {
                        capturedTerrain[0] = req.soa.authorizedTerrain(req.navSlot)
                    }
                    null
                },
            )
            val moveIds = listOf("p1-bs-0", "p1-gb-0", "p1-ms-0")
            val capGoal = Position(500.0, 420.0)
            val capPlan = checkNotNull(ctx.requestGroupMove("p1", moveIds, capGoal))
            for (id in moveIds) {
                assertIs<ActionResult.Accepted>(
                    ctx.submitGroupMove(MoveAction("m-cap-$id", "p1", id, capGoal, ctx.world), capPlan),
                )
            }
            repeat(25) { s ->
                ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                if (capturedTerrain[0] != null) return@repeat
            }
        } finally {
            ctx.close()
        }
        val authTerrain = assertNotNull(capturedTerrain[0], "ReadOnlyNavSoAView.authorizedTerrain must expose authorized terrain")

        val softAccum = DoubleArray(4)
        val strongTier = KinematicGeometryPrimitives.evaluateSoftSeparationPairInto(
            surfaceClearance = -3.5,
            awayX = 1.0, awayY = 0.0,
            pairStrict = false,
            selfCapR = 12.0, peerCapR = 12.0,
            selfCoreScale = 0.72, peerCoreScale = 0.72,
            ownVx = -1.0, ownVy = 0.0, peerVx = 0.5, peerVy = 0.0,
            maximumSpeed = 2.0, ownWeight = 0.5,
            localClearanceWorld = 120.0, selfHalfWidth = 12.0,
            leftWallClear = 80.0, rightWallClear = 80.0,
            desiredDirX = 1.0, desiredDirY = 0.0, rightVecX = 0.0, rightVecY = 1.0,
            sameFlow = false, corridorOpenness = 1.0, pairOpenness = 1.0,
            terminalDockingWeight = 0.0, dockingFade = 1.0,
            outAccum4 = softAccum,
        )
        assertEquals(2, strongTier)
        assertTrue(softAccum[0] > 0.0, "Strong-soft separation must push outward along +X")

        val workDist = DoubleArray(49)
        val workPx = DoubleArray(49); val workPy = DoubleArray(49)
        val workNx = DoubleArray(49); val workNy = DoubleArray(49)
        // Near reef at col 22..24, row 18..20 (world x=440..500, y=360..420)
        val wallCount = KinematicGeometryPrimitives.extractStaticWallHalfPlanesInto(
            terrain = authTerrain,
            posX = 432.0, posY = 390.0,
            wallRadius = 12.0, boundaryRadius = 12.0,
            wallTimeHorizon = 4.0, delta = 1.0, maxSpeed = 2.0,
            outPx = px, outPy = py, outNx = nx, outNy = ny, outDx = dx, outDy = dy,
            offset = 0, maxPlanes = 12,
            workCandDist = workDist, workCandPx = workPx, workCandPy = workPy,
            workCandNx = workNx, workCandNy = workNy,
        )
        assertTrue(wallCount >= 1, "Expected >= 1 static wall half-plane near reef (got $wallCount)")
        for (i in 0 until wallCount) {
            assertEquals(1.0, hypot(nx[i], ny[i]), 1e-9)
            assertEquals(-dy[i], nx[i], 1e-9)
            assertEquals(dx[i], ny[i], 1e-9)
        }

        val addedDyn = KinematicGeometryPrimitives.buildPairwiseOrcaHalfPlaneInto(
            relX = 28.0, relY = 4.0,
            ownVx = 1.5, ownVy = 0.0,
            peerVx = -1.2, peerVy = 0.0,
            combinedRadius = 22.0, timeHorizon = 12.0, delta = 1.0,
            responsibility = 0.5,
            desiredDirX = 1.0, desiredDirY = 0.0,
            peerMoving = true, tieBreakSign = 1.0,
            outPx = px, outPy = py, outNx = nx, outNy = ny, outDx = dx, outDy = dy,
            outIndex = wallCount,
        )
        assertTrue(addedDyn)
        val totalLines = wallCount + 1
        OrcaLinearProgram.solvePrimitiveInto(
            px, py, nx, ny, dx, dy, totalLines, numFixed = wallCount,
            maxSpeed = 2.0, prefVx = 2.0, prefVy = 0.0,
            wPx, wPy, wNx, wNy, wDx, wDy, outVel,
        )
        assertTrue(outVel[0].isFinite() && outVel[1].isFinite())
        assertTrue(hypot(outVel[0], outVel[1]) <= 2.0 + 1e-6)

        // 5. Strict steady-state zero heap allocation proof across 2D LP, 3D LP, capsule kernel & geometry primitives
        val mx = checkNotNull(ManagementFactory.getThreadMXBean() as? ThreadMXBean) {
            "SP-3 unverified: thread allocation counters unavailable"
        }
        check(mx.isThreadAllocatedMemorySupported) { "SP-3 unverified: thread allocation counters unsupported" }
        if (!mx.isThreadAllocatedMemoryEnabled) mx.isThreadAllocatedMemoryEnabled = true
        check(mx.isThreadAllocatedMemoryEnabled) { "SP-3 unverified: thread allocation counters disabled" }
        val infPx = DoubleArray(maxCap); val infPy = DoubleArray(maxCap)
        val infNx = DoubleArray(maxCap); val infNy = DoubleArray(maxCap)
        val infDx = DoubleArray(maxCap); val infDy = DoubleArray(maxCap)
        val nInf = loadIntoArrays(infeasibleLines, infPx, infPy, infNx, infNy, infDx, infDy)

        // Exercise the same primitive call site 100,000 times before measuring it. Keep the
        // captured arrays on one fixture, outside both the loop and the allocation window.
        val workload = object {
            fun step(k: Int, previous: Double): Double {
                var sink = previous
                val angle = (k and 255) * 0.0245436926
                val c = cos(angle)
                val s = sin(angle)
                sink += UnifiedCapsuleKernel.closestSpinePairInto(
                    0.0, 0.0, c, s, 12.0, 6.0,
                    18.0, 4.0, -s, c, 10.0, 6.0,
                    out4,
                )
                softAccum[0] = 0.0; softAccum[1] = 0.0; softAccum[2] = 0.0; softAccum[3] = 0.0
                KinematicGeometryPrimitives.evaluateSoftSeparationPairInto(
                    surfaceClearance = -2.0, awayX = 1.0, awayY = 0.0, pairStrict = false,
                    selfCapR = 12.0, peerCapR = 12.0, selfCoreScale = 0.72, peerCoreScale = 0.72,
                    ownVx = -0.5, ownVy = 0.0, peerVx = 0.5, peerVy = 0.0,
                    maximumSpeed = 2.0, ownWeight = 0.5, localClearanceWorld = 100.0, selfHalfWidth = 12.0,
                    leftWallClear = 60.0, rightWallClear = 60.0,
                    desiredDirX = 1.0, desiredDirY = 0.0, rightVecX = 0.0, rightVecY = 1.0,
                    sameFlow = false, corridorOpenness = 1.0, pairOpenness = 1.0,
                    terminalDockingWeight = 0.0, dockingFade = 1.0, outAccum4 = softAccum,
                )
                val wc = KinematicGeometryPrimitives.extractStaticWallHalfPlanesInto(
                    authTerrain, 432.0, 390.0, 12.0, 12.0, 4.0, 1.0, 2.0,
                    px, py, nx, ny, dx, dy, 0, 12,
                    workDist, workPx, workPy, workNx, workNy,
                )
                KinematicGeometryPrimitives.buildPairwiseOrcaHalfPlaneInto(
                    28.0, 4.0, 1.5, 0.0, -1.2, 0.0, 22.0, 12.0, 1.0, 0.5, 1.0, 0.0, true, 1.0,
                    px, py, nx, ny, dx, dy, wc,
                )
                // Feasible 2D LP
                OrcaLinearProgram.solvePrimitiveInto(
                    px, py, nx, ny, dx, dy, wc + 1, wc, 2.0, 1.8, 0.1,
                    wPx, wPy, wNx, wNy, wDx, wDy, outVel,
                )
                sink += outVel[0] + outVel[1]
                // Infeasible 3D fallback LP
                val fb = OrcaLinearProgram.solvePrimitiveInto(
                    infPx, infPy, infNx, infNy, infDx, infDy, nInf, 1, 2.5, 0.4, 0.3,
                    wPx, wPy, wNx, wNy, wDx, wDy, outVel,
                )
                if (fb) sink += outVel[0] - outVel[1] + softAccum[0]
                return sink
            }
        }
        fun runZeroAllocWorkload(iters: Int): Double {
            var sink = 0.0
            // A long driver loop can trigger on-stack replacement in the measured window.
            // Reduce driver backedges while keeping every input and the serial dependency.
            require(iters % 4 == 0)
            var k = 0
            while (k < iters) {
                sink = workload.step(k, sink)
                sink = workload.step(k + 1, sink)
                sink = workload.step(k + 2, sink)
                sink = workload.step(k + 3, sink)
                k += 4
            }
            return sink
        }

        val pinned = pinAllocationTestLiterals(workload.javaClass)
        val iterations = 10_000
        repeat(10) { assertTrue(runZeroAllocWorkload(iterations).isFinite()) }
        check(mx.currentThreadAllocatedBytes >= 0L) { "SP-3 unverified: allocation counter unavailable" }
        val beforeBytes = mx.currentThreadAllocatedBytes
        val measured = runZeroAllocWorkload(iterations)
        val afterBytes = mx.currentThreadAllocatedBytes
        Reference.reachabilityFence(pinned)

        check(beforeBytes >= 0L && afterBytes >= beforeBytes) { "SP-3 unverified: invalid allocation counters" }
        assertTrue(measured.isFinite())
        val allocated = afterBytes - beforeBytes
        println("SP-3 JDK=${Runtime.version()} warmup=100000 iterations=$iterations before=$beforeBytes after=$afterBytes bytes=$allocated sink=$measured")
        assertEquals(
            0L, allocated,
            "Steady-state UnifiedCapsuleKernel + KinematicGeometryPrimitives + OrcaLinearProgram.solvePrimitiveInto (2D & 3D) must allocate 0 bytes across 10,000 iterations",
        )
    }
}

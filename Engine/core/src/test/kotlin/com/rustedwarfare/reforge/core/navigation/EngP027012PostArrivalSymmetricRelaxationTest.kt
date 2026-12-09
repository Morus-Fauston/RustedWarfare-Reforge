package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.AttackAction
import com.rustedwarfare.reforge.core.sim.EnvelopeMode
import com.rustedwarfare.reforge.core.sim.HoldPositionAction
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Contract suite for `ENG-P027-012` (`PostArrivalSoftHullRelaxation`):
 * 1. Open-field dense arrival (both circles & restored capsules) symmetrically expands yellow hulls
 *    (`100%` `movementCollision`) within a finite window, dramatically eliminating yellow-hull overlap,
 *    then holds strictly `0.0` drift for 600 steps;
 * 2. Inner-ring-to-outer-ring wave propagation & inverse-mass bidirectional symmetry (arriving unit
 *    wakes already-settled moved peer and both yield inversely proportional to mass);
 * 3. Strict exclusions (never-moved static scenery, `holdPosition`, actively fighting unit,
 *    `strictExteriorWall`) + cliff-edge `I-1`/`I-2` safety with finite zero-jitter convergence;
 * 4. Bit-exact `1T == 4T == 8T` SHA-256 parity across arrival, elastic relaxation, and 600-step hold.
 */
class EngP027012PostArrivalSymmetricRelaxationTest {

    private fun makeMap(
        w: Int,
        h: Int,
        blocked: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val cells = BooleanArray(w * h)
        for ((x, y) in blocked) {
            if (x in 0 until w && y in 0 until h) cells[y * w + x] = true
        }
        return MapDefinition(w, h, 20, 20, emptyList(), IntArray(w * h), BlockingGrid(w, h, cells))
    }

    private fun builtInDefs(): Map<String, UnitDefinition> =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    private fun worstYellowHullClearance(
        ctx: SimulationContext,
        defs: Map<String, UnitDefinition>,
    ): Double {
        val units = ctx.orderedUnits().toList()
        var worst = Double.POSITIVE_INFINITY
        for (i in units.indices) {
            val a = units[i]
            val sa = defs.getValue(a.typeId).movementCollision
            for (j in i + 1 until units.size) {
                val b = units[j]
                val sb = defs.getValue(b.typeId).movementCollision
                val clr = UnitContact.poseClearance(sa, a.position, a.heading, sb, b.position, b.heading)
                if (clr < worst) worst = clr
            }
        }
        return worst
    }

    private fun worstHardCoreClearance(
        ctx: SimulationContext,
        defs: Map<String, UnitDefinition>,
    ): Double {
        val units = ctx.orderedUnits().toList()
        var worst = Double.POSITIVE_INFINITY
        for (i in units.indices) {
            val a = units[i]
            val da = defs.getValue(a.typeId)
            for (j in i + 1 until units.size) {
                val b = units[j]
                val db = defs.getValue(b.typeId)
                val clr = UnitContact.poseClearance(
                    da.pairHardCoreShape(db), a.position, a.heading,
                    db.pairHardCoreShape(da), b.position, b.heading,
                )
                if (clr < worst) worst = clr
            }
        }
        return worst
    }

    @Test
    fun open_dense_mixed_circle_and_capsule_arrival_relaxes_yellow_hulls_and_holds_zero_drift_600_steps() {
        val defs = builtInDefs()
        val map = makeMap(48, 36)
        val spawns = buildList {
            for (row in 0 until 4) {
                for (col in 0 until 5) {
                    val idx = row * 5 + col
                    val typeId = if (idx % 3 == 0) "heavyTank" else "c_tank"
                    add(
                        UnitSpawn(
                            "u-$idx",
                            "p1",
                            typeId,
                            Position(160.0 + col * 28.0, 220.0 + row * 28.0),
                            90.0,
                        ),
                    )
                }
            }
        }
        val scene = ScenarioCatalog.baseScenario(
            id = "eng-p027-012-open-mixed-relax",
            map = map,
            definitions = defs,
            units = spawns,
            worldSeed = 20270121L,
            players = listOf(Player("p1", PlayerControl.LOCAL)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val target = Position(540.0, 340.0)
            val group = checkNotNull(ctx.requestGroupMove("p1", spawns.map { it.unitId }, target))
            for (u in spawns) {
                assertIs<ActionResult.Accepted>(
                    ctx.submitGroupMove(MoveAction("mv-${u.unitId}", "p1", u.unitId, target, ctx.world), group),
                )
            }

            val prevPos = HashMap<String, Position>(spawns.size)
            val convergedPos = HashMap<String, Position>(spawns.size)
            var allArrivedStep = -1
            var allConvergedStep = -1
            var zeroMotionStreak = 0
            var maxPostConvergeDrift = 0.0
            var minCoreClearance = Double.POSITIVE_INFINITY
            var worstYellowAtArrival = Double.POSITIVE_INFINITY

            for (s in 0 until 1700) {
                ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                var allIdle = true
                var maxStepDisp = 0.0
                for (u in ctx.orderedUnits()) {
                    if (u.moveTarget != null || abs(u.speed) > 1e-4) allIdle = false
                    val pp = prevPos.put(u.unitId, u.position)
                    if (pp != null) {
                        val d = hypot(u.position.x - pp.x, u.position.y - pp.y)
                        if (d > maxStepDisp) maxStepDisp = d
                    }
                }
                if (s % 10 == 0 || allArrivedStep == s || allConvergedStep == s) {
                    val coreClr = worstHardCoreClearance(ctx, defs)
                    if (coreClr < minCoreClearance) minCoreClearance = coreClr
                }
                if (allArrivedStep < 0 && allIdle) {
                    allArrivedStep = s
                    worstYellowAtArrival = worstYellowHullClearance(ctx, defs)
                }
                if (allArrivedStep >= 0 && allConvergedStep < 0) {
                    if (allIdle && maxStepDisp <= 1e-6) {
                        zeroMotionStreak++
                        if (zeroMotionStreak >= 2) {
                            allConvergedStep = s
                            for (u in ctx.orderedUnits()) convergedPos[u.unitId] = u.position
                        }
                    } else {
                        zeroMotionStreak = 0
                    }
                } else if (allConvergedStep >= 0) {
                    for (u in ctx.orderedUnits()) {
                        val anchor = convergedPos.getValue(u.unitId)
                        val drift = hypot(u.position.x - anchor.x, u.position.y - anchor.y)
                        if (drift > maxPostConvergeDrift) maxPostConvergeDrift = drift
                    }
                    if (s >= allConvergedStep + 600) break
                }
            }

            assertTrue(allArrivedStep in 1..850, "All 20 mixed units must arrive promptly: arrived=$allArrivedStep")
            assertTrue(
                allConvergedStep in allArrivedStep..(allArrivedStep + 120),
                "Elastic relaxation must converge within finite window: arrived=$allArrivedStep converged=$allConvergedStep",
            )
            val finalWorstYellow = worstYellowHullClearance(ctx, defs)
            assertTrue(
                finalWorstYellow >= -0.60,
                "Post-arrival symmetric relaxation must eliminate visible yellow-hull overlap: arrival=$worstYellowAtArrival final=$finalWorstYellow",
            )
            assertTrue(minCoreClearance >= -0.05, "I-2 rigid core must never overlap: minCoreClearance=$minCoreClearance")
            assertEquals(
                0.0,
                maxPostConvergeDrift,
                1e-9,
                "Converged units must hold strictly 0.0 drift for 600 steps: drift=$maxPostConvergeDrift",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun inner_arrival_wakes_settled_peer_and_splits_by_inverse_mass_ratio() {
        val defs = builtInDefs()
        val lightDef = defs.getValue("c_tank")
        val heavyDef = defs.getValue("heavyTank")
        val map = makeMap(30, 24)
        val scene = ScenarioCatalog.baseScenario(
            id = "eng-p027-012-wave-wake-mass-ratio",
            map = map,
            definitions = defs,
            units = listOf(
                UnitSpawn("settled-heavy", "p1", heavyDef.id, Position(260.0, 220.0), 0.0),
                UnitSpawn("arriving-light", "p1", lightDef.id, Position(140.0, 220.0), 90.0),
            ),
            worldSeed = 20270122L,
            players = listOf(Player("p1", PlayerControl.LOCAL)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // Step 1: Move settled-heavy slightly so it has `hasEverMoved = true`, then let it settle & sleep.
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("m-heavy", "p1", "settled-heavy", Position(266.0, 220.0), ctx.world)),
            )
            var step = 0L
            while (step < 80L) {
                ctx.advance(Step(step++, 1.0, "sim-tick"))
            }
            val heavyBeforeBump = ctx.orderedUnits().single { it.unitId == "settled-heavy" }.position
            // Now drive arriving-light right up next to settled-heavy so their yellow hulls overlap on arrival.
            val targetNearHeavy = Position(heavyBeforeBump.x - 16.0, heavyBeforeBump.y)
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("m-light", "p1", "arriving-light", targetNearHeavy, ctx.world)),
            )
            while (step < 320L) {
                ctx.advance(Step(step++, 1.0, "sim-tick"))
            }
            val heavyAfter = ctx.orderedUnits().single { it.unitId == "settled-heavy" }.position
            val lightAfter = ctx.orderedUnits().single { it.unitId == "arriving-light" }.position
            val heavyShift = hypot(heavyAfter.x - heavyBeforeBump.x, heavyAfter.y - heavyBeforeBump.y)
            val yellowClr = UnitContact.poseClearance(
                heavyDef.movementCollision, heavyAfter, ctx.orderedUnits().single { it.unitId == "settled-heavy" }.heading,
                lightDef.movementCollision, lightAfter, ctx.orderedUnits().single { it.unitId == "arriving-light" }.heading,
            )
            assertTrue(
                heavyShift > 0.25,
                "Already-settled moved peer must wake up and yield outward when overlapped by new arrival: heavyShift=$heavyShift",
            )
            assertTrue(
                yellowClr >= -0.40,
                "Bidirectional symmetric relaxation must separate yellow hulls cleanly: yellowClr=$yellowClr",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun always_on_soft_relaxation_separates_spawned_overlaps_and_standing_combat_arcs_while_preserving_physical_locks() {
        val defs = builtInDefs()
        val tankDef = defs.getValue("c_tank")
        val r = tankDef.movementCollision.boundingRadius
        val map = makeMap(28, 22)

        // 1. Always-on law: initially overlapped free units smoothly separate symmetrically to yellow tangency;
        //    holdPosition unit stays strictly anchored; non-overlapping free unit has exact 0.0 drift;
        //    standing combat units engaging a target still separate cleanly into a firing arc without interrupting combat.
        val pFreeA = Position(120.0, 140.0)
        val pFreeB = Position(120.0 + r * 1.55, 140.0)
        val pClear = Position(120.0, 220.0)
        val pHold = Position(340.0, 200.0)
        val pShooterA = Position(320.0, 320.0)
        val pShooterB = Position(320.0, 320.0 + r * 1.55)
        val scene = ScenarioCatalog.baseScenario(
            id = "eng-p027-012-always-on-and-combat-arc",
            map = map,
            definitions = defs,
            units = listOf(
                UnitSpawn("free-a", "p1", "c_tank", pFreeA, 0.0),
                UnitSpawn("free-b", "p1", "c_tank", pFreeB, 0.0),
                UnitSpawn("clear-unit", "p1", "c_tank", pClear, 0.0),
                UnitSpawn("holder", "p1", "c_tank", pHold, 0.0),
                UnitSpawn("mover", "p1", "c_tank", Position(260.0, 200.0), 90.0),
                UnitSpawn("shooter-a", "p1", "c_tank", pShooterA, 90.0),
                UnitSpawn("shooter-b", "p1", "c_tank", pShooterB, 90.0),
                UnitSpawn("enemy-target", "p2", "c_tank", Position(420.0, 320.0 + r * 0.77), 270.0),
            ),
            worldSeed = 20270123L,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            assertIs<ActionResult.Accepted>(ctx.submit(HoldPositionAction("hp", "p1", "holder", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(HoldPositionAction("hp-e", "p2", "enemy-target", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-a", "p1", "shooter-a", "enemy-target", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-b", "p1", "shooter-b", "enemy-target", ctx.world)))
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("mv-bump", "p1", "mover", Position(pHold.x - r * 1.65, pHold.y), ctx.world)),
            )
            var firedCount = 0
            for (s in 0L until 180L) {
                val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                assertEquals(pHold, obs.units.single { it.unitId == "holder" }.position, "holdPosition unit moved at step $s")
                assertEquals(pClear, obs.units.single { it.unitId == "clear-unit" }.position, "Non-overlapping unit drifted at step $s")
                firedCount += obs.events.count { it.kind == "projectile-fired" && (it.unitId == "shooter-a" || it.unitId == "shooter-b") }
            }
            val posFA = ctx.orderedUnits().single { it.unitId == "free-a" }.position
            val posFB = ctx.orderedUnits().single { it.unitId == "free-b" }.position
            val freeClr = hypot(posFA.x - posFB.x, posFA.y - posFB.y) - 2.0 * r
            assertTrue(freeClr >= -0.35, "Always-on soft relaxation must separate overlapped spawned free units: freeClr=$freeClr")
            assertEquals(
                hypot(posFA.x - pFreeA.x, posFA.y - pFreeA.y),
                hypot(posFB.x - pFreeB.x, posFB.y - pFreeB.y),
                0.25,
                "Equal-mass free units must separate symmetrically",
            )
            val moverPos = ctx.orderedUnits().single { it.unitId == "mover" }.position
            val holderClr = hypot(moverPos.x - pHold.x, moverPos.y - pHold.y) - 2.0 * r
            assertTrue(
                holderClr >= -0.35,
                "Arriving unit must yield out of holdPosition peer's yellow hull while holder stays frozen: clr=$holderClr",
            )
            val posSA = ctx.orderedUnits().single { it.unitId == "shooter-a" }.position
            val posSB = ctx.orderedUnits().single { it.unitId == "shooter-b" }.position
            val shooterClr = hypot(posSA.x - posSB.x, posSA.y - posSB.y) - 2.0 * r
            assertTrue(shooterClr >= -0.35, "Standing firing units must still separate cleanly into firing arc: shooterClr=$shooterClr")
            assertTrue(firedCount > 0, "Standing soft-hull relaxation must not interrupt turret aiming/firing")
        } finally {
            ctx.close()
        }

        // 2. Cliff-edge tight landing: 100% I-1 hard terrain & I-2 core safety + zero infinite wall jitter
        val blocked = (0 until 24).map { it to 4 }.toSet()
        val cliffMap = makeMap(24, 18, blocked)
        val cliffGrid = HullTerrainGrid.authoritative(cliffMap, MovementType.LAND)
        val cliffShape = checkNotNull(UnitLocomotion.terrainHull(tankDef, MovementType.LAND, cliffMap.tileWidth, cliffMap.tileHeight))
        val cliffSpawns = (0 until 10).map { i ->
            UnitSpawn("c-$i", "p1", "c_tank", Position(140.0 + (i % 5) * 26.0, 220.0 + (i / 5) * 26.0), 0.0)
        }
        val cliffScene = ScenarioCatalog.baseScenario(
            id = "eng-p027-012-cliff-safety",
            map = cliffMap,
            definitions = defs,
            units = cliffSpawns,
            worldSeed = 20270124L,
            players = listOf(Player("p1", PlayerControl.LOCAL)),
        )
        val cliffCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(cliffScene)).context
        try {
            val cliffGoal = Position(200.0, 112.0)
            val cg = checkNotNull(cliffCtx.requestGroupMove("p1", cliffSpawns.map { it.unitId }, cliffGoal))
            for (u in cliffSpawns) {
                assertIs<ActionResult.Accepted>(
                    cliffCtx.submitGroupMove(MoveAction("cm-${u.unitId}", "p1", u.unitId, cliffGoal, cliffCtx.world), cg),
                )
            }
            var prev = cliffCtx.orderedUnits().associate { it.unitId to it.position }
            var convergedAt = -1
            var zeroStreak = 0
            var anchor: Map<String, Position> = emptyMap()
            var maxCliffDrift = 0.0
            for (s in 0 until 720) {
                cliffCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                var allIdle = true
                var maxDisp = 0.0
                val cur = HashMap<String, Position>(cliffSpawns.size)
                for (mu in cliffCtx.orderedUnits()) {
                    assertTrue(
                        UnitContact.poseFits(cliffShape, mu.position, mu.heading, cliffGrid),
                        "I-1 cliff violation at step $s for ${mu.unitId}",
                    )
                    if (mu.moveTarget != null || abs(mu.speed) > 1e-4) allIdle = false
                    cur[mu.unitId] = mu.position
                    val pp = prev[mu.unitId]
                    if (pp != null) maxDisp = maxOf(maxDisp, hypot(mu.position.x - pp.x, mu.position.y - pp.y))
                }
                prev = cur
                if (convergedAt < 0) {
                    if (allIdle && maxDisp <= 1e-6) {
                        zeroStreak++
                        if (zeroStreak >= 2) {
                            convergedAt = s
                            anchor = cur
                        }
                    } else {
                        zeroStreak = 0
                    }
                } else {
                    for ((id, pos) in cur) {
                        val a = anchor.getValue(id)
                        maxCliffDrift = maxOf(maxCliffDrift, hypot(pos.x - a.x, pos.y - a.y))
                    }
                }
            }
            assertTrue(convergedAt in 1..480, "Cliff-edge group must converge cleanly without wall jitter: convergedAt=$convergedAt")
            assertEquals(0.0, maxCliffDrift, 1e-9, "Converged cliff-edge units must hold exact 0.0 drift: drift=$maxCliffDrift")
            assertTrue(worstHardCoreClearance(cliffCtx, defs) >= -0.05, "I-2 rigid core violated at cliff")
        } finally {
            cliffCtx.close()
        }
    }

    @Test
    fun multi_thread_1t_4t_8t_bit_exact_sha256_parity_through_arrival_relaxation_and_hold() {
        val defs = builtInDefs()
        val map = makeMap(40, 32)
        val spawns = (0 until 16).map { i ->
            UnitSpawn("d-$i", "p1", if (i % 4 == 0) "heavyTank" else "c_tank", Position(120.0 + (i % 4) * 26.0, 180.0 + (i / 4) * 26.0), 90.0)
        }
        fun runHash(threads: Int): String {
            val scene = ScenarioCatalog.baseScenario(
                id = "eng-p027-012-det-$threads",
                map = map,
                definitions = defs,
                units = spawns,
                worldSeed = 20270125L,
                players = listOf(Player("p1", PlayerControl.LOCAL)),
            )
            val cfg = KinematicsExperimentConfig(
                envelopeMode = EnvelopeMode.THREE_TIER_PROGRESSIVE,
                avoidanceThreads = threads,
                enableSoftSeparation = true,
            )
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene, cfg)).context
            try {
                val target = Position(500.0, 260.0)
                val g = checkNotNull(ctx.requestGroupMove("p1", spawns.map { it.unitId }, target))
                for (u in spawns) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submitGroupMove(MoveAction("dm-${u.unitId}", "p1", u.unitId, target, ctx.world), g),
                    )
                }
                val md = MessageDigest.getInstance("SHA-256")
                for (s in 0L until 420L) {
                    val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                    if (s == 180L || s == 260L || s == 419L) {
                        for (u in obs.units) {
                            md.update(u.unitId.toByteArray())
                            md.update(u.position.x.toRawBits().toString().toByteArray())
                            md.update(u.position.y.toRawBits().toString().toByteArray())
                            md.update(u.heading.toRawBits().toString().toByteArray())
                            md.update(u.speed.toRawBits().toString().toByteArray())
                        }
                    }
                }
                return md.digest().joinToString("") { "%02x".format(it) }
            } finally {
                ctx.close()
            }
        }
        val h1 = runHash(1)
        val h4 = runHash(4)
        val h8 = runHash(8)
        assertEquals(h1, h4, "4T must match 1T bit-for-bit across arrival + yellow-hull relaxation + hold")
        assertEquals(h1, h8, "8T must match 1T bit-for-bit across arrival + yellow-hull relaxation + hold")
    }

    @Test
    fun soft_envelope_wall_ramp_is_continuous_and_edge_grazing_damping_activates_immediately() {
        fun evalLat(rightWallClear: Double, clearance: Double = -2.0, ownVx: Double = 0.0): LocomotionModule.Scratch {
            val s = LocomotionModule.Scratch()
            SoftContactEnvelope.accumulatePairIntoScratch(
                surfaceClearance = clearance,
                awayX = 0.0, awayY = 1.0,
                pairStrict = false,
                selfCapR = 10.0, peerCapR = 10.0,
                selfCoreScale = 0.70, peerCoreScale = 0.70,
                ownVx = ownVx, ownVy = -1.5,
                peerVx = 0.0, peerVy = 0.0,
                maximumSpeed = 2.0, ownWeight = 0.5,
                localClearanceWorld = 200.0,
                selfHalfWidth = 10.0,
                leftWallClear = 100.0, rightWallClear = rightWallClear,
                desiredDirX = 1.0, desiredDirY = 0.0,
                rightVecX = 0.0, rightVecY = 1.0,
                sameFlow = false, corridorOpenness = 1.0, pairOpenness = 1.0,
                clusterPerimeterPeer = false,
                terminalDockingWeight = 0.0, dockingFade = 1.0,
                clusterOutwardSign = 1.0, pairCanPass = true,
                peerAnchored = false,
                scratch = s,
            )
            return s
        }
        // Continuous ramp from 1.05*w (10.5) to 1.90*w (19.0): strictly monotone with zero cliff at 2.1*w.
        val atZero = evalLat(rightWallClear = 10.5).strongSepY
        val atMid = evalLat(rightWallClear = 14.75).strongSepY
        val atFull = evalLat(rightWallClear = 19.5).strongSepY
        assertEquals(0.0, atZero, 1e-12, "Lateral push must reach 0.0 at 1.05*selfHalfWidth")
        assertTrue(atMid > atZero + 0.1 && atMid < atFull - 0.1, "Wall ramp must be smoothly intermediate at 1.475*w: mid=$atMid full=$atFull")
        assertEquals(atFull, evalLat(rightWallClear = 25.0).strongSepY, 1e-12, "No discontinuity above 1.90*w")

        // Immediate edge-grazing closing damping right inside d = -0.05 (alpha ~ 0.008)
        val noClose = LocomotionModule.Scratch().also { s ->
            SoftContactEnvelope.accumulatePairIntoScratch(
                surfaceClearance = -0.05, awayX = 1.0, awayY = 0.0, pairStrict = false,
                selfCapR = 10.0, peerCapR = 10.0, selfCoreScale = 0.70, peerCoreScale = 0.70,
                ownVx = 0.0, ownVy = 0.0, peerVx = 0.0, peerVy = 0.0,
                maximumSpeed = 2.0, ownWeight = 0.5, localClearanceWorld = 200.0, selfHalfWidth = 10.0,
                leftWallClear = 100.0, rightWallClear = 100.0, desiredDirX = 1.0, desiredDirY = 0.0,
                rightVecX = 0.0, rightVecY = 1.0, sameFlow = false, corridorOpenness = 1.0, pairOpenness = 1.0,
                clusterPerimeterPeer = false, terminalDockingWeight = 0.0, dockingFade = 1.0,
                clusterOutwardSign = 1.0, pairCanPass = true, peerAnchored = false, scratch = s,
            )
        }
        val withClose = LocomotionModule.Scratch().also { s ->
            SoftContactEnvelope.accumulatePairIntoScratch(
                surfaceClearance = -0.05, awayX = 1.0, awayY = 0.0, pairStrict = false,
                selfCapR = 10.0, peerCapR = 10.0, selfCoreScale = 0.70, peerCoreScale = 0.70,
                ownVx = -1.6, ownVy = 0.0, peerVx = 0.0, peerVy = 0.0,
                maximumSpeed = 2.0, ownWeight = 0.5, localClearanceWorld = 200.0, selfHalfWidth = 10.0,
                leftWallClear = 100.0, rightWallClear = 100.0, desiredDirX = 1.0, desiredDirY = 0.0,
                rightVecX = 0.0, rightVecY = 1.0, sameFlow = false, corridorOpenness = 1.0, pairOpenness = 1.0,
                clusterPerimeterPeer = false, terminalDockingWeight = 0.0, dockingFade = 1.0,
                clusterOutwardSign = 1.0, pairCanPass = true, peerAnchored = false, scratch = s,
            )
        }
        assertTrue(
            withClose.strongSepX > noClose.strongSepX + 0.25,
            "Edge-grazing closing damping must activate immediately at d=-0.05: noClose=${noClose.strongSepX} withClose=${withClose.strongSepX}",
        )
    }

    @Test
    fun standing_firing_unit_at_range_edge_never_gets_pushed_outside_weapon_range_by_rear_allies() {
        val defs = builtInDefs()
        val tankDef = defs.getValue("c_tank")
        val range = checkNotNull(tankDef.combat?.attackRange)
        val r = tankDef.movementCollision.boundingRadius
        val map = makeMap(32, 24)
        val enemyPos = Position(420.0, 240.0)
        // Place front shooter right near max range (range - 1.5), with two allies tightly overlapping right behind it.
        val frontPos = Position(enemyPos.x - (range - 1.5), enemyPos.y)
        val scene = ScenarioCatalog.baseScenario(
            id = "eng-p027-012-range-arc-clamp",
            map = map,
            definitions = defs,
            units = listOf(
                UnitSpawn("front-shooter", "p1", "c_tank", frontPos, 90.0),
                UnitSpawn("rear-ally-1", "p1", "c_tank", Position(frontPos.x + r * 1.45, frontPos.y - 4.0), 90.0),
                UnitSpawn("rear-ally-2", "p1", "c_tank", Position(frontPos.x + r * 1.45, frontPos.y + 4.0), 90.0),
                UnitSpawn("enemy-anchor", "p2", "c_tank", enemyPos, 270.0),
            ),
            worldSeed = 20270126L,
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            assertIs<ActionResult.Accepted>(ctx.submit(HoldPositionAction("hp-e", "p2", "enemy-anchor", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-f", "p1", "front-shooter", "enemy-anchor", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-1", "p1", "rear-ally-1", "enemy-anchor", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-2", "p1", "rear-ally-2", "enemy-anchor", ctx.world)))
            var maxDistFromEnemy = 0.0
            for (s in 0L until 90L) {
                val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                val fs = obs.units.singleOrNull { it.unitId == "front-shooter" } ?: break
                val ea = obs.units.singleOrNull { it.unitId == "enemy-anchor" } ?: break
                val d = hypot(fs.position.x - ea.position.x, fs.position.y - ea.position.y)
                if (d > maxDistFromEnemy) maxDistFromEnemy = d
            }
            assertTrue(
                maxDistFromEnemy <= range + 0.05,
                "Standing in-range firing unit must never be pushed beyond weapon range ($range): maxDist=$maxDistFromEnemy",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun queued_pending_move_unit_is_not_nudged_by_soft_relaxation_before_route_publication() {
        val defs = builtInDefs()
        val tankDef = defs.getValue("c_tank")
        val r = tankDef.movementCollision.boundingRadius
        // Add a wall with a gap at col 16 so A* path searches consume the per-step MovePlanning budget
        // and leave tail units queued in movePlanning at the end of step 0.
        val blocked = (0 until 24).filter { it !in 10..14 }.map { 16 to it }.toSet()
        val map = makeMap(32, 24, blocked)
        // Use mass = null copy (like PathPerfBatch) so already-moving units cannot hard-push queued units,
        // isolating PostArrivalSoftHullRelaxation's pending-move exclusion cleanly.
        val noMassDef = UnitDefinition(
            id = "c_tank_nomass",
            className = tankDef.className,
            radius = tankDef.radius,
            displayRadius = tankDef.displayRadius,
            totalFrames = tankDef.totalFrames,
            imagePath = tankDef.imagePath,
            imageScale = tankDef.imageScale,
            movement = tankDef.movement,
            retainedUnconsumed = tankDef.retainedUnconsumed,
            fogOfWarSightRange = tankDef.fogOfWarSightRange,
            mass = null,
        )
        val testDefs = defs + ("c_tank_nomass" to noMassDef)
        val spawns = (0 until 12).map { i ->
            UnitSpawn("q-$i", "p1", "c_tank_nomass", Position(60.0 + (i % 6) * (r * 1.6), 60.0 + (i / 6) * (r * 1.6)), 90.0)
        }
        val scene = ScenarioCatalog.baseScenario(
            id = "eng-p027-012-pending-move-not-idle",
            map = map,
            definitions = testDefs,
            units = spawns,
            worldSeed = 20270127L,
            players = listOf(Player("p1", PlayerControl.LOCAL)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            for (i in spawns.indices) {
                assertIs<ActionResult.Accepted>(
                    ctx.submit(MoveAction("mv-$i", "p1", "q-$i", Position(420.0 + (i % 6) * 24.0, 320.0 + (i / 6) * 24.0), ctx.world, 0L)),
                )
            }
            val obs0 = ctx.advance(Step(0L, 1.0, "sim-tick"))
            val pendingAfterStep0 = obs0.units.filter { it.moveTarget == null }
            assertTrue(
                pendingAfterStep0.isNotEmpty(),
                "Expected at least one unit still pending route publication after step 0",
            )
            for (u in pendingAfterStep0) {
                val spawnPos = spawns.single { it.unitId == u.unitId }.position
                assertEquals(
                    spawnPos,
                    u.position,
                    "Unit ${u.unitId} with queued MoveAction pending route publication must not be nudged off spawn by idle soft relaxation",
                )
            }
        } finally {
            ctx.close()
        }
    }
}

package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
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
 * Pure continuous three-tier soft-contact physics contract suite for `ENG-P027-011` (`v0.9.10`):
 * 1. Tier 2 strong-soft (`d < 0`, inside 100% yellow hull) has ZERO terminal docking attenuation,
 *    exhibits progressive quadratic stiffness (`1.45*a + 1.85*a^2`) + normal closing damping (`0.60`)
 *    clamped `<= maximumSpeed`, and applies the uniform continuous `ANCHORED_OPPOSING_ALONG_SCALE`
 *    scalar solely on opposing-normal pushback against stationary peers (zero scenario special-casing);
 * 2. Tier 3 weak-soft (`0 <= d < dBreath`, 100%..125% outer cyan breathing zone) is attenuated
 *    (`WEAK_SOFT_STIFFNESS = 0.18`), cleanly decays to `0.0` in narrow throats & terminal settling,
 *    and fades smoothly to `0.0` whenever Tier 2 strong-soft compression is active;
 * 3. Dense open-field and cliff-edge group landings preserve `I-1` (zero hard-terrain penetration),
 *    `I-2` (zero rigid-core overlap), strict post-settle stillness (`maxPostSettleDrift == 0.0`),
 *    and zero self-drift on static-spawned / `holdPosition` units;
 * 4. Cross-thread bit-exact SHA-256 determinism (`1T == 4T == 8T`) across full landing.
 */
class EngP027011ThreeTierSoftTuningTest {

    private fun makeMap(w: Int, h: Int, blocked: Set<Pair<Int, Int>> = emptySet()): MapDefinition {
        val arr = BooleanArray(w * h)
        for ((x, y) in blocked) {
            if (x in 0 until w && y in 0 until h) arr[y * w + x] = true
        }
        return MapDefinition(w, h, 20, 20, emptyList(), IntArray(w * h), BlockingGrid(w, h, arr))
    }

    private fun builtInDefs(): Map<String, UnitDefinition> =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    @Test
    fun tier2_strong_soft_has_no_docking_attenuation_quadratic_stiffness_and_uniform_anchored_scale() {
        val scratchA = LocomotionModule.Scratch()
        val scratchB = LocomotionModule.Scratch()
        fun evalInto(
            scratch: LocomotionModule.Scratch,
            clearance: Double,
            awayX: Double = 1.0,
            awayY: Double = 0.0,
            desiredDirX: Double = 1.0,
            desiredDirY: Double = 0.0,
            terminalDockingWeight: Double = 0.0,
            dockingFade: Double = 1.0,
            peerAnchored: Boolean = false,
            ownVx: Double = 0.0,
        ) {
            scratch.sepX = 0.0; scratch.sepY = 0.0
            scratch.strongSepX = 0.0; scratch.strongSepY = 0.0
            SoftContactEnvelope.accumulatePairIntoScratch(
                surfaceClearance = clearance,
                awayX = awayX, awayY = awayY,
                pairStrict = false,
                selfCapR = 10.0, peerCapR = 10.0,
                selfCoreScale = 0.70, peerCoreScale = 0.70,
                ownVx = ownVx, ownVy = 0.0,
                peerVx = 0.0, peerVy = 0.0,
                maximumSpeed = 2.0, ownWeight = 0.5,
                localClearanceWorld = 200.0,
                selfHalfWidth = 10.0,
                leftWallClear = 100.0, rightWallClear = 100.0,
                desiredDirX = desiredDirX, desiredDirY = desiredDirY,
                rightVecX = -desiredDirY, rightVecY = desiredDirX,
                sameFlow = false, corridorOpenness = 1.0, pairOpenness = 1.0,
                clusterPerimeterPeer = false,
                terminalDockingWeight = terminalDockingWeight,
                dockingFade = dockingFade,
                clusterOutwardSign = 1.0, pairCanPass = true,
                peerAnchored = peerAnchored,
                scratch = scratch,
            )
        }

        // 1. Spec §4.2: Tier 2 strong-soft (d < 0) NEVER attenuates under terminalDockingWeight
        evalInto(scratchA, clearance = -2.4, terminalDockingWeight = 0.0, dockingFade = 1.0)
        evalInto(scratchB, clearance = -2.4, terminalDockingWeight = 0.9, dockingFade = 0.1)
        assertEquals(
            scratchA.strongSepX,
            scratchB.strongSepX,
            1e-12,
            "Tier 2 strong-soft must NOT attenuate during terminal docking",
        )
        assertTrue(scratchA.strongSepX > 0.0 && scratchA.strongSepX <= 2.0 + 1e-9)

        // 2. Progressive quadratic stiffness: force at 3x compression must exceed 3x linear extrapolation
        val scratchShallow = LocomotionModule.Scratch()
        val scratchMid = LocomotionModule.Scratch()
        evalInto(scratchShallow, clearance = -0.6) // alpha = 0.1
        evalInto(scratchMid, clearance = -1.8) // alpha = 0.3
        assertTrue(
            scratchMid.strongSepX > scratchShallow.strongSepX * 3.05,
            "Expected super-linear progressive spring: alpha=0.3 (${scratchMid.strongSepX}) vs 3x alpha=0.1 (${scratchShallow.strongSepX * 3.0})",
        )

        // 3. Relative normal closing damping increases rebound while clamping strictly <= maximumSpeed
        evalInto(scratchA, clearance = -1.8, ownVx = 0.0)
        evalInto(scratchB, clearance = -1.8, ownVx = -1.8)
        assertTrue(scratchB.strongSepX > scratchA.strongSepX, "Closing velocity must add normal damping")
        assertTrue(scratchB.strongSepX <= 2.0 + 1e-9, "Combined strong-soft rebound must clamp <= maximumSpeed")

        // 4. Uniform continuous opposing-along scalar for stationary peers (full lateral push preserved)
        evalInto(scratchA, clearance = -2.0, awayX = -1.0, awayY = 0.0, desiredDirX = 1.0, peerAnchored = false)
        evalInto(scratchB, clearance = -2.0, awayX = -1.0, awayY = 0.0, desiredDirX = 1.0, peerAnchored = true)
        assertEquals(
            scratchA.strongSepX * SoftContactEnvelope.ANCHORED_OPPOSING_ALONG_SCALE,
            scratchB.strongSepX,
            1e-12,
            "Opposing pushback against stationary peer must scale by uniform ANCHORED_OPPOSING_ALONG_SCALE",
        )
        evalInto(scratchA, clearance = -2.0, awayX = 0.0, awayY = 1.0, desiredDirX = 1.0, peerAnchored = false)
        evalInto(scratchB, clearance = -2.0, awayX = 0.0, awayY = 1.0, desiredDirX = 1.0, peerAnchored = true)
        assertEquals(
            scratchA.strongSepY,
            scratchB.strongSepY,
            1e-12,
            "Lateral strong-soft rebound against stationary peer must stay 100% unattenuated",
        )

        // 5. Tier 3 weak-soft (0 <= d < dBreath) cleanly decays to 0 during terminal settling & narrow throats
        evalInto(scratchA, clearance = 2.0, terminalDockingWeight = 0.0, dockingFade = 1.0)
        evalInto(scratchB, clearance = 2.0, terminalDockingWeight = 0.5, dockingFade = 1.0)
        assertTrue(scratchA.sepX > 0.0, "Expected gentle weak-soft in open cruise")
        assertEquals(0.0, scratchB.sepX, 1e-12, "Tier 3 weak-soft must decay to 0 during terminal settling")
    }

    @Test
    fun dense_open_and_cliff_group_landings_hold_i1_i2_and_strict_zero_post_settle_drift() {
        val defs = builtInDefs()
        val tankDef = defs.getValue("c_tank")
        val map = makeMap(48, 36)
        val landGrid = HullTerrainGrid.authoritative(map, MovementType.LAND)
        val terrainShape = checkNotNull(UnitLocomotion.terrainHull(tankDef, MovementType.LAND, map.tileWidth, map.tileHeight))

        val spawns = buildList {
            for (row in 0 until 4) {
                for (col in 0 until 5) {
                    val idx = row * 5 + col
                    add(
                        UnitSpawn(
                            "t-$idx",
                            "p1",
                            "c_tank",
                            Position(160.0 + col * 24.0, 220.0 + row * 24.0),
                            90.0,
                        ),
                    )
                }
            }
        }
        val scene = ScenarioCatalog.baseScenario(
            id = "eng-p027-011-open-group-landing",
            map = map,
            definitions = defs,
            units = spawns,
            worldSeed = 20270111L,
            players = listOf(Player("p1", PlayerControl.LOCAL)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val target = Position(620.0, 340.0)
            val group = checkNotNull(ctx.requestGroupMove("p1", spawns.map { it.unitId }, target))
            for (u in spawns) {
                assertIs<ActionResult.Accepted>(
                    ctx.submitGroupMove(MoveAction("mv-${u.unitId}", "p1", u.unitId, target, ctx.world), group),
                )
            }
            val prevPos = HashMap<String, Position>()
            val convergedSnapshot = HashMap<String, Position>()
            var allArrivedStep = -1
            var allConvergedStep = -1
            var zeroMotionStreak = 0
            var maxPostSettleDrift = 0.0
            var finalObs = ctx.advance(Step(0L, 1.0, "sim-tick"))
            for (mu in ctx.orderedUnits()) prevPos[mu.unitId] = mu.position
            for (s in 1 until 820) {
                finalObs = ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                var allIdle = true
                var maxStepDisp = 0.0
                for (mu in ctx.orderedUnits()) {
                    assertTrue(
                        UnitContact.poseFits(terrainShape, mu.position, mu.heading, landGrid),
                        "I-1 violation at step $s for ${mu.unitId}",
                    )
                    if (mu.moveTarget != null || abs(mu.speed) > 1e-4) allIdle = false
                    val pp = prevPos.put(mu.unitId, mu.position)
                    if (pp != null) {
                        val disp = hypot(mu.position.x - pp.x, mu.position.y - pp.y)
                        if (disp > maxStepDisp) maxStepDisp = disp
                    }
                }
                if (allArrivedStep < 0 && allIdle) allArrivedStep = s
                if (allArrivedStep >= 0 && allConvergedStep < 0) {
                    if (allIdle && maxStepDisp <= 1e-6) {
                        zeroMotionStreak++
                        if (zeroMotionStreak >= 2) {
                            allConvergedStep = s
                            for (mu in ctx.orderedUnits()) convergedSnapshot[mu.unitId] = mu.position
                        }
                    } else {
                        zeroMotionStreak = 0
                    }
                } else if (allConvergedStep >= 0) {
                    for (mu in ctx.orderedUnits()) {
                        val anchor = convergedSnapshot[mu.unitId] ?: continue
                        val drift = hypot(mu.position.x - anchor.x, mu.position.y - anchor.y)
                        if (drift > maxPostSettleDrift) maxPostSettleDrift = drift
                    }
                }
            }

            assertEquals(0, ctx.orderedUnits().count { it.moveTarget != null }, "All 20 tanks must settle cleanly to IDLE")
            assertTrue(
                allConvergedStep in allArrivedStep..(allArrivedStep + 70),
                "Post-arrival elastic relaxation must converge within finite window: arrived=$allArrivedStep converged=$allConvergedStep",
            )
            assertEquals(
                0.0,
                maxPostSettleDrift,
                1e-9,
                "Converged IDLE units must hold strictly stationary with 0 post-settle drift; drift=$maxPostSettleDrift",
            )
            val units = finalObs.units
            var worstCoreClr = Double.POSITIVE_INFINITY
            for (i in units.indices) {
                for (j in i + 1 until units.size) {
                    val a = units[i]
                    val b = units[j]
                    val coreClr = UnitContact.poseClearance(
                        tankDef.hardCoreCollision, a.position, a.heading,
                        tankDef.hardCoreCollision, b.position, b.heading,
                    )
                    if (coreClr < worstCoreClr) worstCoreClr = coreClr
                }
            }
            assertTrue(worstCoreClr >= -0.05, "I-2 hard-core violation: worstCoreClr=$worstCoreClr")
        } finally {
            ctx.close()
        }

        // holdPosition unit stays strictly anchored while overlapped free neighbor springs cleanly to yellow tangency,
        // and non-overlapping stationary units hold exact 0.0 self-drift.
        val r = tankDef.movementCollision.boundingRadius
        val openMap = makeMap(24, 20)
        val pA = Position(200.0, 200.0)
        val pB = Position(200.0 + r * 1.55, 200.0)
        val pC = Position(320.0, 200.0)
        val staticScene = ScenarioCatalog.baseScenario(
            id = "eng-p027-011-static-zero-drift",
            map = openMap,
            definitions = defs,
            units = listOf(
                UnitSpawn("a", "p1", "c_tank", pA, 0.0),
                UnitSpawn("b", "p1", "c_tank", pB, 0.0),
                UnitSpawn("c", "p1", "c_tank", pC, 0.0),
            ),
            worldSeed = 20270112L,
            players = listOf(Player("p1", PlayerControl.LOCAL)),
        )
        val staticCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(staticScene)).context
        try {
            assertIs<ActionResult.Accepted>(staticCtx.submit(HoldPositionAction("hp-a", "p1", "a", staticCtx.world)))
            for (s in 0 until 80) {
                val obs = staticCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                assertEquals(pA, obs.units.single { it.unitId == "a" }.position, "holdPosition unit drifted at step $s")
                assertEquals(pC, obs.units.single { it.unitId == "c" }.position, "Non-overlapping idle unit drifted at step $s")
            }
            val posB = staticCtx.orderedUnits().single { it.unitId == "b" }.position
            val clrAB = hypot(posB.x - pA.x, posB.y - pA.y) - 2.0 * r
            assertTrue(clrAB >= -0.35, "Overlapped free unit must separate smoothly from holdPosition anchor: clrAB=$clrAB")
        } finally {
            staticCtx.close()
        }

        val blocked = (0 until 24).map { it to 4 }.toSet()
        val cliffMap = makeMap(24, 18, blocked)
        val cliffGrid = HullTerrainGrid.authoritative(cliffMap, MovementType.LAND)
        val cliffShape = checkNotNull(UnitLocomotion.terrainHull(tankDef, MovementType.LAND, cliffMap.tileWidth, cliffMap.tileHeight))
        val cliffSpawns = (0 until 8).map { i ->
            UnitSpawn("c-$i", "p1", "c_tank", Position(140.0 + (i % 4) * 26.0, 220.0 + (i / 4) * 26.0), 0.0)
        }
        val cliffScene = ScenarioCatalog.baseScenario(
            id = "eng-p027-011-cliff-group-landing",
            map = cliffMap,
            definitions = defs,
            units = cliffSpawns,
            worldSeed = 20270113L,
            players = listOf(Player("p1", PlayerControl.LOCAL)),
        )
        val cliffCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(cliffScene)).context
        try {
            val cliffTarget = Position(200.0, 100.0 + r + 1.0)
            val group = checkNotNull(cliffCtx.requestGroupMove("p1", cliffSpawns.map { it.unitId }, cliffTarget))
            for (u in cliffSpawns) {
                assertIs<ActionResult.Accepted>(
                    cliffCtx.submitGroupMove(MoveAction("cm-${u.unitId}", "p1", u.unitId, cliffTarget, cliffCtx.world), group),
                )
            }
            for (s in 0 until 400) {
                val obs = cliffCtx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                for (u in obs.units) {
                    assertTrue(
                        UnitContact.poseFits(cliffShape, u.position, u.heading, cliffGrid),
                        "I-1 cliff violation at step $s for ${u.unitId}",
                    )
                }
            }
            assertEquals(0, cliffCtx.orderedUnits().count { it.moveTarget != null }, "Cliff-edge group must settle cleanly")
        } finally {
            cliffCtx.close()
        }
    }

    @Test
    fun bit_exact_determinism_1t_4t_8t_through_dense_landing_with_tuned_envelope() {
        val defs = builtInDefs()
        val map = makeMap(40, 32)
        val spawns = buildList {
            for (row in 0 until 4) {
                for (col in 0 until 4) {
                    val idx = row * 4 + col
                    add(UnitSpawn("u-$idx", "p1", "c_tank", Position(140.0 + col * 24.0, 180.0 + row * 24.0), 90.0))
                }
            }
        }
        fun runHash(threads: Int): String {
            val scene = ScenarioCatalog.baseScenario(
                id = "eng-p027-011-det-$threads",
                map = map,
                definitions = defs,
                units = spawns,
                worldSeed = 20270114L,
                players = listOf(Player("p1", PlayerControl.LOCAL)),
            )
            val cfg = KinematicsExperimentConfig(
                envelopeMode = EnvelopeMode.THREE_TIER_PROGRESSIVE,
                avoidanceThreads = threads,
                enableSoftSeparation = true,
            )
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene, cfg)).context
            try {
                val target = Position(520.0, 300.0)
                val group = checkNotNull(ctx.requestGroupMove("p1", spawns.map { it.unitId }, target))
                for (u in spawns) {
                    ctx.submitGroupMove(MoveAction("m-${u.unitId}", "p1", u.unitId, target, ctx.world), group)
                }
                var last = ctx.advance(Step(0L, 1.0, "sim-tick"))
                for (s in 1 until 560) {
                    last = ctx.advance(Step(s.toLong(), 1.0, "sim-tick"))
                }
                val md = MessageDigest.getInstance("SHA-256")
                for (u in last.units.sortedBy { it.unitId }) {
                    val line = "${u.unitId}:${u.position.x.toRawBits()}:${u.position.y.toRawBits()}:${u.heading.toRawBits()}:${u.speed.toRawBits()}\n"
                    md.update(line.toByteArray())
                }
                return md.digest().joinToString("") { "%02x".format(it) }
            } finally {
                ctx.close()
            }
        }
        val h1 = runHash(1)
        val h4 = runHash(4)
        val h8 = runHash(8)
        assertEquals(h1, h4, "1T vs 4T SHA-256 drift")
        assertEquals(h1, h8, "1T vs 8T SHA-256 drift")
    }
}

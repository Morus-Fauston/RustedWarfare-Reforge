package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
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
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Core-level unit tests for `ReadOnlyNavSoAView` completeness, subdivided-grid `isTerrainClearInRadius`,
 * dual-point `FLAG_CAN_TURN_IN_PLACE` synchronization across `beginStepImpl` / `refreshFrozenUnitsImpl`,
 * and exact mathematical parity between public `KinematicGeometryPrimitives` and internal engine solvers.
 */
class EngP029005NavSoAViewAndSubdividedClearanceTest {
    private fun coreUnits() = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    private fun buildWaterScenario(): Scenario {
        val defs = coreUnits()
        val w = 30
        val h = 30
        val blockedWater = BooleanArray(w * h) { idx ->
            val c = idx % w
            val r = idx / w
            c == 15 && r == 15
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
        val spawns = listOf(
            UnitSpawn("ship-no-turn", "p1", "battleShip", Position(140.0, 140.0), 0.0),
            UnitSpawn("boat-turn", "p1", "gunBoat", Position(265.0, 310.0), 0.0),
            UnitSpawn("boat-right", "p1", "gunBoat", Position(355.0, 310.0), 0.0),
            UnitSpawn("boat-bottom", "p1", "gunBoat", Position(310.0, 355.0), 0.0),
        )
        return Scenario(
            scenarioId = "nav-soa-subdivided-clearance",
            map = map,
            unitDefinitions = mapOf(
                "battleShip" to defs.getValue("battleShip"),
                "gunBoat" to defs.getValue("gunBoat"),
            ),
            players = listOf(Player("p1", PlayerControl.LOCAL, "team-a")),
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = 20290051,
                initialFrameCounter = -1,
                unitObjectIds = mapOf(
                    "ship-no-turn" to 1L,
                    "boat-turn" to 2L,
                    "boat-right" to 3L,
                    "boat-bottom" to 4L,
                ),
                nextObjectId = 5L,
            ),
        )
    }

    @Test
    fun `isTerrainClearInRadius stays exact on subdivided terrain and refreshFrozenUnits preserves canTurnInPlace`() {
        val scenario = buildWaterScenario()
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(scenario, KinematicsExperimentConfig.DEFAULT),
        ).context
        try {
            ctx.spatialIndex.beginStep(captureFrozen = true)
            val soa = ctx.spatialIndex.soaSnapshot()
            val shipSlot = ctx.spatialIndex.navSlotOf("ship-no-turn")
            val boatSlot = ctx.spatialIndex.navSlotOf("boat-turn")
            val rightSlot = ctx.spatialIndex.navSlotOf("boat-right")
            val bottomSlot = ctx.spatialIndex.navSlotOf("boat-bottom")
            assertTrue(shipSlot >= 0 && boatSlot >= 0 && rightSlot >= 0 && bottomSlot >= 0)

            // 1. Verify initial beginStepImpl populated FLAG_CAN_TURN_IN_PLACE & maxTurnSpeed accurately
            assertFalse(soa.canTurnInPlace(shipSlot), "battleShip must have canTurnInPlace == false after beginStep")
            assertTrue(soa.canTurnInPlace(boatSlot), "gunBoat must have canTurnInPlace == true after beginStep")
            assertTrue(soa.maxTurnSpeed[shipSlot] > 0.0)
            assertTrue(soa.maxTurnSpeed[boatSlot] > soa.maxTurnSpeed[shipSlot])

            // 2. Verify refreshFrozenUnitsImpl (same-tick fast-start path) preserves FLAG_CAN_TURN_IN_PLACE & maxTurnSpeed
            val shipUnit = checkNotNull(ctx.units["ship-no-turn"])
            val boatUnit = checkNotNull(ctx.units["boat-turn"])
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("m-ship", "p1", "ship-no-turn", Position(400.0, 400.0), ctx.world)),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("m-boat", "p1", "boat-turn", Position(400.0, 400.0), ctx.world)),
            )
            ctx.spatialIndex.refreshFrozenUnits(listOf(shipUnit, boatUnit))
            assertFalse(soa.canTurnInPlace(shipSlot), "battleShip must NOT lose canTurnInPlace == false on refreshFrozenUnits")
            assertTrue(soa.canTurnInPlace(boatSlot), "gunBoat must keep canTurnInPlace == true on refreshFrozenUnits")
            assertEquals(UnitLocomotion.movement(shipUnit).maxTurnSpeed, soa.maxTurnSpeed[shipSlot], 0.0)

            // 3. Verify subdivided PlanningTerrain (`isSubdivided == true`): open space returns true (NOT constant false!),
            //    and exact circle-vs-subdivided-tile AABB boundary precision around blocked base cell (15, 15) = [300..320] x [300..320].
            //    boat-turn is at (265, 310): exact Euclidean distance to [300..320] x [300..320] is 35.0 px.
            val baseBlocked = BooleanArray(30 * 30) { idx -> (idx % 30) == 15 && (idx / 30) == 15 }
            val subTerrain = PlanningTerrain(30, 30, 20, 20, baseBlocked).subdivided(2)
            assertTrue(subTerrain.isSubdivided, "Expected subdivided PlanningTerrain")

            val view = NavStepSoAReadOnlyAdapter(ctx.movementPlanning.movementHost, soa, subTerrain)
            // Legacy isAllConnectedInRadius returns false on subdivided terrain, while isTerrainClearInRadius stays exact:
            assertFalse(view.isAllConnectedInRadius(shipSlot, 40.0))
            assertTrue(view.isTerrainClearInRadius(shipSlot, 60.0), "Open area on subdivided terrain must return true")
            assertFalse(view.isTerrainClearInRadius(shipSlot, 150.0), "Radius crossing world border (pos=140) must return false")

            assertTrue(view.isTerrainClearInRadius(boatSlot, 34.5), "Distance to blocked tile is 35.0; radius 34.5 must be clear")
            assertFalse(view.isTerrainClearInRadius(boatSlot, 35.0), "Distance to blocked tile is 35.0; closed radius 35.0 must be blocked")
            assertFalse(view.isTerrainClearInRadius(boatSlot, 40.0), "Radius 40.0 overlapping blocked tile must be blocked")
            // Symmetric right-side (355, 310) & bottom-side (310, 355) exact tangent checks on subdivided terrain:
            assertTrue(view.isTerrainClearInRadius(rightSlot, 34.5), "Right-side distance is 35.0; radius 34.5 must be clear")
            assertFalse(view.isTerrainClearInRadius(rightSlot, 35.0), "Right-side exact tangent radius 35.0 must be blocked")
            assertTrue(view.isTerrainClearInRadius(bottomSlot, 34.5), "Bottom-side distance is 35.0; radius 34.5 must be clear")
            assertFalse(view.isTerrainClearInRadius(bottomSlot, 35.0), "Bottom-side exact tangent radius 35.0 must be blocked")
            assertFalse(view.isTerrainClearInRadius(boatSlot, -1.0), "Negative radius must return false")
            assertFalse(view.isTerrainClearInRadius(boatSlot, Double.NaN), "NaN radius must return false")

            // 4. Verify lazy cached localClearanceWorld matches LocomotionModule.estimateLocalClearanceWorld bit-for-bit
            val expectedShipClear = LocomotionModule.estimateLocalClearanceWorld(subTerrain, Position(140.0, 140.0))
            assertEquals(expectedShipClear.toRawBits(), view.localClearanceWorld(shipSlot).toRawBits())
            // Second read hits cache and returns identical bits
            assertEquals(expectedShipClear.toRawBits(), view.localClearanceWorld(shipSlot).toRawBits())
            assertEquals(soa.maxTurnSpeed[shipSlot].toRawBits(), view.maxTurnSpeed(shipSlot).toRawBits())
            assertFalse(view.canTurnInPlace(shipSlot))
            assertTrue(view.canTurnInPlace(boatSlot))

            // 5. Verify cross-slot resolution (`slot != primarySlot` -> host.authorizedPlanningTerrainForUnit)
            //    and multi-threaded concurrent reads of shared NavStepSoAReadOnlyAdapter remain bit-identical.
            val primaryTerrain = ctx.movementPlanning.planningTerrainFor(shipUnit, scenario.map)
            val sharedView = NavStepSoAReadOnlyAdapter(
                ctx.movementPlanning.movementHost, soa, primaryTerrain, primarySlot = shipSlot,
            )
            val refBoatTerrain = assertNotNull(sharedView.authorizedTerrain(boatSlot))
            val refBoatClearBits = sharedView.localClearanceWorld(boatSlot).toRawBits()
            val refRightClear = sharedView.isTerrainClearInRadius(rightSlot, 34.5)
            val refRightTangent = sharedView.isTerrainClearInRadius(rightSlot, 35.0)
            val refBottomTangent = sharedView.isTerrainClearInRadius(bottomSlot, 35.0)
            assertTrue(refRightClear)
            assertFalse(refRightTangent)
            assertFalse(refBottomTangent)
            assertEquals(scenario.map.widthTiles, refBoatTerrain.widthTiles)

            // Fresh shared adapter hammered concurrently across 4 threads before caches are populated:
            val concurrentView = NavStepSoAReadOnlyAdapter(
                ctx.movementPlanning.movementHost, soa, primaryTerrain, primarySlot = shipSlot,
            )
            val pool = Executors.newFixedThreadPool(4)
            try {
                val tasks = (0 until 4).map {
                    Callable {
                        repeat(200) {
                            assertNotNull(concurrentView.authorizedTerrain(boatSlot))
                            assertNotNull(concurrentView.authorizedTerrain(rightSlot))
                            assertEquals(refBoatClearBits, concurrentView.localClearanceWorld(boatSlot).toRawBits())
                            assertTrue(concurrentView.isTerrainClearInRadius(rightSlot, 34.5))
                            assertFalse(concurrentView.isTerrainClearInRadius(rightSlot, 35.0))
                            assertFalse(concurrentView.isTerrainClearInRadius(bottomSlot, 35.0))
                        }
                    }
                }
                pool.invokeAll(tasks).forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `public KinematicGeometryPrimitives match internal soft envelope wall planes and ORCA planes bit-for-bit`() {
        // 1. SoftContactEnvelope parity (both strong-soft d < 0 and weak-soft 0 <= d < dBreath)
        val scratch = LocomotionModule.Scratch()
        val out4 = DoubleArray(4)
        for (clearance in listOf(-4.2, -0.5, 0.0, 2.4, 8.0)) {
            scratch.strongSepX = 0.0; scratch.strongSepY = 0.0
            scratch.sepX = 0.0; scratch.sepY = 0.0
            out4.fill(0.0)
            SoftContactEnvelope.accumulatePairIntoScratch(
                surfaceClearance = clearance,
                awayX = 0.8, awayY = 0.6, pairStrict = false,
                selfCapR = 12.0, peerCapR = 14.0,
                selfCoreScale = 0.72, peerCoreScale = 0.75,
                ownVx = -0.8, ownVy = -0.3, peerVx = 0.4, peerVy = 0.2,
                maximumSpeed = 2.2, ownWeight = 0.55,
                localClearanceWorld = 95.0, selfHalfWidth = 12.0,
                leftWallClear = 18.0, rightWallClear = 45.0,
                desiredDirX = 0.6, desiredDirY = 0.8,
                rightVecX = -0.8, rightVecY = 0.6,
                sameFlow = true, corridorOpenness = 0.85, pairOpenness = 0.75,
                clusterPerimeterPeer = false, terminalDockingWeight = 0.0, dockingFade = 0.9,
                clusterOutwardSign = 1.0, pairCanPass = true, peerAnchored = true,
                scratch = scratch,
            )
            KinematicGeometryPrimitives.evaluateSoftSeparationPairInto(
                surfaceClearance = clearance,
                awayX = 0.8, awayY = 0.6, pairStrict = false,
                selfCapR = 12.0, peerCapR = 14.0,
                selfCoreScale = 0.72, peerCoreScale = 0.75,
                ownVx = -0.8, ownVy = -0.3, peerVx = 0.4, peerVy = 0.2,
                maximumSpeed = 2.2, ownWeight = 0.55,
                localClearanceWorld = 95.0, selfHalfWidth = 12.0,
                leftWallClear = 18.0, rightWallClear = 45.0,
                desiredDirX = 0.6, desiredDirY = 0.8,
                rightVecX = -0.8, rightVecY = 0.6,
                sameFlow = true, corridorOpenness = 0.85, pairOpenness = 0.75,
                terminalDockingWeight = 0.0, dockingFade = 0.9,
                peerAnchored = true, clusterPerimeterPeer = false,
                clusterOutwardSign = 1.0, pairCanPass = true,
                outAccum4 = out4,
            )
            assertEquals(scratch.strongSepX.toRawBits(), out4[0].toRawBits(), "strongSepX mismatch at d=$clearance")
            assertEquals(scratch.strongSepY.toRawBits(), out4[1].toRawBits(), "strongSepY mismatch at d=$clearance")
            assertEquals(scratch.sepX.toRawBits(), out4[2].toRawBits(), "sepX mismatch at d=$clearance")
            assertEquals(scratch.sepY.toRawBits(), out4[3].toRawBits(), "sepY mismatch at d=$clearance")
        }

        // 2. Static wall half-plane parity
        val blocked = BooleanArray(20 * 20) { idx ->
            val c = idx % 20
            val r = idx / 20
            (c == 6 && r in 4..8) || (c in 6..9 && r == 8)
        }
        val terrain = PlanningTerrain(20, 20, 20, 20, blocked)
        val queryPos = Position(108.0, 142.0)
        val internalWalls = LocomotionModule.buildStaticWallHalfPlanes(
            terrain, queryPos, hardRadius = 11.0, wallTimeHorizon = 4.0, delta = 1.0, maxSpeed = 2.0,
        )
        val px = DoubleArray(16); val py = DoubleArray(16)
        val nx = DoubleArray(16); val ny = DoubleArray(16)
        val dx = DoubleArray(16); val dy = DoubleArray(16)
        val wDist = DoubleArray(49); val wPx = DoubleArray(49); val wPy = DoubleArray(49)
        val wNx = DoubleArray(49); val wNy = DoubleArray(49)
        val pubCount = KinematicGeometryPrimitives.extractStaticWallHalfPlanesInto(
            terrain, queryPos.x, queryPos.y, 11.0, 11.0, 4.0, 1.0, 2.0,
            px, py, nx, ny, dx, dy, offset = 0, maxPlanes = 16,
            workCandDist = wDist, workCandPx = wPx, workCandPy = wPy, workCandNx = wNx, workCandNy = wNy,
        )
        assertEquals(internalWalls.size, pubCount)
        for (i in 0 until pubCount) {
            assertEquals(internalWalls[i].point.x.toRawBits(), px[i].toRawBits())
            assertEquals(internalWalls[i].point.y.toRawBits(), py[i].toRawBits())
            assertEquals(internalWalls[i].normal.x.toRawBits(), nx[i].toRawBits())
            assertEquals(internalWalls[i].normal.y.toRawBits(), ny[i].toRawBits())
            assertEquals(internalWalls[i].direction.x.toRawBits(), dx[i].toRawBits())
            assertEquals(internalWalls[i].direction.y.toRawBits(), dy[i].toRawBits())
        }

        // 3. Pairwise RVO2 ORCA half-plane parity (separated leg, cutoff disc, and overlapping penetration)
        val testCases = listOf(
            doubleArrayOf(30.0, 5.0, 1.5, 0.2, -1.0, -0.1, 20.0),
            doubleArrayOf(22.0, 0.0, 2.0, 0.0, -1.5, 0.0, 20.0),
            doubleArrayOf(12.0, 4.0, 0.8, 0.4, -0.6, 0.1, 20.0),
        )
        for ((idx, tc) in testCases.withIndex()) {
            val relX = tc[0]; val relY = tc[1]
            val ownVx = tc[2]; val ownVy = tc[3]
            val peerVx = tc[4]; val peerVy = tc[5]
            val combR = tc[6]
            val internalOk = LocomotionModule.buildDynamicOrcaPlaneIntoPrim(
                relX = relX, relY = relY,
                distSq = relX * relX + relY * relY,
                dist = hypot(relX, relY),
                ownVx = ownVx, ownVy = ownVy,
                peerVx = peerVx, peerVy = peerVy,
                peerSpeed = hypot(peerVx, peerVy),
                combinedRadius = combR, timeHorizon = 12.0, delta = 1.0,
                responsibility = 0.5, desDirX = 1.0, desDirY = 0.0,
                peerMoving = true, tieBreakSign = 1.0, outIdx = 0, scratch = scratch,
            )
            val publicOk = KinematicGeometryPrimitives.buildPairwiseOrcaHalfPlaneInto(
                relX = relX, relY = relY,
                ownVx = ownVx, ownVy = ownVy,
                peerVx = peerVx, peerVy = peerVy,
                combinedRadius = combR, timeHorizon = 12.0, delta = 1.0,
                responsibility = 0.5, desiredDirX = 1.0, desiredDirY = 0.0,
                peerMoving = true, tieBreakSign = 1.0,
                outPx = px, outPy = py, outNx = nx, outNy = ny, outDx = dx, outDy = dy, outIndex = 0,
            )
            assertEquals(internalOk, publicOk, "Validity mismatch for case $idx")
            assertTrue(publicOk)
            assertEquals(scratch.dynPx[0].toRawBits(), px[0].toRawBits(), "px mismatch for case $idx")
            assertEquals(scratch.dynPy[0].toRawBits(), py[0].toRawBits(), "py mismatch for case $idx")
            assertEquals(scratch.dynNx[0].toRawBits(), nx[0].toRawBits(), "nx mismatch for case $idx")
            assertEquals(scratch.dynNy[0].toRawBits(), ny[0].toRawBits(), "ny mismatch for case $idx")
            assertEquals(scratch.dynDx[0].toRawBits(), dx[0].toRawBits(), "dx mismatch for case $idx")
            assertEquals(scratch.dynDy[0].toRawBits(), dy[0].toRawBits(), "dy mismatch for case $idx")
        }
    }
}

package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Core-level unit tests for navigation clearance-ring shortcuts and parallel guidance pre-sampling:
 * 1. Exact cell-by-cell mathematical equality of `BlockingGrid.chebyshevRings()` against
 *    `TerrainClearanceField` across all four directional quadrants + `HullTerrainGrid.isBoxClearByRings`.
 * 2. Guidance pre-sample O(1) reuse (`guidanceHitCount`) and `1T == 4T == 8T` bit-exact determinism
 *    under `AtomicInteger(8)` micro-chunk work stealing.
 */
class EngP029006NavShavingAndClearanceRingsTest {
    @Test
    fun `BlockingGrid chebyshevRings matches TerrainClearanceField cell-for-cell across all four quadrants`() {
        val w = 32
        val h = 28
        val blocked = BooleanArray(w * h) { idx ->
            val c = idx % w
            val r = idx / w
            // Place obstacles in corners, interior islands, and asymmetric ridges exercising all 4 quadrants
            (c == 0 && r == 0) ||
                (c == w - 1 && r == 0) ||
                (c == 0 && r == h - 1) ||
                (c == 9 && r == 14) ||
                (c == 21 && r == 8) ||
                (c in 14..18 && r == 20)
        }
        val grid = BlockingGrid(w, h, blocked)
        val rings = grid.chebyshevRings()
        val refTerrain = PlanningTerrain(w, h, 20, 20, blocked)
        val refField = refTerrain.clearanceField()

        for (r in 0 until h) {
            for (c in 0 until w) {
                val idx = r * w + c
                assertEquals(
                    refField.clearanceRingsAt(idx),
                    rings[idx],
                    "Chebyshev clearance mismatch at ($c, $r)",
                )
            }
        }

        // Open map: all cells return 32767
        val openGrid = BlockingGrid(12, 12, BooleanArray(144))
        assertTrue(openGrid.chebyshevRings().all { it == 32_767 })

        // HullTerrainGrid.isBoxClearByRings soundness: never returns true if any cell in box is blocked
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h),
            blocking = grid,
        )
        val authGrid = HullTerrainGrid.authoritative(map, MovementType.LAND)
        val authPlanGrid = HullTerrainGrid.authorized(refTerrain)
        for (r in 0 until h) {
            for (c in 0 until w) {
                val cx = (c + 0.5) * 20.0
                val cy = (r + 0.5) * 20.0
                for (radius in doubleArrayOf(8.0, 25.0, 55.0)) {
                    val hasBlocked = authGrid.anyBlockedPrim(
                        cx - radius, cx + radius, cy - radius, cy + radius,
                    ) { _, _ -> true }
                    if (hasBlocked) {
                        assertFalse(
                            authGrid.isBoxClearByRings(cx, cy, cx - radius, cx + radius, cy - radius, cy + radius),
                            "Authoritative isBoxClearByRings false positive at ($c,$r) r=$radius",
                        )
                        assertFalse(
                            authPlanGrid.isBoxClearByRings(cx, cy, cx - radius, cx + radius, cy - radius, cy + radius),
                            "Authorized isBoxClearByRings false positive at ($c,$r) r=$radius",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `built-in micro-chunk sharded solver reuses pre-sampled guidance and keeps 1T eq 4T eq 8T bit-identical`() {
        val defs = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units
        val w = 70
        val h = 40
        // Peninsula / cape obstacle forcing heavy cape-rounding on leading ships and open water on trailing ships
        val waterBlocked = BooleanArray(w * h) { idx ->
            val c = idx % w
            val r = idx / w
            c in 28..35 && r in 0..22
        }
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h),
            blocking = BlockingGrid(w, h, BooleanArray(w * h) { true }),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
        )
        val spawns = (0 until 32).map { i ->
            val type = if (i % 4 == 0) "battleShip" else "gunBoat"
            UnitSpawn("ship-$i", "p1", type, Position(120.0 + (i % 8) * 44.0, 140.0 + (i / 8) * 46.0), 90.0)
        }
        val scenario = Scenario(
            scenarioId = "q4-cape-micro-chunk-determinism",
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
                worldSeed = 20290062,
                initialFrameCounter = -1,
                unitObjectIds = spawns.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (spawns.size + 1).toLong(),
            ),
        )
        val unitIds = spawns.map { it.unitId }
        val goal = Position(1180.0, 260.0)

        fun runTrial(threads: Int): Pair<String, ShardedAvoidanceStats> {
            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(scenario, KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads)),
            ).context
            try {
                val plan = checkNotNull(ctx.requestGroupMove("p1", unitIds, goal))
                for (id in unitIds) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submitGroupMove(MoveAction("m-$id", "p1", id, goal, ctx.world), plan),
                    )
                }
                for (s in 0L until 160L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                }
                val obs = ctx.observe()
                val digest = obs.units.sortedBy { it.unitId }.joinToString("|") { u ->
                    "${u.unitId}:${u.position.x.toRawBits()}:${u.position.y.toRawBits()}:${u.heading.toRawBits()}:${u.speed.toRawBits()}"
                }
                return digest to ctx.shardedAvoidanceStats()
            } finally {
                ctx.close()
            }
        }

        val (d1, _) = runTrial(1)
        val (d4, s4) = runTrial(4)
        val (d8, s8) = runTrial(8)
        assertEquals(d1, d4, "1T vs 4T cape-rounding built-in micro-chunk trajectories must be 100% bit-identical")
        assertEquals(d1, d8, "1T vs 8T cape-rounding built-in micro-chunk trajectories must be 100% bit-identical")
        assertTrue(s4.guidanceHitCount > 1_000L, "4T must reuse pre-sampled guidance in O(1) (got ${s4.guidanceHitCount})")
        assertTrue(s8.guidanceHitCount > 1_000L, "8T must reuse pre-sampled guidance in O(1) (got ${s8.guidanceHitCount})")
        assertTrue(s8.hitCount > 1_000L, "8T must achieve high pre-solved avoidance hits (got ${s8.hitCount})")
        assertEquals(0L, s8.missCount, "8T en-route cape rounding should have 0 avoidance cache misses (firstMiss=${s8.firstMissDiagnostic})")
    }
}

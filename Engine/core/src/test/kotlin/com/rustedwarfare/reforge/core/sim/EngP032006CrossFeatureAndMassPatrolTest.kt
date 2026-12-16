package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngP032006CrossFeatureAndMassPatrolTest {

    private fun openScenario(
        id: String,
        w: Int = 60,
        h: Int = 40,
        blocked: BooleanArray = BooleanArray(w * h),
        units: List<UnitSpawn>,
        players: List<Player> = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
    ): Scenario {
        val base = TestContentFactory.openScenario()
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = base.map.tileWidth,
            tileHeight = base.map.tileHeight,
            tileSets = base.map.tileSets,
            groundGids = IntArray(w * h) { base.map.groundGids[0] },
            blocking = BlockingGrid(w, h, blocked),
        )
        return base.copy(
            scenarioId = id,
            map = map,
            players = players,
            units = units,
        )
    }

    @Test
    fun bridge_formation_rally85_attack_move_full_chain() {
        val w = 64
        val h = 36
        val wallCol = 24
        val blocked = BooleanArray(w * h)
        for (r in 0 until h) {
            if (r !in 16 until 19) {
                blocked[r * w + wallCol] = true
                blocked[r * w + wallCol + 1] = true
            }
        }
        val spawns = buildList {
            for (i in 0 until 12) {
                add(UnitSpawn("u-$i", "p1", "tank", Position(220.0 + (i % 3) * 44.0, 280.0 + (i / 3) * 44.0), 0.0))
            }
            add(UnitSpawn("e-1", "p2", "tank", Position(1180.0, 420.0), 180.0))
        }
        val scene = openScenario(
            "p032-006-chain",
            w,
            h,
            blocked,
            spawns,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2")),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val obs0 = ctx.observePlayer(ctx.world, "p1")
            val ownUnits = obs0.units.filter { it.ownerPlayerId == "p1" }
            val inputs = FormationSlotPlanner.memberInputsFromObservations(ownUnits, scene.unitDefinitions)
            val mapW = scene.map.widthTiles.toDouble() * scene.map.tileWidth
            val mapH = scene.map.heightTiles.toDouble() * scene.map.tileHeight
            val spec = FormationSpec(Position(840.0, 260.0), Position(840.0, 560.0))
            val plan = FormationSlotPlanner.plan(inputs, spec, mapW, mapH) { _, _, _ -> true }
            val ids = plan.assignments.map { it.unitId }

            ctx.submitCohortBatch(
                plan.assignments.mapIndexed { idx, slot ->
                    MoveAction("chain-form-$idx", "p1", slot.unitId, slot.slotPosition, ctx.world, cohortEscort = true, formationTargetHeading = slot.facingAngle)
                },
            )
            val rallyPos = Position(960.0, 410.0)
            ctx.submitCohortBatch(
                ids.map { RallyWaitAction("chain-rally-$it", "p1", it, rallyPos, tier = RallyThresholdTier.STANDARD_85, world = ctx.world, append = true) },
            )
            val atkPos = Position(1220.0, 420.0)
            ctx.submitCohortBatch(
                ids.map { AttackMoveAction("chain-atk-$it", "p1", it, atkPos, ctx.world, append = true) },
            )

            var rallyReleased = false
            for (s in 0L until 1800L) {
                val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                if (obs.cohortMissionEvents.any { it.kind == CohortMissionEventKind.RALLY_RELEASED }) {
                    rallyReleased = true
                }
            }
            assertTrue(rallyReleased, "Chain rally 85% must release after crossing bridge & forming up")
            val endOwn = ctx.observe().units.filter { it.ownerPlayerId == "p1" }
            val reachedAtk = endOwn.count { hypot(it.position.x - atkPos.x, it.position.y - atkPos.y) <= 140.0 }
            assertTrue(reachedAtk >= 10, "Expected >= 10/12 units to advance to attack-move zone, got $reachedAtk")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun multi_station_patrol_with_detachment_and_blocked_member() {
        val w = 48
        val h = 36
        val blocked = BooleanArray(w * h)
        // Seal a small pocket around (2, 2) for permanently blocked unit
        for (r in 0..4) {
            for (c in 0..4) {
                if (r == 4 || c == 4) blocked[r * w + c] = true
            }
        }
        val spawns = listOf(
            UnitSpawn("p-0", "p1", "tank", Position(220.0, 220.0), 0.0),
            UnitSpawn("p-1", "p1", "tank", Position(255.0, 220.0), 0.0),
            UnitSpawn("p-2", "p1", "tank", Position(220.0, 255.0), 0.0),
            UnitSpawn("p-3", "p1", "tank", Position(255.0, 255.0), 0.0),
            UnitSpawn("p-detach", "p1", "tank", Position(290.0, 220.0), 0.0),
            UnitSpawn("p-blocked", "p1", "tank", Position(48.0, 48.0), 0.0),
        )
        val scene = openScenario("p032-006-patrol-detach", w, h, blocked, spawns)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val allIds = spawns.map { it.unitId }
            val legs = listOf(Position(520.0, 240.0), Position(520.0, 520.0), Position(240.0, 520.0))
            for ((li, pt) in legs.withIndex()) {
                ctx.submitCohortBatch(
                    allIds.map { id ->
                        PatrolAction("pat-$li-$id", "p1", id, pt, append = li > 0, world = ctx.world, cohortEscort = true)
                    },
                )
            }
            for (s in 0L until 120L) ctx.advance(Step(s, 1.0, "sim-tick"))
            // Detach 1 unit via replacement order
            ctx.submitCohortBatch(listOf(MoveAction("detach-order", "p1", "p-detach", Position(180.0, 180.0), ctx.world, append = false)))
            for (s in 120L until 1400L) ctx.advance(Step(s, 1.0, "sim-tick"))

            val pObs = ctx.observePlayer(ctx.world, "p1")
            val patrolMission = pObs.cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
            assertTrue(patrolMission != null && patrolMission.lapIndex >= 1, "Patrol cohort must complete >= 1 lap despite detachment & blocked member (mission=$patrolMission)")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun hundred_tank_two_point_patrol_and_500_unit_scale_bench() {
        fun runScale(count: Int, steps: Long, w: Int, h: Int): Pair<Double, Double> {
            val cols = 20
            val spawns = (0 until count).map { i ->
                UnitSpawn("u-$i", "p1", "tank", Position(120.0 + (i % cols) * 38.0, 120.0 + (i / cols) * 38.0), 0.0)
            }
            val scene = openScenario("scale-$count", w, h, units = spawns)
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene, KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = 4))).context
            try {
                val ids = spawns.map { it.unitId }
                val leg1 = Position((w * 24.0) - 240.0, (h * 24.0) * 0.5)
                val leg2 = Position(260.0, (h * 24.0) * 0.5)
                ctx.submitCohortBatch(ids.map { PatrolAction("p1-$it", "p1", it, leg1, append = false, world = ctx.world, cohortEscort = true) })
                ctx.submitCohortBatch(ids.map { PatrolAction("p2-$it", "p1", it, leg2, append = true, world = ctx.world, cohortEscort = true) })
                val stepMs = DoubleArray(steps.toInt())
                for (s in 0L until steps) {
                    val t0 = System.nanoTime()
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                    stepMs[s.toInt()] = (System.nanoTime() - t0) / 1_000_000.0
                }
                val mission = ctx.observePlayer(ctx.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                assertTrue(mission != null, "Expected active patrol mission for $count units")
                val meanMs = stepMs.drop(20).average()
                val maxMs = stepMs.drop(20).maxOrNull() ?: 0.0
                return meanMs to maxMs
            } finally {
                ctx.close()
            }
        }

        val (mean100, _) = runScale(100, 320L, 80, 50)
        val (mean500, _) = runScale(500, 120L, 110, 70)
        assertTrue(mean100 < 50.0, "100-tank patrol step mean too high: ${mean100}ms")
        assertTrue(mean500 < 250.0, "500-unit patrol step mean too high: ${mean500}ms")
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import java.security.MessageDigest
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP032002CohortPatrolCoordinationTest {
    private fun openMapScenario(
        widthTiles: Int = 40,
        heightTiles: Int = 30,
        blocked: BooleanArray = BooleanArray(widthTiles * heightTiles),
        units: List<UnitSpawn>,
    ): Scenario {
        val base = TestContentFactory.openScenario()
        val map = MapDefinition(
            widthTiles,
            heightTiles,
            base.map.tileWidth,
            base.map.tileHeight,
            base.map.tileSets,
            IntArray(widthTiles * heightTiles) { base.map.groundGids[0] },
            BlockingGrid(widthTiles, heightTiles, blocked),
        )
        return base.copy(
            scenarioId = "cohort-patrol-coord",
            map = map,
            units = units,
        )
    }

    @Test
    fun seventy_percent_body_triggers_collective_rotation_and_trailing_redirects_without_falsifying_arrivals() {
        val s = openMapScenario(
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(380.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(390.0, 220.0), 0.0),
                UnitSpawn("u3", "p1", "tank", Position(400.0, 240.0), 0.0),
                // Trailing member far behind
                UnitSpawn("u4", "p1", "tank", Position(60.0, 200.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val w0 = Position(420.0, 220.0)
            val w1 = Position(120.0, 420.0)
            val ids = listOf("u1", "u2", "u3", "u4")
            assertTrue(
                ctx.submitCohortBatch(ids.map { PatrolAction("p0-$it", "p1", it, w0, false, ctx.world) })
                    .all { it is ActionResult.Accepted },
            )
            assertTrue(
                ctx.submitCohortBatch(ids.map { PatrolAction("p1-$it", "p1", it, w1, true, ctx.world) })
                    .all { it is ActionResult.Accepted },
            )

            var rotatedStep = -1L
            for (step in 0L..120L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                val obs = ctx.observePlayer(ctx.world, "p1")
                val mission = obs.cohortMissions.single()
                if (mission.currentLegIndex == 1) {
                    rotatedStep = step
                    break
                }
            }
            assertTrue(rotatedStep >= 0L, "3/4 = 75% >= 70% must trigger collective leg rotation")

            // Trailing unit u4 must now have w1 as its head target and 0 real arrivals recorded at w0
            val u4Obs = ctx.observe().units.single { it.unitId == "u4" }
            assertEquals(w1, u4Obs.tasks.first().target)
            val missionRec = checkNotNull(ctx.currentStepState.cohortMissions.missions.values.singleOrNull())
            assertEquals(0, missionRec.individualArrivalCountByUnit["u4"] ?: 0)
            assertTrue(hypot(u4Obs.position.x - w0.x, u4Obs.position.y - w0.y) > 150.0)

            // Reorder u4 -> later collective rotation must not pull u4 back
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("stop-u4", "p1", "u4", ctx.world)))
            for (step in (rotatedStep + 1L)..(rotatedStep + 300L)) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            val u4After = ctx.observe().units.single { it.unitId == "u4" }
            assertTrue(u4After.tasks.isEmpty(), "Reordered unit must stay detached across subsequent collective rotations")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun anti_wall_false_arrival_split_centroid_single_scout_and_adjacent_anti_hop() {
        val w = 30
        val h = 20
        val blocked = BooleanArray(w * h)
        // Vertical wall at col = 15 (x = 300..320) across the entire map
        for (row in 0 until h) {
            blocked[row * w + 15] = true
        }
        val s = openMapScenario(
            widthTiles = w,
            heightTiles = h,
            blocked = blocked,
            units = listOf(
                // Left of wall, within 40px of w0 (which is on right of wall at x=330)
                UnitSpawn("u1", "p1", "tank", Position(280.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(280.0, 220.0), 0.0),
                // Right of wall, also close to w0 -> split across wall, centroid near w0
                UnitSpawn("u3", "p1", "tank", Position(380.0, 200.0), 0.0),
                UnitSpawn("u4", "p1", "tank", Position(450.0, 220.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val w0 = Position(330.0, 210.0)
            val w1 = Position(480.0, 210.0)
            val ids = listOf("u1", "u2", "u3", "u4")
            ctx.submitCohortBatch(ids.map { PatrolAction("p0-$it", "p1", it, w0, false, ctx.world) })
            ctx.submitCohortBatch(ids.map { PatrolAction("p1-$it", "p1", it, w1, true, ctx.world) })

            // Step 0: u1, u2 are within 50px Euclidean of w0 across the wall, u3 is 50px on the right (1/4=25% < 70%)
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val obs0 = ctx.observePlayer(ctx.world, "p1")
            assertEquals(0, obs0.cohortMissions.single().currentLegIndex, "Across-wall units and single scout must not trigger rotation")

            // After a few steps, u1 & u2 are globally disconnected -> excluded from denominator -> u3 & u4 (2/2) reach w0 -> rotates!
            var rotated = false
            for (step in 1L..200L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                if (ctx.observePlayer(ctx.world, "p1").cohortMissions.single().currentLegIndex == 1) {
                    rotated = true
                    break
                }
            }
            assertTrue(rotated, "Excluding permanently unreachable walled-off units must allow remaining reachable squad to rotate")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun adjacent_close_waypoints_advance_at_most_one_leg_per_step() {
        val s = openMapScenario(
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(200.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(210.0, 210.0), 0.0),
                UnitSpawn("u3", "p1", "tank", Position(220.0, 200.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val w0 = Position(210.0, 205.0)
            val w1 = Position(215.0, 205.0)
            val w2 = Position(220.0, 205.0)
            val ids = listOf("u1", "u2", "u3")
            ctx.submitCohortBatch(ids.map { PatrolAction("a0-$it", "p1", it, w0, false, ctx.world) })
            ctx.submitCohortBatch(ids.map { PatrolAction("a1-$it", "p1", it, w1, true, ctx.world) })
            ctx.submitCohortBatch(ids.map { PatrolAction("a2-$it", "p1", it, w2, true, ctx.world) })

            ctx.advance(Step(0L, 1.0, "sim-tick"))
            assertEquals(1, ctx.observePlayer(ctx.world, "p1").cohortMissions.single().currentLegIndex)
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertEquals(2, ctx.observePlayer(ctx.world, "p1").cohortMissions.single().currentLegIndex)
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            val obs2 = ctx.observePlayer(ctx.world, "p1").cohortMissions.single()
            assertEquals(0, obs2.currentLegIndex)
            assertEquals(1, obs2.lapIndex)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun hundred_tank_two_point_patrol_is_bit_exact_across_1t_4t_8t() {
        val units = (0 until 100).map { i ->
            val col = i % 10
            val row = i / 10
            UnitSpawn("t-$i", "p1", "tank", Position(80.0 + col * 24.0, 120.0 + row * 24.0), 0.0)
        }
        val s = openMapScenario(widthTiles = 50, heightTiles = 30, units = units)
        val hashes = LinkedHashMap<Int, Array<String>>()

        for (threads in listOf(1, 4, 8)) {
            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(s, KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads)),
            ).context
            try {
                val ids = units.map { it.unitId }
                val w0 = Position(560.0, 240.0)
                val w1 = Position(200.0, 240.0)
                ctx.submitCohortBatch(ids.map { PatrolAction("p0-$it", "p1", it, w0, false, ctx.world) })
                ctx.submitCohortBatch(ids.map { PatrolAction("p1-$it", "p1", it, w1, true, ctx.world) })
                hashes[threads] = Array(120) { stepIdx ->
                    ctx.advance(Step(stepIdx.toLong(), 1.0, "sim-tick"))
                    val obs = ctx.observe()
                    val md = MessageDigest.getInstance("SHA-256")
                    md.update("s=${obs.stepIndex};".toByteArray())
                    for (u in obs.units.sortedBy { it.unitId }) {
                        val tSig = u.tasks.joinToString(",") { "${it.kind}:${it.target?.x?.toRawBits()}:${it.target?.y?.toRawBits()}:${it.cohortMissionId}" }
                        md.update("${u.unitId}:${u.position.x.toRawBits()}:${u.position.y.toRawBits()}:${u.heading.toRawBits()}:$tSig;".toByteArray())
                    }
                    val p1Missions = ctx.observePlayer(ctx.world, "p1").cohortMissions
                    assertEquals(1, p1Missions.size)
                    val m = p1Missions.single()
                    md.update("leg=${m.currentLegIndex}:lap=${m.lapIndex}:arr=${m.arrivedCount}".toByteArray())
                    md.digest().joinToString("") { "%02x".format(it) }
                }
            } finally {
                ctx.close()
            }
        }
        val h1 = hashes.getValue(1)
        val h4 = hashes.getValue(4)
        val h8 = hashes.getValue(8)
        for (step in h1.indices) {
            assertEquals(h1[step], h4[step], "1T vs 4T per-step hash mismatch at step=$step")
            assertEquals(h1[step], h8[step], "1T vs 8T per-step hash mismatch at step=$step")
        }
    }

    @Test
    fun combat_engagement_majority_holds_rotation_while_minority_does_not_block() {
        val base = BuildingTestContent.scenario()
        val tankId = base.unitDefinitions.values.first { it.combat != null }.id
        val s = base.copy(
            scenarioId = "cohort-patrol-combat",
            map = MapDefinition(
                40,
                30,
                base.map.tileWidth,
                base.map.tileHeight,
                base.map.tileSets,
                IntArray(40 * 30) { base.map.groundGids[0] },
                BlockingGrid(40, 30, BooleanArray(40 * 30)),
            ),
            units = listOf(
                UnitSpawn("u1", "p1", tankId, Position(380.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", tankId, Position(380.0, 230.0), 0.0),
                UnitSpawn("u3", "p1", tankId, Position(380.0, 260.0), 0.0),
                UnitSpawn("u4", "p1", tankId, Position(100.0, 230.0), 0.0),
                // Enemy in range of u1, u2, u3 (>50%)
                UnitSpawn("e1", "p2", tankId, Position(460.0, 230.0), 180.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("u1" to 1L, "u2" to 2L, "u3" to 3L, "u4" to 4L, "e1" to 5L), 6L),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val w0 = Position(390.0, 230.0)
            val w1 = Position(120.0, 230.0)
            val ids = listOf("u1", "u2", "u3", "u4")
            ctx.submitCohortBatch(ids.map { PatrolAction("p0-$it", "p1", it, w0, false, ctx.world) })
            ctx.submitCohortBatch(ids.map { PatrolAction("p1-$it", "p1", it, w1, true, ctx.world) })

            var heldWhileEngaged = false
            var rotatedAfterClear = false
            for (step in 0L..400L) {
                val frame = ctx.advance(Step(step, 1.0, "sim-tick"))
                val enemyAlive = frame.units.any { it.unitId == "e1" && it.alive }
                val leg = ctx.observePlayer(ctx.world, "p1").cohortMissions.singleOrNull()?.currentLegIndex ?: -1
                if (enemyAlive && leg == 0) {
                    heldWhileEngaged = true
                }
                if (!enemyAlive && leg == 1) {
                    rotatedAfterClear = true
                    break
                }
            }
            assertTrue(heldWhileEngaged, "Majority engaged must hold leg rotation while enemy is alive")
            assertTrue(rotatedAfterClear, "Squad must rotate to next patrol leg once engagement clears")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun patrol_cohort_reduced_to_single_survivor_continues_rotating_and_minority_combat_does_not_block() {
        val base = BuildingTestContent.scenario()
        val tankId = base.unitDefinitions.values.first { it.combat != null }.id
        val s = base.copy(
            scenarioId = "cohort-patrol-survivor-minority",
            map = MapDefinition(
                40,
                30,
                base.map.tileWidth,
                base.map.tileHeight,
                base.map.tileSets,
                IntArray(40 * 30) { base.map.groundGids[0] },
                BlockingGrid(40, 30, BooleanArray(40 * 30)),
            ),
            units = listOf(
                UnitSpawn("u1", "p1", tankId, Position(380.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", tankId, Position(380.0, 230.0), 0.0),
                UnitSpawn("u3", "p1", tankId, Position(380.0, 260.0), 0.0),
                UnitSpawn("u4", "p1", tankId, Position(60.0, 230.0), 0.0),
                // Enemy only in range of u4 (1/4 = 25% < 50% minority engaged)
                UnitSpawn("e1", "p2", tankId, Position(140.0, 230.0), 180.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("u1" to 1L, "u2" to 2L, "u3" to 3L, "u4" to 4L, "e1" to 5L), 6L),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val w0 = Position(390.0, 230.0)
            val w1 = Position(260.0, 230.0)
            val ids = listOf("u1", "u2", "u3", "u4")
            ctx.submitCohortBatch(ids.map { PatrolAction("p0-$it", "p1", it, w0, false, ctx.world) })
            ctx.submitCohortBatch(ids.map { PatrolAction("p1-$it", "p1", it, w1, true, ctx.world) })

            // Step 0: u1, u2, u3 (3/4 = 75%) are at w0 while only u4 (1/4 = 25% < 50%) is in combat range of e1 -> must rotate immediately!
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            assertEquals(
                1,
                ctx.observePlayer(ctx.world, "p1").cohortMissions.single().currentLegIndex,
                "Minority (<50%) engaged must not block collective rotation",
            )

            // Now detach u2, u3, u4 so only u1 remains in the patrol cohort
            ctx.submit(StopAction("stop-u2", "p1", "u2", ctx.world))
            ctx.submit(StopAction("stop-u3", "p1", "u3", ctx.world))
            ctx.submit(StopAction("stop-u4", "p1", "u4", ctx.world))

            var survivorRotated = false
            for (step in 1L..250L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                val m = ctx.observePlayer(ctx.world, "p1").cohortMissions.singleOrNull()
                if (m != null && m.lapIndex >= 1) {
                    survivorRotated = true
                    break
                }
            }
            assertTrue(survivorRotated, "Single remaining patrol cohort member must continue rotating laps cleanly")
        } finally {
            ctx.close()
        }
    }
}

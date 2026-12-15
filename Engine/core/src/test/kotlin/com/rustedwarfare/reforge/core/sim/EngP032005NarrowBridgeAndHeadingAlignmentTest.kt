package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngP032005NarrowBridgeAndHeadingAlignmentTest {

    private fun narrowBridgeScenario(
        id: String = "eng-p032-005-bridge",
        w: Int = 56,
        h: Int = 36,
        bridgeRowStart: Int = 16,
        bridgeWidthTiles: Int = 3,
        units: List<UnitSpawn>,
    ): Scenario {
        val base = TestContentFactory.openScenario()
        val wallCol = 24
        val blocked = BooleanArray(w * h)
        for (r in 0 until h) {
            if (r !in bridgeRowStart until (bridgeRowStart + bridgeWidthTiles)) {
                blocked[r * w + wallCol] = true
                blocked[r * w + (wallCol + 1)] = true
            }
        }
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = base.map.tileWidth,
            tileHeight = base.map.tileHeight,
            tileSets = base.map.tileSets,
            groundGids = IntArray(w * h) { base.map.groundGids[0] },
            blocking = BlockingGrid(w, h, blocked),
        )
        val artDef = TestContentFactory.unitWith(base.unitDefinitions.getValue("tank"), radius = 12.0)
        return base.copy(
            scenarioId = id,
            map = map,
            unitDefinitions = base.unitDefinitions + ("artillery" to artDef),
            units = units,
        )
    }

    private fun stateHash(ctx: SimulationContext): String {
        val md = MessageDigest.getInstance("SHA-256")
        val obs = ctx.observe()
        md.update("step=${obs.stepIndex};".toByteArray())
        for (u in obs.units.sortedBy { it.unitId }) {
            val s = "${u.unitId}:${"%.3f".format(u.position.x)},${"%.3f".format(u.position.y)},${"%.2f".format(u.heading)};"
            md.update(s.toByteArray())
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun mixed_24_unit_narrow_bridge_formation_folding_apron_clear_and_reexpand() {
        val base = TestContentFactory.openScenario()
        val tileW = base.map.tileWidth.toDouble()
        val tileH = base.map.tileHeight.toDouble()
        val spawns = buildList {
            for (i in 0 until 12) {
                add(UnitSpawn("ht-$i", "p1", "tank", Position(260.0 + (i % 3) * 44.0, 260.0 + (i / 3) * 44.0), 0.0))
                add(UnitSpawn("art-$i", "p1", "artillery", Position(130.0 + (i % 3) * 44.0, 260.0 + (i / 3) * 44.0), 0.0))
            }
        }
        val scene = narrowBridgeScenario(units = spawns)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val obs0 = ctx.observe()
            val inputs = FormationSlotPlanner.memberInputsFromObservations(obs0.units, scene.unitDefinitions)
            val spec = FormationSpec(
                lineStart = Position(860.0, 240.0),
                lineEnd = Position(860.0, 620.0),
                shape = FormationShape.RECTANGLE,
                spacing = FormationSpacingTier.STANDARD,
                assignment = FormationAssignmentStrategy.ROLE_LAYERED,
            )
            val mapW = scene.map.widthTiles.toDouble() * tileW
            val mapH = scene.map.heightTiles.toDouble() * tileH
            val plan = FormationSlotPlanner.plan(inputs, spec, mapW, mapH) { _, _, _ -> true }
            val actions = plan.assignments.mapIndexed { idx, slot ->
                MoveAction(
                    actionId = "f-bridge-$idx",
                    actorPlayerId = "p1",
                    unitId = slot.unitId,
                    target = slot.slotPosition,
                    world = ctx.world,
                    cohortEscort = true,
                    cohortBatchId = "bridge-batch-1",
                    formationTargetHeading = slot.facingAngle,
                )
            }
            ctx.submitCohortBatch(actions)

            for (s in 0L until 2800L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                if (s >= 600L && s % 25L == 0L) {
                    val cur = ctx.observe().units.associateBy { it.unitId }
                    val done = plan.assignments.count { slot ->
                        val u = cur[slot.unitId] ?: return@count false
                        hypot(u.position.x - slot.slotPosition.x, u.position.y - slot.slotPosition.y) <= 45.0
                    }
                    if (done == 24) break
                }
            }

            val obsEnd = ctx.observe()
            val bridgeWallX = 24.0 * tileW
            val eastOfBridge = obsEnd.units.count { it.position.x >= bridgeWallX + tileW * 3.0 }
            val notCrossed = obsEnd.units.filter { it.position.x < bridgeWallX + tileW * 3.0 }
                .joinToString { "${it.unitId}@(${it.position.x.toInt()},${it.position.y.toInt()})[tasks=${it.tasks.size}]" }
            assertTrue(eastOfBridge >= 23, "Expected >= 23/24 units across bridge, got $eastOfBridge; west=$notCrossed")
            val inBridgeThroat = obsEnd.units.count { it.position.x in (bridgeWallX - 8.0)..(bridgeWallX + tileW * 2.5) }
            assertEquals(0, inBridgeThroat, "Bridge throat & apron must be cleared, found $inBridgeThroat units")
            val byId = obsEnd.units.associateBy { it.unitId }
            val withinSlot = plan.assignments.count { slot ->
                val u = byId[slot.unitId] ?: return@count false
                hypot(u.position.x - slot.slotPosition.x, u.position.y - slot.slotPosition.y) <= 45.0
            }
            assertTrue(withinSlot >= 23, "Expected >= 95% (>= 23/24) in formation slots, got $withinSlot")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun real_turn_rate_heading_alignment_for_in_place_unit() {
        val base = TestContentFactory.openScenario()
        val scene = base.copy(
            scenarioId = "heading-align",
            units = listOf(UnitSpawn("u-inplace", "p1", "tank", Position(300.0, 300.0), 0.0)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val targetHeading = 90.0
            ctx.submitCohortBatch(
                listOf(
                    MoveAction(
                        actionId = "align-1",
                        actorPlayerId = "p1",
                        unitId = "u-inplace",
                        target = Position(305.0, 300.0),
                        world = ctx.world,
                        formationTargetHeading = targetHeading,
                    ),
                ),
            )
            var prevHeading = ctx.observe().units.single { it.unitId == "u-inplace" }.heading
            val maxPerStep = scene.unitDefinitions.getValue("tank").movement.maxTurnSpeed.coerceAtLeast(1.0) * 60.0 + 0.05
            for (s in 0L until 60L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                val h = ctx.observe().units.single { it.unitId == "u-inplace" }.heading
                val stepDelta = abs(ScreenPlane.difference(h, prevHeading))
                assertTrue(stepDelta <= maxPerStep, "Heading snapped faster than maxTurnSpeed: $stepDelta > $maxPerStep")
                prevHeading = h
            }
            val finalErr = abs(ScreenPlane.difference(targetHeading, prevHeading))
            assertTrue(finalErr <= 2.0, "Unit failed to align to targetHeading=$targetHeading (err=$finalErr)")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun flexible_post_arrival_hold_and_new_order_release() {
        val base = TestContentFactory.openScenario()
        val scene = base.copy(
            scenarioId = "hold-return",
            units = listOf(UnitSpawn("t1", "p1", "tank", Position(200.0, 260.0), 0.0)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val slot = Position(220.0, 260.0)
            ctx.submitCohortBatch(
                listOf(
                    MoveAction(
                        actionId = "hold-move",
                        actorPlayerId = "p1",
                        unitId = "t1",
                        target = slot,
                        world = ctx.world,
                        formationTargetHeading = 90.0,
                    ),
                ),
            )
            for (s in 0L until 80L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }

            val newTarget = Position(520.0, 260.0)
            ctx.submitCohortBatch(
                listOf(
                    MoveAction(
                        actionId = "release-move",
                        actorPlayerId = "p1",
                        unitId = "t1",
                        target = newTarget,
                        world = ctx.world,
                    ),
                ),
            )
            for (s in 80L until 480L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            val t1End = ctx.observe().units.single { it.unitId == "t1" }
            assertTrue(hypot(t1End.position.x - newTarget.x, t1End.position.y - newTarget.y) <= 45.0, "New order must release formation hold")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun narrow_bridge_1t_4t_8t_determinism_sha256() {
        val spawns = (0 until 8).map { i ->
            UnitSpawn("u-$i", "p1", if (i % 2 == 0) "tank" else "artillery", Position(200.0 + (i % 2) * 45.0, 220.0 + (i / 2) * 42.0), 0.0)
        }
        val hashes = listOf(1, 4, 8).map { threads ->
            val scene = narrowBridgeScenario(id = "bridge-det-$threads", w = 40, h = 28, bridgeRowStart = 13, bridgeWidthTiles = 2, units = spawns)
            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(scene, KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads)),
            ).context
            try {
                val obs0 = ctx.observe()
                val inputs = FormationSlotPlanner.memberInputsFromObservations(obs0.units, scene.unitDefinitions)
                val spec = FormationSpec(Position(720.0, 200.0), Position(720.0, 440.0))
                val mapW = scene.map.widthTiles.toDouble() * scene.map.tileWidth
                val mapH = scene.map.heightTiles.toDouble() * scene.map.tileHeight
                val plan = FormationSlotPlanner.plan(inputs, spec, mapW, mapH) { _, _, _ -> true }
                ctx.submitCohortBatch(
                    plan.assignments.mapIndexed { idx, slot ->
                        MoveAction("det-$idx", "p1", slot.unitId, slot.slotPosition, ctx.world, cohortEscort = true, formationTargetHeading = slot.facingAngle)
                    },
                )
                for (s in 0L until 450L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                }
                stateHash(ctx)
            } finally {
                ctx.close()
            }
        }
        assertEquals(hashes[0], hashes[1], "1T vs 4T mismatch")
        assertEquals(hashes[0], hashes[2], "1T vs 8T mismatch")
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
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
        id: String = "cohort-narrow-bridge",
        w: Int = 56,
        h: Int = 36,
        bridgeRowStart: Int = 16,
        bridgeWidthTiles: Int = 3,
        units: List<UnitSpawn>,
        players: List<Player> = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
    ): Scenario {
        val base = BuildingTestContent.scenario()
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
        val tankSrc = base.unitDefinitions["tank"] ?: base.unitDefinitions.values.first { it.combat != null && it.building == null }
        val artSrc = base.unitDefinitions["artillery"] ?: tankSrc
        val capsuleArtillery = cloneUnitDef(
            source = artSrc,
            id = "capsule_artillery",
            movementCollision = MovementCollisionShape.Capsule(length = 38.0, width = 18.0),
        )
        return base.copy(
            scenarioId = id,
            map = map,
            players = players,
            unitDefinitions = base.unitDefinitions + ("tank" to tankSrc) + ("capsule_artillery" to capsuleArtillery),
            units = units,
            combatContract = CombatContract(
                worldSeed = 32005,
                initialFrameCounter = -1,
                unitObjectIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (units.size + 10L),
            ),
        )
    }

    private fun cloneUnitDef(
        source: com.rustedwarfare.reforge.core.content.UnitDefinition,
        id: String = source.id,
        movementCollision: MovementCollisionShape = source.movementCollision,
        durability: com.rustedwarfare.reforge.core.content.DurabilityProfile? = source.durability,
        combat: com.rustedwarfare.reforge.core.content.CombatProfile? = source.combat,
    ): com.rustedwarfare.reforge.core.content.UnitDefinition =
        com.rustedwarfare.reforge.core.content.UnitDefinition(
            id = id,
            className = source.className,
            radius = source.radius,
            displayRadius = source.displayRadius,
            totalFrames = source.totalFrames,
            imagePath = source.imagePath,
            imageScale = source.imageScale,
            movement = source.movement,
            retainedUnconsumed = source.retainedUnconsumed,
            fogOfWarSightRange = source.fogOfWarSightRange,
            combat = combat,
            durability = durability,
            movementCollision = movementCollision,
            explicitMovementCollision = true,
        )

    private fun perStepFullPrecisionHash(ctx: SimulationContext): String {
        val md = MessageDigest.getInstance("SHA-256")
        val obs = ctx.observe()
        val p1Obs = ctx.observePlayer(ctx.world, "p1")
        md.update("step=${obs.stepIndex};".toByteArray())
        for (u in obs.units.sortedBy { it.unitId }) {
            val tasksSig = u.tasks.joinToString("|") { t ->
                "${t.kind.name}:${t.target?.x?.toRawBits()}:${t.target?.y?.toRawBits()}:${t.cohortMissionId}:${t.formationTargetHeading?.toRawBits()}:${t.rallyTier.name}"
            }
            val s = "${u.unitId}:${u.alive}:${u.position.x.toRawBits()},${u.position.y.toRawBits()},${u.heading.toRawBits()},$tasksSig;"
            md.update(s.toByteArray())
        }
        for (m in p1Obs.cohortMissions.sortedBy { it.missionId }) {
            md.update("m=${m.missionId}:${m.kind}:${m.activeMemberCount}:${m.arrivedCount}:${m.currentLegIndex}:${m.lapIndex}:${m.rallyReleaseReason};".toByteArray())
        }
        for (e in p1Obs.cohortMissionEvents) {
            md.update("e=${e.kind}:${e.missionId}:${e.releaseReason}:${e.arrivedCount}:${e.effectiveCount};".toByteArray())
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun mixed_24_unit_capsule_narrow_bridge_folding_apron_clear_continuous_safety_and_reexpand() {
        val base = BuildingTestContent.scenario()
        val tileW = base.map.tileWidth.toDouble()
        val tileH = base.map.tileHeight.toDouble()
        val spawns = buildList {
            for (i in 0 until 12) {
                add(UnitSpawn("ht-$i", "p1", "tank", Position(260.0 + (i % 3) * 44.0, 260.0 + (i / 3) * 44.0), 0.0))
                add(UnitSpawn("art-$i", "p1", "capsule_artillery", Position(110.0 + (i % 3) * 48.0, 260.0 + (i / 3) * 48.0), 0.0))
            }
        }
        val scene = narrowBridgeScenario(units = spawns)
        assertIs<MovementCollisionShape.Capsule>(scene.unitDefinitions.getValue("capsule_artillery").movementCollision)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val obs0 = ctx.observe()
            val inputs = FormationSlotPlanner.memberInputsFromObservations(obs0.units, scene.unitDefinitions)
            val spec = FormationSpec(
                lineStart = Position(860.0, 220.0),
                lineEnd = Position(860.0, 640.0),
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

            var wallIntrusions = 0
            var severeCoreOverlaps = 0
            for (s in 0L until 3000L) {
                val stepObs = ctx.advance(Step(s, 1.0, "sim-tick"))
                // Continuous trajectory check across every step: no blocked bridge-wall intrusion, no rigid-core collapse.
                val units = stepObs.units
                for (i in 0 until units.size) {
                    val u = units[i]
                    if (!u.alive) continue
                    val col = (u.position.x / tileW).toInt().coerceIn(0, scene.map.widthTiles - 1)
                    val row = (u.position.y / tileH).toInt().coerceIn(0, scene.map.heightTiles - 1)
                    if (scene.map.blocking.isBlocked(col, row)) {
                        wallIntrusions++
                    }
                    val rA = when (val sh = scene.unitDefinitions.getValue(u.typeId).movementCollision) {
                        is MovementCollisionShape.Rectangle -> sh.capRadius
                        is MovementCollisionShape.Circle -> sh.radius
                    }
                    for (j in i + 1 until units.size) {
                        val v = units[j]
                        if (!v.alive) continue
                        val rB = when (val sh = scene.unitDefinitions.getValue(v.typeId).movementCollision) {
                            is MovementCollisionShape.Rectangle -> sh.capRadius
                            is MovementCollisionShape.Circle -> sh.radius
                        }
                        val d = hypot(u.position.x - v.position.x, u.position.y - v.position.y)
                        if (d < (rA + rB) * 0.45) {
                            severeCoreOverlaps++
                        }
                    }
                }
                if (s >= 600L && s % 25L == 0L) {
                    val cur = units.associateBy { it.unitId }
                    val done = plan.assignments.count { slot ->
                        val u = cur[slot.unitId] ?: return@count false
                        hypot(u.position.x - slot.slotPosition.x, u.position.y - slot.slotPosition.y) <= 45.0
                    }
                    if (done == 24) break
                }
            }

            assertEquals(0, wallIntrusions, "Units must never intrude into blocked bridge walls across continuous trajectory")
            assertEquals(0, severeCoreOverlaps, "Units must never collapse into rigid-core overlap across continuous trajectory")
            val obsEnd = ctx.observe()
            val bridgeWallX = 24.0 * tileW
            val eastOfBridge = obsEnd.units.count { it.position.x >= bridgeWallX + tileW * 3.0 }
            val stuckDiag = obsEnd.units.filter { it.position.x < bridgeWallX + tileW * 3.0 }
                .joinToString("; ") { "${it.unitId}(${it.typeId})@(${"%.0f".format(it.position.x)},${"%.0f".format(it.position.y)}) hdg=${"%.0f".format(it.heading)} spd=${"%.2f".format(it.speed)} st=${it.movementState} t=${it.tasks.size}" }
            assertTrue(eastOfBridge >= 23, "Expected >= 23/24 units across bridge, got $eastOfBridge; remaining: $stuckDiag")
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
            val maxPerStep = scene.unitDefinitions.getValue("tank").movement.maxTurnSpeed + 1e-6
            for (s in 0L until 120L) {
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
    fun capsule_artillery_combat_displacement_returns_to_formation_slot_and_new_order_releases_hold() {
        val base = BuildingTestContent.scenario()
        val artSrc = base.unitDefinitions["artillery"] ?: base.unitDefinitions.values.first { it.combat != null && it.building == null }
        val tankSrc = base.unitDefinitions["tank"] ?: artSrc
        val capsuleArt = cloneUnitDef(
            source = artSrc,
            id = "capsule_artillery",
            movementCollision = MovementCollisionShape.Capsule(length = 38.0, width = 18.0),
        )
        // Fragile enemy target placed outside initial slot so artillery engages and eliminates it, then returns.
        val weakEnemy = cloneUnitDef(
            source = tankSrc,
            id = "fragile_enemy",
            durability = com.rustedwarfare.reforge.core.content.DurabilityProfile(maxHp = 40.0, deadImagePath = null),
            combat = null,
        )
        val w = 44
        val h = 32
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = base.map.tileWidth,
            tileHeight = base.map.tileHeight,
            tileSets = base.map.tileSets,
            groundGids = IntArray(w * h) { base.map.groundGids[0] },
            blocking = BlockingGrid(w, h, BooleanArray(w * h)),
        )
        val scene = base.copy(
            scenarioId = "capsule-combat-hold-return",
            map = map,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.LOCAL, "t2")),
            unitDefinitions = base.unitDefinitions + ("capsule_artillery" to capsuleArt) + ("fragile_enemy" to weakEnemy),
            units = listOf(
                UnitSpawn("art-1", "p1", "capsule_artillery", Position(200.0, 260.0), 0.0),
                UnitSpawn("foe-1", "p2", "fragile_enemy", Position(420.0, 320.0), 180.0),
            ),
            combatContract = CombatContract(320052, -1, mapOf("art-1" to 1L, "foe-1" to 2L), 600L),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val slot = Position(240.0, 260.0)
            val targetHeading = 90.0
            ctx.submitCohortBatch(
                listOf(
                    MoveAction(
                        actionId = "hold-move",
                        actorPlayerId = "p1",
                        unitId = "art-1",
                        target = slot,
                        world = ctx.world,
                        formationTargetHeading = targetHeading,
                    ),
                ),
            )
            // Reach slot & establish formation hold.
            for (s in 0L until 160L) ctx.advance(Step(s, 1.0, "sim-tick"))
            val settled = ctx.observe().units.single { it.unitId == "art-1" }
            assertTrue(hypot(settled.position.x - slot.x, settled.position.y - slot.y) <= 24.0)

            // Displace artillery by manually nudging enemy closer into engagement / attack displacement via AttackMove?
            // Move enemy into range so artillery engages and turns/shifts, then verify post-kill automatic return to slot & heading!
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("foe-close", "p2", "foe-1", Position(295.0, 295.0), ctx.world)))
            var foeDiedStep = -1L
            for (s in 160L until 520L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                val foeAlive = ctx.observe().units.any { it.unitId == "foe-1" && it.alive }
                if (!foeAlive && foeDiedStep < 0L) {
                    foeDiedStep = s
                }
            }
            assertTrue(foeDiedStep >= 0L, "Capsule artillery must engage and destroy approaching enemy")

            // After combat ends, artillery must remain/return to its formation slot and re-align toward 90° East.
            val afterCombat = ctx.observe().units.single { it.unitId == "art-1" }
            assertTrue(hypot(afterCombat.position.x - slot.x, afterCombat.position.y - slot.y) <= 30.0)
            assertTrue(abs(ScreenPlane.difference(targetHeading, afterCombat.heading)) <= 5.0)

            // Issuing a brand-new order must immediately release the formation hold without pulling back.
            val newTarget = Position(540.0, 260.0)
            ctx.submitCohortBatch(
                listOf(MoveAction("release-move", "p1", "art-1", newTarget, ctx.world)),
            )
            for (s in 520L until 920L) ctx.advance(Step(s, 1.0, "sim-tick"))
            val artEnd = ctx.observe().units.single { it.unitId == "art-1" }
            assertTrue(hypot(artEnd.position.x - newTarget.x, artEnd.position.y - newTarget.y) <= 45.0, "New order must release formation hold")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun narrow_bridge_1t_4t_8t_per_step_full_precision_determinism_sha256() {
        val spawns = (0 until 8).map { i ->
            UnitSpawn(
                "u-$i",
                "p1",
                if (i % 2 == 0) "tank" else "capsule_artillery",
                Position(200.0 + (i % 2) * 48.0, 220.0 + (i / 2) * 48.0),
                0.0,
            )
        }
        val perStepHashesByThreads = listOf(1, 4, 8).associateWith { threads ->
            val scene = narrowBridgeScenario(id = "bridge-det-$threads", w = 40, h = 28, bridgeRowStart = 13, bridgeWidthTiles = 2, units = spawns)
            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(scene, KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads)),
            ).context
            try {
                val obs0 = ctx.observe()
                val inputs = FormationSlotPlanner.memberInputsFromObservations(obs0.units, scene.unitDefinitions)
                val spec = FormationSpec(Position(700.0, 180.0), Position(700.0, 420.0))
                val mapW = scene.map.widthTiles.toDouble() * scene.map.tileWidth
                val mapH = scene.map.heightTiles.toDouble() * scene.map.tileHeight
                val plan = FormationSlotPlanner.plan(inputs, spec, mapW, mapH) { _, _, _ -> true }
                ctx.submitCohortBatch(
                    plan.assignments.mapIndexed { idx, slot ->
                        MoveAction("det-$idx", "p1", slot.unitId, slot.slotPosition, ctx.world, cohortEscort = true, formationTargetHeading = slot.facingAngle)
                    },
                )
                Array(450) { stepIdx ->
                    ctx.advance(Step(stepIdx.toLong(), 1.0, "sim-tick"))
                    perStepFullPrecisionHash(ctx)
                }
            } finally {
                ctx.close()
            }
        }
        val h1 = perStepHashesByThreads.getValue(1)
        val h4 = perStepHashesByThreads.getValue(4)
        val h8 = perStepHashesByThreads.getValue(8)
        for (step in h1.indices) {
            assertEquals(h1[step], h4[step], "1T vs 4T full-precision hash diverged first at step=$step")
            assertEquals(h1[step], h8[step], "1T vs 8T full-precision hash diverged first at step=$step")
        }
    }
}

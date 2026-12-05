package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.*
import java.nio.file.Path
import kotlin.test.*

class AmphibiousJetMovementAndFlightTest {
    // Merged from AmphibiousJetActionTest
    @Test fun fly_and_dive_change_only_intent_while_altitude_moves_later_and_stop_keeps_the_intent() =
        WaterTestScene.withMap { map ->
            val base = AmphibiousJetScene.scenario()
            val context = AmphibiousJetScene.open(base.copy(map = map, units = listOf(
                UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 90.0)),
                combatContract = CombatContract(12345, -1, mapOf("jet" to 8L), 9L)))
            try {
                val world = context.world
                assertEquals("not-owner", assertIs<ActionResult.Rejected>(context.submit(
                    AmphibiousFlightAction("intrude", "p2", "jet", false, world))).error.code)
                assertIs<ActionResult.Accepted>(context.submit(MoveAction("move", "p1", "jet", Position(650.0, 200.0), world)))
                val before = context.observe().units.single()
                val dive = context.submit(AmphibiousFlightAction("dive", "p1", "jet", false, world))
                assertIs<ActionResult.Accepted>(dive, dive.toString())
                val after = context.observe().units.single()
                assertEquals(before.height, after.height)
                assertEquals(before.tasks, after.tasks)
                assertEquals(before.pathPoints, after.pathPoints)
                assertEquals(before.moveTarget, after.moveTarget)
                assertEquals("amphibious-state-unchanged", assertIs<ActionResult.Rejected>(context.submit(
                    AmphibiousFlightAction("repeat-dive", "p1", "jet", false, world))).error.code)
                context.advance(Step(0, 1.0, "sim-tick"))
                assertEquals((-.006f).toDouble(), context.observe().units.single().height)
                assertIs<ActionResult.Accepted>(context.submit(StopAction("stop", "p1", "jet", world)))
                for (q in 1L..300L) context.advance(Step(q, 1.0, "sim-tick"))
                assertEquals(-8.0, context.observe().units.single().height)
                assertTrue(context.observe().units.single().tasks.isEmpty())
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("fly", "p1", "jet", true, world)))
                assertEquals(-8.0, context.observe().units.single().height)
                context.advance(Step(301, 1.0, "sim-tick"))
                assertTrue(context.observe().units.single().height > -8.0)
                for (q in 302L..650L) context.advance(Step(q, 1.0, "sim-tick"))
                assertTrue(context.observe().units.single().height in 18.5..21.5)
            } finally { context.close() }
        }

    // Merged from AmphibiousJetHeightTest
    @Test fun native_jet_begins_at_zero_and_accelerates_upward_without_a_helicopter_rotor() {
        val base = AmphibiousJetScene.scenario()
        val context = AmphibiousJetScene.open(base.copy(units = listOf(
            UnitSpawn("jet", "p1", "amphibiousJet", Position(300.0, 250.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("jet" to 8L), 9L)))
        try {
            assertEquals(0.0, context.observe().units.single().height)
            for ((q, expected) in listOf(.006f, .018f, .036f).withIndex()) {
                context.advance(Step(q.toLong(), 1.0, "sim-tick"))
                assertEquals(expected.toDouble(), context.observe().units.single().height, "step $q")
            }
            for (q in 3L..239L) context.advance(Step(q, 1.0, "sim-tick"))
            assertTrue(context.observe().units.single().height in 18.5..21.5)
            assertEquals(Position(300.0, 250.0), context.observe().units.single().position)
        } finally { context.close() }
    }

    // Merged from AmphibiousJetMountTest
    @Test fun actual_muzzle_follows_the_body_turret_basis_when_side_aim_differs() =
        withJetTarget(targetPosition = Position(500.0, 120.0)) { context ->
            for (q in 0L..40L) context.advance(Step(q, 1.0, "sim-tick"))
            val row = context.observe()
            val states = assertNotNull(row.combat).weapons.filter { it.unitId == "jet" }
            val body = assertNotNull(states.single { it.weaponName == "body" }.turretHeading)
            assertEquals(90.0, row.units.single { it.unitId == "jet" }.heading)
            assertTrue(body < 1.0 || body > 359.0)
            for (state in states.filter { it.weaponName != "body" }) {
                val pivot = assertNotNull(state.pivot)
                val muzzle = assertNotNull(state.muzzle)
                assertEquals(5.0 * kotlin.math.sin(Math.toRadians(body)), muzzle.x - pivot.x, 1e-9)
                assertEquals(-5.0 * kotlin.math.cos(Math.toRadians(body)), muzzle.y - pivot.y, 1e-9)
            }
        }

    @Test fun side_mounts_fold_from_twelve_to_seven_and_from_seven_to_two_forward() =
        WaterTestScene.withMap { map ->
            val context = AmphibiousJetScene.open(AmphibiousJetScene.scenario().copy(map = map,
                units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 90.0)),
                combatContract = CombatContract(12345, -1, mapOf("jet" to 8L), 9L)))
            try {
                fun pivot(row: Observation, name: String) = assertNotNull(row.combat).weapons.single { it.weaponName == name }.pivot
                assertEquals(Position(507.0, 188.0), pivot(context.observe(), "left"))
                assertEquals(Position(507.0, 212.0), pivot(context.observe(), "right"))
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("dive", "p1", "jet", false, context.world)))
                for (q in 0L..300L) context.advance(Step(q, 1.0, "sim-tick"))
                assertEquals(Position(502.0, 193.0), pivot(context.observe(), "left"))
                assertEquals(Position(502.0, 207.0), pivot(context.observe(), "right"))
                assertEquals(Position(500.0, 200.0), pivot(context.observe(), "body"))
            } finally { context.close() }
        }

    // Merged from AmphibiousJetMovementTest
    @Test fun the_body_and_weapons_follow_movement_steering_without_a_target() {
        val scene = AmphibiousJetScene.scenario().copy(
            units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(320.0, 300.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("jet" to 8L), 9L))
        val context = AmphibiousJetScene.open(scene)
        try {
            assertIs<ActionResult.Accepted>(context.submit(
                MoveAction("turn", "p1", "jet", Position(320.0, 80.0), context.world)))
            repeat(8) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            val frame = context.observePlayer(context.world, "p1")
            val jet = frame.units.single()
            assertNotEquals(90.0, jet.heading)
            assertNull(jet.attackTargetId)
            assertEquals(setOf("left", "right", "body"), frame.weapons.map { it.weaponName }.toSet())
            frame.weapons.forEach { assertEquals(jet.heading, it.turretHeading, 1e-6, it.weaponName) }
        } finally { context.close() }
    }

    @Test fun diving_preserves_the_order_but_cannot_follow_an_old_air_route_across_the_coast() =
        WaterTestScene.withMap { map ->
            val context = AmphibiousJetScene.open(AmphibiousJetScene.scenario().copy(map = map,
                units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 270.0)),
                combatContract = CombatContract(12345, -1, mapOf("jet" to 8L), 9L)))
            try {
                var step = 0L
                fun advance(count: Int) { repeat(count) { context.advance(Step(step++, 1.0, "sim-tick")) } }
                fun move(id: String, x: Double) = context.submit(MoveAction(id, "p1", "jet", Position(x, 200.0), context.world))
                assertIs<ActionResult.Accepted>(move("air-order", 300.0))
                advance(1)
                val before = context.observe().units.single()
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("dive", "p1", "jet", false, context.world)))
                assertEquals(before.tasks, context.observe().units.single().tasks)
                advance(500)
                val stopped = context.observe().units.single()
                assertEquals(-8.0, stopped.height)
                assertTrue(stopped.position.x >= 400.0, "A stale AIR route crossed onto dry land: ${stopped.position}")
                assertTrue(stopped.speed <= .4)
                assertEquals(before.tasks, stopped.tasks)
                assertIs<ActionResult.Accepted>(move("new-water-order", 650.0))
                advance(800)
                assertTrue(context.observe().units.single().position.x > 630.0)
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("fly", "p1", "jet", true, context.world)))
                advance(350)
                assertIs<ActionResult.Accepted>(move("new-air-order", 300.0))
                advance(600)
                val landedOverDry = context.observe().units.single()
                assertTrue(landedOverDry.position.x < 320.0)
                assertEquals("dive-requires-water", assertIs<ActionResult.Rejected>(context.submit(
                    AmphibiousFlightAction("dry-dive", "p1", "jet", false, context.world))).error.code)
                assertEquals(landedOverDry, context.observe().units.single())
            } finally { context.close() }
        }

    // Merged from AmphibiousJetProductionTest
    @Test fun three_formats_build_a_paid_air_factory_upgrade_and_produce_a_real_native_jet() {
        for (format in listOf("ini", "json", "hjson")) {
            val context = AmphibiousJetScene.open(AmphibiousJetScene.scenario(format))
            try {
                var step = 0L
                fun tick() = context.advance(Step(step++, 1.0, "sim-tick"))
                fun until(predicate: (Observation) -> Boolean) {
                    while (!predicate(context.observe()) && step < 9000L) tick()
                    assertTrue(predicate(context.observe()), "$format stopped at $step")
                }
                val factory = "constructed:p1:${"a".repeat(32)}"
                assertIs<ActionResult.Accepted>(context.submit(BuildAction("build-air", "p1", "worker", "airFactory",
                    Position(270.0, 150.0), "a".repeat(32), context.world)))
                until { frame -> frame.units.any { it.unitId == factory && it.constructionProgress == 1f } }
                assertEquals(9000L, context.observePlayer(context.world, "p1").balance)
                assertIs<ActionResult.Rejected>(context.submit(ProduceAction("early-jet", "p1", factory,
                    "amphibiousJet", "b".repeat(32), context.world)))
                assertEquals(9000L, context.observePlayer(context.world, "p1").balance)
                assertIs<ActionResult.Accepted>(context.submit(SelectAction("select-factory", "p1", factory, context.world)))
                assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("upgrade-air", "p1", factory, "upgrade_t2", context.world)))
                assertEquals(7500L, context.observePlayer(context.world, "p1").balance)
                until { frame -> frame.units.any { it.unitId == factory && it.typeId == "airFactoryT2" } }
                val upgraded = context.observe().units.single { it.unitId == factory }
                assertEquals(1000.0, upgraded.health)
                assertEquals(Position(270.0, 150.0), upgraded.position)
                assertIs<ActionResult.Accepted>(context.submit(ProduceAction("produce-jet", "p1", factory,
                    "amphibiousJet", "c".repeat(32), context.world)))
                assertEquals(5500L, context.observePlayer(context.world, "p1").balance)
                val id = "produced:p1:${"c".repeat(32)}"
                until { frame -> frame.units.any { it.unitId == id } }
                val birth = context.observe()
                val jet = birth.units.single { it.unitId == id }
                assertEquals("amphibiousJet", jet.typeId)
                assertEquals(530.0, jet.health)
                assertEquals(Position(270.0, 155.0), jet.position)
                assertEquals(0.0, jet.height)
                assertEquals(30f, birth.production!!.units.single { it.unitId == id }.birthRemaining)
            } finally { context.close() }
        }
    }

    // Merged from AmphibiousJetProjectionTest
    @Test fun visible_form_tracks_real_thresholds_while_enemy_cannot_read_future_intent_or_integrator() =
        WaterTestScene.withMap { map ->
            val context = AmphibiousJetScene.open(AmphibiousJetScene.scenario().copy(map = map,
                units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 90.0)),
                combatContract = CombatContract(12345, -1, mapOf("jet" to 8L), 9L)))
            try {
                val initial = context.observePlayer(context.world, "p1").units.single()
                val form = assertNotNull(initial.amphibiousJet)
                assertEquals(true, form.flyingIntent)
                assertEquals(0f, form.verticalSpeed)
                assertEquals(MovementType.AIR, form.movementType)
                assertEquals(170.0, form.attackRange)
                assertFalse(form.underwater)
                assertNull(initial.flightPose, "A jet must not publish a rotor flight pose")
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("dive", "p1", "jet", false, context.world)))
                val requested = assertNotNull(context.observePlayer(context.world, "p1").units.single().amphibiousJet)
                assertEquals(false, requested.flyingIntent)
                assertEquals(MovementType.WATER, requested.movementType)
                assertEquals(100.0, requested.attackRange)
                assertEquals(1.4, requested.maximumSpeed)
                assertFalse(requested.underwater)
                val enemy = context.observePlayer(context.world, "p2")
                val publicForm = assertNotNull(enemy.units.single().amphibiousJet)
                assertNull(publicForm.flyingIntent)
                assertNull(publicForm.verticalSpeed)
                assertTrue(enemy.events.none { it.kind == "amphibious-dive-requested" })
                for (step in 0L..300L) context.advance(Step(step, 1.0, "sim-tick"))
                val submerged = assertNotNull(context.observe().units.single().amphibiousJet)
                assertTrue(submerged.underwater)
                assertFalse(submerged.surfacePresentation)
                assertEquals(.4, submerged.maximumSpeed)
                assertEquals(1f, submerged.wingFold)
            } finally { context.close() }
        }

    // Merged from AmphibiousJetRecoveryTest
    @Test fun a_new_group_order_waits_for_planning_when_an_old_paused_route_can_fly_again() =
        WaterTestScene.withMap { map ->
            val context = AmphibiousJetScene.open(AmphibiousJetScene.scenario().copy(map = map,
                units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 270.0),
                    UnitSpawn("wing", "p1", "amphibiousJet", Position(530.0, 300.0), 270.0)),
                combatContract = CombatContract(12345, -1, mapOf("jet" to 8L, "wing" to 9L), 10L)))
            try {
                assertIs<ActionResult.Accepted>(context.submit(MoveAction("old", "p1", "jet", Position(300.0, 200.0), context.world)))
                context.advance(Step(0, 1.0, "sim-tick"))
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("dive", "p1", "jet", false, context.world)))
                for (step in 1L..300L) context.advance(Step(step, 1.0, "sim-tick"))
                fun jet() = context.observe().units.single { it.unitId == "jet" }
                assertNull(jet().moveTarget)
                assertEquals(UnitTaskKind.MOVE, jet().tasks.single().kind)
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("fly", "p1", "jet", true, context.world)))
                var step = 301L
                while (jet().amphibiousJet?.movementType != MovementType.AIR && step < 650L) {
                    context.advance(Step(step++, 1.0, "sim-tick"))
                }
                assertEquals(MovementType.AIR, jet().amphibiousJet?.movementType)
                assertNull(jet().moveTarget)
                context.enablePathDiagnostics(context.world)
                val target = Position(280.0, 220.0)
                val members = listOf("jet", "wing")
                val request = assertNotNull(context.requestGroupMove("p1", members, target))
                for (id in members) assertIs<ActionResult.Accepted>(context.submitGroupMove(
                    MoveAction("group-$id", "p1", id, target, context.world), request))
                val started = context.advance(Step(step, 1.0, "sim-tick"))
                // Under unified single-track landing (ENG-P017-007), airborne group orders clear the old
                // terrain-paused move and adopt the new target directly without resuming the old (300, 200) route.
                assertEquals(target, started.units.single { it.unitId == "jet" }.moveTarget)
                assertEquals(target, started.units.single { it.unitId == "wing" }.moveTarget)
                assertEquals("group-jet", started.units.single { it.unitId == "jet" }.tasks.single().actionId)
                assertTrue(context.drainPathDiagnostics(context.world).none { it.actionId == "old" })
            } finally { context.close() }
        }

    @Test fun flying_again_resumes_a_preserved_move_that_was_paused_by_water_terrain() =
        WaterTestScene.withMap { map ->
            val context = AmphibiousJetScene.open(AmphibiousJetScene.scenario().copy(map = map,
                units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 270.0)),
                combatContract = CombatContract(12345, -1, mapOf("jet" to 8L), 9L)))
            try {
                assertIs<ActionResult.Accepted>(context.submit(MoveAction("move", "p1", "jet", Position(300.0, 200.0), context.world)))
                context.advance(Step(0, 1.0, "sim-tick"))
                val task = context.observe().units.single().tasks
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("dive", "p1", "jet", false, context.world)))
                for (q in 1L..300L) context.advance(Step(q, 1.0, "sim-tick"))
                assertEquals(task, context.observe().units.single().tasks)
                assertTrue(context.observe().units.single().position.x >= 400.0)
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("fly", "p1", "jet", true, context.world)))
                for (q in 301L..1000L) context.advance(Step(q, 1.0, "sim-tick"))
                val arrived = context.observe().units.single()
                assertTrue(arrived.position.x < 320.0, "The preserved move should resume after AIR becomes physically valid")
                assertTrue(arrived.tasks.isEmpty())
            } finally { context.close() }
        }

    // Merged from AmphibiousJetReverseTest
    @Test fun native_reverse_ratio_is_inherited_bc_rather_than_the_aZ_axis_multiplier() {
        val jet = AmphibiousJetScene.scenario().unitDefinitions.getValue("amphibiousJet")
        assertEquals(.6, jet.movement.reverseSpeedPercentage)
    }

    @Test fun a_short_single_move_behind_the_jet_reverses_with_native_ratio_in_both_physical_modes() {
        WaterTestScene.withMap { map -> for (underwater in listOf(false, true)) {
            val context = AmphibiousJetScene.open(AmphibiousJetScene.scenario().copy(map = map,
                units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 90.0)),
                combatContract = CombatContract(12345, -1, mapOf("jet" to 8L), 9L)))
            try {
                if (underwater) assertIs<ActionResult.Accepted>(context.submit(
                    AmphibiousFlightAction("dive", "p1", "jet", false, context.world)))
                for (q in 0L..399L) context.advance(Step(q, 1.0, "sim-tick"))
                assertIs<ActionResult.Accepted>(context.submit(MoveAction("back", "p1", "jet", Position(450.0, 200.0), context.world)))
                for (q in 400L..409L) context.advance(Step(q, 1.0, "sim-tick"))
                val jet = context.observe().units.single()
                assertTrue(jet.position.x < 500, "Short backward command should reverse, underwater=$underwater: $jet")
                assertEquals(90.0, jet.heading)
                assertEquals(if (underwater) -.24 else -.84, jet.speed, 1e-9)
            } finally { context.close() }
        } }
    }
}

internal object AmphibiousJetScene {
    fun scenario(format: String = "json"): Scenario {
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        val loaded = ContentLoader.loadContentPacks(listOf(fixtures.resolve("amphibious-production/$format/production-package")))
        val content = assertIs<ContentResult.Success<LoadedContentSet>>(loaded, loaded.toString()).value
        return HelicopterFactoryScene.scenario(format).copy(scenarioId = "amphibious-jet-production",
            unitDefinitions = content.units,
            units = listOf(UnitSpawn("worker", "p1", "builder", Position(190.0, 150.0), 90.0)),
            combatContract = CombatContract(12345, -1, mapOf("worker" to 8L), 9L),
            economyContract = EconomyContract(mapOf("p1" to 10000L, "p2" to 0L)))
    }
    fun open(input: Scenario = scenario()): SimulationContext {
        val result = SimulationContext.initialize(input)
        return assertIs<InitResult.Accepted>(result, result.toString()).context
    }
}

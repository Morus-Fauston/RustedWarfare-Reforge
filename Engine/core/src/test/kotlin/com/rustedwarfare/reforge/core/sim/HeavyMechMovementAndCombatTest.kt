package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import kotlin.test.*

class HeavyMechMovementAndCombatTest {
    // Merged from HeavyMechBodyTest
    @Test fun the_four_leg_body_follows_motion_and_rotates_all_turrets_without_locking_to_the_small_laser() {
        val scenario = HeavyMechTestScene.scenario(unit = HeavyMechTestScene.declared()).copy(
            combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L), 9L))
        val context = HeavyMechTestScene.open(scenario)
        try {
            val initial = context.observePlayer(context.world, "p1")
            assertEquals(0.0, assertNotNull(initial.units.single().mechPose).forwardHeading)
            assertEquals(listOf(270.0, 0.0, 0.0, 0.0), initial.weapons.map { it.turretHeading })
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("east", "p1", "heavy", Position(600.0, 200.0), context.world)))
            for ((q, bodyHeading) in listOf(.5, 1.5).withIndex()) {
                context.advance(Step(q.toLong(), 1.0, "sim-tick"))
                val view = context.observePlayer(context.world, "p1")
                val body = assertNotNull(view.units.single().mechPose)
                assertEquals(bodyHeading, body.forwardHeading, 1e-10)
                assertEquals(if (q == 0) .5 else 1.0, body.angularVelocity, 1e-10)
                assertEquals(bodyHeading, view.units.single().heading, 1e-10)
                assertEquals(listOf("smallLaser", "1", "2", "3"), view.weapons.map { it.weaponName })
                for ((weapon, expected) in view.weapons.zip(listOf(270.0 + bodyHeading, bodyHeading, bodyHeading, bodyHeading))) {
                    assertEquals(expected, weapon.turretHeading, 1e-10)
                }
                assertNotEquals(view.weapons.first().turretHeading, body.forwardHeading)
            }
            assertEquals(listOf(270.0, 0.0, 0.0, 0.0), initial.weapons.map { it.turretHeading })
            assertEquals(0.0, initial.units.single().mechPose!!.forwardHeading)
        } finally { context.close() }
    }

    // Merged from HeavyMechCombatTest
    @Test fun an_ordinary_missile_applies_direct_and_full_area_damage_to_the_same_air_target() {
        val heavy = HeavyMechTestScene.declared()
        val source = HelicopterCombatScene.unit()
        // Isolate the ordinary splash rule with a durable, high AIR target. Production uses the original heli separately.
        val target = UnitDefinition(source.id, source.className, source.radius, source.displayRadius,
            source.totalFrames, source.imagePath, source.imageScale,
            source.movement.copy(flight = FlightProfile(20.0, 0.0, 0.0, 20.0)), source.retainedUnconsumed,
            source.fogOfWarSightRange, durability = DurabilityProfile(1000.0, null), rotor = source.rotor)
        val context = HeavyMechTestScene.open(HeavyMechTestScene.scenario(unit = heavy, heading = 90.0).copy(
            unitDefinitions = mapOf(heavy.id to heavy, "target" to target),
            units = listOf(UnitSpawn("heavy", "p1", heavy.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("air", "p2", "target", Position(450.0, 200.0), 270.0)),
            combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L, "air" to 9L), 10L)))
        try {
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("attack", "p1", "heavy", "air", context.world)))
            var damaged: Observation? = null
            for (step in 0L..159L) {
                val observation = context.advance(Step(step, 1.0, "sim-tick"))
                if (assertNotNull(observation.units.single { it.unitId == "air" }.health) < 1000.0) {
                    damaged = observation
                    break
                }
            }
            val hit = assertNotNull(damaged)
            assertEquals(1, hit.projectileEvents.count { it.kind == "impact" })
            assertEquals(760.0, hit.units.single { it.unitId == "air" }.health,
                "The same target receives direct200 and area40 at the impact center")
        } finally { context.close() }
    }

    @Test fun air_weapons_keep_global_range_and_their_distinct_warmups_and_accelerating_missiles() {
        val heavy = HeavyMechTestScene.declared()
        val source = HelicopterCombatScene.unit()
        // Explicit fixed-height mechanism target, derived from the loaded AIR body; not a normal takeoff scenario.
        val hovering = UnitDefinition(source.id, source.className, source.radius, source.displayRadius,
            source.totalFrames, source.imagePath, source.imageScale,
            source.movement.copy(flight = FlightProfile(5.0, 0.0, 0.0, 5.0)), source.retainedUnconsumed,
            source.fogOfWarSightRange, durability = DurabilityProfile(150.0, null), rotor = source.rotor)
        val context = HeavyMechTestScene.open(HeavyMechTestScene.scenario(unit = heavy, heading = 90.0).copy(
            unitDefinitions = mapOf(heavy.id to heavy, "hovering" to hovering),
            units = listOf(UnitSpawn("heavy", "p1", heavy.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("air", "p2", "hovering", Position(450.0, 200.0), 270.0)),
            combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L, "air" to 9L), 10L)))
        try {
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("air-attack", "p1", "heavy", "air", context.world)))
            val born = linkedMapOf<String, Long>()
            var tracked: Long? = null
            var previous: Position? = null
            val distances = mutableListOf<Double>()
            for (step in 0L..24L) {
                val observation = context.advance(Step(step, 1.0, "sim-tick"))
                assertEquals(Position(200.0, 200.0), observation.units.single { it.unitId == "heavy" }.position,
                    "The 170 ground range must not replace the 310 AIR range")
                for (event in observation.projectileEvents.filter { it.kind == "born" }) {
                    val name = assertNotNull(event.projectile.sourceWeaponName)
                    assertTrue(name in setOf("2", "3"))
                    born.putIfAbsent(name, step)
                    if (name == "2" && tracked == null) {
                        tracked = event.projectile.objectId
                        previous = event.projectile.position
                    }
                }
                val projectile = observation.projectiles.firstOrNull { it.objectId == tracked }
                if (projectile != null && distances.size < 4) {
                    val before = assertNotNull(previous)
                    distances += kotlin.math.hypot(projectile.position.x - before.x, projectile.position.y - before.y)
                    previous = projectile.position
                }
            }
            assertEquals(mapOf("2" to 2L, "3" to 20L), born)
            assertEquals(4, distances.size)
            for ((actual, expected) in distances.zip(listOf(.6, .7, .8, .9))) assertEquals(expected, actual, 1e-10)
        } finally { context.close() }
    }

    @Test fun attacking_a_ground_target_inside_global_range_still_approaches_the_small_laser_range() {
        val source = HeavyMechTestScene.declared()
        val combat = assertNotNull(source.combat)
        // Controlled passive target preserves the loaded health and geometry; no original-unit claim.
        val passive = UnitDefinition(source.id, source.className, source.radius, source.displayRadius,
            source.totalFrames, source.imagePath, source.imageScale, source.movement, source.retainedUnconsumed,
            source.fogOfWarSightRange, combat = combat.copy(namedWeapons = WeaponCatalog(
                assertNotNull(combat.namedWeapons).ordered.map { it.copy(canShoot = false) })), mech = source.mech)
        val scene = HeavyMechTestScene.scenario(unit = source, heading = 90.0).copy(
            unitDefinitions = mapOf(source.id to source, "passive" to passive),
            units = listOf(UnitSpawn("heavy", "p1", source.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("target", "p2", "passive", Position(400.0, 200.0), 270.0)),
            combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L, "target" to 9L), 10L))
        val context = HeavyMechTestScene.open(scene)
        try {
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("attack", "p1", "heavy", "target", context.world)))
            val first = context.advance(Step(0, 1.0, "sim-tick"))
            assertEquals(200.0987, first.units.single { it.unitId == "heavy" }.position.x, 1e-10,
                "The global 310 range cannot stop ground pursuit outside the small laser's 170")
            assertTrue(first.projectileEvents.none { it.kind == "born" })
            var fired = false
            var damaged = false
            for (step in 1L..199L) {
                val observation = context.advance(Step(step, 1.0, "sim-tick"))
                for (event in observation.projectileEvents.filter { it.kind == "born" }) {
                    assertEquals("smallLaser", event.projectile.sourceWeaponName)
                    assertEquals("heavy", event.projectile.sourceUnitId)
                    fired = true
                }
                damaged = damaged || assertNotNull(observation.units.single { it.unitId == "target" }.health) < 2500.0
            }
            assertTrue(fired)
            assertTrue(damaged)
            assertTrue(context.observe().units.single { it.unitId == "heavy" }.position.x >= 230.0)
        } finally { context.close() }
    }

    // Merged from HeavyMechFailureTest
    @Test fun invalid_ordinary_splash_numbers_in_a_secondary_weapon_are_rejected_before_opening_a_world() {
        val source = HeavyMechTestScene.declared()
        val combat = assertNotNull(source.combat)
        for (bad in listOf(OrdinarySplashProfile(Float.NaN, 35f), OrdinarySplashProfile(Float.POSITIVE_INFINITY, 35f),
            OrdinarySplashProfile(-1f, 35f), OrdinarySplashProfile(40f, 0f),
            OrdinarySplashProfile(40f, Float.NaN), OrdinarySplashProfile(40f, Float.MAX_VALUE))) {
            val profile = combat.copy(namedWeapons = WeaponCatalog(assertNotNull(combat.namedWeapons).ordered.map {
                if (it.name == "3") it.copy(projectile = it.projectile.copy(splash = bad)) else it
            }))
            val unit = UnitDefinition(source.id, source.className, source.radius, source.displayRadius,
                source.totalFrames, source.imagePath, source.imageScale, source.movement, source.retainedUnconsumed,
                source.fogOfWarSightRange, combat = profile, mech = source.mech)
            val input = HeavyMechTestScene.scenario(unit = unit).copy(
                combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L), 9L))
            val result = SimulationContext.initialize(input)
            if (result is InitResult.Accepted) result.context.close()
            assertEquals("unsupported-combat", assertIs<InitResult.Rejected>(result, "splash=$bad").error.code)
        }
        val valid = HeavyMechTestScene.open(HeavyMechTestScene.scenario(unit = source).copy(
            combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L), 9L)))
        try { assertEquals(2500.0, valid.observe().units.single().health) } finally { valid.close() }
    }

    // Merged from HeavyMechGaitTest
    @Test fun four_feet_predict_the_sliding_direction_then_land_after_stop_without_a_warmup() {
        val context = HeavyMechTestScene.open()
        try {
            val initial = assertNotNull(context.observePlayer(context.world, "p1").units.single().mechPose)
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("east", "p1", "heavy", Position(600.0, 200.0), context.world)))
            val poses = (0L..7L).map { step ->
                context.advance(Step(step, 1.0, "sim-tick"))
                assertNotNull(context.observePlayer(context.world, "p1").units.single().mechPose)
            }
            // Qualified zero-warmup / .3 lift / 2.9 swing witness, initially facing north and sliding east.
            listOf(.4, .7, 1.0, 1.3, 1.6, 1.9, 2.2, 2.2).forEachIndexed { q, height ->
                assertEquals(height, poses[q].legs[0].height, 1e-10, "q=${q + 1}")
            }
            assertTrue(poses.take(7).all { it.legs[0].foot == Position(182.0, 185.0) })
            val swing = poses.last().legs[0]
            assertEquals(MechLegPhase.SWINGING, swing.phase)
            assertTrue(swing.foot.x > 184.5, "The first swing follows eastward momentum: $swing")
            assertTrue(swing.foot.y > 184.0, "A north-facing body must not aim the foot north: $swing")
            val allPoses = poses + (8L..159L).map { step ->
                context.advance(Step(step, 1.0, "sim-tick"))
                assertNotNull(context.observePlayer(context.world, "p1").units.single().mechPose)
            }
            for (leg in 0..3) assertTrue(allPoses.any { it.legs[leg].phase == MechLegPhase.SWINGING }, "leg=$leg")
            assertTrue(allPoses.flatMap { it.legs }.none { it.phase == MechLegPhase.WARMING_UP })
            assertIs<ActionResult.Accepted>(context.submit(StopAction("stop", "p1", "heavy", context.world)))
            for (step in 160L..259L) context.advance(Step(step, 1.0, "sim-tick"))
            val last = context.observePlayer(context.world, "p1").units.single()
            assertEquals(0.0, last.speed)
            assertTrue(assertNotNull(last.mechPose).legs.all { it.height == 0.0 && it.phase == MechLegPhase.PLANTED })
            assertTrue(initial.legs.all { it.height == .1 && it.phase == MechLegPhase.LOWERING })
        } finally { context.close() }
    }

    // Merged from HeavyMechGroundSafetyTest
    @Test fun four_leg_land_sliding_routes_around_a_real_friendly_factory_and_keeps_its_full_collision_circle_on_the_map() {
        val base = HeavyMechFactoryScene.scenario()
        val context = HeavyMechTestScene.open(base.copy(
            units = listOf(UnitSpawn("heavy", "p1", "mechHeavyMissile", Position(200.0, 200.0), 90.0),
                UnitSpawn("factory", "p1", "mechFactory", Position(350.0, 200.0), 0.0)),
            combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L, "factory" to 9L), 10L)))
        try {
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("around-factory", "p1", "heavy", Position(600.0, 200.0), context.world)))
            var detoured = false
            for (q in 0L..1399L) {
                val unit = context.advance(Step(q, 1.0, "sim-tick")).units.single { it.unitId == "heavy" }
                val p = unit.position
                // Literal tile rectangle for T1 footprint[-1,-1,1,1], anchor cell(17,10), tile20.
                assertFalse(p.x >= 320.0 && p.x < 380.0 && p.y >= 180.0 && p.y < 240.0,
                    "q$q: LAND center enters the factory's blocked cells: $p")
                assertTrue(p.x in 22.0..778.0 && p.y in 22.0..578.0)
                assertNull(unit.flightPose)
                assertEquals(4, unit.mechPose!!.legs.size)
                detoured = detoured || p.y < 180.0 || p.y >= 240.0
            }
            assertTrue(detoured)
            assertTrue(context.observe().units.single { it.unitId == "heavy" }.position.x > 550.0)
            assertTrue(context.observe().units.single { it.unitId == "factory" }.alive)
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("outside-circle", "p1", "heavy", Position(5.0, 200.0), context.world)))
            for (q in 1400L..2399L) {
                val p = context.advance(Step(q, 1.0, "sim-tick")).units.single { it.unitId == "heavy" }.position
                assertTrue(p.x in 22.0..778.0 && p.y in 22.0..578.0)
            }
        } finally { context.close() }
    }

    @Test fun retarget_preserves_inertia_and_unauthorized_nonfinite_and_stale_actions_cannot_change_the_fresh_pose() {
        val scene = HeavyMechTestScene.scenario(heading = 90.0).copy(
            players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)))
        val context = HeavyMechTestScene.open(scene)
        try {
            val original = context.observe().units.single()
            val oldWorld = context.world
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("east", "p1", "heavy", Position(600.0, 200.0), context.world)))
            for (q in 0L..4L) context.advance(Step(q, 1.0, "sim-tick"))
            val beforeTurn = context.observe().units.single()
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("west", "p1", "heavy", Position(80.0, 200.0), context.world)))
            val firstTurn = context.advance(Step(5, 1.0, "sim-tick")).units.single()
            assertTrue(firstTurn.position.x > beforeTurn.position.x, "Changing the goal must not snap the sliding velocity")
            for (q in 6L..40L) context.advance(Step(q, 1.0, "sim-tick"))
            val turned = context.observe().units.single()
            assertTrue(turned.position.x < beforeTurn.position.x)
            assertIs<ActionResult.Rejected>(context.submit(MoveAction("foreign", "p2", "heavy", Position(600.0, 400.0), context.world)))
            assertEquals("invalid-target", assertIs<ActionResult.Rejected>(context.submit(
                MoveAction("nan", "p1", "heavy", Position(Double.NaN, 200.0), context.world))).error.code)
            assertEquals(turned.position, context.observe().units.single().position)
            assertEquals(turned.mechPose, context.observe().units.single().mechPose)
            context.close()
            assertIs<InitResult.Accepted>(context.reopen(scene))
            assertIs<ActionResult.Rejected>(context.submit(MoveAction("stale", "p1", "heavy", Position(600.0, 200.0), oldWorld)))
            val fresh = context.observe().units.single()
            assertEquals(original.position, fresh.position)
            assertEquals(original.mechPose, fresh.mechPose)
            assertEquals(0.0, fresh.speed)
            assertNull(fresh.moveTarget)
        } finally { context.close() }
    }

    // Merged from HeavyMechMovementTest
    @Test fun discovering_a_ground_wall_repairs_the_route_instead_of_flying_through_it() {
        val knowledge = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false)
        val wall = (0 until 30).map { 15 to it }.toSet()
        val context = HeavyMechTestScene.open(HeavyMechTestScene.scenario(heading = 90.0, blocked = wall).copy(automaticVision = knowledge))
        val open = HeavyMechTestScene.open(HeavyMechTestScene.scenario(heading = 90.0).copy(automaticVision = knowledge))
        try {
            for (world in listOf(context, open)) assertIs<ActionResult.Accepted>(world.submit(
                MoveAction("east", "p1", "heavy", Position(600.0, 200.0), world.world)))
            var detour = false
            for (q in 0L..599L) {
                val observation = context.advance(Step(q, 1.0, "sim-tick"))
                val unblocked = open.advance(Step(q, 1.0, "sim-tick"))
                val unit = observation.units.single()
                if (q == 0L) {
                    assertTrue(unit.pathPoints.isNotEmpty())
                    assertEquals(unblocked.units.single().pathPoints, unit.pathPoints,
                        "An unseen wall must not change the knowledge-based initial path")
                }
                assertTrue(unit.position.x < 300.0, "An OVER_CLIFF sliding unit cannot cross the sealed wall")
                assertFalse((unit.position.x / 20).toInt() to (unit.position.y / 20).toInt() in wall)
                assertNull(unit.flightPose)
                detour = detour || unit.pathPoints.any { kotlin.math.abs(it.y - 200.0) > 40.0 }
            }
            assertTrue(assertNotNull(context.observePlayer(context.world, "p1").knowledge).planningBlocked(15, 10))
            assertTrue(detour, "Discovering part of a wall repairs the path around its known portion")
            assertTrue(open.observe().units.single().position.x > 500.0)
            assertEquals(CloseResult.Closed, context.close())
            assertIs<InitResult.Accepted>(context.reopen(HeavyMechTestScene.scenario(heading = 90.0, blocked = wall)))
            val sealed = assertIs<ActionResult.Accepted>(context.submit(
                MoveAction("known-wall", "p1", "heavy", Position(600.0, 200.0), context.world)))
            assertTrue(sealed.events.isEmpty())
            val routed = context.advanceToMoveOutcome(0, "heavy")
            val endpoint = assertNotNull(routed.units.single().moveTarget)
            assertTrue(endpoint.x in 200.0..<300.0, endpoint.toString())
            assertTrue(routed.units.single().pathPoints.all { it.x < 300.0 })
        } finally { context.close(); open.close() }
    }

    @Test fun cliff_sliding_moves_before_body_alignment_and_stop_keeps_the_inertial_tail() {
        val context = HeavyMechTestScene.open()
        try {
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("east", "p1", "heavy", Position(600.0, 200.0), context.world)))
            val first = context.advance(Step(0, 1.0, "sim-tick")).units.single()
            // Fixed equal-direction witness from the qualified generic sliding rule, B=.07.
            assertEquals(200.0987, first.position.x, 1e-10)
            assertEquals(200.0, first.position.y, 1e-10)
            assertEquals(.5, first.heading, 1e-10)
            assertEquals(.0987, first.speed, 1e-10)
            assertEquals(0.0, first.height)
            assertNull(first.flightPose)
            for (step in 1L..9L) context.advance(Step(step, 1.0, "sim-tick"))
            val moving = context.observe().units.single()
            assertEquals(.61, moving.speed, 1e-10)
            assertIs<ActionResult.Accepted>(context.submit(StopAction("stop", "p1", "heavy", context.world)))
            val stopped = context.observe().units.single()
            assertNull(stopped.moveTarget)
            assertEquals(moving.position, stopped.position)
            assertEquals(moving.speed, stopped.speed)
            val coast = context.advance(Step(10, 1.0, "sim-tick")).units.single()
            assertEquals(.3703, coast.speed, 1e-10)
            assertEquals(moving.position.x + .3703, coast.position.x, 1e-10)
            assertEquals(moving.position.y, coast.position.y, 1e-10)
            assertEquals(MovementState.DECELERATING, coast.movementState)
            val lastCoast = context.advance(Step(11, 1.0, "sim-tick")).units.single()
            assertEquals(.1306, lastCoast.speed, 1e-10)
            val idle = context.advance(Step(12, 1.0, "sim-tick")).units.single()
            assertEquals(0.0, idle.speed)
            assertEquals(lastCoast.position, idle.position)
            assertEquals(MovementState.IDLE, idle.movementState)
            assertEquals(idle.position, context.advance(Step(13, 1.0, "sim-tick")).units.single().position)
        } finally { context.close() }
    }

    // Merged from HeavyMechPoseTest
    @Test fun a_loaded_land_sliding_variant_initializes_four_ordered_world_feet_and_shoulders() {
        val context = HeavyMechTestScene.open()
        try {
            val initial = context.observe()
            val unit = initial.units.single()
            val pose = assertNotNull(unit.mechPose)
            assertEquals(listOf(0, 1, 2, 3), pose.legs.map { it.index })
            assertEquals(listOf(Position(182.0,185.0), Position(218.0,185.0), Position(182.0,215.0), Position(218.0,215.0)), pose.legs.map { it.foot })
            assertEquals(listOf(Position(195.0,190.0), Position(205.0,190.0), Position(195.0,210.0), Position(205.0,210.0)), pose.legs.map { it.anchor })
            assertTrue(pose.legs.all { it.height == .1 && it.heading == 0.0 })
            assertEquals(0.0, pose.forwardHeading)
            assertEquals(0.0, unit.height)
            assertNull(unit.flightPose)
            context.advance(Step(0, 1.0, "sim-tick"))
            assertEquals(listOf(.1, .1, .1, .1), initial.units.single().mechPose!!.legs.map { it.height })
        } finally { context.close() }
    }

    // Merged from HeavyMechRetargetBoundaryTest
    private fun scene(candidate: Position, parentArc: Double? = null): Scenario {
        val source = HeavyMechTestScene.declared()
        val combat = source.combat!!
        // Collinear owned mechanism fixture: only the mounts change, not missile timing/damage/speed.
        val heavy = UnitDefinition(source.id, source.className, source.radius, source.displayRadius,
            source.totalFrames, source.imagePath, source.imageScale, source.movement, source.retainedUnconsumed,
            source.fogOfWarSightRange, combat = combat.copy(namedWeapons = WeaponCatalog(combat.namedWeapons!!.ordered.map {
                it.copy(mount = TurretMount(), limitingAngle = if (it.name == "1") parentArc else it.limitingAngle)
            })), mech = source.mech)
        val heli = HelicopterCombatScene.unit()
        fun passive(health: Double) = UnitDefinition("instrument", heli.className, 1.0, 1.0,
            heli.totalFrames, heli.imagePath, heli.imageScale,
            heli.movement.copy(flight = FlightProfile(20.0, 0.0, 0.0, 20.0)), emptySet(),
            durability = DurabilityProfile(health, null), rotor = heli.rotor)
        return HeavyMechTestScene.scenario(unit = heavy, heading = 90.0).copy(
            unitDefinitions = mapOf(heavy.id to heavy, "fragile" to passive(150.0), "durable" to passive(1000.0)),
            units = listOf(UnitSpawn("heavy", "p1", heavy.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("first", "p2", "fragile", Position(450.0, 200.0), 270.0),
                UnitSpawn("next", "p2", "durable", candidate, 270.0)),
            combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L, "first" to 9L, "next" to 10L), 11L))
    }

    private data class Witness(val deathTick: Long, val beforeShot: ProjectileObservation)

    @Test fun preferred_candidate_can_override_an_earlier_nearer_candidate_and_a_later_nearer_one_can_override_it() {
        val witness = witness()
        val centerX = witness.beforeShot.position.x + 15.0
        for (preferredFirst in listOf(true, false)) {
            val preferred = if (preferredFirst) "a-preferred" else "z-preferred"
            val nearer = if (preferredFirst) "z-nearer" else "a-nearer"
            val base = scene(Position(700.0, 200.0))
            val spawns = base.units.filter { it.unitId != "next" } + listOf(
                UnitSpawn(preferred, "p2", "durable", Position(centerX + 110.0, 200.0), 270.0),
                UnitSpawn(nearer, "p2", "durable", Position(centerX + 50.0, 200.0), 270.0))
            val context = HeavyMechTestScene.open(base.copy(units = spawns,
                combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L, "first" to 9L, preferred to 10L, nearer to 11L), 12L)))
            try {
                assertIs<ActionResult.Accepted>(context.submit(AttackAction("first", "p1", "heavy", "first", context.world)))
                for (q in 0L until witness.deathTick - 1) context.advance(Step(q, 1.0, "sim-tick"))
                assertIs<ActionResult.Accepted>(context.submit(AttackAction("prefer", "p1", "heavy", preferred, context.world)))
                context.advance(Step(witness.deathTick - 1, 1.0, "sim-tick"))
                val shot = context.observe().projectiles.single { it.sourceWeaponName == "3" }
                assertEquals("first", shot.targetUnitId)
                val observed = context.advance(Step(witness.deathTick, 1.0, "sim-tick"))
                assertFalse(observed.units.single { it.unitId == "first" }.alive)
                assertEquals(if (preferredFirst) nearer else preferred,
                    observed.projectiles.single { it.objectId == shot.objectId }.targetUnitId)
            } finally { context.close() }
        }
    }

    @Test fun missiles_keep_the_dead_target_reference_when_their_actual_source_has_died_before_impact() {
        val witness = witness()
        val base = scene(Position(470.0, 200.0))
        val source = base.unitDefinitions.getValue("mechHeavyMissile")
        val still = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false)
        val killer = UnitDefinition("killer", source.className, 1.0, 1.0, 1, source.imagePath, 1.0, still, emptySet(),
            combat = CombatProfile(10000.0, 500.0, 1.0, 0.0, 360.0, 0.0,
                ProjectileProfile(2500.0, 70.0, 1000.0), null, null, 1.0, recoil = WeaponRecoil(0.0, 4.0, 7.0)))
        val dummy = UnitDefinition("dummy", source.className, 1.0, 1.0, 1, source.imagePath, 1.0, still, emptySet(),
            durability = DurabilityProfile(1000000000.0, null))
        val spawns = base.units + listOf(UnitSpawn("killer", "p2", killer.id, Position(600.0, 200.0), 180.0),
            UnitSpawn("dummy", "p1", dummy.id, Position(600.0, 400.0), 0.0))
        val context = HeavyMechTestScene.open(base.copy(unitDefinitions = base.unitDefinitions + mapOf(killer.id to killer, dummy.id to dummy),
            units = spawns, players = base.players.map { it.copy(control = PlayerControl.LOCAL) },
            combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L, "first" to 9L, "next" to 10L, "killer" to 11L, "dummy" to 12L), 13L)))
        try {
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("first", "p1", "heavy", "first", context.world)))
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("hold", "p2", "killer", "dummy", context.world)))
            for (q in 0L until witness.deathTick - 4) context.advance(Step(q, 1.0, "sim-tick"))
            val shot = context.observe().projectiles.single { it.sourceUnitId == "heavy" && it.sourceWeaponName == "3" }
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("kill-source", "p2", "killer", "heavy", context.world)))
            for (q in witness.deathTick - 4 until witness.deathTick) context.advance(Step(q, 1.0, "sim-tick"))
            assertFalse(context.observe().units.single { it.unitId == "heavy" }.alive)
            val observed = context.advance(Step(witness.deathTick, 1.0, "sim-tick"))
            assertFalse(observed.units.single { it.unitId == "first" }.alive)
            assertTrue(observed.units.single { it.unitId == "next" }.alive)
            assertEquals("first", observed.projectiles.single { it.objectId == shot.objectId }.targetUnitId)
        } finally { context.close() }
    }

    private fun witness(): Witness {
        val context = HeavyMechTestScene.open(scene(Position(700.0, 200.0)))
        try {
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("attack", "p1", "heavy", "first", context.world)))
            var previous = context.observe()
            for (q in 0L..159L) {
                val observed = context.advance(Step(q, 1.0, "sim-tick"))
                if (!observed.units.single { it.unitId == "first" }.alive) {
                    val shot = previous.projectiles.single { it.sourceWeaponName == "3" }
                    assertEquals("first", shot.targetUnitId)
                    assertEquals(90.0, shot.heading)
                    assertEquals(200.0, shot.position.y)
                    return Witness(q, shot)
                }
                previous = observed
            }
            error("The real first missile must kill the fragile target")
        } finally { context.close() }
    }

    @Test fun strict_radius_forward_search_center_and_parent_arc_apply_to_the_original_missile() {
        val witness = witness()
        val shot = witness.beforeShot
        // The observed pre-impact projectile locates the input fixture. The literal oracles below
        // come from the contract: forward=15, strict radius<120, and original parent arc retained.
        val centerX = shot.position.x + 15.0
        data class Case(val name: String, val candidate: Position, val expected: Boolean, val arc: Double? = null)
        val cases = listOf(
            Case("exact-120", Position(centerX, 320.0), false),
            Case("inside-120", Position(centerX, 319.999), true),
            Case("forward-only", Position(shot.position.x + 134.99, 200.0), true),
            Case("behind-unshifted-radius", Position(shot.position.x - 119.99, 200.0), false),
            Case("parent-arc", Position(centerX, 319.0), false, 1.0))
        for (case in cases) {
            val context = HeavyMechTestScene.open(scene(case.candidate, case.arc))
            try {
                assertIs<ActionResult.Accepted>(context.submit(AttackAction("attack", "p1", "heavy", "first", context.world)))
                for (q in 0L until witness.deathTick) context.advance(Step(q, 1.0, "sim-tick"))
                val before = context.observe().projectiles.single { it.sourceWeaponName == "3" }
                assertEquals(shot, before, "${case.name}: candidate must not alter the original shot before its target dies")
                val observed = context.advance(Step(witness.deathTick, 1.0, "sim-tick"))
                assertFalse(observed.units.single { it.unitId == "first" }.alive, case.name)
                val redirected = observed.projectiles.single { it.objectId == shot.objectId }
                assertEquals(if (case.expected) "next" else "first", redirected.targetUnitId, case.name)
            } finally { context.close() }
        }
    }

    // Merged from HeavyMechRetargetTest
    @Test fun no_legal_retarget_keeps_the_dead_reference_instead_of_selecting_ground_friendly_or_distant_bodies() {
        val heavy = HeavyMechTestScene.declared()
        val source = HelicopterCombatScene.unit()
        fun body(health: Double, flying: Boolean) = UnitDefinition("target", source.className, 1.0, 1.0,
            source.totalFrames, source.imagePath, source.imageScale,
            if (flying) source.movement.copy(flight = FlightProfile(20.0, 0.0, 0.0, 20.0))
            else MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(),
            durability = DurabilityProfile(health, null), rotor = source.rotor.takeIf { flying })
        for (kind in listOf("absent", "ground", "friendly", "distant")) {
            val spawns = listOf(UnitSpawn("heavy", "p1", heavy.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("first", "p2", "fragile", Position(450.0, 200.0), 270.0)) +
                if (kind == "absent") emptyList() else listOf(UnitSpawn("candidate",
                    if (kind == "friendly") "p1" else "p2", "candidate",
                    Position(if (kind == "distant") 700.0 else 470.0, 200.0), 270.0))
            val context = HeavyMechTestScene.open(HeavyMechTestScene.scenario(unit = heavy, heading = 90.0).copy(
                unitDefinitions = mapOf(heavy.id to heavy, "fragile" to body(150.0, true), "candidate" to body(1000.0, kind != "ground")),
                units = spawns, combatContract = CombatContract(12345, -1,
                    spawns.mapIndexed { i, unit -> unit.unitId to i + 8L }.toMap(), 20L)))
            try {
                assertIs<ActionResult.Accepted>(context.submit(AttackAction("attack", "p1", "heavy", "first", context.world)))
                var second: Long? = null
                var diedAt: Long? = null
                for (q in 0L..159L) {
                    val observed = context.advance(Step(q, 1.0, "sim-tick"))
                    observed.projectileEvents.firstOrNull { it.kind == "born" && it.projectile.sourceWeaponName == "3" }
                        ?.let { second = it.projectile.objectId }
                    if (!observed.units.single { it.unitId == "first" }.alive) { diedAt = q; break }
                }
                val q = assertNotNull(diedAt, kind)
                val id = assertNotNull(second, kind)
                val later = context.advance(Step(q + 1, 1.0, "sim-tick"))
                assertEquals("first", later.projectiles.single { it.objectId == id }.targetUnitId, kind)
                assertTrue(later.projectileEvents.none { it.kind == "target-ended" && it.projectile.objectId == id }, kind)
            } finally { context.close() }
        }
    }

    @Test fun the_second_ordinary_missile_retargets_after_the_first_missile_kills_the_shared_target() {
        val heavy = HeavyMechTestScene.declared()
        val source = HelicopterCombatScene.unit()
        fun passive(health: Double) = UnitDefinition("air", source.className, 1.0, 1.0,
            source.totalFrames, source.imagePath, source.imageScale,
            source.movement.copy(flight = FlightProfile(20.0, 0.0, 0.0, 20.0)), emptySet(),
            durability = DurabilityProfile(health, null), rotor = source.rotor)
        val scene = HeavyMechTestScene.scenario(unit = heavy, heading = 90.0).copy(
            unitDefinitions = mapOf(heavy.id to heavy, "fragile" to passive(150.0), "durable" to passive(1000.0)),
            units = listOf(UnitSpawn("heavy", "p1", heavy.id, Position(200.0, 200.0), 90.0),
                UnitSpawn("first", "p2", "fragile", Position(450.0, 200.0), 270.0),
                UnitSpawn("next", "p2", "durable", Position(470.0, 200.0), 270.0)),
            combatContract = CombatContract(12345, -1, mapOf("heavy" to 8L, "first" to 9L, "next" to 10L), 11L))
        val context = HeavyMechTestScene.open(scene)
        try {
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("attack", "p1", "heavy", "first", context.world)))
            var second: Long? = null
            var deathStep: Long? = null
            for (q in 0L..159L) {
                val observed = context.advance(Step(q, 1.0, "sim-tick"))
                observed.projectileEvents.firstOrNull { it.kind == "born" && it.projectile.sourceWeaponName == "3" }
                    ?.let {
                        assertEquals("first", it.projectile.targetUnitId)
                        second = it.projectile.objectId
                    }
                if (!observed.units.single { it.unitId == "first" }.alive) { deathStep = q; break }
            }
            val diedAt = assertNotNull(deathStep)
            val projectileId = assertNotNull(second)
            val redirected = context.advance(Step(diedAt + 1, 1.0, "sim-tick"))
            assertEquals("next", redirected.projectiles.single { it.objectId == projectileId }.targetUnitId)
            val healthAfterFirst = assertNotNull(redirected.units.single { it.unitId == "next" }.health)
            var hit = false
            for (q in diedAt + 2..diedAt + 100) {
                val observed = context.advance(Step(q, 1.0, "sim-tick"))
                if (observed.projectileEvents.any { it.kind == "impact" && it.projectile.objectId == projectileId }) {
                    assertTrue(assertNotNull(observed.units.single { it.unitId == "next" }.health) < healthAfterFirst)
                    hit = true
                    break
                }
            }
            assertTrue(hit, "The redirected missile must hit the surviving AIR target")
        } finally { context.close() }
    }

    // Merged from HeavyMechSplashHeightTest
    @Test fun ordinary_area_uses_the_distinct_four_five_and_underwater_height_boundaries() {
        for (height in listOf(4.0, 4.999, 5.0, -2.0, -2.001)) {
            val original = HeavyMechTestScene.declared()
            val combat = original.combat!!
            // Explicit owned height instrument. The normal heavy remains a LAND unit with default height0.
            val heavy = UnitDefinition(original.id, original.className, original.radius, original.displayRadius,
                original.totalFrames, original.imagePath, original.imageScale, original.movement, original.retainedUnconsumed,
                original.fogOfWarSightRange, combat = combat.copy(namedWeapons = WeaponCatalog(combat.namedWeapons!!.ordered.map {
                    it.copy(canShoot = it.name == "2", canAttackLandUnits = height < 0.0,
                        canAttackFlyingUnits = height >= 0.0)
                })), mech = original.mech)
            val heli = HelicopterCombatScene.unit()
            val still = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false)
            fun body(flightHeight: Double?) = UnitDefinition("instrument", heli.className, 1.0, 1.0,
                heli.totalFrames, heli.imagePath, heli.imageScale,
                if (flightHeight == null) still else heli.movement.copy(flight = FlightProfile(flightHeight, 0.0, 0.0, flightHeight)),
                emptySet(), durability = DurabilityProfile(1000.0, null), rotor = heli.rotor.takeIf { flightHeight != null })
            val definitions = mapOf(heavy.id to heavy, "primary" to body(height.takeIf { it >= 0.0 }),
                "ground" to body(null), "low-air" to body(3.999), "air-four" to body(4.0))
            val target = Position(450.0, 200.0)
            val spawns = listOf(UnitSpawn("heavy", "p1", heavy.id, Position(200.0, 200.0), 90.0, height),
                UnitSpawn("primary", "p2", "primary", target, 270.0, if (height < 0.0) height else 0.0),
                UnitSpawn("ground", "p2", "ground", target, 270.0),
                UnitSpawn("low-air", "p2", "low-air", target, 270.0),
                UnitSpawn("air-four", "p2", "air-four", target, 270.0),
                UnitSpawn("deep", "p2", "ground", target, 270.0, -5.001),
                UnitSpawn("minus-five", "p2", "ground", target, 270.0, -5.0))
            val context = HeavyMechTestScene.open(HeavyMechTestScene.scenario(unit = heavy, heading = 90.0).copy(
                unitDefinitions = definitions, units = spawns,
                combatContract = CombatContract(12345, -1, spawns.mapIndexed { i, unit -> unit.unitId to i + 8L }.toMap(), 30L)))
            try {
                assertIs<ActionResult.Accepted>(context.submit(AttackAction("fire", "p1", "heavy", "primary", context.world)))
                var impact: Observation? = null
                for (q in 0L..159L) {
                    val observed = context.advance(Step(q, 1.0, "sim-tick"))
                    if (observed.projectileEvents.any { it.kind == "impact" }) { impact = observed; break }
                }
                val observed = assertNotNull(impact, "height=$height")
                val shot = observed.projectileEvents.single { it.kind == "impact" }.projectile
                assertEquals(height, shot.height, 1e-6)
                assertEquals(target, shot.position)
                val health = observed.units.associate { it.unitId to it.health }
                val flyingArea = height >= 5.0
                assertEquals(if (height >= 4.0 && !flyingArea) 800.0 else 760.0, health["primary"], "primary at $height")
                assertEquals(if (flyingArea) 960.0 else 1000.0, health["air-four"], "AIR category threshold4 at $height")
                for (id in listOf("low-air", "ground", "minus-five"))
                    assertEquals(if (flyingArea) 1000.0 else 960.0, health[id], "$id at $height")
                assertEquals(if (!flyingArea && height < -2.0) 960.0 else 1000.0, health["deep"], "strict underwater gates at $height")
            } finally { context.close() }
        }
    }

    // Merged from HeavyMechSplashTest
    @Test fun ordinary_air_splash_uses_center_distance_falloff_and_excludes_friends_and_ground_units() {
        val original = HeavyMechTestScene.declared()
        val combat = assertNotNull(original.combat)
        val heavy = UnitDefinition(original.id, original.className, original.radius, original.displayRadius,
            original.totalFrames, original.imagePath, original.imageScale, original.movement, original.retainedUnconsumed,
            original.fogOfWarSightRange, combat = combat.copy(namedWeapons = WeaponCatalog(
                assertNotNull(combat.namedWeapons).ordered.map { it.copy(canShoot = it.name == "2") })), mech = original.mech)
        val heli = HelicopterCombatScene.unit()
        // Radius1 fixes the ordinary aim offset to zero. These are controlled mechanism bodies, not original units.
        val air = UnitDefinition("air", heli.className, 1.0, 1.0, heli.totalFrames, heli.imagePath, heli.imageScale,
            heli.movement.copy(flight = FlightProfile(20.0, 0.0, 0.0, 20.0)), emptySet(),
            durability = DurabilityProfile(1000.0, null), rotor = heli.rotor)
        val ground = UnitDefinition("ground", heli.className, 1.0, 1.0, heli.totalFrames, heli.imagePath, heli.imageScale,
            MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(),
            durability = DurabilityProfile(1000.0, null))
        val spawns = listOf(UnitSpawn("heavy", "p1", heavy.id, Position(200.0, 200.0), 90.0),
            UnitSpawn("primary", "p2", "air", Position(450.0, 200.0), 270.0),
            UnitSpawn("half", "p2", "air", Position(467.5, 200.0), 270.0),
            UnitSpawn("edge", "p2", "air", Position(485.0, 200.0), 270.0),
            UnitSpawn("outside", "p2", "air", Position(485.01, 200.0), 270.0),
            UnitSpawn("own", "p1", "air", Position(450.0, 210.0), 270.0),
            UnitSpawn("ally", "p3", "air", Position(450.0, 190.0), 270.0),
            UnitSpawn("ground", "p2", "ground", Position(450.0, 200.0), 270.0))
        val context = HeavyMechTestScene.open(HeavyMechTestScene.scenario(unit = heavy, heading = 90.0).copy(
            unitDefinitions = mapOf(heavy.id to heavy, "air" to air, "ground" to ground),
            players = listOf(Player("p1", PlayerControl.LOCAL, "blue"), Player("p2", PlayerControl.NONE, "red"),
                Player("p3", PlayerControl.NONE, "blue")), units = spawns,
            combatContract = CombatContract(12345, -1, spawns.mapIndexed { i, unit -> unit.unitId to i + 8L }.toMap(), 30L)))
        try {
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("attack", "p1", "heavy", "primary", context.world)))
            var impact: Observation? = null
            for (q in 0L..159L) {
                val observed = context.advance(Step(q, 1.0, "sim-tick"))
                if (observed.projectileEvents.any { it.kind == "impact" }) { impact = observed; break }
            }
            val hit = assertNotNull(impact)
            assertEquals(Position(450.0, 200.0), hit.projectileEvents.single { it.kind == "impact" }.projectile.position)
            val health = hit.units.associate { it.unitId to it.health }
            assertEquals(760.0, health["primary"])
            assertEquals(976.0, health["half"])
            assertEquals(996.0, health["edge"])
            for (id in listOf("outside", "own", "ally", "ground")) assertEquals(1000.0, health[id], id)
        } finally { context.close() }
    }
}

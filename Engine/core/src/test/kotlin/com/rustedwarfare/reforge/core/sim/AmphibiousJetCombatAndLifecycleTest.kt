package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.runtime.*

class AmphibiousJetCombatAndLifecycleTest {
    // Merged from AmphibiousJetDamageTest
    @Test fun lightning_applies_half_direct_damage_to_a_real_native_building() {
        val factory = AmphibiousJetScene.scenario().unitDefinitions.getValue("airFactory")
        withJetTarget(factory, Position(100.0, 200.0)) { context ->
            var hit: Observation? = null
            for (q in 0L..80L) {
                val row = context.advance(Step(q, 1.0, "sim-tick"))
                if (row.projectileEvents.any { it.kind == "impact" && it.projectile.sourceUnitId == "jet" }) { hit = row; break }
            }
            val row = assertNotNull(hit)
            assertEquals(977.5, row.units.single { it.unitId == "target" }.health)
            assertEquals(22.5, row.projectileEvents.single { it.kind == "impact" && it.projectile.sourceUnitId == "jet" }.damage)
        }
    }

    @Test fun lightning_spends_full_shield_damage_but_only_deflects_ten_percent_of_health_damage() {
        withJetTarget(HeavyMechTestScene.declared(), Position(100.0, 200.0)) { context ->
            var hit: Observation? = null
            for (q in 0L..80L) {
                val row = context.advance(Step(q, 1.0, "sim-tick"))
                if (row.projectileEvents.any { it.kind == "impact" && it.projectile.sourceUnitId == "jet" }) { hit = row; break }
            }
            val row = assertNotNull(hit)
            val target = row.units.single { it.unitId == "target" }
            assertEquals(2459.5, target.health)
            assertEquals(455f, target.shield?.current)
            assertEquals(40.5, row.projectileEvents.single { it.kind == "impact" && it.projectile.sourceUnitId == "jet" }.damage)
        }
    }

    // Merged from AmphibiousJetDeathTest
    @Test fun a_real_hit_preserves_airborne_height_then_the_corpse_falls_and_settles_by_the_landing_terrain() {
        for (liquid in listOf("water", "lava", "lava-cliff")) WaterTestScene.withMap(liquidProperty = liquid) { map ->
            for (x in listOf(100.0, 500.0)) {
                val base = AmphibiousJetScene.scenario()
                val jet = base.unitDefinitions.getValue("amphibiousJet")
                val shot = ProjectileProfile(600.0, 60.0, 1000.0)
                val weapon = NamedWeaponDefinition("probe", "probe", shot, TurretMount(), 10000.0, 0.0, 360.0, 0.0,
                    null, 1.0, canAttackFlyingUnits = true, canAttackUnderwaterUnits = true, warmup = 300.0)
                val probe = UnitDefinition("probe", "OwnedProbe", 6.0, 6.0, 1, jet.imagePath, 1.0,
                    MovementProfile(MovementType.HOVER, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(),
                    combat = CombatProfile(10000.0, 600.0, 10000.0, 0.0, 360.0, 0.0, shot, null, null, 1.0,
                        namedWeapons = WeaponCatalog(listOf(weapon))))
                val context = AmphibiousJetScene.open(base.copy(map = map,
                    unitDefinitions = base.unitDefinitions + ("probe" to probe),
                    units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(x, 200.0), 90.0),
                        UnitSpawn("gun", "p2", "probe", Position(200.0, 200.0), 270.0)),
                    combatContract = CombatContract(12345, -1, mapOf("jet" to 8L, "gun" to 9L), 10L)))
                try {
                    var q = 0L
                    while (context.observe().units.single { it.unitId == "jet" }.alive && q < 360L)
                        context.advance(Step(q++, 1.0, "sim-tick"))
                    val dead = context.observe().units.single { it.unitId == "jet" }
                    assertFalse(dead.alive)
                    assertTrue(dead.height > 15.0, "Death must preserve the actual altitude for the air-base fall")
                    assertEquals("inactive-unit", assertIs<ActionResult.Rejected>(context.submit(
                        AmphibiousFlightAction("dead-dive", "p1", "jet", false, context.world))).error.code)
                    val next = context.advance(Step(q++, 1.0, "sim-tick")).units.single { it.unitId == "jet" }
                    assertEquals((dead.height.toFloat() - .06f).toDouble(), next.height)
                    assertEquals(.06f, assertNotNull(next.amphibiousJet).sinkSpeed)
                    repeat(400) { context.advance(Step(q++, 1.0, "sim-tick")) }
                    val settled = context.observe().units.single { it.unitId == "jet" }
                    if (x < 400.0) assertEquals(0.0, settled.height)
                    else assertTrue(settled.height < -10.0, "Native air sinking retains its final step past -10 on $liquid")
                    repeat(10) { context.advance(Step(q++, 1.0, "sim-tick")) }
                    assertEquals(settled, context.observe().units.single { it.unitId == "jet" })
                } finally { context.close() }
            }
        }
    }

    // Merged from AmphibiousJetLightningTest
    @Test fun lightning_hits_on_the_launch_update_once_and_keeps_its_visible_lifetime() {
        withJetTarget { context ->
            var hit: Observation? = null
            for (q in 0L..80L) {
                val row = context.advance(Step(q, 1.0, "sim-tick"))
                if (row.projectileEvents.any { it.kind == "born" }) { hit = row; break }
            }
            val first = assertNotNull(hit)
            val born = first.projectileEvents.single { it.kind == "born" }.projectile
            assertEquals("left", born.sourceWeaponName)
            assertEquals(955.0, first.units.single { it.unitId == "target" }.health,
                "Instant lightning must hit on its launch update, before ordinary flight could reach this target")
            assertEquals(45.0, first.projectileEvents.single { it.kind == "impact" }.damage)
            val retained = first.projectiles.single { it.objectId == born.objectId }
            assertEquals(LightningSegment(Position(580.0, 200.0), 0.0), retained.lightning)
            assertEquals(247, retained.appearance.red)
            assertEquals(212, retained.appearance.green)
            assertEquals(129, retained.appearance.blue)
            val publicShot = context.observePlayer(context.world, "p1").projectiles.single()
            assertEquals(retained.lightning, publicShot.lightning)
            assertEquals(retained.lightning, context.observePlayer(context.world, "p1").projectileEvents.single { it.kind == "impact" }.lightning)
            assertEquals(born.position, retained.position)
            assertEquals(9.0, retained.remainingLife)
            assertEquals(.2f, first.soundTriggers.single().volume)
            for (q in first.stepIndex + 1..first.stepIndex + 9) {
                val row = context.advance(Step(q, 1.0, "sim-tick"))
                assertTrue(row.projectileEvents.none { it.kind == "impact" && it.projectile.objectId == born.objectId })
                assertEquals(955.0, row.units.single { it.unitId == "target" }.health)
            }
            assertTrue(context.observe().projectiles.none { it.objectId == born.objectId })
        }
    }

    // Merged from AmphibiousJetLightningVisibilityTest
    @Test fun a_visible_lightning_origin_cannot_publish_the_hidden_endpoint() = withJetTarget(transform = { base ->
        val jet = base.unitDefinitions.getValue("amphibiousJet")
        val witness = UnitDefinition("witness", "OwnedWitness", 1.0, 1.0, 1, jet.imagePath, 1.0,
            MovementProfile(MovementType.HOVER, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(), 1,
            durability = DurabilityProfile(1000.0, null))
        base.copy(unitDefinitions = base.unitDefinitions + ("witness" to witness),
            players = base.players.map { if (it.playerId == "p1") it.copy(teamId = "friends") else it } +
                Player("p3", PlayerControl.NONE, "friends"),
            units = base.units + UnitSpawn("witness", "p3", "witness", Position(500.0, 200.0), 0.0),
            combatContract = CombatContract(12345, -1, mapOf("jet" to 8L, "target" to 9L, "witness" to 10L), 11L),
            economyContract = EconomyContract(mapOf("p1" to 10000L, "p2" to 0L, "p3" to 0L)),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false))
    }) { context ->
        var fired = false
        for (q in 0L..60L) {
            val host = context.advance(Step(q, 1.0, "sim-tick"))
            val view = context.observePlayer(context.world, "p3")
            assertTrue(view.units.any { it.unitId == "jet" })
            assertTrue(view.units.none { it.unitId == "target" })
            if (host.projectileEvents.any { it.kind == "born" }) {
                fired = true
                assertTrue(view.projectiles.isEmpty(), "Visible origin must not disclose a hidden target position")
                assertTrue(view.projectileEvents.isEmpty())
                break
            }
        }
        assertTrue(fired)
    }

    // Merged from AmphibiousJetRangeTest
    @Test fun underwater_jet_keeps_its_native_lightning_weapon_profile() {
        val jet = AmphibiousJetScene.scenario().unitDefinitions.getValue("amphibiousJet")
        val unit = MutableUnit("jet", "p1", jet.id, jet, Position(500.0, 200.0), 90.0, height = -8.0)
        assertTrue(UnitLocomotion.isSubmerged(unit))
        val current = assertNotNull(UnitCombat.profile(unit))
        assertEquals(100.0, current.attackRange)
        assertEquals(jet.combat?.projectile, current.projectile)
    }

    @Test fun dive_reduces_actual_weapon_range_before_crossing_the_underwater_threshold() =
        WaterTestScene.withMap { map ->
            val base = AmphibiousJetScene.scenario()
            val jet = base.unitDefinitions.getValue("amphibiousJet")
            val target = UnitDefinition("target", "OwnedTarget", 6.0, 6.0, 1, jet.imagePath, 1.0,
                MovementProfile(MovementType.HOVER, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(),
                durability = DurabilityProfile(1000.0, null))
            val context = AmphibiousJetScene.open(base.copy(map = map,
                unitDefinitions = base.unitDefinitions + ("target" to target),
                units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 90.0),
                    UnitSpawn("target", "p2", "target", Position(650.0, 200.0), 0.0)),
                combatContract = CombatContract(12345, -1, mapOf("jet" to 8L, "target" to 9L), 10L)))
            try {
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("dive", "p1", "jet", false, context.world)))
                repeat(100) { q ->
                    val row = context.advance(Step(q.toLong(), 1.0, "sim-tick"))
                    assertTrue(row.projectileEvents.none { it.kind == "born" }, "150 must be outside water-mode range 100 at $q")
                }
                assertEquals(1000.0, context.observe().units.single { it.unitId == "target" }.health)
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("fly", "p1", "jet", true, context.world)))
                var fired = false
                for (q in 100L..450L) {
                    val before = context.observe().units.single { it.unitId == "jet" }
                    val row = context.advance(Step(q, 1.0, "sim-tick"))
                    if (row.projectileEvents.any { it.kind == "born" }) {
                        assertTrue(before.height >= 0.0, "Fly intent alone cannot grant the AIR range")
                        fired = true
                        break
                    }
                }
                assertTrue(fired, "Returning to AIR range should release both actual side weapons")
            } finally { context.close() }
        }

    // Merged from AmphibiousJetTargetTest
    @Test fun actual_underwater_threshold_selects_water_targets_and_rejects_dry_or_flying_targets() =
        WaterTestScene.withMap { map ->
            val base = AmphibiousJetScene.scenario()
            val jet = base.unitDefinitions.getValue("amphibiousJet")
            val target = UnitDefinition("surface", "OwnedTarget", 6.0, 6.0, 1, jet.imagePath, 1.0,
                MovementProfile(MovementType.HOVER, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(),
                durability = DurabilityProfile(1000.0, null))
            val underwater = UnitDefinition("underwater", "OwnedUnderwaterTarget", 6.0, 6.0, 1, jet.imagePath, 1.0,
                target.movement.copy(type = MovementType.WATER), emptySet(), durability = DurabilityProfile(1000.0, null),
                fixedUnderwaterTarget = FixedUnderwaterTargetProfile())
            val context = AmphibiousJetScene.open(base.copy(map = map,
                unitDefinitions = base.unitDefinitions + mapOf("surface" to target, "underwater" to underwater),
                units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 90.0),
                    UnitSpawn("wet", "p2", "surface", Position(650.0, 200.0), 0.0),
                    UnitSpawn("dry", "p2", "surface", Position(300.0, 200.0), 0.0),
                    UnitSpawn("deep", "p2", "underwater", Position(650.0, 260.0), 0.0, -8.0),
                    UnitSpawn("air", "p2", "amphibiousJet", Position(720.0, 200.0), 0.0)),
                combatContract = CombatContract(12345, -1,
                    mapOf("jet" to 8L, "wet" to 9L, "dry" to 10L, "deep" to 11L, "air" to 12L), 13L)))
            try {
                fun attack(id: String) = context.submit(AttackAction("attack-$id-${context.observe().stepIndex}", "p1", "jet", id, context.world))
                assertEquals("invalid-attack-target", assertIs<ActionResult.Rejected>(attack("deep")).error.code)
                assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("dive", "p1", "jet", false, context.world)))
                assertIs<ActionResult.Accepted>(attack("air"), "Intent alone cannot change attack categories")
                assertIs<ActionResult.Accepted>(context.submit(StopAction("stop", "p1", "jet", context.world)))
                for (q in 0L..300L) context.advance(Step(q, 1.0, "sim-tick"))
                assertTrue(assertNotNull(context.observe().units.single { it.unitId == "jet" }.amphibiousJet).underwater)
                assertEquals("invalid-attack-target", assertIs<ActionResult.Rejected>(attack("air")).error.code)
                assertEquals("invalid-attack-target", assertIs<ActionResult.Rejected>(attack("dry")).error.code)
                assertIs<ActionResult.Accepted>(attack("wet"))
                assertIs<ActionResult.Accepted>(attack("deep"))
            } finally { context.close() }
        }

    // Merged from AmphibiousJetTransactionTest
    @Test fun late_shot_allocation_failure_rolls_back_scheduled_intent_altitude_and_movement_before_a_normal_retry() =
        WaterTestScene.withMap { map ->
            val base = AmphibiousJetScene.scenario()
            val jet = base.unitDefinitions.getValue("amphibiousJet")
            val shot = ProjectileProfile(1.0, 100.0, 2.0)
            val weapon = NamedWeaponDefinition("gun", "probe", shot, TurretMount(), 10000.0, 0.0, 0.0, 0.0,
                null, 1.0, canAttackFlyingUnits = true, canAttackUnderwaterUnits = true)
            val gun = UnitDefinition("gun", "OwnedProbe", 6.0, 6.0, 1, jet.imagePath, 1.0,
                MovementProfile(MovementType.HOVER, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(),
                combat = CombatProfile(1000.0, 200.0, 10000.0, 0.0, 0.0, 0.0, shot, null, null, 1.0,
                    namedWeapons = WeaponCatalog(listOf(weapon, weapon.copy(name = "gun2")))))
            val witness = UnitDefinition("witness", "OwnedWitness", 1.0, 1.0, 1, jet.imagePath, 1.0,
                gun.movement, emptySet(), durability = DurabilityProfile(1000.0, null))
            val input = base.copy(map = map, unitDefinitions = base.unitDefinitions + mapOf("gun" to gun, "witness" to witness),
                players = base.players.map { it.copy(control = PlayerControl.LOCAL) },
                units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", Position(500.0, 200.0), 90.0),
                    UnitSpawn("gun", "p2", "gun", Position(650.0, 200.0), 270.0),
                    UnitSpawn("witness", "p1", "witness", Position(650.0, 300.0), 0.0)),
                combatContract = CombatContract(12345, -1, mapOf("jet" to 8L, "gun" to 9L, "witness" to 10L), Long.MAX_VALUE - 1))
            val contexts = List(2) { AmphibiousJetScene.open(input) }
            try {
                for (context in contexts) {
                    assertIs<ActionResult.Accepted>(context.submit(MoveAction("move", "p1", "jet", Position(550.0, 200.0), context.world)))
                    assertIs<ActionResult.Accepted>(context.submit(AmphibiousFlightAction("dive", "p1", "jet", false, context.world, 0L)))
                }
                val failed = contexts[0]
                val before = failed.observe()
                val player = failed.observePlayer(failed.world, "p1")
                val enemy = failed.observePlayer(failed.world, "p2")
                assertFailsWith<ArithmeticException> { failed.advance(Step(0, 1.0, "sim-tick")) }
                assertSame(before, failed.observe())
                assertSame(player, failed.observePlayer(failed.world, "p1"))
                assertSame(enemy, failed.observePlayer(failed.world, "p2"))
                for (context in contexts) assertIs<ActionResult.Accepted>(context.submit(
                    AttackAction("correct", "p2", "gun", "witness", context.world)))
                for (q in 0L..5L) {
                    val expected = contexts[1].advance(Step(q, 1.0, "sim-tick"))
                    val actual = failed.advance(Step(q, 1.0, "sim-tick"))
                    assertEquals(expected.units, actual.units)
                    assertEquals(expected.combat, actual.combat)
                    assertEquals(expected.events, actual.events)
                    assertEquals(expected.actionResults, actual.actionResults)
                    assertEquals(expected.projectiles, actual.projectiles)
                }
                val moved = failed.observe().units.single { it.unitId == "jet" }
                assertTrue(moved.height < 0.0)
                assertEquals(false, moved.amphibiousJet?.flyingIntent)
                assertTrue(moved.position.x > 500.0)
                val oldWorld = failed.world
                failed.close()
                assertIs<InitResult.Accepted>(failed.reopen(input))
                assertEquals(true, failed.observe().units.single { it.unitId == "jet" }.amphibiousJet?.flyingIntent)
                assertEquals("stale-world", assertIs<ActionResult.Rejected>(failed.submit(
                    AmphibiousFlightAction("stale", "p1", "jet", false, oldWorld))).error.code)
            } finally { contexts.forEach { it.close() } }
        }

    // Merged from AmphibiousJetTurretTest
    @Test fun native_turret_uses_point_three_eight_for_braking_independently_of_point_three_five_acceleration() =
        withJetTarget(targetPosition = Position(500.0, 120.0)) { context ->
            // Fixed native recurrence for a 90-degree turn: eleven .35 ramps, then fifteen steps at 4.
            for (q in 0L..25L) context.advance(Step(q, 1.0, "sim-tick"))
            val body = assertNotNull(context.observe().combat).weapons.single { it.unitId == "jet" && it.weaponName == "body" }
            assertEquals(6.9, assertNotNull(body.turretHeading), 1e-4)
            assertEquals(-4.0, body.angularVelocity, 1e-6)
            val next = context.advance(Step(26, 1.0, "sim-tick"))
            val braking = assertNotNull(next.combat).weapons.single { it.unitId == "jet" && it.weaponName == "body" }
            assertEquals(-3.62, braking.angularVelocity, 1e-6)
            assertEquals(3.28, assertNotNull(braking.turretHeading), 1e-4)
        }
}

internal fun withJetTarget(targetDefinition: UnitDefinition? = null, sourcePosition: Position = Position(500.0, 200.0),
                          targetPosition: Position? = null,
                          transform: (Scenario) -> Scenario = { it },
                          check: (SimulationContext) -> Unit) = WaterTestScene.withMap { map ->
    val base = AmphibiousJetScene.scenario()
    val jet = base.unitDefinitions.getValue("amphibiousJet")
    val target = targetDefinition ?: UnitDefinition("target", "OwnedTarget", 6.0, 6.0, 1, jet.imagePath, 1.0,
        MovementProfile(MovementType.HOVER, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(),
        durability = DurabilityProfile(1000.0, null))
    val context = AmphibiousJetScene.open(transform(base.copy(map = map,
        unitDefinitions = base.unitDefinitions + (target.id to target),
        units = listOf(UnitSpawn("jet", "p1", "amphibiousJet", sourcePosition, 90.0),
            UnitSpawn("target", "p2", target.id, targetPosition ?: Position(sourcePosition.x + 80.0, sourcePosition.y), 0.0)),
        combatContract = CombatContract(12345, -1, mapOf("jet" to 8L, "target" to 9L), 10L))))
    try { check(context) } finally { context.close() }
}

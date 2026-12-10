package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

class AaBeamBehaviorAndCombatTest {
    // Merged from AaBeamAdmissionTest
    @TempDir lateinit var temporary: Path

    @Test fun unqualified_named_energy_or_beam_and_modified_aa_weapons_are_rejected_at_initialization() = WaterTestScene.withMap { map ->
        val aa = AaBeamScene.definition(temporary)
        val combat = aa.combat!!
        val named = combat.namedWeapons!!.ordered.single()
        fun variant(base: UnitDefinition, weapon: CombatProfile, energy: EnergyProfile? = base.energy) =
            UnitDefinition(base.id, base.className, base.radius, base.displayRadius, base.totalFrames,
                base.imagePath, base.imageScale, base.movement, base.retainedUnconsumed,
                combat = weapon, build = base.build, rotor = base.rotor, energy = energy)
        val helicopter = HelicopterCombatScene.unit()
        val hc = helicopter.combat!!
        val hNamed = NamedWeaponDefinition("1", "1", hc.projectile, hc.mount, hc.shootDelay,
            hc.turretSize, hc.turretTurnSpeed, hc.turretTurnAcceleration, hc.turretImagePath, hc.turretImageScale)
        val inputs = listOf(
            variant(helicopter, hc.copy(namedWeapons = WeaponCatalog(listOf(hNamed.copy(energyUsage = .5f))))),
            variant(helicopter, hc.copy(namedWeapons = WeaponCatalog(listOf(hNamed.copy(projectile =
                hc.projectile.copy(beam = combat.projectile.beam, ground = GroundProjectileProfile(10f, 30f, 10f, 0f, 0f))))))),
            variant(aa, combat.copy(namedWeapons = WeaponCatalog(listOf(named.copy(shootDelay = 0.0))))),
            variant(aa, combat.copy(namedWeapons = WeaponCatalog(listOf(named.copy(energyUsage = Float.NaN))))),
            variant(aa, combat.copy(namedWeapons = WeaponCatalog(listOf(named.copy(mount = TurretMount(999.0, 2.0)))))),
            variant(aa, combat.copy(projectile = combat.projectile.copy(retargetOnDeath = true), namedWeapons =
                WeaponCatalog(listOf(named.copy(projectile = combat.projectile.copy(retargetOnDeath = true))))))
        )
        for ((index, definition) in inputs.withIndex()) {
            val base = AaBeamScene.scenario(map, aa, emptyList())
            val result = SimulationContext.initialize(base.copy(unitDefinitions = base.unitDefinitions + (definition.id to definition)))
            if (result is InitResult.Accepted) result.context.close()
            assertIs<InitResult.Rejected>(result, "Unqualified variant $index must be rejected")
        }
    }

    // Merged from AaBeamDamageBoundaryTest

    private fun target(id: String, health: Double, shield: Float? = null): UnitDefinition {
        val heli = HelicopterCombatScene.unit()
        return UnitDefinition(id, "OwnedAirTarget", 1.0, 1.0, 1, heli.imagePath, 1.0,
            heli.movement.copy(flight = FlightProfile(20.0, 0.0, 0.0, 20.0)), emptySet(),
            durability = DurabilityProfile(health, null), rotor = heli.rotor,
            shield = shield?.let { ShieldProfile(it, 0f) })
    }

    @Test fun one_paid_22_damage_hit_consumes_16_point_5_shield_with_the_exact_spill_boundary() = WaterTestScene.withMap { map ->
        val aa = AaBeamScene.definition(temporary)
        for ((shield, expectedHp, expectedShield) in listOf(Triple(1000f,1000.0,983.5f),
            Triple(16.5f,1000.0,0f), Triple(16f,994.0,0f))) {
            val body = target("target", 1000.0, shield)
            val base = AaBeamScene.scenario(map, aa, listOf(
                UnitSpawn("aa", "p1", aa.id, Position(150.0, 150.0), 90.0),
                UnitSpawn("target", "p2", body.id, Position(350.0, 150.0), 270.0)))
            val context = AaBeamScene.open(base.copy(unitDefinitions = base.unitDefinitions + (body.id to body)))
            try {
                var tick = 0L
                var frame = context.observe()
                while (frame.projectileEvents.none { it.kind == "impact" } && tick < 200L)
                    frame = context.advance(Step(tick++, 1.0, "sim-tick"))
                val damaged = frame.units.single { it.unitId == "target" }
                assertEquals(expectedHp, damaged.health)
                assertEquals(expectedShield, damaged.shield!!.current)
                assertEquals(5.51f, frame.units.single { it.unitId == "aa" }.energy!!.current)
            } finally { context.close() }
        }
    }

    @Test fun target_death_does_not_grant_free_damage_and_a_new_paid_target_reuses_the_live_beam() = WaterTestScene.withMap { map ->
        val aa = AaBeamScene.definition(temporary)
        for (hasSecond in listOf(false, true)) {
            val first = target("fragile", 22.0)
            val second = target("durable", 1000.0)
            val spawns = listOf(UnitSpawn("aa", "p1", aa.id, Position(150.0,150.0),90.0),
                UnitSpawn("first", "p2", first.id, Position(350.0,150.0),270.0)) +
                if (hasSecond) listOf(UnitSpawn("second","p2",second.id,Position(370.0,150.0),270.0)) else emptyList()
            val base = AaBeamScene.scenario(map, aa, spawns)
            val context = AaBeamScene.open(base.copy(unitDefinitions = base.unitDefinitions + mapOf(first.id to first, second.id to second)))
            try {
                var tick = 0L
                var frame = context.observe()
                while (frame.projectileEvents.none { it.kind == "born" } && tick < 200L)
                    frame = context.advance(Step(tick++,1.0,"sim-tick"))
                val shot = frame.projectiles.single()
                assertFalse(frame.units.single { it.unitId == "first" }.alive)
                repeat(3) {
                    frame = context.advance(Step(tick++,1.0,"sim-tick"))
                    assertTrue(frame.projectileEvents.none { it.kind == "impact" })
                    if (hasSecond) assertEquals(1000.0,frame.units.single { it.unitId == "second" }.health)
                }
                if (hasSecond) {
                    while (frame.projectileEvents.none { it.kind == "rearmed" } && tick < 240L)
                        frame = context.advance(Step(tick++,1.0,"sim-tick"))
                    val reused = frame.projectiles.single()
                    assertEquals(shot.objectId,reused.objectId)
                    assertEquals("second",reused.targetUnitId)
                    assertEquals(978.0,frame.units.single { it.unitId == "second" }.health)
                    assertTrue(frame.units.single { it.unitId == "aa" }.energy!!.current < 5.51f)
                } else {
                    repeat(15) {
                        frame = context.advance(Step(tick++,1.0,"sim-tick"))
                        assertTrue(frame.projectileEvents.none { it.kind == "impact" || it.kind == "rearmed" })
                    }
                    assertTrue(frame.projectiles.isEmpty())
                }
            } finally { context.close() }
        }
    }

    // Merged from AaBeamDeathTest

    @Test fun real_lethal_air_fire_preserves_height_then_uses_the_custom_slow_fall_branch() = WaterTestScene.withMap { map ->
        val aa = AaBeamScene.definition(temporary)
        for (overWater in listOf(false, true)) for (moving in listOf(false, true)) {
            val x = if (overWater) 480.0 else 100.0
            val spawns = listOf(UnitSpawn("aa", "p1", "aaBeamGunship", Position(x, 150.0), 90.0)) +
                (1..12).map { UnitSpawn("enemy-$it", "p2", "aaBeamGunship", Position(x + 200.0, 150.0), 270.0) }
            val context = AaBeamScene.open(AaBeamScene.scenario(map, aa, spawns))
            try {
                if (moving) assertIs<ActionResult.Accepted>(context.submit(MoveAction("move", "p1", "aa", Position(x + 150.0, 150.0), context.world)))
                var tick = 0L
                while (context.observe().units.single { it.unitId == "aa" }.alive && tick < 500L)
                    context.advance(Step(tick++, 1.0, "sim-tick"))
                val dead = context.observe().units.single { it.unitId == "aa" }
                assertFalse(dead.alive)
                assertTrue(dead.height > 4.0, "A dead gunship must first fall from its actual altitude")
                val next = context.advance(Step(tick++, 1.0, "sim-tick")).units.single { it.unitId == "aa" }
                val gravity = if (moving) .017f else .06f
                assertEquals((dead.height.toFloat() - gravity).toDouble(), next.height)
                if (moving) assertTrue(next.position.x > dead.position.x) else assertEquals(dead.position, next.position)
                repeat(240) { context.advance(Step(tick++, 1.0, "sim-tick")) }
                val landed = context.observe().units.single { it.unitId == "aa" }
                if (overWater) assertTrue(landed.height <= -10.0) else assertEquals(0.0, landed.height)
            } finally { context.close() }
        }
    }

    // Merged from AaBeamEnergyTest

    @Test fun repeated_real_shots_exhaust_energy_then_wait_for_full_recharge_before_resuming() = WaterTestScene.withMap { map ->
        val context = AaBeamScene.open(AaBeamScene.scenario(map, AaBeamScene.definition(temporary), listOf(
            UnitSpawn("aa", "p1", "aaBeamGunship", Position(150.0, 150.0), 90.0),
            UnitSpawn("enemy", "p2", "aaBeamGunship", Position(350.0, 150.0), 270.0))))
        try {
            val firedAt = mutableListOf<Int>()
            repeat(260) { tick ->
                val frame = context.advance(Step(tick.toLong(), 1.0, "sim-tick"))
                if (frame.events.any { it.kind == "projectile-fired" && it.unitId == "aa" }) firedAt += tick
            }
            assertTrue(firedAt.count { it < 100 } in 10..14, "Shot ticks: $firedAt")
            assertTrue(firedAt.zipWithNext().any { (a, b) -> b - a > 100 }, "No full recharge gap: $firedAt")
            assertTrue(firedAt.any { it > 180 }, "Firing must resume after recharge: $firedAt")
        } finally { context.close() }
    }

    @Test fun low_energy_locks_before_zero_and_only_a_full_recharge_unlocks_the_next_paid_shot() = WaterTestScene.withMap { map ->
        val scene = AaBeamScene.scenario(map, AaBeamScene.definition(temporary), listOf(
            UnitSpawn("aa", "p1", "aaBeamGunship", Position(150.0, 150.0), 90.0),
            UnitSpawn("enemy", "p2", "aaBeamGunship", Position(350.0, 150.0), 270.0)))
        val context = AaBeamScene.open(scene)
        try {
            var tick = 0L
            var shots = 0
            var state = context.observe().units.single { it.unitId == "aa" }.energy!!
            while (!state.recharging && tick < 300L) {
                val frame = context.advance(Step(tick++, 1.0, "sim-tick"))
                shots += frame.events.count { it.kind == "projectile-fired" && it.unitId == "aa" }
                state = frame.units.single { it.unitId == "aa" }.energy!!
            }
            assertEquals(13, shots)
            assertTrue(state.recharging)
            assertEquals(.15f, state.current, .00001f)
            var previous = state
            while (state.recharging && tick < 500L) {
                val frame = context.advance(Step(tick++, 1.0, "sim-tick"))
                assertTrue(frame.events.none { it.kind == "projectile-fired" && it.unitId == "aa" })
                state = frame.units.single { it.unitId == "aa" }.energy!!
                assertEquals(minOf(6f, previous.current + .05f), state.current)
                previous = state
            }
            assertEquals(EnergyObservation(6f, 6f, false), state)
            val resumed = context.advance(Step(tick, 1.0, "sim-tick"))
            assertTrue(resumed.events.any { it.kind == "projectile-fired" && it.unitId == "aa" })
            assertEquals(5.51f, resumed.units.single { it.unitId == "aa" }.energy!!.current)
            context.close()
            assertIs<InitResult.Accepted>(context.reopen(scene))
            assertEquals(EnergyObservation(6f, 6f, false), context.observe().units.single { it.unitId == "aa" }.energy)
            assertTrue(context.observe().projectiles.isEmpty())
        } finally { context.close() }
    }

    @Test fun first_beam_allocation_failure_rolls_back_observations_and_reopen_resets_history() = WaterTestScene.withMap { map ->
        val base = AaBeamScene.scenario(map, AaBeamScene.definition(temporary), listOf(
            UnitSpawn("aa", "p1", "aaBeamGunship", Position(150.0, 150.0), 90.0),
            UnitSpawn("enemy", "p2", "aaBeamGunship", Position(350.0, 150.0), 270.0)))
        val context = AaBeamScene.open(base.copy(combatContract = base.combatContract!!.copy(nextObjectId = Long.MAX_VALUE - 1)))
        try {
            var tick = 0L
            var failed = false
            while (!failed && tick < 200L) {
                val before = context.observe()
                val player = context.observePlayer(context.world, "p1")
                try { context.advance(Step(tick, 1.0, "sim-tick")); tick++ }
                catch (overflow: ArithmeticException) {
                    failed = true
                    assertSame(before, context.observe())
                    assertSame(player, context.observePlayer(context.world, "p1"))
                    assertEquals(EnergyObservation(6f, 6f, false), before.units.single { it.unitId == "aa" }.energy)
                    assertEquals(listOf("enemy"), before.projectiles.map { it.sourceUnitId })
                    assertFailsWith<ArithmeticException> { context.advance(Step(tick, 1.0, "sim-tick")) }
                    assertSame(before, context.observe())
                }
            }
            assertTrue(failed)
            context.close()
            assertIs<InitResult.Accepted>(context.reopen(base))
            assertEquals(0L, context.observe().stepIndex)
            assertTrue(context.observePlayer(context.world, "p1").projectiles.isEmpty())
        } finally { context.close() }
    }

    @Test fun allocation_failure_on_the_locking_shot_restores_energy_lock_and_both_observations() = WaterTestScene.withMap { map ->
        val base = AaBeamScene.scenario(map, AaBeamScene.definition(temporary), listOf(
            UnitSpawn("aa", "p1", "aaBeamGunship", Position(150.0, 150.0), 90.0),
            UnitSpawn("enemy", "p2", "aaBeamGunship", Position(350.0, 150.0), 270.0),
            UnitSpawn("zz", "p1", "aaBeamGunship", Position(69.999, 150.0), 90.0)))
        val reference = AaBeamScene.open(base)
        var lockTick = -1L
        try {
            var shots = 0
            for (tick in 0L..200L) {
                val frame = reference.advance(Step(tick, 1.0, "sim-tick"))
                shots += frame.events.count { it.kind == "projectile-fired" && it.unitId == "aa" }
                if (frame.units.single { it.unitId == "aa" }.energy!!.recharging) {
                    assertEquals(13, shots)
                    lockTick = tick
                    break
                }
            }
            assertTrue(lockTick >= 0L)
        } finally { reference.close() }
        fun approach(context: SimulationContext) {
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("approach", "p1", "zz",
                Position(100.0, 150.0), context.world)))
        }
        // The third gunship enters range on the locking step, after aa has paid
        // and reused its beam. Only its first beam needs a new object ID.
        val healthy = AaBeamScene.open(base)
        try {
            for (tick in 0L..lockTick) {
                if (tick == lockTick - 1L) approach(healthy)
                val frame = healthy.advance(Step(tick, 1.0, "sim-tick"))
                if (tick < lockTick) assertTrue(frame.events.none { it.kind == "projectile-fired" && it.unitId == "zz" })
                else {
                    assertTrue(frame.units.single { it.unitId == "aa" }.energy!!.recharging)
                    assertEquals(.15f, frame.units.single { it.unitId == "aa" }.energy!!.current, .00001f)
                    assertTrue(frame.events.any { it.kind == "projectile-fired" && it.unitId == "aa" })
                    assertTrue(frame.projectileEvents.any { it.kind == "born" && it.projectile.sourceUnitId == "zz" })
                }
            }
        } finally { healthy.close() }
        val limited = base.copy(combatContract = base.combatContract!!.copy(nextObjectId = Long.MAX_VALUE - 2))
        val context = AaBeamScene.open(limited)
        try {
            for (tick in 0L until lockTick) {
                if (tick == lockTick - 1L) approach(context)
                context.advance(Step(tick, 1.0, "sim-tick"))
            }
            val before = context.observe()
            val player = context.observePlayer(context.world, "p1")
            val energy = before.units.single { it.unitId == "aa" }.energy!!
            assertFalse(energy.recharging)
            assertTrue(energy.current in .5f..1f)
            assertEquals(setOf("aa", "enemy"), before.projectiles.map { it.sourceUnitId }.toSet())
            repeat(2) {
                assertFailsWith<ArithmeticException> { context.advance(Step(lockTick, 1.0, "sim-tick")) }
                assertSame(before, context.observe())
                assertSame(player, context.observePlayer(context.world, "p1"))
                assertEquals(energy, context.observe().units.single { it.unitId == "aa" }.energy)
            }
            context.close()
            assertIs<InitResult.Accepted>(context.reopen(base))
            assertEquals(EnergyObservation(6f, 6f, false), context.observe().units.single { it.unitId == "aa" }.energy)
            assertTrue(context.observe().projectiles.isEmpty())
            assertTrue(context.observePlayer(context.world, "p1").projectiles.isEmpty())
        } finally { context.close() }
    }

    // Merged from AaBeamFlightTest

    @Test fun the_rotorless_aa_gunship_takes_off_and_remains_airborne_after_stop() = WaterTestScene.withMap { map ->
        val context = AaBeamScene.open(AaBeamScene.scenario(map, AaBeamScene.definition(temporary), listOf(
            UnitSpawn("aa", "p1", "aaBeamGunship", Position(200.0, 150.0), 90.0))))
        try {
            assertEquals(0.0, context.observe().units.single().height)
            repeat(200) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            assertTrue(context.observe().units.single().height in 34.0..36.0)
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("move", "p1", "aa", Position(300.0, 150.0), context.world)))
            repeat(30) { context.advance(Step(it + 200L, 1.0, "sim-tick")) }
            assertTrue(context.observe().units.single().position.x > 200.0)
            assertIs<ActionResult.Accepted>(context.submit(StopAction("stop", "p1", "aa", context.world)))
            repeat(100) { context.advance(Step(it + 230L, 1.0, "sim-tick")) }
            assertTrue(context.observe().units.single().height in 34.0..36.0)
        } finally { context.close() }
    }

    // Merged from AaBeamLifecycleTest

    @Test fun a_visible_origin_cannot_disclose_a_hidden_beam_endpoint_or_event() = WaterTestScene.withMap { map ->
        val aa = AaBeamScene.definition(temporary)
        val witness = UnitDefinition("witness", "OwnedWitness", 1.0, 1.0, 1, aa.imagePath, 1.0,
            MovementProfile(MovementType.HOVER, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(), 1,
            durability = DurabilityProfile(1000.0, null))
        val base = AaBeamScene.scenario(map, aa, listOf(
            UnitSpawn("aa", "p1", aa.id, Position(150.0, 150.0), 90.0),
            UnitSpawn("enemy", "p2", aa.id, Position(350.0, 150.0), 270.0),
            UnitSpawn("witness", "p3", "witness", Position(150.0, 150.0), 0.0)))
        val context = AaBeamScene.open(base.copy(unitDefinitions = base.unitDefinitions + (witness.id to witness),
            players = base.players.map { if (it.playerId == "p1") it.copy(teamId = "friends") else it } +
                Player("p3", PlayerControl.NONE, "friends"),
            economyContract = EconomyContract(mapOf("p1" to 10000L, "p2" to 0L, "p3" to 0L)),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false)))
        try {
            var fired = false
            for (tick in 0L..180L) {
                val host = context.advance(Step(tick, 1.0, "sim-tick"))
                val view = context.observePlayer(context.world, "p3")
                assertTrue(view.units.any { it.unitId == "aa" })
                assertTrue(view.units.none { it.unitId == "enemy" })
                assertTrue(view.projectiles.isEmpty())
                assertTrue(view.projectileEvents.isEmpty())
                fired = fired || host.projectileEvents.any { it.kind == "born" }
            }
            assertTrue(fired)
        } finally { context.close() }
    }

    @Test fun authored_beam_resources_follow_the_current_public_source_visibility() = WaterTestScene.withMap { map ->
        val root = AfterburnContentFixture.write(temporary, "json")
        for (name in listOf("aa.json", "afterburn.json")) {
            val path = root.resolve(name)
            Files.writeString(path, Files.readString(path)
                .replace("aaBeamGunship_afterburn", "escort_boosted").replace("aaBeamGunship", "escort"))
        }
        val definitions = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root)).value.units
        val spawns = listOf(UnitSpawn("aa", "p1", "escort", Position(150.0, 150.0), 90.0),
            UnitSpawn("enemy", "p2", "escort", Position(350.0, 150.0), 270.0))
        val base = AaBeamScene.scenario(map, definitions.getValue("escort"), spawns)
        val scenario = base.copy(unitDefinitions = definitions)
        val context = AaBeamScene.open(scenario)
        try {
            var host = context.observe()
            for (tick in 0L..200L) {
                host = context.advance(Step(tick, 1.0, "sim-tick"))
                if (host.projectileEvents.any { it.kind == "born" && it.projectile.sourceUnitId == "aa" }) break
            }
            val beam = assertNotNull(host.projectiles.single { it.sourceUnitId == "aa" }.beam)
            assertEquals("escort", beam.resourceUnitType)
            val projector = PlayerObservationProjector(context.world, scenario, "p2")
            fun inspect(vision: VisionSnapshot?) = projector.observe(
                PlayerObservationFrame(host, null, vision, null, 0, true, emptyMap(), emptyMap()))
            val disclosed = inspect(null)
            val active = disclosed.projectiles.single { it.beam?.visibleSourceUnitId == "aa" }
            assertEquals("escort", active.beam?.resourceUnitType)
            assertEquals("escort", disclosed.projectileEvents.first { it.sourceUnitId == "aa" }.beam?.resourceUnitType)

            fun cell(p: Position) = VisionCell((p.x / map.tileWidth).toInt(), (p.y / map.tileHeight).toInt())
            val shown = listOf(cell(active.position), cell(beam.end))
            val origin = cell(host.units.single { it.unitId == "aa" }.position)
            val inBoundsBeam = host.projectiles.single { it.sourceUnitId == "aa" }.copy(alwaysVisibleInFog = true)
            val visible = shown.filter { it != origin }.toSet() + cell(beam.end)
            assertFalse(origin in visible)
            val snapshot = VisionSnapshot(host.worldId, "p2", 1, visible.toList(), visible.toList())
            val withVisibleGeometry = Observation(host.sampleId, host.worldId, host.scenarioId, host.stepIndex,
                host.simulationTime, host.units, emptyList(), emptyList(), listOf(inBoundsBeam),
                projectileEvents = listOf(ProjectileEventObservation("born", inBoundsBeam)))
            val hidden = projector.observe(
                PlayerObservationFrame(withVisibleGeometry, null, snapshot, null, 0, true, emptyMap(), emptyMap()))
            assertTrue(hidden.units.none { it.unitId == "aa" })
            assertNotNull(hidden.projectiles.single().beam).let {
                assertNull(it.visibleSourceUnitId)
                assertNull(it.resourceUnitType)
            }
            assertNull(hidden.projectileEvents.single().sourceUnitId)
            assertNull(assertNotNull(hidden.projectileEvents.single().beam).resourceUnitType)
        } finally { context.close() }
    }

    @Test fun a_cached_beam_tracks_its_moving_muzzle_expires_during_recharge_and_is_newly_allocated_afterward() = WaterTestScene.withMap { map ->
        val aa = AaBeamScene.definition(temporary)
        val context = AaBeamScene.open(AaBeamScene.scenario(map, aa, listOf(
            UnitSpawn("aa", "p1", aa.id, Position(150.0, 150.0), 90.0),
            UnitSpawn("enemy", "p2", aa.id, Position(350.0, 150.0), 270.0))))
        try {
            var tick = 0L
            var frame = context.observe()
            while (frame.projectiles.none { it.sourceUnitId == "aa" } && tick < 200L)
                frame = context.advance(Step(tick++, 1.0, "sim-tick"))
            val first = frame.projectiles.single { it.sourceUnitId == "aa" }
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("move", "p1", "aa", Position(180.0, 170.0), context.world)))
            repeat(10) {
                frame = context.advance(Step(tick++, 1.0, "sim-tick"))
                val beam = frame.projectiles.single { it.sourceUnitId == "aa" }
                assertEquals(first.objectId, beam.objectId)
                assertEquals(frame.combat!!.weapons.single { it.unitId == "aa" }.muzzle, beam.position)
                assertEquals(frame.units.single { it.unitId == "aa" }.height, beam.height)
            }
            assertNotEquals(first.position, frame.projectiles.single { it.sourceUnitId == "aa" }.position)
            while (frame.units.single { it.unitId == "aa" }.energy!!.recharging.not() && tick < 300L)
                frame = context.advance(Step(tick++, 1.0, "sim-tick"))
            assertTrue(frame.units.single { it.unitId == "aa" }.energy!!.recharging)
            repeat(15) { frame = context.advance(Step(tick++, 1.0, "sim-tick")) }
            assertTrue(frame.projectiles.none { it.sourceUnitId == "aa" })
            while (frame.projectiles.none { it.sourceUnitId == "aa" } && tick < 500L)
                frame = context.advance(Step(tick++, 1.0, "sim-tick"))
            assertNotEquals(first.objectId, frame.projectiles.single { it.sourceUnitId == "aa" }.objectId)
            assertTrue(frame.projectileEvents.any { it.kind == "born" && it.projectile.sourceUnitId == "aa" })
        } finally { context.close() }
    }

    // Merged from AaBeamProductionTest

    @Test fun three_formats_build_and_upgrade_a_paid_factory_before_producing_the_6000_credit_gunship() {
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        for (format in listOf("ini", "json", "hjson")) {
            val source = fixtures.resolve("amphibious-production/$format/production-package")
            val root = temporary.resolve("factory-$format")
            Files.walk(source).use { paths -> paths.forEach { path ->
                val target = root.resolve(source.relativize(path))
                if (Files.isDirectory(path)) Files.createDirectories(target) else Files.copy(path, target)
            } }
            val factoryInput = root.resolve("units/airFactoryT2.$format")
            val original = Files.readString(factoryInput)
            val modified = original.replace("helicopter,amphibiousJet", "aaBeamGunship")
            assertNotEquals(original, modified)
            Files.writeString(factoryInput, modified)
            val loaded = ContentLoader.loadContentPacks(listOf(root, AaBeamContentFixture.write(temporary.resolve("aa-$format"), format)))
            val content = assertIs<ContentResult.Success<LoadedContentSet>>(loaded, loaded.toString()).value
            val context = AaBeamScene.open(AmphibiousJetScene.scenario(format).copy(unitDefinitions = content.units))
            try {
                var step = 0L
                fun until(predicate: (Observation) -> Boolean) {
                    while (!predicate(context.observe()) && step < 10000L) context.advance(Step(step++, 1.0, "sim-tick"))
                    assertTrue(predicate(context.observe()), "$format stopped at $step")
                }
                val factory = "constructed:p1:${"a".repeat(32)}"
                assertIs<ActionResult.Accepted>(context.submit(BuildAction("build", "p1", "worker", "airFactory",
                    Position(270.0, 150.0), "a".repeat(32), context.world)))
                until { it.units.any { unit -> unit.unitId == factory && unit.constructionProgress == 1f } }
                assertEquals(9000L, context.observePlayer(context.world, "p1").balance)
                assertIs<ActionResult.Rejected>(context.submit(ProduceAction("early", "p1", factory, "aaBeamGunship", "b".repeat(32), context.world)))
                assertEquals(9000L, context.observePlayer(context.world, "p1").balance)
                assertIs<ActionResult.Accepted>(context.submit(UpgradeAction("upgrade", "p1", factory, "upgrade_t2", context.world)))
                assertEquals(7500L, context.observePlayer(context.world, "p1").balance)
                until { it.units.any { unit -> unit.unitId == factory && unit.typeId == "airFactoryT2" } }
                assertIs<ActionResult.Accepted>(context.submit(ProduceAction("produce", "p1", factory, "aaBeamGunship", "c".repeat(32), context.world)))
                assertEquals(1500L, context.observePlayer(context.world, "p1").balance)
                val id = "produced:p1:${"c".repeat(32)}"
                until { it.units.any { unit -> unit.unitId == id } }
                val birth = context.observe().units.single { it.unitId == id }
                assertEquals(2500.0, birth.health)
                assertEquals(Position(270.0, 155.0), birth.position)
                assertEquals(0.0, birth.height)
                assertEquals(EnergyObservation(6f, 6f, false), birth.energy)
                assertEquals(UnitTaskKind.MOVE, birth.tasks.single().kind)
                assertIs<ActionResult.Accepted>(context.submit(UnitAction("burn", "p1", id, "afterBurn", context.world)))
                val converted = context.advance(Step(step++, 1.0, "sim-tick")).units.single { it.unitId == id }
                assertEquals("aaBeamGunship_afterburn", converted.typeId)
                assertEquals(2500.0, converted.health)
                assertEquals(1500L, context.observePlayer(context.world, "p1").balance)
                assertTrue(converted.tasks.any { it.actionId == birth.tasks.single().actionId })
                assertIs<ActionResult.Accepted>(context.submit(UnitAction("cancel-burn", "p1", id, "cancelBurn", context.world)))
                assertEquals("aaBeamGunship", context.advance(Step(step++, 1.0, "sim-tick")).units.single { it.unitId == id }.typeId)
            } finally { context.close() }
        }
    }

    // Merged from AaBeamProjectileTest

    @Test fun one_instant_beam_remains_visible_without_free_damage_and_is_rearmed_by_the_next_paid_shot() = WaterTestScene.withMap { map ->
        val context = AaBeamScene.open(AaBeamScene.scenario(map, AaBeamScene.definition(temporary), listOf(
            UnitSpawn("aa", "p1", "aaBeamGunship", Position(150.0, 150.0), 90.0),
            UnitSpawn("enemy", "p2", "aaBeamGunship", Position(350.0, 150.0), 270.0))))
        try {
            var tick = 0L
            var frame = context.observe()
            while (frame.projectileEvents.none { it.kind == "born" && it.projectile.sourceUnitId == "aa" } && tick < 200L)
                frame = context.advance(Step(tick++, 1.0, "sim-tick"))
            val first = frame.projectiles.single { it.sourceUnitId == "aa" }
            assertEquals("AA_BEAM", first.appearance.name)
            val endpoint = assertNotNull(first.beam)
            assertEquals(frame.units.single { it.unitId == "enemy" }.height, endpoint.endHeight)
            assertTrue(kotlin.math.abs(endpoint.end.x - 350.0) <= 8.8)
            assertTrue(kotlin.math.abs(endpoint.end.y - 150.0) <= 8.8)
            val player = context.observePlayer(context.world, "p1")
            assertNotNull(player.projectiles.single { it.appearance.name == "AA_BEAM" && it.position == first.position }.beam)
            assertEquals(2478.0, frame.units.single { it.unitId == "enemy" }.health)
            assertEquals(14.0, first.remainingLife)
            assertEquals(5.51f, frame.units.single { it.unitId == "aa" }.energy!!.current)
            repeat(3) {
                frame = context.advance(Step(tick++, 1.0, "sim-tick"))
                assertEquals(2478.0, frame.units.single { it.unitId == "enemy" }.health)
                assertEquals(first.objectId, frame.projectiles.single { it.sourceUnitId == "aa" }.objectId)
                assertTrue(frame.projectileEvents.none { it.kind == "impact" && it.projectile.sourceUnitId == "aa" })
            }
            while (frame.projectileEvents.none { it.kind == "rearmed" && it.projectile.sourceUnitId == "aa" } && tick < 220L)
                frame = context.advance(Step(tick++, 1.0, "sim-tick"))
            val next = frame.projectiles.single { it.sourceUnitId == "aa" }
            assertEquals(first.objectId, next.objectId)
            assertEquals(2456.0, frame.units.single { it.unitId == "enemy" }.health)
            assertEquals(14.0, next.remainingLife)
            assertTrue(next.age > first.age, "Reuse must not reset the whole object")
        } finally { context.close() }
    }

    @Test fun the_radius_sweep_moves_the_display_endpoint_and_is_used_by_the_next_turret_aim() = WaterTestScene.withMap { map ->
        val context = AaBeamScene.open(AaBeamScene.scenario(map, AaBeamScene.definition(temporary), listOf(
            UnitSpawn("aa", "p1", "aaBeamGunship", Position(150.0, 150.0), 90.0),
            UnitSpawn("enemy", "p2", "aaBeamGunship", Position(350.0, 150.0), 270.0))))
        try {
            var tick = 0L
            var frame = context.observe()
            while (frame.projectiles.none { it.sourceUnitId == "aa" } && tick < 200L)
                frame = context.advance(Step(tick++, 1.0, "sim-tick"))
            val first = frame.projectiles.single { it.sourceUnitId == "aa" }
            assertNotEquals(Position(0.0, 0.0), first.offset, "The qualified radius sweep must reach the display")
            val next = context.advance(Step(tick, 1.0, "sim-tick"))
            val shot = next.projectiles.single { it.sourceUnitId == "aa" }
            assertNotEquals(first.beam!!.end, shot.beam!!.end)
            assertEquals(first.offset, next.combat!!.weapons.single { it.unitId == "aa" }.offset,
                "alsoChangeTurretAim consumes the preceding cached beam offset")
            assertEquals(2478.0, next.units.single { it.unitId == "enemy" }.health)
        } finally { context.close() }
    }

    // Merged from AaBeamTargetTest

    @Test fun the_units_air_only_envelope_rejects_ground_even_though_its_turret_allows_land() = WaterTestScene.withMap { map ->
        val context = AaBeamScene.open(AaBeamScene.scenario(map, AaBeamScene.definition(temporary), listOf(
            UnitSpawn("aa", "p1", "aaBeamGunship", Position(150.0, 150.0), 90.0),
            UnitSpawn("ground", "p2", "builder", Position(350.0, 150.0), 0.0))))
        try {
            assertIs<ActionResult.Rejected>(context.submit(AttackAction("attack-ground", "p1", "aa", "ground", context.world)))
            repeat(100) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            assertEquals(170.0, context.observe().units.single { it.unitId == "ground" }.health)
            assertEquals(6f, context.observe().units.single { it.unitId == "aa" }.energy!!.current)
        } finally { context.close() }
    }
}

internal object AaBeamScene {
    fun definition(root: Path, format: String = "json"): UnitDefinition =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(
            AaBeamContentFixture.write(root, format))).value.units.getValue("aaBeamGunship")

    fun scenario(map: MapDefinition, aa: UnitDefinition, spawns: List<UnitSpawn>): Scenario =
        LandingCraftScene.scenario(map, spawns = spawns).let { base ->
            val pack = assertIs<ContentResult.Success<LoadedContentPack>>(
                ContentLoader.loadContentPack(aa.imagePath.parent)).value
            base.copy(scenarioId = "aa-beam", unitDefinitions = base.unitDefinitions + pack.units + (aa.id to aa))
        }

    fun open(input: Scenario): SimulationContext {
        val result = SimulationContext.initialize(input)
        return assertIs<InitResult.Accepted>(result, result.toString()).context
    }
}

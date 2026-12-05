package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.navigation.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.*

class LandingCraftAdmissionAndLifecycleTest {
    // Merged from LandingCraftAdmissionTest
    @Test fun foreign_building_water_air_carrier_and_already_carried_candidates_never_partially_enter_the_manifest() = WaterTestScene.withMap { map ->
        val input = LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("craft", "p1", "hovercraft", Position(390.0, 150.0), 90.0),
            UnitSpawn("other-craft", "p1", "hovercraft", Position(380.0, 150.0), 90.0),
            UnitSpawn("factory", "p1", "seaFactory", Position(510.0, 250.0), 0.0),
            UnitSpawn("air", "p1", "helicopter", Position(380.0, 180.0), 90.0),
            UnitSpawn("water", "p1", "attackSubmarine", Position(410.0, 180.0), 90.0),
            UnitSpawn("foreign", "p2", "builder", Position(380.0, 150.0), 90.0),
            UnitSpawn("extra", "p1", "builder", Position(380.0, 150.0), 90.0),
            UnitSpawn("worker", "p1", "builder", Position(380.0, 150.0), 90.0)))
        val context = LandingCraftScene.open(input)
        try {
            for (id in listOf("craft", "other-craft", "factory", "air", "water", "foreign")) {
                assertIs<ActionResult.Rejected>(context.submit(LoadAction("invalid-$id", "p1", "craft", id, LoadDirection.UP, context.world)), id)
                assertEquals(emptyList(), context.observe().units.single { it.unitId == "craft" }.transport!!.passengerIds, id)
                assertNull(context.observe().units.single { it.unitId == id }.carriedBy, id)
            }
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("valid", "p1", "worker", "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Rejected>(context.submit(LoadAction("again", "p1", "other-craft", "worker", LoadDirection.UP, context.world)))
            assertEquals(listOf("worker"), context.observe().units.single { it.unitId == "craft" }.transport!!.passengerIds)
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("unload", "p1", "craft", true, context.world)))
            assertIs<ActionResult.Rejected>(context.submit(LoadAction("while-unloading", "p1", "craft", "foreign", LoadDirection.UP, context.world)))
            val blocked = assertIs<ActionResult.Rejected>(context.submit(LoadAction("legal-while-unloading", "p1", "craft", "extra", LoadDirection.UP, context.world)))
            assertEquals("transport-unloading", blocked.error.code)
            assertEquals(listOf("worker"), context.observe().units.single { it.unitId == "craft" }.transport!!.passengerIds)
        } finally { context.close() }
    }

    // Merged from LandingCraftCapacityTest
    @Test fun declared_three_slot_passenger_and_one_worker_fill_four_slots_without_four_people() = WaterTestScene.withMap { map ->
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        for (format in listOf("ini", "json", "hjson")) {
            val source = fixtures.resolve("transport-production/$format/production-package")
            val root = Files.createTempDirectory("reforge-transport-slots-").toAbsolutePath().normalize()
            try {
                Files.walk(source).use { paths -> paths.forEach {
                    val target = root.resolve(source.relativize(it))
                    if (Files.isDirectory(it)) Files.createDirectories(target) else Files.copy(it, target)
                } }
                val file = root.resolve("units/land/tank.$format")
                val text = Files.readString(file)
                Files.writeString(file, if (format == "ini") text.replace("[core]", "[core]\ntransportSlotsNeeded: 3")
                    else text.replace("\"core\": {", "\"core\": {\n    \"transportSlotsNeeded\": 3,"))
                val load = ContentLoader.loadContentPack(root)
                val content = assertIs<ContentResult.Success<LoadedContentPack>>(load, load.toString()).value
                assertEquals(3, content.units.getValue("c_tank").transportSlots)
                assertTrue("transportSlotsNeeded" !in content.units.getValue("c_tank").retainedUnconsumed)
                val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
                    UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0),
                    UnitSpawn("tank", "p1", "c_tank", Position(200.0, 150.0), 90.0),
                    UnitSpawn("worker", "p1", "builder", Position(200.0, 150.0), 90.0),
                    UnitSpawn("extra", "p1", "builder", Position(200.0, 150.0), 90.0)))
                    .copy(unitDefinitions = content.units))
                try {
                    for (id in listOf("tank", "worker")) assertIs<ActionResult.Accepted>(context.submit(
                        LoadAction("load-$id", "p1", id, "craft", LoadDirection.INTO, context.world)))
                    val full = context.observe().units.single { it.unitId == "craft" }.transport!!
                    assertEquals(2, full.passengerCount)
                    assertEquals(4, full.occupiedSlots)
                    assertEquals("transport-full", assertIs<ActionResult.Rejected>(context.submit(
                        LoadAction("full", "p1", "extra", "craft", LoadDirection.INTO, context.world))).error.code)
                    assertNull(context.observe().units.single { it.unitId == "extra" }.carriedBy)
                    assertEquals(full, context.observe().units.single { it.unitId == "craft" }.transport)
                } finally { context.close() }
            } finally {
                require(root.parent == Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize())
                Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            }
        }
    }

    // Merged from LandingCraftDeathTest
    @Test fun carrier_combat_death_releases_negative_health_passengers_then_their_normal_update_processes_death() = WaterTestScene.withMap { map ->
        val base = LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("a-passenger", "p1", "builder", Position(200.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0),
            UnitSpawn("shooter", "p2", "c_tank", Position(290.0, 150.0), 270.0)))
        val original = base.unitDefinitions.getValue("c_tank")
        // Fixed host input, before initialization. Damage is delivered through the public combat lifecycle.
        val shooter = UnitDefinition(original.id, original.className, original.radius, original.displayRadius,
            original.totalFrames, original.imagePath, original.imageScale, original.movement, original.retainedUnconsumed,
            original.fogOfWarSightRange, original.combat!!.let {
                it.copy(shootDelay = 100000.0, projectile = it.projectile.copy(directDamage = 500.0)) })
        val context = LandingCraftScene.open(base.copy(unitDefinitions = base.unitDefinitions + ("c_tank" to shooter)))
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("load", "p1", "a-passenger", "craft", LoadDirection.INTO, context.world)))
            var step = 0L
            while (context.observe().units.single { it.unitId == "craft" }.alive && step < 300L)
                context.advance(Step(step++, 1.0, "sim-tick"))
            val dead = context.observe()
            assertFalse(dead.units.single { it.unitId == "craft" }.alive)
            val released = dead.units.single { it.unitId == "a-passenger" }
            assertNull(released.carriedBy)
            assertEquals(-1.0, released.health)
            assertEquals(0, dead.units.single { it.unitId == "craft" }.transport!!.passengerCount)
            assertTrue(released.position.x < 190.0)
            val following = context.advance(Step(step++, 1.0, "sim-tick"))
            assertFalse(following.units.single { it.unitId == "a-passenger" }.alive)
            assertTrue(following.events.any { it.kind == "unit-died" && it.unitId == "a-passenger" })
            assertTrue(following.units.any { it.unitId == "a-passenger" }, "Native builder corpse remains a world object")
            assertIs<CloseResult.Closed>(context.close())
            assertIs<InitResult.Accepted>(context.reopen(base))
            assertNull(context.observe().units.single { it.unitId == "a-passenger" }.carriedBy)
            assertEquals(0, context.observe().units.single { it.unitId == "craft" }.transport!!.passengerCount)
        } finally { context.close() }
    }

    // Merged from LandingCraftDefinitionTest
    @Test fun a_native_transport_marker_cannot_authorize_a_different_body_or_weapon() = WaterTestScene.withMap { map ->
        val original = LandingCraftScene.definitions().getValue("hovercraft")
        val base = LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0)))
        for (armed in listOf(false, true)) {
            val invalid = UnitDefinition(original.id, original.className, original.radius, original.displayRadius,
                original.totalFrames, original.imagePath, original.imageScale, original.movement, emptySet(),
                durability = DurabilityProfile(if (armed) 450.0 else 451.0, original.durability!!.deadImagePath),
                combat = if (armed) base.unitDefinitions.getValue("c_tank").combat else null,
                build = original.build, transport = TransportProfile.NATIVE_HOVERCRAFT)
            val attempt = SimulationContext.initialize(base.copy(unitDefinitions = base.unitDefinitions + (original.id to invalid)))
            if (attempt is InitResult.Accepted) attempt.context.close()
            assertEquals("unsupported-transport", assertIs<InitResult.Rejected>(attempt).error.code)
        }
    }

    // Merged from LandingCraftExitStateTest
    @Test fun the_previous_carrier_reference_expires_after_forty_five_active_updates() = WaterTestScene.withMap { map ->
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("a", "p1", "builder", Position(200.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0))))
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("board", "p1", "a", "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("unload", "p1", "craft", true, context.world)))
            repeat(30) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            assertEquals(TransportExitObservation("craft", 45f), context.observe().units.single { it.unitId == "a" }.transportExit)
            repeat(44) { context.advance(Step(it + 30L, 1.0, "sim-tick")) }
            assertEquals(TransportExitObservation("craft", 1f), context.observe().units.single { it.unitId == "a" }.transportExit)
            context.advance(Step(74, 1.0, "sim-tick"))
            assertNull(context.observe().units.single { it.unitId == "a" }.transportExit)
        } finally { context.close() }
    }

    // Merged from LandingCraftProductionTest
    @Test fun native_t1_sells_a_600_credit_unarmed_landing_craft_in_all_three_formats() = WaterTestScene.withMap { map ->
        for (format in listOf("ini", "json", "hjson")) {
            val context = LandingCraftScene.open(LandingCraftScene.scenario(map, format))
            try {
                assertIs<ActionResult.Accepted>(context.submit(ProduceAction("craft", "p1", "factory",
                    "hovercraft", "a".repeat(32), context.world)))
                assertEquals(10400L, context.observePlayer(context.world, "p1").balance)
                val id = "produced:p1:${"a".repeat(32)}"
                var step = 0L
                while (context.observe().units.none { it.unitId == id } && step < 400L)
                    context.advance(Step(step++, 1.0, "sim-tick"))
                val birth = context.observe()
                val craft = birth.units.single { it.unitId == id }
                assertEquals(450.0, craft.health)
                assertEquals(Position(510.0, 155.0), craft.position)
                assertEquals(0.0, craft.height)
                assertEquals(30f, birth.production!!.units.single { it.unitId == id }.birthRemaining)
                assertNull(craft.cooldown)
            } finally { context.close() }
        }
    }

    // Merged from LandingCraftTransactionTest
    @Test fun a_later_real_shot_failure_rolls_back_the_manifest_relation_and_scheduled_boarding_before_retry() = WaterTestScene.withMap { map ->
        val base = LandingCraftScene.scenario(map)
        val shot = ProjectileProfile(1.0, 100.0, 2.0)
        val weapon = NamedWeaponDefinition("gun", "probe", shot, TurretMount(), 10000.0, 0.0, 0.0, 0.0, null, 1.0)
        val gun = UnitDefinition("gun", "OwnedProbe", 6.0, 6.0, 1, base.unitDefinitions.getValue("builder").imagePath, 1.0,
            MovementProfile(MovementType.HOVER, 0.0, 0.0, 0.0, 0.0, 0.0, false, false), emptySet(),
            combat = CombatProfile(1000.0, 200.0, 10000.0, 0.0, 0.0, 0.0, shot, null, null, 1.0,
                namedWeapons = WeaponCatalog(listOf(weapon, weapon.copy(name = "gun2")))))
        val witness = UnitDefinition("witness", "OwnedWitness", 1.0, 1.0, 1, gun.imagePath, 1.0, gun.movement,
            emptySet(), durability = DurabilityProfile(1000.0, null))
        val input = base.copy(unitDefinitions = base.unitDefinitions + mapOf("gun" to gun, "witness" to witness),
            players = base.players.map { it.copy(control = PlayerControl.LOCAL) },
            units = listOf(UnitSpawn("a", "p1", "builder", Position(200.0, 150.0), 90.0),
                UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0),
                UnitSpawn("gun", "p2", "gun", Position(290.0, 150.0), 270.0),
                UnitSpawn("witness", "p1", "witness", Position(290.0, 250.0), 0.0)),
            combatContract = CombatContract(12345, -1, mapOf("a" to 8L, "craft" to 9L, "gun" to 10L, "witness" to 11L), Long.MAX_VALUE - 1))
        val contexts = List(2) { LandingCraftScene.open(input) }
        try {
            for (context in contexts) assertIs<ActionResult.Accepted>(context.submit(
                LoadAction("board", "p1", "a", "craft", LoadDirection.INTO, context.world, 0L)))
            val failed = contexts.first()
            val before = failed.observe()
            val owner = failed.observePlayer(failed.world, "p1")
            assertFailsWith<ArithmeticException> { failed.advance(Step(0, 1.0, "sim-tick")) }
            assertSame(before, failed.observe())
            assertSame(owner, failed.observePlayer(failed.world, "p1"))
            assertNull(failed.observe().units.single { it.unitId == "a" }.carriedBy)
            assertEquals(emptyList(), failed.observe().units.single { it.unitId == "craft" }.transport!!.passengerIds)
            for (context in contexts) assertIs<ActionResult.Accepted>(context.submit(
                AttackAction("correct", "p2", "gun", "witness", context.world)))
            for (step in 0L..5L) {
                val expected = contexts.last().advance(Step(step, 1.0, "sim-tick"))
                val actual = failed.advance(Step(step, 1.0, "sim-tick"))
                assertEquals(expected.units, actual.units)
                assertEquals(expected.events, actual.events)
                assertEquals(expected.actionResults, actual.actionResults)
                assertEquals(expected.combat, actual.combat)
                assertEquals(expected.projectiles, actual.projectiles)
            }
            assertEquals("craft", failed.observe().units.single { it.unitId == "a" }.carriedBy)
        } finally { contexts.forEach { it.close() } }
    }
}

internal object LandingCraftScene {
    fun definitions(format: String = "json"): Map<String, UnitDefinition> {
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: Path.of("../../SimulationTest/public/inputs")
        val loaded = ContentLoader.loadContentPack(fixtures.resolve("transport-production/$format/production-package"))
        return assertIs<ContentResult.Success<LoadedContentPack>>(loaded, loaded.toString()).value.units
    }
    fun scenario(map: MapDefinition, format: String = "json", spawns: List<UnitSpawn>? = null): Scenario {
        val base = SeaFactoryScene.scenario(map, format)
        val units = spawns ?: base.units
        return base.copy(scenarioId = "landing-craft", unitDefinitions = definitions(format), units = units,
            combatContract = CombatContract(12345, -1, units.mapIndexed { i, unit -> unit.unitId to i + 8L }.toMap(), units.size + 8L))
    }
    fun open(input: Scenario): SimulationContext =
        assertIs<InitResult.Accepted>(SimulationContext.initialize(input)).context
}

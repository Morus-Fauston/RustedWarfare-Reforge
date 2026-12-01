package com.rustedwarfare.reforge.core.content

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class BattleshipContentTest {
    @Test
    fun structured_battleship_can_declare_a_rectangular_movement_hull() {
        for (shapeKeyword in listOf("rectangle", "capsule")) {
            val hull = """
                "collisionShape": "$shapeKeyword",
                "collisionLength": 76,
                "collisionWidth": 18,
            """.trimIndent()
            for (format in listOf("json", "hjson")) withBattleshipMovementFields(format, hull) { file ->
                val result = ContentLoader.loadLegacyUnit("battleship", file)
                val definition = assertIs<ContentResult.Success<UnitDefinition>>(result, "$format/$shapeKeyword: $result").value
                assertEquals(40.0, definition.radius)
                assertEquals(MovementCollisionShape.Capsule(76.0, 18.0), definition.movementCollision)
                assertEquals(MovementCollisionShape.Rectangle(76.0, 18.0), definition.movementCollision)
            }
        }
    }

    @Test
    fun an_ini_child_inherits_a_structured_shape_and_reports_bad_inherited_dimensions() =
        withBattleshipMovementFields("json", """
            "collisionShape": "rectangle",
            "collisionLength": 76,
            "collisionWidth": 18,
        """.trimIndent()) { template ->
            val input = Files.readString(template).replace("\"core\": {", "\"core\": { \"dont_load\": true,")
            Files.writeString(template, input)
            val child = template.resolveSibling("ship.ini")
            Files.writeString(child, "[core]\ncopyFrom: heavyBattleship.json\n")
            val inherited = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadLegacyUnit("battleship", child)).value
            assertEquals(MovementCollisionShape.Rectangle(76.0, 18.0), inherited.movementCollision)

            Files.writeString(template, input.replace("\"collisionWidth\": 18", "\"collisionWidth\": -1"))
            val invalid = assertIs<ContentResult.Failure>(ContentLoader.loadLegacyUnit("battleship", child)).error
            assertEquals(ContentErrorCode.MALFORMED_SYNTAX, invalid.code)
            assertEquals(template.toString(), invalid.file)
            assertEquals("collisionWidth", invalid.field)
            assertTrue("inheritance=" in invalid.reason)
        }

    @Test
    fun structured_circles_use_an_explicit_movement_radius_and_reject_rectangle_dimensions() {
        val circle = """
            "collisionShape": "circle",
            "collisionRadius": 23,
        """.trimIndent()
        for (format in listOf("json", "hjson")) withBattleshipMovementFields(format, circle) { file ->
            val ship = assertIs<ContentResult.Success<UnitDefinition>>(ContentLoader.loadLegacyUnit("battleship", file)).value
            assertEquals(MovementCollisionShape.Circle(23.0), ship.movementCollision)
            assertEquals(40.0, ship.radius)

            val input = Files.readString(file)
            Files.writeString(file, input.replace("\"collisionRadius\": 23,", "\"collisionRadius\": 23, \"collisionLength\": 76,"))
            val invalid = assertIs<ContentResult.Failure>(ContentLoader.loadLegacyUnit("battleship", file)).error
            assertEquals(ContentErrorCode.MALFORMED_SYNTAX, invalid.code)
            assertEquals("collisionLength", invalid.field)
        }
    }

    @Test
    fun three_formats_preserve_water_body_five_weapons_and_three_projectile_profiles() {
        val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of) ?: Path.of("../../SimulationTest/public/inputs")
        for (format in listOf("ini", "json", "hjson")) {
            val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(
                fixtures.resolve("naval-production/$format/production-package"))).value
            val set = assertIs<ContentResult.Success<LoadedContentSet>>(ContentLoader.composeContentPacks(listOf(pack))).value
            assertEquals(setOf("heavyBattleship", "seaFactory", "seaFactoryT2", "navalUnderwaterTarget", "builder", "c_tank", "helicopter", "attackSubmarine"), set.units.keys)
            val ship = set.units.getValue("heavyBattleship")
            assertEquals(4000.0, ship.maximumHealth)
            assertEquals(40.0, ship.radius)
            assertEquals(MovementCollisionShape.Circle(40.0), ship.movementCollision)
            assertEquals(MovementProfile(MovementType.WATER, .7, .02, .05, 1.0, .05, false, false, 1.0), ship.movement)
            assertEquals(BuildProfile(6000L, .0004f), ship.build)
            assertNull(ship.mech)
            assertTrue(ship.combat!!.multiTargeting)
            val weapons = ship.combat!!.namedWeapons!!.ordered
            assertEquals(listOf("1", "2", "3", "4", "5"), weapons.map { it.name })
            assertEquals(listOf(false, false, true, true, true), weapons.map { it.invisible })
            assertEquals(listOf("1", "1", "2", "3", "3"), weapons.map { it.projectileName })
            assertEquals(TurretMount(0.0, 26.0), weapons[0].mount)
            assertEquals(listOf(-145.0, 125.0, 180.0, 180.0, 0.0), weapons.map { it.idleDirectionReversing })
            assertEquals(listOf(FireSoundProfile.NAVAL_MAIN, FireSoundProfile.NAVAL_MAIN, null,
                FireSoundProfile.NAVAL_MISSILE, FireSoundProfile.NAVAL_MISSILE), weapons.map { it.fireSound })
            assertEquals(30.0, weapons[1].warmup)
            assertEquals("4", weapons[4].attachedTo)
            assertEquals("4", weapons[4].linkDelayWithTurret)
            assertFalse(weapons[4].slave)
            assertEquals(110f, weapons[0].projectile.ground!!.areaDamage)
            assertEquals(45f, weapons[0].projectile.ground!!.areaRadius)
            assertEquals(LinearProjectileAcceleration(1.2, .1), weapons[2].projectile.acceleration)
            assertTrue(weapons[2].projectile.nonDeflectable)
            assertEquals(LinearProjectileAcceleration(3.0, .1), weapons[3].projectile.acceleration)
            assertEquals(CustomBallisticProfile(0f, 4f), weapons[3].projectile.ballistic)
            assertFalse(weapons[3].projectile.retargetOnDeath)
            assertEquals(3, ship.transportSlots)
            assertFalse("transportSlotsNeeded" in ship.retainedUnconsumed)
            assertIs<ContentResult.Success<Unit>>(pack.verifyStable())
        }
    }
}

internal fun withBattleshipMovementFields(format: String, fields: String, action: (Path) -> Unit) {
    val fixtures = System.getProperty("public.fixtures.dir")?.let(Path::of)
        ?: Path.of("../../SimulationTest/public/inputs")
    val fixture = fixtures.resolve("naval-production/$format/production-package/units/naval")
    val directory = Files.createTempDirectory("reforge-battleship-content-")
    try {
        for (asset in listOf("heavy_battleship.png", "heavy_battleship_dead.png", "large_turret.png")) {
            Files.copy(fixture.resolve(asset), directory.resolve(asset))
        }
        val source = fixture.resolve("heavyBattleship.$format")
        val file = directory.resolve(source.fileName)
        val original = Files.readString(source)
        val movement = "\"movement\": {"
        assertTrue(movement in original)
        Files.writeString(file, original.replace(movement, "$movement\n$fields"))
        action(file)
    } finally {
        assertTrue(directory.toFile().deleteRecursively())
    }
}

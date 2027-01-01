package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.render.*

class EngP019005SpecialVisualsTest {
    @Test
    fun `canonical special visual effect mapping resolves charge textures and directional shield across filenames and ids`() {
        assertEquals(
            SpecialVisualEffects.LIGHTING_CHARGE,
            SpecialVisualEffects.canonicalEffectId("SHARED:lighting_charge.png"),
        )
        assertEquals(
            SpecialVisualEffects.LIGHTING_CHARGE2,
            SpecialVisualEffects.canonicalEffectId("lighting_charge2.png"),
        )
        assertEquals(
            SpecialVisualEffects.LASER_TANK_CHARGE,
            SpecialVisualEffects.canonicalEffectId("laser_tank_charge.png"),
        )
        assertEquals(
            SpecialVisualEffects.LIGHT_25,
            SpecialVisualEffects.canonicalEffectId("light_25.png"),
        )
        assertEquals(
            SpecialVisualEffects.DIRECTIONAL_SHIELD,
            SpecialVisualEffects.canonicalEffectId("experimental_hovertank_shield.png"),
        )

        val dir = Files.createTempDirectory("reforge-p019-005-effects-")
        try {
            val shared = SpecialVisualEffects.ALL_EFFECT_IDS.associateWith { id ->
                dir.resolve("$id.png").also { Files.write(it, byteArrayOf(1, 2, 3)) }
            }
            val resolved = SpecialVisualEffects.resolveEffectPath(Path.of("lighting_charge.png"), shared)
            assertEquals(shared[SpecialVisualEffects.LIGHTING_CHARGE], resolved)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `UnitAppearance populates arm1, arm2, directionalShield, weapon chargeEffectImagePath and projectileImages from UnitDefinition`() {
        val dir = Files.createTempDirectory("reforge-p019-005-client-unit-")
        try {
            val img = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
            for (png in listOf("body.png", "arm1.png", "arm2.png", "charge.png", "plasma.png", "shield.png")) {
                ImageIO.write(img, "png", dir.resolve(png).toFile())
            }
            Files.writeString(
                dir.resolve("hero.json"),
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "heroUnit", "maxHp": 1000, "mass": 1000, "radius": 20, "price": 1000, "buildSpeed": 0.001 },
                  "abilities": [{ "name": "shield", "type": "shield", "maximum": 500, "directional": true }],
                  "graphics": { "image": "body.png", "total_frames": 1, "image_arm1": "arm1.png", "image_arm2": "arm2.png", "image_shield": "shield.png" },
                  "movement": { "movementType": "HOVER", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.05, "moveDecelerationSpeed": 0.05, "maxTurnSpeed": 2.0, "turnAcceleration": 0.1 },
                  "attack": { "canAttack": true, "canAttackLandUnits": true, "maxAttackRange": 200, "shootDelay": 20, "turretSize": 8, "turretTurnSpeed": 5 },
                  "weapons": [{ "name": "main", "x": 0, "y": 5, "projectile": "bolt", "chargeEffectImage": "charge.png", "warmup": 6 }],
                  "projectiles": [
                    { "name": "bolt", "directDamage": 20, "life": 40, "speed": 5.0, "image": "plasma.png", "spawnProjectilesOnEndOfLife": "child" },
                    { "name": "child", "directDamage": 5, "life": 10, "speed": 3.0, "image": "plasma.png" }
                  ]
                }
                """.trimIndent(),
            )
            Files.writeString(
                dir.resolve("pack.json"),
                """
                {
                  "format": "rw-reforge.content-pack.v2",
                  "id": "test:p019-005-client",
                  "name": "Test",
                  "units": [{ "type": "unit", "file": "hero.json" }]
                }
                """.trimIndent(),
            )
            val packResult = ContentLoader.loadContentPack(dir)
            val pack = assertIs<ContentResult.Success<LoadedContentPack>>(packResult, "Failed to load pack: $packResult").value
            val assets = PreparedVisualAssets(
                selection = VisualAssetSelection(VisualAssetSource.PLACEHOLDER, dir),
                profileId = "test.p019.005",
                identity = "test",
                units = mapOf(
                    "heroUnit" to VisualUnitImages(
                        body = dir.resolve("body.png"),
                        shield = dir.resolve("shield.png"),
                        arm1 = dir.resolve("arm1.png"),
                        arm2 = dir.resolve("arm2.png"),
                    ),
                ),
                terrain = emptyMap(),
                validate = {},
                sharedEffects = mapOf(SpecialVisualEffects.LIGHTING_CHARGE to dir.resolve("charge.png")),
            )
            val map = MapDefinition(
                widthTiles = 20, heightTiles = 20, tileWidth = 20, tileHeight = 20,
                tileSets = emptyList(), groundGids = IntArray(400) { 1 },
                blocking = BlockingGrid(20, 20, BooleanArray(400)),
            )
            val scenario = Scenario(
                "client-bind",
                map,
                pack.units,
                listOf(Player("p1", PlayerControl.LOCAL, "A")),
                listOf(UnitSpawn("h1", "p1", "heroUnit", Position(100.0, 100.0), 0.0)),
                CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                MovementContract(16.0, 4.0),
                null,
                null,
                null,
            )
            val renderRes = SandboxRenderResources.from(scenario).withVisuals(assets)
            val app = renderRes.units.getValue("heroUnit")
            assertTrue(app.directionalShield)
            assertEquals(dir.resolve("arm1.png"), app.arm1ImagePath)
            assertEquals(dir.resolve("arm2.png"), app.arm2ImagePath)
            assertEquals(dir.resolve("charge.png"), app.weaponImages.getValue("main").chargeEffectImagePath)
            assertEquals(6.0, app.weaponImages.getValue("main").maxWarmup)
            val descriptor = assertNotNull(pack.units.getValue("heroUnit").combat?.projectile?.appearance)
            assertEquals("bolt", descriptor.key)
            assertEquals(dir.resolve("plasma.png"), app.projectileImages.getValue(assertNotNull(descriptor.imageKey)))
            val child = assertNotNull(pack.units.getValue("heroUnit").combat?.projectile?.endOfLife?.appearance)
            val childKey = assertNotNull(child.imageKey)
            assertTrue(childKey != descriptor.imageKey)
            assertEquals(dir.resolve("plasma.png"), app.projectileImages[childKey])

            assertEquals(
                SpecialVisualEffects.LIGHT_25,
                SpecialVisualEffects.canonicalEffectId("light_25.png"),
            )
            assertNull(renderRes.units.getValue("heroUnit").nativeLegSize)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `SIX_LEGGED spider appearance preserves vertical leg shaft size for MechPresentation`() {
        val dir = Files.createTempDirectory("reforge-p019-005-spider-leg-")
        try {
            val img = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
            for (png in listOf("body.png", "leg.png", "foot.png")) {
                ImageIO.write(img, "png", dir.resolve(png).toFile())
            }
            Files.writeString(
                dir.resolve("spider.json"),
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "miniSpider", "maxHp": 500, "mass": 500, "radius": 20, "price": 500, "buildSpeed": 0.01 },
                  "graphics": { "image": "body.png", "total_frames": 1 },
                  "movement": { "movementType": "LAND", "moveSpeed": 1.0, "moveAccelerationSpeed": 0.1, "moveDecelerationSpeed": 0.1, "maxTurnSpeed": 2.0, "turnAcceleration": 0.1 },
                  "legs": [
                    { "name": "1", "x": -40, "y": 30, "attach_x": -16, "attach_y": 12, "image_leg": "leg.png", "image_foot": "foot.png" },
                    { "name": "2", "x": 40, "y": 30, "attach_x": 16, "attach_y": 12 },
                    { "name": "3", "x": -45, "y": 0, "attach_x": -18, "attach_y": 0 },
                    { "name": "4", "x": 45, "y": 0, "attach_x": 18, "attach_y": 0 },
                    { "name": "5", "x": -40, "y": -30, "attach_x": -16, "attach_y": -12 },
                    { "name": "6", "x": 40, "y": -30, "attach_x": 16, "attach_y": -12 }
                  ]
                }
                """.trimIndent(),
            )
            Files.writeString(
                dir.resolve("pack.json"),
                """
                {
                  "format": "rw-reforge.content-pack.v2",
                  "id": "test:p019-005-spider",
                  "name": "Test",
                  "units": [{ "type": "unit", "file": "spider.json" }]
                }
                """.trimIndent(),
            )
            val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(dir)).value
            val map = MapDefinition(
                widthTiles = 20, heightTiles = 20, tileWidth = 20, tileHeight = 20,
                tileSets = emptyList(), groundGids = IntArray(400) { 1 },
                blocking = BlockingGrid(20, 20, BooleanArray(400)),
            )
            val scenario = Scenario(
                "spider-leg",
                map,
                pack.units,
                listOf(Player("p1", PlayerControl.LOCAL, "A")),
                listOf(UnitSpawn("s1", "p1", "miniSpider", Position(100.0, 100.0), 0.0)),
                CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                MovementContract(16.0, 4.0),
                null,
                null,
                null,
            )
            val renderRes = SandboxRenderResources.from(scenario)
            assertEquals(ImageLogicalSize(10, 68), renderRes.units.getValue("miniSpider").nativeLegSize)
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
            try {
                val frame = MechPresentation.project(ctx.observePlayer(ctx.world, "p1"), MapProjection(400.0, 400.0), renderRes)
                assertEquals(6, frame.single().legs.size)
                assertTrue(frame.single().legs.all { it.shaft != null })
            } finally {
                ctx.close()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}

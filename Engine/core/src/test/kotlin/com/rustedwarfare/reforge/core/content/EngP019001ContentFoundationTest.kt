package com.rustedwarfare.reforge.core.content

import com.rustedwarfare.reforge.core.content.internal.FactoryContentReader
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalPathApi::class)
class EngP019001ContentFoundationTest {
    private fun writePng(path: Path, width: Int, height: Int): Path {
        Files.createDirectories(path.parent)
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        ImageIO.write(image, "png", path.toFile())
        return path
    }

    @Test
    fun `built-in reforge core pack skeleton loads cleanly and registers 18 overrides and canonical aliases`() {
        val corePack = when (val result = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> result.value
            is ContentResult.Failure -> error("Expected built-in reforge:core pack to load: ${result.error}")
        }
        assertEquals(CoreModCatalog.CORE_PACK_ID, corePack.id)
        assertTrue(corePack.units.containsKey("commandCenter") && corePack.units.containsKey("c_tank"))
        assertEquals(18, CoreModCatalog.NATIVE_OVERRIDE_REPLACEMENTS.size)
        assertEquals("extractorT1", CoreModCatalog.NATIVE_OVERRIDE_REPLACEMENTS["extractor"])
        assertEquals("nukeLauncherC", CoreModCatalog.NATIVE_OVERRIDE_REPLACEMENTS["NukeLaucher"])
        assertEquals("antiNukeLauncherC", CoreModCatalog.NATIVE_OVERRIDE_REPLACEMENTS["AntiNukeLaucher"])
        assertEquals("c_turret_t3_gun", CoreModCatalog.NATIVE_OVERRIDE_REPLACEMENTS["turretT3"])

        val composed = when (val result = ContentLoader.composeContentPacks(listOf(corePack))) {
            is ContentResult.Success -> result.value
            is ContentResult.Failure -> error("Compose failed: ${result.error}")
        }
        assertEquals(listOf(CoreModCatalog.CORE_PACK_ID), composed.packages.map { it.id })
    }

    @Test
    fun `core unit reader supports camelCase IDs across INI JSON and Hjson plus arbitrary PNG sizes`() {
        val root = createTempDirectory("eng-p019-001-three-fmt-")
        try {
            val sprite = writePng(root.resolve("assets/custom.png"), 97, 63)
            val wreak = writePng(root.resolve("assets/custom_dead.png"), 83, 51)
            val turret = writePng(root.resolve("assets/custom_turret.png"), 45, 79)

            val iniFile = root.resolve("units/gunShip.ini")
            Files.createDirectories(iniFile.parent)
            Files.writeString(
                iniFile,
                """
                [core]
                name: gunShip
                overrideAndReplace: gunship
                price: 800
                maxHp: 220
                mass: 1800
                buildSpeed: 0.0025
                radius: 16
                displayRadius: 18
                transportSlotsNeeded: 2
                ai_effectiveDps: 45
                ai_effectiveValue: 950
                ai_targetRole: crowd
                ai_microDemand: 0.35

                [graphics]
                total_frames: 1
                image: ../assets/custom.png
                image_wreak: ../assets/custom_dead.png
                image_turret: ../assets/custom_turret.png

                [attack]
                canAttack: true
                canAttackFlyingUnits: false
                canAttackLandUnits: true
                canAttackUnderwaterUnits: false
                maxAttackRange: 190
                shootDelay: ${'$'}{60 / 2}

                [turret_1]
                x: 0
                y: 6
                projectile: 1
                delay: ${'$'}{attack.shootDelay}
                shoot_sound: reforge:events/heavy-autocannon-fire
                shoot_sound_vol: 0.35

                [projectile_1]
                directDamage: 24
                life: 80
                speed: 8
                areaDamage: 12
                areaRadius: 30
                color: #ffcc44
                drawSize: 1.5
                drawType: 1
                hit_sound: missile_hit

                [movement]
                movementType: AIR
                moveSpeed: 2.1
                moveAccelerationSpeed: 0.08
                moveDecelerationSpeed: 0.1
                maxTurnSpeed: 4.5
                turnAcceleration: 0.4
                reverseSpeedPercentage: 0.6
                canTurnInPlace: false
                linearThrottle: true
                collisionShape: capsule
                collisionLength: 42
                collisionWidth: 18
                """.trimIndent(),
            )

            val jsonPackDir = root.resolve("pack")
            writePng(jsonPackDir.resolve("assets/custom.png"), 97, 63)
            writePng(jsonPackDir.resolve("assets/custom_dead.png"), 83, 51)
            writePng(jsonPackDir.resolve("assets/custom_turret.png"), 45, 79)
            Files.createDirectories(jsonPackDir.resolve("units"))
            val heavyTankJson = jsonPackDir.resolve("units/heavyTank.json")
            Files.writeString(
                heavyTankJson,
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": {
                    "name": "heavyTank",
                    "price": 1100,
                    "maxHp": 600,
                    "mass": 2400,
                    "buildSpeed": "${'$'}{0.0005 * 2}",
                    "radius": 20,
                    "displayRadius": 22
                  },
                  "graphics": {
                    "total_frames": 1,
                    "image": "../assets/custom.png",
                    "image_wreak": "../assets/custom_dead.png",
                    "image_turret": "../assets/custom_turret.png"
                  },
                  "attack": {
                    "canAttack": true,
                    "canAttackFlyingUnits": false,
                    "canAttackLandUnits": true,
                    "canAttackUnderwaterUnits": false,
                    "maxAttackRange": 210,
                    "shootDelay": 40
                  },
                  "weapons": [
                    {
                      "name": "1",
                      "x": 0,
                      "y": 4,
                      "projectile": "1",
                      "delay": 40,
                      "shoot_sound": "heavy-autocannon-fire"
                    },
                    {
                      "name": "2",
                      "x": 3,
                      "y": -2,
                      "projectile": "1",
                      "delay": 20,
                      "linkDelayWithTurret": "1",
                      "shoot_sound": "tank-fire"
                    }
                  ],
                  "projectiles": [
                    {
                      "name": "1",
                      "directDamage": 50,
                      "life": 90,
                      "speed": 9
                    }
                  ],
                  "movement": {
                    "movementType": "LAND",
                    "moveSpeed": 0.9,
                    "moveAccelerationSpeed": 0.04,
                    "moveDecelerationSpeed": 0.06,
                    "maxTurnSpeed": 2.4,
                    "turnAcceleration": 0.3,
                    "reverseSpeedPercentage": 0.55,
                    "canTurnInPlace": false,
                    "linearThrottle": true
                  }
                }
                """.trimIndent(),
            )

            val carrierHjson = jsonPackDir.resolve("units/experiementalCarrier.hjson")
            Files.writeString(
                carrierHjson,
                """
                {
                  format: rw-reforge.unit.v2
                  core: {
                    name: experiementalCarrier
                    overrideAndReplace: experimentalCarrier
                    price: 5000
                    maxHp: 3500
                    mass: 8000
                    buildSpeed: 0.0002
                    radius: 40
                    displayRadius: 42
                    generation_credits: 12
                    generation_delay: 60
                    energyMax: 200
                    energyRegen: 0.05
                    isBuilder: true
                    nanoFactorySpeed: 2.0
                  }
                  graphics: {
                    total_frames: 1
                    image: ../assets/custom.png
                    image_wreak: ../assets/custom_dead.png
                  }
                  movement: {
                    movementType: WATER
                    moveSpeed: 0.7
                    moveAccelerationSpeed: 0.02
                    moveDecelerationSpeed: 0.03
                    maxTurnSpeed: 0.9
                    turnAcceleration: 0.08
                    reverseSpeedPercentage: 0.6
                    canTurnInPlace: false
                    linearThrottle: true
                    collisionShape: capsule
                    collisionLength: 130
                    collisionWidth: 44
                  }
                }
                """.trimIndent(),
            )

            val manifest = jsonPackDir.resolve("pack.json")
            Files.writeString(
                manifest,
                """
                {
                  "format": "rw-reforge.content-pack.v2",
                  "id": "test:core-sample",
                  "name": "Sample V2 Pack",
                  "units": [
                    { "type": "unit", "file": "units/heavyTank.json" },
                    { "type": "v2", "file": "units/experiementalCarrier.hjson" }
                  ]
                }
                """.trimIndent(),
            )

            // Also verify gunShip INI via direct core-unit load & WorldSound / ADR-018 inspection
            val gunShip = when (val res = ContentLoader.loadCoreUnit(iniFile)) {
                is ContentResult.Success -> res.value
                is ContentResult.Failure -> error("Failed to load gunShip INI: ${res.error}")
            }
            assertEquals("gunShip", gunShip.id)
            assertEquals(listOf("gunship"), gunShip.overrideAndReplace)
            assertEquals(sprite.toAbsolutePath().normalize(), gunShip.imagePath)
            assertEquals(wreak.toAbsolutePath().normalize(), gunShip.durability?.deadImagePath)
            assertEquals(turret.toAbsolutePath().normalize(), gunShip.combat?.turretImagePath)
            assertEquals(2, gunShip.transportSlotsNeeded)
            assertEquals(0.6, gunShip.movement.reverseSpeedPercentage, 1e-6)
            assertFalse(gunShip.movement.canTurnInPlace)
            assertEquals(true, gunShip.movement.linearThrottle)
            assertTrue(gunShip.movementCollision is MovementCollisionShape.Capsule)
            assertNotNull(gunShip.combat?.fireSound)
            assertEquals("reforge:events/heavy-autocannon-fire", gunShip.combat?.fireSound?.eventId)
            assertEquals("reforge:events/missile-hit", gunShip.combat?.projectile?.hitSound?.eventId)
            assertEquals("#ffcc44", gunShip.combat?.projectile?.appearance?.color)

            val gunShipAi = gunShip.aiIntrospection()
            assertTrue(gunShipAi.canAttackUnits)
            assertTrue(gunShipAi.canAttackLandUnits)
            assertFalse(gunShipAi.canAttackFlyingUnits)
            assertFalse(gunShipAi.canAttackUnderwaterUnits)
            assertEquals(190.0, gunShipAi.effectiveMaxAttackRange, 1e-6)
            assertEquals(30.0, gunShipAi.maxSplashRadius, 1e-6)
            assertEquals(45.0, gunShipAi.effectiveDps, 1e-6)
            assertEquals(950.0, gunShipAi.effectiveValue, 1e-6)
            assertEquals(AiTargetRole.CROWD, gunShipAi.targetRole)
            assertEquals(0.35, gunShipAi.microDemand, 1e-6)

            val loadedPack = when (val res = ContentLoader.loadContentPack(manifest)) {
                is ContentResult.Success -> res.value
                is ContentResult.Failure -> error("Failed to load v2 pack: ${res.error}")
            }
            val composed = when (val res = ContentLoader.composeContentPacks(listOf(loadedPack))) {
                is ContentResult.Success -> res.value
                is ContentResult.Failure -> error("Failed to compose v2 pack: ${res.error}")
            }
            assertEquals("experiementalCarrier", composed.resolveUnitId("experimentalCarrier"))
            assertEquals("experiementalCarrier", composed.resolveUnitId("EXPERIMENTALCARRIER"))
            assertEquals("heavyTank", composed.resolveUnitId("heavyTank"))

            // Verify linkDelayWithTurret de-duplication in sustained DPS:
            // turret_1 has 50 dmg / 40 frames (75 dps); turret_2 links to turret_1 with 50 dmg / 20 frames (150 dps).
            // Linked chain takes max rather than summing (so 150 dps, not 225 dps).
            val heavyTank = composed.resolveUnit("heavytank")!!
            assertEquals(150.0, heavyTank.theoreticalSustainedDps, 1e-6)

            val carrier = composed.resolveUnit("experimentalCarrier")!!
            assertTrue(carrier.aiIntrospection().canConstructUnitsOrBuildings)
            assertEquals(12.0, carrier.passiveIncomePerSecond, 1e-6)
            assertEquals(200f, carrier.energyCapacity, 1e-4f)
            assertEquals(3.0, carrier.energyNetRegenPerSecond, 1e-6)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `ini copyFrom order skipThisSection section copyFrom and expressions follow ADR-007`() {
        val root = createTempDirectory("eng-p019-001-ini-")
        try {
            val sprite = writePng(root.resolve("sprite.png"), 64, 64)
            Files.writeString(
                root.resolve("base_a.ini"),
                """
                [core]
                price: 500
                maxHp: 300
                mass: 1800
                [graphics]
                total_frames: 1
                image: sprite.png
                [turret_keep]
                x: 4
                y: 4
                projectile: 1
                delay: 50
                [turret_skip]
                x: 9
                y: 9
                projectile: 1
                delay: 50
                [movement]
                movementType: LAND
                moveSpeed: 1.0
                """.trimIndent(),
            )
            Files.writeString(
                root.resolve("base_b.ini"),
                """
                [core]
                price: 999
                maxHp: 888
                """.trimIndent(),
            )
            val target = root.resolve("unit.ini")
            Files.writeString(
                target,
                """
                [core]
                name: battleShip
                copyFrom: base_a.ini, base_b.ini
                buildSpeed: ${'$'}{0.0005 / 3}
                radius: 25
                displayRadius: 27
                [turret_skip]
                @copyFrom_skipThisSection: true
                [attack]
                canAttack: true
                maxAttackRange: 280
                shootDelay: ${'$'}{640 / 840 * 105}
                [turret_1]
                x: 0
                y: 8
                projectile: 1
                [turret_2]
                copyFrom: 1
                y: -8
                [projectile_1]
                directDamage: ${'$'}{core.price / 10}
                life: 100
                speed: 7
                """.trimIndent(),
            )

            val ship = when (val loadedUnit = ContentLoader.loadCoreUnit(target)) {
                is ContentResult.Success -> loadedUnit.value
                is ContentResult.Failure -> error("Failed to load unit.ini: ${loadedUnit.error}")
            }
            // ADR-007 comma-reversed merge: base_b overrides base_a, local overrides both -> price is 999, maxHp is 888
            assertEquals(999L, ship.build?.price)
            assertEquals(888.0, ship.durability?.maxHp)
            assertEquals(99.9, ship.combat!!.projectile.directDamage, 1e-6)
            assertEquals((0.0005 / 3.0).toFloat(), ship.build?.rate!!, 1e-7f)
            assertEquals(80.0, ship.combat.shootDelay, 1e-6)
            // Intra-file turret_2 copyFrom: 1 inherited x: 0 and projectile: 1, while keeping y: -8
            val t2 = ship.combat.namedWeapons?.byName?.get("2")
            assertNotNull(t2)
            assertEquals(0.0, t2!!.mount.localX, 1e-6)
            assertEquals(-8.0, t2.mount.localY, 1e-6)
            // Positive & negative proof for @copyFrom_skipThisSection on inherited turret sections
            assertTrue("keep" in ship.combat.namedWeapons.byName)
            assertFalse("skip" in ship.combat.namedWeapons.byName)
            assertEquals(sprite.toAbsolutePath().normalize(), ship.imagePath)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `invalid expression cycle and division by zero are rejected cleanly`() {
        val root = createTempDirectory("eng-p019-001-expr-err-")
        try {
            val cycleIni = root.resolve("cycle.ini")
            Files.writeString(
                cycleIni,
                """
                [core]
                name: cycleUnit
                price: ${'$'}{core.maxHp + 10}
                maxHp: ${'$'}{core.price + 10}
                """.trimIndent(),
            )
            val cycleResult = ContentLoader.loadCoreUnit(cycleIni)
            assertTrue(cycleResult is ContentResult.Failure)

            val divZeroIni = root.resolve("divzero.ini")
            Files.writeString(
                divZeroIni,
                """
                [core]
                name: divZeroUnit
                price: ${'$'}{100 / 0}
                """.trimIndent(),
            )
            val divZeroResult = ContentLoader.loadCoreUnit(divZeroIni)
            assertTrue(divZeroResult is ContentResult.Failure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `ai hint tags clamp extreme values by cost and client-only sounds #22-30 are rejected`() {
        val root = createTempDirectory("eng-p019-001-ai-sound-")
        try {
            writePng(root.resolve("body.png"), 64, 64)
            writePng(root.resolve("dead.png"), 64, 64)

            val extremeIni = root.resolve("extreme.ini")
            Files.writeString(
                extremeIni,
                """
                [core]
                name: lightGunship
                price: 400
                maxHp: 150
                mass: 1200
                buildSpeed: 0.002
                radius: 12
                displayRadius: 14
                ai_effectiveDps: 999999
                ai_effectiveValue: 500000
                ai_targetRole: antiExperimental
                ai_microDemand: 0.9
                [graphics]
                total_frames: 1
                image: body.png
                image_wreak: dead.png
                [movement]
                movementType: AIR
                moveSpeed: 2.0
                """.trimIndent(),
            )
            val extreme = when (val res = ContentLoader.loadCoreUnit(extremeIni)) {
                is ContentResult.Success -> res.value
                is ContentResult.Failure -> error("Failed to load extreme.ini: ${res.error}")
            }
            val hints = extreme.aiHints!!
            assertTrue(hints.dpsClamped)
            assertTrue(hints.valueClamped)
            assertEquals(AiHintClamping.maxEffectiveDpsForCost(400), hints.effectiveDps!!, 1e-6)
            assertEquals(AiHintClamping.maxEffectiveValueForCost(400), hints.effectiveValue!!, 1e-6)
            assertEquals(AiTargetRole.ANTI_EXPERIMENTAL, hints.targetRole)

            // Reject client-only UI sounds (#22~#30)
            for (clientSound in listOf("ui-click", "order-move", "alert-warning", "click.ogg", "move")) {
                assertTrue(WorldSoundEvents.isClientOnlySound(clientSound))
                assertNull(WorldSoundEvents.resolve(clientSound))
            }
            val badSoundIni = root.resolve("badsound.ini")
            Files.writeString(
                badSoundIni,
                """
                [core]
                name: badSoundUnit
                price: 400
                maxHp: 150
                buildSpeed: 0.002
                radius: 12
                displayRadius: 14
                death_sound: ui-click
                [graphics]
                total_frames: 1
                image: body.png
                image_wreak: dead.png
                [movement]
                movementType: LAND
                moveSpeed: 1.0
                """.trimIndent(),
            )
            val soundErr = ContentLoader.loadCoreUnit(badSoundIni)
            assertTrue(soundErr is ContentResult.Failure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `legacy factory reader accepts non-hardcoded PNG dimensions and MapDefinition exposes terrain checks publicly`() {
        val root = createTempDirectory("eng-p019-001-factory-map-")
        try {
            writePng(root.resolve("body.png"), 128, 96)
            writePng(root.resolve("back.png"), 128, 96)
            writePng(root.resolve("dead.png"), 128, 96)
            val factoryFile = root.resolve("landFactory.txt")
            Files.writeString(
                factoryFile,
                """
                format=rw-reforge.native-land-factory.v2
                name=landFactory
                maxHp=1200
                radius=30
                footprint=-1,-1,1,1
                placementFootprint=-1,-1,1,3
                movementType=NONE
                productionUnits=builder,c_tank,hoverTank
                price=700
                buildSpeed=0.001
                image=body.png
                image_back=back.png
                image_dead=dead.png
                fogOfWarSightRange=15
                """.trimIndent(),
            )
            val loaded = FactoryContentReader.readWithSources(factoryFile) {}
            assertEquals("landFactory", loaded.definition.id)

            // Verify public UnitDefinition.canConstruct(target) extension method
            val dummyTarget = loaded.definition
            val builderUnit = UnitDefinition(
                id = "builder",
                className = "CustomUnitMetadata",
                radius = 12.0,
                displayRadius = 14.0,
                totalFrames = 1,
                imagePath = root.resolve("body.png"),
                imageScale = 1.0,
                movement = MovementProfile(MovementType.LAND, 1.0, 0.05, 0.05, 2.0, 0.2, false, false),
                retainedUnconsumed = emptySet(),
                builder = BuilderProfile(listOf("landFactory")),
            )
            assertTrue(builderUnit.canConstruct(dummyTarget))

            // Verify MapDefinition helper methods are callable from outside internal package
            val map = MapDefinition(
                widthTiles = 4,
                heightTiles = 4,
                tileWidth = 20,
                tileHeight = 20,
                tileSets = emptyList(),
                groundGids = IntArray(16) { 1 },
                blocking = BlockingGrid(4, 4, BooleanArray(16) { idx -> idx == 0 }),
                waterCellsOverride = BooleanArray(16) { idx -> idx == 0 },
                cliffCellsOverride = BooleanArray(16) { idx -> idx == 1 },
            )
            assertTrue(map.isWater(0, 0))
            assertTrue(map.isCliff(1, 0))
            assertTrue(map.blockingFor(MovementType.LAND).isBlocked(0, 0))
            assertFalse(map.blockingFor(MovementType.LAND).isBlocked(2, 2))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `all 18 native overrideAndReplace and canonical alias groups resolve cleanly`() {
        val root = createTempDirectory("eng-p019-001-aliases-")
        try {
            val sprite = writePng(root.resolve("sprite.png"), 32, 32)
            val mov = MovementProfile(MovementType.LAND, 1.0, 0.05, 0.05, 2.0, 0.2, false, false)
            val units = linkedMapOf<String, UnitDefinition>()
            val allTargetIds = CoreModCatalog.NATIVE_OVERRIDE_REPLACEMENTS.values.toList() +
                listOf("experiementalCarrier", "gunBoat", "c_helicopter")
            for (targetId in allTargetIds.distinct()) {
                units[targetId] = UnitDefinition(
                    id = targetId,
                    className = "CustomUnitMetadata",
                    radius = 12.0,
                    displayRadius = 14.0,
                    totalFrames = 1,
                    imagePath = sprite,
                    imageScale = 1.0,
                    movement = mov,
                    retainedUnconsumed = emptySet(),
                )
            }
            for ((nativeId, expectedTargetId) in CoreModCatalog.NATIVE_OVERRIDE_REPLACEMENTS) {
                assertEquals(expectedTargetId, CoreModCatalog.resolveUnitId(nativeId, units), "Failed for $nativeId")
                assertEquals(expectedTargetId, CoreModCatalog.resolveUnitId(nativeId.lowercase(), units), "Failed ignoreCase for $nativeId")
            }
            assertEquals("experiementalCarrier", CoreModCatalog.resolveUnitId("experimentalCarrier", units))
            assertEquals("gunBoat", CoreModCatalog.resolveUnitId("gunboat", units))
            assertEquals("c_helicopter", CoreModCatalog.resolveUnitId("helicopter", units))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `single multi and non-firing named weapon AI introspection plus required NONE image failure contract`() {
        val root = createTempDirectory("eng-p019-001-ai-weapons-")
        try {
            val sprite = writePng(root.resolve("body.png"), 32, 32)
            val mov = MovementProfile(MovementType.LAND, 1.0, 0.05, 0.05, 2.0, 0.2, false, false)

            // 1. Single-weapon unit (namedWeapons == null) with splash > direct damage
            val singleSplash = ProjectileProfile(
                directDamage = 10.0,
                life = 60.0,
                speed = 5.0,
                splash = OrdinarySplashProfile(damage = 40f, radius = 35f),
            )
            val singleUnit = UnitDefinition(
                id = "singleTester",
                className = "CustomUnitMetadata",
                radius = 12.0,
                displayRadius = 14.0,
                totalFrames = 1,
                imagePath = sprite,
                imageScale = 1.0,
                movement = mov,
                retainedUnconsumed = emptySet(),
                combat = CombatProfile(
                    maxHp = 200.0,
                    attackRange = 180.0,
                    shootDelay = 30.0,
                    turretSize = 10.0,
                    turretTurnSpeed = 3.0,
                    turretTurnAcceleration = 0.0,
                    projectile = singleSplash,
                    turretImagePath = null,
                    deadImagePath = null,
                    turretImageScale = 1.0,
                ),
            )
            assertTrue(singleUnit.canAttackUnits)
            assertTrue(singleUnit.canAttackLandUnits)
            assertFalse(singleUnit.canAttackFlyingUnits)
            assertFalse(singleUnit.canAttackUnderwaterUnits)
            assertEquals(180.0, singleUnit.effectiveMaxAttackRange, 1e-6)
            assertEquals(35.0, singleUnit.maxSplashRadius, 1e-6)
            assertEquals(50.0, singleUnit.theoreticalSingleShotDamage, 1e-6)
            assertEquals(100.0, singleUnit.theoreticalSustainedDps, 1e-6)

            // 2. Non-firing namedWeapons (all canShoot = false) must NOT leak fallback attackRange/projectile
            val inactiveWeapon = NamedWeaponDefinition(
                name = "nanoDummy",
                projectileName = "1",
                projectile = ProjectileProfile(directDamage = 100.0, life = 60.0, speed = 5.0, splash = OrdinarySplashProfile(25f, 40f)),
                mount = TurretMount(),
                shootDelay = 10.0,
                turretSize = 5.0,
                turnSpeed = 2.0,
                turnAcceleration = 0.0,
                imagePath = null,
                imageScale = 1.0,
                canShoot = false,
            )
            val nonFiringUnit = UnitDefinition(
                id = "nonFiring",
                className = "CustomUnitMetadata",
                radius = 12.0,
                displayRadius = 14.0,
                totalFrames = 1,
                imagePath = sprite,
                imageScale = 1.0,
                movement = mov,
                retainedUnconsumed = emptySet(),
                combat = CombatProfile(
                    maxHp = 200.0,
                    attackRange = 290.0,
                    shootDelay = 30.0,
                    turretSize = 10.0,
                    turretTurnSpeed = 3.0,
                    turretTurnAcceleration = 0.0,
                    projectile = singleSplash,
                    turretImagePath = null,
                    deadImagePath = null,
                    turretImageScale = 1.0,
                    namedWeapons = WeaponCatalog(listOf(inactiveWeapon)),
                ),
            )
            assertFalse(nonFiringUnit.canAttackUnits)
            assertEquals(0.0, nonFiringUnit.effectiveMaxAttackRange, 1e-6)
            assertEquals(0.0, nonFiringUnit.effectiveMinAttackRange, 1e-6)
            assertEquals(0.0, nonFiringUnit.maxSplashRadius, 1e-6)
            assertEquals(0.0, nonFiringUnit.theoreticalSingleShotDamage, 1e-6)
            assertEquals(0.0, nonFiringUnit.theoreticalSustainedDps, 1e-6)

            // 3. Multi-weapon mixed land/air/underwater domain flags
            val mixedWeapons = WeaponCatalog(listOf(
                NamedWeaponDefinition(
                    name = "aa",
                    projectileName = "1",
                    projectile = ProjectileProfile(20.0, 40.0, 8.0),
                    mount = TurretMount(),
                    shootDelay = 30.0,
                    turretSize = 5.0,
                    turnSpeed = 4.0,
                    turnAcceleration = 0.0,
                    imagePath = null,
                    imageScale = 1.0,
                    canAttackLandUnits = false,
                    canAttackFlyingUnits = true,
                    canAttackUnderwaterUnits = false,
                ),
                NamedWeaponDefinition(
                    name = "torp",
                    projectileName = "2",
                    projectile = ProjectileProfile(30.0, 60.0, 4.0),
                    mount = TurretMount(),
                    shootDelay = 60.0,
                    turretSize = 5.0,
                    turnSpeed = 2.0,
                    turnAcceleration = 0.0,
                    imagePath = null,
                    imageScale = 1.0,
                    canAttackLandUnits = false,
                    canAttackFlyingUnits = false,
                    canAttackUnderwaterUnits = true,
                ),
            ))
            val mixedUnit = UnitDefinition(
                id = "mixed",
                className = "CustomUnitMetadata",
                radius = 12.0,
                displayRadius = 14.0,
                totalFrames = 1,
                imagePath = sprite,
                imageScale = 1.0,
                movement = mov,
                retainedUnconsumed = emptySet(),
                combat = CombatProfile(
                    maxHp = 300.0,
                    attackRange = 220.0,
                    shootDelay = 30.0,
                    turretSize = 8.0,
                    turretTurnSpeed = 3.0,
                    turretTurnAcceleration = 0.0,
                    projectile = singleSplash,
                    turretImagePath = null,
                    deadImagePath = null,
                    turretImageScale = 1.0,
                    namedWeapons = mixedWeapons,
                ),
            )
            assertTrue(mixedUnit.canAttackUnits)
            assertFalse(mixedUnit.canAttackLandUnits)
            assertTrue(mixedUnit.canAttackFlyingUnits)
            assertTrue(mixedUnit.canAttackUnderwaterUnits)

            // 4. Required image: NONE must return ContentResult.Failure rather than IllegalStateException
            val noneImgIni = root.resolve("noneimg.ini")
            Files.writeString(
                noneImgIni,
                """
                [core]
                name: noneImgUnit
                price: 100
                maxHp: 100
                buildSpeed: 0.001
                radius: 10
                displayRadius: 10
                [graphics]
                total_frames: 1
                image: NONE
                [movement]
                movementType: NONE
                moveSpeed: 0
                """.trimIndent(),
            )
            val noneRes = ContentLoader.loadCoreUnit(noneImgIni)
            assertTrue(noneRes is ContentResult.Failure)
            assertEquals(ContentErrorCode.BAD_REFERENCE, (noneRes as ContentResult.Failure).error.code)
        } finally {
            root.deleteRecursively()
        }
    }
}

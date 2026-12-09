package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP019006LandMechCoreModTest {
    private data class ExpectedUnitStats(
        val hp: Double,
        val shield: Float?,
        val shieldRegen: Float?,
        val armor: Double,
        val price: Long?,
        val buildRate: Float?,
        val radius: Double,
        val displayRadius: Double,
        val mass: Double,
        val movementType: MovementType,
        val moveSpeed: Double,
        val sight: Int,
        val displayTextZh: String,
        val range: Double,
        val primaryDelay: Double?,
        val damage: Double,
        val areaDamage: Float,
        val land: Boolean,
        val air: Boolean,
        val underwater: Boolean,
    )

    private fun corePack() = when (val result = ContentLoader.loadBuiltInCorePack()) {
        is ContentResult.Success -> result.value
        is ContentResult.Failure -> error("Failed to load built-in reforge:core pack: ${result.error}")
    }

    private fun mixedMap(
        widthTiles: Int = 80,
        heightTiles: Int = 60,
        waterStartTileX: Int = 60,
        tileImage: java.nio.file.Path,
    ): MapDefinition {
        val water = BooleanArray(widthTiles * heightTiles) { idx -> (idx % widthTiles) >= waterStartTileX }
        val openTileSet = TileSetDefinition(1, "open", 20, 20, tileImage, emptySet())
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(openTileSet),
            groundGids = IntArray(widthTiles * heightTiles) { 1 },
            blocking = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { water[it] }),
            waterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { !water[it] }),
            hoverBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
            overCliffBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles) { water[it] }),
            overCliffWaterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles)),
            resourcePoolsOverride = BooleanArray(widthTiles * heightTiles) { false },
            waterCellsOverride = water,
            nativeLiquidCellsOverride = water,
        )
    }

    @Test
    fun `reforge core batch 1 29 units match DEC-UI004-001 and native baselines 100 percent`() {
        val pack = corePack()
        val defs = pack.units
        val worldEventIds = WorldSoundEvents.ALL.map { it.eventId }.toSet()

        val expected = mapOf(
            "commandCenter" to ExpectedUnitStats(4000.0, null, null, 0.0, null, null, 30.0, 30.0, 10000.0, MovementType.NONE, 0.0, 20, "指挥中心", 280.0, 70.0, 70.0, 0f, true, true, false),
            "builder" to ExpectedUnitStats(170.0, null, null, 0.0, 500L, 0.002f, 10.0, 12.0, 3000.0, MovementType.LAND, 0.8, 15, "建造者", 0.0, null, 0.0, 0f, false, false, false),
            "landFactory" to ExpectedUnitStats(1200.0, null, null, 0.0, 700L, 0.001f, 30.0, 30.0, 10000.0, MovementType.NONE, 0.0, 15, "陆军工厂", 0.0, null, 0.0, 0f, false, false, false),
            "landFactoryT2" to ExpectedUnitStats(1200.0, null, null, 0.0, 2700L, 0.001f, 30.0, 30.0, 10000.0, MovementType.NONE, 0.0, 15, "T2 - 陆军工厂", 0.0, null, 0.0, 0f, false, false, false),
            "mechFactory" to ExpectedUnitStats(1800.0, null, null, 0.0, 1000L, 0.001f, 35.0, 35.0, 10000.0, MovementType.NONE, 0.0, 15, "机械工厂", 0.0, null, 0.0, 0f, false, false, false),
            "mechFactoryT2" to ExpectedUnitStats(3100.0, null, null, 0.0, 5000L, 0.0005f, 35.0, 35.0, 10000.0, MovementType.NONE, 0.0, 15, "T2 - 机械工厂", 0.0, null, 0.0, 0f, false, false, false),
            "c_tank" to ExpectedUnitStats(210.0, null, null, 0.0, 350L, 0.002f, 11.0, 11.0, 3000.0, MovementType.LAND, 1.1, 15, "坦克", 130.0, 75.0, 25.0, 0f, true, false, false),
            "hoverTank" to ExpectedUnitStats(150.0, null, null, 0.0, 450L, 0.002f, 7.0, 9.0, 3000.0, MovementType.HOVER, 1.0, 15, "悬浮坦克", 140.0, 90.0, 23.0, 0f, true, true, false),
            "heavyTank" to ExpectedUnitStats(600.0, null, null, 0.0, 800L, 0.0011f, 15.0, 16.0, 7000.0, MovementType.LAND, 0.8, 15, "重型坦克", 160.0, 70.0, 50.0, 0f, true, true, false),
            "heavyHoverTank" to ExpectedUnitStats(450.0, null, null, 0.0, 1000L, 0.001f, 11.0, 13.0, 3000.0, MovementType.HOVER, 0.7, 15, "重型气垫坦克", 160.0, 75.0, 40.0, 0f, true, true, false),
            "c_laserTank" to ExpectedUnitStats(400.0, null, null, 0.0, 1600L, 0.0013f, 15.0, 16.0, 3000.0, MovementType.LAND, 0.6, 15, "激光坦克", 190.0, 300.0, 350.0, 0f, true, true, false),
            "c_mammothTank" to ExpectedUnitStats(2600.0, null, null, 0.0, 3900L, 0.0006f, 22.0, 20.0, 14000.0, MovementType.LAND, 0.6, 15, "猛犸坦克", 190.0, 50.0, 130.0, 0f, true, false, false),
            "missileTank" to ExpectedUnitStats(1100.0, 700f, 0.15f, 0.0, 2500L, 0.0005f, 17.0, 17.0, 9000.0, MovementType.LAND, 0.6, 20, "防空导弹坦克", 340.0, 230.0, 80.0, 40f, false, true, false),
            "plasmaTank" to ExpectedUnitStats(220.0, 430f, 0.06f, 0.0, 1000L, 0.0009f, 15.0, 15.0, 10000.0, MovementType.LAND, 0.8, 15, "等离子坦克", 165.0, 90.0, 100.0, 0f, true, false, false),
            "scout" to ExpectedUnitStats(350.0, null, null, 0.0, 700L, 0.0015f, 11.0, 13.0, 500.0, MovementType.HOVER, 1.0, 22, "侦察者", 110.0, 50.0, 17.0, 0f, true, true, false),
            "c_artillery" to ExpectedUnitStats(140.0, null, null, 0.0, 900L, 0.0014f, 18.0, 18.0, 14000.0, MovementType.LAND, 0.9, 15, "自行火炮", 290.0, 240.0, 1.0, 80f, true, false, false),
            "heavyArtillery" to ExpectedUnitStats(600.0, null, null, 0.0, 3100L, 0.0005f, 19.0, 19.0, 21000.0, MovementType.LAND, 0.6, 15, "重型火炮", 310.0, 150.0, 1.0, 110f, true, false, false),
            "mechGun" to ExpectedUnitStats(500.0, null, null, 0.0, 600L, 0.0012f, 13.0, 11.0, 3000.0, MovementType.LAND, 0.8, 15, "基础机甲", 130.0, 30.0, 23.0, 0f, true, false, false),
            "mechFlame" to ExpectedUnitStats(4500.0, null, null, 0.0, 12000L, 0.0005f, 25.0, 25.0, 6000.0, MovementType.OVER_CLIFF, 0.6, 15, "喷火机甲", 170.0, 5.0, 0.0, 12f, true, false, false),
            "mechHeavyMissile" to ExpectedUnitStats(2500.0, 500f, 0.08f, 0.0, 8500L, 0.0006f, 22.0, 19.0, 3000.0, MovementType.OVER_CLIFF, 0.61, 15, "重型防空机械装甲", 310.0, 130.0, 200.0, 40f, true, true, false),
            "mechEngineer" to ExpectedUnitStats(2000.0, null, null, 0.0, 5000L, 0.0008f, 19.0, 19.0, 8000.0, MovementType.OVER_CLIFF, 0.85, 16, "机械师", 220.0, 90.0, 100.0, 40f, false, true, false),
            "mechBunker" to ExpectedUnitStats(800.0, null, null, 0.0, 4500L, 0.0006f, 21.0, 21.0, 6000.0, MovementType.OVER_CLIFF, 0.4, 20, "移动炮塔", 200.0, 70.0, 0.0, 110f, true, false, false),
            "mechBunkerDeployed" to ExpectedUnitStats(800.0, 500f, 0.15f, 0.0, null, null, 23.0, 23.0, 6000.0, MovementType.NONE, 0.0, 20, "移动炮塔", 240.0, 50.0, 0.0, 110f, true, false, false),
            "mechMissile" to ExpectedUnitStats(500.0, null, null, 0.0, 900L, 0.0017f, 13.0, 13.0, 3000.0, MovementType.LAND, 0.8, 15, "防空机甲", 190.0, 130.0, 70.0, 45f, false, true, false),
            "mechArtillery" to ExpectedUnitStats(500.0, null, null, 0.0, 1400L, 0.0006f, 23.0, 23.0, 6000.0, MovementType.OVER_CLIFF, 0.6, 20, "火炮机甲", 290.0, 220.0, 0.0, 100f, true, false, false),
            "mechLaser" to ExpectedUnitStats(1200.0, null, null, 0.0, 7000L, 0.0006f, 25.0, 25.0, 6000.0, MovementType.OVER_CLIFF, 0.6, 20, "等离子机甲", 310.0, 5.0, 90.0, 0f, true, true, false),
            "mechLightning" to ExpectedUnitStats(2000.0, null, null, 0.0, 5200L, 0.0006f, 25.0, 25.0, 6000.0, MovementType.OVER_CLIFF, 0.71, 15, "特斯拉机甲", 170.0, 80.0, 140.0, 0f, true, false, false),
            "mechMinigun" to ExpectedUnitStats(600.0, 800f, 0.08f, 0.0, 5000L, 0.0006f, 23.0, 23.0, 6000.0, MovementType.OVER_CLIFF, 0.6, 20, "机枪机甲", 210.0, 34.0, 55.0, 0f, true, false, false),
            "combatEngineer" to ExpectedUnitStats(1000.0, null, null, 0.0, 3500L, 0.0005f, 17.0, 18.0, 4000.0, MovementType.HOVER, 1.0, 15, "战斗工程师", 170.0, 50.0, 30.0, 0f, true, false, true),
        )
        assertTrue(defs.size >= expected.size, "Expected at least ${expected.size} units, got ${defs.size}")
        assertTrue(defs.keys.containsAll(expected.keys), "Missing batch 1 keys: ${expected.keys - defs.keys}")

        for ((id, spec) in expected) {
            val def = defs.getValue(id)
            assertEquals(spec.hp, def.maximumHealth, "HP mismatch for $id")
            assertEquals(spec.shield, def.shield?.maximum, "Shield mismatch for $id")
            assertEquals(spec.shieldRegen, def.shield?.regeneration, "ShieldRegen mismatch for $id")
            assertEquals(spec.armor, def.durability?.armor?.reduction ?: 0.0, "Armor mismatch for $id")
            val actualPrice = def.construction?.price ?: def.build?.price
            val actualRate = def.construction?.rate ?: def.build?.rate
            assertEquals(spec.price, actualPrice, "Price mismatch for $id")
            if (spec.buildRate != null) {
                assertEquals(spec.buildRate, actualRate!!, 1e-6f, "BuildRate mismatch for $id")
            }
            assertEquals(spec.radius, def.radius, "Radius mismatch for $id")
            assertEquals(spec.displayRadius, def.displayRadius, "DisplayRadius mismatch for $id")
            if (def.movement.type != MovementType.NONE) {
                assertEquals(spec.mass, def.mass, "Mass mismatch for $id")
            }
            assertEquals(spec.movementType, def.movement.type, "MovementType mismatch for $id")
            assertEquals(spec.moveSpeed, def.movement.moveSpeed, "MoveSpeed mismatch for $id")
            assertEquals(spec.sight, def.fogOfWarSightRange, "Sight mismatch for $id")
            assertEquals(spec.displayTextZh, def.displayTextZh, "displayText_zh mismatch for $id")
            assertFalse(def.displayText.isNullOrBlank(), "displayText missing for $id")
            assertEquals(spec.land, def.canAttackLandUnits, "canAttackLand mismatch for $id")
            assertEquals(spec.air, def.canAttackFlyingUnits, "canAttackAir mismatch for $id")
            assertEquals(spec.underwater, def.canAttackUnderwaterUnits, "canAttackSub mismatch for $id")
            if (spec.primaryDelay != null) {
                val combat = assertNotNull(def.combat, "Expected combat on $id")
                assertEquals(spec.range, combat.attackRange, "Range mismatch for $id")
                val active = combat.namedWeapons?.ordered?.filter { it.canShoot }.orEmpty()
                assertTrue(active.isNotEmpty(), "Expected active weapon on $id")
                assertTrue(active.any { kotlin.math.abs(it.shootDelay - spec.primaryDelay) < 1e-6 }, "Delay mismatch on $id")
                assertTrue(active.any { kotlin.math.abs(it.projectile.directDamage - spec.damage) < 1e-6 }, "Damage mismatch on $id")
                val actualArea = active.maxOf { it.projectile.ground?.areaDamage ?: it.projectile.splash?.damage ?: 0f }
                assertEquals(spec.areaDamage, actualArea, 1e-4f, "AreaDamage mismatch on $id")
            }
            val deathSound = assertNotNull(def.deathSound, "Missing deathSound on $id")
            assertTrue(deathSound.eventId in worldEventIds, "Death sound on $id must be in #1~#21: ${deathSound.eventId}")
            assertFalse(WorldSoundEvents.isClientOnlySound(deathSound.eventId))
            def.combat?.namedWeapons?.ordered.orEmpty().forEach { w ->
                w.fireSound?.let { fs ->
                    assertTrue(fs.eventId in worldEventIds, "Weapon sound on $id.${w.name} must be in #1~#21: ${fs.eventId}")
                }
                w.projectile.hitSound?.let { hs ->
                    assertTrue(hs.eventId in worldEventIds, "Hit sound on $id.${w.name} must be in #1~#21: ${hs.eventId}")
                }
            }
        }

        // ENG-P027-005 (ADR-024 §2.2): 4 regular land units restore 100% capsule strong-soft shell with
        // rotation-invariant inscribed circle rigid core, keeping canTurnInPlace=true and linearThrottle=false.
        for (restored in listOf("c_mammothTank", "heavyArtillery", "c_artillery", "heavyTank")) {
            val def = defs.getValue(restored)
            assertIs<MovementCollisionShape.Capsule>(def.movementCollision, "Expected capsule strong-soft shell on $restored under ENG-P027-005")
            assertIs<MovementCollisionShape.Circle>(def.hardCoreCollision, "Expected inscribed circle rigid core on $restored under ENG-P027-005")
            assertTrue(def.movement.canTurnInPlace, "Expected canTurnInPlace=true on $restored")
            assertFalse(def.movement.effectiveLinearThrottle, "Expected effectiveLinearThrottle=false on $restored")
            assertTrue(def.movement.reverseSpeedPercentage in 0.5..0.6, "Expected reverseSpeedPercentage retained on $restored")
        }

        // Verify heavyArtillery PD & mechLaser energy & overrideAndReplace mappings
        assertNotNull(defs.getValue("heavyArtillery").pointDefense)
        assertEquals(80.0, defs.getValue("heavyArtillery").pointDefense!!.range)
        assertEquals(3f, defs.getValue("mechLaser").energy?.maximum)
        assertEquals(true, defs.getValue("mechLaser").energy?.needsFullRecharge)
        assertEquals("c_tank", CoreModCatalog.resolveUnitId("tank", defs))
        assertEquals("c_laserTank", CoreModCatalog.resolveUnitId("laserTank", defs))
        assertEquals("c_mammothTank", CoreModCatalog.resolveUnitId("mammothTank", defs))
        assertEquals("c_artillery", CoreModCatalog.resolveUnitId("artillery", defs))
    }

    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `end to end land mech and combat engineer tech chain produces units deploys engages and emits explosion sounds`() {
        val pack = corePack()
        val airDummyRoot = createTempDirectory("reforge-p019-006-dummies-")
        try {
            val validPng = Files.readAllBytes(pack.units.getValue("scout").imagePath)
            Files.write(airDummyRoot.resolve("dummy.png"), validPng)
            Files.writeString(
                airDummyRoot.resolve("airDummy.json"),
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "airDummy", "maxHp": 120, "mass": 500, "radius": 10, "price": 200, "buildSpeed": 0.01, "death_sound_event": "unit_explode_old" },
                  "graphics": { "image": "dummy.png", "total_frames": 1 },
                  "movement": { "movementType": "AIR", "moveSpeed": 0.0, "targetHeight": 30, "startingHeightOffset": 30 },
                  "attack": { "canAttack": false }
                }
                """.trimIndent(),
            )
            Files.writeString(
                airDummyRoot.resolve("subDummy.json"),
                """
                {
                  "format": "rw-reforge.unit.v2",
                  "core": { "name": "subDummy", "maxHp": 120, "mass": 1000, "radius": 10, "price": 200, "buildSpeed": 0.01, "death_sound_event": "unit_explode_old" },
                  "graphics": { "image": "dummy.png", "total_frames": 1 },
                  "movement": { "movementType": "WATER", "moveSpeed": 0.0, "targetHeight": -8, "canDive": true },
                  "attack": { "canAttack": false }
                }
                """.trimIndent(),
            )
            Files.writeString(
                airDummyRoot.resolve("pack.json"),
                """
                {
                  "format": "rw-reforge.content-pack.v2",
                  "id": "test:p019-006-dummies",
                  "name": "Dummy Targets",
                  "units": [
                    { "type": "unit", "file": "airDummy.json" },
                    { "type": "unit", "file": "subDummy.json" }
                  ]
                }
                """.trimIndent(),
            )
            val dummyPack = assertIs<ContentResult.Success<com.rustedwarfare.reforge.core.content.LoadedContentPack>>(
                ContentLoader.loadContentPack(airDummyRoot),
            ).value
            val composed = assertIs<ContentResult.Success<com.rustedwarfare.reforge.core.content.LoadedContentSet>>(
                ContentLoader.composeContentPacks(listOf(pack, dummyPack)),
            ).value
            val defs = composed.units

            val requiredBuildingIds = MaintenanceContract.requiredBuildingTypeIds(defs)
            val basePrices = requiredBuildingIds.associateWith { id ->
                defs.getValue(id).construction?.price ?: defs.getValue(id).build?.price ?: 0L
            }
            val scenario = Scenario(
                "p019-006-e2e",
                mixedMap(80, 60, waterStartTileX = 55, tileImage = pack.units.getValue("scout").imagePath),
                defs,
                listOf(Player("p1", PlayerControl.LOCAL, "P1"), Player("p2", PlayerControl.LOCAL, "P2")),
                listOf(
                    UnitSpawn("cc1", "p1", "commandCenter", Position(150.0, 150.0), 0.0),
                    UnitSpawn("bld1", "p1", "builder", Position(220.0, 240.0), 0.0),
                    UnitSpawn("tHeavy", "p1", "heavyTank", Position(450.0, 420.0), 90.0),
                    UnitSpawn("tLaser", "p1", "c_laserTank", Position(450.0, 480.0), 90.0),
                    UnitSpawn("tMammoth", "p1", "c_mammothTank", Position(450.0, 540.0), 90.0),
                    UnitSpawn("tArtillery", "p1", "heavyArtillery", Position(420.0, 620.0), 90.0),
                    UnitSpawn("tFlame", "p1", "mechFlame", Position(450.0, 690.0), 90.0),
                    UnitSpawn("tMini", "p1", "mechMinigun", Position(450.0, 750.0), 90.0),
                    UnitSpawn("tMechLaser", "p1", "mechLaser", Position(450.0, 810.0), 90.0),
                    UnitSpawn("tMechArt", "p1", "mechArtillery", Position(400.0, 880.0), 90.0),
                    UnitSpawn("mBunk", "p1", "mechBunker", Position(280.0, 680.0), 0.0),
                    UnitSpawn("eng1", "p1", "combatEngineer", Position(860.0, 220.0), 90.0),
                    // Enemies
                    UnitSpawn("eTank1", "p2", "c_tank", Position(560.0, 420.0), 270.0),
                    UnitSpawn("eAir1", "p2", "airDummy", Position(560.0, 450.0), 270.0),
                    UnitSpawn("eTank2", "p2", "c_tank", Position(570.0, 480.0), 270.0),
                    UnitSpawn("eTank3", "p2", "c_tank", Position(570.0, 540.0), 270.0),
                    UnitSpawn("ePdAttacker", "p2", "c_tank", Position(535.0, 620.0), 270.0),
                    UnitSpawn("eTank4", "p2", "c_tank", Position(520.0, 690.0), 270.0),
                    UnitSpawn("eTank5", "p2", "c_tank", Position(550.0, 750.0), 270.0),
                    UnitSpawn("eTank6", "p2", "c_tank", Position(600.0, 810.0), 270.0),
                    UnitSpawn("eTank7", "p2", "c_tank", Position(610.0, 880.0), 270.0),
                    UnitSpawn("eSub", "p2", "subDummy", Position(1220.0, 300.0), 270.0, initialSubmarineSurfaced = false),
                ),
                CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                MovementContract(16.0, 4.0),
                KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
                CombatContract(2026006, -1, mapOf(
                    "cc1" to 1L, "bld1" to 2L, "tHeavy" to 3L, "tLaser" to 4L, "tMammoth" to 5L,
                    "tArtillery" to 6L, "tFlame" to 7L, "tMini" to 8L, "tMechLaser" to 9L, "tMechArt" to 10L,
                    "mBunk" to 11L, "eng1" to 12L,
                    "eTank1" to 13L, "eAir1" to 14L, "eTank2" to 15L, "eTank3" to 16L, "ePdAttacker" to 17L,
                    "eTank4" to 18L, "eTank5" to 19L, "eTank6" to 20L, "eTank7" to 21L, "eSub" to 22L,
                ), 100L),
                EconomyContract(mapOf("p1" to 500000L, "p2" to 0L)),
                MaintenanceContract(basePrices),
            )
            val initResult = SimulationContext.initialize(scenario)
            val ctx = assertIs<InitResult.Accepted>(initResult, "SimulationContext.initialize failed: $initResult").context
            try {
                var tick = 0L
                val soundEvents = mutableSetOf<String>()
                var mechLaserEnergyUsed = false
                var pointDefenseDeflected = false
                var pointDefenseEnergyUsed = false
                fun stepOne(): Observation {
                    tick += 1L
                    val obs = ctx.advance(Step(tick, 1.0, "sim-tick"))
                    obs.soundTriggers.forEach { soundEvents += it.eventId }
                    val ml = obs.units.firstOrNull { it.unitId == "tMechLaser" }
                    if (ml?.energy?.current?.let { it < 2.9f } == true) mechLaserEnergyUsed = true
                    val ha = obs.units.firstOrNull { it.unitId == "tArtillery" }
                    if (ha?.energy?.current?.let { it < 1.9f } == true) pointDefenseEnergyUsed = true
                    if (obs.projectileEvents.any { it.kind == "deflected" && it.interceptorUnitId == "tArtillery" }) {
                        pointDefenseDeflected = true
                    }
                    return obs
                }
                fun stepN(count: Int) {
                    repeat(count) { stepOne() }
                }
                fun stepUntil(maxTicks: Int, condition: (Observation) -> Boolean): Observation {
                    var latest = ctx.observe()
                    var count = 0
                    while (count < maxTicks && !condition(latest)) {
                        latest = stepOne()
                        count += 1
                    }
                    return latest
                }
                fun nonce(tag: Int): String = tag.toString(16).padStart(32, '0')

                // Hold eng1 at the eastern shore until step 5 so unified idle-builder auto-assist
                // (`ENG-P025-004`) does not pull it 600px west into step 1/3 base construction.
                assertIs<ActionResult.Accepted>(
                    ctx.submit(HoldPositionAction("hold-eng1-shore", "p1", "eng1", ctx.world))
                )

                // 0. Produce scout from commandCenter & verify exit
                assertIs<ActionResult.Accepted>(
                    ctx.submit(ProduceAction("p-scout", "p1", "cc1", "scout", nonce(10), ctx.world))
                )

                // 1. Builder builds landFactory & verify scout exits
                val lfRes = ctx.submit(BuildAction("mk-lf", "p1", "bld1", "landFactory", Position(260.0, 260.0), nonce(1), ctx.world))
                assertIs<ActionResult.Accepted>(lfRes, "Build landFactory rejected: $lfRes")
                stepUntil(3000) { obs ->
                    obs.units.any { it.typeId == "landFactory" && it.ownerPlayerId == "p1" && it.constructionProgress >= 1f } &&
                        obs.units.any { it.typeId == "scout" && it.ownerPlayerId == "p1" }
                }
                val lf = ctx.observe().units.firstOrNull { it.typeId == "landFactory" && it.ownerPlayerId == "p1" && it.constructionProgress >= 1f }
                assertNotNull(lf, "Builder must construct landFactory")
                assertTrue(ctx.observe().units.any { it.typeId == "scout" && it.ownerPlayerId == "p1" }, "commandCenter must produce scout")

                // 2. Upgrade landFactory -> landFactoryT2 & produce ALL 12 mobile land units with exit dispersion
                assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("up-lf2", "p1", lf.unitId, "upgrade_t2", ctx.world)))
                stepUntil(4000) { obs -> obs.units.any { it.unitId == lf.unitId && it.typeId == "landFactoryT2" } }
                assertEquals("landFactoryT2", ctx.observe().units.single { it.unitId == lf.unitId }.typeId)

                val landRoster = listOf(
                    "builder", "combatEngineer", "c_tank", "hoverTank", "heavyTank", "heavyHoverTank",
                    "c_laserTank", "c_mammothTank", "missileTank", "plasmaTank", "c_artillery", "heavyArtillery",
                )
                val beforeLandCounts = ctx.observe().units.filter { it.ownerPlayerId == "p1" }.groupingBy { it.typeId }.eachCount()
                val seenLandIds = ctx.observe().units.mapTo(HashSet()) { it.unitId }
                for ((idx, prod) in landRoster.withIndex()) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submit(ProduceAction("p-land-$prod", "p1", lf.unitId, prod, nonce(100 + idx), ctx.world)),
                        "Produce $prod rejected"
                    )
                    val producedObs = stepUntil(4500) { obs ->
                        obs.units.any { it.ownerPlayerId == "p1" && it.unitId !in seenLandIds && it.typeId == prod }
                    }
                    val newUnits = producedObs.units.filter { it.ownerPlayerId == "p1" && it.unitId !in seenLandIds && it.typeId == prod }
                    assertTrue(newUnits.isNotEmpty(), "Expected landFactoryT2 to produce $prod")
                    for (nu in newUnits) {
                        seenLandIds += nu.unitId
                        ctx.submit(MoveAction("disp-l-${nu.unitId}", "p1", nu.unitId, Position(620.0 + (idx % 4) * 50.0, 100.0 + (idx / 4) * 55.0), ctx.world))
                    }
                    stepN(160)
                }
                val afterLandCounts = ctx.observe().units.filter { it.ownerPlayerId == "p1" }.groupingBy { it.typeId }.eachCount()
                for (prod in landRoster) {
                    assertTrue((afterLandCounts[prod] ?: 0) >= (beforeLandCounts[prod] ?: 0) + 1, "Missing produced $prod")
                }

                // 3. Build mechFactory -> upgrade to mechFactoryT2 -> produce ALL 10 mobile mech units with exit dispersion
                // Hold the showcase builders produced in step 2 so unified idle-builder auto-assist
                // (`ENG-P025-004`) does not alter step 3's factory timing and unit dispersion crowd.
                for (stagedBuilder in ctx.observe().units.filter {
                    it.ownerPlayerId == "p1" && it.alive && it.unitId != "bld1" && defs[it.typeId]?.builder != null
                }) {
                    ctx.submit(HoldPositionAction("hold-step2-${stagedBuilder.unitId}", "p1", stagedBuilder.unitId, ctx.world))
                }
                assertIs<ActionResult.Accepted>(
                    ctx.submit(BuildAction("mk-mf", "p1", "bld1", "mechFactory", Position(150.0, 460.0), nonce(2), ctx.world))
                )
                stepUntil(3000) { obs ->
                    obs.units.any { it.typeId == "mechFactory" && it.ownerPlayerId == "p1" && it.constructionProgress >= 1f }
                }
                val mf = ctx.observe().units.firstOrNull { it.typeId == "mechFactory" && it.constructionProgress >= 1f }
                assertNotNull(mf, "Builder must construct mechFactory")
                assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("up-mf2", "p1", mf.unitId, "upgrade_t2", ctx.world)))
                stepUntil(4500) { obs -> obs.units.any { it.unitId == mf.unitId && it.typeId == "mechFactoryT2" } }
                assertEquals("mechFactoryT2", ctx.observe().units.single { it.unitId == mf.unitId }.typeId)

                val mechRoster = listOf(
                    "mechGun", "mechFlame", "mechHeavyMissile", "mechEngineer", "mechBunker",
                    "mechMissile", "mechArtillery", "mechLaser", "mechLightning", "mechMinigun",
                )
                val beforeMechCounts = ctx.observe().units.filter { it.ownerPlayerId == "p1" }.groupingBy { it.typeId }.eachCount()
                val seenMechIds = ctx.observe().units.mapTo(HashSet()) { it.unitId }
                for ((idx, prod) in mechRoster.withIndex()) {
                    assertIs<ActionResult.Accepted>(
                        ctx.submit(ProduceAction("p-mech-$prod", "p1", mf.unitId, prod, nonce(200 + idx), ctx.world)),
                        "Produce $prod rejected"
                    )
                    val producedObs = stepUntil(4500) { obs ->
                        obs.units.any { it.ownerPlayerId == "p1" && it.unitId !in seenMechIds && it.typeId == prod }
                    }
                    val newUnits = producedObs.units.filter { it.ownerPlayerId == "p1" && it.unitId !in seenMechIds && it.typeId == prod }
                    assertTrue(newUnits.isNotEmpty(), "Expected mechFactoryT2 to produce $prod")
                    for (nu in newUnits) {
                        seenMechIds += nu.unitId
                        ctx.submit(MoveAction("disp-m-${nu.unitId}", "p1", nu.unitId, Position(620.0 + (idx % 4) * 50.0, 290.0 + (idx / 4) * 55.0), ctx.world))
                    }
                    stepN(160)
                }
                val afterMechCounts = ctx.observe().units.filter { it.ownerPlayerId == "p1" }.groupingBy { it.typeId }.eachCount()
                for (prod in mechRoster) {
                    assertTrue((afterMechCounts[prod] ?: 0) >= (beforeMechCounts[prod] ?: 0) + 1, "Missing produced $prod")
                }

                // 4. Deploy mechBunker -> mechBunkerDeployed
                assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("dep", "p1", "mBunk", "deploy", ctx.world)))
                stepUntil(800) { obs -> obs.units.any { it.unitId == "mBunk" && it.typeId == "mechBunkerDeployed" } }
                val deployed = ctx.observe().units.single { it.unitId == "mBunk" }
                assertEquals("mechBunkerDeployed", deployed.typeId)
                assertNotNull(deployed.shield)

                // 5. combatEngineer land construction + amphibious water travel & torpedo attack on submerged enemy
                // Hold the other staged showcase builders from steps 1-3 so unified idle-builder auto-assist
                // (`ENG-P025-004`) does not crowd eng1's shore factory corner before its amphibious move.
                for (otherBuilder in ctx.observe().units.filter {
                    it.ownerPlayerId == "p1" && it.alive && it.unitId != "eng1" && defs[it.typeId]?.builder != null
                }) {
                    ctx.submit(HoldPositionAction("hold-staged-${otherBuilder.unitId}", "p1", otherBuilder.unitId, ctx.world))
                }
                val ceBuild = ctx.submit(BuildAction("ce-lf", "p1", "eng1", "landFactory", Position(920.0, 220.0), nonce(300), ctx.world))
                assertIs<ActionResult.Accepted>(ceBuild, "combatEngineer BuildAction rejected: $ceBuild")
                stepUntil(3000) { obs ->
                    obs.units.any { it.typeId == "landFactory" && it.ownerPlayerId == "p1" && it.position.x > 800.0 && it.constructionProgress >= 1f }
                }
                val ceBuiltLf = ctx.observe().units.firstOrNull {
                    it.typeId == "landFactory" && it.ownerPlayerId == "p1" && it.position.x > 800.0 && it.constructionProgress >= 1f
                }
                assertNotNull(ceBuiltLf, "combatEngineer must complete landFactory construction near shore")

                val mvRes = ctx.submit(MoveAction("ce-water", "p1", "eng1", Position(1140.0, 300.0), ctx.world))
                assertIs<ActionResult.Accepted>(mvRes, "Move combatEngineer rejected: $mvRes")
                stepUntil(2500) { obs ->
                    listOf("eTank1", "eAir1", "eTank2", "eTank3", "ePdAttacker", "eTank4", "eTank5", "eTank6", "eTank7", "eSub")
                        .none { deadId -> obs.units.any { it.unitId == deadId && it.alive } }
                }

                val obsNow = ctx.observe()
                for (deadId in listOf("eTank1", "eAir1", "eTank2", "eTank3", "ePdAttacker", "eTank4", "eTank5", "eTank6", "eTank7", "eSub")) {
                    assertFalse(obsNow.units.any { it.unitId == deadId && it.alive }, "Expected $deadId destroyed")
                }
                assertTrue(mechLaserEnergyUsed, "Expected mechLaser energy pool to drain when firing")
                assertTrue(pointDefenseDeflected, "Expected heavyArtillery to deflect incoming ePdAttacker projectile")
                assertTrue(pointDefenseEnergyUsed, "Expected heavyArtillery energy pool (< 1.9) to drain on point-defense deflection")
                assertTrue("reforge:events/point-defense-intercept" in soundEvents, "Expected point-defense intercept sound: $soundEvents")
                assertTrue("reforge:events/heavy-autocannon-fire" in soundEvents, "Expected heavyTank firing4 sound: $soundEvents")
                assertTrue("reforge:events/lightning-burst" in soundEvents, "Expected c_mammothTank lightning sound: $soundEvents")
                assertTrue("reforge:events/unit-explode" in soundEvents || "reforge:events/unit-explode-small" in soundEvents,
                    "Expected unit death explosion sound: $soundEvents")
            } finally {
                ctx.close()
            }
        } finally {
            airDummyRoot.deleteRecursively()
        }
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

class EngP019007AirSeaCoreModTest {
    private data class ExpectedStats(
        val hp: Double,
        val shield: Float?,
        val shieldRegen: Float?,
        val armor: Double,
        val price: Long?,
        val buildRate: Float?,
        val radius: Double,
        val displayRadius: Double,
        val mass: Double?,
        val moveType: MovementType,
        val moveSpeed: Double,
        val sight: Int,
        val zhName: String,
        val enName: String,
        val maxRange: Double?,
        val delay: Double?,
        val dmg: Double?,
        val areaDmg: Float?,
        val land: Boolean,
        val air: Boolean,
        val underwater: Boolean,
    )

    private fun corePack(): LoadedContentPack = when (val result = ContentLoader.loadBuiltInCorePack()) {
        is ContentResult.Success -> result.value
        is ContentResult.Failure -> error("Failed to load built-in reforge:core pack: ${result.error}")
    }

    private fun bayAndStraitMap(
        widthTiles: Int = 100,
        heightTiles: Int = 80,
        tileImage: java.nio.file.Path,
    ): MapDefinition {
        // Left x < 24: land peninsula; right x >= 24: sea with an island wall dividing top/bottom except strait y in [22..29] (160px wide!)
        val water = BooleanArray(widthTiles * heightTiles) { idx ->
            val x = idx % widthTiles
            val y = idx / widthTiles
            when {
                x < 24 -> false
                x in 52..54 && (y < 22 || y > 29) -> false
                else -> true
            }
        }
        val landTile = TileSetDefinition(1, "land", 20, 20, tileImage, emptySet(), hoverBlockedTileIds = emptySet(), overCliffBlockedTileIds = emptySet(), waterTileIds = emptySet(), tileCount = 1, columns = 1)
        val waterTile = TileSetDefinition(2, "water", 20, 20, tileImage, blockedTileIds = emptySet(), hoverBlockedTileIds = emptySet(), overCliffBlockedTileIds = emptySet(), waterTileIds = setOf(0), tileCount = 1, columns = 1)
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(landTile, waterTile),
            groundGids = IntArray(widthTiles * heightTiles) { if (water[it]) 2 else 1 },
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
    fun `reforge core batch 2 27 air and sea units match DEC-UI004-001 and native baselines 100 percent`() {
        val pack = corePack()
        val defs = pack.units
        assertTrue(defs.size >= 56, "Expected at least 56 batch-1 + batch-2 units in reforge:core, got ${defs.size}")

        val expected = mapOf(
            "airFactory" to ExpectedStats(1000.0, null, null, 0.0, 1000L, 0.001f, 30.0, 30.0, null, MovementType.NONE, 0.0, 15, "空军基地", "Air Factory", null, null, null, null, false, false, false),
            "airFactoryT2" to ExpectedStats(1000.0, null, null, 0.0, 2500L, 0.001f, 30.0, 30.0, null, MovementType.NONE, 0.0, 15, "空军基地", "Air Factory", null, null, null, null, false, false, false),
            "c_helicopter" to ExpectedStats(150.0, null, null, 0.0, 700L, 0.0012f, 15.0, 9.0, 3000.0, MovementType.AIR, 1.8, 15, "直升机", "Helicopter", 130.0, 60.0, 17.0, null, true, true, false),
            "lightGunship" to ExpectedStats(50.0, null, null, 0.0, 250L, 0.003f, 7.0, 7.0, 250.0, MovementType.AIR, 1.1, 10, "轻型武装直升机", "Light Gun Ship", 120.0, 40.0, 10.0, null, true, false, false),
            "c_interceptor" to ExpectedStats(250.0, null, null, 0.0, 600L, 0.002f, 11.0, 11.0, 3000.0, MovementType.AIR, 2.4, 15, "拦截机", "Interceptor", 170.0, 40.0, 25.0, null, false, true, false),
            "dropship" to ExpectedStats(500.0, null, null, 0.0, 800L, 0.001f, 20.0, 20.0, 6000.0, MovementType.AIR, 2.3, 15, "运输机", "Dropship", null, null, null, null, false, false, false),
            "gunShip" to ExpectedStats(260.0, null, null, 0.0, 800L, 0.001f, 15.0, 15.0, 3000.0, MovementType.AIR, 1.4, 15, "武装直升机", "Gun Ship", 140.0, 40.0, 35.0, null, true, false, false),
            "amphibiousJet" to ExpectedStats(530.0, null, null, 0.0, 2000L, 0.001f, 12.0, 13.0, 6000.0, MovementType.AIR, 1.4, 15, "两栖喷气机", "Amphibious Jet", 170.0, 110.0, 45.0, null, true, true, true),
            "heavyInterceptor" to ExpectedStats(150.0, 450f, 0.15f, 0.0, 1200L, 0.001f, 14.0, 14.0, 6000.0, MovementType.AIR, 2.5, 15, "重型拦截机", "Heavy Interceptor", 170.0, 20.0, 12.0, null, false, true, false),
            "spyDrone" to ExpectedStats(1500.0, null, null, 0.0, 1500L, 1f / 480f, 16.0, 14.0, 5000.0, MovementType.AIR, 2.4, 20, "间谍无人机", "Spy Drone", null, null, null, null, false, false, false),
            "missileAirship" to ExpectedStats(1000.0, null, null, 0.0, 3900L, 0.0007f, 16.0, 16.0, 10000.0, MovementType.AIR, 1.4, 15, "导弹飞艇", "Missile Airship", 180.0, 110.0, 50.0, 30f, true, true, false),
            "bomber" to ExpectedStats(3000.0, null, null, 0.0, 4000L, 0.00025f, 16.0, 19.0, 20000.0, MovementType.AIR, 0.85, 15, "轰炸机", "Bomber", 45.0, 30.0, 0.0, 370f, true, false, true),
            "aaBeamGunship" to ExpectedStats(2500.0, null, null, 0.0, 6000L, 1f / 2100f, 22.0, 22.0, 20000.0, MovementType.AIR, 1.0, 15, "AA激光射束战机", "AA Beam Gunship", 280.0, 5.0, 22.0, null, false, true, false),
            "aaBeamGunship_afterburn" to ExpectedStats(2500.0, null, null, 0.0, 6000L, 1f / 2100f, 22.0, 22.0, 20000.0, MovementType.AIR, 2.3, 15, "AA激光射束战机", "AA Beam Gunship", 280.0, 5.0, 22.0, null, false, true, false),
            "seaFactory" to ExpectedStats(1000.0, null, null, 0.0, 1000L, 0.0007f, 45.0, 45.0, null, MovementType.NONE, 0.0, 15, "海军基地", "Sea Factory", null, null, null, null, false, false, false),
            "seaFactoryT2" to ExpectedStats(1000.0, null, null, 0.0, 3000L, 0.0007f, 45.0, 45.0, null, MovementType.NONE, 0.0, 15, "海军基地", "Sea Factory", null, null, null, null, false, false, false),
            "gunBoat" to ExpectedStats(170.0, null, null, 0.0, 300L, 0.005f, 12.0, 10.0, 1500.0, MovementType.WATER, 1.5, 15, "机枪艇", "Gun Boat", 120.0, 60.0, 12.0, null, true, false, false),
            "hovercraft" to ExpectedStats(450.0, null, null, 0.0, 600L, 0.003f, 15.0, 15.0, 12000.0, MovementType.HOVER, 0.9, 15, "登陆艇", "Landing Craft", null, null, null, null, false, false, false),
            "builderShip" to ExpectedStats(500.0, null, null, 0.0, 500L, 0.001f, 13.0, 13.0, 6000.0, MovementType.WATER, 0.8, 15, "海上建造者", "Builder Ship", null, null, null, null, false, false, false),
            "battleShip" to ExpectedStats(1200.0, null, null, 0.0, 1500L, 0.001f, 20.0, 20.0, 9000.0, MovementType.WATER, 0.8, 15, "战列舰", "Battle Ship", 240.0, 120.0, 65.0, null, true, false, false),
            "missileShip" to ExpectedStats(350.0, null, null, 0.0, 900L, 0.001f, 15.0, 13.0, 3000.0, MovementType.WATER, 1.2, 15, "导弹舰", "Missile Ship", 200.0, 170.0, 62.0, null, true, true, true),
            "attackSubmarine" to ExpectedStats(260.0, null, null, 0.0, 800L, 0.001f, 15.0, 13.0, 3000.0, MovementType.WATER, 0.8, 15, "潜水艇", "Attack Submarine", 250.0, 170.0, 42.0, null, true, true, true),
            "lightSub" to ExpectedStats(80.0, null, null, 0.0, 450L, 0.005f, 7.0, 7.0, 1000.0, MovementType.WATER, 0.7, 15, "水下探测器", "Underwater Probe", 100.0, 100.0, 10.0, null, true, false, true),
            "heavySub" to ExpectedStats(1000.0, null, null, 0.0, 5500L, 0.0004f, 25.0, 25.0, 40000.0, MovementType.WATER, 0.85, 15, "重型潜艇", "Heavy Sub", 210.0, 100.0, 95.0, null, true, false, true),
            "heavyAAShip" to ExpectedStats(1800.0, 2200f, 0.1f, 0.0, 3500L, 0.0004f, 30.0, 30.0, 40000.0, MovementType.WATER, 0.7, 15, "重型防空舰", "Heavy AA Ship", 320.0, 140.0, 0.0, 70f, false, true, false),
            "heavyBattleship" to ExpectedStats(4000.0, null, null, 0.0, 6000L, 0.0004f, 40.0, 40.0, 40000.0, MovementType.WATER, 0.7, 15, "重型战舰", "Heavy Battleship", 290.0, 160.0, 0.0, 110f, true, true, true),
            "heavyMissileShip" to ExpectedStats(3000.0, null, null, 0.0, 18000L, 0.0004f, 40.0, 40.0, 30000.0, MovementType.WATER, 0.5, 24, "重型导弹舰", "Heavy Missile Ship", 390.0, 180.0, 70.0, 180f, true, true, false),
        )

        for ((id, exp) in expected) {
            val d = assertNotNull(defs[id], "Missing unit $id in reforge:core")
            assertEquals(exp.hp, d.durability?.maxHp ?: d.combat?.maxHp ?: d.maximumHealth, "HP mismatch on $id")
            assertEquals(exp.shield, d.shield?.maximum, "Shield mismatch on $id")
            exp.shieldRegen?.let { assertEquals(it, d.shield?.regeneration ?: -1f, 0.001f, "Shield regen mismatch on $id") }
            assertEquals(exp.armor, d.durability?.armor?.reduction ?: 0.0, "Armor mismatch on $id")
            assertEquals(exp.price, d.construction?.price ?: d.build?.price, "Price mismatch for $id")
            exp.buildRate?.let { rate ->
                val actualRate = d.construction?.rate ?: d.build?.rate ?: 0f
                assertEquals(rate, actualRate, 1e-5f, "BuildRate mismatch on $id")
            }
            assertEquals(exp.radius, d.radius, "Radius mismatch on $id")
            assertEquals(exp.displayRadius, d.displayRadius, "DisplayRadius mismatch on $id")
            if (d.movement.type != MovementType.NONE) {
                assertEquals(exp.mass, d.mass, "Mass mismatch on $id")
            }
            assertEquals(exp.moveType, d.movement.type, "MoveType mismatch on $id")
            assertEquals(exp.moveSpeed, d.movement.moveSpeed, "MoveSpeed mismatch on $id")
            assertEquals(exp.sight, d.fogOfWarSightRange, "Sight mismatch on $id")
            assertEquals(exp.zhName, d.displayTextZh, "displayText_zh mismatch on $id")
            assertEquals(exp.enName, d.displayText, "displayText mismatch on $id")
            assertEquals(exp.land, d.canAttackLandUnits, "Land domain mismatch on $id")
            assertEquals(exp.air, d.canAttackFlyingUnits, "Air domain mismatch on $id")
            assertEquals(exp.underwater, d.canAttackUnderwaterUnits, "Underwater domain mismatch on $id")

            if (exp.maxRange == null) {
                assertEquals(null, d.combat, "$id should be unarmed")
            } else {
                val c = assertNotNull(d.combat, "$id should have combat")
                assertEquals(exp.maxRange, c.attackRange, "AttackRange mismatch on $id")
                val active = c.namedWeapons?.ordered?.filter { it.canShoot }.orEmpty()
                assertTrue(active.isNotEmpty(), "Expected active shooting weapon on $id")
                assertTrue(active.any { kotlin.math.abs(it.shootDelay - exp.delay!!) < 1e-6 }, "ShootDelay mismatch on $id")
                assertTrue(active.any { kotlin.math.abs(it.projectile.directDamage - exp.dmg!!) < 1e-6 }, "DirectDmg mismatch on $id")
                val actualArea = active.maxOf { it.projectile.ground?.areaDamage ?: it.projectile.splash?.damage ?: 0f }
                assertEquals(exp.areaDmg ?: 0f, actualArea, 1e-4f, "AreaDmg mismatch on $id")
            }
            d.deathSound?.let { assertFalse(WorldSoundEvents.isClientOnlySound(it.eventId)) }
            d.combat?.namedWeapons?.ordered?.forEach { w ->
                w.fireSound?.let { assertFalse(WorldSoundEvents.isClientOnlySound(it.eventId)) }
            }
        }

        // SeaFactory T1 builds battleShip & missileShip explicitly per ENG-P019-007
        val seaT1Products = defs.getValue("seaFactory").production?.unitTypeIds.orEmpty()
        assertTrue("battleShip" in seaT1Products && "missileShip" in seaT1Products && "builderShip" in seaT1Products,
            "seaFactory T1 must include battleShip, missileShip, and builderShip; actual=$seaT1Products")
        assertEquals(MovementType.WATER, defs.getValue("seaFactory").building?.foundationMovementType)
        assertEquals(MovementType.WATER, defs.getValue("seaFactoryT2").building?.foundationMovementType)

        // ENG-P026-001 (ADR-022 / ADR-018 local revision): capital/medium slender warships keep capsules, while
        // high-frequency small boats/submarines revert to circular collision with canTurnInPlace=true & linearThrottle=false.
        for (shipId in listOf("battleShip", "heavyBattleship", "heavyAAShip", "heavyMissileShip")) {
            val d = defs.getValue(shipId)
            assertIs<MovementCollisionShape.Capsule>(d.movementCollision, "$shipId must configure ADR-018 capsule")
            assertFalse(d.movement.canTurnInPlace, "$shipId must set canTurnInPlace=false")
            assertEquals(true, d.movement.linearThrottle, "$shipId must set linearThrottle=true")
            assertTrue(d.movement.reverseSpeedPercentage in 0.55..0.6, "$shipId reverseSpeed=${d.movement.reverseSpeedPercentage}")
        }
        for (smallShipId in listOf("gunBoat", "builderShip", "missileShip", "attackSubmarine")) {
            val d = defs.getValue(smallShipId)
            assertIs<MovementCollisionShape.Capsule>(d.movementCollision, "$smallShipId must restore capsule strong-soft shell under ENG-P027-005")
            assertIs<MovementCollisionShape.Circle>(d.hardCoreCollision, "$smallShipId must use inscribed circle rigid core under ENG-P027-005")
            assertTrue(d.movement.canTurnInPlace, "$smallShipId must set canTurnInPlace=true")
            assertFalse(d.movement.effectiveLinearThrottle, "$smallShipId must disable linearThrottle")
        }

        // overrideAndReplace & alias forwarding
        assertEquals("c_helicopter", CoreModCatalog.resolveUnitId("helicopter", defs))
        assertEquals("c_interceptor", CoreModCatalog.resolveUnitId("airShip", defs))
        assertEquals("gunBoat", CoreModCatalog.resolveUnitId("gunboat", defs))
        assertEquals(110f, defs.getValue("builderShip").builder?.buildingRangeBonus)
        assertEquals("torpedoLocked", defs.getValue("heavySub").combat?.projectile?.endOfLife?.let {
            if (it.life == 300.0) "torpedoLocked" else "other"
        })
        assertEquals(25_000, defs.getValue("aaBeamGunship").customActions?.actions?.single { it.name == "afterBurn" }?.cooldown)
        assertEquals(25_000, defs.getValue("aaBeamGunship_afterburn").customActions?.actions?.single { it.name == "afterBurn" }?.cooldown)
        val dropDef = defs.getValue("dropship")
        assertEquals(true, dropDef.movement.flight?.landWhenStationary)
        assertEquals(true, dropDef.movement.flight?.slowDeathFall)
        assertEquals(100.0, dropDef.effectiveShortReverseDistance)
        assertEquals(
            WaterLandSpeedProfile(waterMoveSpeed = 1.2, landMoveSpeed = 0.9, waterTurnSpeed = 1.8, landTurnSpeed = 1.4),
            defs.getValue("hovercraft").effectiveWaterLandSpeed,
        )
        val hbs5 = defs.getValue("heavyBattleship").combat?.namedWeapons?.byName?.getValue("5")
        assertEquals(0.0, hbs5?.mount?.localX)
        assertEquals(0.0, hbs5?.mount?.localY)
    }

    @Test
    fun `end to end air and sea factories produce full rosters execute strait crossing cross shore build and triple domain combat`() {
        val pack = corePack()
        val defs = pack.units
        val requiredBuildingIds = MaintenanceContract.requiredBuildingTypeIds(defs)
        val basePrices = requiredBuildingIds.associateWith { id ->
            defs.getValue(id).construction?.price ?: defs.getValue(id).build?.price ?: 0L
        }
        val scenario = Scenario(
            "p019-007-e2e",
            bayAndStraitMap(100, 80, tileImage = pack.units.getValue("scout").imagePath),
            defs,
            listOf(Player("p1", PlayerControl.LOCAL, "P1"), Player("p2", PlayerControl.LOCAL, "P2")),
            listOf(
                UnitSpawn("cc1", "p1", "commandCenter", Position(150.0, 150.0), 0.0),
                UnitSpawn("bld1", "p1", "builder", Position(180.0, 260.0), 0.0),
                // Naval constructor on water near left coast (coast ends at x=480)
                UnitSpawn("bShip1", "p1", "builderShip", Position(530.0, 300.0), 0.0),
                // BattleShip on left bay preparing to transit narrow strait (x=1040..1100, y=440..600) to engage enemy tank on right or ship
                UnitSpawn("bsStrait", "p1", "battleShip", Position(760.0, 500.0), 90.0),
                // Dropship carrying c_tank + hovering near land
                UnitSpawn("drop1", "p1", "dropship", Position(340.0, 480.0), 0.0),
                UnitSpawn("cargoTank", "p1", "c_tank", Position(355.0, 480.0), 0.0),
                // Combat units testing mechanisms
                UnitSpawn("ms1", "p1", "missileShip", Position(820.0, 740.0), 90.0),
                UnitSpawn("ms2", "p1", "missileShip", Position(790.0, 760.0), 90.0),
                UnitSpawn("hms1", "p1", "heavyMissileShip", Position(800.0, 960.0), 90.0),
                UnitSpawn("hSub1", "p1", "heavySub", Position(1280.0, 960.0), 90.0, initialSubmarineSurfaced = false),
                UnitSpawn("aaGun", "p1", "aaBeamGunship", Position(1300.0, 250.0), 90.0),
                UnitSpawn("bmb1", "p1", "bomber", Position(1300.0, 1180.0), 90.0),
                // Enemies
                UnitSpawn("eTankStrait", "p2", "c_tank", Position(360.0, 1180.0), 270.0),
                UnitSpawn("eShip", "p2", "gunBoat", Position(1280.0, 500.0), 270.0),
                UnitSpawn("eAirTarget", "p2", "c_helicopter", Position(1360.0, 250.0), 270.0),
                UnitSpawn("eAir2", "p2", "c_helicopter", Position(890.0, 740.0), 270.0),
                UnitSpawn("eSub1", "p2", "attackSubmarine", Position(920.0, 780.0), 270.0, initialSubmarineSurfaced = false),
                UnitSpawn("eSub2", "p2", "lightSub", Position(1380.0, 960.0), 270.0, initialSubmarineSurfaced = false),
                UnitSpawn("eSub3", "p2", "lightSub", Position(1320.0, 1180.0), 270.0, initialSubmarineSurfaced = false),
                UnitSpawn("eTargetHms", "p2", "battleShip", Position(960.0, 960.0), 270.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            CombatContract(
                2026007,
                -1,
                mapOf(
                    "cc1" to 1L, "bld1" to 2L, "bShip1" to 3L, "bsStrait" to 4L,
                    "drop1" to 5L, "cargoTank" to 6L, "ms1" to 7L, "ms2" to 20L, "hms1" to 8L,
                    "hSub1" to 9L, "aaGun" to 10L, "bmb1" to 11L,
                    "eTankStrait" to 12L, "eShip" to 13L, "eAirTarget" to 14L,
                    "eAir2" to 15L, "eSub1" to 16L, "eSub2" to 17L, "eSub3" to 18L, "eTargetHms" to 19L,
                ),
                100L,
            ),
            EconomyContract(mapOf("p1" to 600000L, "p2" to 0L)),
            MaintenanceContract(basePrices),
        )
        val initResult = SimulationContext.initialize(scenario)
        val ctx = assertIs<InitResult.Accepted>(initResult, "SimulationContext.initialize failed: $initResult").context
        try {
            var tick = 0L
            val soundEvents = mutableSetOf<String>()
            val bsEvents = mutableListOf<String>()
            var hmsEnergyDrained = false
            fun stepOne(): Observation {
                tick += 1L
                val obs = ctx.advance(Step(tick, 1.0, "sim-tick"))
                obs.soundTriggers.forEach { soundEvents += it.eventId }
                obs.events.filter { it.unitId == "bsStrait" || it.unitId == "drop1" || it.kind.contains("path", true) || it.kind.contains("unload", true) }.forEach {
                    bsEvents += "$tick:${it.kind}:${it.unitId}"
                }
                val hms = obs.units.firstOrNull { it.unitId == "hms1" }
                if (hms?.energy?.current?.let { it < 3.9f } == true) hmsEnergyDrained = true
                return obs
            }
            fun stepN(n: Int) { repeat(n) { stepOne() } }
            fun stepUntil(maxTicks: Int, cond: (Observation) -> Boolean): Observation {
                var latest = ctx.observe()
                var count = 0
                while (count < maxTicks && !cond(latest)) {
                    latest = stepOne()
                    count += 1
                }
                return latest
            }
            fun nonce(tag: Int): String = tag.toString(16).padStart(32, '0')

            // 1. Builder builds airFactory -> upgrades airFactoryT2
            assertIs<ActionResult.Accepted>(ctx.submit(BuildAction("mk-af", "p1", "bld1", "airFactory", Position(220.0, 320.0), nonce(1), ctx.world)))
            val obsAf = stepUntil(3000) { obs -> obs.units.any { it.typeId == "airFactory" && it.constructionProgress >= 1f } }
            val af = obsAf.units.firstOrNull { it.typeId == "airFactory" && it.constructionProgress >= 1f }
                ?: error("airFactory did not finish building at tick $tick; units=${obsAf.units.map { it.unitId to it.typeId to it.constructionProgress }}")
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("up-af2", "p1", af.unitId, "upgrade_t2", ctx.world)))
            stepUntil(4000) { obs -> obs.units.any { it.unitId == af.unitId && it.typeId == "airFactoryT2" } }

            // 2. builderShip builds seaFactory on water -> cross-shore landFactory -> upgrade seaFactoryT2
            assertIs<ActionResult.Accepted>(ctx.submit(BuildAction("mk-sf", "p1", "bShip1", "seaFactory", Position(620.0, 260.0), nonce(2), ctx.world)))
            val obsSf = stepUntil(3500) { obs -> obs.units.any { it.typeId == "seaFactory" && it.constructionProgress >= 1f } }
            val sf = obsSf.units.firstOrNull { it.typeId == "seaFactory" && it.constructionProgress >= 1f }
                ?: error("seaFactory did not finish building at tick $tick; units=${obsSf.units.map { it.unitId to it.typeId to it.constructionProgress }}")
            // builderShip cross-shore build on land at (440, 300)
            assertIs<ActionResult.Accepted>(ctx.submit(BuildAction("bs-shore-lf", "p1", "bShip1", "landFactory", Position(440.0, 300.0), nonce(3), ctx.world)))
            stepUntil(3500) { obs -> obs.units.any { it.typeId == "landFactory" && it.constructionProgress >= 1f } }
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("up-sf2", "p1", sf.unitId, "upgrade_t2", ctx.world)))
            stepUntil(4500) { obs -> obs.units.any { it.unitId == sf.unitId && it.typeId == "seaFactoryT2" } }

            // 3. Produce ALL 11 air units from airFactoryT2
            val airRoster = listOf(
                "c_helicopter", "lightGunship", "c_interceptor", "dropship", "gunShip",
                "amphibiousJet", "heavyInterceptor", "spyDrone", "missileAirship", "bomber", "aaBeamGunship",
            )
            val beforeAir = ctx.observe().units.filter { it.ownerPlayerId == "p1" }.groupingBy { it.typeId }.eachCount()
            val seenAirIds = ctx.observe().units.mapTo(HashSet()) { it.unitId }
            for ((idx, prod) in airRoster.withIndex()) {
                assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("p-air-$prod", "p1", af.unitId, prod, nonce(100 + idx), ctx.world)), "Produce $prod rejected")
                val obs = stepUntil(4500) { o -> o.units.any { it.ownerPlayerId == "p1" && it.unitId !in seenAirIds && it.typeId == prod } }
                val spawned = obs.units.filter { it.ownerPlayerId == "p1" && it.unitId !in seenAirIds && it.typeId == prod }
                assertTrue(spawned.isNotEmpty(), "Expected airFactoryT2 to produce $prod")
                for (u in spawned) {
                    seenAirIds += u.unitId
                    ctx.submit(MoveAction("disp-a-${u.unitId}", "p1", u.unitId, Position(1400.0 + (idx % 4) * 55.0, 120.0 + (idx / 4) * 55.0), ctx.world))
                }
                stepN(80)
            }
            val afterAir = ctx.observe().units.filter { it.ownerPlayerId == "p1" }.groupingBy { it.typeId }.eachCount()
            for (prod in airRoster) assertTrue((afterAir[prod] ?: 0) >= (beforeAir[prod] ?: 0) + 1, "Missing air $prod")

            // 4. Produce ALL 11 sea units from seaFactoryT2
            val seaRoster = listOf(
                "builderShip", "lightSub", "gunBoat", "missileShip", "hovercraft", "battleShip",
                "attackSubmarine", "heavyAAShip", "heavyBattleship", "heavySub", "heavyMissileShip",
            )
            val beforeSea = ctx.observe().units.filter { it.ownerPlayerId == "p1" }.groupingBy { it.typeId }.eachCount()
            val seenSeaIds = ctx.observe().units.mapTo(HashSet()) { it.unitId }
            for ((idx, prod) in seaRoster.withIndex()) {
                assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("p-sea-$prod", "p1", sf.unitId, prod, nonce(200 + idx), ctx.world)), "Produce $prod rejected")
                val obs = stepUntil(5500) { o -> o.units.any { it.ownerPlayerId == "p1" && it.unitId !in seenSeaIds && it.typeId == prod } }
                val spawned = obs.units.filter { it.ownerPlayerId == "p1" && it.unitId !in seenSeaIds && it.typeId == prod }
                assertTrue(spawned.isNotEmpty(), "Expected seaFactoryT2 to produce $prod")
                for (u in spawned) {
                    seenSeaIds += u.unitId
                    ctx.submit(MoveAction("disp-s-${u.unitId}", "p1", u.unitId, Position(1450.0 + (idx % 4) * 70.0, 420.0 + (idx / 4) * 90.0), ctx.world))
                }
                stepN(120)
            }
            val afterSea = ctx.observe().units.filter { it.ownerPlayerId == "p1" }.groupingBy { it.typeId }.eachCount()
            for (prod in seaRoster) assertTrue((afterSea[prod] ?: 0) >= (beforeSea[prod] ?: 0) + 1, "Missing sea $prod")

            // 5. heavyMissileShip produces lightSub mobile & aaBeamGunship toggles afterburn
            assertIs<ActionResult.Accepted>(ctx.submit(ProduceAction("hms-sub", "p1", "hms1", "lightSub", nonce(300), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("aa-burn", "p1", "aaGun", "afterBurn", ctx.world)))
            stepUntil(2000) { obs -> obs.units.any { it.unitId == "aaGun" && it.typeId == "aaBeamGunship_afterburn" } }
            assertEquals("aaBeamGunship_afterburn", ctx.observe().units.firstOrNull { it.unitId == "aaGun" }?.typeId, "aaGun missing")

            // 6. battleShip transits narrow strait (x=1040..1100, y=440..600) & sinks eShip
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("strait-go", "p1", "bsStrait", Position(1200.0, 500.0), ctx.world)))
            // Dropship loads cargoTank, flies onto land, & unloads onto land
            assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("drop-load", "p1", "cargoTank", "drop1", LoadDirection.INTO, ctx.world)))
            stepUntil(600) { obs -> obs.units.firstOrNull { it.unitId == "cargoTank" }?.carriedBy == "drop1" }
            assertEquals("drop1", ctx.observe().units.firstOrNull { it.unitId == "cargoTank" }?.carriedBy, "cargoTank not carried")
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("drop-fly", "p1", "drop1", Position(280.0, 520.0), ctx.world)))
            stepUntil(600) { obs ->
                val d = obs.units.firstOrNull { it.unitId == "drop1" }
                d != null && kotlin.math.hypot(d.position.x - 280.0, d.position.y - 520.0) < 35.0
            }
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("drop-stop", "p1", "drop1", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UnloadAction("drop-unload", "p1", "drop1", true, ctx.world)))
            // Bomber attacks land tank & sub
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("bmb-fly", "p1", "bmb1", Position(360.0, 1180.0), ctx.world)))
            stepUntil(3000) { obs ->
                listOf("eShip", "eAirTarget", "eAir2", "eSub1", "eSub2", "eSub3", "eTargetHms")
                    .none { id -> obs.units.any { it.unitId == id && it.alive } } &&
                    (obs.units.firstOrNull { it.unitId == "bsStrait" }?.position?.x ?: 0.0) > 1100.0 &&
                    obs.units.firstOrNull { it.unitId == "cargoTank" }?.carriedBy == null
            }

            val obsEnd = ctx.observe()
            val bsNow = obsEnd.units.firstOrNull { it.unitId == "bsStrait" }
            val aliveEnemies = obsEnd.units.filter { it.ownerPlayerId == "p2" && it.alive }.map { it.unitId to it.position }
            assertTrue((bsNow?.position?.x ?: 0.0) > 1100.0,
                "battleShip must clear narrow strait smoothly: bsNow=$bsNow bsEvents=${bsEvents.takeLast(15)} aliveEnemies=$aliveEnemies")
            val dropNow = obsEnd.units.firstOrNull { it.unitId == "drop1" }
            assertEquals(null, obsEnd.units.firstOrNull { it.unitId == "cargoTank" }?.carriedBy,
                "dropship must unload cargoTank on land: dropNow=$dropNow dropEvents=${bsEvents.filter { "drop1" in it || "unload" in it }}")
            assertTrue((dropNow?.height ?: 99.0) < 4.0, "dropship must land (height < 4) before unloading: height=${dropNow?.height}")
            for (deadId in listOf("eShip", "eAirTarget", "eAir2", "eSub1", "eSub2", "eSub3", "eTargetHms")) {
                assertFalse(obsEnd.units.any { it.unitId == deadId && it.alive }, "Expected $deadId destroyed")
            }
            assertTrue(hmsEnergyDrained, "Expected heavyMissileShip energy salvo drain")
            assertTrue((afterSea["lightSub"] ?: 0) + 1 <= obsEnd.units.count { it.typeId == "lightSub" && it.ownerPlayerId == "p1" },
                "heavyMissileShip must mobile-produce lightSub")
            assertTrue("reforge:events/cannon-fire" in soundEvents, "Expected battleShip cannon-fire sound: $soundEvents")
            assertTrue("reforge:events/naval-missile-fire" in soundEvents, "Expected naval-missile-fire sound: $soundEvents")
            assertTrue("reforge:events/unit-explode" in soundEvents || "reforge:events/unit-explode-small" in soundEvents,
                "Expected explosion death sounds: $soundEvents")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `mechanism closures cover afterburn 25s cooldown dropship landing fall hovercraft dual speed and sub surface split`() {
        val pack = corePack()
        val defs = pack.units
        val requiredBuildingIds = MaintenanceContract.requiredBuildingTypeIds(defs)
        val basePrices = requiredBuildingIds.associateWith { id ->
            defs.getValue(id).construction?.price ?: defs.getValue(id).build?.price ?: 0L
        }
        val scenario = Scenario(
            "p019-007-closures",
            bayAndStraitMap(80, 60, tileImage = pack.units.getValue("scout").imagePath),
            defs,
            listOf(Player("p1", PlayerControl.LOCAL, "P1"), Player("p2", PlayerControl.LOCAL, "P2")),
            listOf(
                UnitSpawn("aa1", "p1", "aaBeamGunship", Position(200.0, 200.0), 0.0),
                UnitSpawn("drop1", "p1", "dropship", Position(220.0, 400.0), 0.0),
                UnitSpawn("tk1", "p1", "c_tank", Position(240.0, 400.0), 0.0),
                UnitSpawn("dropDead", "p1", "dropship", Position(700.0, 200.0), 0.0),
                UnitSpawn("eAa", "p2", "aaBeamGunship", Position(760.0, 200.0), 270.0),
                UnitSpawn("hcWater", "p1", "hovercraft", Position(720.0, 700.0), 90.0),
                UnitSpawn("hcLand", "p1", "hovercraft", Position(180.0, 700.0), 90.0),
                UnitSpawn("eSubTarget", "p2", "battleShip", Position(960.0, 860.0), 270.0),
                UnitSpawn("hSub1", "p1", "heavySub", Position(560.0, 860.0), 90.0, initialSubmarineSurfaced = false),
                UnitSpawn("topShip", "p1", "battleShip", Position(562.0, 860.0), 90.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            CombatContract(
                2026071, -1,
                mapOf(
                    "aa1" to 1L, "drop1" to 2L, "tk1" to 3L, "dropDead" to 4L, "eAa" to 5L,
                    "hcWater" to 6L, "hcLand" to 7L, "eSubTarget" to 8L, "hSub1" to 9L, "topShip" to 10L,
                ),
                100L,
            ),
            EconomyContract(mapOf("p1" to 100000L, "p2" to 0L)),
            MaintenanceContract(basePrices),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            var tick = 0L
            var dropDeadHeightAtDeath: Double? = null
            fun stepN(n: Int): Observation {
                var obs = ctx.observe()
                repeat(n) {
                    tick += 1L
                    obs = ctx.advance(Step(tick, 1.0, "sim-tick"))
                    val dd = obs.units.firstOrNull { it.unitId == "dropDead" }
                    if (dd != null && !dd.alive && dropDeadHeightAtDeath == null) {
                        dropDeadHeightAtDeath = dd.height
                    }
                }
                return obs
            }
            fun unit(obs: Observation, id: String) = obs.units.firstOrNull { it.unitId == id }

            // 1. Afterburn 25s cooldown (25000ms), manual cancelBurn, & ENERGY_EMPTY auto-revert
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("ab-1", "p1", "aa1", "afterBurn", ctx.world)))
            var obs = stepN(10)
            assertEquals("aaBeamGunship_afterburn", unit(obs, "aa1")?.typeId)
            val abCooldownMs = unit(obs, "aa1")?.unitActions?.actions?.firstOrNull { it.name == "afterBurn" }?.cooldownRemaining ?: 0
            assertTrue(abCooldownMs > 20_000, "afterBurn 25s cooldown must be in ms (>20000ms), got $abCooldownMs")
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("ab-cancel", "p1", "aa1", "cancelBurn", ctx.world)))
            obs = stepN(2)
            assertEquals("aaBeamGunship", unit(obs, "aa1")?.typeId, "cancelBurn must revert aa1 to normal form")
            obs = stepN(120)
            assertIs<ActionResult.Rejected>(ctx.submit(UnitAction("ab-early", "p1", "aa1", "afterBurn", ctx.world)),
                "afterBurn must remain locked during 25s cooldown (~1.9s elapsed)")
            // Wait remaining cooldown (>25s = ~1600 ticks at 16ms/tick), reactivate and wait for ENERGY_EMPTY auto-revert
            obs = stepN(1600)
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("ab-2", "p1", "aa1", "afterBurn", ctx.world)))
            obs = stepN(10)
            assertEquals("aaBeamGunship_afterburn", unit(obs, "aa1")?.typeId)
            var autoReverted = false
            for (i in 0 until 500) {
                obs = stepN(1)
                if (unit(obs, "aa1")?.typeId == "aaBeamGunship") {
                    autoReverted = true
                    break
                }
            }
            assertTrue(autoReverted, "ENERGY_EMPTY must automatically revert aaBeamGunship_afterburn to aaBeamGunship")

            // 2. Dropship holds unload timer while airborne (>= 4f), lands < 4f, & slow death fall
            assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("d-load", "p1", "tk1", "drop1", LoadDirection.INTO, ctx.world)))
            for (i in 0 until 200) {
                obs = stepN(1)
                if (unit(obs, "tk1")?.carriedBy == "drop1") break
            }
            assertEquals("drop1", unit(obs, "tk1")?.carriedBy)
            // Fly briefly so dropship climbs to cruising height ~35
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("d-fly", "p1", "drop1", Position(120.0, 200.0), ctx.world)))
            obs = stepN(100)
            assertTrue((unit(obs, "drop1")?.height ?: 0.0) > 25.0, "Expected drop1 to climb >25, was ${unit(obs, "drop1")?.height}")
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("d-stop", "p1", "drop1", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UnloadAction("d-unload", "p1", "drop1", true, ctx.world)))
            obs = stepN(10)
            assertTrue((unit(obs, "drop1")?.height ?: 0.0) >= 4.0)
            assertEquals(30f, unit(obs, "drop1")?.transport?.unloadRemaining, "Must not tick unload countdown while height >= 4")
            var unloadedAtHeight = 99.0
            for (i in 0 until 300) {
                obs = stepN(1)
                if (unit(obs, "tk1")?.carriedBy == null) {
                    unloadedAtHeight = unit(obs, "drop1")?.height ?: 99.0
                    break
                }
            }
            assertEquals(null, unit(obs, "tk1")?.carriedBy)
            assertTrue(unloadedAtHeight < 4.0, "Dropship must land (<4.0) before unloading, was $unloadedAtHeight")

            // Check slow death fall recorded cleanly on dropDead killed by eAa earlier
            assertTrue((dropDeadHeightAtDeath ?: 0.0) > 15.0, "dropship death must preserve altitude for slow death fall (got $dropDeadHeightAtDeath)")
            val deadDrop = unit(obs, "dropDead")
            assertNotNull(deadDrop)
            assertFalse(deadDrop.alive, "eAa should have shot down dropDead")
            assertTrue(deadDrop.height <= -10.0, "Slow death fall over water settles dropDead wreck below -10 (was ${deadDrop.height})")

            // 3. Hovercraft water (1.2) vs land (0.9) dual speed
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("hc-w", "p1", "hcWater", Position(980.0, 700.0), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("hc-l", "p1", "hcLand", Position(360.0, 700.0), ctx.world)))
            var maxWaterSpeed = 0.0
            var maxLandSpeed = 0.0
            for (i in 0 until 80) {
                obs = stepN(1)
                maxWaterSpeed = maxOf(maxWaterSpeed, unit(obs, "hcWater")?.speed ?: 0.0)
                maxLandSpeed = maxOf(maxLandSpeed, unit(obs, "hcLand")?.speed ?: 0.0)
            }
            assertTrue(maxWaterSpeed > 1.1 && maxLandSpeed in 0.85..0.95 && maxWaterSpeed > maxLandSpeed + 0.2,
                "Expected hovercraft waterSpeed~1.2 ($maxWaterSpeed) > landSpeed~0.9 ($maxLandSpeed)")

            // 4. heavySub BuoyantDepenetration on surface + heavySub torpedo split sinks enemy ship & wreck sinks <= -10
            assertIs<ActionResult.Accepted>(ctx.submit(SubmarineDepthAction("sub-surf", "p1", "hSub1", true, ctx.world)))
            var surfaced = false
            for (i in 0 until 400) {
                obs = stepN(1)
                val hs = unit(obs, "hSub1")
                val hsSub = hs?.submarine
                val ship = unit(obs, "topShip")
                if (hs != null && hsSub != null && !hsSub.underwater && hsSub.surfacePresentation && ship != null && ship.alive) {
                    val dist = kotlin.math.hypot(hs.position.x - ship.position.x, hs.position.y - ship.position.y)
                    assertTrue(dist >= 30.0, "BuoyantDepenetration must separate surfacing heavySub from battleShip (dist=$dist)")
                    surfaced = true
                    break
                }
            }
            assertTrue(surfaced, "heavySub must surface cleanly via BuoyantDepenetration")
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("top-clear", "p1", "topShip", Position(520.0, 720.0), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("sub-hunt", "p1", "hSub1", Position(820.0, 860.0), ctx.world)))
            var targetSunk = false
            for (i in 0 until 1500) {
                obs = stepN(1)
                val target = unit(obs, "eSubTarget")
                if (target != null && !target.alive && target.height <= -10.0) {
                    targetSunk = true
                    break
                }
            }
            assertTrue(targetSunk, "heavySub torpedo split must sink eSubTarget and WaterBody.advanceCorpse settle <= -10")
        } finally {
            ctx.close()
        }
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.benchmarks.*
import com.rustedwarfare.reforge.core.sim.economy.*

class EngP019008EcoDefenseCoreModTest {
    private data class ExpectedBuildingStats(
        val hp: Double,
        val shield: Float?,
        val selfRegen: Float,
        val price: Long,
        val rate: Float,
        val radius: Double,
        val footprint: BuildingFootprint,
        val constructionFootprint: BuildingFootprint,
        val anchor: FootprintAnchor?,
        val sight: Int,
        val incomePerSec: Double,
        val zhName: String,
        val enName: String,
        val maxRange: Double?,
        val dmg: Double?,
        val areaDmg: Float?,
        val land: Boolean,
        val air: Boolean,
        val shootSound: String?,
    )

    private fun corePack(): LoadedContentPack = when (val result = ContentLoader.loadBuiltInCorePack()) {
        is ContentResult.Success -> result.value
        is ContentResult.Failure -> error("Failed to load built-in reforge:core pack: ${result.error}")
    }

    private fun testMap(
        pack: LoadedContentPack,
        w: Int = 80,
        h: Int = 60,
        poolCoords: List<Pair<Int, Int>> = emptyList(),
    ): MapDefinition {
        val sampleImg = pack.units.getValue("commandCenter").imagePath
        val tileLand = TileSetDefinition(1, "land", 20, 20, sampleImg, emptySet(), hoverBlockedTileIds = emptySet(), overCliffBlockedTileIds = emptySet(), waterTileIds = emptySet(), tileCount = 1, columns = 1)
        val tileWater = TileSetDefinition(2, "water", 20, 20, sampleImg, emptySet(), hoverBlockedTileIds = emptySet(), overCliffBlockedTileIds = emptySet(), waterTileIds = setOf(0), tileCount = 1, columns = 1)
        val tilePool = TileSetDefinition(3, "pool", 20, 20, sampleImg, emptySet(), hoverBlockedTileIds = emptySet(), overCliffBlockedTileIds = emptySet(), waterTileIds = emptySet(), resourcePoolTileIds = setOf(0), tileCount = 1, columns = 1)
        val pools = BooleanArray(w * h)
        for ((px, py) in poolCoords) pools[py * w + px] = true
        val water = BooleanArray(w * h) { idx -> (idx % w) >= w - 12 }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(tileLand, tileWater, tilePool),
            groundGids = IntArray(w * h) { idx ->
                when {
                    pools[idx] -> 3
                    water[idx] -> 2
                    else -> 1
                }
            },
            blocking = BlockingGrid(w, h, BooleanArray(w * h) { water[it] }),
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { !water[it] }),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h)),
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { water[it] }),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h)),
            resourcePoolsOverride = pools,
            waterCellsOverride = water,
            nativeLiquidCellsOverride = water,
        )
    }

    @Test
    fun `reforge core batch 3 26 economy outpost repairbay defense and silo units match DEC-UI004-001 100 percent`() {
        val pack = corePack()
        val defs = pack.units
        assertTrue(defs.size >= 82, "Expected >= 82 units in reforge:core after Batch 3, got ${defs.size}")

        val fp0 = BuildingFootprint(0, 0, 0, 0)
        val fp1 = BuildingFootprint(-1, -1, 1, 1)
        val fp2 = BuildingFootprint(0, 0, 1, 1)
        val fpNuke = BuildingFootprint(-2, -1, 2, 2)
        val a10 = FootprintAnchor(10f, 10f)
        val a20 = FootprintAnchor(20f, 20f)

        val expected = mapOf(
            "extractorT1" to ExpectedBuildingStats(800.0, null, 0f, 700L, 0.001f, 18.0, fp0, fp0, a10, 15, 12.0, "资源抽取器", "Extractor", null, null, null, false, false, null),
            "extractorT2" to ExpectedBuildingStats(1000.0, null, 0f, 2100L, 0.001f, 18.0, fp0, fp0, a10, 15, 18.0, "资源抽取器", "Extractor", null, null, null, false, false, null),
            "extractorT3" to ExpectedBuildingStats(2000.0, null, 0f, 6100L, 0.001f, 18.0, fp0, fp0, a10, 15, 30.0, "资源抽取器", "Extractor", null, null, null, false, false, null),
            "extractorT3_overclocked" to ExpectedBuildingStats(1100.0, null, 0f, 14100L, 0.001f, 18.0, fp0, fp0, a10, 15, 45.0, "资源抽取器", "Extractor", null, null, null, false, false, null),
            "extractorT3_reinforced" to ExpectedBuildingStats(4700.0, 800f, 0.1f, 10100L, 0.001f, 18.0, fp0, fp0, a10, 15, 30.0, "资源抽取器", "Extractor", null, null, null, false, false, null),
            "fabricatorT1" to ExpectedBuildingStats(500.0, null, 0f, 2200L, 0.0005f, 20.0, fp1, fp1, a10, 15, 3.0, "资源制造仪", "Fabricator", null, null, null, false, false, null),
            "fabricatorT2" to ExpectedBuildingStats(1000.0, null, 0f, 6600L, 0.0004f, 20.0, fp1, fp1, a10, 15, 10.5, "资源制造仪", "Fabricator", null, null, null, false, false, null),
            "fabricatorT3" to ExpectedBuildingStats(2200.0, null, 0f, 14100L, 0.0003f, 20.0, fp1, fp1, a10, 15, 21.0, "资源制造仪", "Fabricator", null, null, null, false, false, null),
            "outpostT1" to ExpectedBuildingStats(1500.0, null, 0f, 1500L, 0.0005f, 20.0, fp1, fp1, null, 34, 0.0, "瞭望塔", "Watch Tower", null, null, null, false, false, null),
            "outpostT2" to ExpectedBuildingStats(1500.0, null, 0f, 3500L, 0.0003f, 20.0, fp1, fp1, null, 44, 0.0, "瞭望塔 T2", "Watch Tower T2", null, null, null, false, false, null),
            "repairbay" to ExpectedBuildingStats(1000.0, null, 0f, 1500L, 0.001f, 30.0, fp1, fp1, null, 15, 0.0, "修复湾", "Repair Bay", null, null, null, false, false, null),
            "laserDefence" to ExpectedBuildingStats(500.0, null, 0f, 1200L, 0.001f, 19.0, fp2, fp2, a20, 15, 0.0, "激光防御塔", "Laser Shield", null, null, null, false, false, null),
            "nukeLauncherC" to ExpectedBuildingStats(1500.0, null, 0f, 45000L, 0.001f, 35.0, fp1, fpNuke, null, 15, 0.0, "核弹发射井", "Nuke Launcher", null, null, null, false, false, null),
            "antiNukeLauncherC" to ExpectedBuildingStats(2800.0, null, 0f, 15000L, 0.001f, 35.0, fp1, fp1, null, 15, 0.0, "反核防御", "Anti-Nuke Defence", null, null, null, false, false, null),
            "c_turret_t1" to ExpectedBuildingStats(700.0, null, 0f, 500L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "炮塔", "Turret", 165.0, 41.0, null, true, false, "reforge:events/autocannon-fire"),
            "c_turret_t2_gun" to ExpectedBuildingStats(1100.0, null, 0f, 1500L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "机枪 T2", "Turret T2", 185.0, 44.0, null, true, false, "reforge:events/autocannon-fire"),
            "c_turret_t3_gun" to ExpectedBuildingStats(3900.0, null, 0.1f, 12500L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "重机枪塔 T3", "Turret T3", 320.0, 40.0, null, true, false, "reforge:events/autocannon-fire"),
            "c_turret_t1_artillery" to ExpectedBuildingStats(1000.0, null, 0f, 2100L, 0.0008f, 16.0, fp2, fp2, a20, 20, 0.0, "火炮", "Artillery", 350.0, 0.0, 80f, true, false, "reforge:events/cannon-fire"),
            "c_turret_t2_artillery" to ExpectedBuildingStats(1800.0, null, 0f, 11100L, 0.0008f, 16.0, fp2, fp2, a20, 26, 0.0, "火炮 T2", "Artillery T2", 460.0, 0.0, 140f, true, false, "reforge:events/cannon-fire"),
            "c_turret_t1_lightning" to ExpectedBuildingStats(1500.0, null, 0f, 2700L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "闪电炮塔", "Lightning", 210.0, 150.0, null, true, false, "reforge:events/lightning-burst"),
            "c_turret_t2_lightning" to ExpectedBuildingStats(2700.0, null, 0f, 10700L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "闪电炮塔 T2", "Lightning T2", 250.0, 310.0, null, true, false, "reforge:events/lightning-burst"),
            "c_turret_t2_flame" to ExpectedBuildingStats(1600.0, null, 0.16f, 1200L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "火焰喷射器", "Flamethrower", 155.0, 0.0, 4f, true, false, null),
            "c_antiAirTurret" to ExpectedBuildingStats(800.0, null, 0f, 600L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "防空炮塔", "Anti-air Turret", 250.0, 60.0, null, false, true, "reforge:events/naval-missile-fire"),
            "c_antiAirTurretT2" to ExpectedBuildingStats(1400.0, null, 0f, 1800L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "T2 - 防空炮塔", "Anti-air T2", 320.0, 60.0, null, false, true, "reforge:events/naval-missile-fire"),
            "c_antiAirTurretT3" to ExpectedBuildingStats(3900.0, null, 0f, 12800L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "T3 - 防空炮塔", "Anti-air T3", 400.0, 200.0, null, false, true, "reforge:events/naval-missile-fire"),
            "antiAirTurretFlak" to ExpectedBuildingStats(2200.0, 800f, 0f, 4600L, 0.0008f, 16.0, fp2, fp2, a20, 15, 0.0, "T2 - 高射炮", "Anti-air Flak", 200.0, 0.0, 80f, false, true, "reforge:events/naval-main-fire"),
        )
        assertEquals(26, expected.size)

        for ((id, exp) in expected) {
            val d = defs.getValue(id)
            assertEquals(exp.hp, d.maximumHealth, "$id hp")
            assertEquals(exp.shield, d.shield?.maximum, "$id shield")
            assertEquals(exp.selfRegen, d.selfRegenRate, 1e-4f, "$id selfRegenRate")
            assertEquals(exp.price, d.construction?.price, "$id price")
            assertEquals(exp.rate, d.construction?.rate, "$id buildSpeed")
            assertEquals(exp.radius, d.radius, "$id radius")
            val b = assertNotNull(d.building, "$id must be a building")
            assertEquals(exp.footprint, b.footprint, "$id footprint")
            assertEquals(exp.constructionFootprint, b.placementFootprint, "$id constructionFootprint")
            assertEquals(exp.anchor, b.anchor, "$id anchor")
            assertEquals(exp.sight, d.fogOfWarSightRange, "$id sight")
            assertEquals(exp.incomePerSec, d.passiveIncomePerSecond, 0.05, "$id incomePerSec")
            assertEquals(exp.zhName, d.displayTextZh, "$id displayTextZh")
            assertEquals(exp.enName, d.displayText, "$id displayText")
            if (exp.maxRange != null) {
                val c = assertNotNull(d.combat, "$id combat")
                assertEquals(exp.maxRange, c.attackRange, "$id attackRange")
                val active = c.namedWeapons!!.ordered.filter { it.canShoot }
                assertTrue(active.isNotEmpty(), "$id active weapons")
                assertEquals(exp.dmg, active.first().projectile.directDamage, "$id directDamage")
                assertEquals(exp.areaDmg, active.first().projectile.ground?.areaDamage ?: active.first().projectile.splash?.damage, "$id areaDamage")
                assertEquals(exp.land, d.canAttackLandUnits, "$id land")
                assertEquals(exp.air, d.canAttackFlyingUnits, "$id air")
                assertEquals(exp.shootSound, active.first().fireSound?.eventId, "$id sound")
            }
        }

        // Check overrideAndReplace completeness across Table 2A for Batch 3
        for ((orig, repl) in mapOf(
            "extractor" to "extractorT1",
            "fabricator" to "fabricatorT1",
            "turret" to "c_turret_t1",
            "turretT2" to "c_turret_t2_gun",
            "turretT3" to "c_turret_t3_gun",
            "turret_artillery" to "c_turret_t1_artillery",
            "turret_flamethrower" to "c_turret_t2_flame",
            "antiAirTurret" to "c_antiAirTurret",
            "antiAirTurretT2" to "c_antiAirTurretT2",
            "NukeLaucher" to "nukeLauncherC",
            "AntiNukeLaucher" to "antiNukeLauncherC",
        )) {
            assertEquals(repl, CoreModCatalog.resolveUnitId(orig, defs), "Expected alias $orig -> $repl")
        }
        assertEquals("reforge:events/point-defense-intercept", defs.getValue("laserDefence").pointDefense!!.fireSound!!.eventId)
    }

    @Test
    fun `building upgrade DAG reaches all branches without cycles and blocks outpostT2 self loop`() {
        val pack = corePack()
        val defs = pack.units
        val map = testMap(pack)
        val scenario = Scenario(
            "b3-dag", map, defs,
            listOf(Player("p1", PlayerControl.LOCAL, "a")), emptyList(),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0), economyContract = EconomyContract(mapOf("p1" to 100000L)),
            combatContract = CombatContract(1, -1, emptyMap(), 1L),
        )
        assertNull(UpgradeRules.validate(scenario), "All reforge:core building upgrade/refund trees must pass UpgradeRules")

        // BFS from every constructor root reaches every upgradeable building & form
        val roots = setOf("extractorT1", "fabricatorT1", "outpostT1", "c_turret_t1", "c_antiAirTurret")
        val reachable = linkedSetOf<String>()
        val q = ArrayDeque(roots)
        while (q.isNotEmpty()) {
            val cur = q.removeFirst()
            if (!reachable.add(cur)) continue
            defs.getValue(cur).upgrades?.actions.orEmpty().forEach { q.addLast(it.targetTypeId) }
        }
        assertEquals(
            setOf(
                "extractorT1", "extractorT2", "extractorT3", "extractorT3_overclocked", "extractorT3_reinforced",
                "fabricatorT1", "fabricatorT2", "fabricatorT3",
                "outpostT1", "outpostT2",
                "c_turret_t1", "c_turret_t2_gun", "c_turret_t3_gun", "c_turret_t1_artillery", "c_turret_t2_artillery",
                "c_turret_t1_lightning", "c_turret_t2_lightning", "c_turret_t2_flame",
                "c_antiAirTurret", "c_antiAirTurretT2", "c_antiAirTurretT3", "antiAirTurretFlak",
            ),
            reachable,
        )
        assertNull(defs.getValue("outpostT2").upgrades, "outpostT2 must NOT self-upgrade in a loop")
    }

    @Test
    fun `extractor overclock refund outpost sight and multi-branch turret upgrades execute end to end`() {
        val pack = corePack()
        val defs = pack.units
        val map = testMap(pack, poolCoords = listOf(10 to 10))
        val spawns = listOf(
            UnitSpawn("b1", "p1", "builder", Position(150.0, 260.0), 90.0),
            UnitSpawn("ext", "p1", "extractorT3", ConstructionPlacement.snap(Position(210.0, 210.0), defs.getValue("extractorT3").building!!.anchor), 90.0),
            UnitSpawn("out", "p1", "outpostT1", Position(400.0, 200.0), 90.0),
            UnitSpawn("aa", "p1", "c_antiAirTurret", ConstructionPlacement.snap(Position(300.0, 320.0), defs.getValue("c_antiAirTurret").building!!.anchor), 90.0),
            UnitSpawn("lt", "p1", "c_turret_t1_lightning", ConstructionPlacement.snap(Position(380.0, 320.0), defs.getValue("c_turret_t1_lightning").building!!.anchor), 90.0),
            UnitSpawn("pd", "p1", "laserDefence", ConstructionPlacement.snap(Position(220.0, 340.0), defs.getValue("laserDefence").building!!.anchor), 90.0),
            UnitSpawn("bay", "p1", "repairbay", Position(750.0, 200.0), 90.0),
            UnitSpawn("dmgTank", "p1", "heavyTank", Position(820.0, 200.0), 90.0),
            UnitSpawn("eScout", "p2", "c_tank", Position(910.0, 200.0), 270.0),
            UnitSpawn("silo", "p1", "nukeLauncherC", Position(260.0, 140.0), 90.0),
            UnitSpawn("anti", "p2", "antiNukeLauncherC", Position(620.0, 480.0), 270.0),
            UnitSpawn("eAir", "p2", "c_interceptor", Position(480.0, 320.0), 270.0),
            UnitSpawn("eShield", "p2", "heavyHoverTank", Position(480.0, 320.0), 270.0),
            UnitSpawn("eArty", "p2", "c_turret_t1_artillery", ConstructionPlacement.snap(Position(140.0, 480.0), defs.getValue("c_turret_t1_artillery").building!!.anchor), 0.0),
        )
        val scene = Scenario(
            "b3-e2e", map, defs,
            listOf(Player("p1", PlayerControl.LOCAL, "a"), Player("p2", PlayerControl.LOCAL, "b")),
            spawns,
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
            economyContract = EconomyContract(mapOf("p1" to 80000L, "p2" to 25000L)),
            combatContract = CombatContract(77, -1, spawns.mapIndexed { i, u -> u.unitId to (i + 1L) }.toMap(), 20L),
            automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, true),
        )
        val init = SimulationContext.initialize(scene)
        assertIs<InitResult.Accepted>(init)
        val ctx = init.context
        try {
            var step = 0L
            val seenSounds = linkedSetOf<String>()
            var dmgTankMinHp = Double.MAX_VALUE
            fun advanceStep() {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                obs.soundTriggers.forEach { seenSounds += it.eventId }
                obs.units.firstOrNull { it.unitId == "dmgTank" }?.health?.let { h ->
                    if (h < dmgTankMinHp) dmgTankMinHp = h
                }
            }
            // Overclock extractorT3 (-8000), step until complete, then refund (+4000)
            val beforeOverclock = checkNotNull(ctx.observePlayer(ctx.world, "p1").balance)
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("up-oc", "p1", "ext", "overclock", ctx.world)))
            assertEquals(beforeOverclock - 8000L, checkNotNull(ctx.observePlayer(ctx.world, "p1").balance))
            while (ctx.observe().units.single { it.unitId == "ext" }.typeId != "extractorT3_overclocked" && step < 6000L) {
                advanceStep()
            }
            assertEquals("extractorT3_overclocked", ctx.observe().units.single { it.unitId == "ext" }.typeId)
            val beforeRefund = checkNotNull(ctx.observePlayer(ctx.world, "p1").balance)
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("ref-oc", "p1", "ext", "refund", ctx.world)))
            while (ctx.observe().units.single { it.unitId == "ext" }.typeId != "extractorT3" && step < 10000L) {
                advanceStep()
            }
            assertEquals("extractorT3", ctx.observe().units.single { it.unitId == "ext" }.typeId)
            assertTrue(checkNotNull(ctx.observePlayer(ctx.world, "p1").balance) >= beforeRefund + 4000L)

            // Upgrade outpostT1 -> outpostT2 & c_antiAirTurret -> c_antiAirTurretT2 & start repair/nuke/antiNuke
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("up-out", "p1", "out", "upgradeT2", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UpgradeAction("up-aa", "p1", "aa", "upgradeT2", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("mk-nuke", "p1", "silo", "buildNuke", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("mk-anti", "p2", "anti", "buildAntiNuke", ctx.world)))
            while (dmgTankMinHp >= 600.0 && step < 7000L) { advanceStep() }
            assertIs<ActionResult.Accepted>(ctx.submit(RepairUnitAction("rep-1", "p1", "bay", "dmgTank", ctx.world)))
            repeat(3500) { advanceStep() }
            val obs = ctx.observe()
            assertEquals("outpostT2", obs.units.single { it.unitId == "out" }.typeId)
            assertEquals("c_antiAirTurretT2", obs.units.single { it.unitId == "aa" }.typeId)
            assertTrue(dmgTankMinHp < 600.0, "dmgTank should take combat damage before RepairBay finishes healing")
            assertTrue((obs.units.single { it.unitId == "dmgTank" }.health ?: 0.0) > dmgTankMinHp, "RepairBay must heal dmgTank above minimum HP $dmgTankMinHp")
            assertIs<ActionResult.Accepted>(ctx.submit(UnitAction("fire-nuke", "p1", "silo", "launchNuke", ctx.world, target = Position(620.0, 480.0))))
            repeat(600) { advanceStep() }

            for (ev in listOf(
                "reforge:events/cannon-fire",
                "reforge:events/lightning-burst",
                "reforge:events/naval-missile-fire",
                "reforge:events/point-defense-intercept",
                "reforge:events/nuke-launch",
            )) {
                assertTrue(ev in seenSounds, "Expected sound event $ev in $seenSounds")
            }
            // Verify constructors can build batch 3 buildings
            assertTrue(defs.getValue("builder").canConstruct(defs.getValue("nukeLauncherC")))
            assertTrue(defs.getValue("builder").canConstruct(defs.getValue("outpostT1")))
            assertTrue(defs.getValue("combatEngineer").canConstruct(defs.getValue("amphibiousJet")))
            assertTrue(defs.getValue("mechEngineer").canConstruct(defs.getValue("builderShip")))
            assertTrue(defs.getValue("builderShip").canConstruct(defs.getValue("c_antiAirTurret")))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `UnitExhibitionGallery exhibits 100 percent of 82 reforge core units and steps 120 ticks`() {
        val pack = corePack()
        val built = UnitExhibitionGallery.build(pack.units)
        assertEquals(pack.units.keys, built.exhibitedTypeIds, "Exhibition gallery must cover 100% of 82 reforge:core units")
        val init = SimulationContext.initialize(built.scenario)
        assertIs<InitResult.Accepted>(init)
        val ctx = init.context
        try {
            repeat(120) { t -> ctx.advance(Step(t.toLong(), 1.0, "sim-tick")) }
            val obs = ctx.observe()
            val initialIds = built.scenario.units.mapTo(HashSet()) { it.unitId }
            assertEquals(initialIds, obs.units.filter { it.unitId in initialIds }.mapTo(HashSet()) { it.unitId })
            assertTrue(obs.units.all { it.alive }, "All exhibition units and attachments must stay alive")
        } finally {
            ctx.close()
        }
    }
}

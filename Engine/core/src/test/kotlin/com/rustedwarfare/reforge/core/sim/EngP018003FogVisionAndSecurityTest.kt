package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.units.*

class EngP018003FogVisionAndSecurityTest {

    private fun openChecked(scene: Scenario): SimulationContext {
        return when (val res = SimulationContext.initialize(scene)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario initialization rejected: ${res.error.code} - ${res.error.message}")
        }
    }

    private fun loadPhaseSevenPack(): Pair<Map<String, UnitDefinition>, MaintenanceContract> {
        val root = ReadOnlyTestContentPacks.publicFixturesRoot().resolve("phase-seven-sandbox/json/package")
        val pack = ReadOnlyTestContentPacks.loadStaticPack(root)
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val maintenancePrices = mapOf(
            "commandCenter" to 3000L,
            "landFactory" to 700L,
            "laserDefence" to 1200L,
            "c_turret_t1" to 500L,
            "c_turret_t2_gun" to 1500L,
            "c_turret_t1_artillery" to 2100L,
            "extractorT1" to 700L,
            "extractorT2" to 2100L,
            "extractorT3" to 6100L,
            "fabricatorT1" to 2200L,
            "fabricatorT2" to 6600L,
            "fabricatorT3" to 14100L,
            "repairbay" to 1500L,
            "seaFactory" to 1000L,
            "seaFactoryT2" to 3000L,
            "mechFactory" to 1000L,
            "mechFactoryT2" to 5000L,
            "airFactory" to 1000L,
            "airFactoryT2" to 2500L,
            "experimentalLandFactory" to 11000L,
        )
        val basePrices = requiredIds.associateWith { id ->
            val def = pack.units.getValue(id)
            def.nuclearSilo?.kind?.constructionPrice
                ?: maintenancePrices[id]
                ?: checkNotNull(def.construction?.price) { "Missing maintenance price for $id" }
        }
        return pack.units to MaintenanceContract(basePrices)
    }

    private fun selectStandardLandBuildingId(defs: Map<String, UnitDefinition>): String {
        val ids = checkNotNull(defs.getValue("builder").builder).buildingTypeIds
        return ids.firstOrNull { it == "fabricatorT1" || it == "turret" }
            ?: ids.first { id ->
                val b = defs.getValue(id).building
                b != null && !b.requiresResourcePool && defs.getValue(id).nuclearSilo == null
            }
    }

    private fun baseScenario(
        widthTiles: Int = 40,
        heightTiles: Int = 30,
        staticWalls: Set<Pair<Int, Int>> = emptySet(),
        players: List<Player> = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
        unitDefinitions: Map<String, UnitDefinition>,
        units: List<UnitSpawn>,
        rules: KnowledgeRules?,
        balances: Map<String, Long>? = null,
    ): Scenario {
        val total = widthTiles * heightTiles
        val blocked = BooleanArray(total) { idx -> (idx % widthTiles to idx / widthTiles) in staticWalls }
        val gids = IntArray(total) { idx -> if (blocked[idx]) 99 else 1 }
        val map = MapDefinition(widthTiles, heightTiles, 20, 20, emptyList(), gids, BlockingGrid(widthTiles, heightTiles, blocked))
        val objIds = units.mapIndexed { i, u -> u.unitId to (i + 1L) }.toMap()
        return Scenario(
            scenarioId = "eng-p018-003-test",
            map = map,
            unitDefinitions = unitDefinitions,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = rules,
            combatContract = CombatContract(12345, -1, objIds, units.size + 1L),
            economyContract = balances?.let { EconomyContract(it) },
        )
    }

    private fun combatTank(
        id: String,
        sightRange: Int,
        attackRange: Double,
        moveSpeed: Double = 1.2,
        armed: Boolean = true,
        movementType: MovementType = MovementType.LAND,
    ): UnitDefinition = UnitDefinition(
        id = id,
        className = "CustomUnitMetadata",
        radius = 10.0,
        displayRadius = 10.0,
        totalFrames = 1,
        imagePath = Path.of("unused-tank.png"),
        imageScale = 1.0,
        movement = MovementProfile(movementType, moveSpeed, 0.2, 0.2, 5.0, 0.5, false, false),
        retainedUnconsumed = emptySet(),
        fogOfWarSightRange = sightRange,
        durability = DurabilityProfile(5000.0, null),
        combat = if (!armed) null else CombatProfile(
            maxHp = 5000.0,
            attackRange = attackRange,
            shootDelay = 10.0,
            turretSize = 0.0,
            turretTurnSpeed = 25.0,
            turretTurnAcceleration = 5.0,
            projectile = ProjectileProfile(directDamage = 40.0, life = 120.0, speed = 8.0),
            turretImagePath = null,
            deadImagePath = null,
            turretImageScale = 1.0,
        ),
    )

    private fun multiTargetPlatform(id: String = "multiship", sightRange: Int = 4, attackRange: Double = 360.0): UnitDefinition {
        val proj = ProjectileProfile(directDamage = 35.0, life = 120.0, speed = 10.0)
        val w1 = NamedWeaponDefinition(
            name = "turretA",
            projectileName = "p1",
            projectile = proj,
            mount = TurretMount(0.0, 6.0),
            shootDelay = 10.0,
            turretSize = 0.0,
            turnSpeed = 25.0,
            turnAcceleration = 5.0,
            imagePath = null,
            imageScale = 1.0,
            maximumRange = attackRange,
            canAttackLandUnits = true,
            canAttackFlyingUnits = false,
            canAttackUnderwaterUnits = false,
            canShoot = true,
        )
        val w2 = w1.copy(name = "turretB", mount = TurretMount(0.0, -6.0))
        return UnitDefinition(
            id = id,
            className = "CustomUnitMetadata",
            radius = 14.0,
            displayRadius = 14.0,
            totalFrames = 1,
            imagePath = Path.of("unused-ship.png"),
            imageScale = 1.0,
            movement = MovementProfile(MovementType.LAND, 1.0, 0.2, 0.2, 4.0, 0.5, false, false),
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = sightRange,
            durability = DurabilityProfile(1200.0, null),
            combat = CombatProfile(
                maxHp = 1200.0,
                attackRange = attackRange,
                shootDelay = 10.0,
                turretSize = 0.0,
                turretTurnSpeed = 25.0,
                turretTurnAcceleration = 5.0,
                projectile = proj,
                turretImagePath = null,
                deadImagePath = null,
                turretImageScale = 1.0,
                namedWeapons = WeaponCatalog(listOf(w1, w2)),
                multiTargeting = true,
            ),
        )
    }

    @Test
    fun `four fog modes and allied vision sharing enforce BasicFog static reveal without dynamic building leaks`() {
        WaterTestScene.withMap { waterMap ->
            val (prodDefs, maintContract) = loadPhaseSevenPack()
            val nautilusBase = NautilusScene.scenario(waterMap)
            val wallCell = 27 to 1
            val w = 60
            val h = 20
            val blocked = BooleanArray(w * h) { idx ->
                val c = idx % w
                val r = idx / w
                (c to r) == wallCell
            }
            val gids = IntArray(w * h) { idx ->
                val c = idx % w
                val r = idx / w
                if ((c to r) == wallCell) 77 else 1
            }
            val map = MapDefinition(w, h, waterMap.tileWidth, waterMap.tileHeight, waterMap.tileSets, gids, BlockingGrid(w, h, blocked))

            assertEquals(
                "incompatible-rules",
                assertFailsWith<KnowledgeException> {
                    PlayerTerrainKnowledge.create(
                        WorldHandle("w"),
                        "p1",
                        10,
                        10,
                        KnowledgeRules(TerrainRetention.HARDCORE_FORGET, PathInformationSource.PLAYER_KNOWLEDGE, false, initialTerrainKnown = true),
                    )
                }.code,
            )

            val fogConfigs = listOf<Pair<String, KnowledgeRules?>>(
                "NO_FOG" to null,
                "BASIC_FOG" to KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, initialTerrainKnown = true),
                "MEMORY" to KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, initialTerrainKnown = false),
                "HARDCORE" to KnowledgeRules(TerrainRetention.HARDCORE_FORGET, PathInformationSource.PLAYER_KNOWLEDGE, false, initialTerrainKnown = false),
            )
            val buildableId = selectStandardLandBuildingId(prodDefs)
            for ((modeName, baseRules) in fogConfigs) {
                for (shared in listOf(false, true)) {
                    val rules = baseRules?.copy(shareAlliedVision = shared)
                    val scene = nautilusBase.copy(
                        scenarioId = "fog-$modeName-$shared",
                        map = map,
                        unitDefinitions = prodDefs,
                        maintenanceContract = maintContract,
                        players = listOf(
                            Player("p1", PlayerControl.LOCAL, "teamA"),
                            Player("p2", PlayerControl.LOCAL, "teamA"),
                            Player("p3", PlayerControl.LOCAL, "teamB"),
                        ),
                        units = listOf(
                            UnitSpawn("u1", "p1", "builder", Position(50.0, 350.0), 0.0),
                            UnitSpawn("ally", "p2", "builder", Position(950.0, 350.0), 0.0),
                            UnitSpawn("enemyNearAlly", "p3", "builder", Position(990.0, 350.0), 0.0),
                            UnitSpawn("enemyBuilder", "p3", "builder", Position(550.0, 50.0), 0.0),
                        ),
                        automaticVision = rules,
                        combatContract = CombatContract(99, -1, mapOf("u1" to 1L, "ally" to 2L, "enemyNearAlly" to 3L, "enemyBuilder" to 4L), 10L),
                        economyContract = EconomyContract(mapOf("p1" to 20_000L, "p2" to 20_000L, "p3" to 20_000L)),
                    )
                    val ctx = openChecked(scene)
                    try {
                        val obs0 = ctx.observePlayer(ctx.world, "p1")
                        val visibleIds0 = obs0.units.map { it.unitId }.toSet()
                        if (modeName == "NO_FOG") {
                            assertNull(obs0.knowledge)
                            assertEquals(setOf("u1", "ally", "enemyNearAlly", "enemyBuilder"), visibleIds0)
                        } else {
                            val expectedVisible = if (shared) setOf("u1", "ally", "enemyNearAlly") else setOf("u1")
                            assertEquals(expectedVisible, visibleIds0, "$modeName shared=$shared")
                            val k0 = checkNotNull(obs0.knowledge)
                            val wall = k0.cell(wallCell.first, wallCell.second)
                            assertFalse(wall.visible)
                            if (modeName == "BASIC_FOG") {
                                assertEquals(true, wall.lastKnownBlocked)
                                assertEquals(77, wall.lastKnownGroundGid)
                            } else {
                                assertNull(wall.lastKnownBlocked)
                                assertNull(wall.lastKnownGroundGid)
                            }
                        }

                        val hiddenSite = Position(550.0, 90.0)
                        val revBeforeBuild = ctx.observePlayer(ctx.world, "p1").knowledge?.revision
                        val navBefore = ctx.authorizedNavigationTerrain(ctx.world, "p1", MovementType.LAND)
                        assertFalse(navBefore.isBlocked(27, 4), "$modeName must not block empty hidden site before enemy build")

                        assertIs<ActionResult.Accepted>(
                            ctx.submit(
                                BuildAction(
                                    actionId = "enemy-build",
                                    actorPlayerId = "p3",
                                    unitId = "enemyBuilder",
                                    buildingTypeId = buildableId,
                                    target = hiddenSite,
                                    buildingNonce = "11111111111111111111111111111111",
                                    world = ctx.world,
                                ),
                            ),
                        )
                        var step = 0L
                        while (step < 3500L && ctx.observe().units.none { it.typeId == buildableId && it.constructionProgress >= 1f }) {
                            ctx.advance(Step(step++, 1.0, "sim-tick"))
                        }
                        val enemyBuilding = ctx.observe().units.single { it.typeId == buildableId }
                        assertEquals(1f, enemyBuilding.constructionProgress)
                        val footprintCells = BuildingTerrain.footprint(
                            map,
                            enemyBuilding.position,
                            checkNotNull(prodDefs.getValue(buildableId).building).footprint,
                            prodDefs.getValue(buildableId).building?.anchor,
                        )

                        val p1AfterEnemyBuild = ctx.observePlayer(ctx.world, "p1")
                        if (modeName != "NO_FOG") {
                            assertTrue(p1AfterEnemyBuild.units.none { it.unitId == enemyBuilding.unitId }, "$modeName leaked hidden building")
                            assertEquals(revBeforeBuild, p1AfterEnemyBuild.knowledge?.revision, "$modeName leaked building via terrain revision")
                            val navDuringHidden = ctx.authorizedNavigationTerrain(ctx.world, "p1", MovementType.LAND)
                            for ((fc, fr) in footprintCells) {
                                assertFalse(navDuringHidden.isBlocked(fc, fr), "$modeName leaked hidden enemy building at ($fc,$fr)")
                            }
                        }

                        assertIs<ActionResult.Accepted>(
                            ctx.submit(ReclaimUnitAction("enemy-reclaim", "p3", "enemyBuilder", enemyBuilding.unitId, ctx.world)),
                        )
                        while (step < 5000L && ctx.observe().units.any { it.unitId == enemyBuilding.unitId }) {
                            ctx.advance(Step(step++, 1.0, "sim-tick"))
                        }
                        assertTrue(ctx.observe().units.none { it.unitId == enemyBuilding.unitId })
                        if (modeName != "NO_FOG") {
                            val p1AfterEnemyReclaim = ctx.observePlayer(ctx.world, "p1")
                            assertEquals(revBeforeBuild, p1AfterEnemyReclaim.knowledge?.revision)
                            assertTrue(p1AfterEnemyReclaim.events.none { it.kind == "building-reclaimed" })
                        }
                    } finally {
                        ctx.close()
                    }
                }
            }
        }
    }

    @Test
    fun `non-patrol long-range single and multi-weapon units never blind-fire into fog in idle move or pursuit`() {
        val longArtillery = combatTank(id = "artillery", sightRange = 4, attackRange = 360.0)
        val warship = multiTargetPlatform(id = "multiship", sightRange = 4, attackRange = 360.0)
        val spotter = combatTank(id = "spotter", sightRange = 6, attackRange = 40.0, moveSpeed = 3.0, armed = false)
        val targetDummy = combatTank(id = "dummy", sightRange = 3, attackRange = 20.0, moveSpeed = 2.0, armed = false)

        val defs = mapOf(
            "artillery" to longArtillery,
            "multiship" to warship,
            "spotter" to spotter,
            "dummy" to targetDummy,
        )
        val rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, initialTerrainKnown = true)
        val scene = baseScenario(
            unitDefinitions = defs,
            units = listOf(
                UnitSpawn("art", "p1", "artillery", Position(120.0, 200.0), 90.0),
                UnitSpawn("ship", "p1", "multiship", Position(120.0, 260.0), 90.0),
                UnitSpawn("scout", "p1", "spotter", Position(120.0, 420.0), 90.0),
                UnitSpawn("e1", "p2", "dummy", Position(380.0, 200.0), 270.0),
                UnitSpawn("e2", "p2", "dummy", Position(380.0, 260.0), 270.0),
            ),
            rules = rules,
        )
        val ctx = openChecked(scene)
        try {
            var step = 0L
            repeat(40) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                assertTrue(obs.events.none { it.kind == "projectile-fired" }, "Blind-fired while idle at step $step")
                val weapons = obs.combat!!.weapons
                assertTrue(weapons.all { it.targetUnitId == null }, "Locked hidden target in fog while idle")
            }

            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("m-art", "p1", "art", Position(140.0, 200.0), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("m-ship", "p1", "ship", Position(140.0, 260.0), ctx.world)))
            repeat(20) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                assertTrue(obs.events.none { it.kind == "projectile-fired" }, "Blind-fired while moving at step $step")
                assertTrue(obs.combat!!.weapons.all { it.targetUnitId == null })
            }

            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("m-scout-in", "p1", "scout", Position(360.0, 230.0), ctx.world)))
            var artFired = false
            var shipFired = false
            while (step < 260L && (!artFired || !shipFired || !ctx.visionSnapshot(ctx.world, "p1").contains(19, 10))) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                artFired = artFired || obs.events.any { it.kind == "projectile-fired" && it.unitId == "art" }
                shipFired = shipFired || obs.events.any { it.kind == "projectile-fired" && it.unitId == "ship" }
            }
            assertTrue(artFired, "Artillery must fire once spotter reveals target")
            assertTrue(shipFired, "Multi-weapon ship must fire once spotter reveals targets")

            assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("atk-e1", "p1", "art", "e1", ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("m-scout-out", "p1", "scout", Position(80.0, 520.0), ctx.world)))
            var attackEnded = false
            while (step < 340L && ctx.visionSnapshot(ctx.world, "p1").let { v -> v.contains(19, 10) || v.contains(19, 13) }) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                attackEnded = attackEnded || obs.events.any { it.kind == "attack-ended" && it.unitId == "art" }
            }
            val afterLost = ctx.advance(Step(step++, 1.0, "sim-tick"))
            attackEnded = attackEnded || afterLost.events.any { it.kind == "attack-ended" && it.unitId == "art" }
            assertTrue(attackEnded, "Manual attack/pursuit must terminate immediately when target enters fog")
            assertTrue(afterLost.combat!!.weapons.all { it.targetUnitId == null }, "All weapons must drop lock immediately upon losing vision")

            repeat(30) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                assertTrue(obs.events.none { it.kind == "projectile-fired" }, "Continued blind-firing after target re-entered fog")
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `ground-targeted Blink SpiderBlink launchScoutBot and BuildAction never leak hidden enemy buildings at submission`() {
        WaterTestScene.withMap { waterMap ->
            val (prodDefs, maintContract) = loadPhaseSevenPack()
            val nautilusBase = NautilusScene.scenario(waterMap)
            val fixturesRoot = ReadOnlyTestContentPacks.publicFixturesRoot()
            val nautilusDefs = ReadOnlyTestContentPacks.loadStaticPack(fixturesRoot.resolve("nautilus-production/ini/package")).units
            val spiderDefs = ReadOnlyTestContentPacks.loadStaticPack(fixturesRoot.resolve("modular-spider-start/ini/opening-package")).units
            val mergedDefs = prodDefs + nautilusDefs
            val buildableId = selectStandardLandBuildingId(prodDefs)
            val blinkProfile = BlinkProfile(range = 700.0, chargeTicks = 5, cooldownTicks = 120, unlockCredits = 0L, unlockTicks = 0)
            val blinkUnitDef = UnitDefinition(
                id = "blinkhover",
                className = "CustomUnitMetadata",
                radius = 9.0,
                displayRadius = 9.0,
                totalFrames = 1,
                imagePath = Path.of("unused-hover.png"),
                imageScale = 1.0,
                movement = mergedDefs.getValue("hoverTank").movement,
                retainedUnconsumed = emptySet(),
                fogOfWarSightRange = 3,
                durability = DurabilityProfile(300.0, null),
                customActions = CustomActionsProfile(blinkProfile.actions().actions),
                blink = blinkProfile,
            )

            // 1. Test Ordinary Blink + launchScoutBot + BuildAction on merged defs + waterMap
            val rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, initialTerrainKnown = true)
            val nautilusScene = nautilusBase.copy(
                scenarioId = "anti-radar-nautilus",
                unitDefinitions = mergedDefs + (blinkUnitDef.id to blinkUnitDef),
                maintenanceContract = null,
                players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
                units = listOf(
                    UnitSpawn("jumper", "p1", "blinkhover", Position(80.0, 350.0), 90.0),
                    UnitSpawn("mother", "p1", "nautilusSubmarineLand", Position(740.0, 300.0), 270.0),
                    UnitSpawn("worker", "p1", "builder", Position(50.0, 350.0), 90.0),
                    UnitSpawn("enemyWorker", "p2", "builder", Position(290.0, 60.0), 90.0),
                ),
                automaticVision = rules,
                combatContract = CombatContract(
                    worldSeed = 2026,
                    initialFrameCounter = -1,
                    unitObjectIds = mapOf("jumper" to 1L, "mother" to 2L, "worker" to 3L, "enemyWorker" to 4L),
                    nextObjectId = 20L,
                ),
                economyContract = EconomyContract(mapOf("p1" to 50_000L, "p2" to 50_000L)),
            )
            val ctx = openChecked(nautilusScene)
            try {
                var step = 0L
                val exactHiddenPos = Position(330.0, 60.0)
                assertIs<ActionResult.Accepted>(
                    ctx.submit(
                        BuildAction(
                            "p2-hidden-fab",
                            "p2",
                            "enemyWorker",
                            buildableId,
                            exactHiddenPos,
                            "22222222222222222222222222222222",
                            ctx.world,
                        ),
                    ),
                )
                while (step < 3500L && ctx.observe().units.none { it.typeId == buildableId && it.constructionProgress >= 1f }) {
                    ctx.advance(Step(step++, 1.0, "sim-tick"))
                }
                val hiddenBuilding = ctx.observe().units.single { it.typeId == buildableId }
                val targetOnHiddenBuilding = hiddenBuilding.position
                assertTrue(ctx.observePlayer(ctx.world, "p1").units.none { it.unitId == hiddenBuilding.unitId })

                val rBlink = ctx.submit(UnitAction("cast-blink", "p1", "jumper", "blink", ctx.world, target = targetOnHiddenBuilding))
                assertIs<ActionResult.Accepted>(rBlink, "Ordinary Blink leaked hidden enemy building: $rBlink")

                val rScout = ctx.submit(UnitAction("cast-scout", "p1", "mother", "launchScoutBot", ctx.world, target = targetOnHiddenBuilding))
                assertIs<ActionResult.Accepted>(rScout, "launchScoutBot leaked hidden enemy building: $rScout")

                val rBuild = ctx.submit(
                    BuildAction(
                        "cast-build",
                        "p1",
                        "worker",
                        buildableId,
                        targetOnHiddenBuilding,
                        "33333333333333333333333333333333",
                        ctx.world,
                    ),
                )
                assertIs<ActionResult.Accepted>(rBuild, "BuildAction leaked hidden enemy building: $rBuild")

                var jumperBlinkBlocked = false
                var constructionUnavailable = false
                val buildingFootprint = BuildingTerrain.footprint(
                    waterMap,
                    hiddenBuilding.position,
                    checkNotNull(mergedDefs.getValue(buildableId).building).footprint,
                    mergedDefs.getValue(buildableId).building?.anchor,
                )
                val maxStep = step + 2000L
                while (step < maxStep && (!jumperBlinkBlocked || !constructionUnavailable ||
                        ctx.observe().units.none { it.typeId in setOf("robotCrab", "robotCrabWater") })
                ) {
                    val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                    jumperBlinkBlocked = jumperBlinkBlocked || obs.events.any { it.kind == "unit-action-blink-blocked" && it.unitId == "jumper" }
                    constructionUnavailable = constructionUnavailable || obs.events.any { it.kind == "construction-unavailable" && it.unitId == "worker" }
                }
                assertTrue(jumperBlinkBlocked, "Ordinary Blink must block at teleport execution against hidden building")
                assertTrue(constructionUnavailable, "Builder must emit construction-unavailable upon reaching occupied site")
                assertEquals(Position(80.0, 350.0), ctx.observe().units.single { it.unitId == "jumper" }.position)

                val spawnedScouts = ctx.observe().units.filter { it.typeId in setOf("robotCrab", "robotCrabWater") }
                assertTrue(spawnedScouts.isNotEmpty(), "Scout payload must safely settle nearby")
                for (scout in spawnedScouts) {
                    val c = (scout.position.x / waterMap.tileWidth).toInt() to (scout.position.y / waterMap.tileHeight).toInt()
                    assertFalse(c in buildingFootprint, "Spawned scout crab overlapped hidden building footprint at $c")
                }
            } finally {
                ctx.close()
            }

            // 2. Test ModularSpider AttachmentBlink onto hidden enemy building constructed in fog (via Sandbox spawn)
            val spiderScene = WaterTestScene.scenario(waterMap, MovementType.OVER_CLIFF_WATER, Position(730.0, 300.0)).copy(
                scenarioId = "anti-radar-spider",
                players = listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.LOCAL)),
                unitDefinitions = spiderDefs + (buildableId to prodDefs.getValue(buildableId)),
                maintenanceContract = null,
                units = listOf(UnitSpawn("spider", "p1", "modularSpider", Position(730.0, 300.0), 270.0)),
                economyContract = EconomyContract(mapOf("p1" to 50_000L, "p2" to 50_000L)),
                combatContract = CombatContract(1245, -1, mapOf("spider" to 8L), 20L),
                automaticVision = rules,
            )
            val host = OfflineSandboxHost(spiderScene, deploymentEnabled = true)
            try {
                val sCtx = host.context
                var sStep = 0L
                assertIs<ActionResult.Accepted>(sCtx.submit(UnitAction("sel-s2", "p1", "spider", "selectSlot2", sCtx.world)))
                assertIs<ActionResult.Accepted>(sCtx.submit(UnitAction("inst-blink", "p1", "spider", "buildBlink", sCtx.world)))
                // Spawn a hidden enemy building on land at (330, 60) in fog (~466.5px > 380px sight, <= blink range)
                val spawnReq = SandboxCommandRequest(1L, sCtx.world, 1L, "/spawn $buildableId 330 60 p2")
                assertEquals(SandboxCommandStatus.QUEUED, host.submit(spawnReq).status)
                while (sStep < 1100L && sCtx.observe().units.none { it.typeId == "modularSpider_blink" && it.constructionProgress >= 1f }) {
                    host.advance(Step(sStep++, 1.0, "sim-tick"))
                }
                val spawnedEnemyBld = sCtx.observe().units.single { it.typeId == buildableId && it.ownerPlayerId == "p2" }
                assertTrue(sCtx.observePlayer(sCtx.world, "p1").units.none { it.typeId == buildableId })

                val rSpiderBlink = sCtx.submit(UnitAction("spider-blink-hidden", "p1", "spider", "blink", sCtx.world, target = spawnedEnemyBld.position))
                assertIs<ActionResult.Accepted>(rSpiderBlink, "Spider Blink leaked hidden enemy building: $rSpiderBlink")

                var spiderBlocked = false
                val maxSpiderStep = sStep + 400L
                while (sStep < maxSpiderStep && !spiderBlocked) {
                    val obs = host.advance(Step(sStep++, 1.0, "sim-tick"))
                    spiderBlocked = obs.events.any { it.kind == "unit-action-blink-blocked" && it.unitId == "spider" }
                }
                assertTrue(spiderBlocked, "Spider Blink must block at teleport execution against hidden enemy building")
                assertEquals(Position(730.0, 300.0), sCtx.observe().units.single { it.unitId == "spider" }.position)
            } finally {
                host.close()
            }
        }
    }

    @Test
    fun `200 units sub-pixel 0_001px micro-movement keeps VisionSnapshot epoch unchanged and hits projector cache`() {
        val microSpeed = 0.001
        val microUnit = combatTank(
            id = "microtank",
            sightRange = 8,
            attackRange = 0.0,
            moveSpeed = microSpeed,
            armed = false,
            movementType = MovementType.LAND,
        )
        val players = listOf(
            Player("p1", PlayerControl.LOCAL),
            Player("p2", PlayerControl.LOCAL),
            Player("p3", PlayerControl.LOCAL),
        )
        val spawns = ArrayList<UnitSpawn>(200)
        for (i in 0 until 200) {
            val col = 4 + (i % 20) * 3
            val row = 4 + (i / 20) * 3
            val pos = Position(col * 20.0 + 13.0, row * 20.0 + 10.0)
            val owner = if (i < 100) "p1" else "p2"
            spawns += UnitSpawn("u-$i", owner, "microtank", pos, 90.0)
        }
        val rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false)
        val scene = baseScenario(
            widthTiles = 80,
            heightTiles = 50,
            players = players,
            unitDefinitions = mapOf("microtank" to microUnit),
            units = spawns,
            rules = rules,
        )
        val ctx = openChecked(scene)
        try {
            for (i in 0 until 200) {
                val owner = if (i < 100) "p1" else "p2"
                val spawn = spawns[i]
                assertIs<ActionResult.Accepted>(
                    ctx.submit(MoveAction("mv-$i", owner, spawn.unitId, Position(spawn.position.x + 200.0, spawn.position.y), ctx.world)),
                )
            }
            val initialStepObs = ctx.advance(Step(0L, 1.0, "sim-tick"))
            val pos0 = initialStepObs.units.first().position.x
            val v0P1 = ctx.visionSnapshot(ctx.world, "p1")
            val v0P2 = ctx.visionSnapshot(ctx.world, "p2")
            val v0P3 = ctx.visionSnapshot(ctx.world, "p3")
            val k0P1 = ctx.knowledgeSnapshot(ctx.world, "p1")

            for (step in 1L..20L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                assertTrue(obs.units.first().position.x > pos0, "Units must actually micro-move")
                assertSame(v0P1, ctx.visionSnapshot(ctx.world, "p1"), "VisionSnapshot reference must be reused at step $step")
                assertSame(v0P2, ctx.visionSnapshot(ctx.world, "p2"))
                assertSame(v0P3, ctx.visionSnapshot(ctx.world, "p3"))
                assertEquals(v0P1.epoch, ctx.visionSnapshot(ctx.world, "p1").epoch, "epoch must NOT increment on 0.001px micro-move")
                assertSame(k0P1, ctx.knowledgeSnapshot(ctx.world, "p1"), "KnowledgeSnapshot must be reused without rescanning")

                val firstP1 = ctx.observePlayer(ctx.world, "p1")
                val fullBefore = ctx.projectorFullProjectionsForTest("p1")
                val hitsBefore = ctx.projectorCacheHitsForTest("p1")
                val secondP1 = ctx.observePlayer(ctx.world, "p1")
                assertSame(firstP1, secondP1)
                assertEquals(fullBefore, ctx.projectorFullProjectionsForTest("p1"))
                assertEquals(hitsBefore + 1L, ctx.projectorCacheHitsForTest("p1"))
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `multi-layer static hover overrides stay hidden in unexplored Memory fog and match preview in BasicFog`() {
        WaterTestScene.withMap { waterMap ->
            val fixturesRoot = ReadOnlyTestContentPacks.publicFixturesRoot()
            val nautilusDefs = ReadOnlyTestContentPacks.loadStaticPack(fixturesRoot.resolve("nautilus-production/ini/package")).units
            val w = waterMap.widthTiles
            val h = waterMap.heightTiles
            // Cell (15, 2) has passable grass Ground GID=1, but Items/PathingOverride blocks HOVER (large-rock).
            val rockOverrideCell = 15 to 2
            // Cell (15, 1) has cliff Ground GID=99999 (`blocking = true`), but PathingOverride clears HOVER (ramp/bridge).
            val rampOverrideCell = 15 to 1
            val gids = IntArray(w * h) { idx ->
                val c = idx % w
                val r = idx / w
                if ((c to r) == rampOverrideCell) 99999 else waterMap.groundGids[idx]
            }
            val landBlocked = BooleanArray(w * h) { idx ->
                val c = idx % w
                val r = idx / w
                (c to r) == rampOverrideCell || (c to r) == rockOverrideCell || waterMap.blocking.isBlocked(c, r)
            }
            val hoverOverride = BooleanArray(w * h) { idx ->
                val c = idx % w
                val r = idx / w
                when (c to r) {
                    rockOverrideCell -> true
                    rampOverrideCell -> false
                    else -> waterMap.hoverBlocking.isBlocked(c, r)
                }
            }
            val layeredMap = MapDefinition(
                widthTiles = w,
                heightTiles = h,
                tileWidth = waterMap.tileWidth,
                tileHeight = waterMap.tileHeight,
                tileSets = waterMap.tileSets,
                groundGids = gids,
                blocking = BlockingGrid(w, h, landBlocked),
                hoverBlockingOverride = BlockingGrid(w, h, hoverOverride),
            )
            val blinkProfile = BlinkProfile(range = 700.0, chargeTicks = 5, cooldownTicks = 120, unlockCredits = 0L, unlockTicks = 0)
            val blinkUnitDef = UnitDefinition(
                id = "blinkhover",
                className = "CustomUnitMetadata",
                radius = 9.0,
                displayRadius = 9.0,
                totalFrames = 1,
                imagePath = Path.of("unused-hover.png"),
                imageScale = 1.0,
                movement = nautilusDefs.getValue("hoverTank").movement,
                retainedUnconsumed = emptySet(),
                fogOfWarSightRange = 3,
                durability = DurabilityProfile(300.0, null),
                customActions = CustomActionsProfile(blinkProfile.actions().actions),
                blink = blinkProfile,
            )
            val defs = nautilusDefs + (blinkUnitDef.id to blinkUnitDef)
            val rockTarget = Position(310.0, 50.0) // cell (15, 2): 21^2+12^2=585 > 24^2 sight, dist 483.7px <= 500px
            val rampTarget = Position(310.0, 30.0) // cell (15, 1): 21^2+13^2=610 > 24^2 sight, dist 494.0px <= 500px

            // 1. MEMORY fog (unexplored): rock override at (15, 2) must NOT leak at submission (`Accepted`), then block at teleport!
            val memoryScene = NautilusScene.scenario(layeredMap).copy(
                scenarioId = "layered-memory",
                unitDefinitions = defs,
                units = listOf(
                    UnitSpawn("jumper", "p1", "blinkhover", Position(80.0, 320.0), 90.0),
                    UnitSpawn("mother", "p1", "nautilusSubmarineLand", Position(730.0, 290.0), 270.0),
                ),
                automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, initialTerrainKnown = false),
                combatContract = CombatContract(77, -1, mapOf("jumper" to 1L, "mother" to 2L), 10L),
                economyContract = EconomyContract(mapOf("p1" to 10_000L, "p2" to 0L)),
            )
            val memCtx = openChecked(memoryScene)
            try {
                assertIs<ActionResult.Accepted>(
                    memCtx.submit(UnitAction("mem-blink-rock", "p1", "jumper", "blink", memCtx.world, target = rockTarget)),
                    "Unexplored multi-layer rock override must not leak at submission in MEMORY fog",
                )
                assertIs<ActionResult.Accepted>(
                    memCtx.submit(UnitAction("mem-scout-rock", "p1", "mother", "launchScoutBot", memCtx.world, target = rockTarget)),
                    "Unexplored multi-layer rock override must not leak launchScoutBot in MEMORY fog",
                )
                var blocked = false
                for (step in 0L..20L) {
                    val obs = memCtx.advance(Step(step, 1.0, "sim-tick"))
                    blocked = blocked || obs.events.any { it.kind == "unit-action-blink-blocked" && it.unitId == "jumper" }
                }
                assertTrue(blocked, "Teleport execution must honor authoritative multi-layer hoverBlockingOverride")
            } finally {
                memCtx.close()
            }

            // 2. BASIC_FOG (static terrain known): rock override over grass GID=1 is rejected (`action-target-impassable`),
            //    while cleared hover override over cliff GID=99999 is accepted for both Blink and launchScoutBot!
            val basicScene = memoryScene.copy(
                scenarioId = "layered-basic",
                automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false, initialTerrainKnown = true),
            )
            val basicCtx = openChecked(basicScene)
            try {
                assertEquals(
                    "action-target-impassable",
                    assertIs<ActionResult.Rejected>(
                        basicCtx.submit(UnitAction("basic-blink-rock", "p1", "jumper", "blink", basicCtx.world, target = rockTarget)),
                    ).error.code,
                )
                assertEquals(
                    "action-target-impassable",
                    assertIs<ActionResult.Rejected>(
                        basicCtx.submit(UnitAction("basic-scout-rock", "p1", "mother", "launchScoutBot", basicCtx.world, target = rockTarget)),
                    ).error.code,
                )
                assertIs<ActionResult.Accepted>(
                    basicCtx.submit(UnitAction("basic-blink-ramp", "p1", "jumper", "blink", basicCtx.world, target = rampTarget)),
                    "Known hover override clearing cliff GID must be accepted for Blink in BASIC_FOG",
                )
                assertIs<ActionResult.Accepted>(
                    basicCtx.submit(UnitAction("basic-scout-ramp", "p1", "mother", "launchScoutBot", basicCtx.world, target = rampTarget)),
                    "Known hover override clearing cliff GID must be accepted for launchScoutBot in BASIC_FOG",
                )
            } finally {
                basicCtx.close()
            }
        }
    }
}

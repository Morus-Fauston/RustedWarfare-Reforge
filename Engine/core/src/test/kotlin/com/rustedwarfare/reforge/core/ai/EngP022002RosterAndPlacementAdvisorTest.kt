package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class EngP022002RosterAndPlacementAdvisorTest {

    private fun resolveAiMainDir(): Path {
        val repoRoot = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { Files.isDirectory(it.resolve("Engine/core/src/main/kotlin")) }
            ?: error("Could not locate Engine root from ${Path.of("").toAbsolutePath()}")
        return repoRoot.resolve("Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai")
    }

    private fun loadBuiltInCore(): Pair<Map<String, UnitDefinition>, MaintenanceContract> {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> fail("Failed to load built-in reforge:core: ${loaded.error}")
        }
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val prices = requiredIds.associateWith { id ->
            val def = pack.units.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        }
        return pack.units to MaintenanceContract(prices)
    }

    private fun buildMap(
        w: Int = 60,
        h: Int = 60,
        resourcePools: Set<Pair<Int, Int>> = emptySet(),
        waterCells: Set<Pair<Int, Int>> = emptySet(),
        cliffCells: Set<Pair<Int, Int>> = emptySet(),
        buildingBlockedCells: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val cellCount = w * h
        val landBlocked = BooleanArray(cellCount) { idx ->
            val c = idx % w
            val r = idx / w
            (c to r) in waterCells || (c to r) in cliffCells
        }
        val waterBlocked = BooleanArray(cellCount) { idx ->
            val c = idx % w
            val r = idx / w
            (c to r) !in waterCells
        }
        val hoverBlocked = BooleanArray(cellCount) { idx ->
            val c = idx % w
            val r = idx / w
            (c to r) in cliffCells
        }
        val overCliffBlocked = BooleanArray(cellCount) { idx ->
            val c = idx % w
            val r = idx / w
            (c to r) in waterCells
        }
        val overCliffWaterBlocked = BooleanArray(cellCount) { false }
        val poolFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in resourcePools }
        val bldBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in buildingBlockedCells }
        val waterFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in waterCells }
        val cliffFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in cliffCells }
        val dummyTileSet = TileSetDefinition(
            firstGid = 1,
            name = "test",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("dummy.png"),
            blockedTileIds = setOf(2),
            tileCount = 8,
            columns = 8,
            resourcePoolTileIds = setOf(3),
            waterTileIds = setOf(1),
            hoverBlockedTileIds = setOf(2),
            overCliffBlockedTileIds = emptySet(),
            buildingBlockedTileIds = setOf(4),
        )
        val gids = IntArray(cellCount) { idx ->
            val c = idx % w
            val r = idx / w
            val cell = c to r
            when {
                cell in waterCells -> 2            // local tileId 1 (water)
                cell in cliffCells -> 3            // local tileId 2 (cliff)
                cell in resourcePools -> 4         // local tileId 3 (resourcePool)
                cell in buildingBlockedCells -> 5  // local tileId 4 (buildingBlocked)
                else -> 1                          // local tileId 0 (land)
            }
        }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, hoverBlocked),
            overCliffBlockingOverride = BlockingGrid(w, h, overCliffBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, overCliffWaterBlocked),
            resourcePoolsOverride = poolFlags,
            buildingBlockedOverride = bldBlocked,
            waterCellsOverride = waterFlags,
            nativeLiquidCellsOverride = waterFlags,
            cliffCellsOverride = cliffFlags,
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    private fun spawn(unitId: String, typeId: String, ownerPlayerId: String, position: Position, heading: Double = 0.0): UnitSpawn =
        UnitSpawn(unitId, ownerPlayerId, typeId, position, heading)

    private fun <T> withAiProbe(
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract,
        aiSeatId: String = "p2",
        rules: KnowledgeRules? = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        block: (AiMatchContext, PlayerObservation) -> T,
    ): T {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p022-002-probe",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = rules,
            combatContract = CombatContract(2026022, -1, objIds, (units.size + 10).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to 20_000L }),
            maintenanceContract = maintenance,
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
        val ctx = when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario rejected: ${res.error.code} - ${res.error.message}")
        }
        try {
            var capturedMatchCtx: AiMatchContext? = null
            var capturedObs: PlayerObservation? = null
            ctx.registerAiController(
                ctx.world,
                aiSeatId,
                object : AiController {
                    override val id: String = "probe"
                    override fun onMatchStart(context: AiMatchContext) {
                        capturedMatchCtx = context
                    }
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        capturedObs = observation
                    }
                },
            )
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            return block(checkNotNull(capturedMatchCtx), checkNotNull(capturedObs))
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `static guard enforces zero hardcoded unit IDs and zero non-deterministic clocks or PRNGs in core ai`() {
        val aiMainDir = resolveAiMainDir()
        val (coreDefs, _) = loadBuiltInCore()
        val forbiddenUnitIdLiterals = LinkedHashSet<String>().apply {
            addAll(coreDefs.keys)
            addAll(
                listOf(
                    "extractor",
                    "fabricator",
                    "turret",
                    "antiAirTurret",
                    "repairBay",
                    "nukeLauncher",
                    "antiNukeLauncher",
                    "tank",
                    "helicopter",
                    "experimentalTank",
                ),
            )
            // Exclude generic English single words only if they could collide with action prefixes ("ai" / "noop")
            remove("ai")
            remove("noop")
        }
        val forbiddenNonDeterministicTokens = listOf(
            "Math.random",
            "System.currentTimeMillis",
            "System.nanoTime",
            "ThreadLocalRandom",
            "java.util.Random(",
            "Instant.now",
            "LocalDateTime.now",
            "Random.Default",
        )
        val stringLiteralRegex = Regex("\"([^\"\\\\]*(?:\\\\.[^\"\\\\]*)*)\"")

        val files = Files.walk(aiMainDir).use { s ->
            s.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.toList()
        }
        assertTrue(files.size >= 4, "Expected AiHostContracts + AiDomainProfile + AiRosterIndex + AiPlacementAdvisor")

        for (file in files) {
            val text = Files.readString(file)
            val fileName = file.fileName.toString()
            for (token in forbiddenNonDeterministicTokens) {
                assertFalse(text.contains(token), "Forbidden non-deterministic call '$token' in $fileName")
            }
            if (fileName != "AiHostContracts.kt") {
                assertFalse(
                    text.contains("import com.rustedwarfare.reforge.core.content.MapDefinition"),
                    "$fileName must never import MapDefinition",
                )
                assertFalse(
                    text.contains("import com.rustedwarfare.reforge.core.sim.SimulationContext"),
                    "$fileName must never import SimulationContext",
                )
            }
            for (match in stringLiteralRegex.findAll(text)) {
                val lit = match.groupValues[1]
                assertFalse(
                    lit in forbiddenUnitIdLiterals,
                    "Hardcoded unit ID string literal \"$lit\" found in $fileName",
                )
            }
        }
    }

    @Test
    fun `AiRosterIndex accurately classifies 112-unit reforge core and distinguishes pure land vs isolated island domains`() {
        val (defs, maint) = loadBuiltInCore()

        // Case A: Pure land map — land route connects p2 (10, 10) and hostile p1 (45, 45), zero water
        // Case A: Land map UNDER STANDARD MEMORY FOG — enemy p1 (45, 45) sits in unexplored black fog,
        // AND a 5x5 enclosed puddle [27..31]x[8..12] sits right on p2's vision frontier touching unexplored fog!
        val fogEdgePuddle = HashSet<Pair<Int, Int>>()
        for (r in 8..12) for (c in 27..31) fogEdgePuddle += c to r
        val landMap = buildMap(w = 60, h = 60, waterCells = fogEdgePuddle)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val landUnits = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(900.0, 900.0)),
            spawn("p2_cc", "commandCenter", "p2", Position(200.0, 200.0)),
            spawn("p2_b1", "builder", "p2", Position(240.0, 240.0)),
        )
        val memoryFog = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true)
        withAiProbe(landMap, players, landUnits, defs, maint, aiSeatId = "p2", rules = memoryFog) { landCtx, _ ->
            val landRoster = AiRosterIndex.build(landCtx)

            // Builders: T1 builders come first; stationary deployed forms & mobile crafts excluded from constructibleBuildingIds
            val builderIds = landRoster.builders.map { it.unitId }
            assertTrue("builder" in builderIds && "builderShip" in builderIds && "combatEngineer" in builderIds)
            assertFalse("experimentalGunshipLanded" in builderIds, "Stationary deployed form must not enter mobile builders")
            assertEquals(AiUnitTier.T1, landRoster.builderEntry("builder")?.tier)
            val ceConstructible = checkNotNull(landRoster.builderEntry("combatEngineer")).constructibleBuildingIds
            assertTrue("extractorT1" in ceConstructible && "landFactory" in ceConstructible)
            assertFalse("heavyTank" in ceConstructible, "Mobile field-crafted unit must not pollute constructibleBuildingIds")

            // Extractors & cycle-free forward DAG (no extractorT3_overclocked -> extractorT3 revert cycle!)
            assertEquals(listOf("extractorT1"), landRoster.rootExtractors.map { it.unitId })
            assertTrue(landRoster.forwardUpgradesFrom("extractorT1").any { it.targetTypeId == "extractorT2" })
            assertTrue(landRoster.forwardUpgradesFrom("extractorT2").any { it.targetTypeId == "extractorT3" })
            assertTrue(landRoster.forwardUpgradesFrom("extractorT3").any { it.targetTypeId == "extractorT3_overclocked" })
            assertTrue(
                landRoster.forwardUpgradesFrom("extractorT3_overclocked").none { it.targetTypeId == "extractorT3" },
                "Revert/downgrade back-edge extractorT3_overclocked -> extractorT3 must be filtered out",
            )

            // Passive generators (attachment module modularSpider_fabricator must NOT leak into standalone generators!)
            assertEquals(listOf("fabricatorT1"), landRoster.rootPassiveGenerators.map { it.unitId })
            assertTrue(landRoster.passiveGenerators.none { it.unitId.startsWith("modularSpider_") })
            assertTrue(landRoster.forwardUpgradesFrom("fabricatorT1").any { it.targetTypeId == "fabricatorT2" })
            assertTrue(landRoster.forwardUpgradesFrom("fabricatorT2").any { it.targetTypeId == "fabricatorT3" })

            // Factories & Command Base
            assertTrue(landRoster.commandBases.any { it.unitId == "commandCenter" })
            assertEquals(AiFactoryCategory.LAND, landRoster.factoryEntry("landFactory")?.category)
            assertEquals(AiFactoryCategory.MECH_OR_SPECIAL, landRoster.factoryEntry("mechFactory")?.category)
            assertEquals(AiFactoryCategory.AIR, landRoster.factoryEntry("airFactory")?.category)
            assertEquals(AiFactoryCategory.SEA, landRoster.factoryEntry("seaFactory")?.category)
            assertEquals(AiFactoryCategory.EXPERIMENTAL, landRoster.factoryEntry("experimentalLandFactory")?.category)

            // Combat tiers, domains, scouts & attachment turret installs
            assertEquals(AiUnitTier.T1, landRoster.combatEntry("c_tank")?.tier)
            assertEquals(AiCombatDomain.LAND, landRoster.combatEntry("c_tank")?.domain)
            assertEquals(AiCombatDomain.AMPHIBIOUS, landRoster.combatEntry("hoverTank")?.domain)
            assertEquals(AiCombatDomain.AIR, landRoster.combatEntry("c_helicopter")?.domain)
            assertEquals(AiCombatDomain.NAVAL, landRoster.combatEntry("gunBoat")?.domain)
            assertEquals(AiUnitTier.T2, landRoster.combatEntry("heavyTank")?.tier)
            assertEquals(AiUnitTier.T3, landRoster.combatEntry("heavyMissileShip")?.tier)
            assertEquals(AiUnitTier.EXPERIMENTAL, landRoster.combatEntry("c_experimentalTank")?.tier)
            assertEquals(AiUnitTier.EXPERIMENTAL, landRoster.combatEntry("modularSpider")?.tier)
            assertEquals(AiUnitTier.EXPERIMENTAL, landRoster.combatEntry("experimentalGunship")?.tier)
            assertTrue(landRoster.combatEntry("modularSpider")?.hasAttachmentSlots == true)
            assertTrue(landRoster.combatUnits.none { it.unitId.startsWith("modularSpider_") })
            assertTrue(landRoster.scoutUnits.any { it.unitId == "spyDrone" && it.isDedicatedScout })
            assertTrue(landRoster.attachmentTurretInstallsBySlotId["modularSpider_emptySlot"].orEmpty().isNotEmpty())

            // Defense, repair, nuke & anti-nuke
            assertTrue(landRoster.rootAntiAirTurrets.any { it.unitId == "c_antiAirTurret" })
            assertTrue(landRoster.rootGroundTurrets.any { it.unitId == "c_turret_t1" })
            assertTrue(landRoster.pointDefenseBuildings.any { it.unitId == "laserDefence" })
            assertTrue(landRoster.repairBays.any { it.unitId == "repairbay" })
            assertTrue(landRoster.nukeLaunchers.any { it.unitId == "nukeLauncherC" })
            assertTrue(landRoster.antiNukeInterceptors.any { it.unitId == "antiNukeLauncherC" })

            // Land domain profile
            val landDom = landRoster.initialDomainProfile
            assertTrue(landDom.hasLandRouteToAnyEnemySpawn)
            assertFalse(landDom.allowSeaFactory)
            assertEquals(0.0, landDom.weightFor(AiCombatDomain.NAVAL))
            assertTrue(landDom.weightFor(AiCombatDomain.LAND) > 0.50)
        }

        // Case B: Isolated island map — p2 island [6..14]x[6..14] surrounded by wide ocean, hostile p1 on [44..52]x[44..52]
        val waterSet = HashSet<Pair<Int, Int>>()
        for (r in 0 until 60) {
            for (c in 0 until 60) {
                val onIslandP2 = c in 6..14 && r in 6..14
                val onIslandP1 = c in 44..52 && r in 44..52
                if (!onIslandP2 && !onIslandP1) waterSet += c to r
            }
        }
        val islandMap = buildMap(w = 60, h = 60, waterCells = waterSet)
        withAiProbe(
            map = islandMap,
            players = players,
            units = landUnits,
            defs = defs,
            maintenance = maint,
            aiSeatId = "p2",
        ) { islandCtx, _ ->
            val islandRoster = AiRosterIndex.build(islandCtx)
            val islandDom = islandRoster.initialDomainProfile
            assertFalse(islandDom.hasLandRouteToAnyEnemySpawn, "Isolated island must detect zero land route to enemy")
            assertFalse(islandDom.allowOffensiveLandProduction, "Isolated island must disable pure-land offensive production")
            assertTrue(islandDom.hasNavigableWaterNearBase && islandDom.allowSeaFactory)
            assertEquals(0.0, islandDom.weightFor(AiCombatDomain.LAND))
            assertTrue(islandDom.weightFor(AiCombatDomain.NAVAL) > 0.25)
            assertTrue(islandDom.weightFor(AiCombatDomain.AMPHIBIOUS) > 0.20)
            assertTrue(islandDom.weightFor(AiCombatDomain.AIR) > 0.25)
        }

        // Case C: North fog-adjacent 2x2 puddle MUST NOT poison cache and mask south 14x14 navigable sea under fog
        val dualPocketWater = HashSet<Pair<Int, Int>>()
        // Small 2x2 puddle at north vision edge [10..11]x[0..1] touching northern unexplored fog (row 0..1 vs fog east/west)
        for (r in 2..3) for (c in 27..28) dualPocketWater += c to r
        // True 14x14 navigable sea south of base [8..21]x[16..29] (196 cells >= 64)
        for (r in 16..29) for (c in 8..21) dualPocketWater += c to r
        val dualPocketMap = buildMap(w = 60, h = 60, waterCells = dualPocketWater)
        withAiProbe(dualPocketMap, players, landUnits, defs, maint, aiSeatId = "p2", rules = memoryFog) { dualCtx, _ ->
            val dualDom = AiRosterIndex.build(dualCtx).initialDomainProfile
            assertTrue(
                dualDom.hasNavigableWaterNearBase && dualDom.allowSeaFactory,
                "North fog-touching 2x2 puddle must never share cache key or mask south 14x14 sea",
            )
            assertTrue(dualDom.largestNearBaseWaterCells >= 64)
        }
    }

    @Test
    fun `AiRosterIndex classifies a 100-percent fictional custom declarative Mod without any original unit IDs`() {
        val dummyImg = Path.of("fictional.png")
        val stationary = MovementProfile(MovementType.NONE, 0.0, 0.0, 0.0, 0.0, 0.0, false, false)
        val landMove = MovementProfile(MovementType.LAND, 1.1, 0.05, 0.1, 3.0, 0.2, false, false)
        val hoverMove = MovementProfile(MovementType.HOVER, 1.3, 0.05, 0.1, 3.0, 0.2, false, false)
        val airMove = MovementProfile(MovementType.AIR, 2.0, 0.08, 0.1, 4.0, 0.3, false, true, flight = FlightProfile(20.0, 1.0, 0.2, 0.0))
        val waterMove = MovementProfile(MovementType.WATER, 0.9, 0.04, 0.08, 2.0, 0.2, false, false)
        val fp1 = BuildingFootprint(-1, -1, 1, 1)
        val proj = ProjectileProfile(directDamage = 45.0, life = 120.0, speed = 6.0)

        fun combatWith(maxHp: Double, range: Double, land: Boolean, air: Boolean, sub: Boolean = false): CombatProfile =
            CombatProfile(
                maxHp = maxHp,
                attackRange = range,
                shootDelay = 30.0,
                turretSize = 10.0,
                turretTurnSpeed = 4.0,
                turretTurnAcceleration = 1.0,
                projectile = proj,
                turretImagePath = null,
                deadImagePath = null,
                turretImageScale = 1.0,
                namedWeapons = WeaponCatalog(
                    listOf(
                        NamedWeaponDefinition(
                            name = "w0",
                            projectileName = "p0",
                            projectile = proj,
                            mount = TurretMount(),
                            shootDelay = 30.0,
                            turretSize = 10.0,
                            turnSpeed = 4.0,
                            turnAcceleration = 1.0,
                            imagePath = null,
                            imageScale = 1.0,
                            canAttackLandUnits = land,
                            canAttackFlyingUnits = air,
                            canAttackUnderwaterUnits = sub,
                        ),
                    ),
                ),
            )

        val modUnits = listOf(
            UnitDefinition(
                id = "xenon_drone_worker",
                className = "CustomUnitMetadata",
                radius = 10.0,
                displayRadius = 10.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = landMove,
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(200.0, null),
                build = BuildProfile(450L, 0.002f),
                builder = BuilderProfile(
                    listOf(
                        "xenon_core_drill_mk1",
                        "xenon_fusion_pylon",
                        "xenon_walker_foundry",
                        "xenon_orbital_hangar",
                        "xenon_abyssal_dock",
                        "xenon_titan_cradle",
                        "xenon_sky_needle_aa",
                        "xenon_bastion_cannon",
                        "xenon_mend_bay",
                        "xenon_doomsday_silo",
                        "xenon_aegis_interceptor",
                    ),
                ),
            ),
            UnitDefinition(
                id = "xenon_core_drill_mk1",
                className = "CustomUnitMetadata",
                radius = 18.0,
                displayRadius = 18.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(800.0, null),
                building = BuildingProfile(BuildingFootprint(0, 0, 0, 0), anchor = FootprintAnchor(10f, 10f), requiresResourcePool = true),
                construction = ConstructionProfile(650L, 0.001f),
                income = IncomeProfile(40f, 8f),
                upgrades = UpgradeProfile(listOf(UpgradeActionProfile("mk2", "xenon_core_drill_mk2", 1600L, 0.0005f))),
            ),
            UnitDefinition(
                id = "xenon_core_drill_mk2",
                className = "CustomUnitMetadata",
                radius = 18.0,
                displayRadius = 18.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                techLevel = 2,
                durability = DurabilityProfile(1400.0, null),
                building = BuildingProfile(BuildingFootprint(0, 0, 0, 0), anchor = FootprintAnchor(10f, 10f), requiresResourcePool = true),
                construction = ConstructionProfile(2250L, 0.001f),
                income = IncomeProfile(40f, 16f),
            ),
            UnitDefinition(
                id = "xenon_fusion_pylon",
                className = "CustomUnitMetadata",
                radius = 24.0,
                displayRadius = 24.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(900.0, null),
                building = BuildingProfile(fp1),
                construction = ConstructionProfile(2000L, 0.001f),
                income = IncomeProfile(60f, 5f),
            ),
            UnitDefinition(
                id = "xenon_walker_foundry",
                className = "CustomUnitMetadata",
                radius = 30.0,
                displayRadius = 30.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(1300.0, null),
                building = BuildingProfile(fp1),
                construction = ConstructionProfile(800L, 0.001f),
                production = ProductionProfile(listOf("xenon_drone_worker", "xenon_raider_bot", "xenon_skimmer")),
            ),
            UnitDefinition(
                id = "xenon_orbital_hangar",
                className = "CustomUnitMetadata",
                radius = 30.0,
                displayRadius = 30.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(1200.0, null),
                building = BuildingProfile(fp1),
                construction = ConstructionProfile(1000L, 0.001f),
                production = ProductionProfile(listOf("xenon_talon_wing"), FactoryExitProfile.NATIVE_AIR),
            ),
            UnitDefinition(
                id = "xenon_abyssal_dock",
                className = "CustomUnitMetadata",
                radius = 36.0,
                displayRadius = 36.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(1200.0, null),
                building = BuildingProfile(fp1, foundationMovementType = MovementType.WATER),
                construction = ConstructionProfile(1000L, 0.001f),
                production = ProductionProfile(listOf("xenon_reef_corvette"), FactoryExitProfile.NATIVE_SEA),
            ),
            UnitDefinition(
                id = "xenon_titan_cradle",
                className = "CustomUnitMetadata",
                radius = 45.0,
                displayRadius = 45.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                techLevel = 2,
                durability = DurabilityProfile(3000.0, null),
                building = BuildingProfile(BuildingFootprint(-2, -2, 2, 2)),
                construction = ConstructionProfile(12000L, 0.0004f),
                production = ProductionProfile(listOf("xenon_titan_behemoth"), FactoryExitProfile.NATIVE_EXPERIMENTAL),
            ),
            UnitDefinition(
                id = "xenon_raider_bot",
                className = "CustomUnitMetadata",
                radius = 12.0,
                displayRadius = 12.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = landMove,
                retainedUnconsumed = emptySet(),
                combat = combatWith(320.0, 170.0, land = true, air = false),
                build = BuildProfile(400L, 0.003f),
            ),
            UnitDefinition(
                id = "xenon_skimmer",
                className = "CustomUnitMetadata",
                radius = 13.0,
                displayRadius = 13.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = hoverMove,
                retainedUnconsumed = emptySet(),
                combat = combatWith(280.0, 165.0, land = true, air = true),
                build = BuildProfile(550L, 0.003f),
            ),
            UnitDefinition(
                id = "xenon_talon_wing",
                className = "CustomUnitMetadata",
                radius = 14.0,
                displayRadius = 14.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = airMove,
                retainedUnconsumed = emptySet(),
                techLevel = 2,
                combat = combatWith(600.0, 200.0, land = true, air = true),
                build = BuildProfile(1800L, 0.002f),
            ),
            UnitDefinition(
                id = "xenon_reef_corvette",
                className = "CustomUnitMetadata",
                radius = 16.0,
                displayRadius = 16.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = waterMove,
                retainedUnconsumed = emptySet(),
                combat = combatWith(500.0, 190.0, land = true, air = false, sub = true),
                build = BuildProfile(700L, 0.002f),
            ),
            UnitDefinition(
                id = "xenon_titan_behemoth",
                className = "CustomUnitMetadata",
                radius = 32.0,
                displayRadius = 32.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = hoverMove,
                retainedUnconsumed = emptySet(),
                techLevel = 3,
                combat = combatWith(9500.0, 310.0, land = true, air = true),
                build = BuildProfile(48000L, 0.0003f),
            ),
            UnitDefinition(
                id = "xenon_sky_needle_aa",
                className = "CustomUnitMetadata",
                radius = 20.0,
                displayRadius = 20.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                building = BuildingProfile(fp1),
                construction = ConstructionProfile(650L, 0.001f),
                combat = combatWith(900.0, 280.0, land = false, air = true),
            ),
            UnitDefinition(
                id = "xenon_bastion_cannon",
                className = "CustomUnitMetadata",
                radius = 20.0,
                displayRadius = 20.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                building = BuildingProfile(fp1),
                construction = ConstructionProfile(550L, 0.001f),
                combat = combatWith(1100.0, 230.0, land = true, air = false),
            ),
            UnitDefinition(
                id = "xenon_mend_bay",
                className = "CustomUnitMetadata",
                radius = 24.0,
                displayRadius = 24.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(1000.0, null),
                building = BuildingProfile(fp1),
                construction = ConstructionProfile(1400L, 0.001f),
                authoredMaintenance = AuthoredMaintenance(canRepairUnits = true, canRepairBuildings = true, canReclaim = true, autoRepair = true),
            ),
            UnitDefinition(
                id = "xenon_doomsday_silo",
                className = "CustomUnitMetadata",
                radius = 30.0,
                displayRadius = 30.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(1800.0, null),
                building = BuildingProfile(fp1),
                construction = ConstructionProfile(42000L, 0.0005f),
                nuclearSilo = NuclearSiloProfile(dummyImg, dummyImg, NuclearSiloKind.LAUNCHER),
            ),
            UnitDefinition(
                id = "xenon_aegis_interceptor",
                className = "CustomUnitMetadata",
                radius = 28.0,
                displayRadius = 28.0,
                totalFrames = 1,
                imagePath = dummyImg,
                imageScale = 1.0,
                movement = stationary,
                retainedUnconsumed = emptySet(),
                durability = DurabilityProfile(2500.0, null),
                building = BuildingProfile(fp1),
                construction = ConstructionProfile(14000L, 0.0008f),
                nuclearSilo = NuclearSiloProfile(dummyImg, dummyImg, NuclearSiloKind.INTERCEPTOR),
            ),
        ).associateBy { it.id }

        val map = buildMap(w = 40, h = 40)
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val (coreDefs, coreMaint) = loadBuiltInCore()
        assertTrue(
            modUnits.keys.intersect(coreDefs.keys).isEmpty(),
            "Fictional Mod must share ZERO unit IDs with reforge:core",
        )

        // Borrow only a real map's fog-filtered AuthorizedNavigationTerrain lookup while feeding 100% fictional modUnits
        val baseUnits = listOf(
            spawn("u1", "builder", "p1", Position(600.0, 600.0)),
            spawn("u2", "builder", "p2", Position(200.0, 200.0)),
        )
        withAiProbe(map, players, baseUnits, coreDefs, coreMaint, aiSeatId = "p2", rules = null) { terrainCtx, _ ->
            val fictionalMatchCtx = AiMatchContext(
                playerId = "p2",
                teamId = "t2",
                seats = listOf(
                    AiSeatSummary("p1", "t1", PlayerControl.LOCAL),
                    AiSeatSummary("p2", "t2", PlayerControl.AI),
                ),
                initialSpawnPointsByPlayer = mapOf(
                    "p1" to listOf(Position(600.0, 600.0)),
                    "p2" to listOf(Position(200.0, 200.0)),
                ),
                unitDefinitions = modUnits,
                unitIntrospections = modUnits.mapValues { (_, d) -> d.aiIntrospection() },
                random = kotlin.random.Random(2026022),
                rules = terrainCtx.rules,
                navigationTerrainLookup = terrainCtx::navigationTerrain,
            )
            val roster = AiRosterIndex.build(fictionalMatchCtx)

            assertEquals(listOf("xenon_drone_worker"), roster.builders.map { it.unitId })
            assertEquals(listOf("xenon_core_drill_mk1"), roster.rootExtractors.map { it.unitId })
            assertEquals("xenon_core_drill_mk2", roster.forwardUpgradesFrom("xenon_core_drill_mk1").single().targetTypeId)
            assertEquals(listOf("xenon_fusion_pylon"), roster.rootPassiveGenerators.map { it.unitId })
            assertEquals(AiFactoryCategory.LAND, roster.factoryEntry("xenon_walker_foundry")?.category)
            assertEquals(AiFactoryCategory.AIR, roster.factoryEntry("xenon_orbital_hangar")?.category)
            assertEquals(AiFactoryCategory.SEA, roster.factoryEntry("xenon_abyssal_dock")?.category)
            assertEquals(AiFactoryCategory.EXPERIMENTAL, roster.factoryEntry("xenon_titan_cradle")?.category)
            assertEquals(AiUnitTier.EXPERIMENTAL, roster.combatEntry("xenon_titan_behemoth")?.tier)
            assertEquals(listOf("xenon_sky_needle_aa"), roster.rootAntiAirTurrets.map { it.unitId })
            assertEquals(listOf("xenon_bastion_cannon"), roster.rootGroundTurrets.map { it.unitId })
            assertEquals(listOf("xenon_mend_bay"), roster.repairBays.map { it.unitId })
            assertEquals(listOf("xenon_doomsday_silo"), roster.nukeLaunchers.map { it.unitId })
            assertEquals(listOf("xenon_aegis_interceptor"), roster.antiNukeInterceptors.map { it.unitId })
        }
    }

    @Test
    fun `AiPlacementAdvisor enforces factory exit 3-tile ban, gate-throat ban, puddle rejection, forward defense bias, and human ally pool courtesy`() {
        val (defs, maint) = loadBuiltInCore()
        val advisor = AiPlacementAdvisor()

        // 1. Factory exit 3-tile ban + canyon gate-throat ban + forward defense bias toward hostile east spawn
        val canyonCliffs = HashSet<Pair<Int, Int>>()
        // Create a narrow 2-tile bridge throat at col = 22, rows 19..20 (cliffs above and below)
        for (r in 0 until 60) {
            if (r !in 19..20) {
                canyonCliffs += 22 to r
                canyonCliffs += 23 to r
            }
        }
        val players2v2 = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"), // Human teammate
            Player("p2", PlayerControl.AI, "t1"),    // AI seat
            Player("p3", PlayerControl.AI, "t2"),    // Hostile east
        )
        val pools = setOf(
            11 to 8,  // Right next to Human ally p1 at (7, 8) outside its 3x3 footprint -> MUST BE YIELDED BY COURTESY!
            15 to 26, // Close to AI p2 at (14, 20) -> AI's own natural pool
            20 to 32, // Second safe AI pool
        )
        val map1 = buildMap(w = 60, h = 60, resourcePools = pools, cliffCells = canyonCliffs)
        val units1 = listOf(
            spawn("p1_cc", "commandCenter", "p1", Position(150.0, 170.0)), // (7, 8)
            spawn("p1_fac", "landFactory", "p1", Position(190.0, 390.0)),  // Allied factory at (9, 19)
            spawn("p2_cc", "commandCenter", "p2", Position(290.0, 410.0)), // AI base at (14, 20)
            spawn("p2_fac", "landFactory", "p2", Position(370.0, 410.0)),  // AI factory at (18, 20)
            spawn("p2_b1", "builder", "p2", Position(290.0, 490.0)),
            spawn("p2_vision_throat", "scout", "p2", Position(410.0, 400.0)), // Sees throat at col 22..23
            spawn("p3_cc", "commandCenter", "p3", Position(950.0, 410.0)), // Hostile at (47, 20) east!
        )
        withAiProbe(map1, players2v2, units1, defs, maint, aiSeatId = "p2") { ctx1, obs1 ->
            val roster1 = AiRosterIndex.build(ctx1)
            val baseAnchor = Position(290.0, 410.0)
            val protectedExit = advisor.collectProtectedFactoryExitCells(ctx1, obs1)
            val landTerrain = ctx1.navigationTerrain(MovementType.LAND)
            assertTrue(landTerrain.isGateThroat(22, 19) || landTerrain.isGateThroat(22, 20), "Bridge must be detected as gate throat")

            // Place ground turret, AA turret, and repair bay: must avoid factory exits & gate throats AND bias east (`x > baseAnchor.x`)
            for (defBldId in listOf("c_turret_t1", "c_antiAirTurret", "repairbay")) {
                val cand = assertNotNull(
                    advisor.selectBuildingPlacement(
                        context = ctx1,
                        roster = roster1,
                        observation = obs1,
                        buildingTypeId = defBldId,
                        baseAnchor = baseAnchor,
                        constructorUnitIds = setOf("p2_b1"),
                    ),
                    "Expected valid placement for $defBldId",
                )
                for ((c, r) in cand.footprintCells) {
                    assertFalse(AiPlacementAdvisor.packCell(c, r) in protectedExit, "$defBldId overlapped protected factory exit at ($c,$r)")
                    assertFalse(landTerrain.isGateThroat(c, r), "$defBldId overlapped gate throat at ($c,$r)")
                }
                assertTrue(
                    cand.position.x > baseAnchor.x,
                    "Expected $defBldId to bias forward toward eastern enemy (${cand.position.x} > ${baseAnchor.x})",
                )
            }

            // Human ally near-pool courtesy: pool (11, 8) near Human p1 MUST be skipped; (15, 26) selected first!
            val poolCands = advisor.selectResourcePoolCandidates(
                context = ctx1,
                observation = obs1,
                extractorTypeId = "extractorT1",
                baseAnchor = baseAnchor,
                constructorUnitIds = setOf("p2_b1"),
            )
            assertTrue(poolCands.none { it.column == 11 && it.row == 8 }, "AI must courteously skip human teammate's doorway pool (11,8)")
            assertTrue(poolCands.isNotEmpty())
            assertEquals(15 to 26, poolCands.first().column to poolCands.first().row)
        }

        // 2A. Negative test under MEMORY fog: ONLY 3x3 & fog-adjacent 5x5 dead puddles exist (NO main sea) -> MUST return null!
        val puddlesOnlyWater = HashSet<Pair<Int, Int>>()
        for (r in 16..18) for (c in 15..17) puddlesOnlyWater += c to r // 3x3 fully lit puddle
        for (r in 20..24) for (c in 3..7) puddlesOnlyWater += c to r   // 5x5 puddle touching west unexplored fog edge!
        val puddleOnlyMap = buildMap(w = 60, h = 60, waterCells = puddlesOnlyWater)
        val seaPlayers = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val puddleOnlyUnits = listOf(
            spawn("p2_cc", "commandCenter", "p2", Position(430.0, 450.0)), // (21, 22): west sight reaches col ~4..7 so col 3 is black fog!
            spawn("p2_b1", "builder", "p2", Position(350.0, 450.0)),       // (17, 22)
            spawn("p1_cc", "commandCenter", "p1", Position(1050.0, 1050.0)), // Deep in black fog
        )
        withAiProbe(puddleOnlyMap, seaPlayers, puddleOnlyUnits, defs, maint, aiSeatId = "p2") { pudCtx, pudObs ->
            val pudRoster = AiRosterIndex.build(pudCtx)
            assertFalse(pudRoster.initialDomainProfile.allowSeaFactory, "Puddle-only fog map must forbid seaFactory in domain profile")
            assertNull(
                advisor.selectBuildingPlacement(
                    context = pudCtx,
                    roster = pudRoster,
                    observation = pudObs,
                    buildingTypeId = "seaFactory",
                    baseAnchor = Position(430.0, 450.0),
                    constructorUnitIds = setOf("p2_b1"),
                ),
                "Sea factory placement must return null when only 3x3 and fog-adjacent 5x5 dead puddles exist",
            )
        }

        // 2B. Positive + Negative combined under MEMORY fog: 3x3 puddle + fog-touching 5x5 puddle rejected,
        // 14x14 navigable coastal sea on reachable east shore chosen!
        val puddleAndSeaWater = HashSet<Pair<Int, Int>>(puddlesOnlyWater)
        for (r in 14..27) for (c in 26..39) puddleAndSeaWater += c to r // 14x14 navigable main sea (196 cells >= 64)

        val seaMap = buildMap(w = 60, h = 60, waterCells = puddleAndSeaWater)
        val seaUnits = listOf(
            spawn("p2_cc", "commandCenter", "p2", Position(430.0, 450.0)), // (21, 22) between west puddles and east 14x14 sea
            spawn("p2_b1", "builder", "p2", Position(490.0, 450.0)),       // Pure-land builder on east shore (24, 22)
            spawn("p2_scout_e", "scout", "p2", Position(600.0, 300.0)),    // Reveals coastal main sea (west 5x5 still touches fog!)
            spawn("p1_cc", "commandCenter", "p1", Position(1050.0, 1050.0)),
        )
        withAiProbe(seaMap, seaPlayers, seaUnits, defs, maint, aiSeatId = "p2") { seaCtx, seaObs ->
            val seaRoster = AiRosterIndex.build(seaCtx)
            val seaPlacement = assertNotNull(
                advisor.selectBuildingPlacement(
                    context = seaCtx,
                    roster = seaRoster,
                    observation = seaObs,
                    buildingTypeId = "seaFactory",
                    baseAnchor = Position(430.0, 450.0),
                    constructorUnitIds = setOf("p2_b1"),
                ),
                "Sea factory must find navigable coastal main water",
            )
            assertTrue(
                seaPlacement.footprintCells.all { (c, r) -> c in 26..39 && r in 14..27 },
                "Sea factory must reject 3x3 & fog-adjacent 5x5 puddles and place inside the 14x14 main sea, got ${seaPlacement.footprintCells}",
            )
        }
    }

    @Test
    fun `AiPlacementAdvisor is strictly fog-safe with zero leakage of hidden buildings in unexplored black fog`() {
        val (defs, maint) = loadBuiltInCore()
        // Use maxSearchRingTiles = 26 so search rings sweep directly across unexplored black-fog cells at distance 22..25!
        val advisor = AiPlacementAdvisor(AiPlacementConfig(maxSearchRingTiles = 26))
        val map = buildMap(w = 60, h = 60)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
            Player("neutral", PlayerControl.NONE, "neutral"),
        )
        val baseSpawns = listOf(
            spawn("p2_cc", "commandCenter", "p2", Position(240.0, 240.0)), // (12, 12), sightRange = 20 -> explores up to col 32
            spawn("p2_b1", "builder", "p2", Position(180.0, 240.0)),       // (9, 12), outside p2_cc [11..13]x[11..13]
            spawn("p1_cc", "commandCenter", "p1", Position(1000.0, 1000.0)),
        )
        val spawnsWithHiddenFogBuilding = baseSpawns + listOf(
            // (35, 12) is 23 tiles from p2_cc (INSIDE maxSearchRingTiles = 26, yet > 20 sight range in unexplored black fog!)
            spawn("fog_ring_turret", "c_turret_t1", "neutral", Position(700.0, 240.0)),
            spawn("fog_ring_fac", "landFactory", "neutral", Position(760.0, 760.0)),
        )

        val fogRules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false)
        val candClean = withAiProbe(map, players, baseSpawns, defs, maint, aiSeatId = "p2", rules = fogRules) { ctxClean, obsClean ->
            val rosterClean = AiRosterIndex.build(ctxClean)
            assertNotNull(
                advisor.selectBuildingPlacement(ctxClean, rosterClean, obsClean, "landFactory", Position(240.0, 240.0)),
            )
        }
        val candHidden = withAiProbe(map, players, spawnsWithHiddenFogBuilding, defs, maint, aiSeatId = "p2", rules = fogRules) { ctxHidden, obsHidden ->
            val rosterHidden = AiRosterIndex.build(ctxHidden)
            assertNull(
                advisor.selectBuildingPlacement(
                    context = ctxHidden,
                    roster = rosterHidden,
                    observation = obsHidden,
                    buildingTypeId = "landFactory",
                    baseAnchor = Position(760.0, 760.0),
                ),
                "Placement search centered deep inside unexplored black fog must return null",
            )
            assertNotNull(
                advisor.selectBuildingPlacement(ctxHidden, rosterHidden, obsHidden, "landFactory", Position(240.0, 240.0)),
            )
        }
        assertEquals(candClean.position, candHidden.position)
        assertEquals(candClean.footprintCells, candHidden.footprintCells)
        assertEquals(candClean.score, candHidden.score)
    }
}

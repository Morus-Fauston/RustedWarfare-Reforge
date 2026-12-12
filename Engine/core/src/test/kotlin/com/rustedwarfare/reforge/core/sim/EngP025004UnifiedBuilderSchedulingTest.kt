package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.siteConstruction
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import com.rustedwarfare.reforge.core.sim.economy.*

/**
 * Regression matrix for `ENG-P025-004` (`SPEC §2.4` / `ADR-020` §1):
 * unified blueprint + landed-unfinished-building scheduling and unlocked surplus load-balancing.
 */
class EngP025004UnifiedBuilderSchedulingTest {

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

    private fun buildOpenMap(w: Int = 140, h: Int = 140): MapDefinition {
        val cellCount = w * h
        val blocked = BooleanArray(cellCount) { false }
        val gids = IntArray(cellCount) { 1 }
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
            waterTileIds = setOf(4),
            hoverBlockedTileIds = setOf(2),
            overCliffBlockedTileIds = emptySet(),
            buildingBlockedTileIds = emptySet(),
        )
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = gids,
            blocking = BlockingGrid(w, h, blocked),
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { true }),
            hoverBlockingOverride = BlockingGrid(w, h, blocked),
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { false }),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { false }),
            resourcePoolsOverride = BooleanArray(cellCount) { false },
            buildingBlockedOverride = BooleanArray(cellCount) { false },
            waterCellsOverride = BooleanArray(cellCount) { false },
            nativeLiquidCellsOverride = BooleanArray(cellCount) { false },
            cliffCellsOverride = BooleanArray(cellCount) { false },
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    private fun createSim(
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maint: MaintenanceContract,
        initialBalance: Long = 500_000L,
        worldSeed: Int = 2026004,
    ): SimulationContext {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p025-004-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = null,
            combatContract = CombatContract(worldSeed, -1, objIds, (units.size + 40).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to initialBalance }),
            maintenanceContract = maint,
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
        )
        return when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario rejected: ${res.error.code} - ${res.error.message}")
        }
    }

    private data class TieredBuildings(
        val builderId: String,
        val lightId: String,
        val mediumId: String,
        val heavyId: String,
    )

    /** Dynamically locates (builder, target=1 light, target=2 medium, target>=3 heavy) without hardcoding IDs. */
    private fun findTieredLandBuildings(defs: Map<String, UnitDefinition>): TieredBuildings {
        val mobileBuilders = defs.values.filter {
            it.building == null &&
                it.builder != null &&
                it.movement.type != MovementType.NONE &&
                it.movement.type != MovementType.WATER &&
                (it.maintenance == null || it.authoredMaintenance?.autoRepair == false)
        }.sortedBy { it.id }
        val landBuildings = defs.values.filter {
            it.building != null &&
                !it.building.requiresResourcePool &&
                it.foundationMovementType != MovementType.WATER &&
                it.siteConstruction != null
        }.sortedBy { it.id }

        for (b in mobileBuilders) {
            val light = landBuildings.firstOrNull {
                b.canConstruct(it) && BlueprintWorkScheduler.computeTargetBuilders(it) == 1 &&
                    ConstructionBlueprintPool.deriveUpgradeChainFromRoot(it.id, defs).size == 1
            }
            val medium = landBuildings.firstOrNull {
                b.canConstruct(it) && BlueprintWorkScheduler.computeTargetBuilders(it) == 2 &&
                    ConstructionBlueprintPool.deriveUpgradeChainFromRoot(it.id, defs).size == 1
            }
            val heavy = landBuildings.firstOrNull {
                b.canConstruct(it) && BlueprintWorkScheduler.computeTargetBuilders(it) >= 3 &&
                    ConstructionBlueprintPool.deriveUpgradeChainFromRoot(it.id, defs).size == 1
            }
            if (light != null && medium != null && heavy != null) {
                return TieredBuildings(b.id, light.id, medium.id, heavy.id)
            }
        }
        fail("Expected an ordinary mobile builder capable of light (1), medium (2), and heavy (>=3) land buildings")
    }

    private fun findGroundCombatUnit(defs: Map<String, UnitDefinition>): String =
        defs.values.sortedBy { it.id }.first { def ->
            def.movement.type == MovementType.LAND &&
                def.movement.moveSpeed > 0.5 &&
                def.combat != null &&
                def.builder == null &&
                def.building == null &&
                def.maximumHealth != null
        }.id

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `single light building caps surplus at 3, single medium at 4, and heavy at targetBuilders + 3 while manual expedite overrides cap`() {
        val (defs, maint) = loadBuiltInCore()
        val tiered = findTieredLandBuildings(defs)
        val heavyTarget = BlueprintWorkScheduler.computeTargetBuilders(defs.getValue(tiered.heavyId))
        val expectedHeavyCap = heavyTarget + 3
        assertEquals(3, BlueprintWorkScheduler.maxSurplusBuilders(1))
        assertEquals(4, BlueprintWorkScheduler.maxSurplusBuilders(2))
        assertEquals(expectedHeavyCap, BlueprintWorkScheduler.maxSurplusBuilders(heavyTarget))

        val map = buildOpenMap(w = 100, h = 100)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )

        // 1. Single light building + 4 idle builders -> exactly 3 assigned, 4th stays idle
        val lightUnits = (0 until 4).map { i ->
            UnitSpawn("b$i", "p1", tiered.builderId, Position(400.0 + i * 32.0, 400.0), 0.0)
        } + UnitSpawn("e1", "p2", tiered.builderId, Position(1800.0, 1800.0), 0.0)
        val simLight = createSim(map, players, lightUnits, defs, maint)
        try {
            assertTrue(
                simLight.submit(
                    PlaceBlueprintAction("bp-light", "p1", listOf(BlueprintPlacementRequest(tiered.lightId, Position(450.0, 520.0))), simLight.world),
                ) is ActionResult.Accepted,
            )
            simLight.advance(Step(1L, 1.0, "sim-tick"))
            val obs = simLight.observePlayer(simLight.world, "p1")
            val active = obs.units.count { it.ownerPlayerId == "p1" && it.tasks.isNotEmpty() }
            val idle = obs.units.count { it.ownerPlayerId == "p1" && it.tasks.isEmpty() }
            assertEquals(3, active, "Single light building (target=1) must auto-recruit up to 3 surplus builders")
            assertEquals(1, idle, "4th idle builder must stay standby once light building reaches cap 3")
        } finally {
            simLight.close()
        }

        // 2. Single medium building + 5 idle builders -> exactly 4 assigned, 5th stays idle
        val mediumUnits = (0 until 5).map { i ->
            UnitSpawn("b$i", "p1", tiered.builderId, Position(400.0 + i * 32.0, 400.0), 0.0)
        } + UnitSpawn("e1", "p2", tiered.builderId, Position(1800.0, 1800.0), 0.0)
        val simMed = createSim(map, players, mediumUnits, defs, maint)
        try {
            assertTrue(
                simMed.submit(
                    PlaceBlueprintAction("bp-med", "p1", listOf(BlueprintPlacementRequest(tiered.mediumId, Position(460.0, 540.0))), simMed.world),
                ) is ActionResult.Accepted,
            )
            simMed.advance(Step(1L, 1.0, "sim-tick"))
            val obs = simMed.observePlayer(simMed.world, "p1")
            val active = obs.units.count { it.ownerPlayerId == "p1" && it.tasks.isNotEmpty() }
            val idle = obs.units.count { it.ownerPlayerId == "p1" && it.tasks.isEmpty() }
            assertEquals(4, active, "Single medium building (target=2) must auto-recruit up to 4 surplus builders")
            assertEquals(1, idle, "5th idle builder must stay standby once medium building reaches cap 4")
        } finally {
            simMed.close()
        }

        // 3. Single heavy building + (expectedHeavyCap + 2) idle builders -> auto assigns expectedHeavyCap, manual expedite overrides to all
        val totalHeavyBuilders = expectedHeavyCap + 2
        val heavyUnits = (0 until totalHeavyBuilders).map { i ->
            UnitSpawn("b$i", "p1", tiered.builderId, Position(360.0 + i * 28.0, 400.0), 0.0)
        } + UnitSpawn("e1", "p2", tiered.builderId, Position(1800.0, 1800.0), 0.0)
        val simHeavy = createSim(map, players, heavyUnits, defs, maint)
        try {
            assertTrue(
                simHeavy.submit(
                    PlaceBlueprintAction("bp-heavy", "p1", listOf(BlueprintPlacementRequest(tiered.heavyId, Position(500.0, 560.0))), simHeavy.world),
                ) is ActionResult.Accepted,
            )
            simHeavy.advance(Step(1L, 1.0, "sim-tick"))
            val obs = simHeavy.observePlayer(simHeavy.world, "p1")
            val bpId = obs.constructionBlueprints.single().blueprintId
            val active = obs.units.count { it.ownerPlayerId == "p1" && it.tasks.firstOrNull()?.blueprintId == bpId }
            assertEquals(expectedHeavyCap, active, "Heavy building must auto-recruit up to targetBuilders+3 ($expectedHeavyCap)")

            val allIds = (0 until totalHeavyBuilders).map { "b$it" }
            assertTrue(
                simHeavy.submit(ExpediteBlueprintAction("exp-all-heavy", "p1", bpId, allIds, simHeavy.world)) is ActionResult.Accepted,
            )
            val obsExp = simHeavy.observePlayer(simHeavy.world, "p1")
            val expedited = obsExp.units.count { it.ownerPlayerId == "p1" && it.tasks.firstOrNull()?.blueprintId == bpId }
            assertEquals(totalHeavyBuilders, expedited, "Manual expedite must override heavy surplus cap")
        } finally {
            simHeavy.close()
        }
    }

    @Test
    fun `3 idle builders spread 1-1-1 and 6 idle builders spread 2-2-2 across 3 light sites without dogpiling`() {
        val (defs, maint) = loadBuiltInCore()
        val tiered = findTieredLandBuildings(defs)
        val map = buildOpenMap(w = 100, h = 100)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val siteReqs = listOf(
            BlueprintPlacementRequest(tiered.lightId, Position(420.0, 520.0)),
            BlueprintPlacementRequest(tiered.lightId, Position(520.0, 520.0)),
            BlueprintPlacementRequest(tiered.lightId, Position(620.0, 520.0)),
        )

        // 3 builders -> 1-1-1
        val sim3 = createSim(
            map,
            players,
            (0 until 3).map { i -> UnitSpawn("b$i", "p1", tiered.builderId, Position(400.0 + i * 32.0, 400.0), 0.0) } +
                UnitSpawn("e1", "p2", tiered.builderId, Position(1800.0, 1800.0), 0.0),
            defs,
            maint,
        )
        try {
            assertTrue(sim3.submit(PlaceBlueprintAction("p3", "p1", siteReqs, sim3.world)) is ActionResult.Accepted)
            sim3.advance(Step(1L, 1.0, "sim-tick"))
            val counts = sim3.observePlayer(sim3.world, "p1").units
                .filter { it.ownerPlayerId == "p1" }
                .mapNotNull { it.tasks.firstOrNull()?.blueprintId }
                .groupingBy { it }
                .eachCount()
            assertEquals(3, counts.size)
            assertEquals(listOf(1, 1, 1), counts.values.sorted(), "3 builders over 3 light sites must fan out 1-1-1: $counts")
        } finally {
            sim3.close()
        }

        // 6 builders -> 2-2-2
        val sim6 = createSim(
            map,
            players,
            (0 until 6).map { i -> UnitSpawn("b$i", "p1", tiered.builderId, Position(400.0 + i * 32.0, 400.0), 0.0) } +
                UnitSpawn("e1", "p2", tiered.builderId, Position(1800.0, 1800.0), 0.0),
            defs,
            maint,
        )
        try {
            assertTrue(sim6.submit(PlaceBlueprintAction("p6", "p1", siteReqs, sim6.world)) is ActionResult.Accepted)
            sim6.advance(Step(1L, 1.0, "sim-tick"))
            val counts = sim6.observePlayer(sim6.world, "p1").units
                .filter { it.ownerPlayerId == "p1" }
                .mapNotNull { it.tasks.firstOrNull()?.blueprintId }
                .groupingBy { it }
                .eachCount()
            assertEquals(3, counts.size)
            assertEquals(listOf(2, 2, 2), counts.values.sorted(), "6 builders over 3 light sites must load-balance 2-2-2: $counts")
        } finally {
            sim6.close()
        }
    }

    @Test
    fun `traditional BuildAction landed unfinished building auto-recruits nearby idle builders while respecting radius, cap, and manual guards`() {
        val (defs, maint) = loadBuiltInCore()
        val tiered = findTieredLandBuildings(defs)
        val map = buildOpenMap(w = 140, h = 100)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val sitePos = Position(420.0, 420.0)
        val units = listOf(
            UnitSpawn("bOwner", "p1", tiered.builderId, Position(380.0, 420.0), 0.0),
            UnitSpawn("bNear1", "p1", tiered.builderId, Position(340.0, 380.0), 0.0),
            UnitSpawn("bNear2", "p1", tiered.builderId, Position(340.0, 460.0), 0.0),
            UnitSpawn("bNear3", "p1", tiered.builderId, Position(300.0, 420.0), 0.0),
            UnitSpawn("bGuard", "p1", tiered.builderId, Position(460.0, 380.0), 0.0),
            UnitSpawn("bPatrol", "p1", tiered.builderId, Position(460.0, 460.0), 0.0),
            UnitSpawn("bHold", "p1", tiered.builderId, Position(480.0, 420.0), 0.0),
            UnitSpawn("bCooldown", "p1", tiered.builderId, Position(420.0, 350.0), 0.0),
            // 1200px away (> DIRECT_BUILDER_RECRUIT_RADIUS 1000px): must NOT be recruited
            UnitSpawn("bFar", "p1", tiered.builderId, Position(1620.0, 420.0), 0.0),
            UnitSpawn("e1", "p2", tiered.builderId, Position(2600.0, 1800.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint)
        try {
            assertTrue(sim.submit(GuardAction("g-1", "p1", "bGuard", target = Position(460.0, 380.0), world = sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(PatrolAction("p-1", "p1", "bPatrol", Position(520.0, 460.0), append = false, world = sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(HoldPositionAction("h-1", "p1", "bHold", sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(StopAction("s-1", "p1", "bCooldown", sim.world)) is ActionResult.Accepted)

            // Issue traditional BuildAction (NOT PlaceBlueprintAction -> blueprintPool remains completely empty!)
            val nonce = "0123456789abcdef0123456789abcdef"
            assertTrue(
                sim.submit(BuildAction("trad-build", "p1", "bOwner", tiered.lightId, sitePos, nonce, sim.world)) is ActionResult.Accepted,
            )

            // Advance until foundation lands + at least 8 ticks so scheduler cadence (4 ticks) fires on the landed entity
            var landedSiteId: String? = null
            var step = 0L
            while (step < 120L) {
                sim.advance(Step(step++, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                val site = obs.units.firstOrNull {
                    it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.constructionProgress < 1f
                }
                if (site != null) {
                    landedSiteId = site.unitId
                    break
                }
            }
            assertNotNull(landedSiteId, "Traditional BuildAction must land an unfinished building entity")
            repeat(8) { sim.advance(Step(step++, 1.0, "sim-tick")) }

            val obs = sim.observePlayer(sim.world, "p1")
            assertTrue(obs.constructionBlueprints.isEmpty(), "blueprintPool must remain empty for traditional BuildAction")

            val assisting = obs.units.filter { u ->
                u.ownerPlayerId == "p1" &&
                    u.tasks.firstOrNull()?.kind == UnitTaskKind.CONSTRUCT &&
                    u.tasks.firstOrNull()?.targetUnitId == landedSiteId
            }.map { it.unitId }.sorted()

            // Light building cap is 3: bOwner + 2 nearest eligible idle builders (3 total), 3rd nearby idle stays standby!
            assertEquals(3, assisting.size, "Landed unfinished light building must auto-recruit up to cap 3 total workers: $assisting")
            assertTrue("bOwner" in assisting, "Original builder must stay on CONSTRUCT")
            assertEquals(UnitTaskKind.GUARD, obs.units.first { it.unitId == "bGuard" }.tasks.firstOrNull()?.kind)
            assertEquals(UnitTaskKind.PATROL, obs.units.first { it.unitId == "bPatrol" }.tasks.firstOrNull()?.kind)
            assertTrue(obs.units.first { it.unitId == "bHold" }.tasks.isEmpty(), "HoldPosition builder must never be recruited")
            assertTrue(obs.units.first { it.unitId == "bCooldown" }.tasks.isEmpty(), "Builder in 3s manual withdrawal cooldown must never be recruited")
            assertTrue(obs.units.first { it.unitId == "bFar" }.tasks.isEmpty(), "Builder beyond 1000px radius must never be recruited")

            // Manual ResumeConstructionAction overrides cap 3 -> 4th builder joins!
            val standbyNear = listOf("bNear1", "bNear2", "bNear3").first { it !in assisting }
            assertTrue(
                sim.submit(ResumeConstructionAction("manual-4th", "p1", standbyNear, landedSiteId, sim.world)) is ActionResult.Accepted,
            )
            val obsAfterManual = sim.observePlayer(sim.world, "p1")
            val manualCount = obsAfterManual.units.count { u ->
                u.ownerPlayerId == "p1" &&
                    u.tasks.firstOrNull()?.kind == UnitTaskKind.CONSTRUCT &&
                    u.tasks.firstOrNull()?.targetUnitId == landedSiteId
            }
            assertEquals(4, manualCount, "Manual ResumeConstructionAction must override auto surplus cap (3 -> 4)")

            // Advance to completion and confirm all workers return to idle
            var completed = false
            while (step < 1500L) {
                sim.advance(Step(step++, 1.0, "sim-tick"))
                val cur = sim.observePlayer(sim.world, "p1").units.firstOrNull { it.unitId == landedSiteId }
                if (cur != null && cur.constructionProgress >= 1f) {
                    completed = true
                    break
                }
            }
            assertTrue(completed, "Assisted landed building must finish cleanly")
        } finally {
            sim.close()
        }
    }

    @Test
    fun `idle ordinary builders never auto-repair completed damaged units or completed damaged buildings`() {
        val (defs, maint) = loadBuiltInCore()
        val tiered = findTieredLandBuildings(defs)
        val tankId = findGroundCombatUnit(defs)
        val map = buildOpenMap(w = 80, h = 80)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = listOf(
            UnitSpawn("b1", "p1", tiered.builderId, Position(300.0, 300.0), 0.0),
            UnitSpawn("b2", "p1", tiered.builderId, Position(340.0, 300.0), 0.0),
            UnitSpawn("damagedBld", "p1", tiered.lightId, Position(320.0, 360.0), 0.0),
            UnitSpawn("damagedTank", "p1", tankId, Position(260.0, 320.0), 0.0),
            UnitSpawn("e1", "p2", tiered.builderId, Position(1400.0, 1400.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint)
        try {
            // Damage both the completed building and completed tank directly (both remain constructionProgress == 1f)
            val bldMut = sim.currentStepState.units.getValue("damagedBld")
            val tankMut = sim.currentStepState.units.getValue("damagedTank")
            assertTrue(BuildingWork.isReady(bldMut))
            assertTrue(BuildingWork.isReady(tankMut))
            val bldDamagedHp = (bldMut.health!! * 0.5).coerceAtLeast(10.0)
            val tankDamagedHp = (tankMut.health!! * 0.5).coerceAtLeast(10.0)
            bldMut.health = bldDamagedHp
            tankMut.health = tankDamagedHp

            for (s in 0L until 180L) {
                sim.advance(Step(s, 1.0, "sim-tick"))
            }
            val obs = sim.observePlayer(sim.world, "p1")
            assertTrue(obs.units.first { it.unitId == "b1" }.tasks.isEmpty(), "Ordinary idle builder must not auto-repair completed damaged units/buildings")
            assertTrue(obs.units.first { it.unitId == "b2" }.tasks.isEmpty(), "Ordinary idle builder must not auto-repair completed damaged units/buildings")
            assertEquals(bldDamagedHp, obs.units.first { it.unitId == "damagedBld" }.health!!, 1e-6)
            assertEquals(tankDamagedHp, obs.units.first { it.unitId == "damagedTank" }.health!!, 1e-6)
        } finally {
            sim.close()
        }
    }

    @Test
    fun `auto-recruited site assist pops immediately upon completion without auto-healing construction damage`() {
        val (defs, maint) = loadBuiltInCore()
        val tiered = findTieredLandBuildings(defs)
        val map = buildOpenMap(w = 80, h = 80)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = listOf(
            UnitSpawn("bOwner", "p1", tiered.builderId, Position(360.0, 360.0), 0.0),
            UnitSpawn("bAuto", "p1", tiered.builderId, Position(440.0, 360.0), 0.0),
            UnitSpawn("e1", "p2", tiered.builderId, Position(1400.0, 1400.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint)
        try {
            val nonce = "11223344556677889900aabbccddeeff"
            assertTrue(
                sim.submit(BuildAction("build-dmg", "p1", "bOwner", tiered.lightId, Position(400.0, 360.0), nonce, sim.world)) is ActionResult.Accepted,
            )
            var siteId: String? = null
            var step = 0L
            while (step < 120L) {
                sim.advance(Step(step++, 1.0, "sim-tick"))
                val found = sim.observePlayer(sim.world, "p1").units.firstOrNull {
                    it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX)
                }
                if (found != null) {
                    siteId = found.unitId
                    break
                }
            }
            assertNotNull(siteId)
            // Stop original builder so ONLY bAuto (recruited by site-auto:) completes the damaged building
            assertTrue(sim.submit(StopAction("stop-owner", "p1", "bOwner", sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(HoldPositionAction("hold-owner", "p1", "bOwner", sim.world)) is ActionResult.Accepted)
            val siteMut = sim.currentStepState.units.getValue(siteId)
            val damagedHp = (siteMut.health!! * 0.6).coerceAtLeast(10.0)
            siteMut.health = damagedHp

            var sawAutoAssist = false
            var completed = false
            while (step < 1500L) {
                sim.advance(Step(step++, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                val bAuto = obs.units.first { it.unitId == "bAuto" }
                if (bAuto.tasks.firstOrNull()?.actionId?.startsWith(BlueprintWorkScheduler.AUTO_SITE_ASSIST_ACTION_PREFIX) == true) {
                    sawAutoAssist = true
                }
                val site = obs.units.first { it.unitId == siteId }
                if (site.constructionProgress >= 1f) {
                    completed = true
                    break
                }
            }
            assertTrue(sawAutoAssist, "Idle bAuto must auto-assist the landed unfinished site")
            assertTrue(completed, "bAuto must complete the unfinished site")
            repeat(60) { sim.advance(Step(step++, 1.0, "sim-tick")) }
            val obsAfter = sim.observePlayer(sim.world, "p1")
            assertTrue(obsAfter.units.first { it.unitId == "bAuto" }.tasks.isEmpty(), "Auto-assist task must pop cleanly once building completes")
            assertEquals(damagedHp, obsAfter.units.first { it.unitId == siteId }.health!!, 1e-6, "Auto-assist must never convert into post-completion HP repair")
        } finally {
            sim.close()
        }
    }

    @Test
    fun `unified blueprint plus landed-site surplus scheduling is SHA-256 deterministic across same-seed replays`() {
        val (defs, maint) = loadBuiltInCore()
        val tiered = findTieredLandBuildings(defs)
        val map = buildOpenMap(w = 100, h = 100)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = (0 until 6).map { i ->
            UnitSpawn("b$i", "p1", tiered.builderId, Position(360.0 + i * 32.0, 360.0), 0.0)
        } + UnitSpawn("e1", "p2", tiered.builderId, Position(1800.0, 1800.0), 0.0)

        fun runReplayHash(): String {
            val sim = createSim(map, players, units, defs, maint, worldSeed = 994004)
            try {
                // Mix a traditional BuildAction (landed unfinished building) + 2 pending blueprints
                val nonce = "fedcba9876543210fedcba9876543210"
                assertTrue(sim.submit(BuildAction("mix-trad", "p1", "b0", tiered.lightId, Position(380.0, 480.0), nonce, sim.world)) is ActionResult.Accepted)
                assertTrue(
                    sim.submit(
                        PlaceBlueprintAction(
                            "mix-bp",
                            "p1",
                            listOf(
                                BlueprintPlacementRequest(tiered.lightId, Position(500.0, 480.0)),
                                BlueprintPlacementRequest(tiered.mediumId, Position(640.0, 480.0)),
                            ),
                            sim.world,
                        ),
                    ) is ActionResult.Accepted,
                )
                val trace = StringBuilder()
                for (s in 0L..300L) {
                    sim.advance(Step(s, 1.0, "sim-tick"))
                    if (s % 25L == 0L) {
                        val obs = sim.observePlayer(sim.world, "p1")
                        trace.append("s=").append(s).append("|bal=").append(obs.balance)
                        for (u in obs.units.sortedBy { it.unitId }) {
                            trace.append('|').append(u.unitId).append(':')
                                .append(u.position.x.toRawBits()).append(',')
                                .append(u.position.y.toRawBits()).append('#')
                                .append(u.constructionProgress.toRawBits()).append('/')
                                .append(u.tasks.joinToString(",") { "${it.kind}:${it.blueprintId ?: it.targetUnitId}" })
                        }
                        trace.append('\n')
                    }
                }
                return sha256Hex(trace.toString())
            } finally {
                sim.close()
            }
        }

        val h1 = runReplayHash()
        val h2 = runReplayHash()
        assertEquals(h1, h2, "Same-seed replay with mixed blueprints & landed unfinished sites must produce identical SHA-256")
    }
}

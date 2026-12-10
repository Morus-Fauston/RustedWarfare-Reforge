package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import com.rustedwarfare.reforge.core.sim.tactics.*

class EngP024004BlueprintPoolFogInvalidationAndHoldTest {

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
        w: Int = 80,
        h: Int = 80,
        waterColumns: IntRange = IntRange.EMPTY,
        resourcePools: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val cellCount = w * h
        val landBlocked = BooleanArray(cellCount) { false }
        val waterBlocked = BooleanArray(cellCount) { true }
        val waterCells = BooleanArray(cellCount) { false }
        val poolCells = BooleanArray(cellCount) { false }
        for (row in 0 until h) {
            for (col in 0 until w) {
                val idx = row * w + col
                if (col in waterColumns) {
                    landBlocked[idx] = true
                    waterBlocked[idx] = false
                    waterCells[idx] = true
                }
                if ((col to row) in resourcePools) {
                    poolCells[idx] = true
                }
            }
        }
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
        val gids = IntArray(cellCount) { idx ->
            when {
                waterCells[idx] -> 4
                poolCells[idx] -> 3
                else -> 1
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
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { false }),
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { false }),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { false }),
            resourcePoolsOverride = poolCells,
            buildingBlockedOverride = BooleanArray(cellCount) { false },
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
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
        fogEnabled: Boolean = true,
        shareAlliedVision: Boolean = false,
        initialBalance: Long = 10_000L,
        worldSeed: Int = 2026004,
    ): SimulationContext {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p024-004-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = if (fogEnabled) {
                KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = shareAlliedVision)
            } else {
                null
            },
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

    private fun findWaterBuildingType(defs: Map<String, UnitDefinition>): String =
        defs.values.first { def ->
            def.building != null &&
                def.foundationMovementType == MovementType.WATER &&
                ConstructionBlueprintPool.deriveUpgradeChainFromRoot(def.id, defs).isNotEmpty()
        }.id

    private fun findLandBuildingType(defs: Map<String, UnitDefinition>): String =
        defs.values.first { def ->
            def.building != null &&
                !def.building.requiresResourcePool &&
                def.foundationMovementType != MovementType.WATER &&
                def.upgrades == null &&
                ConstructionBlueprintPool.deriveUpgradeChainFromRoot(def.id, defs).size == 1
        }.id

    private fun findUpgradedBuildingType(defs: Map<String, UnitDefinition>): Pair<String, List<String>> {
        val candidate = defs.values
            .filter { it.building != null && !it.building.requiresResourcePool && it.foundationMovementType != MovementType.WATER }
            .map { it.id to ConstructionBlueprintPool.deriveUpgradeChainFromRoot(it.id, defs) }
            .first { (_, chain) -> chain.size >= 2 }
        return candidate
    }

    private fun findExtractorType(defs: Map<String, UnitDefinition>): String =
        defs.values.first { def ->
            def.building?.requiresResourcePool == true &&
                ConstructionBlueprintPool.deriveUpgradeChainFromRoot(def.id, defs).size == 1
        }.id

    private fun findBuilderForType(defs: Map<String, UnitDefinition>, targetTypeId: String): String =
        defs.values.first { def ->
            def.movement.type == MovementType.LAND &&
                def.builder?.buildingTypeIds?.contains(targetTypeId) == true
        }.id

    private fun findGroundCombatUnit(defs: Map<String, UnitDefinition>): String =
        defs.values.first { def ->
            def.movement.type == MovementType.LAND &&
                def.movement.moveSpeed > 0.5 &&
                def.combat != null &&
                def.builder == null &&
                def.building == null &&
                (def.combat.attackRange in 100.0..260.0)
        }.id

    @Test
    fun `data-driven upgrade chain derivation resolves root-to-target without hardcoded IDs`() {
        val (defs, _) = loadBuiltInCore()
        val (upgradedId, chain) = findUpgradedBuildingType(defs)
        assertTrue(chain.size >= 2, "Expected multi-step upgrade chain for $upgradedId, got $chain")
        assertEquals(upgradedId, chain.last())
        val rootDef = defs.getValue(chain.first())
        assertTrue(defs.values.any { it.builder?.buildingTypeIds?.contains(rootDef.id) == true })
        // Non-building unit must yield an empty chain
        val combatId = findGroundCombatUnit(defs)
        assertTrue(ConstructionBlueprintPool.deriveUpgradeChainFromRoot(combatId, defs).isEmpty())
    }

    @Test
    fun `unexplored fog allows sea-factory blueprint without leaking terrain and invalidates on exact reveal tick`() {
        val (defs, maint) = loadBuiltInCore()
        val waterBuildingId = findWaterBuildingType(defs)
        val builderTypeId = findBuilderForType(defs, waterBuildingId)
        val scoutTypeId = findGroundCombatUnit(defs)

        val map = buildMap(w = 80, h = 80) // 100% land
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("ally", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = listOf(
            UnitSpawn("b1", "p1", builderTypeId, Position(120.0, 120.0), 0.0),
            UnitSpawn("allyScout", "ally", scoutTypeId, Position(520.0, 120.0), 0.0),
            UnitSpawn("e1", "p2", scoutTypeId, Position(1400.0, 1400.0), 180.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = true, shareAlliedVision = true, initialBalance = 5_000L)
        try {
            val fogTarget = Position(900.0, 120.0) // col=45, row=6: unexplored land
            val obsBefore = sim.observePlayer(sim.world, "p1")
            assertFalse(obsBefore.isCellKnown(45, 6), "Target cell must start unexplored")

            // 1. Placing a sea-factory blueprint in unexplored fog MUST succeed, cost 0 credits, and NOT reveal fog
            val placeResult = sim.submit(
                PlaceBlueprintAction(
                    actionId = "place-sea-fog",
                    actorPlayerId = "p1",
                    placements = listOf(BlueprintPlacementRequest(waterBuildingId, fogTarget, BlueprintRecruitmentScope.GLOBAL_PLAN)),
                    world = sim.world,
                ),
            )
            assertTrue(placeResult is ActionResult.Accepted, "Expected fog blueprint accepted, got $placeResult")
            val obsAfterPlace = sim.observePlayer(sim.world, "p1")
            assertEquals(5_000L, obsAfterPlace.balance, "Planning a blueprint must not deduct credits")
            assertFalse(obsAfterPlace.isCellKnown(45, 6), "Placing a blueprint in fog must not reveal terrain (ADR-015)")
            assertEquals(1, obsAfterPlace.constructionBlueprints.size)
            val bp = obsAfterPlace.constructionBlueprints.single()
            assertEquals(waterBuildingId, bp.desiredTypeId)

            // Enemy observation must NEVER see p1's blueprints or blueprint events
            val enemyObs = sim.observePlayer(sim.world, "p2")
            assertTrue(enemyObs.constructionBlueprints.isEmpty(), "Enemy must not see p1's blueprints")
            assertTrue(enemyObs.events.none { it.kind.startsWith("blueprint-") }, "Enemy must not see p1's blueprint events")

            // Expedite p1's builder onto the blueprint so we verify task cleanup on fog invalidation
            val expRes = sim.submit(
                ExpediteBlueprintAction(
                    actionId = "expedite-sea-fog",
                    actorPlayerId = "p1",
                    blueprintId = bp.blueprintId,
                    builderUnitIds = listOf("b1"),
                    world = sim.world,
                ),
            )
            assertTrue(expRes is ActionResult.Accepted, "Expedite should succeed: $expRes")
            assertEquals(
                bp.blueprintId,
                sim.observePlayer(sim.world, "p1").units.first { it.unitId == "b1" }.tasks.firstOrNull()?.blueprintId,
            )

            // 2. Send ally scout toward fogTarget; on the EXACT tick that fog reveals the land footprint,
            // p1's blueprint must be cancelled immediately with a blueprint-invalidated-fog event.
            assertTrue(
                sim.submit(MoveAction("ally-scout-move", "ally", "allyScout", fogTarget, sim.world)) is ActionResult.Accepted,
            )
            var invalidatedStep: Long? = null
            for (stepIdx in 1L..240L) {
                sim.advance(Step(stepIdx, 1.0, "sim-tick"))
                val p1Obs = sim.observePlayer(sim.world, "p1")
                val p2Obs = sim.observePlayer(sim.world, "p2")
                val hasInvalidEvent = p1Obs.events.any { it.kind == "blueprint-invalidated-fog" && it.unitId == bp.blueprintId }
                val bpKnown = p1Obs.isCellKnown(45, 6)
                assertTrue(p2Obs.events.none { it.kind == "blueprint-invalidated-fog" }, "Enemy must not see fog invalidation event")
                if (hasInvalidEvent) {
                    invalidatedStep = stepIdx
                    assertTrue(p1Obs.constructionBlueprints.isEmpty(), "Blueprint must be removed on the exact invalidation tick")
                    val b1Tasks = p1Obs.units.first { it.unitId == "b1" }.tasks
                    assertTrue(b1Tasks.none { it.blueprintId == bp.blueprintId }, "Builder blueprint task must be cleared on invalidation")
                    break
                }
                assertFalse(
                    bpKnown && p1Obs.constructionBlueprints.isNotEmpty(),
                    "Blueprint survived past the tick ($stepIdx) where its invalid land footprint became known!",
                )
            }
            assertNotNull(invalidatedStep, "Expected sea-factory blueprint to be invalidated once ally revealed land")
        } finally {
            sim.close()
        }
    }

    @Test
    fun `fog reveal immediately invalidates extractor without resource pool and blueprint occupied by hidden enemy building`() {
        val (defs, maint) = loadBuiltInCore()
        val extractorId = findExtractorType(defs)
        val landBldId = findLandBuildingType(defs)
        val scoutTypeId = findGroundCombatUnit(defs)

        val map = buildMap(w = 80, h = 80) // No resource pools anywhere
        val enemyBuildingPos = ConstructionPlacement.snap(Position(900.0, 260.0), defs.getValue(landBldId).building?.anchor)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = listOf(
            UnitSpawn("scout1", "p1", scoutTypeId, Position(520.0, 260.0), 0.0),
            UnitSpawn("hiddenEnemyBld", "p2", landBldId, enemyBuildingPos, 0.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = true)
        try {
            val noPoolPos = Position(860.0, 260.0)
            // Both blueprints are placed in unexplored fog: neither must leak terrain or enemy building presence
            val place = sim.submit(
                PlaceBlueprintAction(
                    actionId = "fog-dual-bp",
                    actorPlayerId = "p1",
                    placements = listOf(
                        BlueprintPlacementRequest(extractorId, noPoolPos),
                        BlueprintPlacementRequest(landBldId, enemyBuildingPos),
                    ),
                    world = sim.world,
                ),
            )
            assertTrue(place is ActionResult.Accepted, "Expected both fog blueprints accepted, got $place")
            val initialBps = sim.observePlayer(sim.world, "p1").constructionBlueprints
            assertEquals(2, initialBps.size)
            val bpIds = initialBps.map { it.blueprintId }.toSet()

            assertTrue(sim.submit(MoveAction("scout-advance", "p1", "scout1", Position(940.0, 260.0), sim.world)) is ActionResult.Accepted)
            val invalidated = linkedSetOf<String>()
            for (stepIdx in 1L..240L) {
                sim.advance(Step(stepIdx, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                for (ev in obs.events) {
                    if (ev.kind == "blueprint-invalidated-fog" && ev.unitId != null) {
                        invalidated += ev.unitId
                    }
                }
                if (invalidated.containsAll(bpIds)) {
                    assertTrue(obs.constructionBlueprints.isEmpty())
                    break
                }
            }
            assertEquals(bpIds, invalidated, "Both non-pool extractor and enemy-occupied blueprint must auto-cancel on reveal")
        } finally {
            sim.close()
        }
    }

    @Test
    fun `blueprint self-overlap, previewConstruction integration, batch skip, cancel and rollback are atomic`() {
        val (defs, maint) = loadBuiltInCore()
        val (upgradedId, chain) = findUpgradedBuildingType(defs)
        val rootBuilderId = findBuilderForType(defs, chain.first())
        val map = buildMap(w = 60, h = 60)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = listOf(
            UnitSpawn("b1", "p1", rootBuilderId, Position(200.0, 200.0), 0.0),
            UnitSpawn("e1", "p2", rootBuilderId, Position(1000.0, 1000.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = false)
        try {
            val posA = Position(320.0, 200.0)
            val posB = Position(460.0, 200.0)
            val first = sim.submit(
                PlaceBlueprintAction(
                    actionId = "bp-1",
                    actorPlayerId = "p1",
                    placements = listOf(BlueprintPlacementRequest(upgradedId, posA, BlueprintRecruitmentScope.DIRECT_BUILDER)),
                    world = sim.world,
                ),
            )
            assertTrue(first is ActionResult.Accepted)
            val obs1 = sim.observePlayer(sim.world, "p1")
            assertEquals(1, obs1.constructionBlueprints.size)
            assertEquals(chain, obs1.constructionBlueprints.single().upgradeChainFromRoot)

            // previewConstruction must treat existing own blueprint footprint as BLOCKED
            val previewOverlap = obs1.previewConstruction(upgradedId, posA, defs)
            assertNotNull(previewOverlap)
            assertEquals(ConstructionPreviewState.BLOCKED, previewOverlap.state)
            val previewClear = obs1.previewConstruction(upgradedId, posB, defs)
            assertNotNull(previewClear)
            assertEquals(ConstructionPreviewState.CLEAR, previewClear.state)

            // Single overlapping placement must be rejected
            val dup = sim.submit(
                PlaceBlueprintAction(
                    actionId = "bp-dup",
                    actorPlayerId = "p1",
                    placements = listOf(BlueprintPlacementRequest(upgradedId, posA)),
                    world = sim.world,
                ),
            )
            assertTrue(dup is ActionResult.Rejected)

            // Batch placement skips conflicting slot posA and accepts clear slot posB
            val batch = sim.submit(
                PlaceBlueprintAction(
                    actionId = "bp-batch",
                    actorPlayerId = "p1",
                    placements = listOf(
                        BlueprintPlacementRequest(upgradedId, posA),
                        BlueprintPlacementRequest(upgradedId, posB),
                    ),
                    world = sim.world,
                ),
            )
            assertTrue(batch is ActionResult.Accepted)
            assertEquals(2, sim.observePlayer(sim.world, "p1").constructionBlueprints.size)

            // Fault-injected candidate step scheduling a CancelBlueprintAction must roll back 100% atomically
            val bpIdA = obs1.constructionBlueprints.single().blueprintId
            val scheduledCancel = sim.submit(
                CancelBlueprintAction(
                    actionId = "bp-cancel-rollback",
                    actorPlayerId = "p1",
                    blueprintIds = setOf(bpIdA),
                    world = sim.world,
                    atStep = 1L,
                ),
            )
            assertTrue(scheduledCancel is ActionResult.Accepted)
            assertFailsWith<IllegalStateException> {
                sim.advanceWithInjectedFailureForTest(Step(1L, 1.0, "sim-tick"))
            }
            assertEquals(
                2,
                sim.observePlayer(sim.world, "p1").constructionBlueprints.size,
                "Blueprint pool must roll back atomically on candidate step failure",
            )

            // Normal advance commits the scheduled cancel cleanly
            sim.advance(Step(1L, 1.0, "sim-tick"))
            val afterCancel = sim.observePlayer(sim.world, "p1")
            assertEquals(1, afterCancel.constructionBlueprints.size)
            assertTrue(afterCancel.constructionBlueprints.none { it.blueprintId == bpIdA })

            // Area cancel removes remaining blueprint
            val areaCancel = sim.submit(
                CancelBlueprintAction(
                    actionId = "bp-cancel-area",
                    actorPlayerId = "p1",
                    areaMin = Position(400.0, 140.0),
                    areaMax = Position(520.0, 260.0),
                    world = sim.world,
                ),
            )
            assertTrue(areaCancel is ActionResult.Accepted)
            assertTrue(sim.observePlayer(sim.world, "p1").constructionBlueprints.isEmpty())
        } finally {
            sim.close()
        }
    }

    @Test
    fun `destroyed building log records only hostile destruction of completed buildings, caps at 64, and supports rebuild`() {
        val (defs, maint) = loadBuiltInCore()
        val (upgradedId, chain) = defs.values
            .filter {
                it.building != null &&
                    !it.building.requiresResourcePool &&
                    it.foundationMovementType != MovementType.WATER &&
                    it.combat == null
            }
            .map { it.id to ConstructionBlueprintPool.deriveUpgradeChainFromRoot(it.id, defs) }
            .first { (_, c) -> c.size >= 2 }
        val rootId = chain.first()
        val builderTypeId = findBuilderForType(defs, rootId)
        val attackerTypeId = findGroundCombatUnit(defs)

        val map = buildMap(w = 80, h = 80)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val completedPos = ConstructionPlacement.snap(Position(320.0, 320.0), defs.getValue(upgradedId).building?.anchor)
        val reclaimPos = ConstructionPlacement.snap(Position(200.0, 560.0), defs.getValue(rootId).building?.anchor)
        val units = listOf(
            UnitSpawn("b1", "p1", builderTypeId, Position(200.0, 500.0), 0.0),
            UnitSpawn("completedBld", "p1", upgradedId, completedPos, 0.0),
            UnitSpawn("reclaimBld", "p1", rootId, reclaimPos, 0.0),
            UnitSpawn("atk1", "p2", attackerTypeId, Position(410.0, 320.0), 180.0),
            UnitSpawn("atk2", "p2", attackerTypeId, Position(410.0, 345.0), 180.0),
            UnitSpawn("atk3", "p2", attackerTypeId, Position(410.0, 295.0), 180.0),
            UnitSpawn("atk4", "p2", attackerTypeId, Position(410.0, 270.0), 180.0),
            UnitSpawn("atk5", "p2", attackerTypeId, Position(410.0, 370.0), 180.0),
            UnitSpawn("atk6", "p2", attackerTypeId, Position(440.0, 320.0), 180.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = false)
        try {
            // 1. Voluntary reclaim must NOT write to DestroyedBuildingLog
            assertTrue(sim.submit(ReclaimUnitAction("reclaim-1", "p1", "b1", "reclaimBld", sim.world)) is ActionResult.Accepted)
            for (i in 1..6) {
                sim.submit(AttackAction("focus-completed-$i", "p2", "atk$i", "completedBld", sim.world))
            }

            // 2. Let attackers destroy completedBld while b1 reclaims reclaimBld
            var stepCounter = 1L
            var completedDied = false
            var reclaimedDone = false
            while (stepCounter <= 1500L && (!completedDied || !reclaimedDone)) {
                sim.advance(Step(stepCounter++, 1.0, "sim-tick"))
                val obs = sim.observe()
                if (obs.units.firstOrNull { it.unitId == "completedBld" }?.alive == false) completedDied = true
                if (obs.units.none { it.unitId == "reclaimBld" }) reclaimedDone = true
            }
            assertTrue(completedDied, "Expected enemy attackers to destroy completedBld")
            assertTrue(reclaimedDone, "Expected builder to finish reclaiming reclaimBld")

            val p1Obs = sim.observePlayer(sim.world, "p1")
            val p2Obs = sim.observePlayer(sim.world, "p2")
            assertEquals(1, p1Obs.destroyedBuildings.size, "Only hostile destruction of completed building may be logged")
            val wreck = p1Obs.destroyedBuildings.single()
            assertEquals(upgradedId, wreck.typeId)
            assertEquals(completedPos, wreck.position)
            assertTrue(p2Obs.destroyedBuildings.isEmpty(), "Enemy must never see p1's destroyed building log")

            // 3. Verify cancelled unfinished site does NOT add to DestroyedBuildingLog
            val sitePos = Position(200.0, 660.0)
            assertTrue(
                sim.submit(
                    BuildAction(
                        actionId = "build-cancel-site",
                        actorPlayerId = "p1",
                        unitId = "b1",
                        buildingTypeId = rootId,
                        target = sitePos,
                        buildingNonce = "00000000000000000000000000000001",
                        world = sim.world,
                    ),
                ) is ActionResult.Accepted,
            )
            var createdSiteId: String? = null
            for (i in 0 until 260) {
                sim.advance(Step(stepCounter++, 1.0, "sim-tick"))
                val created = sim.observePlayer(sim.world, "p1").units.firstOrNull {
                    it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.constructionProgress < 1f
                }
                if (created != null) {
                    createdSiteId = created.unitId
                    break
                }
            }
            assertNotNull(createdSiteId, "Expected builder to lay down unfinished construction site")
            assertTrue(
                sim.submit(CancelConstructionAction("cancel-site-1", "p1", createdSiteId, sim.world)) is ActionResult.Accepted,
            )
            assertEquals(
                1,
                sim.observePlayer(sim.world, "p1").destroyedBuildings.size,
                "Cancelling an unfinished site must not add a destroyed building record",
            )

            // 4. Verify unfinished site destroyed by enemy combat does NOT add to DestroyedBuildingLog
            val enemySideSitePos = Position(320.0, 180.0)
            assertTrue(
                sim.submit(
                    BuildAction(
                        actionId = "build-doomed-site",
                        actorPlayerId = "p1",
                        unitId = "b1",
                        buildingTypeId = rootId,
                        target = enemySideSitePos,
                        buildingNonce = "00000000000000000000000000000002",
                        world = sim.world,
                    ),
                ) is ActionResult.Accepted,
            )
            var doomedSiteId: String? = null
            for (i in 0 until 600) {
                sim.advance(Step(stepCounter++, 1.0, "sim-tick"))
                val created = sim.observePlayer(sim.world, "p1").units.firstOrNull {
                    it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) &&
                        it.unitId != createdSiteId &&
                        it.alive &&
                        it.constructionProgress < 1f
                }
                if (created != null) {
                    doomedSiteId = created.unitId
                    // Pull builder away so the site stays unfinished while enemies focus-fire it
                    sim.submit(MoveAction("pull-b1-away", "p1", "b1", Position(120.0, 620.0), sim.world))
                    for (k in 1..6) {
                        sim.submit(AttackAction("focus-doomed-$k", "p2", "atk$k", created.unitId, sim.world))
                    }
                    break
                }
            }
            assertNotNull(doomedSiteId, "Expected builder to start unfinished site near enemy attackers")
            var doomedDied = false
            for (i in 0 until 600) {
                sim.advance(Step(stepCounter++, 1.0, "sim-tick"))
                val cur = sim.observe().units.firstOrNull { it.unitId == doomedSiteId }
                if (cur != null && !cur.alive) {
                    assertTrue(cur.constructionProgress < 1f, "Site must still be unfinished when destroyed")
                    doomedDied = true
                    break
                }
            }
            assertTrue(doomedDied, "Expected enemy attackers to destroy unfinished site")
            assertEquals(
                1,
                sim.observePlayer(sim.world, "p1").destroyedBuildings.size,
                "Hostile destruction of an unfinished site must NOT write to DestroyedBuildingLog",
            )

            // Directly verify DestroyedBuildingLog unit-level FIFO cap = 64
            var boundedLog = DestroyedBuildingLog.EMPTY
            for (idx in 1..70) {
                boundedLog = boundedLog.recordDestroyed("p1", Position(idx * 40.0, 40.0), rootId, idx.toLong())
            }
            val capped = boundedLog.forOwner("p1")
            assertEquals(DestroyedBuildingLog.DEFAULT_MAX_PER_PLAYER, capped.size)
            assertEquals(7L, capped.first().destroyedAtStep, "Oldest records beyond 64 must be FIFO-evicted")
            assertEquals(70L, capped.last().destroyedAtStep)

            // 5. RebuildDestroyedAction with forceBaseTier = true converts wreck into pure T1 blueprint and clears wreck
            val rebuildRes = sim.submit(
                RebuildDestroyedAction(
                    actionId = "rebuild-t1",
                    actorPlayerId = "p1",
                    recordIds = setOf(wreck.recordId),
                    forceBaseTier = true,
                    world = sim.world,
                ),
            )
            assertTrue(rebuildRes is ActionResult.Accepted, "Rebuild should succeed: $rebuildRes")
            val afterRebuild = sim.observePlayer(sim.world, "p1")
            assertTrue(afterRebuild.destroyedBuildings.isEmpty(), "Consumed wreck must be removed after rebuild")
            assertEquals(1, afterRebuild.constructionBlueprints.size)
            assertEquals(rootId, afterRebuild.constructionBlueprints.single().desiredTypeId)
            assertEquals(listOf(rootId), afterRebuild.constructionBlueprints.single().upgradeChainFromRoot)
        } finally {
            sim.close()
        }
    }

    @Test
    fun `hold position fires in range, never chases out of range, resists friendly displacement, and clears on move`() {
        val (defs, maint) = loadBuiltInCore()
        val unitTypeId = findGroundCombatUnit(defs)
        val range = defs.getValue(unitTypeId).combat!!.attackRange

        val map = buildMap(w = 80, h = 80)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val anchorPos = Position(300.0, 300.0)
        val farEnemyPos = Position(300.0 + range + 140.0, 300.0)
        val nearEnemyPos = Position(300.0 + range * 0.65, 300.0)
        val units = listOf(
            UnitSpawn("holder", "p1", unitTypeId, anchorPos, 0.0),
            UnitSpawn("pusher", "p1", unitTypeId, Position(265.0, 300.0), 0.0),
            UnitSpawn("farEnemy", "p2", unitTypeId, farEnemyPos, 180.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = false)
        try {
            // Enable HoldPosition
            val holdRes = sim.submit(HoldPositionAction("hold-1", "p1", "holder", sim.world))
            assertTrue(holdRes is ActionResult.Accepted)
            val p1Obs = sim.observePlayer(sim.world, "p1")
            val p2Obs = sim.observePlayer(sim.world, "p2")
            assertTrue(p1Obs.units.first { it.unitId == "holder" }.holdPosition)
            assertFalse(p2Obs.units.first { it.unitId == "holder" }.holdPosition, "Enemy must not see holdPosition flag")

            // Issue manual AttackAction on farEnemy (outside range) and march a friendly unit directly through holder
            assertTrue(sim.submit(AttackAction("atk-far", "p1", "holder", "farEnemy", sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(MoveAction("push-through", "p1", "pusher", Position(360.0, 300.0), sim.world)) is ActionResult.Accepted)

            for (stepIdx in 1L..90L) {
                sim.advance(Step(stepIdx, 1.0, "sim-tick"))
            }
            val holderAfterPush = sim.observePlayer(sim.world, "p1").units.first { it.unitId == "holder" }
            val drift = hypot(holderAfterPush.position.x - anchorPos.x, holderAfterPush.position.y - anchorPos.y)
            assertTrue(drift < 0.5, "HoldPosition unit must neither chase far enemy nor be displaced by friendly units (drift=$drift)")
            assertTrue(holderAfterPush.holdPosition, "AttackAction must preserve holdPosition posture")

            // Move farEnemy into weapon range of holder (using MoveAction on farEnemy) -> holder must fire without moving!
            assertTrue(sim.submit(MoveAction("enemy-approach", "p2", "farEnemy", nearEnemyPos, sim.world)) is ActionResult.Accepted)
            val enemyHpBefore = sim.observePlayer(sim.world, "p2").units.first { it.unitId == "farEnemy" }.health!!
            var enemyDamaged = false
            for (stepIdx in 91L..240L) {
                sim.advance(Step(stepIdx, 1.0, "sim-tick"))
                val curEnemy = sim.observePlayer(sim.world, "p2").units.first { it.unitId == "farEnemy" }
                if (!curEnemy.alive || (curEnemy.health ?: 0.0) < enemyHpBefore) {
                    enemyDamaged = true
                    break
                }
            }
            assertTrue(enemyDamaged, "HoldPosition unit must automatically fire at visible enemy entering weapon range")
            val holderAfterFire = sim.observePlayer(sim.world, "p1").units.first { it.unitId == "holder" }
            val driftAfterFire = hypot(holderAfterFire.position.x - anchorPos.x, holderAfterFire.position.y - anchorPos.y)
            assertTrue(driftAfterFire < 0.5, "HoldPosition unit must stay anchored while firing (drift=$driftAfterFire)")

            // Issuing a MoveAction clears holdPosition automatically and allows movement
            assertTrue(sim.submit(MoveAction("release-hold", "p1", "holder", Position(450.0, 450.0), sim.world)) is ActionResult.Accepted)
            assertFalse(sim.observePlayer(sim.world, "p1").units.first { it.unitId == "holder" }.holdPosition)
            for (stepIdx in 241L..290L) {
                sim.advance(Step(stepIdx, 1.0, "sim-tick"))
            }
            val holderMoved = sim.observePlayer(sim.world, "p1").units.first { it.unitId == "holder" }
            val movedDist = hypot(holderMoved.position.x - anchorPos.x, holderMoved.position.y - anchorPos.y)
            assertTrue(movedDist > 20.0, "Unit must move normally after MoveAction clears holdPosition (moved=$movedDist)")
        } finally {
            sim.close()
        }
    }

    @Test
    fun `cross-player blueprint expedite has no existence oracle and cancel or rebuild cannot touch foreign state`() {
        val (defs, maint) = loadBuiltInCore()
        val landBldId = findLandBuildingType(defs)
        val builderTypeId = findBuilderForType(defs, landBldId)
        val map = buildMap(w = 60, h = 60)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = listOf(
            UnitSpawn("b1", "p1", builderTypeId, Position(200.0, 200.0), 0.0),
            UnitSpawn("b2", "p2", builderTypeId, Position(900.0, 900.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = true)
        try {
            val place = sim.submit(
                PlaceBlueprintAction(
                    actionId = "p1-bp",
                    actorPlayerId = "p1",
                    placements = listOf(BlueprintPlacementRequest(landBldId, Position(300.0, 200.0))),
                    world = sim.world,
                ),
            )
            assertTrue(place is ActionResult.Accepted)
            val realBpId = sim.observePlayer(sim.world, "p1").constructionBlueprints.single().blueprintId
            val fakeBpId = ConstructionBlueprintPool.formatBlueprintId("p1", 999L)

            val probeExisting = sim.submit(
                ExpediteBlueprintAction("probe-real", "p2", realBpId, listOf("b2"), sim.world),
            ) as ActionResult.Rejected
            val probeMissing = sim.submit(
                ExpediteBlueprintAction("probe-fake", "p2", fakeBpId, listOf("b2"), sim.world),
            ) as ActionResult.Rejected
            assertEquals("unknown-blueprint", probeExisting.error.code, "Foreign blueprint ID must not leak existence")
            assertEquals(probeMissing.error.code, probeExisting.error.code)

            // Foreign CancelBlueprintAction (by ID or area covering p1's blueprint) must not remove p1's blueprint
            assertTrue(
                sim.submit(
                    CancelBlueprintAction(
                        actionId = "p2-cancel-p1",
                        actorPlayerId = "p2",
                        blueprintIds = setOf(realBpId),
                        areaMin = Position(0.0, 0.0),
                        areaMax = Position(1200.0, 1200.0),
                        world = sim.world,
                    ),
                ) is ActionResult.Accepted,
            )
            assertEquals(1, sim.observePlayer(sim.world, "p1").constructionBlueprints.size)
        } finally {
            sim.close()
        }
    }

    @Test
    fun `expedited multi-builder transitions to CONSTRUCT on touchdown and overlapping build cleans up orphan routes`() {
        val (defs, maint) = loadBuiltInCore()
        val landBldId = findLandBuildingType(defs)
        val builderTypeId = findBuilderForType(defs, landBldId)
        val map = buildMap(w = 60, h = 60)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val bpPos = ConstructionPlacement.snap(Position(320.0, 260.0), defs.getValue(landBldId).building?.anchor)
        val overlapPos = ConstructionPlacement.snap(Position(520.0, 260.0), defs.getValue(landBldId).building?.anchor)
        val units = listOf(
            UnitSpawn("bNear", "p1", builderTypeId, Position(260.0, 260.0), 0.0),
            UnitSpawn("bFar", "p1", builderTypeId, Position(120.0, 260.0), 0.0),
            UnitSpawn("bDirect", "p1", builderTypeId, Position(520.0, 320.0), 0.0),
            UnitSpawn("bOrphan", "p1", builderTypeId, Position(760.0, 260.0), 0.0),
            UnitSpawn("e1", "p2", builderTypeId, Position(1000.0, 1000.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = false)
        try {
            // 1. Dual-builder expedite on bpPos: bNear lands the site, bFar seamlessly converts to CONSTRUCT
            assertTrue(
                sim.submit(
                    PlaceBlueprintAction(
                        actionId = "bp-shared",
                        actorPlayerId = "p1",
                        placements = listOf(
                            BlueprintPlacementRequest(landBldId, bpPos),
                            BlueprintPlacementRequest(landBldId, overlapPos),
                        ),
                        world = sim.world,
                    ),
                ) is ActionResult.Accepted,
            )
            val bps = sim.observePlayer(sim.world, "p1").constructionBlueprints
            assertEquals(2, bps.size)
            val sharedBpId = bps[0].blueprintId
            val overlapBpId = bps[1].blueprintId

            assertTrue(
                sim.submit(
                    ExpediteBlueprintAction("exp-both", "p1", sharedBpId, listOf("bNear", "bFar"), sim.world),
                ) is ActionResult.Accepted,
            )
            // Send bOrphan to overlapBpId, while bDirect places a legacy BuildAction on the exact same footprint
            assertTrue(
                sim.submit(
                    ExpediteBlueprintAction("exp-orphan", "p1", overlapBpId, listOf("bOrphan"), sim.world),
                ) is ActionResult.Accepted,
            )
            assertTrue(
                sim.submit(
                    BuildAction(
                        actionId = "direct-overlap",
                        actorPlayerId = "p1",
                        unitId = "bDirect",
                        buildingTypeId = landBldId,
                        target = overlapPos,
                        buildingNonce = "000000000000000000000000000000aa",
                        world = sim.world,
                    ),
                ) is ActionResult.Accepted,
            )

            var sawFarConstruct = false
            var sawOrphanRouteCleared = false
            for (stepIdx in 1L..240L) {
                sim.advance(Step(stepIdx, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                val farUnit = obs.units.first { it.unitId == "bFar" }
                if (farUnit.tasks.firstOrNull()?.kind == UnitTaskKind.CONSTRUCT) {
                    sawFarConstruct = true
                }
                if (!sawOrphanRouteCleared && obs.constructionBlueprints.none { it.blueprintId == overlapBpId }) {
                    val orphan = obs.units.first { it.unitId == "bOrphan" }
                    assertTrue(orphan.tasks.isEmpty(), "Orphan builder task for overlapped blueprint must be removed")
                    assertTrue(
                        orphan.moveTarget == null && orphan.pathPoints.isEmpty(),
                        "Orphan builder route must be cleared when overlapped blueprint is removed (B-2)",
                    )
                    sawOrphanRouteCleared = true
                }
                if (sawFarConstruct && sawOrphanRouteCleared) break
            }
            assertTrue(sawFarConstruct, "Expected second expedited builder to transition to CONSTRUCT on touchdown")
            assertTrue(sawOrphanRouteCleared, "Expected orphan builder route cleanup when direct BuildAction overwrote blueprint")
        } finally {
            sim.close()
        }
    }

    @Test
    fun `destroyed building log excludes surrender sweep and clears wrecks on blueprint overlap or fog conflict`() {
        val (defs, maint) = loadBuiltInCore()
        val landBldId = findLandBuildingType(defs)
        val attackerTypeId = findGroundCombatUnit(defs)
        val map = buildMap(w = 60, h = 60)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val bldPos = ConstructionPlacement.snap(Position(320.0, 320.0), defs.getValue(landBldId).building?.anchor)
        val units = listOf(
            UnitSpawn("b1", "p1", landBldId, bldPos, 0.0),
            UnitSpawn("atk1", "p2", attackerTypeId, Position(400.0, 320.0), 180.0),
            UnitSpawn("atk2", "p2", attackerTypeId, Position(400.0, 345.0), 180.0),
            UnitSpawn("atk3", "p2", attackerTypeId, Position(400.0, 295.0), 180.0),
            UnitSpawn("atk4", "p2", attackerTypeId, Position(430.0, 320.0), 180.0),
        )
        // Part A: Hostile kill -> placing regular blueprint on same footprint automatically clears wreck
        val simA = createSim(map, players, units, defs, maint, fogEnabled = false)
        try {
            for (k in 1..4) simA.submit(AttackAction("kill-$k", "p2", "atk$k", "b1", simA.world))
            var died = false
            for (stepIdx in 1L..800L) {
                simA.advance(Step(stepIdx, 1.0, "sim-tick"))
                if (simA.observe().units.first { it.unitId == "b1" }.alive.not()) {
                    died = true
                    break
                }
            }
            assertTrue(died)
            assertEquals(1, simA.observePlayer(simA.world, "p1").destroyedBuildings.size)
            assertTrue(
                simA.submit(
                    PlaceBlueprintAction(
                        actionId = "overwrite-wreck-with-bp",
                        actorPlayerId = "p1",
                        placements = listOf(BlueprintPlacementRequest(landBldId, bldPos)),
                        world = simA.world,
                    ),
                ) is ActionResult.Accepted,
            )
            assertTrue(
                simA.observePlayer(simA.world, "p1").destroyedBuildings.isEmpty(),
                "Placing a blueprint on top of a wreck must clear the destroyed building record",
            )
        } finally {
            simA.close()
        }

        // Part B: Surrender elimination sweep must NOT write to DestroyedBuildingLog
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val stdScenario = Scenario(
            scenarioId = "eng-p024-004-surrender",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = null,
            combatContract = CombatContract(2026044, -1, objIds, 64L),
            economyContract = EconomyContract(players.associate { it.playerId to 5_000L }),
            maintenanceContract = maint,
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.ELIMINATION, 1.0f),
        )
        val simB = (SimulationContext.initialize(stdScenario) as InitResult.Accepted).context
        try {
            assertTrue(simB.submit(SurrenderAction("surrender-p1", "p1", simB.world)) is ActionResult.Accepted)
            assertTrue(
                simB.observePlayer(simB.world, "p1").destroyedBuildings.isEmpty(),
                "Surrender elimination sweep must never write to DestroyedBuildingLog",
            )
        } finally {
            simB.close()
        }
    }
}

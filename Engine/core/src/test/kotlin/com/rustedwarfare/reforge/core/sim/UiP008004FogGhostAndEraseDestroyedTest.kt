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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class UiP008004FogGhostAndEraseDestroyedTest {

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

    private fun buildOpenMap(w: Int = 80, h: Int = 80): MapDefinition {
        val cellCount = w * h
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
            groundGids = IntArray(cellCount) { 1 },
            blocking = BlockingGrid(w, h, BooleanArray(cellCount) { false }),
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { true }),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { false }),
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
        rules: KnowledgeRules?,
        worldSeed: Int = 20260084,
    ): SimulationContext {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "fog-ghost-and-erase-destroyed-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = rules,
            combatContract = CombatContract(worldSeed, -1, objIds, (units.size + 40).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to 10_000L }),
            maintenanceContract = maint,
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
        )
        return when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario init rejected: ${res.error}")
        }
    }

    private fun advanceStep(sim: SimulationContext, stepIndex: Long) {
        sim.advance(Step(stepIndex, 1.0, "sim-tick"))
    }

    private fun advanceSandboxCommands(
        sim: SimulationContext,
        stepIndex: Long,
        commands: List<SandboxCommand>,
    ): List<SandboxCommandReceipt> {
        val pairs = commands.mapIndexed { idx, cmd ->
            SandboxCommandRequest(
                sequence = stepIndex * 100L + idx + 1L,
                world = sim.world,
                generation = 1L,
                text = "",
            ) to cmd
        }
        return sim.advanceSandbox(Step(stepIndex, 1.0, "sim-tick"), pairs).second
    }

    private fun findLandBuildings(defs: Map<String, UnitDefinition>): List<UnitDefinition> =
        defs.values
            .filter { def ->
                def.building != null &&
                    !def.building.requiresResourcePool &&
                    def.foundationMovementType != MovementType.WATER &&
                    (def.maximumHealth ?: 0.0) > 10.0 &&
                    def.nuclearSilo == null
            }
            .sortedBy { it.id }

    private fun findGroundScout(defs: Map<String, UnitDefinition>): UnitDefinition =
        defs.values
            .filter { def ->
                def.building == null &&
                    def.attachmentModule == null &&
                    def.movement.type == MovementType.LAND &&
                    def.movement.moveSpeed > 0.5 &&
                    def.combat != null &&
                    def.combat.attackRange in 80.0..260.0 &&
                    def.fogOfWarSightRange >= 5
            }
            .sortedBy { it.id }
            .first()

    private fun snapBuilding(pos: Position, def: UnitDefinition): Position =
        ConstructionPlacement.snap(pos, def.building?.anchor)

    private fun assertFogGhostLifecycleForMemoryRule(initialTerrainKnown: Boolean) {
        val (defs, maint) = loadBuiltInCore()
        val map = buildOpenMap(80, 80)
        val buildings = findLandBuildings(defs)
        assertTrue(buildings.size >= 2, "Need at least 2 land building types in built-in core pack")
        val bldA = buildings[0]
        val bldB = buildings[1]
        val scoutDef = findGroundScout(defs)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.LOCAL, "t2"),
        )
        val enemyBuildingPos = snapBuilding(Position(1100.0, 1100.0), bldA)
        val farCornerPos = snapBuilding(Position(160.0, 160.0), bldA)
        val enemyHqPos = snapBuilding(Position(1440.0, 1440.0), bldA)
        val scoutNearPos = Position(enemyBuildingPos.x - 60.0, enemyBuildingPos.y)
        val units = listOf(
            UnitSpawn("p1-hq", "p1", bldA.id, farCornerPos, 0.0),
            UnitSpawn("p2-hq", "p2", bldA.id, enemyHqPos, 0.0),
            UnitSpawn("p2-turret", "p2", bldA.id, enemyBuildingPos, 0.0),
        )
        val rules = KnowledgeRules(
            retention = TerrainRetention.MEMORY,
            pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
            shareAlliedVision = false,
            initialTerrainKnown = initialTerrainKnown,
        )
        val sim = createSim(map, players, units, defs, maint, rules)
        try {
            var step = 1L
            // 1. Unseen enemy building must NOT appear in units or fogBuildingGhosts
            val obs0 = sim.observePlayer(sim.world, "p1")
            assertTrue(obs0.units.none { it.unitId == "p2-turret" }, "Unseen enemy building must not be in units")
            assertTrue(obs0.fogBuildingGhosts.isEmpty(), "Unseen enemy building must not produce fog ghost")

            // 2. Spawn scout near enemy building -> witnessed live in units, NOT duplicated in fogBuildingGhosts
            val spawnReceipts = advanceSandboxCommands(
                sim,
                step++,
                listOf(SandboxCommand.Spawn(scoutDef.id, scoutNearPos, "p1")),
            )
            assertEquals(SandboxCommandStatus.APPLIED, spawnReceipts.single().status)
            val scoutId = checkNotNull(spawnReceipts.single().unitId)
            val obsSeen = sim.observePlayer(sim.world, "p1")
            assertTrue(obsSeen.units.any { it.unitId == "p2-turret" && it.alive }, "Enemy building must be live-visible")
            assertTrue(obsSeen.fogBuildingGhosts.none { it.buildingUnitId == "p2-turret" }, "Live-visible building must not duplicate as fog ghost")

            // 3. Remove scout vision (destroy scout) -> building disappears from units and freezes in fogBuildingGhosts
            val killScout = advanceSandboxCommands(sim, step++, listOf(SandboxCommand.Destroy(scoutId)))
            assertEquals(SandboxCommandStatus.APPLIED, killScout.single().status)
            val obsLost = sim.observePlayer(sim.world, "p1")
            assertTrue(obsLost.units.none { it.unitId == "p2-turret" }, "Enemy building must leave live units on vision loss")
            val frozenGhost = obsLost.fogBuildingGhosts.singleOrNull { it.buildingUnitId == "p2-turret" }
            assertNotNull(frozenGhost, "Witnessed enemy building must persist as fog ghost (initialTerrainKnown=$initialTerrainKnown)")
            assertEquals(bldA.id, frozenGhost.typeId)
            assertEquals("p2", frozenGhost.ownerPlayerId)
            assertEquals(enemyBuildingPos, frozenGhost.position)
            assertEquals(0.0, frozenGhost.heading)
            assertTrue(frozenGhost.footprintCells.isNotEmpty())

            // 4. Steady-state step with unchanged vision & buildings must reuse FogBuildingGhostMemory verbatim (zero churn)
            val memBeforeSteady = sim.currentStepState.fogBuildingGhosts
            advanceStep(sim, step++)
            assertTrue(
                sim.currentStepState.fogBuildingGhosts === memBeforeSteady,
                "Steady-state step with unchanged vision and buildings must preserve exact FogBuildingGhostMemory reference",
            )
            assertEquals(listOf(frozenGhost), sim.observePlayer(sim.world, "p1").fogBuildingGhosts)

            // 5. Damage and destroy enemy building outside vision -> ghost must remain 100% frozen (zero info leak)
            val dmgRes = advanceSandboxCommands(sim, step++, listOf(SandboxCommand.Health("p2-turret", -10.0)))
            assertEquals(SandboxCommandStatus.APPLIED, dmgRes.single().status)
            val obsAfterDmg = sim.observePlayer(sim.world, "p1")
            assertEquals(listOf(frozenGhost), obsAfterDmg.fogBuildingGhosts, "Damaging hidden building must not alter fog ghost")

            val destroyRes = advanceSandboxCommands(sim, step++, listOf(SandboxCommand.Destroy("p2-turret")))
            assertEquals(SandboxCommandStatus.APPLIED, destroyRes.single().status)
            val obsAfterDestroy = sim.observePlayer(sim.world, "p1")
            assertEquals(listOf(frozenGhost), obsAfterDestroy.fogBuildingGhosts, "Destroying hidden building must not clear fog ghost before re-scouting")

            // 5. Re-scout the site while cleared/wreck -> ghost clears immediately
            val rescoutReceipts = advanceSandboxCommands(
                sim,
                step++,
                listOf(SandboxCommand.Spawn(scoutDef.id, scoutNearPos, "p1")),
            )
            val rescoutId = checkNotNull(rescoutReceipts.single().unitId)
            val obsRescouted = sim.observePlayer(sim.world, "p1")
            assertTrue(obsRescouted.fogBuildingGhosts.none { it.buildingUnitId == "p2-turret" }, "Re-scouting destroyed site must clear fog ghost")

            // 6. Leave vision again -> cleared ghost stays gone
            advanceSandboxCommands(sim, step++, listOf(SandboxCommand.Destroy(rescoutId)))
            val obsLeftAgain = sim.observePlayer(sim.world, "p1")
            assertTrue(obsLeftAgain.fogBuildingGhosts.none { it.buildingUnitId == "p2-turret" }, "Cleared ghost must not reappear")

            // 7. Rebuild a new building on a clean site, witness it, lose vision, replace in fog, then re-scout -> updates cleanly
            val replacementSiteA = snapBuilding(Position(1180.0, 1100.0), bldA)
            val replacementSiteB = snapBuilding(Position(1180.0, 1100.0), bldB)
            val b1Res = advanceSandboxCommands(
                sim,
                step++,
                listOf(
                    SandboxCommand.Spawn(bldA.id, replacementSiteA, "p2"),
                    SandboxCommand.Spawn(scoutDef.id, Position(replacementSiteA.x - 60.0, replacementSiteA.y), "p1"),
                ),
            )
            assertEquals(SandboxCommandStatus.APPLIED, b1Res[0].status)
            assertEquals(SandboxCommandStatus.APPLIED, b1Res[1].status)
            val b1Id = checkNotNull(b1Res[0].unitId)
            val s2Id = checkNotNull(b1Res[1].unitId)
            assertTrue(sim.observePlayer(sim.world, "p1").units.any { it.unitId == b1Id })

            // Lose vision -> b1 frozen as bldA
            advanceSandboxCommands(sim, step++, listOf(SandboxCommand.Destroy(s2Id)))
            val b1Ghost = sim.observePlayer(sim.world, "p1").fogBuildingGhosts.single { it.buildingUnitId == b1Id }
            assertEquals(bldA.id, b1Ghost.typeId)

            // Destroy b1 and place bldB overlapping in fog -> p1 still only sees frozen b1
            advanceSandboxCommands(sim, step++, listOf(SandboxCommand.Destroy(b1Id)))
            val b2Res = advanceSandboxCommands(sim, step++, listOf(SandboxCommand.Spawn(bldB.id, replacementSiteB, "p2")))
            assertEquals(SandboxCommandStatus.APPLIED, b2Res.single().status)
            val b2Id = checkNotNull(b2Res.single().unitId)
            val stillFrozen = sim.observePlayer(sim.world, "p1").fogBuildingGhosts
            assertEquals(listOf(b1Ghost), stillFrozen, "Replacing building in fog must not leak before re-scouting")

            // Re-scout -> b1 cleared, b2 live visible (plus verify candidate-step rollback on fogBuildingGhosts)
            val rollbackGhostStep = step
            val memBeforeRollback = sim.currentStepState.fogBuildingGhosts
            val pairsRollback = listOf(
                SandboxCommandRequest(rollbackGhostStep * 100L + 1L, sim.world, 1L, "") to
                    SandboxCommand.Spawn(scoutDef.id, Position(replacementSiteB.x - 60.0, replacementSiteB.y), "p1"),
            )
            assertFailsWith<IllegalStateException> {
                // Verify aborted step rolls back FogBuildingGhostMemory atomically
                sim.advanceWithInjectedFailureForTest(Step(rollbackGhostStep, 1.0, "sim-tick"))
            }
            assertTrue(
                sim.currentStepState.fogBuildingGhosts === memBeforeRollback,
                "Aborted candidate step must roll back FogBuildingGhostMemory atomically",
            )
            val s3Res = sim.advanceSandbox(Step(step++, 1.0, "sim-tick"), pairsRollback).second
            val s3Id = checkNotNull(s3Res.single().unitId)
            val obsRescoutNew = sim.observePlayer(sim.world, "p1")
            assertTrue(obsRescoutNew.units.any { it.unitId == b2Id && it.typeId == bldB.id })
            assertTrue(obsRescoutNew.fogBuildingGhosts.isEmpty())

            // Lose vision again -> ghost now reflects b2 (bldB)
            advanceSandboxCommands(sim, step, listOf(SandboxCommand.Destroy(s3Id)))
            val b2Ghost = sim.observePlayer(sim.world, "p1").fogBuildingGhosts.single { it.buildingUnitId == b2Id }
            assertEquals(bldB.id, b2Ghost.typeId)
        } finally {
            sim.close()
        }
    }

    @Test
    fun `basic fog and classic fog maintain frozen fog building ghosts with zero leakage`() {
        assertFogGhostLifecycleForMemoryRule(initialTerrainKnown = true)
        assertFogGhostLifecycleForMemoryRule(initialTerrainKnown = false)
    }

    @Test
    fun `fog building ghost DTO exposes strictly static appearance fields`() {
        val fieldNames = FogBuildingGhost::class.java.declaredFields.map { it.name }.toSet()
        val forbidden = setOf(
            "health", "maxHealth", "shield", "energy", "constructionProgress",
            "upgradeProgress", "alive", "tasks", "attackTargetId", "turretHeading",
        )
        for (name in forbidden) {
            assertFalse(name in fieldNames, "FogBuildingGhost must never carry live field '$name'")
        }
        assertEquals(
            setOf("buildingUnitId", "typeId", "ownerPlayerId", "position", "heading", "footprintCells"),
            fieldNames,
        )
    }

    @Test
    fun `no fog and hardcore forget produce zero fog building ghosts`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildOpenMap(80, 80)
        val bldA = findLandBuildings(defs).first()
        val scoutDef = findGroundScout(defs)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.LOCAL, "t2"),
        )
        val enemyPos = snapBuilding(Position(1100.0, 1100.0), bldA)
        val units = listOf(
            UnitSpawn("p1-hq", "p1", bldA.id, snapBuilding(Position(160.0, 160.0), bldA), 0.0),
            UnitSpawn("p2-hq", "p2", bldA.id, snapBuilding(Position(1440.0, 1440.0), bldA), 0.0),
            UnitSpawn("p2-turret", "p2", bldA.id, enemyPos, 0.0),
        )

        // No-Fog
        val noFogSim = createSim(map, players, units, defs, maint, rules = null)
        try {
            advanceStep(noFogSim, 1L)
            val obs = noFogSim.observePlayer(noFogSim.world, "p1")
            assertTrue(obs.units.any { it.unitId == "p2-turret" })
            assertTrue(obs.fogBuildingGhosts.isEmpty(), "No-fog mode must never emit fog ghosts")
        } finally {
            noFogSim.close()
        }

        // Hardcore Forget
        val hardcoreSim = createSim(
            map,
            players,
            units,
            defs,
            maint,
            rules = KnowledgeRules(TerrainRetention.HARDCORE_FORGET, PathInformationSource.PLAYER_KNOWLEDGE, false),
        )
        try {
            val s1 = advanceSandboxCommands(hardcoreSim, 1L, listOf(SandboxCommand.Spawn(scoutDef.id, Position(enemyPos.x - 60.0, enemyPos.y), "p1")))
            assertTrue(hardcoreSim.observePlayer(hardcoreSim.world, "p1").units.any { it.unitId == "p2-turret" })
            advanceSandboxCommands(hardcoreSim, 2L, listOf(SandboxCommand.Destroy(checkNotNull(s1.single().unitId))))
            val obsLost = hardcoreSim.observePlayer(hardcoreSim.world, "p1")
            assertTrue(obsLost.units.none { it.unitId == "p2-turret" })
            assertTrue(obsLost.fogBuildingGhosts.isEmpty(), "Hardcore-forget fog must not retain fog building ghosts")
        } finally {
            hardcoreSim.close()
        }
    }

    @Test
    fun `all AI spectator full map and per-player perspectives remain strictly isolated`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildOpenMap(80, 80)
        val bldA = findLandBuildings(defs).first()
        val scoutDef = findGroundScout(defs)
        val players = listOf(
            Player("p1", PlayerControl.AI, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val enemyPos = snapBuilding(Position(1100.0, 1100.0), bldA)
        val units = listOf(
            UnitSpawn("p1-hq", "p1", bldA.id, snapBuilding(Position(160.0, 160.0), bldA), 0.0),
            UnitSpawn("p2-hq", "p2", bldA.id, snapBuilding(Position(1440.0, 1440.0), bldA), 0.0),
            UnitSpawn("p2-turret", "p2", bldA.id, enemyPos, 0.0),
        )
        val rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false)
        val sim = createSim(map, players, units, defs, maint, rules)
        try {
            val s1 = advanceSandboxCommands(sim, 1L, listOf(SandboxCommand.Spawn(scoutDef.id, Position(enemyPos.x - 60.0, enemyPos.y), "p1")))
            advanceSandboxCommands(sim, 2L, listOf(SandboxCommand.Destroy(checkNotNull(s1.single().unitId))))

            // Full-map spectator view: live entities directly, zero ghost pollution
            val specFull = sim.observeSpectatorFullMap(sim.world)
            assertTrue(specFull.units.any { it.unitId == "p2-turret" && it.alive })
            assertTrue(specFull.fogBuildingGhosts.isEmpty(), "Full-map spectator view must never emit fog ghosts")

            // Switching to p1 perspective: sees p1's frozen ghost of p2-turret
            val p1Obs = sim.observePlayer(sim.world, "p1")
            assertTrue(p1Obs.units.none { it.unitId == "p2-turret" })
            assertEquals(listOf("p2-turret"), p1Obs.fogBuildingGhosts.map { it.buildingUnitId })

            // Switching to p2 perspective: p2 owns p2-turret and never scouted p1-hq -> zero fog ghosts
            val p2Obs = sim.observePlayer(sim.world, "p2")
            assertTrue(p2Obs.units.any { it.unitId == "p2-turret" })
            assertTrue(p2Obs.fogBuildingGhosts.isEmpty())

            // End match via surrender -> observePostMatchFullMap must also have zero fog ghosts
            val stdScenario = Scenario(
                scenarioId = "post-match-full-map-ghost-check",
                map = map,
                unitDefinitions = defs,
                players = listOf(
                    Player("p1", PlayerControl.LOCAL, "t1"),
                    Player("p2", PlayerControl.LOCAL, "t2"),
                ),
                units = units,
                coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                movementContract = MovementContract(16.0, 4.0),
                automaticVision = rules,
                combatContract = CombatContract(20260085, -1, units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap(), 50L),
                economyContract = EconomyContract(mapOf("p1" to 10_000L, "p2" to 10_000L)),
                maintenanceContract = maint,
                nukesEnabled = true,
                matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
            )
            val postSim = (SimulationContext.initialize(stdScenario) as InitResult.Accepted).context
            try {
                val ps1 = advanceSandboxCommands(postSim, 1L, listOf(SandboxCommand.Spawn(scoutDef.id, Position(enemyPos.x - 60.0, enemyPos.y), "p1")))
                advanceSandboxCommands(postSim, 2L, listOf(SandboxCommand.Destroy(checkNotNull(ps1.single().unitId))))
                assertEquals(listOf("p2-turret"), postSim.observePlayer(postSim.world, "p1").fogBuildingGhosts.map { it.buildingUnitId })
                assertTrue(postSim.submit(SurrenderAction("surrender-p1", "p1", postSim.world)) is ActionResult.Accepted)
                advanceStep(postSim, 3L)
                val postFull = postSim.observePostMatchFullMap(postSim.world, "p1")
                assertTrue(postFull.units.any { it.unitId == "p2-turret" && it.alive })
                assertTrue(postFull.fogBuildingGhosts.isEmpty(), "Post-match full-map observation must never emit fog ghosts")
            } finally {
                postSim.close()
            }
        } finally {
            sim.close()
        }
    }

    @Test
    fun `erase destroyed record supports single and batch removal with owner isolation rollback and wreck decoupling`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildOpenMap(80, 80)
        val bldDef = findLandBuildings(defs).first { it.combat == null }
        val killerDef = defs.values
            .filter { def ->
                def.building == null &&
                    def.builder == null &&
                    def.attachmentModule == null &&
                    def.movement.type == MovementType.LAND &&
                    def.movement.moveSpeed > 0.5 &&
                    def.combat != null &&
                    def.combat.attackRange in 100.0..260.0
            }
            .sortedBy { it.id }
            .first()
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.LOCAL, "t2"),
        )
        val p1TurretA = snapBuilding(Position(420.0, 420.0), bldDef)
        val p1TurretB = snapBuilding(Position(520.0, 420.0), bldDef)
        val p2TurretA = snapBuilding(Position(520.0, 920.0), bldDef)
        val units = listOf(
            UnitSpawn("p1-hq", "p1", bldDef.id, snapBuilding(Position(200.0, 200.0), bldDef), 0.0),
            UnitSpawn("p2-hq", "p2", bldDef.id, snapBuilding(Position(1300.0, 1300.0), bldDef), 0.0),
            UnitSpawn("p1-t1", "p1", bldDef.id, p1TurretA, 0.0),
            UnitSpawn("p1-t2", "p1", bldDef.id, p1TurretB, 0.0),
            UnitSpawn("p2-t1", "p2", bldDef.id, p2TurretA, 0.0),
            // Separate combat units targeting each non-combat building so they don't fight each other
            UnitSpawn("p2-killer-a", "p2", killerDef.id, Position(p1TurretA.x, p1TurretA.y + 80.0), 0.0),
            UnitSpawn("p2-killer-b", "p2", killerDef.id, Position(p1TurretB.x, p1TurretB.y + 80.0), 0.0),
            UnitSpawn("p1-killer-a", "p1", killerDef.id, Position(p2TurretA.x, p2TurretA.y + 80.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint, rules = null)
        try {
            // Weaken buildings to 1 HP via sandbox, then order focused combat destruction
            val dropHp = -(checkNotNull(bldDef.maximumHealth) - 1.0)
            val hpRes = advanceSandboxCommands(
                sim,
                1L,
                listOf(
                    SandboxCommand.Health("p1-t1", dropHp),
                    SandboxCommand.Health("p1-t2", dropHp),
                    SandboxCommand.Health("p2-t1", dropHp),
                ),
            )
            assertTrue(hpRes.all { it.status == SandboxCommandStatus.APPLIED })
            assertTrue(sim.submit(AttackAction("atk-a", "p2", "p2-killer-a", "p1-t1", sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(AttackAction("atk-b", "p2", "p2-killer-b", "p1-t2", sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(AttackAction("atk-c", "p1", "p1-killer-a", "p2-t1", sim.world)) is ActionResult.Accepted)

            var step = 2L
            for (i in 0 until 400) {
                advanceStep(sim, step++)
                val p1Recs = sim.observePlayer(sim.world, "p1").destroyedBuildings
                val p2Recs = sim.observePlayer(sim.world, "p2").destroyedBuildings
                if (p1Recs.size == 2 && p2Recs.size == 1) break
            }

            val p1Before = sim.observePlayer(sim.world, "p1")
            val p2Before = sim.observePlayer(sim.world, "p2")
            assertEquals(2, p1Before.destroyedBuildings.size, "Expected 2 destroyed building records for p1")
            assertEquals(1, p2Before.destroyedBuildings.size, "Expected 1 destroyed building record for p2")
            val recP1A = p1Before.destroyedBuildings.first { it.position == p1TurretA }
            val recP1B = p1Before.destroyedBuildings.first { it.position == p1TurretB }
            val recP2A = p2Before.destroyedBuildings.single()
            // Verify live BattlefieldWreck (dead unit entity) exists for p1-t1
            assertTrue(p1Before.units.any { it.unitId == "p1-t1" && !it.alive }, "Expected decaying BattlefieldWreck for p1-t1")

            // 1. Invalid envelope rejection
            val emptyReq = sim.submit(EraseDestroyedRecordAction("erase-empty", "p1", world = sim.world))
            assertTrue(emptyReq is ActionResult.Rejected && emptyReq.error.code == "invalid-erase-destroyed-request")
            val badArea = sim.submit(
                EraseDestroyedRecordAction("erase-nan", "p1", areaMin = Position(Double.NaN, 0.0), areaMax = Position(10.0, 10.0), world = sim.world),
            )
            assertTrue(badArea is ActionResult.Rejected && badArea.error.code == "invalid-area")
            val halfArea = sim.submit(
                EraseDestroyedRecordAction("erase-half-area", "p1", areaMin = Position(0.0, 0.0), areaMax = null, world = sim.world),
            )
            assertTrue(halfArea is ActionResult.Rejected && halfArea.error.code == "invalid-area")

            // 2. Unauthorized foreign record erase must be uniformly rejected without mutating p2
            val foreignErase = sim.submit(
                EraseDestroyedRecordAction("erase-foreign", "p1", recordIds = setOf(recP2A.recordId), world = sim.world),
            )
            assertTrue(foreignErase is ActionResult.Rejected && foreignErase.error.code == "destroyed-record-not-found")
            assertEquals(1, sim.observePlayer(sim.world, "p2").destroyedBuildings.size)

            // 3. Single-ID erase removes ONLY recP1A, emits owner-isolated event, and leaves BattlefieldWreck intact
            val singleErase = sim.submit(
                EraseDestroyedRecordAction("erase-single", "p1", recordIds = setOf(recP1A.recordId), world = sim.world),
            )
            assertTrue(singleErase is ActionResult.Accepted)
            val p1AfterSingle = sim.observePlayer(sim.world, "p1")
            val p2AfterSingle = sim.observePlayer(sim.world, "p2")
            assertEquals(listOf(recP1B.recordId), p1AfterSingle.destroyedBuildings.map { it.recordId })
            assertEquals(listOf(recP2A.recordId), p2AfterSingle.destroyedBuildings.map { it.recordId })
            assertTrue(
                p1AfterSingle.events.any { it.kind == "destroyed-record-erased" && it.unitId == recP1A.recordId },
                "Owner must receive destroyed-record-erased event",
            )
            assertTrue(
                p2AfterSingle.events.none { it.kind == "destroyed-record-erased" },
                "Other players must never receive foreign destroyed-record-erased events",
            )
            assertTrue(
                p1AfterSingle.units.any { it.unitId == "p1-t1" && !it.alive },
                "Erasing destroyed rebuild record must never remove transient BattlefieldWreck entity",
            )

            // 4. Atomic candidate-step rollback: scheduled erase on fault-injected step must not mutate committed state
            val rollbackStep = step
            val scheduled = sim.submit(
                EraseDestroyedRecordAction(
                    actionId = "erase-rollback",
                    actorPlayerId = "p1",
                    areaMin = Position(minOf(p1TurretB.x, p2TurretA.x) - 40.0, minOf(p1TurretB.y, p2TurretA.y) - 40.0),
                    areaMax = Position(maxOf(p1TurretB.x, p2TurretA.x) + 40.0, maxOf(p1TurretB.y, p2TurretA.y) + 40.0),
                    world = sim.world,
                    atStep = rollbackStep,
                ),
            )
            assertTrue(scheduled is ActionResult.Accepted)
            assertFailsWith<IllegalStateException> {
                sim.advanceWithInjectedFailureForTest(Step(rollbackStep, 1.0, "sim-tick"))
            }
            assertEquals(
                listOf(recP1B.recordId),
                sim.observePlayer(sim.world, "p1").destroyedBuildings.map { it.recordId },
                "Aborted candidate step must roll back destroyedBuildingLog atomically",
            )

            // 5. Succeeding step applies the scheduled area erase (overlapping both p1-t2 and p2-t1) -> removes ONLY p1-t2
            advanceStep(sim, step++)
            assertTrue(sim.observePlayer(sim.world, "p1").destroyedBuildings.isEmpty())
            assertEquals(
                listOf(recP2A.recordId),
                sim.observePlayer(sim.world, "p2").destroyedBuildings.map { it.recordId },
                "Area erase must never touch another player's destroyed records",
            )
        } finally {
            sim.close()
        }
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Core contract tests for `UI-P008-008`:
 * Verifies that under-construction buildings (notably `outpostT1` 34-tile / `outpostT2` 44-tile
 * watchtowers) are capped to [MatchRuleEngine.UNDER_CONSTRUCTION_BUILDING_SIGHT_CAP] (15 tiles)
 * until `constructionProgress >= 1f`, and that completion immediately invalidates the unchanged-vision
 * fast path to reveal full watchtower range.
 */
class UiP008008UnderConstructionSightTest {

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

    private fun buildOpenMap(w: Int = 100, h: Int = 100): MapDefinition {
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
    ): SimulationContext {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "ui-p008-008-under-construction-sight",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = false,
            ),
            combatContract = CombatContract(20260088, -1, objIds, (units.size + 40).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to 20_000L }),
            maintenanceContract = maint,
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
        )
        return when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario init rejected: ${res.error}")
        }
    }

    @Test
    fun `outpostT1 under construction caps sight to 15 tiles and reveals full 34 tiles immediately upon completion`() {
        val (defs, maint) = loadBuiltInCore()
        val outpostDef = defs.getValue("outpostT1")
        assertTrue(outpostDef.building != null, "outpostT1 must be a building")
        assertEquals(34, outpostDef.fogOfWarSightRange, "Expected outpostT1 full sight range 34 tiles")

        val map = buildOpenMap(100, 100)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.LOCAL, "t2"),
        )
        // Outpost at (600, 600); builder next to it at (560, 600); enemy tank 24 tiles east at (1080, 600)
        // Distance = 480px = 24 tiles -> outside 15-tile cap (300px), well inside completed 34-tile sight (680px).
        val outpostPos = ConstructionPlacement.snap(Position(600.0, 600.0), outpostDef.building.anchor)
        val units = listOf(
            UnitSpawn("b1", "p1", "combatEngineer", Position(outpostPos.x - 40.0, outpostPos.y), 0.0),
            UnitSpawn("enemy1", "p2", "heavyTank", Position(outpostPos.x + 480.0, outpostPos.y), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint)
        try {
            var step = 1L
            sim.advance(Step(step++, 1.0, "sim-tick"))

            val nonce = "c".repeat(32)
            assertIs<ActionResult.Accepted>(
                sim.submit(BuildAction("build-outpost", "p1", "b1", "outpostT1", outpostPos, nonce, sim.world)),
            )

            // Advance until outpost foundation exists (still under construction)
            var outpostId: String? = null
            for (i in 0 until 80) {
                sim.advance(Step(step++, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                val found = obs.units.firstOrNull { it.typeId == "outpostT1" && it.ownerPlayerId == "p1" }
                if (found != null) {
                    outpostId = found.unitId
                    assertTrue(found.constructionProgress < 1f, "Expected outpostT1 to start under construction")
                    break
                }
            }
            assertTrue(outpostId != null, "Builder failed to lay outpostT1 foundation")

            // Advance several stationary frames (exercising the unchanged-vision fast path too) while still incomplete
            repeat(15) {
                sim.advance(Step(step++, 1.0, "sim-tick"))
            }
            val obsIncomplete = sim.observePlayer(sim.world, "p1")
            val incompleteOutpost = obsIncomplete.units.first { it.unitId == outpostId }
            assertTrue(incompleteOutpost.constructionProgress < 1f, "Outpost should still be under construction")
            assertFalse(
                obsIncomplete.units.any { it.unitId == "enemy1" },
                "Under-construction outpostT1 must NOT reveal distant enemy at 24 tiles (sight must be capped at 15 tiles)",
            )

            // Advance until outpostT1 finishes construction (buildSpeed=0.0005 -> ~2000 ticks)
            var completed = false
            for (i in 0 until 2600) {
                sim.advance(Step(step++, 1.0, "sim-tick"))
                val cur = sim.observePlayer(sim.world, "p1").units.first { it.unitId == outpostId }
                if (cur.constructionProgress >= 1f) {
                    completed = true
                    break
                }
            }
            assertTrue(completed, "OutpostT1 should finish construction within 2600 ticks")

            // Immediately upon completion, full 34-tile sight must reveal enemy1 at 24 tiles!
            val obsComplete = sim.observePlayer(sim.world, "p1")
            assertTrue(
                obsComplete.units.any { it.unitId == "enemy1" },
                "Completed outpostT1 must reveal enemy at 24 tiles via its full 34-tile fogOfWarSightRange",
            )
        } finally {
            sim.close()
        }
    }

    @Test
    fun `effectiveFogSightRange preserves ordinary building sight and mobile unit sight`() {
        val (defs, _) = loadBuiltInCore()
        val tankDef = defs.getValue("heavyTank")
        val tank = MutableUnit(
            unitId = "t1",
            objectId = 1L,
            ownerPlayerId = "p1",
            typeId = tankDef.id,
            definition = tankDef,
            position = Position(100.0, 100.0),
            heading = 0.0,
        )
        assertEquals(tankDef.fogOfWarSightRange, MatchRuleEngine.effectiveFogSightRange(tank))

        val outpost2Def = defs.getValue("outpostT2")
        val outpost2 = MutableUnit(
            unitId = "o2",
            objectId = 2L,
            ownerPlayerId = "p1",
            typeId = outpost2Def.id,
            definition = outpost2Def,
            position = Position(100.0, 100.0),
            heading = 0.0,
        )
        outpost2.constructionProgress = 0.5f
        assertEquals(MatchRuleEngine.UNDER_CONSTRUCTION_BUILDING_SIGHT_CAP, MatchRuleEngine.effectiveFogSightRange(outpost2))
        outpost2.constructionProgress = 1f
        assertEquals(44, MatchRuleEngine.effectiveFogSightRange(outpost2))
    }
}

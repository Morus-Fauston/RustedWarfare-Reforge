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
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.jupiter.api.Tag

@Tag("heavy-bench")
class EngP024005BlueprintHeavyStressTest {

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

    private fun buildOpenMap(w: Int, h: Int): MapDefinition {
        val cellCount = w * h
        val blocked = BooleanArray(cellCount)
        val gids = IntArray(cellCount) { 1 }
        val dummyTileSet = TileSetDefinition(
            firstGid = 1,
            name = "test",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Paths.get("dummy.png"),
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
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount)),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount)),
            resourcePoolsOverride = BooleanArray(cellCount),
            buildingBlockedOverride = BooleanArray(cellCount),
            waterCellsOverride = BooleanArray(cellCount),
            nativeLiquidCellsOverride = BooleanArray(cellCount),
            cliffCellsOverride = BooleanArray(cellCount),
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    private fun findHeterogeneousT2Tuple(defs: Map<String, UnitDefinition>): List<String> {
        val mobileBuilders = defs.values.filter {
            it.building == null &&
                it.builder != null &&
                it.movement.type != MovementType.NONE &&
                it.movement.type != MovementType.WATER
        }.sortedBy { it.id }

        for (def in defs.values.sortedBy { it.id }) {
            if (def.building == null || def.building.requiresResourcePool || def.foundationMovementType == MovementType.WATER) continue
            val chain = ConstructionBlueprintPool.deriveUpgradeChainFromRoot(def.id, defs)
            if (chain.size != 2) continue
            val rootDef = defs.getValue(chain[0])
            val targetDef = defs.getValue(chain[1])
            val advBuilder = mobileBuilders.firstOrNull { it.canConstruct(targetDef) && it.canConstruct(rootDef) } ?: continue
            val basicBuilder = mobileBuilders.firstOrNull { it.canConstruct(rootDef) && !it.canConstruct(targetDef) } ?: continue
            return listOf(basicBuilder.id, advBuilder.id, rootDef.id, targetDef.id)
        }
        fail("Expected a heterogeneous T1/T2 builder + building pair in built-in core pack")
    }

    @Test
    fun `heterogeneous stress 1 advanced builder + 20 basic builders vs 80 T2 blueprints fans out in parallel, auto-upgrades, and survives engineer death`() {
        val (defs, maint) = loadBuiltInCore()
        val (basicBuilderId, advBuilderId, t1RootId, t2TargetId) = findHeterogeneousT2Tuple(defs)
        val t1Def = defs.getValue(t1RootId)
        val t2Def = defs.getValue(t2TargetId)
        val t1SitePrice = t1Def.siteConstruction!!.price
        val t2SitePrice = t2Def.siteConstruction!!.price
        val upgradeAction = t1Def.upgrades!!.actions.first { it.targetTypeId == t2TargetId && it.completionCredits == 0L }
        val t1PlusUpgradeCost = t1SitePrice + upgradeAction.price

        val fp = t2Def.building!!.placementFootprint
        val stepX = (fp.right - fp.left + 4) * 20.0
        val stepY = (fp.bottom - fp.top + 4) * 20.0
        val map = buildOpenMap(w = 220, h = 220)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val gridOriginX = 600.0
        val gridOriginY = 600.0
        val centerX = gridOriginX + 4.5 * stepX
        val units = mutableListOf<UnitSpawn>()
        units += UnitSpawn("adv0", "p1", advBuilderId, Position(centerX, gridOriginY - 70.0), 0.0)
        for (i in 0 until 20) {
            val col = i % 10
            val side = if (i < 10) -1 else 1
            val bx = gridOriginX + col * stepX
            val by = if (side < 0) gridOriginY - 110.0 else gridOriginY + 7 * stepY + 110.0
            units += UnitSpawn(
                "basic${i.toString().padStart(2, '0')}",
                "p1",
                basicBuilderId,
                Position(bx, by),
                0.0,
            )
        }
        units += UnitSpawn("e1", "p2", basicBuilderId, Position(4200.0, 4200.0), 0.0)

        val initialCredits = 1_000_000L
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p024-005-80-t2-heavy-stress",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = null,
            combatContract = CombatContract(2026005, -1, objIds, (units.size + 40).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to initialCredits }),
            maintenanceContract = maint,
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1.0f),
        )
        val sim = (SimulationContext.initialize(scenario) as InitResult.Accepted).context
        try {
            val placements = mutableListOf<BlueprintPlacementRequest>()
            for (r in 0 until 8) {
                for (c in 0 until 10) {
                    placements += BlueprintPlacementRequest(
                        desiredTypeId = t2TargetId,
                        target = Position(gridOriginX + c * stepX, gridOriginY + r * stepY),
                        recruitmentScope = BlueprintRecruitmentScope.GLOBAL_PLAN,
                    )
                }
            }
            val placeRes = sim.submit(PlaceBlueprintAction("place-80-t2", "p1", placements, sim.world))
            assertTrue(placeRes is ActionResult.Accepted, "Expected 80 T2 blueprints accepted: $placeRes")
            assertEquals(80, sim.observePlayer(sim.world, "p1").constructionBlueprints.size)

            sim.advance(Step(1L, 1.0, "sim-tick"))
            val obsStep1 = sim.observePlayer(sim.world, "p1")
            val advTasks = obsStep1.units.first { it.unitId == "adv0" }.tasks
            assertEquals(1, advTasks.size, "Advanced builder must claim 1 nearest T2 blueprint")

            val claimedTargets = linkedSetOf<String>()
            claimedTargets += advTasks[0].blueprintId ?: advTasks[0].targetUnitId!!
            var basicActive = 0
            for (i in 0 until 20) {
                val u = obsStep1.units.first { it.unitId == "basic${i.toString().padStart(2, '0')}" }
                val head = u.tasks.firstOrNull()
                if (head != null && (head.kind == UnitTaskKind.BUILD || head.kind == UnitTaskKind.CONSTRUCT)) {
                    basicActive++
                    if (head.kind == UnitTaskKind.BUILD) {
                        assertEquals(t1RootId, head.buildingTypeId)
                        claimedTargets += head.blueprintId!!
                    } else {
                        val site = obsStep1.units.first { it.unitId == head.targetUnitId }
                        assertEquals(t1RootId, site.typeId)
                        claimedTargets += head.targetUnitId!!
                    }
                }
            }
            assertEquals(20, basicActive)
            assertEquals(21, claimedTargets.size)

            var killedAdv = false
            var stepIdx = 2L
            while (stepIdx <= 14_000L) {
                sim.advance(Step(stepIdx++, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                val constructed = obs.units.filter { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.alive }
                if (!killedAdv && stepIdx >= 420L) {
                    val advMut = sim.currentStepState.units["adv0"]
                    if (advMut != null && advMut.alive) {
                        advMut.health = 0.0
                        sim.combat.processDeath(advMut, killerPlayerId = "p2")
                    }
                    killedAdv = true
                }
                val completedT2 = constructed.count { it.typeId == t2TargetId && it.constructionProgress >= 1f }
                if (obs.constructionBlueprints.isEmpty() && completedT2 == 80) {
                    break
                }
            }
            val finalObs = sim.observePlayer(sim.world, "p1")
            val finalConstructed = finalObs.units.filter {
                it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.alive
            }
            assertEquals(0, finalObs.constructionBlueprints.size)
            assertEquals(80, finalConstructed.count { it.typeId == t2TargetId && it.constructionProgress >= 1f })
            val passiveIncome = finalObs.matchOutcome?.playerStats
                ?.firstOrNull { it.playerId == "p1" }
                ?.totalIncomeCredits?.toLong() ?: 0L
            val spent = initialCredits + passiveIncome - (finalObs.balance ?: 0L)
            val minPossibleCost = 80L * minOf(t2SitePrice, t1PlusUpgradeCost)
            assertTrue(spent >= minPossibleCost)
        } finally {
            sim.close()
        }
    }
}

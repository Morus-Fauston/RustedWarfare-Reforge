package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiEconomyBudget
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.AiMatchRulesSummary
import com.rustedwarfare.reforge.core.ai.AiRosterIndex
import com.rustedwarfare.reforge.core.ai.AiSeatSummary
import com.rustedwarfare.reforge.core.ai.BasicAiProfile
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
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class EngP024005BlueprintSchedulingAndAutoUpgradeTest {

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

    private fun buildOpenMap(
        w: Int = 160,
        h: Int = 160,
        blockedPredicate: ((col: Int, row: Int) -> Boolean)? = null,
    ): MapDefinition {
        val cellCount = w * h
        val blocked = BooleanArray(cellCount) { idx ->
            blockedPredicate?.invoke(idx % w, idx / w) ?: false
        }
        val gids = IntArray(cellCount) { idx -> if (blocked[idx]) 2 else 1 }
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
        fogEnabled: Boolean = false,
        initialBalance: Long = 500_000L,
        worldSeed: Int = 2026005,
    ): SimulationContext {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p024-005-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = if (fogEnabled) {
                KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false)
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

    /** Dynamically finds (basicBuilderId, advancedBuilderId, t1RootId, t2TargetId) with zero hardcoded IDs. */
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

    private fun findQuickAndHeavyBuildings(
        defs: Map<String, UnitDefinition>,
    ): Triple<String, String, String> {
        val mobileBuilders = defs.values.filter {
            it.building == null &&
                it.builder != null &&
                it.movement.type != MovementType.NONE &&
                it.movement.type != MovementType.WATER
        }.sortedBy { it.id }
        val landBuildings = defs.values.filter {
            it.building != null &&
                !it.building.requiresResourcePool &&
                it.foundationMovementType != MovementType.WATER &&
                it.siteConstruction != null
        }.sortedBy { it.id }
        for (b in mobileBuilders) {
            val quick = landBuildings.firstOrNull {
                b.canConstruct(it) && BlueprintWorkScheduler.computeTargetBuilders(it) == 1 &&
                    ConstructionBlueprintPool.deriveUpgradeChainFromRoot(it.id, defs).size == 1
            }
            val heavy = landBuildings.firstOrNull {
                b.canConstruct(it) && BlueprintWorkScheduler.computeTargetBuilders(it) >= 3 &&
                    ConstructionBlueprintPool.deriveUpgradeChainFromRoot(it.id, defs).size == 1
            }
            if (quick != null && heavy != null) {
                return Triple(b.id, quick.id, heavy.id)
            }
        }
        fail("Expected a builder able to construct both quick (target=1) and heavy (target>=3) land buildings")
    }

    private fun findGroundCombatUnit(defs: Map<String, UnitDefinition>): String =
        defs.values.first { def ->
            def.movement.type == MovementType.LAND &&
                def.movement.moveSpeed > 0.5 &&
                def.combat != null &&
                def.builder == null &&
                def.building == null
        }.id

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
        val centerY = gridOriginY + 3.5 * stepY
        val units = mutableListOf<UnitSpawn>()
        // Place 1 advanced builder and 20 basic builders along the corridor band around the 80-blueprint grid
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
        val sim = createSim(map, players, units, defs, maint, fogEnabled = false, initialBalance = initialCredits)
        try {
            // Place 80 T2 blueprints in an 8x10 grid with guaranteed walkable aisles between every footprint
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

            // Step 1: Immediate heterogeneous fan-out!
            sim.advance(Step(1L, 1.0, "sim-tick"))
            val obsStep1 = sim.observePlayer(sim.world, "p1")
            val advTasks = obsStep1.units.first { it.unitId == "adv0" }.tasks
            assertEquals(1, advTasks.size, "Advanced builder must claim 1 nearest T2 blueprint, never hoarding all 80")
            if (advTasks[0].kind == UnitTaskKind.BUILD) {
                assertEquals(t2TargetId, advTasks[0].buildingTypeId, "Advanced builder must directly construct T2 form")
            } else {
                assertEquals(UnitTaskKind.CONSTRUCT, advTasks[0].kind)
                val site = obsStep1.units.first { it.unitId == advTasks[0].targetUnitId }
                assertEquals(t2TargetId, site.typeId, "Advanced builder touchdown site must be T2 form")
            }

            val claimedTargets = linkedSetOf<String>()
            claimedTargets += advTasks[0].blueprintId ?: advTasks[0].targetUnitId!!
            var basicActive = 0
            for (i in 0 until 20) {
                val u = obsStep1.units.first { it.unitId == "basic${i.toString().padStart(2, '0')}" }
                val head = u.tasks.firstOrNull()
                if (head != null && (head.kind == UnitTaskKind.BUILD || head.kind == UnitTaskKind.CONSTRUCT)) {
                    basicActive++
                    if (head.kind == UnitTaskKind.BUILD) {
                        assertEquals(t1RootId, head.buildingTypeId, "Basic builder must adaptively land T1 root form")
                        claimedTargets += head.blueprintId!!
                    } else {
                        val site = obsStep1.units.first { it.unitId == head.targetUnitId }
                        assertEquals(t1RootId, site.typeId, "Basic builder touchdown site must be T1 root form")
                        claimedTargets += head.targetUnitId!!
                    }
                }
            }
            assertEquals(20, basicActive, "All 20 basic builders must fan out immediately with zero idle workers")
            assertEquals(21, claimedTargets.size, "All 21 builders must spread across 21 distinct blueprints/sites")

            // Advance until the advanced builder has started or built at least 1 T2 directly, then kill adv0 mid-project
            var sawDirectT2 = false
            var killedAdv = false
            var stepIdx = 2L
            while (stepIdx <= 14_000L) {
                sim.advance(Step(stepIdx++, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                val constructed = obs.units.filter { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.alive }
                if (!sawDirectT2 && constructed.any { it.typeId == t2TargetId && it.constructionProgress < 1f }) {
                    sawDirectT2 = true
                }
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
            val diag = if (finalObs.constructionBlueprints.isNotEmpty()) {
                val bpsInfo = finalObs.constructionBlueprints.joinToString { "${it.blueprintId}@(${it.position.x},${it.position.y})" }
                val bldInfo = finalObs.units.filter { it.unitId.startsWith("basic") }.take(6)
                    .joinToString { "${it.unitId}@(${it.position.x.toInt()},${it.position.y.toInt()}) tasks=${it.tasks.map { t -> "${t.kind}:${t.blueprintId ?: t.targetUnitId}" }}" }
                " | remBps=[$bpsInfo] | sampleBuilders=[$bldInfo] | built=${finalConstructed.size}"
            } else ""
            assertEquals(0, finalObs.constructionBlueprints.size, "All 80 blueprints must finish with zero dead blueprints$diag")
            assertEquals(
                80,
                finalConstructed.count { it.typeId == t2TargetId && it.constructionProgress >= 1f },
                "All 80 buildings must finish as completed T2 form (direct T2 + auto-upgraded T1->T2), even after engineer died",
            )
            // Verify credits were legitimately paid (accounting for any builder passive income, never free upgrades)
            val passiveIncome = finalObs.matchOutcome?.playerStats
                ?.firstOrNull { it.playerId == "p1" }
                ?.totalIncomeCredits?.toLong() ?: 0L
            val spent = initialCredits + passiveIncome - (finalObs.balance ?: 0L)
            val minPossibleCost = 80L * minOf(t2SitePrice, t1PlusUpgradeCost)
            assertTrue(
                spent >= minPossibleCost,
                "Auto-upgrades must pay full legitimate credits (spent=$spent, income=$passiveIncome, min=$minPossibleCost)",
            )
        } finally {
            sim.close()
        }
    }

    @Test
    fun `targetBuilders scales from 1 for quick buildings to 3-4 for heavy buildings and manual expedite overrides cap`() {
        val (defs, maint) = loadBuiltInCore()
        val (builderId, quickId, heavyId) = findQuickAndHeavyBuildings(defs)
        assertEquals(1, BlueprintWorkScheduler.computeTargetBuilders(defs.getValue(quickId)))
        assertTrue(BlueprintWorkScheduler.computeTargetBuilders(defs.getValue(heavyId)) in 3..4)

        val map = buildOpenMap(w = 100, h = 100)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = (0 until 6).map { i ->
            UnitSpawn("b$i", "p1", builderId, Position(400.0 + i * 32.0, 400.0), 0.0)
        } + UnitSpawn("e1", "p2", builderId, Position(1800.0, 1800.0), 0.0)

        // Part A: 6 builders vs 3 quick buildings -> spreads 1-1-1 first, then load-balances surplus evenly to 2-2-2 (`ENG-P025-004` / `SPEC §2.4`)
        val simQuick = createSim(map, players, units, defs, maint)
        try {
            val res = simQuick.submit(
                PlaceBlueprintAction(
                    "place-3-quick",
                    "p1",
                    listOf(
                        BlueprintPlacementRequest(quickId, Position(420.0, 520.0)),
                        BlueprintPlacementRequest(quickId, Position(520.0, 520.0)),
                        BlueprintPlacementRequest(quickId, Position(620.0, 520.0)),
                    ),
                    simQuick.world,
                ),
            )
            assertTrue(res is ActionResult.Accepted)
            simQuick.advance(Step(1L, 1.0, "sim-tick"))
            val obs = simQuick.observePlayer(simQuick.world, "p1")
            val byBp = obs.units.filter { it.ownerPlayerId == "p1" }
                .mapNotNull { it.tasks.firstOrNull()?.blueprintId }
                .groupingBy { it }
                .eachCount()
            assertEquals(3, byBp.size, "Each quick building must receive dedicated builders")
            assertTrue(byBp.values.all { it == 2 }, "6 idle builders over 3 quick buildings must load-balance evenly to 2-2-2 (no 3-2-1 dogpiling): $byBp")

            // Manual ExpediteBlueprintAction overrides even the surplus cap (3) and assigns all 4 selected builders onto one quick blueprint
            val targetBpId = obs.constructionBlueprints.first().blueprintId
            val expRes = simQuick.submit(
                ExpediteBlueprintAction("exp-override", "p1", targetBpId, listOf("b0", "b1", "b2", "b3"), simQuick.world),
            )
            assertTrue(expRes is ActionResult.Accepted)
            val obsAfterExp = simQuick.observePlayer(simQuick.world, "p1")
            val expeditedCount = obsAfterExp.units.count { it.tasks.firstOrNull()?.blueprintId == targetBpId }
            assertEquals(4, expeditedCount, "Manual expedite must bypass both targetBuilders and surplus cap")
        } finally {
            simQuick.close()
        }

        // Part B: 6 builders vs 1 heavy building -> automatically assigns at least targetBuilders (3-4)
        val simHeavy = createSim(map, players, units, defs, maint)
        try {
            val expectedTarget = BlueprintWorkScheduler.computeTargetBuilders(defs.getValue(heavyId))
            val res = simHeavy.submit(
                PlaceBlueprintAction(
                    "place-1-heavy",
                    "p1",
                    listOf(BlueprintPlacementRequest(heavyId, Position(500.0, 560.0))),
                    simHeavy.world,
                ),
            )
            assertTrue(res is ActionResult.Accepted)
            simHeavy.advance(Step(1L, 1.0, "sim-tick"))
            val assignedHeavy = simHeavy.observePlayer(simHeavy.world, "p1").units
                .count { it.ownerPlayerId == "p1" && it.tasks.firstOrNull()?.kind == UnitTaskKind.BUILD }
            assertTrue(
                assignedHeavy >= expectedTarget,
                "Heavy building must receive at least targetBuilders=$expectedTarget builders (got $assignedHeavy)",
            )
        } finally {
            simHeavy.close()
        }
    }

    @Test
    fun `guard, patrol, and cooldown builders are never recruited, radii are respected, and Shift mixed queues chain cleanly`() {
        val (defs, maint) = loadBuiltInCore()
        val (builderId, quickId, _) = findQuickAndHeavyBuildings(defs)
        val map = buildOpenMap(w = 180, h = 100)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = listOf(
            UnitSpawn("bGuard", "p1", builderId, Position(260.0, 260.0), 0.0),
            UnitSpawn("bPatrol", "p1", builderId, Position(300.0, 260.0), 0.0),
            UnitSpawn("bWithdrawn", "p1", builderId, Position(340.0, 260.0), 0.0),
            UnitSpawn("bMidRange", "p1", builderId, Position(1600.0, 260.0), 0.0), // 1300px from bpPos(300,320): outside DIRECT(1000), inside GLOBAL(2600)
            UnitSpawn("bShift", "p1", builderId, Position(300.0, 700.0), 0.0),
            UnitSpawn("bHelper", "p1", builderId, Position(300.0, 920.0), 0.0),
            UnitSpawn("e1", "p2", builderId, Position(3400.0, 1800.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint)
        try {
            // Put bGuard on Guard, bPatrol on Patrol, and bWithdrawn on manual Stop (withdrawal cooldown)
            assertTrue(sim.submit(GuardAction("guard-1", "p1", "bGuard", target = Position(260.0, 260.0), world = sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(PatrolAction("patrol-1", "p1", "bPatrol", Position(300.0, 180.0), append = false, world = sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(StopAction("stop-1", "p1", "bWithdrawn", sim.world)) is ActionResult.Accepted)

            // 1. DIRECT_BUILDER blueprint at (300, 320): bGuard/bPatrol/bWithdrawn are ineligible; bMidRange (1300px) is outside DIRECT_BUILDER (1000px)!
            // Also occupy bShift & bHelper so they don't touch it during this check.
            val shiftBpPos = Position(300.0, 960.0)
            val retreatPos = Position(160.0, 700.0)
            assertTrue(
                sim.submit(
                    PlaceBlueprintAction(
                        "bp-direct",
                        "p1",
                        listOf(
                            BlueprintPlacementRequest(quickId, Position(300.0, 320.0), BlueprintRecruitmentScope.DIRECT_BUILDER),
                            BlueprintPlacementRequest(quickId, shiftBpPos, BlueprintRecruitmentScope.DIRECT_BUILDER),
                        ),
                        sim.world,
                    ),
                ) is ActionResult.Accepted,
            )
            val bps = sim.observePlayer(sim.world, "p1").constructionBlueprints
            val directBpId = bps[0].blueprintId
            val shiftBpId = bps[1].blueprintId

            // Build Shift mixed queue on bShift: Move(440, 700) -> Expedite(shiftBpId, append=true) -> Move(retreatPos, append=true)
            // Meanwhile bHelper immediately expedites shiftBpId so shiftBpId finishes BEFORE bShift arrives!
            assertTrue(sim.submit(MoveAction("shift-m1", "p1", "bShift", Position(440.0, 700.0), sim.world)) is ActionResult.Accepted)
            assertTrue(sim.submit(ExpediteBlueprintAction("shift-bp", "p1", shiftBpId, listOf("bShift"), sim.world, append = true)) is ActionResult.Accepted)
            assertTrue(sim.submit(MoveAction("shift-retreat", "p1", "bShift", retreatPos, sim.world, append = true)) is ActionResult.Accepted)
            assertTrue(sim.submit(ExpediteBlueprintAction("helper-fast", "p1", shiftBpId, listOf("bHelper"), sim.world)) is ActionResult.Accepted)

            sim.advance(Step(1L, 1.0, "sim-tick"))
            val obs1 = sim.observePlayer(sim.world, "p1")
            assertEquals(UnitTaskKind.GUARD, obs1.units.first { it.unitId == "bGuard" }.tasks.firstOrNull()?.kind)
            assertEquals(UnitTaskKind.PATROL, obs1.units.first { it.unitId == "bPatrol" }.tasks.firstOrNull()?.kind)
            assertTrue(obs1.units.first { it.unitId == "bWithdrawn" }.tasks.isEmpty(), "Builder in manual withdrawal cooldown must not be recruited")
            assertTrue(obs1.units.first { it.unitId == "bMidRange" }.tasks.isEmpty(), "Builder at 1300px must not be recruited by DIRECT_BUILDER (1000px)")

            // Now place a GLOBAL_PLAN blueprint at (360, 320): bMidRange (1240px <= 2600px) MUST recruit it while bGuard/bPatrol/bWithdrawn stay untouched!
            assertTrue(
                sim.submit(
                    PlaceBlueprintAction(
                        "bp-global",
                        "p1",
                        listOf(BlueprintPlacementRequest(quickId, Position(380.0, 320.0), BlueprintRecruitmentScope.GLOBAL_PLAN)),
                        sim.world,
                    ),
                ) is ActionResult.Accepted,
            )
            sim.advance(Step(2L, 1.0, "sim-tick"))
            val obs2 = sim.observePlayer(sim.world, "p1")
            assertEquals(UnitTaskKind.BUILD, obs2.units.first { it.unitId == "bMidRange" }.tasks.firstOrNull()?.kind, "GLOBAL_PLAN (2600px) must recruit bMidRange")
            assertEquals(UnitTaskKind.GUARD, obs2.units.first { it.unitId == "bGuard" }.tasks.firstOrNull()?.kind)
            assertEquals(UnitTaskKind.PATROL, obs2.units.first { it.unitId == "bPatrol" }.tasks.firstOrNull()?.kind)
            assertTrue(obs2.units.first { it.unitId == "bWithdrawn" }.tasks.isEmpty())

            // Cancel directBpId so it doesn't interfere, and advance until bHelper completes shiftBp and bShift finishes its retreat Move!
            assertTrue(sim.submit(CancelBlueprintAction("cancel-direct", "p1", blueprintIds = setOf(directBpId), world = sim.world)) is ActionResult.Accepted)
            var shiftReachedRetreat = false
            for (stepIdx in 3L..2800L) {
                sim.advance(Step(stepIdx, 1.0, "sim-tick"))
                val sUnit = sim.observePlayer(sim.world, "p1").units.first { it.unitId == "bShift" }
                if (hypot(sUnit.position.x - retreatPos.x, sUnit.position.y - retreatPos.y) < 30.0) {
                    shiftReachedRetreat = true
                    break
                }
            }
            assertTrue(shiftReachedRetreat, "Shift mixed queue (Move -> Blueprint -> Retreat) must seamlessly skip finished blueprint and execute Retreat")
        } finally {
            sim.close()
        }
    }

    @Test
    fun `idle friendly unit yields on blueprint touchdown while hostile blocker cancels blueprint after 5s timeout`() {
        val (defs, maint) = loadBuiltInCore()
        val (builderId, quickId, _) = findQuickAndHeavyBuildings(defs)
        val tankId = findGroundCombatUnit(defs)
        val anchor = defs.getValue(quickId).building?.anchor

        val map = buildOpenMap(w = 80, h = 80)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val friendlySite = ConstructionPlacement.snap(Position(360.0, 360.0), anchor)
        val hostileSite = ConstructionPlacement.snap(Position(960.0, 360.0), anchor)

        // Part A: Idle friendly tank sitting right on blueprint center automatically yields and building completes
        val simFriendly = createSim(
            map,
            players,
            listOf(
                UnitSpawn("b1", "p1", builderId, Position(300.0, 360.0), 0.0),
                UnitSpawn("idleTank", "p1", tankId, friendlySite, 0.0),
                UnitSpawn("e1", "p2", builderId, Position(1400.0, 1400.0), 0.0),
            ),
            defs,
            maint,
        )
        try {
            assertTrue(
                simFriendly.submit(
                    PlaceBlueprintAction("bp-yield", "p1", listOf(BlueprintPlacementRequest(quickId, friendlySite)), simFriendly.world),
                ) is ActionResult.Accepted,
            )
            var builtCompleted = false
            for (stepIdx in 1L..2400L) {
                simFriendly.advance(Step(stepIdx, 1.0, "sim-tick"))
                val obs = simFriendly.observePlayer(simFriendly.world, "p1")
                if (obs.units.any { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.constructionProgress >= 1f }) {
                    builtCompleted = true
                    break
                }
            }
            assertTrue(builtCompleted, "Idle friendly tank must yield out of footprint so blueprint builds to completion")
            val tankAfter = simFriendly.observePlayer(simFriendly.world, "p1").units.first { it.unitId == "idleTank" }
            assertTrue(
                hypot(tankAfter.position.x - friendlySite.x, tankAfter.position.y - friendlySite.y) > 20.0,
                "Idle friendly tank must have moved outside the building footprint",
            )
        } finally {
            simFriendly.close()
        }

        // Part B: Hostile unit blocking blueprint center does NOT yield; blueprint cancels cleanly after 5s (300 ticks)
        val simHostile = createSim(
            map,
            players,
            listOf(
                UnitSpawn("b1", "p1", builderId, Position(900.0, 360.0), 0.0),
                UnitSpawn("enemyBlocker", "p2", builderId, hostileSite, 0.0),
            ),
            defs,
            maint,
        )
        try {
            assertTrue(
                simHostile.submit(
                    PlaceBlueprintAction("bp-blocked", "p1", listOf(BlueprintPlacementRequest(quickId, hostileSite)), simHostile.world),
                ) is ActionResult.Accepted,
            )
            val bpId = simHostile.observePlayer(simHostile.world, "p1").constructionBlueprints.single().blueprintId
            var cancelled = false
            for (stepIdx in 1L..600L) {
                simHostile.advance(Step(stepIdx, 1.0, "sim-tick"))
                val obs = simHostile.observePlayer(simHostile.world, "p1")
                if (obs.constructionBlueprints.isEmpty() && obs.events.any { it.kind == "blueprint-cancelled" && it.unitId == bpId }) {
                    cancelled = true
                    break
                }
            }
            assertTrue(cancelled, "Blueprint blocked by hostile unit must cancel cleanly after the 5s retry timeout")
            assertTrue(
                simHostile.observePlayer(simHostile.world, "p1").units.none { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) },
                "No building may be created on top of a hostile unit",
            )
        } finally {
            simHostile.close()
        }
    }

    @Test
    fun `blueprint scheduling is deterministic across same-seed replays and AiEconomyBudget deduplicates blueprint reservations`() {
        val (defs, maint) = loadBuiltInCore()
        val (basicBuilderId, advBuilderId, t1RootId, t2TargetId) = findHeterogeneousT2Tuple(defs)
        val map = buildOpenMap(w = 100, h = 100)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val units = listOf(
            UnitSpawn("adv0", "p1", advBuilderId, Position(300.0, 300.0), 0.0),
            UnitSpawn("b0", "p1", basicBuilderId, Position(340.0, 300.0), 0.0),
            UnitSpawn("b1", "p1", basicBuilderId, Position(380.0, 300.0), 0.0),
            UnitSpawn("e1", "p2", basicBuilderId, Position(1600.0, 1600.0), 0.0),
        )
        val placements = listOf(
            BlueprintPlacementRequest(t2TargetId, Position(320.0, 440.0)),
            BlueprintPlacementRequest(t2TargetId, Position(440.0, 440.0)),
            BlueprintPlacementRequest(t2TargetId, Position(560.0, 440.0)),
            BlueprintPlacementRequest(t2TargetId, Position(680.0, 440.0)),
        )

        fun runTrace(): String {
            val sim = createSim(map, players, units, defs, maint, worldSeed = 777005, initialBalance = 50_000L)
            try {
                assertTrue(sim.submit(PlaceBlueprintAction("det-bp", "p1", placements, sim.world)) is ActionResult.Accepted)
                for (s in 1L..240L) sim.advance(Step(s, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                return buildString {
                    append("bal=").append(obs.balance).append("|bps=").append(obs.constructionBlueprints.map { it.blueprintId })
                    for (u in obs.units.sortedBy { it.unitId }) {
                        append("|").append(u.unitId).append(':').append(u.typeId)
                            .append('@').append(u.position.x.toRawBits()).append(',').append(u.position.y.toRawBits())
                            .append('#').append(u.constructionProgress.toRawBits())
                    }
                }
            } finally {
                sim.close()
            }
        }
        assertEquals(runTrace(), runTrace(), "Same-seed blueprint scheduling replay must be bit-identical")

        // Verify AiEconomyBudget counts multi-builder shared blueprint exactly once and counts unclaimed blueprints
        val simBudget = createSim(map, players, units, defs, maint, initialBalance = 10_000L)
        try {
            val bpReq = listOf(
                BlueprintPlacementRequest(t1RootId, Position(320.0, 440.0)),
                BlueprintPlacementRequest(t1RootId, Position(440.0, 440.0)),
            )
            assertTrue(simBudget.submit(PlaceBlueprintAction("budget-bps", "p1", bpReq, simBudget.world)) is ActionResult.Accepted)
            val bp0Id = simBudget.observePlayer(simBudget.world, "p1").constructionBlueprints[0].blueprintId
            // Expedite 2 builders onto bp0, leaving bp1 unclaimed
            assertTrue(simBudget.submit(ExpediteBlueprintAction("exp-2-on-1", "p1", bp0Id, listOf("b0", "b1"), simBudget.world)) is ActionResult.Accepted)
            val obs = simBudget.observePlayer(simBudget.world, "p1")
            val ctx = AiMatchContext(
                playerId = "p1",
                teamId = "teamA",
                seats = listOf(
                    AiSeatSummary("p1", "teamA", PlayerControl.AI),
                    AiSeatSummary("p2", "teamB", PlayerControl.AI),
                ),
                initialSpawnPointsByPlayer = mapOf("p1" to listOf(Position(300.0, 300.0)), "p2" to listOf(Position(1600.0, 1600.0))),
                unitDefinitions = defs,
                unitIntrospections = defs.mapValues { it.value.aiIntrospection() },
                random = kotlin.random.Random(1),
                rules = AiMatchRulesSummary(
                    winMode = MatchWinMode.SANDBOX,
                    noNukes = false,
                    incomeMultiplier = 1.0f,
                    startingCredits = 10_000L,
                    mapWidthTiles = map.widthTiles,
                    mapHeightTiles = map.heightTiles,
                    tileWidth = map.tileWidth,
                    tileHeight = map.tileHeight,
                ),
                navigationTerrainLookup = { mt -> simBudget.authorizedNavigationTerrain(simBudget.world, "p1", mt) },
            )
            val roster = AiRosterIndex.build(ctx)
            val budget = AiEconomyBudget.evaluate(ctx, roster, BasicAiProfile.NORMAL, obs)
            val expectedPrice = AiEconomyBudget.sitePriceOf(defs.getValue(t1RootId)).toDouble() * 2.0
            assertEquals(
                expectedPrice,
                budget.reservedInTransitCredits,
                1e-6,
                "AiEconomyBudget must reserve 2 blueprints exactly once each (deduplicating dual-assigned bp0 and including unclaimed bp1)",
            )
        } finally {
            simBudget.close()
        }
    }

    @Test
    fun `touchdown yield resets timer across blueprints, respects terrain walls, and exempts co-builders on heavy footprints`() {
        val (defs, maint) = loadBuiltInCore()
        val (builderId, quickId, heavyId) = findQuickAndHeavyBuildings(defs)
        val tankId = findGroundCombatUnit(defs)
        val quickAnchor = defs.getValue(quickId).building?.anchor
        val heavyAnchor = defs.getValue(heavyId).building?.anchor
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )

        // Part A (B-1): Stale touchdown wait timer from cancelled blueprint A must NOT immediately time out blueprint B
        val openMap = buildOpenMap(w = 80, h = 80)
        val siteA = ConstructionPlacement.snap(Position(360.0, 360.0), quickAnchor)
        val siteB = ConstructionPlacement.snap(Position(520.0, 360.0), quickAnchor)
        val simReset = createSim(
            openMap,
            players,
            listOf(
                UnitSpawn("b1", "p1", builderId, Position(300.0, 360.0), 0.0),
                UnitSpawn("enemyA", "p2", builderId, siteA, 0.0),
                UnitSpawn("idleTankB", "p1", tankId, siteB, 0.0),
            ),
            defs,
            maint,
        )
        try {
            assertTrue(
                simReset.submit(
                    PlaceBlueprintAction("bp-a", "p1", listOf(BlueprintPlacementRequest(quickId, siteA)), simReset.world),
                ) is ActionResult.Accepted,
            )
            val bpAId = simReset.observePlayer(simReset.world, "p1").constructionBlueprints.single().blueprintId
            // Advance 60 steps so b1 reaches siteA and starts touchdownYieldWaitStartStep on bpA
            for (s in 1L..60L) simReset.advance(Step(s, 1.0, "sim-tick"))
            assertTrue(simReset.submit(CancelBlueprintAction("cancel-a", "p1", blueprintIds = setOf(bpAId), world = simReset.world)) is ActionResult.Accepted)
            // Advance > 300 ticks so a stale unreset timer would immediately expire on the next blueprint
            for (s in 61L..420L) simReset.advance(Step(s, 1.0, "sim-tick"))

            assertTrue(
                simReset.submit(
                    PlaceBlueprintAction("bp-b", "p1", listOf(BlueprintPlacementRequest(quickId, siteB)), simReset.world),
                ) is ActionResult.Accepted,
            )
            var bpBBuilt = false
            for (s in 421L..2800L) {
                simReset.advance(Step(s, 1.0, "sim-tick"))
                val obs = simReset.observePlayer(simReset.world, "p1")
                if (obs.units.any { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.constructionProgress >= 1f }) {
                    bpBBuilt = true
                    break
                }
            }
            assertTrue(bpBBuilt, "Blueprint B must start a fresh touchdown yield timer and build cleanly instead of instantly timing out")
        } finally {
            simReset.close()
        }

        // Part B (B-2): Friendly unit adjacent to a solid wall must pick a connected wall-free escape point
        val wallMap = buildOpenMap(w = 80, h = 80) { col, _ -> col == 18 || col == 19 }
        val wallSite = ConstructionPlacement.snap(Position(16 * 20.0 + 10.0, 30 * 20.0 + 10.0), quickAnchor)
        val simWall = createSim(
            wallMap,
            players,
            listOf(
                UnitSpawn("b1", "p1", builderId, Position(13 * 20.0, 30 * 20.0 + 10.0), 0.0),
                UnitSpawn("idleTank", "p1", tankId, wallSite, 0.0),
                UnitSpawn("e1", "p2", builderId, Position(60 * 20.0, 60 * 20.0), 0.0),
            ),
            defs,
            maint,
        )
        try {
            assertTrue(
                simWall.submit(
                    PlaceBlueprintAction("bp-wall", "p1", listOf(BlueprintPlacementRequest(quickId, wallSite)), simWall.world),
                ) is ActionResult.Accepted,
            )
            var wallSiteBuilt = false
            for (s in 1L..2400L) {
                simWall.advance(Step(s, 1.0, "sim-tick"))
                val obs = simWall.observePlayer(simWall.world, "p1")
                if (obs.units.any { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.constructionProgress >= 1f }) {
                    wallSiteBuilt = true
                    break
                }
            }
            assertTrue(wallSiteBuilt, "Idle friendly unit next to solid wall must pick a valid connected escape point and let building finish")
            val tankAfter = simWall.observePlayer(simWall.world, "p1").units.first { it.unitId == "idleTank" }
            assertTrue(tankAfter.position.x < 18 * 20.0, "Yielding tank must stay on the connected left side of the wall")
        } finally {
            simWall.close()
        }

        // Part C (B-3): Co-builders assigned to the SAME heavy blueprint standing inside its footprint must NOT block each other
        val heavySite = ConstructionPlacement.snap(Position(600.0, 600.0), heavyAnchor)
        val simCoBuilders = createSim(
            openMap,
            players,
            listOf(
                UnitSpawn("b1", "p1", builderId, Position(heavySite.x - 10.0, heavySite.y), 0.0),
                UnitSpawn("b2", "p1", builderId, Position(heavySite.x + 10.0, heavySite.y), 0.0),
                UnitSpawn("e1", "p2", builderId, Position(1400.0, 1400.0), 0.0),
            ),
            defs,
            maint,
        )
        try {
            assertTrue(
                simCoBuilders.submit(
                    PlaceBlueprintAction("bp-heavy-cobuild", "p1", listOf(BlueprintPlacementRequest(heavyId, heavySite)), simCoBuilders.world),
                ) is ActionResult.Accepted,
            )
            val heavyBpId = simCoBuilders.observePlayer(simCoBuilders.world, "p1").constructionBlueprints.single().blueprintId
            var heavyLanded = false
            var heavyCancelled = false
            for (s in 1L..400L) {
                simCoBuilders.advance(Step(s, 1.0, "sim-tick"))
                val obs = simCoBuilders.observePlayer(simCoBuilders.world, "p1")
                if (obs.events.any { it.kind == "blueprint-cancelled" && it.unitId == heavyBpId }) {
                    heavyCancelled = true
                    break
                }
                if (obs.units.any { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.typeId == heavyId }) {
                    heavyLanded = true
                    break
                }
            }
            assertFalse(heavyCancelled, "Co-builders assigned to the same heavy blueprint must never self-deadlock and cancel it")
            assertTrue(heavyLanded, "Heavy blueprint with two co-builders inside its footprint must touch down smoothly")
        } finally {
            simCoBuilders.close()
        }
    }

    @Test
    fun `auto-upgrade chain retains pending upgrade when credits are insufficient and clears on manual cancel`() {
        val (defs, maint) = loadBuiltInCore()
        val (basicBuilderId, _, t1RootId, t2TargetId) = findHeterogeneousT2Tuple(defs)
        val t1Def = defs.getValue(t1RootId)
        val t1SitePrice = t1Def.siteConstruction!!.price
        val upgradeAction = t1Def.upgrades!!.actions.first { it.targetTypeId == t2TargetId && it.completionCredits == 0L }
        assertTrue(upgradeAction.price > 0L, "Upgrade action must have a positive price")

        val map = buildOpenMap(w = 80, h = 80)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val sitePos = Position(400.0, 400.0)

        // Part A: Insufficient funds at T1 completion retains autoUpgradeChain; crediting funds later resumes upgrade automatically
        val simFunds = createSim(
            map,
            players,
            listOf(
                UnitSpawn("b1", "p1", basicBuilderId, Position(340.0, 400.0), 0.0),
                UnitSpawn("e1", "p2", basicBuilderId, Position(1400.0, 1400.0), 0.0),
            ),
            defs,
            maint,
            initialBalance = t1SitePrice + 10L,
        )
        try {
            assertTrue(
                simFunds.submit(
                    PlaceBlueprintAction("bp-low-funds", "p1", listOf(BlueprintPlacementRequest(t2TargetId, sitePos)), simFunds.world),
                ) is ActionResult.Accepted,
            )
            var t1UnitId: String? = null
            var step = 1L
            while (step <= 3000L) {
                simFunds.advance(Step(step++, 1.0, "sim-tick"))
                val obs = simFunds.observePlayer(simFunds.world, "p1")
                val doneT1 = obs.units.firstOrNull {
                    it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.typeId == t1RootId && it.constructionProgress >= 1f
                }
                if (doneT1 != null) {
                    t1UnitId = doneT1.unitId
                    break
                }
            }
            assertNotNull(t1UnitId, "Basic builder must finish T1 root building")
            // Confirm balance is below upgrade price, wait 60 steps while starved, and verify chain is still retained
            val balAtDone = simFunds.observePlayer(simFunds.world, "p1").balance ?: 0L
            assertTrue(balAtDone < upgradeAction.price, "Expected balance ($balAtDone) < upgradePrice (${upgradeAction.price})")
            for (k in 0 until 60) {
                simFunds.advance(Step(step++, 1.0, "sim-tick"))
            }
            val mutBuilding = simFunds.currentStepState.units.getValue(t1UnitId)
            assertEquals(t1RootId, mutBuilding.typeId, "Building must stay T1 while credits are insufficient")
            assertEquals(listOf(t2TargetId), mutBuilding.autoUpgradeChain, "Pending autoUpgradeChain must be retained while waiting for funds")

            // Inject sufficient credits via productionLedger and confirm automatic upgrade triggers & completes to T2
            simFunds.currentStepState.productionLedger =
                checkNotNull(simFunds.currentStepState.productionLedger).creditIncome("p1", (upgradeAction.price + 5000L).toFloat())
            var upgradedToT2 = false
            while (step <= 8000L) {
                simFunds.advance(Step(step++, 1.0, "sim-tick"))
                val u = simFunds.observePlayer(simFunds.world, "p1").units.firstOrNull { it.unitId == t1UnitId }
                if (u != null && u.typeId == t2TargetId) {
                    upgradedToT2 = true
                    break
                }
            }
            assertTrue(upgradedToT2, "Once credits become sufficient, retained autoUpgradeChain must automatically upgrade T1 -> T2")
        } finally {
            simFunds.close()
        }

        // Part B: Manual CancelUpgradeAction supersedes and clears autoUpgradeChain so it does not re-queue
        val simCancel = createSim(
            map,
            players,
            listOf(
                UnitSpawn("b1", "p1", basicBuilderId, Position(340.0, 400.0), 0.0),
                UnitSpawn("e1", "p2", basicBuilderId, Position(1400.0, 1400.0), 0.0),
            ),
            defs,
            maint,
            initialBalance = 200_000L,
        )
        try {
            assertTrue(
                simCancel.submit(
                    PlaceBlueprintAction("bp-cancel-chain", "p1", listOf(BlueprintPlacementRequest(t2TargetId, sitePos)), simCancel.world),
                ) is ActionResult.Accepted,
            )
            var t1UpgradingId: String? = null
            var step = 1L
            while (step <= 3000L) {
                simCancel.advance(Step(step++, 1.0, "sim-tick"))
                val obs = simCancel.observePlayer(simCancel.world, "p1")
                val ledger = checkNotNull(simCancel.currentStepState.productionLedger)
                val u = obs.units.firstOrNull {
                    it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.typeId == t1RootId && ledger.upgradeQueue(it.unitId).isNotEmpty()
                }
                if (u != null) {
                    t1UpgradingId = u.unitId
                    break
                }
            }
            assertNotNull(t1UpgradingId, "Expected T1 building to enter automatic T2 upgrade queue")
            val cancelRes = simCancel.submit(
                CancelUpgradeAction("manual-cancel-upg", "p1", t1UpgradingId, upgradeAction.actionKey, simCancel.world),
            )
            assertTrue(cancelRes is ActionResult.Accepted, "Manual CancelUpgradeAction must succeed: $cancelRes")
            assertTrue(
                simCancel.currentStepState.units.getValue(t1UpgradingId).autoUpgradeChain.isEmpty(),
                "Manual CancelUpgradeAction must clear autoUpgradeChain",
            )
            for (k in 0 until 120) {
                simCancel.advance(Step(step++, 1.0, "sim-tick"))
            }
            val afterCancel = simCancel.observePlayer(simCancel.world, "p1").units.first { it.unitId == t1UpgradingId }
            assertEquals(t1RootId, afterCancel.typeId, "Building must remain T1 after manual upgrade cancel")
            assertTrue(
                checkNotNull(simCancel.currentStepState.productionLedger).upgradeQueue(t1UpgradingId).isEmpty(),
                "Cancelled auto-upgrade must not re-queue itself",
            )
        } finally {
            simCancel.close()
        }
    }

    @Test
    fun `low-tier ordinary builders seamlessly assist T2 site landed by advanced engineer without errors or double-charging`() {
        val (defs, maint) = loadBuiltInCore()
        val (basicBuilderId, advBuilderId, _, t2TargetId) = findHeterogeneousT2Tuple(defs)
        val t2SitePrice = defs.getValue(t2TargetId).siteConstruction!!.price

        val map = buildOpenMap(w = 80, h = 80)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "teamA"),
            Player("p2", PlayerControl.LOCAL, "teamB"),
        )
        val sitePos = Position(420.0, 420.0)
        val initialCredits = 200_000L
        val sim = createSim(
            map,
            players,
            listOf(
                UnitSpawn("adv0", "p1", advBuilderId, Position(400.0, 420.0), 0.0),
                UnitSpawn("basic0", "p1", basicBuilderId, Position(260.0, 400.0), 0.0),
                UnitSpawn("basic1", "p1", basicBuilderId, Position(260.0, 440.0), 0.0),
                UnitSpawn("e1", "p2", basicBuilderId, Position(1400.0, 1400.0), 0.0),
            ),
            defs,
            maint,
            initialBalance = initialCredits,
        )
        try {
            assertTrue(
                sim.submit(
                    PlaceBlueprintAction("bp-t2-assist", "p1", listOf(BlueprintPlacementRequest(t2TargetId, sitePos)), sim.world),
                ) is ActionResult.Accepted,
            )
            val bpId = sim.observePlayer(sim.world, "p1").constructionBlueprints.single().blueprintId
            // Isolate basic1 via HoldPosition so unified surplus scheduling (`ENG-P025-004`) does not auto-recruit
            // basic1 before we explicitly verify manual ResumeConstructionAction onto the landed T2 site after adv0 dies.
            assertTrue(
                sim.submit(HoldPositionAction("hold-basic1-for-manual-resume", "p1", "basic1", sim.world)) is ActionResult.Accepted,
            )
            // Assign both adv0 and basic0 onto the T2 blueprint so basic0 tests touchdown BUILD->CONSTRUCT conversion,
            // while basic1 stays held in place until manual ResumeConstructionAction onto the landed T2 site after adv0 dies.
            assertTrue(
                sim.submit(
                    ExpediteBlueprintAction("exp-adv-and-basic0", "p1", bpId, listOf("adv0", "basic0"), sim.world),
                ) is ActionResult.Accepted,
            )
            // Advance until adv0 touches down the T2 entity, then kill adv0 while construction is still in progress!
            var t2SiteId: String? = null
            var step = 1L
            while (step <= 400L) {
                sim.advance(Step(step++, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                val site = obs.units.firstOrNull {
                    it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) && it.typeId == t2TargetId && it.constructionProgress < 0.8f
                }
                if (site != null) {
                    t2SiteId = site.unitId
                    val advMut = sim.currentStepState.units.getValue("adv0")
                    advMut.health = 0.0
                    sim.combat.processDeath(advMut, killerPlayerId = "p2")
                    break
                }
            }
            assertNotNull(t2SiteId, "Advanced builder must touch down the T2 construction site")

            // Order basic1 via explicit ResumeConstructionAction onto the landed T2 entity
            val resumeRes = sim.submit(ResumeConstructionAction("resume-basic1-t2", "p1", "basic1", t2SiteId, sim.world))
            assertTrue(resumeRes is ActionResult.Accepted, "Low-tier ordinary builder ResumeConstructionAction on landed T2 site must be accepted: $resumeRes")

            // Now ONLY basic0 (auto-converted on touchdown) and basic1 (manual resume) remain alive; verify both assist & finish the T2 site!
            var sawBasic0Assisting = false
            var sawBasic1Assisting = false
            var t2Completed = false
            while (step <= 4000L) {
                sim.advance(Step(step++, 1.0, "sim-tick"))
                val obs = sim.observePlayer(sim.world, "p1")
                val b0 = obs.units.first { it.unitId == "basic0" }
                val b1 = obs.units.first { it.unitId == "basic1" }
                if (b0.tasks.firstOrNull()?.kind == UnitTaskKind.CONSTRUCT && b0.tasks.firstOrNull()?.targetUnitId == t2SiteId) {
                    sawBasic0Assisting = true
                }
                if (b1.tasks.firstOrNull()?.kind == UnitTaskKind.CONSTRUCT && b1.tasks.firstOrNull()?.targetUnitId == t2SiteId) {
                    sawBasic1Assisting = true
                }
                val site = obs.units.firstOrNull { it.unitId == t2SiteId }
                if (site != null && site.constructionProgress >= 1f) {
                    t2Completed = true
                    break
                }
            }
            assertTrue(sawBasic0Assisting, "Co-assigned low-tier builder must seamlessly convert BUILD -> CONSTRUCT on T2 touchdown")
            assertTrue(sawBasic1Assisting, "Manually assigned low-tier builder must seamlessly CONSTRUCT the landed T2 site")
            assertTrue(t2Completed, "Low-tier ordinary builders must complete the T2 site after advanced engineer died")
            val finalObs = sim.observePlayer(sim.world, "p1")
            val passiveIncome = finalObs.matchOutcome?.playerStats
                ?.firstOrNull { it.playerId == "p1" }
                ?.totalIncomeCredits?.toLong() ?: 0L
            val spent = initialCredits + passiveIncome - (finalObs.balance ?: 0L)
            assertEquals(
                t2SitePrice,
                spent,
                "Assisting T2 site must charge the T2 site price exactly once (spent=$spent, expected=$t2SitePrice, income=$passiveIncome)",
            )
        } finally {
            sim.close()
        }
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import java.lang.management.ManagementFactory
import java.nio.file.Path
import kotlin.test.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.runtime.*

class EngP023002VisionIncrementalAndCoreTaxTest {

    private fun tick(index: Long): Step = Step(index, 1.0, "sim-tick")

    private fun spawn(id: String, owner: String, typeId: String, pos: Position, heading: Double = 0.0): UnitSpawn =
        UnitSpawn(id, owner, typeId, pos, heading)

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

    private fun buildRichMap(w: Int, h: Int, clearSpawns: List<UnitSpawn> = emptyList()): MapDefinition {
        val total = w * h
        val spawnClear = BooleanArray(total)
        for (sp in clearSpawns) {
            val sc = (sp.position.x / 20.0).toInt()
            val sr = (sp.position.y / 20.0).toInt()
            for (dr in -5..5) {
                val r = sr + dr
                if (r !in 0 until h) continue
                for (dc in -5..5) {
                    val c = sc + dc
                    if (c !in 0 until w) continue
                    spawnClear[r * w + c] = true
                }
            }
        }
        val landBlocked = BooleanArray(total)
        val waterBlocked = BooleanArray(total) { true }
        val hoverBlocked = BooleanArray(total)
        val overCliffBlocked = BooleanArray(total)
        val overCliffWaterBlocked = BooleanArray(total)
        val pools = BooleanArray(total)
        val blockBld = BooleanArray(total)
        val waterFlags = BooleanArray(total)
        val cliffFlags = BooleanArray(total)
        val groundGids = IntArray(total) { idx ->
            if (spawnClear[idx]) 1 else 1 + (idx % 3)
        }

        for (r in 0 until h) {
            for (c in 0 until w) {
                val idx = r * w + c
                if (spawnClear[idx]) continue
                when {
                    c % 29 == 14 && r % 11 != 5 -> {
                        // Cliff ridge with 1-tile / 2-tile gates
                        landBlocked[idx] = true
                        hoverBlocked[idx] = true
                        cliffFlags[idx] = true
                    }
                    c in (w / 3)..(w / 3 + 3) && r in (h / 3)..(h / 3 + 6) -> {
                        // Water patch
                        landBlocked[idx] = true
                        waterBlocked[idx] = false
                        overCliffBlocked[idx] = true
                        waterFlags[idx] = true
                    }
                    c % 19 == 7 && r % 19 == 7 -> {
                        pools[idx] = true
                    }
                    c % 23 == 11 && r % 23 == 11 -> {
                        blockBld[idx] = true
                    }
                }
            }
        }
        val tileSet = TileSetDefinition(
            firstGid = 1,
            name = "rich",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("dummy.png"),
            blockedTileIds = setOf(3),
            tileCount = 8,
            columns = 4,
        )
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(tileSet),
            groundGids = groundGids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, hoverBlocked),
            overCliffBlockingOverride = BlockingGrid(w, h, overCliffBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, overCliffWaterBlocked),
            resourcePoolsOverride = pools,
            buildingBlockedOverride = blockBld,
            waterCellsOverride = waterFlags,
            nativeLiquidCellsOverride = waterFlags,
            cliffCellsOverride = cliffFlags,
            triggerInfo = MapTriggerInfo(mapType = "skirmish"),
        )
    }

    private fun buildScene(
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract,
        rules: KnowledgeRules? = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        worldSeed: Int = 20260702,
    ): Scenario {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = "eng-p023-002-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = rules,
            combatContract = CombatContract(worldSeed, -1, objIds, (units.size + 200).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to 80_000L }),
            maintenanceContract = maintenance,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
    }

    private fun createSim(scenario: Scenario): SimulationContext =
        when (val init = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> init.context
            is InitResult.Rejected -> fail("Scenario rejected: ${init.error}")
        }

    @Test
    fun h08_incrementalVisionMatchesFreshFullScanUnderAlliedSharingMemoryHardcoreTempVisionAndRollback() {
        val (defs, maintenance) = loadBuiltInCore()
        val players = (1..6).map { idx ->
            val team = when {
                idx <= 2 -> "ally1"
                idx <= 4 -> "ally2"
                else -> "solo$idx"
            }
            Player("p$idx", if (idx == 1) PlayerControl.LOCAL else PlayerControl.AI, team)
        }
        val spawns = players.flatMapIndexed { idx, p ->
            val bx = (10 + (idx % 3) * 24) * 20.0 + 10.0
            val by = (12 + (idx / 3) * 36) * 20.0 + 10.0
            listOf(
                spawn("${p.playerId}-cc", p.playerId, "commandCenter", Position(bx, by)),
                spawn("${p.playerId}-scout", p.playerId, "c_interceptor", Position(bx + 40.0, by + 40.0)),
            )
        }
        val map = buildRichMap(80, 80, spawns)

        for (retention in listOf(TerrainRetention.MEMORY, TerrainRetention.HARDCORE_FORGET)) {
            val rules = KnowledgeRules(retention, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true)
            val sim = createSim(buildScene(map, players, spawns, defs, maintenance, rules))
            // Independent oracle stores updated via full visibleTerrain list every step!
            val oracleStores = players.associate { p ->
                p.playerId to PlayerTerrainKnowledge.create(sim.world, p.playerId, map.widthTiles, map.heightTiles, rules)
            }
            val rawGroundGids = map.groundGids
            fun syncAndAssertOracle(stepTag: String) {
                for (p in players) {
                    val vSnap = sim.visionSnapshot(sim.world, p.playerId)
                    val visibleList = vSnap.effectiveCells.map { vc ->
                        val flat = vc.row * map.widthTiles + vc.column
                        VisibleTerrainCell(vc.column, vc.row, map.blocking.isBlocked(vc.column, vc.row), rawGroundGids[flat])
                    }
                    val oracle = oracleStores.getValue(p.playerId)
                    oracle.accept(sim.world, visibleList)
                    val expectedSnap = oracle.snapshot(sim.world)
                    val actualSnap = sim.knowledgeSnapshot(sim.world, p.playerId)
                    assertEquals(expectedSnap.revision, actualSnap.revision, "Revision mismatch at $stepTag (${p.playerId}, $retention)")
                    assertEquals(expectedSnap.terrainRevision, actualSnap.terrainRevision, "TerrainRevision mismatch at $stepTag (${p.playerId}, $retention)")
                    assertEquals(expectedSnap.cells, actualSnap.cells, "Cell-by-cell mismatch at $stepTag (${p.playerId}, $retention)")
                }
            }

            try {
                syncAndAssertOracle("initial")
                for ((idx, p) in players.withIndex()) {
                    val dest = Position(((70 - (idx % 3) * 22) * 20.0), ((68 - (idx / 3) * 30) * 20.0))
                    assertIs<ActionResult.Accepted>(
                        sim.submit(MoveAction("fly-${p.playerId}", p.playerId, "${p.playerId}-scout", dest, sim.world)),
                    )
                }
                // Inject temporary vision burst on p1
                sim.currentStepState.temporaryVision = listOf(TemporaryVision("p1", Position(800.0, 800.0), 4f))

                for (step in 1L..12L) {
                    if (step == 6L) {
                        // Candidate step failure rollback must leave incremental lastVisionArea & cells uncorrupted!
                        val snapBeforeRollback = players.associate { it.playerId to sim.knowledgeSnapshot(sim.world, it.playerId) }
                        assertFailsWith<IllegalStateException> {
                            sim.advanceWithInjectedFailureForTest(tick(step))
                        }
                        for (p in players) {
                            assertSame(snapBeforeRollback.getValue(p.playerId), sim.knowledgeSnapshot(sim.world, p.playerId))
                        }
                    }
                    if (step == 5L) {
                        sim.currentStepState.temporaryVision = emptyList()
                    }
                    sim.advance(tick(step))
                    syncAndAssertOracle("step-$step")
                }
            } finally {
                oracleStores.values.forEach { it.close() }
                sim.close()
            }
        }
    }

    @Test
    fun h08_tenSeat350x350Moving157UnitsVisionLatencyAndAllocationStayLow() {
        val (defs, maintenance) = loadBuiltInCore()
        val players = (1..10).map { idx ->
            Player("p$idx", if (idx == 1) PlayerControl.LOCAL else PlayerControl.AI, "t${(idx - 1) / 2}")
        }
        val spawns = ArrayList<UnitSpawn>(250)
        // 80 stationary buildings + 157 moving air/land units across 10 seats
        for ((pIdx, p) in players.withIndex()) {
            val baseCol = 20 + (pIdx % 5) * 65
            val baseRow = 25 + (pIdx / 5) * 220
            spawns += spawn("${p.playerId}-cc", p.playerId, "commandCenter", Position(baseCol * 20.0 + 10.0, baseRow * 20.0 + 10.0))
            for (b in 0 until 7) {
                spawns += spawn("${p.playerId}-b$b", p.playerId, "fabricatorT1", Position((baseCol + 4 + b * 4) * 20.0 + 10.0, (baseRow + 5) * 20.0 + 10.0))
            }
            val mobileCount = if (pIdx < 7) 16 else 15 // 7*16 + 3*15 = 157 mobile units!
            for (m in 0 until mobileCount) {
                val mx = (baseCol + (m % 8) * 3) * 20.0 + 10.0
                val my = (baseRow + 12 + (m / 8) * 3) * 20.0 + 10.0
                spawns += spawn("${p.playerId}-m$m", p.playerId, "c_interceptor", Position(mx, my))
            }
        }
        val map = buildRichMap(350, 350, spawns)
        val sim = createSim(buildScene(map, players, spawns, defs, maintenance))
        try {
            var orderSeq = 0
            for (u in sim.units.values) {
                if (u.typeId == "c_interceptor") {
                    val target = Position(3500.0 + (orderSeq % 11) * 80.0, 3500.0 + (orderSeq / 11) * 80.0)
                    sim.submit(MoveAction("m-${orderSeq++}", u.ownerPlayerId, u.unitId, target, sim.world))
                }
            }
            // Warm up 6 steps
            for (step in 1L..6L) {
                sim.advanceSandbox(tick(step), emptyList(), materializeObservation = false)
            }
            val threadBean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
            val tid = Thread.currentThread().threadId()
            if (threadBean != null && threadBean.isThreadAllocatedMemorySupported && !threadBean.isThreadAllocatedMemoryEnabled) {
                threadBean.isThreadAllocatedMemoryEnabled = true
            }
            val visionNanos = LongArray(10)
            val visionBytes = LongArray(10)
            for (i in 0 until 10) {
                val beforeB = threadBean?.takeIf { it.isThreadAllocatedMemorySupported }?.getThreadAllocatedBytes(tid) ?: 0L
                val t0 = System.nanoTime()
                val commit = checkNotNull(sim.matchRules.prepareAutomaticKnowledge())
                val dt = System.nanoTime() - t0
                val afterB = threadBean?.takeIf { it.isThreadAllocatedMemorySupported }?.getThreadAllocatedBytes(tid) ?: 0L
                commit.stores.values.forEach { it.close() }
                visionNanos[i] = dt
                visionBytes[i] = (afterB - beforeB).coerceAtLeast(0L)
                sim.advanceSandbox(tick(7L + i), emptyList(), materializeObservation = false)
            }
            visionNanos.sort()
            visionBytes.sort()
            val medianVisionMs = visionNanos[visionNanos.size / 2] / 1_000_000.0
            val medianVisionKb = visionBytes[visionBytes.size / 2] / 1024.0
            println("ENG-P023-002_VISION_BENCH medianMs=${"%.3f".format(medianVisionMs)} medianBytes=${visionBytes[visionBytes.size / 2]}")
            assertTrue(
                medianVisionMs < 4.0,
                "Expected 350x350 10-seat 157-unit prepareAutomaticKnowledge median < 4.0ms, got ${"%.3f".format(medianVisionMs)}ms (${medianVisionKb.toInt()} KB)",
            )
            if (threadBean != null && threadBean.isThreadAllocatedMemorySupported) {
                assertTrue(
                    visionBytes[visionBytes.size / 2] < 450_000L,
                    "Expected 350x350 10-seat 157-unit prepareAutomaticKnowledge median allocation < 450 KB (no 490KB groundGids copy or 30k VisionCell lists), got ${visionBytes[visionBytes.size / 2]} bytes",
                )
            }
        } finally {
            sim.close()
        }
    }

    @Test
    fun h05_authorizedTerrainMaskIncrementalPatchingMatchesFreshProjectorBitForBit() {
        val (defs, maintenance) = loadBuiltInCore()
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val spawns = listOf(
            spawn("p1-cc", "p1", "commandCenter", Position(150.0, 150.0)),
            spawn("p1-b1", "p1", "builder", Position(210.0, 150.0)),
            spawn("p1-scout", "p1", "c_interceptor", Position(190.0, 190.0)),
            spawn("p2-cc", "p2", "commandCenter", Position(790.0, 790.0)),
            spawn("p2-turret", "p2", "c_turret_t1", Position(510.0, 510.0)),
        )
        val map = buildRichMap(48, 48, spawns + spawn("planned-fab", "p1", "fabricatorT1", Position(270.0, 150.0)))

        for (retention in listOf<TerrainRetention?>(TerrainRetention.MEMORY, TerrainRetention.HARDCORE_FORGET, null)) {
            val rules = retention?.let { KnowledgeRules(it, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false) }
            val scene = buildScene(map, players, spawns, defs, maintenance, rules)
            val sim = createSim(scene)
            try {
                assertIs<ActionResult.Accepted>(
                    sim.submit(MoveAction("scout-fly", "p1", "p1-scout", Position(820.0, 820.0), sim.world)),
                )
                assertIs<ActionResult.Accepted>(
                    sim.submit(BuildAction("p1-build", "p1", "p1-b1", "fabricatorT1", Position(270.0, 150.0), "b".repeat(32), sim.world)),
                )

                var previousSnap: KnowledgeSnapshot? = sim.observePlayer(sim.world, "p1").knowledge
                for (step in 1L..90L) {
                    sim.advance(tick(step))
                    if (step == 45L) {
                        // Destroy enemy turret while in/near vision to exercise dynamic building removal patching too!
                        sim.units["p2-turret"]?.let {
                            it.health = 0.0
                            it.deathPending = true
                        }
                    }
                    if (step % 15L == 0L) {
                        val incrementalObs = sim.observePlayer(sim.world, "p1")
                        val currentSnap = incrementalObs.knowledge
                        val prev = previousSnap
                        if (currentSnap != null && prev != null) {
                            val visitedChanges = HashMap<Int, CellKnowledge>()
                            currentSnap.forEachCellChangeFrom(prev) { idx, after ->
                                visitedChanges[idx] = after
                            }
                            for (idx in 0 until map.widthTiles * map.heightTiles) {
                                val oldCell = prev.cellAt(idx)
                                val newCell = currentSnap.cellAt(idx)
                                assertEquals(currentSnap.cells[idx], newCell)
                                if (oldCell != newCell) {
                                    assertEquals(newCell, visitedChanges[idx], "Missing delta at $idx step=$step $retention")
                                } else {
                                    assertFalse(idx in visitedChanges, "Spurious delta at $idx step=$step $retention")
                                }
                            }
                        }
                        previousSnap = currentSnap
                        // Build a brand-new projector from scratch for exact cell-by-cell comparison!
                        val bldKnow = sim.buildingKnowledge["p1"]
                        val freshFrame = PlayerObservationFrame(
                            current = sim.observe(),
                            committed = sim.committedObservation,
                            vision = sim.automaticVisionSnapshots?.get("p1"),
                            knowledge = sim.knowledgeStores?.get("p1")?.snapshot(sim.world),
                            actionRevision = sim.playerActionRevisions["p1"] ?: 0L,
                            hasAdvanced = sim.hasAdvanced,
                            resultOwners = emptyMap(),
                            reclaimedOwners = emptyMap(),
                            buildingRevision = bldKnow?.revision ?: -1L,
                            authorizedBuildings = bldKnow,
                        )
                        val freshObs = PlayerObservationProjector(sim.world, checkNotNull(sim.currentScenario), "p1").observe(freshFrame)
                        for (r in 0 until map.heightTiles) {
                            for (c in 0 until map.widthTiles) {
                                assertEquals(freshObs.isCellKnown(c, r), incrementalObs.isCellKnown(c, r), "isCellKnown ($c,$r) step=$step $retention")
                                assertEquals(freshObs.hasKnownResourcePool(c, r), incrementalObs.hasKnownResourcePool(c, r), "pool ($c,$r) step=$step")
                                assertEquals(freshObs.isKnownBuildingBlocked(c, r), incrementalObs.isKnownBuildingBlocked(c, r), "bldBlocked ($c,$r) step=$step")
                                assertEquals(freshObs.knownTerrainKind(c, r), incrementalObs.knownTerrainKind(c, r), "kind ($c,$r) step=$step")
                                for (mt in MovementType.entries) {
                                    assertEquals(
                                        freshObs.isKnownTerrainPassable(c, r, mt),
                                        incrementalObs.isKnownTerrainPassable(c, r, mt),
                                        "passable $mt ($c,$r) step=$step $retention",
                                    )
                                    assertEquals(
                                        freshObs.isKnownFoundationBlocked(c, r, mt),
                                        incrementalObs.isKnownFoundationBlocked(c, r, mt),
                                        "foundation $mt ($c,$r) step=$step $retention",
                                    )
                                }
                            }
                        }
                    }
                }
            } finally {
                sim.close()
            }
        }
    }

    @Test
    fun authorizedTerrainSpacePreservesTopologyAcrossSimultaneousFogAndBuildingDeltaAndRollback() {
        val (defs, maintenance) = loadBuiltInCore()
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val spawns = listOf(
            spawn("p1-cc", "p1", "commandCenter", Position(150.0, 150.0)),
            spawn("p1-tank", "p1", "c_tank", Position(230.0, 150.0)),
            spawn("p1-scout", "p1", "c_interceptor", Position(250.0, 250.0)),
            spawn("p2-cc", "p2", "commandCenter", Position(1050.0, 1050.0)),
            spawn("p2-fwd-fac", "p2", "landFactory", Position(610.0, 610.0)),
        )
        val map = buildRichMap(64, 64, spawns)
        val sim = createSim(buildScene(map, players, spawns, defs, maintenance))
        try {
            // Prewarm clearance & gateThroatMask on p1's initial authorized terrain.
            val initialTerrain = sim.sharedFlowTerrainFor("p1", map, MovementType.LAND)
            initialTerrain.clearanceField()
            initialTerrain.gateThroatMask()
            val computeBefore = PlanningTerrain.gateMaskComputeCount

            // Fly scout toward p2's forward factory so a single tick reveals BOTH new terrain ridge cells AND p2-fwd-fac!
            assertIs<ActionResult.Accepted>(
                sim.submit(MoveAction("scout-fwd", "p1", "p1-scout", Position(630.0, 630.0), sim.world)),
            )
            val bldRevStart = checkNotNull(sim.buildingKnowledge["p1"]).revision
            var step = 1L
            var sawSimultaneousDelta = false
            while (step <= 180L) {
                val prevTRev = sim.knowledgeSnapshot(sim.world, "p1").terrainRevision
                val prevBRev = checkNotNull(sim.buildingKnowledge["p1"]).revision
                sim.advance(tick(step++))
                val curSnap = sim.knowledgeSnapshot(sim.world, "p1")
                val curBld = checkNotNull(sim.buildingKnowledge["p1"])
                val updatedTerrain = sim.sharedFlowTerrainFor("p1", map, MovementType.LAND)
                val incrementalGate = updatedTerrain.gateThroatMask()
                if (curSnap.terrainRevision > prevTRev && curBld.revision > prevBRev) {
                    sawSimultaneousDelta = true
                    // Verify zero full-map gate-throat recomputations occurred (100% incremental carry-over!)
                    assertEquals(
                        computeBefore,
                        PlanningTerrain.gateMaskComputeCount,
                        "Simultaneous knowledge + building delta must preserve gateThroatMask incrementally without full rebuild",
                    )
                    // And verify bit-for-bit parity against a brand-new PlanningTerrain built from scratch!
                    val freshTerrain = PlanningTerrain.fromKnowledge(
                        curSnap, map.tileWidth, map.tileHeight, MovementType.LAND, map.tileSets,
                    ).withBuildings(curBld.cells)
                    assertContentEquals(freshTerrain.gateThroatMask(), incrementalGate)
                    break
                }
            }
            assertTrue(sawSimultaneousDelta, "Expected simultaneous terrain + building delta step to be exercised")

            // Verify candidate-step rollback leaves AuthorizedTerrainSpace cache intact.
            val terrainBeforeRollback = sim.sharedFlowTerrainFor("p1", map, MovementType.LAND)
            assertFailsWith<IllegalStateException> {
                sim.advanceWithInjectedFailureForTest(tick(step))
            }
            assertSame(terrainBeforeRollback, sim.sharedFlowTerrainFor("p1", map, MovementType.LAND))
        } finally {
            sim.close()
        }
    }

    @Test
    fun strictAndProductionValidationModesProduceIdenticalReplayAndEnforceFiniteProductionGates() {
        val (defs, maintenance) = loadBuiltInCore()
        val spiderTypeId = defs.values.first { it.attachmentLayout != null }.id
        val airEnemyTypeId = defs.values.first { it.movement.type == MovementType.AIR && it.combat != null && it.building == null }.id
        val fabUpgradeKey = checkNotNull(defs.getValue("fabricatorT1").upgrades).actions.first().actionKey
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val spawns = listOf(
            spawn("p1-cc", "p1", "commandCenter", Position(210.0, 210.0)),
            spawn("p1-fac", "p1", "landFactory", Position(330.0, 210.0)),
            spawn("p1-fab", "p1", "fabricatorT1", Position(210.0, 330.0)),
            spawn("p1-spider", "p1", spiderTypeId, Position(470.0, 250.0)),
            spawn("p1-builder", "p1", "builder", Position(330.0, 330.0)),
            spawn("p1-tank", "p1", "c_tank", Position(390.0, 330.0)),
            spawn("p2-cc", "p2", "commandCenter", Position(950.0, 950.0)),
            spawn("p2-gunship", "p2", airEnemyTypeId, Position(550.0, 330.0)),
        )
        val map = buildRichMap(60, 60, spawns)
        val scene = buildScene(map, players, spawns, defs, maintenance, rules = null)

        fun runWithStrictFlag(strict: Boolean): Observation {
            val prev = StepState.strictCandidateValidation
            StepState.strictCandidateValidation = strict
            val sim = createSim(scene)
            try {
                assertIs<ActionResult.Accepted>(
                    sim.submit(ProduceAction("prod-1", "p1", "p1-fac", "c_tank", "1".repeat(32), sim.world)),
                )
                assertIs<ActionResult.Accepted>(
                    sim.submit(UpgradeAction("upg-fab", "p1", "p1-fab", fabUpgradeKey, sim.world)),
                )
                for (step in 1L..80L) {
                    sim.advance(tick(step))
                }
                return sim.observe().also { it.ensureMaterialized() }
            } finally {
                sim.close()
                StepState.strictCandidateValidation = prev
            }
        }

        val prodObs = runWithStrictFlag(false)
        val strictObs = runWithStrictFlag(true)
        assertEquals(prodObs.units.map { it.unitId to it.position }, strictObs.units.map { it.unitId to it.position })
        assertEquals(prodObs.economy?.preciseBalances, strictObs.economy?.preciseBalances)

        // Production mode (`strict = false`) MUST still reject NaN state scalars in StepState.validate and rollback cleanly!
        val prevStrict = StepState.strictCandidateValidation
        StepState.strictCandidateValidation = false
        val guardSim = createSim(scene)
        try {
            val beforeAngVel = guardSim.units.getValue("p1-cc").angularVelocity
            assertFailsWith<IllegalArgumentException> {
                guardSim.advanceInternal(tick(1L), materializeObservation = true) {
                    guardSim.units.getValue("p1-cc").angularVelocity = Double.NaN
                }
            }
            assertEquals(beforeAngVel, guardSim.units.getValue("p1-cc").angularVelocity, "NaN candidate must roll back in production mode")
        } finally {
            guardSim.close()
            StepState.strictCandidateValidation = prevStrict
        }
    }
}

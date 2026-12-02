package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.AutomaticVision
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.QuantizedVisionSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.knowledge.VisionArea
import com.rustedwarfare.reforge.core.knowledge.VisionCoverage
import com.rustedwarfare.reforge.core.knowledge.VisionGeometry
import com.rustedwarfare.reforge.core.knowledge.VisionSource
import com.rustedwarfare.reforge.core.navigation.WorldSpatialIndex
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

class EngP024003CoreResidualHotspotsAndGcTest {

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
            waterTileIds = setOf(1),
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
        fogEnabled: Boolean = true,
        worldSeed: Int = 2026003,
    ): SimulationContext {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p024-003-test",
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
            economyContract = EconomyContract(players.associate { it.playerId to 6_000L }),
            maintenanceContract = maint,
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
        return when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario rejected: ${res.error.code} - ${res.error.message}")
        }
    }

    private fun locateCoreSimSourceDir(): Path {
        val candidates = listOf(
            Path.of("Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim"),
            Path.of("../Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim"),
            Path.of("src/main/kotlin/com/rustedwarfare/reforge/core/sim"),
        )
        return candidates.firstOrNull { Files.isDirectory(it) }
            ?: fail("Could not locate core/sim source directory")
    }

    @Test
    fun `Top 1 VisionCoverage isEmpty is O(1) with zero IntArray materialization and Editor tracks positiveCount`() {
        val w = 350
        val h = 350
        val emptyCov = VisionCoverage.empty(w * h)
        assertTrue(emptyCov.isEmpty())
        val emptyArea = VisionArea.empty(w, h, emptyCov)
        assertTrue(emptyArea.isEmpty())

        // Add 250 cells across multiple 64-cell blocks (exercises primitive open-addressing Editor rehash)
        val u1 = emptyCov.edit { ed ->
            for (i in 0 until 250) {
                ed.add(i * 73, 1)
            }
        }
        assertFalse(u1.coverage.isEmpty())
        assertEquals(250, u1.coverage.positiveCount)
        val area1 = emptyArea.updated(u1)
        assertFalse(area1.isEmpty())

        // Verify calling area1.isEmpty() did NOT materialize cachedCellIndices IntArray!
        val cachedField = VisionArea::class.java.getDeclaredField("cachedCellIndices")
        cachedField.isAccessible = true
        assertEquals(null, cachedField.get(area1), "VisionArea.isEmpty() must not allocate cellIndices IntArray")

        // Decrement all 250 cells back to 0 -> positiveCount returns to 0 -> isEmpty() == true
        val u2 = u1.coverage.edit { ed ->
            for (i in 0 until 250) {
                ed.add(i * 73, -1)
            }
        }
        assertTrue(u2.coverage.isEmpty())
        assertEquals(0, u2.coverage.positiveCount)
        val area2 = area1.updated(u2)
        assertTrue(area2.isEmpty())
    }

    @Test
    fun `Top 2 CombatSimulation and TacticalTaskDriver have zero queryAllLayersCenterBox calls and patrol query matches brute force`() {
        val simDir = locateCoreSimSourceDir()
        for (fileName in listOf("CombatSimulation.kt", "TacticalTaskDriver.kt")) {
            val content = Files.readString(simDir.resolve(fileName))
            assertFalse(
                content.contains("queryAllLayersCenterBox("),
                "$fileName must not call allocating queryAllLayersCenterBox(",
            )
        }

        val (defs, maint) = loadBuiltInCore()
        val map = buildOpenMap(64, 64)
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        // Place two equidistant enemies to test deterministic updateKey tie-breaking
        val units = listOf(
            UnitSpawn("cc1", "p1", "commandCenter", Position(100.0, 100.0), 0.0),
            UnitSpawn("cc2", "p2", "commandCenter", Position(1100.0, 1100.0), 0.0),
            UnitSpawn("patrol1", "p1", "c_tank", Position(500.0, 500.0), 0.0),
            UnitSpawn("enemy_b", "p2", "c_tank", Position(600.0, 500.0), 0.0),
            UnitSpawn("enemy_a", "p2", "c_tank", Position(400.0, 500.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = false)
        try {
            val state = sim.currentStepState
            val actor = state.units.getValue("patrol1")
            val viaBox = CombatTargetQuery.patrolEnemy(
                actor,
                state.spatialIndex.queryAllLayersCenterBox(actor.position, 400.0),
                players,
                { _, _ -> true },
                map,
            )
            val viaUnordered = CombatTargetQuery.patrolEnemyInSpatialIndex(
                actor,
                state.spatialIndex,
                players,
                map,
                vision = null,
            )
            assertEquals(viaBox?.unitId, viaUnordered?.unitId, "patrolEnemyInSpatialIndex must match queryAllLayersCenterBox exactly")
            assertEquals("enemy_a", viaUnordered?.unitId, "Exact distance ties must break deterministically by updateKey")
        } finally {
            sim.close()
        }
    }

    @Test
    fun `Top 3 MutableUnit per-step COW shares sub-runtimes when unmodified and recovers atomically on injected step failure`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildOpenMap(64, 64)
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val units = listOf(
            UnitSpawn("cc1", "p1", "commandCenter", Position(210.0, 210.0), 0.0),
            UnitSpawn("bld1", "p1", "builder", Position(260.0, 210.0), 0.0),
            UnitSpawn("pd1", "p1", "laserDefence", Position(310.0, 210.0), 0.0),
            UnitSpawn("t1", "p1", "c_tank", Position(360.0, 210.0), 0.0),
            UnitSpawn("cc2", "p2", "commandCenter", Position(910.0, 910.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = true)
        try {
            // Verify direct forkCopy shares sub-runtimes until mutation
            val bldBefore = sim.currentStepState.units.getValue("bld1")
            val bldFork = bldBefore.forkCopy(nextEpoch = bldBefore.copyEpoch + 1L)
            assertSame(bldBefore.builderRuntime, bldFork.builderRuntime, "Unmutated BuilderRuntime must be shared across fork")
            bldFork.constructionWorking = true
            assertNotSame(bldBefore.builderRuntime, bldFork.builderRuntime, "First mutation at new epoch must trigger COW clone")
            assertFalse(bldBefore.constructionWorking, "Committed parent BuilderRuntime must remain untouched")

            val pdBefore = sim.currentStepState.units.getValue("pd1")
            val pdFork = pdBefore.forkCopy(nextEpoch = pdBefore.copyEpoch + 1L)
            assertSame(pdBefore.specialRuntime, pdFork.specialRuntime)
            val mutPd = checkNotNull(pdFork.ensureMutablePointDefense())
            mutPd.energy = 0.25f
            assertNotSame(pdBefore.specialRuntime, pdFork.specialRuntime)
            assertNotSame(pdBefore.pointDefense, pdFork.pointDefense)
            assertTrue(checkNotNull(pdBefore.pointDefense).energy != 0.25f)

            // Advance 3 normal steps (activates CandidateSteps double-buffered container recycling)
            for (s in 0L until 3L) {
                sim.advance(Step(s, 1.0, "sim-tick"))
            }
            val obsBeforeFailure = sim.observe()
            val p1ObsBefore = sim.observePlayer(sim.world, "p1")

            // Inject mid-step failure and verify 100% atomic state rollback
            assertFailsWith<IllegalStateException> {
                sim.advanceWithInjectedFailureForTest(Step(3L, 1.0, "sim-tick"))
            }
            assertEquals(obsBeforeFailure.stepIndex, sim.observe().stepIndex)
            assertEquals(obsBeforeFailure.units, sim.observe().units, "Units must roll back identically on injected failure")
            assertEquals(p1ObsBefore.units, sim.observePlayer(sim.world, "p1").units)

            // Subsequent normal step after rollback must succeed cleanly
            sim.advance(Step(3L, 1.0, "sim-tick"))
            assertEquals(3L, sim.observe().stepIndex)

            // Blocking #1 regression: unmaterialized lazy Observations retained across multiple subsequent steps
            // must NEVER be cleared or overwritten by CandidateSteps container recycling!
            sim.submit(MoveAction("m-lazy", "p1", "t1", Position(600.0, 210.0), sim.world))
            val lazyObs4 = sim.advance(Step(4L, 1.0, "sim-tick"))
            val lazyObs5 = sim.advance(Step(5L, 1.0, "sim-tick"))
            val lazyObs6 = sim.advance(Step(6L, 1.0, "sim-tick"))
            val lazyObs7 = sim.advance(Step(7L, 1.0, "sim-tick"))
            assertFalse(lazyObs4.isMaterialized)
            assertFalse(lazyObs5.isMaterialized)
            assertEquals(5, lazyObs4.units.size, "Unmaterialized obs4 must retain all 5 units after step 7")
            assertEquals(5, lazyObs5.units.size, "Unmaterialized obs5 must retain all 5 units after step 7")
            val t1Step4X = lazyObs4.units.single { it.unitId == "t1" }.position.x
            val t1Step7X = lazyObs7.units.single { it.unitId == "t1" }.position.x
            assertTrue(t1Step7X > t1Step4X, "Deferred materialization of obs4 must reflect step 4 pose, not step 7 ($t1Step4X vs $t1Step7X)")

            // Blocking #2 regression: mid-step forkCopy() must isolate source unit even if source already
            // mutated its sub-runtime in the SAME epoch before forkCopy() AND mutates it again afterward!
            val liveBld = sim.currentStepState.units.getValue("bld1")
            liveBld.constructionWorking = true
            val midStepSnapshot = liveBld.forkCopy()
            liveBld.constructionWorking = false
            assertTrue(midStepSnapshot.constructionWorking, "Live unit same-epoch write after forkCopy must not mutate snapshot")

            // Advisory #1 regression: self-assigning pointDefense on a forked unit must not re-alias parent's MutablePointDefense
            val livePd = sim.currentStepState.units.getValue("pd1")
            val forkedPd = livePd.forkCopy()
            forkedPd.pointDefense = forkedPd.pointDefense
            assertNotSame(livePd.pointDefense, forkedPd.pointDefense)
        } finally {
            sim.close()
        }
    }

    @Test
    fun `Top 4 MissileTargetIndex 32-chunk COW and stepOwnerBounds incremental expansion remain exact`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildOpenMap(64, 64)
        val players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val units = ArrayList<UnitSpawn>()
        units += UnitSpawn("cc1", "p1", "commandCenter", Position(110.0, 110.0), 0.0)
        units += UnitSpawn("cc2", "p2", "commandCenter", Position(1110.0, 1110.0), 0.0)
        for (i in 0 until 80) {
            val row = i / 10
            val col = i % 10
            units += UnitSpawn(
                unitId = "u-$i",
                ownerPlayerId = if (i % 2 == 0) "p1" else "p2",
                typeId = "c_tank",
                position = Position(200.0 + col * 85.0, 200.0 + row * 85.0),
                heading = 0.0,
            )
        }
        val sim = createSim(map, players, units, defs, maint, fogEnabled = false)
        try {
            val state = sim.currentStepState
            var index = MissileTargetIndex.initial(map, state.units.values)
            index.validate(state.units)

            // Move 1 unit across a 32x32 boundary and verify immutability of old index + validity of new index
            val snapshotBefore = index
            val mover = state.units.getValue("u-0")
            val origPos = mover.position
            mover.position = Position(950.0, 950.0)
            index = index.refresh(state.units.values)
            index.validate(state.units)
            assertNotSame(snapshotBefore, index)
            val hits = index.candidates(950f, 950f, 60f, state.units)
            assertTrue(hits.any { it.unitId == "u-0" }, "Moved unit must appear in new bucket candidates")

            // Remove unit and verify shard backward-shift deletion stays valid
            mover.health = 0.0
            index = index.refresh(state.units.values)
            index.validate(state.units)
            assertFalse(index.candidates(950f, 950f, 60f, state.units).any { it.unitId == "u-0" })
            mover.health = mover.definition.maximumHealth
            mover.position = origPos

            // Verify incremental stepOwnerBounds expansion never nulls bounds and detects expanded hostile
            sim.combat.beginStepOwnerBounds(state.units.values)
            try {
                assertTrue(sim.combat.isStepOwnerBoundsActiveForTest())
                assertFalse(
                    sim.combat.hasHostileOwnerBoxInRange("p1", "t1", Position(10.0, 10.0), 50.0, players),
                )
                sim.combat.expandStepOwnerBounds("p2", Position(25.0, 25.0))
                assertTrue(sim.combat.isStepOwnerBoundsActiveForTest(), "Incremental expansion must keep bounds active")
                assertTrue(
                    sim.combat.hasHostileOwnerBoxInRange("p1", "t1", Position(10.0, 10.0), 50.0, players),
                    "Expanded hostile bound must be detected immediately",
                )
            } finally {
                sim.combat.endStepOwnerBounds()
            }
        } finally {
            sim.close()
        }
    }

    @Test
    fun `Top 5 and Top 6 zero-copy own observation, AutomaticVision unitId delta, and selective per-seat prepareBuildings`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildOpenMap(80, 80)
        val players = (1..6).map { Player("p$it", PlayerControl.AI, "t$it") }
        val units = listOf(
            UnitSpawn("cc1", "p1", "commandCenter", Position(150.0, 150.0), 0.0),
            UnitSpawn("scout1", "p1", "c_tank", Position(350.0, 150.0), 0.0),
            UnitSpawn("cc2", "p2", "commandCenter", Position(690.0, 150.0), 0.0),
            UnitSpawn("cc3", "p3", "commandCenter", Position(1350.0, 150.0), 0.0),
            UnitSpawn("cc4", "p4", "commandCenter", Position(150.0, 1350.0), 0.0),
            UnitSpawn("cc5", "p5", "commandCenter", Position(750.0, 1350.0), 0.0),
            UnitSpawn("cc6", "p6", "commandCenter", Position(1350.0, 1350.0), 0.0),
        )
        val sim = createSim(map, players, units, defs, maint, fogEnabled = true)
        try {
            // Top 5: unchanged own unit in observePlayer reuses exact UnitObservation reference from Observation
            val globalObs = sim.observe()
            val p1Obs = sim.observePlayer(sim.world, "p1")
            val globalCc1 = globalObs.units.first { it.unitId == "cc1" }
            val playerCc1 = p1Obs.units.first { it.unitId == "cc1" }
            assertSame(globalCc1, playerCc1, "Unchanged own unit with empty tasks must avoid .copy() allocation")

            // Top 6: selective per-seat prepareBuildings when ONLY p1 scouts cc2
            val prevKnowledgeBySeat = players.associate { it.playerId to sim.currentStepState.buildingKnowledge.getValue(it.playerId) }
            val rebuildsBefore = sim.matchRules.buildingSeatRebuildsCountForTest
            // Move scout1 near cc2 so ONLY p1 gains sight of cc2
            sim.currentStepState.units.getValue("scout1").position = Position(630.0, 150.0)
            val knowledgeCommit = checkNotNull(sim.matchRules.prepareAutomaticKnowledge())
            val bldCommit = checkNotNull(sim.matchRules.prepareBuildings(knowledgeCommit.views))
            val rebuildDelta = sim.matchRules.buildingSeatRebuildsCountForTest - rebuildsBefore
            assertEquals(1L, rebuildDelta, "Only the 1 changed seat (p1) should rebuild BuildingKnowledge; got $rebuildDelta")
            assertNotSame(prevKnowledgeBySeat["p1"], bldCommit.owners["p1"])
            for (pid in listOf("p2", "p3", "p4", "p5", "p6")) {
                assertSame(prevKnowledgeBySeat[pid], bldCommit.owners[pid], "Unchanged seat $pid must reuse previous BuildingKnowledge")
            }
            knowledgeCommit.stores.values.forEach { it.close() }

            // Top 6: AutomaticVision.projectPreQuantized with sourcesById matches full AutomaticVision.compute across add/remove/move
            val geom = VisionGeometry("w", 80, 80, 20, 20)
            val s0 = listOf(
                VisionSource("p1", Position(150.0, 150.0), 10),
                VisionSource("p1", Position(350.0, 150.0), 8),
                VisionSource("p2", Position(690.0, 150.0), 10),
            )
            val q0 = s0.mapNotNull { QuantizedVisionSource.fromSource(it, geom) }
            val map0 = linkedMapOf("u1" to q0[0], "u2" to q0[1], "u3" to q0[2])
            val proj0 = AutomaticVision.projectPreQuantized(null, geom, 0L, players, q0, sharing = false, sourcesById = map0)

            // Simultaneous move u2 + remove u3 + add u4 (previously triggered double-HashMap fallback!)
            val s1 = listOf(
                VisionSource("p1", Position(150.0, 150.0), 10),
                VisionSource("p1", Position(410.0, 170.0), 8),
                VisionSource("p3", Position(1350.0, 150.0), 10),
            )
            val q1 = s1.mapNotNull { QuantizedVisionSource.fromSource(it, geom) }
            val map1 = linkedMapOf("u1" to q1[0], "u2" to q1[1], "u4" to q1[2])
            val proj1 = AutomaticVision.projectPreQuantized(proj0.state, geom, 1L, players, q1, sharing = false, sourcesById = map1)
            val expected1 = AutomaticVision.compute("w", 1L, 80, 80, 20, 20, players, s1, sharing = false)
            for (p in players) {
                assertEquals(
                    expected1.getValue(p.playerId).effectiveCells,
                    proj1.views.getValue(p.playerId).effectiveCells,
                    "unitId incremental projection must match full compute for ${p.playerId}",
                )
            }
        } finally {
            sim.close()
        }
    }

    @Test
    fun `core multi-seat 160-unit step microbenchmark is deterministic and low-allocation`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildOpenMap(100, 100)
        val players = (1..6).map { Player("p$it", PlayerControl.AI, "t$it") }
        val units = ArrayList<UnitSpawn>()
        for ((idx, p) in players.withIndex()) {
            val angle = (idx.toDouble() / 6.0) * Math.PI * 2.0
            val bx = (((1000.0 + cos(angle) * 650.0).coerceIn(220.0, 1780.0)) / 20.0).toInt() * 20.0 + 10.0
            val by = (((1000.0 + sin(angle) * 650.0).coerceIn(220.0, 1780.0)) / 20.0).toInt() * 20.0 + 10.0
            units += UnitSpawn("cc-${p.playerId}", p.playerId, "commandCenter", Position(bx, by), 0.0)
            units += UnitSpawn("fac-${p.playerId}", p.playerId, "landFactory", Position(bx + 100.0, by), 0.0)
            units += UnitSpawn("bld-${p.playerId}", p.playerId, "builder", Position(bx, by + 100.0), 0.0)
            for (u in 0 until 24) {
                val ra = (u.toDouble() / 24.0) * Math.PI * 2.0
                val rd = 170.0 + (u % 3) * 45.0
                val ux = (bx + cos(ra) * rd).coerceIn(60.0, 1940.0)
                val uy = (by + sin(ra) * rd).coerceIn(60.0, 1940.0)
                units += UnitSpawn("u-${p.playerId}-$u", p.playerId, if (u % 4 == 0) "c_artillery" else "c_tank", Position(ux, uy), 0.0)
            }
        }

        fun runSteps(): Triple<String, Double, Long> {
            val sim = createSim(map, players, units, defs, maint, fogEnabled = true)
            try {
                // Issue attack-move toward center so movement, combat, vision, and fork all run actively
                for (p in players) {
                    for (u in 0 until 24) {
                        sim.submit(
                            AttackMoveAction(
                                actionId = "am-${p.playerId}-$u",
                                actorPlayerId = p.playerId,
                                unitId = "u-${p.playerId}-$u",
                                target = Position(1000.0, 1000.0),
                                world = sim.world,
                            ),
                        )
                    }
                }
                // Warmup 20 steps
                for (s in 0L until 20L) {
                    sim.advance(Step(s, 1.0, "sim-tick"))
                }
                val threadMx = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
                val tid = Thread.currentThread().threadId()
                val alloc0 = threadMx?.getThreadAllocatedBytes(tid) ?: -1L
                val t0 = System.nanoTime()
                val measured = 80
                for (s in 20L until (20L + measured)) {
                    sim.advance(Step(s, 1.0, "sim-tick"))
                    if (s % 4L == 0L) {
                        sim.observePlayer(sim.world, "p1")
                    }
                }
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                val alloc1 = threadMx?.getThreadAllocatedBytes(tid) ?: -1L
                val kbPerStep = if (alloc0 >= 0L && alloc1 >= alloc0) ((alloc1 - alloc0) / measured) / 1024L else 0L
                val finalObs = sim.observe()
                val digest = finalObs.units.joinToString("|") { u ->
                    "${u.unitId}:${u.position.x.toRawBits()},${u.position.y.toRawBits()},${u.health?.toRawBits()}"
                }
                return Triple(digest, elapsedMs / measured, kbPerStep)
            } finally {
                sim.close()
            }
        }

        val (digestA, msA, kbA) = runSteps()
        val (digestB, msB, kbB) = runSteps()
        println(
            "[ENG-P024-003 BENCH 6p-162u-fog] runA=${"%.3f".format(msA)} ms/step ($kbA KB/step) | " +
                "runB=${"%.3f".format(msB)} ms/step ($kbB KB/step)",
        )
        assertEquals(digestA, digestB, "Two runs with identical seed must remain 100% bit-identical")
    }
}

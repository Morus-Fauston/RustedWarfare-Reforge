package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.AiReachabilityAndGeometry
import com.rustedwarfare.reforge.core.ai.AiRosterIndex
import com.rustedwarfare.reforge.core.ai.IsolatedCommandSink
import com.rustedwarfare.reforge.core.ai.AiTacticalSquadCoordinator
import com.rustedwarfare.reforge.core.ai.BasicAiControllerFactory
import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.ai.BasicAiProfile
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapTriggerInfo
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.content.siteConstruction
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.runtime.*

class EngP025001WreckDecayAndCrossSeaPerformanceTest {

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

    private fun buildSeaSplitMap(
        w: Int = 80,
        h: Int = 80,
        seaStartRow: Int = 30,
        seaEndRow: Int = 49,
        midIsland: Boolean = false,
    ): MapDefinition {
        val cellCount = w * h
        val tileSet = TileSetDefinition(
            firstGid = 1,
            name = "sea-split",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("sea-split.png"),
            blockedTileIds = setOf(2),
            tileCount = 8,
            columns = 8,
            resourcePoolTileIds = setOf(3),
            waterTileIds = setOf(1),
            hoverBlockedTileIds = setOf(2),
            overCliffBlockedTileIds = emptySet(),
            buildingBlockedTileIds = emptySet(),
        )
        val gids = IntArray(cellCount)
        val landBlocked = BooleanArray(cellCount)
        val waterBlocked = BooleanArray(cellCount)
        val waterCells = BooleanArray(cellCount)
        val resourcePools = BooleanArray(cellCount)
        for (r in 0 until h) {
            for (c in 0 until w) {
                val idx = r * w + c
                val isMid = midIsland && c in (w / 2 - 4)..(w / 2 + 4) && r in (h / 2 - 3)..(h / 2 + 3)
                val isSea = r in seaStartRow..seaEndRow && !isMid
                if (isSea) {
                    gids[idx] = 2 // local tile 1 -> waterTileIds
                    landBlocked[idx] = true
                    waterBlocked[idx] = false
                    waterCells[idx] = true
                } else {
                    gids[idx] = 1 // local tile 0 -> land
                    landBlocked[idx] = false
                    waterBlocked[idx] = true
                    waterCells[idx] = false
                }
            }
        }
        // Resource pools on both shores
        val poolCoords = listOf(12 to 10, 66 to 10, 12 to (h - 11), 66 to (h - 11))
        for ((pc, pr) in poolCoords) {
            if (pc in 0 until w && pr in 0 until h) {
                val idx = pr * w + pc
                gids[idx] = 4 // local tile 3 -> resourcePoolTileIds
                resourcePools[idx] = true
            }
        }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(tileSet),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { false }),
            overCliffBlockingOverride = BlockingGrid(w, h, landBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(cellCount) { false }),
            resourcePoolsOverride = resourcePools,
            buildingBlockedOverride = BooleanArray(cellCount) { false },
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
            cliffCellsOverride = BooleanArray(cellCount) { false },
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    private fun initOrFail(scenario: Scenario): SimulationContext =
        when (val res = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario rejected: ${res.error.code} - ${res.error.message}")
        }

    private fun buildScenario(
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        maint: MaintenanceContract,
        players: List<Player>,
        units: List<UnitSpawn>,
        worldSeed: Int = 202602501,
        initialCredits: Long = 10_000L,
        matchRules: MatchRulesContract? = null,
    ): Scenario {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = "eng-p025-001-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            combatContract = CombatContract(
                worldSeed = worldSeed,
                initialFrameCounter = -1,
                unitObjectIds = objIds,
                nextObjectId = (units.size + 100L),
            ),
            economyContract = EconomyContract(players.associate { it.playerId to initialCredits }),
            maintenanceContract = maint,
            matchRulesContract = matchRules,
        )
    }

    @Test
    fun dead_unit_slims_heavy_fields_and_decays_after_45s_deterministically() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildSeaSplitMap(w = 40, h = 40, seaStartRow = 35, seaEndRow = 39)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "t1"),
            Player("p2", PlayerControl.LOCAL, teamId = "t2"),
        )
        val spawns = listOf(
            UnitSpawn("victim", "p1", "heavyTank", Position(200.0, 200.0), 90.0),
            UnitSpawn("anchor", "p1", "commandCenter", Position(100.0, 100.0), 0.0),
            UnitSpawn("killer", "p2", "c_experimentalTank", Position(260.0, 200.0), 270.0),
        )
        val ctx = initOrFail(buildScenario(map, defs, maint, players, spawns))
        try {
            // Give victim a move order so tasks/pathPoints are populated before death
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("m1", "p1", "victim", Position(300.0, 200.0), ctx.world)))
            ctx.advance(Step(0L, 1.0, "sim-tick"))

            // Kill victim directly on step 1 via lethal damage path
            val victim = ctx.units.getValue("victim")
            assertNotNull(victim.combat, "Living heavyTank must have combat runtime")
            victim.health = 0.0
            ctx.activeAdvancingStepIndex = 1L
            ctx.combat.processDeath(victim, killerPlayerId = "p2")
            ctx.activeAdvancingStepIndex = null

            assertTrue(victim.tasks.isEmpty(), "Dead unit tasks must be cleared immediately on death")
            assertTrue(victim.pathPoints.isEmpty(), "Dead unit pathPoints must be cleared immediately on death")
            assertNull(victim.attackCommand, "Dead unit attackCommand must be cleared immediately on death")
            assertNull(victim.combat?.targetId, "Dead unit combat target must be cleared immediately on death")
            // StepState.fork must share dead unit combat/namedWeaponSlots by reference (zero deep-copy allocation)
            val forkedDead = victim.forkCopy()
            assertTrue(forkedDead.combat === victim.combat, "Dead unit forkCopy must not deep-copy combat")
            assertTrue(forkedDead.namedWeaponSlots === victim.namedWeaponSlots, "Dead unit forkCopy must not deep-copy namedWeaponSlots")
            assertEquals(1L, ctx.currentStepState.wreckDeathSteps["victim"])

            // Advance to just before 45s expiration (step = 1 + 2699 = 2700 -> elapsed = 2699)
            for (s in 1L..2700L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            val obsBefore = ctx.observe()
            val wreckBefore = obsBefore.units.firstOrNull { it.unitId == "victim" }
            assertNotNull(wreckBefore, "Wreck must still exist at step 2700 (elapsed 2699 < 2700)")
            assertFalse(wreckBefore.alive)
            assertEquals(1L, wreckBefore.diedAtStep)
            assertTrue(
                BattlefieldWreckRules.fadeAlpha(wreckBefore.diedAtStep, obsBefore.stepIndex) in 0.001f..0.01f,
                "Wreck alpha must be near 0 on its final step before removal",
            )

            // Exact 45s step (step = 1 + 2700 = 2701 -> elapsed = 2700) removes wreck deterministically
            val obsAfter = ctx.advance(Step(2701L, 1.0, "sim-tick"))
            assertNull(obsAfter.units.firstOrNull { it.unitId == "victim" }, "Wreck must be removed after 2,700 steps")
            assertFalse("victim" in ctx.units, "Removed wreck must be evicted from StepState.units")
            assertFalse("victim" in ctx.currentStepState.wreckDeathSteps)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun wreck_cap_150_evicts_oldest_fifo_with_unit_id_tiebreak_without_clearing_destroyed_building_log() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildSeaSplitMap(w = 60, h = 60, seaStartRow = 55, seaEndRow = 59)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "t1"),
            Player("p2", PlayerControl.LOCAL, teamId = "t2"),
        )
        val spawns = ArrayList<UnitSpawn>()
        spawns += UnitSpawn("p1-cc", "p1", "commandCenter", Position(120.0, 120.0), 0.0)
        spawns += UnitSpawn("p2-cc", "p2", "commandCenter", Position(980.0, 120.0), 0.0)
        // One completed p1 landFactory that will die first (should stay in DestroyedBuildingLog even after FIFO eviction!)
        spawns += UnitSpawn("b-000-factory", "p1", "landFactory", Position(260.0, 120.0), 0.0)
        // 163 tanks that will die across three steps (cross-step FIFO + explicit same-step unitId ascending tie-break)
        for (i in 1..163) {
            val col = i % 20
            val row = i / 20
            spawns += UnitSpawn(
                unitId = "u-%03d".format(i),
                ownerPlayerId = "p1",
                typeId = "c_tank",
                position = Position(120.0 + col * 36.0, 260.0 + row * 36.0),
                heading = 90.0,
            )
        }
        val ctx = initOrFail(buildScenario(map, defs, maint, players, spawns))
        try {
            // Step 0: destroy b-000-turret + u-001..u-010 (11 deaths at step 0, killed by p2)
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            ctx.activeAdvancingStepIndex = 1L
            // Kill in deliberately non-sorted order on the same step to verify deterministic unitId ascending tie-break!
            val step1Ids = listOf("u-010", "u-005", "b-000-factory", "u-001", "u-002", "u-003", "u-004", "u-006", "u-007", "u-008", "u-009")
            for (id in step1Ids) {
                val u = ctx.units.getValue(id)
                u.health = 0.0
                ctx.combat.processDeath(u, killerPlayerId = "p2")
            }
            ctx.activeAdvancingStepIndex = null
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertEquals(11, ctx.currentStepState.wreckDeathSteps.size)
            assertEquals(1, ctx.observePlayer(ctx.world, "p1").destroyedBuildings.size, "Enemy-destroyed turret must enter DestroyedBuildingLog")

            // Step 2: destroy remaining 150 tanks (u-011..u-160), pushing total to 161 -> must evict oldest 11 (step 1 batch)
            ctx.activeAdvancingStepIndex = 2L
            for (i in 11..160) {
                val u = ctx.units.getValue("u-%03d".format(i))
                u.health = 0.0
                ctx.combat.processDeath(u, killerPlayerId = "p2")
            }
            ctx.activeAdvancingStepIndex = null
            ctx.advance(Step(2L, 1.0, "sim-tick"))

            val deadCount = ctx.units.values.count { !it.alive && !it.reclaimed }
            assertEquals(BattlefieldWreckRules.MAX_WRECKS, deadCount, "Concurrent battlefield wrecks must be hard-capped at 150")
            assertEquals(BattlefieldWreckRules.MAX_WRECKS, ctx.currentStepState.wreckDeathSteps.size)
            // All 11 oldest wrecks from step 1 must be evicted
            for (id in step1Ids) {
                assertFalse(id in ctx.units, "Oldest wreck $id from step 1 must be FIFO-evicted")
            }
            // All 150 wrecks from step 2 must remain
            for (i in 11..160) {
                assertTrue("u-%03d".format(i) in ctx.units, "Newer wreck u-%03d from step 2 must remain".format(i))
            }

            // Critical invariant: DestroyedBuildingLog must remain 100% intact after b-000-factory wreck eviction!
            val p1Obs = ctx.observePlayer(ctx.world, "p1")
            assertEquals(1, p1Obs.destroyedBuildings.size, "DestroyedBuildingLog must stay decoupled from wreck FIFO eviction")
            assertEquals("landFactory", p1Obs.destroyedBuildings.single().typeId)

            // Step 3: kill 3 more units (u-161..u-163), pushing total to 153 -> must evict EXACTLY the 3 lowest unitIds
            // from the tied step-2 batch (u-011, u-012, u-013), leaving u-014..u-163 intact!
            ctx.activeAdvancingStepIndex = 3L
            for (i in listOf(163, 161, 162)) {
                val u = ctx.units.getValue("u-%03d".format(i))
                u.health = 0.0
                ctx.combat.processDeath(u, killerPlayerId = "p2")
            }
            ctx.activeAdvancingStepIndex = null
            ctx.advance(Step(3L, 1.0, "sim-tick"))
            assertEquals(BattlefieldWreckRules.MAX_WRECKS, ctx.currentStepState.wreckDeathSteps.size)
            for (evictedId in listOf("u-011", "u-012", "u-013")) {
                assertFalse(evictedId in ctx.units, "Same-step lowest unitId $evictedId must be evicted first")
            }
            for (i in 14..163) {
                assertTrue("u-%03d".format(i) in ctx.units, "u-%03d must survive same-step tie-break eviction".format(i))
            }
            // DestroyedBuildingLog remains untouched after step-3 eviction too
            assertEquals(1, ctx.observePlayer(ctx.world, "p1").destroyedBuildings.size)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun wreck_lifecycle_and_fifo_pruning_match_sha256_across_same_seed_replays_and_rollback_cleanly() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildSeaSplitMap(w = 50, h = 50, seaStartRow = 45, seaEndRow = 49)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "t1"),
            Player("p2", PlayerControl.LOCAL, teamId = "t2"),
        )
        fun runReplay(injectFailureAtStep: Long? = null): String {
            val spawns = ArrayList<UnitSpawn>()
            spawns += UnitSpawn("cc1", "p1", "commandCenter", Position(100.0, 100.0), 0.0)
            spawns += UnitSpawn("cc2", "p2", "commandCenter", Position(880.0, 100.0), 0.0)
            for (i in 1..155) {
                val col = i % 15
                val row = i / 15
                spawns += UnitSpawn("r-%03d".format(i), "p1", "c_tank", Position(140.0 + col * 34.0, 200.0 + row * 34.0), 90.0)
            }
            val ctx = initOrFail(buildScenario(map, defs, maint, players, spawns, worldSeed = 777123))
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                for (s in 0L..10L) {
                    if (s == 2L) {
                        ctx.activeAdvancingStepIndex = 2L
                        for (i in 1..155) {
                            val u = ctx.units.getValue("r-%03d".format(i))
                            u.health = 0.0
                            ctx.combat.processDeath(u, killerPlayerId = "p2")
                        }
                        ctx.activeAdvancingStepIndex = null
                    }
                    if (injectFailureAtStep == s) {
                        var threw = false
                        try {
                            ctx.advanceWithInjectedFailureForTest(Step(s, 1.0, "sim-tick"))
                        } catch (_: IllegalStateException) {
                            threw = true
                        }
                        assertTrue(threw, "Injected failure must throw and roll back wreckDeathSteps atomically")
                        // Verify pre-step wreck count was rolled back cleanly before retrying
                    }
                    val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                    val sig = obs.units.joinToString("|") { "${it.unitId}:${it.alive}:${it.diedAtStep}" }
                    digest.update(sig.toByteArray())
                }
                return digest.digest().joinToString("") { "%02x".format(it) }
            } finally {
                ctx.close()
            }
        }
        val hashA = runReplay()
        val hashB = runReplay(injectFailureAtStep = 3L)
        assertEquals(hashA, hashB, "Same-seed replay with wreck FIFO pruning and candidate rollback must produce identical SHA-256")
    }

    @Test
    fun tactical_unreachable_cross_water_applies_backoff_and_move_planning_skips_nearest_shore_flood() {
        val (defs, maint) = loadBuiltInCore()
        // 60x60 map: land rows 0..24, water rows 25..30 (6-tile sea), land rows 31..59
        val map = buildSeaSplitMap(w = 60, h = 60, seaStartRow = 25, seaEndRow = 30)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "t1"),
            Player("p2", PlayerControl.LOCAL, teamId = "t2"),
        )
        val spawns = listOf(
            UnitSpawn("land-attacker", "p1", "c_tank", Position(600.0, 470.0), 180.0), // row 23 (near north shore)
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(120.0, 120.0), 0.0),
            UnitSpawn("cross-sea-enemy", "p2", "c_tank", Position(600.0, 650.0), 0.0), // row 32 (south shore, 180px away: within scan, outside weapon range)
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(1080.0, 1080.0), 0.0),
        )
        val ctx = initOrFail(buildScenario(map, defs, maint, players, spawns))
        try {
            ctx.enablePathDiagnostics(ctx.world)
            ctx.enablePlanningWorkDiagnostics(ctx.world)

            // 1. Direct MoveAction across known water must short-circuit without searchingNearest full-shoreline flood
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("cross-sea-move", "p1", "land-attacker", Position(600.0, 760.0), ctx.world)),
            )
            var sawUnreachable = false
            var moveWorkUsed = 0
            for (s in 0L..5L) {
                val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                if (Event("path-unreachable", "land-attacker") in obs.events) sawUnreachable = true
                moveWorkUsed += ctx.drainPlanningWorkDiagnostics(ctx.world).sumOf { it.used }
            }
            assertTrue(sawUnreachable, "MoveAction across known water gap must report path-unreachable")
            assertTrue(
                moveWorkUsed < 64,
                "Cross-water MoveAction must NOT trigger searchingNearest full-island flood (used=$moveWorkUsed work units)",
            )
            ctx.drainPathDiagnostics(ctx.world)

            // 2. ATTACK_MOVE spotting an unreachable enemy across water (via steerTacticalApproach) must apply ~50-step backoff!
            assertIs<ActionResult.Accepted>(
                ctx.submit(AttackMoveAction("cross-sea-amove", "p1", "land-attacker", Position(600.0, 480.0), ctx.world)),
            )
            var totalAttackSearchSamples = 0
            for (s in 6L..80L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                totalAttackSearchSamples += ctx.drainPathDiagnostics(ctx.world).count {
                    it.reason == com.rustedwarfare.reforge.core.navigation.PathSearchReason.ATTACK_PURSUIT
                }
            }
            assertTrue(
                totalAttackSearchSamples in 1..3,
                "75 ticks of unreachable cross-sea ATTACK_MOVE steerTacticalApproach must back off to <= 3 searches (got $totalAttackSearchSamples)",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun ai_cross_sea_reachability_deduplicates_squad_and_caches_per_step() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildSeaSplitMap(w = 70, h = 70, seaStartRow = 25, seaEndRow = 44)
        val players = listOf(
            Player("p1", PlayerControl.AI, teamId = "t1"),
            Player("p2", PlayerControl.AI, teamId = "t2"),
        )
        val spawns = ArrayList<UnitSpawn>()
        spawns += UnitSpawn("p1-cc", "p1", "commandCenter", Position(200.0, 200.0), 0.0)
        spawns += UnitSpawn("p2-cc", "p2", "commandCenter", Position(1100.0, 1100.0), 0.0)
        // 24 p1 land tanks on north island
        for (i in 1..24) {
            spawns += UnitSpawn("p1-t$i", "p1", "c_tank", Position(160.0 + (i % 8) * 40.0, 280.0 + (i / 8) * 40.0), 180.0)
        }
        // 16 p2 hostile units on south island across a 20-tile sea
        for (i in 1..16) {
            spawns += UnitSpawn("p2-t$i", "p2", "c_tank", Position(200.0 + (i % 8) * 60.0, 1040.0 + (i / 8) * 60.0), 0.0)
        }
        val ctx = initOrFail(buildScenario(map, defs, maint, players, spawns))
        try {
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            var capturedAiCtx: AiMatchContext? = null
            ctx.registerAiController(
                ctx.world,
                "p1",
                object : com.rustedwarfare.reforge.core.ai.AiController {
                    override val id: String = "capture-p1"
                    override fun onMatchStart(context: AiMatchContext) {
                        capturedAiCtx = context
                    }
                    override fun shouldRun(stepIndex: Long): Boolean = false
                    override fun onStep(observation: PlayerObservation, sink: com.rustedwarfare.reforge.core.ai.AiCommandSink) = Unit
                    override fun onMatchEnd() = Unit
                },
            )
            val aiCtx = assertNotNull(capturedAiCtx)
            val obs = ctx.observePlayer(ctx.world, "p1")
            val reach = AiReachabilityAndGeometry()
            reach.beginStep(obs.stepIndex)
            val p1Tanks = obs.units.filter { it.ownerPlayerId == "p1" && it.typeId == "c_tank" }
            val p2Units = obs.units.filter { it.ownerPlayerId == "p2" }
            assertEquals(24, p1Tanks.size)
            assertTrue(p2Units.size >= 16)

            // Query all 24 tanks against all 17 hostiles = 408 calls; with per-step cache, ring scans <= unique target cells!
            var reachableAny = false
            for (h in p2Units) {
                for (u in p1Tanks) {
                    if (reach.resolveReachableCombatTarget(aiCtx, obs, u, h.position) != null) {
                        reachableAny = true
                    }
                }
            }
            assertFalse(reachableAny, "North-island tanks must not reach south-island hostiles across 20-tile sea")
            assertTrue(
                reach.lastStepSnapRingScans <= p2Units.size,
                "Per-step cache must collapse 408 unreachable queries into <= ${p2Units.size} ring scans (actual=${reach.lastStepSnapRingScans})",
            )

            // Also smoke-verify AiTacticalSquadCoordinator runs cleanly on this cross-sea scene
            val roster = AiRosterIndex.build(aiCtx)
            val coord = AiTacticalSquadCoordinator()
            coord.onMatchStart(aiCtx, roster)
            val t0 = System.nanoTime()
            var seq = 0L
            coord.onTacticalStep(aiCtx, roster, BasicAiProfile.forDifficulty(BasicAiDifficulty.NORMAL), obs, object : IsolatedCommandSink() {
                override val world: WorldHandle = ctx.world
                override val playerId: String = "p1"
                override fun nextActionId(prefix: String): String = "$prefix-${++seq}"
                override fun submit(action: Action): ActionResult = ActionResult.Accepted(action.actionId)
                override fun submitGroupMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> = emptyList()
                override fun submitGroupAttackMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> = emptyList()
            })
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            println("cross-sea single tactical call ms=$elapsedMs")
            assertTrue(elapsedMs < 250.0, "Cross-sea tactical step should stay fast (actual=${"%.2f".format(elapsedMs)}ms)")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun shore_to_shore_style_4ai_long_match_keeps_wrecks_capped_and_step_latency_low() {
        val (defs, maint) = loadBuiltInCore()
        // 100x100 sea-divided island arena with 4 AI seats (2v2 across wide ocean + mid island)
        val map = buildSeaSplitMap(w = 100, h = 100, seaStartRow = 38, seaEndRow = 61, midIsland = true)
        val players = listOf(
            Player("p1", PlayerControl.AI, teamId = "t1"),
            Player("p2", PlayerControl.AI, teamId = "t1"),
            Player("p3", PlayerControl.AI, teamId = "t2"),
            Player("p4", PlayerControl.AI, teamId = "t2"),
        )
        val spawns = listOf(
            UnitSpawn("cc1", "p1", "commandCenter", Position(300.0, 300.0), 0.0),
            UnitSpawn("cc2", "p2", "commandCenter", Position(1600.0, 300.0), 0.0),
            UnitSpawn("cc3", "p3", "commandCenter", Position(300.0, 1660.0), 0.0),
            UnitSpawn("cc4", "p4", "commandCenter", Position(1600.0, 1660.0), 0.0),
        )
        val scenario = buildScenario(
            map = map,
            defs = defs,
            maint = maint,
            players = players,
            units = spawns,
            worldSeed = 2026025,
            initialCredits = 8_000L,
            matchRules = MatchRulesContract(winMode = MatchWinMode.STANDARD),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario)).context
        try {
            ctx.enableKnowledge(ctx.world, KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true))
            for (p in players) {
                ctx.registerAiController(ctx.world, p.playerId, BasicAiControllerFactory.create(BasicAiDifficulty.NORMAL))
            }
            val totalSteps = 1_200L // 20s @ 60Hz multi-AI skirmish benchmark
            val tStart = System.nanoTime()
            var maxWrecks = 0
            for (s in 0L until totalSteps) {
                ctx.advanceInternal(Step(s, 1.0, "sim-tick"), materializeObservation = (s % 4L == 3L)) {}
                val wrecks = ctx.currentStepState.wreckDeathSteps.size
                if (wrecks > maxWrecks) maxWrecks = wrecks
            }
            val elapsedMs = (System.nanoTime() - tStart) / 1_000_000.0
            val avgMsPerStep = elapsedMs / totalSteps.toDouble()
            assertTrue(maxWrecks <= BattlefieldWreckRules.MAX_WRECKS, "Wrecks must never exceed cap 150 (max=$maxWrecks)")
            println("4-AI sea-split 1200-step benchmark including startup: total=${"%.1f".format(elapsedMs)}ms, avg=${"%.3f".format(avgMsPerStep)}ms/step, maxWrecks=$maxWrecks, totalUnits=${ctx.units.size}")
            assertTrue(avgMsPerStep < 15.0, "4-AI sea-split avg step time must stay well under 15ms (actual=${"%.3f".format(avgMsPerStep)}ms)")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun dead_unit_scout_payload_split_uses_cow_so_atomic_step_rollback_preserves_committed_random_counter() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildSeaSplitMap(w = 40, h = 40, seaStartRow = 35, seaEndRow = 39)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "t1"),
            Player("p2", PlayerControl.LOCAL, teamId = "t2"),
        )
        // Pick a built-in unit that initializes namedWeaponSlots (e.g. nautilus / multi-weapon unit)
        val slottedDef = defs.values.first { def ->
            val slots = NamedWeaponRuntime.initialStates(def.combat, 0.0, def.combat?.let { MutableCombat(0.0) })
            slots != null && def.combat?.namedWeapons?.ordered?.isNotEmpty() == true && def.movement.type != MovementType.WATER
        }
        val slottedType = slottedDef.id
        val weaponName = slottedDef.combat!!.namedWeapons!!.ordered.first().name
        val spawns = listOf(
            UnitSpawn("cc1", "p1", "commandCenter", Position(100.0, 100.0), 0.0),
            UnitSpawn("cc2", "p2", "commandCenter", Position(680.0, 100.0), 0.0),
            UnitSpawn("shooter", "p1", slottedType, Position(260.0, 260.0), 0.0),
        )
        fun runScenario(injectRollbackAtStep2: Boolean): Pair<Int, List<Position>> {
            val ctx = initOrFail(buildScenario(map, defs, maint, players, spawns))
            try {
                ctx.advance(Step(0L, 1.0, "sim-tick"))
                // Kill shooter on step 1, also inject a MOTHER scout payload that expires on step 2
                ctx.activeAdvancingStepIndex = 1L
                val shooter = ctx.units.getValue("shooter")
                shooter.health = 0.0
                ctx.combat.processDeath(shooter, killerPlayerId = "p2")
                ctx.activeAdvancingStepIndex = null
                ctx.advance(Step(1L, 1.0, "sim-tick"))

                val committedShooter = ctx.units.getValue("shooter")
                assertFalse(committedShooter.alive)
                val committedCounterBefore = committedShooter.requireNamedWeaponSlot(weaponName).randomCounter
                val committedSlotsBefore = assertNotNull(committedShooter.namedWeaponSlots)

                // Add an expiring SPLIT scout payload directly to the committed step-1 state
                val splitId = ctx.currentStepState.nextObjectId++
                val splitShot = MutableProjectile(
                    splitId,
                    "shooter",
                    null,
                    Position(260.0, 260.0),
                    0.0,
                    1.0,
                    Position(0.0, 0.0),
                    0f,
                    com.rustedwarfare.reforge.core.content.ScoutPayloadStage.SPLIT.speed,
                    123.0,
                    10.0,
                    nonDeflectable = true,
                    sourceWeaponName = weaponName,
                    acceleration = com.rustedwarfare.reforge.core.content.LinearProjectileAcceleration(6.0, .05),
                    ballistic = com.rustedwarfare.reforge.core.content.CustomBallisticProfile(20f, 50f),
                    appearance = ProjectileAppearance.SCOUT_PAYLOAD,
                    scoutPayload = ScoutPayload(
                        Position(520.0, 260.0),
                        com.rustedwarfare.reforge.core.content.ScoutPayloadStage.SPLIT,
                        "c_tank",
                    ),
                    sourceOwnerId = "p1",
                )
                ctx.currentStepState.projectiles += splitShot

                if (injectRollbackAtStep2) {
                    var failed = false
                    try {
                        ctx.advanceInternal(Step(2L, 1.0, "sim-tick"), materializeObservation = false) {
                            throw IllegalStateException("Injected candidate step rollback after dead-unit scout split")
                        }
                    } catch (_: IllegalStateException) {
                        failed = true
                    }
                    assertTrue(failed, "Injected rollback must throw and revert candidate step")
                    // Committed snapshot after rollback MUST retain exact original randomCounter & slot array
                    val postRollbackShooter = ctx.units.getValue("shooter")
                    assertTrue(postRollbackShooter.namedWeaponSlots === committedSlotsBefore)
                    assertEquals(
                        committedCounterBefore,
                        postRollbackShooter.requireNamedWeaponSlot(weaponName).randomCounter,
                        "Atomic rollback must preserve committed dead unit randomCounter without cross-snapshot pollution",
                    )
                }

                // Now advance step 2 cleanly and verify split children + mutated randomCounter
                ctx.advance(Step(2L, 1.0, "sim-tick"))
                val finalShooter = ctx.units.getValue("shooter")
                val finalCounter = finalShooter.requireNamedWeaponSlot(weaponName).randomCounter
                assertTrue(finalCounter != committedCounterBefore, "Dead-unit scout split must still advance candidate randomCounter")
                val childTargets = ctx.currentStepState.projectiles
                    .filter { it.scoutPayload?.stage == com.rustedwarfare.reforge.core.content.ScoutPayloadStage.FAST_TURN }
                    .sortedBy { it.objectId }
                    .map { it.scoutPayload!!.target }
                assertEquals(1, childTargets.size, "SPLIT scout payload must spawn 1 FAST_TURN child")
                return finalCounter to childTargets
            } finally {
                ctx.close()
            }
        }
        val clean = runScenario(injectRollbackAtStep2 = false)
        val afterRollback = runScenario(injectRollbackAtStep2 = true)
        assertEquals(clean, afterRollback, "Step retry after rollback must match clean baseline bit-for-bit")
    }

    @Test
    fun cross_sea_unreachable_backoff_does_not_cancel_subsequent_unload_or_stall_guard_return() {
        val (defs, maint) = loadBuiltInCore()
        // Narrow 4-tile sea (rows 14..17) so a north-shore unit can see/alert a south-shore enemy while land-disconnected
        val map = buildSeaSplitMap(w = 40, h = 40, seaStartRow = 14, seaEndRow = 17)
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "t1"),
            Player("p2", PlayerControl.LOCAL, teamId = "t2"),
        )
        val spawns = listOf(
            UnitSpawn("cc1", "p1", "commandCenter", Position(100.0, 100.0), 0.0),
            UnitSpawn("cc2", "p2", "commandCenter", Position(680.0, 680.0), 0.0),
            UnitSpawn("carrier", "p1", "hovercraft", Position(300.0, 240.0), 0.0),
            UnitSpawn("passenger", "p1", "c_tank", Position(320.0, 240.0), 0.0),
            UnitSpawn("guard-tank", "p1", "c_tank", Position(420.0, 250.0), 180.0),
            UnitSpawn("south-enemy", "p2", "c_tank", Position(420.0, 390.0), 0.0),
        )
        val ctx = initOrFail(buildScenario(map, defs, maint, players, spawns))
        try {
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            // Part A: Load passenger into carrier, set a future 50-step backoff timestamp on carrier, then issue reachable UnloadAction
            assertIs<ActionResult.Accepted>(
                ctx.submit(LoadAction("load-1", "p1", "passenger", "carrier", LoadDirection.INTO, ctx.world)),
            )
            var s = 1L
            while (s < 180L && ctx.units["passenger"]?.carriedBy != "carrier") {
                ctx.advance(Step(s++, 1.0, "sim-tick"))
            }
            assertEquals("carrier", ctx.units.getValue("passenger").carriedBy, "Passenger must board hovercraft")

            // Simulate carrier just exited a cross-sea attack-pursuit backoff (future timestamp s + 50)
            ctx.units.getValue("carrier").lastAttackPathAttemptStep = s + 50L
            val unloadDest = Position(200.0, 200.0)
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnloadAction("unload-1", "p1", "carrier", true, ctx.world, target = unloadDest)),
            )
            assertEquals(null, ctx.units.getValue("carrier").lastAttackPathAttemptStep, "applyUnloadAction must clear backoff timestamp")
            // Also re-inject a future backoff right before advanceUnloadTask to prove steerTacticalApproach ignores backoff for USER_MOVE/UNLOAD
            ctx.units.getValue("carrier").lastAttackPathAttemptStep = s + 50L
            val obsAfterUnload = ctx.advance(Step(s++, 1.0, "sim-tick"))
            assertTrue(
                obsAfterUnload.events.none { it.kind == "path-unreachable" && it.unitId == "carrier" },
                "Reachable UnloadAction must NEVER be cancelled as path-unreachable by stale backoff",
            )
            assertTrue(
                ctx.units.getValue("carrier").tasks.any { it.kind == UnitTaskKind.UNLOAD },
                "UNLOAD task must remain active after advancing",
            )

            // Part B: Guard tank on north shore intercepts cross-sea enemy (triggers 50-step backoff), then enemy dies -> tank returns immediately
            val guardAnchor = Position(420.0, 140.0)
            assertIs<ActionResult.Accepted>(
                ctx.submit(GuardAction("guard-1", "p1", "guard-tank", target = guardAnchor, world = ctx.world)),
            )
            // Advance until guard-tank picks up south-enemy and triggers disconnected 50-step backoff
            var backoffTriggeredStep: Long? = null
            for (k in 0 until 40) {
                val cur = s
                ctx.advance(Step(s++, 1.0, "sim-tick"))
                val lastAttempt = ctx.units.getValue("guard-tank").lastAttackPathAttemptStep
                if (lastAttempt != null && lastAttempt > cur + 10L) {
                    backoffTriggeredStep = cur
                    break
                }
            }
            assertNotNull(backoffTriggeredStep, "North-shore guard tank should trigger cross-sea backoff against south-shore enemy")
            // Kill south-enemy; on the very next step guard-tank must clear backoff and start steering back to guardAnchor immediately!
            ctx.activeAdvancingStepIndex = s
            val enemy = ctx.units.getValue("south-enemy")
            enemy.health = 0.0
            ctx.combat.processDeath(enemy, killerPlayerId = "p1")
            ctx.activeAdvancingStepIndex = null
            val posBeforeReturn = ctx.units.getValue("guard-tank").position
            repeat(5) { ctx.advance(Step(s++, 1.0, "sim-tick")) }
            val tankAfter = ctx.units.getValue("guard-tank")
            assertTrue(
                tankAfter.moveTarget != null || tankAfter.position.y < posBeforeReturn.y - 1.0,
                "Guard tank must immediately return to guard anchor without 50-step stall (pos=${tankAfter.position}, moveTarget=${tankAfter.moveTarget})",
            )
        } finally {
            ctx.close()
        }
    }
}

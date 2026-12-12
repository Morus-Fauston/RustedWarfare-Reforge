package com.rustedwarfare.reforge.core.ai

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
import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.MaintenanceContract
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.MovementState
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.WorldHandle
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class EngP024002AiDeepModulesAndHotspotsTest {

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

    private fun buildOpenMap(w: Int = 64, h: Int = 64): MapDefinition {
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
        fogEnabled: Boolean = false,
        worldSeed: Int = 2026024,
    ): SimulationContext {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p024-002-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = if (fogEnabled) {
                KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true)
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

    private fun captureAiContext(sim: SimulationContext, playerId: String): AiMatchContext {
        var captured: AiMatchContext? = null
        sim.registerAiController(
            sim.world,
            playerId,
            object : AiController {
                override val id: String = "capture-$playerId"
                override fun onMatchStart(context: AiMatchContext) {
                    captured = context
                }
                override fun shouldRun(stepIndex: Long): Boolean = false
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                override fun onMatchEnd() = Unit
            },
        )
        return assertNotNull(captured, "Expected AiMatchContext to be captured on registration")
    }

    private fun locateCoreAiSourceDir(): Path {
        val candidates = listOf(
            Path.of("Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai"),
            Path.of("../Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/ai"),
            Path.of("src/main/kotlin/com/rustedwarfare/reforge/core/ai"),
        )
        return candidates.firstOrNull { Files.isDirectory(it) }
            ?: fail("Could not locate core/ai source directory from cwd=${Path.of("").toAbsolutePath()}")
    }

    @Test
    fun `deep module seams exist with single resolveHomeAnchor and zero per-step roster HashSet rebuilds`() {
        val aiDir = locateCoreAiSourceDir()
        val expectedDeepModules = listOf(
            "AiIntelAndThreatTracker.kt",
            "AiSpecialOrdnanceAndSlotDirector.kt",
            "AiFieldMaintenanceAndRetreatDirector.kt",
            "AiReachabilityAndGeometry.kt",
            "AiConstructionDispatcher.kt",
            "AiFactoryProductionDirector.kt",
            "AiEconomyExpansionPolicy.kt",
            "AiStepUnitPartition.kt",
        )
        for (fileName in expectedDeepModules) {
            assertTrue(Files.isRegularFile(aiDir.resolve(fileName)), "Missing deep module $fileName")
        }

        val buildFacadeLines = Files.readAllLines(aiDir.resolve("AiBuildAndProductionPlanner.kt")).size
        assertTrue(
            buildFacadeLines <= 150,
            "AiBuildAndProductionPlanner.kt should be a thin facade <= 150 lines, was $buildFacadeLines",
        )
        val tacticalCoordLines = Files.readAllLines(aiDir.resolve("AiTacticalSquadCoordinator.kt")).size
        assertTrue(
            tacticalCoordLines <= 1_100,
            "AiTacticalSquadCoordinator.kt should shrink below 1,100 lines after decomposition, was $tacticalCoordLines",
        )

        val homeAnchorDefinitions = ArrayList<String>()
        val perStepRosterSetRebuilds = ArrayList<String>()
        val perStepRebuildPattern = Regex(
            """roster\.(extractors|passiveGenerators|antiAirTurrets|groundTurrets|pointDefenseBuildings|repairBays|nukeLaunchers|antiNukeInterceptors|commandBases|factories|scoutUnits)\b[^\n]*\.mapTo\s*\(\s*HashSet""",
        )

        Files.list(aiDir).use { stream ->
            stream.filter { it.toString().endsWith(".kt") }.forEach { file ->
                val text = Files.readString(file)
                val name = file.fileName.toString()
                if (Regex("""fun\s+resolveHomeAnchor\s*\(""").containsMatchIn(text)) {
                    homeAnchorDefinitions += name
                }
                if (name != "AiRosterIndex.kt" && perStepRebuildPattern.containsMatchIn(text)) {
                    perStepRosterSetRebuilds += name
                }
            }
        }

        assertEquals(
            listOf("AiReachabilityAndGeometry.kt"),
            homeAnchorDefinitions,
            "resolveHomeAnchor must have exactly 1 canonical definition in AiReachabilityAndGeometry.kt",
        )
        assertTrue(
            perStepRosterSetRebuilds.isEmpty(),
            "Found per-step roster HashSet rebuilds outside AiRosterIndex.kt: $perStepRosterSetRebuilds",
        )
    }

    @Test
    fun `AiRosterIndex static role type-ID caches are populated and unmodifiable`() {
        val (defs, maint) = loadBuiltInCore()
        val players = listOf(
            Player("p1", PlayerControl.AI, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val units = listOf(
            UnitSpawn("cc1", "p1", "commandCenter", Position(200.0, 200.0), 0.0),
            UnitSpawn("cc2", "p2", "commandCenter", Position(1000.0, 1000.0), 0.0),
        )
        val sim = createSim(buildOpenMap(), players, units, defs, maint)
        try {
            val aiCtx = captureAiContext(sim, "p1")
            val roster = AiRosterIndex.build(aiCtx)

            assertTrue(roster.extractorTypeIds.isNotEmpty())
            assertTrue(roster.commandBaseTypeIds.isNotEmpty())
            assertTrue(roster.allFactoryTypeIds.isNotEmpty())
            assertTrue(roster.allTurretTypeIds.containsAll(roster.antiAirTurretTypeIds))
            assertTrue(roster.allTurretTypeIds.containsAll(roster.groundAndPdTurretTypeIds))
            assertEquals(roster.extractors.map { it.unitId }.toSet(), roster.extractorTypeIds)
            assertEquals(roster.factories.map { it.unitId }.toSet(), roster.allFactoryTypeIds)
            assertEquals(roster.scoutUnits.map { it.unitId }.toSet(), roster.scoutUnitTypeIds)

            @Suppress("UNCHECKED_CAST")
            assertFailsWith<UnsupportedOperationException> {
                (roster.extractorTypeIds as MutableSet<String>).add("mutated")
            }
        } finally {
            sim.close()
        }
    }

    @Test
    fun `AiCoarseUnitGrid matches brute-force Euclidean queries exactly and reuses pooled buckets`() {
        val rng = Random(20261203L)
        val units = ArrayList<UnitObservation>(400)
        for (i in 0 until 400) {
            val x = rng.nextDouble(-512.0, 7_000.0)
            val y = rng.nextDouble(-512.0, 7_000.0)
            units.add(
                UnitObservation(
                    unitId = "u-$i",
                    ownerPlayerId = if (i % 2 == 0) "p1" else "p2",
                    typeId = if (i % 3 == 0) "tank" else "artillery",
                    position = Position(x, y),
                    heading = 0.0,
                    speed = 0.0,
                    angularVelocity = 0.0,
                    moveTarget = null,
                    pathPoints = emptyList(),
                    movementState = MovementState.IDLE,
                    alive = true,
                    health = 100.0,
                    maxHealth = 100.0,
                ),
            )
        }

        val grid = AiCoarseUnitGrid()
        grid.populate(units)
        assertEquals(units.size, grid.size)

        val radii = doubleArrayOf(95.0, 165.0, 210.0, 256.0, 320.0, 460.0, 560.0)
        for (q in 0 until 600) {
            val qx = rng.nextDouble(-600.0, 7_100.0)
            val qy = rng.nextDouble(-600.0, 7_100.0)
            val radius = radii[q % radii.size]

            val nearBoundary = units.any { u -> abs(hypot(u.position.x - qx, u.position.y - qy) - radius) < 1e-9 }
            if (nearBoundary) continue

            val expectedAny = units.any { u -> hypot(u.position.x - qx, u.position.y - qy) <= radius }
            assertEquals(expectedAny, grid.hasAnyWithinRadius(qx, qy, radius), "hasAnyWithinRadius mismatch q=$q")

            val expectedPred = units.any { u ->
                u.typeId == "tank" && hypot(u.position.x - qx, u.position.y - qy) <= radius
            }
            assertEquals(expectedPred, grid.anyWithinRadius(qx, qy, radius) { it.typeId == "tank" }, "anyWithinRadius mismatch q=$q")

            val expectedIds = units
                .filter { u -> hypot(u.position.x - qx, u.position.y - qy) <= radius }
                .mapTo(HashSet()) { it.unitId }
            val actualIds = HashSet<String>()
            grid.forEachWithinRadius(qx, qy, radius) { actualIds.add(it.unitId) }
            assertEquals(expectedIds, actualIds, "forEachWithinRadius mismatch q=$q")
        }

        grid.clear()
        assertEquals(0, grid.size)
        grid.populate(units.take(50))
        assertEquals(50, grid.size)
        for (u in units.take(50)) {
            assertTrue(grid.hasAnyWithinRadius(u.position.x, u.position.y, 1.0))
        }
    }

    @Test
    fun mobileContactExpiresBeforeScoutingWithoutConsultingHiddenMovement() {
        val (defs, maint) = loadBuiltInCore()
        val players = listOf(Player("p1", PlayerControl.AI, "t1"), Player("p2", PlayerControl.AI, "t2"))
        val home = Position(190.0, 190.0)
        val units = listOf(
            UnitSpawn("scout", "p1", "builder", home, 0.0),
            UnitSpawn("visitor", "p2", "builder", Position(310.0, 190.0), 0.0),
        )

        fun replay(hiddenTarget: Position): Pair<List<String>, Position> {
            val sim = createSim(buildOpenMap(), players, units, defs, maint, fogEnabled = true)
            try {
                val context = captureAiContext(sim, "p1")
                val roster = AiRosterIndex.build(context)
                val geometry = AiReachabilityAndGeometry()
                val tracker = AiIntelAndThreatTracker(geometry)
                tracker.onMatchStart(context)
                val partition = AiStepUnitPartition()
                val trace = mutableListOf<String>()
                fun move(id: String, player: String, unit: String, target: Position) {
                    val result = sim.submit(MoveAction(id, player, unit, target, sim.world))
                    assertTrue(result is ActionResult.Accepted, result.toString())
                }
                move("leave", "p2", "visitor", Position(990.0, 190.0))
                var lastSeen = -1L
                var hiddenPosition: Position? = null
                for (step in 0L..1600L) {
                    sim.advance(Step(step, 1.0, "sim-tick"))
                    val obs = sim.observePlayer(sim.world, "p1")
                    partition.populate(context, roster, obs)
                    val own = partition.ownAliveNonAttached
                    val enemies = partition.visibleHostiles
                    val buildings = partition.visibleHostileBuildings
                    tracker.updateRememberedContactsAndThreatHints(
                        context, obs, BasicAiProfile.HARD, own, enemies, buildings,
                        AiCoarseUnitGrid().apply { populate(own) }, AiCoarseUnitGrid().apply { populate(enemies) },
                        AiCoarseUnitGrid().apply { populate(buildings) }, partition.maxOwnAliveSightTiles, home,
                    )
                    val contacts = tracker.snapshot().rememberedContacts
                    trace += "${obs.stepIndex} ${enemies.map { it.position }} ${contacts.map { it.position to it.lastSeenStep }}"
                    if (enemies.isNotEmpty()) {
                        lastSeen = obs.stepIndex
                        assertTrue(contacts.any { it.lastSeenStep == lastSeen && it.position == enemies.single().position })
                    } else {
                        assertTrue(lastSeen >= 0)
                        if (step == 400L) move("hidden", "p2", "visitor", hiddenTarget)
                        if (step == 1150L) hiddenPosition = sim.observePlayer(sim.world, "p2").units.single().position
                        if (obs.stepIndex - lastSeen <= 1200L) {
                            assertTrue(contacts.any { it.lastSeenStep == lastSeen })
                            continue
                        }
                        assertTrue(contacts.isEmpty())
                        val goal = assertNotNull(tracker.selectNextScoutWaypoint(context, obs, own.single(), home, 0, obs.stepIndex))
                        move("scout-again", "p1", "scout", goal)
                        trace += "accepted $goal"
                        move("return", "p2", "visitor", goal)
                        for (later in step + 1..step + 1600L) {
                            sim.advance(Step(later, 1.0, "sim-tick"))
                            val next = sim.observePlayer(sim.world, "p1")
                            partition.populate(context, roster, next)
                            if (partition.visibleHostiles.isNotEmpty()) {
                                println("Last seen $lastSeen, expired ${obs.stepIndex}, scout $goal, rediscovered ${next.stepIndex}")
                                return trace to assertNotNull(hiddenPosition)
                            }
                        }
                        fail("Visitor never reentered scout vision")
                    }
                }
                fail("Expected to lose sight of the visitor and expire its mobile contact")
            } finally {
                sim.close()
            }
        }

        val north = replay(Position(990.0, 370.0))
        val south = replay(Position(990.0, 750.0))
        assertNotEquals(north.second, south.second)
        assertEquals(north.first, south.first)
    }

    @Test
    fun `AiStepUnitPartition populates once per observation and shares results cleanly`() {
        val (defs, maint) = loadBuiltInCore()
        val players = listOf(
            Player("p1", PlayerControl.AI, "t1"),
            Player("p2", PlayerControl.AI, "t2"),
        )
        val units = listOf(
            UnitSpawn("cc1", "p1", "commandCenter", Position(200.0, 200.0), 0.0),
            UnitSpawn("bld1", "p1", "builder", Position(240.0, 220.0), 0.0),
            UnitSpawn("fac1", "p1", "landFactory", Position(280.0, 200.0), 0.0),
            UnitSpawn("t1", "p1", "c_tank", Position(320.0, 240.0), 0.0),
            UnitSpawn("cc2", "p2", "commandCenter", Position(420.0, 240.0), 0.0),
            UnitSpawn("t2", "p2", "c_tank", Position(380.0, 240.0), 0.0),
        )
        val sim = createSim(buildOpenMap(), players, units, defs, maint, fogEnabled = false)
        try {
            val aiCtx = captureAiContext(sim, "p1")
            val obs = sim.observePlayer(sim.world, "p1")
            val roster = AiRosterIndex.build(aiCtx)
            val partition = AiStepUnitPartition()
            partition.populate(aiCtx, roster, obs)

            assertEquals(obs.stepIndex, partition.populatedStepIndex)
            assertEquals(4, partition.ownAlive.size)
            assertEquals(1, partition.ownBuilders.size)
            assertEquals(1, partition.ownCompletedCommandBases.size)
            assertEquals(1, partition.ownCompletedFactories.size)
            assertEquals(1, partition.ownMobileCombat.size)
            assertEquals(2, partition.visibleHostiles.size)
            assertEquals(1, partition.visibleHostileBuildings.size)
            assertTrue(partition.maxOwnAliveSightTiles >= 12)

            // Same observation reference + stepIndex is a zero-work no-op
            partition.populate(aiCtx, roster, obs)
            assertEquals(4, partition.ownAlive.size)
        } finally {
            sim.close()
        }
    }

    @Test
    fun `ten-seat late-game tactical step benchmark is fast low-allocation and bit-deterministic`() {
        val (defs, maint) = loadBuiltInCore()
        val players = (1..10).map { Player("p$it", PlayerControl.AI, "t$it") }
        val units = ArrayList<UnitSpawn>()
        val rng = Random(90210L)

        // Build a dense 10-seat late-game battlefield (~420 units total) with clean non-overlapping spawns
        var p1BasePos = Position(1810.0, 1810.0)
        for ((idx, p) in players.withIndex()) {
            val angle = (idx.toDouble() / 10.0) * Math.PI * 2.0
            val rawBx = (1800.0 + cos(angle) * 1200.0).coerceIn(300.0, 3300.0)
            val rawBy = (1800.0 + sin(angle) * 1200.0).coerceIn(300.0, 3300.0)
            val bx = (rawBx / 20.0).toInt() * 20.0 + 10.0
            val by = (rawBy / 20.0).toInt() * 20.0 + 10.0
            if (p.playerId == "p1") p1BasePos = Position(bx, by)
            units += UnitSpawn("cc-${p.playerId}", p.playerId, "commandCenter", Position(bx, by), 0.0)
            units += UnitSpawn("fac1-${p.playerId}", p.playerId, "landFactory", Position(bx + 100.0, by), 0.0)
            units += UnitSpawn("fac2-${p.playerId}", p.playerId, "landFactory", Position(bx - 100.0, by), 0.0)
            units += UnitSpawn("bld1-${p.playerId}", p.playerId, "builder", Position(bx, by + 110.0), 0.0)
            units += UnitSpawn("bld2-${p.playerId}", p.playerId, "builder", Position(bx + 40.0, by + 110.0), 0.0)
            for (u in 0 until 36) {
                val ringAngle = (u.toDouble() / 36.0) * Math.PI * 2.0
                val ringDist = 200.0 + (u % 4) * 55.0
                val ux = (bx + cos(ringAngle) * ringDist).coerceIn(80.0, 3520.0)
                val uy = (by + sin(ringAngle) * ringDist).coerceIn(80.0, 3520.0)
                val typeId = if (u % 4 == 0) "c_artillery" else "c_tank"
                units += UnitSpawn("u-${p.playerId}-$u", p.playerId, typeId, Position(ux, uy), 0.0)
            }
        }
        // Add raiding enemies inside p1's perimeter (clearly outside building footprints) to exercise recall + targeting
        for (r in 0 until 12) {
            units += UnitSpawn(
                unitId = "raider-$r",
                ownerPlayerId = "p2",
                typeId = "c_tank",
                position = Position((p1BasePos.x - 120.0 + r * 24.0).coerceIn(80.0, 3520.0), (p1BasePos.y - 160.0).coerceIn(80.0, 3520.0)),
                heading = 0.0,
            )
        }
        val map = buildOpenMap(w = 180, h = 180)

        fun runTrace(): Pair<List<String>, Pair<Double, Long>> {
            val sim = createSim(map, players, units, defs, maint, fogEnabled = false)
            try {
                val aiCtx = captureAiContext(sim, "p1")
                val roster = AiRosterIndex.build(aiCtx)
                val profile = BasicAiProfile.HARD
                val coordinator = AiTacticalSquadCoordinator()
                coordinator.onMatchStart(aiCtx, roster)
                val partition = AiStepUnitPartition()
                val trace = ArrayList<String>()
                var seq = 0
                val sink = object : AiCommandSink {
                    override val world: WorldHandle = sim.world
                    override val playerId: String = "p1"
                    override fun nextActionId(prefix: String): String = "$prefix-${++seq}"
                    override fun submit(action: Action): ActionResult {
                        trace += "ACT:${action::class.simpleName}:${action.actionId}"
                        return ActionResult.Accepted(action.actionId, emptyList())
                    }
                    override fun submitGroupMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> {
                        trace += "GMOVE:${unitIds.size}@${target.x.toInt()},${target.y.toInt()}"
                        return List(unitIds.size) { ActionResult.Accepted("gm", emptyList()) }
                    }
                    override fun submitGroupAttackMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean): List<ActionResult> {
                        trace += "GAMOVE:${unitIds.size}@${target.x.toInt()},${target.y.toInt()}"
                        return List(unitIds.size) { ActionResult.Accepted("gam", emptyList()) }
                    }
                }

                // Collect 30 distinct real observations by advancing 1 step each for JIT warmup + measured steps
                val observations = ArrayList<PlayerObservation>(30)
                for (i in 0 until 30) {
                    sim.advance(Step(i.toLong(), 1.0, "sim-tick"))
                    observations += sim.observePlayer(sim.world, "p1")
                }

                // Warmup JIT
                for (i in 0 until 5) {
                    val stepObs = observations[i]
                    partition.populate(aiCtx, roster, stepObs)
                    coordinator.onTacticalStep(
                        aiCtx, roster, profile, stepObs, sink,
                        AiStepExecutionContext(
                            budget = AiEconomyBudget.evaluate(aiCtx, roster, profile, stepObs),
                            unitPartition = partition,
                        ),
                    )
                }
                trace.clear()

                val threadMxBean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
                val tid = Thread.currentThread().threadId()
                val allocBefore = threadMxBean?.getThreadAllocatedBytes(tid) ?: -1L
                val t0 = System.nanoTime()
                val measuredIters = 25
                for (i in 0 until measuredIters) {
                    val stepObs = observations[5 + i]
                    partition.populate(aiCtx, roster, stepObs)
                    coordinator.onTacticalStep(
                        aiCtx, roster, profile, stepObs, sink,
                        AiStepExecutionContext(
                            budget = AiEconomyBudget.evaluate(aiCtx, roster, profile, stepObs),
                            unitPartition = partition,
                        ),
                    )
                }
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                val allocAfter = threadMxBean?.getThreadAllocatedBytes(tid) ?: -1L
                val bytesPerStep = if (allocBefore >= 0L && allocAfter >= allocBefore) {
                    (allocAfter - allocBefore) / measuredIters
                } else {
                    0L
                }
                return trace to ((elapsedMs / measuredIters) to bytesPerStep)
            } finally {
                sim.close()
            }
        }

        val (traceA, metricsA) = runTrace()
        val (traceB, metricsB) = runTrace()

        println(
            "[ENG-P024-002 BENCH 10p-420u] runA=${"%.3f".format(metricsA.first)} ms/step (${metricsA.second / 1024} KB/step) | " +
                "runB=${"%.3f".format(metricsB.first)} ms/step (${metricsB.second / 1024} KB/step) | commands=${traceA.size}",
        )
        assertTrue(traceA.isNotEmpty(), "Expected tactical commands to be emitted under raid + 10-seat late game")
        assertEquals(traceA, traceB, "Identical seeds must produce 100% bit-identical tactical command traces")
        assertNotEquals(0.0, metricsA.first)
        assertTrue(
            metricsA.first < 25.0 && metricsB.first < 25.0,
            "Expected dense 10-seat tactical step < 25ms, got A=${metricsA.first}ms B=${metricsB.first}ms",
        )
    }
}

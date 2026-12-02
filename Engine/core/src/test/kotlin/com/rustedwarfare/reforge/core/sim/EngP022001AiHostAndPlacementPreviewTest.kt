package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.UnitSkillPolicy
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.*

class EngP022001AiHostAndPlacementPreviewTest {

    private fun resolveEngineRoot(): Path {
        val repoRoot = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { Files.isDirectory(it.resolve("Engine/core/src/main/kotlin")) }
            ?: error("Could not locate Engine root from ${Path.of("").toAbsolutePath()}")
        return repoRoot.resolve("Engine")
    }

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
        w: Int = 50,
        h: Int = 50,
        resourcePools: Set<Pair<Int, Int>> = emptySet(),
        waterCells: Set<Pair<Int, Int>> = emptySet(),
        cliffCells: Set<Pair<Int, Int>> = emptySet(),
        buildingBlockedCells: Set<Pair<Int, Int>> = emptySet(),
        triggerProperties: Map<String, String> = emptyMap(),
        mapProperties: Map<String, String> = emptyMap(),
    ): MapDefinition {
        val cellCount = w * h
        val landBlocked = BooleanArray(cellCount) { idx ->
            val c = idx % w
            val r = idx / w
            (c to r) in waterCells || (c to r) in cliffCells
        }
        val waterBlocked = BooleanArray(cellCount) { idx ->
            val c = idx % w
            val r = idx / w
            (c to r) !in waterCells
        }
        val hoverBlocked = BooleanArray(cellCount) { idx ->
            val c = idx % w
            val r = idx / w
            (c to r) in cliffCells
        }
        val overCliffBlocked = BooleanArray(cellCount) { idx ->
            val c = idx % w
            val r = idx / w
            (c to r) in waterCells
        }
        val overCliffWaterBlocked = BooleanArray(cellCount) { false }
        val poolFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in resourcePools }
        val bldBlocked = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in buildingBlockedCells }
        val waterFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in waterCells }
        val cliffFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in cliffCells }
        val dummyTileSet = TileSetDefinition(1, "test", 20, 20, Path.of("dummy.png"), emptySet())
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = IntArray(cellCount) { 1 },
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, hoverBlocked),
            overCliffBlockingOverride = BlockingGrid(w, h, overCliffBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, overCliffWaterBlocked),
            resourcePoolsOverride = poolFlags,
            buildingBlockedOverride = bldBlocked,
            waterCellsOverride = waterFlags,
            nativeLiquidCellsOverride = waterFlags,
            cliffCellsOverride = cliffFlags,
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = triggerProperties),
            mapProperties = mapProperties,
        )
    }

    private fun buildScene(
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract,
        worldSeed: Int = 4242,
        nukesEnabled: Boolean = true,
        rules: KnowledgeRules? = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
        matchRules: MatchRulesContract? = MatchRulesContract(MatchWinMode.STANDARD, 1.5f),
        balances: Map<String, Long> = players.associate { it.playerId to 10_000L },
    ): Scenario {
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = "eng-p022-001-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = rules,
            combatContract = CombatContract(worldSeed, -1, objIds, (units.size + 10).toLong()),
            economyContract = EconomyContract(balances),
            maintenanceContract = maintenance,
            nukesEnabled = nukesEnabled,
            matchRulesContract = matchRules,
        )
    }

    private fun openChecked(scene: Scenario): SimulationContext =
        when (val res = SimulationContext.initialize(scene)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario rejected: ${res.error.code} - ${res.error.message}")
        }

    @Test
    fun `public Engine source tree contains zero forbidden future-AI architecture tokens`() {
        val engineRoot = resolveEngineRoot()
        val forbiddenTokens = listOf(
            "StrategyVector",
            "DirectorDirective",
            "publishDirectorDirective",
            "MacroTelemetry",
            "MacroTelemetrySnapshot",
            "overtRatio",
            "AI Architecture Plan",
            "PMNSD",
        )
        val pmnWord = Regex("\\bPMN\\b")
        val thisTestFile = "EngP022001AiHostAndPlacementPreviewTest.kt"

        val ktAndJavaFiles = Files.walk(engineRoot).use { stream ->
            stream.filter { p ->
                Files.isRegularFile(p) &&
                    !p.toString().replace('\\', '/').contains("/build/") &&
                    p.fileName.toString() != thisTestFile &&
                    (p.toString().endsWith(".kt") || p.toString().endsWith(".java"))
            }.toList()
        }
        assertTrue(ktAndJavaFiles.size >= 200, "Expected full Engine source scan, found ${ktAndJavaFiles.size} files")

        for (file in ktAndJavaFiles) {
            val content = Files.readString(file)
            for (token in forbiddenTokens) {
                assertFalse(
                    content.contains(token),
                    "Forbidden token '$token' found in ${engineRoot.relativize(file)}",
                )
            }
            assertFalse(
                pmnWord.containsMatchIn(content),
                "Forbidden token 'PMN' found in ${engineRoot.relativize(file)}",
            )
        }
    }

    @Test
    fun `AiCommandSink submitGroupMove and submitGroupAttackMove enforce seat ownership and drive shared flow-field group moves`() {
        val (defs, maint) = loadBuiltInCore()
        val map = buildMap(w = 50, h = 50)
        val scene = buildScene(
            map = map,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "A"),
                Player("p2", PlayerControl.AI, "B"),
            ),
            units = listOf(
                UnitSpawn("p1-cc", "p1", "commandCenter", Position(820.0, 820.0), 0.0),
                UnitSpawn("p1-guard", "p1", "c_tank", Position(620.0, 500.0), 180.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(120.0, 120.0), 0.0),
                UnitSpawn("p2-t1", "p2", "c_tank", Position(180.0, 240.0), 0.0),
                UnitSpawn("p2-t2", "p2", "c_tank", Position(220.0, 240.0), 0.0),
                UnitSpawn("p2-t3", "p2", "c_tank", Position(260.0, 240.0), 0.0),
            ),
            defs = defs,
            maintenance = maint,
            rules = null,
        )

        val ctx = openChecked(scene)
        try {
            var groupMoveResults: List<ActionResult> = emptyList()
            var spoofResults: List<ActionResult> = emptyList()
            var attackMoveResults: List<ActionResult> = emptyList()

            ctx.registerAiController(ctx.world, "p2", object : AiController {
                override val id: String = "group-move-probe"
                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                    if (observation.stepIndex == 0L) {
                        // Cross-seat unit ID in group move must be rejected while own unit succeeds
                        spoofResults = sink.submitGroupMove(
                            unitIds = listOf("p1-guard", "p2-t1"),
                            target = Position(340.0, 260.0),
                        )
                        groupMoveResults = sink.submitGroupMove(
                            unitIds = listOf("p2-t1", "p2-t2", "p2-t3"),
                            target = Position(360.0, 360.0),
                            cohortEscort = true,
                        )
                    } else if (observation.stepIndex == 45L) {
                        attackMoveResults = sink.submitGroupAttackMove(
                            unitIds = listOf("p2-t1", "p2-t2", "p2-t3"),
                            target = Position(680.0, 500.0),
                        )
                    }
                }
            })

            for (s in 0L until 480L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }

            assertEquals(2, spoofResults.size)
            val rejectedSpoof = assertIs<ActionResult.Rejected>(spoofResults[0])
            assertEquals("not-owner", rejectedSpoof.error.code)
            assertIs<ActionResult.Accepted>(spoofResults[1])

            assertEquals(3, groupMoveResults.size)
            groupMoveResults.forEach { assertIs<ActionResult.Accepted>(it) }

            assertEquals(3, attackMoveResults.size)
            attackMoveResults.forEach { assertIs<ActionResult.Accepted>(it) }

            val afterObs = ctx.observe()
            val movedTanks = listOf("p2-t1", "p2-t2", "p2-t3").map { id ->
                afterObs.units.single { it.unitId == id }
            }
            assertTrue(movedTanks.all { it.position.x > 360.0 }, "Group attack-move must advance squad toward target")
            val guardAfter = afterObs.units.firstOrNull { it.unitId == "p1-guard" }
            assertTrue(guardAfter == null || !guardAfter.alive || (guardAfter.health ?: 999.0) < 210.0, "Group attack-move must engage enemy guard along route")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `core fog-safe previewConstruction handles blockBuildings, resource pools, queued ghosts, and never leaks hidden enemy buildings`() {
        val (defs, maint) = loadBuiltInCore()
        val knownPool = 8 to 6        // (170, 130) inside p1 initial sight
        val blockedTile = 10 to 6     // (210, 130) inside p1 initial sight with blockBuildings = true
        val remoteExplored = 35 to 35 // (710, 710) scouted once, then scout retreats so p2 builds in fog!

        fun makeScene(withHiddenUnexploredEnemyFactory: Boolean): Scenario {
            val baseUnits = mutableListOf(
                UnitSpawn("p1-cc", "p1", "commandCenter", Position(110.0, 110.0), 0.0),
                UnitSpawn("p1-b1", "p1", "builder", Position(150.0, 190.0), 0.0),
                UnitSpawn("p1-scout", "p1", "scout", Position(690.0, 690.0), 0.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(910.0, 910.0), 0.0),
                UnitSpawn("p2-b1", "p2", "builder", Position(760.0, 760.0), 0.0),
            )
            if (withHiddenUnexploredEnemyFactory) {
                baseUnits += UnitSpawn("p2-hidden-fac", "p2", "landFactory", Position(850.0, 150.0), 0.0)
            }
            return buildScene(
                map = buildMap(
                    w = 50,
                    h = 50,
                    resourcePools = setOf(knownPool),
                    buildingBlockedCells = setOf(blockedTile),
                ),
                players = listOf(
                    Player("p1", PlayerControl.LOCAL, "A"),
                    Player("p2", PlayerControl.LOCAL, "B"),
                ),
                units = baseUnits,
                defs = defs,
                maintenance = maint,
                rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
            )
        }

        val ctxClean = openChecked(makeScene(withHiddenUnexploredEnemyFactory = false))
        val ctxHidden = openChecked(makeScene(withHiddenUnexploredEnemyFactory = true))
        try {
            val obs0 = ctxClean.observePlayer(ctxClean.world, "p1")
            val obs0Hidden = ctxHidden.observePlayer(ctxHidden.world, "p1")

            // 1. Unexplored site (850, 150) returns UNEXPLORED identically regardless of hidden enemy building
            val unexpClean = checkNotNull(obs0.previewConstruction("landFactory", Position(850.0, 150.0), defs))
            val unexpHidden = checkNotNull(obs0Hidden.previewConstruction("landFactory", Position(850.0, 150.0), defs))
            assertEquals(ConstructionPreviewState.UNEXPLORED, unexpClean.state)
            assertEquals(unexpClean, unexpHidden, "Unseen building in unexplored fog must never alter previewConstruction")

            // 2. Resource pool snapping & exclusivity
            assertEquals(
                ConstructionPreviewState.CLEAR,
                checkNotNull(obs0.previewConstruction("extractorT1", Position(170.0, 130.0), defs)).state,
            )
            assertEquals(
                ConstructionPreviewState.BLOCKED,
                checkNotNull(obs0.previewConstruction("c_turret_t1", Position(170.0, 130.0), defs)).state,
            )

            // 3. blockBuildings tile rejects ordinary buildings even on flat passable land
            assertTrue(obs0.isKnownBuildingBlocked(blockedTile.first, blockedTile.second))
            assertEquals(
                ConstructionPreviewState.BLOCKED,
                checkNotNull(obs0.previewConstruction("c_turret_t1", Position(210.0, 130.0), defs)).state,
            )

            // 4. Visible existing building blocks overlapping placement
            assertEquals(
                ConstructionPreviewState.BLOCKED,
                checkNotNull(obs0.previewConstruction("c_turret_t1", Position(110.0, 110.0), defs)).state,
            )

            // 5. Own queued build ghost blocks overlapping placement when checkQueuedSelfOverlap = true
            val clearTurretSite = Position(250.0, 250.0)
            assertEquals(
                ConstructionPreviewState.CLEAR,
                checkNotNull(obs0.previewConstruction("c_turret_t1", clearTurretSite, defs)).state,
            )
            assertIs<ActionResult.Accepted>(
                ctxClean.submit(MoveAction("m-hold", "p1", "p1-b1", Position(80.0, 250.0), ctxClean.world)),
            )
            assertIs<ActionResult.Accepted>(
                ctxClean.submit(
                    BuildAction(
                        "b-queued",
                        "p1",
                        "p1-b1",
                        "c_turret_t1",
                        clearTurretSite,
                        "1".repeat(32),
                        ctxClean.world,
                        append = true,
                    ),
                ),
            )
            val obsWithGhost = ctxClean.observePlayer(ctxClean.world, "p1")
            assertEquals(
                ConstructionPreviewState.BLOCKED,
                checkNotNull(obsWithGhost.previewConstruction("c_turret_t1", clearTurretSite, defs, checkQueuedSelfOverlap = true)).state,
            )

            // 6. Memory fog: p1-scout has explored (710, 710), then retreats out of vision; p2 builds c_turret_t1 at (710, 710) in fog.
            // p1's previewConstruction at (710, 710) MUST remain CLEAR and MUST NOT leak p2's unseen newly built turret!
            assertTrue(obs0.isCellKnown(remoteExplored.first, remoteExplored.second))
            assertIs<ActionResult.Accepted>(
                ctxClean.submit(MoveAction("retreat-scout", "p1", "p1-scout", Position(150.0, 150.0), ctxClean.world)),
            )
            var step = 0L
            while (step < 600L) {
                ctxClean.advance(Step(step++, 1.0, "sim-tick"))
                val scoutPos = ctxClean.observe().units.single { it.unitId == "p1-scout" }.position
                if (hypot(scoutPos.x - 150.0, scoutPos.y - 150.0) < 60.0) break
            }
            // Now (710, 710) is remembered terrain for p1, but out of active vision. Have p2 construct c_turret_t1 at (710, 710):
            assertIs<ActionResult.Accepted>(
                ctxClean.submit(
                    BuildAction(
                        "p2-secret-turret",
                        "p2",
                        "p2-b1",
                        "c_turret_t1",
                        Position(710.0, 710.0),
                        "2".repeat(32),
                        ctxClean.world,
                    ),
                ),
            )
            repeat(120) {
                ctxClean.advance(Step(step++, 1.0, "sim-tick"))
            }
            assertTrue(
                ctxClean.observe().units.any { it.ownerPlayerId == "p2" && it.typeId == "c_turret_t1" && it.alive },
                "p2 turret must exist in authoritative world truth",
            )
            val p1MemoryObs = ctxClean.observePlayer(ctxClean.world, "p1")
            assertFalse(
                p1MemoryObs.units.any { it.ownerPlayerId == "p2" && it.typeId == "c_turret_t1" },
                "Unseen enemy turret built in Memory fog must remain hidden from p1",
            )
            assertEquals(
                ConstructionPreviewState.CLEAR,
                checkNotNull(p1MemoryObs.previewConstruction("c_turret_t1", Position(710.0, 710.0), defs)).state,
                "Memory-fog previewConstruction must NEVER leak enemy buildings constructed outside active sight",
            )
        } finally {
            ctxClean.close()
            ctxHidden.close()
        }
    }

    @Test
    fun `AiMatchContext provides deterministic per-seat Random, topology queries, static spawn anchors, and match rules`() {
        val (defs, maint) = loadBuiltInCore()
        // Create a vertical cliff wall at col 20 except a narrow 2-tile gate throat at rows 24..25, plus an isolated island at cols 42..46
        val cliffs = buildSet {
            for (r in 0 until 50) {
                if (r !in 24..25) add(20 to r)
            }
            for (c in 40..48) {
                add(c to 40)
                add(c to 48)
            }
            for (r in 40..48) {
                add(40 to r)
                add(48 to r)
            }
        }
        val map = buildMap(w = 50, h = 50, cliffCells = cliffs)

        fun runSeedProbe(seed: Int): Pair<List<Int>, List<Int>> {
            val scene = buildScene(
                map = map,
                players = listOf(
                    Player("p1", PlayerControl.AI, "alpha"),
                    Player("p2", PlayerControl.AI, "beta"),
                    Player("p3", PlayerControl.LOCAL, "alpha"),
                ),
                units = listOf(
                    UnitSpawn("p1-cc", "p1", "commandCenter", Position(120.0, 500.0), 0.0),
                    UnitSpawn("p1-b1", "p1", "builder", Position(160.0, 500.0), 0.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(620.0, 500.0), 0.0),
                    UnitSpawn("p3-cc", "p3", "commandCenter", Position(120.0, 200.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
                worldSeed = seed,
                nukesEnabled = false,
                rules = null,
                matchRules = MatchRulesContract(MatchWinMode.ELIMINATION, 2.0f),
                balances = mapOf("p1" to 4000L, "p2" to 8000L, "p3" to 4000L),
            )
            val ctx = openChecked(scene)
            try {
                lateinit var ctxP1: AiMatchContext
                lateinit var ctxP2: AiMatchContext
                ctx.registerAiController(ctx.world, "p1", object : AiController {
                    override val id: String = "p1-probe"
                    override fun onMatchStart(context: AiMatchContext) {
                        ctxP1 = context
                    }
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                })
                ctx.registerAiController(ctx.world, "p2", object : AiController {
                    override val id: String = "p2-probe"
                    override fun onMatchStart(context: AiMatchContext) {
                        ctxP2 = context
                    }
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                })

                // Verify rules summary, ally/hostile relations, static spawn anchors, and 115 reforge:core introspections
                assertEquals(MatchWinMode.ELIMINATION, ctxP1.rules.winMode)
                assertTrue(ctxP1.rules.noNukes)
                assertFalse(ctxP1.rules.nukesEnabled)
                assertEquals(2.0f, ctxP1.rules.incomeMultiplier)
                assertEquals(4000L, ctxP1.rules.startingCredits)
                assertEquals(8000L, ctxP2.rules.startingCredits)
                assertEquals(115, ctxP1.unitIntrospections.size)
                assertTrue(ctxP1.areAllies("p3"))
                assertFalse(ctxP1.isHostile("p3"))
                assertTrue(ctxP1.isHostile("p2"))
                assertEquals(listOf(Position(120.0, 500.0)), ctxP1.initialSpawnPointsByPlayer["p1"])
                assertEquals(listOf(Position(620.0, 500.0)), ctxP1.initialSpawnPointsByPlayer["p2"])

                // Verify AuthorizedNavigationTerrain connectivity & gate throat queries (query passable tiles outside commandCenter 3x3 footprints)
                val landNav = ctxP1.navigationTerrain(MovementType.LAND)
                assertTrue(landNav.isConnected(10, 25, 26, 25), "West and east sides connected through gate at row 24..25")
                assertFalse(landNav.isConnected(10, 25, 44, 44), "Walled-off enclosure (44, 44) must be disconnected on LAND")
                assertTrue(landNav.isGateThroat(20, 24), "2-tile pass through cliff wall at (20, 24) must be flagged as gate throat")
                val airNav = ctxP1.navigationTerrain(MovementType.AIR)
                assertTrue(airNav.isConnected(10, 25, 44, 44), "AIR domain connects across cliff walls")

                val seqP1 = List(8) { ctxP1.random.nextInt(1_000_000) }
                val seqP2 = List(8) { ctxP2.random.nextInt(1_000_000) }
                return seqP1 to seqP2
            } finally {
                ctx.close()
            }
        }

        val (run1P1, run1P2) = runSeedProbe(seed = 20261202)
        val (run2P1, run2P2) = runSeedProbe(seed = 20261202)
        val (otherSeedP1, _) = runSeedProbe(seed = 999999)

        assertEquals(run1P1, run2P1, "Same match seed + same seat must yield identical deterministic Random sequence")
        assertEquals(run1P2, run2P2, "Same match seed + same seat must yield identical deterministic Random sequence")
        assertNotEquals(run1P1, run1P2, "Distinct seats under the same match seed must have independent Random sequences")
        assertNotEquals(run1P1, otherSeedP1, "Different match seeds must produce distinct Random sequences")
    }

    @Test
    fun `disableAi and disable_ai map properties suppress AI controller steps while preserving unit queues, production, and auto-retaliation`() {
        val (defs, maint) = loadBuiltInCore()
        for ((triggerProps, mapProps) in listOf(
            mapOf("disableAi" to "true") to emptyMap(),
            emptyMap<String, String>() to mapOf("disable_ai" to "1"),
        )) {
            val map = buildMap(
                w = 40,
                h = 40,
                triggerProperties = triggerProps,
                mapProperties = mapProps,
            )
            assertTrue(map.isStrategicAiDisabled, "Expected isStrategicAiDisabled=true for $triggerProps / $mapProps")

            val scene = buildScene(
                map = map,
                players = listOf(
                    Player("p1", PlayerControl.LOCAL, "A"),
                    Player("p2", PlayerControl.AI, "B"),
                ),
                units = listOf(
                    UnitSpawn("p1-attacker", "p1", "c_tank", Position(260.0, 240.0), 0.0),
                    UnitSpawn("p2-defender", "p2", "c_tank", Position(350.0, 240.0), 180.0),
                    UnitSpawn("p2-runner", "p2", "c_tank", Position(200.0, 500.0), 0.0),
                    UnitSpawn("p2-fac", "p2", "landFactory", Position(160.0, 160.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
                rules = null,
            )

            val ctx = openChecked(scene)
            try {
                var controllerStepCalls = 0
                var skillPolicyCalls = 0
                ctx.registerAiController(ctx.world, "p2", object : AiController {
                    override val id: String = "should-stay-dormant"
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        controllerStepCalls++
                    }
                })
                ctx.registerUnitSkillPolicy(ctx.world, "p2", "c_tank", UnitSkillPolicy { _, _, _ ->
                    skillPolicyCalls++
                })

                // Pre-queued explicit orders and factory production on p2 must still execute normally!
                assertIs<ActionResult.Accepted>(
                    ctx.submit(MoveAction("pre-move", "p2", "p2-runner", Position(520.0, 500.0), ctx.world)),
                )
                assertIs<ActionResult.Accepted>(
                    ctx.submit(ProduceAction("pre-prod", "p2", "p2-fac", "scout", "3".repeat(32), ctx.world)),
                )

                for (s in 0L until 720L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                }

                assertEquals(0, controllerStepCalls, "AiController.onStep must NEVER fire when disableAi is enabled")
                assertEquals(0, skillPolicyCalls, "UnitSkillPolicy must NEVER fire when disableAi is enabled")

                val after = ctx.observe()
                val runner = after.units.single { it.unitId == "p2-runner" }
                assertTrue(runner.position.x > 350.0, "Existing unit movement queue must still advance under disableAi")
                assertTrue(
                    after.units.any { it.ownerPlayerId == "p2" && it.typeId == "scout" && it.alive },
                    "Existing factory production queue must still complete under disableAi",
                )
                val p1Attacker = after.units.firstOrNull { it.unitId == "p1-attacker" }
                assertTrue(
                    p1Attacker == null || !p1Attacker.alive || (p1Attacker.health ?: 999.0) < 210.0,
                    "AI-owned units must still auto-retaliate via low-level combat simulation when disableAi is enabled",
                )
            } finally {
                ctx.close()
            }
        }
    }
}

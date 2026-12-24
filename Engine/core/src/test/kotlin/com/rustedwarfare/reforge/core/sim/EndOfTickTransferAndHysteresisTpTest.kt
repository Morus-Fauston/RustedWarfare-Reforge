package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EndOfTickTransferAndHysteresisTpTest {
    private val coreDefinitions by lazy {
        val loaded = ContentLoader.loadBuiltInCoreContentSet()
        check(loaded is ContentResult.Success) { "Built-in reforge:core failed: $loaded" }
        loaded.value.units
    }

    private fun buildMap(
        widthTiles: Int = 35,
        heightTiles: Int = 25,
        blockedCells: Set<Pair<Int, Int>> = emptySet(),
        mapObjects: List<MapObjectDefinition> = emptyList(),
    ): MapDefinition {
        val total = widthTiles * heightTiles
        val blocked = BooleanArray(total) { idx ->
            (idx % widthTiles to idx / widthTiles) in blockedCells
        }
        val blocking = BlockingGrid(widthTiles, heightTiles, blocked)
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = blocking,
            waterBlockingOverride = blocking,
            hoverBlockingOverride = blocking,
            overCliffBlockingOverride = blocking,
            overCliffWaterBlockingOverride = blocking,
            mapObjects = mapObjects,
        )
    }

    private fun buildScenario(
        scenarioId: String,
        worlds: List<ScenarioSubWorld>,
        players: List<Player>,
        units: List<UnitSpawn>,
    ): Scenario {
        val objectIds = units.sortedBy { it.unitId }.mapIndexed { idx, s -> s.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = scenarioId,
            map = worlds.first().map,
            unitDefinitions = coreDefinitions,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(pathPointRadius = 10.0, targetRadius = 10.0),
            automaticVision = KnowledgeRules(
                retention = TerrainRetention.MEMORY,
                pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                shareAlliedVision = false,
            ),
            combatContract = CombatContract(
                worldSeed = 77,
                initialFrameCounter = 0,
                unitObjectIds = objectIds,
                nextObjectId = objectIds.size.toLong() + 1L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 5000L }),
            subWorlds = worlds,
            defaultWorldId = worlds.first().worldId,
        )
    }

    @Test
    fun tpParserHandlesUnitRegionCoordinatesAndDeadzoneValidation() {
        val p1 = assertIs<SandboxParseResult.Parsed>(SandboxCommands.parse("/tp tank1 @bunker:strip_west"))
        val tp1 = assertIs<SandboxCommand.Teleport>(p1.command)
        assertEquals(SandboxCommand.TeleportSource.UnitId("tank1"), tp1.source)
        assertEquals(SandboxCommand.TeleportDestination.RegionObject("bunker", "strip_west"), tp1.destination)
        assertEquals(3.0, tp1.deadzoneTiles)

        val p2 = assertIs<SandboxParseResult.Parsed>(SandboxCommands.parse("/tp @main:strip_east @bunker:strip_west deadzone=4.5"))
        val tp2 = assertIs<SandboxCommand.Teleport>(p2.command)
        assertEquals(SandboxCommand.TeleportSource.RegionObject("main", "strip_east"), tp2.source)
        assertEquals(SandboxCommand.TeleportDestination.RegionObject("bunker", "strip_west"), tp2.destination)
        assertEquals(4.5, tp2.deadzoneTiles)

        val p3 = assertIs<SandboxParseResult.Parsed>(SandboxCommands.parse("/tp tank1 bunker 120 240 deadzone=0"))
        val tp3 = assertIs<SandboxCommand.Teleport>(p3.command)
        assertEquals(SandboxCommand.TeleportDestination.Coordinates("bunker", Position(120.0, 240.0)), tp3.destination)
        assertEquals(0.0, tp3.deadzoneTiles)

        assertIs<SandboxParseResult.Rejected>(SandboxCommands.parse("/tp tank1 @bunker:strip_west deadzone=-1"))
        assertIs<SandboxParseResult.Rejected>(SandboxCommands.parse("/tp @ @bunker:strip_west"))
        assertIs<SandboxParseResult.Rejected>(SandboxCommands.parse("/tp tank1"))
        assertTrue(SandboxCommands.HELP.contains("/tp"))
    }

    @Test
    fun stripRelativeMappingFormationAndWalledDestinationRejectionAreAtomic() {
        val stripEast = MapObjectDefinition(
            uid = 1,
            name = "strip_east",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(400.0, 100.0, 40.0, 240.0),
        )
        val stripWest = MapObjectDefinition(
            uid = 2,
            name = "strip_west",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(80.0, 100.0, 40.0, 240.0),
        )
        // Walled room at cols 22..27, rows 10..15 completely filled with blocked tiles.
        val blockedWalledRoom = buildSet {
            for (c in 20..29) for (r in 8..17) add(c to r)
        }
        val walledRoom = MapObjectDefinition(
            uid = 3,
            name = "walled_room",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(440.0, 200.0, 80.0, 80.0),
        )
        val mainMap = buildMap(mapObjects = listOf(stripEast))
        val bunkerMap = buildMap(blockedCells = blockedWalledRoom, mapObjects = listOf(stripWest, walledRoom))

        val squadYs = listOf(115.0, 155.0, 195.0, 235.0, 275.0, 315.0)
        val spawns = squadYs.mapIndexed { idx, y ->
            UnitSpawn("t$idx", "p1", "c_tank", Position(420.0, y), heading = 0.0, worldId = "main")
        } + UnitSpawn("blocked_probe", "p1", "c_tank", Position(200.0, 200.0), heading = 0.0, worldId = "main")

        val scenario = buildScenario(
            scenarioId = "strip-mapping-and-wall-reject",
            worlds = listOf(
                ScenarioSubWorld("main", mainMap),
                ScenarioSubWorld("bunker", bunkerMap),
            ),
            players = listOf(Player("p1", PlayerControl.LOCAL)),
            units = spawns,
        )

        val prevStrict = StepState.strictCandidateValidation
        StepState.strictCandidateValidation = true
        try {
            OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
                val ctx = host.context
                host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/tp @main:strip_east @bunker:strip_west"))
                host.submit(SandboxCommandRequest(2L, ctx.world, host.generation, "/tp blocked_probe @bunker:walled_room"))
                host.advance(Step(0L, 1.0, "sim-tick"))

                val obs = ctx.observe()
                val landedSquad = (0 until 6).map { i -> obs.units.single { it.unitId == "t$i" } }
                for (u in landedSquad) {
                    assertEquals("bunker", u.worldId, "${u.unitId} must land in bunker")
                    assertTrue(u.position.x in 75.0..125.0, "${u.unitId} x=${u.position.x} must stay near strip_west")
                }
                // Relative vertical order preserved monotonically.
                for (i in 0 until landedSquad.lastIndex) {
                    assertTrue(
                        landedSquad[i].position.y < landedSquad[i + 1].position.y,
                        "Strip relative vertical distribution must be preserved: ${landedSquad.map { it.position.y }}",
                    )
                }
                // Zero rigid-hull overlaps among landed squad.
                val tankRadius = coreDefinitions.getValue("c_tank").radius
                for (i in landedSquad.indices) {
                    for (j in i + 1 until landedSquad.size) {
                        val dist = hypot(
                            landedSquad[i].position.x - landedSquad[j].position.x,
                            landedSquad[i].position.y - landedSquad[j].position.y,
                        )
                        assertTrue(dist >= tankRadius * 2.0, "Landed squad units must not overlap: dist=$dist")
                    }
                }
                // Walled destination must atomically reject and keep probe safely in main.
                val probe = obs.units.single { it.unitId == "blocked_probe" }
                assertEquals("main", probe.worldId, "Blocked destination must atomically reject transfer")
                assertEquals(Position(200.0, 200.0), probe.position)
            }
        } finally {
            StepState.strictCandidateValidation = prevStrict
        }
    }

    @Test
    fun carrierWithLoadedPassengersAndModularSpiderWithAttachmentsTransferAtomically() {
        val mainMap = buildMap(
            mapObjects = listOf(
                MapObjectDefinition(1, "lz_src", MapObjectKind.REGION, shape = MapObjectShape.Rect(140.0, 140.0, 120.0, 120.0)),
            ),
        )
        val bunkerMap = buildMap(
            mapObjects = listOf(
                MapObjectDefinition(2, "lz_dst", MapObjectKind.REGION, shape = MapObjectShape.Rect(200.0, 200.0, 120.0, 120.0)),
            ),
        )
        val spawns = listOf(
            UnitSpawn("carrier", "p1", "dropship", Position(200.0, 200.0), heading = 0.0, worldId = "main"),
            UnitSpawn("cargo1", "p1", "c_tank", Position(185.0, 200.0), heading = 0.0, worldId = "main"),
            UnitSpawn("cargo2", "p1", "c_tank", Position(215.0, 200.0), heading = 0.0, worldId = "main"),
            UnitSpawn("spider", "p1", "modularSpider", Position(420.0, 260.0), heading = 90.0, worldId = "main"),
        )
        val scenario = buildScenario(
            scenarioId = "carrier-and-attachments-atomic-tp",
            worlds = listOf(ScenarioSubWorld("main", mainMap), ScenarioSubWorld("bunker", bunkerMap)),
            players = listOf(Player("p1", PlayerControl.LOCAL)),
            units = spawns,
        )
        val prevStrict = StepState.strictCandidateValidation
        StepState.strictCandidateValidation = true
        try {
            OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
                val ctx = host.context
                // Board both tanks into the dropship in main.
                assertIs<ActionResult.Accepted>(
                    ctx.submit(LoadAction("load-1", "p1", "cargo1", "carrier", LoadDirection.INTO, ctx.world)),
                )
                assertIs<ActionResult.Accepted>(
                    ctx.submit(LoadAction("load-2", "p1", "cargo2", "carrier", LoadDirection.INTO, ctx.world)),
                )
                var step = 0L
                while (step < 120L) {
                    host.advance(Step(step++, 1.0, "sim-tick"))
                    val carrierObs = ctx.observe().units.single { it.unitId == "carrier" }
                    if (carrierObs.transport?.passengerCount == 2) break
                }
                assertEquals(2, ctx.observe().units.single { it.unitId == "carrier" }.transport?.passengerCount)

                // Wait until spider settles opening drop height, then /tp both carrier and spider to bunker.
                host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/tp carrier @bunker:lz_dst"))
                host.submit(SandboxCommandRequest(2L, ctx.world, host.generation, "/tp spider bunker 420 260"))
                host.advance(Step(step++, 1.0, "sim-tick"))

                val obs = ctx.observe()
                val carrierAfter = obs.units.single { it.unitId == "carrier" }
                val cargo1After = obs.units.single { it.unitId == "cargo1" }
                val cargo2After = obs.units.single { it.unitId == "cargo2" }
                val spiderAfter = obs.units.single { it.unitId == "spider" }
                assertEquals("bunker", carrierAfter.worldId)
                assertEquals("bunker", cargo1After.worldId, "Loaded passenger 1 must transfer atomically with carrier")
                assertEquals("bunker", cargo2After.worldId, "Loaded passenger 2 must transfer atomically with carrier")
                assertEquals("carrier", cargo1After.carriedBy)
                assertEquals("carrier", cargo2After.carriedBy)
                assertEquals("bunker", spiderAfter.worldId)

                val spiderAttachments = obs.units.filter { it.attachment?.parentUnitId == "spider" }
                assertTrue(spiderAttachments.isNotEmpty(), "Modular spider must have attachment children")
                for (child in spiderAttachments) {
                    assertEquals("bunker", child.worldId, "Attachment child ${child.unitId} must transfer atomically")
                }

                // Unload passengers inside bunker and verify they disembark cleanly onto bunker ground!
                assertIs<ActionResult.Accepted>(
                    ctx.submit(UnloadAction("unload-bunker", "p1", "carrier", unloading = true, world = ctx.world)),
                )
                for (k in 0 until 90) {
                    host.advance(Step(step++, 1.0, "sim-tick"))
                }
                val afterUnload = ctx.observe()
                val c1 = afterUnload.units.single { it.unitId == "cargo1" }
                val c2 = afterUnload.units.single { it.unitId == "cargo2" }
                assertEquals("bunker", c1.worldId)
                assertEquals("bunker", c2.worldId)
                assertEquals(null, c1.carriedBy, "Passenger 1 should unload cleanly in bunker")
                assertEquals(null, c2.carriedBy, "Passenger 2 should unload cleanly in bunker")
            }
        } finally {
            StepState.strictCandidateValidation = prevStrict
        }
    }

    @Test
    fun bidirectionalStripTransferMaintainsZeroPingPongFor600TicksAndUnlocksAfterExiting3TileDeadzone() {
        val stripEast = MapObjectDefinition(
            uid = 1,
            name = "strip_east",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(420.0, 120.0, 40.0, 180.0),
        )
        val stripWest = MapObjectDefinition(
            uid = 2,
            name = "strip_west",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(100.0, 120.0, 40.0, 180.0),
        )
        val mainMap = buildMap(widthTiles = 35, heightTiles = 25, mapObjects = listOf(stripEast))
        val bunkerMap = buildMap(widthTiles = 35, heightTiles = 25, mapObjects = listOf(stripWest))

        // Spawn 8 dense tanks right inside main:strip_east so soft-collision relaxation crowds the landing strip.
        val spawns = (0 until 8).map { i ->
            val colOffset = (i % 2) * 16.0
            val rowOffset = (i / 2) * 38.0
            UnitSpawn(
                unitId = "u$i",
                ownerPlayerId = "p1",
                typeId = "c_tank",
                position = Position(430.0 + colOffset, 145.0 + rowOffset),
                heading = 0.0,
                worldId = "main",
            )
        }
        val scenario = buildScenario(
            scenarioId = "bidirectional-600-tick-hysteresis",
            worlds = listOf(ScenarioSubWorld("main", mainMap), ScenarioSubWorld("bunker", bunkerMap)),
            players = listOf(Player("p1", PlayerControl.LOCAL)),
            units = spawns,
        )

        val init = SimulationContext.initialize(scenario)
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val ctx = init.context
        try {
            ctx.registerBidirectionalStripTransfer(
                world = ctx.world,
                linkIdPrefix = "corridor",
                worldA = "main",
                objectA = "strip_east",
                worldB = "bunker",
                objectB = "strip_west",
                deadzoneTiles = 3.0, // 60.0px deadzone -> lock envelope x in [40.0, 200.0], y in [60.0, 360.0]
            )

            // Tick 0: all 8 tanks transfer once from main:strip_east -> bunker:strip_west.
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            assertEquals(8L, ctx.totalCompletedTransfers, "All 8 tanks must transfer once on tick 0")
            for (i in 0 until 8) {
                val u = ctx.observe().units.single { it.unitId == "u$i" }
                assertEquals("bunker", u.worldId)
                assertEquals(1, ctx.activeHysteresisLockCount(ctx.world, "u$i"))
            }

            // Issue dense edge jostling orders right across the x=140 strip edge (x=155 then back to x=120,
            // staying strictly inside the 3-tile 60px deadzone x <= 200) for 600 ticks!
            var actionSeq = 0
            for (step in 1L..600L) {
                if (step % 60L == 10L) {
                    for (i in 0 until 8) {
                        ctx.submit(MoveAction("edge-out-${actionSeq++}", "p1", "u$i", Position(160.0, 150.0 + (i % 4) * 35.0), ctx.world))
                    }
                } else if (step % 60L == 35L) {
                    for (i in 0 until 8) {
                        ctx.submit(MoveAction("edge-in-${actionSeq++}", "p1", "u$i", Position(118.0, 150.0 + (i % 4) * 35.0), ctx.world))
                    }
                }
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }

            assertEquals(
                8L,
                ctx.totalCompletedTransfers,
                "Expected 0 ping-pong transfers over 600 dense edge ticks; total=${ctx.totalCompletedTransfers}",
            )
            assertTrue(
                ctx.totalHysteresisSkips > 0L,
                "Hysteresis deadzone must actively suppress strip re-entry skips: skips=${ctx.totalHysteresisSkips}",
            )
            val after600 = ctx.observe()
            for (i in 0 until 8) {
                assertEquals("bunker", after600.units.single { it.unitId == "u$i" }.worldId)
            }

            // Now march u0 completely out of the 3-tile (60px) deadzone (x > 200 -> target x = 260).
            var nextStep = 601L
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("exit-deadzone", "p1", "u0", Position(260.0, 180.0), ctx.world)),
            )
            var unlocked = false
            while (nextStep < 900L) {
                ctx.advance(Step(nextStep++, 1.0, "sim-tick"))
                val u0 = ctx.observe().units.single { it.unitId == "u0" }
                if (u0.position.x > 205.0 && ctx.activeHysteresisLockCount(ctx.world, "u0") == 0) {
                    unlocked = true
                    break
                }
            }
            assertTrue(unlocked, "u0 must automatically unlock hysteresis guard once centroid exits 3-tile (60px) deadzone")

            // March u0 back west into bunker:strip_west -> must trigger return transfer back to main!
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("reenter-strip", "p1", "u0", Position(115.0, 180.0), ctx.world)),
            )
            var returnedToMain = false
            while (nextStep < 1300L) {
                ctx.advance(Step(nextStep++, 1.0, "sim-tick"))
                val u0 = ctx.observe().units.single { it.unitId == "u0" }
                if (u0.worldId == "main") {
                    returnedToMain = true
                    break
                }
            }
            assertTrue(returnedToMain, "Unlocked u0 re-entering bunker:strip_west must cleanly transfer back to main")
            assertEquals(9L, ctx.totalCompletedTransfers)
            assertEquals(1, ctx.activeHysteresisLockCount(ctx.world, "u0"), "Returned u0 must acquire return lock in main")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun batchBuildingAndTankTransferSynchronizesBuildingTerrainWithoutOverlap() {
        val srcZone = MapObjectDefinition(1, "src_zone", MapObjectKind.REGION, shape = MapObjectShape.Rect(140.0, 140.0, 160.0, 160.0))
        val dstZone = MapObjectDefinition(2, "dst_zone", MapObjectKind.REGION, shape = MapObjectShape.Rect(140.0, 140.0, 160.0, 160.0))
        val mainMap = buildMap(widthTiles = 30, heightTiles = 30, mapObjects = listOf(srcZone))
        val bunkerMap = buildMap(widthTiles = 30, heightTiles = 30, mapObjects = listOf(dstZone))
        val facPos = ConstructionPlacement.snap(Position(200.0, 200.0), coreDefinitions.getValue("landFactory").building?.anchor)
        val scenario = buildScenario(
            scenarioId = "batch-building-and-tank-tp",
            worlds = listOf(ScenarioSubWorld("main", mainMap), ScenarioSubWorld("bunker", bunkerMap)),
            players = listOf(Player("p1", PlayerControl.LOCAL)),
            units = listOf(
                UnitSpawn("a_factory", "p1", "landFactory", facPos, heading = 0.0, worldId = "main"),
                UnitSpawn("b_tank", "p1", "c_tank", Position(265.0, 200.0), heading = 0.0, worldId = "main"),
            ),
        )
        val prevStrict = StepState.strictCandidateValidation
        StepState.strictCandidateValidation = true
        try {
            OfflineSandboxHost(scenario, deploymentEnabled = true).use { host ->
                val ctx = host.context
                host.submit(SandboxCommandRequest(1L, ctx.world, host.generation, "/tp @main:src_zone @bunker:dst_zone"))
                host.advance(Step(0L, 1.0, "sim-tick"))

                val obs = ctx.observe()
                val fac = obs.units.single { it.unitId == "a_factory" }
                val tank = obs.units.single { it.unitId == "b_tank" }
                assertEquals("bunker", fac.worldId)
                assertEquals("bunker", tank.worldId)
                // Tank must not sit inside the transferred factory's footprint cells.
                val facDef = coreDefinitions.getValue("landFactory").building!!
                val facCells = ConstructionPlacement.footprint(
                    bunkerMap.widthTiles, bunkerMap.heightTiles, bunkerMap.tileWidth, bunkerMap.tileHeight,
                    fac.position, facDef.footprint, facDef.anchor,
                ).cells.toSet()
                val tankCell = (tank.position.x / 20.0).toInt() to (tank.position.y / 20.0).toInt()
                assertTrue(tankCell !in facCells, "Transferred tank cell $tankCell must not overlap transferred factory cells $facCells")
                // Bunker authorized terrain must reflect the transferred building footprint, and main's old cells must be clear.
                val bunkerView = ctx.observePlayer(ctx.world, "p1", "bunker")
                for ((c, r) in facCells) {
                    assertTrue(bunkerView.hasKnownAuthorizedBuildingCell(c, r), "Bunker must authorize transferred building cell ($c,$r)")
                }
            }
        } finally {
            StepState.strictCandidateValidation = prevStrict
        }
    }
}

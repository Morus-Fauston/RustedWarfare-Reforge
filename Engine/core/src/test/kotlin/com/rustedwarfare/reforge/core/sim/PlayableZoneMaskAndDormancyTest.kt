package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.AiIntelAndThreatTracker
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.AiReachabilityAndGeometry
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapObjectDefinition
import com.rustedwarfare.reforge.core.content.MapObjectKind
import com.rustedwarfare.reforge.core.content.MapObjectShape
import com.rustedwarfare.reforge.core.content.MapObjectVertex
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.PlayableZoneMask
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Authoritative core contract tests for `ENG-P039-005` (`PlayableZoneMask`):
 * 1. Elongated (`320×64`) & `N`-shaped concave irregular maps: all movement layers INCLUDING
 *    `MovementType.AIR` (helicopters & bombers) navigate corridors with 0 centroid and 0 collision
 *    disk violations on every tick; build/blueprint/unload/move/spawn/tp outside mask are rejected.
 * 2. Dormant entities inside locked zones: 0 movement, 0 income/production, 0 firing/targeting,
 *    0 cross-border direct/splash/nuke damage, hidden in ALL fog modes including `NO_FOG` / spectator;
 *    `/zone unlock` wakes on that exact tick; `/zone lock` re-freezes and severs locks.
 * 3. Standard rectangular maps with empty `initialZones` keep `playableZoneMask == null` (0 overhead).
 */
class PlayableZoneMaskAndDormancyTest {
    private val coreDefinitions by lazy {
        val loaded = ContentLoader.loadBuiltInCoreContentSet()
        check(loaded is ContentResult.Success) { "Built-in reforge:core failed: $loaded" }
        loaded.value.units
    }

    private fun openMap(
        widthTiles: Int,
        heightTiles: Int,
        mapObjects: List<MapObjectDefinition> = emptyList(),
        initialZoneNames: List<String> = emptyList(),
        waterCells: BooleanArray? = null,
    ): MapDefinition {
        val total = widthTiles * heightTiles
        val landBlocked = if (waterCells != null) BlockingGrid(widthTiles, heightTiles, waterCells.copyOf())
        else BlockingGrid(widthTiles, heightTiles, BooleanArray(total))
        val waterBlocked = if (waterCells != null) BlockingGrid(widthTiles, heightTiles, BooleanArray(total) { !waterCells[it] })
        else BlockingGrid(widthTiles, heightTiles, BooleanArray(total) { true })
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = landBlocked,
            waterBlockingOverride = waterBlocked,
            hoverBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(total)),
            overCliffBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(total)),
            overCliffWaterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(total)),
            waterCellsOverride = waterCells,
            mapObjects = mapObjects,
            initialZoneNames = initialZoneNames,
        )
    }

    private fun scenarioFor(
        scenarioId: String,
        map: MapDefinition,
        players: List<Player>,
        units: List<UnitSpawn>,
        withVision: Boolean = false,
        winMode: MatchWinMode = MatchWinMode.SANDBOX,
    ): Scenario {
        val objectIds = units.sortedBy { it.unitId }.mapIndexed { idx, spawn -> spawn.unitId to (idx + 1L) }.toMap()
        return Scenario(
            scenarioId = scenarioId,
            map = map,
            unitDefinitions = coreDefinitions,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(pathPointRadius = 10.0, targetRadius = 10.0),
            automaticVision = if (withVision) {
                KnowledgeRules(
                    retention = TerrainRetention.MEMORY,
                    pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                    shareAlliedVision = false,
                )
            } else null,
            combatContract = CombatContract(
                worldSeed = 77,
                initialFrameCounter = 0,
                unitObjectIds = objectIds,
                nextObjectId = objectIds.size.toLong() + 1L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 5000L }),
            matchRulesContract = MatchRulesContract(winMode = winMode),
        )
    }

    @Test
    fun standardRectangularMapUsesNullPlayableZoneFastPath() {
        val map = openMap(widthTiles = 30, heightTiles = 30)
        assertNull(map.playableZoneMask)
        val players = listOf(Player("p1", PlayerControl.LOCAL, teamId = "a"))
        val spawns = listOf(UnitSpawn("u1", "p1", "c_tank", Position(200.0, 200.0), heading = 0.0))
        val ctx = SimulationContext()
        val init = ctx.initialize(scenarioFor("std-rect", map, players, spawns))
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val world = ctx.world
        try {
            val obs = ctx.observePlayer(world, "p1")
            assertNull(obs.playableZone)
            assertEquals(1, obs.units.size)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun nShapedConcaveMapEnforcesAllLayerIncludingAirHardWallAndRejectsIllegalOrders() {
        // 50x40 map (1000x800 world px) shaped as an N-corridor with deep upper and lower non-playable concavities:
        // Left vertical arm: x in [0, 240], y in [0, 800] (cols 0..11)
        // Diagonal/horizontal bridge across middle-top-to-middle-bottom:
        //   Top-left -> bottom-right diagonal band forming an N with deep void pockets!
        // Right vertical arm: x in [760, 1000], y in [0, 800] (cols 38..49)
        // Use a crisp 12-vertex concave N-polygon so cols 12..37 have deep top-right and bottom-left void pockets.
        val nPoly = MapObjectDefinition(
            uid = 1,
            name = "n_corridor",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Polygon(
                listOf(
                    MapObjectVertex(0.0, 0.0),
                    MapObjectVertex(240.0, 0.0),
                    MapObjectVertex(760.0, 520.0),
                    MapObjectVertex(760.0, 0.0),
                    MapObjectVertex(1000.0, 0.0),
                    MapObjectVertex(1000.0, 800.0),
                    MapObjectVertex(760.0, 800.0),
                    MapObjectVertex(240.0, 280.0),
                    MapObjectVertex(240.0, 800.0),
                    MapObjectVertex(0.0, 800.0),
                ),
            ),
        )
        val map = openMap(
            widthTiles = 50,
            heightTiles = 40,
            mapObjects = listOf(nPoly),
            initialZoneNames = listOf("n_corridor"),
        )
        val mask = assertNotNull(map.playableZoneMask)
        assertFalse(mask.isFullOpen)
        // Confirm top-center concave pocket (500, 100) and bottom-center pocket (500, 700) are strictly non-playable.
        assertFalse(mask.isPlayableWorldPoint(500.0, 100.0, 20, 20), "Upper concave cutout must be non-playable")
        assertFalse(mask.isPlayableWorldPoint(500.0, 700.0, 20, 20), "Lower concave cutout must be non-playable")
        assertTrue(mask.isPlayableWorldPoint(120.0, 700.0, 20, 20), "Left arm bottom must be playable")
        assertTrue(mask.isPlayableWorldPoint(880.0, 120.0, 20, 20), "Right arm top must be playable")

        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "alpha"),
            Player("p2", PlayerControl.AI, teamId = "beta"),
        )
        val spawns = listOf(
            UnitSpawn("land_1", "p1", "c_tank", Position(120.0, 680.0), heading = 0.0),
            UnitSpawn("hover_1", "p1", "hoverTank", Position(120.0, 600.0), heading = 0.0),
            UnitSpawn("air_heli", "p1", "c_helicopter", Position(120.0, 500.0), heading = 0.0),
            UnitSpawn("air_bomber", "p1", "bomber", Position(120.0, 140.0), heading = 0.0),
            UnitSpawn("builder_1", "p1", "builder", Position(120.0, 420.0), heading = 0.0),
            UnitSpawn("dropship_1", "p1", "dropship", Position(120.0, 340.0), heading = 0.0),
            UnitSpawn("enemy_target", "p2", "c_tank", Position(880.0, 660.0), heading = 180.0),
        )
        val ctx = SimulationContext()
        val init = ctx.initialize(scenarioFor("n-concave", map, players, spawns, withVision = false))
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val world = ctx.world
        try {
            // 1. Verify illegal commands targeting void pockets are authoritatively rejected.
            val voidPoint = Position(500.0, 100.0)
            val moveReject = ctx.submit(MoveAction("m-void", "p1", "air_heli", voidPoint, world))
            assertTrue(moveReject is ActionResult.Rejected, "AIR MoveAction into void must be rejected: $moveReject")
            assertEquals("target-outside-playable-zone", moveReject.error.code)

            val bpReject = ctx.submit(
                PlaceBlueprintAction(
                    actionId = "bp-void",
                    actorPlayerId = "p1",
                    placements = listOf(BlueprintPlacementRequest("landFactory", voidPoint)),
                    world = world,
                ),
            )
            assertTrue(bpReject is ActionResult.Rejected, "Blueprint in void must be rejected: $bpReject")

            val unloadReject = ctx.submit(UnloadAction("u-void", "p1", "dropship_1", true, world, target = voidPoint))
            assertTrue(unloadReject is ActionResult.Rejected, "Unload into void must be rejected: $unloadReject")

            val obs0 = ctx.observePlayer(world, "p1")
            val previewVoid = assertNotNull(obs0.previewConstruction("landFactory", voidPoint, coreDefinitions))
            assertEquals(ConstructionPreviewState.BLOCKED, previewVoid.state)

            // Reject /spawn inside void pocket.
            val spawnParsed = SandboxCommands.parse("/spawn c_tank 500 100 p1") as SandboxParseResult.Parsed
            val (_, spawnReceipts) = ctx.advanceSandbox(
                Step(1L, 1.0, "sim-tick"),
                listOf(SandboxCommandRequest(1L, world, 1L, "/spawn c_tank 500 100 p1") to spawnParsed.command),
            )
            assertEquals(SandboxCommandStatus.REJECTED, spawnReceipts.single().status)

            // 2. Command ALL layers (LAND, HOVER, AIR helicopter, AIR bomber) across the concave N-corridor
            //    from the left arm to the far right arm (top right at 880, 120) — straight line cuts straight through
            //    the void pockets, forcing every layer including AIR to route cleanly around the N-corners!
            val goalRightTop = Position(880.0, 120.0)
            assertTrue(ctx.submit(MoveAction("m-land", "p1", "land_1", goalRightTop, world)) is ActionResult.Accepted)
            assertTrue(ctx.submit(MoveAction("m-hover", "p1", "hover_1", goalRightTop, world)) is ActionResult.Accepted)
            assertTrue(ctx.submit(MoveAction("m-heli", "p1", "air_heli", goalRightTop, world)) is ActionResult.Accepted)
            assertTrue(ctx.submit(AttackAction("a-bomber", "p1", "air_bomber", "enemy_target", world)) is ActionResult.Accepted)

            var heliReachedRightArm = false
            var hoverReachedRightArm = false
            var lastHeliPos = Position(0.0, 0.0)
            var lastHoverPos = Position(0.0, 0.0)
            var heliDiag = ""
            for (step in 2L..1500L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                for (u in obs.units) {
                    if (!u.alive || u.carriedBy != null || u.attachment != null) continue
                    val def = coreDefinitions.getValue(u.typeId)
                    if (def.building != null) continue
                    val radius = if (def.movement.type == MovementType.AIR) {
                        maxOf(def.radius, def.movementCollision.boundingRadius)
                    } else {
                        def.radius
                    }
                    assertTrue(
                        mask.isPlayableWorldPoint(u.position.x, u.position.y, 20, 20),
                        "Step $step: unit ${u.unitId} (${def.movement.type}) centroid (${u.position.x}, ${u.position.y}) violated PlayableZoneMask!",
                    )
                    assertTrue(
                        mask.isCircleInsidePlayable(u.position.x, u.position.y, radius, 20, 20),
                        "Step $step: unit ${u.unitId} (${def.movement.type}) radius $radius at (${u.position.x}, ${u.position.y}) clipped non-playable tile!",
                    )
                    if (u.unitId == "air_heli") {
                        lastHeliPos = u.position
                        if (step in setOf(5L, 50L, 200L, 500L, 1500L)) {
                            heliDiag += " [s=$step pos=(${u.position.x.toInt()},${u.position.y.toInt()}) mt=${u.moveTarget} pts=${u.pathPoints}]"
                        }
                        if (u.position.x >= 760.0) heliReachedRightArm = true
                    }
                    if (u.unitId == "hover_1") {
                        lastHoverPos = u.position
                        if (u.position.x >= 760.0) hoverReachedRightArm = true
                    }
                }
                if (heliReachedRightArm && hoverReachedRightArm) break
            }
            assertTrue(heliReachedRightArm, "AIR helicopter must navigate around N-corridor corners to reach right arm (lastPos=$lastHeliPos diag=$heliDiag)")
            assertTrue(hoverReachedRightArm, "HOVER unit must navigate around N-corridor corners to reach right arm (lastPos=$lastHoverPos)")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun elongatedStrip320x64MapKeepsAirUnitsStrictlyInsidePlayableBand() {
        val strip = MapObjectDefinition(
            uid = 1,
            name = "strip_band",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(x = 0.0, y = 400.0, width = 6400.0, height = 480.0),
        )
        val map = openMap(
            widthTiles = 320,
            heightTiles = 64,
            mapObjects = listOf(strip),
            initialZoneNames = listOf("strip_band"),
        )
        val mask = assertNotNull(map.playableZoneMask)
        assertEquals(0, mask.activeMinCol)
        assertEquals(319, mask.activeMaxCol)
        assertEquals(20, mask.activeMinRow)
        assertEquals(43, mask.activeMaxRow)

        val players = listOf(Player("p1", PlayerControl.LOCAL, teamId = "alpha"))
        val spawns = listOf(
            UnitSpawn("heli_strip", "p1", "c_helicopter", Position(120.0, 640.0), heading = 0.0),
            UnitSpawn("tank_strip", "p1", "c_tank", Position(120.0, 680.0), heading = 0.0),
        )
        val ctx = SimulationContext()
        val init = ctx.initialize(scenarioFor("strip-320x64", map, players, spawns))
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val world = ctx.world
        try {
            assertTrue(ctx.submit(MoveAction("m1", "p1", "heli_strip", Position(6200.0, 440.0), world)) is ActionResult.Accepted)
            for (step in 1L..240L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                val heli = obs.units.first { it.unitId == "heli_strip" }
                val def = coreDefinitions.getValue(heli.typeId)
                val r = maxOf(def.radius, def.movementCollision.boundingRadius)
                assertTrue(
                    mask.isCircleInsidePlayable(heli.position.x, heli.position.y, r, 20, 20),
                    "Step $step: strip AIR unit (${heli.position.x}, ${heli.position.y}) breached 320x64 band",
                )
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun dormantEntitiesZeroActivityZeroSplashZeroSpoilerAndWakeImmediatelyOnZoneUnlockThenReLock() {
        val zoneWest = MapObjectDefinition(
            uid = 1,
            name = "zone_west",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(x = 0.0, y = 0.0, width = 500.0, height = 600.0),
        )
        val zoneEast = MapObjectDefinition(
            uid = 2,
            name = "zone_east",
            kind = MapObjectKind.REGION,
            shape = MapObjectShape.Rect(x = 500.0, y = 0.0, width = 500.0, height = 600.0),
        )
        val map = openMap(
            widthTiles = 50,
            heightTiles = 30,
            mapObjects = listOf(zoneWest, zoneEast),
            initialZoneNames = listOf("zone_west"),
        )
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "alpha"),
            Player("p2", PlayerControl.AI, teamId = "beta"),
        )
        val eastHqPos = ConstructionPlacement.snap(Position(640.0, 300.0), coreDefinitions.getValue("commandCenter").building?.anchor)
        val westHqPos = ConstructionPlacement.snap(Position(140.0, 300.0), coreDefinitions.getValue("commandCenter").building?.anchor)
        val spawns = listOf(
            UnitSpawn("p1_hq", "p1", "commandCenter", westHqPos, heading = 0.0),
            // Border unit standing right at x=470 facing the locked east zone where an enemy tank sits only 50px away at x=520!
            UnitSpawn("p1_tank_border", "p1", "c_tank", Position(470.0, 300.0), heading = 0.0),
            UnitSpawn("p1_artillery", "p1", "c_artillery", Position(420.0, 300.0), heading = 0.0),
            // Preset enemy garrison inside locked zone_east (including an attached-turret modularSpider!)
            UnitSpawn("p2_dormant_tank", "p2", "c_tank", Position(520.0, 300.0), heading = 180.0),
            UnitSpawn("p2_dormant_hq", "p2", "commandCenter", eastHqPos, heading = 0.0),
            UnitSpawn("p2_dormant_spider", "p2", "modularSpider", Position(560.0, 220.0), heading = 180.0),
        )
        // Explicitly test NO_FOG (withVision = false): even with fog OFF, locked-zone dormant entities MUST stay hidden!
        val ctx = SimulationContext()
        val init = ctx.initialize(scenarioFor("two-stage-unlock", map, players, spawns, withVision = false))
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val world = ctx.world
        try {
            val obsBefore = ctx.observePlayer(world, "p1")
            val pzBefore = assertNotNull(obsBefore.playableZone)
            assertEquals(0, pzBefore.activeMinCol)
            assertEquals(24, pzBefore.activeMaxCol)
            assertFalse(pzBefore.isFullOpen)
            // ZERO SPOILER in NO_FOG mode!
            assertTrue(
                obsBefore.units.none { it.ownerPlayerId == "p2" },
                "Dormant p2 units in locked zone_east must be hidden even in NO_FOG mode: ${obsBefore.units.map { it.unitId }}",
            )
            // Income report excludes dormant p2 HQ income.
            assertEquals(0.0, ctx.observePlayerIncomePerSecond(world, "p2"))

            // Capture initial dormant HP & positions from authoritative host observation.
            val host0 = ctx.observe()
            val p2CreditsBefore = checkNotNull(host0.economy?.balances?.get("p2"))
            val dormantTankHp0 = checkNotNull(host0.units.first { it.unitId == "p2_dormant_tank" }.health)
            val dormantTankPos0 = host0.units.first { it.unitId == "p2_dormant_tank" }.position
            val dormantSpiderHp0 = checkNotNull(host0.units.first { it.unitId == "p2_dormant_spider" }.health)

            // Reject manual attack targeting dormant unit across the locked border.
            val attackReject = ctx.submit(AttackAction("atk-dormant", "p1", "p1_tank_border", "p2_dormant_tank", world))
            assertTrue(attackReject is ActionResult.Rejected)

            // Step 40 ticks: neither border unit nor dormant enemy tank/spider/HQ may fire, move, earn credits, or take damage.
            // Also inject a direct sandbox projectile targeting p2_dormant_tank to verify 0 splash / 0 direct damage!
            val projBatch = SandboxCommand.ProjectileBatch(
                listOf(SandboxCommand.ProjectileDeployment("stray", "p1_artillery", "p2_dormant_tank", null)),
            )
            ctx.advanceSandbox(
                Step(1L, 1.0, "sim-tick"),
                listOf(SandboxCommandRequest(1L, world, 1L, "/projectile-batch") to projBatch),
            )
            for (step in 2L..45L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            val hostLocked = ctx.observe()
            assertEquals(p2CreditsBefore, hostLocked.economy?.balances?.get("p2"), "Dormant p2 HQ must generate 0 credits")
            val dormantTankAfter = hostLocked.units.first { it.unitId == "p2_dormant_tank" }
            assertEquals(dormantTankPos0, dormantTankAfter.position, "Dormant enemy tank must not move")
            assertEquals(dormantTankHp0, dormantTankAfter.health, "Dormant enemy tank must take strictly 0 damage from cross-border splash/stray shots")
            val dormantSpiderAfter = hostLocked.units.first { it.unitId == "p2_dormant_spider" }
            assertEquals(dormantSpiderHp0, dormantSpiderAfter.health, "Dormant modularSpider must take 0 damage")
            val p1BorderHpBeforeUnlock = checkNotNull(hostLocked.units.first { it.unitId == "p1_tank_border" }.health)
            val p1BorderHpInitial = checkNotNull(host0.units.first { it.unitId == "p1_tank_border" }.health)
            assertEquals(p1BorderHpInitial, p1BorderHpBeforeUnlock, "Dormant p2 tank and modularSpider turret must NOT shoot p1_tank_border")
            assertTrue(
                ctx.observePlayer(world, "p1").units.none { it.ownerPlayerId == "p2" },
                "p2 dormant units must remain hidden before /zone unlock",
            )

            // Execute `/zone unlock @zone_east`: wakes all east units on that exact tick!
            val unlockParsed = SandboxCommands.parse("/zone unlock @zone_east") as SandboxParseResult.Parsed
            val (_, unlockReceipts) = ctx.advanceSandbox(
                Step(46L, 1.0, "sim-tick"),
                listOf(SandboxCommandRequest(2L, world, 1L, "/zone unlock @zone_east") to unlockParsed.command),
            )
            assertEquals(SandboxCommandStatus.APPLIED, unlockReceipts.single().status)

            val obsUnlocked = ctx.observePlayer(world, "p1")
            val pzUnlocked = assertNotNull(obsUnlocked.playableZone)
            assertTrue(pzUnlocked.isFullOpen)
            assertEquals(49, pzUnlocked.activeMaxCol)
            assertTrue(pzUnlocked.revision > pzBefore.revision)
            assertTrue(
                obsUnlocked.units.any { it.unitId == "p2_dormant_tank" } &&
                    obsUnlocked.units.any { it.unitId == "p2_dormant_hq" },
                "Unlocked p2 garrison must become immediately visible on the exact unlock tick",
            )
            assertTrue(ctx.observePlayerIncomePerSecond(world, "p2") > 0.0, "Unlocked p2 HQ must resume income")

            // Advance 35 ticks after unlock: combat erupts between p1_tank_border and awakened p2_dormant_tank!
            var combatOccurred = false
            for (step in 47L..82L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                val t2 = obs.units.firstOrNull { it.unitId == "p2_dormant_tank" }
                val t1 = obs.units.firstOrNull { it.unitId == "p1_tank_border" }
                if (t2 == null || !t2.alive || (t2.health ?: 0.0) < dormantTankHp0 ||
                    t1 == null || !t1.alive || (t1.health ?: 0.0) < p1BorderHpInitial
                ) {
                    combatOccurred = true
                    break
                }
            }
            assertTrue(combatOccurred, "Awakened p2_dormant_tank and p1_tank_border must engage after /zone unlock")

            // Now `/zone lock @zone_east`: re-freezes east garrison & hides them again!
            val lockParsed = SandboxCommands.parse("/zone lock @zone_east") as SandboxParseResult.Parsed
            val (_, lockReceipts) = ctx.advanceSandbox(
                Step(83L, 1.0, "sim-tick"),
                listOf(SandboxCommandRequest(3L, world, 1L, "/zone lock @zone_east") to lockParsed.command),
            )
            assertEquals(SandboxCommandStatus.APPLIED, lockReceipts.single().status)
            val obsRelocked = ctx.observePlayer(world, "p1")
            assertFalse(assertNotNull(obsRelocked.playableZone).isFullOpen)
            assertTrue(
                obsRelocked.units.none { it.unitId == "p2_dormant_hq" },
                "Re-locked east HQ must immediately disappear from PlayerObservation",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun buildActionMaintenanceRallyAndNukeOutsidePlayableZoneAreRejected() {
        val zoneWest = MapObjectDefinition(1, "zone_west", MapObjectKind.REGION, shape = MapObjectShape.Rect(0.0, 0.0, 500.0, 400.0))
        val zoneEast = MapObjectDefinition(2, "zone_east", MapObjectKind.REGION, shape = MapObjectShape.Rect(500.0, 0.0, 500.0, 400.0))
        val pools = BooleanArray(50 * 20)
        pools[10 * 50 + 35] = true // Resource pool inside locked zone_east (710, 210)
        val baseMap = openMap(50, 20, listOf(zoneWest, zoneEast), initialZoneNames = listOf("zone_west"))
        val map = MapDefinition(
            widthTiles = baseMap.widthTiles,
            heightTiles = baseMap.heightTiles,
            tileWidth = baseMap.tileWidth,
            tileHeight = baseMap.tileHeight,
            tileSets = emptyList(),
            groundGids = IntArray(50 * 20) { 1 },
            blocking = BlockingGrid(50, 20, BooleanArray(50 * 20)),
            resourcePoolsOverride = pools,
            mapObjects = listOf(zoneWest, zoneEast),
            initialZoneNames = listOf("zone_west"),
        )
        val players = listOf(Player("p1", PlayerControl.LOCAL, teamId = "a"))
        val spawns = listOf(
            UnitSpawn("p1_builder", "p1", "builder", Position(450.0, 210.0), heading = 0.0),
            UnitSpawn("p1_factory", "p1", "landFactory", Position(220.0, 210.0), heading = 0.0),
            UnitSpawn("p1_silo", "p1", "nukeLauncherC", Position(120.0, 210.0), heading = 0.0),
            UnitSpawn("p1_dormant_damaged", "p1", "c_tank", Position(520.0, 210.0), heading = 0.0),
        )
        val scenario = scenarioFor("b1-action-gates", map, players, spawns, withVision = false)
            .copy(economyContract = EconomyContract(mapOf("p1" to 50_000L)), nukesEnabled = true)
        val ctx = SimulationContext()
        val init = ctx.initialize(scenario)
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val world = ctx.world
        try {
            // Damage dormant unit and give silo 1 nuke so all gates are genuinely tested.
            val dormantUnit = ctx.units.getValue("p1_dormant_damaged")
            val damagedHp = checkNotNull(dormantUnit.health) * 0.5
            dormantUnit.health = damagedHp
            val silo = ctx.units.getValue("p1_silo")
            silo.ordnance = silo.ordnance.copy(ammo = 1)

            // 1. Direct BuildAction (normal building + extractor on locked resource pool) rejected.
            val buildTurret = ctx.submit(BuildAction("bld-1", "p1", "p1_builder", "c_turret_t1", Position(700.0, 210.0), "00000000000000000000000000000001", world))
            assertTrue(buildTurret is ActionResult.Rejected && buildTurret.error.code == "target-outside-playable-zone", "$buildTurret")
            val buildExtractor = ctx.submit(BuildAction("bld-2", "p1", "p1_builder", "extractorT1", Position(710.0, 210.0), "00000000000000000000000000000002", world))
            assertTrue(buildExtractor is ActionResult.Rejected && buildExtractor.error.code == "target-outside-playable-zone", "$buildExtractor")

            // 2. Manual repair & reclaim targeting dormant unit rejected even under NO_FOG!
            val repairReject = ctx.submit(RepairUnitAction("rep-1", "p1", "p1_builder", "p1_dormant_damaged", world))
            assertTrue(repairReject is ActionResult.Rejected, "Repair targeting dormant unit must be rejected: $repairReject")
            val reclaimReject = ctx.submit(ReclaimUnitAction("rec-1", "p1", "p1_builder", "p1_dormant_damaged", world))
            assertTrue(reclaimReject is ActionResult.Rejected, "Reclaim targeting dormant unit must be rejected: $reclaimReject")

            // 3. Auto-repair scan must NEVER pick dormant damaged friendly unit right across border!
            for (step in 1L..60L) ctx.advance(Step(step, 1.0, "sim-tick"))
            assertEquals(damagedHp, ctx.units.getValue("p1_dormant_damaged").health, "Dormant unit must not be auto-repaired")
            assertTrue(ctx.units.getValue("p1_builder").tasks.isEmpty(), "Builder must not queue automatic repair on dormant target")

            // 4. Factory setRally & Nuclear silo launchNuke into locked zone rejected!
            val rallyReject = ctx.submit(UnitAction("ral-1", "p1", "p1_factory", "setRally", target = Position(700.0, 210.0), world = world))
            assertTrue(rallyReject is ActionResult.Rejected && rallyReject.error.code == "target-outside-playable-zone", "$rallyReject")
            val nukeReject = ctx.submit(UnitAction("nuk-1", "p1", "p1_silo", "launchNuke", target = Position(700.0, 210.0), world = world))
            assertTrue(nukeReject is ActionResult.Rejected && nukeReject.error.code == "target-outside-playable-zone", "$nukeReject")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun strategicAiReachabilityAndScoutSkipNonPlayableCells() {
        val zoneWest = MapObjectDefinition(1, "zone_west", MapObjectKind.REGION, shape = MapObjectShape.Rect(0.0, 0.0, 400.0, 400.0))
        val zoneEast = MapObjectDefinition(2, "zone_east", MapObjectKind.REGION, shape = MapObjectShape.Rect(400.0, 0.0, 400.0, 400.0))
        val map = openMap(40, 20, listOf(zoneWest, zoneEast), initialZoneNames = listOf("zone_west"))
        val players = listOf(
            Player("p1", PlayerControl.AI, teamId = "a"),
            Player("p2", PlayerControl.LOCAL, teamId = "b"),
        )
        val spawns = listOf(
            UnitSpawn("p1_hq", "p1", "commandCenter", Position(200.0, 200.0), heading = 0.0),
            UnitSpawn("p1_heli", "p1", "c_helicopter", Position(240.0, 200.0), heading = 0.0),
            UnitSpawn("p1_tank", "p1", "c_tank", Position(220.0, 240.0), heading = 0.0),
            UnitSpawn("p2_dormant_hq", "p2", "commandCenter", Position(620.0, 200.0), heading = 0.0),
        )
        val ctx = SimulationContext()
        val init = ctx.initialize(scenarioFor("b2-ai-pz", map, players, spawns, withVision = true))
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val world = ctx.world
        try {
            var capturedAiCtx: AiMatchContext? = null
            ctx.registerAiController(
                world,
                "p1",
                object : AiController {
                    override val id: String = "test-pz-ai"

                    override fun onMatchStart(context: AiMatchContext) {
                        capturedAiCtx = context
                    }

                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) = Unit
                },
            )
            // Advance 1 tick so vision explores the west playable region.
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            val obs = ctx.observePlayer(world, "p1")
            val pz = assertNotNull(obs.playableZone)
            val heli = obs.units.first { it.unitId == "p1_heli" }
            val tank = obs.units.first { it.unitId == "p1_tank" }
            val aiCtx = assertNotNull(capturedAiCtx)

            val reach = AiReachabilityAndGeometry()
            val lockedPoint = Position(620.0, 200.0)
            assertNull(
                reach.resolveReachableCombatTarget(aiCtx, obs, heli, lockedPoint),
                "AIR reachability must return null for non-playable coordinates instead of returning clamped void",
            )
            val tankSnap = reach.resolveReachableCombatTarget(aiCtx, obs, tank, Position(430.0, 200.0))
            if (tankSnap != null) {
                val sc = (tankSnap.x / obs.tileWidth).toInt()
                val sr = (tankSnap.y / obs.tileHeight).toInt()
                assertTrue(pz.isPlayableCell(sc, sr), "Ground snap target must stay inside PlayableZoneMask: $tankSnap")
            }

            val tracker = AiIntelAndThreatTracker(reach, adaptive = false)
            assertTrue(
                tracker.unvisitedHostileSpawns(aiCtx, obs, Position(200.0, 200.0)).isEmpty(),
                "Hostile spawns in locked zone_east must be excluded from unvisitedHostileSpawns",
            )
            for (ord in 0..7) {
                val wp = tracker.selectNextScoutWaypoint(aiCtx, obs, heli, Position(200.0, 200.0), ord, 1L)
                if (wp != null) {
                    val wc = (wp.x / obs.tileWidth).toInt()
                    val wr = (wp.y / obs.tileHeight).toInt()
                    assertTrue(pz.isPlayableCell(wc, wr), "Scout waypoint must stay inside PlayableZoneMask: $wp")
                }
            }
            val sweep = tracker.selectNextSweepSectorPosition(aiCtx, obs, heli, 1L)
            if (sweep != null) {
                val sc = (sweep.x / obs.tileWidth).toInt()
                val sr = (sweep.y / obs.tileHeight).toInt()
                assertTrue(pz.isPlayableCell(sc, sr), "Sweep sector position must stay inside PlayableZoneMask: $sweep")
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun candidateStepRollbackRestoresPlayableZoneMaskView() {
        val zoneWest = MapObjectDefinition(1, "zone_west", MapObjectKind.REGION, shape = MapObjectShape.Rect(0.0, 0.0, 400.0, 400.0))
        val zoneEast = MapObjectDefinition(2, "zone_east", MapObjectKind.REGION, shape = MapObjectShape.Rect(400.0, 0.0, 400.0, 400.0))
        val map = openMap(40, 20, listOf(zoneWest, zoneEast), initialZoneNames = listOf("zone_west"))
        val players = listOf(Player("p1", PlayerControl.LOCAL, teamId = "a"))
        val spawns = listOf(UnitSpawn("u1", "p1", "c_tank", Position(120.0, 200.0), heading = 0.0))
        val ctx = SimulationContext()
        val init = ctx.initialize(scenarioFor("b3-rollback", map, players, spawns, withVision = false))
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val world = ctx.world
        try {
            val maskBefore = checkNotNull(ctx.currentScenario?.map?.playableZoneMask)
            assertFalse(maskBefore.isFullOpen)
            assertEquals(1L, maskBefore.revision)

            assertFailsWith<IllegalStateException> {
                ctx.advanceInternal(Step(1L, 1.0, "sim-tick"), materializeObservation = true, injectFailureAfterUpdate = true) {
                    ctx.currentStepState.pendingZoneMutations += com.rustedwarfare.reforge.core.sim.runtime.PendingZoneMutation(
                        worldId = Scenario.DEFAULT_SUB_WORLD_ID,
                        objectName = "zone_east",
                        unlock = true,
                    )
                }
            }

            // After rollback, currentScenario.map.playableZoneMask MUST match the pre-step locked mask!
            val maskAfter = checkNotNull(ctx.currentScenario?.map?.playableZoneMask)
            assertFalse(maskAfter.isFullOpen, "Rolled-back scenario view must NOT retain leaked unlocked PlayableZoneMask")
            assertEquals(maskBefore.revision, maskAfter.revision)
            val rejectMove = ctx.submit(MoveAction("mv-locked", "p1", "u1", Position(600.0, 200.0), world))
            assertTrue(rejectMove is ActionResult.Rejected, "Move into locked east must still be rejected after rollback")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun fogBuildingGhostsExcludeDormantAndHideOnZoneLock() {
        val zoneWest = MapObjectDefinition(1, "zone_west", MapObjectKind.REGION, shape = MapObjectShape.Rect(0.0, 0.0, 600.0, 400.0))
        val zoneEast = MapObjectDefinition(2, "zone_east", MapObjectKind.REGION, shape = MapObjectShape.Rect(600.0, 0.0, 400.0, 400.0))
        val map = openMap(50, 20, listOf(zoneWest, zoneEast), initialZoneNames = listOf("zone_west"))
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, teamId = "a"),
            Player("p2", PlayerControl.LOCAL, teamId = "b"),
        )
        val spawns = listOf(
            UnitSpawn("p1_scout", "p1", "c_helicopter", Position(560.0, 200.0), heading = 0.0),
            UnitSpawn("p2_border_factory", "p2", "landFactory", Position(650.0, 200.0), heading = 0.0),
        )
        val ctx = SimulationContext()
        val init = ctx.initialize(scenarioFor("b4-fog-ghosts", map, players, spawns, withVision = true))
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val world = ctx.world
        try {
            // 1. While zone_east is locked, p1_scout stands 90px away (inside sight radius), yet dormant p2_border_factory
            //    must NEVER be recorded as a fog ghost!
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(world, "p1").fogBuildingGhosts.isEmpty())
            assertTrue(ctx.currentStepState.fogBuildingGhosts.forViewer("p1").isEmpty())

            // 2. Unlock zone_east -> p1_scout sees p2_border_factory -> flies far west so it becomes a remembered ghost!
            val unlock = SandboxCommands.parse("/zone unlock @zone_east") as SandboxParseResult.Parsed
            ctx.advanceSandbox(
                Step(2L, 1.0, "sim-tick"),
                listOf(SandboxCommandRequest(1L, world, 1L, "/zone unlock @zone_east") to unlock.command),
            )
            assertTrue(ctx.observePlayer(world, "p1").units.any { it.unitId == "p2_border_factory" })
            ctx.submit(MoveAction("retreat", "p1", "p1_scout", Position(40.0, 200.0), world))
            for (step in 3L..300L) ctx.advance(Step(step, 1.0, "sim-tick"))
            val obsWithGhost = ctx.observePlayer(world, "p1")
            assertTrue(
                obsWithGhost.units.none { it.unitId == "p2_border_factory" },
                "Scout must have left vision of p2_border_factory before ghost assertion",
            )
            assertTrue(
                obsWithGhost.fogBuildingGhosts.any { it.buildingUnitId == "p2_border_factory" },
                "After leaving vision of unlocked building, it must appear in fogBuildingGhosts",
            )

            // 3. Re-lock zone_east -> ghost inside locked zone must disappear immediately!
            val lock = SandboxCommands.parse("/zone lock @zone_east") as SandboxParseResult.Parsed
            ctx.advanceSandbox(
                Step(301L, 1.0, "sim-tick"),
                listOf(SandboxCommandRequest(2L, world, 1L, "/zone lock @zone_east") to lock.command),
            )
            val obsAfterLock = ctx.observePlayer(world, "p1")
            assertTrue(
                obsAfterLock.fogBuildingGhosts.none { it.buildingUnitId == "p2_border_factory" },
                "Re-locking zone_east must hide/clear fog building ghosts inside the locked region",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun zoneLockOnEmptyRegionCancelsQueuedOrdersRallyAndBlueprints() {
        val zoneWest = MapObjectDefinition(1, "zone_west", MapObjectKind.REGION, shape = MapObjectShape.Rect(0.0, 0.0, 400.0, 400.0))
        val zoneEast = MapObjectDefinition(2, "zone_east", MapObjectKind.REGION, shape = MapObjectShape.Rect(400.0, 0.0, 400.0, 400.0))
        val map = openMap(40, 20, listOf(zoneWest, zoneEast), initialZoneNames = listOf("zone_west", "zone_east"))
        val players = listOf(Player("p1", PlayerControl.LOCAL, teamId = "a"))
        val spawns = listOf(
            UnitSpawn("p1_tank", "p1", "c_tank", Position(100.0, 200.0), heading = 0.0),
            UnitSpawn("p1_factory", "p1", "landFactory", Position(180.0, 120.0), heading = 0.0),
        )
        val ctx = SimulationContext()
        val init = ctx.initialize(scenarioFor("b5-empty-lock", map, players, spawns, withVision = false))
        check(init is InitResult.Accepted) { "Init rejected: $init" }
        val world = ctx.world
        try {
            // Queue a 2-leg waypoint order (west -> east), set factory rally in east, and place blueprint in east.
            // Notice ZERO units stand inside zone_east!
            assertTrue(ctx.submit(MoveAction("m1", "p1", "p1_tank", Position(260.0, 200.0), world)) is ActionResult.Accepted)
            assertTrue(ctx.submit(MoveAction("m2", "p1", "p1_tank", Position(600.0, 200.0), world, append = true)) is ActionResult.Accepted)
            assertTrue(ctx.submit(UnitAction("r1", "p1", "p1_factory", "setRally", target = Position(600.0, 200.0), world = world)) is ActionResult.Accepted)
            val bpRes = ctx.submit(
                PlaceBlueprintAction(
                    actionId = "bp1",
                    actorPlayerId = "p1",
                    placements = listOf(BlueprintPlacementRequest("c_turret_t1", Position(600.0, 200.0))),
                    world = world,
                ),
            )
            assertTrue(bpRes is ActionResult.Accepted, "Blueprint in initially open east must succeed: $bpRes")
            assertEquals(1, ctx.currentStepState.blueprintPool.forOwner("p1").size)
            assertEquals(2, ctx.units.getValue("p1_tank").tasks.size)

            // Execute /zone lock @zone_east while zone_east has ZERO units inside it!
            val lock = SandboxCommands.parse("/zone lock @zone_east") as SandboxParseResult.Parsed
            val (_, receipts) = ctx.advanceSandbox(
                Step(1L, 1.0, "sim-tick"),
                listOf(SandboxCommandRequest(1L, world, 1L, "/zone lock @zone_east") to lock.command),
            )
            assertEquals(SandboxCommandStatus.APPLIED, receipts.single().status)

            val tank = ctx.units.getValue("p1_tank")
            assertEquals(1, tank.tasks.size, "Queued task targeting locked zone_east must be pruned even when zone_east had 0 units")
            assertNull(ctx.units.getValue("p1_factory").factoryRally, "Factory rally inside locked zone_east must be cleared")
            assertTrue(
                ctx.currentStepState.blueprintPool.forOwner("p1").isEmpty(),
                "Blueprints inside locked zone_east must be cancelled on /zone lock",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun slenderRectangleHullRejectsConcaveCornerClip() {
        // 10x10 grid where tile (5, 5) is a single non-playable cutout; all surrounding tiles are playable.
        val cells = BooleanArray(100) { true }
        cells[5 * 10 + 5] = false
        val mask = PlayableZoneMask.fromBooleanArray(10, 10, cells, revision = 1L)
        // Slender horizontal rectangle centered at (110, 96) with width=12, length=80 (x in 70..150, y in 90..102):
        // Center (110, 96) is in tile (5, 4) (playable), all 4 corners are in y=90..102 at x=70/150 (tiles (3,4)/(7,4)/(3,5)/(7,5) — ALL playable!),
        // yet the bottom edge midpoint (110, 102) intrudes into non-playable tile (5, 5) (x in 100..120, y in 100..120)!
        val slenderShip = MovementCollisionShape.Rectangle(length = 80.0, width = 12.0)
        assertFalse(
            mask.isHullInsidePlayable(110.0, 96.0, headingDeg = 0.0, shape = slenderShip, tileWidth = 20, tileHeight = 20),
            "Slender rectangle whose flank intrudes into a single non-playable tile must be rejected",
        )
        // Shifting slightly up to y=92 (y in 86..98) clears tile (5, 5) cleanly.
        assertTrue(
            mask.isHullInsidePlayable(110.0, 92.0, headingDeg = 0.0, shape = slenderShip, tileWidth = 20, tileHeight = 20),
            "Slender rectangle completely inside playable corridor must be accepted",
        )
    }
}

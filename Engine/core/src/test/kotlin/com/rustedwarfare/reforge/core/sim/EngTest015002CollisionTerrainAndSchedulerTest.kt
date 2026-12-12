package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.PlanningTerrain
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Core regression gate for `ENG-TEST015-002`:
 * 1. Calibrated naval/sub/spider/mechBunker collision shapes & declarative `graphics.imageOffsetY`;
 * 2. `DiagnosticSceneProjector.showHeadingArrow` semantics (suppressed on circular mechs, kept on capsules & vehicles);
 * 3. `TsxReader` singular `"tree"` & `"small-rock"` NO-OP vs plural `"trees"` & `unit="tree"` hard-blocking;
 * 4. Fog-of-war multilayer terrain knowledge parity (`Items`/`PathingOverride`) with zero fog leak;
 * 5. `BlueprintWorkScheduler` dynamic auto-reinforcement rebalancing (3-0-0 -> 1-1-1) & manual-order immunity;
 * 6. Authoritative `observePlayerIncomePerSecond` single source of truth.
 */
class EngTest015002CollisionTerrainAndSchedulerTest {
    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")
    private val moveContract = MovementContract(16.0, 4.0)

    private fun loadCoreDefinitions(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun openFlatMap(widthTiles: Int = 60, heightTiles: Int = 60, tileSize: Int = 20): MapDefinition {
        val clear = BlockingGrid(widthTiles, heightTiles, BooleanArray(widthTiles * heightTiles))
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = tileSize,
            tileHeight = tileSize,
            tileSets = emptyList(),
            groundGids = IntArray(widthTiles * heightTiles),
            blocking = clear,
            waterBlockingOverride = clear,
            hoverBlockingOverride = clear,
            overCliffBlockingOverride = clear,
            overCliffWaterBlockingOverride = clear,
        )
    }

    private fun writeMinimalPng(path: Path, width: Int = 40, height: Int = 40) {
        val img = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        Files.createDirectories(path.parent)
        javax.imageio.ImageIO.write(img, "png", path.toFile())
    }

    private fun buildScenario(
        id: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        credits: Long = 20_000L,
        automaticVision: KnowledgeRules? = null,
    ): Scenario = Scenario(
        scenarioId = id,
        map = map,
        players = listOf(Player("p1", PlayerControl.LOCAL, "t1")),
        unitDefinitions = defs,
        units = spawns,
        coordinateModel = coordModel,
        timeModel = timeModel,
        movementContract = moveContract,
        combatContract = CombatContract(
            12345,
            -1,
            spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
            (spawns.size + 100).toLong(),
        ),
        economyContract = EconomyContract(initialBalances = mapOf("p1" to credits)),
        automaticVision = automaticVision,
    )

    @Test
    fun calibratedUnitCollisionsAndCarrierImageOffsetYMatchSpec() {
        val defs = loadCoreDefinitions()

        val expectedCapsules = mapOf(
            "nautilusSubmarine" to (86.0 to 34.0),
            "nautilusSubmarineSurface" to (86.0 to 34.0),
            "nautilusSubmarineLand" to (86.0 to 34.0),
            "heavySub" to (56.0 to 26.0),
            "experimentalSpider" to (82.0 to 56.0),
            "modularSpider" to (106.0 to 76.0),
            "heavyMissileShip" to (82.0 to 38.0),
            "battleShip" to (68.0 to 17.0),
            "heavyAAShip" to (68.0 to 26.0),
            "experiementalCarrier" to (140.0 to 44.0),
        )
        for ((unitId, dims) in expectedCapsules) {
            val def = assertNotNull(defs[unitId], "Missing unit $unitId")
            val rect = assertIs<MovementCollisionShape.Rectangle>(
                def.movementCollision,
                "$unitId must use capsule collision shape",
            )
            assertEquals(dims.first, rect.length, 1e-6, "$unitId capsule length mismatch")
            assertEquals(dims.second, rect.width, 1e-6, "$unitId capsule width mismatch")
        }
        for (restoredId in listOf("attackSubmarine", "missileShip", "builderShip", "gunBoat", "heavyTank", "c_artillery", "heavyArtillery", "c_mammothTank")) {
            val def = assertNotNull(defs[restoredId], "Missing unit $restoredId")
            assertIs<MovementCollisionShape.Capsule>(
                def.movementCollision,
                "$restoredId must use 100% capsule strong-soft shell under ENG-P027-005",
            )
            assertIs<MovementCollisionShape.Circle>(
                def.hardCoreCollision,
                "$restoredId must use rotation-invariant inscribed circle rigid core under ENG-P027-005",
            )
            assertTrue(def.movement.canTurnInPlace, "$restoredId must keep canTurnInPlace = true")
            assertFalse(def.movement.effectiveLinearThrottle, "$restoredId must disable linearThrottle")
        }

        val mechBunker = assertNotNull(defs["mechBunker"])
        val mechBunkerCircle = assertIs<MovementCollisionShape.Circle>(mechBunker.movementCollision)
        assertEquals(21.0, mechBunker.radius, 1e-6, "mechBunker radius must shrink to 21")
        assertEquals(21.0, mechBunker.displayRadius, 1e-6, "mechBunker displayRadius must align to 21")
        assertEquals(21.0, mechBunkerCircle.radius, 1e-6)
        assertEquals(23.0, assertNotNull(defs["mechBunkerDeployed"]).radius, 1e-6)

        val carrier = assertNotNull(defs["experiementalCarrier"])
        assertEquals(-8.0, carrier.imageOffsetY, 1e-6, "Carrier must declare imageOffsetY = -8.0")
        val named = assertNotNull(carrier.combat?.namedWeapons?.ordered)
        val flak = named.single { it.name == "flakPivotPoint" }
        val plasma1 = named.single { it.name == "plasma1" }
        val leftPod = named.single { it.name == "leftMissilePod" }
        assertEquals(-27.8, flak.mount.localY, 1e-3, "Root carrier weapon must track -8.8 world Y shift")
        assertEquals(-12.8, plasma1.mount.localY, 1e-3, "Root carrier plasma turret must track -8.8 world Y shift")
        assertEquals(10.0, leftPod.mount.localY, 1e-3, "Attached child weapon keeps relative offset to parent turret")
    }

    @Test
    fun diagnosticShowHeadingArrowShowsAllMobileUnitsIncludingMechsAndHidesImmobileBuildings() {
        val defs = loadCoreDefinitions()
        val unitTypes = listOf(
            "mechGun", "mechArtillery", "mechLaser", "mechLightning", "mechMinigun", "mechFlame",
            "mechMissile", "mechHeavyMissile", "mechEngineer", "mechBunker",
            "experimentalSpider", "modularSpider", "nautilusSubmarine", "experiementalCarrier",
            "combatEngineer", "hoverTank", "heavyTank", "gunShip", "scout",
            "mechBunkerDeployed",
        )
        val spawns = unitTypes.mapIndexed { idx, typeId ->
            UnitSpawn("u$idx", "p1", typeId, Position(100.0 + (idx % 6) * 140.0, 100.0 + (idx / 6) * 140.0), 0.0)
        }
        val scenario = buildScenario("eng-test015-002-arrows", openFlatMap(80, 60), defs, spawns)
        val accepted = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario))
        try {
            val diag = DiagnosticSceneProjector.projectFrame(accepted.context.observe(), defs)
            val byType = diag.units.associateBy { it.typeId }

            val shownMobileUnits = listOf(
                "mechGun", "mechArtillery", "mechLaser", "mechLightning", "mechMinigun",
                "mechFlame", "mechMissile", "mechHeavyMissile", "mechEngineer", "mechBunker",
                "experimentalSpider", "modularSpider", "nautilusSubmarine", "experiementalCarrier",
                "combatEngineer", "hoverTank", "heavyTank", "gunShip", "scout",
            )
            for (id in shownMobileUnits) {
                assertTrue(
                    assertNotNull(byType[id], "Missing diagnostic unit $id").showHeadingArrow,
                    "$id is mobile and must display F3+B heading arrow",
                )
            }
            assertEquals(
                null,
                byType["mechBunkerDeployed"],
                "mechBunkerDeployed has MovementType.NONE and is excluded from mobile collision-box diagnostics",
            )
        } finally {
            accepted.context.close()
        }
    }

    @Test
    fun tsxAllDecorativeTilesArePassableWhileRealTerrainBarriersStayBlocked() {
        val tmp = createTempDirectory("eng-test015-002-tsx")
        try {
            writeMinimalPng(tmp.resolve("tiles.png"), 140, 20)
            val tsx = """
                <?xml version="1.0" encoding="UTF-8"?>
                <tileset name="deco" tilewidth="20" tileheight="20" tilecount="7" columns="7">
                 <image source="tiles.png" width="140" height="20"/>
                 <tile id="0"><properties><property name="tree" value=""/></properties></tile>
                 <tile id="1"><properties><property name="small-rock" value=""/></properties></tile>
                 <tile id="2"><properties><property name="trees" value=""/></properties></tile>
                 <tile id="3"><properties><property name="unit" value="tree"/></properties></tile>
                 <tile id="4"><properties><property name="large-rock" value=""/></properties></tile>
                 <tile id="5"><properties><property name="block-land" value=""/></properties></tile>
                 <tile id="6"><properties><property name="lava" value=""/></properties></tile>
                </tileset>
            """.trimIndent()
            Files.writeString(tmp.resolve("deco.tsx"), tsx)
            val tmx = """
                <?xml version="1.0" encoding="UTF-8"?>
                <map version="1.0" orientation="orthogonal" width="7" height="1" tilewidth="20" tileheight="20">
                 <tileset firstgid="1" source="deco.tsx"/>
                 <layer name="Ground" width="7" height="1">
                  <data encoding="csv">1,2,3,4,5,6,7</data>
                 </layer>
                </map>
            """.trimIndent()
            val tmxPath = tmp.resolve("deco.tmx")
            Files.writeString(tmxPath, tmx)

            val map = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(tmxPath)).value
            for (col in listOf(0, 1, 2, 3, 4)) {
                for (mv in listOf(MovementType.LAND, MovementType.HOVER, MovementType.OVER_CLIFF, MovementType.OVER_CLIFF_WATER)) {
                    assertFalse(map.blockingFor(mv).isBlocked(col, 0), "Decorative tile col=$col must be passable for $mv")
                }
                assertFalse(map.isFoundationBlocked(col, 0, MovementType.LAND), "Decorative tile col=$col must be buildable")
            }
            for (col in listOf(5, 6)) {
                for (mv in listOf(MovementType.LAND, MovementType.HOVER, MovementType.OVER_CLIFF, MovementType.OVER_CLIFF_WATER)) {
                    assertTrue(map.blockingFor(mv).isBlocked(col, 0), "Real barrier col=$col must block $mv")
                }
            }
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun foggedMultilayerItemsBlockingMatchesTruthWithZeroFogLeak() {
        val tmp = createTempDirectory("eng-test015-002-fog-items")
        try {
            writeMinimalPng(tmp.resolve("tiles.png"), 60, 20)
            val tsx = """
                <?xml version="1.0" encoding="UTF-8"?>
                <tileset name="mix" tilewidth="20" tileheight="20" tilecount="3" columns="3">
                 <image source="tiles.png" width="60" height="20"/>
                 <tile id="1"><properties><property name="block-land" value=""/></properties></tile>
                 <tile id="2"><properties><property name="lava" value=""/></properties></tile>
                </tileset>
            """.trimIndent()
            Files.writeString(tmp.resolve("mix.tsx"), tsx)
            val w = 24
            val h = 10
            val groundCsv = (0 until w * h).joinToString(",") { "1" }
            val itemsGrid = IntArray(w * h)
            itemsGrid[5 * w + 4] = 2 // block-land on Items layer near unit at (2,5)
            itemsGrid[5 * w + 22] = 3 // lava on Items layer deep in unexplored fog
            val itemsCsv = itemsGrid.joinToString(",")
            val tmx = """
                <?xml version="1.0" encoding="UTF-8"?>
                <map version="1.0" orientation="orthogonal" width="$w" height="$h" tilewidth="20" tileheight="20">
                 <tileset firstgid="1" source="mix.tsx"/>
                 <layer name="Ground" width="$w" height="$h"><data encoding="csv">$groundCsv</data></layer>
                 <layer name="Items" width="$w" height="$h"><data encoding="csv">$itemsCsv</data></layer>
                </map>
            """.trimIndent()
            val tmxPath = tmp.resolve("fog_items.tmx")
            Files.writeString(tmxPath, tmx)

            val map = assertIs<ContentResult.Success<MapDefinition>>(ContentLoader.loadMap(tmxPath)).value
            val defs = loadCoreDefinitions()
            val scoutDef = assertNotNull(defs["hoverTank"])
            val scenario = buildScenario(
                id = "eng-test015-002-fog-parity",
                map = map,
                defs = mapOf(scoutDef.id to scoutDef),
                spawns = listOf(UnitSpawn("u1", "p1", scoutDef.id, Position(50.0, 110.0), 0.0)),
                automaticVision = KnowledgeRules(
                    shareAlliedVision = false,
                    retention = TerrainRetention.MEMORY,
                    pathSource = PathInformationSource.PLAYER_KNOWLEDGE,
                    initialTerrainKnown = false,
                ),
            )
            val accepted = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario))
            val ctx = accepted.context
            val knowledge = ctx.knowledgeSnapshot(ctx.world, "p1")

            val visibleCell = knowledge.cell(4, 5)
            assertTrue(visibleCell.visible, "(4,5) must be inside unit sight range")
            assertTrue(
                com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.hasMask(knowledge.layerBlockMask(4, 5)),
                "Revealed cell must retain multilayer static block mask",
            )
            for (mv in listOf(MovementType.LAND, MovementType.HOVER, MovementType.OVER_CLIFF, MovementType.OVER_CLIFF_WATER, MovementType.WATER)) {
                val fogTerrain = PlanningTerrain.fromKnowledge(knowledge, map.tileWidth, map.tileHeight, mv, map.tileSets)
                assertEquals(
                    map.blockingFor(mv).isBlocked(4, 5),
                    fogTerrain.isBlocked(4, 5),
                    "Fog planning terrain at visible Items obstacle (4,5) must match truth for $mv",
                )
            }

            val hiddenCell = knowledge.cell(22, 5)
            assertFalse(hiddenCell.visible, "(22,5) must remain in unexplored fog")
            assertFalse(
                com.rustedwarfare.reforge.core.knowledge.TerrainLayerBlockMask.hasMask(knowledge.layerBlockMask(22, 5)),
                "Unexplored fog cell must never leak multilayer block mask",
            )
            for (mv in listOf(MovementType.LAND, MovementType.HOVER, MovementType.OVER_CLIFF, MovementType.OVER_CLIFF_WATER)) {
                val fogTerrain = PlanningTerrain.fromKnowledge(knowledge, map.tileWidth, map.tileHeight, mv, map.tileSets)
                assertFalse(fogTerrain.isBlocked(22, 5), "Unexplored cell (22,5) must not leak obstacle truth for $mv")
            }
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    @Test
    fun blueprintSchedulerDynamicallyRebalancesThreeZeroZeroToOneOneOneWhileProtectingManualOrders() {
        val defs = loadCoreDefinitions()
        val map = openFlatMap(60, 60)
        val scenario = buildScenario(
            id = "eng-test015-002-rebalance",
            map = map,
            defs = defs,
            spawns = listOf(
                UnitSpawn("b1", "p1", "builder", Position(200.0, 300.0), 0.0),
                UnitSpawn("b2", "p1", "builder", Position(240.0, 300.0), 0.0),
                UnitSpawn("b3", "p1", "builder", Position(280.0, 300.0), 0.0),
                UnitSpawn("hq", "p1", "commandCenter", Position(120.0, 300.0), 0.0),
            ),
            credits = 20_000L,
        )
        val accepted = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario))
        val ctx = accepted.context
        val world = ctx.world

        val hqDef = assertNotNull(defs["commandCenter"])
        assertEquals(hqDef.passiveIncomePerSecond, ctx.observePlayerIncomePerSecond(world, "p1"), 1e-4)

        var step = 0L
        fun advanceN(n: Int, action: Action? = null) {
            if (action != null) {
                ctx.submit(action)
            }
            for (i in 0 until n) {
                ctx.advance(Step(step++, 1.0, "sim-tick"))
            }
        }

        // Place 1st fabricatorT1 blueprint at step 0 -> all 3 idle builders recruit (3-0-0)
        advanceN(
            12,
            PlaceBlueprintAction(
                actionId = "place-bp-1",
                actorPlayerId = "p1",
                placements = listOf(BlueprintPlacementRequest("fabricatorT1", Position(420.0, 260.0))),
                world = world,
                atStep = step,
            ),
        )
        val bp1 = ctx.observePlayer(world, "p1").constructionBlueprints.single()
        val afterFirst = ctx.currentStepState.units.values.filter { it.typeId == "builder" }
        assertEquals(3, afterFirst.count { it.tasks.singleOrNull()?.blueprintId == bp1.blueprintId }, "All 3 builders should reinforce single building (3)")

        // Staggered placement #2 (+20 ticks later) -> dynamic rebalance splits to 2-1
        advanceN(
            20,
            PlaceBlueprintAction(
                actionId = "place-bp-2",
                actorPlayerId = "p1",
                placements = listOf(BlueprintPlacementRequest("fabricatorT1", Position(420.0, 340.0))),
                world = world,
                atStep = step,
            ),
        )
        val bpsAfter2 = ctx.observePlayer(world, "p1").constructionBlueprints
        assertEquals(2, bpsAfter2.size)
        val bp2 = bpsAfter2.first { it.blueprintId != bp1.blueprintId }
        val buildersAfter2 = ctx.currentStepState.units.values.filter { it.typeId == "builder" }
        val c1After2 = buildersAfter2.count { it.tasks.singleOrNull()?.blueprintId == bp1.blueprintId }
        val c2After2 = buildersAfter2.count { it.tasks.singleOrNull()?.blueprintId == bp2.blueprintId }
        assertEquals(2, c1After2, "First site must retain 2 builders after 2nd blueprint")
        assertEquals(1, c2After2, "Second site must receive 1 rebalanced builder")

        // Staggered placement #3 (+24 ticks later) -> dynamic rebalance splits to 1-1-1
        advanceN(
            24,
            PlaceBlueprintAction(
                actionId = "place-bp-3",
                actorPlayerId = "p1",
                placements = listOf(BlueprintPlacementRequest("fabricatorT1", Position(420.0, 420.0))),
                world = world,
                atStep = step,
            ),
        )
        val bpsAfter3 = ctx.observePlayer(world, "p1").constructionBlueprints
        assertEquals(3, bpsAfter3.size)
        val bp3 = bpsAfter3.first { it.blueprintId != bp1.blueprintId && it.blueprintId != bp2.blueprintId }
        val buildersAfter3 = ctx.currentStepState.units.values.filter { it.typeId == "builder" }
        val c1After3 = buildersAfter3.count { it.tasks.singleOrNull()?.blueprintId == bp1.blueprintId }
        val c2After3 = buildersAfter3.count { it.tasks.singleOrNull()?.blueprintId == bp2.blueprintId }
        val c3After3 = buildersAfter3.count { it.tasks.singleOrNull()?.blueprintId == bp3.blueprintId }
        assertEquals(1, c1After3, "Site 1 must rebalance to 1 builder")
        assertEquals(1, c2After3, "Site 2 must stay at 1 builder")
        assertEquals(1, c3After3, "Site 3 must receive 1 rebalanced builder (1-1-1)")

        // Manual-order immunity check: manually assign two builders to bp1 (one single manual order, one Shift multi-task queue),
        // then place a 4th blueprint -> neither manual builder may ever be stolen by auto-rebalancing.
        val b1 = ctx.currentStepState.units.getValue("b1")
        val b2 = ctx.currentStepState.units.getValue("b2")
        b1.taskQueue = UnitTaskQueue().append(
            UnitTask(
                kind = UnitTaskKind.BUILD,
                actionId = "manual-rush-b1",
                target = bp1.position,
                atStep = step,
                buildingTypeId = "fabricatorT1",
                buildingNonce = "11111111111111111111111111111111",
                blueprintId = bp1.blueprintId,
            ),
        )
        b2.taskQueue = UnitTaskQueue()
            .append(
                UnitTask(
                    kind = UnitTaskKind.BUILD,
                    actionId = "bp-auto:shift-head",
                    target = bp1.position,
                    atStep = step,
                    buildingTypeId = "fabricatorT1",
                    buildingNonce = "22222222222222222222222222222222",
                    blueprintId = bp1.blueprintId,
                ),
            )
            .append(
                UnitTask(
                    kind = UnitTaskKind.MOVE,
                    actionId = "shift-tail-move",
                    target = Position(180.0, 180.0),
                    atStep = step,
                ),
            )
        advanceN(
            12,
            PlaceBlueprintAction(
                actionId = "place-bp-4",
                actorPlayerId = "p1",
                placements = listOf(BlueprintPlacementRequest("fabricatorT1", Position(420.0, 500.0))),
                world = world,
                atStep = step,
            ),
        )
        assertEquals("manual-rush-b1", b1.tasks.firstOrNull()?.actionId, "Manual rush builder must never be rebalanced")
        assertEquals(2, b2.tasks.size, "Shift multi-task queued builder must never be rebalanced")
        assertEquals("shift-tail-move", b2.tasks.last().actionId)
        assertTrue(abs(ctx.observePlayerIncomePerSecond(world, "p1") - hqDef.passiveIncomePerSecond) < 1e-4)
    }

    @Test
    fun blueprintSchedulerRebalancesLandedConstructSitesWithBpAutoPrefixWhileProtectingManualConstruct() {
        val defs = loadCoreDefinitions()
        val map = openFlatMap(60, 60)
        val scenario = buildScenario(
            id = "eng-test015-002-rebalance-landed-construct",
            map = map,
            defs = defs,
            spawns = listOf(
                // Builders placed right next to site 1 so bp1 lands into an unfinished CONSTRUCT site immediately.
                UnitSpawn("b1", "p1", "builder", Position(360.0, 260.0), 0.0),
                UnitSpawn("b2", "p1", "builder", Position(360.0, 290.0), 0.0),
                UnitSpawn("b3", "p1", "builder", Position(360.0, 230.0), 0.0),
                UnitSpawn("hq", "p1", "commandCenter", Position(120.0, 300.0), 0.0),
            ),
            credits = 20_000L,
        )
        val accepted = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario))
        val ctx = accepted.context
        val world = ctx.world

        var step = 0L
        fun advanceN(n: Int, action: Action? = null) {
            if (action != null) {
                ctx.submit(action)
            }
            for (i in 0 until n) {
                ctx.advance(Step(step++, 1.0, "sim-tick"))
            }
        }

        // Place 1st heavy building (experimentalLandFactory) so it lands fast and stays under construction long enough.
        advanceN(
            60,
            PlaceBlueprintAction(
                actionId = "place-landed-1",
                actorPlayerId = "p1",
                placements = listOf(BlueprintPlacementRequest("experimentalLandFactory", Position(420.0, 260.0))),
                world = world,
                atStep = step,
            ),
        )
        val landedSite = ctx.currentStepState.units.values.single { it.typeId == "experimentalLandFactory" }
        assertTrue(!BuildingWork.isReady(landedSite), "Site 1 must have landed as an unfinished CONSTRUCT building")
        val buildersOnSite1 = ctx.currentStepState.units.values.filter { it.typeId == "builder" }
        assertEquals(
            3,
            buildersOnSite1.count {
                val t = it.tasks.singleOrNull()
                t != null && t.kind == UnitTaskKind.CONSTRUCT && t.targetUnitId == landedSite.unitId &&
                    (t.actionId.startsWith("bp-auto:") || t.actionId.startsWith("site-auto:"))
            },
            "All 3 builders must have converted from bp-auto BUILD to auto CONSTRUCT on landed site 1",
        )

        // Now place 2nd & 3rd blueprints while site 1 is already landed in CONSTRUCT -> must dynamically rebalance 3-0-0 -> 1-1-1!
        advanceN(
            40,
            PlaceBlueprintAction(
                actionId = "place-landed-2",
                actorPlayerId = "p1",
                placements = listOf(BlueprintPlacementRequest("fabricatorT1", Position(460.0, 420.0))),
                world = world,
                atStep = step,
            ),
        )
        advanceN(
            40,
            PlaceBlueprintAction(
                actionId = "place-landed-3",
                actorPlayerId = "p1",
                placements = listOf(BlueprintPlacementRequest("fabricatorT1", Position(460.0, 520.0))),
                world = world,
                atStep = step,
            ),
        )
        val buildersAfterSplit = ctx.currentStepState.units.values.filter { it.typeId == "builder" }
        val onSite1 = buildersAfterSplit.count {
            val t = it.tasks.singleOrNull()
            t?.kind == UnitTaskKind.CONSTRUCT && t.targetUnitId == landedSite.unitId
        }
        val onOtherSites = buildersAfterSplit.count {
            val t = it.tasks.singleOrNull()
            t != null && !(t.kind == UnitTaskKind.CONSTRUCT && t.targetUnitId == landedSite.unitId)
        }
        assertEquals(1, onSite1, "Landed CONSTRUCT site with bp-auto tasks must retain exactly 1 builder after 2 new sites")
        assertEquals(2, onOtherSites, "Two builders must be rebalanced from landed bp-auto CONSTRUCT site onto the 2 new sites")

        // Verify manual CONSTRUCT rush (no bp-auto:/site-auto: prefix) is strictly protected.
        val b1 = ctx.currentStepState.units.getValue("b1")
        b1.taskQueue = UnitTaskQueue().append(
            UnitTask(
                kind = UnitTaskKind.CONSTRUCT,
                actionId = "manual-construct-rush",
                target = null,
                atStep = step,
                targetUnitId = landedSite.unitId,
            ),
        )
        val b2 = ctx.currentStepState.units.getValue("b2")
        b2.taskQueue = UnitTaskQueue().append(
            UnitTask(
                kind = UnitTaskKind.CONSTRUCT,
                actionId = "manual-construct-rush-2",
                target = null,
                atStep = step,
                targetUnitId = landedSite.unitId,
            ),
        )
        advanceN(
            12,
            PlaceBlueprintAction(
                actionId = "place-landed-4",
                actorPlayerId = "p1",
                placements = listOf(BlueprintPlacementRequest("fabricatorT1", Position(460.0, 620.0))),
                world = world,
                atStep = step,
            ),
        )
        assertEquals("manual-construct-rush", b1.tasks.singleOrNull()?.actionId, "Manual CONSTRUCT rush must never be stolen")
        assertEquals("manual-construct-rush-2", b2.tasks.singleOrNull()?.actionId, "Manual CONSTRUCT rush #2 must never be stolen")
    }

    @Test
    fun scoutAndTorsoLockedMechsSmoothlyRotateTurretAndBodyTowardMovementHeading() {
        val defs = loadCoreDefinitions()
        val unitTypes = listOf(
            "scout",
            "mechMinigun",
            "mechMissile",
            "mechArtillery",
            "mechLaser",
            "mechFlame",
            "mechLightning",
            "modularSpider",
            "lightGunship",
            "missileAirship",
        )
        // Verify mechLightning explicitly parses lock_body_rotation_with_main_turret=true while mechBunker stays false.
        assertEquals(true, defs.getValue("mechLightning").mech?.lockBodyRotationWithMainTurret)
        assertEquals(false, defs.getValue("mechBunker").mech?.lockBodyRotationWithMainTurret)

        val spawns = unitTypes.mapIndexed { idx, typeId ->
            UnitSpawn("u_$typeId", "p1", typeId, Position(140.0, 140.0 + idx * 140.0), 180.0)
        }
        val scenario = buildScenario("eng-test015-002-torso-turn", openFlatMap(60, 80), defs, spawns)
        val accepted = assertIs<InitResult.Accepted>(SimulationContext.initialize(scenario))
        val ctx = accepted.context
        try {
            // Deflect modularSpider's slot-0 nanoTurret sideways to verify idle return still works despite body.turnSpeed > 0.
            ctx.currentStepState.units.getValue("u_modularSpider").namedWeaponSlots!!.first().turretHeading = 270.0
            val world = ctx.world
            for ((idx, typeId) in unitTypes.withIndex()) {
                assertIs<ActionResult.Accepted>(
                    ctx.submit(MoveAction("mv-$typeId", "p1", "u_$typeId", Position(760.0, 140.0 + idx * 140.0), world)),
                )
            }
            var obs = ctx.observe()
            for (s in 0L until 180L) {
                obs = ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            val byId = obs.units.associateBy { it.unitId }
            for (typeId in unitTypes) {
                val u = assertNotNull(byId["u_$typeId"], "Missing unit u_$typeId")
                assertTrue(u.position.x > 160.0, "$typeId must advance East (pos=${u.position})")
                val headingDelta = kotlin.math.abs(ScreenPlane.difference(90.0, u.heading))
                assertTrue(headingDelta < 25.0, "$typeId heading must point East (~90°, actual=${u.heading})")
                val turretDelta = kotlin.math.abs(ScreenPlane.difference(u.heading, u.turretHeading))
                assertTrue(
                    turretDelta < 20.0,
                    "$typeId main turret must return to movement heading instead of freezing at 180° (heading=${u.heading}, turret=${u.turretHeading})",
                )
                u.mechPose?.let { pose ->
                    val torsoDelta = kotlin.math.abs(ScreenPlane.difference(u.heading, pose.forwardHeading))
                    assertTrue(
                        torsoDelta < 20.0,
                        "$typeId mech torso forwardHeading must track movement heading (heading=${u.heading}, torso=${pose.forwardHeading})",
                    )
                }
            }
        } finally {
            ctx.close()
        }
    }
}

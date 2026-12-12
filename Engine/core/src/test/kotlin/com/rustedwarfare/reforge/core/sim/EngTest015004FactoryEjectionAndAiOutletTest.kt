package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.AiMatchContext
import com.rustedwarfare.reforge.core.ai.AiPlacementAdvisor
import com.rustedwarfare.reforge.core.ai.AiRosterIndex
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.TileSetDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.BuildingOverlapEscape
import com.rustedwarfare.reforge.core.navigation.UnitContact
import java.nio.file.Path
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Core & AI regression gate for `ENG-TEST015-004`:
 * 1. Continuous production with rally + idle heavy tanks blocking doorway MUST NOT pause production,
 *    and MUST eject all produced artillery/heavy tanks completely clear of the factory footprint;
 * 2. Concentrically overlapped same-factory capsule/circle units inside a land factory footprint
 *    with `birthRemaining == 0` MUST separate and escape cleanly via `departingProducerFootprintCells`;
 * 3. `AiPlacementAdvisor` MUST keep seaFactory south launch corridors open (never placing two
 *    seaFactories vertically nose-to-back blocking the dock), allowing battleships to launch cleanly;
 * 4. `AiPlacementAdvisor.computeSafeRallyPosition` places rallies well past the factory doorway.
 */
class EngTest015004FactoryEjectionAndAiOutletTest {
    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")
    private val moveContract = MovementContract(16.0, 4.0)

    private fun loadCoreDefinitions(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun openLandMap(w: Int = 50, h: Int = 50): MapDefinition {
        val clear = BlockingGrid(w, h, BooleanArray(w * h))
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(w * h) { 1 },
            blocking = clear,
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h) { true }),
            hoverBlockingOverride = clear,
            overCliffBlockingOverride = clear,
            overCliffWaterBlockingOverride = clear,
        )
    }

    private fun coastalMap(w: Int = 56, h: Int = 56, landRightCol: Int = 18): MapDefinition {
        val tiles = TileSetDefinition(
            firstGid = 1,
            name = "coast",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Path.of("unused.png"),
            blockedTileIds = emptySet(),
            columns = 2,
            tileCount = 2,
            waterTileIds = setOf(1),
        )
        val gids = IntArray(w * h) { idx ->
            val col = idx % w
            if (col <= landRightCol) 1 else 2
        }
        val landBlocked = BooleanArray(w * h) { idx -> (idx % w) > landRightCol }
        val waterBlocked = BooleanArray(w * h) { idx -> (idx % w) <= landRightCol }
        val waterCells = BooleanArray(w * h) { idx -> (idx % w) > landRightCol }
        val clear = BlockingGrid(w, h, BooleanArray(w * h))
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(tiles),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = clear,
            overCliffBlockingOverride = BlockingGrid(w, h, landBlocked),
            overCliffWaterBlockingOverride = clear,
            waterCellsOverride = waterCells,
            nativeLiquidCellsOverride = waterCells,
        )
    }

    private fun buildScenario(
        id: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        credits: Long = 50_000L,
    ): Scenario = Scenario(
        scenarioId = id,
        map = map,
        players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.NONE, "t2"),
        ),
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
        economyContract = EconomyContract(initialBalances = mapOf("p1" to credits, "p2" to 0L)),
    )

    @Test
    fun landFactoryWithRallyAndIdleDoorwayBlockersEjectsAllFiveHeavyUnitsWithoutPausingProduction() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(50, 50)
        val factoryPos = Position(310.0, 210.0)
        // Park 3 idle heavy tanks right in front of the south factory doorway (simulating AI rally/idle congestion).
        val spawns = listOf(
            UnitSpawn("fac1", "p1", "landFactoryT2", factoryPos, 0.0),
            UnitSpawn("blocker1", "p1", "heavyTank", Position(310.0, 265.0), 180.0),
            UnitSpawn("blocker2", "p1", "heavyTank", Position(290.0, 290.0), 180.0),
            UnitSpawn("blocker3", "p1", "heavyTank", Position(330.0, 290.0), 180.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-test015-004-land-eject", map, defs, spawns)),
        ).context
        try {
            val world = ctx.world
            // Set a south rally (same pattern AI uses, disabling the no-rally fan cluster).
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("set-rally", "p1", "fac1", "setRally", world, target = Position(310.0, 420.0))),
            )
            // Queue 5 heavy/slow/capsule units back-to-back without pausing production.
            val queueTypes = listOf("c_artillery", "heavyTank", "c_laserTank", "c_artillery", "heavyTank")
            queueTypes.forEachIndexed { idx, typeId ->
                assertIs<ActionResult.Accepted>(
                    ctx.submit(ProduceAction("prod-$idx", "p1", "fac1", typeId, "a".repeat(30) + "%02d".format(idx), world)),
                )
            }
            var step = 0L
            var producedCount = 0
            while (step < 5200L) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                producedCount = obs.units.count { it.unitId.startsWith("produced:p1:") }
                if (producedCount == queueTypes.size) {
                    // Let the last spawned unit clear the factory footprint.
                    repeat(360) { ctx.advance(Step(step++, 1.0, "sim-tick")) }
                    break
                }
            }
            assertEquals(queueTypes.size, producedCount, "Production must NEVER pause/stall despite doorway blockers")

            val facUnit = ctx.currentStepState.units.getValue("fac1")
            val producedUnits = ctx.currentStepState.units.values.filter { it.unitId.startsWith("produced:p1:") }
            assertEquals(queueTypes.size, producedUnits.size)
            for (u in producedUnits) {
                val stillOverlapping = BuildingOverlapEscape.overlapsProducerFootprint(
                    map, ctx.buildingTerrain, u, facUnit,
                )
                assertFalse(
                    stillOverlapping,
                    "Produced ${u.typeId} (${u.unitId}) must clear factory footprint (pos=${u.position}, speed=${u.speed})",
                )
                assertTrue(
                    u.position.y > facUnit.position.y + 45.0,
                    "Produced ${u.typeId} (${u.unitId}) must eject well past south doorway (pos=${u.position}, fac=${facUnit.position})",
                )
            }
            for (i in producedUnits.indices) {
                for (j in i + 1 until producedUnits.size) {
                    val a = producedUnits[i]
                    val b = producedUnits[j]
                    assertFalse(
                        UnitContact.posesOverlap(
                            a.definition.pairHardCoreShape(b.definition), a.position, a.heading,
                            b.definition.pairHardCoreShape(a.definition), b.position, b.heading,
                        ),
                        "Produced units must settle with zero mutual hard-core overlap: ${a.unitId}@${a.position} vs ${b.unitId}@${b.position}",
                    )
                }
            }
            // Verify the doorway blocker parked directly at (310, 265) was pushed clear out of the exit mouth.
            val b1 = ctx.currentStepState.units.getValue("blocker1")
            assertTrue(
                hypot(b1.position.x - 310.0, b1.position.y - 265.0) > 15.0,
                "Idle doorway blocker1 must yield under factory ejection push (pos=${b1.position})",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun overlappingArtilleryCapsulesInsideLandFactoryWithZeroBirthTimerEscapeCleanly() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(40, 40)
        val factoryPos = Position(250.0, 210.0)
        val spawns = listOf(
            UnitSpawn("fac1", "p1", "landFactoryT2", factoryPos, 0.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-test015-004-capsule-overlap", map, defs, spawns)),
        ).context
        try {
            // Spawn 3 artillery/heavy units directly on top of each other inside the factory, then expire birthRemaining immediately.
            val fac = ctx.currentStepState.units.getValue("fac1")
            val bornIds = mutableListOf<String>()
            for ((idx, typeId) in listOf("c_artillery", "c_artillery", "heavyTank").withIndex()) {
                val born = UnitRegistration.produced(
                    state = ctx.currentStepState,
                    input = ctx.currentScenario!!,
                    factory = fac,
                    completed = ProductionCompletion("fac1", "p1", typeId, "b".repeat(30) + "%02d".format(idx)),
                    map = map,
                    world = ctx.world,
                )
                born.birthRemaining = 0f
                bornIds += born.unitId
            }
            for (step in 0L until 320L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            val bornUnits = bornIds.map { ctx.currentStepState.units.getValue(it) }
            for (u in bornUnits) {
                assertFalse(
                    BuildingOverlapEscape.overlapsProducerFootprint(map, ctx.buildingTerrain, u, fac),
                    "Zero-birth overlapped ${u.typeId} (${u.unitId}) must escape producer footprint (pos=${u.position}, h=${u.heading}, spd=${u.speed})",
                )
            }
            for (i in bornUnits.indices) {
                for (j in i + 1 until bornUnits.size) {
                    val a = bornUnits[i]
                    val b = bornUnits[j]
                    assertFalse(
                        UnitContact.posesOverlap(
                            a.definition.movementCollision, a.position, a.heading,
                            b.definition.movementCollision, b.position, b.heading,
                        ),
                        "Escaped zero-birth units must have zero mutual hull overlap: ${a.unitId}@${a.position} vs ${b.unitId}@${b.position}",
                    )
                }
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun aiSeaFactoryPlacementPreservesDeepSouthLaunchChannelAndNeverStacksFactoriesVertically() {
        val defs = loadCoreDefinitions()
        val map = coastalMap(w = 56, h = 56, landRightCol = 18)
        val firstSeaPos = Position(22 * 20.0 + 10.0, 18 * 20.0 + 10.0) // col 22, row 18 (coastal water)
        val spawns = listOf(
            UnitSpawn("cc1", "p1", "commandCenter", Position(14 * 20.0 + 10.0, 18 * 20.0 + 10.0), 0.0),
            UnitSpawn("b1", "p1", "builder", Position(17 * 20.0 + 10.0, 18 * 20.0 + 10.0), 90.0),
            UnitSpawn("sea1", "p1", "seaFactoryT2", firstSeaPos, 0.0),
            UnitSpawn("enemy_cc", "p2", "commandCenter", Position(14 * 20.0 + 10.0, 50 * 20.0 + 10.0), 0.0),
        )
        val scenario = buildScenario("eng-test015-004-ai-sea-outlet", map, defs, spawns).copy(
            players = listOf(
                Player("p1", PlayerControl.AI, "t1"),
                Player("p2", PlayerControl.AI, "t2"),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(scenario),
        ).context
        try {
            var capturedMatchCtx: AiMatchContext? = null
            var capturedObs: PlayerObservation? = null
            ctx.registerAiController(
                ctx.world,
                "p1",
                object : AiController {
                    override val id: String = "eng-test015-004-probe"
                    override fun onMatchStart(context: AiMatchContext) {
                        capturedMatchCtx = context
                    }
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        capturedObs = observation
                    }
                },
            )
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val aiCtx = assertNotNull(capturedMatchCtx, "AiMatchContext must be captured")
            val obs = assertNotNull(capturedObs, "PlayerObservation must be captured")
            val roster = AiRosterIndex.build(aiCtx)
            val advisor = AiPlacementAdvisor()

            // Verify protected exit cells cover 8 tiles south of sea1's physical footprint.
            val protectedCells = advisor.collectProtectedFactoryExitCells(aiCtx, obs)
            val seaDef = defs.getValue("seaFactoryT2")
            val sea1Phys = ConstructionPlacement.footprint(
                map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight,
                firstSeaPos, seaDef.building!!.footprint, seaDef.building.anchor,
            ).cells
            val sea1MinCol = sea1Phys.minOf { it.first }
            val sea1MaxCol = sea1Phys.maxOf { it.first }
            val sea1PhysMaxRow = sea1Phys.maxOf { it.second }
            for (dr in 1..8) {
                for (c in sea1MinCol..sea1MaxCol) {
                    val key = AiPlacementAdvisor.packCell(c, sea1PhysMaxRow + dr)
                    assertTrue(
                        key in protectedCells,
                        "seaFactory south launch corridor cell ($c, ${sea1PhysMaxRow + dr}) must be protected from overlapping buildings",
                    )
                }
            }

            // Ask AI to place a 2nd seaFactory along the same coastline.
            val second = assertNotNull(
                advisor.selectBuildingPlacement(
                    context = aiCtx,
                    roster = roster,
                    observation = obs,
                    buildingTypeId = "seaFactory",
                    baseAnchor = Position(14 * 20.0 + 10.0, 18 * 20.0 + 10.0),
                    constructorUnitIds = setOf("b1"),
                ),
                "AI must find a valid 2nd seaFactory site along the coast",
            )
            val secondMinCol = second.footprintCells.minOf { it.first }
            val secondMaxCol = second.footprintCells.maxOf { it.first }
            val secondMinRow = second.footprintCells.minOf { it.second }
            val secondMaxRow = second.footprintCells.maxOf { it.second }
            val colsOverlap = secondMaxCol >= sea1MinCol && secondMinCol <= sea1MaxCol
            if (colsOverlap) {
                // If vertically aligned with sea1, it MUST leave >= 8 rows south of sea1 (if below)
                // or >= 5 rows south of sea2 before sea1's north edge (if above).
                val sea1PlaceMinRow = ConstructionPlacement.footprint(
                    map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight,
                    firstSeaPos, seaDef.building.placementFootprint, seaDef.building.anchor,
                ).cells.minOf { it.second }
                val clearBelowSea1 = secondMinRow > sea1PhysMaxRow + 8
                val clearAboveSea1 = secondMaxRow + 5 < sea1PlaceMinRow
                assertTrue(
                    clearBelowSea1 || clearAboveSea1,
                    "2nd seaFactory (${second.position}, rows $secondMinRow..$secondMaxRow) must NEVER plug sea1 dock (rows $sea1PlaceMinRow..$sea1PhysMaxRow)",
                )
            }

            // Verify safe rally points sit well outside the factory doorway (>= 120px land, >= 160px sea).
            val landRally = advisor.computeSafeRallyPosition(
                aiCtx, roster, obs, "landFactory", Position(10 * 20.0 + 10.0, 18 * 20.0 + 10.0),
            )
            assertTrue(
                hypot(landRally.x - 210.0, landRally.y - 370.0) >= 120.0,
                "AI landFactory rally must sit at least 6 tiles away from doorway (rally=$landRally)",
            )
            val seaRally = advisor.computeSafeRallyPosition(
                aiCtx, roster, obs, "seaFactoryT2", firstSeaPos,
            )
            assertTrue(
                hypot(seaRally.x - firstSeaPos.x, seaRally.y - firstSeaPos.y) >= 160.0,
                "AI seaFactory rally must sit at least 8 tiles away from dock (rally=$seaRally)",
            )

            // Spawn both sea1 and AI-selected 2nd seaFactory in a live run and verify battleships launch cleanly from both.
            val sea2Rally = advisor.computeSafeRallyPosition(
                aiCtx, roster, obs, "seaFactoryT2", second.position,
            )
            val launchSpawns = listOf(
                UnitSpawn("sea1", "p1", "seaFactoryT2", firstSeaPos, 0.0),
                UnitSpawn("sea2", "p1", "seaFactoryT2", second.position, 0.0),
            )
            val launchCtx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(buildScenario("eng-test015-004-sea-launch", map, defs, launchSpawns)),
            ).context
            try {
                val w = launchCtx.world
                assertIs<ActionResult.Accepted>(
                    launchCtx.submit(UnitAction("sea1-rally", "p1", "sea1", "setRally", w, target = seaRally)),
                )
                assertIs<ActionResult.Accepted>(
                    launchCtx.submit(UnitAction("sea2-rally", "p1", "sea2", "setRally", w, target = sea2Rally)),
                )
                for (idx in 0 until 3) {
                    assertIs<ActionResult.Accepted>(
                        launchCtx.submit(ProduceAction("ship1-$idx", "p1", "sea1", "battleShip", "c".repeat(30) + "%02d".format(idx), w)),
                    )
                }
                for (idx in 0 until 2) {
                    assertIs<ActionResult.Accepted>(
                        launchCtx.submit(ProduceAction("ship2-$idx", "p1", "sea2", "battleShip", "d".repeat(30) + "%02d".format(idx), w)),
                    )
                }
                var step = 0L
                var ships = 0
                while (step < 5200L) {
                    val o = launchCtx.advance(Step(step++, 1.0, "sim-tick"))
                    ships = o.units.count { it.unitId.startsWith("produced:p1:") }
                    if (ships == 5) {
                        repeat(480) { launchCtx.advance(Step(step++, 1.0, "sim-tick")) }
                        break
                    }
                }
                assertEquals(5, ships, "All 5 battleships across sea1 and sea2 must finish building on schedule")
                val sea1Unit = launchCtx.currentStepState.units.getValue("sea1")
                val sea2Unit = launchCtx.currentStepState.units.getValue("sea2")
                for (u in launchCtx.currentStepState.units.values.filter { it.unitId.startsWith("produced:p1:") }) {
                    val parent = launchCtx.currentStepState.units.getValue(checkNotNull(u.productionOrigin).producerId)
                    assertFalse(
                        BuildingOverlapEscape.overlapsProducerFootprint(map, launchCtx.buildingTerrain, u, parent),
                        "Battleship ${u.unitId} must launch completely clear of ${parent.unitId} (pos=${u.position}, sea1=${sea1Unit.position}, sea2=${sea2Unit.position})",
                    )
                }
            } finally {
                launchCtx.close()
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun centrifugalFactoryEjectionForcePeaksAtCenterAndEjectsSixConcentricUnitsEvenWhenOrdersOverriddenOrStopped() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(50, 50)
        // Part A: verify radial centrifugal force strictly decreases with distance from factory center.
        val centerFacPos = Position(210.0, 210.0)
        val edgeFacPos = Position(510.0, 210.0)
        val gradSpawns = listOf(
            UnitSpawn("fac_c", "p1", "landFactoryT2", centerFacPos, 0.0),
            UnitSpawn("fac_e", "p1", "landFactoryT2", edgeFacPos, 0.0),
        )
        val gradCtx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-test015-004-centrifugal-grad", map, defs, gradSpawns)),
        ).context
        try {
            val facC = gradCtx.currentStepState.units.getValue("fac_c")
            val facE = gradCtx.currentStepState.units.getValue("fac_e")
            val uCenter = UnitRegistration.produced(
                state = gradCtx.currentStepState,
                input = gradCtx.currentScenario!!,
                factory = facC,
                completed = ProductionCompletion("fac_c", "p1", "heavyTank", "0".repeat(31) + "1"),
                map = map,
                world = gradCtx.world,
            )
            uCenter.position = Position(centerFacPos.x, centerFacPos.y + 4.0)
            uCenter.birthRemaining = 0f
            uCenter.centrifugalEjecting = true
            gradCtx.currentStepState.spatialIndex.relocate(uCenter)
            val uEdge = UnitRegistration.produced(
                state = gradCtx.currentStepState,
                input = gradCtx.currentScenario!!,
                factory = facE,
                completed = ProductionCompletion("fac_e", "p1", "heavyTank", "0".repeat(31) + "2"),
                map = map,
                world = gradCtx.world,
            )
            uEdge.position = Position(edgeFacPos.x, edgeFacPos.y + 28.0)
            uEdge.birthRemaining = 0f
            uEdge.centrifugalEjecting = true
            gradCtx.currentStepState.spatialIndex.relocate(uEdge)
            assertIs<ActionResult.Accepted>(gradCtx.submit(StopAction("stop-c", "p1", uCenter.unitId, gradCtx.world)))
            assertIs<ActionResult.Accepted>(gradCtx.submit(StopAction("stop-e", "p1", uEdge.unitId, gradCtx.world)))

            val cBefore = uCenter.position
            val eBefore = uEdge.position
            gradCtx.advance(Step(0L, 1.0, "sim-tick"))
            val cAfter = gradCtx.currentStepState.units.getValue(uCenter.unitId).position
            val eAfter = gradCtx.currentStepState.units.getValue(uEdge.unitId).position
            val cDisp = hypot(cAfter.x - cBefore.x, cAfter.y - cBefore.y)
            val eDisp = hypot(eAfter.x - eBefore.x, eAfter.y - eBefore.y)
            assertTrue(cDisp > 0.5, "Center-trapped unit must receive strong outward centrifugal push: cDisp=$cDisp")
            assertTrue(eDisp > 0.1, "Edge-trapped unit must still receive outward centrifugal push: eDisp=$eDisp")
            assertTrue(
                cDisp > eDisp * 1.4,
                "Centrifugal force must be strictly stronger closer to factory center: cDisp=$cDisp vs eDisp=$eDisp",
            )
        } finally {
            gradCtx.close()
        }

        // Part B: exact screenshot scenario — 6 mixed units stacked concentrically inside landFactoryT2 with
        // birthRemaining=0, AI-overridden/stopped/north orders, and a heavyTank parked at the SE doorway corner.
        val facPos = Position(310.0, 210.0)
        val spawns = listOf(
            UnitSpawn("fac1", "p1", "landFactoryT2", facPos, 0.0),
            UnitSpawn("door_heavy", "p1", "heavyTank", Position(326.0, 252.0), 120.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-test015-004-centrifugal-6stack", map, defs, spawns)),
        ).context
        try {
            val fac = ctx.currentStepState.units.getValue("fac1")
            val stackTypes = listOf("c_artillery", "heavyTank", "c_laserTank", "c_tank", "hoverTank", "heavyTank")
            val stackIds = mutableListOf<String>()
            stackTypes.forEachIndexed { idx, typeId ->
                val born = UnitRegistration.produced(
                    state = ctx.currentStepState,
                    input = ctx.currentScenario!!,
                    factory = fac,
                    completed = ProductionCompletion("fac1", "p1", typeId, "e".repeat(30) + "%02d".format(idx)),
                    map = map,
                    world = ctx.world,
                )
                born.birthRemaining = 0f
                stackIds += born.unitId
            }
            // Overwrite orders to simulate AI/player interference wiping `production-exit:`!
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("stop-0", "p1", stackIds[0], ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("north-1", "p1", stackIds[1], Position(310.0, 80.0), ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("stop-2", "p1", stackIds[2], ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("west-3", "p1", stackIds[3], Position(120.0, 210.0), ctx.world)))

            for (step in 0L until 200L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            val allMobile = (stackIds + "door_heavy").map { ctx.currentStepState.units.getValue(it) }
            for (id in stackIds) {
                val u = ctx.currentStepState.units.getValue(id)
                assertFalse(
                    BuildingOverlapEscape.overlapsProducerFootprint(map, ctx.buildingTerrain, u, fac),
                    "Centrifugal force must eject ${u.typeId} ($id) completely clear of factory within 200 ticks (pos=${u.position}, spd=${u.speed})",
                )
            }
            for (i in allMobile.indices) {
                for (j in i + 1 until allMobile.size) {
                    val a = allMobile[i]
                    val b = allMobile[j]
                    assertFalse(
                        UnitContact.posesOverlap(
                            a.definition.pairHardCoreShape(b.definition), a.position, a.heading,
                            b.definition.pairHardCoreShape(a.definition), b.position, b.heading,
                        ),
                        "Ejected units must have zero residual rigid-core overlap: ${a.unitId}@${a.position} vs ${b.unitId}@${b.position}",
                    )
                }
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun centrifugalFactoryEjectionEscapesSidewaysWhenSouthDoorwaySealedByExternalBuilding() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(40, 40)
        val facPos = Position(310.0, 210.0)
        // Seal the south doorway with another factory directly below (south edge of fac1 is y=240; fac2 occupies y=240..300).
        val wallFacPos = Position(310.0, 270.0)
        val spawns = listOf(
            UnitSpawn("fac1", "p1", "landFactoryT2", facPos, 0.0),
            UnitSpawn("wall_fac", "p1", "landFactoryT2", wallFacPos, 0.0),
        )
        val ctx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(buildScenario("eng-test015-004-sealed-south", map, defs, spawns)),
        ).context
        try {
            val fac1 = ctx.currentStepState.units.getValue("fac1")
            val wallFac = ctx.currentStepState.units.getValue("wall_fac")
            val ids = listOf("heavyTank", "c_artillery", "c_tank").mapIndexed { idx, typeId ->
                val born = UnitRegistration.produced(
                    state = ctx.currentStepState,
                    input = ctx.currentScenario!!,
                    factory = fac1,
                    completed = ProductionCompletion("fac1", "p1", typeId, "f".repeat(30) + "%02d".format(idx)),
                    map = map,
                    world = ctx.world,
                )
                born.birthRemaining = 0f
                assertIs<ActionResult.Accepted>(ctx.submit(StopAction("s-$idx", "p1", born.unitId, ctx.world)))
                born.unitId
            }
            for (step in 0L until 200L) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
            }
            val escaped = ids.map { ctx.currentStepState.units.getValue(it) }
            for (u in escaped) {
                assertFalse(
                    BuildingOverlapEscape.overlapsProducerFootprint(map, ctx.buildingTerrain, u, fac1),
                    "Unit ${u.typeId} (${u.unitId}) must escape fac1 via open sides when south is walled (pos=${u.position})",
                )
                assertFalse(
                    BuildingOverlapEscape.overlapsProducerFootprint(map, ctx.buildingTerrain, u, wallFac),
                    "Centrifugal ejection must NEVER clip into external blocking building wall_fac (pos=${u.position})",
                )
            }
            for (i in escaped.indices) {
                for (j in i + 1 until escaped.size) {
                    val a = escaped[i]
                    val b = escaped[j]
                    assertFalse(
                        UnitContact.posesOverlap(
                            a.definition.movementCollision, a.position, a.heading,
                            b.definition.movementCollision, b.position, b.heading,
                        ),
                        "Sideways-escaped units must settle with zero mutual hull overlap: ${a.unitId}@${a.position} vs ${b.unitId}@${b.position}",
                    )
                }
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun centrifugalFactoryEjectionSyncsAttachedChildrenAndRespectsApronHoldPositionAndConstructingUnits() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(50, 50)

        // Part A: modularSpider (6 default attachmentIds, empty attachmentOffsets) ejected from experimentalLandFactory
        // MUST keep every attached child synchronized with UnitAttachments.position(parent, slot).
        val spiderFacPos = Position(310.0, 210.0)
        val spiderCtx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(
                buildScenario(
                    "eng-test015-004-centrifugal-attachments",
                    map,
                    defs,
                    listOf(UnitSpawn("exp_fac", "p1", "experimentalLandFactory", spiderFacPos, 0.0)),
                ),
            ),
        ).context
        try {
            val fac = spiderCtx.currentStepState.units.getValue("exp_fac")
            val spider = UnitRegistration.produced(
                state = spiderCtx.currentStepState,
                input = spiderCtx.currentScenario!!,
                factory = fac,
                completed = ProductionCompletion("exp_fac", "p1", "modularSpider", "7".repeat(32)),
                map = map,
                world = spiderCtx.world,
            )
            spider.birthRemaining = 0f
            val spiderPeer = UnitRegistration.produced(
                state = spiderCtx.currentStepState,
                input = spiderCtx.currentScenario!!,
                factory = fac,
                completed = ProductionCompletion("exp_fac", "p1", "heavyTank", "6".repeat(32)),
                map = map,
                world = spiderCtx.world,
            )
            spiderPeer.birthRemaining = 0f
            assertTrue(spider.attachmentIds.isNotEmpty(), "modularSpider must have default attached children")
            assertTrue(spider.attachmentOffsets.isEmpty(), "modularSpider default slots have empty attachmentOffsets")
            assertIs<ActionResult.Accepted>(spiderCtx.submit(StopAction("stop-spider", "p1", spider.unitId, spiderCtx.world)))
            assertIs<ActionResult.Accepted>(spiderCtx.submit(StopAction("stop-peer", "p1", spiderPeer.unitId, spiderCtx.world)))

            val startPos = spider.position
            for (step in 0L until 8L) {
                spiderCtx.advance(Step(step, 1.0, "sim-tick"))
                val curParent = spiderCtx.currentStepState.units.getValue(spider.unitId)
                for (cid in curParent.attachmentIds.values) {
                    val child = spiderCtx.currentStepState.units.getValue(cid)
                    val slot = assertNotNull(child.attachment).slot
                    val expected = UnitAttachments.position(curParent, slot)
                    val err = hypot(child.position.x - expected.x, child.position.y - expected.y)
                    assertTrue(
                        err <= 1e-6,
                        "Attached child $cid must stay synced on step $step after centrifugal push (err=$err, child=${child.position}, expected=$expected)",
                    )
                }
            }
            val endParent = spiderCtx.currentStepState.units.getValue(spider.unitId)
            assertTrue(
                hypot(endParent.position.x - startPos.x, endParent.position.y - startPos.y) > 2.0,
                "Stopped modularSpider inside factory must be pushed outward (start=$startPos, end=${endParent.position})",
            )
        } finally {
            spiderCtx.close()
        }

        // Part B: holdPosition unit & actively constructing builder in the doorway apron must NOT be displaced.
        val facPos = Position(310.0, 210.0)
        val holdPos = Position(310.0, 255.0)
        val builderPos = Position(335.0, 255.0)
        val guardCtx = assertIs<InitResult.Accepted>(
            SimulationContext.initialize(
                buildScenario(
                    "eng-test015-004-centrifugal-guards",
                    map,
                    defs,
                    listOf(
                        UnitSpawn("fac1", "p1", "landFactoryT2", facPos, 0.0),
                        UnitSpawn("hold_tank", "p1", "heavyTank", holdPos, 180.0),
                        UnitSpawn("busy_builder", "p1", "builder", builderPos, 180.0),
                    ),
                ),
            ),
        ).context
        try {
            val fac = guardCtx.currentStepState.units.getValue("fac1")
            val holdTank = guardCtx.currentStepState.units.getValue("hold_tank")
            val busyBuilder = guardCtx.currentStepState.units.getValue("busy_builder")
            holdTank.holdPosition = true
            busyBuilder.constructionWorking = true

            val born = UnitRegistration.produced(
                state = guardCtx.currentStepState,
                input = guardCtx.currentScenario!!,
                factory = fac,
                completed = ProductionCompletion("fac1", "p1", "heavyTank", "8".repeat(32)),
                map = map,
                world = guardCtx.world,
            )
            born.birthRemaining = 0f
            // Leave born's natural south production-exit MOVE intact so it genuinely jams against hold_tank & busy_builder.
            for (step in 0L until 180L) {
                // Keep builder marked as actively constructing across ticks to verify centrifugal guard.
                guardCtx.currentStepState.units.getValue("busy_builder").constructionWorking = true
                guardCtx.advance(Step(step, 1.0, "sim-tick"))
            }
            val holdAfter = guardCtx.currentStepState.units.getValue("hold_tank").position
            val builderAfter = guardCtx.currentStepState.units.getValue("busy_builder").position
            assertEquals(holdPos, holdAfter, "holdPosition unit in doorway apron must NOT be pushed by centrifugal ejection")
            assertEquals(builderPos, builderAfter, "Actively constructing builder in doorway apron must NOT be pushed by centrifugal ejection")
            val bornAfter = guardCtx.currentStepState.units.getValue(born.unitId)
            assertFalse(
                BuildingOverlapEscape.overlapsProducerFootprint(map, guardCtx.buildingTerrain, bornAfter, fac),
                "Produced heavyTank must route around holdPosition/constructing doorway units and still clear factory (pos=${bornAfter.position})",
            )
        } finally {
            guardCtx.close()
        }
    }
}

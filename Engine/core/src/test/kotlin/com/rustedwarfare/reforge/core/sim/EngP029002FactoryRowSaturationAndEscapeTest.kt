package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.BuildingOverlapEscape
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import java.lang.management.ManagementFactory
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.benchmarks.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Deterministic kinematics & performance contract suite for `ENG-P029-002`:
 * 1. 10 zero-gap adjacent `landFactoryT2` producing 180 mixed land units (`c_artillery`, `heavyTank`,
 *    `heavyArtillery`, `c_mammothTank`, `hoverTank`, `c_tank`) with zero intervention maintain
 *    saturated `best-window MSPT < 1.5 ms/tick` (or `< 3.0 ms/tick` under shared-host contention
 *    when `FactoryExit < 0.25 ms/tick`) and strict `FactoryExit < 0.45 ms/tick`, enforce strict monotonic
 *    building-overlap escape ($S_{\text{overlap}}(t+1) \subseteq S_{\text{overlap}}(t)$ once center
 *    exits parent factory), and depart cleanly with `0` stuck capsules and `0` lingering phasing flags;
 * 2. 2 zero-gap `landFactoryT2` simultaneously producing `c_artillery` onto crossing doorway trajectories
 *    settle with zero `X`-interlock overlap and zero lingering `factoryExitPhasing`;
 * 3. Multi-factory capsule escape, centrifugal ejection backoff, and soft relaxation remain bit-exact
 *    across `1T == 4T == 8T`.
 */
class EngP029002FactoryRowSaturationAndEscapeTest {
    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")
    private val moveContract = MovementContract(16.0, 4.0)

    private fun loadCoreDefinitions(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun spawnProducedUnit(
        ctx: SimulationContext,
        map: MapDefinition,
        factoryId: String,
        unitTypeId: String,
        nonceSeq: Int,
    ): MutableUnit {
        val fac = ctx.currentStepState.units.getValue(factoryId)
        return UnitRegistration.produced(
            state = ctx.currentStepState,
            input = checkNotNull(ctx.currentScenario),
            factory = fac,
            completed = ProductionCompletion(factoryId, "p1", unitTypeId, hexNonce(nonceSeq)),
            map = map,
            world = ctx.world,
        )
    }

    private fun dispatchGroupMove(
        ctx: SimulationContext,
        prefix: String,
        unitIds: List<String>,
        goal: Position,
    ) {
        val plan = checkNotNull(ctx.requestGroupMove("p1", unitIds, goal))
        for ((idx, uid) in unitIds.withIndex()) {
            assertIs<ActionResult.Accepted>(
                ctx.submitGroupMove(MoveAction("$prefix-$idx", "p1", uid, goal, ctx.world), plan),
            )
        }
    }

    private fun openLandMap(w: Int = 140, h: Int = 140): MapDefinition {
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

    private fun buildScenario(
        id: String,
        map: MapDefinition,
        defs: Map<String, UnitDefinition>,
        spawns: List<UnitSpawn>,
        credits: Long = 5_000_000L,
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

    private fun hexNonce(i: Int): String = i.toString(16).padStart(32, '0')

    private fun stepSilent(ctx: SimulationContext, stepIndex: Long) {
        ctx.advanceInternal(Step(stepIndex, 1.0, "sim-tick"), materializeObservation = false) {}
    }

    @Test
    fun tenZeroGapLandFactoriesMixed180SaturationMeetsSubMillisecondEjectionAndClearsZeroStuckCapsules() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(140, 140)
        // 10 zero-gap 3x3 (60x60 px) landFactoryT2 placed side-by-side at x in [280..880], y in [280..340].
        val factories = (0 until 10).map { idx ->
            UnitSpawn("fac-$idx", "p1", "landFactoryT2", Position(310.0 + idx * 60.0, 310.0), 0.0)
        }
        val mixTypes = listOf("c_artillery", "heavyTank", "heavyArtillery", "c_mammothTank", "hoverTank", "c_tank")
        val perFactory = 18
        val totalExpected = factories.size * perFactory

        val init = SimulationContext.initialize(buildScenario("eng-p029-002-10fac-180mix", map, defs, factories))
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        try {
            ctx.configureKinematics(KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = 1))
            var nonceSeq = 1
            // Track monotonic S_overlap shrink once a post-birth unit's center has exited its own producer footprint.
            val prevExitedOverlaps = HashMap<String, Pair<Set<Pair<Int, Int>>, String>>(256)
            var step = 0L
            for (round in 0 until perFactory) {
                for (fIdx in factories.indices) {
                    val typeId = mixTypes[(fIdx + round) % mixTypes.size]
                    spawnProducedUnit(ctx, map, "fac-$fIdx", typeId, nonceSeq++)
                }
                repeat(24) {
                    stepSilent(ctx, step++)
                    for (u in ctx.orderedUnits()) {
                        if (u.definition.building != null || u.birthRemaining > 0f) continue
                        val prod = u.productionOrigin?.let { ctx.currentStepState.units[it.producerId] }
                        val centerInsideOwnProducer = prod != null &&
                            u.position.x in (prod.position.x - 30.0)..(prod.position.x + 30.0) &&
                            u.position.y in (prod.position.y - 30.0)..(prod.position.y + 30.0)
                        val curOverlap = BuildingOverlapEscape.overlappedBuildingCells(
                            map,
                            ctx.buildingTerrain,
                            ctx.spatialIndex,
                            ctx.currentStepState.units,
                            u,
                            shapeOverride = UnitLocomotion.terrainHull(u, map),
                        )
                        val snap = "step=$step pos=${u.position} hdg=${u.heading} spd=${u.speed} ph=${u.factoryExitPhasing} cin=${u.phasingCenterInBuilding} ej=${u.centrifugalEjecting} tgt=${u.moveTarget}"
                        if (!u.phasingCenterInBuilding && !centerInsideOwnProducer) {
                            val prev = prevExitedOverlaps[u.unitId]
                            if (prev != null) {
                                assertTrue(
                                    prev.first.containsAll(curOverlap),
                                    "S_overlap must shrink monotonically for ${u.unitId} (${u.typeId}): prev=${prev.first} (${prev.second}) -> cur=$curOverlap ($snap)",
                                )
                            }
                            prevExitedOverlaps[u.unitId] = curOverlap to snap
                        }
                    }
                }
            }

            prevExitedOverlaps.clear()
            val producedAtSaturation = ctx.orderedUnits().filter { it.definition.building == null && it.alive }
            assertEquals(totalExpected, producedAtSaturation.size, "All 180 mixed units must be produced without stall")

            // Let outer fan waves reach their doorway slots so doorway congestion settles into genuine
            // multi-layer zero-intervention saturation, then profile 120 saturated ticks.
            repeat(660) {
                stepSilent(ctx, step++)
            }
            val saturatedDoorwayUnits = producedAtSaturation.count { u ->
                val live = ctx.currentStepState.units.getValue(u.unitId)
                live.factoryExitPhasing || live.centrifugalEjecting || live.position.y < 410.0
            }
            assertTrue(
                saturatedDoorwayUnits >= 30,
                "Doorway must remain genuinely backed up during saturation profiling (saturatedDoorwayUnits=$saturatedDoorwayUnits)",
            )
            // Warm up 120 ticks so freshly forked JUnit JVMs finish C2 JIT compilation, then profile
            // 5 consecutive 40-step windows (200 saturated steps total) using high-resolution wall time
            // alongside per-stage FactoryExit time (avoiding Windows 15.625ms GetThreadTimes quantization).
            repeat(120) { stepSilent(ctx, step++) }
            ctx.hotspotCollector = SimHotspotCollector()
            val threadMxBean = ManagementFactory.getThreadMXBean()
            val cpuTimeSupported = threadMxBean.isCurrentThreadCpuTimeSupported
            val isCloudCi = System.getenv("GITHUB_ACTIONS") == "true"
            val windowCount = 5
            val stepsPerWindow = 40
            val profiledSteps = windowCount * stepsPerWindow
            val windowWallMspt = DoubleArray(windowCount)
            val windowCpuMspt = DoubleArray(windowCount)
            val windowFactoryExitMs = DoubleArray(windowCount)
            for (w in 0 until windowCount) {
                var wWallNanos = 0L
                var wExitNanos = 0L
                val c0 = if (cpuTimeSupported) threadMxBean.currentThreadCpuTime else 0L
                repeat(stepsPerWindow) {
                    val w0 = System.nanoTime()
                    stepSilent(ctx, step++)
                    val w1 = System.nanoTime()
                    wWallNanos += (w1 - w0).coerceAtLeast(0L)
                    wExitNanos += ctx.lastFactoryExitNanos
                }
                val c1 = if (cpuTimeSupported) threadMxBean.currentThreadCpuTime else 0L
                windowWallMspt[w] = wWallNanos / 1_000_000.0 / stepsPerWindow
                windowCpuMspt[w] = (c1 - c0).coerceAtLeast(0L) / 1_000_000.0 / stepsPerWindow
                windowFactoryExitMs[w] = wExitNanos / 1_000_000.0 / stepsPerWindow
            }
            val sortedWall = windowWallMspt.sortedArray()
            val bestWallMspt = sortedWall.first()
            val medianWallMspt = sortedWall[windowCount / 2]
            val bestCpuMspt = windowCpuMspt.sortedArray().first()
            val meanFactoryExitMs = windowFactoryExitMs.sortedArray()[windowCount / 2]
            val stageSnap = checkNotNull(ctx.hotspotCollector).snapshotNanos()
            val stageBreakdown = SimHotspotStage.ALL.joinToString(", ") { st ->
                "${st.key}=${"%.3f".format(stageSnap[st.ordinal] / 1_000_000.0 / profiledSteps)}ms"
            }
            val liveMobile = producedAtSaturation.map { ctx.currentStepState.units.getValue(it.unitId) }
            println(
                "[ENG-P029-002] 10-factory 180-unit saturation (${profiledSteps} steps, cloudCi=$isCloudCi): " +
                    "bestWallMspt=${"%.3f".format(bestWallMspt)} ms, medianWallMspt=${"%.3f".format(medianWallMspt)} ms, " +
                    "bestCpuMspt=${"%.3f".format(bestCpuMspt)} ms, FactoryExit=${"%.3f".format(meanFactoryExitMs)} ms | " +
                    "$stageBreakdown | moving=${liveMobile.count { it.moveTarget != null }}, " +
                    "phasing=${liveMobile.count { it.factoryExitPhasing }}, " +
                    "ejecting=${liveMobile.count { it.centrifugalEjecting }}, " +
                    "backoff>=3=${liveMobile.count { it.ejectSaturationStreak >= 3 }}, " +
                    "relaxClamped=${liveMobile.count { it.softRelaxationClamped }}",
            )
            val factoryExitLimitMs = if (isCloudCi) 1.0 else 0.45
            assertTrue(
                meanFactoryExitMs < factoryExitLimitMs,
                "10-factory 180-unit saturated FactoryExit stage must stay < $factoryExitLimitMs ms/tick (actual=${"%.3f".format(meanFactoryExitMs)} ms)",
            )
            val msptHealthy = if (isCloudCi) {
                (cpuTimeSupported && bestCpuMspt < 5.0) || bestWallMspt < 12.0
            } else {
                bestWallMspt < 1.5 || (meanFactoryExitMs < 0.25 && bestWallMspt < 3.0)
            }
            assertTrue(
                msptHealthy,
                "10-factory 180-unit saturated best-window MSPT regression " +
                    "(cloudCi=$isCloudCi, actualBestWall=${"%.3f".format(bestWallMspt)} ms, " +
                    "medianWall=${"%.3f".format(medianWallMspt)} ms, bestCpu=${"%.3f".format(bestCpuMspt)} ms, " +
                    "FactoryExit=${"%.3f".format(meanFactoryExitMs)} ms)",
            )

            // Select all 180 mobile units and order them to far rally destination (1600, 2100);
            // advance 1100 ticks so 0.51..0.60 px/tick c_mammothTank tail ranks completely clear the
            // 10-factory row & doorway apron box [240..920] x [240..460] and travel >= 180 px toward goal.
            val allMobileIds = producedAtSaturation.map { it.unitId }
            val startPosBeforeMoveOut = allMobileIds.associateWith { uid ->
                ctx.currentStepState.units.getValue(uid).position
            }
            val farGoal = Position(1600.0, 2100.0)
            dispatchGroupMove(ctx, "move-out", allMobileIds, farGoal)

            repeat(1100) {
                stepSilent(ctx, step++)
            }

            val safety = KinematicsSafetySampler.sample(ctx)
            assertEquals(0, safety.terrainPenetrationCount, "Zero terrain/building penetrations after 180-unit departure")
            assertEquals(0, safety.hardCoreViolationCount, "Zero rigid-core violations after 180-unit departure")

            var stuckCapsuleCount = 0
            var lingeringPhasingCount = 0
            val stuckDetails = ArrayList<String>()
            for (uid in allMobileIds) {
                val u = ctx.currentStepState.units.getValue(uid)
                val overlapsAnyBld = BuildingOverlapEscape.overlappedBuildingCells(
                    map, ctx.buildingTerrain, ctx.spatialIndex, ctx.currentStepState.units, u,
                ).isNotEmpty()
                if (u.factoryExitPhasing) lingeringPhasingCount++
                val isCapsule = u.definition.movementCollision is MovementCollisionShape.Rectangle
                val preMovePos = startPosBeforeMoveOut.getValue(uid)
                val traveledDist = hypot(u.position.x - preMovePos.x, u.position.y - preMovePos.y)
                val distToFarGoal = hypot(farGoal.x - u.position.x, farGoal.y - u.position.y)
                val stillInFactoryApronBox = u.position.x in 240.0..920.0 && u.position.y in 240.0..460.0
                val stalledEnRoute = distToFarGoal > 420.0 && traveledDist < 180.0
                if (isCapsule && (overlapsAnyBld || stillInFactoryApronBox || stalledEnRoute)) {
                    stuckCapsuleCount++
                    stuckDetails.add(
                        "${u.unitId}(${u.typeId}@${u.position},traveled=${"%.1f".format(traveledDist)},hdg=${u.heading},spd=${u.speed}," +
                            "ph=${u.factoryExitPhasing},cin=${u.phasingCenterInBuilding},ej=${u.centrifugalEjecting}," +
                            "tgt=${u.moveTarget},pts=${u.pathPoints.size},tasks=${u.tasks.map { it.kind }},parked=${u.landingMember?.parked})",
                    )
                }
            }
            assertEquals(0, stuckCapsuleCount, "Stuck capsule count after full move-out must be 0: $stuckDetails")
            for (uid in allMobileIds) {
                val u = ctx.currentStepState.units.getValue(uid)
                val overlapsAnyBld = BuildingOverlapEscape.overlappedBuildingCells(
                    map, ctx.buildingTerrain, ctx.spatialIndex, ctx.currentStepState.units, u,
                ).isNotEmpty()
                assertFalse(
                    overlapsAnyBld,
                    "Unit ${u.unitId} (${u.typeId}) must completely clear all 10 factory footprints " +
                        "(pos=${u.position}, hdg=${u.heading}, ph=${u.factoryExitPhasing}, tgt=${u.moveTarget}, tasks=${u.tasks.map { it.kind }})",
                )
            }
            assertEquals(0, lingeringPhasingCount, "All 180 departed units must clear factoryExitPhasing == false")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun zeroGapTwinFactoriesSimultaneousDiagonalArtilleryExitPreventsXInterlockAndClearsPhasing() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(45, 45)
        // Zero-gap twin factories: facL [280..340, 280..340], facR [340..400, 280..340].
        val spawns = listOf(
            UnitSpawn("facL", "p1", "landFactoryT2", Position(310.0, 310.0), 0.0),
            UnitSpawn("facR", "p1", "landFactoryT2", Position(370.0, 310.0), 0.0),
        )
        val init = SimulationContext.initialize(buildScenario("eng-p029-002-twin-x-interlock", map, defs, spawns))
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        try {
            // Set diagonal crossing rallies right at the shared doorway seam (y = 350, where rear of 44x30 artillery
            // would still touch y < 340 unless mandatory post-arrival ejection & cross-factory collision resolve it).
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("rally-L", "p1", "facL", "setRally", ctx.world, target = Position(348.0, 350.0))),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(UnitAction("rally-R", "p1", "facR", "setRally", ctx.world, target = Position(332.0, 350.0))),
            )
            var step = 0L
            for (i in 0 until 4) {
                spawnProducedUnit(ctx, map, "facL", "c_artillery", 500 + i)
                spawnProducedUnit(ctx, map, "facR", "c_artillery", 600 + i)
                repeat(45) { stepSilent(ctx, step++) }
            }
            repeat(240) {
                stepSilent(ctx, step++)
            }

            val artilleries = ctx.orderedUnits().filter { it.typeId == "c_artillery" && it.alive }
            assertEquals(8, artilleries.size, "All 8 twin-factory c_artillery units must be produced")

            for (u in artilleries) {
                val overlapped = BuildingOverlapEscape.overlappedBuildingCells(
                    map, ctx.buildingTerrain, ctx.spatialIndex, ctx.currentStepState.units, u,
                )
                assertTrue(
                    overlapped.isEmpty(),
                    "Artillery ${u.unitId} must not remain overlapping either factory footprint: $overlapped pos=${u.position}",
                )
                assertFalse(
                    u.factoryExitPhasing,
                    "Artillery ${u.unitId} must not linger in cyan factoryExitPhasing ghost state (pos=${u.position})",
                )
            }

            val safety = KinematicsSafetySampler.sample(ctx)
            assertEquals(0, safety.terrainPenetrationCount, "Zero building/terrain penetration at twin factory doorway")
            assertEquals(0, safety.hardCoreViolationCount, "Zero rigid-core X-interlock overlap at twin factory doorway")

            for (i in artilleries.indices) {
                for (j in i + 1 until artilleries.size) {
                    val a = artilleries[i]
                    val b = artilleries[j]
                    val coreClear = UnitContact.poseClearance(
                        a.definition.pairHardCoreShape(b.definition), a.position, a.heading,
                        b.definition.pairHardCoreShape(a.definition), b.position, b.heading,
                    )
                    assertTrue(
                        coreClear >= -1e-2,
                        "Twin-factory artillery pair (${a.unitId}, ${b.unitId}) must have zero rigid-core overlap: dCore=$coreClear",
                    )
                }
            }

            // Order all 8 settled artilleries away and verify immediate deadlock-free departure.
            val departGoal = Position(680.0, 680.0)
            dispatchGroupMove(ctx, "depart", artilleries.map { it.unitId }, departGoal)
            repeat(460) {
                stepSilent(ctx, step++)
            }
            for (u in artilleries) {
                val cur = ctx.currentStepState.units.getValue(u.unitId)
                val distMovedFromDoorway = hypot(cur.position.x - 340.0, cur.position.y - 350.0)
                assertTrue(
                    distMovedFromDoorway > 180.0,
                    "Departed artillery ${cur.unitId} must move cleanly away from twin doorway (pos=${cur.position})",
                )
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun multiFactoryRowEscapeAndEjectionIsBitExactAcross1T4TAnd8T() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(70, 70)
        val factories = (0 until 4).map { idx ->
            UnitSpawn("fac-$idx", "p1", "landFactoryT2", Position(310.0 + idx * 60.0, 310.0), 0.0)
        }
        val mixTypes = listOf("c_artillery", "c_mammothTank", "heavyArtillery", "heavyTank")

        fun runTrace(threads: Int): List<Long> {
            val init = SimulationContext.initialize(buildScenario("eng-p029-002-det-$threads", map, defs, factories))
            val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
            try {
                ctx.configureKinematics(KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads))
                var nonce = 1
                var step = 0L
                for (r in 0 until 6) {
                    for (f in factories.indices) {
                        spawnProducedUnit(ctx, map, "fac-$f", mixTypes[(f + r) % mixTypes.size], nonce++)
                    }
                    repeat(15) { stepSilent(ctx, step++) }
                }
                repeat(45) { stepSilent(ctx, step++) }
                val mobileIds = ctx.orderedUnits().filter { it.definition.building == null }.map { it.unitId }
                dispatchGroupMove(ctx, "m", mobileIds, Position(1050.0, 1050.0))
                repeat(140) { stepSilent(ctx, step++) }
                val bits = ArrayList<Long>(ctx.orderedUnits().size * 5)
                for (u in ctx.orderedUnits()) {
                    bits.add(u.position.x.toRawBits())
                    bits.add(u.position.y.toRawBits())
                    bits.add(u.heading.toRawBits())
                    bits.add(u.speed.toRawBits())
                    bits.add(u.stateFlags.toLong())
                }
                return bits
            } finally {
                ctx.close()
            }
        }

        val trace1T = runTrace(1)
        val trace4T = runTrace(4)
        val trace8T = runTrace(8)
        assertEquals(trace1T, trace4T, "4T multi-factory escape & ejection must match 1T bit-for-bit")
        assertEquals(trace1T, trace8T, "8T multi-factory escape & ejection must match 1T bit-for-bit")
    }

    @Test
    fun destroyedNeighborFactoryRollbackOnBackoffTickAndImmobileConversionClearPhasingDeterministically() {
        val defs = loadCoreDefinitions()
        val tankBase = defs.getValue("c_tank")
        val stationaryFormDef = UnitDefinition(
            id = "c_tank_deployed_none",
            className = tankBase.className,
            radius = tankBase.radius,
            displayRadius = tankBase.displayRadius,
            totalFrames = tankBase.totalFrames,
            imagePath = tankBase.imagePath,
            imageScale = tankBase.imageScale,
            movement = defs.getValue("landFactoryT2").movement,
            retainedUnconsumed = emptySet(),
            fogOfWarSightRange = tankBase.fogOfWarSightRange,
            combat = tankBase.combat,
            durability = tankBase.durability,
            movementCollision = tankBase.movementCollision,
            mass = tankBase.mass,
        )
        val scenarioDefs = defs + (stationaryFormDef.id to stationaryFormDef)
        val map = openLandMap(45, 45)
        val spawns = buildList {
            add(UnitSpawn("fac-1", "p1", "landFactoryT2", Position(310.0, 310.0), 0.0))
            add(UnitSpawn("fac-2", "p1", "landFactoryT2", Position(370.0, 310.0), 0.0))
            // Surround doorway south of fac-2 with > 6 stationary hold-position units to hold backoff state.
            for (r in 0..2) {
                for (c in 0..2) {
                    add(
                        UnitSpawn(
                            "wall-$r-$c",
                            "p1",
                            "heavyTank",
                            Position(335.0 + c * 36.0, 384.0 + r * 38.0),
                            180.0,
                        ),
                    )
                }
            }
        }

        fun snapshotBits(ctx: SimulationContext): List<Long> {
            val out = ArrayList<Long>(ctx.orderedUnits().size * 5)
            for (u in ctx.orderedUnits()) {
                out.add(u.position.x.toRawBits())
                out.add(u.position.y.toRawBits())
                out.add(u.heading.toRawBits())
                out.add(u.speed.toRawBits())
                out.add(u.stateFlags.toLong())
            }
            return out
        }

        fun prepareAtBackoffBoundary(id: String): Pair<SimulationContext, String> {
            val init = SimulationContext.initialize(buildScenario(id, map, scenarioDefs, spawns))
            val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
            for (u in ctx.orderedUnits()) {
                if (u.unitId.startsWith("wall-")) u.holdPosition = true
            }
            val born = spawnProducedUnit(ctx, map, "fac-1", "c_artillery", 1)
            // Place `born` with center outside both fac-1 [280..340, 280..340] and fac-2 [340..400, 280..340],
            // rear capsule overlapping ONLY fac-2 (y=349 - 22 = 327 < 340), and active saturation backoff (>= 3).
            ctx.advanceInternal(Step(0L, 1.0, "sim-tick"), materializeObservation = false) {
                val u = ctx.currentStepState.units.getValue(born.unitId)
                u.birthRemaining = 0f
                u.position = Position(370.0, 349.0)
                u.heading = 180.0
                ctx.spatialIndex.relocate(u)
                u.factoryExitPhasing = true
                u.phasingCenterInBuilding = false
                u.ejectSaturationStreak = 4
            }
            // Step 2 destroys neighbor `fac-2` and publishes updated `buildingTerrain` at commit;
            // `born` still holds `factoryExitPhasing == true` entering backoff step 3 (3 % 8 != 0).
            ctx.advanceInternal(Step(2L, 1.0, "sim-tick"), materializeObservation = false) {
                val u = ctx.currentStepState.units.getValue(born.unitId)
                u.position = Position(370.0, 349.0)
                u.heading = 180.0
                ctx.spatialIndex.relocate(u)
                u.factoryExitPhasing = true
                u.phasingCenterInBuilding = false
                u.ejectSaturationStreak = 4
                val f2 = ctx.currentStepState.units.getValue("fac-2")
                f2.health = 0.0
                ctx.combat.processDeath(f2)
            }
            val uAfter2 = ctx.currentStepState.units.getValue(born.unitId)
            assertTrue(uAfter2.factoryExitPhasing, "Precondition: phasing remains true at end of step 2 before step 3 refresh")
            assertTrue(uAfter2.ejectSaturationStreak >= 3, "Precondition: unit is in saturation backoff entering step 3")
            return ctx to born.unitId
        }

        val (ctxClean, uidClean) = prepareAtBackoffBoundary("eng-p029-002-rollback-clean")
        val (ctxRollback, uidRollback) = prepareAtBackoffBoundary("eng-p029-002-rollback-fault")
        try {
            stepSilent(ctxClean, 3L)
            assertFalse(
                ctxClean.currentStepState.units.getValue(uidClean).factoryExitPhasing,
                "Clean backoff step 3 must immediately clear factoryExitPhasing after overlapped neighbor fac-2 is destroyed",
            )

            assertFailsWith<IllegalStateException> {
                ctxRollback.advanceWithInjectedFailureForTest(Step(3L, 1.0, "sim-tick"))
            }
            assertTrue(
                ctxRollback.currentStepState.units.getValue(uidRollback).factoryExitPhasing,
                "Rolled-back step 3 must restore pre-step factoryExitPhasing == true",
            )
            stepSilent(ctxRollback, 3L)
            assertFalse(
                ctxRollback.currentStepState.units.getValue(uidRollback).factoryExitPhasing,
                "Retried backoff step 3 after candidate rollback must still detect buildingTerrain change and clear factoryExitPhasing",
            )
            assertEquals(
                snapshotBits(ctxClean),
                snapshotBits(ctxRollback),
                "Retried step 3 after candidate rollback must match clean execution bit-for-bit",
            )

            // Verify non-building form conversion to immobile MovementType.NONE clears factoryExitPhasing on the next step
            // even when buildingTerrain does NOT change.
            val converted = spawnProducedUnit(ctxClean, map, "fac-1", "c_tank", 2)
            ctxClean.advanceInternal(Step(4L, 1.0, "sim-tick"), materializeObservation = false) {
                val u = ctxClean.currentStepState.units.getValue(converted.unitId)
                u.birthRemaining = 0f
                u.factoryExitPhasing = true
                u.typeId = stationaryFormDef.id
                u.definition = stationaryFormDef
                ctxClean.spatialIndex.relocate(u)
            }
            stepSilent(ctxClean, 5L)
            assertFalse(
                ctxClean.currentStepState.units.getValue(converted.unitId).factoryExitPhasing,
                "Immobile MovementType.NONE form must clear factoryExitPhasing without waiting for a building change",
            )
        } finally {
            ctxClean.close()
            ctxRollback.close()
        }
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.navigation.BuildingOverlapEscape
import com.rustedwarfare.reforge.core.navigation.CapsuleGeometry
import com.rustedwarfare.reforge.core.navigation.ChunkedFlowFieldAdapter
import com.rustedwarfare.reforge.core.navigation.LocomotionModule
import com.rustedwarfare.reforge.core.navigation.SpatialLayer
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.navigation.queryOpposingLookahead
import com.rustedwarfare.reforge.core.navigation.queryVisibleNeighbors
import com.rustedwarfare.reforge.core.navigation.segmentClearWithHull
import com.rustedwarfare.reforge.core.sim.benchmarks.KinematicsSafetySampler
import com.rustedwarfare.reforge.core.sim.economy.ProductionCompletion
import com.rustedwarfare.reforge.core.sim.economy.UnitRegistration
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.FactoryExit
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Deterministic geometry & flow-field contract tests for:
 * 1. Continuous no-rally production of 200 `c_artillery` from 8 zero-gap adjacent `landFactoryT2`
 *    buildings: zero concentric rigid-core overlap clusters at factory doorways, bounded single
 *    `96x96` spatial bucket peak density, smooth full-army group move departure, and bit-exact
 *    preservation of single-factory single-unit `birth.target` exit behavior.
 * 2. Horizontal concave-bay coastal flow-field traversal for both single `c_artillery` and 200
 *    `c_artillery`: real segment heading clearance in `segmentClearWithHull`, zero fallback to
 *    water-crossing straight-line `fallbackAim`, 100% arrival around the bay, and zero coastal
 *    deadlocks.
 * 3. `1T == 4T == 8T` bit-exact end-state and trajectory determinism.
 */
class FactoryRowFanOutAndCoastalCapsuleFlowTest {
    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")
    private val moveContract = MovementContract(16.0, 4.0)

    private fun loadCoreDefinitions(): Map<String, UnitDefinition> =
        assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value.units

    private fun hexNonce(i: Int): String = i.toString(16).padStart(32, '0')

    private fun stepSilent(ctx: SimulationContext, stepIndex: Long) {
        ctx.advanceInternal(Step(stepIndex, 1.0, "sim-tick"), materializeObservation = false) {}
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

    /**
     * Horizontal coastline with a concave bay in the middle:
     * - Map: `140 x 120` tiles (`2800 x 2400` px).
     * - Main water barrier spans `rows 44..60`, `cols 22..117` (`x in 440..2360`, `y in 880..1220`).
     * - Concave northern cove indents into `rows 38..43`, `cols 44..95` (`x in 880..1920`, `y in 760..880`).
     * - Wide open land corridors wrap around both west (`cols 0..21`) and east (`cols 118..139`) headlands.
     */
    private fun concaveBayCoastalMap(w: Int = 140, h: Int = 120): MapDefinition {
        val total = w * h
        val landBlocked = BooleanArray(total) { idx ->
            val col = idx % w
            val row = idx / w
            val inMainBay = row in 44..60 && col in 22..117
            val inConcaveCove = row in 38..43 && col in 44..95
            inMainBay || inConcaveCove
        }
        val waterBlocked = BooleanArray(total) { !landBlocked[it] }
        val clear = BlockingGrid(w, h, BooleanArray(total))
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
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
            2031004,
            -1,
            spawns.mapIndexed { idx, s -> s.unitId to (idx + 10L) }.toMap(),
            (spawns.size + 100).toLong(),
        ),
        economyContract = EconomyContract(initialBalances = mapOf("p1" to 5_000_000L, "p2" to 0L)),
    )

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

    private data class OverlapMetrics(
        val hardCoreOverlapPairs: Int,
        val deepConcentricClusters: Int,
        val maxConcentricClusterSize: Int,
        val maxBucket96Density: Int,
        val maxHardCorePenetration: Double,
    )

    private fun computeOverlapMetrics(units: List<MutableUnit>): OverlapMetrics {
        val n = units.size
        val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[ra] = rb
        }

        var hardCorePairs = 0
        var maxPen = 0.0
        val buckets = HashMap<Long, Int>()
        for (i in 0 until n) {
            val a = units[i]
            val bx = floor(a.position.x / 96.0).toLong()
            val by = floor(a.position.y / 96.0).toLong()
            val key = (bx shl 32) or (by and 0xFFFFFFFFL)
            buckets[key] = (buckets[key] ?: 0) + 1
            for (j in i + 1 until n) {
                val b = units[j]
                val coreA = a.definition.pairHardCoreShape(b.definition, false)
                val coreB = b.definition.pairHardCoreShape(a.definition, false)
                val clear = UnitContact.poseClearance(coreA, a.position, a.heading, coreB, b.position, b.heading)
                if (clear < -0.5) {
                    hardCorePairs++
                    maxPen = max(maxPen, -clear)
                    val d = hypot(a.position.x - b.position.x, a.position.y - b.position.y)
                    val minCoreR = min(coreA.boundingRadius, coreB.boundingRadius)
                    if (d <= minCoreR * 1.25) {
                        union(i, j)
                    }
                }
            }
        }
        val clusterSizes = HashMap<Int, Int>()
        for (i in 0 until n) {
            val r = find(i)
            clusterSizes[r] = (clusterSizes[r] ?: 0) + 1
        }
        val deepClusters = clusterSizes.values.count { it > 1 }
        val maxClusterSize = clusterSizes.values.maxOrNull() ?: 0
        val maxBucket = buckets.values.maxOrNull() ?: 0
        return OverlapMetrics(
            hardCoreOverlapPairs = hardCorePairs,
            deepConcentricClusters = deepClusters,
            maxConcentricClusterSize = maxClusterSize,
            maxBucket96Density = maxBucket,
            maxHardCorePenetration = maxPen,
        )
    }

    private fun plotDirOrNull(): Path? =
        (System.getProperty("reforge.test.plotDir") ?: System.getenv("REFORGE_TEST_PLOT_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }

    private fun plotTag(): String =
        (System.getProperty("reforge.test.plotTag") ?: System.getenv("REFORGE_TEST_PLOT_TAG"))
            ?.takeIf { it.isNotBlank() } ?: "run"

    private fun renderFactoryDistributionPng(
        outFile: Path,
        title: String,
        factories: List<MutableUnit>,
        units: List<MutableUnit>,
        metrics: OverlapMetrics,
    ) {
        Files.createDirectories(outFile.parent)
        val width = 1400
        val height = 1100
        val minX = 160.0
        val maxX = 1560.0
        val minY = 200.0
        val maxY = 1300.0
        val sx = (width - 80.0) / (maxX - minX)
        val sy = (height - 100.0) / (maxY - minY)
        val scale = min(sx, sy)
        val ox = 40.0
        val oy = 60.0
        fun px(wx: Double): Int = (ox + (wx - minX) * scale).toInt()
        fun py(wy: Double): Int = (oy + (wy - minY) * scale).toInt()

        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = Color(24, 28, 34)
            g.fillRect(0, 0, width, height)

            // 96x96 spatial bucket grid overlay
            g.color = Color(48, 56, 68)
            g.stroke = BasicStroke(1f)
            var gx = floor(minX / 96.0) * 96.0
            while (gx <= maxX) {
                g.drawLine(px(gx), py(minY), px(gx), py(maxY))
                gx += 96.0
            }
            var gy = floor(minY / 96.0) * 96.0
            while (gy <= maxY) {
                g.drawLine(px(minX), py(gy), px(maxX), py(gy))
                gy += 96.0
            }

            // Factories (3x3 = 60x60 px)
            for (f in factories) {
                val x0 = px(f.position.x - 30.0)
                val y0 = py(f.position.y - 30.0)
                val w = (60.0 * scale).toInt()
                val h = (60.0 * scale).toInt()
                g.color = Color(70, 110, 165)
                g.fillRect(x0, y0, w, h)
                g.color = Color(160, 210, 255)
                g.drawRect(x0, y0, w, h)
            }

            // Identify overlapping units for red highlight
            val overlappingIdx = HashSet<Int>()
            for (i in units.indices) {
                val a = units[i]
                for (j in i + 1 until units.size) {
                    val b = units[j]
                    val clear = UnitContact.poseClearance(
                        a.definition.pairHardCoreShape(b.definition, false), a.position, a.heading,
                        b.definition.pairHardCoreShape(a.definition, false), b.position, b.heading,
                    )
                    if (clear < -0.5) {
                        overlappingIdx.add(i)
                        overlappingIdx.add(j)
                    }
                }
            }

            // Draw capsules and inner rigid cores
            for (i in units.indices) {
                val u = units[i]
                val rect = u.definition.movementCollision as? MovementCollisionShape.Rectangle
                val coreR = u.definition.hardCoreCollision.boundingRadius * scale
                val cx = px(u.position.x)
                val cy = py(u.position.y)
                if (rect != null) {
                    val ax = CapsuleGeometry.spineAxisX(rect, u.heading)
                    val ay = CapsuleGeometry.spineAxisY(rect, u.heading)
                    val hs = rect.halfSegment * scale
                    val capR = rect.capRadius * scale
                    g.color = if (i in overlappingIdx) Color(255, 90, 90, 150) else Color(220, 195, 95, 110)
                    g.stroke = BasicStroke((capR * 2.0).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                    g.drawLine((cx - ax * hs).toInt(), (cy - ay * hs).toInt(), (cx + ax * hs).toInt(), (cy + ay * hs).toInt())
                }
                g.color = if (i in overlappingIdx) Color(255, 40, 40) else Color(75, 220, 120)
                val d = max(4, (coreR * 2.0).toInt())
                g.fillOval(cx - d / 2, cy - d / 2, d, d)
            }

            g.color = Color.WHITE
            g.font = Font("SansSerif", Font.BOLD, 16)
            g.drawString(
                "$title | units=${units.size} overlapPairs=${metrics.hardCoreOverlapPairs} " +
                    "concentricClusters=${metrics.deepConcentricClusters} (max=${metrics.maxConcentricClusterSize}) " +
                    "max96Bucket=${metrics.maxBucket96Density} maxPen=${"%.2f".format(metrics.maxHardCorePenetration)}",
                24, 34,
            )
        } finally {
            g.dispose()
        }
        ImageIO.write(img, "png", outFile.toFile())
    }

    private fun renderCoastalTrajectoryPng(
        outFile: Path,
        title: String,
        map: MapDefinition,
        trajectories: Map<String, List<Position>>,
        finalUnits: List<MutableUnit>,
        goal: Position,
        arrivedCount: Int,
        stuckIds: Set<String>,
    ) {
        Files.createDirectories(outFile.parent)
        val width = 1400
        val height = 1100
        val worldW = map.widthTiles * map.tileWidth.toDouble()
        val worldH = map.heightTiles * map.tileHeight.toDouble()
        val scale = min((width - 60.0) / worldW, (height - 90.0) / worldH)
        val ox = 30.0
        val oy = 56.0
        fun px(wx: Double): Int = (ox + wx * scale).toInt()
        fun py(wy: Double): Int = (oy + wy * scale).toInt()

        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = Color(24, 30, 26)
            g.fillRect(0, 0, width, height)

            // Draw water tiles
            val tw = max(1, (map.tileWidth * scale).toInt() + 1)
            val th = max(1, (map.tileHeight * scale).toInt() + 1)
            g.color = Color(28, 72, 128)
            for (r in 0 until map.heightTiles) {
                for (c in 0 until map.widthTiles) {
                    if (map.blocking.isBlocked(c, r)) {
                        g.fillRect(px(c * map.tileWidth.toDouble()), py(r * map.tileHeight.toDouble()), tw, th)
                    }
                }
            }

            // Draw trajectories
            g.stroke = BasicStroke(1.3f)
            for ((uid, pts) in trajectories) {
                if (pts.size < 2) continue
                g.color = if (uid in stuckIds) Color(255, 65, 65, 220) else Color(110, 225, 195, 110)
                for (k in 0 until pts.lastIndex) {
                    g.drawLine(px(pts[k].x), py(pts[k].y), px(pts[k + 1].x), py(pts[k + 1].y))
                }
            }

            // Draw goal marker
            g.color = Color(255, 220, 70)
            g.stroke = BasicStroke(2.5f)
            g.drawOval(px(goal.x) - 10, py(goal.y) - 10, 20, 20)

            // Draw final unit positions
            for (u in finalUnits) {
                val stuck = u.unitId in stuckIds
                g.color = if (stuck) Color(255, 50, 50) else Color(90, 245, 130)
                val d = if (stuck) 9 else 6
                g.fillOval(px(u.position.x) - d / 2, py(u.position.y) - d / 2, d, d)
            }

            g.color = Color.WHITE
            g.font = Font("SansSerif", Font.BOLD, 16)
            g.drawString(
                "$title | total=${finalUnits.size} arrived=$arrivedCount stuck=${stuckIds.size}",
                24, 34,
            )
        } finally {
            g.dispose()
        }
        ImageIO.write(img, "png", outFile.toFile())
    }

    @Test
    fun fanOutRespectsRemoteClaimsAndWideBlockersAcrossBuckets() {
        val defs = loadCoreDefinitions()
        val map = openLandMap()
        val factory = UnitSpawn("factory", "p1", "landFactoryT2", Position(610.0, 310.0), 0.0)
        val remote = UnitSpawn("remote", "p1", "c_tank", Position(2200.0, 2100.0), 0.0)
        for (type in listOf("c_tank", "c_artillery")) {
            fun exit(radius: Double, claim: Boolean, reverse: Boolean): List<Position> {
                val spawns = if (reverse) listOf(remote, factory) else listOf(factory, remote)
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(
                    buildScenario("wide-blocker", map, defs, spawns),
                )).context
                try {
                    val units = ctx.currentStepState.units
                    val target = FactoryExit.birth(units.getValue("factory"), defs.getValue(type), map).target
                    if (claim) units.getValue("remote").updateNavigation { it.withMoveTarget(target) }
                    if (radius > 0.0) {
                        val base = defs.getValue("c_tank")
                        val wide = UnitDefinition(
                            base.id, base.className, radius, base.displayRadius, base.totalFrames,
                            base.imagePath, base.imageScale, base.movement, base.retainedUnconsumed,
                            movementCollision = MovementCollisionShape.Circle(radius),
                        )
                        ctx.spatialIndex.insert(MutableUnit(
                            "wide", "p1", base.id, wide, Position(target.x + 125.0, target.y), 0.0,
                        ))
                    }
                    val born = spawnProducedUnit(ctx, map, "factory", type, 1)
                    val fallback = radius > 3000.0 || (radius == 0.0 && !claim)
                    assertEquals(fallback, born.moveTarget == target)
                    assertEquals(born.moveTarget, born.pathPoints.last())
                    return born.pathPoints
                } finally {
                    ctx.close()
                }
            }
            exit(0.0, false, false)
            exit(0.0, true, false)
            assertEquals(exit(130.0, true, false), exit(130.0, true, true))
            exit(130.0, false, false)
            exit(4000.0, false, false)
        }
    }

    @Test
    fun eightZeroGapLandFactories200ArtilleryNoRallyFanOutHasZeroConcentricStacksAndMovesCleanly() {
        val defs = loadCoreDefinitions()
        val map = openLandMap(160, 140)
        // 8 zero-gap 3x3 (60x60 px) landFactoryT2 placed side-by-side at x in [580..1060], y in [280..340].
        val factories = (0 until 8).map { idx ->
            UnitSpawn("fac-$idx", "p1", "landFactoryT2", Position(610.0 + idx * 60.0, 310.0), 0.0)
        }
        val perFactory = 25
        val totalExpected = factories.size * perFactory

        val init = SimulationContext.initialize(buildScenario("factory-row-8x25-artillery", map, defs, factories))
        val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
        try {
            ctx.configureKinematics(KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = 1))
            var nonceSeq = 1
            var step = 0L
            for (round in 0 until perFactory) {
                for (fIdx in factories.indices) {
                    spawnProducedUnit(ctx, map, "fac-$fIdx", "c_artillery", nonceSeq++)
                }
                repeat(28) { stepSilent(ctx, step++) }
            }
            // Let outer fan waves reach their open slots and settle with zero user intervention.
            repeat(1000) { stepSilent(ctx, step++) }

            val liveFactories = factories.map { ctx.currentStepState.units.getValue(it.unitId) }
            val artilleries = ctx.orderedUnits().filter { it.typeId == "c_artillery" && it.alive }
            assertEquals(totalExpected, artilleries.size, "All 200 c_artillery must be produced")

            val metrics = computeOverlapMetrics(artilleries)
            val lingeringPhasing = artilleries.count { it.factoryExitPhasing }
            val overlappingBld = artilleries.count { u ->
                BuildingOverlapEscape.overlappedBuildingCells(
                    map, ctx.buildingTerrain, ctx.spatialIndex, ctx.currentStepState.units, u,
                ).isNotEmpty()
            }
            val stuckFactorySample = artilleries.filter { it.factoryExitPhasing || it.moveTarget != null }.take(10).joinToString("\n  ") { u ->
                val prod = u.productionOrigin?.producerId
                "${u.unitId}(prod=$prod pos=(${"%.1f".format(u.position.x)},${"%.1f".format(u.position.y)}) " +
                    "hdg=${"%.1f".format(u.heading)} spd=${"%.2f".format(u.speed)} " +
                    "tgt=${u.moveTarget?.let { "(${"%.1f".format(it.x)},${"%.1f".format(it.y)})" }} " +
                    "pts=${u.pathPoints.size} ph=${u.factoryExitPhasing} cin=${u.phasingCenterInBuilding} " +
                    "pfc=${u.phasingFriendlyClearance} ej=${u.centrifugalEjecting} sat=${u.ejectSaturationStreak} " +
                    "st=${u.movementState} lpt=${u.landingMember?.lowProgressTicks} pk=${u.landingMember?.parked})"
            }
            println(
                "[FactoryRow200Artillery] settled: count=${artilleries.size}, " +
                    "hardCoreOverlapPairs=${metrics.hardCoreOverlapPairs}, " +
                    "deepConcentricClusters=${metrics.deepConcentricClusters} (maxSize=${metrics.maxConcentricClusterSize}), " +
                    "maxBucket96=${metrics.maxBucket96Density}, " +
                    "maxPen=${"%.3f".format(metrics.maxHardCorePenetration)}, " +
                    "lingeringPhasing=$lingeringPhasing, overlappingBld=$overlappingBld, " +
                    "moving=${artilleries.count { it.moveTarget != null }}\n  $stuckFactorySample",
            )
            plotDirOrNull()?.let { dir ->
                val tag = plotTag()
                renderFactoryDistributionPng(
                    dir.resolve("factory-8x25-artillery-$tag.png"),
                    "8 Factories x 25 c_artillery (No Rally, $tag)",
                    liveFactories,
                    artilleries,
                    metrics,
                )
            }

            assertEquals(
                0,
                metrics.deepConcentricClusters,
                "Expected 0 concentric rigid-core overlap clusters at factory doorways (got ${metrics.deepConcentricClusters}, maxCluster=${metrics.maxConcentricClusterSize}, overlapPairs=${metrics.hardCoreOverlapPairs})",
            )
            assertEquals(
                0,
                metrics.hardCoreOverlapPairs,
                "Expected 0 rigid-core overlap pairs across all 200 settled c_artillery (got ${metrics.hardCoreOverlapPairs}, maxPen=${metrics.maxHardCorePenetration})",
            )
            assertTrue(
                metrics.maxBucket96Density <= 20,
                "Single 96x96 spatial bucket density must stay physically bounded (<= 20), got ${metrics.maxBucket96Density}",
            )
            assertEquals(0, overlappingBld, "Zero c_artillery may remain overlapping any factory footprint")
            assertEquals(0, lingeringPhasing, "Zero c_artillery may linger in factoryExitPhasing after settling")

            // Select all 200 artilleries and order a long group move; verify smooth departure with zero stuck or hard violations.
            val allIds = artilleries.map { it.unitId }
            val preMovePos = allIds.associateWith { ctx.currentStepState.units.getValue(it).position }
            val farGoal = Position(1950.0, 2050.0)
            dispatchGroupMove(ctx, "mass-depart", allIds, farGoal)
            repeat(1200) { stepSilent(ctx, step++) }

            val safety = KinematicsSafetySampler.sample(ctx)
            assertEquals(0, safety.terrainPenetrationCount, "Zero terrain penetrations after 200-artillery departure")
            assertEquals(0, safety.hardCoreViolationCount, "Zero hard-core violations after 200-artillery departure")

            var stuckCount = 0
            for (uid in allIds) {
                val u = ctx.currentStepState.units.getValue(uid)
                val traveled = hypot(u.position.x - preMovePos.getValue(uid).x, u.position.y - preMovePos.getValue(uid).y)
                val distGoal = hypot(farGoal.x - u.position.x, farGoal.y - u.position.y)
                if (distGoal > 500.0 && traveled < 180.0) stuckCount++
            }
            assertEquals(0, stuckCount, "All 200 c_artillery must depart cleanly without doorway stall (stuck=$stuckCount)")
        } finally {
            ctx.close()
        }

        // Verify single-factory lone c_artillery preserves exact birth.target departure AND
        // verify phasingFriendlyClearance strictly enforces hard collision against enemy units.
        val singleFac = listOf(UnitSpawn("solo-fac", "p1", "landFactoryT2", Position(610.0, 310.0), 0.0))
        val soloInit = SimulationContext.initialize(buildScenario("solo-factory-birth-target", map, defs, singleFac))
        val soloCtx = assertIs<InitResult.Accepted>(soloInit, soloInit.toString()).context
        try {
            val fac = soloCtx.currentStepState.units.getValue("solo-fac")
            val expectedBirth = FactoryExit.birth(fac, defs.getValue("c_artillery"), map)
            val born = spawnProducedUnit(soloCtx, map, "solo-fac", "c_artillery", 1)
            assertEquals(expectedBirth.target, born.moveTarget, "Lone unit from single factory must preserve exact birth.target")

            val friendlyPeer = MutableUnit("ally-peer", "p1", "c_artillery", defs.getValue("c_artillery"), Position(610.0, 380.0), 180.0, ownerTeamId = "t1").apply { ownerTeamResolved = true }
            val enemyPeer = MutableUnit("enemy-peer", "p2", "c_artillery", defs.getValue("c_artillery"), Position(610.0, 380.0), 180.0, ownerTeamId = "t2").apply { ownerTeamResolved = true }
            born.position = Position(610.0, 370.0)
            born.factoryExitPhasing = true
            born.phasingCenterInBuilding = false
            born.phasingFriendlyClearance = true
            assertTrue(
                UnitContact.exemptsPairForFactoryPhasing(born, friendlyPeer),
                "phasingFriendlyClearance must exempt same-team friendly doorway clearance on production-exit",
            )
            assertFalse(
                UnitContact.exemptsPairForFactoryPhasing(born, enemyPeer),
                "phasingFriendlyClearance must NEVER exempt enemy units from hard collision",
            )
            assertFalse(
                UnitContact.exemptsPairForFactoryPhasing(enemyPeer, born),
                "Enemy hard-collision non-exemption must be symmetric",
            )
        } finally {
            soloCtx.close()
        }

        // Verify symmetric ORCA / opposing-lookahead non-exemption against enemy units in
        // phasingFriendlyClearance AND deterministic tick-cap expiration when pinned.
        val safetySpawns = listOf(
            UnitSpawn("guard-fac", "p1", "landFactoryT2", Position(610.0, 310.0), 0.0),
            UnitSpawn("ally-apron", "p1", "c_artillery", Position(610.0, 380.0), 180.0),
            UnitSpawn("enemy-blocker", "p2", "c_artillery", Position(610.0, 405.0), 0.0),
            UnitSpawn("enemy-observer", "p2", "c_artillery", Position(610.0, 425.0), 0.0),
        )
        val safetyInit = SimulationContext.initialize(buildScenario("phasing-enemy-and-tick-cap", map, defs, safetySpawns))
        val safetyCtx = assertIs<InitResult.Accepted>(safetyInit, safetyInit.toString()).context
        try {
            val exiting = spawnProducedUnit(safetyCtx, map, "guard-fac", "c_artillery", 99)
            exiting.birthRemaining = 0f
            exiting.position = Position(610.0, 372.0) // clear of guard-fac [280..340], overlapping ally-apron core at (610, 380)
            exiting.heading = 180.0
            exiting.speed = 0.8
            exiting.factoryExitPhasing = true
            exiting.phasingCenterInBuilding = false
            exiting.phasingFriendlyClearance = true
            safetyCtx.spatialIndex.relocate(exiting)

            val enemyObs = safetyCtx.currentStepState.units.getValue("enemy-observer")
            enemyObs.speed = 0.8
            val enemyBlocker = safetyCtx.currentStepState.units.getValue("enemy-blocker")
            enemyBlocker.holdPosition = true
            val allyApron = safetyCtx.currentStepState.units.getValue("ally-apron")
            allyApron.holdPosition = true

            // Snapshot SoA and check symmetric ORCA neighbor & opposing lookahead visibility against enemy
            safetyCtx.spatialIndex.beginStep(captureFrozen = true, canDisplace = { true })
            val soa = checkNotNull(safetyCtx.spatialIndex.soa)
            val moveHost = safetyCtx.movementPlanning.movementHost
            val terrain = safetyCtx.planningTerrainFor(enemyObs, map)
            val scratch = LocomotionModule.Scratch()
            val enemyObsSlot = safetyCtx.spatialIndex.navSlotOf(enemyObs.unitId)
            val exitingSlot = safetyCtx.spatialIndex.navSlotOf(exiting.unitId)

            val enemySeesExitingCount = LocomotionModule.queryVisibleNeighbors(
                host = moveHost,
                unit = enemyObs,
                ownSlot = enemyObsSlot,
                soa = soa,
                terrain = terrain,
                spatialLayer = SpatialLayer.SURFACE,
                queryRadius = 120.0,
                protectedClusterKey = null,
                scratch = scratch,
            )
            val enemySeenIds = (0 until enemySeesExitingCount).map { soa.unitIds[scratch.neighborSlots[it]] }
            assertTrue(
                exiting.unitId in enemySeenIds,
                "Ordinary unit must NOT ignore an enemy in phasingFriendlyClearance during ORCA query (seen=$enemySeenIds)",
            )

            val oppCount = LocomotionModule.queryOpposingLookahead(
                host = moveHost,
                unit = enemyObs,
                ownSlot = enemyObsSlot,
                soa = soa,
                terrain = terrain,
                spatialLayer = SpatialLayer.SURFACE,
                opposingLookahead = 120.0,
                maximumSpeed = 0.9,
                desiredDir = LocomotionModule.Vec2(0.0, -1.0),
                hardRadius = 22.0,
                scratch = scratch,
            )
            val oppIds = (0 until oppCount).map { soa.unitIds[scratch.opposingSlots[it]] }
            assertTrue(
                exiting.unitId in oppIds,
                "Opposing lookahead must NOT ignore an opposing enemy in phasingFriendlyClearance (seen=$oppIds)",
            )

            val exitingSeesEnemyCount = LocomotionModule.queryVisibleNeighbors(
                host = moveHost,
                unit = exiting,
                ownSlot = exitingSlot,
                soa = soa,
                terrain = terrain,
                spatialLayer = SpatialLayer.SURFACE,
                queryRadius = 120.0,
                protectedClusterKey = null,
                scratch = scratch,
            )
            val exitingSeenIds = (0 until exitingSeesEnemyCount).map { soa.unitIds[scratch.neighborSlots[it]] }
            assertTrue(
                enemyBlocker.unitId in exitingSeenIds,
                "Unit in phasingFriendlyClearance must NOT ignore enemy units during ORCA query (seen=$exitingSeenIds)",
            )

            // Even when pinned overlapping ally-apron with moveTarget != null, bounded tick cap clears phasing.
            var capStep = 0
            while (capStep <= BuildingOverlapEscape.MAX_FRIENDLY_EXIT_PHASING_TICKS + 5 && exiting.factoryExitPhasing) {
                BuildingOverlapEscape.refreshFactoryExitPhasing(
                    map = map,
                    buildingTerrain = safetyCtx.buildingTerrain,
                    units = safetyCtx.currentStepState.units,
                    unit = exiting,
                    spatialIndex = safetyCtx.spatialIndex,
                )
                capStep++
            }
            assertFalse(
                exiting.factoryExitPhasing,
                "phasingFriendlyClearance must deterministically expire within MAX_FRIENDLY_EXIT_PHASING_TICKS even when pinned",
            )
            assertEquals(
                BuildingOverlapEscape.MAX_FRIENDLY_EXIT_PHASING_TICKS + 1,
                capStep,
                "Bounded phasing clearance must terminate immediately after MAX_FRIENDLY_EXIT_PHASING_TICKS ticks",
            )
            assertEquals(0, exiting.phasingFriendlyClearanceTicks, "Clearing factoryExitPhasing must reset tick counter to 0")
        } finally {
            safetyCtx.close()
        }
    }

    @Test
    fun horizontalConcaveBayCoastalSingleAnd200ArtilleryFlowFieldAvoidsDeadlockAndReaches100Percent() {
        val defs = loadCoreDefinitions()
        val map = concaveBayCoastalMap(140, 120)
        val artDef = defs.getValue("c_artillery")
        val artHull = UnitLocomotion.terrainHull(
            MutableUnit("probe", "p1", "c_artillery", artDef, Position(1400.0, 742.0), 90.0),
            map,
        )

        // Part A: Direct unit check on segmentClearWithHull along a horizontal northern coastline.
        // Water starts at row 38 => y = 760.0. At y = 742.0 (18px north of water):
        // - Horizontal heading (90 deg, East-West): half-width extentY = 15.0 < 18.0 -> MUST be clear!
        // - Hardcoded heading = 0.0 (North-South): half-length extentY = 22.0 > 18.0 -> falsely rejected!
        val probeInit = SimulationContext.initialize(
            buildScenario("coast-segment-probe", map, defs, listOf(UnitSpawn("u0", "p1", "c_artillery", Position(1400.0, 742.0), 90.0))),
        )
        val probeCtx = assertIs<InitResult.Accepted>(probeInit, probeInit.toString()).context
        try {
            val probeUnit = probeCtx.currentStepState.units.getValue("u0")
            val terrain = probeCtx.planningTerrainFor(probeUnit, map)
            val routeR = probeCtx.routeRadius(probeUnit)
            val flowR = ChunkedFlowFieldAdapter.flowPassabilityRadius(probeUnit, map.tileWidth, map.tileHeight)
            val adapter = ChunkedFlowFieldAdapter()
            val eastClear = adapter.segmentClearWithHull(
                terrain, artHull, Position(1400.0, 742.0), Position(1444.0, 742.0), routeR, flowR,
            )
            assertTrue(
                eastClear,
                "East-West segmentClearWithHull at y=742 (18px north of y=760 water) must pass for 44x30 capsule (capR=15 < 18)",
            )
            val southIntoWater = adapter.segmentClearWithHull(
                terrain, artHull, Position(1400.0, 742.0), Position(1400.0, 780.0), routeR, flowR,
            )
            assertFalse(
                southIntoWater,
                "North-South segmentClearWithHull crossing y=760 coastline into water must be rejected",
            )
        } finally {
            probeCtx.close()
        }

        // Part B: Single c_artillery (direct MoveAction) AND 2-unit coastal detachment (flow-field group move)
        // starting tightly hugged against the north horizontal concave shoreline ordered across the bay.
        val southGoal = Position(1400.0, 1520.0)
        for ((tag, spawnPos, spawnHeading) in listOf(
            Triple("east-hug", Position(1400.0, 742.0), 90.0),
            Triple("south-face", Position(1400.0, 735.0), 180.0),
        )) {
            val singleSpawn = listOf(
                UnitSpawn("solo-coast", "p1", "c_artillery", spawnPos, spawnHeading),
            )
            val init = SimulationContext.initialize(buildScenario("coast-single-$tag", map, defs, singleSpawn))
            val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
            try {
                ctx.configureKinematics(KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = 1))
                assertIs<ActionResult.Accepted>(
                    ctx.submit(MoveAction("solo-move-$tag", "p1", "solo-coast", southGoal, ctx.world)),
                )
                var step = 0L
                while (step < 3200L) {
                    stepSilent(ctx, step++)
                    val u = ctx.currentStepState.units.getValue("solo-coast")
                    if (step > 10L && u.moveTarget == null && u.tasks.isEmpty()) break
                }
                val endUnit = ctx.currentStepState.units.getValue("solo-coast")
                val distToGoal = hypot(endUnit.position.x - southGoal.x, endUnit.position.y - southGoal.y)
                println("[CoastSingleArtillery:$tag] end=${endUnit.position}, distToGoal=${"%.1f".format(distToGoal)}, steps=$step")
                assertTrue(
                    endUnit.position.y > 1220.0 && distToGoal <= 80.0,
                    "Single coastal c_artillery ($tag) must round the concave bay to southGoal; end=${endUnit.position}, dist=$distToGoal",
                )
            } finally {
                ctx.close()
            }
        }
        run {
            val quadSpawns = listOf(
                UnitSpawn("quad-coast-0", "p1", "c_artillery", Position(1310.0, 742.0), 90.0),
                UnitSpawn("quad-coast-1", "p1", "c_artillery", Position(1370.0, 742.0), 90.0),
                UnitSpawn("quad-coast-2", "p1", "c_artillery", Position(1430.0, 742.0), 90.0),
                UnitSpawn("quad-coast-3", "p1", "c_artillery", Position(1490.0, 742.0), 90.0),
            )
            val init = SimulationContext.initialize(buildScenario("coast-quad-flow", map, defs, quadSpawns))
            val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
            try {
                ctx.configureKinematics(KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = 1))
                val ids = quadSpawns.map { it.unitId }
                dispatchGroupMove(ctx, "quad-bay", ids, southGoal)
                val firstMember = ctx.currentStepState.units.getValue("quad-coast-0").landingMember
                assertTrue(
                    firstMember?.group?.flowFieldEligible == true,
                    "4-unit coastal detachment must subscribe to shared flow-field guidance",
                )
                var step = 0L
                while (step < 4000L) {
                    stepSilent(ctx, step++)
                    if (step > 10L && ids.all { id ->
                            val u = ctx.currentStepState.units.getValue(id)
                            u.moveTarget == null && u.tasks.isEmpty()
                        }
                    ) break
                }
                for (id in ids) {
                    val u = ctx.currentStepState.units.getValue(id)
                    val d = hypot(u.position.x - southGoal.x, u.position.y - southGoal.y)
                    assertTrue(
                        u.position.y > 1220.0 && d <= 180.0,
                        "Flow-field coastal detachment ${u.unitId} must round the bay to southGoal (pos=${u.position}, dist=$d, steps=$step)",
                    )
                }
            } finally {
                ctx.close()
            }
        }

        // Part C: 200 c_artillery deployed along the north shore of the concave bay, ordered south across the bay!
        val spawns200 = ArrayList<UnitSpawn>(200)
        val ids200 = ArrayList<String>(200)
        var idx = 0
        for (row in 0 until 8) {
            for (col in 0 until 25) {
                val uid = "coast-art-%03d".format(idx++)
                ids200.add(uid)
                // Place front rows tightly close to the northern horizontal shoreline y=760 (row 0 at y=735, legal at hdg=180)
                val x = 900.0 + col * 42.0
                val y = 735.0 - row * 44.0
                spawns200.add(UnitSpawn(uid, "p1", "c_artillery", Position(x, y), 180.0))
            }
        }
        val init200 = SimulationContext.initialize(buildScenario("coast-200-artillery-bay", map, defs, spawns200))
        val ctx200 = assertIs<InitResult.Accepted>(init200, init200.toString()).context
        try {
            ctx200.configureKinematics(KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = 1))
            dispatchGroupMove(ctx200, "bay-cross", ids200, southGoal)
            val trajectories = ids200.associateWith { mutableListOf(ctx200.currentStepState.units.getValue(it).position) }
            var step = 0L
            while (step < 6400L) {
                stepSilent(ctx200, step++)
                if (step % 30L == 0L) {
                    for (uid in ids200) {
                        trajectories.getValue(uid).add(ctx200.currentStepState.units.getValue(uid).position)
                    }
                }
                if (step >= 20L && step % 20L == 0L &&
                    ids200.all { id ->
                        val u = ctx200.currentStepState.units.getValue(id)
                        u.moveTarget == null && u.tasks.isEmpty()
                    }
                ) {
                    break
                }
            }
            val finalUnits = ids200.map { ctx200.currentStepState.units.getValue(it) }
            val stuckIds = finalUnits.filter { u ->
                u.position.y <= 1220.0 ||
                    u.moveTarget != null ||
                    u.tasks.isNotEmpty() ||
                    hypot(u.position.x - southGoal.x, u.position.y - southGoal.y) > 900.0
            }.map { it.unitId }.toSet()
            val arrivedCount = finalUnits.size - stuckIds.size
            println(
                "[Coast200Artillery] steps=$step, arrived=$arrivedCount/${finalUnits.size}, stuck=${stuckIds.size}, " +
                    "northOfBay=${finalUnits.count { it.position.y < 880.0 }}, " +
                    "sampleStuck=${finalUnits.filter { it.unitId in stuckIds }.take(8).map { "${it.unitId}@(${"%.1f".format(it.position.x)},${"%.1f".format(it.position.y)},hdg=${"%.1f".format(it.heading)},tgt=${it.moveTarget != null},pk=${it.landingMember?.parked},arr=${it.moveArrival != null},fb=${it.nav.flowBypassActive},stl=${it.stalledRouteTicks},tc=${"%.1f".format(it.terrainCorrectionTime)})" }}",
            )
            plotDirOrNull()?.let { dir ->
                val tag = plotTag()
                renderCoastalTrajectoryPng(
                    dir.resolve("coastal-200-artillery-$tag.png"),
                    "200 c_artillery Concave Bay Crossing ($tag)",
                    map,
                    trajectories,
                    finalUnits,
                    southGoal,
                    arrivedCount,
                    stuckIds,
                )
            }

            val safety = KinematicsSafetySampler.sample(ctx200)
            assertEquals(0, safety.terrainPenetrationCount, "Zero terrain penetrations during 200-artillery bay crossing")
            assertEquals(0, safety.hardCoreViolationCount, "Zero hard-core violations during 200-artillery bay crossing")
            assertEquals(
                0,
                stuckIds.size,
                "Expected 100% bay-crossing arrival with 0 coastal deadlocks (arrived=$arrivedCount/200, stuck=${stuckIds.size})",
            )
        } finally {
            ctx200.close()
        }
    }

    @Test
    fun combinedFactoryFanOutAndCoastalBayDeterminismBitExactAcross1T4T8T() {
        val defs = loadCoreDefinitions()
        val map = concaveBayCoastalMap(120, 110)
        val factories = (0 until 4).map { idx ->
            UnitSpawn("det-fac-$idx", "p1", "landFactoryT2", Position(950.0 + idx * 60.0, 260.0), 0.0)
        }
        val southGoal = Position(1150.0, 1480.0)

        fun runTrace(threads: Int): List<Long> {
            val init = SimulationContext.initialize(buildScenario("det-combined-$threads", map, defs, factories))
            val ctx = assertIs<InitResult.Accepted>(init, init.toString()).context
            try {
                ctx.configureKinematics(KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads))
                var nonce = 1
                var step = 0L
                val digest = ArrayList<Long>(2048)
                for (r in 0 until 6) {
                    for (f in factories.indices) {
                        spawnProducedUnit(ctx, map, "det-fac-$f", "c_artillery", nonce++)
                    }
                    repeat(20) { stepSilent(ctx, step++) }
                }
                repeat(80) { stepSilent(ctx, step++) }
                val ids = ctx.orderedUnits().filter { it.typeId == "c_artillery" }.map { it.unitId }
                dispatchGroupMove(ctx, "det-cross", ids, southGoal)
                repeat(240) {
                    stepSilent(ctx, step++)
                    if (step % 40L == 0L) {
                        for (u in ctx.orderedUnits()) {
                            digest.add(u.position.x.toRawBits())
                            digest.add(u.position.y.toRawBits())
                            digest.add(u.heading.toRawBits())
                            digest.add(u.speed.toRawBits())
                            digest.add(u.stateFlags.toLong())
                        }
                    }
                }
                return digest
            } finally {
                ctx.close()
            }
        }

        val t1 = runTrace(1)
        val t4 = runTrace(4)
        val t8 = runTrace(8)
        assertEquals(t1, t4, "4T combined factory fan-out + coastal bay trajectory must match 1T bit-for-bit")
        assertEquals(t1, t8, "8T combined factory fan-out + coastal bay trajectory must match 1T bit-for-bit")
    }
}

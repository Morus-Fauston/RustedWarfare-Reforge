package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.MoveArrival
import com.rustedwarfare.reforge.core.sim.tactics.approach

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import java.util.Collections
import java.util.PriorityQueue


internal class RangePathSearch(
    internal val policy: ClearanceAStarPolicy,
    internal val map: PlanningTerrain,
    internal val start: Position,
    internal val target: Position,
    internal val radius: Double,
    internal val range: Double,
    internal val hull: HullRoute?,
    internal val occupancy: RouteOccupancy?,
    override val counters: PathSearchCounters?,
) : ExactPathSearch {
    private val width = map.widthTiles.toDouble() * map.tileWidth
    private val height = map.heightTiles.toDouble() * map.tileHeight
    internal val terrainR = when (hull) {
        is HullRoute.Circle -> hull.radius
        is RectangularDeparture -> minOf(hull.shape.length, hull.shape.width) * 0.5
        null -> 0.0
    }
    internal val boundR = when (hull) {
        is HullRoute.Circle -> maxOf(radius, hull.boundaryRadius)
        else -> radius
    }
    private val rangeSq = range * range
    private val w = map.widthTiles
    private val h = map.heightTiles
    private val tw = map.tileWidth.toDouble()
    private val th = map.tileHeight.toDouble()
    private val maxTileSize: Double = maxOf(tw, th)
    private val diagRadius: Double = range * 0.7071067811865476
    private val sqrt2Range: Double = range * 1.4142135623730951

    /** Exact L1 distance from cell center to Euclidean range disk, scaled to admissible grid steps. */
    private fun rangeHeuristic(col: Int, row: Int): Int {
        if (counters != null) counters.heuristicCalls++
        val dx = kotlin.math.abs((col + 0.5) * tw - target.x)
        val dy = kotlin.math.abs((row + 0.5) * th - target.y)
        if (dx * dx + dy * dy <= rangeSq) return 0
        val l1Dist = if (dx >= diagRadius && dy >= diagRadius) {
            dx + dy - sqrt2Range
        } else if (dx >= dy) {
            dx - kotlin.math.sqrt((rangeSq - dy * dy).coerceAtLeast(0.0))
        } else {
            dy - kotlin.math.sqrt((rangeSq - dx * dx).coerceAtLeast(0.0))
        }
        return if (l1Dist <= 1e-6) 0 else maxOf(0, kotlin.math.floor((l1Dist - 1e-6) / maxTileSize).toInt())
    }

    internal var phase = ClearanceAStarPolicy.SearchPhase.START
    internal var startCellCol = 0
    internal var startCellRow = 0
    internal var startIdx = -1
    internal var hullGrid: HullTerrainGrid? = null
    internal var circle: CircularTerrain? = null
    internal var circleShape: MovementCollisionShape.Circle? = null
    internal var primitiveFrontier: PrimitiveGridFrontier? = null
    private var rollback: PathSearchRollback? = null
    private var activeCache: PathClearanceCache? = null
    internal var cursorIdx: Int = -1
    internal var reachedGoalPos: Position? = null
    internal var rawPoints: MutableList<Position>? = null
    internal var simplified: MutableList<Position>? = null
    internal var anchor: Position = start
    internal var simplifyStart: Int = 0
    internal var simplifyProbe: Int = 0
    override var path: List<Position>? = null
        internal set
    override val finished: Boolean get() = phase == ClearanceAStarPolicy.SearchPhase.FINISHED

    override fun fork(rollback: PathSearchRollback): ExactPathSearch =
        RangePathSearch(policy, map, start, target, radius, range, hull, occupancy, counters?.copy()).also {
            it.phase = phase
            it.startCellCol = startCellCol
            it.startCellRow = startCellRow
            it.startIdx = startIdx
            it.hullGrid = hullGrid
            it.circle = circle
            it.circleShape = circleShape
            it.primitiveFrontier = primitiveFrontier
            it.rollback = rollback
            it.cursorIdx = cursorIdx
            it.reachedGoalPos = reachedGoalPos
            it.rawPoints = rawPoints
            it.simplified = simplified
            it.anchor = anchor
            it.simplifyStart = simplifyStart
            it.simplifyProbe = simplifyProbe
            it.path = path
        }

    override fun advance(budget: PathWorkBudget, cache: PathClearanceCache?) {
        activeCache = cache
        while (!finished && budget.take(1)) {
            when (phase) {
                ClearanceAStarPolicy.SearchPhase.START -> initialize(cache, budget)
                ClearanceAStarPolicy.SearchPhase.SEARCH -> expandOne()
                ClearanceAStarPolicy.SearchPhase.RECONSTRUCT -> reconstructStep()
                ClearanceAStarPolicy.SearchPhase.SIMPLIFY -> simplifyStep()
                ClearanceAStarPolicy.SearchPhase.APPROACH, ClearanceAStarPolicy.SearchPhase.CLEARANCE, ClearanceAStarPolicy.SearchPhase.BOUNDARY -> error("Unused phase in RangePathSearch: $phase")
                ClearanceAStarPolicy.SearchPhase.FINISHED -> error("Completed range search cannot consume more work")
            }
        }
    }

    private fun releaseFrontier() {
        val finishedFrontier = primitiveFrontier ?: return
        primitiveFrontier = null
        activeCache?.releasePrimitiveFrontier(finishedFrontier, rollback)
    }

    private fun complete(points: List<Position>? = null) {
        releaseFrontier()
        path = points
        phase = ClearanceAStarPolicy.SearchPhase.FINISHED
    }

    private fun segClear(from: Position, to: Position): Boolean {
        if (occupancy != null) {
            val heading = if (from == to) 0.0 else ScreenPlane.desired(from, to)
            if (!occupancy.allows(from, to, heading, heading)) return false
        }
        val c = circle
        val g = hullGrid
        if (c != null && g != null) {
            return c.contains(g, from) && c.resolve(g, from, to) == to
        }
        return PlanningSegmentClearance.allows(map, from, to, boundR)
    }

    private fun poseClear(pos: Position): Boolean {
        if (!MapBounds.contains(width, height, pos, boundR) || PlanningCenterTerrain.intersects(map, pos, boundR)) return false
        val g = hullGrid
        val cs = circleShape
        if (g != null && cs != null) {
            if (!UnitContact.poseFits(cs, pos, 0.0, g)) return false
        }
        if (occupancy != null && !occupancy.allows(pos, pos, 0.0, 0.0)) return false
        return true
    }

    private fun cellPoint(col: Int, row: Int, countCandidate: Boolean = true): Position? {
        if (countCandidate && counters != null) counters.candidatesChecked++
        if (map.isBlocked(col, row)) return null
        var left = maxOf(col * tw, boundR)
        var top = maxOf(row * th, boundR)
        var right = minOf(Math.nextDown((col + 1.0) * tw), width - boundR)
        var bottom = minOf(Math.nextDown((row + 1.0) * th), height - boundR)
        if (terrainR > 0.0) {
            if (col > 0 && map.isBlocked(col - 1, row)) left = maxOf(left, col * tw + terrainR)
            if (col + 1 < w && map.isBlocked(col + 1, row)) right = minOf(right, (col + 1.0) * tw - terrainR)
            if (row > 0 && map.isBlocked(col, row - 1)) top = maxOf(top, row * th + terrainR)
            if (row + 1 < h && map.isBlocked(col, row + 1)) bottom = minOf(bottom, (row + 1.0) * th - terrainR)
        }
        if (left > right || top > bottom) return null
        val center = TileCenters.point(map, col, row)
        val point = Position(center.x.coerceIn(left, right), center.y.coerceIn(top, bottom))
        return point.takeIf(::poseClear)
    }

    private fun cellGoal(col: Int, row: Int): Position? {
        if (map.isBlocked(col, row)) return null
        var left = maxOf(col * tw, boundR)
        var top = maxOf(row * th, boundR)
        var right = minOf(Math.nextDown((col + 1.0) * tw), width - boundR)
        var bottom = minOf(Math.nextDown((row + 1.0) * th), height - boundR)
        if (terrainR > 0.0) {
            if (col > 0 && map.isBlocked(col - 1, row)) left = maxOf(left, col * tw + terrainR)
            if (col + 1 < w && map.isBlocked(col + 1, row)) right = minOf(right, (col + 1.0) * tw - terrainR)
            if (row > 0 && map.isBlocked(col, row - 1)) top = maxOf(top, row * th + terrainR)
            if (row + 1 < h && map.isBlocked(col, row + 1)) bottom = minOf(bottom, (row + 1.0) * th - terrainR)
        }
        if (left > right || top > bottom) return null
        var goal = Position(target.x.coerceIn(left, right), target.y.coerceIn(top, bottom))
        if (ScreenPlane.distanceSquared(goal, target) >= rangeSq) return null
        val c = circle
        val g = hullGrid
        if (!poseClear(goal) && c != null && g != null) {
            val centerTile = TileCenters.point(map, col, row)
            val center = Position(centerTile.x.coerceIn(left, right), centerTile.y.coerceIn(top, bottom))
            if (!poseClear(center)) return null
            val swept = c.resolve(g, center, goal)
            goal = if (poseClear(swept)) swept else return null
            if (ScreenPlane.distanceSquared(goal, target) >= rangeSq) return null
        }
        return goal.takeIf(::poseClear)
    }

    private fun initialize(cache: PathClearanceCache?, budget: PathWorkBudget? = null) {
        if (counters != null) counters.actualSearchCalls++
        if (!MapBounds.contains(width, height, start, boundR) || PlanningCenterTerrain.intersects(map, start, boundR)) {
            return complete()
        }
        val sKey = policy.cellOf(map, start) ?: return complete()
        startCellCol = sKey.first
        startCellRow = sKey.second
        val g = if (terrainR > 0.0) HullTerrainGrid.authorized(map) else null
        val c = if (terrainR > 0.0) CircularTerrain(terrainR, boundR) else null
        val cs = if (terrainR > 0.0) MovementCollisionShape.Circle(terrainR) else null
        hullGrid = g
        circle = c
        circleShape = cs
        if (g != null && cs != null &&
            !UnitContact.poseFits(MovementCollisionShape.Circle((terrainR - 1e-6).coerceAtLeast(0.0)), start, 0.0, g)
        ) {
            return complete()
        }
        if (ScreenPlane.distanceSquared(start, target) < rangeSq &&
            (g == null || cs == null || UnitContact.poseFits(cs, start, 0.0, g))
        ) {
            return complete(listOf(start))
        }
        val startCellGoal = cellGoal(startCellCol, startCellRow)
        if (startCellGoal != null && segClear(start, startCellGoal)) {
            return complete(listOf(startCellGoal))
        }
        val rayDx = target.x - start.x
        val rayDy = target.y - start.y
        val rayDist = kotlin.math.hypot(rayDx, rayDy)
        if (rayDist >= range && rayDist > 1e-6) {
            val probeBack = maxOf(0.0, range - 1.0)
            val rayPoint = Position(
                target.x - rayDx / rayDist * probeBack,
                target.y - rayDy / rayDist * probeBack,
            )
            val rayCell = policy.cellOf(map, rayPoint)
            if (rayCell != null) {
                val rayGoal = cellGoal(rayCell.first, rayCell.second)
                if (rayGoal != null && segClear(start, rayGoal)) {
                    return complete(listOf(rayGoal))
                }
            }
        }
        val useTwoByTwo = map.usesTwoByTwoForHalfWidth(terrainR) &&
            map.twoByTwoComponentId(startCellCol, startCellRow) > 0
        val rawReqRings = map.safeStrictRingsForHalfWidth(terrainR)
        val effRings = if (!useTwoByTwo && rawReqRings >= 2 && map.clearanceRings(startCellCol, startCellRow) >= rawReqRings) {
            rawReqRings
        } else {
            1
        }
        val boundsPadTiles = if (useTwoByTwo || effRings >= 2) 1 else 0
        val minCompDistSq = if (useTwoByTwo) {
            map.twoByTwoBoundsMinDistSq(startCellCol, startCellRow, target, padTiles = boundsPadTiles)
        } else {
            map.componentBoundsMinDistSq(
                startCellCol,
                startCellRow,
                effRings,
                target,
                padTiles = boundsPadTiles,
            )
        }
        if (minCompDistSq != null && minCompDistSq >= rangeSq) {
            return complete()
        }
        if (occupancy == null) {
            val compBox = if (useTwoByTwo) {
                map.twoByTwoBoundsColsRows(startCellCol, startCellRow, padTiles = boundsPadTiles)
            } else {
                map.componentBoundsColsRows(startCellCol, startCellRow, effRings, padTiles = boundsPadTiles)
            }
            val rawMinCol = kotlin.math.floor((target.x - range) / tw).toInt().coerceIn(0, w - 1)
            val rawMaxCol = kotlin.math.floor((target.x + range) / tw).toInt().coerceIn(0, w - 1)
            val rawMinRow = kotlin.math.floor((target.y - range) / th).toInt().coerceIn(0, h - 1)
            val rawMaxRow = kotlin.math.floor((target.y + range) / th).toInt().coerceIn(0, h - 1)
            val minGoalCol = if (compBox != null) maxOf(rawMinCol, compBox[0]) else rawMinCol
            val maxGoalCol = if (compBox != null) minOf(rawMaxCol, compBox[1]) else rawMaxCol
            val minGoalRow = if (compBox != null) maxOf(rawMinRow, compBox[2]) else rawMinRow
            val maxGoalRow = if (compBox != null) minOf(rawMaxRow, compBox[3]) else rawMaxRow
            val startEffComp = if (useTwoByTwo) {
                map.twoByTwoComponentId(startCellCol, startCellRow)
            } else {
                map.componentId(startCellCol, startCellRow, effRings)
            }
            var hasConnectedStance = false
            var scannedCells = 0
            for (r in minGoalRow..maxGoalRow) {
                if (hasConnectedStance) break
                for (c in minGoalCol..maxGoalCol) {
                    if ((++scannedCells and 63) == 0) {
                        budget?.take(1)
                    }
                    val connected = when {
                        useTwoByTwo -> startEffComp > 0 && map.twoByTwoComponentId(c, r) == startEffComp
                        effRings <= 1 -> map.isCellConnected(startCellCol, startCellRow, c, r)
                        else -> startEffComp > 0 && (
                            map.componentId(c, r, effRings) == startEffComp ||
                                (c > 0 && map.componentId(c - 1, r, effRings) == startEffComp) ||
                                (c + 1 < w && map.componentId(c + 1, r, effRings) == startEffComp) ||
                                (r > 0 && map.componentId(c, r - 1, effRings) == startEffComp) ||
                                (r + 1 < h && map.componentId(c, r + 1, effRings) == startEffComp)
                            )
                    }
                    if (!connected) continue
                    if (cellGoal(c, r) != null) {
                        hasConnectedStance = true
                        break
                    }
                }
            }
            if (!hasConnectedStance) {
                return complete()
            }
        }
        val pf = cache?.acquirePrimitiveFrontier(w, h, rollback)
            ?: PrimitiveGridFrontier(w, h, initialPoseIndex = w * h)
        primitiveFrontier = pf
        startIdx = pf.stateIndex(startCellCol, startCellRow)
        val startRem = rangeHeuristic(startCellCol, startCellRow)
        pf.setRootWithStart(startIdx, startRem, startCellCol, startCellRow, rollback)
        if (counters != null) counters.enqueued++
        phase = ClearanceAStarPolicy.SearchPhase.SEARCH
    }

    private fun expandOne() {
        val pf = checkNotNull(primitiveFrontier)
        if (pf.isEmpty()) {
            return complete()
        }
        var curIdx = -1
        var curG = 0
        val hasEntry = pf.poll(startCellCol, startCellRow, rollback) { st, g, _ ->
            curIdx = st
            curG = g
        }
        if (!hasEntry) return complete()
        if (counters != null) counters.popped++
        if (pf.costOf(curIdx) != curG) return
        val curCol = curIdx % w
        val curRow = curIdx / w
        val from = if (curIdx == startIdx) start else cellPoint(curCol, curRow) ?: return
        val goalPos = cellGoal(curCol, curRow)
        if (goalPos != null && segClear(from, goalPos)) {
            cursorIdx = curIdx
            reachedGoalPos = goalPos
            phase = ClearanceAStarPolicy.SearchPhase.RECONSTRUCT
            return
        }
        if (counters != null) counters.expanded++
        val nextG = curG + 1
        val maxDir = if (curIdx == startIdx && occupancy != null) 7 else 3
        for (direction in 0..maxDir) {
            val col = curCol + when (direction) { 1, 4, 6 -> -1; 2, 5, 7 -> 1; else -> 0 }
            val row = curRow + when (direction) { 0, 4, 5 -> -1; 3, 6, 7 -> 1; else -> 0 }
            if (col !in 0 until w || row !in 0 until h) continue
            if (counters != null) counters.neighborsChecked++
            val stepG = if (direction >= 4) curG + 2 else nextG
            val nextIdx = row * w + col
            if (stepG >= pf.costOf(nextIdx)) continue
            val point = cellPoint(col, row) ?: continue
            if (!segClear(from, point)) continue
            val rem = rangeHeuristic(col, row)
            if (pf.tryRelaxWithStart(nextIdx, curIdx, stepG, stepG + rem, startCellCol, startCellRow, rollback)) {
                if (counters != null) counters.enqueued++
            }
        }
    }

    private fun reconstructStep() {
        val pf = checkNotNull(primitiveFrontier)
        val indices = ArrayList<Int>()
        var cur = cursorIdx
        indices += cur
        while (cur != startIdx) {
            val parent = pf.parentOf(cur)
            if (parent < 0) return complete()
            cur = parent
            indices += cur
        }
        releaseFrontier()
        indices.reverse()
        val pts = ArrayList<Position>(indices.size)
        for (k in 1 until indices.size) {
            val cIdx = indices[k]
            val pt = cellPoint(cIdx % w, cIdx / w) ?: return complete()
            pts += pt
        }
        val goalPos = checkNotNull(reachedGoalPos)
        if (pts.lastOrNull() != goalPos) pts += goalPos
        rawPoints = pts
        simplified = mutableListOf()
        anchor = start
        simplifyStart = 0
        simplifyProbe = pts.lastIndex
        phase = ClearanceAStarPolicy.SearchPhase.SIMPLIFY
    }

    private fun simplifyStep() {
        val pts = checkNotNull(rawPoints)
        if (simplifyStart == pts.size) {
            return complete(checkNotNull(simplified))
        }
        if (simplifyProbe < simplifyStart) return complete()
        val next = pts[simplifyProbe]
        if (segClear(anchor, next)) {
            anchor = next
            val out = checkNotNull(simplified)
            out += next
            rollback?.record { out.removeAt(out.lastIndex) }
            simplifyStart = simplifyProbe + 1
            simplifyProbe = pts.lastIndex
        } else {
            simplifyProbe--
        }
    }
}


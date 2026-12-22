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


internal class ClearPathSearch(
    internal val policy: ClearanceAStarPolicy,
    internal val map: PlanningTerrain,
    internal val start: Position,
    internal val target: Position,
    internal val radius: Double,
    internal val hull: HullRoute?,
    internal val occupancy: RouteOccupancy?,
    override val counters: PathSearchCounters?,
    internal val nearest: Boolean = false,
    internal val preferWideCorridor: Boolean = false,
) : ExactPathSearch {
    internal var boundaryPoint: DoubleArray? = null
    internal val checkEverySegment = hull != null || occupancy != null
    internal val fastOrthogonalCircleStep = hull is HullRoute.Circle &&
        hull.radius <= 0.5 * minOf(map.tileWidth, map.tileHeight).toDouble() &&
        occupancy == null
    internal val corridorHalfWidth: Double = when (hull) {
        is RectangularDeparture -> minOf(hull.shape.length, hull.shape.width) * 0.5
        is HullRoute.Circle -> hull.radius
        null -> radius
    }
    internal var usesCorridorFunnel: Boolean = !nearest && occupancy == null && policy.usesDefaultCenterClearance &&
        (hull is RectangularDeparture || (hull is HullRoute.Circle && !hull.canTurnInPlace))
    internal var usesPrimitiveFrontier: Boolean = hull !is RectangularDeparture || usesCorridorFunnel
    internal val offsets = if (hull is RectangularDeparture) ClearanceAStarPolicy.rectangleOffsets else ClearanceAStarPolicy.orthogonal
    internal val rectSupportsPivot: Boolean = if (hull is RectangularDeparture && hull.maneuver) {
        val minTile = minOf(map.tileWidth, map.tileHeight).toDouble()
        val hd = kotlin.math.hypot(hull.shape.length * 0.5, hull.shape.width * 0.5)
        hd > 0.5 * minTile && hd < 0.98 * minTile
    } else false
    // Note: on subdivided maps `clearanceRings` scales coarse rings by `subdivision` and may
    // overestimate subcell clearance by up to `subdivision - 1`, so disable the fast path there;
    // when `rectSupportsPivot`, neighbor 4x4 corner-pivot checks reach 3 tiles from `key`.
    internal val rectOpenSafeHalfSpan: Int = if (hull is RectangularDeparture && policy.usesDefaultCenterClearance && !map.isSubdivided) {
        val reach = maxOf(hull.shape.boundingRadius, radius)
        val minTile = minOf(map.tileWidth, map.tileHeight).toDouble()
        maxOf(if (rectSupportsPivot) 3 else 2, kotlin.math.ceil(1.5 + reach / minTile).toInt())
    } else Int.MAX_VALUE
    internal val rectOffsetDirectHeading: DoubleArray? = if (hull is RectangularDeparture) {
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        DoubleArray(8) { i ->
            ScreenPlane.desired(Position(0.0, 0.0), Position(ClearanceAStarPolicy.RECT_OFFSET_DX[i] * tw, ClearanceAStarPolicy.RECT_OFFSET_DY[i] * th))
        }
    } else null
    internal val rectOffsetRevHeading: DoubleArray? = rectOffsetDirectHeading?.let { direct ->
        DoubleArray(8) { i -> ScreenPlane.normalize(direct[i] + 180.0) }
    }
    internal val rectPivotShift: Double = if (hull is RectangularDeparture) {
        val minTile = minOf(map.tileWidth, map.tileHeight).toDouble()
        val halfDiag = kotlin.math.hypot(hull.shape.length * 0.5, hull.shape.width * 0.5)
        maxOf(0.20 * minTile, halfDiag + 0.5 - 0.5 * minTile).coerceAtMost(0.5 * minTile)
    } else 0.0
    internal var targetDirectBlocked: LongArray? = null
    internal var phase = ClearanceAStarPolicy.SearchPhase.START
    internal var startKey: PathGridKey? = null
    internal var startStateIndex: Int = -1
    internal var goal: Pair<Int, Int>? = null
    internal var hullGrid: HullTerrainGrid? = null
    internal var clearance: BooleanArray? = null
    internal var cellsChecked = 0
    internal var frontier: ClearanceAStarPolicy.Frontier? = null
    internal var primitiveFrontier: PrimitiveGridFrontier? = null
    internal var rollback: PathSearchRollback? = null
    internal var activeCache: PathClearanceCache? = null
    internal var cursor: PathGridKey? = null
    internal var cursorState: Int = -1
    internal var useDepartureLattice = false
    internal var rawPoints: MutableList<Position>? = null
    internal var simplified: MutableList<Position>? = null
    internal var anchor = start
    internal var simplifyStart = 0
    internal var simplifyProbe = 0
    internal var nearestKey: PathGridKey? = null
    internal var nearestState: Int = -1
    internal var endpoint = target
    internal var nearestDistance = Double.POSITIVE_INFINITY
    internal var nearestCenterDistance = Double.POSITIVE_INFINITY
    internal var boundaryKey: PathGridKey? = null
    internal var boundaryState: Int = -1
    internal var boundaryIndex = 0
    internal var localExpanded = 0
    override var path: List<Position>? = null
        internal set
    override val finished: Boolean get() = phase == ClearanceAStarPolicy.SearchPhase.FINISHED

    override fun fork(rollback: PathSearchRollback): ExactPathSearch =
        ClearPathSearch(policy, map, start, target, radius, hull, occupancy, counters?.copy(), nearest, preferWideCorridor).also {
            it.phase = phase
            it.usesCorridorFunnel = usesCorridorFunnel
            it.usesPrimitiveFrontier = usesPrimitiveFrontier
            it.startKey = startKey
            it.startStateIndex = startStateIndex
            it.goal = goal
            it.hullGrid = hullGrid
            // Clearance writes only beyond cellsChecked. The old prefix is intact after a failed step.
            it.clearance = clearance
            it.cellsChecked = cellsChecked
            it.frontier = frontier
            it.primitiveFrontier = primitiveFrontier
            it.rollback = rollback
            it.cursor = cursor
            it.cursorState = cursorState
            it.useDepartureLattice = useDepartureLattice
            it.rawPoints = rawPoints
            it.simplified = simplified
            it.anchor = anchor
            it.simplifyStart = simplifyStart
            it.simplifyProbe = simplifyProbe
            it.path = path
            it.nearestKey = nearestKey
            it.nearestState = nearestState
            it.endpoint = endpoint
            it.nearestDistance = nearestDistance
            it.nearestCenterDistance = nearestCenterDistance
            it.boundaryKey = boundaryKey
            it.boundaryState = boundaryState
            it.boundaryIndex = boundaryIndex
            it.localExpanded = localExpanded
            it.targetDirectBlocked = targetDirectBlocked
        }

    override fun advance(budget: PathWorkBudget, cache: PathClearanceCache?) {
        activeCache = cache
        while (!finished && budget.take(workCost(cache))) {
            when (phase) {
                ClearanceAStarPolicy.SearchPhase.START -> initialize(cache)
                ClearanceAStarPolicy.SearchPhase.APPROACH -> checkApproach(cache)
                ClearanceAStarPolicy.SearchPhase.CLEARANCE -> prepareClearance(cache)
                ClearanceAStarPolicy.SearchPhase.SEARCH -> if (usesPrimitiveFrontier) expandPrimitive(cache) else expand(cache)
                ClearanceAStarPolicy.SearchPhase.BOUNDARY -> considerOccupiedBoundary()
                ClearanceAStarPolicy.SearchPhase.RECONSTRUCT -> reconstruct()
                ClearanceAStarPolicy.SearchPhase.SIMPLIFY -> simplifyOne(cache)
                ClearanceAStarPolicy.SearchPhase.FINISHED -> error("Completed path cannot consume more work")
            }
        }
    }

    internal fun isOpenWaterRectNode(key: PathGridKey): Boolean {
        val rect = hull as? RectangularDeparture ?: return false
        if (occupancy != null || useDepartureLattice || key == startKey || key.cornerMode != 0) return false
        val span = rectOpenSafeHalfSpan
        if (key.col < span || key.col >= map.widthTiles - span ||
            key.row < span || key.row >= map.heightTiles - span
        ) return false
        if (map.clearanceRings(key.col, key.row) < span + 1) return false
        val from = routePoint(key.col, key.row)
        return !rect.canLeverAt(from) && !rect.canReverseDepartAt(from, key.heading)
    }

    internal fun workCost(cache: PathClearanceCache?): Int {
        if (phase != ClearanceAStarPolicy.SearchPhase.SEARCH || cache == null || hull !is RectangularDeparture || occupancy != null) return 8
        if (usesCorridorFunnel) return 1
        if (!useDepartureLattice) {
            val key = frontier?.open?.peek()?.key ?: return 8
            // Open-water pose expansions take O(1) work via the zero-allocation 8-neighbor fast path;
            // wall-adjacent / corner-pivot coastal expansions run up to 44 swept-capsule + turn checks
            // and must be metered at the standard deterministic 8-unit cost so giant-map coastal
            // fallback searches never starve frame pacing.
            return if (isOpenWaterRectNode(key)) 1 else 8
        }
        val key = frontier?.open?.peek()?.key ?: return 8
        val from = if (key == startKey) start else routePoint(key.col, key.row)
        return if (cache.departureNeighbors(map, hull, radius, start, from, key.heading) != null) 1 else 8
    }

    internal fun fallbackFromCorridorToPoseSearch(cache: PathClearanceCache?): Boolean {
        if (!usesCorridorFunnel || hull !is RectangularDeparture) return false
        val prevCorridor = usesCorridorFunnel
        val prevPrim = usesPrimitiveFrontier
        val prevPhase = phase
        usesCorridorFunnel = false
        usesPrimitiveFrontier = false
        rollback?.record {
            usesCorridorFunnel = prevCorridor
            usesPrimitiveFrontier = prevPrim
            phase = prevPhase
        }
        releaseFrontier()
        beginQueue(cache)
        return true
    }

    internal fun releaseFrontier() {
        val finishedFrontier = primitiveFrontier ?: return
        primitiveFrontier = null
        activeCache?.releasePrimitiveFrontier(finishedFrontier, rollback)
    }

    internal fun complete(points: List<Position>? = null) {
        releaseFrontier()
        path = points
        phase = ClearanceAStarPolicy.SearchPhase.FINISHED
    }

    internal fun initialize(cache: PathClearanceCache?) {
        if (counters != null) counters.actualSearchCalls++
        val width = map.widthTiles.toDouble() * map.tileWidth
        val height = map.heightTiles.toDouble() * map.tileHeight
        if (!MapBounds.contains(width, height, start, radius) ||
            !MapBounds.contains(width, height, target, if (nearest) 0.0 else radius)) return complete()
        val startCell = policy.cellOf(map, start) ?: return complete()
        goal = policy.cellOf(map, target) ?: return complete()
        if (PlanningCenterTerrain.intersects(map, start, radius) || !nearest && PlanningCenterTerrain.intersects(map, target, radius)) return complete()
        hullGrid = if (hull != null || nearest) HullTerrainGrid.authorized(map) else null
        // Every orientation contains this disk, so an obstructed disk rules out the endpoint.
        if (!nearest && hull is RectangularDeparture && hull.maneuver &&
            !UnitContact.poseFits(MovementCollisionShape.Circle(minOf(hull.shape.length, hull.shape.width) / 2.0),
                target, 0.0, checkNotNull(hullGrid))) return complete()
        val heading = hull?.heading ?: 0.0
        if (!nearest && hull !is RectangularDeparture && occupancy != null &&
            !occupancy.allows(target, target, heading, heading)) return complete()
        if (nearest && !canLeaveStart()) return complete()
        if (!arrival(start, target, heading, cache).isNaN()) return complete(listOf(target))
        // A displaced pose and its tile center are different reachable
        // states. Merging them prevents a legal rejoin around a bank corner.
        startKey = PathGridKey(startCell.first, startCell.second, heading,
            initialPose = start != TileCenters.point(map, startCell.first, startCell.second))
        if (nearest && start != TileCenters.point(map, startCell.first, startCell.second)) useDepartureLattice = true
        if (!nearest && policy.usesDefaultCenterClearance && !useDepartureLattice) {
            val (goalCol, goalRow) = checkNotNull(goal)
            if (hull !is RectangularDeparture) {
                val baseDisconnected = !map.isCellConnected(startCell.first, startCell.second, goalCol, goalRow)
                val reqRings = map.safeStrictRingsForHalfWidth(corridorHalfWidth)
                val useTwoByTwo = map.usesTwoByTwoForHalfWidth(corridorHalfWidth)
                val bandDisconnected = !baseDisconnected && reqRings >= 2 &&
                    !usesCorridorFunnel &&
                    map.clearanceRings(startCell.first, startCell.second) >= reqRings &&
                    map.clearanceRings(goalCol, goalRow) >= reqRings &&
                    !map.isConnected(startCell.first, startCell.second, goalCol, goalRow, reqRings)
                val corridorDisconnected = !baseDisconnected && !bandDisconnected &&
                    useTwoByTwo &&
                    map.twoByTwoComponentId(startCell.first, startCell.second) > 0 &&
                    map.twoByTwoComponentId(goalCol, goalRow) > 0 &&
                    !map.isWideCorridor2Connected(startCell.first, startCell.second, goalCol, goalRow)
                if ((baseDisconnected || bandDisconnected || corridorDisconnected) &&
                    !canUseDepartureLattice()
                ) {
                    return complete()
                }
            } else if (!map.isBlocked(startCell.first, startCell.second) &&
                !map.isBlocked(goalCol, goalRow)
            ) {
                val baseDisconnected = !map.isCellConnected(startCell.first, startCell.second, goalCol, goalRow)
                val rectReqRings = map.safeStrictRingsForHalfWidth(corridorHalfWidth)
                val useTwoByTwo = map.usesTwoByTwoForHalfWidth(corridorHalfWidth)
                val wideDisconnected = !baseDisconnected && rectReqRings >= 2 &&
                    map.clearanceRings(startCell.first, startCell.second) >= rectReqRings &&
                    map.clearanceRings(goalCol, goalRow) >= rectReqRings &&
                    !map.isConnected(startCell.first, startCell.second, goalCol, goalRow, rectReqRings)
                val shallowGapDisconnected = !baseDisconnected && !wideDisconnected &&
                    useTwoByTwo &&
                    map.twoByTwoComponentId(startCell.first, startCell.second) > 0 &&
                    map.twoByTwoComponentId(goalCol, goalRow) > 0 &&
                    !map.isWideCorridor2Connected(startCell.first, startCell.second, goalCol, goalRow)
                if ((baseDisconnected || wideDisconnected || shallowGapDisconnected) &&
                    !hull.canLeverAt(start) &&
                    !canUseDepartureLattice()
                ) {
                    return complete()
                }
                // When preferWideCorridor is requested but no rings>=2 corridor exists, bypass the futile
                // wide-corridor funnel immediately and fall back directly to full pose-space A*.
                if (preferWideCorridor && usesCorridorFunnel && !map.isSubdivided &&
                    map.clearanceRings(startCell.first, startCell.second) >= 2 &&
                    map.clearanceRings(goalCol, goalRow) >= 2 &&
                    !map.isConnected(startCell.first, startCell.second, goalCol, goalRow, 2)
                ) {
                    usesCorridorFunnel = false
                    usesPrimitiveFrontier = false
                }
            }
        }
        if (!nearest && !checkEverySegment && cache?.reuseApproach == true) phase = ClearanceAStarPolicy.SearchPhase.APPROACH
        else loadClearance(cache)
    }

    // A shortcut still needs a charged final segment check. A rejected probe resumes
    // the exact search without repeating the direct segment on the next step.
    internal fun checkApproach(cache: PathClearanceCache?) {
        val route = cache?.approachTo(map, radius, start, target)
        if (route != null) complete(route) else loadClearance(cache)
    }

    internal fun loadClearance(cache: PathClearanceCache?) {
        if (policy.usesDefaultCenterClearance) {
            beginQueue(cache)
            return
        }
        val cached = cache?.get(map, radius)
        clearance = cached ?: BooleanArray(map.widthTiles * map.heightTiles)
        if (cached == null) phase = ClearanceAStarPolicy.SearchPhase.CLEARANCE else beginQueue(cache)
    }

    internal fun prepareClearance(cache: PathClearanceCache?) {
        val cells = checkNotNull(clearance)
        val limit = minOf(cells.size, cellsChecked + ClearanceAStarPolicy.CLEARANCE_CELLS_PER_WORK)
        while (cellsChecked < limit) {
            val index = cellsChecked++
            if (counters != null) counters.candidatesChecked++
            cells[index] = checkNotNull(policy.candidateFilter).invoke(map, index % map.widthTiles, index / map.widthTiles, radius)
        }
        if (cellsChecked == cells.size) {
            cache?.put(map, radius, cells)
            beginQueue(cache)
        }
    }

    internal fun beginQueue(cache: PathClearanceCache? = null) {
        val (col, row) = checkNotNull(goal)
        if (!nearest && !checkEverySegment && !isCandidate(col, row) && !useDepartureLattice && !canUseDepartureLattice()) return complete()
        val first = checkNotNull(startKey)
        if (usesPrimitiveFrontier) {
            val prior = primitiveFrontier
            val pf = if (prior != null && rollback == null) {
                prior.resetForNextSearch()
                prior
            } else {
                if (prior != null) {
                    primitiveFrontier = null
                    (cache ?: activeCache)?.releasePrimitiveFrontier(prior, rollback)
                }
                val cellCount = map.widthTiles * map.heightTiles
                (cache ?: activeCache)?.acquirePrimitiveFrontier(map.widthTiles, map.heightTiles, rollback)
                    ?: PrimitiveGridFrontier(map.widthTiles, map.heightTiles, initialPoseIndex = cellCount)
            }
            primitiveFrontier = pf
            val startIdx = if (first.initialPose && !usesCorridorFunnel) map.widthTiles * map.heightTiles else pf.stateIndex(first.col, first.row)
            startStateIndex = startIdx
            val baseRem = policy.heuristic(first.col, first.row, col, row)
            val remaining = if (usesCorridorFunnel) baseRem * 2 else baseRem
            if (counters != null) {
                counters.enqueued++
                counters.heuristicCalls++
            }
            pf.setRootWithStart(startIdx, remaining, first.col, first.row, rollback)
        } else {
            val routes = ClearanceAStarPolicy.Frontier(map.widthTiles, map.heightTiles)
            frontier = routes
            routes.setRoot(first)
            enqueue(routes, first, 0)
        }
        val prevExpanded = localExpanded
        localExpanded = 0
        rollback?.record { localExpanded = prevExpanded }
        phase = ClearanceAStarPolicy.SearchPhase.SEARCH
    }

    internal fun isCandidate(col: Int, row: Int): Boolean {
        if (policy.usesDefaultCenterClearance) {
            if (counters != null) counters.candidatesChecked++
            return map.allowsCenter(col, row, radius)
        }
        return checkNotNull(clearance)[row * map.widthTiles + col]
    }

    // A legal center can lie between tile centers, for example in a two-tile canal.
    // Keep the grid spacing while preserving the departure's offset within each cell.
    internal fun canUseDepartureLattice(): Boolean {
        val canDepartBetweenCenters = (hull as? RectangularDeparture)?.maneuver == true ||
            (hull == null && occupancy != null) ||
            (hull is HullRoute.Circle && occupancy != null && localExpanded <= 4)
        if (!canDepartBetweenCenters || useDepartureLattice) return false
        val key = checkNotNull(startKey)
        return start != TileCenters.point(map, key.col, key.row)
    }

    internal fun routePoint(col: Int, row: Int): Position {
        if (!useDepartureLattice) return policy.point((col + 0.5) * map.tileWidth, (row + 0.5) * map.tileHeight)
        val origin = checkNotNull(startKey)
        return policy.point(start.x + (col - origin.col).toDouble() * map.tileWidth,
            start.y + (row - origin.row).toDouble() * map.tileHeight)
    }

    internal fun routePoint(key: PathGridKey): Position {
        if (key.cornerMode == 0) return routePoint(key.col, key.row)
        val baseX = (key.col + 0.5) * map.tileWidth
        val baseY = (key.row + 0.5) * map.tileHeight
        if (hull !is RectangularDeparture) return Position(baseX, baseY)
        val sx = if (key.cornerMode == 1 || key.cornerMode == 3) -1.0 else 1.0
        val sy = if (key.cornerMode == 1 || key.cornerMode == 2) -1.0 else 1.0
        return policy.point(baseX + sx * rectPivotShift, baseY + sy * rectPivotShift)
    }

    internal fun hasOpenCornerBlock(col: Int, row: Int, cornerMode: Int): Boolean {
        val dx = if (cornerMode == 1 || cornerMode == 3) -1 else 1
        val dy = if (cornerMode == 1 || cornerMode == 2) -1 else 1
        val c2 = col + dx
        val r2 = row + dy
        if (c2 !in 0 until map.widthTiles || r2 !in 0 until map.heightTiles) return false
        if (map.isBlocked(col, row) || map.isBlocked(c2, row) ||
            map.isBlocked(col, r2) || map.isBlocked(c2, r2)) return false
        // Only emit interior 2x2 turn pivots at genuinely wall-constrained 2x2 boxes
        // (never on open ocean where standard tile centers already have full swing clearance).
        val minC = minOf(col, c2)
        val maxC = maxOf(col, c2)
        val minR = minOf(row, r2)
        val maxR = maxOf(row, r2)
        if (minC == 0 || maxC == map.widthTiles - 1 || minR == 0 || maxR == map.heightTiles - 1) {
            return true
        }
        // Inner 2x2 [minC..maxC] x [minR..maxR] is already verified unblocked above, so any
        // blocked bit in the 4x4 outer box lies strictly on its perimeter ring.
        return map.anyBlockedPrim(minC - 1, maxC + 1, minR - 1, maxR + 1) { _, _ -> true }
    }

    internal fun arrival(from: Position, point: Position, heading: Double, cache: PathClearanceCache?): Double {
        if (cache != null && hull is RectangularDeparture && occupancy == null)
            return cache.rectangularArrival(map, checkNotNull(hullGrid), hull, from, point, heading)
        val next = when (hull) {
            null -> if (PlanningSegmentClearance.allows(map, from, point, radius)) heading else Double.NaN
            is RectangularDeparture -> hull.arrivalHeading(checkNotNull(hullGrid), from, point, heading)
            is HullRoute.Circle -> hull.arrival(checkNotNull(hullGrid), from, point, heading) ?: Double.NaN
        }
        return if (!next.isNaN() && occupancy?.allows(from, point, heading, next) == false) Double.NaN else next
    }

    internal fun enqueue(routes: ClearanceAStarPolicy.Frontier, key: PathGridKey, cost: Int) {
        val (goalCol, goalRow) = checkNotNull(goal)
        val remaining = if (hull == null) policy.heuristic(key.col, key.row, goalCol, goalRow)
            else maxOf(kotlin.math.abs(key.col - goalCol), kotlin.math.abs(key.row - goalRow))
        if (counters != null) {
            counters.enqueued++
            counters.heuristicCalls++
        }
        val node = ClearanceAStarPolicy.Node(key, cost, cost + remaining)
        routes.open += node
        rollback?.pose(routes)?.added(node)
    }

}

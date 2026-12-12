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


internal fun ClearPathSearch.expandPrimitive(cache: PathClearanceCache?) {
    val pf = checkNotNull(primitiveFrontier)
    val sKey = checkNotNull(startKey)
    val startCol = sKey.col
    val startRow = sKey.row
    var currentState = -1
    var currentG = 0
    val hasEntry = pf.poll(startCol, startRow, rollback) { st, g, _ ->
        currentState = st
        currentG = g
    }
    if (!hasEntry) {
        if (fallbackFromCorridorToPoseSearch(cache)) {
            return
        }
        if (canUseDepartureLattice()) {
            useDepartureLattice = true
            beginQueue(cache)
        } else if (nearestState >= 0) {
            cursorState = nearestState
            rawPoints = mutableListOf()
            phase = ClearanceAStarPolicy.SearchPhase.RECONSTRUCT
        } else complete()
        return
    }
    if (counters != null) counters.popped++
    if (pf.costOf(currentState) != currentG) return
    val curCol = pf.colOf(currentState, startCol)
    val curRow = pf.rowOf(currentState, startRow)
    val isStart = currentState == startStateIndex
    val from = if (isStart) start else routePoint(curCol, curRow)
    if (nearest) considerNearestPrimitive(currentState, from)
    val (goalCol, goalRow) = checkNotNull(goal)
    if (usesCorridorFunnel) {
        if (curCol == goalCol && curRow == goalRow) {
            val funnelRoute = PaddedPortalFunnel.buildRoute(
                map = map,
                hullGrid = checkNotNull(hullGrid),
                pf = pf,
                goalState = currentState,
                startState = startStateIndex,
                startCol = startCol,
                startRow = startRow,
                start = start,
                target = target,
                hull = hull,
                fallbackRadius = radius,
            )
            if (funnelRoute != null) {
                complete(funnelRoute)
            } else if (!fallbackFromCorridorToPoseSearch(cache)) {
                complete()
            }
            return
        }
        if (counters != null) counters.expanded++
        val prevLocalExp = localExpanded
        localExpanded = prevLocalExp + 1
        rollback?.record { localExpanded = prevLocalExp }
        val w = map.widthTiles
        val h = map.heightTiles
        val preferHoriz = kotlin.math.abs(goalCol - curCol) >= kotlin.math.abs(goalRow - curRow)
        if (preferHoriz) {
            if (goalCol >= curCol) {
                if (curCol + 1 < w) considerCorridorNeighbor(pf, currentState, from, curCol + 1, curRow, goalCol, goalRow, startCol, startRow, currentG, isStart)
                if (curCol > 0) considerCorridorNeighbor(pf, currentState, from, curCol - 1, curRow, goalCol, goalRow, startCol, startRow, currentG, isStart)
            } else {
                if (curCol > 0) considerCorridorNeighbor(pf, currentState, from, curCol - 1, curRow, goalCol, goalRow, startCol, startRow, currentG, isStart)
                if (curCol + 1 < w) considerCorridorNeighbor(pf, currentState, from, curCol + 1, curRow, goalCol, goalRow, startCol, startRow, currentG, isStart)
            }
            if (goalRow >= curRow) {
                if (curRow + 1 < h) considerCorridorNeighbor(pf, currentState, from, curCol, curRow + 1, goalCol, goalRow, startCol, startRow, currentG, isStart)
                if (curRow > 0) considerCorridorNeighbor(pf, currentState, from, curCol, curRow - 1, goalCol, goalRow, startCol, startRow, currentG, isStart)
            } else {
                if (curRow > 0) considerCorridorNeighbor(pf, currentState, from, curCol, curRow - 1, goalCol, goalRow, startCol, startRow, currentG, isStart)
                if (curRow + 1 < h) considerCorridorNeighbor(pf, currentState, from, curCol, curRow + 1, goalCol, goalRow, startCol, startRow, currentG, isStart)
            }
        } else {
            if (goalRow >= curRow) {
                if (curRow + 1 < h) considerCorridorNeighbor(pf, currentState, from, curCol, curRow + 1, goalCol, goalRow, startCol, startRow, currentG, isStart)
                if (curRow > 0) considerCorridorNeighbor(pf, currentState, from, curCol, curRow - 1, goalCol, goalRow, startCol, startRow, currentG, isStart)
            } else {
                if (curRow > 0) considerCorridorNeighbor(pf, currentState, from, curCol, curRow - 1, goalCol, goalRow, startCol, startRow, currentG, isStart)
                if (curRow + 1 < h) considerCorridorNeighbor(pf, currentState, from, curCol, curRow + 1, goalCol, goalRow, startCol, startRow, currentG, isStart)
            }
            if (goalCol >= curCol) {
                if (curCol + 1 < w) considerCorridorNeighbor(pf, currentState, from, curCol + 1, curRow, goalCol, goalRow, startCol, startRow, currentG, isStart)
                if (curCol > 0) considerCorridorNeighbor(pf, currentState, from, curCol - 1, curRow, goalCol, goalRow, startCol, startRow, currentG, isStart)
            } else {
                if (curCol > 0) considerCorridorNeighbor(pf, currentState, from, curCol - 1, curRow, goalCol, goalRow, startCol, startRow, currentG, isStart)
                if (curCol + 1 < w) considerCorridorNeighbor(pf, currentState, from, curCol + 1, curRow, goalCol, goalRow, startCol, startRow, currentG, isStart)
            }
        }
        return
    }
    val reached = if (nearest) nearestDistance == 0.0
        else if (checkEverySegment) arrival(from, target, 0.0, cache) != null
        else curCol == goalCol && curRow == goalRow
    if (reached) {
        cursorState = if (nearest) nearestState else currentState
        rawPoints = mutableListOf()
        phase = ClearanceAStarPolicy.SearchPhase.RECONSTRUCT
        return
    }
    if (counters != null) counters.expanded++
    val prevLocalExp = localExpanded
    localExpanded = prevLocalExp + 1
    rollback?.record { localExpanded = prevLocalExp }
    val nextG = currentG + 1
    val w = map.widthTiles
    val h = map.heightTiles
    if (isStart && from != routePoint(curCol, curRow)) {
        considerPrimitiveNeighbor(pf, currentState, from, curCol, curRow, goalCol, goalRow, startCol, startRow, nextG, cache, isStart)
    }
    if (curRow > 0) considerPrimitiveNeighbor(pf, currentState, from, curCol, curRow - 1, goalCol, goalRow, startCol, startRow, nextG, cache, isStart)
    if (curCol > 0) considerPrimitiveNeighbor(pf, currentState, from, curCol - 1, curRow, goalCol, goalRow, startCol, startRow, nextG, cache, isStart)
    if (curCol + 1 < w) considerPrimitiveNeighbor(pf, currentState, from, curCol + 1, curRow, goalCol, goalRow, startCol, startRow, nextG, cache, isStart)
    if (curRow + 1 < h) considerPrimitiveNeighbor(pf, currentState, from, curCol, curRow + 1, goalCol, goalRow, startCol, startRow, nextG, cache, isStart)

    if (nearest && (occupancy?.nearestBoundaryCount ?: 0) > 0) {
        boundaryState = currentState
        boundaryIndex = 0
        phase = ClearanceAStarPolicy.SearchPhase.BOUNDARY
    }
}

internal fun ClearPathSearch.considerPrimitiveNeighbor(
    pf: PrimitiveGridFrontier,
    currentState: Int,
    from: Position,
    col: Int,
    row: Int,
    goalCol: Int,
    goalRow: Int,
    startCol: Int,
    startRow: Int,
    nextG: Int,
    cache: PathClearanceCache?,
    isStart: Boolean,
) {
    if (counters != null) counters.neighborsChecked++
    val nextState = pf.stateIndex(col, row)
    if (nextG >= pf.costOf(nextState)) return
    if (if (useDepartureLattice) map.isBlocked(col, row) else !isCandidate(col, row)) return
    val point = routePoint(col, row)
    if (checkEverySegment) {
        if (!(fastOrthogonalCircleStep && !isStart && !useDepartureLattice)) {
            if (arrival(from, point, 0.0, cache) == null) return
        }
    } else if (isStart && !PlanningSegmentClearance.allows(map, from, point, radius)) {
        return
    }
    val rem = policy.heuristic(col, row, goalCol, goalRow)
    if (pf.tryRelaxWithStart(nextState, currentState, nextG, nextG + rem, startCol, startRow, rollback)) {
        if (counters != null) {
            counters.enqueued++
            counters.heuristicCalls++
        }
    }
}

internal fun ClearPathSearch.considerCorridorNeighbor(
    pf: PrimitiveGridFrontier,
    currentState: Int,
    from: Position,
    col: Int,
    row: Int,
    goalCol: Int,
    goalRow: Int,
    startCol: Int,
    startRow: Int,
    currentG: Int,
    isStart: Boolean,
) {
    if (counters != null) counters.neighborsChecked++
    if (map.isBlocked(col, row)) return
    val rings = map.clearanceRings(col, row)
    if (rings <= 0) return
    val stepCost = if (rings >= 2) 2 else 3
    val nextG = currentG + stepCost
    val nextState = pf.stateIndex(col, row)
    if (nextG >= pf.costOf(nextState)) return
    val minTile = minOf(map.tileWidth, map.tileHeight).toDouble()
    val edgeInset = minOf(corridorHalfWidth, minTile * 0.45)
    if (!map.allowsCenter(col, row, edgeInset)) return
    val nearEndpoint = if (preferWideCorridor) {
        col == goalCol && row == goalRow
    } else {
        (kotlin.math.abs(col - startCol) <= 1 && kotlin.math.abs(row - startRow) <= 1) ||
            (kotlin.math.abs(col - goalCol) <= 1 && kotlin.math.abs(row - goalRow) <= 1)
    }
    if (!nearEndpoint && !PaddedPortalFunnel.allowsCorridorCell(map, col, row, corridorHalfWidth, preferWideCorridor = preferWideCorridor)) {
        return
    }
    if (isStart) {
        val cellCenter = TileCenters.point(map, col, row)
        val startClearR = (corridorHalfWidth - 0.5).coerceAtLeast(0.5)
        if (!PlanningSegmentClearance.allows(map, from, cellCenter, startClearR, 0.0)) return
    }
    val rem = policy.heuristic(col, row, goalCol, goalRow) * 2
    if (pf.tryRelaxWithStart(nextState, currentState, nextG, nextG + rem, startCol, startRow, rollback)) {
        if (counters != null) {
            counters.enqueued++
            counters.heuristicCalls++
        }
    }
}

internal fun ClearPathSearch.expand(cache: PathClearanceCache?) {
    val routes = checkNotNull(frontier)
    val current = routes.open.poll()
    if (current == null) {
        if (canUseDepartureLattice()) {
            useDepartureLattice = true
            beginQueue(cache)
        } else if (nearestKey != null) {
            cursor = nearestKey
            rawPoints = mutableListOf()
            phase = ClearanceAStarPolicy.SearchPhase.RECONSTRUCT
        } else complete()
        return
    }
    rollback?.record { routes.open += current }
    if (counters != null) counters.popped++
    val key = current.key
    if (routes.costOf(key) != current.g) return
    val from = if (key == startKey) start else routePoint(key)
    if (nearest) considerNearest(key, from)
    val targetCell = checkNotNull(goal)
    val reached = if (nearest) nearestDistance == 0.0
        else if (checkEverySegment) {
            if (cache != null && hull is RectangularDeparture && occupancy == null) {
                val cellIdx = key.row * map.widthTiles + key.col
                val canMemoDirect = key.cornerMode == 0 && key != startKey && !hull.canLeverAt(from)
                val blockedBits = targetDirectBlocked
                if (canMemoDirect && blockedBits != null && ((blockedBits[cellIdx ushr 6] ushr (cellIdx and 63)) and 1L) != 0L) {
                    false
                } else {
                    val res = cache.rectangularTargetArrival(map, checkNotNull(hullGrid), hull, from, target, key.heading)
                    if (res == PathClearanceCache.RectangleChecks.DIRECT_MOVE_BLOCKED && canMemoDirect) {
                        val bits = blockedBits ?: LongArray((map.widthTiles * map.heightTiles + 63) ushr 6).also {
                            targetDirectBlocked = it
                        }
                        bits[cellIdx ushr 6] = bits[cellIdx ushr 6] or (1L shl (cellIdx and 63))
                    }
                    res >= 0.0
                }
            } else {
                arrival(from, target, key.heading, cache) != null
            }
        }
        else key.col == targetCell.first && key.row == targetCell.second
    if (reached) {
        cursor = if (nearest) nearestKey else key
        rawPoints = mutableListOf()
        phase = ClearanceAStarPolicy.SearchPhase.RECONSTRUCT
        return
    }
    if (counters != null) counters.expanded++
    val nextCost = current.g + 1
    fun visit(next: PathGridKey) {
        val slot = routes.denseSlot(next)
        if (slot >= 0) {
            val prevCost = routes.denseCostOf(slot)
            if (nextCost < prevCost) {
                val prevParent = routes.denseParentOf(slot)
                routes.setDense(slot, nextCost, key)
                rollback?.record { routes.setDense(slot, prevCost, prevParent) }
                enqueue(routes, next, nextCost)
            }
        } else {
            val existing = routes.states[next]
            if (existing == null) {
                routes.states[next] = ClearanceAStarPolicy.FrontierEntry(nextCost, key)
                rollback?.record { routes.states.remove(next) }
                enqueue(routes, next, nextCost)
            } else if (nextCost < existing.cost) {
                val prevCost = existing.cost
                val prevParent = existing.parent
                existing.cost = nextCost
                existing.parent = key
                rollback?.record {
                    existing.cost = prevCost
                    existing.parent = prevParent
                }
                enqueue(routes, next, nextCost)
            }
        }
    }
    val w = map.widthTiles
    val h = map.heightTiles
    if (hull is RectangularDeparture && occupancy == null && !useDepartureLattice &&
        key != startKey && key.cornerMode == 0 &&
        key.col >= rectOpenSafeHalfSpan && key.col < w - rectOpenSafeHalfSpan &&
        key.row >= rectOpenSafeHalfSpan && key.row < h - rectOpenSafeHalfSpan &&
        map.clearanceRings(key.col, key.row) >= rectOpenSafeHalfSpan + 1 &&
        !hull.canLeverAt(from) && !hull.canReverseDepartAt(from, key.heading)
    ) {
        // O(1) open-water neighbor fast path: all 8 neighbor cells and swept bounding boxes
        // are strictly in bounds and free of blocked tiles (zero cache lookup, zero atan2,
        // zero TileCenters/NeighborSource/ArrayList allocation, and zero PathGridKey allocation
        // on already-better dense frontier slots).
        if (counters != null) counters.neighborsChecked += 8
        val directArr = checkNotNull(rectOffsetDirectHeading)
        val revArr = checkNotNull(rectOffsetRevHeading)
        val allowRev = hull.reverse
        val curH = key.heading
        val kc = key.col
        val kr = key.row
        for (i in 0 until 8) {
            val nc = kc + ClearanceAStarPolicy.RECT_OFFSET_DX[i]
            val nr = kr + ClearanceAStarPolicy.RECT_OFFSET_DY[i]
            val dH = directArr[i]
            val nextH = if (allowRev && kotlin.math.abs(ScreenPlane.difference(dH, curH)) > 100.0) revArr[i] else dH
            val d8 = ClearanceAStarPolicy.headingToDir8(nextH)
            if (d8 >= 0) {
                val slot = ((nr * w + nc) shl 3) or d8
                val prevCost = routes.denseCostOf(slot)
                if (nextCost < prevCost) {
                    val prevParent = routes.denseParentOf(slot)
                    routes.setDense(slot, nextCost, key)
                    rollback?.record { routes.setDense(slot, prevCost, prevParent) }
                    enqueue(routes, PathGridKey(nc, nr, nextH), nextCost)
                }
            } else {
                visit(PathGridKey(nc, nr, nextH))
            }
        }
    } else if (cache != null && hull is RectangularDeparture && occupancy == null && !useDepartureLattice &&
        key != startKey && !hull.canLeverAt(from) && !hull.canReverseDepartAt(from, key.heading)
    ) {
        val neighbors = cache.rectangularNeighbors(map, hull, radius, key, from) {
            buildList { scanNeighbors(key, from, cache) { add(it) } }
        }
        for (i in 0 until neighbors.size) visit(neighbors[i])
    } else if (cache != null && hull is RectangularDeparture && occupancy == null && useDepartureLattice) {
        val neighbors = cache.departureNeighbors(map, hull, radius, start, from, key.heading)
            ?: buildList { scanNeighbors(key, from, cache) { add(it) } }.also {
                cache.rememberDepartureNeighbors(map, hull, radius, start, from, key.heading, it, rollback)
            }
        for (i in 0 until neighbors.size) visit(neighbors[i])
    } else scanNeighbors(key, from, cache, ::visit)
    if (nearest && (occupancy?.nearestBoundaryCount ?: 0) > 0) {
        boundaryKey = key
        boundaryIndex = 0
        phase = ClearanceAStarPolicy.SearchPhase.BOUNDARY
    }
}

/** One occupant's continuous extremum per work unit, with scalar rollback state. */
internal fun ClearPathSearch.considerOccupiedBoundary() {
    val obstacles = checkNotNull(occupancy)
    if (boundaryIndex == obstacles.nearestBoundaryCount) {
        phase = ClearanceAStarPolicy.SearchPhase.SEARCH
        return
    }
    val probe = obstacles.nearestBoundary(boundaryIndex++, target) ?: return
    val shape = (hull as? HullRoute.Circle)?.let { MovementCollisionShape.Circle(it.radius) }
        ?: if (hull == null) MovementCollisionShape.Circle(radius) else return
    // A circle scores the same at every heading. Only a better endpoint needs a swept route check.
    val distance = MoveArrival.distanceToHull(shape, probe, 0.0, target)
    val center = ScreenPlane.distanceSquared(probe, target)
    if (!(distance < nearestDistance || distance == nearestDistance && center < nearestCenterDistance)) return
    val from: Position
    val fromHeading: Double
    if (usesPrimitiveFrontier) {
        val st = boundaryState
        val pf = checkNotNull(primitiveFrontier)
        val sKey = checkNotNull(startKey)
        from = if (st == startStateIndex) start else routePoint(pf.colOf(st, sKey.col), pf.rowOf(st, sKey.row))
        fromHeading = 0.0
    } else {
        val key = checkNotNull(boundaryKey)
        from = if (key == startKey) start else routePoint(key)
        fromHeading = key.heading
    }
    val heading = ScreenPlane.desired(from, probe)
    if (!UnitContact.poseFits(shape, probe, heading, checkNotNull(hullGrid)) ||
        arrival(from, probe, fromHeading, null) == null) return
    nearestDistance = distance
    nearestCenterDistance = center
    if (usesPrimitiveFrontier) nearestState = boundaryState else nearestKey = boundaryKey
    endpoint = probe
}

internal fun ClearPathSearch.canLeaveStart(): Boolean {
    val shape = when (hull) {
        is RectangularDeparture -> hull.shape
        is HullRoute.Circle -> MovementCollisionShape.Circle(hull.radius)
        null -> MovementCollisionShape.Circle(radius)
    }
    val circleBoundR = (hull as? HullRoute.Circle)?.boundaryRadius ?: radius
    val grid = checkNotNull(hullGrid)
    if (shape is MovementCollisionShape.Circle && circleBoundR > shape.radius) {
        val sc = policy.cellOf(map, start)
        if (sc != null) {
            val hasPassableOrtho = ClearanceAStarPolicy.orthogonal.any { (dc, dr) ->
                val nc = sc.first + dc
                val nr = sc.second + dr
                nc in 0 until map.widthTiles && nr in 0 until map.heightTiles && !map.isBlocked(nc, nr)
            }
            if (!hasPassableOrtho && circleBoundR >= minOf(map.tileWidth, map.tileHeight) * 0.5) {
                return false
            }
        }
    }
    val before = hull?.heading ?: 0.0
    val headings = listOf(before, ScreenPlane.desired(start, target)) + (0..7).map { it * 45.0 }
    val travel = minOf(map.tileWidth, map.tileHeight) / 4.0
    val roundoff = 128.0 * Math.ulp(maxOf(kotlin.math.abs(start.x), kotlin.math.abs(start.y)))
    for (heading in headings) {
        if (shape is MovementCollisionShape.Rectangle &&
            RectangularTurn.resolve(grid, shape, start, before, heading) != heading) continue
        val drift = ScreenPlane.displacement(heading, travel)
        val aim = Position(start.x + drift.x, start.y + drift.y)
        val end = when (shape) {
            is MovementCollisionShape.Circle -> CircularTerrain(shape.radius, circleBoundR).resolve(grid, start, aim)
            is MovementCollisionShape.Rectangle -> RectangularTerrain(shape, heading).resolve(grid, start, aim)
        }
        val endDx = end.x - start.x
        val endDy = end.y - start.y
        val roundoffSq = roundoff * roundoff
        if (endDx * endDx + endDy * endDy <= roundoffSq) continue
        val checkCircleBound = shape is MovementCollisionShape.Circle
        val endLegal = MapBounds.contains(grid.width, grid.height, end, if (checkCircleBound) circleBoundR else 0.0) &&
            UnitContact.poseFits(shape, end, heading, grid) &&
            occupancy?.allows(start, end, before, heading) != false
        if (endLegal) return true
        var low = 0.0
        var high = 1.0
        repeat(48) {
            val mid = (low + high) / 2.0
            val point = Position(start.x + endDx * mid, start.y + endDy * mid)
            if (MapBounds.contains(grid.width, grid.height, point, if (checkCircleBound) circleBoundR else 0.0) &&
                UnitContact.poseFits(shape, point, heading, grid) &&
                occupancy?.allows(start, point, before, heading) != false
            ) {
                low = mid
                val mx = endDx * mid
                val my = endDy * mid
                if (mx * mx + my * my > roundoffSq) return true
            } else {
                high = mid
            }
        }
        val dx = endDx * low
        val dy = endDy * low
        if (dx * dx + dy * dy > roundoffSq) return true
    }
    if (shape is MovementCollisionShape.Rectangle && (hull as? RectangularDeparture)?.canReverseDepartAt(start) == true) {
        val backDrift = ScreenPlane.displacement(ScreenPlane.normalize(before + 180.0), travel)
        val backAim = Position(start.x + backDrift.x, start.y + backDrift.y)
        val backEnd = RectangularTerrain(shape, before).resolve(grid, start, backAim)
        val bdx = backEnd.x - start.x
        val bdy = backEnd.y - start.y
        if (bdx * bdx + bdy * bdy > roundoff * roundoff && UnitContact.poseFits(shape, backEnd, before, grid) &&
            occupancy?.allows(start, backEnd, before, before) != false
        ) {
            return true
        }
    }
    return false
}

internal fun ClearPathSearch.considerNearestPrimitive(state: Int, from: Position) {
    val circleBoundR = (hull as? HullRoute.Circle)?.boundaryRadius ?: radius
    val terrainR = when (hull) {
        is HullRoute.Circle -> hull.radius
        else -> radius
    }
    val shape = MovementCollisionShape.Circle(terrainR)
    val grid = checkNotNull(hullGrid)
    val direction = ScreenPlane.desired(from, target)
    val end = CircularTerrain(terrainR, circleBoundR).resolve(grid, from, target)
    fun legal(point: Position): Boolean =
        MapBounds.contains(grid.width, grid.height, point, circleBoundR) &&
            UnitContact.poseFits(shape, point, direction, grid) &&
            occupancy?.allows(from, point, 0.0, direction) != false
    val point = if (legal(end)) end else {
        var low = 0.0
        var high = 1.0
        val segDx = end.x - from.x
        val segDy = end.y - from.y
        repeat(48) {
            val mid = (low + high) * 0.5
            val candidate = Position(from.x + segDx * mid, from.y + segDy * mid)
            if (legal(candidate)) low = mid else high = mid
        }
        Position(from.x + segDx * low, from.y + segDy * low)
    }
    if (!legal(point)) return
    val probes = listOf(point, Position(point.x, target.y), Position(target.x, point.y))
    for (probe in probes) {
        val distance = MoveArrival.distanceToHull(shape, probe, if (probe == from) 0.0 else direction, target)
        val center = ScreenPlane.distanceSquared(probe, target)
        if (distance < nearestDistance || distance == nearestDistance && center < nearestCenterDistance) {
            if (probe != point && (!legal(probe) || arrival(from, probe, 0.0, null) == null)) continue
            nearestDistance = distance
            nearestCenterDistance = center
            nearestState = state
            endpoint = probe
        }
    }
}

internal fun ClearPathSearch.considerNearest(key: PathGridKey, from: Position) {
    val circleBoundR = (hull as? HullRoute.Circle)?.boundaryRadius ?: radius
    val shape = when (hull) {
        is RectangularDeparture -> hull.shape
        is HullRoute.Circle -> MovementCollisionShape.Circle(hull.radius)
        null -> MovementCollisionShape.Circle(radius)
    }
    val grid = checkNotNull(hullGrid)
    val direction = ScreenPlane.desired(from, target)
    val headings = if (shape is MovementCollisionShape.Rectangle) listOf(direction, key.heading) else listOf(direction)
    for (heading in headings) {
        if (shape is MovementCollisionShape.Rectangle &&
            (RectangularTurn.resolve(grid, shape, from, key.heading, heading) != heading ||
                !UnitContact.poseFits(shape, from, heading, grid))) continue
        val aim = if (shape is MovementCollisionShape.Rectangle && heading == key.heading && heading != direction) {
            val forward = ScreenPlane.displacement(heading, 1.0)
            val travel = maxOf(0.0, (target.x - from.x) * forward.x + (target.y - from.y) * forward.y)
            Position(from.x + forward.x * travel, from.y + forward.y * travel)
        } else target
        var point = when (shape) {
            is MovementCollisionShape.Circle -> CircularTerrain(shape.radius, circleBoundR).resolve(grid, from, aim)
            is MovementCollisionShape.Rectangle -> RectangularTerrain(shape, heading).resolve(grid, from, aim)
        }
        fun legal(probe: Position): Boolean {
            val inBounds = if (shape is MovementCollisionShape.Circle) {
                MapBounds.contains(grid.width, grid.height, probe, circleBoundR)
            } else true
            return inBounds && UnitContact.poseFits(shape, probe, heading, grid) &&
                occupancy?.allows(from, probe, key.heading, heading) != false
        }
        if (!legal(point)) {
            var low = 0.0
            var high = 1.0
            val end = point
            // Fixed-size continuous refinement, independent of searched map size.
            repeat(48) {
                val mid = (low + high) / 2.0
                val probe = Position(from.x + (end.x - from.x) * mid, from.y + (end.y - from.y) * mid)
                if (legal(probe)) low = mid else high = mid
            }
            point = Position(from.x + (end.x - from.x) * low, from.y + (end.y - from.y) * low)
            if (!legal(point)) continue
        }
        // A clipped ray need not meet an axis-aligned bank at its closest
        // tangent when the click lies between lattice rows or columns.
        val probes = if (shape is MovementCollisionShape.Circle)
            listOf(point, Position(point.x, target.y), Position(target.x, point.y)) else listOf(point)
        for (probe in probes) {
            val distance = MoveArrival.distanceToHull(shape, probe, if (probe == from) key.heading else heading, target)
            val center = ScreenPlane.distanceSquared(probe, target)
            if (distance < nearestDistance || distance == nearestDistance && center < nearestCenterDistance) {
                if (probe != point && (!legal(probe) || arrival(from, probe, key.heading, null) == null)) continue
                nearestDistance = distance
                nearestCenterDistance = center
                nearestKey = key
                endpoint = probe
            }
        }
    }
}

internal inline fun ClearPathSearch.scanNeighbors(key: PathGridKey, from: Position, cache: PathClearanceCache?,
                                 accept: (PathGridKey) -> Unit) {
    val includeSelf = (key == startKey && from != routePoint(key.col, key.row)) || key.cornerMode != 0
    val directions = if (includeSelf) listOf(0 to 0) + offsets else offsets
    val w = map.widthTiles
    val h = map.heightTiles
    val tw = map.tileWidth.toDouble()
    val th = map.tileHeight.toDouble()
    val rectPivot = rectSupportsPivot && !useDepartureLattice && (
        key.col <= 2 || key.col >= w - 3 || key.row <= 2 || key.row >= h - 3 ||
            map.anyBlockedPrim(key.col - 3, key.col + 3, key.row - 3, key.row + 3) { _, _ -> true }
        )
    for ((dx, dy) in directions) {
        val col = key.col + dx
        val row = key.row + dy
        if (col !in 0 until w || row !in 0 until h) continue
        if (counters != null) counters.neighborsChecked++
        if (if (useDepartureLattice) map.isBlocked(col, row) else !isCandidate(col, row)) continue
        val point = routePoint(col, row)
        if (point != from) {
            val heading = if (checkEverySegment) arrival(from, point, key.heading, cache) else {
                if (key == startKey && !PlanningSegmentClearance.allows(map, from, point, radius)) null else 0.0
            }
            if (heading != null) accept(PathGridKey(col, row, heading))
        }
        if (rectPivot) {
            // O(1) open-interior skip: when clearanceRings(col, row) >= 3 and 2+ tiles from border,
            // every 4x4 outer box around (col, row) is 100% clear so no corner pivot exists.
            if (col in 2 until (w - 2) && row in 2 until (h - 2) && map.clearanceRings(col, row) >= 3) {
                continue
            }
            val baseX = (col + 0.5) * tw
            val baseY = (row + 0.5) * th
            for (cm in 1..4) {
                if (dx == 0 && dy == 0 && cm == key.cornerMode) continue
                if (!hasOpenCornerBlock(col, row, cm)) continue
                val sx = if (cm == 1 || cm == 3) -1.0 else 1.0
                val sy = if (cm == 1 || cm == 2) -1.0 else 1.0
                val pivotPoint = Position(baseX + sx * rectPivotShift, baseY + sy * rectPivotShift)
                if (pivotPoint == from) continue
                val heading = arrival(from, pivotPoint, key.heading, cache) ?: continue
                accept(PathGridKey(col, row, heading, cornerMode = cm))
            }
        }
    }
}

internal fun ClearPathSearch.reconstruct() {
    val points = checkNotNull(rawPoints)
    if (usesPrimitiveFrontier) {
        val st = cursorState
        if (st != startStateIndex) {
            val pf = checkNotNull(primitiveFrontier)
            val sKey = checkNotNull(startKey)
            appendRoutePoint(points, routePoint(pf.colOf(st, sKey.col), pf.rowOf(st, sKey.row)))
            cursorState = pf.parentOf(st)
            return
        }
        releaseFrontier()
    } else {
        val key = checkNotNull(cursor)
        if (key != startKey) {
            appendRoutePoint(points, routePoint(key))
            cursor = checkNotNull(frontier).parentOf(key)
            return
        }
        frontier = null
    }
    points.reverse()
    rollback?.record { points.reverse() }
    if (points.lastOrNull() != endpoint) appendRoutePoint(points, endpoint)
    if (checkEverySegment && ((hull as? HullRoute.Circle)?.simplify != true || occupancy?.simplifyRoute == false)) {
        complete(points)
    } else {
        simplifyProbe = points.lastIndex
        simplified = mutableListOf()
        phase = ClearanceAStarPolicy.SearchPhase.SIMPLIFY
    }
}

internal fun ClearPathSearch.simplifyOne(cache: PathClearanceCache?) {
    val points = checkNotNull(rawPoints)
    if (simplifyStart == points.size) {
        val route = checkNotNull(simplified)
        if (!nearest && !checkEverySegment) cache?.rememberApproach(map, radius, start, route)
        return complete(route)
    }
    if (simplifyProbe < simplifyStart) return complete()
    val next = points[simplifyProbe]
    if (arrival(anchor, next, 0.0, cache) != null) {
        anchor = next
        appendPoint(checkNotNull(simplified), next)
        simplifyStart = simplifyProbe + 1
        simplifyProbe = points.lastIndex
    } else {
        simplifyProbe--
    }
}

internal fun ClearPathSearch.appendPoint(points: MutableList<Position>, point: Position) {
    points += point
    rollback?.record { points.removeAt(points.lastIndex) }
}

internal fun ClearPathSearch.appendRoutePoint(points: MutableList<Position>, point: Position) {
    val last = points.lastIndex
    if ((hull as? RectangularDeparture)?.maneuver == true && last >= 1 &&
        ScreenPlane.desired(points[last - 1], points[last]) == ScreenPlane.desired(points[last], point)) {
        val replaced = points.set(last, point)
        rollback?.record { points[last] = replaced }
    } else appendPoint(points, point)
}

/**
 * Step-budgeted, rollback-safe continuous stance search within [range] of [target]
 * (ENG-P017-005). Replaces the former unbudgeted `ThreadLocal<PrimitiveGridFrontier>` loop;
 * the blocked target center is never opened for traversal.
 */

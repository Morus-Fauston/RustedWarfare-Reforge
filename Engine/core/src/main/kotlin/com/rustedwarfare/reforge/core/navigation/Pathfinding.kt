package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import com.rustedwarfare.reforge.core.sim.MapBounds
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.MoveArrival
import com.rustedwarfare.reforge.core.sim.approach

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import java.util.Collections
import java.util.PriorityQueue

internal data class PathGridKey(val col: Int, val row: Int, val heading: Double = 0.0,
                                val initialPose: Boolean = false, val cornerMode: Int = 0)

internal class PathWorkBudget(val limit: Int) {
    private var _remaining = limit
    val remaining: Int get() = _remaining
    val used: Int get() = limit - _remaining
    val exhausted: Boolean get() = _remaining == 0

    fun take(cost: Int = 8): Boolean {
        if (_remaining < cost) {
            _remaining = 0
            return false
        }
        _remaining -= cost
        return true
    }
}

internal interface ExactPathSearch {
    val finished: Boolean
    val path: List<Position>?
    val counters: PathSearchCounters?
    fun fork(rollback: PathSearchRollback): ExactPathSearch
    fun advance(budget: PathWorkBudget, cache: PathClearanceCache? = null)
}

/** Shared mutable search data needs undo only for work done in the current candidate step. */
internal class PathSearchRollback {
    private var changes: MutableList<() -> Unit>? = null
    private var commitHooks: MutableList<() -> Unit>? = null
    private var committed: Boolean = false

    fun record(undo: () -> Unit) {
        if (committed) return
        val recorded = changes ?: mutableListOf<() -> Unit>().also { changes = it }
        recorded += undo
    }

    fun onCommit(action: () -> Unit) {
        if (committed) return
        val hooks = commitHooks ?: mutableListOf<() -> Unit>().also { commitHooks = it }
        hooks += action
    }

    fun commit() {
        committed = true
        changes = null
        val hooks = commitHooks
        commitHooks = null
        hooks?.forEach { it() }
    }

    fun restore() {
        commitHooks = null
        changes?.asReversed()?.forEach { it() }
        changes = null
    }
}

/** Reuse clearance grids and repeated shape checks inside one group order. */
internal class PathClearanceCache(
    private val grids: MutableMap<Pair<PlanningTerrain, Double>, BooleanArray> = HashMap(),
    val reuseApproach: Boolean = true,
    private val rectangleChecks: RectangleChecks = RectangleChecks(),
    private val departureNeighbors: MutableMap<DepartureSource, List<PathGridKey>> = HashMap(),
    private var sharedPool: ArrayDeque<PrimitiveGridFrontier> = ArrayDeque(2),
) {
    private data class Approach(val terrain: PlanningTerrain, val radius: Double, val start: Position,
                                val path: List<Position>)
    private var approach: Approach? = null

    // Share the same frontierPool across candidate forks: checkouts register rollback.record(release),
    // and releases register rollback.onCommit(release) so an uncommitted/aborted step NEVER exposes
    // a still-live frontier to another search while committed steps reuse the primitive IntArrays.
    fun fork(): PathClearanceCache = PathClearanceCache(
        HashMap(grids), reuseApproach, rectangleChecks, departureNeighbors, sharedPool,
    ).also {
        it.approach = approach
    }

    internal val pooledFrontierCount: Int get() = sharedPool.size

    fun acquirePrimitiveFrontier(width: Int, height: Int, rollback: PathSearchRollback?): PrimitiveGridFrontier {
        val pool = sharedPool
        val iter = pool.iterator()
        while (iter.hasNext()) {
            val f = iter.next()
            if (f.width == width && f.height == height) {
                iter.remove()
                f.resetForNextSearch()
                rollback?.record { releaseNow(f) }
                return f
            }
        }
        return PrimitiveGridFrontier(width, height, initialPoseIndex = width * height)
    }

    fun releasePrimitiveFrontier(frontier: PrimitiveGridFrontier, rollback: PathSearchRollback?) {
        if (rollback == null) {
            releaseNow(frontier)
        } else {
            rollback.onCommit { releaseNow(frontier) }
        }
    }

    private fun releaseNow(frontier: PrimitiveGridFrontier) {
        val pool = sharedPool
        if (pool.size < 2 && pool.none { it === frontier }) {
            pool.addLast(frontier)
        }
    }

    fun rememberApproach(map: PlanningTerrain, radius: Double, start: Position, path: List<Position>) {
        if (path.size in 2..8) approach = Approach(map, radius, start, path.toList())
    }

    fun approachTo(map: PlanningTerrain, radius: Double, start: Position, target: Position): List<Position>? {
        val saved = approach ?: return null
        if (saved.terrain !== map || saved.radius != radius || saved.start != start) return null
        val reach = minOf(map.tileWidth, map.tileHeight).toDouble()
        if (ScreenPlane.distanceSquared(target, saved.path.last()) > reach * reach) return null
        val prefixEnd = saved.path[saved.path.lastIndex - 1]
        if (!PlanningSegmentClearance.allows(map, prefixEnd, target, radius)) return null
        return saved.path.dropLast(1) + target
    }

    internal data class DepartureSource(val map: PlanningTerrain, val shape: MovementCollisionShape.Rectangle,
                                       val radius: Double, val reverse: Boolean, val canReverseAtFrom: Boolean, val origin: Position,
                                       val from: Position, val heading: Double, val leverAtFrom: Boolean)

    fun departureNeighbors(map: PlanningTerrain, hull: RectangularDeparture, radius: Double, origin: Position,
                           from: Position, heading: Double): List<PathGridKey>? =
        departureNeighbors[DepartureSource(map, hull.shape, radius, hull.reverse, hull.canReverseDepartAt(from, heading), origin, from, heading, hull.canLeverAt(from))]

    fun rememberDepartureNeighbors(map: PlanningTerrain, hull: RectangularDeparture, radius: Double, origin: Position,
                                   from: Position, heading: Double, neighbors: List<PathGridKey>,
                                   rollback: PathSearchRollback?) {
        // This cache changes deterministic work cost, so candidate-step writes must be undone.
        // Saturate instead of evicting; a failed step must also preserve the admission order.
        if (departureNeighbors.size >= 32_768) return
        val key = DepartureSource(map, hull.shape, radius, hull.reverse, hull.canReverseDepartAt(from, heading), origin, from, heading, hull.canLeverAt(from))
        if (key in departureNeighbors) return
        departureNeighbors[key] = neighbors
        rollback?.record { departureNeighbors.remove(key) }
    }
    fun get(terrain: PlanningTerrain, radius: Double): BooleanArray? = grids[terrain to radius]
    fun put(terrain: PlanningTerrain, radius: Double, cells: BooleanArray) {
        grids[terrain to radius] = cells
    }

    fun rectangularArrival(map: PlanningTerrain, terrain: HullTerrainGrid, hull: RectangularDeparture,
                           from: Position, target: Position, fromHeading: Double): Double? =
        rectangleChecks.arrival(map, terrain, hull, from, target, fromHeading)

    fun rectangularTargetArrival(map: PlanningTerrain, terrain: HullTerrainGrid, hull: RectangularDeparture,
                                 from: Position, target: Position, fromHeading: Double): Double =
        rectangleChecks.arrivalToTarget(map, terrain, hull, from, target, fromHeading)

    fun rectangularNeighbors(map: PlanningTerrain, hull: RectangularDeparture, radius: Double,
                             key: PathGridKey, from: Position, build: () -> List<PathGridKey>): List<PathGridKey> =
        rectangleChecks.neighbors(map, hull, radius, key, from, build)

    /** These caches affect cost on the host but every queue pop consumes the same work allowance. */
    internal class RectangleChecks {
        companion object {
            /** Returned by [arrivalToTarget] when straight-line movement `from -> target` is blocked regardless of start heading. */
            const val DIRECT_MOVE_BLOCKED = -1.0
            /** Returned by [arrivalToTarget] when straight-line movement is clear but the required in-place turn from `heading` is blocked. */
            const val TURN_ONLY_BLOCKED = -2.0
        }

        private data class Turn(val map: PlanningTerrain, val shape: MovementCollisionShape.Rectangle,
                                val at: Position, val from: Double, val to: Double)
        private data class Sweep(val map: PlanningTerrain, val shape: MovementCollisionShape.Rectangle,
                                 val from: Position, val target: Position, val heading: Double)
        private data class NeighborSource(val map: PlanningTerrain, val shape: MovementCollisionShape.Rectangle,
                                          val radius: Double, val reverse: Boolean, val canReverseAtFrom: Boolean, val maneuver: Boolean,
                                          val col: Int, val row: Int, val cornerMode: Int,
                                          val at: Position, val heading: Double, val leverAtFrom: Boolean)
        private val turns = BoundedChecks<Turn, Boolean>()
        private val sweeps = BoundedChecks<Sweep, Boolean>()
        private val local = BoundedChecks<NeighborSource, List<PathGridKey>>()

        fun arrival(map: PlanningTerrain, terrain: HullTerrainGrid, hull: RectangularDeparture,
                    from: Position, target: Position, heading: Double): Double? {
            val next = hull.headingTowards(from, target, heading)
            // Zero-allocation open-interior fast path: when both endpoints stay `boundingRadius` inside
            // map bounds and the swept bounding-radius box has zero blocked tiles, both the straight
            // translation sweep AND full in-place rotation are guaranteed unobstructed.
            val reach = hull.shape.boundingRadius
            val minX = minOf(from.x, target.x) - reach
            val maxX = maxOf(from.x, target.x) + reach
            val minY = minOf(from.y, target.y) - reach
            val maxY = maxOf(from.y, target.y) + reach
            if (minX >= 0.0 && maxX <= terrain.width && minY >= 0.0 && maxY <= terrain.height &&
                !terrain.anyBlockedPrim(minX, maxX, minY, maxY) { _, _ -> true }
            ) {
                return next
            }
            val movesClear = sweeps.getOrPut(Sweep(map, hull.shape, from, target, next)) {
                RectangularTerrain(hull.shape, next).canReach(terrain, from, target)
            }
            if (movesClear) {
                val turnsClear = turns.getOrPut(Turn(map, hull.shape, from, heading, next)) {
                    RectangularTurn.resolve(terrain, hull.shape, from, heading, next) == next
                }
                if (turnsClear) return next
            }
            if (hull.canLeverAt(from) || (hull.canReverseDepartAt(from, heading) && from != target)) {
                return hull.arrival(terrain, from, target, heading)
            }
            return null
        }

        /**
         * Specialized goal-reachability check for [ClearPathSearch.expand]: skips shared `sweeps`
         * LRU insertion for long per-target rays (preventing eviction of reusable 1-tile neighbor
         * sweeps) and distinguishes [DIRECT_MOVE_BLOCKED] from [TURN_ONLY_BLOCKED] so other headings
         * at the same `(col, row)` can skip redundant target-ray checks in O(1).
         */
        fun arrivalToTarget(map: PlanningTerrain, terrain: HullTerrainGrid, hull: RectangularDeparture,
                            from: Position, target: Position, heading: Double): Double {
            val canLever = hull.canLeverAt(from)
            val canRev = hull.canReverseDepartAt(from, heading) && from != target
            val dx = target.x - from.x
            val dy = target.y - from.y
            val tw = map.tileWidth.toDouble()
            val th = map.tileHeight.toDouble()
            val isLong = kotlin.math.abs(dx) + kotlin.math.abs(dy) > 2.0 * maxOf(tw, th)
            val reach = hull.shape.boundingRadius
            val capRounding = 4.0 * Math.ulp(maxOf(terrain.width, terrain.height, reach))
            if (isLong && !canLever && hull.shape.capRadius > capRounding) {
                // Fast O(1) center-line tile probes before `atan2` or large-box `anyBlockedPrim`:
                // a capsule with `capRadius > rounding` cannot pass its center through any blocked tile
                // that is strictly disjoint from the capsule's start pose (excluding initially overlapping
                // tiles from which `sweepCapsuleAgainstBoxPrim` permits separating departure).
                val w = map.widthTiles
                val h = map.heightTiles
                val invTw = 1.0 / tw
                val invTh = 1.0 / th
                val halfTwPlusReach = tw * 0.5 + reach
                val halfThPlusReach = th * 0.5 + reach
                val fx = from.x
                val fy = from.y
                fun probeBlocked(t: Double): Boolean {
                    val c = kotlin.math.floor((fx + dx * t) * invTw).toInt()
                    val r = kotlin.math.floor((fy + dy * t) * invTh).toInt()
                    return c in 0 until w && r in 0 until h && map.isBlocked(c, r) &&
                        (kotlin.math.abs(fx - (c + 0.5) * tw) > halfTwPlusReach ||
                            kotlin.math.abs(fy - (r + 0.5) * th) > halfThPlusReach)
                }
                if (probeBlocked(0.5) || probeBlocked(0.25) || probeBlocked(0.75) ||
                    probeBlocked(0.125) || probeBlocked(0.375) || probeBlocked(0.625) || probeBlocked(0.875) ||
                    probeBlocked(0.0625) || probeBlocked(0.9375)
                ) {
                    return DIRECT_MOVE_BLOCKED
                }
            }
            val next = hull.headingTowards(from, target, heading)
            val minX = minOf(from.x, target.x) - reach
            val maxX = maxOf(from.x, target.x) + reach
            val minY = minOf(from.y, target.y) - reach
            val maxY = maxOf(from.y, target.y) + reach
            if (minX >= 0.0 && maxX <= terrain.width && minY >= 0.0 && maxY <= terrain.height &&
                !terrain.anyBlockedPrim(minX, maxX, minY, maxY) { _, _ -> true }
            ) {
                return next
            }
            val movesClear = if (isLong) {
                RectangularTerrain(hull.shape, next).canReach(terrain, from, target)
            } else {
                sweeps.getOrPut(Sweep(map, hull.shape, from, target, next)) {
                    RectangularTerrain(hull.shape, next).canReach(terrain, from, target)
                }
            }
            if (movesClear) {
                val turnsClear = turns.getOrPut(Turn(map, hull.shape, from, heading, next)) {
                    RectangularTurn.resolve(terrain, hull.shape, from, heading, next) == next
                }
                if (turnsClear) return next
                if (canLever || canRev) {
                    val fallback = hull.arrival(terrain, from, target, heading)
                    if (fallback != null) return fallback
                }
                return TURN_ONLY_BLOCKED
            }
            if (canLever || canRev) {
                val fallback = hull.arrival(terrain, from, target, heading)
                if (fallback != null) return fallback
            }
            return DIRECT_MOVE_BLOCKED
        }

        fun neighbors(map: PlanningTerrain, hull: RectangularDeparture, radius: Double,
                      key: PathGridKey, from: Position, build: () -> List<PathGridKey>): List<PathGridKey> =
            local.getOrPut(
                NeighborSource(
                    map, hull.shape, radius, hull.reverse, hull.canReverseDepartAt(from, key.heading), hull.maneuver,
                    key.col, key.row, key.cornerMode, from, key.heading, hull.canLeverAt(from),
                ),
                build,
            )

        private class BoundedChecks<K, V> : LinkedHashMap<K, V>(64, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > 16_384
        }
    }
}


internal fun interface RouteOccupancy {
    fun allows(start: Position, target: Position, fromHeading: Double, toHeading: Double): Boolean
    val simplifyRoute: Boolean get() = false
    val nearestBoundaryCount: Int get() = 0
    fun nearestBoundary(index: Int, target: Position): Position? = null
}

class ClearanceAStarPolicy internal constructor(
    private val candidateFilter: ((PlanningTerrain, Int, Int, Double) -> Boolean)? = null,
    private val exactSearchWrapper: ((ExactPathSearch, HullRoute?) -> ExactPathSearch)? = null,
) {
    private val usesDefaultCenterClearance: Boolean = candidateFilter == null

    internal fun findPath(
        map: PlanningTerrain,
        start: Position,
        target: Position,
        radius: Double,
        counters: PathSearchCounters? = null,
        targetRange: Double = 0.0,
        hull: HullRoute? = null,
        occupancy: RouteOccupancy? = null,
    ): List<Position>? {
        require(targetRange.isFinite() && targetRange >= 0.0)
        val search = if (targetRange > 0.0) {
            beginRange(map, start, target, radius, targetRange, hull, occupancy, counters)
        } else {
            beginExact(map, start, target, radius, hull, occupancy, counters)
        }
        while (!search.finished) search.advance(PathWorkBudget(Int.MAX_VALUE))
        return search.path
    }

    internal fun beginRange(
        map: PlanningTerrain,
        start: Position,
        target: Position,
        radius: Double,
        targetRange: Double,
        hull: HullRoute? = null,
        occupancy: RouteOccupancy? = null,
        counters: PathSearchCounters? = null,
    ): ExactPathSearch {
        require(targetRange.isFinite() && targetRange > 0.0)
        val raw = RangePathSearch(map, start, target, radius, targetRange, hull, occupancy, counters)
        return exactSearchWrapper?.invoke(raw, hull) ?: raw
    }

    internal fun beginExact(
        map: PlanningTerrain,
        start: Position,
        target: Position,
        radius: Double,
        hull: HullRoute? = null,
        occupancy: RouteOccupancy? = null,
        counters: PathSearchCounters? = null,
        preferWideCorridor: Boolean = false,
    ): ExactPathSearch {
        val raw = ClearPathSearch(map, start, target, radius, hull, occupancy, counters, preferWideCorridor = preferWideCorridor)
        return exactSearchWrapper?.invoke(raw, hull) ?: raw
    }

    internal fun beginNearest(
        map: PlanningTerrain,
        start: Position,
        target: Position,
        radius: Double,
        hull: HullRoute? = null,
        occupancy: RouteOccupancy? = null,
        counters: PathSearchCounters? = null,
    ): ExactPathSearch =
        ClearPathSearch(map, start, target, radius, hull, occupancy, counters, nearest = true)

    private data class Node(val key: PathGridKey, val g: Int, val f: Int)
    private class FrontierEntry(var cost: Int, var parent: PathGridKey?)
    private class Frontier(val widthTiles: Int, heightTiles: Int) {
        val open = PriorityQueue<Node>(nodeOrder)
        val states = HashMap<PathGridKey, FrontierEntry>(256)
        private val chunkCount = ((widthTiles * heightTiles * 8) + DENSE_CHUNK_SIZE - 1) ushr DENSE_CHUNK_SHIFT
        private val denseCosts: Array<IntArray?> = arrayOfNulls(chunkCount)
        private val denseParents: Array<Array<PathGridKey?>?> = arrayOfNulls(chunkCount)

        fun denseSlot(key: PathGridKey): Int {
            if (key.initialPose || key.cornerMode != 0) return -1
            val d8 = headingToDir8(key.heading)
            return if (d8 < 0) -1 else ((key.row * widthTiles + key.col) shl 3) or d8
        }

        fun denseCostOf(slot: Int): Int {
            val chunk = denseCosts[slot ushr DENSE_CHUNK_SHIFT] ?: return Int.MAX_VALUE
            return chunk[slot and DENSE_CHUNK_MASK]
        }

        fun denseParentOf(slot: Int): PathGridKey? {
            val chunk = denseParents[slot ushr DENSE_CHUNK_SHIFT] ?: return null
            return chunk[slot and DENSE_CHUNK_MASK]
        }

        fun setDense(slot: Int, cost: Int, parent: PathGridKey?) {
            val ci = slot ushr DENSE_CHUNK_SHIFT
            val off = slot and DENSE_CHUNK_MASK
            var cChunk = denseCosts[ci]
            if (cChunk == null) {
                cChunk = IntArray(DENSE_CHUNK_SIZE) { Int.MAX_VALUE }
                denseCosts[ci] = cChunk
            }
            var pChunk = denseParents[ci]
            if (pChunk == null) {
                pChunk = arrayOfNulls(DENSE_CHUNK_SIZE)
                denseParents[ci] = pChunk
            }
            cChunk[off] = cost
            pChunk[off] = parent
        }

        fun costOf(key: PathGridKey): Int {
            val slot = denseSlot(key)
            if (slot >= 0) return denseCostOf(slot)
            return states[key]?.cost ?: Int.MAX_VALUE
        }

        fun parentOf(key: PathGridKey): PathGridKey {
            val slot = denseSlot(key)
            if (slot >= 0) return checkNotNull(denseParentOf(slot))
            return checkNotNull(states[key]?.parent)
        }

        fun setRoot(key: PathGridKey) {
            val slot = denseSlot(key)
            if (slot >= 0) setDense(slot, 0, null)
            else states[key] = FrontierEntry(0, null)
        }
    }

    private enum class SearchPhase { START, APPROACH, CLEARANCE, SEARCH, BOUNDARY, RECONSTRUCT, SIMPLIFY, FINISHED }

    private inner class ClearPathSearch(
        private val map: PlanningTerrain,
        private val start: Position,
        private val target: Position,
        private val radius: Double,
        private val hull: HullRoute?,
        private val occupancy: RouteOccupancy?,
        override val counters: PathSearchCounters?,
        private val nearest: Boolean = false,
        private val preferWideCorridor: Boolean = false,
    ) : ExactPathSearch {
        private val checkEverySegment = hull != null || occupancy != null
        private val fastOrthogonalCircleStep = hull is HullRoute.Circle &&
            hull.radius <= 0.5 * minOf(map.tileWidth, map.tileHeight).toDouble() &&
            occupancy == null
        private val corridorHalfWidth: Double = when (hull) {
            is RectangularDeparture -> minOf(hull.shape.length, hull.shape.width) * 0.5
            is HullRoute.Circle -> hull.radius
            null -> radius
        }
        private var usesCorridorFunnel: Boolean = !nearest && occupancy == null && usesDefaultCenterClearance &&
            (hull is RectangularDeparture || (hull is HullRoute.Circle && !hull.canTurnInPlace))
        private var usesPrimitiveFrontier: Boolean = hull !is RectangularDeparture || usesCorridorFunnel
        private val offsets = if (hull is RectangularDeparture) rectangleOffsets else orthogonal
        private val rectSupportsPivot: Boolean = if (hull is RectangularDeparture && hull.maneuver) {
            val minTile = minOf(map.tileWidth, map.tileHeight).toDouble()
            val hd = kotlin.math.hypot(hull.shape.length * 0.5, hull.shape.width * 0.5)
            hd > 0.5 * minTile && hd < 0.98 * minTile
        } else false
        // Note: on subdivided maps `clearanceRings` scales coarse rings by `subdivision` and may
        // overestimate subcell clearance by up to `subdivision - 1`, so disable the fast path there;
        // when `rectSupportsPivot`, neighbor 4x4 corner-pivot checks reach 3 tiles from `key`.
        private val rectOpenSafeHalfSpan: Int = if (hull is RectangularDeparture && usesDefaultCenterClearance && !map.isSubdivided) {
            val reach = maxOf(hull.shape.boundingRadius, radius)
            val minTile = minOf(map.tileWidth, map.tileHeight).toDouble()
            maxOf(if (rectSupportsPivot) 3 else 2, kotlin.math.ceil(1.5 + reach / minTile).toInt())
        } else Int.MAX_VALUE
        private val rectOffsetDirectHeading: DoubleArray? = if (hull is RectangularDeparture) {
            val tw = map.tileWidth.toDouble()
            val th = map.tileHeight.toDouble()
            DoubleArray(8) { i ->
                ScreenPlane.desired(Position(0.0, 0.0), Position(RECT_OFFSET_DX[i] * tw, RECT_OFFSET_DY[i] * th))
            }
        } else null
        private val rectOffsetRevHeading: DoubleArray? = rectOffsetDirectHeading?.let { direct ->
            DoubleArray(8) { i -> ScreenPlane.normalize(direct[i] + 180.0) }
        }
        private val rectPivotShift: Double = if (hull is RectangularDeparture) {
            val minTile = minOf(map.tileWidth, map.tileHeight).toDouble()
            val halfDiag = kotlin.math.hypot(hull.shape.length * 0.5, hull.shape.width * 0.5)
            maxOf(0.20 * minTile, halfDiag + 0.5 - 0.5 * minTile).coerceAtMost(0.5 * minTile)
        } else 0.0
        private var targetDirectBlocked: LongArray? = null
        private var phase = SearchPhase.START
        private var startKey: PathGridKey? = null
        private var startStateIndex: Int = -1
        private var goal: Pair<Int, Int>? = null
        private var hullGrid: HullTerrainGrid? = null
        private var clearance: BooleanArray? = null
        private var cellsChecked = 0
        private var frontier: Frontier? = null
        private var primitiveFrontier: PrimitiveGridFrontier? = null
        private var rollback: PathSearchRollback? = null
        private var activeCache: PathClearanceCache? = null
        private var cursor: PathGridKey? = null
        private var cursorState: Int = -1
        private var useDepartureLattice = false
        private var rawPoints: MutableList<Position>? = null
        private var simplified: MutableList<Position>? = null
        private var anchor = start
        private var simplifyStart = 0
        private var simplifyProbe = 0
        private var nearestKey: PathGridKey? = null
        private var nearestState: Int = -1
        private var endpoint = target
        private var nearestDistance = Double.POSITIVE_INFINITY
        private var nearestCenterDistance = Double.POSITIVE_INFINITY
        private var boundaryKey: PathGridKey? = null
        private var boundaryState: Int = -1
        private var boundaryIndex = 0
        private var localExpanded = 0
        override var path: List<Position>? = null
            private set
        override val finished: Boolean get() = phase == SearchPhase.FINISHED

        override fun fork(rollback: PathSearchRollback): ExactPathSearch =
            ClearPathSearch(map, start, target, radius, hull, occupancy, counters?.copy(), nearest, preferWideCorridor).also {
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
                    SearchPhase.START -> initialize(cache)
                    SearchPhase.APPROACH -> checkApproach(cache)
                    SearchPhase.CLEARANCE -> prepareClearance(cache)
                    SearchPhase.SEARCH -> if (usesPrimitiveFrontier) expandPrimitive(cache) else expand(cache)
                    SearchPhase.BOUNDARY -> considerOccupiedBoundary()
                    SearchPhase.RECONSTRUCT -> reconstruct()
                    SearchPhase.SIMPLIFY -> simplifyOne(cache)
                    SearchPhase.FINISHED -> error("Completed path cannot consume more work")
                }
            }
        }

        private fun isOpenWaterRectNode(key: PathGridKey): Boolean {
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

        private fun workCost(cache: PathClearanceCache?): Int {
            if (phase != SearchPhase.SEARCH || cache == null || hull !is RectangularDeparture || occupancy != null) return 8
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

        private fun fallbackFromCorridorToPoseSearch(cache: PathClearanceCache?): Boolean {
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

        private fun releaseFrontier() {
            val finishedFrontier = primitiveFrontier ?: return
            primitiveFrontier = null
            activeCache?.releasePrimitiveFrontier(finishedFrontier, rollback)
        }

        private fun complete(points: List<Position>? = null) {
            releaseFrontier()
            path = points
            phase = SearchPhase.FINISHED
        }

        private fun initialize(cache: PathClearanceCache?) {
            if (counters != null) counters.actualSearchCalls++
            val width = map.widthTiles.toDouble() * map.tileWidth
            val height = map.heightTiles.toDouble() * map.tileHeight
            if (!MapBounds.contains(width, height, start, radius) ||
                !MapBounds.contains(width, height, target, if (nearest) 0.0 else radius)) return complete()
            val startCell = cellOf(map, start) ?: return complete()
            goal = cellOf(map, target) ?: return complete()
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
            if (arrival(start, target, heading, cache) != null) return complete(listOf(target))
            // A displaced pose and its tile center are different reachable
            // states. Merging them prevents a legal rejoin around a bank corner.
            startKey = PathGridKey(startCell.first, startCell.second, heading,
                initialPose = start != TileCenters.point(map, startCell.first, startCell.second))
            if (nearest && start != TileCenters.point(map, startCell.first, startCell.second)) useDepartureLattice = true
            if (!nearest && usesDefaultCenterClearance && !useDepartureLattice) {
                val (goalCol, goalRow) = checkNotNull(goal)
                if (hull !is RectangularDeparture) {
                    if (!map.isCellConnected(startCell.first, startCell.second, goalCol, goalRow) &&
                        !canUseDepartureLattice()) {
                        return complete()
                    }
                } else if (!map.isBlocked(startCell.first, startCell.second) &&
                    !map.isBlocked(goalCol, goalRow) &&
                    !map.isCellConnected(startCell.first, startCell.second, goalCol, goalRow) &&
                    !hull.canLeverAt(start) &&
                    !canUseDepartureLattice()
                ) {
                    return complete()
                }
            }
            if (!nearest && !checkEverySegment && cache?.reuseApproach == true) phase = SearchPhase.APPROACH
            else loadClearance(cache)
        }

        // A shortcut still needs a charged final segment check. A rejected probe resumes
        // the exact search without repeating the direct segment on the next step.
        private fun checkApproach(cache: PathClearanceCache?) {
            val route = cache?.approachTo(map, radius, start, target)
            if (route != null) complete(route) else loadClearance(cache)
        }

        private fun loadClearance(cache: PathClearanceCache?) {
            if (usesDefaultCenterClearance) {
                beginQueue(cache)
                return
            }
            val cached = cache?.get(map, radius)
            clearance = cached ?: BooleanArray(map.widthTiles * map.heightTiles)
            if (cached == null) phase = SearchPhase.CLEARANCE else beginQueue(cache)
        }

        private fun prepareClearance(cache: PathClearanceCache?) {
            val cells = checkNotNull(clearance)
            val limit = minOf(cells.size, cellsChecked + CLEARANCE_CELLS_PER_WORK)
            while (cellsChecked < limit) {
                val index = cellsChecked++
                if (counters != null) counters.candidatesChecked++
                cells[index] = checkNotNull(candidateFilter).invoke(map, index % map.widthTiles, index / map.widthTiles, radius)
            }
            if (cellsChecked == cells.size) {
                cache?.put(map, radius, cells)
                beginQueue(cache)
            }
        }

        private fun beginQueue(cache: PathClearanceCache? = null) {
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
                val baseRem = heuristic(first.col, first.row, col, row)
                val remaining = if (usesCorridorFunnel) baseRem * 2 else baseRem
                if (counters != null) {
                    counters.enqueued++
                    counters.heuristicCalls++
                }
                pf.setRootWithStart(startIdx, remaining, first.col, first.row, rollback)
            } else {
                val routes = Frontier(map.widthTiles, map.heightTiles)
                frontier = routes
                routes.setRoot(first)
                enqueue(routes, first, 0)
            }
            val prevExpanded = localExpanded
            localExpanded = 0
            rollback?.record { localExpanded = prevExpanded }
            phase = SearchPhase.SEARCH
        }

        private fun isCandidate(col: Int, row: Int): Boolean {
            if (usesDefaultCenterClearance) {
                if (counters != null) counters.candidatesChecked++
                return map.allowsCenter(col, row, radius)
            }
            return checkNotNull(clearance)[row * map.widthTiles + col]
        }

        // A legal center can lie between tile centers, for example in a two-tile canal.
        // Keep the grid spacing while preserving the departure's offset within each cell.
        private fun canUseDepartureLattice(): Boolean {
            val canDepartBetweenCenters = (hull as? RectangularDeparture)?.maneuver == true ||
                (hull == null && occupancy != null) ||
                (hull is HullRoute.Circle && occupancy != null && localExpanded <= 4)
            if (!canDepartBetweenCenters || useDepartureLattice) return false
            val key = checkNotNull(startKey)
            return start != TileCenters.point(map, key.col, key.row)
        }

        private fun routePoint(col: Int, row: Int): Position {
            if (!useDepartureLattice) return TileCenters.point(map, col, row)
            val origin = checkNotNull(startKey)
            return Position(start.x + (col - origin.col).toDouble() * map.tileWidth,
                start.y + (row - origin.row).toDouble() * map.tileHeight)
        }

        private fun routePoint(key: PathGridKey): Position {
            if (key.cornerMode == 0) return routePoint(key.col, key.row)
            val baseX = (key.col + 0.5) * map.tileWidth
            val baseY = (key.row + 0.5) * map.tileHeight
            if (hull !is RectangularDeparture) return Position(baseX, baseY)
            val sx = if (key.cornerMode == 1 || key.cornerMode == 3) -1.0 else 1.0
            val sy = if (key.cornerMode == 1 || key.cornerMode == 2) -1.0 else 1.0
            return Position(baseX + sx * rectPivotShift, baseY + sy * rectPivotShift)
        }

        private fun hasOpenCornerBlock(col: Int, row: Int, cornerMode: Int): Boolean {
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

        private fun arrival(from: Position, point: Position, heading: Double, cache: PathClearanceCache?): Double? {
            if (cache != null && hull is RectangularDeparture && occupancy == null)
                return cache.rectangularArrival(map, checkNotNull(hullGrid), hull, from, point, heading)
            val nextHeading = if (hull == null) {
                if (!PlanningSegmentClearance.allows(map, from, point, radius)) return null
                heading
            } else hull.arrival(checkNotNull(hullGrid), from, point, heading) ?: return null
            return nextHeading.takeIf { occupancy?.allows(from, point, heading, nextHeading) != false }
        }

        private fun enqueue(routes: Frontier, key: PathGridKey, cost: Int) {
            val (goalCol, goalRow) = checkNotNull(goal)
            val remaining = if (hull == null) heuristic(key.col, key.row, goalCol, goalRow)
                else maxOf(kotlin.math.abs(key.col - goalCol), kotlin.math.abs(key.row - goalRow))
            if (counters != null) {
                counters.enqueued++
                counters.heuristicCalls++
            }
            val node = Node(key, cost, cost + remaining)
            routes.open += node
            rollback?.record { check(routes.open.remove(node)) }
        }

        private fun expandPrimitive(cache: PathClearanceCache?) {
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
                    phase = SearchPhase.RECONSTRUCT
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
                phase = SearchPhase.RECONSTRUCT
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
                phase = SearchPhase.BOUNDARY
            }
        }

        private fun considerPrimitiveNeighbor(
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
            val rem = heuristic(col, row, goalCol, goalRow)
            if (pf.tryRelaxWithStart(nextState, currentState, nextG, nextG + rem, startCol, startRow, rollback)) {
                if (counters != null) {
                    counters.enqueued++
                    counters.heuristicCalls++
                }
            }
        }

        private fun considerCorridorNeighbor(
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
            val rem = heuristic(col, row, goalCol, goalRow) * 2
            if (pf.tryRelaxWithStart(nextState, currentState, nextG, nextG + rem, startCol, startRow, rollback)) {
                if (counters != null) {
                    counters.enqueued++
                    counters.heuristicCalls++
                }
            }
        }

        private fun expand(cache: PathClearanceCache?) {
            val routes = checkNotNull(frontier)
            val current = routes.open.poll()
            if (current == null) {
                if (canUseDepartureLattice()) {
                    useDepartureLattice = true
                    beginQueue(cache)
                } else if (nearestKey != null) {
                    cursor = nearestKey
                    rawPoints = mutableListOf()
                    phase = SearchPhase.RECONSTRUCT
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
                phase = SearchPhase.RECONSTRUCT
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
                        routes.states[next] = FrontierEntry(nextCost, key)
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
                    val nc = kc + RECT_OFFSET_DX[i]
                    val nr = kr + RECT_OFFSET_DY[i]
                    val dH = directArr[i]
                    val nextH = if (allowRev && kotlin.math.abs(ScreenPlane.difference(dH, curH)) > 100.0) revArr[i] else dH
                    val d8 = headingToDir8(nextH)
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
                phase = SearchPhase.BOUNDARY
            }
        }

        /** One occupant's continuous extremum per work unit, with scalar rollback state. */
        private fun considerOccupiedBoundary() {
            val obstacles = checkNotNull(occupancy)
            if (boundaryIndex == obstacles.nearestBoundaryCount) {
                phase = SearchPhase.SEARCH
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

        private fun canLeaveStart(): Boolean {
            val shape = when (hull) {
                is RectangularDeparture -> hull.shape
                is HullRoute.Circle -> MovementCollisionShape.Circle(hull.radius)
                null -> MovementCollisionShape.Circle(radius)
            }
            val circleBoundR = (hull as? HullRoute.Circle)?.boundaryRadius ?: radius
            val grid = checkNotNull(hullGrid)
            if (shape is MovementCollisionShape.Circle && circleBoundR > shape.radius) {
                val sc = cellOf(map, start)
                if (sc != null) {
                    val hasPassableOrtho = orthogonal.any { (dc, dr) ->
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
                var low = 0.0
                var high = 1.0
                repeat(48) {
                    val mid = (low + high) / 2.0
                    val point = Position(start.x + (end.x - start.x) * mid, start.y + (end.y - start.y) * mid)
                    if (MapBounds.contains(grid.width, grid.height, point, if (shape is MovementCollisionShape.Circle) circleBoundR else 0.0) &&
                        UnitContact.poseFits(shape, point, heading, grid) &&
                        occupancy?.allows(start, point, before, heading) != false) low = mid else high = mid
                }
                val dx = (end.x - start.x) * low
                val dy = (end.y - start.y) * low
                if (dx * dx + dy * dy > roundoff * roundoff) return true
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

        private fun considerNearestPrimitive(state: Int, from: Position) {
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

        private fun considerNearest(key: PathGridKey, from: Position) {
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

        private inline fun scanNeighbors(key: PathGridKey, from: Position, cache: PathClearanceCache?,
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

        private fun reconstruct() {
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
                phase = SearchPhase.SIMPLIFY
            }
        }

        private fun simplifyOne(cache: PathClearanceCache?) {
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

        private fun appendPoint(points: MutableList<Position>, point: Position) {
            points += point
            rollback?.record { points.removeAt(points.lastIndex) }
        }

        private fun appendRoutePoint(points: MutableList<Position>, point: Position) {
            val last = points.lastIndex
            if ((hull as? RectangularDeparture)?.maneuver == true && last >= 1 &&
                ScreenPlane.desired(points[last - 1], points[last]) == ScreenPlane.desired(points[last], point)) {
                val replaced = points.set(last, point)
                rollback?.record { points[last] = replaced }
            } else appendPoint(points, point)
        }
    }

    /**
     * Step-budgeted, rollback-safe continuous stance search within [range] of [target]
     * (ENG-P017-005). Replaces the former unbudgeted `ThreadLocal<PrimitiveGridFrontier>` loop;
     * the blocked target center is never opened for traversal.
     */
    private inner class RangePathSearch(
        private val map: PlanningTerrain,
        private val start: Position,
        private val target: Position,
        private val radius: Double,
        private val range: Double,
        private val hull: HullRoute?,
        private val occupancy: RouteOccupancy?,
        override val counters: PathSearchCounters?,
    ) : ExactPathSearch {
        private val width = map.widthTiles.toDouble() * map.tileWidth
        private val height = map.heightTiles.toDouble() * map.tileHeight
        private val terrainR = when (hull) {
            is HullRoute.Circle -> hull.radius
            is RectangularDeparture -> minOf(hull.shape.length, hull.shape.width) * 0.5
            null -> 0.0
        }
        private val boundR = when (hull) {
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

        private var phase = SearchPhase.START
        private var startCellCol = 0
        private var startCellRow = 0
        private var startIdx = -1
        private var hullGrid: HullTerrainGrid? = null
        private var circle: CircularTerrain? = null
        private var circleShape: MovementCollisionShape.Circle? = null
        private var primitiveFrontier: PrimitiveGridFrontier? = null
        private var rollback: PathSearchRollback? = null
        private var activeCache: PathClearanceCache? = null
        private var cursorIdx: Int = -1
        private var reachedGoalPos: Position? = null
        private var rawPoints: MutableList<Position>? = null
        private var simplified: MutableList<Position>? = null
        private var anchor: Position = start
        private var simplifyStart: Int = 0
        private var simplifyProbe: Int = 0
        override var path: List<Position>? = null
            private set
        override val finished: Boolean get() = phase == SearchPhase.FINISHED

        override fun fork(rollback: PathSearchRollback): ExactPathSearch =
            RangePathSearch(map, start, target, radius, range, hull, occupancy, counters?.copy()).also {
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
                    SearchPhase.START -> initialize(cache)
                    SearchPhase.SEARCH -> expandOne()
                    SearchPhase.RECONSTRUCT -> reconstructStep()
                    SearchPhase.SIMPLIFY -> simplifyStep()
                    SearchPhase.APPROACH, SearchPhase.CLEARANCE, SearchPhase.BOUNDARY -> error("Unused phase in RangePathSearch: $phase")
                    SearchPhase.FINISHED -> error("Completed range search cannot consume more work")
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
            phase = SearchPhase.FINISHED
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

        private fun initialize(cache: PathClearanceCache?) {
            if (counters != null) counters.actualSearchCalls++
            if (!MapBounds.contains(width, height, start, boundR) || PlanningCenterTerrain.intersects(map, start, boundR)) {
                return complete()
            }
            val sKey = cellOf(map, start) ?: return complete()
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
                val rayCell = cellOf(map, rayPoint)
                if (rayCell != null) {
                    val rayGoal = cellGoal(rayCell.first, rayCell.second)
                    if (rayGoal != null && segClear(start, rayGoal)) {
                        return complete(listOf(rayGoal))
                    }
                }
            }
            if (occupancy == null) {
                val minGoalCol = kotlin.math.floor((target.x - range) / tw).toInt().coerceIn(0, w - 1)
                val maxGoalCol = kotlin.math.floor((target.x + range) / tw).toInt().coerceIn(0, w - 1)
                val minGoalRow = kotlin.math.floor((target.y - range) / th).toInt().coerceIn(0, h - 1)
                val maxGoalRow = kotlin.math.floor((target.y + range) / th).toInt().coerceIn(0, h - 1)
                var hasConnectedStance = false
                for (r in minGoalRow..maxGoalRow) {
                    if (hasConnectedStance) break
                    for (c in minGoalCol..maxGoalCol) {
                        if (!map.isCellConnected(startCellCol, startCellRow, c, r)) continue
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
            phase = SearchPhase.SEARCH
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
                phase = SearchPhase.RECONSTRUCT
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
            phase = SearchPhase.SIMPLIFY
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

    private fun cellOf(map: PlanningTerrain, position: Position): Pair<Int, Int>? {
        val col = MapBounds.cell(position.x, map.tileWidth, map.widthTiles)
        val row = MapBounds.cell(position.y, map.tileHeight, map.heightTiles)
        return if (col in 0 until map.widthTiles && row in 0 until map.heightTiles) col to row else null
    }

    private fun heuristic(col: Int, row: Int, goalCol: Int, goalRow: Int): Int =
        kotlin.math.abs(col - goalCol) + kotlin.math.abs(row - goalRow)

    companion object {
        internal val DEFAULT = ClearanceAStarPolicy()
        private const val CLEARANCE_CELLS_PER_WORK = 32
        private const val DENSE_CHUNK_SHIFT = 10
        private const val DENSE_CHUNK_SIZE = 1 shl DENSE_CHUNK_SHIFT
        private const val DENSE_CHUNK_MASK = DENSE_CHUNK_SIZE - 1
        private val RECT_OFFSET_DX = intArrayOf(0, -1, 1, 0, -1, 1, -1, 1)
        private val RECT_OFFSET_DY = intArrayOf(-1, 0, 0, 1, -1, -1, 1, 1)
        private val orthogonal = listOf(0 to -1, -1 to 0, 1 to 0, 0 to 1)
        private val rectangleOffsets = orthogonal + listOf(-1 to -1, 1 to -1, -1 to 1, 1 to 1)

        private fun headingToDir8(heading: Double): Int = when (heading) {
            0.0 -> 0
            45.0 -> 1
            90.0 -> 2
            135.0 -> 3
            180.0 -> 4
            225.0 -> 5
            270.0 -> 6
            315.0 -> 7
            else -> -1
        }

        private val nodeOrder = Comparator<Node> { a, b ->
            var c = a.f.compareTo(b.f)
            if (c != 0) return@Comparator c
            val ka = a.key
            val kb = b.key
            c = ka.row.compareTo(kb.row)
            if (c != 0) return@Comparator c
            c = ka.col.compareTo(kb.col)
            if (c != 0) return@Comparator c
            c = a.g.compareTo(b.g)
            if (c != 0) return@Comparator c
            c = ka.heading.compareTo(kb.heading)
            if (c != 0) return@Comparator c
            c = ka.cornerMode.compareTo(kb.cornerMode)
            if (c != 0) return@Comparator c
            ka.initialPose.compareTo(kb.initialPose)
        }

        /** Validated exact-target clearance path query over [PlanningTerrain]. */
        fun findExactPath(terrain: PlanningTerrain, start: Position, target: Position, radius: Double): List<Position>? {
            if (!start.x.isFinite() || !start.y.isFinite() || !target.x.isFinite() || !target.y.isFinite()) {
                throw PlanningException("invalid-coordinate", "Planning coordinates must be finite")
            }
            if (!radius.isFinite() || radius < 0.0) {
                throw PlanningException("invalid-radius", "Planning radius must be finite and nonnegative")
            }
            val points = DEFAULT.findPath(terrain, start, target, radius) ?: return null
            return Collections.unmodifiableList(ArrayList(points))
        }
    }
}

internal sealed interface HullRoute {
    val heading: Double
    fun arrival(terrain: HullTerrainGrid, start: Position, target: Position, from: Double): Double?

    data class Circle(
        val radius: Double,
        val boundaryRadius: Double = radius,
        val simplify: Boolean = true,
        val canTurnInPlace: Boolean = true,
        val minimumTurnRadius: Double = 0.0,
    ) : HullRoute {
        override val heading = 0.0
        override fun arrival(terrain: HullTerrainGrid, start: Position, target: Position, from: Double): Double? =
            if (CircularTerrain(radius, boundaryRadius).canReach(terrain, start, target)) heading else null
    }

    companion object {
        fun forUnit(
            unit: MutableUnit,
            maneuver: Boolean = false,
            tileWidth: Int = 20,
            tileHeight: Int = 20,
        ): HullRoute? = when (val shape = UnitLocomotion.terrainHull(unit, tileWidth, tileHeight)) {
            is MovementCollisionShape.Rectangle -> {
                val movement = UnitLocomotion.movement(unit)
                val useManeuver = maneuver && unit.mechState == null && !movement.slidingMode
                val hasMass = unit.definition.mass?.let { it.isFinite() && it > 0.0 } == true
                val fluidMedium = UnitLocomotion.isFluidOrHoverMedium(unit, movement)
                RectangularDeparture(
                    shape = shape,
                    heading = unit.heading,
                    reverse = !useManeuver && movement.reverseSpeedPercentage > 0.95,
                    maneuver = useManeuver,
                    allowsFluidLever = hasMass && fluidMedium,
                    originStart = unit.position,
                    canReverse = movement.reverseSpeedPercentage > 0.0 && !movement.canTurnInPlace,
                    canTurnInPlace = movement.canTurnInPlace,
                    minimumTurnRadius = if (!movement.canTurnInPlace) {
                        UnitLocomotion.minimumTurnRadius(movement.moveSpeed, movement.maxTurnSpeed)
                    } else 0.0,
                )
            }
            is MovementCollisionShape.Circle -> {
                val movement = UnitLocomotion.movement(unit)
                Circle(
                    radius = shape.radius,
                    boundaryRadius = maxOf(shape.radius, UnitLocomotion.boundaryRadius(unit)),
                    simplify = movement.type != com.rustedwarfare.reforge.core.content.MovementType.WATER,
                    canTurnInPlace = movement.canTurnInPlace,
                    minimumTurnRadius = if (!movement.canTurnInPlace) {
                        UnitLocomotion.minimumTurnRadius(movement.moveSpeed, movement.maxTurnSpeed)
                    } else 0.0,
                )
            }
            null -> null
        }

        fun forUnit(unit: MutableUnit, map: MapDefinition, maneuver: Boolean = false): HullRoute? =
            forUnit(unit, maneuver, map.tileWidth, map.tileHeight)
    }
}

internal data class RectangularDeparture(
    val shape: MovementCollisionShape.Rectangle,
    override val heading: Double,
    val reverse: Boolean,
    val maneuver: Boolean = false,
    val allowsFluidLever: Boolean = false,
    val originStart: Position? = null,
    val canReverse: Boolean = reverse,
    val canTurnInPlace: Boolean = true,
    val minimumTurnRadius: Double = 0.0,
) : HullRoute {
    fun canLeverAt(point: Position): Boolean =
        allowsFluidLever && shape.halfSegment > 0.0 && originStart != null &&
            ScreenPlane.distanceSquared(point, originStart) <= 1.0

    /**
     * Guardrail 2 (SPEC §4.2.2): Reverse departure during path planning is strictly restricted
     * to backing out of the initial start pocket around [originStart] (`<= 3.0x` hull length and
     * still aligned within `<= 50°` of initial [heading]), preventing global `(col, row, heading, reverse)`
     * search-tree state explosion or mid-route reverse legs after forward travel.
     */
    fun canReverseDepartAt(point: Position, currentHeading: Double = heading): Boolean {
        if (!canReverse || originStart == null) return false
        val departRadius = maxOf(shape.length, shape.width) * 3.0
        return ScreenPlane.distanceSquared(point, originStart) <= departRadius * departRadius &&
            kotlin.math.abs(ScreenPlane.difference(currentHeading, heading)) <= 50.0
    }

    fun headingTowards(start: Position, target: Position, current: Double): Double {
        if (start == target) return current
        val direct = ScreenPlane.desired(start, target)
        return if (reverse && kotlin.math.abs(ScreenPlane.difference(direct, current)) > 100.0)
            ScreenPlane.normalize(direct + 180.0) else direct
    }

    override fun arrival(terrain: HullTerrainGrid, start: Position, target: Position, from: Double): Double? {
        val to = headingTowards(start, target, from)
        val reach = shape.boundingRadius
        val minX = minOf(start.x, target.x) - reach
        val maxX = maxOf(start.x, target.x) + reach
        val minY = minOf(start.y, target.y) - reach
        val maxY = maxOf(start.y, target.y) + reach
        if (minX >= 0.0 && maxX <= terrain.width && minY >= 0.0 && maxY <= terrain.height &&
            !terrain.anyBlockedPrim(minX, maxX, minY, maxY) { _, _ -> true }
        ) {
            return to
        }
        val hull = RectangularTerrain(shape, to)
        if (hull.canReach(terrain, start, target) &&
            RectangularTurn.resolve(terrain, shape, start, from, to) == to
        ) {
            return to
        }
        if (canLeverAt(start) && UnitContact.poseFits(shape, start, from, terrain)) {
            val ax = CapsuleGeometry.spineAxisX(shape, from)
            val ay = CapsuleGeometry.spineAxisY(shape, from)
            val rx = -ay
            val ry = ax
            val startHull = RectangularTerrain(shape, from)
            val maxShift = shape.halfSegment + 2.0
            for (sign in doubleArrayOf(1.0, -1.0)) {
                val leverStart = Position(start.x + rx * sign * maxShift, start.y + ry * sign * maxShift)
                if (!startHull.canReach(terrain, start, leverStart)) continue
                if (!UnitContact.poseFits(shape, leverStart, from, terrain)) continue
                val leverTo = headingTowards(leverStart, target, from)
                if (!UnitContact.poseFits(shape, leverStart, leverTo, terrain)) continue
                if (RectangularTurn.resolve(terrain, shape, leverStart, from, leverTo) != leverTo) continue
                val leverHull = RectangularTerrain(shape, leverTo)
                if (leverHull.canReach(terrain, leverStart, target)) {
                    return to
                }
            }
        }
        if (canReverseDepartAt(start, from) && start != target) {
            val direct = ScreenPlane.desired(start, target)
            if (kotlin.math.abs(ScreenPlane.difference(direct, from)) > 100.0) {
                val revHeading = ScreenPlane.normalize(direct + 180.0)
                val revHull = RectangularTerrain(shape, revHeading)
                if (revHull.canReach(terrain, start, target) &&
                    RectangularTurn.resolve(terrain, shape, start, from, revHeading) == revHeading
                ) {
                    return revHeading
                }
            }
        }
        return null
    }
}

internal object TileCenters {
    fun point(map: PlanningTerrain, col: Int, row: Int): Position =
        Position((col + 0.5) * map.tileWidth, (row + 0.5) * map.tileHeight)
}

internal object PlanningCenterTerrain {
    fun intersects(map: PlanningTerrain, position: Position, radius: Double): Boolean =
        !MapBounds.contains(map.widthTiles.toDouble() * map.tileWidth,
            map.heightTiles.toDouble() * map.tileHeight, position, radius) ||
        map.isBlocked(MapBounds.cell(position.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(position.y, map.tileHeight, map.heightTiles))
}

internal object CenterTerrain {
    fun intersects(map: MapDefinition, position: Position, movementType: com.rustedwarfare.reforge.core.content.MovementType): Boolean =
        map.blockingFor(movementType)
            .isBlocked(MapBounds.cell(position.x, map.tileWidth, map.widthTiles),
            MapBounds.cell(position.y, map.tileHeight, map.heightTiles))
}

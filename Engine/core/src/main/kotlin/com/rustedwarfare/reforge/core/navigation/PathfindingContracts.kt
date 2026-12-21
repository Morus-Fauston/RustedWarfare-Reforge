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

    // Coalesce only consecutive records for the same frontier. Generic undo
    // actions and other searches must still see the exact reverse order.
    fun pose(routes: ClearanceAStarPolicy.Frontier): PoseUndo? {
        if (committed) return null
        val last = changes?.lastOrNull()
        if (last is PoseUndo && last.routes === routes) return last
        val batch = routes.spareUndo ?: PoseUndo(routes)
        routes.spareUndo = null
        record(batch)
        return batch
    }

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
        changes?.forEach { if (it is PoseUndo) it.release() }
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

/** Reverse log for an uninterrupted run of queue and pose-table operations. */
internal class PoseUndo(val routes: ClearanceAStarPolicy.Frontier) : () -> Unit {
    private var count = 0
    private var slots = IntArray(32)
    private var costs = IntArray(32)
    private var refs = arrayOfNulls<Any>(32)

    fun added(node: ClearanceAStarPolicy.Node) = append(REMOVE, 0, node)
    fun popped(node: ClearanceAStarPolicy.Node) = append(PUSH, 0, node)
    fun inserted(key: PathGridKey) = append(ERASE, 0, key)
    fun dense(slot: Int, cost: Int, key: PathGridKey?) = append(slot, cost, key)

    private fun append(slot: Int, cost: Int, ref: Any?) {
        if (count == slots.size) {
            slots = slots.copyOf(count * 2)
            costs = costs.copyOf(count * 2)
            refs = refs.copyOf(count * 2)
        }
        slots[count] = slot
        costs[count] = cost
        refs[count++] = ref
    }

    override fun invoke() {
        for (i in count - 1 downTo 0) {
            when (val slot = slots[i]) {
                REMOVE -> check(routes.open.remove(refs[i] as ClearanceAStarPolicy.Node))
                PUSH -> routes.open += refs[i] as ClearanceAStarPolicy.Node
                ERASE -> routes.states.remove(refs[i] as PathGridKey)
                else -> routes.setDense(slot, costs[i], refs[i] as PathGridKey?)
            }
        }
        release()
    }

    fun release() {
        refs.fill(null, 0, count)
        count = 0
        if (slots.size <= 4096 && slots.size > (routes.spareUndo?.slots?.size ?: 0)) routes.spareUndo = this
    }

    private companion object {
        const val REMOVE = -1
        const val PUSH = -2
        const val ERASE = -3
    }
}

/** Reuse clearance grids and repeated shape checks inside one group order. */
internal class PathClearanceCache(
    internal val grids: MutableMap<Pair<PlanningTerrain, Double>, BooleanArray> = HashMap(),
    val reuseApproach: Boolean = true,
    private val rectangleChecks: RectangleChecks = RectangleChecks(),
    internal val departureNeighbors: MutableMap<DepartureSource, List<PathGridKey>> = HashMap(),
    private var sharedPool: ArrayDeque<PrimitiveGridFrontier> = ArrayDeque(2),
) {
    internal data class Approach(val terrain: PlanningTerrain, val radius: Double, val start: Position,
                                val path: List<Position>)
    internal var approach: Approach? = null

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
                           from: Position, target: Position, fromHeading: Double): Double =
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
                    from: Position, target: Position, heading: Double): Double {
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
                terrain.rectangle(hull.shape, next).canReach(terrain, from, target)
            }
            if (movesClear) {
                val turnsClear = turns.getOrPut(Turn(map, hull.shape, from, heading, next)) {
                    RectangularTurn.resolve(terrain, hull.shape, from, heading, next) == next
                }
                if (turnsClear) return next
            }
            if (hull.canLeverAt(from) || (hull.canReverseDepartAt(from, heading) && from != target)) {
                return hull.arrivalHeading(terrain, from, target, heading)
            }
            return Double.NaN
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
                terrain.rectangle(hull.shape, next).canReach(terrain, from, target)
            } else {
                sweeps.getOrPut(Sweep(map, hull.shape, from, target, next)) {
                    terrain.rectangle(hull.shape, next).canReach(terrain, from, target)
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
    fun allowsAt(start: Position, x: Double, y: Double, fromHeading: Double, toHeading: Double): Boolean =
        allows(start, Position(x, y), fromHeading, toHeading)
    val simplifyRoute: Boolean get() = false
    val nearestBoundaryCount: Int get() = 0
    fun nearestBoundary(index: Int, target: Position, out: DoubleArray): Boolean = false
}


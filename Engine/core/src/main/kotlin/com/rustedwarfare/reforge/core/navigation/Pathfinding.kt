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
import java.util.concurrent.atomic.AtomicReferenceArray


class ClearanceAStarPolicy internal constructor(
    internal val candidateFilter: ((PlanningTerrain, Int, Int, Double) -> Boolean)? = null,
    private val exactSearchWrapper: ((ExactPathSearch, HullRoute?) -> ExactPathSearch)? = null,
) {
    internal val usesDefaultCenterClearance: Boolean = candidateFilter == null

    // Bounded value caches. Neither array contains a map, a unit, an
    // admission decision or any mutable search state. A racing replacement
    // can only lead to another allocation of the exact same value.
    private val points by lazy { AtomicReferenceArray<Position>(4096) }
    private val keys by lazy { AtomicReferenceArray<PathGridKey>(8192) }

    internal fun point(x: Double, y: Double): Position {
        val slot = ((x.hashCode() * 31 + y.hashCode()) * -1640531527) ushr 20
        val prior = points.get(slot)
        if (prior != null && prior.x.toRawBits() == x.toRawBits() && prior.y.toRawBits() == y.toRawBits()) return prior
        return Position(x, y).also { points.set(slot, it) }
    }

    internal fun neighborKey(col: Int, row: Int, heading: Double, corner: Int = 0): PathGridKey {
        val hash = ((row * 257 + col) * 31 + heading.hashCode()) * 31 + corner
        val slot = (hash * -1640531527) ushr 19
        val prior = keys.get(slot)
        if (prior != null && prior.col == col && prior.row == row && prior.cornerMode == corner &&
            prior.heading.toRawBits() == heading.toRawBits()) return prior
        return PathGridKey(col, row, heading, cornerMode = corner).also { keys.set(slot, it) }
    }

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
        val raw = RangePathSearch(this, map, start, target, radius, targetRange, hull, occupancy, counters)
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
        val raw = ClearPathSearch(this, map, start, target, radius, hull, occupancy, counters, preferWideCorridor = preferWideCorridor)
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
        ClearPathSearch(this, map, start, target, radius, hull, occupancy, counters, nearest = true)

    internal data class Node(val key: PathGridKey, val g: Int, val f: Int)
    internal class FrontierEntry(var cost: Int, var parent: PathGridKey?)
    internal class Frontier(val widthTiles: Int, val heightTiles: Int) {
        var spareUndo: PoseUndo? = null
        val open = PriorityQueue<Node>(nodeOrder)
        val states = HashMap<PathGridKey, FrontierEntry>(256)
        private val chunkCount = ((widthTiles * heightTiles * 8) + DENSE_CHUNK_SIZE - 1) ushr DENSE_CHUNK_SHIFT
        internal val denseCosts: Array<IntArray?> = arrayOfNulls(chunkCount)
        internal val denseParents: Array<Array<PathGridKey?>?> = arrayOfNulls(chunkCount)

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

    internal enum class SearchPhase { START, APPROACH, CLEARANCE, SEARCH, BOUNDARY, RECONSTRUCT, SIMPLIFY, FINISHED }


    internal fun cellOf(map: PlanningTerrain, position: Position): Pair<Int, Int>? {
        val col = MapBounds.cell(position.x, map.tileWidth, map.widthTiles)
        val row = MapBounds.cell(position.y, map.tileHeight, map.heightTiles)
        return if (col in 0 until map.widthTiles && row in 0 until map.heightTiles) col to row else null
    }

    internal fun heuristic(col: Int, row: Int, goalCol: Int, goalRow: Int): Int =
        kotlin.math.abs(col - goalCol) + kotlin.math.abs(row - goalRow)

    companion object {
        internal val DEFAULT = ClearanceAStarPolicy()
        internal const val CLEARANCE_CELLS_PER_WORK = 32
        internal const val DENSE_CHUNK_SHIFT = 10
        internal const val DENSE_CHUNK_SIZE = 1 shl DENSE_CHUNK_SHIFT
        internal const val DENSE_CHUNK_MASK = DENSE_CHUNK_SIZE - 1
        internal val RECT_OFFSET_DX = intArrayOf(0, -1, 1, 0, -1, 1, -1, 1)
        internal val RECT_OFFSET_DY = intArrayOf(-1, 0, 0, 1, -1, -1, 1, 1)
        internal val orthogonal = listOf(0 to -1, -1 to 0, 1 to 0, 0 to 1)
        internal val rectangleOffsets = orthogonal + listOf(-1 to -1, 1 to -1, -1 to 1, 1 to 1)

        internal fun headingToDir8(heading: Double): Int = when (heading) {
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

        internal val nodeOrder = Comparator<Node> { a, b ->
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


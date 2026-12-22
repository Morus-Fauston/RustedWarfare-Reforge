package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import kotlin.math.floor

/** Tile geometry shared by hull checks over authoritative or player-authorized cells. */
internal class HullTerrainGrid private constructor(
    val columns: Int,
    val rows: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    private val blocked: BlockedRangeQuery?,
    private val cellBlocked: CellBlockedQuery?,
    private val clearanceRings: IntArray? = null,
    private val clearanceField: TerrainClearanceField? = null,
) {
    // The turn and reach checks use the same immutable capsule at a few
    // recurring headings. Cache geometry only, never the result of a query.
    private class Pose(val shape: MovementCollisionShape.Rectangle, val bits: Long, val body: RectangularTerrain)
    private val poses by lazy { java.util.concurrent.atomic.AtomicReferenceArray<Pose>(32) }

    fun rectangle(shape: MovementCollisionShape.Rectangle, heading: Double): RectangularTerrain {
        val bits = heading.toRawBits()
        val slot = ((shape.hashCode() * 31 + heading.hashCode()) * -1640531527) ushr 27
        val prior = poses.get(slot)
        if (prior != null && prior.bits == bits && prior.shape == shape) return prior.body
        val body = RectangularTerrain(shape, heading)
        poses.set(slot, Pose(shape, bits, body))
        return body
    }

    private fun interface BlockedRangeQuery {
        fun anyBlocked(left: Int, right: Int, top: Int, bottom: Int, predicate: IntCellPredicate): Boolean
    }

    private fun interface CellBlockedQuery {
        fun isBlocked(col: Int, row: Int): Boolean
    }

    val width = columns.toDouble() * tileWidth
    val height = rows.toDouble() * tileHeight

    fun isCellBlocked(col: Int, row: Int): Boolean = cellBlocked?.isBlocked(col, row) == true

    fun anyBlocked(left: Double, right: Double, top: Double, bottom: Double,
                   predicate: (Int, Int) -> Boolean): Boolean =
        anyBlockedPrim(left, right, top, bottom) { x, y -> predicate(x, y) }

    fun anyBlockedPrim(left: Double, right: Double, top: Double, bottom: Double,
                       predicate: IntCellPredicate): Boolean =
        blocked?.anyBlocked(cell(left, tileWidth, columns), cell(right, tileWidth, columns),
            cell(top, tileHeight, rows), cell(bottom, tileHeight, rows), predicate) == true

    /**
     * Exact O(1) offshore clearance shortcut: returns `true` iff every grid cell covered by the
     * world-space box `[minX, maxX] × [minY, maxY]` lies strictly inside the Chebyshev obstacle
     * clearance ring around `(centerX, centerY)`, mathematically guaranteeing zero blocked cells.
     */
    fun isBoxClearByRings(
        centerX: Double,
        centerY: Double,
        minX: Double,
        maxX: Double,
        minY: Double,
        maxY: Double,
    ): Boolean {
        val rings = clearanceRings
        val cf = clearanceField
        if (rings == null && cf == null) return false
        val sc = cell(centerX, tileWidth, columns)
        val sr = cell(centerY, tileHeight, rows)
        val idx = sr * columns + sc
        val r = if (rings != null) rings[idx] else cf!!.clearanceRingsAt(idx)
        if (r <= 1) return false
        val c0 = cell(minX, tileWidth, columns)
        val c1 = cell(maxX, tileWidth, columns)
        val r0 = cell(minY, tileHeight, rows)
        val r1 = cell(maxY, tileHeight, rows)
        val maxDelta = maxOf(maxOf(sc - c0, c1 - sc), maxOf(sr - r0, r1 - sr))
        return r > maxDelta
    }

    private fun cell(coordinate: Double, size: Int, count: Int): Int =
        floor(coordinate / size).toInt().coerceIn(0, count - 1)

    companion object {
        private class ThreadCache {
            var mapA: java.lang.ref.WeakReference<MapDefinition>? = null
            var gridsA: Array<HullTerrainGrid?>? = null
            var mapB: java.lang.ref.WeakReference<MapDefinition>? = null
            var gridsB: Array<HullTerrainGrid?>? = null
        }

        private val authCache = ThreadLocal.withInitial { ThreadCache() }

        fun authoritative(map: MapDefinition, movement: MovementType): HullTerrainGrid {
            val cache = authCache.get()
            val ord = movement.ordinal
            val grids = when {
                cache.mapA?.get() === map -> checkNotNull(cache.gridsA)
                cache.mapB?.get() === map -> checkNotNull(cache.gridsB)
                else -> {
                    val fresh = arrayOfNulls<HullTerrainGrid>(MovementType.entries.size)
                    cache.mapB = cache.mapA
                    cache.gridsB = cache.gridsA
                    cache.mapA = java.lang.ref.WeakReference(map)
                    cache.gridsA = fresh
                    fresh
                }
            }
            return grids[ord] ?: run {
                val grid = if (movement == MovementType.AIR) null else map.blockingFor(movement)
                HullTerrainGrid(
                    map.widthTiles, map.heightTiles, map.tileWidth, map.tileHeight,
                    grid?.let { g -> BlockedRangeQuery { l, r, t, b, p -> g.anyBlockedPrim(l, r, t, b, p) } },
                    grid?.let { g -> CellBlockedQuery { c, r -> g.isBlocked(c, r) } },
                    clearanceRings = grid?.chebyshevRings(),
                ).also { grids[ord] = it }
            }
        }

        fun leavingProducer(collision: MapDefinition, ground: MapDefinition, movement: MovementType,
                            producerCells: Set<Pair<Int, Int>>): HullTerrainGrid {
            val all = collision.blockingFor(movement)
            val hardGround = ground.blockingFor(movement)
            return HullTerrainGrid(
                ground.widthTiles, ground.heightTiles, ground.tileWidth, ground.tileHeight,
                BlockedRangeQuery { left, right, top, bottom, hits ->
                    all.anyBlockedPrim(left, right, top, bottom) { x, y ->
                        ((x to y) !in producerCells || hardGround.isBlocked(x, y)) && hits.test(x, y)
                    }
                },
                CellBlockedQuery { x, y ->
                    all.isBlocked(x, y) && ((x to y) !in producerCells || hardGround.isBlocked(x, y))
                },
            )
        }

        fun authorized(terrain: PlanningTerrain) = terrain.hullGrid()

        internal fun buildAuthorized(terrain: PlanningTerrain) =
            HullTerrainGrid(
                terrain.widthTiles, terrain.heightTiles, terrain.tileWidth, terrain.tileHeight,
                BlockedRangeQuery { l, r, t, b, p -> terrain.anyBlockedPrim(l, r, t, b, p) },
                CellBlockedQuery { c, r -> terrain.isBlocked(c, r) },
                clearanceField = if (terrain.isSubdivided) null else terrain.clearanceField(),
            )
    }
}

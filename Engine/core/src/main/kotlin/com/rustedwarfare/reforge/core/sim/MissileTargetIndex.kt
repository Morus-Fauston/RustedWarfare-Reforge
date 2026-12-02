package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.MapDefinition
import java.util.Collections

/**
 * Immutable 32x32 cell bucket index refreshed at the accepted world boundary (`ENG-P023-002` §4).
 * Backed by a flat `Array<List<String>>(1024)` instead of `HashMap<Int, List<String>>` so grid-line
 * crossings clone an 8 KB pointer array with zero `HashMap.Node` or `Integer`/`Float` boxing.
 */
internal class MissileTargetIndex private constructor(
    private val inverseX: Float,
    private val inverseY: Float,
    private val cells: Array<List<String>>,
    private val membership: Map<String, Int>,
) {
    companion object {
        private const val GRID_DIM = 32
        private const val BUCKET_COUNT = GRID_DIM * GRID_DIM

        fun initial(map: MapDefinition, units: Collection<MutableUnit>): MissileTargetIndex {
            val width = (map.widthTiles.toLong() * map.tileWidth / GRID_DIM).toFloat()
            val height = (map.heightTiles.toLong() * map.tileHeight / GRID_DIM).toFloat()
            return MissileTargetIndex(
                inverseX = 1f / width,
                inverseY = 1f / height,
                cells = Array(BUCKET_COUNT) { emptyList() },
                membership = emptyMap(),
            ).refresh(units)
        }

        private fun removeFromBucket(bucket: List<String>, id: String): List<String> {
            if (bucket.isEmpty()) return emptyList()
            if (bucket.size == 1) return if (bucket[0] == id) emptyList() else bucket
            val out = ArrayList<String>(bucket.size - 1)
            for (i in 0 until bucket.size) {
                val item = bucket[i]
                if (item != id) out.add(item)
            }
            return Collections.unmodifiableList(out)
        }

        private fun appendToBucket(bucket: List<String>, id: String): List<String> {
            if (bucket.isEmpty()) return listOf(id)
            val out = ArrayList<String>(bucket.size + 1)
            out.addAll(bucket)
            out.add(id)
            return Collections.unmodifiableList(out)
        }
    }

    private fun column(x: Float) = (x * inverseX).toInt().coerceIn(0, GRID_DIM - 1)
    private fun row(y: Float) = (y * inverseY).toInt().coerceIn(0, GRID_DIM - 1)
    private fun cell(unit: MutableUnit) = column(unit.position.x.toFloat()) * GRID_DIM + row(unit.position.y.toFloat())

    fun remove(id: String): MissileTargetIndex {
        val old = membership[id] ?: return this
        val nextCells = cells.clone()
        nextCells[old] = removeFromBucket(nextCells[old], id)
        val nextMembership = HashMap<String, Int>((membership.size * 4) / 3 + 2)
        nextMembership.putAll(membership)
        nextMembership.remove(id)
        return MissileTargetIndex(inverseX, inverseY, nextCells, nextMembership)
    }

    fun refresh(units: Collection<MutableUnit>): MissileTargetIndex {
        var nextCells: Array<List<String>>? = null
        var nextMembership: HashMap<String, Int>? = null
        for (unit in units) {
            val uid = unit.unitId
            val oldCell = (nextMembership ?: membership)[uid]
            if (!unit.alive) {
                if (oldCell != null) {
                    val mCells = nextCells ?: cells.clone().also { nextCells = it }
                    val mMem = nextMembership ?: HashMap<String, Int>((membership.size * 4) / 3 + 2).also {
                        it.putAll(membership)
                        nextMembership = it
                    }
                    mCells[oldCell] = removeFromBucket(mCells[oldCell], uid)
                    mMem.remove(uid)
                }
                continue
            }
            val target = cell(unit)
            if (oldCell == target) continue
            val mCells = nextCells ?: cells.clone().also { nextCells = it }
            val mMem = nextMembership ?: HashMap<String, Int>((membership.size * 4) / 3 + 2).also {
                it.putAll(membership)
                nextMembership = it
            }
            if (oldCell != null) {
                mCells[oldCell] = removeFromBucket(mCells[oldCell], uid)
            }
            mCells[target] = appendToBucket(mCells[target], uid)
            mMem[uid] = target
        }
        return if (nextCells == null) this else MissileTargetIndex(inverseX, inverseY, nextCells, checkNotNull(nextMembership))
    }

    fun candidates(x: Float, y: Float, radius: Float, units: Map<String, MutableUnit>): List<MutableUnit> {
        val left = x - radius
        val right = x + radius
        val top = y - radius
        val bottom = y + radius
        require(left.isFinite() && right.isFinite() && top.isFinite() && bottom.isFinite()) {
            "Missile search geometry must remain finite"
        }
        val result = mutableListOf<MutableUnit>()
        for (column in column(right) downTo column(left)) {
            val colBase = column * GRID_DIM
            for (row in row(bottom) downTo row(top)) {
                val bucket = cells[colBase + row]
                for (i in bucket.size - 1 downTo 0) {
                    val unit = units.getValue(bucket[i])
                    val ux = unit.position.x.toFloat()
                    val uy = unit.position.y.toFloat()
                    if (ux >= left && ux <= right && uy >= top && uy <= bottom) result += unit
                }
            }
        }
        return result
    }

    /** Ordinary repair callbacks traverse columns, rows and cell membership forwards. */
    fun repairCandidates(x: Float, y: Float, radius: Float, units: Map<String, MutableUnit>): List<MutableUnit> {
        val left = x - radius
        val right = x + radius
        val top = y - radius
        val bottom = y + radius
        require(left.isFinite() && right.isFinite() && top.isFinite() && bottom.isFinite()) {
            "Repair search geometry must remain finite"
        }
        val result = mutableListOf<MutableUnit>()
        for (column in column(left)..column(right)) {
            val colBase = column * GRID_DIM
            for (row in row(top)..row(bottom)) {
                val bucket = cells[colBase + row]
                for (i in 0 until bucket.size) {
                    val unit = units.getValue(bucket[i])
                    val ux = unit.position.x.toFloat()
                    val uy = unit.position.y.toFloat()
                    if (ux >= left && ux <= right && uy >= top && uy <= bottom) result += unit
                }
            }
        }
        return result
    }

    fun validate(units: Map<String, MutableUnit>) {
        var totalInCells = 0
        for (cellIdx in cells.indices) {
            val ids = cells[cellIdx]
            for (i in 0 until ids.size) {
                val id = ids[i]
                require(membership[id] == cellIdx)
                totalInCells++
            }
        }
        require(totalInCells == membership.size)
        var aliveCount = 0
        for (u in units.values) {
            if (!u.alive) continue
            aliveCount++
            val idx = membership[u.unitId]
            require(idx != null && cell(u) == idx)
        }
        require(aliveCount == membership.size)
    }
}

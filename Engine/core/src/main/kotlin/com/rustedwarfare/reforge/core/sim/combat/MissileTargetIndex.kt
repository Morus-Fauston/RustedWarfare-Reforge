package com.rustedwarfare.reforge.core.sim.combat
import com.rustedwarfare.reforge.core.content.MapDefinition
import java.util.Collections
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.*

/**
 * Immutable 32x32 cell bucket index refreshed at the accepted world boundary (`ENG-P023-002` §4 /
 * `ENG-P024-003` Top 4).
 *
 * Uses 32-chunk copy-on-write cell arrays (32 chunks × 32 buckets) and 32 primitive open-addressing
 * [StringIntShard] membership shards with zero `Integer` boxing or `HashMap.Node` allocations, so a
 * single unit crossing a grid boundary clones only ~256 B of cell/shard state instead of cloning a
 * full 1,024-bucket array and 600-entry boxed `HashMap`.
 */
internal class MissileTargetIndex private constructor(
    private val inverseX: Float,
    private val inverseY: Float,
    private val cellChunks: Array<Array<List<String>>>,
    private val membershipShards: Array<StringIntShard>,
    private val totalMembershipCount: Int,
) {
    /**
     * Immutable-by-convention primitive open-addressing `String -> Int` shard (copied on write).
     * Negative values denote empty slots; cell indices are always in `0..1023`.
     */
    internal class StringIntShard private constructor(
        private var keys: Array<String?>,
        private var values: IntArray,
        private var mask: Int,
        var size: Int,
    ) {
        operator fun get(key: String): Int {
            if (size == 0) return MISSING
            var idx = mixHash(key) and mask
            while (true) {
                val k = keys[idx] ?: return MISSING
                if (k == key) return values[idx]
                idx = (idx + 1) and mask
            }
        }

        fun mutableCopy(): StringIntShard = StringIntShard(
            keys = keys.copyOf(),
            values = values.copyOf(),
            mask = mask,
            size = size,
        )

        /** Returns previous value or [MISSING]. Must only be called on a freshly copied shard. */
        fun putMutable(key: String, value: Int): Int {
            if ((size + 1) * 4 >= keys.size * 3) rehash(keys.size shl 1)
            var idx = mixHash(key) and mask
            while (true) {
                val k = keys[idx]
                if (k == null) {
                    keys[idx] = key
                    values[idx] = value
                    size++
                    return MISSING
                }
                if (k == key) {
                    val prev = values[idx]
                    values[idx] = value
                    return prev
                }
                idx = (idx + 1) and mask
            }
        }

        /** Returns removed value or [MISSING]. Must only be called on a freshly copied shard. */
        fun removeMutable(key: String): Int {
            if (size == 0) return MISSING
            var idx = mixHash(key) and mask
            while (true) {
                val k = keys[idx] ?: return MISSING
                if (k == key) {
                    val removed = values[idx]
                    size--
                    // Backward-shift deletion preserving linear-probe chains
                    var hole = idx
                    var scan = (hole + 1) and mask
                    while (true) {
                        val sk = keys[scan] ?: break
                        val natural = mixHash(sk) and mask
                        val distScan = (scan - natural) and mask
                        val distHole = (hole - natural) and mask
                        if (distHole < distScan) {
                            keys[hole] = sk
                            values[hole] = values[scan]
                            hole = scan
                        }
                        scan = (scan + 1) and mask
                    }
                    keys[hole] = null
                    values[hole] = MISSING
                    return removed
                }
                idx = (idx + 1) and mask
            }
        }

        private fun rehash(newCap: Int) {
            val oldKeys = keys
            val oldVals = values
            val newMask = newCap - 1
            val nKeys = arrayOfNulls<String?>(newCap)
            val nVals = IntArray(newCap) { MISSING }
            for (i in oldKeys.indices) {
                val k = oldKeys[i] ?: continue
                var idx = mixHash(k) and newMask
                while (nKeys[idx] != null) idx = (idx + 1) and newMask
                nKeys[idx] = k
                nVals[idx] = oldVals[i]
            }
            keys = nKeys
            values = nVals
            mask = newMask
        }

        companion object {
            const val MISSING = -1
            val EMPTY = StringIntShard(arrayOfNulls(8), IntArray(8) { MISSING }, 7, 0)

            private fun mixHash(key: String): Int {
                val h = key.hashCode()
                return h xor (h ushr 16)
            }
        }
    }

    companion object {
        private const val GRID_DIM = 32
        private const val CHUNK_COUNT = 32
        private const val CHUNK_SHIFT = 5
        private const val CHUNK_MASK = 31
        private const val SHARD_COUNT = 32
        private const val SHARD_MASK = 31
        private val EMPTY_CHUNK: Array<List<String>> = Array(GRID_DIM) { emptyList() }
        private val EMPTY_CELL_CHUNKS: Array<Array<List<String>>> = Array(CHUNK_COUNT) { EMPTY_CHUNK }
        private val EMPTY_SHARDS: Array<StringIntShard> = Array(SHARD_COUNT) { StringIntShard.EMPTY }

        private fun shardIndex(id: String): Int {
            val h = id.hashCode()
            return (h xor (h ushr 16)) and SHARD_MASK
        }

        fun initial(map: MapDefinition, units: Collection<MutableUnit>): MissileTargetIndex {
            val width = (map.widthTiles.toLong() * map.tileWidth / GRID_DIM).toFloat()
            val height = (map.heightTiles.toLong() * map.tileHeight / GRID_DIM).toFloat()
            return MissileTargetIndex(
                inverseX = 1f / width,
                inverseY = 1f / height,
                cellChunks = EMPTY_CELL_CHUNKS,
                membershipShards = EMPTY_SHARDS,
                totalMembershipCount = 0,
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

    private fun lookupCell(id: String): Int = membershipShards[shardIndex(id)][id]

    fun remove(id: String): MissileTargetIndex {
        val sIdx = shardIndex(id)
        val old = membershipShards[sIdx][id]
        if (old == StringIntShard.MISSING) return this
        val nextChunks = cellChunks.clone()
        val cIdx = old ushr CHUNK_SHIFT
        val chunk = nextChunks[cIdx].clone()
        chunk[old and CHUNK_MASK] = removeFromBucket(chunk[old and CHUNK_MASK], id)
        nextChunks[cIdx] = chunk

        val nextShards = membershipShards.clone()
        val shard = nextShards[sIdx].mutableCopy()
        shard.removeMutable(id)
        nextShards[sIdx] = shard
        return MissileTargetIndex(inverseX, inverseY, nextChunks, nextShards, totalMembershipCount - 1)
    }

    fun refresh(units: Collection<MutableUnit>): MissileTargetIndex {
        var nextChunks: Array<Array<List<String>>>? = null
        var dirtyChunkBits = 0
        var nextShards: Array<StringIntShard>? = null
        var dirtyShardBits = 0
        var nextCount = totalMembershipCount

        fun editableChunk(cIdx: Int): Array<List<String>> {
            val root = nextChunks ?: cellChunks.clone().also { nextChunks = it }
            val bit = 1 shl cIdx
            if ((dirtyChunkBits and bit) == 0) {
                root[cIdx] = root[cIdx].clone()
                dirtyChunkBits = dirtyChunkBits or bit
            }
            return root[cIdx]
        }

        fun editableShard(sIdx: Int): StringIntShard {
            val root = nextShards ?: membershipShards.clone().also { nextShards = it }
            val bit = 1 shl sIdx
            if ((dirtyShardBits and bit) == 0) {
                root[sIdx] = root[sIdx].mutableCopy()
                dirtyShardBits = dirtyShardBits or bit
            }
            return root[sIdx]
        }

        for (unit in units) {
            val uid = unit.unitId
            val sIdx = shardIndex(uid)
            val currentShard = (nextShards ?: membershipShards)[sIdx]
            val oldCell = currentShard[uid]
            if (!unit.alive) {
                if (oldCell != StringIntShard.MISSING) {
                    val cIdx = oldCell ushr CHUNK_SHIFT
                    val chunk = editableChunk(cIdx)
                    chunk[oldCell and CHUNK_MASK] = removeFromBucket(chunk[oldCell and CHUNK_MASK], uid)
                    editableShard(sIdx).removeMutable(uid)
                    nextCount--
                }
                continue
            }
            val target = cell(unit)
            if (oldCell == target) continue
            if (oldCell != StringIntShard.MISSING) {
                val oldChunkIdx = oldCell ushr CHUNK_SHIFT
                val oldChunk = editableChunk(oldChunkIdx)
                oldChunk[oldCell and CHUNK_MASK] = removeFromBucket(oldChunk[oldCell and CHUNK_MASK], uid)
            } else {
                nextCount++
            }
            val newChunkIdx = target ushr CHUNK_SHIFT
            val newChunk = editableChunk(newChunkIdx)
            newChunk[target and CHUNK_MASK] = appendToBucket(newChunk[target and CHUNK_MASK], uid)
            editableShard(sIdx).putMutable(uid, target)
        }
        return if (nextChunks == null) {
            this
        } else {
            MissileTargetIndex(inverseX, inverseY, nextChunks, checkNotNull(nextShards), nextCount)
        }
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
            val chunk = cellChunks[column]
            for (row in row(bottom) downTo row(top)) {
                val bucket = chunk[row]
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
            val chunk = cellChunks[column]
            for (row in row(top)..row(bottom)) {
                val bucket = chunk[row]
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
        for (col in 0 until CHUNK_COUNT) {
            val chunk = cellChunks[col]
            val colBase = col shl CHUNK_SHIFT
            for (row in 0 until GRID_DIM) {
                val ids = chunk[row]
                val cellIdx = colBase or row
                for (i in 0 until ids.size) {
                    val id = ids[i]
                    require(lookupCell(id) == cellIdx)
                    totalInCells++
                }
            }
        }
        require(totalInCells == totalMembershipCount)
        var shardSizeSum = 0
        for (s in membershipShards) shardSizeSum += s.size
        require(shardSizeSum == totalMembershipCount)
        var aliveCount = 0
        for (unit in units.values) {
            val indexed = lookupCell(unit.unitId)
            if (unit.alive) {
                aliveCount++
                require(indexed == cell(unit))
            } else {
                require(indexed == StringIntShard.MISSING)
            }
        }
        require(aliveCount == totalMembershipCount)
    }
}

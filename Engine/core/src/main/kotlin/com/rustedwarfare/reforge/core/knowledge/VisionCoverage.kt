package com.rustedwarfare.reforge.core.knowledge

import java.util.Arrays
import java.util.Collections
import java.util.RandomAccess

/** Source multiplicities, not a truth map. Published chunks have no mutation-capable alias. */
internal class VisionCoverage private constructor(
    val size: Int,
    private val blocks: Array<IntArray?>,
    internal val positiveCount: Int,
) {
    fun isEmpty(): Boolean = positiveCount == 0

    operator fun get(index: Int): Int = blocks[index / BLOCK_SIZE]?.get(index % BLOCK_SIZE) ?: 0

    internal fun collectPositiveIndices(): IntArray {
        val count = positiveCount
        if (count == 0) return EMPTY_INT_ARRAY
        val out = IntArray(count)
        var pos = 0
        for (b in blocks.indices) {
            val cells = blocks[b] ?: continue
            val base = b * BLOCK_SIZE
            for (i in cells.indices) {
                if (cells[i] > 0) out[pos++] = base + i
            }
        }
        return if (pos == count) out else out.copyOf(pos)
    }

    fun edit(update: (Editor) -> Unit): CoverageUpdate {
        val editor = Editor(this)
        update(editor)
        return editor.finish()
    }

    /**
     * Zero-boxing primitive open-addressing `Int -> IntArray` block editor (`ENG-P024-003` Top 6).
     * Eliminates `HashMap<Int, IntArray>` `Integer` boxing and `HashMap.Node` allocations on vision edits.
     */
    class Editor internal constructor(private val original: VisionCoverage) {
        private var cap: Int = 32
        private var mask: Int = 31
        private var keys: IntArray = IntArray(32) { EMPTY_BLOCK_KEY }
        private var values: Array<IntArray?> = arrayOfNulls(32)
        private var entryCount: Int = 0
        private var lastBlock: Int = EMPTY_BLOCK_KEY
        private var lastCells: IntArray? = null
        private var sealed = false

        private fun hashSlot(block: Int): Int = (block * -1640531527) and mask

        private fun rehash(newCap: Int) {
            val oldKeys = keys
            val oldVals = values
            val newMask = newCap - 1
            val nKeys = IntArray(newCap) { EMPTY_BLOCK_KEY }
            val nVals = arrayOfNulls<IntArray?>(newCap)
            for (i in oldKeys.indices) {
                val k = oldKeys[i]
                if (k == EMPTY_BLOCK_KEY) continue
                var idx = (k * -1640531527) and newMask
                while (nKeys[idx] != EMPTY_BLOCK_KEY) {
                    idx = (idx + 1) and newMask
                }
                nKeys[idx] = k
                nVals[idx] = oldVals[i]
            }
            cap = newCap
            mask = newMask
            keys = nKeys
            values = nVals
        }

        private fun getOrCreateBlock(block: Int): IntArray {
            if ((entryCount + 1) * 4 >= cap * 3) rehash(cap shl 1)
            var idx = hashSlot(block)
            while (true) {
                val k = keys[idx]
                if (k == block) return checkNotNull(values[idx])
                if (k == EMPTY_BLOCK_KEY) {
                    val created = original.blocks[block]?.copyOf()
                        ?: IntArray(minOf(BLOCK_SIZE, original.size - block * BLOCK_SIZE))
                    keys[idx] = block
                    values[idx] = created
                    entryCount++
                    return created
                }
                idx = (idx + 1) and mask
            }
        }

        fun add(index: Int, amount: Int) {
            check(!sealed)
            if (amount == 0) return
            val block = index ushr 6
            val cells = if (block == lastBlock) checkNotNull(lastCells) else getOrCreateBlock(block).also {
                lastBlock = block
                lastCells = it
            }
            val offset = index and 63
            val next = cells[offset] + amount
            check(next >= 0) { "Vision source count must remain nonnegative" }
            cells[offset] = next
        }

        internal fun finish(): CoverageUpdate {
            check(!sealed)
            sealed = true
            if (entryCount == 0) {
                return CoverageUpdate(original, EMPTY_INT_ARRAY)
            }
            var next: Array<IntArray?>? = null
            var visBuf: IntArray? = null
            var visCount = 0
            var positiveDelta = 0
            val origBlocks = original.blocks
            for (slot in keys.indices) {
                val block = keys[slot]
                if (block == EMPTY_BLOCK_KEY) continue
                val cells = checkNotNull(values[slot])
                val origBlock = origBlocks[block]
                var different = false
                var nonzero = false
                val base = block * BLOCK_SIZE
                for (offset in cells.indices) {
                    val before = origBlock?.get(offset) ?: 0
                    val after = cells[offset]
                    different = different || before != after
                    nonzero = nonzero || after != 0
                    val wasPos = before > 0
                    val isPos = after > 0
                    if (wasPos != isPos) {
                        positiveDelta += if (isPos) 1 else -1
                        var arr = visBuf
                        if (arr == null) {
                            arr = IntArray(32)
                            visBuf = arr
                        } else if (visCount == arr.size) {
                            arr = arr.copyOf(arr.size shl 1)
                            visBuf = arr
                        }
                        arr[visCount++] = base + offset
                    }
                }
                if (different) {
                    if (next == null) next = origBlocks.copyOf()
                    next[block] = if (nonzero) cells else null
                }
            }
            val sortedChanges = if (visCount == 0) {
                EMPTY_INT_ARRAY
            } else {
                val exact = checkNotNull(visBuf).copyOf(visCount)
                Arrays.sort(exact)
                exact
            }
            val nextPositive = original.positiveCount + positiveDelta
            check(nextPositive >= 0) { "Positive vision cell count must remain nonnegative" }
            return CoverageUpdate(
                coverage = next?.let { VisionCoverage(original.size, it, nextPositive) } ?: original,
                visibilityChanges = sortedChanges,
            )
        }
    }

    companion object {
        private const val BLOCK_SIZE = 64
        private const val EMPTY_BLOCK_KEY = -1
        internal val EMPTY_INT_ARRAY = IntArray(0)
        fun empty(size: Int) = VisionCoverage(
            size = size,
            blocks = arrayOfNulls((size.toLong() + BLOCK_SIZE - 1).div(BLOCK_SIZE).toInt()),
            positiveCount = 0,
        )
    }
}

internal class CoverageUpdate(
    val coverage: VisionCoverage,
    /** Ascending, deduplicated cell indices whose `(coverage[index] > 0)` boolean state flipped. */
    val visibilityChanges: IntArray,
)

/** Only this audience's visible cells. No sources, other players' knowledge or world capabilities. */
internal class VisionArea private constructor(
    private val width: Int,
    private val height: Int,
    private val coverage: VisionCoverage,
    prebuiltCellIndices: IntArray?,
    internal val deltaFromAreaId: Long = 0L,
    internal val deltaVisibilityIndices: IntArray = VisionCoverage.EMPTY_INT_ARRAY,
) {
    internal val areaId: Long = nextAreaId.incrementAndGet()

    fun isEmpty(): Boolean = coverage.isEmpty()

    @Volatile
    private var cachedCellIndices: IntArray? = prebuiltCellIndices

    internal val cellIndices: IntArray
        get() = cachedCellIndices ?: coverage.collectPositiveIndices().also { cachedCellIndices = it }

    val cells: List<VisionCell> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val indices = cellIndices
        if (indices.isEmpty()) {
            emptyList()
        } else {
            Collections.unmodifiableList(
                object : java.util.AbstractList<VisionCell>(), RandomAccess {
                    override val size: Int get() = indices.size
                    override fun get(index: Int): VisionCell {
                        val flat = indices[index]
                        return VisionCell(flat % width, flat / width)
                    }
                },
            )
        }
    }

    fun contains(column: Int, row: Int): Boolean =
        column in 0 until width && row in 0 until height && coverage[row * width + column] > 0

    fun containsIndex(index: Int): Boolean = index in 0 until coverage.size && coverage[index] > 0

    fun updated(update: CoverageUpdate): VisionArea {
        val dirty = update.visibilityChanges
        if (dirty.isEmpty()) return this
        return VisionArea(
            width = width,
            height = height,
            coverage = update.coverage,
            prebuiltCellIndices = null,
            deltaFromAreaId = areaId,
            deltaVisibilityIndices = dirty,
        )
    }

    companion object {
        private val nextAreaId = java.util.concurrent.atomic.AtomicLong(1L)
        fun empty(width: Int, height: Int, coverage: VisionCoverage) =
            VisionArea(width, height, coverage, VisionCoverage.EMPTY_INT_ARRAY)
    }
}

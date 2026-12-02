package com.rustedwarfare.reforge.core.knowledge

import java.util.Arrays
import java.util.Collections
import java.util.RandomAccess

/** Source multiplicities, not a truth map. Published chunks have no mutation-capable alias. */
internal class VisionCoverage private constructor(val size: Int, private val blocks: Array<IntArray?>) {
    operator fun get(index: Int): Int = blocks[index / BLOCK_SIZE]?.get(index % BLOCK_SIZE) ?: 0

    internal fun collectPositiveIndices(): IntArray {
        var count = 0
        for (b in blocks.indices) {
            val cells = blocks[b] ?: continue
            for (i in cells.indices) {
                if (cells[i] > 0) count++
            }
        }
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
        return out
    }

    fun edit(update: (Editor) -> Unit): CoverageUpdate {
        val editor = Editor(this)
        update(editor)
        return editor.finish()
    }

    class Editor internal constructor(private val original: VisionCoverage) {
        private val changed = HashMap<Int, IntArray>()
        private var sealed = false
        fun add(index: Int, amount: Int) {
            check(!sealed)
            if (amount == 0) return
            val block = index / BLOCK_SIZE
            val cells = changed.getOrPut(block) {
                original.blocks[block]?.copyOf()
                    ?: IntArray(minOf(BLOCK_SIZE, original.size - block * BLOCK_SIZE))
            }
            val offset = index % BLOCK_SIZE
            val next = cells[offset] + amount
            check(next >= 0) { "Vision source count must remain nonnegative" }
            cells[offset] = next
        }

        internal fun finish(): CoverageUpdate {
            check(!sealed)
            sealed = true
            var next: Array<IntArray?>? = null
            var visBuf: IntArray? = null
            var visCount = 0
            for ((block, cells) in changed) {
                var different = false
                var nonzero = false
                val base = block * BLOCK_SIZE
                for (offset in cells.indices) {
                    val index = base + offset
                    val before = original[index]
                    val after = cells[offset]
                    different = different || before != after
                    nonzero = nonzero || after != 0
                    if ((before > 0) != (after > 0)) {
                        var arr = visBuf
                        if (arr == null) {
                            arr = IntArray(32)
                            visBuf = arr
                        } else if (visCount == arr.size) {
                            arr = arr.copyOf(arr.size shl 1)
                            visBuf = arr
                        }
                        arr[visCount++] = index
                    }
                }
                if (different) {
                    if (next == null) next = original.blocks.copyOf()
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
            return CoverageUpdate(
                coverage = next?.let { VisionCoverage(original.size, it) } ?: original,
                visibilityChanges = sortedChanges,
            )
        }
    }

    companion object {
        private const val BLOCK_SIZE = 64
        internal val EMPTY_INT_ARRAY = IntArray(0)
        fun empty(size: Int) = VisionCoverage(size, arrayOfNulls((size.toLong() + BLOCK_SIZE - 1).div(BLOCK_SIZE).toInt()))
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

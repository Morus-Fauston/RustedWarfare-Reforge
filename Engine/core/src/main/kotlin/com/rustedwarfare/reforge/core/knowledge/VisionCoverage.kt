package com.rustedwarfare.reforge.core.knowledge

import java.util.Arrays
import java.util.Collections
import java.util.RandomAccess

/** Source multiplicities, not a truth map. Published chunks have no mutation-capable alias. */
internal class VisionCoverage private constructor(
    val size: Int,
    private val blocks: Array<Any?>,
    private val width: Int,
    internal val positiveCount: Int,
) {
    fun isEmpty(): Boolean = positiveCount == 0

    // 8 by 8 pages keep adjacent rows of a moving boundary together.
    // A zero width selects the original linear layout for one-dimensional callers.
    private val across = if (width == 0) 0 else (width - 1) / 8 + 1
    private fun page(index: Int): Int = if (width == 0) index / BLOCK_SIZE
        else (index / width / 8) * across + (index % width) / 8
    private fun offset(index: Int): Int = if (width == 0) index % BLOCK_SIZE
        else ((index / width) and 7) * 8 + ((index % width) and 7)
    private fun linear(block: Int, offset: Int): Int = if (width == 0) block * BLOCK_SIZE + offset
        else (block / across * 8 + offset / 8) * width + block % across * 8 + (offset and 7)

    operator fun get(index: Int): Int = countAt(blocks[page(index)], offset(index))

    internal fun collectPositiveIndices(): IntArray {
        if (positiveCount == 0) return EMPTY_INT_ARRAY
        val out = IntArray(positiveCount)
        var pos = 0
        for (b in blocks.indices) {
            val cells = blocks[b] ?: continue
            for (i in 0 until BLOCK_SIZE) {
                if (countAt(cells, i) > 0) out[pos++] = linear(b, i)
            }
        }
        if (width != 0) Arrays.sort(out)
        return out
    }

    fun edit(update: (Editor) -> Unit): CoverageUpdate {
        val local = workspace.get()
        val scratch = if (local.busy) Scratch() else local
        val editor = Editor(this, scratch)
        scratch.busy = true
        try {
            update(editor)
            return editor.finish()
        } finally {
            editor.close()
            if (scratch === local && (scratch.blocks.size > 1024 || scratch.offsets.size > 65536)) workspace.remove()
        }
    }

    // One-based offsets let us reset only touched entries. Scratch owns no
    // snapshot references and is never shared with a nested edit.
    internal class Scratch {
        var busy = false
        var offsets = IntArray(0)
        var keys = IntArray(32)
        val blocks = ArrayList<IntArray>()
        var flips = IntArray(32)
        var count = 0
        private val published = arrayOfNulls<ByteArray>(2048)

        // Exact comparisons on a bounded, direct-mapped table. A collision
        // evicts an immutable page, never overwrites its contents.
        fun compact(cells: IntArray, maximum: Int): ByteArray {
            val hash = cells.contentHashCode() * -1640531527
            val slot = hash ushr 21
            val prior = published[slot]
            if (prior != null) {
                var i = 0
                while (i < BLOCK_SIZE && countAt(prior, i) == cells[i]) i++
                if (i == BLOCK_SIZE) return prior
            }
            return when {
                maximum <= 3 -> ByteArray(16) { i ->
                    val j = i * 4
                    (cells[j] or (cells[j + 1] shl 2) or (cells[j + 2] shl 4) or (cells[j + 3] shl 6)).toByte()
                }
                maximum <= 15 -> ByteArray(32) { (cells[it * 2] or (cells[it * 2 + 1] shl 4)).toByte() }
                else -> ByteArray(BLOCK_SIZE) { cells[it].toByte() }
            }.also { published[slot] = it }
        }

        fun block(original: VisionCoverage, key: Int): IntArray {
            if (offsets.size < original.blocks.size) offsets = IntArray(original.blocks.size)
            val existing = offsets[key]
            if (existing != 0) return blocks[existing - 1]
            if (count == keys.size) keys = keys.copyOf(count * 2)
            if (count == blocks.size) blocks.add(IntArray(BLOCK_SIZE))
            val cells = blocks[count]
            val initial = original.blocks[key]
            if (initial == null) cells.fill(0)
            else for (i in cells.indices) cells[i] = countAt(initial, i)
            keys[count++] = key
            offsets[key] = count
            return cells
        }
    }

    class Editor internal constructor(private val original: VisionCoverage, private val scratch: Scratch) {
        private var sealed = false

        internal fun close() {
            sealed = true
            for (i in 0 until scratch.count) scratch.offsets[scratch.keys[i]] = 0
            scratch.count = 0
            scratch.busy = false
        }

        fun add(index: Int, amount: Int) {
            check(!sealed)
            if (amount == 0) return
            require(index in 0 until original.size)
            val cells = scratch.block(original, original.page(index))
            val offset = original.offset(index)
            val next = cells[offset] + amount
            check(next >= 0) { "Vision source count must remain nonnegative" }
            cells[offset] = next
        }

        internal fun finish(): CoverageUpdate {
            check(!sealed)
            sealed = true
            var next: Array<Any?>? = null
            var visCount = 0
            var positive = original.positiveCount
            for (slot in 0 until scratch.count) {
                val block = scratch.keys[slot]
                val cells = scratch.blocks[slot]
                val prior = original.blocks[block]
                var different = false
                var maximum = 0
                for (offset in cells.indices) {
                    val before = countAt(prior, offset)
                    val after = cells[offset]
                    maximum = maxOf(maximum, after)
                    if (before == after) continue
                    different = true
                    if (before == 0 || after == 0) {
                        positive += if (after > 0) 1 else -1
                        if (visCount == scratch.flips.size) scratch.flips = scratch.flips.copyOf(visCount * 2)
                        scratch.flips[visCount++] = original.linear(block, offset)
                    }
                }
                if (different) {
                    if (next == null) next = original.blocks.copyOf()
                    // Keep exact multiplicities even for hundreds of coincident sources.
                    next[block] = when {
                        maximum == 0 -> null
                        maximum <= 255 -> scratch.compact(cells, maximum)
                        else -> cells.copyOf()
                    }
                }
            }
            val changes = if (visCount == 0) EMPTY_INT_ARRAY else scratch.flips.copyOf(visCount).also { Arrays.sort(it) }
            return CoverageUpdate(next?.let { VisionCoverage(original.size, it, original.width, positive) } ?: original, changes)
        }
    }

    companion object {
        private const val BLOCK_SIZE = 64
        private val workspace = ThreadLocal.withInitial { Scratch() }

        private fun countAt(block: Any?, offset: Int): Int = when (block) {
            null -> 0
            is ByteArray -> when (block.size) {
                16 -> (block[offset / 4].toInt() ushr (2 * (offset and 3))) and 3
                32 -> (block[offset / 2].toInt() ushr (4 * (offset and 1))) and 15
                else -> block[offset].toInt() and 255
            }
            else -> (block as IntArray)[offset]
        }

        internal val EMPTY_INT_ARRAY = IntArray(0)
        fun empty(size: Int, width: Int = 0): VisionCoverage {
            val stride = if (width >= 8 && size >= width && size % width == 0) width else 0
            val pages = if (stride == 0) ((size.toLong() + BLOCK_SIZE - 1) / BLOCK_SIZE).toInt()
                else ((stride - 1) / 8 + 1) * ((size / stride - 1) / 8 + 1)
            return VisionCoverage(size, arrayOfNulls(pages), stride, 0)
        }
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

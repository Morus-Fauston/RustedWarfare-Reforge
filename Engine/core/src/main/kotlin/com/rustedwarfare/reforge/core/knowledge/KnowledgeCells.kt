package com.rustedwarfare.reforge.core.knowledge

import java.util.Collections
import java.util.RandomAccess

/** Owned immutable blocks. A snapshot retains values, never a store or its mutable publication state. */
internal class KnowledgeCells private constructor(
    val size: Int,
    private val blocks: Array<Array<CellKnowledge>?>,
    private val maskBlocks: Array<ByteArray?>,
) {
    val view: List<CellKnowledge> = Collections.unmodifiableList(object : java.util.AbstractList<CellKnowledge>(), RandomAccess {
        override val size: Int get() = this@KnowledgeCells.size
        override fun get(index: Int): CellKnowledge = this@KnowledgeCells[index]
    })

    operator fun get(index: Int): CellKnowledge {
        if (index !in 0 until size) throw IndexOutOfBoundsException("Index $index outside $size cells")
        return blocks[index / BLOCK_SIZE]?.get(index % BLOCK_SIZE) ?: UNKNOWN
    }

    fun layerBlockMaskAt(index: Int): Byte {
        if (index !in 0 until size) throw IndexOutOfBoundsException("Index $index outside $size cells")
        return maskBlocks[index / BLOCK_SIZE]?.get(index % BLOCK_SIZE) ?: 0
    }

    fun replacing(changes: List<KnowledgeCellChange>): KnowledgeCells {
        if (changes.isEmpty()) return this
        val next = blocks.copyOf()
        var nextMasks: Array<ByteArray?>? = null
        val local = workspace.get()
        val page = if (local.active) PageBuffer() else local
        page.active = true
        var current = -1
        try {
            // A block may recur later in the same batch. Always start from
            // the last sealed value in next, not from an earlier snapshot.
            for (change in changes) {
                val block = change.index / BLOCK_SIZE
                val offset = change.index % BLOCK_SIZE
                if (current != block) {
                    if (current >= 0) next[current] = page.seal()
                    current = block
                    page.load(next[block], minOf(BLOCK_SIZE, size - block * BLOCK_SIZE))
                }
                page.values[offset] = change.after
                if (change.beforeLayerMask != change.afterLayerMask) {
                    val nm = nextMasks ?: maskBlocks.copyOf().also { nextMasks = it }
                    if (nm[block] === maskBlocks[block]) {
                        nm[block] = maskBlocks[block]?.copyOf() ?: ByteArray(minOf(BLOCK_SIZE, size - block * BLOCK_SIZE))
                    }
                    checkNotNull(nm[block])[offset] = change.afterLayerMask
                }
            }
            if (current >= 0) next[current] = page.seal()
        } finally {
            page.values.fill(UNKNOWN)
            page.active = false
        }
        // No builder or input array survives publication with mutation access to these blocks.
        return KnowledgeCells(size, next, nextMasks ?: maskBlocks)
    }

    fun forEachTerrainChangeFrom(previous: KnowledgeCells, visit: (Int, CellKnowledge) -> Unit) {
        require(size == previous.size)
        for (block in blocks.indices) {
            val before = previous.blocks[block]
            val after = blocks[block]
            val beforeMask = previous.maskBlocks[block]
            val afterMask = maskBlocks[block]
            if (before === after && beforeMask === afterMask) continue
            val start = block * BLOCK_SIZE
            val count = minOf(BLOCK_SIZE, size - start)
            for (offset in 0 until count) {
                val old = before?.get(offset) ?: UNKNOWN
                val new = after?.get(offset) ?: UNKNOWN
                val oldM = beforeMask?.get(offset) ?: 0
                val newM = afterMask?.get(offset) ?: 0
                if (old.lastKnownBlocked != new.lastKnownBlocked ||
                    old.lastKnownGroundGid != new.lastKnownGroundGid ||
                    oldM != newM
                )
                    visit(start + offset, new)
            }
        }
    }

    /** Visits every cell in dirty 64-cell blocks whose [CellKnowledge] changed (`ENG-P023-002` H-05). */
    fun forEachCellChangeFrom(previous: KnowledgeCells, visit: (Int, CellKnowledge) -> Unit) {
        require(size == previous.size)
        for (block in blocks.indices) {
            val before = previous.blocks[block]
            val after = blocks[block]
            if (before === after) continue
            val start = block * BLOCK_SIZE
            val count = minOf(BLOCK_SIZE, size - start)
            for (offset in 0 until count) {
                val old = before?.get(offset) ?: UNKNOWN
                val new = after?.get(offset) ?: UNKNOWN
                if (old != new) {
                    visit(start + offset, new)
                }
            }
        }
    }

    private class PageBuffer {
        var active = false
        val values = Array(BLOCK_SIZE) { UNKNOWN }
        private var length = 0
        private val pages = arrayOfNulls<Array<CellKnowledge>>(512)

        fun load(before: Array<CellKnowledge>?, count: Int) {
            length = count
            if (before == null) values.fill(UNKNOWN) else before.copyInto(values)
        }

        fun seal(): Array<CellKnowledge> {
            if (length != BLOCK_SIZE) return values.copyOfRange(0, length)
            val slot = (values.contentHashCode() * -1640531527) ushr 23
            val old = pages[slot]
            if (old != null && old.contentEquals(values)) return old
            return values.copyOf().also { pages[slot] = it }
        }
    }

    companion object {
        private val workspace = ThreadLocal.withInitial { PageBuffer() }
        private const val BLOCK_SIZE = 64
        val UNKNOWN = CellKnowledge(false, null)
        private val EMPTY = KnowledgeCells(0, emptyArray(), emptyArray())
        fun unknown(size: Int): KnowledgeCells = if (size == 0) EMPTY else {
            val blockCount = (size.toLong() + BLOCK_SIZE - 1).div(BLOCK_SIZE).toInt()
            KnowledgeCells(size, arrayOfNulls(blockCount), arrayOfNulls(blockCount))
        }
        fun initialKnown(
            width: Int,
            height: Int,
            isBlocked: (Int, Int) -> Boolean,
            groundGid: (Int) -> Int?,
            layerBlockMask: (Int) -> Byte = { 0 },
        ): KnowledgeCells {
            val size = width * height
            if (size == 0) return EMPTY
            val blockCount = (size.toLong() + BLOCK_SIZE - 1).div(BLOCK_SIZE).toInt()
            val owned = Array<Array<CellKnowledge>?>(blockCount) { block ->
                val start = block * BLOCK_SIZE
                Array(minOf(BLOCK_SIZE, size - start)) { offset ->
                    val index = start + offset
                    val col = index % width
                    val row = index / width
                    CellKnowledge(false, isBlocked(col, row), groundGid(index))
                }
            }
            val ownedMasks = Array<ByteArray?>(blockCount) { block ->
                val start = block * BLOCK_SIZE
                val count = minOf(BLOCK_SIZE, size - start)
                var arr: ByteArray? = null
                for (offset in 0 until count) {
                    val m = layerBlockMask(start + offset)
                    if (m != 0.toByte()) {
                        val a = arr ?: ByteArray(count).also { arr = it }
                        a[offset] = m
                    }
                }
                arr
            }
            return KnowledgeCells(size, owned, ownedMasks)
        }
        fun copied(cells: List<CellKnowledge>): KnowledgeCells {
            val blockCount = (cells.size.toLong() + BLOCK_SIZE - 1).div(BLOCK_SIZE).toInt()
            val owned = Array<Array<CellKnowledge>?>(blockCount) { block ->
                Array(minOf(BLOCK_SIZE, cells.size - block * BLOCK_SIZE)) { offset -> cells[block * BLOCK_SIZE + offset] }
            }
            return KnowledgeCells(cells.size, owned, arrayOfNulls(blockCount))
        }
    }
}

internal data class KnowledgeCellChange(
    val index: Int,
    val before: CellKnowledge,
    val after: CellKnowledge,
    val beforeLayerMask: Byte = 0,
    val afterLayerMask: Byte = 0,
)
internal data class KnowledgeProjection(val store: PlayerTerrainKnowledge, val changes: List<KnowledgeCellChange>)

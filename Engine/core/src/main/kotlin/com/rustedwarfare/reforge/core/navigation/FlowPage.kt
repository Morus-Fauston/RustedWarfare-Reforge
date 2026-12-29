package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.navigation.ChunkedFlowFieldAdapter.Companion.INF_COST_F

internal class FlowPage {
    val cost = FloatArray(1024) { INF_COST_F }
    val packedDir = ShortArray(1024)
    val congestionPenalty = ShortArray(1024)
    var reusedBits: LongArray? = null

    fun reset() {
        cost.fill(INF_COST_F)
        packedDir.fill(0)
        congestionPenalty.fill(0)
        reusedBits = null
    }
}

/** A session owns one pool. A search fork never borrows its parent's pages. */
internal class FlowPagePool {
    private val idle = arrayOfNulls<FlowPage>(512)
    var size = 0
        private set
    var created = 0L
        private set

    fun acquire(): FlowPage {
        if (size == 0) {
            created++
            return FlowPage()
        }
        val page = checkNotNull(idle[--size])
        idle[size] = null
        return page
    }

    fun recycle(page: FlowPage) {
        if (size == idle.size) return
        page.reset()
        idle[size++] = page
    }
}

internal class FlowPages(val width: Int, val height: Int, val pool: FlowPagePool) : Iterable<Float> {
    val pagesX = (width + 31) ushr 5
    val pages = arrayOfNulls<FlowPage>(pagesX * ((height + 31) ushr 5))
    private val allocated = IntArray(pages.size)
    var count = 0
        private set
    val x = Axis(true)
    val y = Axis(false)
    val penalty = Penalty()
    val reused = Reused()

    fun pageIndex(c: Int, r: Int): Int = (r ushr 5) * pagesX + (c ushr 5)
    fun offset(c: Int, r: Int): Int = ((r and 31) shl 5) or (c and 31)
    fun pageForWrite(index: Int): FlowPage {
        val existing = pages[index]
        if (existing != null) return existing
        val page = pool.acquire()
        pages[index] = page
        allocated[count++] = index
        return page
    }

    fun release(retain: Int = 0) {
        while (count > retain) {
            val index = allocated[--count]
            pool.recycle(checkNotNull(pages[index]))
            pages[index] = null
        }
    }

    fun duplicate(target: FlowPagePool): FlowPages {
        val copy = FlowPages(width, height, target)
        for (i in 0 until count) {
            val index = allocated[i]
            val src = checkNotNull(pages[index])
            val dst = copy.pageForWrite(index)
            src.cost.copyInto(dst.cost)
            src.packedDir.copyInto(dst.packedDir)
            src.congestionPenalty.copyInto(dst.congestionPenalty)
            dst.reusedBits = src.reusedBits?.copyOf()
        }
        return copy
    }

    fun at(c: Int, r: Int): Float = pages[pageIndex(c, r)]?.cost?.get(offset(c, r)) ?: INF_COST_F
    operator fun get(cell: Int): Float = at(cell % width, cell / width)
    operator fun set(cell: Int, value: Float) {
        val c = cell % width
        val r = cell / width
        val index = pageIndex(c, r)
        val page = pages[index] ?: if (value == INF_COST_F) return else pageForWrite(index)
        page.cost[offset(c, r)] = value
    }

    fun packed(cell: Int): Short {
        val c = cell % width
        val r = cell / width
        return pages[pageIndex(c, r)]?.packedDir?.get(offset(c, r)) ?: 0
    }

    fun putPacked(cell: Int, code: Short) {
        val c = cell % width
        val r = cell / width
        val index = pageIndex(c, r)
        val page = pages[index] ?: if (code.toInt() == 0) return else pageForWrite(index)
        page.packedDir[offset(c, r)] = code
    }

    fun clearReused() {
        for (i in 0 until count) pages[allocated[i]]?.reusedBits = null
    }

    fun fill(value: Float) {
        if (value == INF_COST_F) {
            for (i in 0 until count) {
                val page = checkNotNull(pages[allocated[i]])
                page.cost.fill(value)
                page.packedDir.fill(0)
            }
        } else {
            for (i in 0 until width * height) this[i] = value
        }
    }

    // Diagnostic iteration and snapshots walk logical cells without materializing a flat grid.
    override fun iterator(): Iterator<Float> = object : FloatIterator() {
        var i = 0
        override fun hasNext() = i < width * height
        override fun nextFloat() = get(i++)
    }
    fun copyOf() = duplicate(FlowPagePool())
    fun isEmpty() = count == 0

    inner class Axis(private val horizontal: Boolean) {
        operator fun get(cell: Int): Float = if (horizontal) FlowDirCodec.x(packed(cell)) else FlowDirCodec.y(packed(cell))
        fun toList() = List(width * height) { get(it) }
    }

    inner class Penalty {
        operator fun get(cell: Int): Short {
            val c = cell % width
            val r = cell / width
            return pages[pageIndex(c, r)]?.congestionPenalty?.get(offset(c, r)) ?: 0
        }
        operator fun set(cell: Int, value: Short) {
            val c = cell % width
            val r = cell / width
            val index = pageIndex(c, r)
            val page = pages[index] ?: if (value.toInt() == 0) return else pageForWrite(index)
            page.congestionPenalty[offset(c, r)] = value
        }
        fun toList() = List(width * height) { get(it) }
    }

    inner class Reused {
        operator fun get(cell: Int): Boolean {
            val c = cell % width
            val r = cell / width
            val bits = pages[pageIndex(c, r)]?.reusedBits ?: return false
            val i = offset(c, r)
            return bits[i ushr 6] and (1L shl (i and 63)) != 0L
        }
        operator fun set(cell: Int, value: Boolean) {
            val c = cell % width
            val r = cell / width
            val index = pageIndex(c, r)
            val page = pages[index] ?: if (!value) return else pageForWrite(index)
            val bits = page.reusedBits ?: if (!value) return else LongArray(16).also { page.reusedBits = it }
            val i = offset(c, r)
            val word = i ushr 6
            val mask = 1L shl (i and 63)
            bits[word] = if (value) bits[word] or mask else bits[word] and mask.inv()
        }
    }
}

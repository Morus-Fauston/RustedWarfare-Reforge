package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.navigation.FlowPagePool
import com.rustedwarfare.reforge.core.navigation.FlowPages

// Predict within one page, including padding at partial map edges. Integer wraparound is intentional.
private fun FloatArray.predictBits(i: Int): Int {
    val edge = i and 31 == 0
    val left = if (edge) 0 else this[i - 1].toRawBits()
    if (i < 32) return left
    return left + this[i - 32].toRawBits() - if (edge) 0 else this[i - 33].toRawBits()
}

internal fun CheckpointWriter.flowGrid(grid: FlowPages, congestion: Boolean = false, reused: Boolean = false) {
    int(grid.count)
    for (index in grid.pages.indices) {
        val page = grid.pages[index] ?: continue
        int(index)
        val costs = page.cost
        for (i in costs.indices) int(costs[i].toRawBits() - costs.predictBits(i))
        val dirs = page.packedDir
        for (i in dirs.indices step 2) int((dirs[i].toInt() shl 16) or (dirs[i + 1].toInt() and 65535))
        if (congestion) {
            val penalties = page.congestionPenalty
            int(penalties.count { it.toInt() != 0 })
            for (i in penalties.indices) {
                val value = penalties[i].toInt()
                if (value != 0) int((i shl 16) or (value and 65535))
            }
        }
        if (reused) for (i in 0 until 16) long(page.reusedBits?.get(i) ?: 0L)
    }
}

internal fun CheckpointReader.flowGrid(
    width: Int,
    height: Int,
    pool: FlowPagePool,
    congestion: Boolean = false,
    reused: Boolean = false,
): FlowPages {
    require(width > 0 && height > 0 && width.toLong() * height <= 4_194_304)
    val grid = FlowPages(width, height, pool)
    var lastPage = -1
    repeat(int().also { require(it in 0..grid.pages.size) }) {
        val index = int()
        require(index > lastPage && index < grid.pages.size)
        lastPage = index
        val page = grid.pageForWrite(index)
        val costs = page.cost
        for (i in costs.indices) costs[i] = Float.fromBits(int() + costs.predictBits(i))
        val dirs = page.packedDir
        for (i in dirs.indices step 2) {
            val pair = int()
            dirs[i] = (pair ushr 16).toShort()
            dirs[i + 1] = pair.toShort()
        }
        if (congestion) {
            var last = -1
            repeat(int().also { require(it in 0..1024) }) {
                val entry = int()
                val i = entry ushr 16
                require(i > last && i < 1024 && entry.toShort().toInt() != 0)
                page.congestionPenalty[i] = entry.toShort()
                last = i
            }
        }
        if (reused) {
            val bits = LongArray(16) { long() }
            if (bits.any { it != 0L }) page.reusedBits = bits
        }
    }
    return grid
}

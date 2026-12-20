package com.rustedwarfare.reforge.core.sim.checkpoint

/** A lossless encoding of three equally sized grids. No terrain, simulation or solver state is consulted. */
internal class FlowGrid(val cost: FloatArray, val x: FloatArray, val y: FloatArray)

// Subtract the preceding horizontal difference from the one below it. Wraparound is intentional:
// the predictor works on the raw 32-bit words, including signed zero and NaN payloads.
private fun FloatArray.predictBits(i: Int, width: Int): Int {
    val left = if (i % width == 0) 0 else this[i - 1].toRawBits()
    if (i < width) return left
    val above = this[i - width].toRawBits()
    val corner = if (i % width == 0) 0 else this[i - width - 1].toRawBits()
    return left + above - corner
}

// A compression predictor only. Guess a unit vector from adjacent samples. A stale, partially
// built or otherwise different vector is stored verbatim, even when just one bit differs.
private inline fun predictVectors(cost: FloatArray, width: Int, emit: (Int, Int, Int) -> Unit) {
    for (i in cost.indices) {
        val value = cost[i]
        val col = i % width
        val left = if (col > 0) cost[i - 1] else value
        val right = if (col + 1 < width) cost[i + 1] else value
        val up = if (i >= width) cost[i - width] else value
        val down = if (i + width < cost.size) cost[i + width] else value
        val dx = slope(value, left, right)
        val dy = slope(value, up, down)
        val length = StrictMath.sqrt(dx * dx + dy * dy)
        if (length > 0 && length.isFinite()) {
            emit(i, (dx / length).toFloat().toRawBits(), (dy / length).toFloat().toRawBits())
        } else emit(i, 0, 0)
    }
}

private fun slope(center: Float, before: Float, after: Float): Double = when {
    before < after && before < center -> before.toDouble() - center
    after < center -> center.toDouble() - after
    else -> 0.0
}

internal fun CheckpointWriter.flowGrid(width: Int, height: Int, cost: FloatArray, x: FloatArray, y: FloatArray) {
    require(width > 0 && height > 0 && width.toLong() * height == cost.size.toLong())
    require(cost.size <= 4_194_304 && cost.size == x.size && cost.size == y.size)
    for (i in cost.indices) int(cost[i].toRawBits() - cost.predictBits(i, width))
    predictVectors(cost, width) { i, a, b ->
        if (a != x[i].toRawBits() || b != y[i].toRawBits()) {
            int(i)
            float(x[i])
            float(y[i])
        }
    }
    int(-1)
}

internal fun CheckpointReader.flowGrid(width: Int, height: Int): FlowGrid {
    require(width > 0 && height > 0 && width.toLong() * height <= 4_194_304)
    val cost = FloatArray(width * height)
    for (i in cost.indices) cost[i] = Float.fromBits(int() + cost.predictBits(i, width))
    val x = FloatArray(cost.size)
    val y = FloatArray(cost.size)
    var correction = int()
    predictVectors(cost, width) { i, a, b ->
        if (i == correction) {
            x[i] = float()
            y[i] = float()
            correction = int()
            require(correction == -1 || correction > i)
        } else {
            x[i] = Float.fromBits(a)
            y[i] = Float.fromBits(b)
        }
    }
    require(correction == -1)
    return FlowGrid(cost, x, y)
}

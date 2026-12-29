package com.rustedwarfare.reforge.core.navigation

import kotlin.math.abs

/** Unsigned codes 1..8 are exact compass directions, counterclockwise from +x. */
internal object FlowDirCodec {
    private const val FIRST = 9
    private const val STEPS = 65536 - FIRST
    private const val SCALE = STEPS / (2.0 * Math.PI)
    private const val SLOPES = 32768
    private val dx = FloatArray(65536)
    private val dy = FloatArray(65536)
    // First octant, in code units. Nearest slope adds at most 0.000875 degrees.
    private val angles = FloatArray(SLOPES + 1) { (StrictMath.atan(it.toDouble() / SLOPES) * SCALE).toFloat() }

    init {
        val q = StrictMath.sqrt(0.5).toFloat()
        floatArrayOf(1f, q, 0f, -q, -1f, -q, 0f, q).copyInto(dx, 1)
        floatArrayOf(0f, q, 1f, q, 0f, -q, -1f, -q).copyInto(dy, 1)
        for (i in 0 until STEPS) {
            dx[FIRST + i] = StrictMath.cos(i / SCALE).toFloat()
            dy[FIRST + i] = StrictMath.sin(i / SCALE).toFloat()
        }
    }

    fun x(code: Short): Float = dx[code.toInt() and 65535]
    fun y(code: Short): Float = dy[code.toInt() and 65535]

    fun encode(x: Float, y: Float): Short {
        if (y == 0f) return when { x > 0f -> 1; x < 0f -> 5; else -> 0 }
        if (x == 0f) return if (y > 0f) 3 else 7
        val ax = abs(x)
        val ay = abs(y)
        if (ax == ay) return if (x > 0f) {
            if (y > 0f) 2 else 8
        } else if (y > 0f) 4 else 6
        var a = if (ax > ay) angles[((ay / ax) * SLOPES + 0.5f).toInt()]
            else STEPS * 0.25f - angles[((ax / ay) * SLOPES + 0.5f).toInt()]
        if (x < 0f) a = STEPS * 0.5f - a
        if (y < 0f) a = STEPS - a
        val bin = (a + 0.5f).toInt()
        return (if (bin == STEPS) FIRST else bin + FIRST).toShort()
    }
}

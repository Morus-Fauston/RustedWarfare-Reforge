package com.rustedwarfare.reforge.core.navigation

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/** Local-frame sweep against the open strips and corner disks of a centred box.
 * Keep the strip and disk arithmetic in the same order as roundRectangleEntry.
 */
internal fun roundedBoxEntry(
    x: Double, y: Double, dx: Double, dy: Double, radius: Double, hx: Double, hy: Double, limit: Double,
): Double {
    val length = hypot(dx, dy)
    if (length == 0.0) return limit
    val vx = dx / length
    val vy = dy / length
    val ox = x - x.coerceIn(-hx, hx)
    val oy = y - y.coerceIn(-hy, hy)
    if (ox != 0.0 || oy != 0.0) {
        if (hypot(ox, oy) < radius && ox * vx + oy * vy >= 0.0) return limit
    } else {
        val nearest = minOf(x + hx, hx - x, y + hy, hy - y)
        if ((x + hx == nearest && vx <= 0.0) || (hx - x == nearest && vx >= 0.0) ||
            (y + hy == nearest && vy <= 0.0) || (hy - y == nearest && vy >= 0.0)
        ) return limit
    }
    if (radius == 0.0) return stripEntry(x, y, dx, dy, hx, hy, limit)
    var best = if (hx == 0.0 && hy == 0.0) limit else minOf(limit,
        stripEntry(x, y, dx, dy, hx + radius, hy, limit),
        stripEntry(x, y, dx, dy, hx, hy + radius, limit))
    for (i in 0..(if (hx == 0.0) 0 else 1)) {
        val tx = (if (i == 0) -hx else hx) - x
        for (j in 0..(if (hy == 0.0) 0 else 1)) {
            val ty = (if (j == 0) -hy else hy) - y
            val perpendicular = abs(tx * vy - ty * vx)
            if (perpendicular >= radius) continue
            val parallel = tx * vx + ty * vy
            val spread = sqrt((radius - perpendicular) * (radius + perpendicular))
            if (parallel + spread <= 0.0) continue
            best = minOf(best, (parallel - spread).coerceAtLeast(0.0) / length)
        }
    }
    return best
}

private fun stripEntry(
    x: Double, y: Double, dx: Double, dy: Double, hx: Double, hy: Double, limit: Double,
): Double {
    var enter = 0.0
    var leave = limit
    if (dx == 0.0) {
        if (x <= -hx || x >= hx) return limit
    } else {
        val a = (-hx - x) / dx
        val b = (hx - x) / dx
        enter = maxOf(enter, minOf(a, b))
        leave = minOf(leave, maxOf(a, b))
        if (enter >= leave) return limit
    }
    if (dy == 0.0) return if (y > -hy && y < hy) enter else limit
    val a = (-hy - y) / dy
    val b = (hy - y) / dy
    enter = maxOf(enter, minOf(a, b))
    leave = minOf(leave, maxOf(a, b))
    return if (enter < leave) enter else limit
}

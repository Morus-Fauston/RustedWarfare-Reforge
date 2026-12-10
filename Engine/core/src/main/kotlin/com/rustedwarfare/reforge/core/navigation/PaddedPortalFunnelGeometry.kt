package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import java.util.Collections
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan


internal fun PaddedPortalFunnel.tangentHeadingDeg(radialAngleRad: Double, ccwSign: Double): Double {
    val tx = -sin(radialAngleRad) * ccwSign
    val ty = cos(radialAngleRad) * ccwSign
    return ScreenPlane.normalize(Math.toDegrees(kotlin.math.atan2(tx, -ty)))
}

internal fun PaddedPortalFunnel.tightenVisibleChords(
    map: PlanningTerrain,
    hullGrid: HullTerrainGrid,
    halfWidth: Double,
    rPad: Double,
    requireContinuousTube: Boolean,
    scratch: PaddedPortalFunnel.Scratch,
    fCount: Int,
): Int {
    var write = 1
    var anchorIdx = 0
    while (anchorIdx < fCount - 1) {
        var best = anchorIdx + 1
        val ax = scratch.fx[anchorIdx]
        val ay = scratch.fy[anchorIdx]
        for (probe in fCount - 1 downTo anchorIdx + 2) {
            val px = scratch.fx[probe]
            val py = scratch.fy[probe]
            if (PlanningSegmentClearance.allows(map, Position(ax, ay), Position(px, py), halfWidth, rPad) &&
                (!requireContinuousTube || tubeClear(map, hullGrid, halfWidth, ax, ay, px, py))
            ) {
                best = probe
                break
            }
        }
        scratch.fx[write] = scratch.fx[best]
        scratch.fy[write] = scratch.fy[best]
        write++
        anchorIdx = best
    }
    return write
}

internal fun PaddedPortalFunnel.repairCornerGrazingSegments(
    map: PlanningTerrain,
    hullGrid: HullTerrainGrid,
    hull: HullRoute?,
    halfWidth: Double,
    scratch: PaddedPortalFunnel.Scratch,
    fCount: Int,
): Int {
    var anyGrazing = false
    for (k in 0 until fCount - 1) {
        if (!tubeClear(map, hullGrid, halfWidth, scratch.fx[k], scratch.fy[k], scratch.fx[k + 1], scratch.fy[k + 1])) {
            anyGrazing = true
            break
        }
    }
    if (!anyGrazing) return fCount
    scratch.ensureOut(fCount * 2 + 2)
    var wCount = 0
    scratch.outX[wCount] = scratch.fx[0]
    scratch.outY[wCount] = scratch.fy[0]
    wCount++
    for (k in 0 until fCount - 1) {
        val ax = scratch.outX[wCount - 1]
        val ay = scratch.outY[wCount - 1]
        val bx = scratch.fx[k + 1]
        val by = scratch.fy[k + 1]
        if (!tubeClear(map, hullGrid, halfWidth, ax, ay, bx, by)) {
            val m1Ok = poseClearAt(map, hullGrid, hull, halfWidth, bx, ay) &&
                tubeClear(map, hullGrid, halfWidth, ax, ay, bx, ay) &&
                tubeClear(map, hullGrid, halfWidth, bx, ay, bx, by)
            if (m1Ok) {
                scratch.ensureOut(wCount + 2)
                scratch.outX[wCount] = bx; scratch.outY[wCount] = ay; wCount++
            } else {
                val m2Ok = poseClearAt(map, hullGrid, hull, halfWidth, ax, by) &&
                    tubeClear(map, hullGrid, halfWidth, ax, ay, ax, by) &&
                    tubeClear(map, hullGrid, halfWidth, ax, by, bx, by)
                if (m2Ok) {
                    scratch.ensureOut(wCount + 2)
                    scratch.outX[wCount] = ax; scratch.outY[wCount] = by; wCount++
                }
            }
        }
        scratch.ensureOut(wCount + 1)
        scratch.outX[wCount] = bx
        scratch.outY[wCount] = by
        wCount++
    }
    scratch.ensureFunnel(wCount)
    for (i in 0 until wCount) {
        scratch.fx[i] = scratch.outX[i]
        scratch.fy[i] = scratch.outY[i]
    }
    return wCount
}

internal fun PaddedPortalFunnel.relaxInnerCornersForTurning(
    map: PlanningTerrain,
    hullGrid: HullTerrainGrid,
    hull: HullRoute?,
    halfWidth: Double,
    rPad: Double,
    minTurnRadius: Double,
    scratch: PaddedPortalFunnel.Scratch,
    fCount: Int,
) {
    if (minTurnRadius <= 1.0) return
    // Simultaneous outward-bisector corner unpin pass for steep (> 45°) multi-corner S/U channels:
    // pushing every tight corner away from its 90° reef vertex first prevents corner B from rejecting
    // relaxation solely because adjacent corner C has not been relaxed yet.
    val unpinPush = max(rPad * 1.15, halfWidth + 2.5)
    scratch.ensureOut(fCount)
    for (k in 0 until fCount) {
        scratch.outX[k] = scratch.fx[k]
        scratch.outY[k] = scratch.fy[k]
    }
    var anyUnpinned = false
    for (k in 1 until fCount - 1) {
        val ax = scratch.fx[k - 1]; val ay = scratch.fy[k - 1]
        val bx = scratch.fx[k]; val by = scratch.fy[k]
        val cx = scratch.fx[k + 1]; val cy = scratch.fy[k + 1]
        if (tubeClear(map, hullGrid, halfWidth, ax, ay, bx, by) &&
            tubeClear(map, hullGrid, halfWidth, bx, by, cx, cy)
        ) continue
        val l1 = hypot(bx - ax, by - ay)
        val l2 = hypot(cx - bx, cy - by)
        if (l1 <= 4.0 || l2 <= 4.0) continue
        val u1x = (bx - ax) / l1; val u1y = (by - ay) / l1
        val u2x = (cx - bx) / l2; val u2y = (cy - by) / l2
        val outBx = u1x - u2x
        val outBy = u1y - u2y
        val outLen = hypot(outBx, outBy)
        var nudged = false
        if (outLen > 0.08) {
            val ox = outBx / outLen
            val oy = outBy / outLen
            for (step in UNPIN_FRACTIONS) {
                val candX = bx + ox * unpinPush * step
                val candY = by + oy * unpinPush * step
                if (poseClearAt(map, hullGrid, hull, halfWidth, candX, candY)) {
                    scratch.outX[k] = candX
                    scratch.outY[k] = candY
                    anyUnpinned = true
                    nudged = true
                    break
                }
            }
        }
        if (!nudged) {
            val diagStep = halfWidth + 2.5
            for (dir in DIAG_NUDGE_DIRS) {
                val candX = bx + dir[0] * diagStep
                val candY = by + dir[1] * diagStep
                if (poseClearAt(map, hullGrid, hull, halfWidth, candX, candY) &&
                    tubeClear(map, hullGrid, halfWidth, scratch.outX[k - 1], scratch.outY[k - 1], candX, candY)
                ) {
                    scratch.outX[k] = candX
                    scratch.outY[k] = candY
                    anyUnpinned = true
                    break
                }
            }
        }
    }
    // Second pass: if any segment [out[k] -> out[k+1]] still grazes a 90° tile corner at > 45° slope,
    // nudge endpoint(s) into full 2D quadrant clearance `(±(halfWidth+2.5), ±(halfWidth+2.5))`
    for (k in 0 until fCount - 1) {
        if (tubeClear(map, hullGrid, halfWidth, scratch.outX[k], scratch.outY[k], scratch.outX[k + 1], scratch.outY[k + 1])) {
            continue
        }
        val diagStep = halfWidth + 3.0
        if (k in 1 until fCount - 1) {
            val bx = scratch.outX[k]; val by = scratch.outY[k]
            for (dir in DIAG_NUDGE_DIRS) {
                val cx = bx + dir[0] * diagStep
                val cy = by + dir[1] * diagStep
                if (poseClearAt(map, hullGrid, hull, halfWidth, cx, cy) &&
                    tubeClear(map, hullGrid, halfWidth, scratch.outX[k - 1], scratch.outY[k - 1], cx, cy) &&
                    tubeClear(map, hullGrid, halfWidth, cx, cy, scratch.outX[k + 1], scratch.outY[k + 1])
                ) {
                    scratch.outX[k] = cx; scratch.outY[k] = cy; anyUnpinned = true; break
                }
            }
        }
        if (!tubeClear(map, hullGrid, halfWidth, scratch.outX[k], scratch.outY[k], scratch.outX[k + 1], scratch.outY[k + 1]) &&
            (k + 1) in 1 until fCount - 1
        ) {
            val bx = scratch.outX[k + 1]; val by = scratch.outY[k + 1]
            for (dir in DIAG_NUDGE_DIRS) {
                val cx = bx + dir[0] * diagStep
                val cy = by + dir[1] * diagStep
                if (poseClearAt(map, hullGrid, hull, halfWidth, cx, cy) &&
                    tubeClear(map, hullGrid, halfWidth, scratch.outX[k], scratch.outY[k], cx, cy)
                ) {
                    scratch.outX[k + 1] = cx; scratch.outY[k + 1] = cy; anyUnpinned = true; break
                }
            }
        }
    }
    if (anyUnpinned) {
        // Commit simultaneously unpinned corners if they clear all chords (or commit per-corner improvements)
        var allClear = true
        for (k in 0 until fCount - 1) {
            if (!tubeClear(map, hullGrid, halfWidth, scratch.outX[k], scratch.outY[k], scratch.outX[k + 1], scratch.outY[k + 1])) {
                allClear = false
                break
            }
        }
        if (allClear) {
            for (k in 1 until fCount - 1) {
                scratch.fx[k] = scratch.outX[k]
                scratch.fy[k] = scratch.outY[k]
            }
        } else {
            for (k in 1 until fCount - 1) {
                val candX = scratch.outX[k]; val candY = scratch.outY[k]
                if (candX == scratch.fx[k] && candY == scratch.fy[k]) continue
                val prevOk = tubeClear(map, hullGrid, halfWidth, scratch.fx[k - 1], scratch.fy[k - 1], candX, candY)
                val nextOk = tubeClear(map, hullGrid, halfWidth, candX, candY, scratch.outX[k + 1], scratch.outY[k + 1]) ||
                    tubeClear(map, hullGrid, halfWidth, candX, candY, scratch.fx[k + 1], scratch.fy[k + 1])
                if (prevOk && nextOk) {
                    scratch.fx[k] = candX
                    scratch.fy[k] = candY
                }
            }
        }
    }

    val maxPush = min(minTurnRadius * 0.55, max(map.tileWidth, map.tileHeight) * 2.2)
    if (maxPush <= 2.0) return
    for (k in 1 until fCount - 1) {
        val ax = scratch.fx[k - 1]; val ay = scratch.fy[k - 1]
        val bx = scratch.fx[k]; val by = scratch.fy[k]
        val cx = scratch.fx[k + 1]; val cy = scratch.fy[k + 1]
        val l1 = hypot(bx - ax, by - ay)
        val l2 = hypot(cx - bx, cy - by)
        if (l1 <= 6.0 || l2 <= 6.0) continue
        val u1x = (bx - ax) / l1; val u1y = (by - ay) / l1
        val u2x = (cx - bx) / l2; val u2y = (cy - by) / l2
        // Outward bisector pointing away from the inner corner obstacle into the outer channel
        val outBx = u1x - u2x
        val outBy = u1y - u2y
        val outLen = hypot(outBx, outBy)
        if (outLen <= 0.2) continue
        val ox = outBx / outLen
        val oy = outBy / outLen
        for (step in RELAX_FRACTIONS) {
            val candX = bx + ox * maxPush * step
            val candY = by + oy * maxPush * step
            if (poseClearAt(map, hullGrid, hull, halfWidth, candX, candY) &&
                tubeClear(map, hullGrid, halfWidth, ax, ay, candX, candY) &&
                tubeClear(map, hullGrid, halfWidth, candX, candY, cx, cy)
            ) {
                scratch.fx[k] = candX
                scratch.fy[k] = candY
                break
            }
        }
    }
}

private val DIAG_NUDGE_DIRS = arrayOf(
    doubleArrayOf(-1.0, 1.0), doubleArrayOf(1.0, 1.0),
    doubleArrayOf(-1.0, -1.0), doubleArrayOf(1.0, -1.0),
    doubleArrayOf(-1.0, 0.0), doubleArrayOf(1.0, 0.0),
    doubleArrayOf(0.0, 1.0), doubleArrayOf(0.0, -1.0),
)
private val UNPIN_FRACTIONS = doubleArrayOf(1.2, 0.85, 0.55, 0.3)
private val RELAX_FRACTIONS = doubleArrayOf(1.0, 0.6, 0.3)

internal fun PaddedPortalFunnel.poseClearAt(
    map: PlanningTerrain,
    hullGrid: HullTerrainGrid,
    hull: HullRoute?,
    halfWidth: Double,
    x: Double,
    y: Double,
): Boolean {
    val w = map.widthTiles * map.tileWidth.toDouble()
    val h = map.heightTiles * map.tileHeight.toDouble()
    val margin = halfWidth + 1.0
    if (x < margin || y < margin || x > w - margin || y > h - margin) return false
    val c = (x / map.tileWidth).toInt().coerceIn(0, map.widthTiles - 1)
    val r = (y / map.tileHeight).toInt().coerceIn(0, map.heightTiles - 1)
    if (map.isBlocked(c, r)) return false
    val probeCircle = MovementCollisionShape.Circle(halfWidth + 0.5)
    return UnitContact.poseFits(probeCircle, Position(x, y), 0.0, hullGrid)
}

internal fun PaddedPortalFunnel.tubeClear(
    map: PlanningTerrain,
    hullGrid: HullTerrainGrid,
    halfWidth: Double,
    ax: Double,
    ay: Double,
    bx: Double,
    by: Double,
): Boolean {
    val from = Position(ax, ay)
    val to = Position(bx, by)
    if (from == to) return true
    val tubeR = halfWidth.coerceAtLeast(0.5)
    if (!PlanningSegmentClearance.allows(map, from, to, tubeR, tubeR)) return false
    val disk = CircularTerrain(tubeR, tubeR)
    return disk.contains(hullGrid, from) && disk.resolve(hullGrid, from, to) == to
}

internal fun PaddedPortalFunnel.openSpanHorizontal(map: PlanningTerrain, col: Int, row: Int): Int {
    var lo = col
    while (lo > max(0, col - 5) && !map.isBlocked(lo - 1, row)) lo--
    var hi = col
    while (hi < min(map.widthTiles - 1, col + 5) && !map.isBlocked(hi + 1, row)) hi++
    return hi - lo + 1
}

internal fun PaddedPortalFunnel.openSpanVertical(map: PlanningTerrain, col: Int, row: Int): Int {
    var lo = row
    while (lo > max(0, row - 5) && !map.isBlocked(col, lo - 1)) lo--
    var hi = row
    while (hi < min(map.heightTiles - 1, row + 5) && !map.isBlocked(col, hi + 1)) hi++
    return hi - lo + 1
}

internal fun PaddedPortalFunnel.boundaryPadVertical(
    map: PlanningTerrain,
    c1: Int,
    c2: Int,
    adjRow: Int,
    heightTiles: Int,
    rPad: Double,
): Double {
    if (adjRow < 0 || adjRow >= heightTiles) return rPad
    val b1 = map.isBlocked(c1, adjRow)
    val b2 = map.isBlocked(c2, adjRow)
    return when {
        b1 && b2 -> rPad
        b1 || b2 -> rPad * SQRT2
        else -> 0.0
    }
}

internal fun PaddedPortalFunnel.boundaryPadHorizontal(
    map: PlanningTerrain,
    adjCol: Int,
    r1: Int,
    r2: Int,
    widthTiles: Int,
    rPad: Double,
): Double {
    if (adjCol < 0 || adjCol >= widthTiles) return rPad
    val b1 = map.isBlocked(adjCol, r1)
    val b2 = map.isBlocked(adjCol, r2)
    return when {
        b1 && b2 -> rPad
        b1 || b2 -> rPad * SQRT2
        else -> 0.0
    }
}

internal fun PaddedPortalFunnel.shrinkIntervalInto(
    scratch: PaddedPortalFunnel.Scratch,
    low: Double,
    high: Double,
    padLow: Double,
    padHigh: Double,
    halfWidth: Double,
) {
    val span = high - low
    val totalPad = padLow + padHigh
    if (totalPad <= 0.0) {
        scratch.shrunkLo = low
        scratch.shrunkHi = high
        return
    }
    if (span <= totalPad) {
        val weight = if (padLow == padHigh) 0.5 else (padLow / totalPad).coerceIn(0.15, 0.85)
        val rawCollapsed = low + span * weight
        val hardMargin = min(halfWidth, span * 0.5)
        val minLegal = if (padLow > 0.0) low + hardMargin else low
        val maxLegal = if (padHigh > 0.0) high - hardMargin else high
        val collapsed = if (minLegal <= maxLegal) {
            rawCollapsed.coerceIn(minLegal, maxLegal)
        } else {
            low + span * 0.5
        }
        scratch.shrunkLo = collapsed
        scratch.shrunkHi = collapsed
        return
    }
    scratch.shrunkLo = low + padLow
    scratch.shrunkHi = high - padHigh
}

internal fun PaddedPortalFunnel.triArea2(
    ax: Double,
    ay: Double,
    bx: Double,
    by: Double,
    cx: Double,
    cy: Double,
): Double = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)

internal fun PaddedPortalFunnel.ptEq(x1: Double, y1: Double, x2: Double, y2: Double): Boolean =
    abs(x1 - x2) <= 1e-6 && abs(y1 - y2) <= 1e-6

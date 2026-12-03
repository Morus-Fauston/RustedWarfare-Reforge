package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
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

/**
 * Zero-allocation padded-portal extraction, single-pass O(K) Simple Stupid Funnel Algorithm (SSFA),
 * and `R_min` corner-arc filleting over a 4-connected [PrimitiveGridFrontier] corridor
 * (ADR-018 / SPEC §4.3.1–4.3.2 / ENG-P020-003).
 *
 * Design invariants:
 * 1. Reuses thread-local primitive `IntArray` / `DoubleArray` buffers during portal extraction,
 *    funnel tightening, and corner filleting — zero intermediate heap allocations on the hot path;
 * 2. Expands each grid transition edge up to the actual blocked corridor walls (bounded by
 *    [MAX_PORTAL_HALF_SPAN_TILES]) and shrinks blocked/border ends inward by
 *    `r_pad = width / 2 + SAFE_EPS` (`sqrt(2) * r_pad` at 90° convex corners so 45° diagonal chords
 *    clear sharp reef corners by exact `r_pad`), collapsing safely inside `[low, high]` (to midpoint
 *    when `padLow == padHigh`) whenever a bottleneck is narrower than `2 * r_pad`;
 * 3. Applies `d_lead = R_min * tan(alpha / 2)` corner filleting for `canTurnInPlace == false` units,
 *    verifying every arc chord against [HullTerrainGrid] so fillet points never step outside
 *    corridor clearance.
 */
internal object PaddedPortalFunnel {
    private const val MAX_PORTAL_HALF_SPAN_TILES = 32
    private const val SAFE_EPS = 1.6
    private const val SQRT2 = 1.4142135623730951

    private class Scratch {
        var cells: IntArray = IntArray(256)
        var lx: DoubleArray = DoubleArray(256)
        var ly: DoubleArray = DoubleArray(256)
        var rx: DoubleArray = DoubleArray(256)
        var ry: DoubleArray = DoubleArray(256)
        var fx: DoubleArray = DoubleArray(128)
        var fy: DoubleArray = DoubleArray(128)
        var outX: DoubleArray = DoubleArray(192)
        var outY: DoubleArray = DoubleArray(192)
        var outSharpCorner: BooleanArray = BooleanArray(192)
        var shrunkLo: Double = 0.0
        var shrunkHi: Double = 0.0

        fun ensureCells(cap: Int) {
            if (cap <= cells.size) return
            var n = cells.size
            while (n < cap) n = n shl 1
            cells = IntArray(n)
        }

        fun ensurePortals(cap: Int) {
            if (cap <= lx.size) return
            var n = lx.size
            while (n < cap) n = n shl 1
            lx = DoubleArray(n)
            ly = DoubleArray(n)
            rx = DoubleArray(n)
            ry = DoubleArray(n)
        }

        fun ensureFunnel(cap: Int) {
            if (cap <= fx.size) return
            var n = fx.size
            while (n < cap) n = n shl 1
            fx = fx.copyOf(n)
            fy = fy.copyOf(n)
        }

        fun ensureOut(cap: Int) {
            if (cap <= outX.size) return
            var n = outX.size
            while (n < cap) n = n shl 1
            outX = outX.copyOf(n)
            outY = outY.copyOf(n)
            outSharpCorner = outSharpCorner.copyOf(n)
        }
    }

    private val scratchLocal: ThreadLocal<Scratch> = ThreadLocal.withInitial { Scratch() }

    /**
     * Checks in O(1) whether cell `(col, row)` belongs to a corridor wide enough for transverse
     * half-width [halfWidth] (`width + 2 * eps`), while always permitting the unit's own start/goal
     * cells when their continuous poses already fit.
     */
    fun allowsCorridorCell(
        map: PlanningTerrain,
        col: Int,
        row: Int,
        halfWidth: Double,
        preferWideCorridor: Boolean,
    ): Boolean {
        if (map.isBlocked(col, row)) return false
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val minTile = min(tw, th)
        val rings = map.clearanceRings(col, row)
        if (rings <= 0) return false
        if (preferWideCorridor) {
            return rings >= 2
        }
        val reqWidth = 2.0 * halfWidth + 0.25
        if (reqWidth <= minTile) return true
        val diagReqWidth = 2.0 * (halfWidth + SAFE_EPS)
        if (rings >= 2 && min((2 * rings - 1) * minTile, SQRT2 * (2 * rings - 2) * minTile) >= diagReqWidth) return true
        // Measure contiguous passable span horizontally & vertically (bounded to required span in tiles)
        val maxHalfSpan = max(3, kotlin.math.ceil(reqWidth / minTile).toInt())
        val w = map.widthTiles
        val h = map.heightTiles
        var cLo = col
        while (cLo > max(0, col - maxHalfSpan) && !map.isBlocked(cLo - 1, row)) cLo--
        var cHi = col
        while (cHi < min(w - 1, col + maxHalfSpan) && !map.isBlocked(cHi + 1, row)) cHi++
        val spanX = (cHi - cLo + 1) * tw

        var rLo = row
        while (rLo > max(0, row - maxHalfSpan) && !map.isBlocked(col, rLo - 1)) rLo--
        var rHi = row
        while (rHi < min(h - 1, row + maxHalfSpan) && !map.isBlocked(col, rHi + 1)) rHi++
        val spanY = (rHi - rLo + 1) * th
        // At least one orthogonal cross-section must fit `reqWidth`
        if (max(spanX, spanY) < reqWidth) return false
        // Also reject strict opposite-quadrant diagonal staggered-building pinches using full convex-corner
        // padded clearance (`2 * (halfWidth + SAFE_EPS)`), without rejecting straight 1-tile ship canals
        // or single-sided 90° outer L-bend walls.
        return !hasDiagonalPinch(map, col, row, diagReqWidth, tw, th)
    }

    private fun hasDiagonalPinch(
        map: PlanningTerrain,
        col: Int,
        row: Int,
        reqWidth: Double,
        tw: Double,
        th: Double,
    ): Boolean {
        val minTile = min(tw, th)
        val diagR = kotlin.math.ceil(reqWidth / minTile).toInt().coerceIn(1, 3)
        val reqSq = reqWidth * reqWidth
        val w = map.widthTiles
        val h = map.heightTiles
        val cMin = max(0, col - diagR)
        val cMax = min(w - 1, col + diagR)
        val rMin = max(0, row - diagR)
        val rMax = min(h - 1, row + diagR)

        // Check strict NW (`c1 < col, r1 < row`) vs strict SE (`c2 > col, r2 > row`) corner-to-corner bottleneck
        for (r1 in rMin until row) {
            for (c1 in cMin until col) {
                if (!map.isBlocked(c1, r1)) continue
                for (r2 in (row + 1)..rMax) {
                    val dy = max(0, r2 - r1 - 1) * th
                    val dySq = dy * dy
                    if (dySq >= reqSq) continue
                    for (c2 in (col + 1)..cMax) {
                        if (!map.isBlocked(c2, r2)) continue
                        val dx = max(0, c2 - c1 - 1) * tw
                        if (dx * dx + dySq < reqSq) return true
                    }
                }
            }
        }

        // Check strict NE (`c1 > col, r1 < row`) vs strict SW (`c2 < col, r2 > row`) corner-to-corner bottleneck
        for (r1 in rMin until row) {
            for (c1 in (col + 1)..cMax) {
                if (!map.isBlocked(c1, r1)) continue
                for (r2 in (row + 1)..rMax) {
                    val dy = max(0, r2 - r1 - 1) * th
                    val dySq = dy * dy
                    if (dySq >= reqSq) continue
                    for (c2 in cMin until col) {
                        if (!map.isBlocked(c2, r2)) continue
                        val dx = max(0, c1 - c2 - 1) * tw
                        if (dx * dx + dySq < reqSq) return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Reconstructs the 4-connected corridor from [pf], extracts half-width shrunk portals, runs
     * single-pass O(K) funnel straightening, applies `R_min` corner filleting when `!canTurnInPlace`,
     * and verifies continuous hull-terrain legality.
     *
     * Returns `null` ONLY if a `canTurnInPlace == true` maneuver capsule encounters an in-place
     * rotation / perpendicular-keyhole constraint requiring discrete pose-search fallback.
     */
    fun buildRoute(
        map: PlanningTerrain,
        hullGrid: HullTerrainGrid,
        pf: PrimitiveGridFrontier,
        goalState: Int,
        startState: Int,
        startCol: Int,
        startRow: Int,
        start: Position,
        target: Position,
        hull: HullRoute?,
        fallbackRadius: Double,
    ): List<Position>? {
        val scratch = scratchLocal.get()
        val w = map.widthTiles
        val h = map.heightTiles
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()

        // 1. Reconstruct cell chain `[startCell .. goalCell]` into primitive IntArray
        var count = 0
        var cur = goalState
        while (true) {
            scratch.ensureCells(count + 2)
            val c = pf.colOf(cur, startCol)
            val r = pf.rowOf(cur, startRow)
            val packed = r * w + c
            if (count == 0 || scratch.cells[count - 1] != packed) {
                scratch.cells[count++] = packed
            }
            if (cur == startState) break
            val parent = pf.parentOf(cur)
            if (parent < 0) return null
            cur = parent
        }
        val startPacked = startRow * w + startCol
        if (count == 0 || scratch.cells[count - 1] != startPacked) {
            scratch.ensureCells(count + 1)
            scratch.cells[count++] = startPacked
        }
        // Reverse `cells[0 .. count-1]` in place so index 0 is startCell and count-1 is goalCell
        var lo = 0
        var hi = count - 1
        while (lo < hi) {
            val tmp = scratch.cells[lo]
            scratch.cells[lo] = scratch.cells[hi]
            scratch.cells[hi] = tmp
            lo++
            hi--
        }

        val halfWidth = when (hull) {
            is RectangularDeparture -> min(hull.shape.length, hull.shape.width) * 0.5
            is HullRoute.Circle -> hull.radius
            null -> fallbackRadius
        }
        val rPad = halfWidth + SAFE_EPS
        val canTurnInPlace = when (hull) {
            is RectangularDeparture -> hull.canTurnInPlace
            is HullRoute.Circle -> hull.canTurnInPlace
            null -> true
        }
        val minTurnRadius = when (hull) {
            is RectangularDeparture -> hull.minimumTurnRadius
            is HullRoute.Circle -> hull.minimumTurnRadius
            null -> 0.0
        }

        // 2. Extract padded portals along each 4-connected cell transition, ending with `(target, target)`
        val portalCount = count // (count - 1) cell-to-cell transitions + 1 terminal target portal
        scratch.ensurePortals(portalCount + 1)
        var pCount = 0
        for (i in 0 until count - 1) {
            val cellA = scratch.cells[i]
            val cellB = scratch.cells[i + 1]
            val c1 = cellA % w
            val r1 = cellA / w
            val c2 = cellB % w
            val r2 = cellB / w
            val dc = c2 - c1
            val dr = r2 - r1
            if (dc != 0 && dr == 0) {
                // Vertical grid line at `edgeX`
                val edgeX = max(c1, c2) * tw
                var rTop = r1
                val minR = max(0, r1 - MAX_PORTAL_HALF_SPAN_TILES)
                while (rTop > minR && !map.isBlocked(c1, rTop - 1) && !map.isBlocked(c2, rTop - 1)) {
                    rTop--
                }
                var rBot = r1
                val maxR = min(h - 1, r1 + MAX_PORTAL_HALF_SPAN_TILES)
                while (rBot < maxR && !map.isBlocked(c1, rBot + 1) && !map.isBlocked(c2, rBot + 1)) {
                    rBot++
                }
                val rawTopY = rTop * th
                val rawBotY = (rBot + 1) * th
                val topPad = boundaryPadVertical(map, c1, c2, rTop - 1, h, rPad)
                val botPad = boundaryPadVertical(map, c1, c2, rBot + 1, h, rPad)
                shrinkIntervalInto(scratch, rawTopY, rawBotY, topPad, botPad, halfWidth)
                val yTopPadded = scratch.shrunkLo
                val yBotPadded = scratch.shrunkHi
                if (dc > 0) {
                    // Moving East (+X): Left is Top (-Y), Right is Bottom (+Y)
                    scratch.lx[pCount] = edgeX; scratch.ly[pCount] = yTopPadded
                    scratch.rx[pCount] = edgeX; scratch.ry[pCount] = yBotPadded
                } else {
                    // Moving West (-X): Left is Bottom (+Y), Right is Top (-Y)
                    scratch.lx[pCount] = edgeX; scratch.ly[pCount] = yBotPadded
                    scratch.rx[pCount] = edgeX; scratch.ry[pCount] = yTopPadded
                }
                pCount++
            } else if (dr != 0 && dc == 0) {
                // Horizontal grid line at `edgeY`
                val edgeY = max(r1, r2) * th
                var cLeft = c1
                val minC = max(0, c1 - MAX_PORTAL_HALF_SPAN_TILES)
                while (cLeft > minC && !map.isBlocked(cLeft - 1, r1) && !map.isBlocked(cLeft - 1, r2)) {
                    cLeft--
                }
                var cRight = c1
                val maxC = min(w - 1, c1 + MAX_PORTAL_HALF_SPAN_TILES)
                while (cRight < maxC && !map.isBlocked(cRight + 1, r1) && !map.isBlocked(cRight + 1, r2)) {
                    cRight++
                }
                val rawLeftX = cLeft * tw
                val rawRightX = (cRight + 1) * tw
                val leftPad = boundaryPadHorizontal(map, cLeft - 1, r1, r2, w, rPad)
                val rightPad = boundaryPadHorizontal(map, cRight + 1, r1, r2, w, rPad)
                shrinkIntervalInto(scratch, rawLeftX, rawRightX, leftPad, rightPad, halfWidth)
                val xLeftPadded = scratch.shrunkLo
                val xRightPadded = scratch.shrunkHi
                if (dr > 0) {
                    // Moving South (+Y): Left is Right (+X), Right is Left (-X)
                    scratch.lx[pCount] = xRightPadded; scratch.ly[pCount] = edgeY
                    scratch.rx[pCount] = xLeftPadded; scratch.ry[pCount] = edgeY
                } else {
                    // Moving North (-Y): Left is Left (-X), Right is Right (+X)
                    scratch.lx[pCount] = xLeftPadded; scratch.ly[pCount] = edgeY
                    scratch.rx[pCount] = xRightPadded; scratch.ry[pCount] = edgeY
                }
                pCount++
            }
        }
        // Terminal degenerate portal at exact `target`
        scratch.lx[pCount] = target.x; scratch.ly[pCount] = target.y
        scratch.rx[pCount] = target.x; scratch.ry[pCount] = target.y
        pCount++

        // 3. Single-pass O(K) Simple Stupid Funnel Algorithm (SSFA)
        var fCount = 0
        fun pushFunnelPt(x: Double, y: Double) {
            if (fCount > 0 && hypot(x - scratch.fx[fCount - 1], y - scratch.fy[fCount - 1]) <= 0.25) return
            scratch.ensureFunnel(fCount + 1)
            scratch.fx[fCount] = x
            scratch.fy[fCount] = y
            fCount++
        }
        pushFunnelPt(start.x, start.y)

        var apexX = start.x
        var apexY = start.y
        var leftX = start.x
        var leftY = start.y
        var rightX = start.x
        var rightY = start.y
        var apexIdx = -1
        var leftIdx = -1
        var rightIdx = -1

        var i = 0
        while (i < pCount) {
            val nLx = scratch.lx[i]
            val nLy = scratch.ly[i]
            val nRx = scratch.rx[i]
            val nRy = scratch.ry[i]

            // Tighten right side
            if (triArea2(apexX, apexY, rightX, rightY, nRx, nRy) <= 0.0) {
                if (ptEq(apexX, apexY, leftX, leftY) || triArea2(apexX, apexY, leftX, leftY, nRx, nRy) > 0.0) {
                    rightX = nRx; rightY = nRy
                    rightIdx = i
                } else {
                    // Right crossed over Left -> emit Left as new apex
                    pushFunnelPt(leftX, leftY)
                    apexX = leftX; apexY = leftY
                    apexIdx = leftIdx
                    leftX = apexX; leftY = apexY
                    rightX = apexX; rightY = apexY
                    leftIdx = apexIdx
                    rightIdx = apexIdx
                    i = apexIdx + 1
                    continue
                }
            }

            // Tighten left side
            if (triArea2(apexX, apexY, leftX, leftY, nLx, nLy) >= 0.0) {
                if (ptEq(apexX, apexY, rightX, rightY) || triArea2(apexX, apexY, rightX, rightY, nLx, nLy) < 0.0) {
                    leftX = nLx; leftY = nLy
                    leftIdx = i
                } else {
                    // Left crossed over Right -> emit Right as new apex
                    pushFunnelPt(rightX, rightY)
                    apexX = rightX; apexY = rightY
                    apexIdx = rightIdx
                    leftX = apexX; leftY = apexY
                    rightX = apexX; rightY = apexY
                    leftIdx = apexIdx
                    rightIdx = apexIdx
                    i = apexIdx + 1
                    continue
                }
            }
            i++
        }
        pushFunnelPt(target.x, target.y)
        if (fCount == 1 && (start.x != target.x || start.y != target.y)) {
            scratch.ensureFunnel(2)
            scratch.fx[1] = target.x
            scratch.fy[1] = target.y
            fCount = 2
        }

        // 4. Collapse any open-water chord vertex (> MAX_PORTAL_HALF_SPAN_TILES) that already clears all
        // obstacles by full `rPad`, then push tight inner corners into available outer channel clearance
        // and apply `d_lead = R_min * tan(alpha / 2)` circular arc filleting for `!canTurnInPlace`.
        if (fCount >= 3) {
            fCount = tightenVisibleChords(map, hullGrid, halfWidth, rPad, !canTurnInPlace, scratch, fCount)
        }
        if (fCount >= 3 && halfWidth > 0.5) {
            relaxInnerCornersForTurning(map, hullGrid, hull, halfWidth, rPad, if (!canTurnInPlace) minTurnRadius else 0.0, scratch, fCount)
        }
        if (!canTurnInPlace && fCount >= 2 && halfWidth > 0.5) {
            fCount = repairCornerGrazingSegments(map, hullGrid, hull, halfWidth, scratch, fCount)
        }

        var outCount = 0
        fun emitOut(x: Double, y: Double, sharpCorner: Boolean = false) {
            if (outCount > 0 && hypot(x - scratch.outX[outCount - 1], y - scratch.outY[outCount - 1]) <= 0.5) {
                if (sharpCorner) scratch.outSharpCorner[outCount - 1] = true
                return
            }
            scratch.ensureOut(outCount + 1)
            scratch.outX[outCount] = x
            scratch.outY[outCount] = y
            scratch.outSharpCorner[outCount] = sharpCorner
            outCount++
        }

        if (!canTurnInPlace && minTurnRadius > 1.0 && fCount >= 3) {
            emitOut(scratch.fx[0], scratch.fy[0])
            for (k in 1 until fCount - 1) {
                val ax = scratch.outX[outCount - 1]
                val ay = scratch.outY[outCount - 1]
                val bx = scratch.fx[k]
                val by = scratch.fy[k]
                val cx = scratch.fx[k + 1]
                val cy = scratch.fy[k + 1]
                val d1x = bx - ax
                val d1y = by - ay
                val len1 = hypot(d1x, d1y)
                val d2x = cx - bx
                val d2y = cy - by
                val len2 = hypot(d2x, d2y)
                if (len1 <= 4.0 || len2 <= 4.0) {
                    emitOut(bx, by)
                    continue
                }
                val u1x = d1x / len1
                val u1y = d1y / len1
                val u2x = d2x / len2
                val u2y = d2y / len2
                val dot = (u1x * u2x + u1y * u2y).coerceIn(-1.0, 1.0)
                val alpha = acos(dot)
                if (alpha <= 0.14) {
                    emitOut(bx, by)
                    continue
                }
                val clampedAlpha = min(alpha, 2.60)
                val rawLead = minTurnRadius * tan(clampedAlpha * 0.5)
                val maxLead = min(len1 * 0.46, len2 * 0.46)
                val baseLead = min(rawLead, maxLead)
                if (baseLead <= 3.0) {
                    emitOut(bx, by, sharpCorner = true)
                    continue
                }
                val bisX = u2x - u1x
                val bisY = u2y - u1y
                val bisLen = hypot(bisX, bisY)
                var appliedFillet = false
                if (bisLen > 1e-6) {
                    val nx = bisX / bisLen
                    val ny = bisY / bisLen
                    // Pass 1: full tangent-pose clearance (guarantees zero bow swing-out scrape in U-bays / S-bends)
                    // Pass 2: transverse tube clearance fallback when channel is narrower than `2 * R_min` (hands off to 002 K-Turn)
                    for (pass in 0..1) {
                        if (appliedFillet) break
                        val scales = if (pass == 0) FILLET_SCALES else TIGHT_FILLET_SCALES
                        val checkTangentPose = pass == 0 && hull is RectangularDeparture
                        for (scale in scales) {
                            val dLead = baseLead * scale
                            if (dLead <= 2.5) break
                            val inX = bx - u1x * dLead
                            val inY = by - u1y * dLead
                            val outPtX = bx + u2x * dLead
                            val outPtY = by + u2y * dLead
                            val halfAlpha = (alpha * 0.5).coerceAtMost(Math.PI * 0.495)
                            val effR = dLead / tan(halfAlpha).coerceAtLeast(1e-4)
                            val centerDist = effR / cos(halfAlpha).coerceAtLeast(0.02)
                            val cxArc = bx + nx * centerDist
                            val cyArc = by + ny * centerDist
                            val rInX = inX - cxArc
                            val rInY = inY - cyArc
                            val startAng = kotlin.math.atan2(rInY, rInX)
                            val rOutX = outPtX - cxArc
                            val rOutY = outPtY - cyArc
                            val endAng = kotlin.math.atan2(rOutY, rOutX)
                            var sweepAng = endAng - startAng
                            while (sweepAng > Math.PI) sweepAng -= 2.0 * Math.PI
                            while (sweepAng < -Math.PI) sweepAng += 2.0 * Math.PI
                            val ccwSign = if (sweepAng >= 0.0) 1.0 else -1.0

                            if (alpha > 1.25) {
                                val a1 = startAng + sweepAng / 3.0
                                val a2 = startAng + sweepAng * (2.0 / 3.0)
                                val m1x = cxArc + cos(a1) * effR
                                val m1y = cyArc + sin(a1) * effR
                                val m2x = cxArc + cos(a2) * effR
                                val m2y = cyArc + sin(a2) * effR
                                val tanOk = if (checkTangentPose) {
                                    val rectShape = hull.shape
                                    val h1 = tangentHeadingDeg(a1, ccwSign)
                                    val h2 = tangentHeadingDeg(a2, ccwSign)
                                    UnitContact.poseFits(rectShape, Position(m1x, m1y), h1, hullGrid) &&
                                        UnitContact.poseFits(rectShape, Position(m2x, m2y), h2, hullGrid)
                                } else true
                                if (tanOk &&
                                    tubeClear(map, hullGrid, halfWidth, ax, ay, inX, inY) &&
                                    tubeClear(map, hullGrid, halfWidth, inX, inY, m1x, m1y) &&
                                    tubeClear(map, hullGrid, halfWidth, m1x, m1y, m2x, m2y) &&
                                    tubeClear(map, hullGrid, halfWidth, m2x, m2y, outPtX, outPtY)
                                ) {
                                    emitOut(inX, inY)
                                    emitOut(m1x, m1y)
                                    emitOut(m2x, m2y)
                                    emitOut(outPtX, outPtY)
                                    appliedFillet = true
                                    break
                                }
                            } else {
                                val aMid = startAng + sweepAng * 0.5
                                val mx = cxArc + cos(aMid) * effR
                                val my = cyArc + sin(aMid) * effR
                                val tanOk = if (checkTangentPose) {
                                    val rectShape = hull.shape
                                    val hMid = tangentHeadingDeg(aMid, ccwSign)
                                    UnitContact.poseFits(rectShape, Position(mx, my), hMid, hullGrid)
                                } else true
                                if (tanOk &&
                                    tubeClear(map, hullGrid, halfWidth, ax, ay, inX, inY) &&
                                    tubeClear(map, hullGrid, halfWidth, inX, inY, mx, my) &&
                                    tubeClear(map, hullGrid, halfWidth, mx, my, outPtX, outPtY)
                                ) {
                                    emitOut(inX, inY)
                                    emitOut(mx, my)
                                    emitOut(outPtX, outPtY)
                                    appliedFillet = true
                                    break
                                }
                            }
                        }
                    }
                }
                if (!appliedFillet) {
                    emitOut(bx, by, sharpCorner = true)
                }
            }
            emitOut(scratch.fx[fCount - 1], scratch.fy[fCount - 1])
        } else {
            for (k in 0 until fCount) {
                emitOut(scratch.fx[k], scratch.fy[k])
            }
        }

        // 5. Verify continuous hull legality across every emitted segment `[out_0 -> out_1 -> ... -> out_{n-1}]`
        if (hull is RectangularDeparture && hull.canTurnInPlace && hull.maneuver) {
            var curHeading = hull.heading
            for (k in 0 until outCount - 1) {
                val fromPt = Position(scratch.outX[k], scratch.outY[k])
                val toPt = Position(scratch.outX[k + 1], scratch.outY[k + 1])
                if (fromPt == toPt) continue
                val nextH = hull.arrival(hullGrid, fromPt, toPt, curHeading) ?: return null
                curHeading = nextH
            }
            // For `canTurnInPlace == true` maneuver hulls entering a narrow terminal bay (`clearanceRings == 1`),
            // ensure final leg aligns with the bay axis when required by pose constraints.
            if (outCount >= 2) {
                val goalC = (target.x / tw).toInt().coerceIn(0, w - 1)
                val goalR = (target.y / th).toInt().coerceIn(0, h - 1)
                if (map.clearanceRings(goalC, goalR) == 1 && hull.shape.length > min(tw, th) * 2.0) {
                    val prevX = scratch.outX[outCount - 2]
                    val prevY = scratch.outY[outCount - 2]
                    val dx = abs(target.x - prevX)
                    val dy = abs(target.y - prevY)
                    if (dx > 2.5 && dy > 2.5) {
                        val spanH = openSpanHorizontal(map, goalC, goalR) * tw
                        val spanV = openSpanVertical(map, goalC, goalR) * th
                        if (min(spanH, spanV) <= min(tw, th) * 2.5 && max(spanH, spanV) > min(spanH, spanV) * 1.5) {
                            return null
                        }
                    }
                }
            }
        } else {
            val isWideNonInPlaceCapsule = hull is RectangularDeparture &&
                !hull.canTurnInPlace &&
                hull.shape.capRadius > min(tw, th) * 0.5
            for (k in 0 until outCount - 1) {
                val ax = scratch.outX[k]
                val ay = scratch.outY[k]
                val bx = scratch.outX[k + 1]
                val by = scratch.outY[k + 1]
                if (!tubeClear(map, hullGrid, halfWidth, ax, ay, bx, by)) {
                    return null
                }
                if (isWideNonInPlaceCapsule) {
                    val segLen = hypot(bx - ax, by - ay)
                    if (segLen > 0.5) {
                        val fromPt = Position(ax, ay)
                        val toPt = Position(bx, by)
                        val segHeading = ScreenPlane.desired(fromPt, toPt)
                        val rect = RectangularTerrain(hull.shape, segHeading)
                        if (!rect.contains(hullGrid, toPt) || !UnitContact.poseFits(hull.shape, toPt, segHeading, hullGrid)) {
                            return null
                        }
                        if (k > 0) {
                            if (!rect.contains(hullGrid, fromPt) ||
                                !UnitContact.poseFits(hull.shape, fromPt, segHeading, hullGrid) ||
                                rect.resolve(hullGrid, fromPt, toPt) != toPt
                            ) {
                                return null
                            }
                        } else if (rect.contains(hullGrid, fromPt) && UnitContact.poseFits(hull.shape, fromPt, segHeading, hullGrid)) {
                            if (rect.resolve(hullGrid, fromPt, toPt) != toPt) {
                                return null
                            }
                        }
                    }
                }
            }
            if (isWideNonInPlaceCapsule) {
                for (k in 1 until outCount - 1) {
                    if (!scratch.outSharpCorner[k]) continue
                    val prevPt = Position(scratch.outX[k - 1], scratch.outY[k - 1])
                    val cornerPt = Position(scratch.outX[k], scratch.outY[k])
                    val nextPt = Position(scratch.outX[k + 1], scratch.outY[k + 1])
                    if (hypot(cornerPt.x - prevPt.x, cornerPt.y - prevPt.y) <= 0.5 ||
                        hypot(nextPt.x - cornerPt.x, nextPt.y - cornerPt.y) <= 0.5
                    ) continue
                    val h1 = ScreenPlane.desired(prevPt, cornerPt)
                    val h2 = ScreenPlane.desired(cornerPt, nextPt)
                    val diff = ScreenPlane.difference(h2, h1)
                    if (abs(diff) > 22.0) {
                        val h25 = ScreenPlane.normalize(h1 + diff * 0.25)
                        val h50 = ScreenPlane.normalize(h1 + diff * 0.50)
                        val h75 = ScreenPlane.normalize(h1 + diff * 0.75)
                        if (!UnitContact.poseFits(hull.shape, cornerPt, h25, hullGrid) ||
                            !UnitContact.poseFits(hull.shape, cornerPt, h50, hullGrid) ||
                            !UnitContact.poseFits(hull.shape, cornerPt, h75, hullGrid)
                        ) {
                            return null
                        }
                    }
                }
            }
        }

        // Convert `out[1 .. outCount-1]` (excluding `start` at index 0) to compact immutable waypoint list
        val routeSize = (outCount - 1).coerceAtLeast(1)
        val result = ArrayList<Position>(routeSize)
        if (outCount <= 1) {
            result.add(target)
        } else {
            for (k in 1 until outCount) {
                result.add(Position(scratch.outX[k], scratch.outY[k]))
            }
        }
        return Collections.unmodifiableList(result)
    }

    private val FILLET_SCALES = doubleArrayOf(1.0, 0.65, 0.35)
    private val TIGHT_FILLET_SCALES = doubleArrayOf(0.45, 0.25)

    private fun tangentHeadingDeg(radialAngleRad: Double, ccwSign: Double): Double {
        val tx = -sin(radialAngleRad) * ccwSign
        val ty = cos(radialAngleRad) * ccwSign
        return ScreenPlane.normalize(Math.toDegrees(kotlin.math.atan2(tx, -ty)))
    }

    private fun tightenVisibleChords(
        map: PlanningTerrain,
        hullGrid: HullTerrainGrid,
        halfWidth: Double,
        rPad: Double,
        requireContinuousTube: Boolean,
        scratch: Scratch,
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

    private fun repairCornerGrazingSegments(
        map: PlanningTerrain,
        hullGrid: HullTerrainGrid,
        hull: HullRoute?,
        halfWidth: Double,
        scratch: Scratch,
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

    private fun relaxInnerCornersForTurning(
        map: PlanningTerrain,
        hullGrid: HullTerrainGrid,
        hull: HullRoute?,
        halfWidth: Double,
        rPad: Double,
        minTurnRadius: Double,
        scratch: Scratch,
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

    private fun poseClearAt(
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

    private fun tubeClear(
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

    private fun openSpanHorizontal(map: PlanningTerrain, col: Int, row: Int): Int {
        var lo = col
        while (lo > max(0, col - 5) && !map.isBlocked(lo - 1, row)) lo--
        var hi = col
        while (hi < min(map.widthTiles - 1, col + 5) && !map.isBlocked(hi + 1, row)) hi++
        return hi - lo + 1
    }

    private fun openSpanVertical(map: PlanningTerrain, col: Int, row: Int): Int {
        var lo = row
        while (lo > max(0, row - 5) && !map.isBlocked(col, lo - 1)) lo--
        var hi = row
        while (hi < min(map.heightTiles - 1, row + 5) && !map.isBlocked(col, hi + 1)) hi++
        return hi - lo + 1
    }

    private fun boundaryPadVertical(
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

    private fun boundaryPadHorizontal(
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

    private fun shrinkIntervalInto(
        scratch: Scratch,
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

    private fun triArea2(
        ax: Double,
        ay: Double,
        bx: Double,
        by: Double,
        cx: Double,
        cy: Double,
    ): Double = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)

    private fun ptEq(x1: Double, y1: Double, x2: Double, y2: Double): Boolean =
        abs(x1 - x2) <= 1e-6 && abs(y1 - y2) <= 1e-6
}

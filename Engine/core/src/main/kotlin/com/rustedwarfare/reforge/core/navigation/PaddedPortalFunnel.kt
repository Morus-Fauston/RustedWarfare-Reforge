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
    internal const val MAX_PORTAL_HALF_SPAN_TILES = 32
    internal const val SAFE_EPS = 1.6
    internal const val SQRT2 = 1.4142135623730951

    internal class Scratch {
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

}

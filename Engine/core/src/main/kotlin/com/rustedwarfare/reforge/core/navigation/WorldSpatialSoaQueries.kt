package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.MutableUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Zero-allocation `navSlot`-based frozen SoA spatial queries (`ADR-024 §2.1` / `ENG-P027-003`).
 *
 * Scans [WorldSpatialIndex.frozenTables] + [WorldSpatialIndex.frozenNextInCell] reading directly
 * from contiguous primitive arrays in [NavStepSoA] (`posX`, `posY`, `bufferRadius`) and outputs
 * matched integer `navSlot` indices into caller-provided `IntArray` buffers sorted strictly by
 * `(distSq, updateKey)`.
 */
internal inline fun WorldSpatialIndex.queryFrozenSlotsTopKInto(
    observer: MutableUnit,
    layer: SpatialLayer,
    radius: Double,
    limit: Int,
    includeBufferPadding: Boolean = false,
    outSlots: IntArray,
    outDistSq: DoubleArray,
    observerSlot: Int = -1,
    visibleSlot: (NavStepSoA, Int) -> Boolean,
): Int {
    if (limit <= 0 || radius < 0.0 || !radius.isFinite()) return 0
    ensureFrozenReady()
    val soa = soaSnapshot()
    val obsSlot = if (observerSlot >= 0) observerSlot else navSlotOf(observer.unitId)
    val ox = if (obsSlot >= 0) soa.posX[obsSlot] else observer.position.x
    val oy = if (obsSlot >= 0) soa.posY[obsSlot] else observer.position.y
    val li = layer.ordinal
    if (isFrozenLayerEmpty(li)) return 0

    val obsBuf = if (obsSlot >= 0) soa.bufferRadius[obsSlot] else observer.definition.contactBufferCollision.boundingRadius
    val baseRadius = if (includeBufferPadding) radius + obsBuf else radius
    val fixedMaxDistSq = if (!includeBufferPadding) radius * radius else 0.0
    val pad = if (includeBufferPadding) obsBuf + frozenMaxBufferFor(li) else 0.0
    val searchR = radius + pad
    val x0 = cellCoordOf(ox - searchR)
    val x1 = cellCoordOf(ox + searchR)
    val y0 = cellCoordOf(oy - searchR)
    val y1 = cellCoordOf(oy + searchR)
    val obsId = observer.unitId

    val posX = soa.posX
    val posY = soa.posY
    val bufR = soa.bufferRadius
    val keys = soa.updateKeys
    val ids = soa.unitIds
    val fNext = frozenNextArray()

    var count = 0
    var worstDist = Double.POSITIVE_INFINITY

    val spanX = x1.toLong() - x0.toLong() + 1L
    val spanY = y1.toLong() - y0.toLong() + 1L
    val touchedBuckets = frozenBucketCount(li)

    if (spanX <= 16L && spanY <= 16L) {
        val ccx = cellCoordOf(ox)
        val ccy = cellCoordOf(oy)
        val cs = bucketCellSize()
        val maxR = max(max(ccx - x0, x1 - ccx), max(ccy - y0, y1 - ccy))
        var r = 0
        while (r <= maxR) {
            if (r > 0 && count == limit && ringExceedsWorstDist(ccx, ccy, r, cs, ox, oy, worstDist)) break
            if (r == 0) {
                if (ccx in x0..x1 && ccy in y0..y1) {
                    count = scanFrozenSlotBucket(
                        head = frozenHeadAtXY(li, ccx, ccy),
                        fNext = fNext, soa = soa, posX = posX, posY = posY, bufR = bufR, keys = keys, ids = ids,
                        obsSlot = obsSlot, obsId = obsId, ox = ox, oy = oy,
                        includeBufferPadding = includeBufferPadding, baseRadius = baseRadius, fixedMaxDistSq = fixedMaxDistSq,
                        currentCount = count, limit = limit, worstDist = worstDist,
                        outSlots = outSlots, outDistSq = outDistSq, visibleSlot = visibleSlot,
                    )
                    if (count == limit) worstDist = outDistSq[limit - 1]
                }
            } else {
                val rMinX = max(x0, ccx - r)
                val rMaxX = min(x1, ccx + r)
                val rMinY = max(y0, ccy - r)
                val rMaxY = min(y1, ccy + r)
                val topY = ccy - r
                if (topY in y0..y1) {
                    val dyEdge = oy - (topY + 1) * cs
                    val dyEdgeSq = if (dyEdge > 0.0) dyEdge * dyEdge else 0.0
                    if (dyEdgeSq <= worstDist) {
                        for (cx in rMinX..rMaxX) {
                            if (count == limit && colCellExceedsWorstDist(cx, cs, ox, dyEdgeSq, worstDist)) continue
                            count = scanFrozenSlotBucket(
                                head = frozenHeadAtXY(li, cx, topY),
                                fNext = fNext, soa = soa, posX = posX, posY = posY, bufR = bufR, keys = keys, ids = ids,
                                obsSlot = obsSlot, obsId = obsId, ox = ox, oy = oy,
                                includeBufferPadding = includeBufferPadding, baseRadius = baseRadius, fixedMaxDistSq = fixedMaxDistSq,
                                currentCount = count, limit = limit, worstDist = worstDist,
                                outSlots = outSlots, outDistSq = outDistSq, visibleSlot = visibleSlot,
                            )
                            if (count == limit) worstDist = outDistSq[limit - 1]
                        }
                    }
                }
                val botY = ccy + r
                if (botY in y0..y1) {
                    val dyEdge = botY * cs - oy
                    val dyEdgeSq = if (dyEdge > 0.0) dyEdge * dyEdge else 0.0
                    if (dyEdgeSq <= worstDist) {
                        for (cx in rMinX..rMaxX) {
                            if (count == limit && colCellExceedsWorstDist(cx, cs, ox, dyEdgeSq, worstDist)) continue
                            count = scanFrozenSlotBucket(
                                head = frozenHeadAtXY(li, cx, botY),
                                fNext = fNext, soa = soa, posX = posX, posY = posY, bufR = bufR, keys = keys, ids = ids,
                                obsSlot = obsSlot, obsId = obsId, ox = ox, oy = oy,
                                includeBufferPadding = includeBufferPadding, baseRadius = baseRadius, fixedMaxDistSq = fixedMaxDistSq,
                                currentCount = count, limit = limit, worstDist = worstDist,
                                outSlots = outSlots, outDistSq = outDistSq, visibleSlot = visibleSlot,
                            )
                            if (count == limit) worstDist = outDistSq[limit - 1]
                        }
                    }
                }
                val innerMinY = max(rMinY, topY + 1)
                val innerMaxY = min(rMaxY, botY - 1)
                val leftX = ccx - r
                if (leftX in x0..x1 && innerMinY <= innerMaxY) {
                    val dxEdge = ox - (leftX + 1) * cs
                    val dxEdgeSq = if (dxEdge > 0.0) dxEdge * dxEdge else 0.0
                    if (dxEdgeSq <= worstDist) {
                        for (cy in innerMinY..innerMaxY) {
                            if (count == limit && rowCellExceedsWorstDist(cy, cs, oy, dxEdgeSq, worstDist)) continue
                            count = scanFrozenSlotBucket(
                                head = frozenHeadAtXY(li, leftX, cy),
                                fNext = fNext, soa = soa, posX = posX, posY = posY, bufR = bufR, keys = keys, ids = ids,
                                obsSlot = obsSlot, obsId = obsId, ox = ox, oy = oy,
                                includeBufferPadding = includeBufferPadding, baseRadius = baseRadius, fixedMaxDistSq = fixedMaxDistSq,
                                currentCount = count, limit = limit, worstDist = worstDist,
                                outSlots = outSlots, outDistSq = outDistSq, visibleSlot = visibleSlot,
                            )
                            if (count == limit) worstDist = outDistSq[limit - 1]
                        }
                    }
                }
                val rightX = ccx + r
                if (rightX in x0..x1 && innerMinY <= innerMaxY) {
                    val dxEdge = rightX * cs - ox
                    val dxEdgeSq = if (dxEdge > 0.0) dxEdge * dxEdge else 0.0
                    if (dxEdgeSq <= worstDist) {
                        for (cy in innerMinY..innerMaxY) {
                            if (count == limit && rowCellExceedsWorstDist(cy, cs, oy, dxEdgeSq, worstDist)) continue
                            count = scanFrozenSlotBucket(
                                head = frozenHeadAtXY(li, rightX, cy),
                                fNext = fNext, soa = soa, posX = posX, posY = posY, bufR = bufR, keys = keys, ids = ids,
                                obsSlot = obsSlot, obsId = obsId, ox = ox, oy = oy,
                                includeBufferPadding = includeBufferPadding, baseRadius = baseRadius, fixedMaxDistSq = fixedMaxDistSq,
                                currentCount = count, limit = limit, worstDist = worstDist,
                                outSlots = outSlots, outDistSq = outDistSq, visibleSlot = visibleSlot,
                            )
                            if (count == limit) worstDist = outDistSq[limit - 1]
                        }
                    }
                }
            }
            r++
        }
    } else if (spanX > 256L || spanY > 256L || spanX * spanY > touchedBuckets.toLong()) {
        for (bi in 0 until touchedBuckets) {
            count = scanFrozenSlotBucket(
                head = frozenTouchedHeadAt(li, bi),
                fNext = fNext, soa = soa, posX = posX, posY = posY, bufR = bufR, keys = keys, ids = ids,
                obsSlot = obsSlot, obsId = obsId, ox = ox, oy = oy,
                includeBufferPadding = includeBufferPadding, baseRadius = baseRadius, fixedMaxDistSq = fixedMaxDistSq,
                currentCount = count, limit = limit, worstDist = worstDist,
                outSlots = outSlots, outDistSq = outDistSq, visibleSlot = visibleSlot,
            )
            if (count == limit) worstDist = outDistSq[limit - 1]
        }
    } else {
        for (cx in x0..x1) {
            for (cy in y0..y1) {
                count = scanFrozenSlotBucket(
                    head = frozenHeadAtXY(li, cx, cy),
                    fNext = fNext, soa = soa, posX = posX, posY = posY, bufR = bufR, keys = keys, ids = ids,
                    obsSlot = obsSlot, obsId = obsId, ox = ox, oy = oy,
                    includeBufferPadding = includeBufferPadding, baseRadius = baseRadius, fixedMaxDistSq = fixedMaxDistSq,
                    currentCount = count, limit = limit, worstDist = worstDist,
                    outSlots = outSlots, outDistSq = outDistSq, visibleSlot = visibleSlot,
                )
                if (count == limit) worstDist = outDistSq[limit - 1]
            }
        }
    }
    return count
}

internal fun ringExceedsWorstDist(
    ccx: Int,
    ccy: Int,
    r: Int,
    cs: Double,
    ox: Double,
    oy: Double,
    worstDist: Double,
): Boolean {
    val gRight = (ccx + r) * cs - ox
    val gLeft = ox - (ccx - r + 1) * cs
    val gDown = (ccy + r) * cs - oy
    val gUp = oy - (ccy - r + 1) * cs
    val minGap = min(min(gRight, gLeft), min(gDown, gUp))
    return minGap > 0.0 && minGap * minGap > worstDist
}

internal fun colCellExceedsWorstDist(
    cx: Int,
    cs: Double,
    ox: Double,
    dyEdgeSq: Double,
    worstDist: Double,
): Boolean {
    val cLoX = cx * cs
    val cHiX = cLoX + cs
    val dxC = if (ox < cLoX) cLoX - ox else if (ox > cHiX) ox - cHiX else 0.0
    return dxC * dxC + dyEdgeSq > worstDist
}

internal fun rowCellExceedsWorstDist(
    cy: Int,
    cs: Double,
    oy: Double,
    dxEdgeSq: Double,
    worstDist: Double,
): Boolean {
    val cLoY = cy * cs
    val cHiY = cLoY + cs
    val dyC = if (oy < cLoY) cLoY - oy else if (oy > cHiY) oy - cHiY else 0.0
    return dxEdgeSq + dyC * dyC > worstDist
}

internal inline fun scanFrozenSlotBucket(
    head: Int,
    fNext: IntArray,
    soa: NavStepSoA,
    posX: DoubleArray,
    posY: DoubleArray,
    bufR: DoubleArray,
    keys: Array<String?>,
    ids: Array<String?>,
    obsSlot: Int,
    obsId: String,
    ox: Double,
    oy: Double,
    includeBufferPadding: Boolean,
    baseRadius: Double,
    fixedMaxDistSq: Double,
    currentCount: Int,
    limit: Int,
    worstDist: Double,
    outSlots: IntArray,
    outDistSq: DoubleArray,
    visibleSlot: (NavStepSoA, Int) -> Boolean,
): Int {
    var cur = head
    var count = currentCount
    var localWorst = worstDist
    while (cur >= 0) {
        val slot = cur
        cur = fNext[slot]
        if (slot == obsSlot || (obsSlot < 0 && ids[slot] == obsId)) continue
        val dx = posX[slot] - ox
        val dy = posY[slot] - oy
        val distSq = dx * dx + dy * dy
        if (distSq > localWorst) continue
        if (includeBufferPadding) {
            val maxDist = baseRadius + bufR[slot]
            if (distSq > maxDist * maxDist) continue
        } else if (distSq > fixedMaxDistSq) continue
        if (distSq == localWorst && count == limit && keys[slot]!! >= keys[outSlots[limit - 1]]!!) continue
        if (!visibleSlot(soa, slot)) continue
        count = insertTopKSlot(slot, distSq, count, limit, keys, outSlots, outDistSq)
        if (count == limit) localWorst = outDistSq[limit - 1]
    }
    return count
}

internal fun insertTopKSlot(
    slot: Int,
    distSq: Double,
    currentCount: Int,
    limit: Int,
    updateKeys: Array<String?>,
    outSlots: IntArray,
    outDistSq: DoubleArray,
): Int {
    var count = currentCount
    var ins = count
    if (count < limit) {
        count++
    } else {
        ins = limit - 1
    }
    val candKey = updateKeys[slot]!!
    while (ins > 0) {
        val prevDist = outDistSq[ins - 1]
        if (distSq > prevDist) break
        val prevSlot = outSlots[ins - 1]
        if (distSq == prevDist && candKey >= updateKeys[prevSlot]!!) break
        outDistSq[ins] = prevDist
        outSlots[ins] = prevSlot
        ins--
    }
    outDistSq[ins] = distSq
    outSlots[ins] = slot
    return count
}

package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.immutable

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Bucket layer for the step-authoritative spatial index. */

/**
 * Queries the step-start frozen snapshot for all visible units in [layer] overlapping
 * the bounding box [minX..maxX, minY..maxY] inflated by each candidate's radius.
 */
internal fun WorldSpatialIndex.queryFrozenBoundsImpl(
    layer: SpatialLayer,
    minX: Double,
    maxX: Double,
    minY: Double,
    maxY: Double,
    useBufferRadius: Boolean = false,
    visible: (FrozenSpatialUnit) -> Boolean = { true },
): List<FrozenSpatialUnit> {
    ensureFrozenReady()
    val li = layer.ordinal
    val table = frozenTables[li]
    if (table.isEmpty()) return emptyList()
    val pad = if (useBufferRadius) frozenMaxBufferRadius[li] else frozenMaxHardRadius[li]
    val x0 = cellCoord(minX - pad)
    val x1 = cellCoord(maxX + pad)
    val y0 = cellCoord(minY - pad)
    val y1 = cellCoord(maxY + pad)
    val out = ArrayList<FrozenSpatialUnit>()
    val spanX = x1.toLong() - x0.toLong() + 1L
    val spanY = y1.toLong() - y0.toLong() + 1L
    val soa = soaSnapshot()
    val posX = soa.posX
    val posY = soa.posY
    val radArr = if (useBufferRadius) soa.bufferRadius else soa.hardRadius
    if (!minX.isFinite() || !maxX.isFinite() || !minY.isFinite() || !maxY.isFinite() ||
        spanX > 256L || spanY > 256L || spanX * spanY > table.touchedCount.toLong() * 4L + 16L
    ) {
        table.forEachHead { head ->
            var cur = head
            while (cur >= 0) {
                val slot = cur
                cur = frozenNextInCell[slot]
                val r = radArr[slot]
                if (posX[slot] + r >= minX && posX[slot] - r <= maxX &&
                    posY[slot] + r >= minY && posY[slot] - r <= maxY
                ) {
                    val u = materializeFrozenUnitAt(slot)
                    if (visible(u)) out.add(u)
                }
            }
        }
    } else {
        for (cx in x0..x1) {
            for (cy in y0..y1) {
                var cur = table.headOfXY(cx, cy)
                while (cur >= 0) {
                    val slot = cur
                    cur = frozenNextInCell[slot]
                    val r = radArr[slot]
                    if (posX[slot] + r >= minX && posX[slot] - r <= maxX &&
                        posY[slot] + r >= minY && posY[slot] - r <= maxY
                    ) {
                        val u = materializeFrozenUnitAt(slot)
                        if (visible(u)) out.add(u)
                    }
                }
            }
        }
    }
    if (out.size > 1) out.sortWith(WorldSpatialIndex.FROZEN_KEY_COMPARATOR)
    return out
}

/**
 * Queries the live mutable index for all units in [layer] whose collision shape (hard or buffer)
 * can intersect [minX..maxX, minY..maxY]. Returned in deterministic [MutableUnit.updateKey] ascending order.
 */
internal fun WorldSpatialIndex.queryBoundsImpl(
    layer: SpatialLayer,
    minX: Double,
    maxX: Double,
    minY: Double,
    maxY: Double,
    useBufferRadius: Boolean = false,
): List<MutableUnit> {
    val li = layer.ordinal
    val layerMap = buckets[li]
    if (layerMap.isEmpty()) return emptyList()
    val pad = if (useBufferRadius) maxBufferRadius[li] else maxHardRadius[li]
    val x0 = cellCoord(minX - pad)
    val x1 = cellCoord(maxX + pad)
    val y0 = cellCoord(minY - pad)
    val y1 = cellCoord(maxY + pad)
    val out = ArrayList<MutableUnit>()
    val spanX = x1.toLong() - x0.toLong() + 1L
    val spanY = y1.toLong() - y0.toLong() + 1L
    if (!minX.isFinite() || !maxX.isFinite() || !minY.isFinite() || !maxY.isFinite() ||
        spanX > 256L || spanY > 256L || spanX * spanY > layerMap.size.toLong() * 4L + 16L
    ) {
        layerMap.forEachValue { list ->
            for (i in 0 until list.size) {
                val u = list[i]
                val r = if (useBufferRadius) u.definition.contactBufferCollision.boundingRadius
                else u.definition.movementCollision.boundingRadius
                if (u.position.x + r >= minX && u.position.x - r <= maxX &&
                    u.position.y + r >= minY && u.position.y - r <= maxY
                ) {
                    out.add(u)
                }
            }
        }
    } else {
        for (cx in x0..x1) {
            for (cy in y0..y1) {
                val list = layerMap[WorldSpatialIndex.packKey(cx, cy)] ?: continue
                for (i in 0 until list.size) {
                    val u = list[i]
                    val r = if (useBufferRadius) u.definition.contactBufferCollision.boundingRadius
                    else u.definition.movementCollision.boundingRadius
                    if (u.position.x + r >= minX && u.position.x - r <= maxX &&
                        u.position.y + r >= minY && u.position.y - r <= maxY
                    ) {
                        out.add(u)
                    }
                }
            }
        }
    }
    if (out.size > 1) out.sortWith(WorldSpatialIndex.UNIT_KEY_COMPARATOR)
    return out
}

internal fun WorldSpatialIndex.querySweptImpl(
    layer: SpatialLayer,
    start: Position,
    end: Position,
    moverRadius: Double,
    useBufferRadius: Boolean = false,
): List<MutableUnit> {
    val minX = min(start.x, end.x) - moverRadius
    val maxX = max(start.x, end.x) + moverRadius
    val minY = min(start.y, end.y) - moverRadius
    val maxY = max(start.y, end.y) + moverRadius
    return queryBounds(layer, minX, maxX, minY, maxY, useBufferRadius = useBufferRadius)
}

internal fun WorldSpatialIndex.queryAllLayersCenterBoxImpl(center: Position, radius: Double): List<MutableUnit> {
    if (!radius.isFinite() || radius < 0.0) return emptyList()
    val minX = center.x - radius
    val maxX = center.x + radius
    val minY = center.y - radius
    val maxY = center.y + radius
    val x0 = cellCoord(minX)
    val x1 = cellCoord(maxX)
    val y0 = cellCoord(minY)
    val y1 = cellCoord(maxY)
    val out = ArrayList<MutableUnit>()
    for (li in 0 until WorldSpatialIndex.LAYER_COUNT) {
        val layerMap = buckets[li]
        if (layerMap.isEmpty()) continue
        for (cx in x0..x1) {
            for (cy in y0..y1) {
                val list = layerMap[WorldSpatialIndex.packKey(cx, cy)] ?: continue
                for (i in 0 until list.size) {
                    val u = list[i]
                    if (u.position.x >= minX && u.position.x <= maxX &&
                        u.position.y >= minY && u.position.y <= maxY
                    ) {
                        out.add(u)
                    }
                }
            }
        }
    }
    if (out.size > 1) out.sortWith(WorldSpatialIndex.UNIT_KEY_COMPARATOR)
    return out
}

internal fun WorldSpatialIndex.queryAllLayersBoundsImpl(minX: Double, maxX: Double, minY: Double, maxY: Double, extraMargin: Double = 0.0): List<MutableUnit> {
    val out = ArrayList<MutableUnit>()
    for (li in 0 until WorldSpatialIndex.LAYER_COUNT) {
        val layerMap = buckets[li]
        if (layerMap.isEmpty()) continue
        val pad = extraMargin + maxHardRadius[li]
        val x0 = cellCoord(minX - pad)
        val x1 = cellCoord(maxX + pad)
        val y0 = cellCoord(minY - pad)
        val y1 = cellCoord(maxY + pad)
        for (cx in x0..x1) {
            for (cy in y0..y1) {
                val list = layerMap[WorldSpatialIndex.packKey(cx, cy)] ?: continue
                for (i in 0 until list.size) {
                    val u = list[i]
                    val r = u.definition.movementCollision.boundingRadius + extraMargin
                    if (u.position.x + r >= minX && u.position.x - r <= maxX &&
                        u.position.y + r >= minY && u.position.y - r <= maxY
                    ) {
                        out.add(u)
                    }
                }
            }
        }
    }
    if (out.size > 1) out.sortWith(WorldSpatialIndex.UNIT_KEY_COMPARATOR)
    return out
}

internal fun WorldSpatialIndex.allInLayerImpl(layer: SpatialLayer): List<MutableUnit> {
    val layerMap = buckets[layer.ordinal]
    if (layerMap.isEmpty()) return emptyList()
    val out = ArrayList<MutableUnit>()
    layerMap.forEachValue { list -> out.addAll(list) }
    if (out.size > 1) out.sortWith(WorldSpatialIndex.UNIT_KEY_COMPARATOR)
    return out
}

internal fun WorldSpatialIndex.validateImpl(units: Map<String, MutableUnit>) {
    var expectedCount = 0
    for (unit in units.values) {
        val attachment = unit.attachment
        val orphanedAttachment = attachment != null && units[attachment.parentId]?.let { !it.alive || it.reclaimed } == true
        val expectedLayer = if (orphanedAttachment) null else WorldSpatialIndex.layerOf(unit)
        val entry = entries[unit.unitId]
        if (expectedLayer == null) {
            require(entry == null) { "Inactive/carried/attached unit ${unit.unitId} remained in WorldSpatialIndex" }
        } else {
            expectedCount++
            require(entry != null) { "Active unit ${unit.unitId} missing from WorldSpatialIndex" }
            require(entry.unit === unit) { "WorldSpatialIndex holds stale instance for ${unit.unitId}" }
            require(entry.layer == expectedLayer) {
                "WorldSpatialIndex layer mismatch for ${unit.unitId}: ${entry.layer} != $expectedLayer"
            }
            val expectedKey = cellKey(unit.position.x, unit.position.y)
            require(entry.cellKey == expectedKey) {
                "WorldSpatialIndex cell mismatch for ${unit.unitId}: ${entry.cellKey} != $expectedKey"
            }
            val bucket = buckets[expectedLayer.ordinal][expectedKey]
            require(bucket != null && bucket.any { it === unit }) {
                "WorldSpatialIndex bucket missing ${unit.unitId}"
            }
            val cx = (expectedKey shr 32).toInt()
            val cy = expectedKey.toInt()
            if ((cx or cy) >= 0 && cx < WorldSpatialIndex.OCC_DIM && cy < WorldSpatialIndex.OCC_DIM) {
                val flatBucket = flatBuckets[expectedLayer.ordinal][(cy shl 6) or cx]
                require(flatBucket === bucket) {
                    "WorldSpatialIndex flatBucket mismatch for ${unit.unitId} at ($cx,$cy)"
                }
                require((occBits[expectedLayer.ordinal][cy] and (1L shl cx)) != 0L) {
                    "WorldSpatialIndex occBits missing bit for ${unit.unitId} at ($cx,$cy)"
                }
            }
        }
    }
    require(entries.size == expectedCount) {
        "WorldSpatialIndex entry count ${entries.size} != expected $expectedCount"
    }
    var bucketTotal = 0
    for (li in 0 until WorldSpatialIndex.LAYER_COUNT) {
        buckets[li].forEachValue { list -> bucketTotal += list.size }
    }
    require(bucketTotal == expectedCount) {
        "WorldSpatialIndex bucket total $bucketTotal != expected $expectedCount"
    }
}


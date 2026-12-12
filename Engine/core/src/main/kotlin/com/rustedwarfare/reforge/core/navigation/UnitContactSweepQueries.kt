package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit

import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.TransportProfile
import com.rustedwarfare.reforge.core.content.UnitDefinition
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.PI


internal class PushRayHit(
    val fraction: Double,
    val hitOffset: Double,
    val blocker: MutableUnit,
)

/**
 * Closed-form swept rigid-core entry fraction `t in [0.0, 1.0]` for unit pair `(unit, other)`
 * moving along `(driftX, driftY)`. Uses `pairHardCoreShape` so normal units sweep their inner
 * rigid core while any pair involving `strictExteriorWall = true` degrades both to `100%`.
 */
internal fun UnitContact.pairHardCoreSweepFraction(
    unit: MutableUnit,
    other: MutableUnit,
    offsetX: Double,
    offsetY: Double,
    driftX: Double,
    driftY: Double,
    driftLenSq: Double,
    sweepX: Double,
    sweepY: Double,
    forceStrict: Boolean = false,
): Double {
    val ownShape = unit.definition.pairHardCoreShape(other.definition, forceStrict)
    val otherShape = other.definition.pairHardCoreShape(unit.definition, forceStrict)
    val ownReach = boundingRadius(ownShape)
    val otherReach = boundingRadius(otherShape)
    val reach = ownReach + otherReach
    if (abs(offsetX) > reach + sweepX || abs(offsetY) > reach + sweepY) return 1.0
    if (ownShape is MovementCollisionShape.Circle && otherShape is MovementCollisionShape.Circle) {
        if (offsetX * driftX + offsetY * driftY >= 0.0) return 1.0
        val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
        return sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (reach - rounding).coerceAtLeast(0.0), 1.0)
    }
    val reachSq = reach * reach
    val dotOD = offsetX * driftX + offsetY * driftY
    val distSq0 = offsetX * offsetX + offsetY * offsetY
    if (dotOD >= 0.0) {
        if (distSq0 > reachSq) return 1.0
    } else if (driftLenSq > 0.0) {
        val t = (-dotOD / driftLenSq).coerceAtMost(1.0)
        val px = offsetX + driftX * t
        val py = offsetY + driftY * t
        if (px * px + py * py > reachSq) return 1.0
    } else if (distSq0 > reachSq) {
        return 1.0
    }
    val ownAx: Double; val ownAy: Double; val ownHs: Double; val ownCapR: Double
    when (ownShape) {
        is MovementCollisionShape.Circle -> {
            ownAx = 1.0; ownAy = 0.0; ownHs = 0.0; ownCapR = ownShape.radius
        }
        is MovementCollisionShape.Rectangle -> {
            ownAx = CapsuleGeometry.spineAxisX(ownShape, unit.heading)
            ownAy = CapsuleGeometry.spineAxisY(ownShape, unit.heading)
            ownHs = ownShape.halfSegment
            ownCapR = ownShape.capRadius
        }
    }
    val otherAx: Double; val otherAy: Double; val otherHs: Double; val otherCapR: Double
    when (otherShape) {
        is MovementCollisionShape.Circle -> {
            otherAx = 1.0; otherAy = 0.0; otherHs = 0.0; otherCapR = otherShape.radius
        }
        is MovementCollisionShape.Rectangle -> {
            otherAx = CapsuleGeometry.spineAxisX(otherShape, other.heading)
            otherAy = CapsuleGeometry.spineAxisY(otherShape, other.heading)
            otherHs = otherShape.halfSegment
            otherCapR = otherShape.capRadius
        }
    }
    val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
    return CapsuleGeometry.sweepEntryPrim(
        offsetX, offsetY, driftX, driftY,
        ownAx, ownAy, ownHs, ownCapR,
        otherAx, otherAy, otherHs, otherCapR,
        rounding, 1.0,
    )
}

internal fun UnitContact.collectPushRayHits(
    unit: MutableUnit,
    maxEnd: Position,
    baseOffset: Double,
    maxWanted: Double,
    spatialIndex: WorldSpatialIndex,
    ignoredIds: Set<String>,
): List<PushRayHit> {
    val start = unit.position
    if (start == maxEnd || exemptsSingleUnitFactoryPhasing(unit)) return emptyList()
    val layer = layer(unit) ?: return emptyList()
    val searchReach = unit.definition.hardBoundingRadius
    val driftX = maxEnd.x - start.x
    val driftY = maxEnd.y - start.y
    val driftLenSq = driftX * driftX + driftY * driftY
    val sweepX = abs(driftX)
    val sweepY = abs(driftY)
    val minX = minOf(start.x, maxEnd.x) - searchReach
    val maxX = maxOf(start.x, maxEnd.x) + searchReach
    val minY = minOf(start.y, maxEnd.y) - searchReach
    val maxY = maxOf(start.y, maxEnd.y) + searchReach
    var hits: ArrayList<PushRayHit>? = null
    val hasIgnored = ignoredIds.isNotEmpty()
    val forceStrict = spatialIndex.forceStrictHardHull
    spatialIndex.forEachInBoundsUnordered(
        SpatialLayer.fromContact(layer),
        minX, maxX, minY, maxY,
        useBufferRadius = false,
    ) { other ->
        if (unit === other || exemptsPairForFactoryPhasing(unit, other, forceStrict)) return@forEachInBoundsUnordered false
        if (other.definition.building != null || other.attachment != null) return@forEachInBoundsUnordered false
        val ox = start.x - other.position.x
        val oy = start.y - other.position.y
        val maxPairReach = unit.definition.movementCollision.boundingRadius + other.definition.movementCollision.boundingRadius
        if (abs(ox) > maxPairReach + sweepX || abs(oy) > maxPairReach + sweepY) return@forEachInBoundsUnordered false
        if (hasIgnored && other.unitId in ignoredIds) return@forEachInBoundsUnordered false
        val limit = pairHardCoreSweepFraction(
            unit, other, ox, oy,
            driftX, driftY, driftLenSq, sweepX, sweepY, forceStrict,
        )
        if (limit < 1.0) {
            val list = hits ?: ArrayList<PushRayHit>(4).also { hits = it }
            list.add(PushRayHit(limit, baseOffset + maxWanted * limit, other))
        }
        false
    }
    val list = hits ?: return emptyList()
    if (list.size > 1) {
        list.sortWith { a, b ->
            val c = a.fraction.compareTo(b.fraction)
            if (c != 0) c else a.blocker.updateKey.compareTo(b.blocker.updateKey)
        }
    }
    return list
}

/**
 * Closed-form largest `t in [0.0, 1.0]` along `start + t * d` staying within `limit` of `origin`
 * (including `positionRoundoff` tolerance). O(1) with zero heap allocation.
 */
internal fun UnitContact.analyticDiskTravelFraction(
    originX: Double,
    originY: Double,
    startX: Double,
    startY: Double,
    dx: Double,
    dy: Double,
    limit: Double,
): Double {
    if (!exceedsDistancePrim(originX, originY, startX + dx, startY + dy, limit)) return 1.0
    val a = dx * dx + dy * dy
    if (a <= 0.0) {
        return if (exceedsDistancePrim(originX, originY, startX, startY, limit)) 0.0 else 1.0
    }
    val rx = startX - originX
    val ry = startY - originY
    val effLimit = limit + positionRoundoffPrim(originX, originY, startX + dx, startY + dy)
    val b = rx * dx + ry * dy
    val c = rx * rx + ry * ry - effLimit * effLimit
    val disc = b * b - a * c
    if (disc < 0.0) return 0.0
    return ((-b + kotlin.math.sqrt(disc)) / a).coerceIn(0.0, 1.0)
}

/**
 * True when a `fraction == 0.0` contact is a near-tangent graze against a touching neighbor,
 * where a shorter sub-ray or `clearAtDirect` can still legally separate along the tangent.
 */
internal fun UnitContact.isGrazingContact(
    unit: MutableUnit,
    maxEnd: Position,
    hit: UnitContact.Contact,
    forceStrict: Boolean = false,
): Boolean {
    if (hit.fraction > 0.0) return false
    val start = unit.position
    val dx = maxEnd.x - start.x
    val dy = maxEnd.y - start.y
    val len = hypot(dx, dy)
    if (len <= 0.0) return false
    val other = hit.blocker
    val ownShape = unit.definition.pairHardCoreShape(other.definition, forceStrict)
    val otherShape = other.definition.pairHardCoreShape(unit.definition, forceStrict)
    if (ownShape is MovementCollisionShape.Circle && otherShape is MovementCollisionShape.Circle) {
        val ox = start.x - other.position.x
        val oy = start.y - other.position.y
        val reach = ownShape.radius + otherShape.radius
        return abs(ox * dx + oy * dy) <= 1e-3 * reach * len
    }
    val toOther = CapsuleGeometry.contactNormalFirstToSecond(
        ownShape, start, unit.heading,
        otherShape, other.position, other.heading,
    )
    return abs(toOther.x * dx + toOther.y * dy) <= 1e-3 * len
}

/**
 * Single-shot analytic terrain reach fraction `t in [0.0, 1.0]` along `unit.position -> target`,
 * backed directly by ADR-018 continuous circle/capsule terrain sweeps (`CircularTerrain.resolve` /
 * `RectangularTerrain.resolve`). Returns `1.0` when open-field or departing a live `NATIVE_SEA`
 * shipyard footprint (handled by `clearsTerrain`).
 */
internal fun UnitContact.analyticTerrainFraction(
    unit: MutableUnit,
    shape: MovementCollisionShape,
    body: UnitContact.Body,
    target: Position,
    map: MapDefinition,
    terrain: MovementType,
    ordinaryGrid: HullTerrainGrid,
    ground: MapDefinition,
    unitsById: Map<String, MutableUnit>,
): Double {
    val start = unit.position
    if (start == target) return 1.0
    val origin = unit.productionOrigin
    if (origin != null) {
        val producer = unitsById[origin.producerId]
        if (producer?.alive == true &&
            producer.definition.building != null &&
            producer.definition.production != null &&
            BuildingOverlapEscape.departingProducerFootprintCells(
                map = ground,
                unit = unit,
                producer = producer,
                next = target,
                shape = shape,
                requireExitOrderForSea = false,
            ).isNotEmpty()
        ) {
            return 1.0
        }
    }
    val dx = target.x - start.x
    val dy = target.y - start.y
    val lenSq = dx * dx + dy * dy
    if (lenSq <= 0.0) return 1.0
    if (shape is MovementCollisionShape.Circle && shape.radius > 0.0) {
        val r = shape.radius
        if (!MapBounds.contains(ordinaryGrid.width, ordinaryGrid.height, start, r)) return 0.0
        if (MapBounds.contains(ordinaryGrid.width, ordinaryGrid.height, target, r) &&
            !ordinaryGrid.anyBlockedPrim(
                minOf(start.x, target.x) - r, maxOf(start.x, target.x) + r,
                minOf(start.y, target.y) - r, maxOf(start.y, target.y) + r,
            ) { _, _ -> true }
        ) return 1.0
        val resolved = CircularTerrain(r).resolve(ordinaryGrid, start, target)
        if (resolved == target && !overlapsTerrain(body, target, ordinaryGrid)) return 1.0
        if (resolved == start) return 0.0
        return (((resolved.x - start.x) * dx + (resolved.y - start.y) * dy) / lenSq).coerceIn(0.0, 1.0)
    }
    if (shape is MovementCollisionShape.Rectangle) {
        val extentX = shape.halfSegment * abs(body.spineAx) + shape.capRadius
        val extentY = shape.halfSegment * abs(body.spineAy) + shape.capRadius
        if (start.x - extentX < 0.0 || start.x + extentX > ordinaryGrid.width ||
            start.y - extentY < 0.0 || start.y + extentY > ordinaryGrid.height
        ) return 0.0
        if (target.x - extentX >= 0.0 && target.x + extentX <= ordinaryGrid.width &&
            target.y - extentY >= 0.0 && target.y + extentY <= ordinaryGrid.height &&
            !ordinaryGrid.anyBlockedPrim(
                minOf(start.x, target.x) - extentX, maxOf(start.x, target.x) + extentX,
                minOf(start.y, target.y) - extentY, maxOf(start.y, target.y) + extentY,
            ) { _, _ -> true }
        ) return 1.0
        val resolved = RectangularTerrain(shape, unit.heading).resolve(ordinaryGrid, start, target)
        if (resolved == target && !overlapsTerrain(body, target, ordinaryGrid)) return 1.0
        if (resolved == start) return 0.0
        return (((resolved.x - start.x) * dx + (resolved.y - start.y) * dy) / lenSq).coerceIn(0.0, 1.0)
    }
    val resolved = TerrainMotion.resolve(map, start, target, movementType = terrain)
    if (resolved == target && MapBounds.contains(ordinaryGrid.width, ordinaryGrid.height, target, 0.0) &&
        !overlapsTerrain(body, target, ordinaryGrid)
    ) return 1.0
    if (resolved == start) return 0.0
    return (((resolved.x - start.x) * dx + (resolved.y - start.y) * dy) / lenSq).coerceIn(0.0, 1.0)
}

internal fun UnitContact.singleUnitContactFraction(
    unit: MutableUnit,
    unitBody: UnitContact.Body,
    requested: Position,
    other: MutableUnit,
    otherBody: UnitContact.Body,
    otherCenter: Position,
): Double {
    val start = unit.position
    if (start == requested || exemptsPairForFactoryPhasing(unit, other, forceStrict = false, aPos = start, bPos = otherCenter)) return 1.0
    val ownLayer = layer(unit) ?: return 1.0
    if (layer(other) != ownLayer) return 1.0
    val offsetX = start.x - otherCenter.x
    val offsetY = start.y - otherCenter.y
    val driftX = requested.x - start.x
    val driftY = requested.y - start.y
    val reach = unitBody.reach + otherBody.reach
    if (abs(offsetX) > reach + abs(driftX) || abs(offsetY) > reach + abs(driftY)) return 1.0
    if (unitBody.shape is MovementCollisionShape.Circle && otherBody.shape is MovementCollisionShape.Circle) {
        if (offsetX * driftX + offsetY * driftY >= 0.0) return 1.0
        val rounding = 4.0 * Math.ulp(maxOf(unitBody.reach, otherBody.reach))
        return sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (reach - rounding).coerceAtLeast(0.0), 1.0)
    }
    val rounding = 4.0 * Math.ulp(maxOf(unitBody.reach, otherBody.reach))
    return CapsuleGeometry.sweepEntryPrim(
        offsetX, offsetY, driftX, driftY,
        unitBody.spineAx, unitBody.spineAy, unitBody.spineHs, unitBody.spineCapR,
        otherBody.spineAx, otherBody.spineAy, otherBody.spineHs, otherBody.spineCapR,
        rounding, 1.0,
    )
}

/** Early-exit boolean translation-contact test (avoids full box scan, UnitContact.Contact boxing, and updateKey sorting). */
internal fun UnitContact.anyTranslationContact(
    unit: MutableUnit,
    requested: Position,
    spatialIndex: WorldSpatialIndex,
    ignoredIds: Set<String> = emptySet(),
): Boolean {
    val start = unit.position
    if (start == requested || exemptsSingleUnitFactoryPhasing(unit)) return false
    val layer = layer(unit) ?: return false
    val searchReach = unit.definition.hardBoundingRadius
    val driftX = requested.x - start.x
    val driftY = requested.y - start.y
    val sweepX = abs(driftX)
    val sweepY = abs(driftY)
    val minX = minOf(start.x, requested.x) - searchReach
    val maxX = maxOf(start.x, requested.x) + searchReach
    val minY = minOf(start.y, requested.y) - searchReach
    val maxY = maxOf(start.y, requested.y) + searchReach
    val driftLenSq = driftX * driftX + driftY * driftY
    var hit = false
    val hasIgnored = ignoredIds.isNotEmpty()
    val forceStrict = spatialIndex.forceStrictHardHull
    spatialIndex.forEachInBoundsUnordered(
        SpatialLayer.fromContact(layer),
        minX, maxX, minY, maxY,
        useBufferRadius = false,
    ) { other ->
        if (unit === other || exemptsPairForFactoryPhasing(unit, other, forceStrict)) return@forEachInBoundsUnordered false
        if (other.definition.building != null || other.attachment != null) return@forEachInBoundsUnordered false
        val ox = start.x - other.position.x
        val oy = start.y - other.position.y
        val maxPairReach = unit.definition.movementCollision.boundingRadius + other.definition.movementCollision.boundingRadius
        if (abs(ox) > maxPairReach + sweepX || abs(oy) > maxPairReach + sweepY) return@forEachInBoundsUnordered false
        if (hasIgnored && other.unitId in ignoredIds) return@forEachInBoundsUnordered false
        val limit = pairHardCoreSweepFraction(
            unit, other, ox, oy,
            driftX, driftY, driftLenSq, sweepX, sweepY, forceStrict,
        )
        if (limit < 1.0) {
            hit = true
            return@forEachInBoundsUnordered true
        }
        false
    }
    return hit
}

package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import com.rustedwarfare.reforge.core.sim.MapBounds
import com.rustedwarfare.reforge.core.sim.MutableUnit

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

internal fun UnitContact.collectPushRayHits(
    unit: MutableUnit,
    maxEnd: Position,
    baseOffset: Double,
    maxWanted: Double,
    spatialIndex: WorldSpatialIndex,
    ignoredIds: Set<String>,
): List<PushRayHit> {
    val start = unit.position
    if (start == maxEnd || unit.factoryExitPhasing) return emptyList()
    val layer = layer(unit) ?: return emptyList()
    val ownShape = unit.definition.movementCollision
    val ownReach = boundingRadius(ownShape)
    val driftX = maxEnd.x - start.x
    val driftY = maxEnd.y - start.y
    val driftLenSq = driftX * driftX + driftY * driftY
    val sweepX = abs(driftX)
    val sweepY = abs(driftY)
    val minX = minOf(start.x, maxEnd.x) - ownReach
    val maxX = maxOf(start.x, maxEnd.x) + ownReach
    val minY = minOf(start.y, maxEnd.y) - ownReach
    val maxY = maxOf(start.y, maxEnd.y) + ownReach
    val ownCircle = ownShape as? MovementCollisionShape.Circle
    var ownInit = false
    var ownAx = 1.0; var ownAy = 0.0; var ownHs = 0.0; var ownCapR = ownReach
    var hits: ArrayList<PushRayHit>? = null
    spatialIndex.forEachInBoundsUnordered(
        SpatialLayer.fromContact(layer),
        minX, maxX, minY, maxY,
        useBufferRadius = false,
    ) { other ->
        if (unit === other || other.factoryExitPhasing) return@forEachInBoundsUnordered false
        val otherCenter = other.position
        val offsetX = start.x - otherCenter.x
        val offsetY = start.y - otherCenter.y
        val otherShape = other.definition.movementCollision
        val otherReach = other.definition.hardBoundingRadius
        val reach = ownReach + otherReach
        if (abs(offsetX) > reach + sweepX || abs(offsetY) > reach + sweepY) return@forEachInBoundsUnordered false
        if (ignoredIds.isNotEmpty() && other.unitId in ignoredIds) return@forEachInBoundsUnordered false
        if (other.definition.building != null || other.attachment != null) return@forEachInBoundsUnordered false
        val limit = if (ownCircle != null && otherShape is MovementCollisionShape.Circle) {
            if (offsetX * driftX + offsetY * driftY >= 0.0) return@forEachInBoundsUnordered false
            val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
            sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (ownReach + otherReach - rounding).coerceAtLeast(0.0), 1.0)
        } else {
            val reachSq = reach * reach
            val dotOD = offsetX * driftX + offsetY * driftY
            val distSq0 = offsetX * offsetX + offsetY * offsetY
            if (dotOD >= 0.0) {
                if (distSq0 > reachSq) return@forEachInBoundsUnordered false
            } else if (driftLenSq > 0.0) {
                val t = (-dotOD / driftLenSq).coerceAtMost(1.0)
                val px = offsetX + driftX * t
                val py = offsetY + driftY * t
                if (px * px + py * py > reachSq) return@forEachInBoundsUnordered false
            } else if (distSq0 > reachSq) {
                return@forEachInBoundsUnordered false
            }
            if (!ownInit) {
                ownInit = true
                if (ownShape is MovementCollisionShape.Rectangle) {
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
            CapsuleGeometry.sweepEntryPrim(
                offsetX, offsetY, driftX, driftY,
                ownAx, ownAy, ownHs, ownCapR,
                otherAx, otherAy, otherHs, otherCapR,
                rounding, 1.0,
            )
        }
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
internal fun UnitContact.isGrazingContact(unit: MutableUnit, maxEnd: Position, hit: UnitContact.Contact): Boolean {
    if (hit.fraction > 0.0) return false
    val start = unit.position
    val dx = maxEnd.x - start.x
    val dy = maxEnd.y - start.y
    val len = hypot(dx, dy)
    if (len <= 0.0) return false
    val other = hit.blocker
    val ownShape = unit.definition.movementCollision
    val otherShape = other.definition.movementCollision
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
            BuildingOverlapEscape.overlapsProducerFootprint(ground, null, unit, producer)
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
    if (start == requested || unit.factoryExitPhasing || other.factoryExitPhasing) return 1.0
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
    if (start == requested || unit.factoryExitPhasing) return false
    val layer = layer(unit) ?: return false
    val ownShape = unit.definition.movementCollision
    val ownReach = boundingRadius(ownShape)
    val driftX = requested.x - start.x
    val driftY = requested.y - start.y
    val sweepX = abs(driftX)
    val sweepY = abs(driftY)
    val minX = minOf(start.x, requested.x) - ownReach
    val maxX = maxOf(start.x, requested.x) + ownReach
    val minY = minOf(start.y, requested.y) - ownReach
    val maxY = maxOf(start.y, requested.y) + ownReach
    val ownCircle = ownShape as? MovementCollisionShape.Circle
    val driftLenSq = driftX * driftX + driftY * driftY
    var ownInit = false
    var ownAx = 1.0
    var ownAy = 0.0
    var ownHs = 0.0
    var ownCapR = ownReach
    var hit = false
    spatialIndex.forEachInBoundsUnordered(
        SpatialLayer.fromContact(layer),
        minX, maxX, minY, maxY,
        useBufferRadius = false,
    ) { other ->
        if (unit === other || other.factoryExitPhasing) return@forEachInBoundsUnordered false
        val otherCenter = other.position
        val offsetX = start.x - otherCenter.x
        val offsetY = start.y - otherCenter.y
        val otherShape = other.definition.movementCollision
        val otherReach = other.definition.hardBoundingRadius
        val reach = ownReach + otherReach
        if (abs(offsetX) > reach + sweepX || abs(offsetY) > reach + sweepY) return@forEachInBoundsUnordered false
        if (ignoredIds.isNotEmpty() && other.unitId in ignoredIds) return@forEachInBoundsUnordered false
        if (other.definition.building != null || other.attachment != null) return@forEachInBoundsUnordered false
        val limit = if (ownCircle != null && otherShape is MovementCollisionShape.Circle) {
            if (offsetX * driftX + offsetY * driftY >= 0.0) return@forEachInBoundsUnordered false
            val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
            sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (ownReach + otherReach - rounding).coerceAtLeast(0.0), 1.0)
        } else {
            // Exact swept bounding-disk prefilter: if bounding circles never overlap on t in [0, 1],
            // the enclosed capsules/circles cannot collide either (zero sin/cos or UnitContact.Body allocation).
            val reachSq = reach * reach
            val dotOD = offsetX * driftX + offsetY * driftY
            val distSq0 = offsetX * offsetX + offsetY * offsetY
            if (dotOD >= 0.0) {
                if (distSq0 > reachSq) return@forEachInBoundsUnordered false
            } else if (driftLenSq > 0.0) {
                val t = (-dotOD / driftLenSq).coerceAtMost(1.0)
                val px = offsetX + driftX * t
                val py = offsetY + driftY * t
                if (px * px + py * py > reachSq) return@forEachInBoundsUnordered false
            } else if (distSq0 > reachSq) {
                return@forEachInBoundsUnordered false
            }
            if (!ownInit) {
                ownInit = true
                if (ownShape is MovementCollisionShape.Rectangle) {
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
            CapsuleGeometry.sweepEntryPrim(
                offsetX, offsetY, driftX, driftY,
                ownAx, ownAy, ownHs, ownCapR,
                otherAx, otherAy, otherHs, otherCapR,
                rounding, 1.0,
            )
        }
        if (limit < 1.0) {
            hit = true
            return@forEachInBoundsUnordered true
        }
        false
    }
    return hit
}

internal class HardSoftResult {
    var hard: List<UnitContact.Contact> = emptyList()
    var soft: UnitContact.Contact? = null
}

private val hardSoftResultPool = ThreadLocal.withInitial { HardSoftResult() }

/**
 * Single-pass combined hard (simultaneous) + soft (buffered) contact query (`ENG-P026-004`).
 * Scans the spatial index ONCE over the buffered AABB: skips both hard and soft when outside the
 * outer buffered AABB, evaluates hard contacts whenever inside the hard AABB, and tracks the earliest
 * soft contact only while no hard contact has been found (matching exact sequential semantics).
 */
internal fun UnitContact.translationHardAndSoftContacts(
    unit: MutableUnit,
    requested: Position,
    spatialIndex: WorldSpatialIndex,
    canBuffer: ((MutableUnit) -> Boolean)?,
): HardSoftResult {
    val out = hardSoftResultPool.get()
    out.hard = emptyList()
    out.soft = null
    val start = unit.position
    if (start == requested || unit.factoryExitPhasing) return out
    val layer = layer(unit) ?: return out
    val ownHardShape = unit.definition.movementCollision
    val ownBufShape = unit.definition.contactBufferCollision
    val ownHardReach = boundingRadius(ownHardShape)
    val ownBufReach = boundingRadius(ownBufShape)
    val driftX = requested.x - start.x
    val driftY = requested.y - start.y
    val driftLenSq = driftX * driftX + driftY * driftY
    val sweepX = abs(driftX)
    val sweepY = abs(driftY)
    val length = hypot(driftX, driftY)

    var ownHardInit = false; var ownHardAx = 1.0; var ownHardAy = 0.0; var ownHardHs = 0.0; var ownHardCapR = ownHardReach
    var ownBufInit = false; var ownBufAx = 1.0; var ownBufAy = 0.0; var ownBufHs = 0.0; var ownBufCapR = ownBufReach

    var hardFraction = 1.0
    var hardList: ArrayList<UnitContact.Contact>? = null
    var softFraction = 1.0
    var bestSoft: UnitContact.Contact? = null

    val minX = minOf(start.x, requested.x) - ownBufReach
    val maxX = maxOf(start.x, requested.x) + ownBufReach
    val minY = minOf(start.y, requested.y) - ownBufReach
    val maxY = maxOf(start.y, requested.y) + ownBufReach
    val ownHardCircle = ownHardShape is MovementCollisionShape.Circle
    val ownBufCircle = ownBufShape is MovementCollisionShape.Circle

    spatialIndex.forEachInBoundsUnordered(
        SpatialLayer.fromContact(layer),
        minX, maxX, minY, maxY,
        useBufferRadius = true,
    ) { other ->
        if (unit !== other && !other.factoryExitPhasing && other.definition.building == null && other.attachment == null) {
            val otherCenter = other.position
            val offsetX = start.x - otherCenter.x
            val offsetY = start.y - otherCenter.y
            val absOx = abs(offsetX)
            val absOy = abs(offsetY)
            val otherBufShape = other.definition.contactBufferCollision
            val otherBufReach = other.definition.bufferBoundingRadius
            val bufReach = ownBufReach + otherBufReach
            if (absOx <= bufReach + sweepX && absOy <= bufReach + sweepY) {
                // 1. Check hard contact if within hard AABB
                val otherHardShape = other.definition.movementCollision
                val otherHardReach = other.definition.hardBoundingRadius
                val hardReach = ownHardReach + otherHardReach
                if (absOx <= hardReach + sweepX && absOy <= hardReach + sweepY) {
                    val hLimit = if (ownHardCircle && otherHardShape is MovementCollisionShape.Circle) {
                        if (offsetX * driftX + offsetY * driftY >= 0.0) 1.0 else {
                            val rounding = 4.0 * Math.ulp(maxOf(ownHardReach, otherHardReach))
                            sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (hardReach - rounding).coerceAtLeast(0.0), 1.0)
                        }
                    } else {
                        val reachSq = hardReach * hardReach
                        val dotOD = offsetX * driftX + offsetY * driftY
                        val distSq0 = offsetX * offsetX + offsetY * offsetY
                        val mayHit = if (dotOD >= 0.0) distSq0 <= reachSq
                        else if (driftLenSq > 0.0) {
                            val t = (-dotOD / driftLenSq).coerceAtMost(1.0)
                            val px = offsetX + driftX * t
                            val py = offsetY + driftY * t
                            px * px + py * py <= reachSq
                        } else distSq0 <= reachSq
                        if (!mayHit) 1.0 else {
                            if (!ownHardInit) {
                                ownHardInit = true
                                if (ownHardShape is MovementCollisionShape.Rectangle) {
                                    ownHardAx = CapsuleGeometry.spineAxisX(ownHardShape, unit.heading)
                                    ownHardAy = CapsuleGeometry.spineAxisY(ownHardShape, unit.heading)
                                    ownHardHs = ownHardShape.halfSegment
                                    ownHardCapR = ownHardShape.capRadius
                                }
                            }
                            val oAx: Double; val oAy: Double; val oHs: Double; val oCapR: Double
                            when (otherHardShape) {
                                is MovementCollisionShape.Circle -> { oAx = 1.0; oAy = 0.0; oHs = 0.0; oCapR = otherHardShape.radius }
                                is MovementCollisionShape.Rectangle -> {
                                    oAx = CapsuleGeometry.spineAxisX(otherHardShape, other.heading)
                                    oAy = CapsuleGeometry.spineAxisY(otherHardShape, other.heading)
                                    oHs = otherHardShape.halfSegment
                                    oCapR = otherHardShape.capRadius
                                }
                            }
                            val rounding = 4.0 * Math.ulp(maxOf(ownHardReach, otherHardReach))
                            CapsuleGeometry.sweepEntryPrim(
                                offsetX, offsetY, driftX, driftY,
                                ownHardAx, ownHardAy, ownHardHs, ownHardCapR,
                                oAx, oAy, oHs, oCapR,
                                rounding, 1.0,
                            )
                        }
                    }
                    if (hLimit < 1.0) {
                        val list = hardList ?: ArrayList<UnitContact.Contact>(4).also { hardList = it }
                        val tol = positionRoundoff(start, otherCenter)
                        if (list.isEmpty()) {
                            hardFraction = hLimit
                            list.add(UnitContact.Contact(hLimit, other))
                        } else if (hLimit < hardFraction) {
                            hardFraction = hLimit
                            var wi = 0
                            for (ri in 0 until list.size) {
                                val existing = list[ri]
                                if ((existing.fraction - hardFraction) * length <= positionRoundoff(start, existing.blocker.position)) {
                                    list[wi++] = existing
                                }
                            }
                            while (list.size > wi) list.removeAt(list.size - 1)
                            list.add(UnitContact.Contact(hLimit, other))
                        } else if ((hLimit - hardFraction) * length <= tol) {
                            list.add(UnitContact.Contact(hLimit, other))
                        }
                    }
                }

                // 2. Track soft (buffered) contact only while no hard contact has been found.
                // When both units have identical hard and buffer shapes, step 1 already proved hLimit == 1.0
                // on the exact same geometry so sLimit is mathematically guaranteed to be 1.0.
                if (hardList == null && (ownHardShape !== ownBufShape || otherHardShape !== otherBufShape) && (canBuffer == null || canBuffer(other))) {
                    val sLimit = if (ownBufCircle && otherBufShape is MovementCollisionShape.Circle) {
                        if (offsetX * driftX + offsetY * driftY >= 0.0) 1.0 else {
                            val rounding = 4.0 * Math.ulp(maxOf(ownBufReach, otherBufReach))
                            sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (bufReach - rounding).coerceAtLeast(0.0), 1.0)
                        }
                    } else {
                        val reachSq = bufReach * bufReach
                        val dotOD = offsetX * driftX + offsetY * driftY
                        val distSq0 = offsetX * offsetX + offsetY * offsetY
                        val mayHit = if (dotOD >= 0.0) distSq0 <= reachSq
                        else if (driftLenSq > 0.0) {
                            val t = (-dotOD / driftLenSq).coerceAtMost(1.0)
                            val px = offsetX + driftX * t
                            val py = offsetY + driftY * t
                            px * px + py * py <= reachSq
                        } else distSq0 <= reachSq
                        if (!mayHit) 1.0 else {
                            if (!ownBufInit) {
                                ownBufInit = true
                                if (ownBufShape is MovementCollisionShape.Rectangle) {
                                    ownBufAx = CapsuleGeometry.spineAxisX(ownBufShape, unit.heading)
                                    ownBufAy = CapsuleGeometry.spineAxisY(ownBufShape, unit.heading)
                                    ownBufHs = ownBufShape.halfSegment
                                    ownBufCapR = ownBufShape.capRadius
                                }
                            }
                            val oAx: Double; val oAy: Double; val oHs: Double; val oCapR: Double
                            when (otherBufShape) {
                                is MovementCollisionShape.Circle -> { oAx = 1.0; oAy = 0.0; oHs = 0.0; oCapR = otherBufShape.radius }
                                is MovementCollisionShape.Rectangle -> {
                                    oAx = CapsuleGeometry.spineAxisX(otherBufShape, other.heading)
                                    oAy = CapsuleGeometry.spineAxisY(otherBufShape, other.heading)
                                    oHs = otherBufShape.halfSegment
                                    oCapR = otherBufShape.capRadius
                                }
                            }
                            val rounding = 4.0 * Math.ulp(maxOf(ownBufReach, otherBufReach))
                            CapsuleGeometry.sweepEntryPrim(
                                offsetX, offsetY, driftX, driftY,
                                ownBufAx, ownBufAy, ownBufHs, ownBufCapR,
                                oAx, oAy, oHs, oCapR,
                                rounding, 1.0,
                            )
                        }
                    }
                    if (sLimit < 1.0) {
                        val cur = bestSoft
                        if (cur == null || sLimit < softFraction ||
                            (sLimit == softFraction && other.updateKey < cur.blocker.updateKey)
                        ) {
                            softFraction = sLimit
                            bestSoft = UnitContact.Contact(sLimit, other)
                        }
                    }
                }
            }
        }
        false
    }

    val list = hardList
    if (list != null) {
        if (list.size > 1) {
            var wi = 0
            for (ri in 0 until list.size) {
                val existing = list[ri]
                if ((existing.fraction - hardFraction) * length <= positionRoundoff(start, existing.blocker.position)) {
                    list[wi++] = existing
                }
            }
            while (list.size > wi) list.removeAt(list.size - 1)
            if (list.size > 1) list.sortBy { it.blocker.updateKey }
        }
        out.hard = list
        out.soft = null
    } else {
        out.hard = emptyList()
        out.soft = bestSoft
    }
    return out
}


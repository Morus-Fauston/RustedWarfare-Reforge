package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.tactics.approach
import com.rustedwarfare.reforge.core.sim.immutable

import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementProfile
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt


internal fun LocomotionModule.samePassableComponent(terrain: PlanningTerrain, a: Position, b: Position): Boolean {
    val w = terrain.widthTiles
    val h = terrain.heightTiles
    val ac = floor(a.x / terrain.tileWidth).toInt().coerceIn(0, w - 1)
    val ar = floor(a.y / terrain.tileHeight).toInt().coerceIn(0, h - 1)
    val bc = floor(b.x / terrain.tileWidth).toInt().coerceIn(0, w - 1)
    val br = floor(b.y / terrain.tileHeight).toInt().coerceIn(0, h - 1)
    if (terrain.isBlocked(ac, ar) || terrain.isBlocked(bc, br)) return true
    return terrain.isCellConnected(ac, ar, bc, br)
}


/** Half-width of [shape] projected onto the lateral axis [rightVec] perpendicular to travel. */
internal fun LocomotionModule.transverseHalfWidth(shape: MovementCollisionShape, headingDeg: Double, rightVec: LocomotionModule.Vec2): Double =
    when (shape) {
        is MovementCollisionShape.Circle -> shape.radius
        is MovementCollisionShape.Rectangle -> {
            val ax = CapsuleGeometry.spineAxisX(shape, headingDeg)
            val ay = CapsuleGeometry.spineAxisY(shape, headingDeg)
            abs(ax * rightVec.x + ay * rightVec.y) * shape.halfSegment + shape.capRadius
        }
    }

internal fun LocomotionModule.estimateRayClearDistance(
    terrain: PlanningTerrain,
    pos: Position,
    rightVec: LocomotionModule.Vec2,
    sign: Double,
    maxReachOverride: Double = Double.NaN,
): Double {
    val cf = terrain.clearanceField()
    val isSub1 = cf.width == terrain.widthTiles && cf.height == terrain.heightTiles
    val minTile = min(terrain.tileWidth.toDouble(), terrain.tileHeight.toDouble())
    val maxReach = if (maxReachOverride.isFinite()) maxReachOverride else minTile * 5.0
    return estimateRayClearDistanceXY(terrain, cf, isSub1, pos.x, pos.y, rightVec, sign, maxReach)
}

internal fun LocomotionModule.estimateRayClearDistanceXY(
    terrain: PlanningTerrain,
    cf: TerrainClearanceField,
    isSub1: Boolean,
    posX: Double,
    posY: Double,
    rightVec: LocomotionModule.Vec2,
    sign: Double,
    maxReach: Double,
): Double = estimateRayClearDistancePrim(terrain, cf, isSub1, posX, posY, rightVec.x, rightVec.y, sign, maxReach)

internal fun LocomotionModule.estimateRayClearDistancePrim(
    terrain: PlanningTerrain,
    cf: TerrainClearanceField,
    isSub1: Boolean,
    posX: Double,
    posY: Double,
    rightX: Double,
    rightY: Double,
    sign: Double,
    maxReach: Double,
): Double {
    val w = terrain.widthTiles
    val h = terrain.heightTiles
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val worldW = w * tw
    val worldH = h * th
    val minTile = min(tw, th)
    val pCol = floor(posX / tw).toInt().coerceIn(0, w - 1)
    val pRow = floor(posY / th).toInt().coerceIn(0, h - 1)
    val startRings = if (isSub1) cf.clearanceRingsAt(pRow * w + pCol) else terrain.clearanceRings(pCol, pRow)
    val safeRings = kotlin.math.ceil(maxReach / minTile).toInt() + 2
    if (startRings >= safeRings &&
        posX > maxReach && posX < worldW - maxReach &&
        posY > maxReach && posY < worldH - maxReach
    ) {
        return maxReach
    }
    val step = minTile * 0.5
    val rdx = rightX * sign
    val rdy = rightY * sign
    var d = step
    while (d <= maxReach) {
        val px = posX + rdx * d
        val py = posY + rdy * d
        if (px <= 0.0 || px >= worldW || py <= 0.0 || py >= worldH) return d - step * 0.5
        val col = floor(px / tw).toInt().coerceIn(0, w - 1)
        val row = floor(py / th).toInt().coerceIn(0, h - 1)
        val blocked = if (isSub1) cf.clearanceRingsAt(row * w + col) == 0 else terrain.isBlocked(col, row)
        if (blocked) {
            val loX = col * tw
            val hiX = loX + tw
            val loY = row * th
            val hiY = loY + th
            val cx = posX.coerceIn(loX, hiX)
            val cy = posY.coerceIn(loY, hiY)
            val dx = posX - cx
            val dy = posY - cy
            return sqrt(dx * dx + dy * dy)
        }
        d += step
    }
    return maxReach
}

internal fun LocomotionModule.estimateSideClearAtXY(
    terrain: PlanningTerrain,
    cf: TerrainClearanceField,
    isSub1: Boolean,
    posX: Double,
    posY: Double,
    rightVec: LocomotionModule.Vec2,
    sign: Double,
    maxReach: Double,
): Double = estimateSideClearAtPrim(terrain, cf, isSub1, posX, posY, rightVec.x, rightVec.y, sign, maxReach)

internal fun LocomotionModule.estimateSideClearAtPrim(
    terrain: PlanningTerrain,
    cf: TerrainClearanceField,
    isSub1: Boolean,
    posX: Double,
    posY: Double,
    rightX: Double,
    rightY: Double,
    sign: Double,
    maxReach: Double,
): Double {
    val w = terrain.widthTiles
    val h = terrain.heightTiles
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val worldW = w * tw
    val worldH = h * th
    if (posX <= 0.0 || posX >= worldW || posY <= 0.0 || posY >= worldH) return 0.0
    val col = floor(posX / tw).toInt().coerceIn(0, w - 1)
    val row = floor(posY / th).toInt().coerceIn(0, h - 1)
    val blocked = if (isSub1) cf.clearanceRingsAt(row * w + col) == 0 else terrain.isBlocked(col, row)
    if (blocked) return 0.0
    return max(0.0, estimateRayClearDistancePrim(terrain, cf, isSub1, posX, posY, rightX, rightY, sign, maxReach))
}

internal fun LocomotionModule.estimateTransverseClearanceWorldWithSides(
    terrain: PlanningTerrain,
    pos: Position,
    rightVec: LocomotionModule.Vec2,
    scratch: LocomotionModule.Scratch,
): Double {
    val w = terrain.widthTiles
    val h = terrain.heightTiles
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val minTile = min(tw, th)
    val maxReach = minTile * 5.0
    val margin = maxReach + minTile
    val worldW = w * tw
    val worldH = h * th
    val cf = terrain.clearanceField()
    val isSub1 = cf.width == w && cf.height == h
    if (pos.x > margin && pos.x < worldW - margin && pos.y > margin && pos.y < worldH - margin) {
        val pCol = floor(pos.x / tw).toInt().coerceIn(0, w - 1)
        val pRow = floor(pos.y / th).toInt().coerceIn(0, h - 1)
        val rings = if (isSub1) cf.clearanceRingsAt(pRow * w + pCol) else terrain.clearanceRings(pCol, pRow)
        if (rings >= 8) {
            scratch.ownLeftClear = maxReach
            scratch.ownRightClear = maxReach
            return 2.0 * maxReach
        }
    }
    val fwdX = rightVec.y
    val fwdY = -rightVec.x
    val lHere = estimateSideClearAtXY(terrain, cf, isSub1, pos.x, pos.y, rightVec, -1.0, maxReach)
    val rHere = estimateSideClearAtXY(terrain, cf, isSub1, pos.x, pos.y, rightVec, 1.0, maxReach)
    scratch.ownLeftClear = lHere
    scratch.ownRightClear = rHere
    val bx = pos.x - fwdX * minTile
    val by = pos.y - fwdY * minTile
    val ax = pos.x + fwdX * minTile
    val ay = pos.y + fwdY * minTile
    val lBehind = estimateSideClearAtXY(terrain, cf, isSub1, bx, by, rightVec, -1.0, maxReach)
    val lAhead = estimateSideClearAtXY(terrain, cf, isSub1, ax, ay, rightVec, -1.0, maxReach)
    val rBehind = estimateSideClearAtXY(terrain, cf, isSub1, bx, by, rightVec, 1.0, maxReach)
    val rAhead = estimateSideClearAtXY(terrain, cf, isSub1, ax, ay, rightVec, 1.0, maxReach)
    val medLeft = max(min(lBehind, lHere), min(max(lBehind, lHere), lAhead))
    val medRight = max(min(rBehind, rHere), min(max(rBehind, rHere), rAhead))
    return medLeft + medRight
}

/**
 * Measures the actual perpendicular passable width across [rightVec] around [pos] on [terrain] in O(1),
 * taking the per-side median across `(pos - fwd*tile, pos, pos + fwd*tile)` so 2-tile/3-tile lanes and
 * 1-tile-thick gates stay wide while single-tile T-junction pockets or staggered chicanes inside a 1-tile
 * canal do not masquerade as multi-lane corridors.
 */
internal fun LocomotionModule.estimateTransverseClearanceWorld(
    terrain: PlanningTerrain,
    pos: Position,
    rightVec: LocomotionModule.Vec2,
): Double = estimateTransverseClearanceWorldXY(terrain, pos.x, pos.y, rightVec.x, rightVec.y)

internal fun LocomotionModule.estimateTransverseClearanceWorldXY(
    terrain: PlanningTerrain,
    posX: Double,
    posY: Double,
    rightX: Double,
    rightY: Double,
): Double {
    val w = terrain.widthTiles
    val h = terrain.heightTiles
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val minTile = min(tw, th)
    val maxReach = minTile * 5.0
    val margin = maxReach + minTile
    val worldW = w * tw
    val worldH = h * th
    val cf = terrain.clearanceField()
    val isSub1 = cf.width == w && cf.height == h
    if (posX > margin && posX < worldW - margin && posY > margin && posY < worldH - margin) {
        val pCol = floor(posX / tw).toInt().coerceIn(0, w - 1)
        val pRow = floor(posY / th).toInt().coerceIn(0, h - 1)
        val rings = if (isSub1) cf.clearanceRingsAt(pRow * w + pCol) else terrain.clearanceRings(pCol, pRow)
        if (rings >= 8) {
            return 2.0 * maxReach
        }
    }
    val fwdX = rightY
    val fwdY = -rightX
    val bx = posX - fwdX * minTile
    val by = posY - fwdY * minTile
    val ax = posX + fwdX * minTile
    val ay = posY + fwdY * minTile
    val lHere = estimateSideClearAtPrim(terrain, cf, isSub1, posX, posY, rightX, rightY, -1.0, maxReach)
    val lBehind = estimateSideClearAtPrim(terrain, cf, isSub1, bx, by, rightX, rightY, -1.0, maxReach)
    val lAhead = estimateSideClearAtPrim(terrain, cf, isSub1, ax, ay, rightX, rightY, -1.0, maxReach)
    val rHere = estimateSideClearAtPrim(terrain, cf, isSub1, posX, posY, rightX, rightY, 1.0, maxReach)
    val rBehind = estimateSideClearAtPrim(terrain, cf, isSub1, bx, by, rightX, rightY, 1.0, maxReach)
    val rAhead = estimateSideClearAtPrim(terrain, cf, isSub1, ax, ay, rightX, rightY, 1.0, maxReach)
    val medLeft = max(min(lBehind, lHere), min(max(lBehind, lHere), lAhead))
    val medRight = max(min(rBehind, rHere), min(max(rBehind, rHere), rAhead))
    return medLeft + medRight
}

internal fun LocomotionModule.estimateLocalClearanceWorldXY(
    terrain: PlanningTerrain,
    posX: Double,
    posY: Double,
): Double {
    val worldW = terrain.widthTiles * terrain.tileWidth.toDouble()
    val worldH = terrain.heightTiles * terrain.tileHeight.toDouble()
    val borderClear = 2.0 * min(min(posX, worldW - posX), min(posY, worldH - posY)).coerceAtLeast(0.0)
    val hSpan = estimateTransverseClearanceWorldXY(terrain, posX, posY, 1.0, 0.0)
    val vSpan = estimateTransverseClearanceWorldXY(terrain, posX, posY, 0.0, 1.0)
    return min(borderClear, min(hSpan, vSpan))
}

internal fun LocomotionModule.estimateLocalClearanceWorldImpl(terrain: PlanningTerrain, pos: Position): Double =
    estimateLocalClearanceWorldXY(terrain, pos.x, pos.y)


/**
 * Computes a deterministic side-clearing staging aim outside a single-lane narrow mouth for a unit
 * denied entry by opposing traffic (`PassageAdmission`).
 */
internal fun LocomotionModule.computeNarrowMouthStagingAim(
    host: UnitMovementHost,
    unit: MutableUnit,
    terrain: PlanningTerrain,
): Position? {
    val entry = unit.passageEntry ?: return null
    if (entry.admitted || entry.entered) return null
    if (unit.definition.movementCollision is MovementCollisionShape.Rectangle) return null
    if (unit.followsManeuverRoute) return null
    val movement = UnitLocomotion.movement(unit)
    if (movement.type == MovementType.WATER && movement.maxTurnSpeed < 2.5) return null
    val mouth = entry.passage.mouths[entry.side]
    val radius = max(1.0, unit.definition.movementCollision.boundingRadius)
    val terrainR = max(0.0, UnitLocomotion.terrainPassabilityRadius(unit, terrain.tileWidth, terrain.tileHeight))
    val tile = max(terrain.tileWidth, terrain.tileHeight).toDouble()
    val depthOutside = mouth.depth(unit.position)
    val across = if (mouth.horizontal) unit.position.y else unit.position.x
    val mouthClearBand = max(radius * 1.85, tile * 0.8)
    val outletReach = max(entry.passage.width * 2.5, radius * 4.5)
    if (depthOutside < radius * 0.25 || depthOutside > outletReach) return null
    val obstructingOutlet = across >= mouth.low - mouthClearBand && across <= mouth.high + mouthClearBand
    if (!obstructingOutlet) return null

    val passageTerrain = entry.terrain
    if (passageTerrain !== terrain) return null

    val mouthCenterAcross = (mouth.low + mouth.high) * 0.5
    val mouthOutsideAnchor = mouth.plane + mouth.outward * max(radius * 1.1, 6.0)
    val mouthApproachTarget = if (mouth.horizontal) Position(mouthOutsideAnchor, mouthCenterAcross)
    else Position(mouthCenterAcross, mouthOutsideAnchor)

    val gateCap = max(depthOutside, tile + radius * 0.85)
    val stageDepth = min(max(depthOutside, radius * 1.9 + 3.0), gateCap)
    val desiredPlane = mouth.plane + mouth.outward * stageDepth
    val margin = max(radius * 2.2 + 6.0, tile * 0.95 + radius)
    val preferHigh = (mouth.horizontal && mouth.outward < 0) || (!mouth.horizontal && mouth.outward > 0)
    val firstAcross = if (preferHigh) mouth.high + margin else mouth.low - margin
    val secondAcross = if (preferHigh) mouth.low - margin else mouth.high + margin

    fun makePos(planeCoord: Double, acrossCoord: Double): Position =
        if (mouth.horizontal) Position(planeCoord, acrossCoord) else Position(acrossCoord, planeCoord)

    val routeR = host.routeRadius(unit)
    val checkR = if (terrainR > 0.0) terrainR * 0.98 else radius * 0.95
    for (cIdx in 0 until 4) {
        val cand = when (cIdx) {
            0 -> makePos(desiredPlane, firstAcross)
            1 -> makePos(desiredPlane, secondAcross)
            2 -> makePos(mouth.plane + mouth.outward * min(stageDepth + radius * 1.25, gateCap), firstAcross)
            else -> makePos(mouth.plane + mouth.outward * min(stageDepth + radius * 1.25, gateCap), secondAcross)
        }
        if (mouth.depth(cand) < radius * 0.9) continue
        if (isPointClearOnTerrain(terrain, cand, checkR) &&
            PlanningSegmentClearance.allows(terrain, unit.position, cand, routeR) &&
            PlanningSegmentClearance.allows(terrain, cand, mouthApproachTarget, routeR)
        ) {
            val distSq = ScreenPlane.distanceSquared(unit.position, cand)
            if (distSq > 9.0) return cand
        }
    }
    return null
}

/**
 * Re-aligns an admitted circular unit onto the centerline of a contended single-lane mouth
 * before entry (whether it previously side-stepped while waiting or was nudged off-center
 * by exiting opposing traffic). Unopposed / same-direction traffic has `passageEntry == null`
 * and never receives any mouth-pulling override.
 */
internal fun LocomotionModule.alignNarrowMouthReentryAim(
    unit: MutableUnit,
    plannedAim: Position,
): Position {
    val entry = unit.passageEntry ?: return plannedAim
    if (!entry.admitted || entry.entered) return plannedAim
    val shape = unit.definition.movementCollision as? MovementCollisionShape.Circle ?: return plannedAim
    val mouth = entry.passage.mouths[entry.side]
    val depth = mouth.depth(unit.position)
    if (depth < 0.0) return plannedAim
    if (mouth.depth(plannedAim) >= depth) return plannedAim
    val mid = (mouth.low + mouth.high) * 0.5
    val across = if (mouth.horizontal) unit.position.y else unit.position.x
    val halfSpan = (mouth.high - mouth.low) * 0.5
    val baseClearance = max(1.0, halfSpan - shape.radius * 0.95)
    val turnLead = abs(unit.speed) * 1.65
    val clearance = min(halfSpan * 0.45, baseClearance + turnLead)
    if (abs(across - mid) <= clearance) return plannedAim
    val anchorDepth = if (abs(across - mid) > shape.radius * 0.75) {
        max(shape.radius * 2.35 + 4.0, min(depth, shape.radius * 2.8 + 4.0))
    } else {
        max(shape.radius * 1.15, min(depth, shape.radius * 1.8 + 4.0))
    }
    val anchorPlane = mouth.plane + mouth.outward * anchorDepth
    return if (mouth.horizontal) Position(anchorPlane, mid) else Position(mid, anchorPlane)
}

/** Independent AIR-layer lightweight 2D Boids soft separation (allocation-free via scratch buffer). */
internal fun LocomotionModule.solveAirSoftSeparation(
    host: UnitMovementHost,
    unit: MutableUnit,
    movement: MovementProfile,
    desiredTarget: Position?,
    maximumSpeed: Double,
    delta: Double,
): LocomotionModule.Vec2? {
    if (!host.kinematicsConfig.enableSoftSeparation) return null
    if (maximumSpeed <= LocomotionModule.EPS || delta <= 0.0) return null
    if (unit.carriedBy != null || unit.attachment != null || unit.birthRemaining > 0f) return null
    val flight = movement.flight
    if (desiredTarget == null && unit.moveArrival == null && unit.originMoveId == null) return null
    if (flight != null && unit.moveTarget == null && (flight.landWhenStationary || unit.definition.attackMovement == AttackMovementProfile.BOMBER)) {
        if (unit.flightIdleTime > 2.5f || unit.height < flight.targetHeight * 0.6) return null
    }
    if (unit.definition.attackMovement == AttackMovementProfile.BOMBER && unit.bomberApproach != null) {
        return null
    }

    val hardR = max(6.0, max(unit.definition.radius, unit.definition.movementCollision.boundingRadius))
    val sepRadius = max(hardR * 4.0, 56.0)
    val scratch = LocomotionModule.scratchPool.get()
    host.spatialIndex.ensureFrozenReady()
    val soa = host.spatialIndex.soaSnapshot()
    val ownSlot = host.spatialIndex.navSlotOf(unit.unitId)
    val airSlots = scratch.airPeerSlots
    val ownOwner = unit.ownerPlayerId
    val neighborCount = host.spatialIndex.queryFrozenSlotsTopKInto(
        observer = unit,
        layer = SpatialLayer.AIR,
        radius = sepRadius,
        limit = 16,
        includeBufferPadding = false,
        outSlots = airSlots,
        outDistSq = scratch.airDistSq,
        observerSlot = ownSlot,
    ) { s, slot ->
        s.ownerPlayerIds[slot] == ownOwner
    }
    if (neighborCount == 0) return null

    val ownX = if (ownSlot >= 0) soa.posX[ownSlot] else unit.position.x
    val ownY = if (ownSlot >= 0) soa.posY[ownSlot] else unit.position.y
    var pushX = 0.0
    var pushY = 0.0
    var maxOverlapRatio = 0.0
    var count = 0

    for (i in 0 until neighborCount) {
        val pSlot = airSlots[i]
        val fth = soa.flightTargetHeight[pSlot]
        if (fth > 0.0 && soa.height[pSlot] < fth * 0.5) continue
        val peerR = max(6.0, max(soa.definitionRadius[pSlot], soa.hardRadius[pSlot]))
        val px = soa.posX[pSlot]
        val py = soa.posY[pSlot]
        val dx = ownX - px
        val dy = ownY - py
        val dist = hypot(dx, dy)
        val combinedHard = hardR + peerR
        val comfort = max(combinedHard + 8.0, combinedHard * 1.25)
        if (dist >= comfort) continue
        val closeness = clamp((comfort - dist) / max(1.0, comfort), 0.0, 1.0)
        val overlapRatio = if (dist < combinedHard + 4.0) clamp((combinedHard + 4.0 - dist) / max(1.0, combinedHard), 0.0, 1.0) else 0.0
        if (overlapRatio > maxOverlapRatio) maxOverlapRatio = overlapRatio
        val dirX: Double
        val dirY: Double
        if (dist > 1e-4) {
            dirX = dx / dist
            dirY = dy / dist
        } else {
            val slotAngle = (stableTieHash(unit.updateKey) * 137.508) % 360.0
            val rad = Math.toRadians(slotAngle)
            dirX = cos(rad)
            dirY = sin(rad)
        }
        val rallyFactor = if (desiredTarget != null) {
            val ownGoalDist = hypot(ownX - desiredTarget.x, ownY - desiredTarget.y)
            val peerGoalDist = hypot(px - desiredTarget.x, py - desiredTarget.y)
            if (ownGoalDist + hardR * 0.25 < peerGoalDist && overlapRatio <= 0.0) 0.35 else 1.0
        } else 1.0
        val w = (closeness * (0.55 + 0.75 * closeness) + overlapRatio * 2.4) * rallyFactor
        pushX += dirX * w
        pushY += dirY * w
        count++
    }
    if (count == 0) return null

    val pushLen = hypot(pushX, pushY)
    if (pushLen <= 1e-4) return null

    val maxSepSpeed = if (desiredTarget == null) {
        maximumSpeed * (0.65 + 0.55 * maxOverlapRatio)
    } else {
        maximumSpeed * (1.05 + 0.45 * maxOverlapRatio)
    }
    val gain = if (desiredTarget == null) 1.15 else 1.55
    val scaleMag = min(maxSepSpeed, pushLen * maximumSpeed * gain)
    return LocomotionModule.Vec2(pushX / pushLen * scaleMag, pushY / pushLen * scaleMag)
}

internal fun LocomotionModule.isAirRallyRingArrived(
    host: UnitMovementHost,
    unit: MutableUnit,
    target: Position,
): Boolean {
    val hardR = max(6.0, max(unit.definition.radius, unit.definition.movementCollision.boundingRadius))
    val distToTarget = hypot(unit.position.x - target.x, unit.position.y - target.y)
    val outerRing = max(hardR * 12.0, 140.0)
    if (distToTarget > outerRing) return false
    val scratch = LocomotionModule.scratchPool.get()
    host.spatialIndex.ensureFrozenReady()
    val soa = host.spatialIndex.soaSnapshot()
    val ownSlot = host.spatialIndex.navSlotOf(unit.unitId)
    val airSlots = scratch.airPeerSlots
    val ownOwner = unit.ownerPlayerId
    val peerCount = host.spatialIndex.queryFrozenSlotsTopKInto(
        observer = unit,
        layer = SpatialLayer.AIR,
        radius = outerRing + hardR * 3.0,
        limit = 24,
        includeBufferPadding = false,
        outSlots = airSlots,
        outDistSq = scratch.airDistSq,
        observerSlot = ownSlot,
    ) { s, slot ->
        s.ownerPlayerIds[slot] == ownOwner
    }
    if (peerCount == 0) return false
    var innerCount = 0
    var closestPeerDistToTarget = Double.POSITIVE_INFINITY
    var nearestPeerClearRatio = Double.POSITIVE_INFINITY
    var blockingPeerAhead = false
    val ownX = if (ownSlot >= 0) soa.posX[ownSlot] else unit.position.x
    val ownY = if (ownSlot >= 0) soa.posY[ownSlot] else unit.position.y
    val toTargetX = target.x - ownX
    val toTargetY = target.y - ownY
    val toTargetLen = max(1e-4, hypot(toTargetX, toTargetY))
    val maxSpeed = max(0.5, UnitLocomotion.effectiveMaximumSpeed(unit, UnitLocomotion.movement(unit)))
    val ownAirVel = frozenVelocitySoa(soa, ownSlot, unit)
    val closingSpeed = (ownAirVel.x * toTargetX + ownAirVel.y * toTargetY) / toTargetLen
    for (i in 0 until peerCount) {
        val pSlot = airSlots[i]
        val fth = soa.flightTargetHeight[pSlot]
        if (fth > 0.0 && soa.height[pSlot] < fth * 0.5) continue
        val peerR = max(6.0, max(soa.definitionRadius[pSlot], soa.hardRadius[pSlot]))
        val px = soa.posX[pSlot]
        val py = soa.posY[pSlot]
        val peerDistToTarget = hypot(px - target.x, py - target.y)
        if (peerDistToTarget < closestPeerDistToTarget) closestPeerDistToTarget = peerDistToTarget
        val peerArrived = !soa.hasMoveOrder(pSlot)
        if (peerDistToTarget < distToTarget - hardR * 0.15) {
            innerCount++
        }
        val pairDist = hypot(px - ownX, py - ownY)
        val combinedHard = hardR + peerR
        val ratio = pairDist / max(1.0, combinedHard)
        if (ratio < nearestPeerClearRatio) nearestPeerClearRatio = ratio
        val comfort = max(combinedHard + 14.0, combinedHard * 1.50)
        if (pairDist < comfort) {
            val fwd = ((px - ownX) * toTargetX + (py - ownY) * toTargetY) / toTargetLen
            val peerSpd = hypot(soa.flightVelX[pSlot], soa.flightVelY[pSlot])
            if (fwd > 0.0 && (peerArrived || peerSpd < 0.35 * maxSpeed)) {
                blockingPeerAhead = true
            }
        }
    }
    val centerClaimed = closestPeerDistToTarget <= max(hardR * 1.8, 22.0)
    if (!centerClaimed) return false
    val ringCap = when {
        innerCount >= 12 -> max(hardR * 8.5, 128.0)
        innerCount >= 6 -> max(hardR * 6.5, 98.0)
        innerCount >= 2 -> max(hardR * 4.6, 70.0)
        innerCount >= 1 -> max(hardR * 3.2, 48.0)
        else -> return false
    }
    return distToTarget <= ringCap &&
        nearestPeerClearRatio >= 0.90 &&
        (blockingPeerAhead || closingSpeed < 0.30 * maxSpeed)
}

internal fun LocomotionModule.isPointClearOnTerrain(terrain: PlanningTerrain, p: Position, radius: Double): Boolean =
    isPointClearOnTerrain(terrain, p.x, p.y, radius)

internal fun LocomotionModule.isPointClearOnTerrain(terrain: PlanningTerrain, px: Double, py: Double, radius: Double): Boolean {
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val mapW = terrain.widthTiles * tw
    val mapH = terrain.heightTiles * th
    if (px < radius || px > mapW - radius || py < radius || py > mapH - radius) return false
    val c0 = floor((px - radius) / tw).toInt().coerceIn(0, terrain.widthTiles - 1)
    val c1 = floor((px + radius) / tw).toInt().coerceIn(0, terrain.widthTiles - 1)
    val r0 = floor((py - radius) / th).toInt().coerceIn(0, terrain.heightTiles - 1)
    val r1 = floor((py + radius) / th).toInt().coerceIn(0, terrain.heightTiles - 1)
    for (r in r0..r1) {
        val minY = r * th
        val maxY = minY + th
        for (c in c0..c1) {
            if (!terrain.isBlocked(c, r)) continue
            val minX = c * tw
            val maxX = minX + tw
            val cx = px.coerceIn(minX, maxX)
            val cy = py.coerceIn(minY, maxY)
            val dx = px - cx
            val dy = py - cy
            if (dx * dx + dy * dy < radius * radius) return false
        }
    }
    return true
}


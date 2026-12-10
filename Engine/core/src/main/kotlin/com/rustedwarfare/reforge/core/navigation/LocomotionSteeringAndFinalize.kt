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


internal fun LocomotionModule.resolvePairCanPass(
    scratch: LocomotionModule.Scratch,
    terrain: PlanningTerrain,
    peerX: Double,
    peerY: Double,
    rightVec: LocomotionModule.Vec2,
    sideBySideSpan: Double,
): Boolean {
    val s = scratch.pairSpanState
    if (s != 0) return s == 2
    val ok = peerHasTransverseSpan(terrain, peerX, peerY, rightVec, sideBySideSpan)
    scratch.pairSpanState = if (ok) 2 else 1
    return ok
}

internal fun LocomotionModule.peerHasTransverseSpan(
    terrain: PlanningTerrain,
    peerX: Double,
    peerY: Double,
    rightVec: LocomotionModule.Vec2,
    sideBySideSpan: Double,
): Boolean {
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val minTile = min(tw, th)
    val halfSpan = sideBySideSpan * 0.5
    val neededRings = kotlin.math.ceil(halfSpan / minTile).toInt() + 2
    val w = terrain.widthTiles
    val h = terrain.heightTiles
    val pCol = floor(peerX / tw).toInt().coerceIn(0, w - 1)
    val pRow = floor(peerY / th).toInt().coerceIn(0, h - 1)
    val margin = halfSpan + minTile
    val worldW = w * tw
    val worldH = h * th
    val cf = terrain.clearanceField()
    val isSub1 = cf.width == w && cf.height == h
    val centerRings = if (isSub1) cf.clearanceRingsAt(pRow * w + pCol) else terrain.clearanceRings(pCol, pRow)
    if (centerRings >= neededRings &&
        peerX > margin && peerX < worldW - margin &&
        peerY > margin && peerY < worldH - margin
    ) {
        return true
    }
    // Keep `capReach` an exact multiple of `step = minTile * 0.5` so walls near `sideBySideSpan`
    // are never stepped past by `estimateRayClearDistanceXY`.
    val capReach = minTile * 5.0
    val fwdX = rightVec.y
    val fwdY = -rightVec.x
    val bx = peerX - fwdX * minTile
    val by = peerY - fwdY * minTile
    val lHere = estimateSideClearAtXY(terrain, cf, isSub1, peerX, peerY, rightVec, -1.0, capReach)
    val rHere = estimateSideClearAtXY(terrain, cf, isSub1, peerX, peerY, rightVec, 1.0, capReach)
    val lBehind = estimateSideClearAtXY(terrain, cf, isSub1, bx, by, rightVec, -1.0, capReach)
    val rBehind = estimateSideClearAtXY(terrain, cf, isSub1, bx, by, rightVec, 1.0, capReach)
    if (min(lHere, lBehind) + min(rHere, rBehind) >= sideBySideSpan) return true
    if (max(lHere, lBehind) + max(rHere, rBehind) < sideBySideSpan) return false
    val ax = peerX + fwdX * minTile
    val ay = peerY + fwdY * minTile
    val lAhead = estimateSideClearAtXY(terrain, cf, isSub1, ax, ay, rightVec, -1.0, capReach)
    val rAhead = estimateSideClearAtXY(terrain, cf, isSub1, ax, ay, rightVec, 1.0, capReach)
    val medLeft = max(min(lBehind, lHere), min(max(lBehind, lHere), lAhead))
    val medRight = max(min(rBehind, rHere), min(max(rBehind, rHere), rAhead))
    return medLeft + medRight >= sideBySideSpan
}

/** Returns 0 = keep peer in ORCA/Boids, 1 = defer to UnitContact, 2 = defer + mark direct immovable contact. */
internal fun LocomotionModule.shouldDeferNeighborToContact(
    unit: MutableUnit,
    terrain: PlanningTerrain,
    contactLayer: ContactLayer,
    scale: LocomotionModule.KinematicScale,
    selfMassPrim: Double,
    soa: NavStepSoA,
    peerSlot: Int,
    peerAnchored: Boolean,
    peerMoving: Boolean,
    peerVerySlow: Boolean,
    peerVx: Double,
    peerVy: Double,
    peerSpeed: Double,
    desiredDir: LocomotionModule.Vec2,
    rightVec: LocomotionModule.Vec2,
    ownPos: Position,
    dist: Double,
    distToTarget: Double,
    peerToGoal: Double,
    combinedHard: Double,
    fwdDot: Double,
    latAbs: Double,
    selfHalfWidth: Double,
    localClearanceWorld: Double,
    corridorOpenness: Double,
    sideBySideSpan: Double,
    scratch: LocomotionModule.Scratch,
    clusterPerimeterPeer: Boolean,
    isRangedPursuer: Boolean,
    finalPoint: Boolean,
    terminalDockingWeight: Double,
    neighborCount: Int,
): Int {
    val peerX = soa.posX[peerSlot]
    val peerY = soa.posY[peerSlot]
    if (peerAnchored && fwdDot > 0.0 && latAbs < combinedHard &&
        (unit.hardContactLimitedTicks < 18L || localClearanceWorld < selfHalfWidth * 2.2) &&
        !resolvePairCanPass(scratch, terrain, peerX, peerY, rightVec, sideBySideSpan)
    ) {
        return 1
    }
    if (corridorOpenness <= 0.05 &&
        fwdDot > 0.0 && latAbs < combinedHard * 1.25 &&
        peerMoving && peerSpeed > LocomotionModule.EPS && abs((peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed) < 0.35 &&
        !resolvePairCanPass(scratch, terrain, peerX, peerY, rightVec, sideBySideSpan)
    ) {
        return 1
    }
    if (peerAnchored && fwdDot > 0.0 && latAbs < combinedHard * 0.5 && dist < combinedHard * 3.0) {
        val leftCol = floor((ownPos.x - rightVec.x * combinedHard * 1.15) / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val leftRow = floor((ownPos.y - rightVec.y * combinedHard * 1.15) / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        val rightCol = floor((ownPos.x + rightVec.x * combinedHard * 1.15) / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
        val rightRow = floor((ownPos.y + rightVec.y * combinedHard * 1.15) / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
        if (terrain.isBlocked(leftCol, leftRow) && terrain.isBlocked(rightCol, rightRow)) {
            return 1
        }
    }
    val peerMass = soa.mass[peerSlot]
    val peerDisplaceable = soa.isDisplaceable(peerSlot)
    val heavyDominance = selfMassPrim > 0.0 && peerMass > 0.0 &&
        (selfMassPrim >= peerMass * 8.0 || (dist <= combinedHard * 1.05 && selfMassPrim >= peerMass * 3.0))
    if (heavyDominance && fwdDot > 0.0 && latAbs < combinedHard * 0.45 &&
        canPushMassPrim(selfMassPrim, peerMass) && peerDisplaceable
    ) {
        return 1
    }
    if (peerAnchored && contactLayer == ContactLayer.SUBMERGED && neighborCount == 1 &&
        fwdDot > 0.0 && latAbs < combinedHard * 0.25 &&
        canPushMassPrim(selfMassPrim, peerMass) && peerDisplaceable
    ) {
        return 1
    }
    if (peerVerySlow && fwdDot > 0.0 && latAbs <= scale.hardRadius * 0.12 && soa.hasAttachments(peerSlot)) {
        return 1
    }
    // Direct bow-on contact (already touching at dist <= 1.005 * combinedHard): defer to ADR-009 UnitContact.
    if (peerAnchored && dist <= combinedHard * 1.005 && fwdDot > 0.0 && latAbs < combinedHard * 0.35 && !isRangedPursuer) {
        return if (!peerDisplaceable) 2 else 1
    }
    if (!clusterPerimeterPeer) {
        if (finalPoint && peerVerySlow && !isRangedPursuer && peerToGoal <= combinedHard + 6.0) {
            return 1
        }
        if (peerAnchored && dist <= combinedHard * 1.03 && fwdDot > 0.0 && latAbs < combinedHard * 0.35 &&
            !isRangedPursuer &&
            (unit.hardContactLimitedTicks < 18L || localClearanceWorld < selfHalfWidth * 2.2)
        ) {
            return 1
        }
    }
    if (finalPoint && peerAnchored && !isRangedPursuer && peerToGoal < combinedHard * 0.98 && dist <= combinedHard * 2.2 &&
        (!clusterPerimeterPeer || terminalDockingWeight > 0.05)
    ) {
        return 1
    }
    if (terminalDockingWeight > 0.05 && peerAnchored && distToTarget <= scale.hardRadius * 3.0) {
        if (fwdDot <= 0.0 || latAbs > combinedHard * 0.98) {
            return 1
        }
    }
    return 0
}

internal fun LocomotionModule.computeOvertakeAndFlankShift(
    unit: MutableUnit,
    terrain: PlanningTerrain,
    scale: LocomotionModule.KinematicScale,
    ownPos: Position,
    soa: NavStepSoA,
    peerSlot: Int,
    peerVx: Double,
    peerVy: Double,
    peerSpeed: Double,
    peerAnchored: Boolean,
    peerVerySlow: Boolean,
    sameFlow: Boolean,
    desiredDir: LocomotionModule.Vec2,
    rightVec: LocomotionModule.Vec2,
    desiredSpeed: Double,
    maximumSpeed: Double,
    distToTarget: Double,
    combinedHard: Double,
    combinedComfort: Double,
    fwdDot: Double,
    latSigned: Double,
    latAbs: Double,
    selfHalfWidth: Double,
    peerHalfWidth: Double,
    sideBySideSpan: Double,
    scratch: LocomotionModule.Scratch,
    pairOpenness: Double,
    clusterPerimeterPeer: Boolean,
    dockingFade: Double,
    isRangedPursuer: Boolean,
    clusterOutwardSign: Double,
    engagementArcCenter: Position?,
    engagementArcRadius: Double,
    neighborSlots: IntArray,
    neighborCount: Int,
    ignoredContactUnitId: String?,
): Double {
    var shift = 0.0
    val peerX = soa.posX[peerSlot]
    val peerY = soa.posY[peerSlot]
    val peerId = soa.unitIds[peerSlot]!!
    if (!clusterPerimeterPeer && dockingFade > 0.25) {
        val peerAlongSpeed = peerVx * desiredDir.x + peerVy * desiredDir.y
        val closingRate = desiredSpeed - peerAlongSpeed
        val wantsPass = peerVerySlow ||
            (sameFlow && closingRate > max(0.12 * maximumSpeed, 0.18 * desiredSpeed))
        val overtakeHorizon = min(distToTarget, max(combinedHard * 5.0, max(0.1, closingRate) * scale.timeHorizon * 1.65))
        val overtakeLatLimit = if (peerVerySlow) combinedHard * 1.15 else (selfHalfWidth + peerHalfWidth) * 1.35 + 4.0
        if (wantsPass && fwdDot > 0.0 && fwdDot < overtakeHorizon && latAbs < overtakeLatLimit &&
            resolvePairCanPass(scratch, terrain, peerX, peerY, rightVec, sideBySideSpan)
        ) {
            val passClear = peerHalfWidth + selfHalfWidth + max(4.0, selfHalfWidth * 0.45)
            val checkR = max(0.0, scale.terrainRadius * 0.92)
            val rpX = peerX + rightVec.x * passClear
            val rpY = peerY + rightVec.y * passClear
            val lpX = peerX - rightVec.x * passClear
            val lpY = peerY - rightVec.y * passClear
            // Exact open-interior fast path: if ownPos clearance rings exceed the full probe reach and both
            // probes lie safely inside map bounds, both probes and connecting segments are guaranteed clear.
            val minTile = min(terrain.tileWidth, terrain.tileHeight).toDouble()
            val worldW = terrain.widthTiles * terrain.tileWidth.toDouble()
            val worldH = terrain.heightTiles * terrain.tileHeight.toDouble()
            val maxProbeReach = abs(fwdDot) + abs(latSigned) + passClear + checkR
            val neededOpenRings = kotlin.math.ceil(maxProbeReach / minTile).toInt() + 2
            val ownCol = floor(ownPos.x / terrain.tileWidth).toInt().coerceIn(0, terrain.widthTiles - 1)
            val ownRow = floor(ownPos.y / terrain.tileHeight).toInt().coerceIn(0, terrain.heightTiles - 1)
            val openAllClear = !terrain.isSubdivided &&
                terrain.clearanceField().clearanceRingsAt(ownRow * terrain.widthTiles + ownCol) >= neededOpenRings &&
                rpX > checkR && rpX < worldW - checkR && rpY > checkR && rpY < worldH - checkR &&
                lpX > checkR && lpX < worldW - checkR && lpY > checkR && lpY < worldH - checkR
            val rightTerrainClear: Boolean
            val leftTerrainClear: Boolean
            val rightFree: Boolean
            val leftFree: Boolean
            if (openAllClear) {
                rightTerrainClear = true
                leftTerrainClear = true
                if (isRangedPursuer) {
                    rightFree = isProbeClearOfAnchoredPeersSoa(
                        rpX, rpY, peerSlot, selfHalfWidth, soa, neighborSlots, neighborCount, ignoredContactUnitId,
                    )
                    leftFree = isProbeClearOfAnchoredPeersSoa(
                        lpX, lpY, peerSlot, selfHalfWidth, soa, neighborSlots, neighborCount, ignoredContactUnitId,
                    )
                } else {
                    rightFree = true
                    leftFree = true
                }
            } else {
                val rightProbe = Position(rpX, rpY)
                val leftProbe = Position(lpX, lpY)
                rightTerrainClear = isPointClearOnTerrain(terrain, rightProbe, checkR) &&
                    PlanningSegmentClearance.allowsClearance(terrain, ownPos, rightProbe, checkR)
                leftTerrainClear = isPointClearOnTerrain(terrain, leftProbe, checkR) &&
                    PlanningSegmentClearance.allowsClearance(terrain, ownPos, leftProbe, checkR)
                rightFree = if (isRangedPursuer) {
                    rightTerrainClear && isProbeClearOfAnchoredPeersSoa(
                        rpX, rpY, peerSlot, selfHalfWidth, soa, neighborSlots, neighborCount, ignoredContactUnitId,
                    )
                } else rightTerrainClear
                leftFree = if (isRangedPursuer) {
                    leftTerrainClear && isProbeClearOfAnchoredPeersSoa(
                        lpX, lpY, peerSlot, selfHalfWidth, soa, neighborSlots, neighborCount, ignoredContactUnitId,
                    )
                } else leftTerrainClear
            }
            if (rightTerrainClear || leftTerrainClear) {
                val sideSign = when {
                    rightFree && !leftFree -> 1.0
                    leftFree && !rightFree -> -1.0
                    !rightFree && !leftFree -> when {
                        rightTerrainClear && !leftTerrainClear -> 1.0
                        leftTerrainClear && !rightTerrainClear -> -1.0
                        else -> clusterOutwardSign
                    }
                    latSigned > selfHalfWidth * 0.25 -> -1.0
                    latSigned < -selfHalfWidth * 0.25 -> 1.0
                    else -> if ((stableTieHash(unit.updateKey) and 1L) == 0L) -1.0 else 1.0
                }
                val urgency = clamp(1.0 - max(0.0, fwdDot) / max(1.0, overtakeHorizon), 0.30, 1.0)
                val overlapAlign = clamp(1.0 - latAbs / max(1.0, overtakeLatLimit), 0.25, 1.0)
                shift += sideSign * (0.58 + 0.37 * pairOpenness) * urgency * overlapAlign * desiredSpeed
            }
        }
    }

    if (engagementArcCenter != null && engagementArcRadius > scale.hardRadius * 4.0 &&
        soa.ownerPlayerIds[peerSlot] == unit.ownerPlayerId
    ) {
        val dxE = engagementArcCenter.x - ownPos.x
        val dyE = engagementArcCenter.y - ownPos.y
        val distToEnemy = sqrt(dxE * dxE + dyE * dyE)
        if (distToEnemy > engagementArcRadius * 0.95 && distToEnemy < engagementArcRadius * 2.4 &&
            fwdDot > 0.0 && fwdDot < combinedComfort * 3.0 && latAbs < combinedComfort * 1.45 &&
            (peerAnchored || peerSpeed < 0.25 * maximumSpeed)
        ) {
            val passClear = peerHalfWidth + selfHalfWidth + max(4.0, selfHalfWidth * 0.45)
            val rpX = peerX + rightVec.x * passClear
            val rpY = peerY + rightVec.y * passClear
            val lpX = peerX - rightVec.x * passClear
            val lpY = peerY - rightVec.y * passClear
            val checkR = max(0.0, scale.terrainRadius * 0.92)
            val rightTerrainClear = isPointClearOnTerrain(terrain, rpX, rpY, checkR)
            val leftTerrainClear = isPointClearOnTerrain(terrain, lpX, lpY, checkR)
            val rightFree = rightTerrainClear && isProbeClearOfAnchoredPeersSoa(
                rpX, rpY, peerSlot, selfHalfWidth, soa, neighborSlots, neighborCount, ignoredContactUnitId,
            )
            val leftFree = leftTerrainClear && isProbeClearOfAnchoredPeersSoa(
                lpX, lpY, peerSlot, selfHalfWidth, soa, neighborSlots, neighborCount, ignoredContactUnitId,
            )
            val fanSign = when {
                rightFree && !leftFree -> 1.0
                leftFree && !rightFree -> -1.0
                !rightFree && !leftFree -> when {
                    rightTerrainClear && !leftTerrainClear -> 1.0
                    leftTerrainClear && !rightTerrainClear -> -1.0
                    else -> clusterOutwardSign
                }
                latSigned > scale.hardRadius * 0.2 -> -1.0
                latSigned < -scale.hardRadius * 0.2 -> 1.0
                else -> if ((stableTieHash(unit.updateKey) and 1L) == 0L) -1.0 else 1.0
            }
            shift += fanSign * (0.78 * desiredSpeed) * clamp(1.0 - fwdDot / (combinedComfort * 3.0), 0.35, 1.0)
        }
    }
    return shift
}

internal fun LocomotionModule.finalizeGroundLocomotion(
    unit: MutableUnit,
    terrain: PlanningTerrain,
    scale: LocomotionModule.KinematicScale,
    desiredTarget: Position,
    baseSpeedTarget: Double,
    desiredDir: LocomotionModule.Vec2,
    rightVec: LocomotionModule.Vec2,
    distToTarget: Double,
    desiredSpeed: Double,
    basePrefVel: LocomotionModule.Vec2,
    maximumSpeed: Double,
    finalPoint: Boolean,
    delta: Double,
    terminalDockingWeight: Double,
    ownPos: Position,
    corridorOpenness: Double,
    neighborCount: Int,
    scratch: LocomotionModule.Scratch,
): LocomotionModule.SolveResult {
    val sepX = scratch.sepX
    val sepY = scratch.sepY
    val strongSepX = scratch.strongSepX
    val strongSepY = scratch.strongSepY
    val rightShift = scratch.rightShift
    val overtakeShift = scratch.overtakeShift
    val activeDynamicConstraints = scratch.activeDynamicConstraints
    val hasExistingHardOverlap = scratch.hasExistingHardOverlap
    val hasDirectImmovableContact = scratch.hasDirectImmovableContact
    val hasClosePushableBlocker = scratch.hasClosePushableBlocker
    val clusterOutwardSign = scratch.clusterOutwardSign
    val dynCount = scratch.dynCount
    val dynPx = scratch.dynPx; val dynPy = scratch.dynPy
    val dynNx = scratch.dynNx; val dynNy = scratch.dynNy
    val dynDx = scratch.dynDx; val dynDy = scratch.dynDy
    val dynamicPushable = scratch.dynamicPushable

    val rawSepLen = sqrt(sepX * sepX + sepY * sepY)
    val rawStrongLen = sqrt(strongSepX * strongSepX + strongSepY * strongSepY)
    if (activeDynamicConstraints == 0 && rawSepLen <= LocomotionModule.EPS && rawStrongLen <= LocomotionModule.EPS &&
        rightShift <= LocomotionModule.EPS && abs(overtakeShift) <= LocomotionModule.EPS
    ) {
        return passthrough(unit, desiredTarget, baseSpeedTarget, maximumSpeed)
    }

    val maxSepMag = maximumSpeed * (0.45 + 0.35 * corridorOpenness)
    var clampedSepX: Double
    var clampedSepY: Double
    if (rawSepLen > maxSepMag && rawSepLen > LocomotionModule.EPS) {
        val s = maxSepMag / rawSepLen
        clampedSepX = sepX * s
        clampedSepY = sepY * s
    } else {
        clampedSepX = sepX
        clampedSepY = sepY
    }
    val clampedStrongX: Double
    val clampedStrongY: Double
    val clampedStrongLen: Double
    if (rawStrongLen > maximumSpeed && rawStrongLen > LocomotionModule.EPS) {
        val s = maximumSpeed / rawStrongLen
        clampedStrongX = strongSepX * s
        clampedStrongY = strongSepY * s
        clampedStrongLen = maximumSpeed
    } else {
        clampedStrongX = strongSepX
        clampedStrongY = strongSepY
        clampedStrongLen = rawStrongLen
    }
    // Fade out Tier 3 weak-soft breathing nudges whenever Tier 2 strong-soft hull compression is active,
    // eliminating conflicting micro-accelerations (Mean Jerk) in dense crossings and bottlenecks.
    if (clampedStrongLen > 0.05 * maximumSpeed && maximumSpeed > LocomotionModule.EPS) {
        val weakCrowdScale = (1.0 - (clampedStrongLen - 0.05 * maximumSpeed) / (0.30 * maximumSpeed)).coerceIn(0.0, 1.0)
        clampedSepX *= weakCrowdScale
        clampedSepY *= weakCrowdScale
    }
    val clampedRight = min(rightShift, maximumSpeed * (0.65 + 0.55 * corridorOpenness))
    val maxOvertake = maximumSpeed * (0.55 + 0.35 * corridorOpenness)
    val clampedOvertake = if (clampedRight > 0.15 * maximumSpeed && overtakeShift < 0.0) 0.0
    else clamp(overtakeShift, -maxOvertake, maxOvertake)
    if (clampedRight > 0.20 * maximumSpeed) {
        val sepAlong = clampedSepX * desiredDir.x + clampedSepY * desiredDir.y
        val sepLat = clampedSepX * rightVec.x + clampedSepY * rightVec.y
        if (sepLat < 0.0) {
            val dampedLat = sepLat * 0.22
            clampedSepX = desiredDir.x * sepAlong + rightVec.x * dampedLat
            clampedSepY = desiredDir.y * sepAlong + rightVec.y * dampedLat
        }
    }

    val totalLateralShift = clampedRight + clampedOvertake
    // Decompose ONLY soft separation (`clampedSep + clampedStrong`, leaving active overtake/lane
    // `totalLateralShift` unrestricted) along `(desiredDir, rightVec)`:
    // - Opposing longitudinal soft push smoothly reduces forward desired speed without ever flipping
    //   `prefVel` backward (> 90 deg), and lateral soft deflection is bounded to `<= 0.42 * max(baseFwd, 0.15 * vMax)`
    //   (~22.8 deg), preventing side/rear yellow-hull pressure from yanking heading into `absErr >= 95 deg` stall lock.
    val baseFwd = max(0.0, basePrefVel.x * desiredDir.x + basePrefVel.y * desiredDir.y)
    val baseLat = basePrefVel.x * rightVec.x + basePrefVel.y * rightVec.y
    val softX = clampedSepX + clampedStrongX
    val softY = clampedSepY + clampedStrongY
    val softFwd = softX * desiredDir.x + softY * desiredDir.y
    val softLat = softX * rightVec.x + softY * rightVec.y
    val effFwd = if (baseFwd > LocomotionModule.EPS) {
        max(baseFwd * 0.20, baseFwd + softFwd)
    } else {
        max(0.0, softFwd)
    }
    val maxSoftLat = 0.42 * max(baseFwd, 0.15 * maximumSpeed)
    val clampedSoftLat = softLat.coerceIn(-maxSoftLat, maxSoftLat)
    var prefVx = desiredDir.x * effFwd + rightVec.x * (baseLat + clampedSoftLat + totalLateralShift)
    var prefVy = desiredDir.y * effFwd + rightVec.y * (baseLat + clampedSoftLat + totalLateralShift)
    val prefLen = sqrt(prefVx * prefVx + prefVy * prefVy)
    if (prefLen > maximumSpeed && prefLen > LocomotionModule.EPS) {
        val s = maximumSpeed / prefLen
        prefVx *= s
        prefVy *= s
    }

    // 4. Static terrain wall half-planes using the unit's unified terrain passability radius.
    val wallLines = scratch.wallLines
    wallLines.clear()
    val wallR = if (scale.terrainRadius > 0.0) scale.terrainRadius else 0.5
    val ownShape = unit.definition.movementCollision
    val borderR = when (ownShape) {
        is MovementCollisionShape.Circle -> max(wallR, UnitLocomotion.boundaryRadius(unit))
        is MovementCollisionShape.Rectangle -> max(
            wallR,
            max(CapsuleGeometry.extentX(ownShape, unit.heading), CapsuleGeometry.extentY(ownShape, unit.heading)),
        )
    }
    buildStaticWallHalfPlanesInto(
        terrain = terrain,
        pos = ownPos,
        wallRadius = wallR,
        boundaryRadius = borderR,
        wallTimeHorizon = scale.wallTimeHorizon,
        delta = delta,
        maxSpeed = maximumSpeed,
        candsBuf = scratch.wallCands,
        outLines = wallLines,
    )

    val used3dFallback = solveLinearProgramWallAndDynPrimInto(
        wallLines = wallLines,
        dynCount = dynCount,
        skipPushable = false,
        dynamicPushable = dynamicPushable,
        maxSpeed = maximumSpeed,
        prefVx = prefVx,
        prefVy = prefVy,
        scratch = scratch,
    )
    var vFinalX = scratch.lpOutXY[0]
    var vFinalY = scratch.lpOutXY[1]

    // Tangential LP-feasible nudge around stationary blocker arcs (pure tie-break, zero upper-command reads).
    if (!hasExistingHardOverlap && sqrt(vFinalX * vFinalX + vFinalY * vFinalY) < 0.08 * maximumSpeed && desiredSpeed > 0.1 * maximumSpeed && terminalDockingWeight < 0.75) {
        val worstDyn = if (used3dFallback) {
            var minM = Double.POSITIVE_INFINITY
            for (i in 0 until dynCount) {
                val m = (vFinalX - dynPx[i]) * dynNx[i] + (vFinalY - dynPy[i]) * dynNy[i]
                if (m < minM) minM = m
            }
            if (minM.isFinite()) minM else 0.0
        } else 0.0
        val prefSign = clusterOutwardSign
        val spd = min(desiredSpeed, maximumSpeed * 0.35)
        for (cIdx in 0 until 6) {
            val cand = when (cIdx) {
                0 -> (desiredDir * 0.45 + rightVec * (0.89 * prefSign)).normalized() * spd
                1 -> (rightVec * prefSign) * spd
                2 -> (desiredDir * 0.45 - rightVec * (0.89 * prefSign)).normalized() * spd
                3 -> (rightVec * -prefSign) * spd
                4 -> (desiredDir * -0.25 + rightVec * (0.97 * prefSign)).normalized() * (spd * 0.8)
                else -> (desiredDir * -0.25 - rightVec * (0.97 * prefSign)).normalized() * (spd * 0.8)
            }
            if (isCandidateLpFeasiblePrim(cand, wallLines, dynCount, dynPx, dynPy, dynNx, dynNy, worstDyn)) {
                vFinalX = cand.x
                vFinalY = cand.y
                break
            }
        }
    }

    val stalledPushInTransit = (!finalPoint || distToTarget > scale.hardRadius * 6.0) &&
        unit.hardContactLimitedTicks >= 18L
    if (!hasDirectImmovableContact && hasClosePushableBlocker &&
        !stalledPushInTransit &&
        desiredSpeed > 0.1 * maximumSpeed &&
        terminalDockingWeight < 0.25 &&
        (vFinalX * desiredDir.x + vFinalY * desiredDir.y) < 0.18 * desiredSpeed
    ) {
        solveLinearProgramWallAndDynPrimInto(
            wallLines = wallLines,
            dynCount = dynCount,
            skipPushable = true,
            dynamicPushable = dynamicPushable,
            maxSpeed = maximumSpeed,
            prefVx = basePrefVel.x,
            prefVy = basePrefVel.y,
            scratch = scratch,
        )
        val pushX = scratch.lpOutXY[0]
        val pushY = scratch.lpOutXY[1]
        if ((pushX * desiredDir.x + pushY * desiredDir.y) > (vFinalX * desiredDir.x + vFinalY * desiredDir.y) + 0.08 * maximumSpeed) {
            vFinalX = pushX
            vFinalY = pushY
        }
    }

    if (hasDirectImmovableContact || (sqrt(vFinalX * vFinalX + vFinalY * vFinalY) <= 0.05 * maximumSpeed && used3dFallback && hasExistingHardOverlap)) {
        val fallback = solveLinearProgramScratch(
            wallLines, 0, maximumSpeed, basePrefVel, scratch.projLines, scratch.lpOut,
        ).velocity
        vFinalX = fallback.x
        vFinalY = fallback.y
    }

    val solvedSpeed = sqrt(vFinalX * vFinalX + vFinalY * vFinalY)
    if (solvedSpeed <= LocomotionModule.EPS) {
        return LocomotionModule.SolveResult(
            applied = true,
            solvedVelocity = LocomotionModule.Vec2.ZERO,
            targetHeadingDeg = unit.heading,
            speedTarget = 0.0,
            requestedFraction = 0.0,
            neighborCount = neighborCount,
            wallConstraintCount = wallLines.size,
            used3dFallback = used3dFallback,
            headingErrorDeg = 0.0,
            nextAvoidHeadingDeg = unit.lastAvoidHeadingDeg,
            lpSolved = true,
        )
    }

    val vFinal = LocomotionModule.Vec2(vFinalX, vFinalY)
    val rawTargetHeading = headingFromVector(vFinal)
    val prevAvoid = unit.lastAvoidHeadingDeg
    val travelHeading = if (unit.reversing) ScreenPlane.normalize(unit.heading + 180.0) else unit.heading
    val rawDiffFromCurrent = ScreenPlane.difference(rawTargetHeading, travelHeading)

    val sectorClampedHeading = if (abs(rawDiffFromCurrent) > 165.0 && prevAvoid != null) {
        val prevSide = ScreenPlane.difference(prevAvoid, travelHeading)
        if (abs(prevSide) > 1.0) {
            val turnSign = if (prevSide < 0.0) -1.0 else 1.0
            ScreenPlane.normalize(travelHeading + turnSign * 165.0)
        } else rawTargetHeading
    } else rawTargetHeading

    val stabilizedHeading = if (prevAvoid != null) {
        val deltaFromPrev = ScreenPlane.difference(sectorClampedHeading, prevAvoid)
        when {
            abs(deltaFromPrev) < 2.5 -> prevAvoid
            abs(rawDiffFromCurrent) > 110.0 -> sectorClampedHeading
            abs(deltaFromPrev) > 35.0 && abs(rawDiffFromCurrent) > 20.0 -> {
                ScreenPlane.normalize(prevAvoid + deltaFromPrev * 0.72)
            }
            else -> {
                ScreenPlane.normalize(prevAvoid + deltaFromPrev * 0.85)
            }
        }
    } else sectorClampedHeading

    val headingErrorAfterTurn = ScreenPlane.difference(stabilizedHeading, travelHeading)
    val absErr = abs(headingErrorAfterTurn)
    val cosThrottle = when {
        absErr <= 12.0 -> 1.0
        absErr >= 95.0 -> 0.0
        else -> {
            val rad = Math.toRadians((absErr - 12.0) * (90.0 / 83.0))
            max(0.0, cos(rad))
        }
    }
    val finalSpeedTarget = min(maximumSpeed, solvedSpeed) * cosThrottle
    val finalFraction = if (maximumSpeed > LocomotionModule.EPS) finalSpeedTarget / maximumSpeed else 0.0

    return LocomotionModule.SolveResult(
        applied = true,
        solvedVelocity = vFinal,
        targetHeadingDeg = stabilizedHeading,
        speedTarget = finalSpeedTarget,
        requestedFraction = finalFraction,
        neighborCount = neighborCount,
        wallConstraintCount = wallLines.size,
        used3dFallback = used3dFallback,
        headingErrorDeg = headingErrorAfterTurn,
        nextAvoidHeadingDeg = stabilizedHeading,
        lpSolved = true,
    )
}

internal fun LocomotionModule.solveResultFromPolicyVelocity(
    unit: MutableUnit,
    override: LocalAvoidanceOverride,
    maximumSpeed: Double,
): LocomotionModule.SolveResult {
    var vx = if (override.vx.isFinite()) override.vx else 0.0
    var vy = if (override.vy.isFinite()) override.vy else 0.0
    var speed = hypot(vx, vy)
    if (speed > maximumSpeed && speed > LocomotionModule.EPS) {
        val scale = maximumSpeed / speed
        vx *= scale
        vy *= scale
        speed = maximumSpeed
    }
    if (speed <= LocomotionModule.EPS) {
        return LocomotionModule.SolveResult(
            applied = true,
            solvedVelocity = LocomotionModule.Vec2.ZERO,
            targetHeadingDeg = unit.heading,
            speedTarget = 0.0,
            requestedFraction = 0.0,
            neighborCount = 0,
            wallConstraintCount = 0,
            used3dFallback = override.used3dFallback,
            headingErrorDeg = 0.0,
            nextAvoidHeadingDeg = unit.lastAvoidHeadingDeg,
            lpSolved = override.lpSolved,
        )
    }
    val vFinal = LocomotionModule.Vec2(vx, vy)
    val rawHeading = headingFromVector(vFinal)
    val travelHeading = if (unit.reversing) ScreenPlane.normalize(unit.heading + 180.0) else unit.heading
    val headingErr = ScreenPlane.difference(rawHeading, travelHeading)
    val absErr = abs(headingErr)
    val cosThrottle = when {
        absErr <= 12.0 -> 1.0
        absErr >= 95.0 -> 0.0
        else -> max(0.0, cos(Math.toRadians((absErr - 12.0) * (90.0 / 83.0))))
    }
    val finalSpeed = min(maximumSpeed, speed) * cosThrottle
    val fraction = if (maximumSpeed > LocomotionModule.EPS) finalSpeed / maximumSpeed else 0.0
    return LocomotionModule.SolveResult(
        applied = true,
        solvedVelocity = vFinal,
        targetHeadingDeg = rawHeading,
        speedTarget = finalSpeed,
        requestedFraction = fraction,
        neighborCount = 0,
        wallConstraintCount = 0,
        used3dFallback = override.used3dFallback,
        headingErrorDeg = headingErr,
        nextAvoidHeadingDeg = rawHeading,
        lpSolved = override.lpSolved,
    )
}


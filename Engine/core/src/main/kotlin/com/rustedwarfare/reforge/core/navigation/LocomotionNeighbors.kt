package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.approach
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


internal fun LocomotionModule.queryVisibleNeighbors(
    host: UnitMovementHost,
    unit: MutableUnit,
    ownSnap: FrozenSpatialUnit?,
    terrain: PlanningTerrain,
    spatialLayer: SpatialLayer,
    queryRadius: Double,
    protectedClusterKey: Any?,
    scratch: LocomotionModule.Scratch,
): Int {
    val w = terrain.widthTiles
    val h = terrain.heightTiles
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val invTw = 1.0 / tw
    val invTh = 1.0 / th
    val ac = floor(unit.position.x * invTw).toInt().coerceIn(0, w - 1)
    val ar = floor(unit.position.y * invTh).toInt().coerceIn(0, h - 1)
    val aBlocked = terrain.isBlocked(ac, ar)
    val isSub1 = !terrain.isSubdivided
    val cf = if (!aBlocked) terrain.clearanceField() else null
    val aRings = if (!aBlocked && isSub1 && cf != null) cf.clearanceRingsAt(ar * w + ac) else 0
    val aComp = if (!aBlocked && cf != null && isSub1) cf.componentId(ac, ar, 1) else 0
    val obsBuf = ownSnap?.bufferRadius ?: unit.definition.contactBufferCollision.boundingRadius
    val maxCandDist = queryRadius + obsBuf + host.spatialIndex.frozenMaxBufferRadiusFor(spatialLayer)
    val allConnectedInRadius = !aBlocked && isSub1 && cf != null && aRings > 1 &&
        aRings > kotlin.math.ceil(maxCandDist / min(tw, th)).toInt() + 1
    val ownOwner = unit.ownerPlayerId
    val ownPhasing = unit.factoryExitPhasing
    val checkFog = host.hasActiveFogVision
    return host.spatialIndex.queryFrozenTopKInto(
        observer = unit,
        layer = spatialLayer,
        radius = queryRadius,
        limit = LocomotionModule.TOP_K_NEIGHBORS,
        includeBufferPadding = true,
        outUnits = scratch.neighbors,
        outDistSq = scratch.neighborsDistSq,
        observerSnap = ownSnap,
    ) { candidate ->
        if (candidate.hardRadius <= 0.0 || candidate.factoryExitPhasing) return@queryFrozenTopKInto false
        if (ownPhasing && (protectedClusterKey == null || candidate.activeClusterKey !== protectedClusterKey)) {
            return@queryFrozenTopKInto false
        }
        if (checkFog && candidate.ownerPlayerId != ownOwner &&
            !host.isVisibleTo(ownOwner, candidate.position, candidate.nativeTransportPlacement)
        ) return@queryFrozenTopKInto false
        if (allConnectedInRadius || aBlocked) return@queryFrozenTopKInto true
        val bc = floor(candidate.posX * invTw).toInt().coerceIn(0, w - 1)
        val br = floor(candidate.posY * invTh).toInt().coerceIn(0, h - 1)
        if (ac == bc && ar == br) return@queryFrozenTopKInto true
        if (aRings > 1 && max(abs(bc - ac), abs(br - ar)) < aRings) return@queryFrozenTopKInto true
        if (isSub1 && cf != null) {
            if (cf.clearanceRingsAt(br * w + bc) == 0) return@queryFrozenTopKInto true
            aComp != 0 && cf.componentId(bc, br, 1) == aComp
        } else {
            if (terrain.isBlocked(bc, br)) return@queryFrozenTopKInto true
            terrain.isCellConnected(ac, ar, bc, br)
        }
    }
}

internal fun LocomotionModule.queryOpposingLookahead(
    host: UnitMovementHost,
    unit: MutableUnit,
    ownSnap: FrozenSpatialUnit?,
    terrain: PlanningTerrain,
    spatialLayer: SpatialLayer,
    opposingLookahead: Double,
    maximumSpeed: Double,
    desiredDir: LocomotionModule.Vec2,
    hardRadius: Double,
    scratch: LocomotionModule.Scratch,
): Int {
    if (!host.spatialIndex.mightHaveOpposingMover(spatialLayer, desiredDir.x, desiredDir.y, -0.25)) {
        return 0
    }
    val w = terrain.widthTiles
    val h = terrain.heightTiles
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val invTw = 1.0 / tw
    val invTh = 1.0 / th
    val ac = floor(unit.position.x * invTw).toInt().coerceIn(0, w - 1)
    val ar = floor(unit.position.y * invTh).toInt().coerceIn(0, h - 1)
    val aBlocked = terrain.isBlocked(ac, ar)
    val isSub1 = !terrain.isSubdivided
    val cf = if (!aBlocked && isSub1) terrain.clearanceField() else null
    val aRings = if (cf != null) cf.clearanceRingsAt(ar * w + ac) else 0
    val aComp = if (cf != null) cf.componentId(ac, ar, 1) else 0
    val allConnectedInRadius = !aBlocked && cf != null && aRings > 1 &&
        aRings > kotlin.math.ceil(opposingLookahead / min(tw, th)).toInt() + 1
    val ownOwner = unit.ownerPlayerId
    val checkFog = host.hasActiveFogVision
    val ux = unit.position.x
    val uy = unit.position.y
    return host.spatialIndex.queryFrozenTopKInto(
        observer = unit,
        layer = spatialLayer,
        radius = opposingLookahead,
        limit = LocomotionModule.TOP_K_OPPOSING,
        includeBufferPadding = false,
        outUnits = scratch.opposing,
        outDistSq = scratch.opposingDistSq,
        observerSnap = ownSnap,
    ) { candidate ->
        if (candidate.hardRadius <= 0.0 || candidate.factoryExitPhasing || !candidate.moving || candidate.speed <= 0.12 * maximumSpeed) {
            return@queryFrozenTopKInto false
        }
        val spd = candidate.velSpeed
        if (spd <= 1e-7 || (desiredDir.x * candidate.velX + desiredDir.y * candidate.velY) / spd >= -0.25) {
            return@queryFrozenTopKInto false
        }
        val rx = candidate.posX - ux
        val ry = candidate.posY - uy
        val fwd = rx * desiredDir.x + ry * desiredDir.y
        if (fwd < -hardRadius * 2.0) return@queryFrozenTopKInto false
        if (checkFog && candidate.ownerPlayerId != ownOwner &&
            !host.isVisibleTo(ownOwner, candidate.position, candidate.nativeTransportPlacement)
        ) return@queryFrozenTopKInto false
        if (allConnectedInRadius || aBlocked) return@queryFrozenTopKInto true
        val bc = floor(candidate.posX * invTw).toInt().coerceIn(0, w - 1)
        val br = floor(candidate.posY * invTh).toInt().coerceIn(0, h - 1)
        if (cf != null) {
            if (aRings > 1 && max(abs(bc - ac), abs(br - ar)) < aRings) return@queryFrozenTopKInto true
            if (cf.clearanceRingsAt(br * w + bc) == 0) return@queryFrozenTopKInto true
            aComp != 0 && cf.componentId(bc, br, 1) == aComp
        } else {
            samePassableComponent(terrain, unit.position, candidate.position)
        }
    }
}

internal fun LocomotionModule.computeOpposingRightShift(
    ownPos: Position,
    desiredDir: LocomotionModule.Vec2,
    rightVec: LocomotionModule.Vec2,
    hardRadius: Double,
    opposingLookahead: Double,
    corridorOpenness: Double,
    maximumSpeed: Double,
    ignoredContactUnitId: String?,
    opposingBuf: Array<FrozenSpatialUnit?>,
    opposingCount: Int,
): Double {
    var oppAccum = 0.0
    for (i in 0 until opposingCount) {
        val peer = checkNotNull(opposingBuf[i])
        if (ignoredContactUnitId != null && peer.unitId == ignoredContactUnitId) continue
        val rpx = peer.posX - ownPos.x
        val rpy = peer.posY - ownPos.y
        val forwardProj = rpx * desiredDir.x + rpy * desiredDir.y
        val lateralOffset = rpx * rightVec.x + rpy * rightVec.y
        val combinedHard = hardRadius + peer.hardRadius
        val laneBand = max(combinedHard * 3.5, opposingLookahead * (0.28 + 0.30 * corridorOpenness))
        if (forwardProj > -combinedHard && forwardProj < opposingLookahead &&
            lateralOffset > -laneBand * 0.55 && lateralOffset < laneBand
        ) {
            val urgency = clamp(1.0 - max(0.0, forwardProj) / opposingLookahead, 0.25, 1.0)
            val sideFactor = if (lateralOffset >= -combinedHard * 1.2) 1.0 else {
                clamp(1.0 - (-lateralOffset - combinedHard * 1.2) / max(1.0, laneBand * 0.55), 0.15, 1.0)
            }
            oppAccum += urgency * sideFactor
        }
    }
    return if (oppAccum > 0.0) {
        min(1.0, oppAccum / 1.5) * (0.65 + 0.55 * max(0.35, corridorOpenness)) * maximumSpeed
    } else 0.0
}

internal fun LocomotionModule.evaluateNeighborsIntoScratch(
    unit: MutableUnit,
    terrain: PlanningTerrain,
    movement: MovementProfile,
    contactLayer: ContactLayer,
    scale: LocomotionModule.KinematicScale,
    desiredTarget: Position,
    desiredDir: LocomotionModule.Vec2,
    rightVec: LocomotionModule.Vec2,
    distToTarget: Double,
    desiredSpeed: Double,
    maximumSpeed: Double,
    finalPoint: Boolean,
    delta: Double,
    terminalDockingWeight: Double,
    dockingFade: Double,
    ignoredContactUnitId: String?,
    engagementArcCenter: Position?,
    engagementArcRadius: Double,
    protectedClusterKey: Any?,
    isAdmittedSingleLane: Boolean,
    ownPos: Position,
    ownVel: LocomotionModule.Vec2,
    localClearanceWorld: Double,
    leftWallClear: Double,
    rightWallClear: Double,
    selfHalfWidth: Double,
    corridorOpenness: Double,
    neighborCount: Int,
    scratch: LocomotionModule.Scratch,
) {
    val neighborsBuf = scratch.neighbors
    val isRangedPursuer = engagementArcCenter != null && engagementArcRadius > scale.hardRadius * 4.0

    var sepX = 0.0
    var sepY = 0.0
    var rightShift = 0.0
    var overtakeShift = 0.0
    var activeDynamicConstraints = 0
    var hasExistingHardOverlap = false
    var hasDirectImmovableContact = false
    var hasClosePushableBlocker = false

    val dynamicPushable = scratch.dynamicPushable
    scratch.dynCount = 0

    // Pure geometric centroid of nearby stationary obstacles from step-start frozen snapshot (zero allocation,
    // zero mutable peer reads, zero upper-command state) so tangential symmetry-breaking always peels outward
    // around the free perimeter of an obstacle cluster.
    var anchorSumX = 0.0
    var anchorSumY = 0.0
    var anchorCount = 0
    for (i in 0 until neighborCount) {
        val p = checkNotNull(neighborsBuf[i])
        if (ignoredContactUnitId != null && p.unitId == ignoredContactUnitId) continue
        if (p.anchored) {
            anchorSumX += p.posX
            anchorSumY += p.posY
            anchorCount++
        }
    }
    val outwardDot = if (anchorCount > 0) {
        val cx = anchorSumX / anchorCount
        val cy = anchorSumY / anchorCount
        (ownPos.x - cx) * rightVec.x + (ownPos.y - cy) * rightVec.y
    } else 0.0
    val clusterOutwardSign = when {
        outwardDot > 1.0 -> 1.0
        outwardDot < -1.0 -> -1.0
        else -> if ((stableTieHash(unit.updateKey) and 1L) == 0L) -1.0 else 1.0
    }

    val selfMass = unit.definition.mass

    val selfCollision = unit.definition.movementCollision
    val selfIsCircle = selfCollision is MovementCollisionShape.Circle
    val selfAx: Double
    val selfAy: Double
    val selfHs: Double
    val selfCapR: Double
    when (selfCollision) {
        is MovementCollisionShape.Circle -> {
            selfAx = 1.0; selfAy = 0.0; selfHs = 0.0; selfCapR = selfCollision.radius
        }
        is MovementCollisionShape.Rectangle -> {
            selfAx = CapsuleGeometry.spineAxisX(selfCollision, unit.heading)
            selfAy = CapsuleGeometry.spineAxisY(selfCollision, unit.heading)
            selfHs = selfCollision.halfSegment
            selfCapR = selfCollision.capRadius
        }
    }

    for (i in 0 until neighborCount) {
        val peer = checkNotNull(neighborsBuf[i])

        if (ignoredContactUnitId != null && peer.unitId == ignoredContactUnitId) continue

        val relX = peer.posX - ownPos.x
        val relY = peer.posY - ownPos.y
        val distSq = relX * relX + relY * relY
        val peerAnchored = peer.anchored
        val peerMoving = !peerAnchored
        val bothCircles = selfIsCircle && peer.collisionShape is MovementCollisionShape.Circle
        val combinedHard: Double
        val combinedComfort: Double
        val dist: Double
        val maxInteractDist: Double
        if (bothCircles) {
            combinedHard = scale.hardRadius + peer.hardRadius
            combinedComfort = max(
                scale.comfortSpacing + peer.hardRadius * 1.15,
                scale.bufferRadius + peer.bufferRadius + 0.15 * min(scale.hardRadius, peer.hardRadius),
            )
            maxInteractDist = if (peerAnchored) {
                max(combinedComfort * 2.5, combinedHard * 3.8)
            } else {
                max(scale.perceptionRadius + peer.hardRadius, combinedComfort * 2.2)
            }
            if (distSq > maxInteractDist * maxInteractDist) continue
            dist = sqrt(distSq)
            if (dist > maxInteractDist) continue
            if (dist < combinedHard - 1e-4) {
                hasExistingHardOverlap = true
            }
        } else {
            dist = sqrt(distSq)
            val ps = peer.collisionShape
            val peerCapR = when (ps) {
                is MovementCollisionShape.Circle -> ps.radius
                is MovementCollisionShape.Rectangle -> ps.capRadius
            }
            val minCapSum = max(1.0, selfCapR + peerCapR)
            val maxBoundSum = scale.hardRadius + peer.hardRadius
            val comfortPad = max(6.0, 4.0 + 0.35 * minCapSum)
            // Upper bound on `maxInteractDist` (since `combinedHard <= maxBoundSum` and `capClear >= dist - maxBoundSum`):
            // if `dist` strictly exceeds this bound, `hasExistingHardOverlap` is false and the peer is skipped.
            val upperComfort = maxBoundSum + comfortPad
            val upperInteract = if (peerAnchored) {
                max(upperComfort * 2.5, maxBoundSum * 3.8)
            } else {
                max(scale.perceptionRadius + peer.hardRadius, upperComfort * 2.2)
            }
            if (dist > upperInteract) continue
            val peerAx: Double; val peerAy: Double; val peerHs: Double
            when (ps) {
                is MovementCollisionShape.Circle -> { peerAx = 1.0; peerAy = 0.0; peerHs = 0.0 }
                is MovementCollisionShape.Rectangle -> {
                    peerAx = CapsuleGeometry.spineAxisX(ps, peer.heading)
                    peerAy = CapsuleGeometry.spineAxisY(ps, peer.heading)
                    peerHs = ps.halfSegment
                }
            }
            val capClear = CapsuleGeometry.clearancePrim(
                -relX, -relY,
                selfAx, selfAy, selfHs, selfCapR,
                peerAx, peerAy, peerHs, peerCapR,
            )
            if (capClear < -1e-4) {
                hasExistingHardOverlap = true
            }
            combinedHard = if (dist > 1e-4) (dist - capClear).coerceIn(minCapSum, maxBoundSum) else minCapSum
            combinedComfort = combinedHard + comfortPad
            maxInteractDist = if (peerAnchored) {
                max(combinedComfort * 2.5, combinedHard * 3.8)
            } else {
                max(scale.perceptionRadius + peer.hardRadius, combinedComfort * 2.2)
            }
            if (dist > maxInteractDist) continue
        }
        val peerVx = peer.velX
        val peerVy = peer.velY
        val peerSpeed = peer.velSpeed

        val fwdDot = relX * desiredDir.x + relY * desiredDir.y
        val latSigned = relX * rightVec.x + relY * rightVec.y
        val latAbs = abs(latSigned)
        val peerShape = peer.collisionShape
        val peerHalfWidth = if (peerShape is MovementCollisionShape.Circle) {
            peerShape.radius
        } else {
            transverseHalfWidth(peerShape, peer.heading, rightVec)
        }
        val sideBySideSpan = (selfHalfWidth + peerHalfWidth) * 2.0 + 4.0
        scratch.pairSpanState = if (localClearanceWorld < sideBySideSpan) 1 else 0 // 0=lazy, 1=false, 2=true

        val ptgDx = peer.posX - desiredTarget.x
        val ptgDy = peer.posY - desiredTarget.y
        val peerToGoal = sqrt(ptgDx * ptgDx + ptgDy * ptgDy)
        val peerVerySlow = peerAnchored || peerSpeed < 0.05 * maximumSpeed

        // Single-lane admitted vehicle: ignore waiting opposing traffic outside the mouth and push opposing
        // stragglers inside the lane per ADR-009 (even while they are being displaced backward!), while preserving
        // full 2D ORCA car-following behind same-lane codirectional front vehicles and all static terrain wall half-planes.
        if (isAdmittedSingleLane) {
            val pRad = Math.toRadians(peer.heading)
            val peerOpposing = (sin(pRad) * desiredDir.x - cos(pRad) * desiredDir.y) < 0.15 ||
                (peerMoving && (peerVx * desiredDir.x + peerVy * desiredDir.y) < -0.10)
            val skipPinnedAnchor = peerVerySlow &&
                unit.hardContactLimitedTicks >= 18L &&
                localClearanceWorld >= selfHalfWidth * 2.2
            if (!skipPinnedAnchor &&
                (peerOpposing || fwdDot <= 0.0 || (peerAnchored && latAbs >= combinedHard * 1.05))
            ) {
                continue
            }
        }

        // Pure geometric cluster-perimeter vs isolated-contact classification (identical for single & group moves!):
        val clusterPerimeterPeer = peerAnchored && !isRangedPursuer && (
            !peer.displaceableInContact ||
                anchorCount >= 2 ||
                (!finalPoint && dist > combinedHard * 1.03 && distToTarget <= scale.hardRadius * 12.0)
            )

        val deferAction = shouldDeferNeighborToContact(
            unit = unit,
            terrain = terrain,
            contactLayer = contactLayer,
            scale = scale,
            selfMass = selfMass,
            peer = peer,
            peerAnchored = peerAnchored,
            peerMoving = peerMoving,
            peerVerySlow = peerVerySlow,
            peerVx = peerVx,
            peerVy = peerVy,
            peerSpeed = peerSpeed,
            desiredDir = desiredDir,
            rightVec = rightVec,
            ownPos = ownPos,
            dist = dist,
            distToTarget = distToTarget,
            peerToGoal = peerToGoal,
            combinedHard = combinedHard,
            fwdDot = fwdDot,
            latAbs = latAbs,
            selfHalfWidth = selfHalfWidth,
            localClearanceWorld = localClearanceWorld,
            corridorOpenness = corridorOpenness,
            sideBySideSpan = sideBySideSpan,
            scratch = scratch,
            clusterPerimeterPeer = clusterPerimeterPeer,
            isRangedPursuer = isRangedPursuer,
            finalPoint = finalPoint,
            terminalDockingWeight = terminalDockingWeight,
            neighborCount = neighborCount,
        )
        if (deferAction != 0) {
            if (deferAction == 2) hasDirectImmovableContact = true
            continue
        }

        val ownWeight = computeResponsibility(selfMass, scale.hardRadius, movement, peer, peerAnchored)

        // --- Boids soft separation ---
        val pairOpenness = if (corridorOpenness >= 0.35) {
            corridorOpenness
        } else if (resolvePairCanPass(scratch, terrain, peer.position, rightVec, sideBySideSpan)) {
            0.35
        } else {
            corridorOpenness
        }
        val sameFlow = peerMoving && peerSpeed > 0.1 * maximumSpeed &&
            ((peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed) > 0.35
        val baseApproachFade = when {
            clusterPerimeterPeer && terminalDockingWeight > 0.05 -> 0.0
            clusterPerimeterPeer -> 0.35 * dockingFade
            finalPoint && !isRangedPursuer -> clamp((distToTarget - scale.hardRadius * 1.5) / (scale.hardRadius * 4.0), 0.12, 1.0) * dockingFade
            else -> dockingFade
        }

        var softRange = when {
            clusterPerimeterPeer -> combinedHard * 1.55
            sameFlow -> combinedComfort * (1.05 + 0.25 * pairOpenness)
            peerAnchored -> combinedComfort * (1.10 + 0.25 * pairOpenness)
            else -> combinedComfort * (1.20 + 0.40 * pairOpenness)
        }
        if (finalPoint && peerAnchored && !isRangedPursuer) {
            softRange = min(softRange, max(combinedHard * 1.005, peerToGoal - 0.5))
        }

        if (dist < softRange && baseApproachFade > 0.02) {
            val awayX: Double
            val awayY: Double
            if (dist > LocomotionModule.EPS) {
                awayX = -relX / dist
                awayY = -relY / dist
            } else {
                val angle = if (unit.updateKey < peer.updateKey) 0.0 else PI
                awayX = cos(angle)
                awayY = sin(angle)
            }
            val closeness = clamp((softRange - dist) / max(1.0, softRange - combinedHard * 0.7), 0.0, 1.25)
            val along = awayX * desiredDir.x + awayY * desiredDir.y
            val lateral = awayX * rightVec.x + awayY * rightVec.y

            val lateralGain = if (clusterPerimeterPeer) max(0.08 + 0.92 * corridorOpenness, pairOpenness) else pairOpenness
            val flowScale = if (sameFlow) 0.55 + 0.12 * pairOpenness else 1.0
            val sepGain = (0.38 + 0.42 * ownWeight) * flowScale * closeness * closeness * maximumSpeed * baseApproachFade
            val alongWeight = if (sameFlow) 0.25 else 0.50
            val effAlong = if ((clusterPerimeterPeer || (peerAnchored && finalPoint && !isRangedPursuer && distToTarget < scale.hardRadius * 6.0)) && along < 0.0) {
                0.0
            } else along * alongWeight
            val rawEffLateral = if (clusterPerimeterPeer && dist >= combinedHard && abs(lateral) < 0.25 &&
                resolvePairCanPass(scratch, terrain, peer.position, rightVec, sideBySideSpan)
            ) {
                clusterOutwardSign * 0.75
            } else lateral
            val effLateral = when {
                rawEffLateral < 0.0 && leftWallClear < selfHalfWidth * 2.1 -> 0.0
                rawEffLateral > 0.0 && rightWallClear < selfHalfWidth * 2.1 -> 0.0
                else -> rawEffLateral
            }
            sepX += (desiredDir.x * effAlong + rightVec.x * (effLateral * lateralGain)) * sepGain
            sepY += (desiredDir.y * effAlong + rightVec.y * (effLateral * lateralGain)) * sepGain
        }

        // --- Preemptive right-hand bias for head-on / opposing traffic ---
        val rightShiftFade = if (dockingFade < 0.25) clamp(dockingFade / 0.25, 0.0, 1.0) else 1.0
        if (peerMoving && !isAdmittedSingleLane && rightShiftFade > 0.05) {
            if (peerSpeed > 0.10 * maximumSpeed) {
                val headOnCos = (peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed
                val headOnRange = max(combinedHard * 11.0, (maximumSpeed + peerSpeed) * scale.timeHorizon * 1.45)
                if (headOnCos < -0.20 && fwdDot > -combinedHard * 0.8 && fwdDot < headOnRange &&
                    resolvePairCanPass(scratch, terrain, peer.position, rightVec, sideBySideSpan)
                ) {
                    val laneMargin = combinedComfort * (1.85 + 2.15 * pairOpenness)
                    if (latSigned > -laneMargin && latSigned < laneMargin * 1.15) {
                        val urgency = clamp(1.0 - max(0.0, fwdDot) / headOnRange, 0.25, 1.0)
                        val alignment = clamp((-headOnCos - 0.20) / 0.80, 0.30, 1.0)
                        val sideBoost = if (latSigned >= -combinedHard * 0.6) 1.35 else {
                            clamp(1.0 - (-latSigned) / laneMargin, 0.20, 1.0)
                        }
                        rightShift += (0.75 + 0.65 * pairOpenness) * urgency * alignment * sideBoost * maximumSpeed * rightShiftFade
                    }
                }
            }
        }

        // --- Wide-road overtaking & ranged-arc flanking ---
        overtakeShift += computeOvertakeAndFlankShift(
            unit = unit,
            terrain = terrain,
            scale = scale,
            ownPos = ownPos,
            peer = peer,
            peerVx = peerVx,
            peerVy = peerVy,
            peerSpeed = peerSpeed,
            peerAnchored = peerAnchored,
            peerVerySlow = peerVerySlow,
            sameFlow = sameFlow,
            desiredDir = desiredDir,
            rightVec = rightVec,
            desiredSpeed = desiredSpeed,
            maximumSpeed = maximumSpeed,
            distToTarget = distToTarget,
            combinedHard = combinedHard,
            combinedComfort = combinedComfort,
            fwdDot = fwdDot,
            latSigned = latSigned,
            latAbs = latAbs,
            selfHalfWidth = selfHalfWidth,
            peerHalfWidth = peerHalfWidth,
            sideBySideSpan = sideBySideSpan,
            scratch = scratch,
            pairOpenness = pairOpenness,
            clusterPerimeterPeer = clusterPerimeterPeer,
            dockingFade = dockingFade,
            isRangedPursuer = isRangedPursuer,
            clusterOutwardSign = clusterOutwardSign,
            engagementArcCenter = engagementArcCenter,
            engagementArcRadius = engagementArcRadius,
            neighborsBuf = neighborsBuf,
            neighborCount = neighborCount,
            ignoredContactUnitId = ignoredContactUnitId,
        )

        // --- 3. Full 2D ORCA half-plane for this peer ---
        if (terminalDockingWeight > 0.5 && dist > combinedHard * 1.35) continue
        if (clusterPerimeterPeer && dist > combinedHard * 1.85) continue
        if (corridorOpenness <= 0.05 && latAbs < combinedHard * 1.25 &&
            peerMoving && peerSpeed > LocomotionModule.EPS && abs((peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed) < 0.35 &&
            !resolvePairCanPass(scratch, terrain, peer.position, rightVec, sideBySideSpan)
        ) {
            continue
        }

        val skinFactor = when {
            clusterPerimeterPeer -> 1.002
            terminalDockingWeight > 0.25 -> 1.004
            peerAnchored && finalPoint && distToTarget < scale.hardRadius * 5.0 -> 1.008
            finalPoint && distToTarget < scale.hardRadius * 4.0 -> 1.01
            else -> 1.05
        }
        val lineIdx = scratch.dynCount
        val addedOrca = if (lineIdx < scratch.dynPx.size) {
            buildDynamicOrcaPlaneIntoPrim(
                relX = relX,
                relY = relY,
                distSq = distSq,
                dist = dist,
                ownVx = ownVel.x,
                ownVy = ownVel.y,
                peerVx = peerVx,
                peerVy = peerVy,
                peerSpeed = peerSpeed,
                combinedRadius = combinedHard * skinFactor,
                timeHorizon = when {
                    clusterPerimeterPeer || terminalDockingWeight > 0.25 -> scale.timeHorizon * 0.45
                    peerAnchored -> scale.timeHorizon * 0.65
                    peerMoving && peerSpeed > LocomotionModule.EPS &&
                        (peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed < -0.2 -> scale.timeHorizon * 1.25
                    else -> scale.timeHorizon * 0.85
                },
                delta = delta,
                responsibility = ownWeight,
                desDirX = desiredDir.x,
                desDirY = desiredDir.y,
                peerMoving = peerMoving,
                tieBreakSign = if (unit.updateKey < peer.updateKey) 1.0 else -1.0,
                outIdx = lineIdx,
                scratch = scratch,
            )
        } else false
        if (addedOrca) {
            val sameClusterParked = protectedClusterKey != null &&
                peer.parkedClusterKey === protectedClusterKey
            val canPushPeerBase = peerAnchored &&
                peer.displaceableInContact &&
                !sameClusterParked &&
                canPushMassFrozen(selfMass, peer.mass)
            val peerWallPinned = if (canPushPeerBase) {
                val probeDist = peer.hardRadius + 6.0
                !isPointClearOnTerrain(
                    terrain,
                    peer.position.x + desiredDir.x * probeDist,
                    peer.position.y + desiredDir.y * probeDist,
                    max(1.0, peer.hardRadius * 0.85),
                )
            } else false
            val isPushableStationary = canPushPeerBase && !peerWallPinned
            scratch.dynCount = lineIdx + 1
            if (lineIdx < dynamicPushable.size) dynamicPushable[lineIdx] = isPushableStationary
            if (isPushableStationary && dist <= combinedHard * 1.45 && fwdDot > -0.25) {
                hasClosePushableBlocker = true
            }
            activeDynamicConstraints++
        }
    }

    scratch.sepX = sepX
    scratch.sepY = sepY
    scratch.rightShift = rightShift
    scratch.overtakeShift = overtakeShift
    scratch.activeDynamicConstraints = activeDynamicConstraints
    scratch.hasExistingHardOverlap = hasExistingHardOverlap
    scratch.hasDirectImmovableContact = hasDirectImmovableContact
    scratch.hasClosePushableBlocker = hasClosePushableBlocker
    scratch.clusterOutwardSign = clusterOutwardSign
}


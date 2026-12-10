package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.ScreenPlane
import com.rustedwarfare.reforge.core.sim.MutableUnit
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.EnvelopeMode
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


internal fun LocomotionModule.isOpenWaterAdaptiveCandidate(
    host: UnitMovementHost,
    unit: MutableUnit,
    ownSlot: Int,
    soa: NavStepSoA,
    terrain: PlanningTerrain,
    spatialLayer: SpatialLayer,
    queryRadius: Double,
): Boolean {
    if (terrain.isSubdivided) return false
    val w = terrain.widthTiles
    val h = terrain.heightTiles
    val tw = terrain.tileWidth.toDouble()
    val th = terrain.tileHeight.toDouble()
    val ac = floor(unit.position.x / tw).toInt().coerceIn(0, w - 1)
    val ar = floor(unit.position.y / th).toInt().coerceIn(0, h - 1)
    if (terrain.isBlocked(ac, ar)) return false
    val cf = terrain.clearanceField()
    val aRings = cf.clearanceRingsAt(ar * w + ac)
    if (aRings < LocomotionModule.OPEN_WATER_MIN_RINGS) return false
    val obsBuf = if (ownSlot >= 0) soa.bufferRadius[ownSlot] else unit.definition.bufferBoundingRadius
    val maxCandDist = queryRadius + obsBuf + host.spatialIndex.frozenMaxBufferRadiusFor(spatialLayer)
    return aRings > kotlin.math.ceil(maxCandDist / min(tw, th)).toInt() + 1
}

internal fun LocomotionModule.queryVisibleNeighbors(
    host: UnitMovementHost,
    unit: MutableUnit,
    ownSlot: Int,
    soa: NavStepSoA,
    terrain: PlanningTerrain,
    spatialLayer: SpatialLayer,
    queryRadius: Double,
    protectedClusterKey: Any?,
    scratch: LocomotionModule.Scratch,
    neighborLimit: Int = LocomotionModule.TOP_K_NEIGHBORS,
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
    val obsBuf = if (ownSlot >= 0) soa.bufferRadius[ownSlot] else unit.definition.bufferBoundingRadius
    val maxCandDist = queryRadius + obsBuf + host.spatialIndex.frozenMaxBufferRadiusFor(spatialLayer)
    val allConnectedInRadius = !aBlocked && isSub1 && cf != null && aRings > 1 &&
        aRings > kotlin.math.ceil(maxCandDist / min(tw, th)).toInt() + 1
    val ownOwner = unit.ownerPlayerId
    val ownTeam = if (ownSlot >= 0) soa.teamIds[ownSlot] else (unit.ownerTeamId ?: ownOwner)
    val ownPhasing = unit.factoryExitPhasing
    val ownCenterInBuilding = ownPhasing && unit.phasingCenterInBuilding
    val ownProducer = unit.productionOrigin?.producerId
    val checkFog = host.hasActiveFogVision
    return host.spatialIndex.queryFrozenSlotsTopKInto(
        observer = unit,
        layer = spatialLayer,
        radius = queryRadius,
        limit = neighborLimit,
        includeBufferPadding = true,
        outSlots = scratch.neighborSlots,
        outDistSq = scratch.neighborsDistSq,
        observerSlot = ownSlot,
    ) { s, slot ->
        if (s.hardRadius[slot] <= 0.0 || ownCenterInBuilding || s.isPhasingCenterInBuilding(slot)) {
            return@queryFrozenSlotsTopKInto false
        }
        val otherPhasing = s.isFactoryExitPhasing(slot)
        if (ownPhasing || otherPhasing) {
            val otherProd = s.producerIds[slot]
            val crossFactorySameSide = ownProducer != null && otherProd != null && ownProducer != otherProd &&
                s.teamIds[slot] == ownTeam && !s.isAnchored(slot) && !unit.holdPosition
            if (!crossFactorySameSide &&
                (otherPhasing || protectedClusterKey == null || s.activeClusterKeys[slot] !== protectedClusterKey)
            ) {
                return@queryFrozenSlotsTopKInto false
            }
        }
        if (checkFog && s.ownerPlayerIds[slot] != ownOwner &&
            !host.isVisibleTo(ownOwner, s.positions[slot]!!, s.isNativeTransportPlacement(slot))
        ) return@queryFrozenSlotsTopKInto false
        if (allConnectedInRadius || aBlocked) return@queryFrozenSlotsTopKInto true
        val bc = floor(s.posX[slot] * invTw).toInt().coerceIn(0, w - 1)
        val br = floor(s.posY[slot] * invTh).toInt().coerceIn(0, h - 1)
        if (ac == bc && ar == br) return@queryFrozenSlotsTopKInto true
        if (aRings > 1 && max(abs(bc - ac), abs(br - ar)) < aRings) return@queryFrozenSlotsTopKInto true
        if (isSub1 && cf != null) {
            if (cf.clearanceRingsAt(br * w + bc) == 0) return@queryFrozenSlotsTopKInto true
            aComp != 0 && cf.componentId(bc, br, 1) == aComp
        } else {
            if (terrain.isBlocked(bc, br)) return@queryFrozenSlotsTopKInto true
            terrain.isCellConnected(ac, ar, bc, br)
        }
    }
}

internal fun LocomotionModule.queryOpposingLookahead(
    host: UnitMovementHost,
    unit: MutableUnit,
    ownSlot: Int,
    soa: NavStepSoA,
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
    return host.spatialIndex.queryFrozenSlotsTopKInto(
        observer = unit,
        layer = spatialLayer,
        radius = opposingLookahead,
        limit = LocomotionModule.TOP_K_OPPOSING,
        includeBufferPadding = false,
        outSlots = scratch.opposingSlots,
        outDistSq = scratch.opposingDistSq,
        observerSlot = ownSlot,
    ) { s, slot ->
        if (s.hardRadius[slot] <= 0.0 || s.isPhasingCenterInBuilding(slot) || !s.isMoving(slot) || s.speed[slot] <= 0.12 * maximumSpeed) {
            return@queryFrozenSlotsTopKInto false
        }
        if (s.isFactoryExitPhasing(slot)) {
            val ownProd = unit.productionOrigin?.producerId
            val otherProd = s.producerIds[slot]
            if (ownProd == null || otherProd == null || ownProd == otherProd) return@queryFrozenSlotsTopKInto false
        }
        val spd = s.velSpeed[slot]
        if (spd <= 1e-7 || (desiredDir.x * s.velX[slot] + desiredDir.y * s.velY[slot]) / spd >= -0.25) {
            return@queryFrozenSlotsTopKInto false
        }
        val rx = s.posX[slot] - ux
        val ry = s.posY[slot] - uy
        val fwd = rx * desiredDir.x + ry * desiredDir.y
        if (fwd < -hardRadius * 2.0) return@queryFrozenSlotsTopKInto false
        if (checkFog && s.ownerPlayerIds[slot] != ownOwner &&
            !host.isVisibleTo(ownOwner, s.positions[slot]!!, s.isNativeTransportPlacement(slot))
        ) return@queryFrozenSlotsTopKInto false
        if (allConnectedInRadius || aBlocked) return@queryFrozenSlotsTopKInto true
        val bc = floor(s.posX[slot] * invTw).toInt().coerceIn(0, w - 1)
        val br = floor(s.posY[slot] * invTh).toInt().coerceIn(0, h - 1)
        if (cf != null) {
            if (aRings > 1 && max(abs(bc - ac), abs(br - ar)) < aRings) return@queryFrozenSlotsTopKInto true
            if (cf.clearanceRingsAt(br * w + bc) == 0) return@queryFrozenSlotsTopKInto true
            aComp != 0 && cf.componentId(bc, br, 1) == aComp
        } else {
            samePassableComponent(terrain, unit.position, s.positions[slot]!!)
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
    soa: NavStepSoA,
    opposingSlots: IntArray,
    opposingCount: Int,
): Double {
    var oppAccum = 0.0
    val posX = soa.posX
    val posY = soa.posY
    val hardR = soa.hardRadius
    val ids = soa.unitIds
    for (i in 0 until opposingCount) {
        val slot = opposingSlots[i]
        if (ignoredContactUnitId != null && ids[slot] == ignoredContactUnitId) continue
        val rpx = posX[slot] - ownPos.x
        val rpy = posY[slot] - ownPos.y
        val forwardProj = rpx * desiredDir.x + rpy * desiredDir.y
        val lateralOffset = rpx * rightVec.x + rpy * rightVec.y
        val combinedHard = hardRadius + hardR[slot]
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
    soa: NavStepSoA,
    selfAx: Double,
    selfAy: Double,
    selfHs: Double,
    selfCapR: Double,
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
    config: KinematicsExperimentConfig = KinematicsExperimentConfig.DEFAULT,
    scratch: LocomotionModule.Scratch,
) {
    val forceStrictEnvelope = config.envelopeMode == EnvelopeMode.STRICT_HARD_HULL
    val neighborSlots = scratch.neighborSlots
    val isRangedPursuer = engagementArcCenter != null && engagementArcRadius > scale.hardRadius * 4.0

    var rightShift = 0.0
    var overtakeShift = 0.0
    var activeDynamicConstraints = 0
    var hasExistingHardOverlap = false
    var hasDirectImmovableContact = false
    var hasClosePushableBlocker = false

    val dynamicPushable = scratch.dynamicPushable
    scratch.dynCount = 0

    val posX = soa.posX
    val posY = soa.posY
    val ids = soa.unitIds
    val keys = soa.updateKeys
    val hardR = soa.hardRadius
    val bufR = soa.bufferRadius
    val spineAx = soa.spineAx
    val spineAy = soa.spineAy
    val halfSpine = soa.halfSpine
    val capRadius = soa.capRadius
    val velX = soa.velX
    val velY = soa.velY
    val velSpeed = soa.velSpeed
    val headings = soa.heading
    val masses = soa.mass

    // Pure geometric centroid of nearby stationary obstacles from step-start frozen snapshot (zero allocation,
    // zero mutable peer reads, zero upper-command state) so tangential symmetry-breaking always peels outward
    // around the free perimeter of an obstacle cluster.
    var anchorSumX = 0.0
    var anchorSumY = 0.0
    var anchorCount = 0
    for (i in 0 until neighborCount) {
        val pSlot = neighborSlots[i]
        if (ignoredContactUnitId != null && ids[pSlot] == ignoredContactUnitId) continue
        if (soa.isAnchored(pSlot)) {
            anchorSumX += posX[pSlot]
            anchorSumY += posY[pSlot]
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

    val rawSelfMass = unit.definition.mass
    val selfMassPrim = if (rawSelfMass != null && rawSelfMass.isFinite() && rawSelfMass > 0.0) rawSelfMass else 0.0
    val selfIsCircle = unit.definition.movementCollision is MovementCollisionShape.Circle
    val selfStrictWall = unit.definition.strictExteriorWall
    val selfHardCoreScale = unit.definition.effectiveHardCoreScale
    val selfCircleCore = !selfIsCircle && unit.definition.hardCoreCollision is MovementCollisionShape.Circle
    scratch.sepX = 0.0
    scratch.sepY = 0.0
    scratch.strongSepX = 0.0
    scratch.strongSepY = 0.0
    val spinePairOut = scratch.spinePairOut

    for (i in 0 until neighborCount) {
        val peerSlot = neighborSlots[i]
        val peerId = ids[peerSlot]!!
        if (ignoredContactUnitId != null && peerId == ignoredContactUnitId) continue

        val peerX = posX[peerSlot]
        val peerY = posY[peerSlot]
        val relX = peerX - ownPos.x
        val relY = peerY - ownPos.y
        val distSq = relX * relX + relY * relY
        val peerAnchored = soa.isAnchored(peerSlot)
        val peerMoving = !peerAnchored
        val peerHard = hardR[peerSlot]
        val peerBuf = bufR[peerSlot]
        val peerCapR = capRadius[peerSlot]
        val peerHs = halfSpine[peerSlot]
        val peerAx = spineAx[peerSlot]
        val peerAy = spineAy[peerSlot]
        val pairStrict = forceStrictEnvelope || selfStrictWall || soa.isStrictExteriorWall(peerSlot)
        val peerSameGroupParked = (selfIsCircle || selfCircleCore) && peerAnchored && protectedClusterKey != null &&
            neighborCount <= 2 && corridorOpenness >= 0.85 &&
            soa.parkedClusterKeys[peerSlot] === protectedClusterKey
        val enforceFullShell = pairStrict || peerSameGroupParked
        val effSelfCoreScale = if (enforceFullShell) 1.0 else selfHardCoreScale
        val effPeerCoreScale = if (enforceFullShell) 1.0 else soa.hardCoreScale[peerSlot]
        val bothCircles = selfIsCircle && !soa.isCapsule(peerSlot)
        val combinedHard: Double
        val combinedCoreHard: Double
        val combinedComfort: Double
        val dist: Double
        val maxInteractDist: Double
        val surfaceClearance: Double
        val awayX: Double
        val awayY: Double
        val peerUpdateKey = keys[peerSlot]!!
        if (bothCircles) {
            combinedHard = scale.hardRadius + peerHard
            combinedCoreHard = scale.hardRadius * effSelfCoreScale + peerHard * effPeerCoreScale
            combinedComfort = max(
                scale.comfortSpacing + peerHard * 1.15,
                scale.hardRadius + peerHard + 0.15 * min(scale.hardRadius, peerHard),
            )
            maxInteractDist = if (peerAnchored) {
                max(combinedComfort * 2.5, combinedHard * 3.8)
            } else {
                max(scale.perceptionRadius + peerHard, combinedComfort * 2.2)
            }
            if (distSq > maxInteractDist * maxInteractDist) continue
            dist = sqrt(distSq)
            if (dist > maxInteractDist) continue
            surfaceClearance = dist - combinedHard
            if (dist - combinedCoreHard < -1e-4) {
                hasExistingHardOverlap = true
            }
            if (dist > LocomotionModule.EPS) {
                awayX = -relX / dist
                awayY = -relY / dist
            } else {
                val angle = if (unit.updateKey < peerUpdateKey) 0.0 else PI
                awayX = cos(angle)
                awayY = sin(angle)
            }
        } else {
            dist = sqrt(distSq)
            val minCapSum = max(1.0, selfCapR + peerCapR)
            val maxBoundSum = scale.hardRadius + peerHard
            val comfortPad = max(6.0, 4.0 + 0.35 * minCapSum)
            val upperComfort = maxBoundSum + comfortPad
            val upperInteract = if (peerAnchored) {
                max(upperComfort * 2.5, maxBoundSum * 3.8)
            } else {
                max(scale.perceptionRadius + peerHard, upperComfort * 2.2)
            }
            if (dist > upperInteract) continue
            // Single closed-form 100% hull surface clearance + closest spine pair normal
            surfaceClearance = UnifiedCapsuleKernel.closestSpinePairInto(
                ownPos.x, ownPos.y, selfAx, selfAy, selfHs, selfCapR,
                peerX, peerY, peerAx, peerAy, peerHs, peerCapR,
                spinePairOut,
            )
            combinedHard = if (dist > 1e-4) (dist - surfaceClearance).coerceIn(minCapSum, maxBoundSum) else minCapSum
            combinedComfort = combinedHard + comfortPad
            maxInteractDist = if (peerAnchored) {
                max(combinedComfort * 2.5, combinedHard * 3.8)
            } else {
                max(scale.perceptionRadius + peerHard, combinedComfort * 2.2)
            }
            if (dist > maxInteractDist) continue
            val selfCoreHs = if (enforceFullShell) selfHs else if (selfCircleCore) 0.0 else selfHs * effSelfCoreScale
            val selfCoreCapR = selfCapR * effSelfCoreScale
            val peerCoreHs = soa.coreHalfSpine(peerSlot, enforceFullShell)
            val peerCoreCapR = soa.coreCapRadius(peerSlot, enforceFullShell)
            val coreClearance = if (enforceFullShell) surfaceClearance else UnifiedCapsuleKernel.signedClearance(
                -relX, -relY,
                selfAx, selfAy, selfCoreHs, selfCoreCapR,
                peerAx, peerAy, peerCoreHs, peerCoreCapR,
            )
            if (coreClearance < -1e-4) {
                hasExistingHardOverlap = true
            }
            val minCoreSum = max(1.0, selfCoreCapR + peerCoreCapR)
            val maxCoreSum = max(minCoreSum, (selfCoreHs + selfCoreCapR) + (peerCoreHs + peerCoreCapR))
            combinedCoreHard = if (dist > 1e-4) (dist - coreClearance).coerceIn(minCoreSum, maxCoreSum) else minCoreSum
            val spDx = spinePairOut[0] - spinePairOut[2]
            val spDy = spinePairOut[1] - spinePairOut[3]
            val spLen = sqrt(spDx * spDx + spDy * spDy)
            if (spLen > LocomotionModule.EPS) {
                awayX = spDx / spLen
                awayY = spDy / spLen
            } else if (dist > LocomotionModule.EPS) {
                awayX = -relX / dist
                awayY = -relY / dist
            } else {
                val angle = if (unit.updateKey < peerUpdateKey) 0.0 else PI
                awayX = cos(angle)
                awayY = sin(angle)
            }
        }
        val peerVx = velX[peerSlot]
        val peerVy = velY[peerSlot]
        val peerSpeed = velSpeed[peerSlot]

        val fwdDot = relX * desiredDir.x + relY * desiredDir.y
        val latSigned = relX * rightVec.x + relY * rightVec.y
        val latAbs = abs(latSigned)
        val peerHalfWidth = UnifiedCapsuleKernel.transverseHalfWidth(peerAx, peerAy, peerHs, peerCapR, rightVec.x, rightVec.y)
        val sideBySideSpan = (selfHalfWidth + peerHalfWidth) * 2.0 + 4.0
        scratch.pairSpanState = if (localClearanceWorld < sideBySideSpan) 1 else 0 // 0=lazy, 1=false, 2=true

        val ptgDx = peerX - desiredTarget.x
        val ptgDy = peerY - desiredTarget.y
        val peerToGoal = sqrt(ptgDx * ptgDx + ptgDy * ptgDy)
        val peerVerySlow = peerAnchored || peerSpeed < 0.05 * maximumSpeed

        // Single-lane admitted vehicle: ignore waiting opposing traffic outside the mouth and push opposing
        // stragglers inside the lane per ADR-009 (even while they are being displaced backward!), while preserving
        // full 2D ORCA car-following behind same-lane codirectional front vehicles and all static terrain wall half-planes.
        if (isAdmittedSingleLane) {
            val pRad = Math.toRadians(headings[peerSlot])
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

        val peerDisplaceable = soa.isDisplaceable(peerSlot)
        // Pure geometric cluster-perimeter vs isolated-contact classification (identical for single & group moves!):
        val clusterPerimeterPeer = peerAnchored && !isRangedPursuer && (
            !peerDisplaceable ||
                anchorCount >= 2 ||
                (!finalPoint && dist > combinedHard * 1.03 && distToTarget <= scale.hardRadius * 12.0)
            )

        val deferAction = shouldDeferNeighborToContact(
            unit = unit,
            terrain = terrain,
            contactLayer = contactLayer,
            scale = scale,
            selfMassPrim = selfMassPrim,
            soa = soa,
            peerSlot = peerSlot,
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
            combinedHard = combinedCoreHard,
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

        val ownWeight = computeResponsibilitySoa(selfMassPrim, scale.hardRadius, movement, soa, peerSlot, peerAnchored)

        // --- Three-tier progressive soft separation (ADR-024 §2.2 / ENG-P027-004) ---
        val pairOpenness = if (corridorOpenness >= 0.35) {
            corridorOpenness
        } else if (resolvePairCanPass(scratch, terrain, peerX, peerY, rightVec, sideBySideSpan)) {
            0.35
        } else {
            corridorOpenness
        }
        val sameFlow = peerMoving && peerSpeed > 0.1 * maximumSpeed &&
            ((peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed) > 0.35
        val pairCanPass = if (clusterPerimeterPeer && surfaceClearance >= 0.0 &&
            surfaceClearance < SoftContactEnvelope.BREATHING_FRACTION * (selfCapR + peerCapR)
        ) {
            resolvePairCanPass(scratch, terrain, peerX, peerY, rightVec, sideBySideSpan)
        } else {
            false
        }
        if (config.enableSoftSeparation) {
            SoftContactEnvelope.accumulatePairIntoScratch(
                surfaceClearance = surfaceClearance,
                awayX = awayX,
                awayY = awayY,
                pairStrict = pairStrict,
                selfCapR = selfCapR,
                peerCapR = peerCapR,
                selfCoreScale = if (pairStrict) 1.0 else selfHardCoreScale,
                peerCoreScale = if (pairStrict) 1.0 else soa.hardCoreScale[peerSlot],
                ownVx = ownVel.x,
                ownVy = ownVel.y,
                peerVx = peerVx,
                peerVy = peerVy,
                maximumSpeed = maximumSpeed,
                ownWeight = ownWeight,
                localClearanceWorld = localClearanceWorld,
                selfHalfWidth = selfHalfWidth,
                leftWallClear = leftWallClear,
                rightWallClear = rightWallClear,
                desiredDirX = desiredDir.x,
                desiredDirY = desiredDir.y,
                rightVecX = rightVec.x,
                rightVecY = rightVec.y,
                sameFlow = sameFlow,
                corridorOpenness = corridorOpenness,
                pairOpenness = pairOpenness,
                clusterPerimeterPeer = clusterPerimeterPeer,
                terminalDockingWeight = terminalDockingWeight,
                dockingFade = dockingFade,
                clusterOutwardSign = clusterOutwardSign,
                pairCanPass = pairCanPass,
                peerAnchored = peerAnchored,
                isAdmittedSingleLane = isAdmittedSingleLane,
                latAbs = latAbs,
                combinedCoreHard = combinedCoreHard,
                scratch = scratch,
            )
        }

        // --- Preemptive right-hand bias for head-on / opposing traffic ---
        val rightShiftFade = if (dockingFade < 0.25) clamp(dockingFade / 0.25, 0.0, 1.0) else 1.0
        if (peerMoving && !isAdmittedSingleLane && rightShiftFade > 0.05) {
            if (peerSpeed > 0.10 * maximumSpeed) {
                val headOnCos = (peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed
                val headOnRange = max(combinedHard * 11.0, (maximumSpeed + peerSpeed) * scale.timeHorizon * 1.45)
                if (headOnCos < -0.20 && fwdDot > -combinedHard * 0.8 && fwdDot < headOnRange &&
                    resolvePairCanPass(scratch, terrain, peerX, peerY, rightVec, sideBySideSpan)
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
        if (!isAdmittedSingleLane) {
            overtakeShift += computeOvertakeAndFlankShift(
                unit = unit,
                terrain = terrain,
                scale = scale,
                ownPos = ownPos,
                soa = soa,
                peerSlot = peerSlot,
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
                neighborSlots = neighborSlots,
                neighborCount = neighborCount,
                ignoredContactUnitId = ignoredContactUnitId,
            )
        }

        // --- 3. Full 2D ORCA half-plane for this peer ---
        if (terminalDockingWeight > 0.5 && dist > combinedHard * 1.35) continue
        if (clusterPerimeterPeer && dist > combinedHard * 1.85) continue
        if (corridorOpenness <= 0.05 && latAbs < combinedHard * 1.25 &&
            peerMoving && peerSpeed > LocomotionModule.EPS && abs((peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed) < 0.35 &&
            !resolvePairCanPass(scratch, terrain, peerX, peerY, rightVec, sideBySideSpan)
        ) {
            continue
        }

        val skinFactor = when {
            isAdmittedSingleLane -> 1.002
            clusterPerimeterPeer -> 1.002
            terminalDockingWeight > 0.25 -> 1.004
            peerAnchored && finalPoint && distToTarget < scale.hardRadius * 5.0 -> 1.008
            finalPoint && distToTarget < scale.hardRadius * 4.0 -> 1.01
            else -> 1.05
        }
        val lineIdx = scratch.dynCount
        val addedOrca = if (config.enableOrca && lineIdx < scratch.dynPx.size) {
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
                combinedRadius = combinedCoreHard * skinFactor,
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
                tieBreakSign = if (unit.updateKey < peerUpdateKey) 1.0 else -1.0,
                outIdx = lineIdx,
                scratch = scratch,
            )
        } else false
        if (addedOrca) {
            val sameClusterParked = protectedClusterKey != null &&
                soa.parkedClusterKeys[peerSlot] === protectedClusterKey
            val canPushPeerBase = peerAnchored &&
                peerDisplaceable &&
                !sameClusterParked &&
                canPushMassPrim(selfMassPrim, masses[peerSlot])
            val peerWallPinned = if (canPushPeerBase) {
                val probeDist = peerHard + 6.0
                !isPointClearOnTerrain(
                    terrain,
                    peerX + desiredDir.x * probeDist,
                    peerY + desiredDir.y * probeDist,
                    max(1.0, peerHard * 0.85),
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

    scratch.rightShift = rightShift
    scratch.overtakeShift = overtakeShift
    scratch.activeDynamicConstraints = activeDynamicConstraints
    scratch.hasExistingHardOverlap = hasExistingHardOverlap
    scratch.hasDirectImmovableContact = hasDirectImmovableContact
    scratch.hasClosePushableBlocker = hasClosePushableBlocker
    scratch.clusterOutwardSign = clusterOutwardSign
}


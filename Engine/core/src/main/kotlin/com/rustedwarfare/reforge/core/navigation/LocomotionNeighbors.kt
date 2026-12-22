package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.EnvelopeMode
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
    val cf = if (!aBlocked && isSub1) terrain.clearanceField() else null
    val aRings = if (!aBlocked && isSub1 && cf != null) cf.clearanceRingsAt(ar * w + ac) else 0
    val obsBuf = if (ownSlot >= 0) soa.bufferRadius[ownSlot] else unit.definition.bufferBoundingRadius
    val maxCandDist = queryRadius + obsBuf + host.spatialIndex.frozenMaxBufferRadiusFor(spatialLayer)
    val allConnectedInRadius = !aBlocked && isSub1 && cf != null && aRings > 1 &&
        aRings > kotlin.math.ceil(maxCandDist / min(tw, th)).toInt() + 1
    var aComp = -1
    val ownOwner = unit.ownerPlayerId
    val ownTeam = if (ownSlot >= 0) soa.teamIds[ownSlot] else (unit.ownerTeamId ?: ownOwner)
    val ownPhasing = unit.factoryExitPhasing
    if (ownPhasing && unit.phasingCenterInBuilding) return 0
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
        if (s.hardRadius[slot] <= 0.0 || s.isPhasingCenterInBuilding(slot)) {
            return@queryFrozenSlotsTopKInto false
        }
        val otherPhasing = s.isFactoryExitPhasing(slot)
        if (ownPhasing || otherPhasing) {
            val ownFriendlyOnly = ownPhasing && unit.phasingFriendlyClearance
            val ownInBuilding = ownPhasing && !unit.phasingFriendlyClearance
            val otherFriendlyOnly = otherPhasing && s.isPhasingFriendlyClearance(slot)
            val otherInBuilding = otherPhasing && !otherFriendlyOnly
            if (!ownInBuilding && !otherInBuilding) {
                // Both units have cleared buildings (at least one is in friendly-only clearance):
                // strictly NEVER skip enemies; skip same-team peers only on production-exit or core overlap.
                if (s.teamIds[slot] == ownTeam) {
                    if (ownFriendlyOnly && unit.moveTarget != null && unit.originMoveId?.startsWith("production-exit:") == true) {
                        return@queryFrozenSlotsTopKInto false
                    }
                    val ownCoreR = unit.definition.hardCoreCollision.boundingRadius
                    val peerCoreR = s.hardRadius[slot] * s.hardCoreScale[slot]
                    val dSq = (s.posX[slot] - unit.position.x).let { it * it } +
                        (s.posY[slot] - unit.position.y).let { it * it }
                    val overlapBound = ownCoreR + peerCoreR + 2.0
                    if (dSq <= overlapBound * overlapBound) {
                        return@queryFrozenSlotsTopKInto false
                    }
                }
            } else if (ownInBuilding && s.teamIds[slot] == ownTeam &&
                unit.moveTarget != null &&
                unit.originMoveId?.startsWith("production-exit:") == true &&
                protectedClusterKey != null
            ) {
                // While a no-rally fan unit's rear hull still overlaps its producer footprint, do not
                // swerve sideways into an adjacent factory wall to yield to same-team peers.
                return@queryFrozenSlotsTopKInto false
            } else {
                val otherProd = s.producerIds[slot]
                val crossFactorySameSide = ownProducer != null && otherProd != null && ownProducer != otherProd &&
                    s.teamIds[slot] == ownTeam && !s.isAnchored(slot) && !unit.holdPosition
                if (!crossFactorySameSide &&
                    (otherPhasing || protectedClusterKey == null || s.activeClusterKeys[slot] !== protectedClusterKey)
                ) {
                    return@queryFrozenSlotsTopKInto false
                }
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
            if (aComp < 0) aComp = cf.componentId(ac, ar)
            aComp != 0 && cf.componentId(bc, br) == aComp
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
    val allConnectedInRadius = !aBlocked && cf != null && aRings > 1 &&
        aRings > kotlin.math.ceil(opposingLookahead / min(tw, th)).toInt() + 1
    var aComp = -1
    val ownOwner = unit.ownerPlayerId
    val ownTeam = if (ownSlot >= 0) soa.teamIds[ownSlot] else (unit.ownerTeamId ?: ownOwner)
    val checkFog = host.hasActiveFogVision
    val ux = unit.position.x
    val uy = unit.position.y
    val minimumSpeed = 0.12 * maximumSpeed
    val ownProducer = unit.productionOrigin?.producerId
    val rearLimit = -hardRadius * 2.0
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
        if (s.hardRadius[slot] <= 0.0 || s.isPhasingCenterInBuilding(slot) || !s.isMoving(slot) || s.speed[slot] <= minimumSpeed) {
            return@queryFrozenSlotsTopKInto false
        }
        if (s.isFactoryExitPhasing(slot)) {
            val otherFriendlyOnly = s.isPhasingFriendlyClearance(slot)
            if (!otherFriendlyOnly || s.teamIds[slot] == ownTeam) {
                val otherProd = s.producerIds[slot]
                if (ownProducer == null || otherProd == null || ownProducer == otherProd) return@queryFrozenSlotsTopKInto false
            }
        }
        val spd = s.velSpeed[slot]
        if (spd <= 1e-7 || (desiredDir.x * s.velX[slot] + desiredDir.y * s.velY[slot]) / spd >= -0.25) {
            return@queryFrozenSlotsTopKInto false
        }
        val rx = s.posX[slot] - ux
        val ry = s.posY[slot] - uy
        val fwd = rx * desiredDir.x + ry * desiredDir.y
        if (fwd < rearLimit) return@queryFrozenSlotsTopKInto false
        if (checkFog && s.ownerPlayerIds[slot] != ownOwner &&
            !host.isVisibleTo(ownOwner, s.positions[slot]!!, s.isNativeTransportPlacement(slot))
        ) return@queryFrozenSlotsTopKInto false
        if (allConnectedInRadius || aBlocked) return@queryFrozenSlotsTopKInto true
        val bc = floor(s.posX[slot] * invTw).toInt().coerceIn(0, w - 1)
        val br = floor(s.posY[slot] * invTh).toInt().coerceIn(0, h - 1)
        if (cf != null) {
            if (aRings > 1 && max(abs(bc - ac), abs(br - ar)) < aRings) return@queryFrozenSlotsTopKInto true
            if (cf.clearanceRingsAt(br * w + bc) == 0) return@queryFrozenSlotsTopKInto true
            if (aComp < 0) aComp = cf.componentId(ac, ar)
            aComp != 0 && cf.componentId(bc, br) == aComp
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
    val corridorBand = opposingLookahead * (0.28 + 0.30 * corridorOpenness)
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
        val laneBand = max(combinedHard * 3.5, corridorBand)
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

    scratch.rightShift = 0.0
    scratch.overtakeShift = 0.0
    scratch.activeDynamicConstraints = 0
    scratch.hasExistingHardOverlap = false
    scratch.hasDirectImmovableContact = false
    scratch.hasClosePushableBlocker = false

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
    val anchorCount = computeClusterOutwardIntoScratch(
        unit = unit,
        ownPos = ownPos,
        rightVec = rightVec,
        neighborSlots = neighborSlots,
        neighborCount = neighborCount,
        ignoredContactUnitId = ignoredContactUnitId,
        soa = soa,
        scratch = scratch,
    )
    val clusterOutwardSign = scratch.clusterOutwardSign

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
    val slowSpeed = 0.05 * maximumSpeed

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
                scratch.hasExistingHardOverlap = true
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
            val minCapSum = max(1.0, selfCapR + peerCapR)
            val maxBoundSum = scale.hardRadius + peerHard
            val comfortPad = max(6.0, 4.0 + 0.35 * minCapSum)
            val upperComfort = maxBoundSum + comfortPad
            val upperInteract = if (peerAnchored) {
                max(upperComfort * 2.5, maxBoundSum * 3.8)
            } else {
                max(scale.perceptionRadius + peerHard, upperComfort * 2.2)
            }
            // The next representable radius leaves the rounded sqrt boundary intact.
            val padded = Math.nextUp(upperInteract)
            if (distSq > padded * padded) continue
            dist = sqrt(distSq)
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
                scratch.hasExistingHardOverlap = true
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
        val peerVerySlow = peerAnchored || peerSpeed < slowSpeed

        if (isAdmittedSingleLane && shouldSkipAdmittedSingleLanePeer(
                unit = unit,
                peerHeading = headings[peerSlot],
                peerMoving = peerMoving,
                peerAnchored = peerAnchored,
                peerVerySlow = peerVerySlow,
                peerVx = peerVx,
                peerVy = peerVy,
                desiredDir = desiredDir,
                fwdDot = fwdDot,
                latAbs = latAbs,
                combinedHard = combinedHard,
                localClearanceWorld = localClearanceWorld,
                selfHalfWidth = selfHalfWidth,
            )
        ) {
            continue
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
            if (deferAction == 2) scratch.hasDirectImmovableContact = true
            continue
        }

        val ownWeight = computeResponsibilitySoa(selfMassPrim, scale.hardRadius, movement, soa, peerSlot, peerAnchored)
        applyNeighborAvoidanceForcesIntoScratch(
            unit = unit,
            terrain = terrain,
            scale = scale,
            config = config,
            soa = soa,
            peerSlot = peerSlot,
            peerUpdateKey = peerUpdateKey,
            peerX = peerX,
            peerY = peerY,
            peerHard = peerHard,
            peerCapR = peerCapR,
            peerAnchored = peerAnchored,
            peerMoving = peerMoving,
            peerVerySlow = peerVerySlow,
            peerDisplaceable = peerDisplaceable,
            peerVx = peerVx,
            peerVy = peerVy,
            peerSpeed = peerSpeed,
            relX = relX,
            relY = relY,
            distSq = distSq,
            dist = dist,
            surfaceClearance = surfaceClearance,
            awayX = awayX,
            awayY = awayY,
            pairStrict = pairStrict,
            selfCapR = selfCapR,
            selfHardCoreScale = selfHardCoreScale,
            selfMassPrim = selfMassPrim,
            ownPos = ownPos,
            ownVel = ownVel,
            ownWeight = ownWeight,
            desiredDir = desiredDir,
            rightVec = rightVec,
            desiredSpeed = desiredSpeed,
            maximumSpeed = maximumSpeed,
            distToTarget = distToTarget,
            finalPoint = finalPoint,
            delta = delta,
            terminalDockingWeight = terminalDockingWeight,
            dockingFade = dockingFade,
            protectedClusterKey = protectedClusterKey,
            isAdmittedSingleLane = isAdmittedSingleLane,
            localClearanceWorld = localClearanceWorld,
            leftWallClear = leftWallClear,
            rightWallClear = rightWallClear,
            selfHalfWidth = selfHalfWidth,
            peerHalfWidth = peerHalfWidth,
            corridorOpenness = corridorOpenness,
            sideBySideSpan = sideBySideSpan,
            clusterPerimeterPeer = clusterPerimeterPeer,
            isRangedPursuer = isRangedPursuer,
            clusterOutwardSign = clusterOutwardSign,
            engagementArcCenter = engagementArcCenter,
            engagementArcRadius = engagementArcRadius,
            neighborSlots = neighborSlots,
            neighborCount = neighborCount,
            ignoredContactUnitId = ignoredContactUnitId,
            fwdDot = fwdDot,
            latSigned = latSigned,
            latAbs = latAbs,
            combinedHard = combinedHard,
            combinedCoreHard = combinedCoreHard,
            combinedComfort = combinedComfort,
            dynamicPushable = dynamicPushable,
            masses = masses,
            scratch = scratch,
        )
    }

    scratch.clusterOutwardSign = clusterOutwardSign
}


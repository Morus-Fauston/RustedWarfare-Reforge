package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.KinematicsExperimentConfig
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

internal fun LocomotionModule.applyNeighborAvoidanceForcesIntoScratch(
    unit: MutableUnit,
    terrain: PlanningTerrain,
    scale: LocomotionModule.KinematicScale,
    config: KinematicsExperimentConfig,
    soa: NavStepSoA,
    peerSlot: Int,
    peerUpdateKey: String,
    peerX: Double,
    peerY: Double,
    peerHard: Double,
    peerCapR: Double,
    peerAnchored: Boolean,
    peerMoving: Boolean,
    peerVerySlow: Boolean,
    peerDisplaceable: Boolean,
    peerVx: Double,
    peerVy: Double,
    peerSpeed: Double,
    relX: Double,
    relY: Double,
    distSq: Double,
    dist: Double,
    surfaceClearance: Double,
    awayX: Double,
    awayY: Double,
    pairStrict: Boolean,
    selfCapR: Double,
    selfHardCoreScale: Double,
    selfMassPrim: Double,
    ownPos: Position,
    ownVel: LocomotionModule.Vec2,
    ownWeight: Double,
    desiredDir: LocomotionModule.Vec2,
    rightVec: LocomotionModule.Vec2,
    desiredSpeed: Double,
    maximumSpeed: Double,
    distToTarget: Double,
    finalPoint: Boolean,
    delta: Double,
    terminalDockingWeight: Double,
    dockingFade: Double,
    protectedClusterKey: Any?,
    isAdmittedSingleLane: Boolean,
    localClearanceWorld: Double,
    leftWallClear: Double,
    rightWallClear: Double,
    selfHalfWidth: Double,
    peerHalfWidth: Double,
    corridorOpenness: Double,
    sideBySideSpan: Double,
    clusterPerimeterPeer: Boolean,
    isRangedPursuer: Boolean,
    clusterOutwardSign: Double,
    engagementArcCenter: Position?,
    engagementArcRadius: Double,
    neighborSlots: IntArray,
    neighborCount: Int,
    ignoredContactUnitId: String?,
    fwdDot: Double,
    latSigned: Double,
    latAbs: Double,
    combinedHard: Double,
    combinedCoreHard: Double,
    combinedComfort: Double,
    dynamicPushable: BooleanArray,
    masses: DoubleArray,
    scratch: LocomotionModule.Scratch,
) {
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

    scratch.rightShift += computeHeadOnRightShiftForPeer(
        terrain = terrain,
        scale = scale,
        peerX = peerX,
        peerY = peerY,
        peerVx = peerVx,
        peerVy = peerVy,
        peerSpeed = peerSpeed,
        peerMoving = peerMoving,
        isAdmittedSingleLane = isAdmittedSingleLane,
        dockingFade = dockingFade,
        desiredDir = desiredDir,
        rightVec = rightVec,
        maximumSpeed = maximumSpeed,
        combinedHard = combinedHard,
        combinedComfort = combinedComfort,
        fwdDot = fwdDot,
        latSigned = latSigned,
        sideBySideSpan = sideBySideSpan,
        pairOpenness = pairOpenness,
        scratch = scratch,
    )

    if (!isAdmittedSingleLane) {
        scratch.overtakeShift += computeOvertakeAndFlankShift(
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

    val orcaFlags = tryAddDynamicOrcaForPeer(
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
        peerAnchored = peerAnchored,
        peerMoving = peerMoving,
        peerDisplaceable = peerDisplaceable,
        peerVx = peerVx,
        peerVy = peerVy,
        peerSpeed = peerSpeed,
        relX = relX,
        relY = relY,
        distSq = distSq,
        dist = dist,
        fwdDot = fwdDot,
        latAbs = latAbs,
        combinedHard = combinedHard,
        combinedCoreHard = combinedCoreHard,
        ownVel = ownVel,
        ownWeight = ownWeight,
        selfMassPrim = selfMassPrim,
        desiredDir = desiredDir,
        rightVec = rightVec,
        distToTarget = distToTarget,
        finalPoint = finalPoint,
        delta = delta,
        terminalDockingWeight = terminalDockingWeight,
        protectedClusterKey = protectedClusterKey,
        isAdmittedSingleLane = isAdmittedSingleLane,
        corridorOpenness = corridorOpenness,
        sideBySideSpan = sideBySideSpan,
        clusterPerimeterPeer = clusterPerimeterPeer,
        dynamicPushable = dynamicPushable,
        masses = masses,
        scratch = scratch,
    )
    if ((orcaFlags and 1) != 0) {
        if ((orcaFlags and 2) != 0) scratch.hasClosePushableBlocker = true
        scratch.activeDynamicConstraints++
    }
}

internal fun LocomotionModule.computeClusterOutwardIntoScratch(
    unit: MutableUnit,
    ownPos: Position,
    rightVec: LocomotionModule.Vec2,
    neighborSlots: IntArray,
    neighborCount: Int,
    ignoredContactUnitId: String?,
    soa: NavStepSoA,
    scratch: LocomotionModule.Scratch,
): Int {
    val posX = soa.posX
    val posY = soa.posY
    val ids = soa.unitIds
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
    scratch.clusterOutwardSign = when {
        outwardDot > 1.0 -> 1.0
        outwardDot < -1.0 -> -1.0
        else -> if ((stableTieHash(unit.updateKey) and 1L) == 0L) -1.0 else 1.0
    }
    return anchorCount
}

internal fun shouldSkipAdmittedSingleLanePeer(
    unit: MutableUnit,
    peerHeading: Double,
    peerMoving: Boolean,
    peerAnchored: Boolean,
    peerVerySlow: Boolean,
    peerVx: Double,
    peerVy: Double,
    desiredDir: LocomotionModule.Vec2,
    fwdDot: Double,
    latAbs: Double,
    combinedHard: Double,
    localClearanceWorld: Double,
    selfHalfWidth: Double,
): Boolean {
    val pRad = Math.toRadians(peerHeading)
    val peerOpposing = (sin(pRad) * desiredDir.x - cos(pRad) * desiredDir.y) < 0.15 ||
        (peerMoving && (peerVx * desiredDir.x + peerVy * desiredDir.y) < -0.10)
    val skipPinnedAnchor = peerVerySlow &&
        unit.hardContactLimitedTicks >= 18L &&
        localClearanceWorld >= selfHalfWidth * 2.2
    return !skipPinnedAnchor &&
        (peerOpposing || fwdDot <= 0.0 || (peerAnchored && latAbs >= combinedHard * 1.05))
}

private fun LocomotionModule.computeHeadOnRightShiftForPeer(
    terrain: PlanningTerrain,
    scale: LocomotionModule.KinematicScale,
    peerX: Double,
    peerY: Double,
    peerVx: Double,
    peerVy: Double,
    peerSpeed: Double,
    peerMoving: Boolean,
    isAdmittedSingleLane: Boolean,
    dockingFade: Double,
    desiredDir: LocomotionModule.Vec2,
    rightVec: LocomotionModule.Vec2,
    maximumSpeed: Double,
    combinedHard: Double,
    combinedComfort: Double,
    fwdDot: Double,
    latSigned: Double,
    sideBySideSpan: Double,
    pairOpenness: Double,
    scratch: LocomotionModule.Scratch,
): Double {
    val rightShiftFade = if (dockingFade < 0.25) clamp(dockingFade / 0.25, 0.0, 1.0) else 1.0
    if (!peerMoving || isAdmittedSingleLane || rightShiftFade <= 0.05 || peerSpeed <= 0.10 * maximumSpeed) {
        return 0.0
    }
    val headOnCos = (peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed
    val headOnRange = max(combinedHard * 11.0, (maximumSpeed + peerSpeed) * scale.timeHorizon * 1.45)
    if (headOnCos >= -0.20 || fwdDot <= -combinedHard * 0.8 || fwdDot >= headOnRange ||
        !resolvePairCanPass(scratch, terrain, peerX, peerY, rightVec, sideBySideSpan)
    ) {
        return 0.0
    }
    val laneMargin = combinedComfort * (1.85 + 2.15 * pairOpenness)
    if (latSigned <= -laneMargin || latSigned >= laneMargin * 1.15) return 0.0
    val urgency = clamp(1.0 - max(0.0, fwdDot) / headOnRange, 0.25, 1.0)
    val alignment = clamp((-headOnCos - 0.20) / 0.80, 0.30, 1.0)
    val sideBoost = if (latSigned >= -combinedHard * 0.6) 1.35 else {
        clamp(1.0 - (-latSigned) / laneMargin, 0.20, 1.0)
    }
    return (0.75 + 0.65 * pairOpenness) * urgency * alignment * sideBoost * maximumSpeed * rightShiftFade
}

/** Returns bitmask: bit 0 = ORCA line added, bit 1 = close pushable blocker. */
private fun LocomotionModule.tryAddDynamicOrcaForPeer(
    unit: MutableUnit,
    terrain: PlanningTerrain,
    scale: LocomotionModule.KinematicScale,
    config: KinematicsExperimentConfig,
    soa: NavStepSoA,
    peerSlot: Int,
    peerUpdateKey: String,
    peerX: Double,
    peerY: Double,
    peerHard: Double,
    peerAnchored: Boolean,
    peerMoving: Boolean,
    peerDisplaceable: Boolean,
    peerVx: Double,
    peerVy: Double,
    peerSpeed: Double,
    relX: Double,
    relY: Double,
    distSq: Double,
    dist: Double,
    fwdDot: Double,
    latAbs: Double,
    combinedHard: Double,
    combinedCoreHard: Double,
    ownVel: LocomotionModule.Vec2,
    ownWeight: Double,
    selfMassPrim: Double,
    desiredDir: LocomotionModule.Vec2,
    rightVec: LocomotionModule.Vec2,
    distToTarget: Double,
    finalPoint: Boolean,
    delta: Double,
    terminalDockingWeight: Double,
    protectedClusterKey: Any?,
    isAdmittedSingleLane: Boolean,
    corridorOpenness: Double,
    sideBySideSpan: Double,
    clusterPerimeterPeer: Boolean,
    dynamicPushable: BooleanArray,
    masses: DoubleArray,
    scratch: LocomotionModule.Scratch,
): Int {
    if (terminalDockingWeight > 0.5 && dist > combinedHard * 1.35) return 0
    if (clusterPerimeterPeer && dist > combinedHard * 1.85) return 0
    if (corridorOpenness <= 0.05 && latAbs < combinedHard * 1.25 &&
        peerMoving && peerSpeed > LocomotionModule.EPS && abs((peerVx * desiredDir.x + peerVy * desiredDir.y) / peerSpeed) < 0.35 &&
        !resolvePairCanPass(scratch, terrain, peerX, peerY, rightVec, sideBySideSpan)
    ) {
        return 0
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
    if (!addedOrca) return 0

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
    return if (isPushableStationary && dist <= combinedHard * 1.45 && fwdDot > -0.25) 3 else 1
}

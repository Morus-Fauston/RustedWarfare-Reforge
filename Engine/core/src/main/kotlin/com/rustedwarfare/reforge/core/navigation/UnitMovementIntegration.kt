package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.tactics.StrictCapture

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.MovementState
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.MoveArrival
import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.WorldHandle
import com.rustedwarfare.reforge.core.sim.tactics.AcceleratedSteering
import com.rustedwarfare.reforge.core.sim.tactics.ReferencePropulsion
import com.rustedwarfare.reforge.core.sim.units.BodyMotion
import com.rustedwarfare.reforge.core.sim.units.FlightMotion
import com.rustedwarfare.reforge.core.sim.units.MechMotion
import com.rustedwarfare.reforge.core.sim.economy.PendingUnitAction

import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * Narrow-seam host contract consumed by [UnitMovementOrchestrator].
 *
 * Isolates per-unit locomotion orchestration from the simulation host's combat, production,
 * construction, and knowledge-publication machinery while keeping deterministic step-state
 * ownership inside the simulation host.
 */

internal fun UnitMovementOrchestrator.integrateAndResolveContact(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    maximumSpeed: Double,
    air: Boolean,
    sliding: Boolean,
    delta: Double,
    executionStep: Long,
    translations: UnitContact.Translations,
    motionSamples: MutableList<MotionStepSample>?,
    positionBefore: Position,
    headingBefore: Double,
    speedBefore: Double,
    angularVelocityBefore: Double,
    commandBefore: Position?,
    originBefore: String?,
    progressBefore: Double,
    correctionBefore: Double,
    steering: SteeringIntent,
    heading: HeadingResolution,
) {
    val nativeDeparture = host.isNativeSeaDeparture(unit)
    val maneuverLeg = steering.maneuverLeg
    val aimForSample = steering.aimForSample
    val finalForSample = steering.finalForSample
    val differenceForSample = steering.differenceForSample
    val normalCompleted = steering.normalCompleted
    var speedTarget = heading.speedTarget
    var requestedFraction = heading.requestedFraction

    // Apply rotational sweep displacements or fluid/hover shore lever micro-shift from Phase 3
    if (heading.rotationalDisplaced.isNotEmpty()) {
        translations.recordRotationalSweep(unit, heading.rotationalDisplaced)
        for (shift in heading.rotationalDisplaced) {
            shift.unit.position = shift.position
            host.spatialIndex.relocate(shift.unit)
            host.synchronizeAttachmentChildren(shift.unit)
            for (cid in shift.unit.attachmentIds.values) host.units[cid]?.let(host.spatialIndex::relocate)
        }
    }
    var leverShiftDist = 0.0
    if (heading.leverShifted && heading.postTurnCenter != unit.position) {
        val ldx = heading.postTurnCenter.x - unit.position.x
        val ldy = heading.postTurnCenter.y - unit.position.y
        leverShiftDist = sqrt(ldx * ldx + ldy * ldy)
        unit.position = heading.postTurnCenter
        host.spatialIndex.relocate(unit)
        if (unit.attachmentOffsets.isNotEmpty()) {
            host.synchronizeAttachmentChildren(unit)
            for (number in unit.attachmentOffsets.keys) {
                unit.attachmentIds[number]?.let(host.units::get)?.let(host.spatialIndex::relocate)
            }
        }
    }

    unit.mechState = unit.mechState?.copy(hadMotionAim = aimForSample != null)
    host.recordMotionGate(unit, aimForSample != null)
    val displacement = integrateVelocityAndStepDisplacement(
        host = host,
        unit = unit,
        movement = movement,
        maximumSpeed = maximumSpeed,
        air = air,
        sliding = sliding,
        delta = delta,
        headingBefore = headingBefore,
        speedTarget = speedTarget,
        requestedFraction = requestedFraction,
        aimForSample = aimForSample,
        steering = steering,
        heading = heading,
        leverShiftDist = leverShiftDist,
    )

    val candidate = resolveStepCandidatePosition(
        unit = unit,
        movement = movement,
        maximumSpeed = maximumSpeed,
        delta = delta,
        finalForSample = finalForSample,
        maneuverLeg = maneuverLeg,
        heading = heading,
        displacement = displacement,
    )

    val integratedHeading = unit.heading
    val integratedSpeed = unit.speed
    fun recordMotion(resolved: Position?, disposition: MotionTerrainDisposition, unitContactLimited: Boolean) {
        motionSamples?.add(
            MotionStepSample(
                host.activeWorld.id, unit.unitId, unit.ownerPlayerId, unit.typeId,
                executionStep, host.simulationTime, delta, originBefore, positionBefore, headingBefore, speedBefore, angularVelocityBefore,
                commandBefore, normalCompleted, aimForSample != null, aimForSample,
                finalForSample.takeIf { aimForSample != null }, differenceForSample.takeIf { aimForSample != null },
                requestedFraction, integratedHeading, integratedSpeed, candidate, resolved, disposition,
                unit.position, unit.heading, unit.speed, unit.angularVelocity,
                progressBefore, unit.localProgressTime, correctionBefore, unit.terrainCorrectionTime, unitContactLimited,
            )
        )
    }
    if (!candidate.x.isFinite() || !candidate.y.isFinite()) {
        throw ArithmeticException("Non-finite movement candidate for ${unit.unitId}")
    }

    val shape = heading.shape
    val hull = heading.hull
    val circle = heading.circle
    val hullTerrain = heading.hullTerrain
    val rectangle = hull?.let { RectangularTerrain(it, unit.heading) }
    if (hull == null && !steering.avoidanceApplied &&
        movement.type != MovementType.WATER && !UnitLocomotion.containsPosition(unit, map, candidate)
    ) {
        host.blockAtMapBoundary(unit)
        recordMotion(null, MotionTerrainDisposition.CANDIDATE_OUTSIDE_MAP, heading.legalHeading != heading.boundedHeading)
        return
    }
    val buildingTerrain = host.buildingTerrain
    val authoritativeBaseGrid = shape?.let { HullTerrainGrid.authoritative(heading.collisionMap, movement.type) }
    val directProducerCells = if (shape != null && unit.birthRemaining == 0f && buildingTerrain != null)
        BuildingOverlapEscape.departingOverlappedBuildingCells(
            map, buildingTerrain, host.spatialIndex, host.units, unit, candidate, shape,
        )
    else emptySet()
    val directTranslationTerrain = BuildingOverlapEscape.leavingGrid(
        heading.collisionMap, map, movement.type, directProducerCells, authoritativeBaseGrid ?: hullTerrain,
    )
    val useFluidCapsuleSlide = UnitLocomotion.isFluidOrHoverMedium(unit, movement)
    var producerCells = directProducerCells
    var translationTerrain = directTranslationTerrain
    val terrainResolved = when {
        rectangle != null -> {
            val rectRes = BuildingOverlapEscape.resolveRectangleTranslation(
                rectangle = rectangle,
                useFluidCapsuleSlide = useFluidCapsuleSlide,
                collisionMap = heading.collisionMap,
                hardGroundMap = map,
                buildingTerrain = buildingTerrain,
                spatialIndex = host.spatialIndex,
                units = host.units,
                unit = unit,
                movementType = movement.type,
                authoritativeGrid = checkNotNull(authoritativeBaseGrid),
                directTranslationGrid = checkNotNull(directTranslationTerrain),
                candidate = candidate,
                shape = checkNotNull(hull),
                directEscapedCells = directProducerCells,
            )
            producerCells = rectRes.escapedCells
            translationTerrain = rectRes.grid
            rectRes.position
        }
        circle != null -> {
            val baseCircleGrid = checkNotNull(authoritativeBaseGrid)
            if (buildingTerrain == null && producerCells.isEmpty()) {
                circle.resolveWithSlide(baseCircleGrid, unit.position, candidate)
            } else {
                BuildingOverlapEscape.resolveCircleTranslation(
                    circle = circle,
                    collisionMap = heading.collisionMap,
                    hardGroundMap = map,
                    buildingTerrain = buildingTerrain,
                    spatialIndex = host.spatialIndex,
                    units = host.units,
                    unit = unit,
                    movementType = movement.type,
                    ordinaryGrid = baseCircleGrid,
                    candidate = candidate,
                    shape = shape as MovementCollisionShape.Circle,
                    producerCells = producerCells,
                )
            }
        }
        air -> if (steering.airSeparationVel != null) {
            val br = UnitLocomotion.boundaryRadius(unit)
            Position(
                candidate.x.coerceIn(br, map.widthTiles.toDouble() * map.tileWidth - br),
                candidate.y.coerceIn(br, map.heightTiles.toDouble() * map.tileHeight - br),
            )
        } else candidate
        unit.birthRemaining > 0f -> TerrainMotion.resolve(map, unit.position, candidate, movementType = movement.type)
        else -> TerrainMotion.resolve(
            host.buildingTerrain?.collisionMap ?: map, unit.position, candidate,
            map.takeIf { host.buildingTerrain != null }, movement.type, unit.nativeTransportPlacement,
        )
    }
    val startFitsTranslationGrid = hull != null && (
        producerCells.isEmpty() ||
            UnitContact.poseFits(hull, unit.position, unit.heading, checkNotNull(translationTerrain))
        )
    val legalTerrainEnd = if (hull != null && startFitsTranslationGrid) {
        val tt = checkNotNull(translationTerrain)
        if (terrainResolved == unit.position || UnitContact.poseFits(hull, terrainResolved, unit.heading, tt)) {
            terrainResolved
        } else {
            UnitContact.lastLegalPoint(unit.position, terrainResolved) {
                UnitContact.poseFits(hull, it, unit.heading, tt)
            }
        }
    } else terrainResolved
    val boundedPosition = host.limitAttachmentTranslation(unit, map, legalTerrainEnd)
    fun insideMap(position: Position): Boolean = when {
        rectangle != null -> rectangle.contains(checkNotNull(hullTerrain), position)
        circle != null -> circle.contains(checkNotNull(hullTerrain), position)
        else -> UnitLocomotion.containsPosition(unit, map, position)
    }
    val contactMap = host.buildingTerrain?.collisionMap ?: map
    val canPush: ReusableCanPush? = if (unit.birthRemaining == 0f && insideMap(boundedPosition)) {
        reusableCanPushPool.get().also {
            it.host = host
            it.mover = unit
        }
    } else null
    val translation = try {
        translations.resolve(
            unit, boundedPosition, contactMap, host.units, canPush, map, heading.forwardTurnEscape,
        )
    } finally {
        canPush?.clear()
    }
    var resolved = translation.position
    // Guard IEEE-754 1-ULP interpolation roundoff when `translations.resolve` clips a coastal
    // grazing step via `pointAt(unit.position, target, hardFraction)` without adjustments.
    if (hull != null && startFitsTranslationGrid && translation.displaced.isEmpty() &&
        resolved != unit.position && resolved != boundedPosition &&
        !UnitContact.poseFits(hull, resolved, unit.heading, checkNotNull(translationTerrain))
    ) {
        resolved = UnitContact.lastLegalPoint(unit.position, resolved) {
            UnitContact.poseFits(hull, it, unit.heading, checkNotNull(translationTerrain))
        }
    }
    var nonInPlaceClipped = false
    var nonInPlaceUnitClipped = false
    if (translation.supported) {
        if (heading.leverShifted && hull != null && producerCells.isEmpty() &&
            !UnitContact.poseFits(hull, resolved, headingBefore, checkNotNull(translationTerrain))
        ) {
            resolved = positionBefore
            unit.position = positionBefore
            host.spatialIndex.relocate(unit)
        }
        revertHeadingAndZeroSpeed(unit, headingBefore)
    } else if (!movement.canTurnInPlace && !heading.leverShifted) {
        val clipFlagOut = nonInPlaceClipFlagsLocal.get()
        clipFlagOut[0] = 0
        resolved = enforceNonInPlaceStepCurvature(
            host = host,
            unit = unit,
            movement = movement,
            maximumSpeed = maximumSpeed,
            delta = delta,
            positionBefore = positionBefore,
            headingBefore = headingBefore,
            candidate = candidate,
            boundedPosition = boundedPosition,
            initialResolved = resolved,
            heading = heading,
            hull = hull,
            translationTerrain = translationTerrain,
            producerCells = producerCells,
            useFluidCapsuleSlide = useFluidCapsuleSlide,
            clipFlagOut = clipFlagOut,
        )
        nonInPlaceClipped = (clipFlagOut[0] and 1) != 0
        nonInPlaceUnitClipped = (clipFlagOut[0] and 2) != 0
    }
    var nextNavProgressAnchorPos = unit.nav.progressAnchorPos
    var nextNavProgressAnchorStep = unit.nav.progressAnchorStep
    var navDirty = false
    if (unit.moveTarget != null && insideMap(resolved)) {
        val anchor = nextNavProgressAnchorPos
        if (anchor == null || ((resolved.x - anchor.x) * (resolved.x - anchor.x) + (resolved.y - anchor.y) * (resolved.y - anchor.y)) >= 100.0) {
            nextNavProgressAnchorPos = resolved
            nextNavProgressAnchorStep = executionStep
            navDirty = true
        }
    }
    translations.recordOwnMotion(
        unit, positionBefore, resolved, unit.heading != headingBefore,
        heading.legalHeading != heading.boundedHeading,
    )
    val unitContactLimited = translation.supported || heading.legalHeading != heading.boundedHeading || resolved != boundedPosition || nonInPlaceClipped
    if (!insideMap(resolved)) {
        if (navDirty) {
            unit.mutateNavHot {
                it.progressAnchorPos = nextNavProgressAnchorPos
                it.progressAnchorStep = nextNavProgressAnchorStep
            }
        }
        host.blockAtMapBoundary(unit)
        recordMotion(boundedPosition, MotionTerrainDisposition.RESOLVED_OUTSIDE_MAP, unitContactLimited)
        return
    }
    for (shift in translation.displaced) {
        translations.recordPush(shift.unit, shift.position)
        shift.unit.position = shift.position
        host.spatialIndex.relocate(shift.unit)
        host.synchronizeAttachmentChildren(shift.unit)
        for (cid in shift.unit.attachmentIds.values) host.units[cid]?.let(host.spatialIndex::relocate)
    }
    val terrainCorrected = (!heading.leverShifted && heading.boundedHeading != heading.requestedHeading) || boundedPosition != candidate ||
        (nonInPlaceClipped && boundedPosition != candidate)
    updatePostStepNavDiagnostics(
        host = host,
        unit = unit,
        map = map,
        movement = movement,
        delta = delta,
        executionStep = executionStep,
        positionBefore = positionBefore,
        headingBefore = headingBefore,
        candidate = candidate,
        resolved = resolved,
        integratedSpeed = integratedSpeed,
        nativeDeparture = nativeDeparture,
        steering = steering,
        heading = heading,
        translationSupported = translation.supported,
        nonInPlaceUnitClipped = nonInPlaceUnitClipped,
        terrainCorrected = terrainCorrected,
        unitContactLimited = unitContactLimited,
        nextNavProgressAnchorPos = nextNavProgressAnchorPos,
        nextNavProgressAnchorStep = nextNavProgressAnchorStep,
        initialNavDirty = navDirty,
    )
    val movedSq = ScreenPlane.distanceSquared(resolved, positionBefore)
    if (movedSq > 0.36 && unit.ejectSaturationStreak > 0) {
        unit.ejectSaturationStreak = 0
    }
    if (resolved != positionBefore || unit.heading != headingBefore) {
        unit.softRelaxationClamped = false
    }
    unit.position = resolved
    host.spatialIndex.relocate(unit)
    if (unit.factoryExitPhasing) {
        refreshPostStepFactoryExitPhasing(host, map, unit)
    }
    if (unit.attachmentOffsets.isNotEmpty()) {
        host.synchronizeAttachmentChildren(unit)
        for (number in unit.attachmentOffsets.keys) {
            unit.attachmentIds[number]?.let(host.units::get)?.let(host.spatialIndex::relocate)
        }
    }
    if (unit.maneuverTurnWaypoint != null && resolved != unit.maneuverTurnWaypoint) {
        unit.updateNavigation { it.withManeuverTurnWaypoint(null) }
    }
    if (maneuverLeg != null && !finalForSample && resolved == maneuverLeg.target && !movement.effectiveLinearThrottle) unit.speed = 0.0
    if ((movement.type == MovementType.OVER_CLIFF || movement.type == MovementType.OVER_CLIFF_WATER) && aimForSample != null) {
        val column = MapBounds.cell(unit.position.x, map.tileWidth, map.widthTiles)
        val row = MapBounds.cell(unit.position.y, map.tileHeight, map.heightTiles)
        unit.terrainSpeedMultiplier = if (map.isCliff(column, row)) .7 else 1.0
    }
    unit.movementState = when {
        translation.supported -> MovementState.BLOCKED
        unit.moveTarget != null -> MovementState.MOVING
        unit.speed != 0.0 -> MovementState.DECELERATING
        else -> MovementState.IDLE
    }
    recordMotion(
        boundedPosition,
        if (terrainCorrected) MotionTerrainDisposition.CORRECTED else MotionTerrainDisposition.DIRECT,
        unitContactLimited,
    )
}

private val nonInPlaceClipFlagsLocal = ThreadLocal.withInitial { IntArray(1) }

private fun UnitMovementOrchestrator.revertHeadingAndZeroSpeed(unit: MutableUnit, headingBefore: Double) {
    val revertDelta = ScreenPlane.difference(headingBefore, unit.heading)
    syncTurretAndMechAdjustment(unit, revertDelta, adjustMech = true, syncTurret = true)
    unit.heading = headingBefore
    unit.speed = 0.0
    unit.angularVelocity = 0.0
    unit.flightVelocity = Position(0.0, 0.0)
}

private fun UnitMovementOrchestrator.integrateVelocityAndStepDisplacement(
    host: UnitMovementHost,
    unit: MutableUnit,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    maximumSpeed: Double,
    air: Boolean,
    sliding: Boolean,
    delta: Double,
    headingBefore: Double,
    speedTarget: Double,
    requestedFraction: Double,
    aimForSample: Position?,
    steering: SteeringIntent,
    heading: HeadingResolution,
    leverShiftDist: Double,
): Position {
    val rawDisplacement = if (sliding) {
        val desiredVelocity = aimForSample?.let {
            ScreenPlane.displacement(ScreenPlane.desired(unit.position, it), abs(speedTarget))
        } ?: Position(0.0, 0.0)
        unit.flightVelocity = FlightMotion.velocity(movement, unit.flightVelocity, desiredVelocity, requestedFraction, delta, maximumSpeed)
        unit.speed = sqrt(unit.flightVelocity.x * unit.flightVelocity.x + unit.flightVelocity.y * unit.flightVelocity.y)
        val airSep = if (air) steering.airSeparationVel else null
        if (airSep != null) {
            val sepGain = if (steering.target == null) 0.75 else 0.55
            val dx = unit.flightVelocity.x * delta + airSep.x * delta * sepGain
            val dy = unit.flightVelocity.y * delta + airSep.y * delta * sepGain
            val maxStep = maximumSpeed * delta
            val len = sqrt(dx * dx + dy * dy)
            if (len > maxStep && len > 1e-9) Position(dx * (maxStep / len), dy * (maxStep / len))
            else Position(dx, dy)
        } else {
            Position(unit.flightVelocity.x * delta, unit.flightVelocity.y * delta)
        }
    } else {
        if (movement.effectiveLinearThrottle) {
            unit.speed = LinearThrottleAndKTurn.integrateSpeed(movement, unit.speed, speedTarget, maximumSpeed, delta)
        } else {
            val rate = if (unit.speed < speedTarget) movement.moveAccelerationSpeed else movement.moveDecelerationSpeed
            unit.speed = host.approachSpeed(unit.speed, speedTarget, rate * maximumSpeed * delta)
        }
        if (!movement.canTurnInPlace && !heading.leverShifted && unit.heading != headingBefore) {
            if (abs(unit.speed) <= 1e-9) {
                val revertDelta = ScreenPlane.difference(headingBefore, unit.heading)
                syncTurretAndMechAdjustment(unit, revertDelta, adjustMech = true, syncTurret = true)
                unit.heading = headingBefore
                unit.angularVelocity = 0.0
            } else if (maximumSpeed > 1e-9 && delta > 0.0) {
                val maxStepTurn = movement.maxTurnSpeed * (abs(unit.speed) / maximumSpeed).coerceIn(0.0, 1.0) * delta
                val curTurn = ScreenPlane.difference(unit.heading, headingBefore)
                if (abs(curTurn) > maxStepTurn + 1e-9) {
                    val preClamped = ScreenPlane.normalize(headingBefore + curTurn.coerceIn(-maxStepTurn, maxStepTurn))
                    val preFits = heading.hull == null || heading.hullTerrain == null || (
                        UnitContact.poseFits(heading.hull, unit.position, preClamped, heading.hullTerrain) &&
                            UnitContact.turn(unit, heading.hull, unit.heading, preClamped, host.spatialIndex) == preClamped
                        )
                    if (preFits) {
                        val adj = ScreenPlane.difference(preClamped, unit.heading)
                        syncTurretAndMechAdjustment(unit, adj, adjustMech = true, syncTurret = true)
                        unit.heading = preClamped
                        val maxVel = maxStepTurn / delta
                        unit.angularVelocity = unit.angularVelocity.coerceIn(-maxVel, maxVel)
                    }
                }
            }
        }
        val baseDisp = if (unit.definition.attackMovement == AttackMovementProfile.BOMBER) {
            unit.flightVelocity = ScreenPlane.displacement(unit.heading, unit.speed)
            Position(unit.flightVelocity.x * delta, unit.flightVelocity.y * delta)
        } else ScreenPlane.displacement(unit.heading, unit.speed * delta)
        val airSep = if (air) steering.airSeparationVel else null
        if (airSep != null && !sliding) {
            val dx = baseDisp.x + airSep.x * delta * 0.65
            val dy = baseDisp.y + airSep.y * delta * 0.65
            val maxStep = maximumSpeed * delta
            val len = sqrt(dx * dx + dy * dy)
            if (len > maxStep && len > 1e-9) Position(dx * (maxStep / len), dy * (maxStep / len))
            else Position(dx, dy)
        } else baseDisp
    }
    return if (leverShiftDist > 0.0) {
        val stepCap = maxOf(maximumSpeed * delta * 1.15, 0.75 * delta)
        val remAllowance = (stepCap - leverShiftDist).coerceAtLeast(0.0)
        val rawLen = sqrt(rawDisplacement.x * rawDisplacement.x + rawDisplacement.y * rawDisplacement.y)
        if (rawLen > remAllowance && rawLen > 1e-9) {
            val s = remAllowance / rawLen
            Position(rawDisplacement.x * s, rawDisplacement.y * s)
        } else rawDisplacement
    } else rawDisplacement
}

private fun resolveStepCandidatePosition(
    unit: MutableUnit,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    maximumSpeed: Double,
    delta: Double,
    finalForSample: Boolean,
    maneuverLeg: ManeuverLeg?,
    heading: HeadingResolution,
    displacement: Position,
): Position {
    val finishNearestWaterLeg = maneuverLeg != null && finalForSample && movement.type == MovementType.WATER &&
        unit.nearestMoveTarget != null && unit.landingMember == null &&
        unit.definition.movementCollision is MovementCollisionShape.Circle &&
        ScreenPlane.distanceSquared(unit.position, maneuverLeg.target) <= (maximumSpeed * delta) * (maximumSpeed * delta)
    return if (maneuverLeg != null && (finishNearestWaterLeg ||
            unit.landingMember?.claimed == maneuverLeg.target && ScreenPlane.distanceSquared(unit.position, maneuverLeg.target) <=
            unit.definition.movementCollision.boundingRadius * unit.definition.movementCollision.boundingRadius)
    ) maneuverLeg.position(unit.heading, unit.speed * delta)
    else if (maneuverLeg != null && (unit.definition.movementCollision is MovementCollisionShape.Circle ||
            (unit.definition.hardCoreCollision is MovementCollisionShape.Circle && movement.type != MovementType.WATER))
    ) {
        val snapDist = if (unit.definition.movementCollision is MovementCollisionShape.Circle) {
            if (maneuverLeg.aligned(unit.heading)) unit.speed * delta else -1.0
        } else {
            maxOf(unit.speed * delta, 0.5)
        }
        if (snapDist >= 0.0 && ScreenPlane.distanceSquared(unit.position, maneuverLeg.target) <= snapDist * snapDist) {
            maneuverLeg.target
        } else {
            Position(unit.position.x + displacement.x, unit.position.y + displacement.y)
        }
    } else if (heading.forwardTurnEscape || heading.sailClearOfBank || heading.leverShifted) Position(unit.position.x + displacement.x, unit.position.y + displacement.y)
    else maneuverLeg?.position(unit.heading, unit.speed * delta)
        ?: Position(unit.position.x + displacement.x, unit.position.y + displacement.y)
}

private fun UnitMovementOrchestrator.enforceNonInPlaceStepCurvature(
    host: UnitMovementHost,
    unit: MutableUnit,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    maximumSpeed: Double,
    delta: Double,
    positionBefore: Position,
    headingBefore: Double,
    candidate: Position,
    boundedPosition: Position,
    initialResolved: Position,
    heading: HeadingResolution,
    hull: MovementCollisionShape.Rectangle?,
    translationTerrain: HullTerrainGrid?,
    producerCells: Set<Pair<Int, Int>>,
    useFluidCapsuleSlide: Boolean,
    clipFlagOut: IntArray,
): Position {
    var resolved = initialResolved
    val mdx = resolved.x - positionBefore.x
    val mdy = resolved.y - positionBefore.y
    val rawMovedDist = sqrt(mdx * mdx + mdy * mdy)
    if (rawMovedDist <= 1e-6) {
        if (resolved != positionBefore || candidate != positionBefore || unit.heading != headingBefore) {
            val clipped = candidate != positionBefore || heading.requestedHeading != headingBefore
            if (clipped) {
                clipFlagOut[0] = clipFlagOut[0] or 1
                if (resolved != boundedPosition || heading.legalHeading != heading.boundedHeading) {
                    clipFlagOut[0] = clipFlagOut[0] or 2
                }
            }
            resolved = positionBefore
            revertHeadingAndZeroSpeed(unit, headingBefore)
        }
        return resolved
    }
    val maxTurnDeg = if (maximumSpeed > 1e-9) movement.maxTurnSpeed * (rawMovedDist / maximumSpeed) else 0.0
    val appliedTurnDeg = ScreenPlane.difference(unit.heading, headingBefore)
    if (abs(appliedTurnDeg) <= maxTurnDeg + 1e-9) return resolved
    val clampedHeading = ScreenPlane.normalize(headingBefore + appliedTurnDeg.coerceIn(-maxTurnDeg, maxTurnDeg))
    fun turnBlockedAt(pos: Position, fromH: Double, toH: Double): Boolean {
        if (hull == null) return false
        val savedPos = unit.position
        unit.position = pos
        return try {
            UnitContact.turn(unit, hull, fromH, toH, host.spatialIndex) != toH
        } finally {
            unit.position = savedPos
        }
    }
    val unitTurnBlocked = turnBlockedAt(resolved, unit.heading, clampedHeading)
    val clampedFits = hull == null || (
        !unitTurnBlocked &&
            UnitContact.poseFits(hull, resolved, clampedHeading, checkNotNull(translationTerrain))
        )
    if (clampedFits) {
        val clampAdj = ScreenPlane.difference(clampedHeading, unit.heading)
        syncTurretAndMechAdjustment(unit, clampAdj, adjustMech = true, syncTurret = true)
        unit.heading = clampedHeading
        val maxVel = maxTurnDeg / maxOf(delta, 1e-3)
        unit.angularVelocity = unit.angularVelocity.coerceIn(-maxVel, maxVel)
        return resolved
    }
    val sweepTerrain = checkNotNull(translationTerrain)
    val reDisp = ScreenPlane.displacement(clampedHeading, unit.speed * delta)
    val reAim = Position(unit.position.x + reDisp.x, unit.position.y + reDisp.y)
    val reSwept = if (useFluidCapsuleSlide) {
        RectangularTerrain(hull, clampedHeading).resolveWithSlide(sweepTerrain, unit.position, reAim)
    } else {
        RectangularTerrain(hull, clampedHeading).resolve(sweepTerrain, unit.position, reAim)
    }
    val clampedStartFits = producerCells.isEmpty() ||
        UnitContact.poseFits(hull, unit.position, clampedHeading, sweepTerrain)
    val reTerrainLegal = if (clampedStartFits) {
        UnitContact.lastLegalPoint(unit.position, reSwept) {
            UnitContact.poseFits(hull, it, clampedHeading, sweepTerrain)
        }
    } else reSwept
    val savedHdgForReSweep = unit.heading
    val reUnitHit = try {
        unit.heading = clampedHeading
        UnitContact.translationContact(unit, reTerrainLegal, host.spatialIndex)
    } finally {
        unit.heading = savedHdgForReSweep
    }
    val reLegal = if (reUnitHit != null) {
        val clippedRe = UnitContact.pointAt(unit.position, reTerrainLegal, reUnitHit.fraction)
        if (clampedStartFits && !UnitContact.poseFits(hull, clippedRe, clampedHeading, sweepTerrain)) {
            UnitContact.lastLegalPoint(unit.position, clippedRe) {
                UnitContact.poseFits(hull, it, clampedHeading, sweepTerrain)
            }
        } else clippedRe
    } else reTerrainLegal
    val rmdx = reLegal.x - positionBefore.x
    val rmdy = reLegal.y - positionBefore.y
    val reMoved = sqrt(rmdx * rmdx + rmdy * rmdy)
    val reUnitTurnOk = UnitContact.turn(unit, hull, unit.heading, clampedHeading, host.spatialIndex) == clampedHeading
    if (reMoved > 1e-6 && reUnitTurnOk) {
        val reMaxTurn = if (maximumSpeed > 1e-9) movement.maxTurnSpeed * (reMoved / maximumSpeed) else 0.0
        val reClamped = ScreenPlane.normalize(headingBefore + appliedTurnDeg.coerceIn(-reMaxTurn, reMaxTurn))
        if (UnitContact.poseFits(hull, reLegal, reClamped, sweepTerrain) &&
            !turnBlockedAt(reLegal, clampedHeading, reClamped)
        ) {
            val clampAdj = ScreenPlane.difference(reClamped, unit.heading)
            syncTurretAndMechAdjustment(unit, clampAdj, adjustMech = true, syncTurret = true)
            unit.heading = reClamped
            return reLegal
        }
    }
    clipFlagOut[0] = clipFlagOut[0] or 1
    if (unitTurnBlocked || !reUnitTurnOk || resolved != boundedPosition) clipFlagOut[0] = clipFlagOut[0] or 2
    revertHeadingAndZeroSpeed(unit, headingBefore)
    return positionBefore
}

private fun updatePostStepNavDiagnostics(
    host: UnitMovementHost,
    unit: MutableUnit,
    map: MapDefinition,
    movement: com.rustedwarfare.reforge.core.content.MovementProfile,
    delta: Double,
    executionStep: Long,
    positionBefore: Position,
    headingBefore: Double,
    candidate: Position,
    resolved: Position,
    integratedSpeed: Double,
    nativeDeparture: Boolean,
    steering: SteeringIntent,
    heading: HeadingResolution,
    translationSupported: Boolean,
    nonInPlaceUnitClipped: Boolean,
    terrainCorrected: Boolean,
    unitContactLimited: Boolean,
    nextNavProgressAnchorPos: Position?,
    nextNavProgressAnchorStep: Long,
    initialNavDirty: Boolean,
) {
    val tracksStall = unit.motionContract?.tracksRouteStall == true
    val rangeApproach = unit.motionContract?.isRangeBand == true
    var navDirty = initialNavDirty
    val activeEscortYield = steering.cohortEscortYielding && !terrainCorrected && !unitContactLimited
    var nextEscortYield = unit.nav.cohortEscortYielding
    if (nextEscortYield != activeEscortYield) {
        nextEscortYield = activeEscortYield
        navDirty = true
    }
    var nextClipped = unit.routeTranslationClipped
    var nextNear = unit.nearTargetTime
    var nextStalled = unit.stalledRouteTicks
    if (unit.moveTarget != null && (nativeDeparture || tracksStall)) {
        val clipped = resolved != candidate
        val attemptedPoseChange = candidate != positionBefore || heading.requestedHeading != headingBefore
        val heldAtPriorPose = resolved == positionBefore && unit.heading == headingBefore
        val dpx = resolved.x - positionBefore.x
        val dpy = resolved.y - positionBefore.y
        val nearStaticAvoidance = rangeApproach && steering.avoidanceApplied && unit.pathPoints.isNotEmpty() &&
            (dpx * dpx + dpy * dpy) < 0.0025 &&
            nextNavProgressAnchorStep >= 0L && (executionStep - nextNavProgressAnchorStep) >= 45L
        val avoidanceBrakedStall = (steering.avoidanceApplied && heldAtPriorPose && unit.pathPoints.isNotEmpty()) ||
            nearStaticAvoidance
        val stalled = if (activeEscortYield) {
            0L
        } else if ((attemptedPoseChange && heldAtPriorPose && (terrainCorrected || unitContactLimited)) || avoidanceBrakedStall) {
            unit.stalledRouteTicks + 1L
        } else 0L
        val candidateNear = if (clipped) 0.0 else unit.nearTargetTime
        if (clipped != nextClipped || candidateNear != nextNear || stalled != nextStalled) {
            nextClipped = clipped
            nextNear = candidateNear
            nextStalled = stalled
            navDirty = true
        }
    }
    var nextTerrainCorr = unit.terrainCorrectionTime
    var nextTerrainClear = unit.terrainClearSteps
    var nextTerrainOnly = unit.terrainOnlyStall
    var nextRepairBackoff = unit.repairBackoffStep
    var nextRepairFailures = unit.repairConsecutiveFailures
    if (terrainCorrected || unitContactLimited) {
        host.pendingEvents += Event("movement-blocked", unit.unitId)
        nextTerrainCorr = unit.terrainCorrectionTime + delta
        nextTerrainClear = 0
        nextTerrainOnly = terrainCorrected && !unitContactLimited
        navDirty = true
    } else if (delta > 0.0) {
        val clearSteps = (unit.terrainClearSteps + 1).coerceAtMost(3)
        val cleared = clearSteps >= 3
        val candCorr = if (cleared) 0.0 else unit.terrainCorrectionTime
        val candOnly = if (cleared) false else unit.terrainOnlyStall
        val candBackoff = if (cleared) 0L else unit.repairBackoffStep
        val candFailures = if (cleared) 0 else unit.repairConsecutiveFailures
        if (clearSteps != nextTerrainClear ||
            candCorr != nextTerrainCorr ||
            candOnly != nextTerrainOnly ||
            candBackoff != nextRepairBackoff ||
            candFailures != nextRepairFailures
        ) {
            nextTerrainClear = clearSteps
            nextTerrainCorr = candCorr
            nextTerrainOnly = candOnly
            nextRepairBackoff = candBackoff
            nextRepairFailures = candFailures
            navDirty = true
        }
    }
    if (navDirty) {
        unit.mutateNavHot {
            it.progressAnchorPos = nextNavProgressAnchorPos
            it.progressAnchorStep = nextNavProgressAnchorStep
            it.cohortEscortYielding = nextEscortYield
            it.routeTranslationClipped = nextClipped
            it.nearTargetTime = nextNear
            it.stalledRouteTicks = nextStalled
            it.terrainCorrectionTime = nextTerrainCorr
            it.terrainClearSteps = nextTerrainClear
            it.terrainOnlyStall = nextTerrainOnly
            it.repairBackoffStep = nextRepairBackoff
            it.repairConsecutiveFailures = nextRepairFailures
        }
    }
    if (unit.nav.flowBypassActive && nextTerrainClear >= 3 && !terrainCorrected && !unitContactLimited) {
        val goal = unit.moveTarget
        unit.updateNavigation { cur ->
            val trimmed = if (goal != null) listOf(goal) else cur.pathPoints
            cur.withPathPoints(trimmed).copy(flowBypassActive = false)
        }
    }
    val staticOrHeavyRearBlocked = if (integratedSpeed < -1e-5 && unitContactLimited && !terrainCorrected &&
        !movement.canTurnInPlace && movement.type != MovementType.WATER
    ) {
        LinearThrottleAndKTurn.hasStaticOrHeavyRearBlocker(
            unit = unit,
            map = map,
            occ = LinearThrottleAndKTurn.RearUnitOccupancy(
                mover = unit,
                spatialIndex = host.spatialIndex,
                isKnown = { other -> host.isVisibleTo(unit.ownerPlayerId, other.position, other.nativeTransportPlacement) },
                canDisplace = { other -> host.canDisplaceInContact(other) },
            ),
        )
    } else false
    if (!movement.canTurnInPlace && movement.type != MovementType.WATER) {
        val contactRollbackZeroed = translationSupported || nonInPlaceUnitClipped
        val smdx = resolved.x - positionBefore.x
        val smdy = resolved.y - positionBefore.y
        val stepMovedDist = sqrt(smdx * smdx + smdy * smdy)
        if (contactRollbackZeroed) {
            val nextRollbacks = (unit.nav.consecutiveContactRollbacks + 1).coerceAtMost(8)
            val backoffTicks = when (nextRollbacks) {
                1, 2 -> 0L
                3 -> 6L
                4 -> 12L
                else -> 20L
            }
            val nextBackoff = if (backoffTicks > 0L) {
                maxOf(unit.nav.startFloorBackoffUntilStep, executionStep + backoffTicks)
            } else {
                unit.nav.startFloorBackoffUntilStep
            }
            if (nextRollbacks != unit.nav.consecutiveContactRollbacks || nextBackoff != unit.nav.startFloorBackoffUntilStep) {
                unit.mutateNavHot {
                    it.consecutiveContactRollbacks = nextRollbacks
                    it.startFloorBackoffUntilStep = nextBackoff
                }
            }
        } else if (stepMovedDist >= 0.05 && !unitContactLimited &&
            (unit.nav.consecutiveContactRollbacks != 0 || unit.nav.startFloorBackoffUntilStep != 0L)
        ) {
            unit.mutateNavHot {
                it.consecutiveContactRollbacks = 0
                it.startFloorBackoffUntilStep = 0L
            }
        }
    }
    LinearThrottleAndKTurn.recordPostStepProgress(
        unit = unit,
        movement = movement,
        positionBefore = positionBefore,
        resolvedPosition = resolved,
        headingBefore = headingBefore,
        resolvedHeading = unit.heading,
        terrainCorrected = terrainCorrected,
        unitContactLimited = unitContactLimited,
        attemptedForwardMotion = integratedSpeed > 1e-5,
        attemptedReverseMotion = integratedSpeed < -1e-5,
        executionStep = executionStep,
        staticOrHeavyRearBlocked = staticOrHeavyRearBlocked,
    )
}

private fun refreshPostStepFactoryExitPhasing(
    host: UnitMovementHost,
    map: MapDefinition,
    unit: MutableUnit,
) {
    val stillPhasing = BuildingOverlapEscape.refreshFactoryExitPhasing(
        map = map,
        buildingTerrain = host.buildingTerrain,
        units = host.units,
        unit = unit,
        spatialIndex = host.spatialIndex,
    )
    if (!stillPhasing) {
        val uLayer = UnitContact.layer(unit) ?: return
        val ownShape = unit.definition.movementCollision
        val scanR = ownShape.boundingRadius + 56.0
        var overlapsSolidPeer = false
        host.spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(uLayer),
            unit.position.x - scanR, unit.position.x + scanR,
            unit.position.y - scanR, unit.position.y + scanR,
        ) { other ->
            if (other !== unit && other.alive && !other.reclaimed &&
                other.carriedBy == null && other.attachment == null &&
                other.definition.building == null && !other.factoryExitPhasing &&
                UnitContact.layer(other) == uLayer &&
                UnitContact.posesOverlap(
                    ownShape, unit.position, unit.heading,
                    other.definition.movementCollision, other.position, other.heading,
                )
            ) {
                overlapsSolidPeer = true
                return@forEachInBoundsUnordered true
            }
            false
        }
        if (overlapsSolidPeer) {
            unit.centrifugalEjecting = true
        }
    }
}

/**
 * Geometric right-of-way yielding for non-circular (capsule) group hulls converging on a
 * shared terminal goal: uses exact closed-form [CapsuleGeometry.clearance] (never `boundingRadius`
 * spheres that falsely freeze side-by-side parallel squadrons!) and engages only within the
 * terminal approach when a higher-priority teammate is genuinely cutting across the forward bow.
 */
internal fun UnitMovementOrchestrator.rectangularPeerYieldFactor(
    host: UnitMovementHost,
    unit: MutableUnit,
    goal: Position,
): Double {
    if (unit.factoryExitPhasing) return 1.0
    val group = unit.landingMember?.group ?: return 1.0
    val layer = UnitContact.layer(unit) ?: return 1.0
    val ownShape = unit.definition.movementCollision
    val ownR = maxOf(1.0, ownShape.boundingRadius)
    val ownDistSq = ScreenPlane.distanceSquared(unit.position, goal)
    return rectangularPeerYieldCapsule(host, unit, group, layer, ownShape, ownR, ownDistSq, goal)
}

internal fun UnitMovementOrchestrator.rectangularPeerYieldCapsule(
    host: UnitMovementHost,
    unit: MutableUnit,
    group: GroupMoveRequest,
    layer: ContactLayer,
    ownShape: MovementCollisionShape,
    ownR: Double,
    ownDistSq: Double,
    goal: Position,
): Double {
    val terminalHorizon = maxOf(96.0, ownR * 4.5)
    val enRouteFar = ownDistSq > terminalHorizon * terminalHorizon
    val fwd = ScreenPlane.displacement(unit.heading, 1.0)
    val ownCapR = when (ownShape) {
        is MovementCollisionShape.Circle -> ownShape.radius
        is MovementCollisionShape.Rectangle -> ownShape.capRadius
    }
    val queryR = ownR * 2.4 + 12.0
    val nearby = host.spatialIndex.queryBounds(
        SpatialLayer.fromContact(layer),
        unit.position.x - queryR, unit.position.x + queryR,
        unit.position.y - queryR, unit.position.y + queryR,
        useBufferRadius = false,
    )
    var yieldFactor = 1.0
    for (i in 0 until nearby.size) {
        val other = nearby[i]
        if (other === unit || !other.alive || other.moveTarget == null) continue
        val ol = other.landingMember ?: continue
        if (ol.group !== group || ol.parked) continue
        val dx = other.position.x - unit.position.x
        val dy = other.position.y - unit.position.y
        val ahead = dx * fwd.x + dy * fwd.y
        // Side-by-side parallel lanes (`ahead <= ownCapR * 0.6`) sail abreast freely without yielding
        if (ahead <= ownCapR * 0.6) continue
        val capClear = CapsuleGeometry.clearance(
            ownShape, unit.position, unit.heading,
            other.definition.movementCollision, other.position, other.heading,
        )
        val maxClear = if (enRouteFar) 3.5 else 8.0
        if (capClear > maxClear) continue
        val otherDistSq = ScreenPlane.distanceSquared(other.position, goal)
        val otherHasPriority = otherDistSq < ownDistSq - 4.0 ||
            (abs(otherDistSq - ownDistSq) <= 4.0 && other.unitId < unit.unitId)
        if (!otherHasPriority) continue
        val floorYield = if (!UnitLocomotion.movement(unit).canTurnInPlace) 0.22 else 0.0
        yieldFactor = minOf(yieldFactor, if (capClear <= 1.5) floorYield else maxOf(0.25, floorYield))
    }
    return yieldFactor
}


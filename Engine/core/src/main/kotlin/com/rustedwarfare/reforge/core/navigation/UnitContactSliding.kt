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


/**
 * Zero-transverse-friction tangential contact slip for capsule contacts (SPEC §4.1.2):
 * clips only the inward normal penetration component at [clipped] and preserves 100% of the
 * tangential velocity component along the capsule contact surface.
 */
/**
 * Single-shot analytic endpoint resolution for single-unit slides (`capsuleGrazingTangentSlip`,
 * `parkedPeerTangentSlide`, and `slide`): computes exact closed-form travel, terrain, and
 * external-contact fractions to form a tight `[knownClear, knownBlocked]` bracket, then
 * refines on the canonical `[0, 1]` dyadic grid with O(1) skips outside the bracket.
 */
internal fun UnitContact.Translations.analyticSlidePoint(
    unit: MutableUnit,
    start: Position,
    wanted: Position,
    origin: Position,
    travelLimit: Double?,
    shape: MovementCollisionShape,
    body: UnitContact.Body,
    map: MapDefinition,
    terrain: MovementType,
    grid: HullTerrainGrid,
    ground: MapDefinition,
    unitsById: Map<String, MutableUnit>,
    ignoredIds: Set<String> = emptySet(),
    extraLegal: ((Position) -> Boolean)? = null,
): Position {
    if (start == wanted) return wanted
    fun isLegal(point: Position): Boolean =
        (travelLimit == null || !UnitContact.exceedsDistancePrim(origin.x, origin.y, point.x, point.y, travelLimit)) &&
            containsAdjustedSlots(unit, map, point) &&
            (extraLegal == null || extraLegal(point)) &&
            UnitContact.clearsTerrain(unit, shape, body, point, map, terrain, grid, ground, unitsById) &&
            !UnitContact.anyTranslationContact(unit, point, spatialIndex, ignoredIds = ignoredIds)
    if (isLegal(wanted)) return wanted
    var knownClear = 0.0
    var knownBlocked = 1.0
    if (start == unit.position && extraLegal == null) {
        var tMax = 1.0
        val slideDx = wanted.x - start.x
        val slideDy = wanted.y - start.y
        if (travelLimit != null) {
            tMax = minOf(
                tMax,
                UnitContact.analyticDiskTravelFraction(origin.x, origin.y, start.x, start.y, slideDx, slideDy, travelLimit),
            )
        }
        if (tMax > 0.0 && slideDx * slideDx + slideDy * slideDy >= 1e-12) {
            tMax = minOf(tMax, UnitContact.analyticTerrainFraction(unit, shape, body, wanted, map, terrain, grid, ground, unitsById))
            if (tMax > 0.0) {
                val hit = UnitContact.translationContact(unit, wanted, spatialIndex, ignoredIds = ignoredIds)
                if (hit != null && !UnitContact.isGrazingContact(unit, wanted, hit, spatialIndex.forceStrictHardHull)) {
                    tMax = minOf(tMax, hit.fraction)
                }
            }
        }
        if (tMax <= 0.0) {
            if (!isLegal(UnitContact.pointAt(start, wanted, 1e-10))) {
                knownBlocked = 1e-10
            }
        } else {
            val hi = minOf(1.0, tMax * (1.0 + 1e-10) + 1e-11)
            if (isLegal(UnitContact.pointAt(start, wanted, tMax))) {
                knownClear = tMax
                if (hi >= 1.0 || !isLegal(UnitContact.pointAt(start, wanted, hi))) {
                    knownBlocked = minOf(knownBlocked, hi)
                }
            } else {
                knownBlocked = minOf(knownBlocked, tMax)
                val lo = (tMax * (1.0 - 1e-10) - 1e-11).coerceAtLeast(0.0)
                if (lo > 0.0 && isLegal(UnitContact.pointAt(start, wanted, lo))) {
                    knownClear = lo
                }
            }
        }
    }
    var clear = 0.0
    var clearVerified = true
    var blocked = 1.0
    repeat(48) {
        val frac = (clear + blocked) * 0.5
        if (frac < knownClear) {
            clear = frac
            clearVerified = false
        } else if (frac > knownBlocked) {
            blocked = frac
        } else if (isLegal(UnitContact.pointAt(start, wanted, frac))) {
            clear = frac
            clearVerified = true
        } else {
            blocked = frac
        }
    }
    val res = UnitContact.pointAt(start, wanted, clear)
    if (clear > 0.0 && !clearVerified && !isLegal(res)) {
        return if (knownClear > 0.0) UnitContact.pointAt(start, wanted, knownClear) else start
    }
    return res
}

internal fun UnitContact.Translations.capsuleGrazingTangentSlip(
    unit: MutableUnit,
    target: Position,
    clipped: Position,
    origin: Position,
    other: MutableUnit,
    unitsById: Map<String, MutableUnit>,
    map: MapDefinition,
    ground: MapDefinition,
): UnitContact.Translation? {
    val ownPairShape = unit.definition.pairHardCoreShape(other.definition, spatialIndex.forceStrictHardHull)
    val otherPairShape = other.definition.pairHardCoreShape(unit.definition, spatialIndex.forceStrictHardHull)
    if (ownPairShape !is MovementCollisionShape.Rectangle && otherPairShape !is MovementCollisionShape.Rectangle) return null
    val remX = target.x - clipped.x
    val remY = target.y - clipped.y
    val remLen = hypot(remX, remY)
    if (remLen <= UnitContact.positionRoundoff(clipped, target)) return null
    // Outward normal on `unit` (pointing away from `other`)
    val toOther = CapsuleGeometry.contactNormalFirstToSecond(ownPairShape, clipped, unit.heading, otherPairShape, other.position, other.heading)
    val nx = -toOther.x
    val ny = -toOther.y
    val into = remX * nx + remY * ny
    if (into >= 0.0) return null
    // Pure or near-pure head-on impact (< ~20.5 deg from contact normal) preserves exact head-on stop;
    // genuine oblique / flank / side-by-side contact slips smoothly with zero transverse friction.
    val tangX = remX - nx * into
    val tangY = remY - ny * into
    val tangLen = hypot(tangX, tangY)
    if (tangLen <= maxOf(1e-5, remLen * 0.35)) return null
    val epsNudge = maxOf(1e-5, 8.0 * Math.ulp(maxOf(abs(clipped.x), abs(clipped.y), ownPairShape.boundingRadius, otherPairShape.boundingRadius)))
    val wanted = Position(clipped.x + tangX + nx * epsNudge, clipped.y + tangY + ny * epsNudge)
    val terrainShape = unit.definition.movementCollision
    val terrainBody = UnitContact.Body(terrainShape, unit.heading)
    val motionType = UnitLocomotion.movement(unit).type
    val terrain = if (motionType != MovementType.AIR) motionType else if (unit.flightLandedInWater) MovementType.WATER else MovementType.LAND
    val grid = HullTerrainGrid.authoritative(map, terrain)
    val limitVal = effectiveOwnLimitOf(unit)
    val limit: Double? = if (limitVal.isNaN()) null else limitVal
    val ignoredOther = setOf(other.unitId)
    val actual = analyticSlidePoint(
        unit, clipped, wanted, origin, limit, terrainShape, terrainBody,
        map, terrain, grid, ground, unitsById, ignoredIds = ignoredOther,
    ) { point ->
        !UnitContact.posesOverlap(ownPairShape, point, unit.heading, otherPairShape, other.position, other.heading)
    }
    return if (UnitContact.distance(unit.position, actual) > UnitContact.distance(unit.position, clipped) + UnitContact.positionRoundoff(clipped, actual)) {
        UnitContact.Translation(actual)
    } else null
}

/**
 * Preserves stationary parked companions at a shared gathering: when a member of the same
 * order touches an already-parked peer off-axis, deflect along the open tangent instead of
 * shoving the parked peer out of its bay. Moving-traffic contactSlide was removed in ENG-P016-009A.
 */
internal fun UnitContact.Translations.parkedPeerTangentSlide(
    unit: MutableUnit, target: Position, origin: Position, other: MutableUnit,
    unitsById: Map<String, MutableUnit>, map: MapDefinition, ground: MapDefinition,
): UnitContact.Translation? {
    if (unit.moveTarget == null || other.moveTarget != null || movePending(other.unitId)) return null
    val ownPairShape = unit.definition.pairHardCoreShape(other.definition, spatialIndex.forceStrictHardHull)
    val otherPairShape = other.definition.pairHardCoreShape(unit.definition, spatialIndex.forceStrictHardHull)
    val bothCircles = ownPairShape is MovementCollisionShape.Circle &&
        otherPairShape is MovementCollisionShape.Circle
    val parkedPeer = unit.landingMember != null &&
        other.landingMember?.group === unit.landingMember?.group &&
        other.landingMember?.parked == true
    if (!bothCircles && !parkedPeer) return null
    val drift = UnitContact.subtract(target, unit.position)
    val length = hypot(drift.x, drift.y)
    if (length == 0.0) return null
    var tangent: Position
    if (bothCircles) {
        val raw = UnitContact.subtract(unit.position, other.position)
        val separation = hypot(raw.x, raw.y)
        if (separation == 0.0) return null
        val normalDotDrift = raw.x * drift.x + raw.y * drift.y
        if (normalDotDrift >= 0.0) return null
        val headOnCos = -normalDotDrift / (separation * length)
        if (!parkedPeer && headOnCos >= 0.25) return null
        tangent = Position(-raw.y / separation, raw.x / separation)
    } else {
        val toOther = CapsuleGeometry.contactNormalFirstToSecond(
            ownPairShape, unit.position, unit.heading,
            otherPairShape, other.position, other.heading,
        )
        val normal = Position(-toOther.x, -toOther.y)
        val normalDotDrift = normal.x * drift.x + normal.y * drift.y
        if (normalDotDrift >= 0.0) return null
        val headOnCos = -normalDotDrift / length
        if (!parkedPeer && headOnCos >= 0.25) return null
        tangent = Position(-normal.y, normal.x)
    }
    val aim = if (parkedPeer) checkNotNull(unit.moveTarget) else (unit.pathPoints.firstOrNull() ?: checkNotNull(unit.moveTarget))
    val toward = UnitContact.subtract(aim, unit.position)
    val projection = UnitContact.dot(tangent, toward)
    if (projection < 0.0 || (projection == 0.0 && tangent.x * -drift.y + tangent.y * drift.x < 0.0)) {
        tangent = UnitContact.negate(tangent)
    }
    val wanted = UnitContact.offsetAlong(unit.position, tangent, length)
    val body = UnitContact.Body(unit.definition.movementCollision, unit.heading)
    val terrain = UnitLocomotion.movement(unit).type
    val grid = HullTerrainGrid.authoritative(map, terrain)
    val limitVal = effectiveOwnLimitOf(unit)
    val limit: Double? = if (limitVal.isNaN()) null else limitVal
    val actual = analyticSlidePoint(
        unit, unit.position, wanted, origin, limit, unit.definition.movementCollision, body,
        map, terrain, grid, ground, unitsById,
    )
    return if (UnitContact.distance(unit.position, actual) > UnitContact.positionRoundoff(unit.position, actual)) UnitContact.Translation(actual) else null
}

internal fun UnitContact.Translations.slide(unit: MutableUnit, target: Position, clipped: Position, origin: Position, drift: Position,
                  share: Double, member: ConstrainedLink,
                  unitsById: Map<String, MutableUnit>, map: MapDefinition, ground: MapDefinition,
                  chargeMass: Boolean = false, allowIdleSelfTravel: Boolean = false): UnitContact.Translation {
    val pushed = member.link.unit
    val length = hypot(drift.x, drift.y)
    if (length == 0.0) return UnitContact.Translation(clipped)
    val side = Position(-drift.y / length, drift.x / length)
    val shape = pushed.definition.movementCollision
    val effectiveMaxTravel = if (allowIdleSelfTravel) maximumTravel(pushed) else member.maxTravel
    val initialLimit = maxOf(effectiveMaxTravel, UnitContact.distance(origin, target))
    val stepMag = minOf(share * length, initialLimit)
    data class SlideCandidate(val wanted: Position, val charge: Boolean, val lockstepAlongWall: Boolean)
    val candidates = ArrayList<SlideCandidate>(3)
    if (shape is MovementCollisionShape.Circle && shape.radius > 0.0 &&
        pushed.moveTarget == null && !movePending(pushed.unitId) &&
        pushed.productionOrigin == null && stepMag > 0.0
    ) {
        val rawForward = UnitContact.offsetAlong(pushed.position, drift, stepMag / length)
        val wallSlid = CircularTerrain(shape.radius).resolveWithSlide(member.grid, pushed.position, rawForward)
        val wallVec = UnitContact.subtract(wallSlid, pushed.position)
        if (wallSlid != rawForward && UnitContact.dot(wallVec, drift) > 0.0 &&
            hypot(wallVec.x, wallVec.y) > UnitContact.positionRoundoff(pushed.position, wallSlid)
        ) {
            candidates += SlideCandidate(wallSlid, charge = true, lockstepAlongWall = true)
        }
    }
    candidates += SlideCandidate(UnitContact.offsetAlong(pushed.position, side, -stepMag), charge = chargeMass, lockstepAlongWall = false)
    candidates += SlideCandidate(UnitContact.offsetAlong(pushed.position, side, stepMag), charge = chargeMass, lockstepAlongWall = false)
    val mover = UnitContact.Body(unit.definition.movementCollision, unit.heading)
    val moverPair = UnitContact.Body(unit.definition.pairHardCoreShape(pushed.definition, spatialIndex.forceStrictHardHull), unit.heading)
    val pushedPair = member.pairBodyFor(unit)
    val unitMotion = UnitLocomotion.movement(unit).type
    val unitTerrain = if (unitMotion != MovementType.AIR) unitMotion
        else if (unit.flightLandedInWater) MovementType.WATER else MovementType.LAND
    val unitGrid by lazy(LazyThreadSafetyMode.NONE) { HullTerrainGrid.authoritative(map, unitTerrain) }
    val moverLimitVal = effectiveOwnLimitOf(unit)
    val moverTravelCap = if (moverLimitVal.isNaN()) maximumTravel(unit) else moverLimitVal
    val requireClearRect = unit.nearestMoveTarget != null &&
        unit.definition.movementCollision is MovementCollisionShape.Rectangle
    val ignoredPushed = setOf(pushed.unitId)
    var aheadOthersComputed = false
    var aheadOthers: UnitContact.Contact? = null
    fun getAheadOthers(): UnitContact.Contact? {
        if (!aheadOthersComputed) {
            aheadOthersComputed = true
            aheadOthers = UnitContact.translationContact(unit, target, spatialIndex, ignoredIds = ignoredPushed)
        }
        return aheadOthers
    }
    for ((wanted, charge, lockstepAlongWall) in candidates) {
        val actual = analyticSlidePoint(
            pushed, pushed.position, wanted, member.start, initialLimit,
            shape, member.body, map, member.terrain, member.grid, ground, unitsById,
        )
        if (UnitContact.distance(pushed.position, actual) <= UnitContact.positionRoundoff(pushed.position, actual)) continue
        val othersContact = getAheadOthers()
        fun settleAt(destination: Position): Position? {
            if (lockstepAlongWall) {
                val delta = UnitContact.subtract(destination, pushed.position)
                val coEnd = Position(unit.position.x + delta.x, unit.position.y + delta.y)
                if (!UnitContact.exceedsDistancePrim(origin.x, origin.y, coEnd.x, coEnd.y, moverTravelCap) &&
                    containsAdjustedSlots(unit, map, coEnd) &&
                    UnitContact.clearRelative(moverPair, unit.position, coEnd, pushedPair, pushed.position, destination,
                        requireClearEnd = requireClearRect) &&
                    UnitContact.clearsTerrain(unit, unit.definition.movementCollision, mover, coEnd, map, unitTerrain, unitGrid, ground, unitsById) &&
                    !UnitContact.anyTranslationContact(unit, coEnd, spatialIndex, ignoredIds = ignoredPushed) &&
                    UnitContact.singleUnitContactFraction(unit, moverPair, coEnd, pushed, pushedPair, destination) >= 1.0
                ) {
                    return coEnd
                }
            }
            val cost = if (charge) member.link.massRatio * UnitContact.distance(pushed.position, destination) / length else 0.0
            val available = UnitContact.offsetAlong(target, drift, -cost)
            val availScale = 1.0 - cost
            val aheadFraction = if (!charge) {
                val pFrac = UnitContact.singleUnitContactFraction(unit, moverPair, available, pushed, pushedPair, destination)
                minOf(othersContact?.fraction ?: 1.0, pFrac)
            } else if (availScale > 0.0 && (othersContact == null || othersContact.fraction > availScale + 1e-6)) {
                UnitContact.singleUnitContactFraction(unit, moverPair, available, pushed, pushedPair, destination)
            } else {
                UnitContact.translationContact(unit, available, spatialIndex, shifted = UnitContact.Adjustment(pushed, destination))?.fraction ?: 1.0
            }
            val limit = UnitContact.pointAt(unit.position, available, aheadFraction)
            fun clear(end: Position): Boolean =
                UnitContact.clearRelative(
                    moverPair, unit.position, end,
                    pushedPair, pushed.position, destination, requireClearEnd = true,
                ) && (
                    end == unit.position ||
                        !UnitContact.overlapsTerrain(mover, end, unitGrid) ||
                        UnitContact.clearsTerrain(unit, unit.definition.movementCollision, mover, end, map, unitTerrain, unitGrid, ground, unitsById)
                    )
            if (clear(limit)) return limit
            if (!clear(unit.position)) return null
            // Closed-form analytic circle/capsule entry bracket [knownClear, knownBlocked] around tClosed,
            // O(1)-skipping ~36+ of 48 canonical dyadic rounds (zero UnitContact.lastLegalPoint call,
            // 100% bit-identical IEEE-754 convergence matching UnitContactChainSolve).
            val limDx = limit.x - unit.position.x
            val limDy = limit.y - unit.position.y
            val tClosed = moverPair.entryPrim(
                pushedPair,
                unit.position.x - destination.x,
                unit.position.y - destination.y,
                limDx,
                limDy,
                1.0,
            ).coerceIn(0.0, 1.0)
            var knownBlocked = 1.0
            val endBlocked = moverPair.clearancePrim(
                pushedPair,
                limit.x - destination.x,
                limit.y - destination.y,
            ) < -4.0 * Math.ulp(maxOf(moverPair.reach, pushedPair.reach))
            if (endBlocked) {
                val hiProbe = (tClosed + 1e-8).coerceAtMost(1.0)
                if (hiProbe < 1.0 && !clear(UnitContact.pointAt(unit.position, limit, hiProbe))) {
                    knownBlocked = hiProbe
                }
            }
            var cLo = 0.0
            var cHi = 1.0
            repeat(48) {
                val frac = (cLo + cHi) * 0.5
                if (frac > knownBlocked) {
                    cHi = frac
                } else if (clear(UnitContact.pointAt(unit.position, limit, frac))) {
                    cLo = frac
                } else {
                    cHi = frac
                }
            }
            return UnitContact.pointAt(unit.position, limit, cLo)
        }
        fun slideMarginAt(frac: Double): Double {
            val at = UnitContact.pointAt(pushed.position, actual, frac)
            if (frac < 1.0 &&
                UnitContact.overlapsTerrain(member.body, at, member.grid) &&
                !UnitContact.clearsTerrain(pushed, shape, member.body, at, map, member.terrain, member.grid, ground, unitsById)
            ) {
                return Double.NaN
            }
            val end = settleAt(at) ?: return Double.NaN
            val cap = maxOf(effectiveMaxTravel, UnitContact.distance(origin, end))
            val dist = UnitContact.distance(member.start, at)
            return (cap + UnitContact.positionRoundoff(member.start, at)) - dist
        }
        val actDx = actual.x - pushed.position.x
        val actDy = actual.y - pushed.position.y
        val upperCap = maxOf(
            effectiveMaxTravel,
            if (lockstepAlongWall) moverTravelCap else 0.0,
            UnitContact.distance(origin, unit.position),
            UnitContact.distance(origin, target),
        )
        val tUpper = UnitContact.analyticDiskTravelFraction(
            member.start.x, member.start.y, pushed.position.x, pushed.position.y, actDx, actDy, upperCap,
        )
        val fullMargin = slideMarginAt(1.0)
        val destFrac = if (!fullMargin.isNaN() && fullMargin >= 0.0) {
            1.0
        } else {
            // Strictly proven monotone analytic upper bound `tUpper` from `analyticDiskTravelFraction`
            // O(1)-skips all canonical dyadic probes above `knownBlocked` (zero unproven `knownClear` skips,
            // zero `UnitContact.lastLegalFraction` call, 100% bit-identical IEEE-754 convergence).
            var knownBlocked = 1.0
            if (tUpper < 1.0) {
                val hiProbe = (tUpper + 1e-8).coerceAtMost(1.0)
                val mHi = slideMarginAt(hiProbe)
                if (mHi.isNaN() || mHi < 0.0) {
                    knownBlocked = hiProbe
                }
            }
            var dLo = 0.0
            var dHi = 1.0
            repeat(48) {
                val frac = (dLo + dHi) * 0.5
                if (frac > knownBlocked) {
                    dHi = frac
                } else {
                    val m = slideMarginAt(frac)
                    if (!m.isNaN() && m >= 0.0) dLo = frac else dHi = frac
                }
            }
            dLo
        }
        val destination = UnitContact.pointAt(pushed.position, actual, destFrac)
        if (UnitContact.distance(pushed.position, destination) <= UnitContact.positionRoundoff(pushed.position, destination)) continue
        return UnitContact.Translation(settleAt(destination) ?: continue, listOf(UnitContact.Adjustment(pushed, destination)))
    }
    return UnitContact.Translation(clipped)
}

internal fun UnitContact.Translations.constrainedLink(
    link: ChainLink,
    map: MapDefinition,
    sameProducer: Boolean = false,
    allowIdleYield: Boolean = false,
): ConstrainedLink {
    val pushed = link.unit
    val motion = UnitLocomotion.movement(pushed).type
    val terrain = if (motion != MovementType.AIR) motion
        else if (pushed.flightLandedInWater) MovementType.WATER else MovementType.LAND
    val selfTravel = if (!sameProducer && !allowIdleYield && pushed.moveTarget == null && pushed.birthRemaining <= 0f) 0.0 else maximumTravel(pushed)
    return ConstrainedLink(
        link,
        startPositionOf(pushed),
        selfTravel,
        UnitContact.Body(pushed.definition.movementCollision, pushed.heading),
        UnitContact.Body(
            if (spatialIndex.forceStrictHardHull) pushed.definition.movementCollision else pushed.definition.hardCoreCollision,
            pushed.heading,
        ),
        terrain,
        HullTerrainGrid.authoritative(map, terrain),
    )
}


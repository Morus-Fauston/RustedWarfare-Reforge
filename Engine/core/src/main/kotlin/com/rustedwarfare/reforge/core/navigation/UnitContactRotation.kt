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
 * Single-step mass-ratio rotational sweep push & medium-gated shore lever reaction escape
 * (ADR-018 / SPEC §4.1.4 / ENG-P020-001 Guardrail 1):
 * - Sweeps movable light same-layer units (friend or foe) outward along the capsule contact arm normal
 *   by mass ratio `m_self / (m_self + sum(m_other))` (propagating up to `UnitContact.MAX_PUSH_DEPTH`).
 * - When rotation is blocked by terrain, map border, or an immovable/pinned obstacle, ONLY fluid/hover
 *   media ([allowsFluidLeverEscape] == true: `WATER`, `HOVER`, or water-mode `AMPHIBIOUS`) apply a
 *   single-step closed-form lever reaction micro-translation of `unit`'s center toward the open side,
 *   strictly verified against [poseFits] and unit non-overlap; `LAND` units strictly preserve `unit.position`.
 */
internal fun UnitContact.resolveRotationalSweepAndLeverEscapeImpl(
    unit: MutableUnit,
    hull: MovementCollisionShape.Rectangle,
    fromHeading: Double,
    requestedHeading: Double,
    terrainHeading: Double,
    boundedHeading: Double,
    legalHeading: Double,
    allowsFluidLeverEscape: Boolean,
    maxLeverStep: Double,
    delta: Double,
    map: MapDefinition,
    ground: MapDefinition,
    hullTerrain: HullTerrainGrid,
    spatialIndex: WorldSpatialIndex,
    unitsById: Map<String, MutableUnit>,
    translations: UnitContact.Translations,
    canPush: ((MutableUnit, MutableUnit) -> Boolean)?,
    limitAttachmentTurn: (Double, Double) -> Double,
    limitAttachmentPos: (Position) -> Position,
): UnitContact.RotationalResolution {
    val selfMass = positiveMass(unit)
    if (selfMass == null || unit.birthRemaining > 0f || exemptsSingleUnitFactoryPhasing(unit) || hull.halfSegment <= 0.0) {
        return UnitContact.RotationalResolution(legalHeading, unit.position)
    }
    val layer = layer(unit) ?: return UnitContact.RotationalResolution(legalHeading, unit.position)
    val sLayer = SpatialLayer.fromContact(layer)
    val forceStrict = spatialIndex.forceStrictHardHull

    fun anyUnitOverlapAt(center: Position, heading: Double, ignored: Set<String> = emptySet()): Boolean {
        val r = hull.boundingRadius + 48.0
        var hit = false
        spatialIndex.forEachInBoundsUnordered(
            sLayer,
            center.x - r, center.x + r,
            center.y - r, center.y + r,
        ) { other ->
            if (other === unit || !other.alive || exemptsPairForFactoryPhasing(unit, other, forceStrict, center, other.position) || other.unitId in ignored) return@forEachInBoundsUnordered false
            if (layer(other) != layer) return@forEachInBoundsUnordered false
            if (posesOverlap(
                    unit.definition.pairHardCoreShape(other.definition, forceStrict), center, heading,
                    other.definition.pairHardCoreShape(unit.definition, forceStrict), other.position, other.heading,
                )
            ) {
                hit = true
                return@forEachInBoundsUnordered true
            }
            false
        }
        return hit
    }

    fun canRotateWithoutUnitContact(
        center: Position,
        from: Double,
        requested: Double,
        candidates: Collection<MutableUnit>,
        shiftedPositions: Map<String, Position> = emptyMap(),
    ): Boolean {
        if (from == requested) return true
        for (other in candidates) {
            val otherPos = shiftedPositions[other.unitId] ?: other.position
            if (other === unit || !other.alive || exemptsPairForFactoryPhasing(unit, other, forceStrict, center, otherPos) || layer(other) != layer) continue
            val pairOwn = unit.definition.pairHardCoreShape(other.definition, forceStrict) as? MovementCollisionShape.Rectangle ?: continue
            val offset = subtract(otherPos, center)
            val otherShape = other.definition.pairHardCoreShape(unit.definition, forceStrict)
            val reach = boundingRadius(pairOwn) + boundingRadius(otherShape)
            if (abs(offset.x) > reach || abs(offset.y) > reach) continue
            val limit = when (otherShape) {
                is MovementCollisionShape.Circle -> RectangularTurn.againstCircle(pairOwn, otherShape.radius, offset, from, requested)
                is MovementCollisionShape.Rectangle -> RectangularTurn.againstRectangle(pairOwn, otherShape, negate(offset), other.heading, from, requested)
            }
            val safe = safeTurnEndpoint(pairOwn, otherShape, negate(offset), other.heading, from, limit)
            if (safe != requested) return false
        }
        return true
    }

    fun hasTranslationContactAtPose(
        mover: MutableUnit,
        moverHeading: Double,
        startPos: Position,
        endPos: Position,
        candidates: Collection<MutableUnit>,
        ignoredIds: Set<String> = emptySet(),
    ): Boolean {
        if (startPos == endPos) return false
        val drift = subtract(endPos, startPos)
        val sweepX = abs(drift.x)
        val sweepY = abs(drift.y)
        for (other in candidates) {
            if (other === mover || !other.alive || exemptsPairForFactoryPhasing(mover, other, forceStrict, startPos, other.position) || other.unitId in ignoredIds || layer(other) != layer) continue
            val offset = subtract(startPos, other.position)
            val ownPairShape = mover.definition.pairHardCoreShape(other.definition, forceStrict)
            val otherPairShape = other.definition.pairHardCoreShape(mover.definition, forceStrict)
            val reach = boundingRadius(ownPairShape) + boundingRadius(otherPairShape)
            if (abs(offset.x) > reach + sweepX || abs(offset.y) > reach + sweepY) continue
            val moving = UnitContact.Body(ownPairShape, moverHeading)
            if (moving.entry(UnitContact.Body(otherPairShape, other.heading), offset, drift, 1.0) < 1.0) return true
        }
        return false
    }

    // 1. Single-step mass-ratio rotational sweep push against movable same-layer units
    val remUnitTurn = ScreenPlane.difference(boundedHeading, legalHeading)
    if (canPush != null && abs(remUnitTurn) > 1e-5 && !translations.isSettled(unit.unitId)) {
        tryRotationalSweepPush(
            unit = unit,
            hull = hull,
            selfMass = selfMass,
            layer = layer,
            sLayer = sLayer,
            forceStrict = forceStrict,
            fromHeading = fromHeading,
            boundedHeading = boundedHeading,
            legalHeading = legalHeading,
            remUnitTurn = remUnitTurn,
            delta = delta,
            map = map,
            ground = ground,
            hullTerrain = hullTerrain,
            spatialIndex = spatialIndex,
            unitsById = unitsById,
            translations = translations,
            canPush = canPush,
            limitAttachmentTurn = limitAttachmentTurn,
            anyUnitOverlapAt = ::anyUnitOverlapAt,
            canRotateWithoutUnitContact = ::canRotateWithoutUnitContact,
        )?.let { return it }
    }

    // 2. Fluid/Hover-ONLY Shore & Fixed-Building Fulcrum Lever Reaction Escape (Guardrail 1: NEVER on LAND)
    // Triggered strictly when terrain / map border / fixed building blocks the capsule turn (`terrainHeading != requestedHeading`).
    val totalRemTurn = ScreenPlane.difference(requestedHeading, legalHeading)
    if (!allowsFluidLeverEscape || terrainHeading == requestedHeading || abs(totalRemTurn) <= 1e-5 || maxLeverStep <= 1e-6) {
        return UnitContact.RotationalResolution(legalHeading, unit.position)
    }

    val probeStepDeg = kotlin.math.sign(totalRemTurn) * minOf(abs(totalRemTurn), 2.5)
    val probeHeading = ScreenPlane.normalize(legalHeading + probeStepDeg)
    val pAx = CapsuleGeometry.spineAxisX(hull, probeHeading)
    val pAy = CapsuleGeometry.spineAxisY(hull, probeHeading)
    val hs = hull.halfSegment
    val capR = hull.capRadius
    val segA = Position(unit.position.x - pAx * hs, unit.position.y - pAy * hs)
    val segB = Position(unit.position.x + pAx * hs, unit.position.y + pAy * hs)
    val segDx = segB.x - segA.x
    val segDy = segB.y - segA.y
    val segLenSq = segDx * segDx + segDy * segDy

    var sumNx = 0.0
    var sumNy = 0.0

    // Map border reaction normals
    val extX = hs * abs(pAx) + capR
    val extY = hs * abs(pAy) + capR
    if (unit.position.x < extX + 0.5) sumNx += 1.0
    if (unit.position.x > hullTerrain.width - extX - 0.5) sumNx -= 1.0
    if (unit.position.y < extY + 0.5) sumNy += 1.0
    if (unit.position.y > hullTerrain.height - extY - 0.5) sumNy -= 1.0

    // Blocked terrain tile reaction normals at probeHeading
    val pad = hull.boundingRadius + 2.0
    hullTerrain.anyBlocked(
        unit.position.x - pad, unit.position.x + pad,
        unit.position.y - pad, unit.position.y + pad,
    ) { col, row ->
        val left = col.toDouble() * hullTerrain.tileWidth
        val right = left + hullTerrain.tileWidth
        val top = row.toDouble() * hullTerrain.tileHeight
        val bottom = top + hullTerrain.tileHeight
        val distSq = PlanningSegmentClearance.segmentDistanceSquaredToRect(segA, segB, left, right, top, bottom)
        if (distSq <= (capR + 1.2) * (capR + 1.2)) {
            // Closest point on spine to tile center/box -> outward normal toward water/open space
            val tileCx = (left + right) * 0.5
            val tileCy = (top + bottom) * 0.5
            val t = if (segLenSq > 1e-18) (((tileCx - segA.x) * segDx + (tileCy - segA.y) * segDy) / segLenSq).coerceIn(0.0, 1.0) else 0.5
            val px = segA.x + segDx * t
            val py = segA.y + segDy * t
            val bx = px.coerceIn(left, right)
            val by = py.coerceIn(top, bottom)
            var nx = px - bx
            var ny = py - by
            var d = hypot(nx, ny)
            if (d <= 1e-9) {
                nx = px - tileCx
                ny = py - tileCy
                d = hypot(nx, ny)
            }
            if (d > 1e-9) {
                val weight = (capR + 1.5 - kotlin.math.sqrt(distSq)).coerceAtLeast(0.05)
                sumNx += (nx / d) * weight
                sumNy += (ny / d) * weight
            }
        }
        false
    }

    // Immovable/pinned unit fulcrum reaction normals at probeHeading
    val unitQueryR = hull.boundingRadius + maxLeverStep + 48.0
    val leverCandidates = spatialIndex.queryBounds(
        sLayer,
        unit.position.x - unitQueryR, unit.position.x + unitQueryR,
        unit.position.y - unitQueryR, unit.position.y + unitQueryR,
    )
    fun isPushableBySelf(other: MutableUnit): Boolean =
        canPush != null &&
            !translations.isSettled(unit.unitId) &&
            !translations.isSettled(other.unitId) &&
            canPush(unit, other) &&
            canPushMass(unit, other)
    for (other in leverCandidates) {
        if (other === unit || !other.alive || exemptsPairForFactoryPhasing(unit, other, forceStrict) || layer(other) != layer) continue
        if (isPushableBySelf(other)) continue
        val ownPair = unit.definition.pairHardCoreShape(other.definition, forceStrict)
        val otherPair = other.definition.pairHardCoreShape(unit.definition, forceStrict)
        if (posesOverlap(ownPair, unit.position, probeHeading, otherPair, other.position, other.heading)) {
            val n = CapsuleGeometry.contactNormalFirstToSecond(
                otherPair, other.position, other.heading, ownPair, unit.position, probeHeading,
            )
            sumNx += n.x
            sumNy += n.y
        }
    }

    val normLen = hypot(sumNx, sumNy)
    if (normLen <= 1e-9) return UnitContact.RotationalResolution(legalHeading, unit.position)
    val lx = sumNx / normLen
    val ly = sumNy / normLen

    val curAx = CapsuleGeometry.spineAxisX(hull, legalHeading)
    val curAy = CapsuleGeometry.spineAxisY(hull, legalHeading)
    val selfMotion = UnitLocomotion.movement(unit).type
    val selfTerrain = if (selfMotion != MovementType.AIR) selfMotion else if (unit.flightLandedInWater) MovementType.WATER else MovementType.LAND
    val preTurnBody = UnitContact.Body(hull, legalHeading)
    val selfStepCapForLever = UnitLocomotion.effectiveMaximumSpeed(unit, UnitLocomotion.movement(unit)) * delta
    for (f in doubleArrayOf(1.0, 0.65, 0.35, 0.15)) {
        val candHeading = limitAttachmentTurn(fromHeading, ScreenPlane.normalize(legalHeading + totalRemTurn * f))
        if (candHeading == legalHeading) continue
        val nextAx = CapsuleGeometry.spineAxisX(hull, candHeading)
        val nextAy = CapsuleGeometry.spineAxisY(hull, candHeading)
        val endSwing = hs * abs((nextAx - curAx) * lx + (nextAy - curAy) * ly)
        val neededShift = (endSwing + 0.05).coerceAtLeast(0.12)
        if (neededShift > maxLeverStep * 1.25) continue
        val shift = neededShift.coerceAtMost(maxLeverStep)
        val candPos = limitAttachmentPos(Position(unit.position.x + lx * shift, unit.position.y + ly * shift))
        if (candPos == unit.position || !translations.allowsAdjustedSlots(unit, map, candPos)) continue
        // 1. Continuous terrain sweep for lateral fulcrum shift `unit.position -> candPos` at `legalHeading`
        if (!MapBounds.containsHull(map, candPos, legalHeading, hull) ||
            !clearsTerrain(unit, hull, preTurnBody, candPos, map, selfTerrain, hullTerrain, ground, unitsById)
        ) continue
        // 2. Continuous terrain rotation at `candPos` across `legalHeading -> candHeading`
        if (!RectangularTerrain(hull, candHeading).contains(hullTerrain, candPos) ||
            !poseFits(hull, candPos, candHeading, hullTerrain) ||
            RectangularTurn.resolve(hullTerrain, hull, candPos, legalHeading, candHeading) != candHeading
        ) continue
        // Fast path: no unit contact along the lever shift or rotation arc
        if (!hasTranslationContactAtPose(unit, legalHeading, unit.position, candPos, leverCandidates) &&
            canRotateWithoutUnitContact(candPos, legalHeading, candHeading, leverCandidates) &&
            !anyUnitOverlapAt(candPos, candHeading)
        ) {
            return UnitContact.RotationalResolution(candHeading, candPos, emptyList(), leverShifted = true)
        }
        // Pushable light-unit path: nudge movable same-layer blockers clear of the lever shift & turn arc
        if (canPush != null && !translations.isSettled(unit.unitId)) {
            tryLeverPushClearance(
                unit = unit,
                layer = layer,
                sLayer = sLayer,
                forceStrict = forceStrict,
                legalHeading = legalHeading,
                candHeading = candHeading,
                candPos = candPos,
                shift = shift,
                lx = lx,
                ly = ly,
                selfStepCapForLever = selfStepCapForLever,
                delta = delta,
                map = map,
                ground = ground,
                spatialIndex = spatialIndex,
                unitsById = unitsById,
                translations = translations,
                leverCandidates = leverCandidates,
                isPushableBySelf = ::isPushableBySelf,
                hasTranslationContactAtPose = ::hasTranslationContactAtPose,
                canRotateWithoutUnitContact = ::canRotateWithoutUnitContact,
                anyUnitOverlapAt = ::anyUnitOverlapAt,
            )?.let { return it }
        }
    }
    return UnitContact.RotationalResolution(legalHeading, unit.position)
}

private fun UnitContact.tryRotationalSweepPush(
    unit: MutableUnit,
    hull: MovementCollisionShape.Rectangle,
    selfMass: Double,
    layer: ContactLayer,
    sLayer: SpatialLayer,
    forceStrict: Boolean,
    fromHeading: Double,
    boundedHeading: Double,
    legalHeading: Double,
    remUnitTurn: Double,
    delta: Double,
    map: MapDefinition,
    ground: MapDefinition,
    hullTerrain: HullTerrainGrid,
    spatialIndex: WorldSpatialIndex,
    unitsById: Map<String, MutableUnit>,
    translations: UnitContact.Translations,
    canPush: (MutableUnit, MutableUnit) -> Boolean,
    limitAttachmentTurn: (Double, Double) -> Double,
    anyUnitOverlapAt: (Position, Double, Set<String>) -> Boolean,
    canRotateWithoutUnitContact: (Position, Double, Double, Collection<MutableUnit>, Map<String, Position>) -> Boolean,
): UnitContact.RotationalResolution? {
    val queryR = hull.boundingRadius + 48.0
    val candidates = spatialIndex.queryBounds(
        sLayer,
        unit.position.x - queryR, unit.position.x + queryR,
        unit.position.y - queryR, unit.position.y + queryR,
    )
    val fullArcBlockers = candidates.filter { other ->
        other !== unit && other.alive && layer(other) == layer &&
            turn(unit, hull, legalHeading, boundedHeading, listOf(other), forceStrict) != boundedHeading
    }
    if (fullArcBlockers.isEmpty()) return null
    val pushableArcBlockers = fullArcBlockers.filter {
        !translations.isSettled(it.unitId) && canPush(unit, it) && canPushMass(unit, it)
    }
    if (pushableArcBlockers.isEmpty()) return null

    val blockerMassSum = pushableArcBlockers.sumOf { positiveMass(it) ?: 1e9 }
    val eta = (selfMass / (selfMass + blockerMassSum)).coerceIn(0.05, 0.98)
    val rotSign = if (remUnitTurn >= 0.0) 1.0 else -1.0
    val pairBuf = DoubleArray(4)
    val selfStepCap = UnitLocomotion.effectiveMaximumSpeed(unit, UnitLocomotion.movement(unit)) * delta

    for (scale in doubleArrayOf(1.0, 0.65, 0.35, 0.15)) {
        val frac = eta * scale
        val candHeading = limitAttachmentTurn(fromHeading, ScreenPlane.normalize(legalHeading + remUnitTurn * frac))
        if (candHeading == legalHeading) continue
        if (!poseFits(hull, unit.position, candHeading, hullTerrain) ||
            RectangularTurn.resolve(hullTerrain, hull, unit.position, legalHeading, candHeading) != candHeading
        ) continue

        val subArcBlockers = fullArcBlockers.filter { other ->
            turn(unit, hull, legalHeading, candHeading, listOf(other), forceStrict) != candHeading
        }
        if (subArcBlockers.any { translations.isSettled(it.unitId) || !canPush(unit, it) || !canPushMass(unit, it) }) {
            continue
        }

        val shiftedMap = LinkedHashMap<String, Pair<MutableUnit, Position>>(4)
        val queue = ArrayDeque<Pair<MutableUnit, Int>>(4)
        val seeded = seedRotationalPushBlockers(
            unit = unit,
            candHeading = candHeading,
            rotSign = rotSign,
            forceStrict = forceStrict,
            selfStepCap = selfStepCap,
            delta = delta,
            subArcBlockers = subArcBlockers,
            pairBuf = pairBuf,
            shiftedMap = shiftedMap,
            queue = queue,
        )
        if (!seeded) continue

        val propagated = propagateRotationalPushChain(
            unit = unit,
            layer = layer,
            sLayer = sLayer,
            forceStrict = forceStrict,
            selfStepCap = selfStepCap,
            delta = delta,
            map = map,
            ground = ground,
            spatialIndex = spatialIndex,
            unitsById = unitsById,
            translations = translations,
            canPush = canPush,
            shiftedMap = shiftedMap,
            queue = queue,
        )
        if (!propagated || shiftedMap.isEmpty()) continue

        val shiftedPositions = shiftedMap.mapValues { it.value.second }
        val shiftedEntries = shiftedMap.values.toList()
        if (isSweepShiftedSetPairwiseClear(unit, candHeading, forceStrict, shiftedEntries) &&
            canRotateWithoutUnitContact(unit.position, legalHeading, candHeading, candidates, shiftedPositions) &&
            !anyUnitOverlapAt(unit.position, candHeading, shiftedMap.keys)
        ) {
            val adjustments = shiftedEntries.map { (u, pos) -> UnitContact.Adjustment(u, pos) }
            return UnitContact.RotationalResolution(candHeading, unit.position, adjustments, leverShifted = false)
        }
    }
    return null
}

private fun UnitContact.seedRotationalPushBlockers(
    unit: MutableUnit,
    candHeading: Double,
    rotSign: Double,
    forceStrict: Boolean,
    selfStepCap: Double,
    delta: Double,
    subArcBlockers: List<MutableUnit>,
    pairBuf: DoubleArray,
    shiftedMap: LinkedHashMap<String, Pair<MutableUnit, Position>>,
    queue: ArrayDeque<Pair<MutableUnit, Int>>,
): Boolean {
    for (blocker in subArcBlockers) {
        val ownPair = unit.definition.pairHardCoreShape(blocker.definition, forceStrict)
        val oAx: Double; val oAy: Double; val oHs: Double; val oR: Double
        when (ownPair) {
            is MovementCollisionShape.Circle -> { oAx = 1.0; oAy = 0.0; oHs = 0.0; oR = ownPair.radius }
            is MovementCollisionShape.Rectangle -> {
                oAx = CapsuleGeometry.spineAxisX(ownPair, candHeading)
                oAy = CapsuleGeometry.spineAxisY(ownPair, candHeading)
                oHs = ownPair.halfSegment; oR = ownPair.capRadius
            }
        }
        val bShape = blocker.definition.pairHardCoreShape(unit.definition, forceStrict)
        val bAx: Double; val bAy: Double; val bHs: Double; val bR: Double
        when (bShape) {
            is MovementCollisionShape.Circle -> { bAx = 1.0; bAy = 0.0; bHs = 0.0; bR = bShape.radius }
            is MovementCollisionShape.Rectangle -> {
                bAx = CapsuleGeometry.spineAxisX(bShape, blocker.heading)
                bAy = CapsuleGeometry.spineAxisY(bShape, blocker.heading)
                bHs = bShape.halfSegment; bR = bShape.capRadius
            }
        }
        val clr = CapsuleGeometry.closestSpinePairInto(
            unit.position.x, unit.position.y, oAx, oAy, oHs, oR,
            blocker.position.x, blocker.position.y, bAx, bAy, bHs, bR, pairBuf,
        )
        if (clr >= 0.0) continue
        val dx = pairBuf[2] - pairBuf[0]
        val dy = pairBuf[3] - pairBuf[1]
        val dLen = hypot(dx, dy)
        val nx: Double
        val ny: Double
        if (dLen > 1e-9) {
            nx = dx / dLen; ny = dy / dLen
        } else {
            val armX = pairBuf[0] - unit.position.x
            val armY = pairBuf[1] - unit.position.y
            val tX = -armY * rotSign
            val tY = armX * rotSign
            val tLen = hypot(tX, tY)
            if (tLen > 1e-9) { nx = tX / tLen; ny = tY / tLen } else { nx = -oAy * rotSign; ny = oAx * rotSign }
        }
        val pushDist = (-clr) + 1e-3
        val allowed = maxOf(
            UnitLocomotion.effectiveMaximumSpeed(blocker, UnitLocomotion.movement(blocker)) * delta,
            minOf(selfStepCap, abs(unit.speed) * delta),
        ).coerceAtLeast(1e-4)
        if (pushDist > allowed * 0.98) return false
        val dest = Position(blocker.position.x + nx * pushDist, blocker.position.y + ny * pushDist)
        shiftedMap[blocker.unitId] = blocker to dest
        queue.addLast(blocker to 1)
    }
    return true
}

private fun UnitContact.propagateRotationalPushChain(
    unit: MutableUnit,
    layer: ContactLayer,
    sLayer: SpatialLayer,
    forceStrict: Boolean,
    selfStepCap: Double,
    delta: Double,
    map: MapDefinition,
    ground: MapDefinition,
    spatialIndex: WorldSpatialIndex,
    unitsById: Map<String, MutableUnit>,
    translations: UnitContact.Translations,
    canPush: (MutableUnit, MutableUnit) -> Boolean,
    shiftedMap: LinkedHashMap<String, Pair<MutableUnit, Position>>,
    queue: ArrayDeque<Pair<MutableUnit, Int>>,
): Boolean {
    fun allowedStepFor(pushed: MutableUnit): Double {
        val pushedSelfStep = UnitLocomotion.effectiveMaximumSpeed(pushed, UnitLocomotion.movement(pushed)) * delta
        return maxOf(pushedSelfStep, minOf(selfStepCap, abs(unit.speed) * delta)).coerceAtLeast(1e-4)
    }

    while (queue.isNotEmpty()) {
        val (curUnit, depth) = queue.removeFirst()
        val curDest = shiftedMap.getValue(curUnit.unitId).second
        val curShape = curUnit.definition.movementCollision
        val curBody = UnitContact.Body(curShape, curUnit.heading)
        val curMotion = UnitLocomotion.movement(curUnit).type
        val curTerrain = if (curMotion != MovementType.AIR) curMotion else if (curUnit.flightLandedInWater) MovementType.WATER else MovementType.LAND
        val curGrid = HullTerrainGrid.authoritative(map, curTerrain)
        if (distance(curUnit.position, curDest) > allowedStepFor(curUnit) * 0.98 ||
            !translations.allowsAdjustedSlots(curUnit, map, curDest) ||
            !MapBounds.containsHull(map, curDest, curUnit.heading, curShape) ||
            !clearsTerrain(curUnit, curShape, curBody, curDest, map, curTerrain, curGrid, ground, unitsById)
        ) {
            return false
        }
        val subR = curShape.boundingRadius + 40.0
        val neighbors = spatialIndex.queryBounds(
            sLayer,
            minOf(curUnit.position.x, curDest.x) - subR, maxOf(curUnit.position.x, curDest.x) + subR,
            minOf(curUnit.position.y, curDest.y) - subR, maxOf(curUnit.position.y, curDest.y) + subR,
        )
        for (nb in neighbors) {
            val nbPos = shiftedMap[nb.unitId]?.second ?: nb.position
            if (nb === unit || nb === curUnit || !nb.alive || exemptsPairForFactoryPhasing(curUnit, nb, forceStrict, curUnit.position, nbPos) || layer(nb) != layer) continue
            val curPairShape = curUnit.definition.pairHardCoreShape(nb.definition, forceStrict)
            val nbPairShape = nb.definition.pairHardCoreShape(curUnit.definition, forceStrict)
            val nbClr = poseClearance(curPairShape, curDest, curUnit.heading, nbPairShape, nbPos, nb.heading)
            val sweptHit = nb.unitId !in shiftedMap &&
                UnitContact.Body(curPairShape, curUnit.heading).entry(
                    UnitContact.Body(nbPairShape, nb.heading),
                    subtract(curUnit.position, nbPos),
                    subtract(curDest, curUnit.position),
                    1.0,
                ) < 1.0
            if (nbClr >= -1e-6 && !sweptHit) continue
            if (depth >= UnitContact.MAX_PUSH_DEPTH || translations.isSettled(nb.unitId) || !canPush(curUnit, nb) || !canPushMass(unit, nb)) {
                return false
            }
            val nNorm = CapsuleGeometry.contactNormalFirstToSecond(
                curPairShape, curDest, curUnit.heading, nbPairShape, nbPos, nb.heading,
            )
            val extra = maxOf(0.0, -nbClr) + 1e-3
            val nextPos = Position(nbPos.x + nNorm.x * extra, nbPos.y + nNorm.y * extra)
            if (distance(nb.position, nextPos) > allowedStepFor(nb) * 0.98) return false
            shiftedMap[nb.unitId] = nb to nextPos
            queue.addLast(nb to (depth + 1))
        }
    }
    return true
}

private fun UnitContact.isSweepShiftedSetPairwiseClear(
    unit: MutableUnit,
    candHeading: Double,
    forceStrict: Boolean,
    shiftedEntries: List<Pair<MutableUnit, Position>>,
): Boolean {
    for (i in shiftedEntries.indices) {
        val (uA, pA) = shiftedEntries[i]
        if (posesOverlap(
                unit.definition.pairHardCoreShape(uA.definition, forceStrict), unit.position, candHeading,
                uA.definition.pairHardCoreShape(unit.definition, forceStrict), pA, uA.heading,
            )
        ) {
            return false
        }
        for (j in i + 1 until shiftedEntries.size) {
            val (uB, pB) = shiftedEntries[j]
            if (posesOverlap(
                    uA.definition.pairHardCoreShape(uB.definition, forceStrict), pA, uA.heading,
                    uB.definition.pairHardCoreShape(uA.definition, forceStrict), pB, uB.heading,
                )
            ) {
                return false
            }
        }
    }
    return true
}

private fun UnitContact.tryLeverPushClearance(
    unit: MutableUnit,
    layer: ContactLayer,
    sLayer: SpatialLayer,
    forceStrict: Boolean,
    legalHeading: Double,
    candHeading: Double,
    candPos: Position,
    shift: Double,
    lx: Double,
    ly: Double,
    selfStepCapForLever: Double,
    delta: Double,
    map: MapDefinition,
    ground: MapDefinition,
    spatialIndex: WorldSpatialIndex,
    unitsById: Map<String, MutableUnit>,
    translations: UnitContact.Translations,
    leverCandidates: List<MutableUnit>,
    isPushableBySelf: (MutableUnit) -> Boolean,
    hasTranslationContactAtPose: (MutableUnit, Double, Position, Position, Collection<MutableUnit>, Set<String>) -> Boolean,
    canRotateWithoutUnitContact: (Position, Double, Double, Collection<MutableUnit>, Map<String, Position>) -> Boolean,
    anyUnitOverlapAt: (Position, Double, Set<String>) -> Boolean,
): UnitContact.RotationalResolution? {
    val shiftDrift = Position(candPos.x - unit.position.x, candPos.y - unit.position.y)
    val leverShiftedMap = LinkedHashMap<String, Pair<MutableUnit, Position>>(4)
    for (other in leverCandidates) {
        if (other === unit || !other.alive || exemptsPairForFactoryPhasing(unit, other, forceStrict) || layer(other) != layer) continue
        val oShape = other.definition.movementCollision
        val oBody = UnitContact.Body(oShape, other.heading)
        val ownPairShape = unit.definition.pairHardCoreShape(other.definition, forceStrict)
        val oPairShape = other.definition.pairHardCoreShape(unit.definition, forceStrict)
        val hitsShift = UnitContact.Body(ownPairShape, legalHeading).entry(
            UnitContact.Body(oPairShape, other.heading), subtract(unit.position, other.position), shiftDrift, 1.0,
        ) < 1.0
        val hitsTurn = !canRotateWithoutUnitContact(candPos, legalHeading, candHeading, listOf(other), emptyMap())
        val hitsEnd = posesOverlap(ownPairShape, candPos, candHeading, oPairShape, other.position, other.heading)
        if (!hitsShift && !hitsTurn && !hitsEnd) continue
        if (!isPushableBySelf(other)) return null
        val nVec = CapsuleGeometry.contactNormalFirstToSecond(ownPairShape, candPos, candHeading, oPairShape, other.position, other.heading)
        val clrEnd = poseClearance(ownPairShape, candPos, candHeading, oPairShape, other.position, other.heading)
        val clrPre = poseClearance(ownPairShape, candPos, legalHeading, oPairShape, other.position, other.heading)
        val pushDist = maxOf(shift, maxOf(0.0, -clrEnd), maxOf(0.0, -clrPre)) + 1e-3
        val otherStepCap = maxOf(
            UnitLocomotion.effectiveMaximumSpeed(other, UnitLocomotion.movement(other)) * delta,
            minOf(selfStepCapForLever, abs(unit.speed) * delta),
        ).coerceAtLeast(1e-4)
        if (pushDist > otherStepCap * 0.98) return null
        val px = if (nVec.x * lx + nVec.y * ly >= 0.0) nVec.x else lx
        val py = if (nVec.x * lx + nVec.y * ly >= 0.0) nVec.y else ly
        val pLen = hypot(px, py)
        val dirX = if (pLen > 1e-9) px / pLen else lx
        val dirY = if (pLen > 1e-9) py / pLen else ly
        val otherDest = Position(other.position.x + dirX * pushDist, other.position.y + dirY * pushDist)
        val oMotion = UnitLocomotion.movement(other).type
        val oTerrain = if (oMotion != MovementType.AIR) oMotion else if (other.flightLandedInWater) MovementType.WATER else MovementType.LAND
        val oGrid = HullTerrainGrid.authoritative(map, oTerrain)
        if (!translations.allowsAdjustedSlots(other, map, otherDest) ||
            !MapBounds.containsHull(map, otherDest, other.heading, oShape) ||
            !clearsTerrain(other, oShape, oBody, otherDest, map, oTerrain, oGrid, ground, unitsById)
        ) {
            return null
        }
        leverShiftedMap[other.unitId] = other to otherDest
    }
    if (leverShiftedMap.isEmpty()) return null

    val shiftedPositions = leverShiftedMap.mapValues { it.value.second }
    val shiftedEntries = leverShiftedMap.values.toList()
    val ignoredForPeers = HashSet<String>(leverShiftedMap.size + 1).apply {
        add(unit.unitId)
        addAll(leverShiftedMap.keys)
    }
    for (i in shiftedEntries.indices) {
        val (uA, pA) = shiftedEntries[i]
        val aShape = uA.definition.movementCollision
        val ownPairA = unit.definition.pairHardCoreShape(uA.definition, forceStrict)
        val aPairOwn = uA.definition.pairHardCoreShape(unit.definition, forceStrict)
        if (posesOverlap(ownPairA, candPos, candHeading, aPairOwn, pA, uA.heading) ||
            posesOverlap(ownPairA, candPos, legalHeading, aPairOwn, pA, uA.heading)
        ) {
            return null
        }
        for (j in i + 1 until shiftedEntries.size) {
            val (uB, pB) = shiftedEntries[j]
            if (posesOverlap(
                    uA.definition.pairHardCoreShape(uB.definition, forceStrict), pA, uA.heading,
                    uB.definition.pairHardCoreShape(uA.definition, forceStrict), pB, uB.heading,
                )
            ) {
                return null
            }
        }
        val padA = aShape.boundingRadius + 2.0
        val peerNeighbors = spatialIndex.queryBounds(
            sLayer,
            minOf(uA.position.x, pA.x) - padA, maxOf(uA.position.x, pA.x) + padA,
            minOf(uA.position.y, pA.y) - padA, maxOf(uA.position.y, pA.y) + padA,
        )
        if (hasTranslationContactAtPose(uA, uA.heading, uA.position, pA, peerNeighbors, ignoredForPeers) ||
            peerNeighbors.any { nb ->
                nb !== unit && nb !== uA && nb.alive && !exemptsPairForFactoryPhasing(uA, nb, forceStrict, pA, nb.position) &&
                    nb.unitId !in ignoredForPeers && layer(nb) == layer &&
                    posesOverlap(
                        uA.definition.pairHardCoreShape(nb.definition, forceStrict), pA, uA.heading,
                        nb.definition.pairHardCoreShape(uA.definition, forceStrict), nb.position, nb.heading,
                    )
            }
        ) {
            return null
        }
    }
    if (!hasTranslationContactAtPose(unit, legalHeading, unit.position, candPos, leverCandidates, leverShiftedMap.keys) &&
        canRotateWithoutUnitContact(candPos, legalHeading, candHeading, leverCandidates, shiftedPositions) &&
        !anyUnitOverlapAt(candPos, candHeading, leverShiftedMap.keys)
    ) {
        val adjustments = shiftedEntries.map { (u, pos) -> UnitContact.Adjustment(u, pos) }
        return UnitContact.RotationalResolution(candHeading, candPos, adjustments, leverShifted = true)
    }
    return null
}


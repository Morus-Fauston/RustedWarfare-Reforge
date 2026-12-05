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

internal enum class ContactLayer { SURFACE, SUBMERGED }

private fun UnitDefinition.contactLayerAt(height: Double): ContactLayer? = when {
    height <= UnitLocomotion.SUBMERGED_DEPTH && UnitLocomotion.isUnderwater(this, height) -> ContactLayer.SUBMERGED
    movement.type == MovementType.AIR &&
        (height >= 4.0 || movement.flight == null && amphibiousJet == null && transport != TransportProfile.NATIVE_DROPSHIP) -> null
    else -> ContactLayer.SURFACE
}

/** Whether the given pose height supports body contact for this definition. */
fun UnitDefinition.hasContactLayerAt(height: Double): Boolean = contactLayerAt(height) != null

/** Physical contacts use the current authoritative poses, independently of route knowledge. */
internal object UnitContact {
    // ENG-P014-003 starting value for the planned playtest.
    private const val PROVISIONAL_PUSH_MASS_RATIO = 8.0
    // Canonical near-target relaxation radius (sqrt(1681.0) in UnitMovementOrchestrator).
    private const val INDEPENDENT_TERMINAL_DOCK_RADIUS = 41.0

    fun canPushMass(pusher: MutableUnit, blocker: MutableUnit): Boolean {
        val moving = positiveMass(pusher) ?: return false
        val fixed = positiveMass(blocker) ?: return false
        return fixed / moving <= PROVISIONAL_PUSH_MASS_RATIO
    }
    private const val MAX_PUSH_DEPTH = 8
    private val NEVER_SEPARATING_BIRTH: (MutableUnit) -> Boolean = { false }
    private val ALWAYS_ADJUSTED_SLOTS: (MutableUnit, MapDefinition, Position) -> Boolean = { _, _, _ -> true }
    private val NEVER_MOVE_PENDING: (String) -> Boolean = { false }

    private data class Contact(val fraction: Double, val blocker: MutableUnit)
    data class Adjustment(val unit: MutableUnit, val position: Position)
    data class Translation(val position: Position, val displaced: List<Adjustment> = emptyList(),
                           val supported: Boolean = false)

    fun layer(unit: MutableUnit, height: Double = unit.height): ContactLayer? = when {
        !unit.alive || unit.carriedBy != null || unit.attachment != null || unit.definition.building != null -> null
        else -> unit.definition.contactLayerAt(height)
    }

    fun shareLayer(first: MutableUnit, second: MutableUnit): Boolean =
        layer(first)?.let { it == layer(second) } == true

    fun posesOverlap(first: MovementCollisionShape, at: Position, heading: Double,
                     second: MovementCollisionShape, other: Position, otherHeading: Double): Boolean {
        val offset = subtract(at, other)
        val reach = boundingRadius(first) + boundingRadius(second)
        if (abs(offset.x) > reach || abs(offset.y) > reach) return false
        val scale = maxOf(abs(at.x), abs(at.y), abs(other.x), abs(other.y), boundingRadius(first), boundingRadius(second))
        return Body(first, heading).clearance(Body(second, otherHeading), offset) < -4.0 * Math.ulp(scale)
    }

    fun poseClearance(first: MovementCollisionShape, at: Position, heading: Double,
                      second: MovementCollisionShape, other: Position, otherHeading: Double): Double =
        Body(first, heading).clearance(Body(second, otherHeading), subtract(at, other))

    fun separatesExistingOverlap(first: MovementCollisionShape, at: Position, heading: Double, next: Position,
                                 second: MovementCollisionShape, other: Position, otherHeading: Double): Boolean {
        val body = Body(first, heading)
        val fixed = Body(second, otherHeading)
        val offset = subtract(at, other)
        return body.overlaps(fixed, offset) && body.entry(fixed, offset, subtract(next, at), 1.0) == 1.0
    }

    fun poseFits(shape: MovementCollisionShape, at: Position, heading: Double, map: HullTerrainGrid): Boolean {
        if (shape is MovementCollisionShape.Circle) {
            val r = shape.radius
            if (!MapBounds.contains(map.width, map.height, at, r)) return false
            val tw = map.tileWidth.toDouble()
            val th = map.tileHeight.toDouble()
            val c0 = kotlin.math.floor((at.x - r) / tw).toInt().coerceIn(0, map.columns - 1)
            val c1 = kotlin.math.floor((at.x + r) / tw).toInt().coerceIn(0, map.columns - 1)
            val r0 = kotlin.math.floor((at.y - r) / th).toInt().coerceIn(0, map.rows - 1)
            val r1 = kotlin.math.floor((at.y + r) / th).toInt().coerceIn(0, map.rows - 1)
            val cellReach = hypot(tw * 0.5, th * 0.5)
            val tol = 4.0 * Math.ulp(maxOf(r, cellReach))
            val effR = r - tol
            if (effR <= 0.0) return true
            val effRSq = effR * effR
            for (row in r0..r1) {
                val top = row * th
                val bottom = top + th
                val cy = at.y.coerceIn(top, bottom)
                val dy = at.y - cy
                val dySq = dy * dy
                for (col in c0..c1) {
                    if (!map.isCellBlocked(col, row)) continue
                    val left = col * tw
                    val cx = at.x.coerceIn(left, left + tw)
                    val dx = at.x - cx
                    if (dx * dx + dySq < effRSq) return false
                }
            }
            return true
        }
        val rect = shape as MovementCollisionShape.Rectangle
        val ax = CapsuleGeometry.spineAxisX(rect, heading)
        val ay = CapsuleGeometry.spineAxisY(rect, heading)
        val hs = rect.halfSegment
        val capR = rect.capRadius
        val extX = hs * abs(ax) + capR
        val extY = hs * abs(ay) + capR
        val boundR = rect.boundingRadius
        if (at.x < extX || at.x > map.width - extX ||
            at.y < extY || at.y > map.height - extY
        ) return false
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val scale = maxOf(map.width, map.height, boundR)
        return !map.anyBlockedPrim(at.x - boundR, at.x + boundR, at.y - boundR, at.y + boundR) { x, y ->
            val left = x * tw
            val top = y * th
            CapsuleGeometry.overlapsCapsuleAxisAlignedRectPrim(
                ax, ay, hs, capR, boundR, at.x, at.y, left, left + tw, top, top + th, scale,
            )
        }
    }

    fun inContact(unit: MutableUnit, other: MutableUnit): Boolean {
        if (unit.factoryExitPhasing || other.factoryExitPhasing) return false
        val layer = layer(unit) ?: return false
        if (layer(other) != layer) return false
        val a = Body(unit.definition.movementCollision, unit.heading)
        val b = Body(other.definition.movementCollision, other.heading)
        val roundoff = 4.0 * Math.ulp(maxOf(abs(unit.position.x), abs(unit.position.y),
            abs(other.position.x), abs(other.position.y), a.reach, b.reach))
        return a.clearance(b, subtract(unit.position, other.position)) <= roundoff
    }

    fun turn(unit: MutableUnit, shape: MovementCollisionShape.Rectangle, from: Double, requested: Double,
             spatialIndex: WorldSpatialIndex): Double {
        if (from == requested || unit.factoryExitPhasing) return requested
        val layer = layer(unit) ?: return requested
        val radius = boundingRadius(shape)
        val candidates = spatialIndex.queryBounds(
            SpatialLayer.fromContact(layer),
            unit.position.x - radius, unit.position.x + radius,
            unit.position.y - radius, unit.position.y + radius,
        )
        return turn(unit, shape, from, requested, candidates)
    }

    fun turn(unit: MutableUnit, shape: MovementCollisionShape.Rectangle, from: Double, requested: Double,
             units: Collection<MutableUnit>): Double {
        if (from == requested || unit.factoryExitPhasing) return requested
        val layer = layer(unit) ?: return requested
        val radius = boundingRadius(shape)
        var heading = requested
        for (other in units) {
            if (unit === other || other.factoryExitPhasing || layer(other) != layer) continue
            val offset = subtract(other.position, unit.position)
            val otherShape = other.definition.movementCollision
            val reach = radius + boundingRadius(otherShape)
            if (abs(offset.x) > reach || abs(offset.y) > reach) continue
            val limit = when (otherShape) {
                is MovementCollisionShape.Circle -> RectangularTurn.againstCircle(shape, otherShape.radius, offset, from, heading)
                is MovementCollisionShape.Rectangle -> RectangularTurn.againstRectangle(shape, otherShape, negate(offset), other.heading, from, heading)
            }
            heading = safeTurnEndpoint(shape, otherShape, negate(offset), other.heading, from, limit)
            if (heading == from) return from
        }
        return heading
    }

    fun canAdvanceAgainstTurn(unit: MutableUnit, shape: MovementCollisionShape.Rectangle, from: Double,
                              probe: Double, spatialIndex: WorldSpatialIndex, known: (MutableUnit) -> Boolean,
                              movable: (MutableUnit) -> Boolean): Boolean {
        val layer = layer(unit) ?: return false
        val radius = boundingRadius(shape)
        val candidates = spatialIndex.queryBounds(
            SpatialLayer.fromContact(layer),
            unit.position.x - radius, unit.position.x + radius,
            unit.position.y - radius, unit.position.y + radius,
        )
        return canAdvanceAgainstTurn(unit, shape, from, probe, candidates, known, movable)
    }

    fun canAdvanceAgainstTurn(unit: MutableUnit, shape: MovementCollisionShape.Rectangle, from: Double,
                              probe: Double, occupants: Collection<MutableUnit>, known: (MutableUnit) -> Boolean,
                              movable: (MutableUnit) -> Boolean): Boolean {
        if (unit.factoryExitPhasing) return false
        var blockedByMovable = false
        for (other in occupants) {
            if (other === unit || other.factoryExitPhasing || !shareLayer(unit, other) || !known(other)) continue
            if (turn(unit, shape, from, probe, listOf(other)) == probe) continue
            if (!movable(other) || !canPushMass(unit, other)) return false
            blockedByMovable = true
        }
        return blockedByMovable
    }

    /** Closed-form ULP backoff when a trig root lands 1-2 ULPs inside the hard world-space boundary. */
    private fun safeTurnEndpoint(shape: MovementCollisionShape.Rectangle, other: MovementCollisionShape,
                                 offset: Position, otherHeading: Double, from: Double, limit: Double): Double {
        if (from == limit) return from
        val fixed = Body(other, otherHeading)
        val initial = Body(shape, from)
        val minimum = minOf(initial.clearance(fixed, offset), -4.0 * Math.ulp(maxOf(initial.reach, fixed.reach)))
        fun legal(heading: Double) = Body(shape, heading).clearance(fixed, offset) >= minimum
        if (legal(limit)) return limit
        val change = ScreenPlane.difference(limit, from)
        return RectangularTurn.closedFormUlpBackoff(from, change, 1.0, ::legal)
    }

    internal data class RotationalResolution(
        val heading: Double,
        val center: Position,
        val displaced: List<Adjustment> = emptyList(),
        val leverShifted: Boolean = false,
    )

    /**
     * Single-step mass-ratio rotational sweep push & medium-gated shore lever reaction escape
     * (ADR-018 / SPEC §4.1.4 / ENG-P020-001 Guardrail 1):
     * - Sweeps movable light same-layer units (friend or foe) outward along the capsule contact arm normal
     *   by mass ratio `m_self / (m_self + sum(m_other))` (propagating up to `MAX_PUSH_DEPTH`).
     * - When rotation is blocked by terrain, map border, or an immovable/pinned obstacle, ONLY fluid/hover
     *   media ([allowsFluidLeverEscape] == true: `WATER`, `HOVER`, or water-mode `AMPHIBIOUS`) apply a
     *   single-step closed-form lever reaction micro-translation of `unit`'s center toward the open side,
     *   strictly verified against [poseFits] and unit non-overlap; `LAND` units strictly preserve `unit.position`.
     */
    fun resolveRotationalSweepAndLeverEscape(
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
        translations: Translations,
        canPush: ((MutableUnit, MutableUnit) -> Boolean)?,
        limitAttachmentTurn: (Double, Double) -> Double,
        limitAttachmentPos: (Position) -> Position,
    ): RotationalResolution {
        val selfMass = positiveMass(unit)
        if (selfMass == null || unit.birthRemaining > 0f || unit.factoryExitPhasing || hull.halfSegment <= 0.0) {
            return RotationalResolution(legalHeading, unit.position)
        }
        val layer = layer(unit) ?: return RotationalResolution(legalHeading, unit.position)
        val sLayer = SpatialLayer.fromContact(layer)

        fun anyUnitOverlapAt(center: Position, heading: Double, ignored: Set<String> = emptySet()): Boolean {
            val r = hull.boundingRadius + 48.0
            var hit = false
            spatialIndex.forEachInBoundsUnordered(
                sLayer,
                center.x - r, center.x + r,
                center.y - r, center.y + r,
            ) { other ->
                if (other === unit || !other.alive || other.factoryExitPhasing || other.unitId in ignored) return@forEachInBoundsUnordered false
                if (layer(other) != layer) return@forEachInBoundsUnordered false
                if (posesOverlap(hull, center, heading, other.definition.movementCollision, other.position, other.heading)) {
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
            val radius = boundingRadius(hull)
            for (other in candidates) {
                if (other === unit || !other.alive || other.factoryExitPhasing || layer(other) != layer) continue
                val otherPos = shiftedPositions[other.unitId] ?: other.position
                val offset = subtract(otherPos, center)
                val otherShape = other.definition.movementCollision
                val reach = radius + boundingRadius(otherShape)
                if (abs(offset.x) > reach || abs(offset.y) > reach) continue
                val limit = when (otherShape) {
                    is MovementCollisionShape.Circle -> RectangularTurn.againstCircle(hull, otherShape.radius, offset, from, requested)
                    is MovementCollisionShape.Rectangle -> RectangularTurn.againstRectangle(hull, otherShape, negate(offset), other.heading, from, requested)
                }
                val safe = safeTurnEndpoint(hull, otherShape, negate(offset), other.heading, from, limit)
                if (safe != requested) return false
            }
            return true
        }

        fun hasTranslationContactAtPose(
            mover: MutableUnit,
            moverShape: MovementCollisionShape,
            moverHeading: Double,
            startPos: Position,
            endPos: Position,
            candidates: Collection<MutableUnit>,
            ignoredIds: Set<String> = emptySet(),
        ): Boolean {
            if (startPos == endPos) return false
            val drift = subtract(endPos, startPos)
            val moving = Body(moverShape, moverHeading)
            val ownReach = moving.reach
            val sweepX = abs(drift.x)
            val sweepY = abs(drift.y)
            for (other in candidates) {
                if (other === mover || !other.alive || other.factoryExitPhasing || other.unitId in ignoredIds || layer(other) != layer) continue
                val offset = subtract(startPos, other.position)
                val otherShape = other.definition.movementCollision
                val reach = ownReach + boundingRadius(otherShape)
                if (abs(offset.x) > reach + sweepX || abs(offset.y) > reach + sweepY) continue
                if (moving.entry(Body(otherShape, other.heading), offset, drift, 1.0) < 1.0) return true
            }
            return false
        }

        // 1. Single-step mass-ratio rotational sweep push against movable same-layer units
        val remUnitTurn = ScreenPlane.difference(boundedHeading, legalHeading)
        if (canPush != null && abs(remUnitTurn) > 1e-5 && !translations.isSettled(unit.unitId)) {
            val queryR = hull.boundingRadius + 48.0
            val candidates = spatialIndex.queryBounds(
                sLayer,
                unit.position.x - queryR, unit.position.x + queryR,
                unit.position.y - queryR, unit.position.y + queryR,
            )
            // Screen all blockers intersected along the continuous rotation arc `legalHeading -> boundedHeading`
            val fullArcBlockers = candidates.filter { other ->
                other !== unit && other.alive && layer(other) == layer &&
                    turn(unit, hull, legalHeading, boundedHeading, listOf(other)) != boundedHeading
            }
            if (fullArcBlockers.isNotEmpty()) {
                val pushableArcBlockers = fullArcBlockers.filter {
                    !translations.isSettled(it.unitId) && canPush(unit, it) && canPushMass(unit, it)
                }
                if (pushableArcBlockers.isNotEmpty()) {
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

                        // Every blocker swept during the sub-arc `legalHeading -> candHeading` must be pushable
                        val subArcBlockers = fullArcBlockers.filter { other ->
                            turn(unit, hull, legalHeading, candHeading, listOf(other)) != candHeading
                        }
                        if (subArcBlockers.any { translations.isSettled(it.unitId) || !canPush(unit, it) || !canPushMass(unit, it) }) {
                            continue
                        }

                        val shiftedMap = LinkedHashMap<String, Pair<MutableUnit, Position>>(4)
                        val queue = ArrayDeque<Pair<MutableUnit, Int>>(4)
                        var pushFeasible = true

                        fun allowedStepFor(pushed: MutableUnit): Double {
                            val pushedSelfStep = UnitLocomotion.effectiveMaximumSpeed(pushed, UnitLocomotion.movement(pushed)) * delta
                            return maxOf(pushedSelfStep, minOf(selfStepCap, abs(unit.speed) * delta)).coerceAtLeast(1e-4)
                        }

                        val selfAx = CapsuleGeometry.spineAxisX(hull, candHeading)
                        val selfAy = CapsuleGeometry.spineAxisY(hull, candHeading)
                        for (blocker in subArcBlockers) {
                            val bShape = blocker.definition.movementCollision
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
                                unit.position.x, unit.position.y, selfAx, selfAy, hull.halfSegment, hull.capRadius,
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
                                if (tLen > 1e-9) { nx = tX / tLen; ny = tY / tLen } else { nx = -selfAy * rotSign; ny = selfAx * rotSign }
                            }
                            val pushDist = (-clr) + 1e-3
                            if (pushDist > allowedStepFor(blocker) * 0.98) { pushFeasible = false; break }
                            val dest = Position(blocker.position.x + nx * pushDist, blocker.position.y + ny * pushDist)
                            shiftedMap[blocker.unitId] = blocker to dest
                            queue.addLast(blocker to 1)
                        }

                        // Propagate single-step contact chain up to MAX_PUSH_DEPTH
                        while (pushFeasible && queue.isNotEmpty()) {
                            val (curUnit, depth) = queue.removeFirst()
                            val curDest = shiftedMap.getValue(curUnit.unitId).second
                            val curShape = curUnit.definition.movementCollision
                            val curBody = Body(curShape, curUnit.heading)
                            val curMotion = UnitLocomotion.movement(curUnit).type
                            val curTerrain = if (curMotion != MovementType.AIR) curMotion else if (curUnit.flightLandedInWater) MovementType.WATER else MovementType.LAND
                            val curGrid = HullTerrainGrid.authoritative(map, curTerrain)
                            if (distance(curUnit.position, curDest) > allowedStepFor(curUnit) * 0.98 ||
                                !translations.allowsAdjustedSlots(curUnit, map, curDest) ||
                                !MapBounds.containsHull(map, curDest, curUnit.heading, curShape) ||
                                !clearsTerrain(curUnit, curShape, curBody, curDest, map, curTerrain, curGrid, ground, unitsById)
                            ) {
                                pushFeasible = false
                                break
                            }
                            val subR = curShape.boundingRadius + 40.0
                            val neighbors = spatialIndex.queryBounds(
                                sLayer,
                                minOf(curUnit.position.x, curDest.x) - subR, maxOf(curUnit.position.x, curDest.x) + subR,
                                minOf(curUnit.position.y, curDest.y) - subR, maxOf(curUnit.position.y, curDest.y) + subR,
                            )
                            for (nb in neighbors) {
                                if (nb === unit || nb === curUnit || !nb.alive || nb.factoryExitPhasing || layer(nb) != layer) continue
                                val nbPos = shiftedMap[nb.unitId]?.second ?: nb.position
                                val nbClr = poseClearance(curShape, curDest, curUnit.heading, nb.definition.movementCollision, nbPos, nb.heading)
                                val sweptHit = nb.unitId !in shiftedMap &&
                                    curBody.entry(
                                        Body(nb.definition.movementCollision, nb.heading),
                                        subtract(curUnit.position, nbPos),
                                        subtract(curDest, curUnit.position),
                                        1.0,
                                    ) < 1.0
                                if (nbClr >= -1e-6 && !sweptHit) continue
                                if (depth >= MAX_PUSH_DEPTH || translations.isSettled(nb.unitId) || !canPush(curUnit, nb) || !canPushMass(unit, nb)) {
                                    pushFeasible = false
                                    break
                                }
                                val nNorm = CapsuleGeometry.contactNormalFirstToSecond(
                                    curShape, curDest, curUnit.heading, nb.definition.movementCollision, nbPos, nb.heading,
                                )
                                val extra = maxOf(0.0, -nbClr) + 1e-3
                                val nextPos = Position(nbPos.x + nNorm.x * extra, nbPos.y + nNorm.y * extra)
                                if (distance(nb.position, nextPos) > allowedStepFor(nb) * 0.98) {
                                    pushFeasible = false
                                    break
                                }
                                shiftedMap[nb.unitId] = nb to nextPos
                                queue.addLast(nb to (depth + 1))
                            }
                        }

                        if (pushFeasible && shiftedMap.isNotEmpty()) {
                            val shiftedPositions = shiftedMap.mapValues { it.value.second }
                            val shiftedEntries = shiftedMap.values.toList()
                            var pairwiseClear = true
                            for (i in shiftedEntries.indices) {
                                val (uA, pA) = shiftedEntries[i]
                                if (posesOverlap(hull, unit.position, candHeading, uA.definition.movementCollision, pA, uA.heading)) {
                                    pairwiseClear = false; break
                                }
                                for (j in i + 1 until shiftedEntries.size) {
                                    val (uB, pB) = shiftedEntries[j]
                                    if (posesOverlap(uA.definition.movementCollision, pA, uA.heading, uB.definition.movementCollision, pB, uB.heading)) {
                                        pairwiseClear = false; break
                                    }
                                }
                                if (!pairwiseClear) break
                            }
                            if (pairwiseClear &&
                                canRotateWithoutUnitContact(unit.position, legalHeading, candHeading, candidates, shiftedPositions) &&
                                !anyUnitOverlapAt(unit.position, candHeading, shiftedMap.keys)
                            ) {
                                val adjustments = shiftedEntries.map { (u, pos) -> Adjustment(u, pos) }
                                return RotationalResolution(candHeading, unit.position, adjustments, leverShifted = false)
                            }
                        }
                    }
                }
            }
        }

        // 2. Fluid/Hover-ONLY Shore & Fixed-Building Fulcrum Lever Reaction Escape (Guardrail 1: NEVER on LAND)
        // Triggered strictly when terrain / map border / fixed building blocks the capsule turn (`terrainHeading != requestedHeading`).
        val totalRemTurn = ScreenPlane.difference(requestedHeading, legalHeading)
        if (!allowsFluidLeverEscape || terrainHeading == requestedHeading || abs(totalRemTurn) <= 1e-5 || maxLeverStep <= 1e-6) {
            return RotationalResolution(legalHeading, unit.position)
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
            if (other === unit || !other.alive || other.factoryExitPhasing || layer(other) != layer) continue
            if (isPushableBySelf(other)) continue
            if (posesOverlap(hull, unit.position, probeHeading, other.definition.movementCollision, other.position, other.heading)) {
                val n = CapsuleGeometry.contactNormalFirstToSecond(
                    other.definition.movementCollision, other.position, other.heading, hull, unit.position, probeHeading,
                )
                sumNx += n.x
                sumNy += n.y
            }
        }

        val normLen = hypot(sumNx, sumNy)
        if (normLen <= 1e-9) return RotationalResolution(legalHeading, unit.position)
        val lx = sumNx / normLen
        val ly = sumNy / normLen

        val curAx = CapsuleGeometry.spineAxisX(hull, legalHeading)
        val curAy = CapsuleGeometry.spineAxisY(hull, legalHeading)
        val selfMotion = UnitLocomotion.movement(unit).type
        val selfTerrain = if (selfMotion != MovementType.AIR) selfMotion else if (unit.flightLandedInWater) MovementType.WATER else MovementType.LAND
        val preTurnBody = Body(hull, legalHeading)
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
            if (!hasTranslationContactAtPose(unit, hull, legalHeading, unit.position, candPos, leverCandidates) &&
                canRotateWithoutUnitContact(candPos, legalHeading, candHeading, leverCandidates) &&
                !anyUnitOverlapAt(candPos, candHeading)
            ) {
                return RotationalResolution(candHeading, candPos, emptyList(), leverShifted = true)
            }
            // Pushable light-unit path: nudge movable same-layer blockers clear of the lever shift & turn arc
            if (canPush != null && !translations.isSettled(unit.unitId)) {
                val shiftDx = candPos.x - unit.position.x
                val shiftDy = candPos.y - unit.position.y
                val shiftDrift = Position(shiftDx, shiftDy)
                val leverShiftedMap = LinkedHashMap<String, Pair<MutableUnit, Position>>(4)
                var leverPushOk = true
                for (other in leverCandidates) {
                    if (other === unit || !other.alive || other.factoryExitPhasing || layer(other) != layer) continue
                    val oShape = other.definition.movementCollision
                    val oBody = Body(oShape, other.heading)
                    val hitsShift = preTurnBody.entry(oBody, subtract(unit.position, other.position), shiftDrift, 1.0) < 1.0
                    val hitsTurn = !canRotateWithoutUnitContact(candPos, legalHeading, candHeading, listOf(other))
                    val hitsEnd = posesOverlap(hull, candPos, candHeading, oShape, other.position, other.heading)
                    if (!hitsShift && !hitsTurn && !hitsEnd) continue
                    if (!isPushableBySelf(other)) { leverPushOk = false; break }
                    val nVec = CapsuleGeometry.contactNormalFirstToSecond(hull, candPos, candHeading, oShape, other.position, other.heading)
                    val clrEnd = poseClearance(hull, candPos, candHeading, oShape, other.position, other.heading)
                    val clrPre = poseClearance(hull, candPos, legalHeading, oShape, other.position, other.heading)
                    val pushDist = maxOf(shift, maxOf(0.0, -clrEnd), maxOf(0.0, -clrPre)) + 1e-3
                    val otherStepCap = maxOf(
                        UnitLocomotion.effectiveMaximumSpeed(other, UnitLocomotion.movement(other)) * delta,
                        minOf(selfStepCapForLever, abs(unit.speed) * delta),
                    ).coerceAtLeast(1e-4)
                    if (pushDist > otherStepCap * 0.98) { leverPushOk = false; break }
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
                        leverPushOk = false
                        break
                    }
                    leverShiftedMap[other.unitId] = other to otherDest
                }
                if (leverPushOk && leverShiftedMap.isNotEmpty()) {
                    val shiftedPositions = leverShiftedMap.mapValues { it.value.second }
                    val shiftedEntries = leverShiftedMap.values.toList()
                    val ignoredForPeers = HashSet<String>(leverShiftedMap.size + 1).apply {
                        add(unit.unitId)
                        addAll(leverShiftedMap.keys)
                    }
                    var pairwiseClear = true
                    for (i in shiftedEntries.indices) {
                        val (uA, pA) = shiftedEntries[i]
                        val aShape = uA.definition.movementCollision
                        if (posesOverlap(hull, candPos, candHeading, aShape, pA, uA.heading) ||
                            posesOverlap(hull, candPos, legalHeading, aShape, pA, uA.heading)
                        ) {
                            pairwiseClear = false; break
                        }
                        for (j in i + 1 until shiftedEntries.size) {
                            val (uB, pB) = shiftedEntries[j]
                            if (posesOverlap(aShape, pA, uA.heading, uB.definition.movementCollision, pB, uB.heading)) {
                                pairwiseClear = false; break
                            }
                        }
                        if (!pairwiseClear) break
                        // Query around uA's own swept AABB (spatialIndex.queryBounds pads by maxHardRadius)
                        // so no third unit of any size behind a pushed medium/large hull can be missed.
                        val padA = aShape.boundingRadius + 2.0
                        val peerNeighbors = spatialIndex.queryBounds(
                            sLayer,
                            minOf(uA.position.x, pA.x) - padA, maxOf(uA.position.x, pA.x) + padA,
                            minOf(uA.position.y, pA.y) - padA, maxOf(uA.position.y, pA.y) + padA,
                        )
                        if (hasTranslationContactAtPose(uA, aShape, uA.heading, uA.position, pA, peerNeighbors, ignoredForPeers) ||
                            peerNeighbors.any { nb ->
                                nb !== unit && nb !== uA && nb.alive && !nb.factoryExitPhasing &&
                                    nb.unitId !in ignoredForPeers && layer(nb) == layer &&
                                    posesOverlap(aShape, pA, uA.heading, nb.definition.movementCollision, nb.position, nb.heading)
                            }
                        ) {
                            pairwiseClear = false; break
                        }
                    }
                    if (pairwiseClear &&
                        !hasTranslationContactAtPose(unit, hull, legalHeading, unit.position, candPos, leverCandidates, leverShiftedMap.keys) &&
                        canRotateWithoutUnitContact(candPos, legalHeading, candHeading, leverCandidates, shiftedPositions) &&
                        !anyUnitOverlapAt(candPos, candHeading, leverShiftedMap.keys)
                    ) {
                        val adjustments = shiftedEntries.map { (u, pos) -> Adjustment(u, pos) }
                        return RotationalResolution(candHeading, candPos, adjustments, leverShifted = true)
                    }
                }
            }
        }
        return RotationalResolution(legalHeading, unit.position)
    }

    /** Per-step settlement in the simulation's existing motion update order. */
    class Translations(
        private var delta: Double,
        private var spatialIndex: WorldSpatialIndex,
        private var isSeparatingBirth: (MutableUnit) -> Boolean = { false },
        private var containsAdjustedSlots: (MutableUnit, MapDefinition, Position) -> Boolean = { _, _, _ -> true },
        private var movePending: (String) -> Boolean,
    ) {
        internal fun reset(
            delta: Double,
            spatialIndex: WorldSpatialIndex,
            isSeparatingBirth: (MutableUnit) -> Boolean,
            containsAdjustedSlots: (MutableUnit, MapDefinition, Position) -> Boolean,
            movePending: (String) -> Boolean,
        ) {
            clearForRecycle()
            this.delta = delta
            this.spatialIndex = spatialIndex
            this.isSeparatingBirth = isSeparatingBirth
            this.containsAdjustedSlots = containsAdjustedSlots
            this.movePending = movePending
        }

        internal fun clearForRecycle() {
            startingPositions.clear()
            maximumSpeeds.clear()
            settled.clear()
            pushLimits.clear()
            gatheringSupport = null
            hardLimited.clear()
            planningWait.clear()
            ownProgress.clear()
            pushedDisplacements.clear()
            isSeparatingBirth = NEVER_SEPARATING_BIRTH
            containsAdjustedSlots = ALWAYS_ADJUSTED_SLOTS
            movePending = NEVER_MOVE_PENDING
        }

        internal fun allowsAdjustedSlots(unit: MutableUnit, map: MapDefinition, pos: Position): Boolean =
            containsAdjustedSlots(unit, map, pos)
        private val startingPositions = HashMap<String, Position>(512)
        private val maximumSpeeds = HashMap<String, Double>(64)
        private val settled = HashSet<String>(128)
        private val pushLimits = HashMap<String, Double>(32)
        private var gatheringSupport: Map<GatheringGoal, Set<String>>? = null
        private val hardLimited = HashSet<String>(64)
        private val planningWait = HashSet<String>(16)
        fun recordPlanningWait(unit: MutableUnit) { planningWait += unit.unitId }
        private val ownProgress = HashSet<String>(512)
        private val pushedDisplacements = HashMap<String, Position>(64)

        fun recordOwnMotion(unit: MutableUnit, before: Position, after: Position, turned: Boolean,
                            turnLimited: Boolean) {
            val translated = if (turned) {
                true
            } else {
                val adx = abs(after.x - before.x)
                val ady = abs(after.y - before.y)
                adx > 1e-6 || ady > 1e-6 || distance(before, after) > positionRoundoff(before, after)
            }
            if (translated) ownProgress += unit.unitId
            if (turnLimited) hardLimited += unit.unitId
        }

        fun isSettled(unitId: String): Boolean = unitId in settled

        fun recordRotationalSweep(pusher: MutableUnit, adjustments: List<Adjustment>) {
            if (adjustments.isEmpty()) return
            startingPositions.putIfAbsent(pusher.unitId, pusher.position)
            for (adj in adjustments) {
                startingPositions.putIfAbsent(adj.unit.unitId, adj.unit.position)
                recordPush(adj.unit, adj.position)
                settled += adj.unit.unitId
                pushLimits[adj.unit.unitId] = 0.0
            }
        }

        fun recordPush(unit: MutableUnit, destination: Position) {
            val prior = pushedDisplacements[unit.unitId] ?: Position(0.0, 0.0)
            pushedDisplacements[unit.unitId] = Position(prior.x + destination.x - unit.position.x,
                prior.y + destination.y - unit.position.y)
        }

        /** Settle after every mover so a later push cannot masquerade as this unit's own progress. */
        fun finish(units: Collection<MutableUnit>, samples: MutableList<MotionStepSample>?, occupancy: LandingOccupancy? = null) {
            occupancy?.update(units)
            for (unit in units) {
                val active = unit.moveTarget != null && unit.motionContract?.tracksHardContactLimit == true
                val nextHardTicks = when {
                    !active -> 0
                    unit.unitId in planningWait -> unit.hardContactLimitedTicks
                    unit.unitId in hardLimited -> unit.hardContactLimitedTicks + 1
                    unit.unitId in pushedDisplacements && unit.unitId !in ownProgress -> unit.hardContactLimitedTicks
                    else -> 0
                }
                if (nextHardTicks != unit.hardContactLimitedTicks) {
                    unit.updateNavigation { it.withHardContactLimitedTicks(nextHardTicks) }
                }
            }
            if (samples != null) {
                val byId = units.associateBy { it.unitId }
                for (index in samples.indices) {
                    val sample = samples[index]
                    val body = byId.getValue(sample.unitId)
                    samples[index] = sample.copy(hardContactLimitedTicks = body.hardContactLimitedTicks,
                        landingClaim = body.landingMember?.claimed, landingIngress = null,
                        landingParked = body.landingMember?.parked == true,
                        pushedDisplacement = pushedDisplacements[sample.unitId] ?: Position(0.0, 0.0))
                }
            }
        }

        fun resolve(unit: MutableUnit, requested: Position, map: MapDefinition,
                    unitsById: Map<String, MutableUnit>, canPush: ((MutableUnit, MutableUnit) -> Boolean)?,
                    ground: MapDefinition, freeBlockedTurn: Boolean = false,
                    canBuffer: ((MutableUnit) -> Boolean)? = null): Translation {
            if (unit.factoryExitPhasing) return Translation(requested)
            val support = if (canPush == null) null else gatheringGoal(unit, movePending)?.let { goal ->
                val bodies = gatheringSupport ?: supportedGatherings(spatialIndex, movePending).also { gatheringSupport = it }
                bodies[goal]
            }
            if (support != null && unit.unitId in support) return Translation(unit.position, supported = true)
            if (unit.position == requested) return Translation(requested)
            val origin = startingPositions.getOrPut(unit.unitId) { unit.position }
            val ownLimit = pushLimits[unit.unitId]?.let { maxOf(maximumTravel(unit), it) }
            val target = if (ownLimit == null) requested else
                lastLegalPoint(unit.position, requested) { distance(origin, it) <= ownLimit + positionRoundoff(origin, it) }
            val moverMass = if (canPush == null || unit.unitId in settled) null else positiveMass(unit)
            val contactLayerForMerge = if (canPush != null && moverMass != null) layer(unit) else null
            val mayNeedSoftContact = contactLayerForMerge != null && (
                unit.definition.contactBufferCollision != unit.definition.movementCollision ||
                    spatialIndex.hasExtraBuffer(SpatialLayer.fromContact(contactLayerForMerge))
                )
            val hardContacts: List<Contact>
            var precomputedSoft: Contact? = null
            if (mayNeedSoftContact) {
                val merged = translationHardAndSoftContacts(unit, target, spatialIndex, canBuffer)
                hardContacts = merged.hard
                precomputedSoft = merged.soft
                merged.hard = emptyList()
                merged.soft = null
            } else {
                hardContacts = translationContacts(unit, target, spatialIndex, simultaneous = moverMass != null)
            }
            if (hardContacts.isNotEmpty() || target != requested) hardLimited += unit.unitId
            val hardFraction = hardContacts.minOfOrNull { it.fraction } ?: 1.0
            val clipped = pointAt(unit.position, target, hardFraction)
            if (canPush == null || moverMass == null) {
                if (hardContacts.size == 1) {
                    capsuleGrazingTangentSlip(unit, target, clipped, origin, hardContacts[0].blocker, unitsById, map, ground)?.let { return it }
                }
                return Translation(clipped)
            }
            val canHaveSoftContact = hardContacts.isEmpty() && mayNeedSoftContact
            val softContact = if (canHaveSoftContact) precomputedSoft
                ?: if (freeBlockedTurn) {
                    val contactLayer = layer(unit)
                    val bufRadius = boundingRadius(unit.definition.contactBufferCollision)
                    val nearby = if (contactLayer == null) emptyList() else spatialIndex.queryBounds(
                        SpatialLayer.fromContact(contactLayer),
                        target.x - bufRadius, target.x + bufRadius,
                        target.y - bufRadius, target.y + bufRadius,
                        useBufferRadius = true,
                    )
                    nearby.firstOrNull { other -> other !== unit && !other.factoryExitPhasing && shareLayer(unit, other) && (canBuffer == null || canBuffer(other)) &&
                        distance(target, other.position) < distance(unit.position, other.position) &&
                        bufferPressure(unit, other, target) > 0.0
                    }?.let { Contact(0.0, it) }
                } else null else null
            val contacts = if (softContact == null) hardContacts else listOf(softContact)
            if (contacts.isEmpty()) return Translation(target)
            for (contact in contacts) {
                parkedPeerTangentSlide(unit, target, origin, contact.blocker, unitsById, map, ground)?.let { return it }
            }
            if (softContact == null && !freeBlockedTurn && contacts.size == 1) {
                val primaryBlocker = contacts[0].blocker
                val ownIsCapsule = unit.definition.movementCollision is MovementCollisionShape.Rectangle
                val blockerIsCapsule = primaryBlocker.definition.movementCollision is MovementCollisionShape.Rectangle
                if (ownIsCapsule || blockerIsCapsule) {
                    val bMass = positiveMass(primaryBlocker)
                    val unpushable = bMass == null || bMass / moverMass > PROVISIONAL_PUSH_MASS_RATIO ||
                        primaryBlocker.unitId in settled || support?.contains(primaryBlocker.unitId) == true ||
                        !canPush(unit, primaryBlocker)
                    val nToBlocker = CapsuleGeometry.contactNormalFirstToSecond(
                        unit.definition.movementCollision, clipped, unit.heading,
                        primaryBlocker.definition.movementCollision, primaryBlocker.position, primaryBlocker.heading,
                    )
                    val remX = target.x - unit.position.x
                    val remY = target.y - unit.position.y
                    val remLen = hypot(remX, remY)
                    val headOnCos = if (remLen > 1e-9) (remX * nToBlocker.x + remY * nToBlocker.y) / remLen else 1.0
                    // Unpushable blocker OR shallow grazing capsule-vs-capsule contact (< 65 deg from tangent):
                    // preserve 100% tangential velocity without lateral friction!
                    if (unpushable || (ownIsCapsule && blockerIsCapsule && headOnCos < 0.42)) {
                        capsuleGrazingTangentSlip(unit, target, clipped, origin, primaryBlocker, unitsById, map, ground)?.let { return it }
                    }
                }
            }
            fun transferRatio(pusher: MutableUnit, blocker: MutableUnit): Double? {
                val ratio = positiveMass(blocker)?.div(moverMass) ?: return null
                if (blocker.unitId in settled || support?.contains(blocker.unitId) == true || !canPush(pusher, blocker)) return null
                return ratio.takeIf { it <= PROVISIONAL_PUSH_MASS_RATIO }
            }
            val pressureTravel = if (softContact == null) 1.0 - hardFraction
                else (1.0 - softContact.fraction) * bufferPressure(unit, softContact.blocker, target)
            if (pressureTravel == 0.0) return Translation(clipped)

            val drift = subtract(target, unit.position)
            val driftLen = hypot(drift.x, drift.y)
            if (driftLen <= 1e-12) return Translation(clipped)
            val rootDirX = drift.x / driftLen
            val rootDirY = drift.y / driftLen

            fun pairwiseNormalDrift(pusher: MutableUnit, pushed: MutableUnit, incomingDrift: Position): Position {
                if (softContact != null) {
                    return incomingDrift
                }
                val inLen = hypot(incomingDrift.x, incomingDrift.y)
                if (inLen <= 1e-12) return incomingDrift
                val bothCircles = pusher.definition.movementCollision is MovementCollisionShape.Circle &&
                    pushed.definition.movementCollision is MovementCollisionShape.Circle
                val nx: Double
                val ny: Double
                if (bothCircles) {
                    val rx = pushed.position.x - pusher.position.x
                    val ry = pushed.position.y - pusher.position.y
                    val rLen = hypot(rx, ry)
                    if (rLen <= 1e-6) return incomingDrift
                    nx = rx / rLen
                    ny = ry / rLen
                } else {
                    val n = CapsuleGeometry.contactNormalFirstToSecond(
                        pusher.definition.movementCollision, pusher.position, pusher.heading,
                        pushed.definition.movementCollision, pushed.position, pushed.heading,
                    )
                    nx = n.x
                    ny = n.y
                }
                val proj = incomingDrift.x * nx + incomingDrift.y * ny
                if (proj <= inLen * 0.05) return incomingDrift
                val cross = abs(incomingDrift.x * ny - incomingDrift.y * nx)
                // Strictly collinear 1-on-1 stays bit-identical to incomingDrift
                if (cross <= inLen * 1e-6) return incomingDrift
                return Position(nx * proj, ny * proj)
            }

            fun hasRearCompressedPeer(pusher: MutableUnit, pushed: MutableUnit, dirX: Double, dirY: Double): Boolean {
                val layer = layer(pushed) ?: return false
                val r = boundingRadius(pushed.definition.movementCollision)
                val queryR = r * 4.5
                var found = false
                spatialIndex.forEachInBoundsUnordered(
                    SpatialLayer.fromContact(layer),
                    pushed.position.x - queryR, pushed.position.x + queryR,
                    pushed.position.y - queryR, pushed.position.y + queryR,
                ) { other ->
                    if (other === pusher || other === pushed || other === unit || !other.alive) return@forEachInBoundsUnordered false
                    if (layer(other) != layer) return@forEachInBoundsUnordered false
                    val dx = other.position.x - pushed.position.x
                    val dy = other.position.y - pushed.position.y
                    val along = dx * dirX + dy * dirY
                    val across = abs(dx * (-dirY) + dy * dirX)
                    val reach = r + boundingRadius(other.definition.movementCollision) + r * 1.5
                    if (along > r * 0.4 && along <= reach && across <= reach * 0.85) {
                        found = true
                        return@forEachInBoundsUnordered true
                    }
                    false
                }
                return found
            }

            fun chooseBuckleSign(pushed: MutableUnit, dirX: Double, dirY: Double, depth: Int): Int {
                val layer = layer(pushed)
                val r = maxOf(1.0, boundingRadius(pushed.definition.movementCollision))
                var leftDensity = 0.0
                var rightDensity = 0.0
                if (layer != null) {
                    val queryR = r * 5.5
                    val queryRSq = queryR * queryR
                    spatialIndex.forEachInBoundsUnordered(
                        SpatialLayer.fromContact(layer),
                        pushed.position.x - queryR, pushed.position.x + queryR,
                        pushed.position.y - queryR, pushed.position.y + queryR,
                    ) { other ->
                        if (other === unit || other === pushed || !other.alive) return@forEachInBoundsUnordered false
                        // Only count stationary/idle neighborhood crowding in the lateral/forward hemisphere
                        // so trailing active pushers never bias both wings to the same side.
                        if (other.moveTarget != null) return@forEachInBoundsUnordered false
                        val dx = other.position.x - pushed.position.x
                        val dy = other.position.y - pushed.position.y
                        val along = dx * dirX + dy * dirY
                        if (along < -r * 1.5) return@forEachInBoundsUnordered false
                        val distSq = dx * dx + dy * dy
                        if (distSq > queryRSq) return@forEachInBoundsUnordered false
                        val dist = kotlin.math.sqrt(distSq)
                        val lat = dx * (-dirY) + dy * dirX
                        val weight = 1.0 / (dist + r)
                        if (lat < -1e-2) leftDensity += weight
                        else if (lat > 1e-2) rightDensity += weight
                        false
                    }
                }
                return when {
                    leftDensity + 0.04 < rightDensity -> -1
                    rightDensity + 0.04 < leftDensity -> +1
                    ((pushed.updateKey.hashCode() xor depth) and 1) == 0 -> +1
                    else -> -1
                }
            }

            fun rotateDrift(base: Position, sign: Int, cosA: Double, sinMag: Double): Position {
                val sinA = sinMag * sign
                return Position(base.x * cosA - base.y * sinA, base.x * sinA + base.y * cosA)
            }

            data class BuiltChain(
                val members: MutableList<ChainLink>,
                val connected: MutableSet<String>,
                val freeShare: Double,
                val pinned: ChainLink?,
                val pinnedByImmovable: Boolean,
                val pressureShare: Double,
                val requestedShare: Double,
            )

            fun buildPushChain(usePairwiseNormal: Boolean): BuiltChain? {
                val ms = contacts.mapTo(mutableListOf()) { contact ->
                    val ratio = transferRatio(unit, contact.blocker) ?: return null
                    val linkDrift = if (usePairwiseNormal) pairwiseNormalDrift(unit, contact.blocker, drift) else drift
                    ChainLink(contact.blocker, 0.0, 1, ratio, linkDrift)
                }
                val conn = ms.mapTo(mutableSetOf(unit.unitId)) { it.unit.unitId }
                var cap = maxOf(16, ms.size)
                var exhausted = BooleanArray(cap)
                // 1-shot per-member ray contact cache: `share` is strictly non-increasing and `conn` only grows
                // across BFS rounds, so scanning the spatial index ONCE at each member's initial `maxWanted`
                // captures every unit that can ever be contacted on this or any later round.
                var memberHits = arrayOfNulls<List<PushRayHit>>(cap)
                var memberMaxWanted = DoubleArray(cap)
                var memberCursor = IntArray(cap)
                var fShare = Double.POSITIVE_INFINITY
                var pin: ChainLink? = null
                var pinImmov = false
                val exactBuf = ArrayList<Contact>(4)
                while (fShare > 0.0) {
                    // Every link sees the same share and set of connected bodies in a round.
                    val share = minOf(fShare, shareForPressure(pressureTravel, ms))
                    var nextRound: LinkedHashMap<String, ChainLink>? = null
                    for (mIdx in 0 until ms.size) {
                        if (exhausted[mIdx]) continue
                        val member = ms[mIdx]
                        if (member.contactOffset > fShare) continue
                        val wanted = share - member.contactOffset
                        if (wanted <= 0.0) continue
                        var hits = memberHits[mIdx]
                        if (hits == null) {
                            val maxEnd = offsetAlong(member.unit.position, member.pushDrift, wanted)
                            val collected = collectPushRayHits(member.unit, maxEnd, member.contactOffset, wanted, spatialIndex, conn)
                            if (collected.isEmpty()) {
                                exhausted[mIdx] = true
                                continue
                            }
                            hits = collected
                            memberHits[mIdx] = collected
                            memberMaxWanted[mIdx] = wanted
                            memberCursor[mIdx] = 0
                        }
                        var cur = memberCursor[mIdx]
                        val hitCount = hits.size
                        while (cur < hitCount && hits[cur].blocker.unitId in conn) {
                            cur++
                        }
                        memberCursor[mIdx] = cur
                        if (cur >= hitCount) {
                            exhausted[mIdx] = true
                            continue
                        }
                        val firstHit = hits[cur]
                        // Because `share` is strictly non-increasing, if the earliest remaining hit already
                        // exceeds `share` (with generous ULP guard), no contact can occur in this or any later round.
                        if (firstHit.hitOffset > share + 1e-9) {
                            exhausted[mIdx] = true
                            continue
                        }
                        val maxW = memberMaxWanted[mIdx]
                        val start = member.unit.position
                        exactBuf.clear()
                        if (wanted == maxW) {
                            val minFrac = firstHit.fraction
                            val endX = start.x + member.pushDrift.x * wanted
                            val endY = start.y + member.pushDrift.y * wanted
                            val segLen = hypot(endX - start.x, endY - start.y)
                            val firstTol = positionRoundoff(start, firstHit.blocker.position)
                            exactBuf.add(Contact(minFrac, firstHit.blocker))
                            var k = cur + 1
                            while (k < hitCount) {
                                val h = hits[k++]
                                if ((h.fraction - minFrac) * segLen > maxOf(firstTol, positionRoundoff(start, h.blocker.position)) + 1e-9) {
                                    // Hits are sorted by fraction; once past max possible roundoff for this map, stop.
                                    if ((h.fraction - minFrac) * segLen > 1e-6) break
                                }
                                if (h.blocker.unitId in conn) continue
                                if ((h.fraction - minFrac) * segLen <= positionRoundoff(start, h.blocker.position)) {
                                    exactBuf.add(Contact(h.fraction, h.blocker))
                                }
                            }
                            if (exactBuf.size > 1) {
                                exactBuf.sortBy { it.blocker.updateKey }
                            }
                        } else {
                            // Re-evaluate exact sweep fraction ONLY for the 1..few earliest non-conn cached candidates
                            // along the shorter `wanted` segment (zero spatial query, bit-identical to translationContacts).
                            val endX = start.x + member.pushDrift.x * wanted
                            val endY = start.y + member.pushDrift.y * wanted
                            val driftX = endX - start.x
                            val driftY = endY - start.y
                            val segLen = hypot(driftX, driftY)
                            val ownShape = member.unit.definition.movementCollision
                            val ownReach = boundingRadius(ownShape)
                            var ownInit = false
                            var ownAx = 1.0; var ownAy = 0.0; var ownHs = 0.0; var ownCapR = ownReach
                            val driftLen = hypot(member.pushDrift.x, member.pushDrift.y)
                            var minFrac = 1.0
                            var k = cur
                            while (k < hitCount) {
                                val h = hits[k++]
                                if (h.hitOffset > share + 1e-7 && exactBuf.isEmpty()) break
                                if (exactBuf.isNotEmpty() &&
                                    (h.hitOffset - (member.contactOffset + wanted * minFrac)) * driftLen > 1e-6
                                ) break
                                if (h.blocker.unitId in conn) continue
                                val other = h.blocker
                                val offsetX = start.x - other.position.x
                                val offsetY = start.y - other.position.y
                                val otherShape = other.definition.movementCollision
                                val otherReach = boundingRadius(otherShape)
                                val limit = if (ownShape is MovementCollisionShape.Circle && otherShape is MovementCollisionShape.Circle) {
                                    if (offsetX * driftX + offsetY * driftY >= 0.0) 1.0
                                    else {
                                        val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
                                        sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (ownReach + otherReach - rounding).coerceAtLeast(0.0), 1.0)
                                    }
                                } else {
                                    if (!ownInit) {
                                        ownInit = true
                                        if (ownShape is MovementCollisionShape.Rectangle) {
                                            ownAx = CapsuleGeometry.spineAxisX(ownShape, member.unit.heading)
                                            ownAy = CapsuleGeometry.spineAxisY(ownShape, member.unit.heading)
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
                                if (limit >= 1.0) continue
                                val tol = positionRoundoff(start, other.position)
                                if (exactBuf.isEmpty()) {
                                    minFrac = limit
                                    exactBuf.add(Contact(limit, other))
                                } else if (limit < minFrac) {
                                    minFrac = limit
                                    exactBuf.removeIf { existing ->
                                        (existing.fraction - minFrac) * segLen > positionRoundoff(start, existing.blocker.position)
                                    }
                                    exactBuf.add(Contact(limit, other))
                                } else if ((limit - minFrac) * segLen <= tol) {
                                    exactBuf.add(Contact(limit, other))
                                }
                            }
                            if (exactBuf.size > 1) {
                                exactBuf.removeIf { existing ->
                                    (existing.fraction - minFrac) * segLen > positionRoundoff(start, existing.blocker.position)
                                }
                                exactBuf.sortBy { it.blocker.updateKey }
                            }
                        }
                        if (exactBuf.isEmpty()) {
                            exhausted[mIdx] = true
                            continue
                        }
                        for (cIdx in 0 until exactBuf.size) {
                            val next = exactBuf[cIdx]
                            val offset = member.contactOffset + wanted * next.fraction
                            val ratio = transferRatio(member.unit, next.blocker)
                            if (ratio == null || member.depth == MAX_PUSH_DEPTH) {
                                if (offset < fShare) {
                                    fShare = offset
                                    pin = member.takeIf { next.blocker.unitId !in settled && support?.contains(next.blocker.unitId) != true }
                                    pinImmov = pin != null && ratio == null
                                }
                                continue
                            }
                            val nextDrift = if (usePairwiseNormal) pairwiseNormalDrift(member.unit, next.blocker, member.pushDrift) else drift
                            val link = ChainLink(next.blocker, offset, member.depth + 1, ratio, nextDrift)
                            val nr = nextRound ?: linkedMapOf<String, ChainLink>().also { nextRound = it }
                            val previous = nr[next.blocker.unitId]
                            if (previous == null || offset < previous.contactOffset) nr[next.blocker.unitId] = link
                        }
                    }
                    val nr = nextRound ?: break
                    var addedAny = false
                    for (link in nr.values) {
                        if (link.contactOffset > fShare) continue
                        if (ms.size == cap) {
                            cap = cap shl 1
                            exhausted = exhausted.copyOf(cap)
                            memberHits = memberHits.copyOf(cap)
                            memberMaxWanted = memberMaxWanted.copyOf(cap)
                            memberCursor = memberCursor.copyOf(cap)
                        }
                        conn += link.unit.unitId
                        ms += link
                        addedAny = true
                    }
                    if (!addedAny) break
                }
                val pShare = shareForPressure(pressureTravel, ms)
                return BuiltChain(ms, conn, fShare, pin, pinImmov, pShare, minOf(fShare, pShare))
            }

            // Independent point-target movers inside the canonical 41px near-target relaxation disk
            // (non-factory-exit) dock axially into the 36px capture radius instead of scattering the
            // already-settled core sideways past capture.
            val moveGoal = unit.moveTarget
            val independentTerminalDock = unit.landingMember == null &&
                unit.productionOrigin == null &&
                moveGoal != null &&
                distance(unit.position, moveGoal) <= INDEPENDENT_TERMINAL_DOCK_RADIUS
            val useSheetPhysics = !independentTerminalDock
            val initialBuilt = buildPushChain(usePairwiseNormal = useSheetPhysics) ?: return Translation(clipped)
            // 2D sheet normal-drift physics applies when pushing into or immediately behind stationary/idle
            // units; purely active moving-on-moving traffic chains in open transit stay strictly axial so
            // corridor streams do not scatter.
            val activeOnlyTransit = useSheetPhysics &&
                unit.landingMember == null &&
                unit.productionOrigin == null &&
                initialBuilt.members.none {
                    it.unit.landingMember != null || (it.unit.moveTarget == null && !movePending(it.unit.unitId))
                } &&
                run {
                    val cLayer = layer(unit) ?: return@run true
                    val sLayer = SpatialLayer.fromContact(cLayer)
                    var idleAdjacent = false
                    for (link in initialBuilt.members) {
                        val pushed = link.unit
                        val reach = boundingRadius(pushed.definition.movementCollision) * 3.5
                        spatialIndex.forEachInBoundsUnordered(
                            sLayer,
                            pushed.position.x - reach, pushed.position.x + reach,
                            pushed.position.y - reach, pushed.position.y + reach,
                        ) { other ->
                            if (other !== unit && other !== pushed && other.alive &&
                                other.moveTarget == null && !movePending(other.unitId) &&
                                layer(other) == cLayer
                            ) {
                                idleAdjacent = true
                                return@forEachInBoundsUnordered true
                            }
                            false
                        }
                        if (idleAdjacent) break
                    }
                    !idleAdjacent
                }
            val builtNormal = if (activeOnlyTransit) {
                buildPushChain(usePairwiseNormal = false) ?: initialBuilt
            } else initialBuilt
            var members = builtNormal.members
            var connected = builtNormal.connected
            var freeShare = builtNormal.freeShare
            var pinned = builtNormal.pinned
            var pinnedByImmovable = builtNormal.pinnedByImmovable
            var pressureShare = builtNormal.pressureShare
            var requestedShare = builtNormal.requestedShare

            // Rule 2 (ENG-P017-008 / ENG-P020-001): Collinear multi-body compression lateral buckling (2D sheet expansion).
            // Triggered when a circle or capsule pusher presses idle units in a >= 2-body compressed stack
            // near-collinearly; strictly bypassed for isolated 1-on-1 pairs to preserve exact mass-transfer contracts.
            val allIdleBodies = useSheetPhysics &&
                softContact == null &&
                contacts.size == 1 &&
                members.all { link ->
                    link.unit.moveTarget == null && !movePending(link.unit.unitId)
                }
            val firstLink = members.first()
            val firstCross = abs(rootDirX * firstLink.pushDrift.y - rootDirY * firstLink.pushDrift.x)
            val crossLimit = if (members.size >= 2) driftLen * 0.58 else driftLen * 0.38
            val axiallyPinnedColumn = allIdleBodies && members.size >= 2 && requestedShare < pressureShare * 0.15
            val collinearCompressed = allIdleBodies && (
                axiallyPinnedColumn ||
                    (unit.hardContactLimitedTicks >= 1 && firstCross < crossLimit &&
                        (members.size >= 2 || hasRearCompressedPeer(unit, firstLink.unit, rootDirX, rootDirY)))
                )

            val producerId = unit.productionOrigin?.producerId
            val departingFactory = producerId != null && isSeparatingBirth(unit)
            val omid = unit.originMoveId
            val isProductionRallyMove = omid != null &&
                omid.length == 17 + unit.unitId.length &&
                omid.startsWith("production-rally:") &&
                omid.regionMatches(17, unit.unitId, 0, unit.unitId.length)
            val clearingFactoryDoorway = departingFactory || unit.centrifugalEjecting || (
                producerId != null &&
                    isProductionRallyMove &&
                    unitsById[producerId]?.let { producer ->
                        producer.alive &&
                            producer.definition.building != null &&
                            distance(unit.position, producer.position) <=
                            producer.definition.radius + UnitContact.boundingRadius(unit.definition.movementCollision) + 120.0
                    } == true
                )
            var chain = members.map {
                constrainedLink(
                    it,
                    map,
                    sameProducer = producerId != null && it.unit.productionOrigin?.producerId == producerId,
                    allowIdleYield = clearingFactoryDoorway && it.unit.ownerPlayerId == unit.ownerPlayerId,
                )
            }
            val rootBody = Body(unit.definition.movementCollision, unit.heading)
            // A newer hull can be born inside its predecessor. Hold the newborn at
            // first contact while the existing hull clears that overlap under pressure.
            fun collectSeparatingBirthIds(links: List<ConstrainedLink>): Set<String> {
                if (!departingFactory && !clearingFactoryDoorway) return emptySet()
                var ids: HashSet<String>? = null
                for (member in links) {
                    val other = member.link.unit
                    val sameProducer = producerId != null && other.productionOrigin?.producerId == producerId
                    if ((sameProducer || clearingFactoryDoorway) &&
                        rootBody.overlaps(member.body, subtract(unit.position, other.position))
                    ) {
                        if (ids == null) ids = HashSet(links.size)
                        ids.add(other.unitId)
                    }
                }
                return ids ?: emptySet()
            }
            var separatingBirthIds = collectSeparatingBirthIds(chain)

            val rootTerrain = UnitLocomotion.movement(unit).type.let {
                if (it != MovementType.AIR) it else if (unit.flightLandedInWater) MovementType.WATER else MovementType.LAND
            }
            var cachedRootGrid: HullTerrainGrid? = null
            fun rootTerrainGrid(): HullTerrainGrid =
                cachedRootGrid ?: HullTerrainGrid.authoritative(map, rootTerrain).also { cachedRootGrid = it }

            fun solveSubChain(
                subChain: List<ConstrainedLink>,
                subConnected: Set<String>,
                rootMoveDrift: Position,
                linkDrifts: List<Position>,
                maxShare: Double,
                minRequiredShare: Double = 0.0,
            ): Pair<Double, List<Adjustment>> {
                if (maxShare <= 0.0) return 0.0 to emptyList()
                val mCount = subChain.size
                val destX = DoubleArray(mCount)
                val destY = DoubleArray(mCount)
                val requireClearEndRect = unit.nearestMoveTarget != null &&
                    unit.definition.movementCollision is MovementCollisionShape.Rectangle
                fun moverEndX(share: Double): Double = when {
                    separatingBirthIds.isNotEmpty() -> clipped.x
                    softContact == null -> clipped.x + rootMoveDrift.x * share
                    else -> {
                        var sum = 0.0
                        for (i in 0 until mCount) {
                            val lnk = subChain[i].link
                            sum += lnk.massRatio * lnk.travel(share)
                        }
                        target.x - drift.x * sum
                    }
                }
                fun moverEndY(share: Double): Double = when {
                    separatingBirthIds.isNotEmpty() -> clipped.y
                    softContact == null -> clipped.y + rootMoveDrift.y * share
                    else -> {
                        var sum = 0.0
                        for (i in 0 until mCount) {
                            val lnk = subChain[i].link
                            sum += lnk.massRatio * lnk.travel(share)
                        }
                        target.y - drift.y * sum
                    }
                }
                var failKind = 0
                var failIdx = -1
                var hintMember = -1
                fun clearAtDirect(share: Double): Boolean {
                    failKind = 0
                    failIdx = -1
                    val endX = moverEndX(share)
                    val endY = moverEndY(share)
                    val end = if (endX == unit.position.x && endY == unit.position.y) unit.position else Position(endX, endY)
                    val moverTravel = distance(origin, end)
                    if (softContact == null && end != unit.position) {
                        if (ownLimit != null && exceedsDistancePrim(origin.x, origin.y, endX, endY, ownLimit)) {
                            failKind = 1; return false
                        }
                        if (exceedsDistancePrim(unit.position.x, unit.position.y, endX, endY, driftLen)) {
                            failKind = 1; return false
                        }
                    }
                    for (i in 0 until mCount) {
                        val member = subChain[i]
                        val tr = member.link.travel(share)
                        destX[i] = member.link.unit.position.x + linkDrifts[i].x * tr
                        destY[i] = member.link.unit.position.y + linkDrifts[i].y * tr
                    }
                    // Fail-first single-member check: if the member that failed the previous evaluation
                    // still fails its own travel/slot/terrain/external-contact constraints, reject in O(1)
                    // without scanning earlier non-blocking members.
                    val hm = hintMember
                    if (hm in 0 until mCount) {
                        val member = subChain[hm]
                        val moved = member.link.unit
                        val dx = destX[hm]
                        val dy = destY[hm]
                        val movedPos = moved.position
                        if (dx != movedPos.x || dy != movedPos.y) {
                            val limit = maxOf(member.maxTravel, moverTravel)
                            if (exceedsDistancePrim(member.start.x, member.start.y, dx, dy, limit)) {
                                failKind = 4; failIdx = hm; return false
                            }
                            val destination = Position(dx, dy)
                            if (!containsAdjustedSlots(moved, map, destination)) {
                                failKind = 9; failIdx = hm; return false
                            }
                            if (!clearsTerrain(moved, moved.definition.movementCollision, member.body, destination, map, member.terrain, member.grid, ground, unitsById)) {
                                failKind = 5; failIdx = hm; return false
                            }
                            if (anyTranslationContact(moved, destination, spatialIndex, ignoredIds = subConnected)) {
                                failKind = 6; failIdx = hm; return false
                            }
                        }
                    }
                    if (end != unit.position && softContact == null) {
                        val rootGrid = rootTerrainGrid()
                        if (!containsAdjustedSlots(unit, map, end)) {
                            failKind = 9; return false
                        }
                        if (!clearsTerrain(unit, unit.definition.movementCollision, rootBody, end, map, rootTerrain, rootGrid, ground, unitsById)) {
                            failKind = 2; return false
                        }
                    }
                    if (anyTranslationContact(unit, end, spatialIndex, ignoredIds = subConnected)) {
                        failKind = 3; return false
                    }
                    for (i in 0 until mCount) {
                        val member = subChain[i]
                        val moved = member.link.unit
                        val dx = destX[i]
                        val dy = destY[i]
                        val movedPos = moved.position
                        if (i != hm && (dx != movedPos.x || dy != movedPos.y)) {
                            val limit = maxOf(member.maxTravel, moverTravel)
                            if (exceedsDistancePrim(member.start.x, member.start.y, dx, dy, limit)) {
                                failKind = 4; failIdx = i; hintMember = i; return false
                            }
                            val destination = Position(dx, dy)
                            if (!containsAdjustedSlots(moved, map, destination)) {
                                failKind = 9; failIdx = i; hintMember = i; return false
                            }
                            if (!clearsTerrain(moved, moved.definition.movementCollision, member.body, destination, map, member.terrain, member.grid, ground, unitsById)) {
                                failKind = 5; failIdx = i; hintMember = i; return false
                            }
                            if (anyTranslationContact(moved, destination, spatialIndex, ignoredIds = subConnected)) {
                                failKind = 6; failIdx = i; hintMember = i; return false
                            }
                        }
                        if (!clearRelativePrim(
                                rootBody, unit.position.x, unit.position.y, endX, endY,
                                member.body, movedPos.x, movedPos.y, dx, dy,
                                requireClearEnd = requireClearEndRect,
                                allowExistingOverlap = separatingBirthIds.isNotEmpty() && moved.unitId in separatingBirthIds,
                            )
                        ) {
                            failKind = 7; failIdx = i; return false
                        }
                        for (j in 0 until i) {
                            val earlier = subChain[j]
                            val eStart = earlier.link.unit.position
                            val eEndX = destX[j]
                            val eEndY = destY[j]
                            val rSum = earlier.body.reach + member.body.reach
                            if (maxOf(eStart.x, eEndX) + rSum < minOf(movedPos.x, dx) ||
                                minOf(eStart.x, eEndX) - rSum > maxOf(movedPos.x, dx) ||
                                maxOf(eStart.y, eEndY) + rSum < minOf(movedPos.y, dy) ||
                                minOf(eStart.y, eEndY) - rSum > maxOf(movedPos.y, dy)
                            ) continue
                            val allowChainOverlap = departingFactory && separatingBirthIds.isNotEmpty() &&
                                earlier.link.unit.productionOrigin?.producerId == producerId &&
                                moved.productionOrigin?.producerId == producerId
                            if (!clearRelativePrim(
                                    earlier.body, eStart.x, eStart.y, eEndX, eEndY,
                                    member.body, movedPos.x, movedPos.y, dx, dy,
                                    allowExistingOverlap = allowChainOverlap,
                                )
                            ) {
                                failKind = 8; failIdx = i; return false
                            }
                        }
                    }
                    return true
                }
                fun buildAdjustments(actualShare: Double): List<Adjustment> = subChain.indices.mapNotNull { i ->
                    val member = subChain[i]
                    val moved = member.link.unit
                    val destination = offsetAlong(moved.position, linkDrifts[i], member.link.travel(actualShare))
                    if (distance(moved.position, destination) <= positionRoundoff(moved.position, destination)) null
                    else Adjustment(moved, destination)
                }
                // Happy path: if maxShare is already legal, return immediately with zero overhead.
                if (clearAtDirect(maxShare)) {
                    return maxShare to buildAdjustments(maxShare)
                }
                // Fail-driven analytic direct-solve (up to 3 targeted clips): solve ONLY the exact
                // failing constraint from `clearAtDirect`, avoiding wasted sweeps on non-blocking members.
                val rootConstantEnd = separatingBirthIds.isNotEmpty()
                if (rootConstantEnd && failIdx < 0 && (failKind == 2 || failKind == 3 || failKind == 9)) {
                    return 0.0 to emptyList()
                }
                val rootIsRay = !rootConstantEnd && softContact == null && (clipped == unit.position || rootMoveDrift == drift)
                val rootBaseShare = if (clipped == unit.position) 0.0 else hardFraction
                val allZeroOffset = softContact == null && subChain.all { it.link.contactOffset == 0.0 }
                val strictlyMonotonic = allZeroOffset && rootIsRay &&
                    origin == unit.position &&
                    subChain.all { it.start == it.link.unit.position }
                var shareMax = maxShare
                var knownClear = 0.0
                var knownBlocked = maxShare
                if (strictlyMonotonic) {
                    for (attempt in 0 until 3) {
                        val prevShare = shareMax
                        val curTotal = rootBaseShare + shareMax
                        var clippedShare = -1.0
                        when (failKind) {
                            1 -> if (rootIsRay) {
                                val rdx = rootMoveDrift.x * shareMax
                                val rdy = rootMoveDrift.y * shareMax
                                var t = analyticDiskTravelFraction(unit.position.x, unit.position.y, clipped.x, clipped.y, rdx, rdy, driftLen)
                                if (ownLimit != null) {
                                    t = minOf(t, analyticDiskTravelFraction(origin.x, origin.y, clipped.x, clipped.y, rdx, rdy, ownLimit))
                                }
                                clippedShare = shareMax * t
                            }
                            2 -> if (rootIsRay && curTotal > 0.0) {
                                val rootEnd = Position(moverEndX(shareMax), moverEndY(shareMax))
                                val rdx = rootEnd.x - unit.position.x
                                val rdy = rootEnd.y - unit.position.y
                                if (rdx * rdx + rdy * rdy >= 1e-12) {
                                    val tTerr = analyticTerrainFraction(
                                        unit, unit.definition.movementCollision, rootBody, rootEnd,
                                        map, rootTerrain, rootTerrainGrid(), ground, unitsById,
                                    )
                                    clippedShare = (tTerr * curTotal - rootBaseShare).coerceAtLeast(0.0)
                                }
                            }
                            3 -> if (rootIsRay && curTotal > 0.0) {
                                val rootEnd = Position(moverEndX(shareMax), moverEndY(shareMax))
                                val rdx = rootEnd.x - unit.position.x
                                val rdy = rootEnd.y - unit.position.y
                                if (rdx * rdx + rdy * rdy >= 1e-12) {
                                    val hit = translationContact(unit, rootEnd, spatialIndex, ignoredIds = subConnected)
                                    if (hit != null && !isGrazingContact(unit, rootEnd, hit)) {
                                        clippedShare = (hit.fraction * curTotal - rootBaseShare).coerceAtLeast(0.0)
                                    }
                                }
                            }
                            4 -> {
                                val i = failIdx
                                val member = subChain[i]
                                val mOff = member.link.contactOffset
                                val mt = member.link.travel(shareMax)
                                if (mt > 0.0) {
                                    val moved = member.link.unit
                                    val mEnd = offsetAlong(moved.position, linkDrifts[i], mt)
                                    val moverTravelUpper = maxOf(
                                        hypot(origin.x - moverEndX(0.0), origin.y - moverEndY(0.0)),
                                        hypot(origin.x - moverEndX(shareMax), origin.y - moverEndY(shareMax)),
                                    )
                                    val tLim = analyticDiskTravelFraction(
                                        member.start.x, member.start.y,
                                        moved.position.x, moved.position.y,
                                        mEnd.x - moved.position.x, mEnd.y - moved.position.y,
                                        maxOf(member.maxTravel, moverTravelUpper),
                                    )
                                    clippedShare = mOff + mt * tLim
                                }
                            }
                            5 -> {
                                val i = failIdx
                                val member = subChain[i]
                                val mOff = member.link.contactOffset
                                val mt = member.link.travel(shareMax)
                                if (mt > 0.0) {
                                    val moved = member.link.unit
                                    val mEnd = offsetAlong(moved.position, linkDrifts[i], mt)
                                    val mdx = mEnd.x - moved.position.x
                                    val mdy = mEnd.y - moved.position.y
                                    if (mdx * mdx + mdy * mdy >= 1e-12) {
                                        val tTerr = analyticTerrainFraction(
                                            moved, moved.definition.movementCollision, member.body, mEnd,
                                            map, member.terrain, member.grid, ground, unitsById,
                                        )
                                        clippedShare = mOff + mt * tTerr
                                    }
                                }
                            }
                            6 -> {
                                val i = failIdx
                                val member = subChain[i]
                                val mOff = member.link.contactOffset
                                val mt = member.link.travel(shareMax)
                                if (mt > 0.0) {
                                    val moved = member.link.unit
                                    val mEnd = offsetAlong(moved.position, linkDrifts[i], mt)
                                    val mdx = mEnd.x - moved.position.x
                                    val mdy = mEnd.y - moved.position.y
                                    if (mdx * mdx + mdy * mdy >= 1e-12) {
                                        val hit = translationContact(moved, mEnd, spatialIndex, ignoredIds = subConnected)
                                        if (hit != null && !isGrazingContact(moved, mEnd, hit)) {
                                            clippedShare = mOff + mt * hit.fraction
                                        }
                                    }
                                }
                            }
                        }
                        if (!clippedShare.isFinite() || clippedShare < 0.0 || clippedShare >= prevShare * (1.0 - 1e-12)) break
                        shareMax = clippedShare
                        if (shareMax <= 0.0) {
                            val micro = minOf(maxShare, 1e-10)
                            if (micro < knownBlocked && !clearAtDirect(micro)) {
                                knownBlocked = micro
                                if (minRequiredShare > 0.0 && knownBlocked < minRequiredShare) {
                                    return 0.0 to emptyList()
                                }
                            }
                            break
                        }
                        // Verify tight analytic bracket `[knownClear, knownBlocked]` around `shareMax`
                        // so the canonical `[0, maxShare]` dyadic bisection O(1)-skips ~36 of 48 rounds
                        // and converges to the exact bit-identical IEEE-754 root in ~12 calls.
                        val hi = minOf(maxShare, shareMax * (1.0 + 1e-10) + 1e-11)
                        if (clearAtDirect(shareMax)) {
                            knownClear = maxOf(knownClear, shareMax)
                            if (hi >= maxShare || !clearAtDirect(hi)) {
                                knownBlocked = minOf(knownBlocked, hi)
                                if (minRequiredShare > 0.0 && knownBlocked < minRequiredShare) {
                                    return 0.0 to emptyList()
                                }
                            }
                            break
                        }
                        knownBlocked = minOf(knownBlocked, shareMax)
                        if (minRequiredShare > 0.0 && knownBlocked < minRequiredShare) {
                            return 0.0 to emptyList()
                        }
                        val lo = (shareMax * (1.0 - 1e-10) - 1e-11).coerceAtLeast(0.0)
                        if (lo > 0.0 && clearAtDirect(lo)) {
                            knownClear = maxOf(knownClear, lo)
                            break
                        }
                    }
                }
                // Canonical `[0, maxShare]` dyadic refinement with O(1) skips outside `[knownClear, knownBlocked]`.
                var clear = 0.0
                var blocked = maxShare
                repeat(48) {
                    val fraction = (clear + blocked) * 0.5
                    if (fraction < knownClear) {
                        clear = fraction
                    } else if (fraction > knownBlocked) {
                        blocked = fraction
                    } else if (clearAtDirect(fraction)) {
                        clear = fraction
                    } else {
                        blocked = fraction
                    }
                    if (minRequiredShare > 0.0 && blocked < minRequiredShare) return 0.0 to emptyList()
                }
                return clear to buildAdjustments(clear)
            }

            fun solveChain(
                rootMoveDrift: Position,
                linkDrifts: List<Position>,
                maxShare: Double = requestedShare,
            ): Pair<Double, List<Adjustment>> = solveSubChain(chain, connected, rootMoveDrift, linkDrifts, maxShare)

            var chosenRootDrift = drift
            var chosenShare = 0.0
            var axialAdjustments: List<Adjustment> = emptyList()
            var buckledApplied = false
            if (collinearCompressed && separatingBirthIds.isEmpty() && pressureShare > 0.0) {
                val relFirstX = firstLink.unit.position.x - unit.position.x
                val relFirstY = firstLink.unit.position.y - unit.position.y
                val firstLat = relFirstX * (-rootDirY) + relFirstY * rootDirX
                val prefSign = if (abs(firstLat) > 0.35) {
                    if (firstLat > 0.0) +1 else -1
                } else {
                    chooseBuckleSign(firstLink.unit, rootDirX, rootDirY, depth = 1)
                }
                val headChain = listOf(chain.first())
                val headConnected = setOf(unit.unitId, firstLink.unit.unitId)
                val headPressureShare = shareForPressure(pressureTravel, listOf(firstLink))
                val subChains = buildList {
                    add(Triple(chain, connected, pressureShare))
                    if (chain.size > 2) {
                        val pair = chain.take(2)
                        val pairConn = setOf(unit.unitId, pair[0].link.unit.unitId, pair[1].link.unit.unitId)
                        val pairShare = shareForPressure(pressureTravel, pair.map { it.link })
                        add(Triple(pair, pairConn, pairShare))
                    }
                    if (chain.size > 1) {
                        add(Triple(headChain, headConnected, headPressureShare))
                    }
                }
                val angles = arrayOf(
                    0.6427876096865393 to 0.766044443118978, // 50 deg forward-lateral
                    0.0 to 1.0,                               // 90 deg pure lateral Euler pop-out
                )
                outer@ for ((targetChain, targetConnected, targetMaxShare) in subChains) {
                    for ((cosA, sinMag) in angles) {
                        for (sign in intArrayOf(prefSign, -prefSign)) {
                            val candLinks = targetChain.map { m ->
                                val linkSign = if ((m.link.depth and 1) == 1) sign else -sign
                                rotateDrift(drift, linkSign, cosA, sinMag)
                            }
                            val rootCandidates = if (abs(firstLat) > 0.35) {
                                arrayOf(drift, rotateDrift(drift, -sign, cosA, sinMag))
                            } else {
                                arrayOf(rotateDrift(drift, -sign, cosA, sinMag), drift)
                            }
                            for (candRoot in rootCandidates) {
                                val (bShare, bAdj) = solveSubChain(
                                    targetChain, targetConnected, candRoot, candLinks, targetMaxShare,
                                    minRequiredShare = targetMaxShare * 0.15,
                                )
                                if (bAdj.isNotEmpty() && bShare >= targetMaxShare * 0.15) {
                                    chosenRootDrift = candRoot
                                    chosenShare = bShare
                                    axialAdjustments = bAdj
                                    buckledApplied = true
                                    break@outer
                                }
                            }
                        }
                    }
                }
            }
            if (!buckledApplied && useSheetPhysics && softContact == null &&
                requestedShare < pressureShare * 0.25 && unit.hardContactLimitedTicks >= 2L &&
                members.any { it.unit.moveTarget == null && !movePending(it.unit.unitId) }
            ) {
                val builtAxial = buildPushChain(usePairwiseNormal = false)
                if (builtAxial != null && builtAxial.requestedShare > requestedShare + 1e-9) {
                    members = builtAxial.members
                    connected = builtAxial.connected
                    freeShare = builtAxial.freeShare
                    pinned = builtAxial.pinned
                    pinnedByImmovable = builtAxial.pinnedByImmovable
                    pressureShare = builtAxial.pressureShare
                    requestedShare = builtAxial.requestedShare
                    chain = members.map {
                        constrainedLink(
                            it,
                            map,
                            sameProducer = producerId != null && it.unit.productionOrigin?.producerId == producerId,
                            allowIdleYield = clearingFactoryDoorway && it.unit.ownerPlayerId == unit.ownerPlayerId,
                        )
                    }
                    separatingBirthIds = collectSeparatingBirthIds(chain)
                }
            }
            val anyNonAxial = chain.any { it.link.pushDrift != drift }
            if (!buckledApplied) {
                val normalLinks = chain.map { it.link.pushDrift }
                val (nShare, nAdj) = solveChain(drift, normalLinks)
                if (anyNonAxial && nShare < requestedShare * 0.25) {
                    val (aShare, aAdj) = solveChain(drift, List(chain.size) { drift })
                    if (aShare > nShare + 1e-9) {
                        chosenShare = aShare
                        axialAdjustments = aAdj
                    } else {
                        chosenShare = nShare
                        axialAdjustments = nAdj
                    }
                } else {
                    chosenShare = nShare
                    axialAdjustments = nAdj
                }
            }

            fun moverEnd(share: Double): Position = when {
                separatingBirthIds.isNotEmpty() -> clipped
                softContact == null -> offsetAlong(clipped, chosenRootDrift, share)
                else -> offsetAlong(target, drift, -members.sumOf { it.massRatio * it.travel(share) })
            }
            val actualShare = chosenShare
            // Sliding under forward pressure can clear a grazing hull where an axial push cannot.
            val sideRelease = if (freeBlockedTurn && chain.size == 1 && pressureShare > 0.0)
                slide(unit, target, clipped, origin, drift, pressureShare, chain.single(),
                    unitsById, map, ground, chargeMass = true).takeIf { it.displaced.isNotEmpty() } else null
            val axialTranslation = if (axialAdjustments.isNotEmpty()) Translation(moverEnd(actualShare), axialAdjustments) else null
            val slideMember = pinned?.let { link -> chain.firstOrNull { it.link == link } } ?: chain.last()
            val chokedWallIdle = axialTranslation != null &&
                slideMember.link.unit.moveTarget == null && !movePending(slideMember.link.unit.unitId) &&
                distance(unit.position, axialTranslation.position) <= 1e-6
            val chokedSlide = if (sideRelease == null && softContact == null &&
                (axialTranslation == null || chokedWallIdle) &&
                (requestedShare > 0.0 || pinned != null)
            ) {
                slide(
                    unit, target, clipped, origin, drift, pressureShare, slideMember,
                    unitsById, map, ground, allowIdleSelfTravel = pinnedByImmovable,
                )
            } else null
            val translation = sideRelease ?: when {
                chokedSlide != null && chokedSlide.displaced.isNotEmpty() &&
                    (axialTranslation == null ||
                        distance(unit.position, chokedSlide.position) > distance(unit.position, axialTranslation.position) + 1e-6) ->
                    chokedSlide
                axialTranslation != null -> axialTranslation
                chokedSlide != null -> chokedSlide
                else -> Translation(clipped)
            }
            if (translation.displaced.isEmpty()) return translation
            settled += unit.unitId
            for (adjustment in translation.displaced) {
                settled += adjustment.unit.unitId
                pushLimits[adjustment.unit.unitId] = distance(origin, translation.position)
            }
            return translation
        }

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
        private fun analyticSlidePoint(
            unit: MutableUnit,
            start: Position,
            wanted: Position,
            origin: Position,
            travelLimit: Double?,
            shape: MovementCollisionShape,
            body: Body,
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
                (travelLimit == null || !exceedsDistancePrim(origin.x, origin.y, point.x, point.y, travelLimit)) &&
                    containsAdjustedSlots(unit, map, point) &&
                    (extraLegal == null || extraLegal(point)) &&
                    clearsTerrain(unit, shape, body, point, map, terrain, grid, ground, unitsById) &&
                    !anyTranslationContact(unit, point, spatialIndex, ignoredIds = ignoredIds)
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
                        analyticDiskTravelFraction(origin.x, origin.y, start.x, start.y, slideDx, slideDy, travelLimit),
                    )
                }
                if (tMax > 0.0 && slideDx * slideDx + slideDy * slideDy >= 1e-12) {
                    tMax = minOf(tMax, analyticTerrainFraction(unit, shape, body, wanted, map, terrain, grid, ground, unitsById))
                    if (tMax > 0.0) {
                        val hit = translationContact(unit, wanted, spatialIndex, ignoredIds = ignoredIds)
                        if (hit != null && !isGrazingContact(unit, wanted, hit)) {
                            tMax = minOf(tMax, hit.fraction)
                        }
                    }
                }
                if (tMax <= 0.0) {
                    if (!isLegal(pointAt(start, wanted, 1e-10))) {
                        knownBlocked = 1e-10
                    }
                } else {
                    val hi = minOf(1.0, tMax * (1.0 + 1e-10) + 1e-11)
                    if (isLegal(pointAt(start, wanted, tMax))) {
                        knownClear = tMax
                        if (hi >= 1.0 || !isLegal(pointAt(start, wanted, hi))) {
                            knownBlocked = minOf(knownBlocked, hi)
                        }
                    } else {
                        knownBlocked = minOf(knownBlocked, tMax)
                        val lo = (tMax * (1.0 - 1e-10) - 1e-11).coerceAtLeast(0.0)
                        if (lo > 0.0 && isLegal(pointAt(start, wanted, lo))) {
                            knownClear = lo
                        }
                    }
                }
            }
            var clear = 0.0
            var blocked = 1.0
            repeat(48) {
                val frac = (clear + blocked) * 0.5
                if (frac < knownClear) {
                    clear = frac
                } else if (frac > knownBlocked) {
                    blocked = frac
                } else if (isLegal(pointAt(start, wanted, frac))) {
                    clear = frac
                } else {
                    blocked = frac
                }
            }
            return pointAt(start, wanted, clear)
        }

        private fun capsuleGrazingTangentSlip(
            unit: MutableUnit,
            target: Position,
            clipped: Position,
            origin: Position,
            other: MutableUnit,
            unitsById: Map<String, MutableUnit>,
            map: MapDefinition,
            ground: MapDefinition,
        ): Translation? {
            val ownShape = unit.definition.movementCollision
            val otherShape = other.definition.movementCollision
            if (ownShape !is MovementCollisionShape.Rectangle && otherShape !is MovementCollisionShape.Rectangle) return null
            val remX = target.x - clipped.x
            val remY = target.y - clipped.y
            val remLen = hypot(remX, remY)
            if (remLen <= positionRoundoff(clipped, target)) return null
            // Outward normal on `unit` (pointing away from `other`)
            val toOther = CapsuleGeometry.contactNormalFirstToSecond(ownShape, clipped, unit.heading, otherShape, other.position, other.heading)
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
            val epsNudge = maxOf(1e-5, 8.0 * Math.ulp(maxOf(abs(clipped.x), abs(clipped.y), ownShape.boundingRadius, otherShape.boundingRadius)))
            val wanted = Position(clipped.x + tangX + nx * epsNudge, clipped.y + tangY + ny * epsNudge)
            val body = Body(ownShape, unit.heading)
            val motionType = UnitLocomotion.movement(unit).type
            val terrain = if (motionType != MovementType.AIR) motionType else if (unit.flightLandedInWater) MovementType.WATER else MovementType.LAND
            val grid = HullTerrainGrid.authoritative(map, terrain)
            val limit = pushLimits[unit.unitId]?.let { maxOf(maximumTravel(unit), it) }
            val ignoredOther = setOf(other.unitId)
            val actual = analyticSlidePoint(
                unit, clipped, wanted, origin, limit, ownShape, body,
                map, terrain, grid, ground, unitsById, ignoredIds = ignoredOther,
            ) { point ->
                !posesOverlap(ownShape, point, unit.heading, otherShape, other.position, other.heading)
            }
            return if (distance(unit.position, actual) > distance(unit.position, clipped) + positionRoundoff(clipped, actual)) {
                Translation(actual)
            } else null
        }

        /**
         * Preserves stationary parked companions at a shared gathering: when a member of the same
         * order touches an already-parked peer off-axis, deflect along the open tangent instead of
         * shoving the parked peer out of its bay. Moving-traffic contactSlide was removed in ENG-P016-009A.
         */
        private fun parkedPeerTangentSlide(
            unit: MutableUnit, target: Position, origin: Position, other: MutableUnit,
            unitsById: Map<String, MutableUnit>, map: MapDefinition, ground: MapDefinition,
        ): Translation? {
            if (unit.moveTarget == null || other.moveTarget != null || movePending(other.unitId)) return null
            val bothCircles = unit.definition.movementCollision is MovementCollisionShape.Circle &&
                other.definition.movementCollision is MovementCollisionShape.Circle
            val parkedPeer = unit.landingMember != null &&
                other.landingMember?.group === unit.landingMember?.group &&
                other.landingMember?.parked == true
            if (!bothCircles && !parkedPeer) return null
            val drift = subtract(target, unit.position)
            val length = hypot(drift.x, drift.y)
            if (length == 0.0) return null
            var tangent: Position
            if (bothCircles) {
                val raw = subtract(unit.position, other.position)
                val separation = hypot(raw.x, raw.y)
                if (separation == 0.0) return null
                val normalDotDrift = raw.x * drift.x + raw.y * drift.y
                if (normalDotDrift >= 0.0) return null
                val headOnCos = -normalDotDrift / (separation * length)
                if (!parkedPeer && headOnCos >= 0.25) return null
                tangent = Position(-raw.y / separation, raw.x / separation)
            } else {
                val toOther = CapsuleGeometry.contactNormalFirstToSecond(
                    unit.definition.movementCollision, unit.position, unit.heading,
                    other.definition.movementCollision, other.position, other.heading,
                )
                val normal = Position(-toOther.x, -toOther.y)
                val normalDotDrift = normal.x * drift.x + normal.y * drift.y
                if (normalDotDrift >= 0.0) return null
                val headOnCos = -normalDotDrift / length
                if (!parkedPeer && headOnCos >= 0.25) return null
                tangent = Position(-normal.y, normal.x)
            }
            val aim = if (parkedPeer) checkNotNull(unit.moveTarget) else (unit.pathPoints.firstOrNull() ?: checkNotNull(unit.moveTarget))
            val toward = subtract(aim, unit.position)
            val projection = dot(tangent, toward)
            if (projection < 0.0 || (projection == 0.0 && tangent.x * -drift.y + tangent.y * drift.x < 0.0)) {
                tangent = negate(tangent)
            }
            val wanted = offsetAlong(unit.position, tangent, length)
            val body = Body(unit.definition.movementCollision, unit.heading)
            val terrain = UnitLocomotion.movement(unit).type
            val grid = HullTerrainGrid.authoritative(map, terrain)
            val limit = pushLimits[unit.unitId]?.let { maxOf(maximumTravel(unit), it) }
            val actual = analyticSlidePoint(
                unit, unit.position, wanted, origin, limit, unit.definition.movementCollision, body,
                map, terrain, grid, ground, unitsById,
            )
            return if (distance(unit.position, actual) > positionRoundoff(unit.position, actual)) Translation(actual) else null
        }

        private fun slide(unit: MutableUnit, target: Position, clipped: Position, origin: Position, drift: Position,
                          share: Double, member: ConstrainedLink,
                          unitsById: Map<String, MutableUnit>, map: MapDefinition, ground: MapDefinition,
                          chargeMass: Boolean = false, allowIdleSelfTravel: Boolean = false): Translation {
            val pushed = member.link.unit
            val length = hypot(drift.x, drift.y)
            if (length == 0.0) return Translation(clipped)
            val side = Position(-drift.y / length, drift.x / length)
            val shape = pushed.definition.movementCollision
            val effectiveMaxTravel = if (allowIdleSelfTravel) maximumTravel(pushed) else member.maxTravel
            val initialLimit = maxOf(effectiveMaxTravel, distance(origin, target))
            val stepMag = minOf(share * length, initialLimit)
            data class SlideCandidate(val wanted: Position, val charge: Boolean, val lockstepAlongWall: Boolean)
            val candidates = ArrayList<SlideCandidate>(3)
            if (shape is MovementCollisionShape.Circle && shape.radius > 0.0 &&
                pushed.moveTarget == null && !movePending(pushed.unitId) &&
                pushed.productionOrigin == null && stepMag > 0.0
            ) {
                val rawForward = offsetAlong(pushed.position, drift, stepMag / length)
                val wallSlid = CircularTerrain(shape.radius).resolveWithSlide(member.grid, pushed.position, rawForward)
                val wallVec = subtract(wallSlid, pushed.position)
                if (wallSlid != rawForward && dot(wallVec, drift) > 0.0 &&
                    hypot(wallVec.x, wallVec.y) > positionRoundoff(pushed.position, wallSlid)
                ) {
                    candidates += SlideCandidate(wallSlid, charge = true, lockstepAlongWall = true)
                }
            }
            candidates += SlideCandidate(offsetAlong(pushed.position, side, -stepMag), charge = chargeMass, lockstepAlongWall = false)
            candidates += SlideCandidate(offsetAlong(pushed.position, side, stepMag), charge = chargeMass, lockstepAlongWall = false)
            val mover = Body(unit.definition.movementCollision, unit.heading)
            val unitMotion = UnitLocomotion.movement(unit).type
            val unitTerrain = if (unitMotion != MovementType.AIR) unitMotion
                else if (unit.flightLandedInWater) MovementType.WATER else MovementType.LAND
            val unitGrid by lazy(LazyThreadSafetyMode.NONE) { HullTerrainGrid.authoritative(map, unitTerrain) }
            val moverTravelCap = pushLimits[unit.unitId]?.let { maxOf(maximumTravel(unit), it) } ?: maximumTravel(unit)
            val requireClearRect = unit.nearestMoveTarget != null &&
                unit.definition.movementCollision is MovementCollisionShape.Rectangle
            val ignoredPushed = setOf(pushed.unitId)
            var aheadOthersComputed = false
            var aheadOthers: Contact? = null
            fun getAheadOthers(): Contact? {
                if (!aheadOthersComputed) {
                    aheadOthersComputed = true
                    aheadOthers = translationContact(unit, target, spatialIndex, ignoredIds = ignoredPushed)
                }
                return aheadOthers
            }
            for ((wanted, charge, lockstepAlongWall) in candidates) {
                val actual = analyticSlidePoint(
                    pushed, pushed.position, wanted, member.start, initialLimit,
                    shape, member.body, map, member.terrain, member.grid, ground, unitsById,
                )
                if (distance(pushed.position, actual) <= positionRoundoff(pushed.position, actual)) continue
                val othersContact = getAheadOthers()
                fun settleAt(destination: Position): Position? {
                    if (lockstepAlongWall) {
                        val delta = subtract(destination, pushed.position)
                        val coEnd = Position(unit.position.x + delta.x, unit.position.y + delta.y)
                        if (!exceedsDistancePrim(origin.x, origin.y, coEnd.x, coEnd.y, moverTravelCap) &&
                            containsAdjustedSlots(unit, map, coEnd) &&
                            clearRelative(mover, unit.position, coEnd, member.body, pushed.position, destination,
                                requireClearEnd = requireClearRect) &&
                            clearsTerrain(unit, unit.definition.movementCollision, mover, coEnd, map, unitTerrain, unitGrid, ground, unitsById) &&
                            !anyTranslationContact(unit, coEnd, spatialIndex, ignoredIds = ignoredPushed) &&
                            singleUnitContactFraction(unit, mover, coEnd, pushed, member.body, destination) >= 1.0
                        ) {
                            return coEnd
                        }
                    }
                    val cost = if (charge) member.link.massRatio * distance(pushed.position, destination) / length else 0.0
                    val available = offsetAlong(target, drift, -cost)
                    val availScale = 1.0 - cost
                    val aheadFraction = if (!charge) {
                        val pFrac = singleUnitContactFraction(unit, mover, available, pushed, member.body, destination)
                        minOf(othersContact?.fraction ?: 1.0, pFrac)
                    } else if (availScale > 0.0 && (othersContact == null || othersContact.fraction > availScale + 1e-6)) {
                        singleUnitContactFraction(unit, mover, available, pushed, member.body, destination)
                    } else {
                        translationContact(unit, available, spatialIndex, shifted = Adjustment(pushed, destination))?.fraction ?: 1.0
                    }
                    val limit = pointAt(unit.position, available, aheadFraction)
                    fun clear(end: Position) = clearRelative(mover, unit.position, end,
                        member.body, pushed.position, destination, requireClearEnd = true)
                    if (!clear(limit) && !clear(unit.position)) return null
                    return lastLegalPoint(unit.position, limit, ::clear)
                }
                val destFrac = lastLegalFraction(1.0) { frac ->
                    val at = pointAt(pushed.position, actual, frac)
                    val end = settleAt(at)
                    end != null && distance(member.start, at) <= maxOf(effectiveMaxTravel, distance(origin, end)) +
                        positionRoundoff(member.start, at)
                }
                val destination = pointAt(pushed.position, actual, destFrac)
                if (distance(pushed.position, destination) <= positionRoundoff(pushed.position, destination)) continue
                return Translation(settleAt(destination) ?: continue, listOf(Adjustment(pushed, destination)))
            }
            return Translation(clipped)
        }

        private fun constrainedLink(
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
            return ConstrainedLink(link, startingPositions.getOrPut(pushed.unitId) { pushed.position }, selfTravel,
                Body(pushed.definition.movementCollision, pushed.heading), terrain, HullTerrainGrid.authoritative(map, terrain))
        }

        fun maximumSpeed(unit: MutableUnit, movement: MovementProfile): Double {
            if (movement.type != MovementType.OVER_CLIFF && movement.type != MovementType.OVER_CLIFF_WATER) {
                return UnitLocomotion.effectiveMaximumSpeed(unit, movement)
            }
            return maximumSpeeds.getOrPut(unit.unitId) { UnitLocomotion.effectiveMaximumSpeed(unit, movement) }
        }

        private fun maximumTravel(unit: MutableUnit): Double =
            maximumSpeed(unit, UnitLocomotion.movement(unit)) * delta
    }

    private data class GatheringGoal(val playerId: String, val layer: ContactLayer, val position: Position)

    private fun gatheringGoal(unit: MutableUnit, movePending: (String) -> Boolean): GatheringGoal? {
        if (movePending(unit.unitId)) return null
        val target = unit.motionContract?.gatheringTarget ?: return null
        val layer = layer(unit) ?: return null
        return GatheringGoal(unit.ownerPlayerId, layer, target)
    }

    /** Opposing pressure on an occupied shared target supports a stationary cluster.
     * Closing the contact component over successive rings lets the next step release it when that support opens. */
    private fun supportedGatherings(spatialIndex: WorldSpatialIndex,
                                    movePending: (String) -> Boolean): Map<GatheringGoal, Set<String>> {
        val groups = linkedMapOf<GatheringGoal, MutableList<MutableUnit>>()
        spatialIndex.forEachInLayerUnordered(SpatialLayer.SURFACE) { unit ->
            val goal = gatheringGoal(unit, movePending) ?: return@forEachInLayerUnordered
            groups.getOrPut(goal) { mutableListOf() }.add(unit)
        }
        spatialIndex.forEachInLayerUnordered(SpatialLayer.SUBMERGED) { unit ->
            val goal = gatheringGoal(unit, movePending) ?: return@forEachInLayerUnordered
            groups.getOrPut(goal) { mutableListOf() }.add(unit)
        }
        val result = mutableMapOf<GatheringGoal, Set<String>>()
        for ((goal, approaching) in groups) {
            if (approaching.size < 3) continue
            val sLayer = SpatialLayer.fromContact(goal.layer)
            val bodyCache = HashMap<String, Body>()
            fun bodyOf(u: MutableUnit): Body = bodyCache.getOrPut(u.unitId) { Body(u.definition.movementCollision, u.heading) }
            val point = Body(MovementCollisionShape.Circle(0.0), 0.0)
            val nearGoal = spatialIndex.queryBounds(sLayer, goal.position.x, goal.position.x, goal.position.y, goal.position.y)
            val occupied = nearGoal.firstOrNull { unit ->
                if (unit.ownerPlayerId != goal.playerId || layer(unit) != goal.layer) return@firstOrNull false
                val body = bodyOf(unit)
                distance(unit.position, goal.position) <= body.reach &&
                    body.clearance(point, subtract(unit.position, goal.position)) <= 0.0
            } ?: continue
            val connectedIds = HashSet<String>().apply { add(occupied.unitId) }
            val open = ArrayDeque<MutableUnit>()
            open.addLast(occupied)
            while (open.isNotEmpty()) {
                val from = open.removeFirst()
                val body = bodyOf(from)
                val margin = body.reach + 1.0
                val neighbors = spatialIndex.queryBounds(
                    sLayer,
                    from.position.x - margin, from.position.x + margin,
                    from.position.y - margin, from.position.y + margin,
                )
                for (other in neighbors) {
                    if (other.unitId in connectedIds || other.ownerPlayerId != goal.playerId || layer(other) != goal.layer) continue
                    val outline = bodyOf(other)
                    val offset = subtract(from.position, other.position)
                    val reach = body.reach + outline.reach
                    val roundoff = positionRoundoff(from.position, other.position)
                    if (abs(offset.x) > reach + roundoff || abs(offset.y) > reach + roundoff ||
                        body.clearance(outline, offset) > roundoff) continue
                    connectedIds += other.unitId
                    open.addLast(other)
                }
            }
            val bearings = approaching.asSequence().filter { it.unitId in connectedIds && it.position != goal.position }
                .map { atan2(it.position.y - goal.position.y, it.position.x - goal.position.x) }.sorted().toList()
            if (bearings.size < 3) continue
            var prior = bearings.last() - 2.0 * PI
            val surrounded = bearings.all { bearing ->
                (bearing - prior <= PI).also { prior = bearing }
            }
            if (surrounded) result[goal] = connectedIds
        }
        return result
    }

    private data class ChainLink(
        val unit: MutableUnit,
        val contactOffset: Double,
        val depth: Int,
        val massRatio: Double,
        val pushDrift: Position,
    ) {
        fun travel(share: Double): Double = (share - contactOffset).coerceAtLeast(0.0)
    }
    private data class ConstrainedLink(val link: ChainLink, val start: Position, val maxTravel: Double, val body: Body,
                                       val terrain: MovementType, val grid: HullTerrainGrid)

    private fun positiveMass(unit: MutableUnit): Double? = unit.definition.mass?.takeIf { it.isFinite() && it > 0.0 }

    private fun shareForPressure(pressure: Double, members: List<ChainLink>): Double {
        var weightedPressure = pressure
        var relativeMass = 1.0
        var share = pressure
        var sorted = true
        for (i in 1 until members.size) {
            if (members[i].contactOffset < members[i - 1].contactOffset) {
                sorted = false
                break
            }
        }
        val ordered = if (sorted) members else members.sortedBy { it.contactOffset }
        for (i in 0 until ordered.size) {
            val member = ordered[i]
            if (member.contactOffset >= share) break
            // Each member consumes mass-weighted travel only once the previous links close its gap.
            weightedPressure += member.massRatio * member.contactOffset
            relativeMass += member.massRatio
            share = weightedPressure / relativeMass
        }
        return share
    }

    private fun bufferPressure(unit: MutableUnit, blocker: MutableUnit, target: Position): Double {
        val first = unit.definition.movementCollision
        val second = blocker.definition.movementCollision
        val firstBuf = unit.definition.contactBufferCollision
        val secondBuf = blocker.definition.contactBufferCollision
        if (first is MovementCollisionShape.Circle && second is MovementCollisionShape.Circle &&
            firstBuf is MovementCollisionShape.Circle && secondBuf is MovementCollisionShape.Circle
        ) {
            val d = hypot(target.x - blocker.position.x, target.y - blocker.position.y)
            val bufferGap = d - (firstBuf.radius + secondBuf.radius)
            if (bufferGap >= 0.0) return 0.0
            val hardGap = d - (first.radius + second.radius)
            return -bufferGap / (hardGap.coerceAtLeast(0.0) - bufferGap)
        }
        val offset = subtract(target, blocker.position)
        val hardGap = Body(first, unit.heading).clearance(Body(second, blocker.heading), offset)
        val bufferGap = Body(firstBuf, unit.heading)
            .clearance(Body(secondBuf, blocker.heading), offset)
        if (bufferGap >= 0.0) return 0.0
        return -bufferGap / (hardGap.coerceAtLeast(0.0) - bufferGap)
    }

    private fun clearRelative(first: Body, start: Position, end: Position,
                              second: Body, otherStart: Position, otherEnd: Position, requireClearEnd: Boolean = false,
                              allowExistingOverlap: Boolean = false): Boolean =
        clearRelativePrim(
            first, start.x, start.y, end.x, end.y,
            second, otherStart.x, otherStart.y, otherEnd.x, otherEnd.y,
            requireClearEnd = requireClearEnd,
            allowExistingOverlap = allowExistingOverlap,
        )

    private fun clearRelativePrim(
        first: Body, s1x: Double, s1y: Double, e1x: Double, e1y: Double,
        second: Body, s2x: Double, s2y: Double, e2x: Double, e2y: Double,
        requireClearEnd: Boolean = false,
        allowExistingOverlap: Boolean = false,
    ): Boolean {
        val endOx = e1x - e2x
        val endOy = e1y - e2y
        val roundoff = positionRoundoffPrim(e1x, e1y, e2x, e2y)
        val endClearance = first.clearancePrim(second, endOx, endOy)
        val ox = s1x - s2x
        val oy = s1y - s2y
        val endClear = if (requireClearEnd) {
            endClearance >= -4.0 * Math.ulp(maxOf(first.reach, second.reach))
        } else {
            // Monotonically non-worsening sub-ULP contact across IEEE-754 2^k exponent steps (e.g. y = 256.0 -> < 256.0):
            // never permits squeezing closer into a pinned blocker (`endClearance < startClearance` still fails), while
            // preventing co-moving pairs from freezing when `positionRoundoff(end, otherEnd)` halves across 2^k.
            if (!allowExistingOverlap && endClearance >= -roundoff) {
                true
            } else {
                val startClearance = first.clearancePrim(second, ox, oy)
                val minimum = if (allowExistingOverlap) minOf(0.0, startClearance) else 0.0
                endClearance >= minimum - roundoff ||
                    (startClearance < -roundoff && startClearance >= -1e-11 && endClearance >= startClearance)
            }
        }
        if (!endClear) return false
        val driftX = endOx - ox
        val driftY = endOy - oy
        if (driftX == 0.0 && driftY == 0.0) return true
        val entry = first.entryPrim(second, ox, oy, driftX, driftY, 1.0)
        return (1.0 - entry) * hypot(driftX, driftY) <= roundoff
    }

    private fun offsetAlong(point: Position, drift: Position, fraction: Double): Position =
        Position(point.x + drift.x * fraction, point.y + drift.y * fraction)



    private fun pointAt(start: Position, end: Position, fraction: Double): Position = when (fraction) {
        0.0 -> start
        1.0 -> end
        else -> Position(start.x + (end.x - start.x) * fraction, start.y + (end.y - start.y) * fraction)
    }

    fun lastLegalPoint(start: Position, end: Position, legal: (Position) -> Boolean): Position {
        if (start == end) return end
        return pointAt(start, end, lastLegalFraction(1.0) { legal(pointAt(start, end, it)) })
    }

    private fun lastLegalFraction(maximum: Double, legal: (Double) -> Boolean): Double {
        if (maximum == 0.0 || legal(maximum)) return maximum
        var clear = 0.0
        var blocked = maximum
        repeat(48) {
            val fraction = (clear + blocked) * .5
            if (legal(fraction)) clear = fraction else blocked = fraction
        }
        return clear
    }

    private fun distance(a: Position, b: Position): Double = hypot(a.x - b.x, a.y - b.y)

    /** Exact bit-preserving equivalent of `distance(a, b) > limit + positionRoundoff(a, b)` avoiding `Math.hypot` outside a 1e-6 band. */
    private fun exceedsDistancePrim(ax: Double, ay: Double, bx: Double, by: Double, limit: Double): Boolean {
        val dx = ax - bx
        val dy = ay - by
        val dSq = dx * dx + dy * dy
        val lo = limit - 1e-6
        if (lo > 0.0 && dSq < lo * lo) return false
        val hi = limit + 1e-6
        if (hi >= 0.0 && dSq > hi * hi) return true
        return hypot(dx, dy) > limit + positionRoundoffPrim(ax, ay, bx, by)
    }

    private fun positionRoundoff(a: Position, b: Position): Double =
        positionRoundoffPrim(a.x, a.y, b.x, b.y)

    private fun positionRoundoffPrim(ax: Double, ay: Double, bx: Double, by: Double): Double =
        4.0 * Math.ulp(maxOf(abs(ax), abs(ay), abs(bx), abs(by)))

    private class PushRayHit(
        val fraction: Double,
        val hitOffset: Double,
        val blocker: MutableUnit,
    )

    private fun collectPushRayHits(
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
    private fun analyticDiskTravelFraction(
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
    private fun isGrazingContact(unit: MutableUnit, maxEnd: Position, hit: Contact): Boolean {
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
    private fun analyticTerrainFraction(
        unit: MutableUnit,
        shape: MovementCollisionShape,
        body: Body,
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

    private fun singleUnitContactFraction(
        unit: MutableUnit,
        unitBody: Body,
        requested: Position,
        other: MutableUnit,
        otherBody: Body,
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

    /** Early-exit boolean translation-contact test (avoids full box scan, Contact boxing, and updateKey sorting). */
    private fun anyTranslationContact(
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
                // the enclosed capsules/circles cannot collide either (zero sin/cos or Body allocation).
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

    private class HardSoftResult {
        var hard: List<Contact> = emptyList()
        var soft: Contact? = null
    }

    private val hardSoftResultPool = ThreadLocal.withInitial { HardSoftResult() }

    /**
     * Single-pass combined hard (simultaneous) + soft (buffered) contact query (`ENG-P026-004`).
     * Scans the spatial index ONCE over the buffered AABB: skips both hard and soft when outside the
     * outer buffered AABB, evaluates hard contacts whenever inside the hard AABB, and tracks the earliest
     * soft contact only while no hard contact has been found (matching exact sequential semantics).
     */
    private fun translationHardAndSoftContacts(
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
        var hardList: ArrayList<Contact>? = null
        var softFraction = 1.0
        var bestSoft: Contact? = null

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
                            val list = hardList ?: ArrayList<Contact>(4).also { hardList = it }
                            val tol = positionRoundoff(start, otherCenter)
                            if (list.isEmpty()) {
                                hardFraction = hLimit
                                list.add(Contact(hLimit, other))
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
                                list.add(Contact(hLimit, other))
                            } else if ((hLimit - hardFraction) * length <= tol) {
                                list.add(Contact(hLimit, other))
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
                                bestSoft = Contact(sLimit, other)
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

    private fun translationContact(unit: MutableUnit, requested: Position, spatialIndex: WorldSpatialIndex,
                                   shifted: Adjustment? = null, ignoredIds: Set<String> = emptySet(),
                                   buffered: Boolean = false, included: ((MutableUnit) -> Boolean)? = null): Contact? {
        val start = unit.position
        if (start == requested || unit.factoryExitPhasing) return null
        val layer = layer(unit) ?: return null
        val ownShape = if (buffered) unit.definition.contactBufferCollision else unit.definition.movementCollision
        val ownReach = boundingRadius(ownShape)
        val driftX = requested.x - start.x
        val driftY = requested.y - start.y
        val driftLenSq = driftX * driftX + driftY * driftY
        var ownInit = false
        var ownAx = 1.0
        var ownAy = 0.0
        var ownHs = 0.0
        var ownCapR = ownReach
        val sweepX = abs(driftX)
        val sweepY = abs(driftY)
        var fraction = 1.0
        var bestSingle: Contact? = null
        val minX = minOf(start.x, requested.x) - ownReach
        val maxX = maxOf(start.x, requested.x) + ownReach
        val minY = minOf(start.y, requested.y) - ownReach
        val maxY = maxOf(start.y, requested.y) + ownReach
        val shiftedUnit = shifted?.unit
        var sawShifted = false
        val hasIgnored = ignoredIds.isNotEmpty()
        spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(layer),
            minX, maxX, minY, maxY,
            useBufferRadius = buffered,
        ) { other ->
            if (unit !== other && !other.factoryExitPhasing) {
                if (other === shiftedUnit) sawShifted = true
                val otherCenter = if (shiftedUnit === other) shifted.position else other.position
                val offsetX = start.x - otherCenter.x
                val offsetY = start.y - otherCenter.y
                val otherShape = if (buffered) other.definition.contactBufferCollision else other.definition.movementCollision
                val otherReach = boundingRadius(otherShape)
                val reach = ownReach + otherReach
                if (abs(offsetX) <= reach + sweepX && abs(offsetY) <= reach + sweepY &&
                    (!hasIgnored || other.unitId !in ignoredIds) &&
                    layer(other) == layer && (included == null || included(other))
                ) {
                    val limit = if (ownShape is MovementCollisionShape.Circle && otherShape is MovementCollisionShape.Circle) {
                        if (offsetX * driftX + offsetY * driftY >= 0.0) 1.0 else {
                            val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
                            sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (ownReach + otherReach - rounding).coerceAtLeast(0.0), 1.0)
                        }
                    } else {
                        val reachSq = reach * reach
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
                                is MovementCollisionShape.Circle -> { otherAx = 1.0; otherAy = 0.0; otherHs = 0.0; otherCapR = otherShape.radius }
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
                    }
                    if (limit < 1.0) {
                        val current = bestSingle
                        if (current == null || limit < fraction ||
                            (limit == fraction && other.updateKey < current.blocker.updateKey)
                        ) {
                            fraction = limit
                            bestSingle = Contact(limit, other)
                        }
                    }
                }
            }
            false
        }
        if (shiftedUnit != null && !sawShifted && shiftedUnit !== unit && !shiftedUnit.factoryExitPhasing &&
            (!hasIgnored || shiftedUnit.unitId !in ignoredIds) &&
            layer(shiftedUnit) == layer && (included == null || included(shiftedUnit))
        ) {
            val otherCenter = shifted.position
            val offsetX = start.x - otherCenter.x
            val offsetY = start.y - otherCenter.y
            val otherShape = if (buffered) shiftedUnit.definition.contactBufferCollision else shiftedUnit.definition.movementCollision
            val otherReach = boundingRadius(otherShape)
            val reach = ownReach + otherReach
            if (abs(offsetX) <= reach + sweepX && abs(offsetY) <= reach + sweepY) {
                val limit = if (ownShape is MovementCollisionShape.Circle && otherShape is MovementCollisionShape.Circle) {
                    if (offsetX * driftX + offsetY * driftY >= 0.0) 1.0 else {
                        val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
                        sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (ownReach + otherReach - rounding).coerceAtLeast(0.0), 1.0)
                    }
                } else {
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
                        is MovementCollisionShape.Circle -> { otherAx = 1.0; otherAy = 0.0; otherHs = 0.0; otherCapR = otherShape.radius }
                        is MovementCollisionShape.Rectangle -> {
                            otherAx = CapsuleGeometry.spineAxisX(otherShape, shiftedUnit.heading)
                            otherAy = CapsuleGeometry.spineAxisY(otherShape, shiftedUnit.heading)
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
                    val current = bestSingle
                    if (current == null || limit < fraction ||
                        (limit == fraction && shiftedUnit.updateKey < current.blocker.updateKey)
                    ) {
                        bestSingle = Contact(limit, shiftedUnit)
                    }
                }
            }
        }
        return bestSingle
    }

    private fun translationContacts(unit: MutableUnit, requested: Position, spatialIndex: WorldSpatialIndex,
                                    shifted: Adjustment? = null, ignoredIds: Set<String> = emptySet(),
                                    buffered: Boolean = false, included: ((MutableUnit) -> Boolean)? = null,
                                    simultaneous: Boolean = false): List<Contact> {
        if (!simultaneous) {
            val single = translationContact(unit, requested, spatialIndex, shifted, ignoredIds, buffered, included)
            return if (single != null) listOf(single) else emptyList()
        }
        val start = unit.position
        if (start == requested || unit.factoryExitPhasing) return emptyList()
        val layer = layer(unit) ?: return emptyList()
        val ownShape = if (buffered) unit.definition.contactBufferCollision else unit.definition.movementCollision
        val ownReach = boundingRadius(ownShape)
        val driftX = requested.x - start.x
        val driftY = requested.y - start.y
        val driftLenSq = driftX * driftX + driftY * driftY
        var ownInit = false
        var ownAx = 1.0
        var ownAy = 0.0
        var ownHs = 0.0
        var ownCapR = ownReach
        val sweepX = abs(driftX)
        val sweepY = abs(driftY)
        val length = hypot(driftX, driftY)
        var fraction = 1.0
        var contacts: ArrayList<Contact>? = null
        val minX = minOf(start.x, requested.x) - ownReach
        val maxX = maxOf(start.x, requested.x) + ownReach
        val minY = minOf(start.y, requested.y) - ownReach
        val maxY = maxOf(start.y, requested.y) + ownReach
        val shiftedUnit = shifted?.unit
        var sawShifted = false
        val hasIgnored = ignoredIds.isNotEmpty()
        spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(layer),
            minX, maxX, minY, maxY,
            useBufferRadius = buffered,
        ) { other ->
            if (unit !== other && !other.factoryExitPhasing) {
                if (other === shiftedUnit) sawShifted = true
                val otherCenter = if (shiftedUnit === other) shifted.position else other.position
                val offsetX = start.x - otherCenter.x
                val offsetY = start.y - otherCenter.y
                val otherShape = if (buffered) other.definition.contactBufferCollision else other.definition.movementCollision
                val otherReach = boundingRadius(otherShape)
                val reach = ownReach + otherReach
                if (abs(offsetX) <= reach + sweepX && abs(offsetY) <= reach + sweepY &&
                    (!hasIgnored || other.unitId !in ignoredIds) &&
                    layer(other) == layer && (included == null || included(other))
                ) {
                    val limit = if (ownShape is MovementCollisionShape.Circle && otherShape is MovementCollisionShape.Circle) {
                        if (offsetX * driftX + offsetY * driftY >= 0.0) 1.0 else {
                            val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
                            sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (ownReach + otherReach - rounding).coerceAtLeast(0.0), 1.0)
                        }
                    } else {
                        val reachSq = reach * reach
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
                                is MovementCollisionShape.Circle -> { otherAx = 1.0; otherAy = 0.0; otherHs = 0.0; otherCapR = otherShape.radius }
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
                    }
                    if (limit < 1.0) {
                        val list = contacts ?: ArrayList<Contact>(4).also { contacts = it }
                        val tol = positionRoundoff(start, otherCenter)
                        if (list.isEmpty()) {
                            fraction = limit
                            list.add(Contact(limit, other))
                        } else if (limit < fraction) {
                            fraction = limit
                            var wi = 0
                            for (ri in 0 until list.size) {
                                val existing = list[ri]
                                val c = if (shiftedUnit === existing.blocker) shifted.position else existing.blocker.position
                                if ((existing.fraction - fraction) * length <= positionRoundoff(start, c)) {
                                    list[wi++] = existing
                                }
                            }
                            while (list.size > wi) list.removeAt(list.size - 1)
                            list.add(Contact(limit, other))
                        } else if ((limit - fraction) * length <= tol) {
                            list.add(Contact(limit, other))
                        }
                    }
                }
            }
            false
        }
        if (shiftedUnit != null && !sawShifted && shiftedUnit !== unit && !shiftedUnit.factoryExitPhasing &&
            (!hasIgnored || shiftedUnit.unitId !in ignoredIds) &&
            layer(shiftedUnit) == layer && (included == null || included(shiftedUnit))
        ) {
            val otherCenter = shifted.position
            val offsetX = start.x - otherCenter.x
            val offsetY = start.y - otherCenter.y
            val otherShape = if (buffered) shiftedUnit.definition.contactBufferCollision else shiftedUnit.definition.movementCollision
            val otherReach = boundingRadius(otherShape)
            val reach = ownReach + otherReach
            if (abs(offsetX) <= reach + sweepX && abs(offsetY) <= reach + sweepY) {
                val limit = if (ownShape is MovementCollisionShape.Circle && otherShape is MovementCollisionShape.Circle) {
                    if (offsetX * driftX + offsetY * driftY >= 0.0) 1.0 else {
                        val rounding = 4.0 * Math.ulp(maxOf(ownReach, otherReach))
                        sweepDiskEntryPrim(offsetX, offsetY, driftX, driftY, (ownReach + otherReach - rounding).coerceAtLeast(0.0), 1.0)
                    }
                } else {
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
                        is MovementCollisionShape.Circle -> { otherAx = 1.0; otherAy = 0.0; otherHs = 0.0; otherCapR = otherShape.radius }
                        is MovementCollisionShape.Rectangle -> {
                            otherAx = CapsuleGeometry.spineAxisX(otherShape, shiftedUnit.heading)
                            otherAy = CapsuleGeometry.spineAxisY(otherShape, shiftedUnit.heading)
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
                    val list = contacts ?: ArrayList<Contact>(4).also { contacts = it }
                    val tol = positionRoundoff(start, otherCenter)
                    if (list.isEmpty()) {
                        fraction = limit
                        list.add(Contact(limit, shiftedUnit))
                    } else if (limit < fraction) {
                        fraction = limit
                        var wi = 0
                        for (ri in 0 until list.size) {
                            val existing = list[ri]
                            val c = if (shiftedUnit === existing.blocker) shifted.position else existing.blocker.position
                            if ((existing.fraction - fraction) * length <= positionRoundoff(start, c)) {
                                list[wi++] = existing
                            }
                        }
                        while (list.size > wi) list.removeAt(list.size - 1)
                        list.add(Contact(limit, shiftedUnit))
                    } else if ((limit - fraction) * length <= tol) {
                        list.add(Contact(limit, shiftedUnit))
                    }
                }
            }
        }
        val list = contacts ?: return emptyList()
        // Order-independent final tie filter against global minimum fraction.
        if (list.size > 1) {
            var wi = 0
            for (ri in 0 until list.size) {
                val existing = list[ri]
                val c = if (shiftedUnit === existing.blocker) shifted.position else existing.blocker.position
                if ((existing.fraction - fraction) * length <= positionRoundoff(start, c)) {
                    list[wi++] = existing
                }
            }
            while (list.size > wi) list.removeAt(list.size - 1)
            if (list.size > 1) list.sortBy { it.blocker.updateKey }
        }
        return list
    }

    private fun clearsTerrain(unit: MutableUnit, shape: MovementCollisionShape, body: Body, target: Position,
                              map: MapDefinition, terrain: MovementType, ordinaryGrid: HullTerrainGrid,
                              ground: MapDefinition, units: Map<String, MutableUnit>): Boolean {
        // A paid birth can still overlap its producer after Stop or under factory congestion;
        // pressure may relieve that overlap while keeping underlying hard terrain and other buildings solid.
        val producerCells = unit.productionOrigin?.let { origin ->
            val producer = units[origin.producerId]
            if (producer?.alive != true ||
                producer.definition.building == null ||
                producer.definition.production == null ||
                !BuildingOverlapEscape.overlapsProducerFootprint(ground, null, unit, producer)
            ) {
                emptySet()
            } else {
                BuildingOverlapEscape.departingProducerFootprintCells(
                    map = ground,
                    unit = unit,
                    producer = producer,
                    next = target,
                    shape = shape,
                    requireExitOrderForSea = false,
                )
            }
        }.orEmpty()
        val grid = checkNotNull(BuildingOverlapEscape.leavingGrid(map, ground, terrain, producerCells, ordinaryGrid))
        if (shape is MovementCollisionShape.Circle && shape.radius > 0.0) {
            val r = shape.radius
            val sx = unit.position.x; val sy = unit.position.y
            val tx = target.x; val ty = target.y
            if (!MapBounds.contains(grid.width, grid.height, unit.position, r) ||
                !MapBounds.contains(grid.width, grid.height, target, r)
            ) return false
            // Zero-allocation open-field fast path: if no blocked tile intersects the swept AABB,
            // both the continuous circle sweep and endpoint overlap check are guaranteed clear.
            val hasAnyObstacle = grid.anyBlockedPrim(
                minOf(sx, tx) - r, maxOf(sx, tx) + r,
                minOf(sy, ty) - r, maxOf(sy, ty) + r,
            ) { _, _ -> true }
            if (!hasAnyObstacle) return true
            return CircularTerrain(r).resolve(grid, unit.position, target) == target &&
                !overlapsTerrain(body, target, grid)
        }
        if (shape is MovementCollisionShape.Rectangle) {
            val ax = CapsuleGeometry.spineAxisX(shape, unit.heading)
            val ay = CapsuleGeometry.spineAxisY(shape, unit.heading)
            val extentX = shape.halfSegment * abs(ax) + shape.capRadius
            val extentY = shape.halfSegment * abs(ay) + shape.capRadius
            val sx = unit.position.x; val sy = unit.position.y
            val tx = target.x; val ty = target.y
            if (sx - extentX < 0.0 || sx + extentX > grid.width || sy - extentY < 0.0 || sy + extentY > grid.height ||
                tx - extentX < 0.0 || tx + extentX > grid.width || ty - extentY < 0.0 || ty + extentY > grid.height
            ) return false
            val hasAnyObstacle = grid.anyBlockedPrim(
                minOf(sx, tx) - extentX, maxOf(sx, tx) + extentX,
                minOf(sy, ty) - extentY, maxOf(sy, ty) + extentY,
            ) { _, _ -> true }
            if (!hasAnyObstacle) return true
            return RectangularTerrain(shape, unit.heading).canReach(grid, unit.position, target) &&
                !overlapsTerrain(body, target, grid)
        }
        val traversed = MapBounds.contains(grid.width, grid.height, target, 0.0) &&
            TerrainMotion.resolve(map, unit.position, target, movementType = terrain) == target
        return traversed && !overlapsTerrain(body, target, grid)
    }

    fun withinSweptBounds(unit: MutableUnit, start: Position, end: Position, other: MutableUnit, pose: Position = other.position): Boolean {
        val radius = unit.definition.movementCollision.boundingRadius + other.definition.movementCollision.boundingRadius
        val dx = end.x - start.x
        val dy = end.y - start.y
        val x = pose.x - start.x
        val y = pose.y - start.y
        val lengthSquared = dx * dx + dy * dy
        val fraction = if (lengthSquared == 0.0) 0.0 else ((x * dx + y * dy) / lengthSquared).coerceIn(0.0, 1.0)
        return hypot(x - fraction * dx, y - fraction * dy) <= Math.nextUp(radius)
    }

    fun routeAround(unit: MutableUnit, occupants: List<MutableUnit>): RouteOccupancy? {
        val contactLayer = layer(unit) ?: return null
        return routeAroundLayer(unit, occupants.filter { layer(it) == contactLayer })
    }

    fun routeAroundLayer(unit: MutableUnit, obstacles: List<MutableUnit>): RouteOccupancy? {
        if (obstacles.isEmpty()) return null
        val shape = unit.definition.movementCollision
        val shapeReach = boundingRadius(shape)
        val n = obstacles.size
        val obsX = DoubleArray(n)
        val obsY = DoubleArray(n)
        val obsReach = DoubleArray(n)
        val obsShapes = arrayOfNulls<MovementCollisionShape>(n)
        val obsHeadings = DoubleArray(n)
        val obsBodies = arrayOfNulls<Body>(n)
        for (i in 0 until n) {
            val o = obstacles[i]
            val s = o.definition.movementCollision
            obsX[i] = o.position.x
            obsY[i] = o.position.y
            obsReach[i] = boundingRadius(s)
            obsShapes[i] = s
            obsHeadings[i] = o.heading
        }
        return object : RouteOccupancy {
          override val nearestBoundaryCount: Int get() = if (shape is MovementCollisionShape.Circle) n else 0
          override fun nearestBoundary(index: Int, target: Position): Position? {
            val moving = shape as? MovementCollisionShape.Circle ?: return null
            val circle = obsShapes[index] as? MovementCollisionShape.Circle ?: return null
            val ox = obsX[index]
            val oy = obsY[index]
            val dx = target.x - ox
            val dy = target.y - oy
            val length = hypot(dx, dy)
            if (length == 0.0) return null
            // Stay outside the hard Minkowski boundary under binary64 rounding.
            var reach = moving.radius + circle.radius
            repeat(8) { reach = Math.nextUp(reach) }
            return Position(ox + dx * reach / length, oy + dy * reach / length)
          }
          override fun allows(start: Position, target: Position, fromHeading: Double, toHeading: Double): Boolean {
            val before = fromHeading
            val after = toHeading
            val sx = start.x
            val sy = start.y
            val tx = target.x
            val ty = target.y
            val minX = minOf(sx, tx) - shapeReach
            val maxX = maxOf(sx, tx) + shapeReach
            val minY = minOf(sy, ty) - shapeReach
            val maxY = maxOf(sy, ty) + shapeReach
            val driftX = tx - sx
            val driftY = ty - sy
            var movingBody: Body? = null
            var driftPos: Position? = null
            for (i in 0 until n) {
                val r = obsReach[i]
                val ox = obsX[i]
                val oy = obsY[i]
                // Exact swept+rotation AABB cull: shapeReach is the circumscribed disk of `shape` at any heading.
                if (ox + r < minX || ox - r > maxX || oy + r < minY || oy - r > maxY) continue
                val fixedShape = checkNotNull(obsShapes[i])
                val offset = Position(sx - ox, sy - oy)
                if (shape is MovementCollisionShape.Rectangle && before != after) {
                    val heading = when (fixedShape) {
                        is MovementCollisionShape.Circle -> RectangularTurn.againstCircle(
                            shape, fixedShape.radius,
                            Position(ox - sx, oy - sy), before, after,
                        )
                        is MovementCollisionShape.Rectangle -> RectangularTurn.againstRectangle(
                            shape, fixedShape,
                            offset, obsHeadings[i], before, after,
                        )
                    }
                    if (heading != after) return false
                }
                val moving = movingBody ?: Body(shape, after).also { movingBody = it }
                val fixedBody = obsBodies[i] ?: Body(fixedShape, obsHeadings[i]).also { obsBodies[i] = it }
                if (driftX == 0.0 && driftY == 0.0) {
                    if (moving.overlaps(fixedBody, offset)) return false
                } else {
                    val d = driftPos ?: Position(driftX, driftY).also { driftPos = it }
                    if (moving.entry(fixedBody, offset, d, 1.0) != 1.0) return false
                }
            }
            return true
          }
        }
    }

    fun canChangeHeight(unit: MutableUnit, requested: Double, spatialIndex: WorldSpatialIndex,
                        map: MapDefinition, buildings: DynamicBuildingGrid?): Boolean {
        val current = layer(unit)
        val target = layer(unit, requested)
        if (current == target) return true
        val pose = unit.position
        val body = Body(unit.definition.movementCollision, unit.heading)
        // A large step between air and submerged depth still needs clearance at the surface.
        val crossesSurface = current == null && target == ContactLayer.SUBMERGED || target == null && current == ContactLayer.SUBMERGED
        if (target == null && !crossesSurface) return true
        val candidates = ArrayList<MutableUnit>()
        if (target != null) {
            candidates.addAll(spatialIndex.queryBounds(
                SpatialLayer.fromContact(target),
                pose.x - body.reach, pose.x + body.reach,
                pose.y - body.reach, pose.y + body.reach,
            ))
        }
        if (crossesSurface && target != ContactLayer.SURFACE) {
            candidates.addAll(spatialIndex.queryBounds(
                SpatialLayer.SURFACE,
                pose.x - body.reach, pose.x + body.reach,
                pose.y - body.reach, pose.y + body.reach,
            ))
        }
        return canChangeHeight(unit, requested, candidates, map, buildings)
    }

    fun canChangeHeight(unit: MutableUnit, requested: Double, units: Collection<MutableUnit>,
                        map: MapDefinition, buildings: DynamicBuildingGrid?): Boolean {
        val current = layer(unit)
        val target = layer(unit, requested)
        if (current == target) return true
        val pose = unit.position
        val body = Body(unit.definition.movementCollision, unit.heading)
        // A large step between air and submerged depth still needs clearance at the surface.
        val crossesSurface = current == null && target == ContactLayer.SUBMERGED || target == null && current == ContactLayer.SUBMERGED
        if (target == null && !crossesSurface) return true
        for (other in units) {
            if (other === unit) continue
            val otherLayer = layer(other) ?: continue
            if (otherLayer != target && !(crossesSurface && otherLayer == ContactLayer.SURFACE)) continue
            val offset = subtract(pose, other.position)
            val shape = other.definition.movementCollision
            val reach = body.reach + boundingRadius(shape)
            if (abs(offset.x) > reach || abs(offset.y) > reach) continue
            if (body.overlaps(Body(shape, other.heading), offset)) return false
        }
        val buildingCells = buildings?.cells.orEmpty()
        if (current != null && (target != ContactLayer.SURFACE || buildingCells.isEmpty())) return true
        val movement = if (unit.amphibiousState == null) MovementType.LAND else MovementType.WATER
        val grid = HullTerrainGrid.authoritative(buildings?.collisionMap ?: map, movement)
        return !overlapsTerrain(body, pose, grid) { x, y -> current == null || (x to y) in buildingCells }
    }

    private fun overlapsTerrain(body: Body, center: Position, grid: HullTerrainGrid,
                                includeCell: ((Int, Int) -> Boolean)? = null): Boolean {
        val tw = grid.tileWidth.toDouble()
        val th = grid.tileHeight.toDouble()
        val shape = body.shape
        if (shape is MovementCollisionShape.Rectangle) {
            val scale = maxOf(grid.width, grid.height, body.reach)
            val ax = body.spineAx
            val ay = body.spineAy
            val hs = body.spineHs
            val capR = body.spineCapR
            val boundR = body.reach
            return grid.anyBlockedPrim(center.x - boundR, center.x + boundR, center.y - boundR, center.y + boundR) { x, y ->
                if (includeCell != null && !includeCell(x, y)) return@anyBlockedPrim false
                val left = x * tw
                val top = y * th
                CapsuleGeometry.overlapsCapsuleAxisAlignedRectPrim(
                    ax, ay, hs, capR, boundR, center.x, center.y, left, left + tw, top, top + th, scale,
                )
            }
        }
        return grid.anyBlockedPrim(center.x - body.reach, center.x + body.reach, center.y - body.reach, center.y + body.reach) { x, y ->
            if (includeCell != null && !includeCell(x, y)) return@anyBlockedPrim false
            val left = x * tw
            val top = y * th
            CapsuleGeometry.overlapsAxisAlignedRect(shape, center, body.heading, left, left + tw, top, top + th, 0.0)
        }
    }

    fun boundingRadius(shape: MovementCollisionShape): Double = shape.boundingRadius

    private class Body(val shape: MovementCollisionShape, val heading: Double) {
        val reach = boundingRadius(shape)
        val spineAx: Double
        val spineAy: Double
        val spineHs: Double
        val spineCapR: Double

        init {
            when (shape) {
                is MovementCollisionShape.Circle -> {
                    spineAx = 1.0; spineAy = 0.0; spineHs = 0.0; spineCapR = shape.radius
                }
                is MovementCollisionShape.Rectangle -> {
                    spineAx = CapsuleGeometry.spineAxisX(shape, heading)
                    spineAy = CapsuleGeometry.spineAxisY(shape, heading)
                    spineHs = shape.halfSegment
                    spineCapR = shape.capRadius
                }
            }
        }

        fun entry(other: Body, offset: Position, drift: Position, limit: Double): Double =
            entryPrim(other, offset.x, offset.y, drift.x, drift.y, limit)

        fun entryPrim(other: Body, ox: Double, oy: Double, dx: Double, dy: Double, limit: Double): Double {
            val rounding = 4.0 * Math.ulp(maxOf(reach, other.reach))
            if (shape is MovementCollisionShape.Circle && other.shape is MovementCollisionShape.Circle) {
                if (ox * dx + oy * dy >= 0.0) return limit
                return sweepDiskEntryPrim(ox, oy, dx, dy, (reach + other.reach - rounding).coerceAtLeast(0.0), limit)
            }
            return CapsuleGeometry.sweepEntryPrim(
                ox, oy, dx, dy,
                spineAx, spineAy, spineHs, spineCapR,
                other.spineAx, other.spineAy, other.spineHs, other.spineCapR,
                rounding, limit,
            )
        }

        fun overlaps(other: Body, offset: Position): Boolean {
            return clearancePrim(other, offset.x, offset.y) < -4.0 * Math.ulp(maxOf(reach, other.reach))
        }

        fun clearance(other: Body, offset: Position): Double =
            clearancePrim(other, offset.x, offset.y)

        fun clearancePrim(other: Body, ox: Double, oy: Double): Double =
            if (shape is MovementCollisionShape.Circle && other.shape is MovementCollisionShape.Circle) {
                hypot(ox, oy) - (reach + other.reach)
            } else {
                CapsuleGeometry.clearancePrim(
                    ox, oy,
                    spineAx, spineAy, spineHs, spineCapR,
                    other.spineAx, other.spineAy, other.spineHs, other.spineCapR,
                )
            }

        fun radiusAlong(axis: Position): Double = when (shape) {
            is MovementCollisionShape.Circle -> shape.radius
            is MovementCollisionShape.Rectangle -> abs(axis.x * spineAx + axis.y * spineAy) * spineHs + spineCapR
        }
    }

    /** Exact zero-allocation equivalent of `roundRectangleEntry(start, drift, radius, 0, 0, 0, 0, limit)` for disk-disk sweeps. */
    private fun sweepDiskEntryPrim(
        sx: Double,
        sy: Double,
        dx: Double,
        dy: Double,
        radius: Double,
        limit: Double,
    ): Double {
        val length = hypot(dx, dy)
        if (length == 0.0) return limit
        val vx = dx / length
        val vy = dy / length
        // Matches CircularTerrain.separatesFrom(start, vx, vy, radius, 0, 0, 0, 0)
        if (sx * sx + sy * sy < radius * radius && (sx * vx + sy * vy) >= 0.0) return limit
        if (radius == 0.0) return limit
        val toX = -sx
        val toY = -sy
        val perpendicular = abs(toX * vy - toY * vx)
        if (perpendicular >= radius) return limit
        val parallel = toX * vx + toY * vy
        val spread = kotlin.math.sqrt((radius - perpendicular) * (radius + perpendicular))
        if (parallel + spread <= 0.0) return limit
        return minOf(limit, (parallel - spread).coerceAtLeast(0.0) / length)
    }

    private fun dot(a: Position, b: Position) = a.x * b.x + a.y * b.y
    private fun subtract(a: Position, b: Position) = Position(a.x - b.x, a.y - b.y)
    private fun negate(point: Position) = Position(-point.x, -point.y)
}

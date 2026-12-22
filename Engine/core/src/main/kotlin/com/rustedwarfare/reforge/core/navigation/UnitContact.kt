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
    internal const val PROVISIONAL_PUSH_MASS_RATIO = 8.0
    // Canonical near-target relaxation radius (sqrt(1681.0) in UnitMovementOrchestrator).
    internal const val INDEPENDENT_TERMINAL_DOCK_RADIUS = 41.0

    fun canPushMass(pusher: MutableUnit, blocker: MutableUnit): Boolean {
        val moving = positiveMass(pusher) ?: return false
        val fixed = positiveMass(blocker) ?: return false
        return fixed / moving <= PROVISIONAL_PUSH_MASS_RATIO
    }
    internal const val MAX_PUSH_DEPTH = 8
    internal val NEVER_SEPARATING_BIRTH: (MutableUnit) -> Boolean = { false }
    internal val ALWAYS_ADJUSTED_SLOTS: (MutableUnit, MapDefinition, Position) -> Boolean = { _, _, _ -> true }
    internal val NEVER_MOVE_PENDING: (String) -> Boolean = { false }

    internal data class Contact(val fraction: Double, val blocker: MutableUnit)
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
        val dx = at.x - other.x
        val dy = at.y - other.y
        val reach = boundingRadius(first) + boundingRadius(second)
        if (abs(dx) > reach || abs(dy) > reach) return false
        val scale = maxOf(abs(at.x), abs(at.y), abs(other.x), abs(other.y), boundingRadius(first), boundingRadius(second))
        return Body(first, heading).clearancePrim(Body(second, otherHeading), dx, dy) < -4.0 * Math.ulp(scale)
    }

    fun poseClearance(first: MovementCollisionShape, at: Position, heading: Double,
                      second: MovementCollisionShape, other: Position, otherHeading: Double): Double =
        Body(first, heading).clearancePrim(Body(second, otherHeading), at.x - other.x, at.y - other.y)

    fun separatesExistingOverlap(first: MovementCollisionShape, at: Position, heading: Double, next: Position,
                                 second: MovementCollisionShape, other: Position, otherHeading: Double): Boolean {
        val body = Body(first, heading)
        val fixed = Body(second, otherHeading)
        val offset = subtract(at, other)
        return body.overlaps(fixed, offset) && body.entry(fixed, offset, subtract(next, at), 1.0) == 1.0
    }

    fun poseFits(shape: MovementCollisionShape, at: Position, heading: Double, map: HullTerrainGrid): Boolean =
        poseFitsAt(shape, at.x, at.y, heading, map)

    fun poseFitsAt(shape: MovementCollisionShape, px: Double, py: Double, heading: Double, map: HullTerrainGrid): Boolean {
        if (shape is MovementCollisionShape.Circle) {
            val r = shape.radius
            if (!MapBounds.contains(map.width, map.height, px, py, r)) return false
            val tw = map.tileWidth.toDouble()
            val th = map.tileHeight.toDouble()
            val c0 = kotlin.math.floor((px - r) / tw).toInt().coerceIn(0, map.columns - 1)
            val c1 = kotlin.math.floor((px + r) / tw).toInt().coerceIn(0, map.columns - 1)
            val r0 = kotlin.math.floor((py - r) / th).toInt().coerceIn(0, map.rows - 1)
            val r1 = kotlin.math.floor((py + r) / th).toInt().coerceIn(0, map.rows - 1)
            val cellReach = hypot(tw * 0.5, th * 0.5)
            val tol = 4.0 * Math.ulp(maxOf(r, cellReach))
            val effR = r - tol
            if (effR <= 0.0) return true
            val effRSq = effR * effR
            for (row in r0..r1) {
                val top = row * th
                val bottom = top + th
                val cy = py.coerceIn(top, bottom)
                val dy = py - cy
                val dySq = dy * dy
                for (col in c0..c1) {
                    if (!map.isCellBlocked(col, row)) continue
                    val left = col * tw
                    val cx = px.coerceIn(left, left + tw)
                    val dx = px - cx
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
        if (px < extX || px > map.width - extX ||
            py < extY || py > map.height - extY
        ) return false
        // Preserve the bit-mask range shortcut before visiting individual cells.
        val minX = px - boundR
        val maxX = px + boundR
        val minY = py - boundR
        val maxY = py + boundR
        if (map.isBoxClearByRings(px, py, minX, maxX, minY, maxY)) return true
        if (!map.anyBlockedPrim(minX, maxX, minY, maxY) { _, _ -> true }) return true
        val tw = map.tileWidth.toDouble()
        val th = map.tileHeight.toDouble()
        val scale = maxOf(map.width, map.height, boundR)
        val c0 = kotlin.math.floor(minX / tw).toInt().coerceIn(0, map.columns - 1)
        val c1 = kotlin.math.floor(maxX / tw).toInt().coerceIn(0, map.columns - 1)
        val r0 = kotlin.math.floor(minY / th).toInt().coerceIn(0, map.rows - 1)
        val r1 = kotlin.math.floor(maxY / th).toInt().coerceIn(0, map.rows - 1)
        for (row in r0..r1) for (col in c0..c1) {
            if (!map.isCellBlocked(col, row)) continue
            val left = col * tw
            val top = row * th
            if (CapsuleGeometry.overlapsCapsuleAxisAlignedRectPrim(
                    ax, ay, hs, capR, boundR, px, py, left, left + tw, top, top + th, scale,
                )) return false
        }
        return true
    }

    /** True while [unit] is phasing AND its center still lies inside a live building footprint. */
    internal fun exemptsSingleUnitFactoryPhasing(unit: MutableUnit): Boolean =
        unit.factoryExitPhasing && unit.phasingCenterInBuilding

    /**
     * Symmetric unit-vs-unit factory-exit phasing collision exemption (`ADR-006` / `ENG-P029-002` `Q1-C`):
     * - Exempts pairs where either unit is phasing with its center still inside a live building footprint,
     *   or both share the same parent factory, or involve a non-factory/enemy/hold/unpushable doorway blocker;
     * - Restores normal rigid-core contact for cross-factory friendly units whose centers have both exited
     *   into the doorway apron and whose rigid cores are not already overlapping (one-way separation ratchet).
     */
    internal fun exemptsPairForFactoryPhasing(
        a: MutableUnit,
        b: MutableUnit,
        forceStrict: Boolean = false,
        aPos: Position = a.position,
        bPos: Position = b.position,
    ): Boolean {
        if (!a.factoryExitPhasing && !b.factoryExitPhasing) return false
        if ((a.factoryExitPhasing && a.phasingCenterInBuilding) ||
            (b.factoryExitPhasing && b.phasingCenterInBuilding)
        ) return true
        val sameSide = a.ownerPlayerId == b.ownerPlayerId ||
            (a.ownerTeamId != null && a.ownerTeamId == b.ownerTeamId)
        val aFriendlyOnly = a.factoryExitPhasing && a.phasingFriendlyClearance
        val bFriendlyOnly = b.factoryExitPhasing && b.phasingFriendlyClearance
        val aInBuildingPhasing = a.factoryExitPhasing && !a.phasingFriendlyClearance
        val bInBuildingPhasing = b.factoryExitPhasing && !b.phasingFriendlyClearance
        if (!aInBuildingPhasing && !bInBuildingPhasing && (aFriendlyOnly || bFriendlyOnly)) {
            if (!sameSide) return false
            val aExiting = aFriendlyOnly && a.moveTarget != null &&
                a.originMoveId?.startsWith("production-exit:") == true &&
                b.moveTarget == null
            val bExiting = bFriendlyOnly && b.moveTarget != null &&
                b.originMoveId?.startsWith("production-exit:") == true &&
                a.moveTarget == null
            if (aExiting || bExiting) return true
            val coreA = a.definition.pairHardCoreShape(b.definition, forceStrict)
            val coreB = b.definition.pairHardCoreShape(a.definition, forceStrict)
            return posesOverlap(coreA, aPos, a.heading, coreB, bPos, b.heading)
        }
        // A no-rally fan unit still overlapping its factory footprint on initial production-exit may
        // glide past a parked same-team friendly doorway blocker (even from an adjacent factory)
        // so it can clear the building instead of freezing inside the doorway.
        if (sameSide && (
                (aInBuildingPhasing && a.moveTarget != null &&
                    a.originMoveId?.startsWith("production-exit:") == true &&
                    a.landingMember?.group?.noParkingCorridor != null && b.moveTarget == null) ||
                    (bInBuildingPhasing && b.moveTarget != null &&
                        b.originMoveId?.startsWith("production-exit:") == true &&
                        b.landingMember?.group?.noParkingCorridor != null && a.moveTarget == null)
                )
        ) {
            return true
        }
        val prodA = a.productionOrigin?.producerId
        val prodB = b.productionOrigin?.producerId
        if (prodA == null || prodB == null || prodA == prodB) return true
        if (!sameSide ||
            a.holdPosition || b.holdPosition ||
            a.exhibitionHoldPosition || b.exhibitionHoldPosition ||
            a.immortalTarget || b.immortalTarget
        ) return true
        if (!canPushMass(a, b) || !canPushMass(b, a)) return true
        val coreA = a.definition.pairHardCoreShape(b.definition, forceStrict)
        val coreB = b.definition.pairHardCoreShape(a.definition, forceStrict)
        return posesOverlap(coreA, aPos, a.heading, coreB, bPos, b.heading)
    }

    fun inContact(unit: MutableUnit, other: MutableUnit, forceStrict: Boolean = false): Boolean {
        if (exemptsPairForFactoryPhasing(unit, other, forceStrict)) return false
        val layer = layer(unit) ?: return false
        if (layer(other) != layer) return false
        val a = Body(unit.definition.pairHardCoreShape(other.definition, forceStrict), unit.heading)
        val b = Body(other.definition.pairHardCoreShape(unit.definition, forceStrict), other.heading)
        val roundoff = 4.0 * Math.ulp(maxOf(abs(unit.position.x), abs(unit.position.y),
            abs(other.position.x), abs(other.position.y), a.reach, b.reach))
        return a.clearance(b, subtract(unit.position, other.position)) <= roundoff
    }

    /** Full 100% physical-hull contact predicate used by transport boarding interactions. */
    fun inHullContact(unit: MutableUnit, other: MutableUnit): Boolean {
        if (exemptsPairForFactoryPhasing(unit, other, forceStrict = true)) return false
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
        if (from == requested || exemptsSingleUnitFactoryPhasing(unit)) return requested
        val layer = layer(unit) ?: return requested
        val radius = boundingRadius(shape)
        val sLayer = SpatialLayer.fromContact(layer)
        // Zero-allocation fast path for circular hard-core capsules (e.g. regular naval/land craft):
        // pairHardCoreShape degrades to a Rectangle ONLY against a strictExteriorWall carrier or in
        // STRICT_HARD_HULL mode; if no strict carrier lies in the local bounds, turning cannot hit any unit.
        if (!spatialIndex.forceStrictHardHull && !unit.definition.strictExteriorWall &&
            unit.definition.hardCoreCollision is MovementCollisionShape.Circle
        ) {
            var hasStrictPeer = false
            spatialIndex.forEachInBoundsUnordered(
                sLayer,
                unit.position.x - radius, unit.position.x + radius,
                unit.position.y - radius, unit.position.y + radius,
            ) { other ->
                if (other !== unit && !exemptsPairForFactoryPhasing(unit, other) &&
                    other.definition.strictExteriorWall && layer(other) == layer
                ) {
                    hasStrictPeer = true
                    true
                } else {
                    false
                }
            }
            if (!hasStrictPeer) return requested
        }
        val candidates = spatialIndex.queryBounds(
            sLayer,
            unit.position.x - radius, unit.position.x + radius,
            unit.position.y - radius, unit.position.y + radius,
        )
        return turn(unit, shape, from, requested, candidates, forceStrict = spatialIndex.forceStrictHardHull)
    }

    fun turn(unit: MutableUnit, shape: MovementCollisionShape.Rectangle, from: Double, requested: Double,
             units: Collection<MutableUnit>, forceStrict: Boolean = false): Double {
        if (from == requested || exemptsSingleUnitFactoryPhasing(unit)) return requested
        val layer = layer(unit) ?: return requested
        var heading = requested
        for (other in units) {
            if (unit === other || exemptsPairForFactoryPhasing(unit, other, forceStrict) || layer(other) != layer) continue
            val pairOwn = unit.definition.pairHardCoreShape(other.definition, forceStrict)
            val ownRect = pairOwn as? MovementCollisionShape.Rectangle ?: continue
            val offset = subtract(other.position, unit.position)
            val otherShape = other.definition.pairHardCoreShape(unit.definition, forceStrict)
            val reach = boundingRadius(ownRect) + boundingRadius(otherShape)
            if (abs(offset.x) > reach || abs(offset.y) > reach) continue
            val limit = when (otherShape) {
                is MovementCollisionShape.Circle -> RectangularTurn.againstCircle(ownRect, otherShape.radius, offset, from, heading)
                is MovementCollisionShape.Rectangle -> RectangularTurn.againstRectangle(ownRect, otherShape, negate(offset), other.heading, from, heading)
            }
            heading = safeTurnEndpoint(ownRect, otherShape, negate(offset), other.heading, from, limit)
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
        return canAdvanceAgainstTurn(
            unit, shape, from, probe, candidates, known, movable, forceStrict = spatialIndex.forceStrictHardHull,
        )
    }

    fun canAdvanceAgainstTurn(unit: MutableUnit, shape: MovementCollisionShape.Rectangle, from: Double,
                              probe: Double, occupants: Collection<MutableUnit>, known: (MutableUnit) -> Boolean,
                              movable: (MutableUnit) -> Boolean, forceStrict: Boolean = false): Boolean {
        if (exemptsSingleUnitFactoryPhasing(unit)) return false
        var blockedByMovable = false
        for (other in occupants) {
            if (other === unit || exemptsPairForFactoryPhasing(unit, other, forceStrict) || !shareLayer(unit, other) || !known(other)) continue
            if (turn(unit, shape, from, probe, listOf(other), forceStrict) == probe) continue
            if (!movable(other) || !canPushMass(unit, other)) return false
            blockedByMovable = true
        }
        return blockedByMovable
    }

    /** Closed-form ULP backoff when a trig root lands 1-2 ULPs inside the hard world-space boundary. */
    internal fun safeTurnEndpoint(shape: MovementCollisionShape.Rectangle, other: MovementCollisionShape,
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
    ): RotationalResolution = resolveRotationalSweepAndLeverEscapeImpl(
        unit, hull, fromHeading, requestedHeading, terrainHeading, boundedHeading, legalHeading,
        allowsFluidLeverEscape, maxLeverStep, delta, map, ground, hullTerrain, spatialIndex,
        unitsById, translations, canPush, limitAttachmentTurn, limitAttachmentPos,
    )

    /** Per-step settlement in the simulation's existing motion update order. */
    class Translations(
        internal var delta: Double,
        internal var spatialIndex: WorldSpatialIndex,
        internal var isSeparatingBirth: (MutableUnit) -> Boolean = { false },
        internal var containsAdjustedSlots: (MutableUnit, MapDefinition, Position) -> Boolean = { _, _, _ -> true },
        internal var movePending: (String) -> Boolean,
    ) {
        internal fun reset(
            delta: Double,
            spatialIndex: WorldSpatialIndex,
            isSeparatingBirth: (MutableUnit) -> Boolean,
            containsAdjustedSlots: (MutableUnit, MapDefinition, Position) -> Boolean,
            movePending: (String) -> Boolean,
        ) {
            this.delta = delta
            this.spatialIndex = spatialIndex
            this.isSeparatingBirth = isSeparatingBirth
            this.containsAdjustedSlots = containsAdjustedSlots
            this.movePending = movePending
            gatheringSupport = null
            slotState.reset(spatialIndex)
        }

        internal fun clearForRecycle() {
            slotState.clearForRecycle()
            gatheringSupport = null
            isSeparatingBirth = NEVER_SEPARATING_BIRTH
            containsAdjustedSlots = ALWAYS_ADJUSTED_SLOTS
            movePending = NEVER_MOVE_PENDING
        }

        internal fun allowsAdjustedSlots(unit: MutableUnit, map: MapDefinition, pos: Position): Boolean =
            containsAdjustedSlots(unit, map, pos)

        internal val slotState = ContactSlotState(256).also { it.reset(spatialIndex) }
        internal var gatheringSupport: Map<GatheringGoal, Set<String>>? = null

        internal fun slotOf(unitId: String, createIfMissing: Boolean = true): Int =
            slotState.slotOf(unitId, spatialIndex, createIfMissing)

        internal fun startPositionOf(unit: MutableUnit): Position =
            slotState.getOrPutStartPosition(slotOf(unit.unitId, createIfMissing = true), unit.position)

        internal fun recordStartIfAbsent(unit: MutableUnit) {
            slotState.putStartPositionIfAbsent(slotOf(unit.unitId, createIfMissing = true), unit.position)
        }

        internal fun effectiveOwnLimitOf(unit: MutableUnit): Double {
            val slot = slotOf(unit.unitId, createIfMissing = false)
            if (slot < 0 || !slotState.hasPushLimit(slot)) return Double.NaN
            return maxOf(maximumTravel(unit), slotState.getPushLimit(slot))
        }

        internal fun setPushLimit(unitId: String, value: Double) {
            slotState.setPushLimit(slotOf(unitId, createIfMissing = true), value)
        }

        internal fun markSettled(unitId: String) {
            slotState.markSettled(slotOf(unitId, createIfMissing = true))
        }

        internal fun markHardLimited(unitId: String) {
            slotState.markHardLimited(slotOf(unitId, createIfMissing = true))
        }

        fun recordPlanningWait(unit: MutableUnit) {
            slotState.markPlanningWait(slotOf(unit.unitId, createIfMissing = true))
        }

        fun recordOwnMotion(unit: MutableUnit, before: Position, after: Position, turned: Boolean,
                            turnLimited: Boolean) {
            val translated = if (turned) {
                true
            } else {
                val adx = abs(after.x - before.x)
                val ady = abs(after.y - before.y)
                adx > 1e-6 || ady > 1e-6 || distance(before, after) > positionRoundoff(before, after)
            }
            if (translated || turnLimited) {
                val slot = slotOf(unit.unitId, createIfMissing = true)
                if (translated) slotState.markOwnProgress(slot)
                if (turnLimited) slotState.markHardLimited(slot)
            }
        }

        fun isSettled(unitId: String): Boolean {
            val slot = slotOf(unitId, createIfMissing = false)
            return slot >= 0 && slotState.isSettled(slot)
        }

        fun recordRotationalSweep(pusher: MutableUnit, adjustments: List<Adjustment>) {
            if (adjustments.isEmpty()) return
            recordStartIfAbsent(pusher)
            for (adj in adjustments) {
                val slot = slotOf(adj.unit.unitId, createIfMissing = true)
                slotState.putStartPositionIfAbsent(slot, adj.unit.position)
                slotState.addPushedDisplacement(slot, adj.position.x - adj.unit.position.x, adj.position.y - adj.unit.position.y)
                slotState.markSettled(slot)
                slotState.setPushLimit(slot, 0.0)
            }
        }

        fun recordPush(unit: MutableUnit, destination: Position) {
            val slot = slotOf(unit.unitId, createIfMissing = true)
            slotState.addPushedDisplacement(slot, destination.x - unit.position.x, destination.y - unit.position.y)
        }

        /** Settle after every mover so a later push cannot masquerade as this unit's own progress. */
        fun finish(units: Collection<MutableUnit>, samples: MutableList<MotionStepSample>?, occupancy: LandingOccupancy? = null) {
            occupancy?.update(units)
            for (unit in units) {
                val active = unit.moveTarget != null && unit.motionContract?.tracksHardContactLimit == true
                val nextHardTicks = if (!active) {
                    0L
                } else {
                    val slot = slotOf(unit.unitId, createIfMissing = false)
                    when {
                        slot < 0 -> 0L
                        slotState.isPlanningWait(slot) -> unit.hardContactLimitedTicks
                        slotState.isHardLimited(slot) -> unit.hardContactLimitedTicks + 1L
                        slotState.hasPushedDisplacement(slot) && !slotState.hasOwnProgress(slot) -> unit.hardContactLimitedTicks
                        else -> 0L
                    }
                }
                if (nextHardTicks != unit.hardContactLimitedTicks) {
                    unit.mutateNavHot { it.hardContactLimitedTicks = nextHardTicks }
                }
            }
            if (samples != null) {
                val byId = units.associateBy { it.unitId }
                for (index in samples.indices) {
                    val sample = samples[index]
                    val body = byId.getValue(sample.unitId)
                    val slot = slotOf(sample.unitId, createIfMissing = false)
                    val pushedDisp = if (slot >= 0) slotState.getPushedDisplacement(slot) else Position(0.0, 0.0)
                    samples[index] = sample.copy(hardContactLimitedTicks = body.hardContactLimitedTicks,
                        landingClaim = body.landingMember?.claimed, landingIngress = null,
                        landingParked = body.landingMember?.parked == true,
                        pushedDisplacement = pushedDisp)
                }
            }
        }

        fun resolve(
            unit: MutableUnit,
            requested: Position,
            map: MapDefinition,
            unitsById: Map<String, MutableUnit>,
            canPush: ((MutableUnit, MutableUnit) -> Boolean)?,
            ground: MapDefinition,
            freeBlockedTurn: Boolean = false,
        ): Translation = resolveImpl(unit, requested, map, unitsById, canPush, ground, freeBlockedTurn)

        fun maximumSpeed(unit: MutableUnit, movement: MovementProfile): Double {
            if (movement.type != MovementType.OVER_CLIFF &&
                movement.type != MovementType.OVER_CLIFF_WATER &&
                unit.definition.effectiveWaterLandSpeed == null
            ) {
                return UnitLocomotion.effectiveMaximumSpeed(unit, movement)
            }
            val slot = slotOf(unit.unitId, createIfMissing = true)
            if (slotState.hasMaxSpeed(slot)) return slotState.getMaxSpeed(slot)
            val computed = UnitLocomotion.effectiveMaximumSpeed(unit, movement)
            slotState.setMaxSpeed(slot, computed)
            return computed
        }

        internal fun maximumTravel(unit: MutableUnit): Double =
            maximumSpeed(unit, UnitLocomotion.movement(unit)) * delta
    }


    fun lastLegalPoint(start: Position, end: Position, legal: (Position) -> Boolean): Position =
        lastLegalPointImpl(start, end, legal)

    fun withinSweptBounds(unit: MutableUnit, start: Position, end: Position, other: MutableUnit, pose: Position = other.position): Boolean =
        withinSweptBoundsImpl(unit, start, end, other, pose)

    fun routeAround(unit: MutableUnit, occupants: List<MutableUnit>): RouteOccupancy? =
        routeAroundImpl(unit, occupants)

    fun routeAroundLayer(unit: MutableUnit, obstacles: List<MutableUnit>): RouteOccupancy? =
        routeAroundLayerImpl(unit, obstacles)

    fun canChangeHeight(
        unit: MutableUnit,
        requested: Double,
        spatialIndex: WorldSpatialIndex,
        map: MapDefinition,
        buildings: DynamicBuildingGrid?,
    ): Boolean = canChangeHeightImpl(unit, requested, spatialIndex, map, buildings)

    fun canChangeHeight(
        unit: MutableUnit,
        requested: Double,
        units: Collection<MutableUnit>,
        map: MapDefinition,
        buildings: DynamicBuildingGrid?,
        forceStrict: Boolean = false,
    ): Boolean = canChangeHeightImpl(unit, requested, units, map, buildings, forceStrict)

    fun boundingRadius(shape: MovementCollisionShape): Double = shape.boundingRadius

    internal class Body(val shape: MovementCollisionShape, val heading: Double) {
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

        fun overlaps(other: Body, offset: Position): Boolean = overlapsAt(other, offset.x, offset.y)

        fun overlapsAt(other: Body, x: Double, y: Double): Boolean =
            clearancePrim(other, x, y) < -4.0 * Math.ulp(maxOf(reach, other.reach))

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
    internal fun sweepDiskEntryPrim(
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

    internal fun dot(a: Position, b: Position) = a.x * b.x + a.y * b.y
    internal fun subtract(a: Position, b: Position) = Position(a.x - b.x, a.y - b.y)
    internal fun negate(point: Position) = Position(-point.x, -point.y)
}

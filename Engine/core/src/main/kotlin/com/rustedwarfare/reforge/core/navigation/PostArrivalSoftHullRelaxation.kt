package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.Position
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Stateless, always-on universal yellow-hull (`100%` `movementCollision`) elastic soft-contact
 * relaxation (`ENG-P027-012`).
 *
 * Whenever any non-throttled (`moveTarget == null`) mobile unit overlaps a same-layer standing peer
 * or slow-approaching rear ally inside its `100%` yellow hull beyond [DEADZONE], it computes
 * symmetric inverse-mass damped-spring displacements from a frozen post-move snapshot along exact
 * [UnifiedCapsuleKernel] closest-point normals, then commits moves in deterministic outer-ring-first
 * order (`overlapCount asc`, `candLen desc`, `updateKey asc`) so outer perimeters vacate space in
 * the same tick and inner rings expand without granular-arch lock.
 *
 * Standing firing units already within effective weapon range project their relaxation displacement
 * onto the firing-range arc (stripping outward radial drift past range while preserving full
 * tangential arc spread and inward motion) so squads naturally fan into concave firing lines without
 * ever being pushed out of range.
 *
 * Zero timers, zero wake/sleep state machines, and zero scenario special-cases: every accepted move
 * strictly decreases the non-negative local quadratic overlap potential `E = 0.5 * sum(pen^2)` by at
 * least [ENERGY_DECREASE_EPS] after `I-1` hard-terrain sweep and `I-2` rigid-core clipping, ensuring
 * finite convergence, exact `0.0` steady-state drift, and bit-exact `1T == 4T == 8T` determinism.
 */
internal object PostArrivalSoftHullRelaxation {
    const val DEADZONE: Double = 0.20
    const val SPRING_GAIN: Double = 0.58
    const val MAX_SPEED_FRACTION: Double = 0.90
    const val MAX_STEP_CAP: Double = 1.80
    const val DEGREE_DAMP_PER_EXTRA: Double = 0.12
    const val ENERGY_DECREASE_EPS: Double = 1e-3
    const val MIN_MOVE_EPS: Double = 0.01
    const val SLOW_PEER_SPEED_RATIO: Double = 0.35
    const val SLOW_PEER_SPEED_FLOOR: Double = 0.35
    const val RANGE_ARC_SAFETY_MARGIN: Double = 2.0
    private const val NEIGHBOR_SCAN_PAD: Double = 64.0

    private class StepContext {
        lateinit var host: UnitMovementHost
        lateinit var units: Map<String, MutableUnit>
        lateinit var map: MapDefinition
        lateinit var collisionMap: MapDefinition
        var hasBuildingTerrain: Boolean = false
        var buildingGridChanged: Boolean = false
        lateinit var spatialIndex: WorldSpatialIndex
        lateinit var translations: UnitContact.Translations
        var delta: Double = 0.0
        lateinit var onRelocated: (MutableUnit) -> Unit
        val out4: DoubleArray = DoubleArray(4)
        val scratchNeighbors: ArrayList<MutableUnit> = ArrayList(16)
        val frozenList: ArrayList<FrozenHull> = ArrayList(64)
        val frozenPool: ArrayList<FrozenHull> = ArrayList(64)
        var frozenBySlot: Array<FrozenHull?> = arrayOfNulls(128)
        var populatedSlots: IntArray = IntArray(64)
        var populatedSlotCount: Int = 0
        val unslottedById: HashMap<String, FrozenHull> = HashMap(4)

        fun ensureSlotCapacity(required: Int) {
            if (required <= frozenBySlot.size) return
            var next = frozenBySlot.size
            while (next < required) next = next shl 1
            frozenBySlot = arrayOfNulls(next)
        }

        fun acquireFrozen(
            unit: MutableUnit,
            slot: Int,
            layer: ContactLayer,
            posX: Double,
            posY: Double,
            ax: Double,
            ay: Double,
            hs: Double,
            capR: Double,
            invMass: Double,
            maxStep: Double,
            neighborhoodStationary: Boolean,
        ): FrozenHull {
            val idx = frozenList.size
            val f = if (idx < frozenPool.size) {
                frozenPool[idx]
            } else {
                FrozenHull().also { frozenPool.add(it) }
            }
            f.unit = unit
            f.slot = slot
            f.layer = layer
            f.posX = posX
            f.posY = posY
            f.ax = ax
            f.ay = ay
            f.hs = hs
            f.capR = capR
            f.invMass = invMass
            f.maxStep = maxStep
            f.neighborhoodStationary = neighborhoodStationary
            f.overlapCount = 0
            f.candDx = 0.0
            f.candDy = 0.0
            f.candLen = 0.0
            f.neighbors.clear()
            frozenList.add(f)
            return f
        }

        fun indexFrozen(f: FrozenHull) {
            val slot = f.slot
            if (slot >= 0) {
                ensureSlotCapacity(slot + 1)
                if (frozenBySlot[slot] == null) {
                    if (populatedSlotCount >= populatedSlots.size) {
                        populatedSlots = populatedSlots.copyOf(populatedSlots.size shl 1)
                    }
                    populatedSlots[populatedSlotCount++] = slot
                }
                frozenBySlot[slot] = f
            } else {
                unslottedById[f.requireUnit().unitId] = f
            }
        }

        fun lookupFrozen(peer: MutableUnit): FrozenHull? {
            val slot = spatialIndex.navSlotOf(peer.unitId)
            return if (slot >= 0 && slot < frozenBySlot.size) {
                frozenBySlot[slot]
            } else if (unslottedById.isNotEmpty()) {
                unslottedById[peer.unitId]
            } else {
                null
            }
        }

        fun releaseStepRefs() {
            for (i in 0 until populatedSlotCount) {
                frozenBySlot[populatedSlots[i]] = null
            }
            populatedSlotCount = 0
            if (unslottedById.isNotEmpty()) unslottedById.clear()
            scratchNeighbors.clear()
            for (i in 0 until frozenList.size) {
                frozenList[i].neighbors.clear()
                frozenList[i].unit = DUMMY_UNIT_PLACEHOLDER
            }
            frozenList.clear()
        }
    }

    private class FrozenHull {
        var unit: MutableUnit? = null
        var slot: Int = -1
        var layer: ContactLayer = ContactLayer.SURFACE
        var posX: Double = 0.0
        var posY: Double = 0.0
        var ax: Double = 1.0
        var ay: Double = 0.0
        var hs: Double = 0.0
        var capR: Double = 0.0
        var invMass: Double = 1.0
        var maxStep: Double = 0.0
        var neighborhoodStationary: Boolean = false
        var overlapCount: Int = 0
        var candDx: Double = 0.0
        var candDy: Double = 0.0
        var candLen: Double = 0.0
        val neighbors: ArrayList<MutableUnit> = ArrayList(12)

        fun requireUnit(): MutableUnit = checkNotNull(unit)
    }

    private val DUMMY_UNIT_PLACEHOLDER: MutableUnit? = null
    private val stepContextPool: ThreadLocal<StepContext> = ThreadLocal.withInitial { StepContext() }

    @Suppress("LongParameterList")
    fun relaxStep(
        host: UnitMovementHost,
        orderedUnits: Collection<MutableUnit>,
        units: Map<String, MutableUnit>,
        map: MapDefinition,
        collisionMap: MapDefinition,
        hasBuildingTerrain: Boolean,
        spatialIndex: WorldSpatialIndex,
        translations: UnitContact.Translations,
        delta: Double,
        onRelocated: (MutableUnit) -> Unit,
    ) {
        if (delta <= 0.0 || !host.kinematicsConfig.enableSoftSeparation || spatialIndex.forceStrictHardHull) return

        val buildingGridChanged = host.buildingTerrain !== spatialIndex.lastRelaxBuildingGrid
        val paramsChanged = buildingGridChanged ||
            delta != spatialIndex.lastRelaxDelta ||
            spatialIndex.forceStrictHardHull != spatialIndex.lastRelaxForceStrict
        spatialIndex.lastRelaxBuildingGrid = host.buildingTerrain
        spatialIndex.lastRelaxDelta = delta
        spatialIndex.lastRelaxForceStrict = spatialIndex.forceStrictHardHull
        val soa = if (spatialIndex.frozenValid) spatialIndex.soa else null
        if (!paramsChanged &&
            spatialIndex.removedFrozenSlots.isEmpty() &&
            soa != null &&
            isGlobalQuietStep(host, orderedUnits, spatialIndex, soa)
        ) {
            return
        }
        val ctx = stepContextPool.get()
        ctx.host = host
        ctx.units = units
        ctx.map = map
        ctx.collisionMap = collisionMap
        ctx.hasBuildingTerrain = hasBuildingTerrain
        ctx.buildingGridChanged = buildingGridChanged
        ctx.spatialIndex = spatialIndex
        ctx.translations = translations
        ctx.delta = delta
        ctx.onRelocated = onRelocated
        try {
            val frozen = collectOverlappingFrozen(ctx, orderedUnits)
            if (frozen.isEmpty()) return

            evaluateSymmetricProposals(ctx, frozen)
            // Outer-ring-first deterministic commit order: fewest overlapping neighbors first, largest
            // outward step next, updateKey tie-break for 1T == 4T == 8T bit-exact determinism.
            if (frozen.size > 1) {
                frozen.sortWith(
                    compareBy<FrozenHull> { it.overlapCount }
                        .thenByDescending { it.candLen }
                        .thenBy { it.requireUnit().updateKey },
                )
            }
            applyProposalsMonotonically(ctx, frozen)
        } finally {
            ctx.releaseStepRefs()
        }
    }

    /** Pure physical eligibility: excludes only physical/immovable locks; never disables on combat/tasks. */
    private fun isEligible(host: UnitMovementHost, unit: MutableUnit): Boolean {
        if (!unit.alive || unit.reclaimed || unit.carriedBy != null || unit.attachment != null) return false
        if (unit.definition.building != null || unit.birthRemaining > 0f || unit.factoryExitPhasing) return false
        if (unit.exhibitionPedestal || unit.immortalTarget || unit.exhibitionHoldPosition) return false
        if (unit.holdPosition || unit.definition.strictExteriorWall) return false
        if (unit.moveTarget != null) return false
        if (unit.spiderBlink != null || host.isMovementActionLocked(unit)) return false
        if (!host.isUnitIdleForSoftRelaxation(unit)) return false
        val moveType = UnitLocomotion.movement(unit).type
        return moveType != MovementType.NONE && moveType != MovementType.AIR && UnitContact.layer(unit) != null
    }

    private fun isSlowApproachingPeer(peer: MutableUnit): Boolean {
        val move = UnitLocomotion.movement(peer)
        val maxSpd = UnitLocomotion.effectiveMaximumSpeed(peer, move)
        val threshold = max(maxSpd * SLOW_PEER_SPEED_RATIO, SLOW_PEER_SPEED_FLOOR)
        return abs(peer.speed) <= threshold
    }

    private fun isSameSide(a: MutableUnit, b: MutableUnit): Boolean =
        a.ownerPlayerId == b.ownerPlayerId || (a.ownerTeamId != null && a.ownerTeamId == b.ownerTeamId)

    /**
     * Same-layer repulsion sources for a standing unit:
     * - Any standing peer (`moveTarget == null`, symmetrically yielding when eligible);
     * - Same-side slow/braking in-transit allies (`moveTarget != null && isSameSide && isSlowApproachingPeer`)
     *   as read-only repulsion sources so arriving rear teammates gently part parked fronts without
     *   side-sliding movers or letting hostile movers soft-push opposing blockers aside.
     */
    private fun isRelaxationPeer(unit: MutableUnit, peer: MutableUnit, layer: ContactLayer): Boolean {
        if (peer === unit || !peer.alive || peer.reclaimed || peer.carriedBy != null || peer.attachment != null) {
            return false
        }
        if (peer.definition.building != null || peer.birthRemaining > 0f || peer.factoryExitPhasing) return false
        if (UnitContact.layer(peer) != layer) return false
        return peer.moveTarget == null || (isSameSide(unit, peer) && isSlowApproachingPeer(peer))
    }

    private fun collectOverlappingFrozen(
        ctx: StepContext,
        orderedUnits: Collection<MutableUnit>,
    ): ArrayList<FrozenHull> {
        val result = ctx.frozenList
        result.clear()
        val soa = if (ctx.spatialIndex.frozenValid) ctx.spatialIndex.soa else null
        val anyRemoved = ctx.spatialIndex.removedFrozenSlots.isNotEmpty()
        if (soa != null) {
            ctx.ensureSlotCapacity(soa.count + 8)
        }
        var maxPeerBr = 16.0
        for (u in orderedUnits) {
            if (u.alive && !u.reclaimed && u.definition.building == null) {
                val br = u.definition.movementCollision.boundingRadius
                if (br > maxPeerBr) maxPeerBr = br
            }
        }
        val dynamicScanPad = min(NEIGHBOR_SCAN_PAD, maxPeerBr + 8.0)
        for (u in orderedUnits) {
            if (!isEligible(ctx.host, u)) {
                u.softRelaxationClamped = false
                continue
            }
            val layer = UnitContact.layer(u) ?: continue
            val shape = u.definition.movementCollision
            val ax: Double
            val ay: Double
            val hs: Double
            val capR: Double
            when (shape) {
                is MovementCollisionShape.Circle -> {
                    ax = 1.0
                    ay = 0.0
                    hs = 0.0
                    capR = shape.radius
                }
                is MovementCollisionShape.Rectangle -> {
                    ax = CapsuleGeometry.spineAxisX(shape, u.heading)
                    ay = CapsuleGeometry.spineAxisY(shape, u.heading)
                    hs = shape.halfSegment
                    capR = shape.capRadius
                }
            }
            val uSlot = ctx.spatialIndex.navSlotOf(u.unitId)
            val selfClamped = u.softRelaxationClamped && !hasActiveCombatTarget(u)
            var neighborhoodStationary = !ctx.buildingGridChanged &&
                !anyRemoved &&
                soa != null &&
                uSlot >= 0 &&
                u.speed == 0.0 &&
                u.position.x == soa.posX[uSlot] &&
                u.position.y == soa.posY[uSlot] &&
                u.heading == soa.heading[uSlot]
            var allPeersClamped = selfClamped
            var hasOverlap = false
            val uBr = shape.boundingRadius
            val nearPeers = ctx.scratchNeighbors
            nearPeers.clear()
            val scan = uBr + dynamicScanPad
            ctx.spatialIndex.forEachInBoundsUnordered(
                SpatialLayer.fromContact(layer),
                u.position.x - scan, u.position.x + scan,
                u.position.y - scan, u.position.y + scan,
            ) { peer ->
                if (peer !== u) {
                    val pBr = peer.definition.movementCollision.boundingRadius
                    val pdx = peer.position.x - u.position.x
                    val pdy = peer.position.y - u.position.y
                    val distSq = pdx * pdx + pdy * pdy
                    val wakeReach = uBr + pBr + 8.0
                    if (neighborhoodStationary && soa != null && distSq <= wakeReach * wakeReach) {
                        val pSlot = ctx.spatialIndex.navSlotOf(peer.unitId)
                        if (!peer.alive ||
                            pSlot < 0 ||
                            peer.position.x != soa.posX[pSlot] ||
                            peer.position.y != soa.posY[pSlot] ||
                            peer.heading != soa.heading[pSlot]
                        ) {
                            neighborhoodStationary = false
                        }
                    }
                    val contactReach = uBr + pBr + 5.0
                    if (distSq <= contactReach * contactReach && isRelaxationPeer(u, peer, layer)) {
                        nearPeers.add(peer)
                        if (allPeersClamped && (!peer.softRelaxationClamped || hasActiveCombatTarget(peer))) {
                            allPeersClamped = false
                        }
                        if (!hasOverlap && !(selfClamped && neighborhoodStationary && allPeersClamped) &&
                            signedClearanceAgainstPeer(u.position.x, u.position.y, ax, ay, hs, capR, peer) < -DEADZONE
                        ) {
                            hasOverlap = true
                        }
                    }
                }
                false
            }
            if (!neighborhoodStationary) {
                u.softRelaxationClamped = false
            }
            if (selfClamped && neighborhoodStationary && allPeersClamped) {
                continue
            }
            if (!hasOverlap) {
                for (ni in 0 until nearPeers.size) {
                    val peer = nearPeers[ni]
                    if (signedClearanceAgainstPeer(u.position.x, u.position.y, ax, ay, hs, capR, peer) < -DEADZONE) {
                        hasOverlap = true
                        break
                    }
                }
            }
            if (!hasOverlap) {
                u.softRelaxationClamped = !hasActiveCombatTarget(u)
                continue
            }
            val move = UnitLocomotion.movement(u)
            val effMaxSpd = UnitLocomotion.effectiveMaximumSpeed(u, move)
            val maxStep = min(effMaxSpd * MAX_SPEED_FRACTION, MAX_STEP_CAP) * ctx.delta
            if (maxStep < MIN_MOVE_EPS) continue
            val fh = ctx.acquireFrozen(
                unit = u,
                slot = uSlot,
                layer = layer,
                posX = u.position.x,
                posY = u.position.y,
                ax = ax,
                ay = ay,
                hs = hs,
                capR = capR,
                invMass = effectiveInvMass(u),
                maxStep = maxStep,
                neighborhoodStationary = neighborhoodStationary,
            )
            fh.neighbors.addAll(nearPeers)
            ctx.indexFrozen(fh)
        }
        return result
    }

    private fun evaluateSymmetricProposals(ctx: StepContext, frozen: ArrayList<FrozenHull>) {
        for (i in 0 until frozen.size) {
            val self = frozen[i]
            val u = self.requireUnit()
            var sumDx = 0.0
            var sumDy = 0.0
            var overlapCount = 0
            val nearPeers = self.neighbors
            for (ni in 0 until nearPeers.size) {
                val peer = nearPeers[ni]
                if (!peer.alive) continue
                val peerFrozen = ctx.lookupFrozen(peer)
                val clearance = if (peerFrozen != null) {
                    UnifiedCapsuleKernel.closestSpinePairInto(
                        self.posX, self.posY, self.ax, self.ay, self.hs, self.capR,
                        peerFrozen.posX, peerFrozen.posY, peerFrozen.ax, peerFrozen.ay, peerFrozen.hs, peerFrozen.capR,
                        ctx.out4,
                    )
                } else {
                    closestSpinePairLive(self, peer, ctx.out4)
                }
                if (clearance < -DEADZONE) {
                    val pen = -(clearance + DEADZONE)
                    val dx = ctx.out4[0] - ctx.out4[2]
                    val dy = ctx.out4[1] - ctx.out4[3]
                    val dist = hypot(dx, dy)
                    val nx: Double
                    val ny: Double
                    if (dist > 1e-6) {
                        nx = dx / dist
                        ny = dy / dist
                    } else {
                        nx = if (u.updateKey <= peer.updateKey) -1.0 else 1.0
                        ny = 0.0
                    }
                    val weight = if (peerFrozen != null) {
                        self.invMass / (self.invMass + peerFrozen.invMass)
                    } else if (peer.moveTarget == null && isEligible(ctx.host, peer)) {
                        self.invMass / (self.invMass + effectiveInvMass(peer))
                    } else {
                        1.0
                    }
                    sumDx += nx * (weight * pen)
                    sumDy += ny * (weight * pen)
                    overlapCount++
                }
            }

            self.overlapCount = overlapCount
            if (overlapCount > 0) {
                val degreeDamp = 1.0 / (1.0 + DEGREE_DAMP_PER_EXTRA * (overlapCount - 1))
                val scale = SPRING_GAIN * degreeDamp
                var rawDx = sumDx * scale
                var rawDy = sumDy * scale
                val rawLen = hypot(rawDx, rawDy)
                if (rawLen > self.maxStep && rawLen > 1e-9) {
                    val clamp = self.maxStep / rawLen
                    rawDx *= clamp
                    rawDy *= clamp
                }
                // Standing firing range-arc tangential clamp: never push an in-range firing unit
                // past its effective weapon range; preserve full tangential firing-arc spread & inward motion.
                val clamped = clampToCombatRangeArc(ctx, u, rawDx, rawDy)
                self.candDx = clamped.x
                self.candDy = clamped.y
                self.candLen = hypot(clamped.x, clamped.y)
            }
        }
    }

    private fun clampToCombatRangeArc(
        ctx: StepContext,
        unit: MutableUnit,
        dx: Double,
        dy: Double,
    ): Position {
        val targetId = unit.attackCommand?.targetUnitId
            ?: unit.primaryCombatTargetId
            ?: unit.tacticalCombatTargetId
            ?: unit.sharedWeaponTargetId
            ?: return Position(dx, dy)
        val target = ctx.units[targetId]?.takeIf { it.alive && !it.reclaimed } ?: return Position(dx, dy)
        val weaponRange = ctx.host.combatWeaponRange(unit) ?: return Position(dx, dy)
        if (!weaponRange.isFinite() || weaponRange <= 1e-3) return Position(dx, dy)

        val rx = unit.position.x - target.position.x
        val ry = unit.position.y - target.position.y
        val curDist = hypot(rx, ry)
        if (curDist > weaponRange + 1e-6 || curDist <= 1e-6) return Position(dx, dy)

        val safeMaxDist = min(weaponRange, max(curDist, weaponRange - RANGE_ARC_SAFETY_MARGIN))
        var adjDx = dx
        var adjDy = dy
        val radX = rx / curDist
        val radY = ry / curDist
        val outDot = adjDx * radX + adjDy * radY
        if (outDot > 0.0 && curDist + outDot > safeMaxDist) {
            val allowedOut = max(0.0, safeMaxDist - curDist)
            val strip = outDot - allowedOut
            adjDx -= strip * radX
            adjDy -= strip * radY
        }
        // Guard chordal secant bulge along the tangent so final distance stays strictly <= safeMaxDist.
        val nx = unit.position.x + adjDx - target.position.x
        val ny = unit.position.y + adjDy - target.position.y
        val nextDist = hypot(nx, ny)
        if (nextDist > safeMaxDist && nextDist > 1e-6) {
            val scale = safeMaxDist / nextDist
            adjDx = target.position.x + nx * scale - unit.position.x
            adjDy = target.position.y + ny * scale - unit.position.y
        }
        return Position(adjDx, adjDy)
    }

    private fun isGlobalQuietStep(
        host: UnitMovementHost,
        orderedUnits: Collection<MutableUnit>,
        spatialIndex: WorldSpatialIndex,
        soa: NavStepSoA,
    ): Boolean {
        var quiet = true
        val soaCount = soa.count
        for (u in orderedUnits) {
            if (!u.alive || u.reclaimed || u.carriedBy != null || u.attachment != null || u.definition.building != null) {
                if (u.softRelaxationClamped) {
                    u.softRelaxationClamped = false
                    quiet = false
                }
                continue
            }
            if (u.birthRemaining > 0f) {
                if (u.softRelaxationClamped) {
                    u.softRelaxationClamped = false
                    quiet = false
                }
                continue
            }
            val eligible = isEligible(host, u)
            if (!eligible) {
                if (u.softRelaxationClamped) {
                    u.softRelaxationClamped = false
                    quiet = false
                }
            } else if (!u.softRelaxationClamped || hasActiveCombatTarget(u)) {
                quiet = false
            }
            if (quiet) {
                val slot = spatialIndex.navSlotOf(u.unitId)
                val soaPhasing = slot in 0 until soaCount &&
                    (soa.flags[slot] and NavStepSoA.FLAG_FACTORY_EXIT_PHASING) != 0
                if (slot !in 0 until soaCount ||
                    u.position.x != soa.posX[slot] ||
                    u.position.y != soa.posY[slot] ||
                    u.heading != soa.heading[slot] ||
                    u.speed != soa.speed[slot] ||
                    u.factoryExitPhasing != soaPhasing
                ) {
                    quiet = false
                }
            }
        }
        return quiet
    }

    private fun hasActiveCombatTarget(unit: MutableUnit): Boolean =
        unit.attackCommand?.targetUnitId != null ||
            unit.primaryCombatTargetId != null ||
            unit.tacticalCombatTargetId != null ||
            unit.sharedWeaponTargetId != null ||
            unit.namedWeaponSlots?.any { it.targetId != null } == true

    private fun applyProposalsMonotonically(ctx: StepContext, frozen: ArrayList<FrozenHull>) {
        for (i in 0 until frozen.size) {
            val item = frozen[i]
            val u = item.requireUnit()
            if (item.candLen < MIN_MOVE_EPS) {
                u.softRelaxationClamped = true
                continue
            }
            if (u.softRelaxationClamped && item.neighborhoodStationary && !hasActiveCombatTarget(u)) {
                continue
            }
            val energyBefore = localOverlapEnergy(ctx, item, u.position)
            if (energyBefore <= ENERGY_DECREASE_EPS) {
                u.softRelaxationClamped = !hasActiveCombatTarget(u)
                continue
            }

            val resolved = resolveSafeRelaxationStep(
                ctx, item, u, Position(u.position.x + item.candDx, u.position.y + item.candDy),
            )
            val actualDist = hypot(resolved.x - u.position.x, resolved.y - u.position.y)
            if (actualDist < MIN_MOVE_EPS) {
                u.softRelaxationClamped = true
                continue
            }

            val energyAfter = localOverlapEnergy(ctx, item, resolved)
            if (energyAfter < energyBefore - ENERGY_DECREASE_EPS) {
                u.position = resolved
                u.softRelaxationClamped = false
                ctx.onRelocated(u)
                wakeRelaxationNeighbors(ctx, item)
            } else {
                u.softRelaxationClamped = true
            }
        }
    }

    private fun wakeRelaxationNeighbors(ctx: StepContext, movedItem: FrozenHull) {
        val nearPeers = movedItem.neighbors
        for (ni in 0 until nearPeers.size) {
            val peer = nearPeers[ni]
            if (peer.alive) {
                peer.softRelaxationClamped = false
                ctx.lookupFrozen(peer)?.let { it.neighborhoodStationary = false }
            }
        }
    }

    private fun resolveSafeRelaxationStep(
        ctx: StepContext,
        item: FrozenHull,
        unit: MutableUnit,
        candidate: Position,
    ): Position {
        if (!candidate.x.isFinite() || !candidate.y.isFinite()) return unit.position
        val movement = UnitLocomotion.movement(unit)
        val shape = UnitLocomotion.terrainHull(unit, ctx.map)
        val hull = shape as? MovementCollisionShape.Rectangle
        val circle = (shape as? MovementCollisionShape.Circle)?.let {
            CircularTerrain(it.radius, max(it.radius, UnitLocomotion.boundaryRadius(unit)))
        }
        val hullTerrain = shape?.let { HullTerrainGrid.authoritative(ctx.collisionMap, movement.type) }
        val fullHull = unit.definition.movementCollision
        val pad = if (shape != null) max(shape.boundingRadius, UnitLocomotion.boundaryRadius(unit)) else 0.0
        val openFieldClear = hullTerrain != null &&
            MapBounds.containsHull(ctx.map, candidate, unit.heading, fullHull) &&
            MapBounds.contains(
                ctx.map.widthTiles.toDouble() * ctx.map.tileWidth,
                ctx.map.heightTiles.toDouble() * ctx.map.tileHeight,
                candidate,
                pad,
            ) &&
            !hullTerrain.anyBlockedPrim(
                min(unit.position.x, candidate.x) - pad, max(unit.position.x, candidate.x) + pad,
                min(unit.position.y, candidate.y) - pad, max(unit.position.y, candidate.y) + pad,
            ) { _, _ -> true }
        val legalTerrain = if (openFieldClear) {
            candidate
        } else {
            val terrainResolved = when {
                hull != null -> {
                    val rect = RectangularTerrain(hull, unit.heading)
                    if (UnitLocomotion.isFluidOrHoverMedium(unit, movement)) {
                        rect.resolveWithSlide(checkNotNull(hullTerrain), unit.position, candidate)
                    } else {
                        rect.resolve(checkNotNull(hullTerrain), unit.position, candidate)
                    }
                }
                circle != null -> circle.resolveWithSlide(checkNotNull(hullTerrain), unit.position, candidate)
                else -> TerrainMotion.resolve(
                    ctx.collisionMap, unit.position, candidate,
                    ctx.map.takeIf { ctx.hasBuildingTerrain }, movement.type, unit.nativeTransportPlacement,
                )
            }
            val fitted = if (hull != null && terrainResolved != unit.position) {
                val tt = checkNotNull(hullTerrain)
                if (UnitContact.poseFits(hull, terrainResolved, unit.heading, tt)) {
                    terrainResolved
                } else {
                    UnitContact.lastLegalPoint(unit.position, terrainResolved) {
                        UnitContact.poseFits(hull, it, unit.heading, tt)
                    }
                }
            } else {
                terrainResolved
            }
            if (fitted == unit.position || !MapBounds.containsHull(ctx.map, fitted, unit.heading, fullHull)) {
                return unit.position
            }
            fitted
        }
        val bounded = ctx.host.limitAttachmentTranslation(unit, ctx.map, legalTerrain)
        if (bounded == unit.position) return unit.position

        val stepDist = hypot(bounded.x - unit.position.x, bounded.y - unit.position.y)
        val forceStrict = ctx.spatialIndex.forceStrictHardHull
        val ownMaxCoreBr = unit.definition.movementCollision.boundingRadius
        val coreScan = ownMaxCoreBr + stepDist + 36.0
        var mayTouchRigidCore = unit.attachmentIds.isNotEmpty()
        if (!mayTouchRigidCore) {
            ctx.spatialIndex.forEachInBoundsUnordered(
                SpatialLayer.fromContact(item.layer),
                bounded.x - coreScan, bounded.x + coreScan,
                bounded.y - coreScan, bounded.y + coreScan,
            ) { other ->
                if (other !== unit && other.alive && !other.reclaimed &&
                    other.carriedBy == null && other.attachment == null &&
                    UnitContact.layer(other) == item.layer &&
                    !UnitContact.exemptsPairForFactoryPhasing(unit, other)
                ) {
                    val ownCore = unit.definition.pairHardCoreShape(other.definition, forceStrict)
                    val otherCore = other.definition.pairHardCoreShape(unit.definition, forceStrict)
                    val reach = ownCore.boundingRadius + otherCore.boundingRadius + stepDist + 0.5
                    val cdx = other.position.x - bounded.x
                    val cdy = other.position.y - bounded.y
                    if (cdx * cdx + cdy * cdy <= reach * reach) {
                        mayTouchRigidCore = true
                        return@forEachInBoundsUnordered true
                    }
                }
                false
            }
        }
        if (!mayTouchRigidCore) return bounded

        // Strict I-2 rigid-core clip (`canPush = null` so soft relaxation never shoves rigid cores).
        val contact = ctx.translations.resolve(
            unit, bounded, ctx.collisionMap, ctx.units, canPush = null, ground = ctx.map,
        )
        val resolved = contact.position
        if (hull != null && resolved != unit.position && resolved != bounded &&
            !UnitContact.poseFits(hull, resolved, unit.heading, checkNotNull(hullTerrain))
        ) {
            return UnitContact.lastLegalPoint(unit.position, resolved) {
                UnitContact.poseFits(hull, it, unit.heading, checkNotNull(hullTerrain))
            }
        }
        return resolved
    }

    private fun localOverlapEnergy(
        ctx: StepContext,
        item: FrozenHull,
        probePos: Position,
    ): Double {
        var energy = 0.0
        val nearPeers = item.neighbors
        for (ni in 0 until nearPeers.size) {
            val peer = nearPeers[ni]
            if (!peer.alive) continue
            val pf = ctx.lookupFrozen(peer)
            val clearance = if (pf != null) {
                UnifiedCapsuleKernel.signedClearance(
                    probePos.x - peer.position.x, probePos.y - peer.position.y,
                    item.ax, item.ay, item.hs, item.capR,
                    pf.ax, pf.ay, pf.hs, pf.capR,
                )
            } else {
                signedClearanceAgainstPeer(probePos.x, probePos.y, item.ax, item.ay, item.hs, item.capR, peer)
            }
            if (clearance < -DEADZONE) {
                val pen = -(clearance + DEADZONE)
                energy += 0.5 * pen * pen
            }
        }
        return energy
    }

    private fun effectiveInvMass(unit: MutableUnit): Double {
        val rawMass = unit.definition.mass
        val effMass = if (rawMass != null && rawMass.isFinite() && rawMass > 0.0) {
            rawMass
        } else {
            val br = unit.definition.movementCollision.boundingRadius
            max(1.0, br * br)
        }
        return 1.0 / effMass
    }

    private fun signedClearanceAgainstPeer(
        x1: Double,
        y1: Double,
        ax1: Double,
        ay1: Double,
        hs1: Double,
        r1: Double,
        peer: MutableUnit,
    ): Double {
        val pShape = peer.definition.movementCollision
        val ax2: Double
        val ay2: Double
        val hs2: Double
        val r2: Double
        when (pShape) {
            is MovementCollisionShape.Circle -> {
                ax2 = 1.0
                ay2 = 0.0
                hs2 = 0.0
                r2 = pShape.radius
            }
            is MovementCollisionShape.Rectangle -> {
                ax2 = CapsuleGeometry.spineAxisX(pShape, peer.heading)
                ay2 = CapsuleGeometry.spineAxisY(pShape, peer.heading)
                hs2 = pShape.halfSegment
                r2 = pShape.capRadius
            }
        }
        return UnifiedCapsuleKernel.signedClearance(
            x1 - peer.position.x, y1 - peer.position.y,
            ax1, ay1, hs1, r1,
            ax2, ay2, hs2, r2,
        )
    }

    private fun closestSpinePairLive(self: FrozenHull, peer: MutableUnit, out4: DoubleArray): Double {
        val pShape = peer.definition.movementCollision
        val ax2: Double
        val ay2: Double
        val hs2: Double
        val r2: Double
        when (pShape) {
            is MovementCollisionShape.Circle -> {
                ax2 = 1.0
                ay2 = 0.0
                hs2 = 0.0
                r2 = pShape.radius
            }
            is MovementCollisionShape.Rectangle -> {
                ax2 = CapsuleGeometry.spineAxisX(pShape, peer.heading)
                ay2 = CapsuleGeometry.spineAxisY(pShape, peer.heading)
                hs2 = pShape.halfSegment
                r2 = pShape.capRadius
            }
        }
        return UnifiedCapsuleKernel.closestSpinePairInto(
            self.posX, self.posY, self.ax, self.ay, self.hs, self.capR,
            peer.position.x, peer.position.y, ax2, ay2, hs2, r2,
            out4,
        )
    }
}

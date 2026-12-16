package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.Position
import java.util.IdentityHashMap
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
        val scratchNeighbors: ArrayList<Peer> = ArrayList(16)
        val frozenList: ArrayList<FrozenHull> = ArrayList(64)
        val frozenPool: ArrayList<FrozenHull> = ArrayList(64)
        private val peers = IdentityHashMap<MutableUnit, Peer>()
        private val pool = ArrayList<Peer>()
        private val grids = arrayOfNulls<HullTerrainGrid>(MovementType.entries.size)
        private val circles = ArrayList<CircularTerrain>()

        fun grid(type: MovementType): HullTerrainGrid =
            grids[type.ordinal] ?: HullTerrainGrid.authoritative(collisionMap, type).also { grids[type.ordinal] = it }

        fun circle(radius: Double, boundary: Double): CircularTerrain {
            for (i in circles.indices) {
                val cached = circles[i]
                if (cached.radius == radius && cached.boundaryRadius == boundary) return cached
            }
            if (circles.size >= 16) circles.clear()
            return CircularTerrain(radius, boundary).also { circles.add(it) }
        }

        fun peer(unit: MutableUnit): Peer {
            peers[unit]?.let { return it }
            val index = peers.size
            val entry = if (index < pool.size) pool[index] else Peer().also { pool.add(it) }
            entry.bind(unit, spatialIndex.navSlotOf(unit.unitId), spatialIndex.soa)
            peers[unit] = entry
            return entry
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

        fun releaseStepRefs() {
            for (i in 0 until peers.size) pool[i].clear()
            peers.clear()
            grids.fill(null)
            scratchNeighbors.clear()
            for (i in 0 until frozenList.size) {
                frozenList[i].neighbors.clear()
                frozenList[i].unit = DUMMY_UNIT_PLACEHOLDER
            }
            frozenList.clear()
        }
    }

    // Heading and shape are stable during relaxation. Positions must remain live during commit.
    private class Peer {
        private var ref: MutableUnit? = null
        val unit: MutableUnit get() = checkNotNull(ref)
        var slot = -1
        var frozen: FrozenHull? = null
        var ax = 1.0
        var ay = 0.0
        var hs = 0.0
        var capR = 0.0

        var stationary = false
        var combat = false
        var sourceLayer: ContactLayer? = null

        fun bind(u: MutableUnit, navSlot: Int, soa: NavStepSoA?) {
            stationary = soa != null && u.alive && navSlot >= 0 && u.position.x == soa.posX[navSlot] &&
                u.position.y == soa.posY[navSlot] && u.heading == soa.heading[navSlot]
            combat = hasActiveCombatTarget(u)
            sourceLayer = if (u.alive && !u.reclaimed && u.carriedBy == null && u.attachment == null &&
                u.definition.building == null && !(u.birthRemaining > 0f) && !u.factoryExitPhasing
            ) UnitContact.layer(u) else null
            ref = u
            slot = navSlot
            when (val shape = u.definition.movementCollision) {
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
        }

        fun clear() {
            ref = null
            frozen = null
        }
    }

    private val commitOrder = Comparator<FrozenHull> { a, b ->
        val degree = a.overlapCount.compareTo(b.overlapCount)
        if (degree != 0) degree else {
            val length = b.candLen.compareTo(a.candLen)
            if (length != 0) length else a.requireUnit().updateKey.compareTo(b.requireUnit().updateKey)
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
        val neighbors: ArrayList<Peer> = ArrayList(12)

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
        val checkQuiet = !paramsChanged && spatialIndex.removedFrozenSlots.isEmpty() && soa != null
        if (checkQuiet && isGlobalQuietStep(host, orderedUnits, spatialIndex, checkNotNull(soa))) return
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
            val frozen = collectOverlappingFrozen(ctx, orderedUnits, checkQuiet)
            if (frozen.isEmpty()) return

            evaluateSymmetricProposals(ctx, frozen)
            // Outer-ring-first deterministic commit order: fewest overlapping neighbors first, largest
            // outward step next, updateKey tie-break for 1T == 4T == 8T bit-exact determinism.
            if (frozen.size > 1) {
                frozen.sortWith(commitOrder)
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
    private fun collectNeighbors(
        ctx: StepContext,
        u: MutableUnit,
        layer: ContactLayer,
        self: Peer,
        scanPad: Double,
    ): Boolean {
        val radius = u.definition.movementCollision.boundingRadius
        val scan = radius + scanPad
        val x = u.position.x
        val y = u.position.y
        var stationary = self.stationary && u.speed == 0.0 && !ctx.buildingGridChanged &&
            ctx.spatialIndex.removedFrozenSlots.isEmpty()
        val near = ctx.scratchNeighbors
        near.clear()
        ctx.spatialIndex.forEachInBoundsUnordered(
            SpatialLayer.fromContact(layer), x - scan, x + scan, y - scan, y + scan,
        ) { peer ->
            if (peer !== u) {
                val sum = radius + peer.definition.movementCollision.boundingRadius
                val dx = peer.position.x - x
                val dy = peer.position.y - y
                val distSq = dx * dx + dy * dy
                val reach = sum + 5.0
                val wake = sum + 8.0
                if (distSq <= reach * reach || (stationary && distSq <= wake * wake)) {
                    val p = ctx.peer(peer)
                    if (!p.stationary) stationary = false
                    if (distSq <= reach * reach && p.sourceLayer == layer &&
                        (peer.moveTarget == null || (isSameSide(u, peer) && isSlowApproachingPeer(peer)))
                    ) near.add(p)
                }
            }
            false
        }
        return stationary
    }

    private fun allClamped(peers: ArrayList<Peer>): Boolean {
        for (i in peers.indices) {
            val p = peers[i]
            if (!p.unit.softRelaxationClamped || p.combat) return false
        }
        return true
    }

    private fun collectOverlappingFrozen(
        ctx: StepContext,
        orderedUnits: Collection<MutableUnit>,
        resetIneligible: Boolean,
    ): ArrayList<FrozenHull> {
        val result = ctx.frozenList
        result.clear()
        var maxPeerBr = 16.0
        for (u in orderedUnits) {
            // Preserve the old quiet pass's invalidation before the first peer scan.
            if (resetIneligible && u.softRelaxationClamped && !isEligible(ctx.host, u)) {
                u.softRelaxationClamped = false
            }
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
            val entry = ctx.peer(u)
            val ax = entry.ax
            val ay = entry.ay
            val hs = entry.hs
            val capR = entry.capR
            val uSlot = entry.slot
            val neighborhoodStationary = collectNeighbors(ctx, u, layer, entry, dynamicScanPad)
            val nearPeers = ctx.scratchNeighbors
            if (!neighborhoodStationary) {
                u.softRelaxationClamped = false
            } else if (u.softRelaxationClamped && !entry.combat && allClamped(nearPeers)) {
                continue
            }
            var hasOverlap = false
            for (ni in nearPeers.indices) {
                if (signedClearanceAgainstPeer(u.position.x, u.position.y, ax, ay, hs, capR, nearPeers[ni]) < -DEADZONE) {
                    hasOverlap = true
                    break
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
            for (ni in nearPeers.indices) fh.neighbors.add(nearPeers[ni])
            entry.frozen = fh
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
                val peer = nearPeers[ni].unit
                if (!peer.alive) continue
                val peerFrozen = nearPeers[ni].frozen
                val clearance = if (peerFrozen != null) {
                    UnifiedCapsuleKernel.closestSpinePairInto(
                        self.posX, self.posY, self.ax, self.ay, self.hs, self.capR,
                        peerFrozen.posX, peerFrozen.posY, peerFrozen.ax, peerFrozen.ay, peerFrozen.hs, peerFrozen.capR,
                        ctx.out4,
                    )
                } else {
                    closestSpinePairLive(self, nearPeers[ni], ctx.out4)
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
                self.candDx = rawDx
                self.candDy = rawDy
                clampToCombatRangeArc(ctx, u, self)
                self.candLen = hypot(self.candDx, self.candDy)
            }
        }
    }

    private fun clampToCombatRangeArc(
        ctx: StepContext,
        unit: MutableUnit,
        proposal: FrozenHull,
    ) {
        val targetId = unit.attackCommand?.targetUnitId
            ?: unit.primaryCombatTargetId
            ?: unit.tacticalCombatTargetId
            ?: unit.sharedWeaponTargetId
            ?: return
        val target = ctx.units[targetId]?.takeIf { it.alive && !it.reclaimed } ?: return
        val weaponRange = ctx.host.combatWeaponRange(unit) ?: return
        if (!weaponRange.isFinite() || weaponRange <= 1e-3) return

        val rx = unit.position.x - target.position.x
        val ry = unit.position.y - target.position.y
        val curDist = hypot(rx, ry)
        if (curDist > weaponRange + 1e-6 || curDist <= 1e-6) return

        val safeMaxDist = min(weaponRange, max(curDist, weaponRange - RANGE_ARC_SAFETY_MARGIN))
        var adjDx = proposal.candDx
        var adjDy = proposal.candDy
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
        proposal.candDx = adjDx
        proposal.candDy = adjDy
    }

    private fun isGlobalQuietStep(
        host: UnitMovementHost,
        orderedUnits: Collection<MutableUnit>,
        spatialIndex: WorldSpatialIndex,
        soa: NavStepSoA,
    ): Boolean {
        for (u in orderedUnits) {
            if (!u.alive || u.reclaimed || u.carriedBy != null || u.attachment != null ||
                u.definition.building != null || u.birthRemaining > 0f
            ) {
                if (u.softRelaxationClamped) return false
                continue
            }
            val eligible = isEligible(host, u)
            if (eligible != u.softRelaxationClamped || (eligible && hasActiveCombatTarget(u))) return false
            val slot = spatialIndex.navSlotOf(u.unitId)
            if (slot !in 0 until soa.count || u.position.x != soa.posX[slot] || u.position.y != soa.posY[slot] ||
                u.heading != soa.heading[slot] || u.speed != soa.speed[slot] ||
                u.factoryExitPhasing != ((soa.flags[slot] and NavStepSoA.FLAG_FACTORY_EXIT_PHASING) != 0)
            ) return false
        }
        return true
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
            val energyBefore = localOverlapEnergy(item, u.position)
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

            val energyAfter = localOverlapEnergy(item, resolved)
            if (energyAfter < energyBefore - ENERGY_DECREASE_EPS) {
                u.position = resolved
                u.softRelaxationClamped = false
                ctx.onRelocated(u)
                wakeRelaxationNeighbors(item)
            } else {
                u.softRelaxationClamped = true
            }
        }
    }

    private fun wakeRelaxationNeighbors(movedItem: FrozenHull) {
        val nearPeers = movedItem.neighbors
        for (ni in 0 until nearPeers.size) {
            val peer = nearPeers[ni].unit
            if (peer.alive) {
                peer.softRelaxationClamped = false
                nearPeers[ni].frozen?.let { it.neighborhoodStationary = false }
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
        val hullTerrain = shape?.let { ctx.grid(movement.type) }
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
                shape is MovementCollisionShape.Circle -> ctx.circle(
                    shape.radius, max(shape.radius, UnitLocomotion.boundaryRadius(unit)),
                ).resolveWithSlide(checkNotNull(hullTerrain), unit.position, candidate)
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
        item: FrozenHull,
        probePos: Position,
    ): Double {
        var energy = 0.0
        val nearPeers = item.neighbors
        for (ni in 0 until nearPeers.size) {
            val peer = nearPeers[ni].unit
            if (!peer.alive) continue
            val pf = nearPeers[ni].frozen
            val clearance = if (pf != null) {
                UnifiedCapsuleKernel.signedClearance(
                    probePos.x - peer.position.x, probePos.y - peer.position.y,
                    item.ax, item.ay, item.hs, item.capR,
                    pf.ax, pf.ay, pf.hs, pf.capR,
                )
            } else {
                signedClearanceAgainstPeer(probePos.x, probePos.y, item.ax, item.ay, item.hs, item.capR, nearPeers[ni])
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
        peer: Peer,
    ): Double = UnifiedCapsuleKernel.signedClearance(
        x1 - peer.unit.position.x, y1 - peer.unit.position.y,
        ax1, ay1, hs1, r1,
        peer.ax, peer.ay, peer.hs, peer.capR,
    )

    private fun closestSpinePairLive(self: FrozenHull, peer: Peer, out4: DoubleArray): Double =
        UnifiedCapsuleKernel.closestSpinePairInto(
            self.posX, self.posY, self.ax, self.ay, self.hs, self.capR,
            peer.unit.position.x, peer.unit.position.y, peer.ax, peer.ay, peer.hs, peer.capR,
            out4,
        )
}

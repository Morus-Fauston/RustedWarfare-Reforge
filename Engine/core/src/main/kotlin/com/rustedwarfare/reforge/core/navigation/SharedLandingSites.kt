package com.rustedwarfare.reforge.core.navigation

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import com.rustedwarfare.reforge.core.sim.runtime.MapBounds
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.WorldHandle

import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Rectangular front no-parking corridor in front of a factory exit doorway (ENG-P017-008).
 * Prevents newly produced units from parking inside the exit throat and triggers active
 * tangential fan-out left/right around the staging anchor.
 */
internal data class NoParkingCorridor(
    val originX: Double,
    val originY: Double,
    val dirX: Double,
    val dirY: Double,
    val clearDist: Double,
    val halfWidth: Double,
    val minSettleAlong: Double = 0.0,
) {
    fun contains(point: Position, radius: Double): Boolean {
        val dx = point.x - originX
        val dy = point.y - originY
        val along = dx * dirX + dy * dirY
        if (minSettleAlong > 0.0 && along < minSettleAlong) return true
        if (along < -radius || along > clearDist) return false
        val across = abs(dx * (-dirY) + dy * dirX)
        return across <= halfWidth + radius
    }
}

/** The selected members and target of one ordinary or explicit cohort-escort group order. */
class GroupMoveRequest internal constructor(
    internal val world: WorldHandle,
    internal val completedStep: Long?,
    internal val actor: String,
    internal val click: Position,
    internal val members: Set<String>,
    internal val maxRadiusByMovement: Map<MovementType, Double> = emptyMap(),
    internal val dynamicCluster: Boolean = false,
    internal val noParkingCorridor: NoParkingCorridor? = null,
    internal val traversalMode: TraversalMode = TraversalMode.INDEPENDENT,
    internal val sharedCorridorRadiusByMovement: Map<MovementType, Double> = emptyMap(),
    internal val cohortEscortBiasByUnit: Map<String, Double> = emptyMap(),
    internal val cohortStartDistances: Map<String, Double> = emptyMap(),
    internal val formationSlotsByUnit: Map<String, Position> = emptyMap(),
) {
    internal val trafficOrder: List<String> = members.sorted()
    internal val flowFieldEligible: Boolean
        get() = members.size >= ChunkedFlowFieldAdapter.MIN_GROUP_SIZE ||
            (dynamicCluster && noParkingCorridor == null) ||
            (formationSlotsByUnit.isNotEmpty() && members.size >= 2) ||
            (traversalMode == TraversalMode.COHORT_ESCORT && members.size >= 2 && sharedCorridorRadiusByMovement.isNotEmpty())

    internal fun repairDue(step: Long): Boolean = (step - (completedStep ?: -1L) - 1L) % ROUTE_RETRY_TICKS == 0L
}

internal const val ROUTE_RETRY_TICKS = 60L

internal fun MutableUnit.wallRepairDue(step: Long): Boolean = terrainCorrectionTime >= 3.0 && moveTarget != null &&
    (landingMember?.group?.repairDue(step) ?: (step % ROUTE_RETRY_TICKS == 0L))

internal fun sharedWallRepairDue(units: Collection<MutableUnit>, step: Long): Boolean = units.any {
    it.landingMember != null && it.wallRepairDue(step)
}

/** Arrival receipts carry the click for display. Live unified landings carry the order identity. */
internal fun GroupMoveRequest.hasParkedMember(unit: MutableUnit): Boolean {
    if (unit.ownerPlayerId != actor || unit.moveTarget != null) return false
    if (!dynamicCluster && unit.unitId !in members) return false
    return unit.landingMember?.let { it.parked && it.group === this } == true
}

/**
 * Rollback-safe registry of active heterogeneous scarce-bay claims ([ActiveClaim]) and parked site keys.
 *
 * Designed for O(1) zero-allocation steady-state cost during 60Hz ticks when no scarce bays are actively
 * claimed (`activeClaims.isEmpty()`), while providing full range-independent geometric overlap protection
 * (using true terminal bay arrival heading) across commands and players.
 */
internal class LandingOccupancy(
    private val bySite: MutableMap<Position, Set<String>> = hashMapOf(),
    private val byUnit: MutableMap<String, Set<Position>> = hashMapOf(),
    private val activeClaims: MutableMap<String, ActiveClaim> = linkedMapOf(),
    private val undo: PathSearchRollback? = null,
) {
    internal data class ActiveClaim(
        val unitId: String,
        val ownerPlayerId: String,
        val group: GroupMoveRequest,
        val layer: ContactLayer,
        val shape: MovementCollisionShape,
        val site: Position,
        val heading: Double,
    )

    internal class IndexedBody(val owner: Any, val site: Position?, val body: Position?, val claim: ActiveClaim?)

    fun fork(rollback: PathSearchRollback) =
        LandingOccupancy(bySite, byUnit, activeClaims, rollback)

    fun update(units: Collection<MutableUnit>) {
        for (unit in units) synchronize(unit)
    }

    fun update(unit: MutableUnit) = synchronize(unit)

    private fun synchronize(unit: MutableUnit) {
        val member = unit.landingMember
        val reservation = member?.claimed?.takeIf { unit.alive && !member.parked && unit.moveTarget != null }
        val body = unit.position.takeIf { unit.alive && member?.parked == true }
        val layer = if (reservation != null) UnitContact.layer(unit) else null
        val nextClaim = if (reservation != null && layer != null) {
            ActiveClaim(
                unitId = unit.unitId,
                ownerPlayerId = unit.ownerPlayerId,
                group = member.group,
                layer = layer,
                shape = unit.definition.movementCollision,
                site = reservation,
                heading = member.claimedHeading,
            )
        } else null
        val indexed = unit.indexedLandingBody
        if (indexed != null && indexed.owner === bySite &&
            indexed.site == reservation && indexed.body == body && indexed.claim == nextClaim
        ) return

        val oldClaim = activeClaims[unit.unitId]
        if (oldClaim != nextClaim) {
            if (nextClaim == null) activeClaims.remove(unit.unitId) else activeClaims[unit.unitId] = nextClaim
            undo?.record { if (oldClaim == null) activeClaims.remove(unit.unitId) else activeClaims[unit.unitId] = oldClaim }
        }

        unit.updateNavigation { it.withIndexedLandingBody(IndexedBody(bySite, reservation, body, nextClaim)) }
        val old = byUnit[unit.unitId].orEmpty()
        if (old.size == (if (reservation != null) 1 else 0) + (if (body != null && body != reservation) 1 else 0) &&
            (reservation == null || reservation in old) && (body == null || body in old)
        ) return
        val next = setOfNotNull(reservation, body)
        fun replace(from: Set<Position>, to: Set<Position>) {
            for (site in from - to) {
                val rest = bySite.getValue(site) - unit.unitId
                if (rest.isEmpty()) bySite.remove(site) else bySite[site] = rest
            }
            for (site in to - from) bySite[site] = bySite[site].orEmpty() + unit.unitId
            if (to.isEmpty()) byUnit.remove(unit.unitId) else byUnit[unit.unitId] = to
        }
        replace(old, next)
        undo?.record { replace(next, old) }
    }

    fun at(site: Position): Set<String> = bySite[site].orEmpty()

    /**
     * Checks whether placing [unit] at ([at], [heading]) geometrically overlaps ANY active scarce-bay claim
     * on the same contact layer, regardless of how far away the claiming unit currently is.
     */
    fun overlapsAnyActiveClaim(
        unit: MutableUnit,
        at: Position,
        heading: Double,
        unitsById: Map<String, MutableUnit>,
        knowsOccupant: (MutableUnit, MutableUnit) -> Boolean,
    ): Boolean {
        if (activeClaims.isEmpty()) return false
        val ownLayer = UnitContact.layer(unit) ?: return false
        val ownShape = unit.definition.movementCollision
        for (claim in activeClaims.values) {
            if (claim.unitId == unit.unitId || claim.layer != ownLayer) continue
            val ownerUnit = unitsById[claim.unitId] ?: continue
            if (!ownerUnit.alive || ownerUnit.moveTarget == null) continue
            if (claim.ownerPlayerId != unit.ownerPlayerId && !knowsOccupant(unit, ownerUnit)) continue
            if (UnitContact.posesOverlap(ownShape, at, heading, claim.shape, claim.site, claim.heading)) {
                return true
            }
        }
        return false
    }
}

/**
 * Immutable per-unit terminal landing state for the unified single terminal landing layer (ENG-P017-007).
 *
 * Units travelling en route hold no pre-claimed lattice coordinates. Only heterogeneous scarce-bay
 * protection ([MixedLandingBays]) sets [claimed] (with its true terminal arrival [claimedHeading])
 * inside the terminal apron; all groups converge centripetally toward the goal, respect cul-de-sac
 * pocket topology (Stage A), swap claims in O(1) when blocked by a deeper-claimed peer, slide around
 * settled wings when closer/flank room exists, and settle contagiously without plugging throats.
 */
internal data class LandingMember(
    val group: GroupMoveRequest,
    val claimed: Position? = null,
    val claimedHeading: Double = 0.0,
    val parked: Boolean = false,
    val flankSign: Int = 0,
    val lowProgressTicks: Long = 0L,
    val bestDistToGoal: Double = Double.POSITIVE_INFINITY,
)

/**
 * Unified terminal landing coordinator for a group order (ENG-P017-007).
 *
 * Abolishes legacy static lattice pre-claiming and `GroupMoveDestinations.Assignment`.
 * Holds budgeted heterogeneous scarce-bay protection ([mixedBays]) and the lazily-built
 * immutable one-shot [PocketTopology] cache (Cul-de-sac Stage A).
 */
internal class SharedLandingSites(
    internal val group: GroupMoveRequest,
    internal val spacing: Double,
    var mixedBays: MixedLandingBays? = null,
    val slenderBerthPlan: SlenderParallelBerthPlan? = null,
    internal var cachedTopologies: List<PocketTopology> = emptyList(),
) {
    internal var searchCredit = 0

    fun fork(rollback: PathSearchRollback) = SharedLandingSites(
        group, spacing, mixedBays?.fork(rollback), slenderBerthPlan?.fork(rollback), cachedTopologies,
    ).also {
        it.searchCredit = searchCredit
    }

    /** Returns the lazily-computed immutable one-shot local BFS topology for [terrain] in O(1) steady state. */
    fun pocketTopology(terrain: PlanningTerrain): PocketTopology {
        val current = cachedTopologies
        for (i in 0 until current.size) {
            val entry = current[i]
            if (entry.terrain === terrain) return entry
        }
        // Fast O(changed) reuse when fog-of-war or distant buildings changed outside the click's local BFS window.
        val deltaCells = terrain.lastDeltaCells
        if (deltaCells != null && terrain.lastDeltaFromId != 0L) {
            for (i in current.lastIndex downTo 0) {
                val entry = current[i]
                if (entry.terrain.terrainId == terrain.lastDeltaFromId && !entry.touchesLocalWindow(deltaCells, terrain.widthTiles)) {
                    val reused = entry.withUpdatedTerrain(terrain)
                    cachedTopologies = if (current.size >= 4) current.drop(1) + reused else current + reused
                    return reused
                }
            }
        }
        val computed = PocketTopology.analyze(terrain, group.click, group.members.size)
        cachedTopologies = if (current.size >= 4) current.drop(1) + computed else current + computed
        return computed
    }

    /** The exact planner's atomic operation costs eight. Save paid units from short slices. */
    fun advanceExact(query: ExactPathSearch, budget: PathWorkBudget) {
        val available = budget.limit - budget.used
        val total = searchCredit + available
        val quantum = total / 8 * 8
        if (quantum == 0) {
            budget.take(available)
            searchCredit = total
            return
        }
        val slice = PathWorkBudget(quantum)
        query.advance(slice)
        val used = slice.used - searchCredit
        check(used >= 0 && budget.take(used))
        searchCredit = 0
        if (!query.finished) {
            searchCredit = budget.limit - budget.used
            budget.take(searchCredit)
        }
    }

    fun near(p: Position): Boolean {
        val reach = spacing * (sqrt(group.members.size.toDouble()) + 2.0)
        return ScreenPlane.distanceSquared(p, group.click) <= reach * reach
    }

    companion object {
        fun forGroup(map: MapDefinition, group: GroupMoveRequest, members: List<MutableUnit>): SharedLandingSites {
            val lattice = minOf(map.tileWidth, map.tileHeight) * 0.5
            var largest = 0.0
            var second = 0.0
            for (car in members) {
                val radius = car.definition.bufferBoundingRadius
                if (radius >= largest) {
                    second = largest
                    largest = radius
                } else {
                    second = maxOf(second, radius)
                }
            }
            val spacing = maxOf(1.0, ceil((largest + second) / lattice)) * lattice
            val dx = group.click.x - members.sumOf { it.position.x } / maxOf(1, members.size)
            val dy = group.click.y - members.sumOf { it.position.y } / maxOf(1, members.size)
            val mixed = if (members.any { it.definition.movementCollision != members.first().definition.movementCollision }) {
                MixedLandingBays.forApproach(group.click, dx, dy, spacing * (sqrt(group.members.size.toDouble()) + 2.0))
            } else null
            val berthPlan = if (group.noParkingCorridor == null && !group.dynamicCluster) {
                SlenderParallelBerthPlan.build(group.click, members)
            } else null
            return SharedLandingSites(group, spacing, mixed, berthPlan)
        }

        /**
         * O(1) Anonymous Slot Swap (Cul-de-sac Stage A, ENG-P017-007):
         *
         * When a front/shallow member [shallowUnit] blocks a trailing same-group, same-hull peer [deeperPeer]
         * that holds a strictly deeper claimed destination (`deeperClaim`), swap their target claims and routes
         * atomically in O(1) so the front vehicle drives inward to fill the deeper bay and the trailing vehicle
         * takes over the outer bay — eliminating O(N^2) pairwise flood-fill detour searches.
         */
        fun tryAnonymousSlotSwap(
            host: UnitMovementHost,
            shallowUnit: MutableUnit,
            deeperPeer: MutableUnit,
            topology: PocketTopology? = null,
        ): Boolean {
            if (shallowUnit === deeperPeer || !shallowUnit.alive || !deeperPeer.alive) return false
            if (shallowUnit.ownerPlayerId != deeperPeer.ownerPlayerId) return false
            if (shallowUnit.definition.movementCollision != deeperPeer.definition.movementCollision) return false
            if (UnitLocomotion.movement(shallowUnit).type != UnitLocomotion.movement(deeperPeer).type) return false
            val mA = shallowUnit.landingMember ?: return false
            val mB = deeperPeer.landingMember ?: return false
            if (mA.group !== mB.group || mA.parked || mB.parked) return false
            val deepClaim = mB.claimed ?: return false
            val shallowClaim = mA.claimed
            if (shallowClaim == deepClaim) return false

            // Confirm deeperPeer's claim is strictly deeper (topologically or closer to click) than shallowUnit's
            val goal = mA.group.click
            val deepIsDeeper = if (shallowClaim != null) {
                if (topology != null && topology.hasPocket) {
                    topology.topologicalDepthAt(deepClaim) > topology.topologicalDepthAt(shallowClaim)
                } else {
                    ScreenPlane.distanceSquared(deepClaim, goal) < ScreenPlane.distanceSquared(shallowClaim, goal) - 1.0
                }
            } else {
                // shallowUnit has no explicit claim yet (driving to click/overflow) while deeperPeer holds a deeper bay
                true
            }
            if (!deepIsDeeper) return false

            // Only swap when shallowUnit is physically closer to the deep claim than deeperPeer is (i.e. blocking ahead)
            val distA = ScreenPlane.distanceSquared(shallowUnit.position, deepClaim)
            val distB = ScreenPlane.distanceSquared(deeperPeer.position, deepClaim)
            if (distA >= distB) return false

            val nextTargetForA = deepClaim
            val nextTargetForB = shallowClaim ?: goal
            val nextMemberA = mA.copy(claimed = deepClaim, claimedHeading = mB.claimedHeading, lowProgressTicks = 0L)
            val nextMemberB = mB.copy(claimed = shallowClaim, claimedHeading = mA.claimedHeading, lowProgressTicks = 0L)

            val contractA = shallowUnit.motionContract?.withAnchor(nextTargetForA) ?: MotionContract.sharedCluster(nextTargetForA)
            val contractB = deeperPeer.motionContract?.withAnchor(nextTargetForB) ?: MotionContract.sharedCluster(nextTargetForB)

            shallowUnit.updateNavigation {
                it.withLandingMember(nextMemberA)
                    .bindCommandTarget(
                        target = nextTargetForA,
                        contract = contractA,
                        followsManeuverRoute = true,
                        landingMember = nextMemberA,
                    )
                    .withPathPoints(listOf(nextTargetForA))
            }
            deeperPeer.updateNavigation {
                it.withLandingMember(nextMemberB)
                    .bindCommandTarget(
                        target = nextTargetForB,
                        contract = contractB,
                        followsManeuverRoute = shallowClaim != null,
                        landingMember = nextMemberB,
                    )
                    .withPathPoints(listOf(nextTargetForB))
            }
            host.landingOccupancy.update(shallowUnit)
            host.landingOccupancy.update(deeperPeer)
            return true
        }
    }
}


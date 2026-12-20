package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.sim.runtime.OrderedIds
import com.rustedwarfare.reforge.core.sim.runtime.overwriteFrom
import com.rustedwarfare.reforge.core.sim.runtime.sameOrder
import com.rustedwarfare.reforge.core.sim.runtime.syncOrdered
import com.rustedwarfare.reforge.core.sim.CohortMissionKind
import com.rustedwarfare.reforge.core.sim.CohortMissionSummary
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyReleaseReason
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import kotlin.math.hypot

internal enum class CohortDetachReason {
    DEAD,
    UNAVAILABLE,
    REORDERED,
    COMPLETED,
}

internal data class CohortMissionKey(
    val ownerPlayerId: String,
    val missionId: Long,
)

internal data class BatchScopeKey(
    val ownerPlayerId: String,
    val batchId: String,
)

/**
 * Per-leg patrol anchor & formation-slot map with O(N) dirty-marked member insertion during
 * batch creation and a single lazy canonical (`unitId`-sorted, O(N log N)) anchor reduction
 * on first read/seal (eliminating O(N^2) repeated rescans and guaranteeing bit-identical
 * anchors regardless of member insertion order).
 */
internal class PatrolLegSpec(
    val legId: Int = 0,
    val slotByUnitId: LinkedHashMap<String, Position> = LinkedHashMap(),
    val headingByUnitId: LinkedHashMap<String, Double> = LinkedHashMap(),
) {
    private var cachedCommonAnchor: Position = Position(0.0, 0.0)
    private var cachedHasDistinctSlots: Boolean = false
    private var anchorDirty: Boolean = slotByUnitId.isNotEmpty()

    val commonAnchor: Position
        get() {
            ensureAnchorComputed()
            return cachedCommonAnchor
        }

    val hasDistinctSlots: Boolean
        get() {
            ensureAnchorComputed()
            return cachedHasDistinctSlots
        }

    fun addMemberSlot(unitId: String, target: Position, heading: Double?) {
        slotByUnitId[unitId] = target
        if (heading != null && heading.isFinite()) {
            headingByUnitId[unitId] = heading
        }
        anchorDirty = true
    }

    fun recomputeAnchor() {
        anchorDirty = true
        ensureAnchorComputed()
    }

    private fun ensureAnchorComputed() {
        if (!anchorDirty) return
        anchorDirty = false
        val count = slotByUnitId.size
        if (count == 0) {
            cachedCommonAnchor = Position(0.0, 0.0)
            cachedHasDistinctSlots = false
            return
        }
        if (count == 1) {
            cachedCommonAnchor = slotByUnitId.values.first()
            cachedHasDistinctSlots = false
            return
        }
        val keys = slotByUnitId.keys.toTypedArray()
        java.util.Arrays.sort(keys)
        var sx = 0.0
        var sy = 0.0
        var first: Position? = null
        var distinct = false
        for (i in keys.indices) {
            val p = slotByUnitId.getValue(keys[i])
            sx += p.x
            sy += p.y
            if (first == null) {
                first = p
            } else if (!distinct && hypot(p.x - first.x, p.y - first.y) > 1.0) {
                distinct = true
            }
        }
        cachedCommonAnchor = Position(sx / count, sy / count)
        cachedHasDistinctSlots = distinct
    }

    fun copyForFork(recycle: PatrolLegSpec? = null): PatrolLegSpec {
        ensureAnchorComputed()
        return (recycle?.takeIf { it.legId == legId } ?: PatrolLegSpec(legId)).also {
            it.slotByUnitId.syncOrdered(slotByUnitId)
            it.headingByUnitId.syncOrdered(headingByUnitId)
            it.cachedCommonAnchor = cachedCommonAnchor
            it.cachedHasDistinctSlots = cachedHasDistinctSlots
            it.anchorDirty = false
        }
    }
}

/**
 * Immutable historical arrival snapshot for one completed lap, shared by reference across
 * [CohortMissionRecord.copyForFork] so long patrols never deep-copy past laps on every step.
 */
internal class SealedLapLedger(
    val visitedLegIds: List<Int>,
    val arrivalsByLegId: Map<Int, Set<String>>,
)

internal class CohortMissionRecord(
    val missionId: Long,
    val actorPlayerId: String,
    val kind: CohortMissionKind,
    initialMembers: Set<String>,
    waypoints: List<Position> = emptyList(),
) {
    val key: CohortMissionKey = CohortMissionKey(actorPlayerId, missionId)
    val initialMemberIds = OrderedIds().apply { if (initialMembers.isNotEmpty()) addAll(initialMembers) }
    val activeMembers = OrderedIds().apply { if (initialMembers.isNotEmpty()) addAll(initialMembers) }
    var currentLegIndex: Int = 0
    var lapIndex: Int = 0
    var lastLegAdvanceStep: Long = -1L
    var nextPatrolLegId: Int = 0
    val arrivedUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val currentlyInZoneUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val individualArrivalCountByUnit: LinkedHashMap<String, Int> = LinkedHashMap()
    val sealedLaps: LinkedHashMap<Int, SealedLapLedger> = LinkedHashMap()
    val activeLapVisitedLegIds: ArrayList<Int> = ArrayList()
    val activeLapArrivalsByLegId: LinkedHashMap<Int, LinkedHashSet<String>> = LinkedHashMap()
    val unreachableUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val tempBlockedRevisionByUnit: LinkedHashMap<String, Long> = LinkedHashMap()
    val detachedReasons: LinkedHashMap<String, CohortDetachReason> = LinkedHashMap()
    val decoupledPacingUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val stragglerLagTicksByUnit: LinkedHashMap<String, Int> = LinkedHashMap()
    val waypoints: MutableList<Position> = ArrayList(waypoints)
    val patrolLegs: MutableList<PatrolLegSpec> = ArrayList()
    var rallyTier: RallyThresholdTier = RallyThresholdTier.STANDARD_85
    var rallyTimeoutSteps: Long? = null
    var rallyStartedStep: Long = -1L
    var rallyReleaseReason: RallyReleaseReason = RallyReleaseReason.WAITING
    var rallyEngagedCount: Int = 0
    var rallyMissingShortfallCount: Int = 0
    var rallyAnchor: Position? = waypoints.firstOrNull()
    var rallyApproachLinkId: String? = null
    var hasFormationSlots: Boolean = false

    fun allocatePatrolLegId(): Int = nextPatrolLegId++

    fun currentPatrolLeg(): PatrolLegSpec? =
        if (patrolLegs.isEmpty()) null else patrolLegs[currentLegIndex.coerceIn(0, patrolLegs.lastIndex)]

    fun currentStableLegId(): Int = currentPatrolLeg()?.legId ?: currentLegIndex

    fun syncWaypointsFromLegs() {
        if (patrolLegs.isEmpty()) return
        waypoints.clear()
        for (i in 0 until patrolLegs.size) {
            waypoints.add(patrolLegs[i].commonAnchor)
        }
    }

    fun recordRealArrival(unitId: String) {
        if (arrivedUnitIds.add(unitId)) {
            individualArrivalCountByUnit[unitId] = (individualArrivalCountByUnit[unitId] ?: 0) + 1
            val stableLegId = currentStableLegId()
            if (stableLegId !in activeLapVisitedLegIds) {
                activeLapVisitedLegIds.add(stableLegId)
            }
            activeLapArrivalsByLegId.getOrPut(stableLegId) { LinkedHashSet() }.add(unitId)
        }
    }

    fun sealCurrentLapAndAdvance() {
        val frozenArrivals = LinkedHashMap<Int, Set<String>>(activeLapArrivalsByLegId.size * 2)
        if (activeLapArrivalsByLegId.isNotEmpty()) for ((lid, units) in activeLapArrivalsByLegId) {
            frozenArrivals[lid] = java.util.Collections.unmodifiableSet(LinkedHashSet(units))
        }
        sealedLaps[lapIndex] = SealedLapLedger(
            visitedLegIds = java.util.Collections.unmodifiableList(ArrayList(activeLapVisitedLegIds)),
            arrivalsByLegId = java.util.Collections.unmodifiableMap(frozenArrivals),
        )
        activeLapVisitedLegIds.clear()
        activeLapArrivalsByLegId.clear()
        lapIndex++
    }

    fun visitedLegIdsForLap(lap: Int): List<Int> =
        if (lap == lapIndex) activeLapVisitedLegIds.toList() else sealedLaps[lap]?.visitedLegIds.orEmpty()

    fun realArrivalsForLapAndLegId(lap: Int, legId: Int): Set<String> =
        if (lap == lapIndex) {
            activeLapArrivalsByLegId[legId]?.toSet().orEmpty()
        } else {
            sealedLaps[lap]?.arrivalsByLegId?.get(legId).orEmpty()
        }

    fun realArrivalsForLapLeg(lap: Int, leg: Int): Set<String> {
        val stableLegId = if (patrolLegs.isNotEmpty()) {
            patrolLegs.getOrNull(leg)?.legId ?: return emptySet()
        } else {
            leg
        }
        return realArrivalsForLapAndLegId(lap, stableLegId)
    }

    fun copyForFork(recycle: CohortMissionRecord? = null): CohortMissionRecord {
        val copy = recycle?.takeIf { it.key == key && it.kind == kind }
            ?: CohortMissionRecord(missionId, actorPlayerId, kind, emptySet())
        copy.initialMemberIds.copyFrom(initialMemberIds)
        copy.activeMembers.copyFrom(activeMembers)
        copy.waypoints.overwriteFrom(waypoints)
        copy.currentLegIndex = currentLegIndex
        copy.lapIndex = lapIndex
        copy.lastLegAdvanceStep = lastLegAdvanceStep
        copy.nextPatrolLegId = nextPatrolLegId
        copy.arrivedUnitIds.syncOrdered(arrivedUnitIds)
        copy.currentlyInZoneUnitIds.syncOrdered(currentlyInZoneUnitIds)
        copy.individualArrivalCountByUnit.syncOrdered(individualArrivalCountByUnit)
        // Sealed historical laps are strictly immutable and shared by reference across CoW forks.
        copy.sealedLaps.syncOrdered(sealedLaps)
        copy.activeLapVisitedLegIds.overwriteFrom(activeLapVisitedLegIds)
        if (!copy.activeLapArrivalsByLegId.keys.sameOrder(activeLapArrivalsByLegId.keys)) copy.activeLapArrivalsByLegId.clear()
        if (activeLapArrivalsByLegId.isNotEmpty()) for ((lid, units) in activeLapArrivalsByLegId) {
            copy.activeLapArrivalsByLegId.getOrPut(lid) { LinkedHashSet() }.syncOrdered(units)
        }
        copy.unreachableUnitIds.syncOrdered(unreachableUnitIds)
        copy.tempBlockedRevisionByUnit.syncOrdered(tempBlockedRevisionByUnit)
        copy.detachedReasons.syncOrdered(detachedReasons)
        copy.decoupledPacingUnitIds.syncOrdered(decoupledPacingUnitIds)
        copy.stragglerLagTicksByUnit.syncOrdered(stragglerLagTicksByUnit)
        for (i in 0 until patrolLegs.size) {
            if (i == copy.patrolLegs.size) copy.patrolLegs.add(patrolLegs[i].copyForFork())
            else copy.patrolLegs[i] = patrolLegs[i].copyForFork(copy.patrolLegs[i])
        }
        copy.rallyTier = rallyTier
        copy.rallyTimeoutSteps = rallyTimeoutSteps
        copy.rallyStartedStep = rallyStartedStep
        copy.rallyReleaseReason = rallyReleaseReason
        copy.rallyEngagedCount = rallyEngagedCount
        copy.rallyMissingShortfallCount = rallyMissingShortfallCount
        copy.rallyAnchor = rallyAnchor
        copy.rallyApproachLinkId = rallyApproachLinkId
        copy.hasFormationSlots = hasFormationSlots
        while (copy.patrolLegs.size > patrolLegs.size) copy.patrolLegs.removeAt(copy.patrolLegs.lastIndex)
        return copy
    }

    fun toSummary(): CohortMissionSummary {
        val activeCount = activeMembers.size
        var unreachableCount = 0
        for (uid in unreachableUnitIds) {
            if (uid in activeMembers) unreachableCount++
        }
        val arrivedSource = if (kind == CohortMissionKind.RALLY_WAIT && rallyTier == RallyThresholdTier.FULL_100) {
            currentlyInZoneUnitIds
        } else {
            arrivedUnitIds
        }
        var arrived = 0
        for (uid in arrivedSource) {
            if (uid in activeMembers && uid !in unreachableUnitIds) arrived++
        }
        val effectiveCount = (activeCount - unreachableCount).coerceAtLeast(0)
        val inTransit = (effectiveCount - arrived).coerceAtLeast(0)
        return CohortMissionSummary(
            missionId = missionId,
            kind = kind,
            activeMemberCount = activeCount,
            arrivedCount = arrived,
            inTransitCount = inTransit,
            currentLegIndex = currentLegIndex,
            lapIndex = lapIndex,
            rallyTier = if (kind == CohortMissionKind.RALLY_WAIT) rallyTier else null,
            rallyReleaseReason = if (kind == CohortMissionKind.RALLY_WAIT) rallyReleaseReason else null,
            decoupledCount = decoupledPacingUnitIds.count { it in activeMembers },
            unreachableCount = unreachableCount,
            engagedCount = rallyEngagedCount,
            missingShortfallCount = rallyMissingShortfallCount,
            rallyAnchor = if (kind == CohortMissionKind.RALLY_WAIT) rallyAnchor else null,
            effectiveMemberCount = effectiveCount,
            isFormationDeployment = hasFormationSlots,
        )
    }
}

internal data class FormationHoldEntry(
    val slot: Position,
    val headingDeg: Double,
)

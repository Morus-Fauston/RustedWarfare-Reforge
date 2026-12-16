package com.rustedwarfare.reforge.core.sim.tactics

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
 * Per-leg patrol anchor & formation-slot map with lazy canonical (`unitId`-sorted) anchor reduction
 * so adding N members during batch creation stays O(N) instead of O(N^2) and yields bit-identical
 * anchors regardless of member insertion order.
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

    fun copyForFork(): PatrolLegSpec {
        ensureAnchorComputed()
        return PatrolLegSpec(
            legId = legId,
            slotByUnitId = LinkedHashMap(slotByUnitId),
            headingByUnitId = LinkedHashMap(headingByUnitId),
        ).also {
            it.cachedCommonAnchor = cachedCommonAnchor
            it.cachedHasDistinctSlots = cachedHasDistinctSlots
            it.anchorDirty = false
        }
    }
}

internal class CohortMissionRecord(
    val missionId: Long,
    val actorPlayerId: String,
    val kind: CohortMissionKind,
    initialMembers: Set<String>,
    waypoints: List<Position> = emptyList(),
) {
    val key: CohortMissionKey = CohortMissionKey(actorPlayerId, missionId)
    val initialMemberIds: LinkedHashSet<String> = LinkedHashSet(initialMembers)
    val activeMembers: LinkedHashSet<String> = LinkedHashSet(initialMembers)
    var currentLegIndex: Int = 0
    var lapIndex: Int = 0
    var lastLegAdvanceStep: Long = -1L
    var nextPatrolLegId: Int = 0
    val arrivedUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val currentlyInZoneUnitIds: LinkedHashSet<String> = LinkedHashSet()
    val individualArrivalCountByUnit: LinkedHashMap<String, Int> = LinkedHashMap()
    val realArrivalsByLapLeg: LinkedHashMap<Pair<Int, Int>, LinkedHashSet<String>> = LinkedHashMap()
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
    var hasFormationSlots: Boolean = false

    fun allocatePatrolLegId(): Int = nextPatrolLegId++

    fun currentPatrolLeg(): PatrolLegSpec? =
        if (patrolLegs.isEmpty()) null else patrolLegs[currentLegIndex.coerceIn(0, patrolLegs.lastIndex)]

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
            realArrivalsByLapLeg.getOrPut(lapIndex to currentLegIndex) { LinkedHashSet() }.add(unitId)
        }
    }

    fun realArrivalsForLapLeg(lap: Int, leg: Int): Set<String> =
        realArrivalsByLapLeg[lap to leg]?.toSet().orEmpty()

    fun copyForFork(): CohortMissionRecord =
        CohortMissionRecord(missionId, actorPlayerId, kind, initialMemberIds, waypoints).also { copy ->
            copy.activeMembers.clear()
            copy.activeMembers.addAll(activeMembers)
            copy.currentLegIndex = currentLegIndex
            copy.lapIndex = lapIndex
            copy.lastLegAdvanceStep = lastLegAdvanceStep
            copy.nextPatrolLegId = nextPatrolLegId
            copy.arrivedUnitIds.addAll(arrivedUnitIds)
            copy.currentlyInZoneUnitIds.addAll(currentlyInZoneUnitIds)
            copy.individualArrivalCountByUnit.putAll(individualArrivalCountByUnit)
            for ((lapLeg, units) in realArrivalsByLapLeg) {
                copy.realArrivalsByLapLeg[lapLeg] = LinkedHashSet(units)
            }
            copy.unreachableUnitIds.addAll(unreachableUnitIds)
            copy.tempBlockedRevisionByUnit.putAll(tempBlockedRevisionByUnit)
            copy.detachedReasons.putAll(detachedReasons)
            copy.decoupledPacingUnitIds.addAll(decoupledPacingUnitIds)
            copy.stragglerLagTicksByUnit.putAll(stragglerLagTicksByUnit)
            for (i in 0 until patrolLegs.size) {
                copy.patrolLegs.add(patrolLegs[i].copyForFork())
            }
            copy.rallyTier = rallyTier
            copy.rallyTimeoutSteps = rallyTimeoutSteps
            copy.rallyStartedStep = rallyStartedStep
            copy.rallyReleaseReason = rallyReleaseReason
            copy.rallyEngagedCount = rallyEngagedCount
            copy.rallyMissingShortfallCount = rallyMissingShortfallCount
            copy.rallyAnchor = rallyAnchor
            copy.hasFormationSlots = hasFormationSlots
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

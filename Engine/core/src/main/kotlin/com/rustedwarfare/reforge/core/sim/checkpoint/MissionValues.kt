package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal fun StateWriter.writeCohortMissionRegistry(value: CohortMissionRegistry) {
    stream.map(value.nextMissionIdByPlayer.toSortedMap()) { key, item -> stream.string(key); stream.long(item) }
    stream.map(value.revisionByPlayer.toSortedMap()) { key, item -> stream.string(key); stream.long(item) }
    stream.map(value.nextAutoBatchSeqByPlayer.toSortedMap()) { key, item -> stream.string(key); stream.long(item) }
    stream.map(value.nextSubmissionSeqByPlayer.toSortedMap()) { key, item -> stream.string(key); stream.long(item) }
    stream.map(value.missions) { key, item -> writeCohortMissionKey(key); writeCohortMissionRecord(item) }
    stream.map(value.unitToMissionKey.toSortedMap()) { key, item -> stream.string(key); writeCohortMissionKey(item) }
    stream.list(value.pendingGroupSingletons.entries.sortedBy { it.value.actionId }) { entry -> group(entry.key); writePendingCohortUnit(entry.value) }
    stream.list(value.activeGroupMissions.entries.sortedBy { it.value.key.toString() }) { entry -> group(entry.key); writeActiveBatchBinding(entry.value) }
    stream.map(value.pendingBatchSingletons.toSortedMap(compareBy({ it.ownerPlayerId }, { it.batchId }))) { key, item -> writeBatchScopeKey(key); writePendingCohortUnit(item) }
    stream.map(value.activeBatchMissions.toSortedMap(compareBy({ it.ownerPlayerId }, { it.batchId }))) { key, item -> writeBatchScopeKey(key); writeActiveBatchBinding(item) }
    stream.map(value.activePatrolAppendLegs.toSortedMap(compareBy({ it.batchKey.ownerPlayerId }, { it.batchKey.batchId }, { it.missionKey.ownerPlayerId }, { it.missionKey.missionId }))) { key, item -> writePatrolAppendScopeKey(key); writePatrolAppendBinding(item) }
    stream.map(value.formationHoldByUnit) { key, item -> stream.string(key); writeFormationHoldEntry(item) }
}

internal fun StateReader.readCohortMissionRegistry(): CohortMissionRegistry = CohortMissionRegistry(
    nextMissionIdByPlayer = stream.map { stream.string() to stream.long() },
    revisionByPlayer = stream.map { stream.string() to stream.long() },
    nextAutoBatchSeqByPlayer = stream.map { stream.string() to stream.long() },
    nextSubmissionSeqByPlayer = stream.map { stream.string() to stream.long() },
    missions = stream.map { readCohortMissionKey() to readCohortMissionRecord() },
    unitToMissionKey = stream.map { stream.string() to readCohortMissionKey() },
    pendingGroupSingletons = java.util.IdentityHashMap(stream.map { group() to readPendingCohortUnit() }),
    activeGroupMissions = java.util.IdentityHashMap(stream.map { group() to readActiveBatchBinding() }),
    pendingBatchSingletons = stream.map { readBatchScopeKey() to readPendingCohortUnit() },
    activeBatchMissions = stream.map { readBatchScopeKey() to readActiveBatchBinding() },
    activePatrolAppendLegs = stream.map { readPatrolAppendScopeKey() to readPatrolAppendBinding() },
    formationHoldByUnit = stream.map { stream.string() to readFormationHoldEntry() },
)

internal fun StateWriter.writeCohortMissionKey(value: CohortMissionKey) {
    stream.string(value.ownerPlayerId)
    stream.long(value.missionId)
}

internal fun StateReader.readCohortMissionKey(): CohortMissionKey = CohortMissionKey(
    ownerPlayerId = stream.string(),
    missionId = stream.long(),
)

internal fun StateWriter.writeCohortMissionRecord(value: CohortMissionRecord) {
    stream.long(value.missionId)
    stream.string(value.actorPlayerId)
    stream.int(value.kind.ordinal)
    stream.list(value.initialMemberIds) { item -> stream.string(item) }
    stream.list(value.waypoints) { item -> writePosition(item) }
    stream.list(value.activeMembers) { item -> stream.string(item) }
    stream.int(value.currentLegIndex)
    stream.int(value.lapIndex)
    stream.long(value.lastLegAdvanceStep)
    stream.int(value.nextPatrolLegId)
    stream.list(value.arrivedUnitIds) { item -> stream.string(item) }
    stream.list(value.currentlyInZoneUnitIds) { item -> stream.string(item) }
    stream.map(value.individualArrivalCountByUnit) { key, item -> stream.string(key); stream.int(item) }
    stream.map(value.sealedLaps) { key, item -> stream.int(key); writeSealedLapLedger(item) }
    stream.list(value.activeLapVisitedLegIds) { item -> stream.int(item) }
    stream.map(value.activeLapArrivalsByLegId) { key, item -> stream.int(key); stream.list(item) { item1 -> stream.string(item1) } }
    stream.list(value.unreachableUnitIds) { item -> stream.string(item) }
    stream.map(value.tempBlockedRevisionByUnit) { key, item -> stream.string(key); stream.long(item) }
    stream.map(value.detachedReasons) { key, item -> stream.string(key); stream.int(item.ordinal) }
    stream.list(value.decoupledPacingUnitIds) { item -> stream.string(item) }
    stream.map(value.stragglerLagTicksByUnit) { key, item -> stream.string(key); stream.int(item) }
    stream.list(value.patrolLegs) { item -> writePatrolLegSpec(item) }
    stream.int(value.rallyTier.ordinal)
    optional(value.rallyTimeoutSteps) { item -> stream.long(item) }
    stream.long(value.rallyStartedStep)
    stream.int(value.rallyReleaseReason.ordinal)
    stream.int(value.rallyEngagedCount)
    stream.int(value.rallyMissingShortfallCount)
    optional(value.rallyAnchor) { item -> writePosition(item) }
    optional(value.rallyApproachLinkId) { item -> stream.string(item) }
    stream.boolean(value.hasFormationSlots)
}

internal fun StateReader.readCohortMissionRecord(): CohortMissionRecord = CohortMissionRecord(
    missionId = stream.long(),
    actorPlayerId = stream.string(),
    kind = stream.ordinal(CohortMissionKind.entries),
    initialMembers = LinkedHashSet(stream.list { stream.string() }),
    waypoints = stream.list { readPosition() },
).also { value ->
    value.activeMembers.clear()
    value.activeMembers.addAll(LinkedHashSet(stream.list { stream.string() }))
    value.currentLegIndex = stream.int()
    value.lapIndex = stream.int()
    value.lastLegAdvanceStep = stream.long()
    value.nextPatrolLegId = stream.int()
    value.arrivedUnitIds.clear()
    value.arrivedUnitIds.addAll(LinkedHashSet(stream.list { stream.string() }))
    value.currentlyInZoneUnitIds.clear()
    value.currentlyInZoneUnitIds.addAll(LinkedHashSet(stream.list { stream.string() }))
    value.individualArrivalCountByUnit.clear()
    value.individualArrivalCountByUnit.putAll(stream.map { stream.string() to stream.int() })
    value.sealedLaps.clear()
    value.sealedLaps.putAll(stream.map { stream.int() to readSealedLapLedger() })
    value.activeLapVisitedLegIds.clear()
    value.activeLapVisitedLegIds.addAll(ArrayList(stream.list { stream.int() }))
    value.activeLapArrivalsByLegId.clear()
    value.activeLapArrivalsByLegId.putAll(stream.map { stream.int() to LinkedHashSet(stream.list { stream.string() }) })
    value.unreachableUnitIds.clear()
    value.unreachableUnitIds.addAll(LinkedHashSet(stream.list { stream.string() }))
    value.tempBlockedRevisionByUnit.clear()
    value.tempBlockedRevisionByUnit.putAll(stream.map { stream.string() to stream.long() })
    value.detachedReasons.clear()
    value.detachedReasons.putAll(stream.map { stream.string() to stream.ordinal(CohortDetachReason.entries) })
    value.decoupledPacingUnitIds.clear()
    value.decoupledPacingUnitIds.addAll(LinkedHashSet(stream.list { stream.string() }))
    value.stragglerLagTicksByUnit.clear()
    value.stragglerLagTicksByUnit.putAll(stream.map { stream.string() to stream.int() })
    value.patrolLegs.clear()
    value.patrolLegs.addAll(stream.list { readPatrolLegSpec() }.toMutableList())
    value.rallyTier = stream.ordinal(RallyThresholdTier.entries)
    value.rallyTimeoutSteps = optional { stream.long() }
    value.rallyStartedStep = stream.long()
    value.rallyReleaseReason = stream.ordinal(RallyReleaseReason.entries)
    value.rallyEngagedCount = stream.int()
    value.rallyMissingShortfallCount = stream.int()
    value.rallyAnchor = optional { readPosition() }
    value.rallyApproachLinkId = optional { stream.string() }
    value.hasFormationSlots = stream.boolean()
}

internal fun StateWriter.writePendingCohortUnit(value: CohortMissionRegistry.PendingCohortUnit) {
    stream.string(value.unitId)
    stream.string(value.actorPlayerId)
    stream.int(value.kind.ordinal)
    stream.string(value.actionId)
    optional(value.target) { item -> writePosition(item) }
    optional(value.heading) { item -> stream.double(item) }
    stream.boolean(value.batchAppend)
    stream.boolean(value.queuedBehindPrior)
    stream.int(value.rallyTier.ordinal)
    optional(value.rallyTimeoutSteps) { item -> stream.long(item) }
}

internal fun StateReader.readPendingCohortUnit(): CohortMissionRegistry.PendingCohortUnit = CohortMissionRegistry.PendingCohortUnit(
    unitId = stream.string(),
    actorPlayerId = stream.string(),
    kind = stream.ordinal(CohortMissionKind.entries),
    actionId = stream.string(),
    target = optional { readPosition() },
    heading = optional { stream.double() },
    batchAppend = stream.boolean(),
    queuedBehindPrior = stream.boolean(),
    rallyTier = stream.ordinal(RallyThresholdTier.entries),
    rallyTimeoutSteps = optional { stream.long() },
)

internal fun StateWriter.writeActiveBatchBinding(value: CohortMissionRegistry.ActiveBatchBinding) {
    writeCohortMissionKey(value.key)
    stream.int(value.kind.ordinal)
    stream.boolean(value.batchAppend)
    stream.int(value.rallyTier.ordinal)
    optional(value.rallyTimeoutSteps) { item -> stream.long(item) }
}

internal fun StateReader.readActiveBatchBinding(): CohortMissionRegistry.ActiveBatchBinding = CohortMissionRegistry.ActiveBatchBinding(
    key = readCohortMissionKey(),
    kind = stream.ordinal(CohortMissionKind.entries),
    batchAppend = stream.boolean(),
    rallyTier = stream.ordinal(RallyThresholdTier.entries),
    rallyTimeoutSteps = optional { stream.long() },
)

internal fun StateWriter.writeBatchScopeKey(value: BatchScopeKey) {
    stream.string(value.ownerPlayerId)
    stream.string(value.batchId)
}

internal fun StateReader.readBatchScopeKey(): BatchScopeKey = BatchScopeKey(
    ownerPlayerId = stream.string(),
    batchId = stream.string(),
)

internal fun StateWriter.writePatrolAppendScopeKey(value: CohortMissionRegistry.PatrolAppendScopeKey) {
    writeBatchScopeKey(value.batchKey)
    writeCohortMissionKey(value.missionKey)
}

internal fun StateReader.readPatrolAppendScopeKey(): CohortMissionRegistry.PatrolAppendScopeKey = CohortMissionRegistry.PatrolAppendScopeKey(
    batchKey = readBatchScopeKey(),
    missionKey = readCohortMissionKey(),
)

internal fun StateWriter.writePatrolAppendBinding(value: CohortMissionRegistry.PatrolAppendBinding) {
    writeCohortMissionKey(value.missionKey)
    stream.int(value.legIndex)
    stream.int(value.legId)
}

internal fun StateReader.readPatrolAppendBinding(): CohortMissionRegistry.PatrolAppendBinding = CohortMissionRegistry.PatrolAppendBinding(
    missionKey = readCohortMissionKey(),
    legIndex = stream.int(),
    legId = stream.int(),
)

internal fun StateWriter.writeFormationHoldEntry(value: FormationHoldEntry) {
    writePosition(value.slot)
    stream.double(value.headingDeg)
}

internal fun StateReader.readFormationHoldEntry(): FormationHoldEntry = FormationHoldEntry(
    slot = readPosition(),
    headingDeg = stream.double(),
)

internal fun StateWriter.writeSealedLapLedger(value: SealedLapLedger) {
    stream.list(value.visitedLegIds) { item -> stream.int(item) }
    stream.map(value.arrivalsByLegId) { key, item -> stream.int(key); stream.list(item) { item1 -> stream.string(item1) } }
}

internal fun StateReader.readSealedLapLedger(): SealedLapLedger = SealedLapLedger(
    visitedLegIds = stream.list { stream.int() },
    arrivalsByLegId = stream.map { stream.int() to LinkedHashSet(stream.list { stream.string() }) },
)

internal fun StateWriter.writePatrolLegSpec(value: PatrolLegSpec) {
    stream.int(value.legId)
    stream.map(value.slotByUnitId) { key, item -> stream.string(key); writePosition(item) }
    stream.map(value.headingByUnitId) { key, item -> stream.string(key); stream.double(item) }
}

internal fun StateReader.readPatrolLegSpec(): PatrolLegSpec = PatrolLegSpec(
    legId = stream.int(),
    slotByUnitId = stream.map { stream.string() to readPosition() },
    headingByUnitId = stream.map { stream.string() to stream.double() },
)

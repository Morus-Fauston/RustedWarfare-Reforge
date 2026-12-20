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

internal fun StateWriter.writeBasicSkirmishAiController(value: BasicSkirmishAiController) {
    stream.long(value.economyPeriodSteps)
    stream.long(value.tacticalPeriodSteps)
    stream.long(value.economyPhaseOffset)
    stream.long(value.tacticalPhaseOffset)
    optional(value.pendingScheduledStep) { item -> stream.long(item) }
}

internal fun StateReader.restoreBasicSkirmishAiController(value: BasicSkirmishAiController) {
    value.economyPeriodSteps = stream.long()
    value.tacticalPeriodSteps = stream.long()
    value.economyPhaseOffset = stream.long()
    value.tacticalPhaseOffset = stream.long()
    value.pendingScheduledStep = optional { stream.long() }
}

internal fun StateWriter.writeAiReachabilityAndGeometry(value: AiReachabilityAndGeometry) {
    stream.map(value.factoryExitWaitSinceStep) { key, item -> stream.string(key); stream.long(item) }
}

internal fun StateReader.restoreAiReachabilityAndGeometry(value: AiReachabilityAndGeometry) {
    value.factoryExitWaitSinceStep.clear()
    value.factoryExitWaitSinceStep.putAll(stream.map { stream.string() to stream.long() })
}

internal fun StateWriter.writeAiNonceSequence(value: AiNonceSequence) {
    stream.long(value.counter)
}

internal fun StateReader.restoreAiNonceSequence(value: AiNonceSequence) {
    value.counter = stream.long()
}

internal fun StateWriter.writeAiConstructionDispatcher(value: AiConstructionDispatcher) {
    stream.map(value.pendingBuildsByBuilderId) { key, item -> stream.string(key); writePendingBuildIntent(item) }
    stream.map(value.siteFailureCounts.toSortedMap()) { key, item -> stream.long(key); stream.int(item) }
    stream.map(value.siteCooldownUntilStep.toSortedMap()) { key, item -> stream.long(key); stream.long(item) }
}

internal fun StateReader.restoreAiConstructionDispatcher(value: AiConstructionDispatcher) {
    value.pendingBuildsByBuilderId.clear()
    value.pendingBuildsByBuilderId.putAll(stream.map { stream.string() to readPendingBuildIntent() })
    value.siteFailureCounts.clear()
    value.siteFailureCounts.putAll(stream.map { stream.long() to stream.int() })
    value.siteCooldownUntilStep.clear()
    value.siteCooldownUntilStep.putAll(stream.map { stream.long() to stream.long() })
}

internal fun StateWriter.writeAiFactoryProductionDirector(value: AiFactoryProductionDirector) {
    stream.map(value.lastRallyFrontTargetByFactory.toSortedMap()) { key, item -> stream.string(key); optional(item) { item1 -> writePosition(item1) } }
    stream.int(value.factoryTurnCursor)
    stream.map(value.reservedNextProductByFactoryId.toSortedMap()) { key, item -> stream.string(key); writeHeldProductReservation(item) }
}

internal fun StateReader.restoreAiFactoryProductionDirector(value: AiFactoryProductionDirector) {
    value.lastRallyFrontTargetByFactory.clear()
    value.lastRallyFrontTargetByFactory.putAll(stream.map { stream.string() to optional { readPosition() } })
    value.factoryTurnCursor = stream.int()
    value.reservedNextProductByFactoryId.clear()
    value.reservedNextProductByFactoryId.putAll(stream.map { stream.string() to readHeldProductReservation() })
}

internal fun StateWriter.writeAiEconomyExpansionPolicy(value: AiEconomyExpansionPolicy) {
    optional(value.cachedDomainProfile) { item -> writeAiDomainProfile(item) }
    stream.long(value.lastDomainRefreshStep)
    stream.int(value.lastActiveHostileSignature)
}

internal fun StateReader.restoreAiEconomyExpansionPolicy(value: AiEconomyExpansionPolicy) {
    value.cachedDomainProfile = optional { readAiDomainProfile() }
    value.lastDomainRefreshStep = stream.long()
    value.lastActiveHostileSignature = stream.int()
}

internal fun StateWriter.writeAiTacticalSquadCoordinator(value: AiTacticalSquadCoordinator) {
    stream.int(value.squadLimit)
    stream.map(value.squadOrdersByUnitId) { key, item -> stream.string(key); writeSquadOrderRecord(item) }
    stream.int(value.lastStagingCount)
    stream.long(value.stagingUnchangedSinceStep)
    stream.long(value.lastOffensiveDispatchStep)
    stream.int(value.freshOffensiveWavesDispatched)
}

internal fun StateReader.restoreAiTacticalSquadCoordinator(value: AiTacticalSquadCoordinator) {
    value.squadLimit = stream.int()
    value.squadOrdersByUnitId.clear()
    value.squadOrdersByUnitId.putAll(stream.map { stream.string() to readSquadOrderRecord() })
    value.lastStagingCount = stream.int()
    value.stagingUnchangedSinceStep = stream.long()
    value.lastOffensiveDispatchStep = stream.long()
    value.freshOffensiveWavesDispatched = stream.int()
}

internal fun StateWriter.writeAiIntelAndThreatTracker(value: AiIntelAndThreatTracker) {
    stream.map(value.rememberedContacts) { key, item -> stream.long(key); writeRememberedEnemyContact(item) }
    stream.map(value.clearedSpawnCooldownUntil) { key, item -> stream.long(key); stream.long(item) }
    stream.map(value.sectorVisitedUntilStep) { key, item -> stream.int(key); stream.long(item) }
    stream.int(value.sectorSweepCursor)
    stream.int(value.fogCursor)
    stream.double(value.smoothedAirThreat)
    stream.double(value.smoothedSubThreat)
    writeAiTacticalProductionHints(value.latestHints)
}

internal fun StateReader.restoreAiIntelAndThreatTracker(value: AiIntelAndThreatTracker) {
    value.rememberedContacts.clear()
    value.rememberedContacts.putAll(stream.map { stream.long() to readRememberedEnemyContact() })
    value.clearedSpawnCooldownUntil.clear()
    value.clearedSpawnCooldownUntil.putAll(stream.map { stream.long() to stream.long() })
    value.sectorVisitedUntilStep.clear()
    value.sectorVisitedUntilStep.putAll(stream.map { stream.int() to stream.long() })
    value.sectorSweepCursor = stream.int()
    value.fogCursor = stream.int()
    value.smoothedAirThreat = stream.double()
    value.smoothedSubThreat = stream.double()
    value.latestHints = readAiTacticalProductionHints()
}

internal fun StateWriter.writeTacticalSectorMap(value: TacticalSectorMap) {
    stream.values(value.occupied)
    stream.int(value.occupiedCount)
    stream.list(value.defenses.asList()) { item -> optional(item) { item1 -> writePosition(item1) } }
    stream.values(value.ground)
    stream.values(value.air)
    stream.values(value.water)
    stream.values(value.seen)
    stream.values(value.losses)
    stream.values(value.damagedAt)
    stream.values(value.resistance)
    stream.values(value.setbackAt)
    stream.list(value.setbackTile.asList()) { item -> optional(item) { item1 -> writePosition(item1) } }
    stream.values(value.defenseAtSetback)
    stream.map(value.contacts) { key, item -> stream.string(key); writeContact(item) }
    stream.map(value.friends) { key, item -> stream.string(key); writeFriendly(item) }
    stream.list(value.carried.sorted()) { item -> stream.string(item) }
    stream.list(value.contested) { item -> stream.int(item) }
    stream.long(value.fullSight)
    stream.long(value.step)
    stream.int(value.projectedTiles)
    stream.int(value.candidates)
    stream.int(value.routeSamples)
    stream.int(value.queries)
}

internal fun StateReader.restoreTacticalSectorMap(value: TacticalSectorMap) {
    stream.readIntArray().also { require(it.size == value.occupied.size); it.copyInto(value.occupied) }
    value.occupiedCount = stream.int()
    stream.list { optional { readPosition() } }.toTypedArray().also { require(it.size == value.defenses.size); it.copyInto(value.defenses) }
    stream.readDoubleArray().also { require(it.size == value.ground.size); it.copyInto(value.ground) }
    stream.readDoubleArray().also { require(it.size == value.air.size); it.copyInto(value.air) }
    stream.readDoubleArray().also { require(it.size == value.water.size); it.copyInto(value.water) }
    stream.readLongArray().also { require(it.size == value.seen.size); it.copyInto(value.seen) }
    stream.readDoubleArray().also { require(it.size == value.losses.size); it.copyInto(value.losses) }
    stream.readLongArray().also { require(it.size == value.damagedAt.size); it.copyInto(value.damagedAt) }
    stream.readDoubleArray().also { require(it.size == value.resistance.size); it.copyInto(value.resistance) }
    stream.readLongArray().also { require(it.size == value.setbackAt.size); it.copyInto(value.setbackAt) }
    stream.list { optional { readPosition() } }.toTypedArray().also { require(it.size == value.setbackTile.size); it.copyInto(value.setbackTile) }
    stream.readDoubleArray().also { require(it.size == value.defenseAtSetback.size); it.copyInto(value.defenseAtSetback) }
    value.contacts.clear()
    value.contacts.putAll(stream.map { stream.string() to readContact() })
    value.friends.clear()
    value.friends.putAll(stream.map { stream.string() to readFriendly() })
    value.carried.clear()
    value.carried.addAll(LinkedHashSet(stream.list { stream.string() }))
    value.contested.clear()
    value.contested.addAll(LinkedHashSet(stream.list { stream.int() }))
    value.fullSight = stream.long()
    value.step = stream.long()
    value.projectedTiles = stream.int()
    value.candidates = stream.int()
    value.routeSamples = stream.int()
    value.queries = stream.int()
}

internal fun StateWriter.writeAttackWaveTracker(value: AttackWaveTracker) {
    stream.list(value.waves) { item -> writeWave(item) }
    stream.list(value.events) { item -> writeRouteEvent(item) }
    stream.map(value.blocked) { key, item -> stream.int(key); writeBlockedApproach(item) }
    optional(value.pendingRecon) { item -> writeBlockedApproach(item) }
}

internal fun StateReader.restoreAttackWaveTracker(value: AttackWaveTracker) {
    value.waves.clear()
    value.waves.addAll(ArrayList(stream.list { readWave() }))
    value.events.clear()
    value.events.addAll(ArrayList(stream.list { readRouteEvent() }))
    value.blocked.clear()
    value.blocked.putAll(stream.map { stream.int() to readBlockedApproach() })
    value.pendingRecon = optional { readBlockedApproach() }
}

internal fun StateWriter.writeAiSquadMissions(value: AiSquadMissions) {
    stream.int(value.rallyTier.ordinal)
    stream.list(value.returning) { item -> stream.string(item) }
    stream.list(value.guards) { item -> stream.string(item) }
    stream.map(value.active) { key, item -> stream.string(key); writeMarch(item) }
    stream.map(value.roles) { key, item -> stream.string(key); writeSquadStatus(item) }
}

internal fun StateReader.restoreAiSquadMissions(value: AiSquadMissions) {
    value.rallyTier = stream.ordinal(RallyThresholdTier.entries)
    value.returning.clear()
    value.returning.addAll(LinkedHashSet(stream.list { stream.string() }))
    value.guards.clear()
    value.guards.addAll(LinkedHashSet(stream.list { stream.string() }))
    value.active.clear()
    value.active.putAll(stream.map { stream.string() to readMarch() })
    value.roles.clear()
    value.roles.putAll(stream.map { stream.string() to readSquadStatus() })
}

internal fun StateWriter.writeAiDefenseAndScoutingDriver(value: AiDefenseAndScoutingDriver) {
    stream.map(value.scoutOrdersByUnitId) { key, item -> stream.string(key); writeScoutOrderRecord(item) }
}

internal fun StateReader.restoreAiDefenseAndScoutingDriver(value: AiDefenseAndScoutingDriver) {
    value.scoutOrdersByUnitId.clear()
    value.scoutOrdersByUnitId.putAll(stream.map { stream.string() to readScoutOrderRecord() })
}

internal fun StateWriter.writeAiSpecialOrdnanceAndSlotDirector(value: AiSpecialOrdnanceAndSlotDirector) {
    stream.map(value.lastSubDepthOrderStep) { key, item -> stream.string(key); stream.long(item) }
    stream.long(value.lastNukeLaunchStep)
}

internal fun StateReader.restoreAiSpecialOrdnanceAndSlotDirector(value: AiSpecialOrdnanceAndSlotDirector) {
    value.lastSubDepthOrderStep.clear()
    value.lastSubDepthOrderStep.putAll(stream.map { stream.string() to stream.long() })
    value.lastNukeLaunchStep = stream.long()
}

internal fun StateWriter.writeAiFieldMaintenanceAndRetreatDirector(value: AiFieldMaintenanceAndRetreatDirector) {
    stream.map(value.retreatingUnitsSinceStep) { key, item -> stream.string(key); stream.long(item) }
    stream.map(value.bestRepairRatio.toSortedMap()) { key, item -> stream.string(key); stream.double(item) }
    stream.map(value.lastRetreatMoveStep) { key, item -> stream.string(key); stream.long(item) }
    stream.long(value.nonceCounter)
}

internal fun StateReader.restoreAiFieldMaintenanceAndRetreatDirector(value: AiFieldMaintenanceAndRetreatDirector) {
    value.retreatingUnitsSinceStep.clear()
    value.retreatingUnitsSinceStep.putAll(stream.map { stream.string() to stream.long() })
    value.bestRepairRatio.clear()
    value.bestRepairRatio.putAll(stream.map { stream.string() to stream.double() })
    value.lastRetreatMoveStep.clear()
    value.lastRetreatMoveStep.putAll(stream.map { stream.string() to stream.long() })
    value.nonceCounter = stream.long()
}

internal fun StateWriter.writeOffensiveRoutePlanner(value: OffensiveRoutePlanner) {
    stream.double(value.flanking)
}

internal fun StateReader.restoreOffensiveRoutePlanner(value: OffensiveRoutePlanner) {
    value.flanking = stream.double()
}

internal fun StateWriter.writeAiSessionHost(value: AiSessionHost) {
    stream.map(value.actionSequenceBySeat.toSortedMap()) { key, item -> stream.string(key); stream.long(item) }
}

internal fun StateReader.restoreAiSessionHost(value: AiSessionHost) {
    value.actionSequenceBySeat.clear()
    value.actionSequenceBySeat.putAll(stream.map { stream.string() to stream.long() })
}

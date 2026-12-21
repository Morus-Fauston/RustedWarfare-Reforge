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

internal fun StateWriter.writeDecisionAuditRecord(value: DecisionAuditRecord) {
    stream.long(value.step)
    stream.long(value.observedStep)
    stream.string(value.playerId)
    optional(value.difficulty) { item -> stream.int(item.ordinal) }
    optional(value.personality) { item -> stream.int(item.ordinal) }
    stream.int(value.ownUnits)
    stream.int(value.visibleEnemies)
    optional(value.credits) { item -> stream.double(item) }
    stream.map(value.phases.toSortedMap()) { key, item -> stream.int(key.ordinal); stream.int(item) }
    stream.int(value.reason.ordinal)
    stream.list(value.reasons) { item -> stream.int(item.ordinal) }
    optional(value.target) { item -> writePosition(item) }
    stream.list(value.candidates) { item -> writeDecisionCandidate(item) }
    stream.list(value.actionIds) { item -> stream.string(item) }
    stream.int(value.accepted)
    stream.int(value.rejected)
    stream.int(value.commands)
    stream.int(value.deferred)
}

internal fun StateReader.readDecisionAuditRecord(): DecisionAuditRecord = DecisionAuditRecord(
    step = stream.long(),
    observedStep = stream.long(),
    playerId = stream.string(),
    difficulty = optional { stream.ordinal(BasicAiDifficulty.entries) },
    personality = optional { stream.ordinal(AiPersonality.entries) },
    ownUnits = stream.int(),
    visibleEnemies = stream.int(),
    credits = optional { stream.double() },
    phases = java.util.Collections.unmodifiableMap(stream.map { stream.ordinal(SquadPhase.entries) to stream.int() }),
    reason = stream.ordinal(DecisionReason.entries),
    reasons = immutable(stream.list { stream.ordinal(DecisionReason.entries) }),
    target = optional { readPosition() },
    candidates = immutable(stream.list { readDecisionCandidate() }),
    actionIds = immutable(stream.list { stream.string() }),
    accepted = stream.int(),
    rejected = stream.int(),
    commands = stream.int(),
    deferred = stream.int(),
)

internal fun StateWriter.writeBasicAiProfile(value: BasicAiProfile) {
    stream.int(value.difficulty.ordinal)
    stream.double(value.economyCadenceSeconds)
    stream.double(value.tacticalCadenceSeconds)
    stream.int(value.maxTechTier.ordinal)
    stream.boolean(value.allowExperimentalUnits)
    stream.boolean(value.allowOffensiveNukes)
    stream.boolean(value.allowAntiNuke)
    stream.int(value.targetBuilders)
    stream.int(value.highFundsBonusBuilders)
    stream.int(value.maxExtractors)
    stream.int(value.maxExtractorUpgradeDepth)
    stream.int(value.targetBaseFactories)
    stream.int(value.highFundsBonusFactories)
    stream.int(value.targetPassiveGenerators)
    stream.int(value.targetAntiAirTurrets)
    stream.int(value.targetGroundTurrets)
    stream.int(value.targetRepairBays)
    stream.double(value.emergencyReserveCredits)
    stream.double(value.excessBufferWindowSeconds)
    stream.int(value.maxFactoryQueueDepth)
    stream.int(value.highFundsFactoryQueueDepth)
    stream.int(value.squadMinUnits)
    stream.double(value.squadMinTotalValue)
    stream.int(value.scoutCount)
    stream.boolean(value.enableThreatAntiAirBoost)
    stream.boolean(value.enableDomainCounterComposition)
    stream.boolean(value.enableActiveBuilderMaintenance)
    stream.boolean(value.enableHardUnitRetreatRepair)
    stream.double(value.waveEscalationStepMultiplier)
    stream.int(value.maxWaveEscalationSteps)
    stream.double(value.extractorUpgradeSurplusMultiplier)
    stream.int(value.maxUpgradedExtractors)
    stream.int(value.maxFactoryUpgradeDepth)
    stream.int(value.maxUpgradedFactories)
    stream.long(value.maxCombatUnitCost)
    stream.int(value.personality.ordinal)
}

internal fun StateReader.readBasicAiProfile(): BasicAiProfile = BasicAiProfile(
    difficulty = stream.ordinal(BasicAiDifficulty.entries),
    economyCadenceSeconds = stream.double(),
    tacticalCadenceSeconds = stream.double(),
    maxTechTier = stream.ordinal(AiUnitTier.entries),
    allowExperimentalUnits = stream.boolean(),
    allowOffensiveNukes = stream.boolean(),
    allowAntiNuke = stream.boolean(),
    targetBuilders = stream.int(),
    highFundsBonusBuilders = stream.int(),
    maxExtractors = stream.int(),
    maxExtractorUpgradeDepth = stream.int(),
    targetBaseFactories = stream.int(),
    highFundsBonusFactories = stream.int(),
    targetPassiveGenerators = stream.int(),
    targetAntiAirTurrets = stream.int(),
    targetGroundTurrets = stream.int(),
    targetRepairBays = stream.int(),
    emergencyReserveCredits = stream.double(),
    excessBufferWindowSeconds = stream.double(),
    maxFactoryQueueDepth = stream.int(),
    highFundsFactoryQueueDepth = stream.int(),
    squadMinUnits = stream.int(),
    squadMinTotalValue = stream.double(),
    scoutCount = stream.int(),
    enableThreatAntiAirBoost = stream.boolean(),
    enableDomainCounterComposition = stream.boolean(),
    enableActiveBuilderMaintenance = stream.boolean(),
    enableHardUnitRetreatRepair = stream.boolean(),
    waveEscalationStepMultiplier = stream.double(),
    maxWaveEscalationSteps = stream.int(),
    extractorUpgradeSurplusMultiplier = stream.double(),
    maxUpgradedExtractors = stream.int(),
    maxFactoryUpgradeDepth = stream.int(),
    maxUpgradedFactories = stream.int(),
    maxCombatUnitCost = stream.long(),
    personality = stream.ordinal(AiPersonality.entries),
)

internal fun StateWriter.writeAiPlacementConfig(value: AiPlacementConfig) {
    stream.int(value.factoryExitClearanceTiles)
    stream.int(value.seaAndExperimentalExitClearanceTiles)
    stream.int(value.minMainWaterCells)
    stream.int(value.allyCourtesyRadiusTiles)
    stream.double(value.allyCourtesyRatio)
    stream.int(value.maxSearchRingTiles)
}

internal fun StateReader.readAiPlacementConfig(): AiPlacementConfig = AiPlacementConfig(
    factoryExitClearanceTiles = stream.int(),
    seaAndExperimentalExitClearanceTiles = stream.int(),
    minMainWaterCells = stream.int(),
    allyCourtesyRadiusTiles = stream.int(),
    allyCourtesyRatio = stream.double(),
    maxSearchRingTiles = stream.int(),
)

internal fun StateWriter.writePendingBuildIntent(value: PendingBuildIntent) {
    stream.string(value.actionId)
    stream.string(value.builderId)
    stream.string(value.buildingTypeId)
    writePosition(value.target)
    stream.list(value.footprintCells) { item -> stream.int(item.first); stream.int(item.second) }
    stream.long(value.issuedStep)
    writePosition(value.lastBuilderPosition)
    stream.long(value.lastProgressStep)
}

internal fun StateReader.readPendingBuildIntent(): PendingBuildIntent = PendingBuildIntent(
    actionId = stream.string(),
    builderId = stream.string(),
    buildingTypeId = stream.string(),
    target = readPosition(),
    footprintCells = stream.list { Pair(stream.int(), stream.int()) },
    issuedStep = stream.long(),
    lastBuilderPosition = readPosition(),
    lastProgressStep = stream.long(),
)

internal fun StateWriter.writeHeldProductReservation(value: AiFactoryProductionDirector.HeldProductReservation) {
    stream.string(value.unitId)
    stream.long(value.reservedAtStep)
}

internal fun StateReader.readHeldProductReservation(): AiFactoryProductionDirector.HeldProductReservation = AiFactoryProductionDirector.HeldProductReservation(
    unitId = stream.string(),
    reservedAtStep = stream.long(),
)

internal fun StateWriter.writeAiDomainProfile(value: AiDomainProfile) {
    stream.boolean(value.hasLandRouteToAnyEnemySpawn)
    stream.boolean(value.hasCliffRouteToAnyEnemySpawn)
    stream.boolean(value.hasNavigableWaterNearBase)
    stream.int(value.largestNearBaseWaterCells)
    stream.list(value.navigableWaterComponentIds) { item -> stream.int(item) }
    stream.boolean(value.allowOffensiveLandProduction)
    stream.boolean(value.allowSeaFactory)
    stream.map(value.domainWeights.toSortedMap()) { key, item -> stream.int(key.ordinal); stream.double(item) }
    stream.int(value.theatreConnectivity.ordinal)
}

internal fun StateReader.readAiDomainProfile(): AiDomainProfile = AiDomainProfile(
    hasLandRouteToAnyEnemySpawn = stream.boolean(),
    hasCliffRouteToAnyEnemySpawn = stream.boolean(),
    hasNavigableWaterNearBase = stream.boolean(),
    largestNearBaseWaterCells = stream.int(),
    navigableWaterComponentIds = LinkedHashSet(stream.list { stream.int() }),
    allowOffensiveLandProduction = stream.boolean(),
    allowSeaFactory = stream.boolean(),
    domainWeights = stream.map { stream.ordinal(AiCombatDomain.entries) to stream.double() },
    theatreConnectivity = stream.ordinal(AiTheatreConnectivity.entries),
)

internal fun StateWriter.writeSquadOrderRecord(value: SquadOrderRecord) {
    writePosition(value.target)
    stream.long(value.issuedStep)
    stream.boolean(value.isDefenseOrder)
    writePosition(value.objectiveTarget)
    stream.boolean(value.flanking)
}

internal fun StateReader.readSquadOrderRecord(): SquadOrderRecord = SquadOrderRecord(
    target = readPosition(),
    issuedStep = stream.long(),
    isDefenseOrder = stream.boolean(),
    objectiveTarget = readPosition(),
    flanking = stream.boolean(),
)

internal fun StateWriter.writeRememberedEnemyContact(value: RememberedEnemyContact) {
    stream.long(value.bucketKey)
    writePosition(value.position)
    stream.boolean(value.isBuilding)
    stream.double(value.estimatedValue)
    stream.long(value.lastSeenStep)
    optional(value.ownerPlayerId) { item -> stream.string(item) }
}

internal fun StateReader.readRememberedEnemyContact(): RememberedEnemyContact = RememberedEnemyContact(
    bucketKey = stream.long(),
    position = readPosition(),
    isBuilding = stream.boolean(),
    estimatedValue = stream.double(),
    lastSeenStep = stream.long(),
    ownerPlayerId = optional { stream.string() },
)

internal fun StateWriter.writeAiTacticalProductionHints(value: AiTacticalProductionHints) {
    stream.double(value.enemyAirThreatWeight)
    stream.double(value.enemySubThreatWeight)
    optional(value.preferredCounterDomain) { item -> stream.int(item.ordinal) }
    optional(value.primaryFrontTarget) { item -> writePosition(item) }
    stream.double(value.assaultStrengthMultiplier)
    stream.list(value.rememberedHostileBuildingAnchors) { item -> writePosition(item.first); optional(item.second) { item2 -> stream.string(item2) } }
}

internal fun StateReader.readAiTacticalProductionHints(): AiTacticalProductionHints = AiTacticalProductionHints(
    enemyAirThreatWeight = stream.double(),
    enemySubThreatWeight = stream.double(),
    preferredCounterDomain = optional { stream.ordinal(AiCombatDomain.entries) },
    primaryFrontTarget = optional { readPosition() },
    assaultStrengthMultiplier = stream.double(),
    rememberedHostileBuildingAnchors = stream.list { Pair(readPosition(), optional { stream.string() }) },
)

internal fun StateWriter.writeContact(value: TacticalSectorMap.Contact) {
    stream.string(value.owner)
    stream.string(value.type)
    writePosition(value.point)
    stream.long(value.step)
}

internal fun StateReader.readContact(): TacticalSectorMap.Contact = TacticalSectorMap.Contact(
    owner = stream.string(),
    type = stream.string(),
    point = readPosition(),
    step = stream.long(),
)

internal fun StateWriter.writeFriendly(value: TacticalSectorMap.Friendly) {
    stream.int(value.cell)
    stream.double(value.value)
    stream.long(value.step)
}

internal fun StateReader.readFriendly(): TacticalSectorMap.Friendly = TacticalSectorMap.Friendly(
    cell = stream.int(),
    value = stream.double(),
    step = stream.long(),
)

internal fun StateWriter.writeWave(value: AttackWaveTracker.Wave) {
    writePosition(value.from)
    writePosition(value.target)
    stream.list(value.path) { item -> stream.int(item) }
    stream.int(value.movement.ordinal)
    stream.map(value.members) { key, item -> stream.string(key); writeMember(item) }
    stream.long(value.progressStep)
    stream.double(value.initialCost)
    stream.double(value.loss)
    stream.double(value.distance)
    optional(value.contact) { item -> writePosition(item) }
    stream.double(value.peakDefense)
    writePosition(value.front)
}

internal fun StateReader.readWave(): AttackWaveTracker.Wave = AttackWaveTracker.Wave(
    from = readPosition(),
    target = readPosition(),
    path = stream.list { stream.int() },
    movement = stream.ordinal(MovementType.entries),
    members = stream.map { stream.string() to readMember() },
    progressStep = stream.long(),
).also { value ->
    value.initialCost = stream.double()
    value.loss = stream.double()
    value.distance = stream.double()
    value.contact = optional { readPosition() }
    value.peakDefense = stream.double()
    value.front = readPosition()
}

internal fun StateWriter.writeRouteEvent(value: RouteEvent) {
    stream.int(value.reason.ordinal)
    stream.int(value.sector)
    stream.double(value.strength)
}

internal fun StateReader.readRouteEvent(): RouteEvent = RouteEvent(
    reason = stream.ordinal(RouteReason.entries),
    sector = stream.int(),
    strength = stream.double(),
)

internal fun StateWriter.writeBlockedApproach(value: BlockedApproach) {
    writePosition(value.origin)
    writePosition(value.point)
    writePosition(value.target)
}

internal fun StateReader.readBlockedApproach(): BlockedApproach = BlockedApproach(
    origin = readPosition(),
    point = readPosition(),
    target = readPosition(),
)

internal fun StateWriter.writeMarch(value: AiSquadMissions.March) {
    writePosition(value.goal)
    stream.list(value.actions) { item -> stream.string(item) }
    writePosition(value.observed)
    stream.long(value.movedAt)
    stream.int(value.phase.ordinal)
    optional(value.mission) { item -> stream.long(item) }
    optional(value.secondStation) { item -> writePosition(item) }
}

internal fun StateReader.readMarch(): AiSquadMissions.March = AiSquadMissions.March(
    goal = readPosition(),
    actions = stream.list { stream.string() },
    observed = readPosition(),
    movedAt = stream.long(),
    phase = stream.ordinal(SquadPhase.entries),
    mission = optional { stream.long() },
    secondStation = optional { readPosition() },
)

internal fun StateWriter.writeSquadStatus(value: SquadStatus) {
    stream.string(value.member)
    stream.int(value.phase.ordinal)
    optional(value.missionId) { item -> stream.long(item) }
    optional(value.goal) { item -> writePosition(item) }
}

internal fun StateReader.readSquadStatus(): SquadStatus = SquadStatus(
    member = stream.string(),
    phase = stream.ordinal(SquadPhase.entries),
    missionId = optional { stream.long() },
    goal = optional { readPosition() },
)

internal fun StateWriter.writeScoutOrderRecord(value: ScoutOrderRecord) {
    writePosition(value.target)
    stream.long(value.issuedStep)
    stream.boolean(value.recon)
}

internal fun StateReader.readScoutOrderRecord(): ScoutOrderRecord = ScoutOrderRecord(
    target = readPosition(),
    issuedStep = stream.long(),
    recon = stream.boolean(),
)

internal fun StateWriter.writeDecisionCandidate(value: DecisionCandidate) {
    writePosition(value.position)
    stream.double(value.cost)
}

internal fun StateReader.readDecisionCandidate(): DecisionCandidate = DecisionCandidate(
    position = readPosition(),
    cost = stream.double(),
)

internal fun StateWriter.writeMember(value: AttackWaveTracker.Member) {
    stream.double(value.cost)
    stream.double(value.hp)
    writePosition(value.position)
}

internal fun StateReader.readMember(): AttackWaveTracker.Member = AttackWaveTracker.Member(
    cost = stream.double(),
    hp = stream.double(),
    position = readPosition(),
)

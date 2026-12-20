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

internal fun StateWriter.writeProductionLedger(value: ProductionLedger) {
    optional(value.integerBalances) { item -> stream.map(item) { key1, item1 -> stream.string(key1); stream.long(item1) } }
    stream.map(value.factories) { key, item -> stream.string(key); writeFactoryProductionSpec(item) }
    stream.map(value.queues) { key, item -> stream.string(key); stream.list(item) { item1 -> writePendingFactoryWork(item1) } }
    stream.map(value.nonces) { key, item -> stream.string(key); stream.list(item) { item1 -> stream.string(item1) } }
    stream.list(value.inactive) { item -> stream.string(item) }
    optional(value.preciseBalances) { item -> stream.map(item) { key1, item1 -> stream.string(key1); stream.double(item1) } }
    stream.boolean(value.incomeEnabled)
}

internal fun StateReader.readProductionLedger(): ProductionLedger = ProductionLedger(
    integerBalances = optional { stream.map { stream.string() to stream.long() } },
    factories = stream.map { stream.string() to readFactoryProductionSpec() },
    queues = stream.map { stream.string() to stream.list { readPendingFactoryWork() } },
    nonces = stream.map { stream.string() to LinkedHashSet(stream.list { stream.string() }) },
    inactive = LinkedHashSet(stream.list { stream.string() }),
    preciseBalances = optional { stream.map { stream.string() to stream.double() } },
    incomeEnabled = stream.boolean(),
)

internal fun StateWriter.writeBuildingWork(value: BuildingWork) {
    stream.int(value.clock)
    stream.map(value.nonces) { key, item -> stream.string(key); stream.list(item) { item1 -> stream.string(item1) } }
}

internal fun StateReader.readBuildingWork(): BuildingWork = BuildingWork(
    clock = stream.int(),
    nonces = stream.map { stream.string() to LinkedHashSet(stream.list { stream.string() }) },
)

internal fun StateWriter.writeMatchRuntimeState(value: MatchRuntimeState) {
    stream.boolean(value.publishMatchOutcome)
    stream.int(value.winMode.ordinal)
    stream.float(value.incomeMultiplier)
    stream.int(value.initialDistinctTeamCount)
    stream.map(value.participants) { key, item -> stream.string(key); writeMutablePlayerMatchStats(item) }
    stream.int(value.outcomeKind.ordinal)
    optional(value.winningTeamId) { item -> stream.string(item) }
    stream.list(value.winningPlayerIds) { item -> stream.string(item) }
    optional(value.finishedAtStep) { item -> stream.long(item) }
    optional(value.finishedAtTime) { item -> stream.double(item) }
}

internal fun StateReader.readMatchRuntimeState(): MatchRuntimeState = MatchRuntimeState(
    publishMatchOutcome = stream.boolean(),
    winMode = stream.ordinal(MatchWinMode.entries),
    incomeMultiplier = stream.float(),
    initialDistinctTeamCount = stream.int(),
    participants = stream.map { stream.string() to readMutablePlayerMatchStats() },
    outcomeKind = stream.ordinal(MatchOutcomeKind.entries),
    winningTeamId = optional { stream.string() },
    winningPlayerIds = LinkedHashSet(stream.list { stream.string() }),
    finishedAtStep = optional { stream.long() },
    finishedAtTime = optional { stream.double() },
)

internal fun StateWriter.writeFactoryProductionSpec(value: FactoryProductionSpec) {
    stream.string(value.ownerPlayerId)
    stream.map(value.products) { key, item -> stream.string(key); writeBuildProfile(item) }
    stream.list(value.upgradeActions) { item -> writeUpgradeActionProfile(item) }
    stream.boolean(value.retainsUpgradeObservation)
}

internal fun StateReader.readFactoryProductionSpec(): FactoryProductionSpec = FactoryProductionSpec(
    ownerPlayerId = stream.string(),
    products = stream.map { stream.string() to readBuildProfile() },
    upgradeActions = stream.list { readUpgradeActionProfile() },
    retainsUpgradeObservation = stream.boolean(),
)

internal fun StateWriter.writePendingFactoryWork(value: PendingFactoryWork) {
    when (value) {
        is PendingProduction -> { stream.int(0); writePendingProduction(value) }
        is PendingUpgrade -> { stream.int(1); writePendingUpgrade(value) }
        is PendingUnitAction -> { stream.int(2); writePendingUnitAction(value) }
    }
}

internal fun StateReader.readPendingFactoryWork(): PendingFactoryWork = when (stream.int()) {
    0 -> readPendingProduction()
    1 -> readPendingUpgrade()
    2 -> readPendingUnitAction()
    else -> error("Invalid PendingFactoryWork tag")
}

internal fun StateWriter.writeMutablePlayerMatchStats(value: MutablePlayerMatchStats) {
    stream.string(value.playerId)
    optional(value.teamId) { item -> stream.string(item) }
    stream.string(value.normalizedTeamKey)
    stream.int(value.status.ordinal)
    optional(value.eliminationReason) { item -> stream.int(item.ordinal) }
    optional(value.eliminatedAtStep) { item -> stream.long(item) }
    stream.int(value.unitsProduced)
    stream.int(value.buildingsConstructed)
    stream.int(value.unitsKilled)
    stream.int(value.unitsLost)
    stream.double(value.totalIncomeCredits)
}

internal fun StateReader.readMutablePlayerMatchStats(): MutablePlayerMatchStats = MutablePlayerMatchStats(
    playerId = stream.string(),
    teamId = optional { stream.string() },
    normalizedTeamKey = stream.string(),
    status = stream.ordinal(MatchPlayerStatus.entries),
    eliminationReason = optional { stream.ordinal(MatchEliminationReason.entries) },
    eliminatedAtStep = optional { stream.long() },
    unitsProduced = stream.int(),
    buildingsConstructed = stream.int(),
    unitsKilled = stream.int(),
    unitsLost = stream.int(),
    totalIncomeCredits = stream.double(),
)

internal fun StateWriter.writeBuildProfile(value: BuildProfile) {
    stream.long(value.price)
    stream.float(value.rate)
}

internal fun StateReader.readBuildProfile(): BuildProfile = BuildProfile(
    price = stream.long(),
    rate = stream.float(),
)

internal fun StateWriter.writeUpgradeActionProfile(value: UpgradeActionProfile) {
    stream.string(value.actionKey)
    stream.string(value.targetTypeId)
    stream.long(value.price)
    stream.float(value.rate)
    stream.long(value.completionCredits)
}

internal fun StateReader.readUpgradeActionProfile(): UpgradeActionProfile = UpgradeActionProfile(
    actionKey = stream.string(),
    targetTypeId = stream.string(),
    price = stream.long(),
    rate = stream.float(),
    completionCredits = stream.long(),
)

internal fun StateWriter.writePendingProduction(value: PendingProduction) {
    stream.string(value.typeId)
    stream.string(value.unitNonce)
    stream.float(value.progress)
    stream.long(value.cost)
    stream.float(value.rate)
}

internal fun StateReader.readPendingProduction(): PendingProduction = PendingProduction(
    typeId = stream.string(),
    unitNonce = stream.string(),
    progress = stream.float(),
    cost = stream.long(),
    rate = stream.float(),
)

internal fun StateWriter.writePendingUpgrade(value: PendingUpgrade) {
    stream.string(value.actionKey)
    stream.string(value.targetTypeId)
    stream.float(value.progress)
    stream.long(value.cost)
    stream.float(value.rate)
}

internal fun StateReader.readPendingUpgrade(): PendingUpgrade = PendingUpgrade(
    actionKey = stream.string(),
    targetTypeId = stream.string(),
    progress = stream.float(),
    cost = stream.long(),
    rate = stream.float(),
)

internal fun StateWriter.writePendingUnitAction(value: PendingUnitAction) {
    writeCustomActionDefinition(value.action)
    stream.string(value.orderId)
    stream.float(value.progress)
    optional(value.target) { item -> writePosition(item) }
    stream.float(value.advancedTicks)
}

internal fun StateReader.readPendingUnitAction(): PendingUnitAction = PendingUnitAction(
    action = readCustomActionDefinition(),
    orderId = stream.string(),
    progress = stream.float(),
    target = optional { readPosition() },
    advancedTicks = stream.float(),
)

internal fun StateWriter.writeCustomActionDefinition(value: CustomActionDefinition) {
    stream.string(value.name)
    stream.string(value.actionId)
    optional(value.targetTypeId) { item -> stream.string(item) }
    stream.float(value.rate)
    optional(value.energySet) { item -> stream.float(item) }
    stream.int(value.cooldown)
    stream.boolean(value.canPlayerCancel)
    stream.boolean(value.allowMultipleInQueue)
    optional(value.automatic) { item -> stream.int(item.ordinal) }
    stream.boolean(value.visible)
    stream.boolean(value.cannotMove)
    optional(value.rotateTo) { item -> stream.double(item) }
    stream.boolean(value.rotateToOrBackwards)
    stream.boolean(value.highPriority)
    stream.boolean(value.requiresOverWater)
    optional(value.groundLaunch) { item -> writeGroundLaunchProfile(item) }
    optional(value.ammoProduction) { item -> writeAmmoProductionProfile(item) }
    optional(value.blinkWork) { item -> writeBlinkWork(item) }
    stream.boolean(value.ignoreFactorySpeed)
}

internal fun StateReader.readCustomActionDefinition(): CustomActionDefinition = CustomActionDefinition(
    name = stream.string(),
    actionId = stream.string(),
    targetTypeId = optional { stream.string() },
    rate = stream.float(),
    energySet = optional { stream.float() },
    cooldown = stream.int(),
    canPlayerCancel = stream.boolean(),
    allowMultipleInQueue = stream.boolean(),
    automatic = optional { stream.ordinal(AutomaticActionCondition.entries) },
    visible = stream.boolean(),
    cannotMove = stream.boolean(),
    rotateTo = optional { stream.double() },
    rotateToOrBackwards = stream.boolean(),
    highPriority = stream.boolean(),
    requiresOverWater = stream.boolean(),
    groundLaunch = optional { readGroundLaunchProfile() },
    ammoProduction = optional { readAmmoProductionProfile() },
    blinkWork = optional { readBlinkWork() },
    ignoreFactorySpeed = stream.boolean(),
)

internal fun StateWriter.writeGroundLaunchProfile(value: GroundLaunchProfile) {
    stream.string(value.turretName)
    stream.long(value.price)
    stream.double(value.range)
    stream.int(value.movementType.ordinal)
    stream.string(value.payloadUnitTypeId)
}

internal fun StateReader.readGroundLaunchProfile(): GroundLaunchProfile = GroundLaunchProfile(
    turretName = stream.string(),
    price = stream.long(),
    range = stream.double(),
    movementType = stream.ordinal(MovementType.entries),
    payloadUnitTypeId = stream.string(),
)

internal fun StateWriter.writeAmmoProductionProfile(value: AmmoProductionProfile) {
    stream.long(value.price)
    stream.int(value.queueLimit)
}

internal fun StateReader.readAmmoProductionProfile(): AmmoProductionProfile = AmmoProductionProfile(
    price = stream.long(),
    queueLimit = stream.int(),
)

internal fun StateWriter.writeBlinkWork(value: BlinkWork) {
    when (value) {
        is BlinkWork.Unlock -> { stream.int(0); writeUnlock(value) }
        is BlinkWork.Teleport -> { stream.int(1); writeTeleport(value) }
    }
}

internal fun StateReader.readBlinkWork(): BlinkWork = when (stream.int()) {
    0 -> readUnlock()
    1 -> readTeleport()
    else -> error("Invalid BlinkWork tag")
}

internal fun StateWriter.writeUnlock(value: BlinkWork.Unlock) {
    stream.int(value.ticks)
    stream.long(value.credits)
}

internal fun StateReader.readUnlock(): BlinkWork.Unlock = BlinkWork.Unlock(
    ticks = stream.int(),
    credits = stream.long(),
)

internal fun StateWriter.writeTeleport(value: BlinkWork.Teleport) {
    stream.int(value.ticks)
}

internal fun StateReader.readTeleport(): BlinkWork.Teleport = BlinkWork.Teleport(
    ticks = stream.int(),
)

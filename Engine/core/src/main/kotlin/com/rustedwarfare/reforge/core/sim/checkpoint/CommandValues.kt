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

internal fun StateWriter.writeAction(value: Action) {
    when (value) {
        is UnitAction -> { stream.int(0); writeUnitAction(value) }
        is UnloadAction -> { stream.int(1); writeUnloadAction(value) }
        is LoadAction -> { stream.int(2); writeLoadAction(value) }
        is AmphibiousFlightAction -> { stream.int(3); writeAmphibiousFlightAction(value) }
        is SubmarineDepthAction -> { stream.int(4); writeSubmarineDepthAction(value) }
        is BuildAction -> { stream.int(5); writeBuildAction(value) }
        is RepairUnitAction -> { stream.int(6); writeRepairUnitAction(value) }
        is ReclaimUnitAction -> { stream.int(7); writeReclaimUnitAction(value) }
        is ResumeConstructionAction -> { stream.int(8); writeResumeConstructionAction(value) }
        is CancelConstructionAction -> { stream.int(9); writeCancelConstructionAction(value) }
        is UpgradeAction -> { stream.int(10); writeUpgradeAction(value) }
        is CancelUpgradeAction -> { stream.int(11); writeCancelUpgradeAction(value) }
        is ProduceAction -> { stream.int(12); writeProduceAction(value) }
        is CancelProductionAction -> { stream.int(13); writeCancelProductionAction(value) }
        is AttackAction -> { stream.int(14); writeAttackAction(value) }
        is MoveAction -> { stream.int(15); writeMoveAction(value) }
        is AttackMoveAction -> { stream.int(16); writeAttackMoveAction(value) }
        is GuardAction -> { stream.int(17); writeGuardAction(value) }
        is StopAction -> { stream.int(18); writeStopAction(value) }
        is PatrolAction -> { stream.int(19); writePatrolAction(value) }
        is SelectAction -> { stream.int(20); writeSelectAction(value) }
        is SurrenderAction -> { stream.int(21); writeSurrenderAction(value) }
        is PlaceBlueprintAction -> { stream.int(22); writePlaceBlueprintAction(value) }
        is CancelBlueprintAction -> { stream.int(23); writeCancelBlueprintAction(value) }
        is ExpediteBlueprintAction -> { stream.int(24); writeExpediteBlueprintAction(value) }
        is RebuildDestroyedAction -> { stream.int(25); writeRebuildDestroyedAction(value) }
        is EraseDestroyedRecordAction -> { stream.int(26); writeEraseDestroyedRecordAction(value) }
        is HoldPositionAction -> { stream.int(27); writeHoldPositionAction(value) }
        is RallyWaitAction -> { stream.int(28); writeRallyWaitAction(value) }
        is ScriptButtonAction -> { stream.int(30); writeScriptButtonAction(value) }
        is ReleaseRallyAction -> { stream.int(29); writeReleaseRallyAction(value) }
    }
}

internal fun StateReader.readAction(): Action = when (stream.int()) {
    0 -> readUnitAction()
    1 -> readUnloadAction()
    2 -> readLoadAction()
    3 -> readAmphibiousFlightAction()
    4 -> readSubmarineDepthAction()
    5 -> readBuildAction()
    6 -> readRepairUnitAction()
    7 -> readReclaimUnitAction()
    8 -> readResumeConstructionAction()
    9 -> readCancelConstructionAction()
    10 -> readUpgradeAction()
    11 -> readCancelUpgradeAction()
    12 -> readProduceAction()
    13 -> readCancelProductionAction()
    14 -> readAttackAction()
    15 -> readMoveAction()
    16 -> readAttackMoveAction()
    17 -> readGuardAction()
    18 -> readStopAction()
    19 -> readPatrolAction()
    20 -> readSelectAction()
    21 -> readSurrenderAction()
    22 -> readPlaceBlueprintAction()
    23 -> readCancelBlueprintAction()
    24 -> readExpediteBlueprintAction()
    25 -> readRebuildDestroyedAction()
    26 -> readEraseDestroyedRecordAction()
    27 -> readHoldPositionAction()
    28 -> readRallyWaitAction()
    29 -> readReleaseRallyAction()
    30 -> readScriptButtonAction()
    else -> error("Invalid Action tag")
}

internal fun StateWriter.writeGroupMoveRequest(value: GroupMoveRequest) {
    require(value.world === world)
    optional(value.completedStep) { item -> stream.long(item) }
    stream.string(value.actor)
    writePosition(value.click)
    stream.list(value.trafficOrder) { item -> stream.string(item) }
    stream.map(value.maxRadiusByMovement.toSortedMap()) { key, item -> stream.int(key.ordinal); stream.double(item) }
    stream.boolean(value.dynamicCluster)
    optional(value.noParkingCorridor) { item -> writeNoParkingCorridor(item) }
    stream.int(value.traversalMode.ordinal)
    stream.map(value.sharedCorridorRadiusByMovement.toSortedMap()) { key, item -> stream.int(key.ordinal); stream.double(item) }
    stream.map(value.cohortEscortBiasByUnit.toSortedMap()) { key, item -> stream.string(key); stream.double(item) }
    stream.map(value.cohortStartDistances.toSortedMap()) { key, item -> stream.string(key); stream.double(item) }
    stream.map(value.formationSlotsByUnit.toSortedMap()) { key, item -> stream.string(key); writePosition(item) }
}

internal fun StateReader.readGroupMoveRequest(): GroupMoveRequest = GroupMoveRequest(
    world = world,
    completedStep = optional { stream.long() },
    actor = stream.string(),
    click = readPosition(),
    members = LinkedHashSet(stream.list { stream.string() }),
    maxRadiusByMovement = stream.map { stream.ordinal(MovementType.entries) to stream.double() },
    dynamicCluster = stream.boolean(),
    noParkingCorridor = optional { readNoParkingCorridor() },
    traversalMode = stream.ordinal(TraversalMode.entries),
    sharedCorridorRadiusByMovement = stream.map { stream.ordinal(MovementType.entries) to stream.double() },
    cohortEscortBiasByUnit = stream.map { stream.string() to stream.double() },
    cohortStartDistances = stream.map { stream.string() to stream.double() },
    formationSlotsByUnit = stream.map { stream.string() to readPosition() },
)

internal fun StateWriter.writeUnitAction(value: UnitAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.actionName)
    require(value.world === world)
    stream.boolean(value.cancelQueued)
    optional(value.atStep) { item -> stream.long(item) }
    optional(value.target) { item -> writePosition(item) }
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readUnitAction(): UnitAction = UnitAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    actionName = stream.string(),
    world = world,
    cancelQueued = stream.boolean(),
    atStep = optional { stream.long() },
    target = optional { readPosition() },
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeUnloadAction(value: UnloadAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.boolean(value.unloading)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    optional(value.target) { item -> writePosition(item) }
    stream.boolean(value.append)
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readUnloadAction(): UnloadAction = UnloadAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    unloading = stream.boolean(),
    world = world,
    atStep = optional { stream.long() },
    target = optional { readPosition() },
    append = stream.boolean(),
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeLoadAction(value: LoadAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.targetUnitId)
    stream.int(value.direction.ordinal)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.append)
}

internal fun StateReader.readLoadAction(): LoadAction = LoadAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    targetUnitId = stream.string(),
    direction = stream.ordinal(LoadDirection.entries),
    world = world,
    atStep = optional { stream.long() },
    append = stream.boolean(),
)

internal fun StateWriter.writeAmphibiousFlightAction(value: AmphibiousFlightAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.boolean(value.flying)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readAmphibiousFlightAction(): AmphibiousFlightAction = AmphibiousFlightAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    flying = stream.boolean(),
    world = world,
    atStep = optional { stream.long() },
)

internal fun StateWriter.writeSubmarineDepthAction(value: SubmarineDepthAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.boolean(value.surface)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readSubmarineDepthAction(): SubmarineDepthAction = SubmarineDepthAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    surface = stream.boolean(),
    world = world,
    atStep = optional { stream.long() },
)

internal fun StateWriter.writeBuildAction(value: BuildAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.buildingTypeId)
    writePosition(value.target)
    stream.string(value.buildingNonce)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.append)
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readBuildAction(): BuildAction = BuildAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    buildingTypeId = stream.string(),
    target = readPosition(),
    buildingNonce = stream.string(),
    world = world,
    atStep = optional { stream.long() },
    append = stream.boolean(),
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeRepairUnitAction(value: RepairUnitAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.targetUnitId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.append)
}

internal fun StateReader.readRepairUnitAction(): RepairUnitAction = RepairUnitAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    targetUnitId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
    append = stream.boolean(),
)

internal fun StateWriter.writeReclaimUnitAction(value: ReclaimUnitAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.targetUnitId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.append)
}

internal fun StateReader.readReclaimUnitAction(): ReclaimUnitAction = ReclaimUnitAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    targetUnitId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
    append = stream.boolean(),
)

internal fun StateWriter.writeResumeConstructionAction(value: ResumeConstructionAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.targetUnitId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.append)
}

internal fun StateReader.readResumeConstructionAction(): ResumeConstructionAction = ResumeConstructionAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    targetUnitId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
    append = stream.boolean(),
)

internal fun StateWriter.writeCancelConstructionAction(value: CancelConstructionAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readCancelConstructionAction(): CancelConstructionAction = CancelConstructionAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
)

internal fun StateWriter.writeUpgradeAction(value: UpgradeAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.upgradeId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readUpgradeAction(): UpgradeAction = UpgradeAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    upgradeId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
)

internal fun StateWriter.writeCancelUpgradeAction(value: CancelUpgradeAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.upgradeId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readCancelUpgradeAction(): CancelUpgradeAction = CancelUpgradeAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    upgradeId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
)

internal fun StateWriter.writeProduceAction(value: ProduceAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.productionTypeId)
    stream.string(value.unitNonce)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readProduceAction(): ProduceAction = ProduceAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    productionTypeId = stream.string(),
    unitNonce = stream.string(),
    world = world,
    atStep = optional { stream.long() },
)

internal fun StateWriter.writeCancelProductionAction(value: CancelProductionAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.productionTypeId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readCancelProductionAction(): CancelProductionAction = CancelProductionAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    productionTypeId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
)

internal fun StateWriter.writeAttackAction(value: AttackAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    stream.string(value.targetUnitId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.append)
}

internal fun StateReader.readAttackAction(): AttackAction = AttackAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    targetUnitId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
    append = stream.boolean(),
)

internal fun StateWriter.writeMoveAction(value: MoveAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    writePosition(value.target)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.cohortEscort)
    stream.boolean(value.append)
    optional(value.cohortBatchId) { item -> stream.string(item) }
    optional(value.formationTargetHeading) { item -> stream.double(item) }
    optional(value.rallyApproachLinkId) { item -> stream.string(item) }
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readMoveAction(): MoveAction = MoveAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    target = readPosition(),
    world = world,
    atStep = optional { stream.long() },
    cohortEscort = stream.boolean(),
    append = stream.boolean(),
    cohortBatchId = optional { stream.string() },
    formationTargetHeading = optional { stream.double() },
    rallyApproachLinkId = optional { stream.string() },
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeAttackMoveAction(value: AttackMoveAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    writePosition(value.target)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.cohortEscort)
    stream.boolean(value.append)
    optional(value.cohortBatchId) { item -> stream.string(item) }
    optional(value.formationTargetHeading) { item -> stream.double(item) }
    optional(value.rallyApproachLinkId) { item -> stream.string(item) }
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readAttackMoveAction(): AttackMoveAction = AttackMoveAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    target = readPosition(),
    world = world,
    atStep = optional { stream.long() },
    cohortEscort = stream.boolean(),
    append = stream.boolean(),
    cohortBatchId = optional { stream.string() },
    formationTargetHeading = optional { stream.double() },
    rallyApproachLinkId = optional { stream.string() },
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeGuardAction(value: GuardAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    optional(value.target) { item -> writePosition(item) }
    optional(value.targetUnitId) { item -> stream.string(item) }
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.cohortEscort)
    stream.boolean(value.append)
    optional(value.cohortBatchId) { item -> stream.string(item) }
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readGuardAction(): GuardAction = GuardAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    target = optional { readPosition() },
    targetUnitId = optional { stream.string() },
    world = world,
    atStep = optional { stream.long() },
    cohortEscort = stream.boolean(),
    append = stream.boolean(),
    cohortBatchId = optional { stream.string() },
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeStopAction(value: StopAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readStopAction(): StopAction = StopAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
)

internal fun StateWriter.writePatrolAction(value: PatrolAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    writePosition(value.target)
    stream.boolean(value.append)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.cohortEscort)
    optional(value.cohortBatchId) { item -> stream.string(item) }
    optional(value.formationTargetHeading) { item -> stream.double(item) }
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readPatrolAction(): PatrolAction = PatrolAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    target = readPosition(),
    append = stream.boolean(),
    world = world,
    atStep = optional { stream.long() },
    cohortEscort = stream.boolean(),
    cohortBatchId = optional { stream.string() },
    formationTargetHeading = optional { stream.double() },
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeSelectAction(value: SelectAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readSelectAction(): SelectAction = SelectAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeSurrenderAction(value: SurrenderAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.string(value.unitId)
}

internal fun StateReader.readSurrenderAction(): SurrenderAction = SurrenderAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
    unitId = stream.string(),
)

internal fun StateWriter.writePlaceBlueprintAction(value: PlaceBlueprintAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.list(value.placements) { item -> writeBlueprintPlacementRequest(item) }
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.string(value.unitId)
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readPlaceBlueprintAction(): PlaceBlueprintAction = PlaceBlueprintAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    placements = stream.list { readBlueprintPlacementRequest() },
    world = world,
    atStep = optional { stream.long() },
    unitId = stream.string(),
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeCancelBlueprintAction(value: CancelBlueprintAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.list(value.blueprintIds) { item -> stream.string(item) }
    optional(value.areaMin) { item -> writePosition(item) }
    optional(value.areaMax) { item -> writePosition(item) }
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.string(value.unitId)
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readCancelBlueprintAction(): CancelBlueprintAction = CancelBlueprintAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    blueprintIds = LinkedHashSet(stream.list { stream.string() }),
    areaMin = optional { readPosition() },
    areaMax = optional { readPosition() },
    world = world,
    atStep = optional { stream.long() },
    unitId = stream.string(),
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeExpediteBlueprintAction(value: ExpediteBlueprintAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.blueprintId)
    stream.list(value.builderUnitIds) { item -> stream.string(item) }
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.append)
    stream.string(value.unitId)
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readExpediteBlueprintAction(): ExpediteBlueprintAction = ExpediteBlueprintAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    blueprintId = stream.string(),
    builderUnitIds = stream.list { stream.string() },
    world = world,
    atStep = optional { stream.long() },
    append = stream.boolean(),
    unitId = stream.string(),
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeRebuildDestroyedAction(value: RebuildDestroyedAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.list(value.recordIds) { item -> stream.string(item) }
    optional(value.areaMin) { item -> writePosition(item) }
    optional(value.areaMax) { item -> writePosition(item) }
    stream.boolean(value.forceBaseTier)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.string(value.unitId)
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readRebuildDestroyedAction(): RebuildDestroyedAction = RebuildDestroyedAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    recordIds = LinkedHashSet(stream.list { stream.string() }),
    areaMin = optional { readPosition() },
    areaMax = optional { readPosition() },
    forceBaseTier = stream.boolean(),
    world = world,
    atStep = optional { stream.long() },
    unitId = stream.string(),
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeEraseDestroyedRecordAction(value: EraseDestroyedRecordAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.list(value.recordIds) { item -> stream.string(item) }
    optional(value.areaMin) { item -> writePosition(item) }
    optional(value.areaMax) { item -> writePosition(item) }
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.string(value.unitId)
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readEraseDestroyedRecordAction(): EraseDestroyedRecordAction = EraseDestroyedRecordAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    recordIds = LinkedHashSet(stream.list { stream.string() }),
    areaMin = optional { readPosition() },
    areaMax = optional { readPosition() },
    world = world,
    atStep = optional { stream.long() },
    unitId = stream.string(),
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeHoldPositionAction(value: HoldPositionAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
}

internal fun StateReader.readHoldPositionAction(): HoldPositionAction = HoldPositionAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    world = world,
    atStep = optional { stream.long() },
)

internal fun StateWriter.writeRallyWaitAction(value: RallyWaitAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.unitId)
    writePosition(value.target)
    stream.int(value.tier.ordinal)
    optional(value.timeoutSteps) { item -> stream.long(item) }
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.boolean(value.cohortEscort)
    stream.boolean(value.append)
    optional(value.cohortBatchId) { item -> stream.string(item) }
    optional(value.rallyApproachLinkId) { item -> stream.string(item) }
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readRallyWaitAction(): RallyWaitAction = RallyWaitAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    unitId = stream.string(),
    target = readPosition(),
    tier = stream.ordinal(RallyThresholdTier.entries),
    timeoutSteps = optional { stream.long() },
    world = world,
    atStep = optional { stream.long() },
    cohortEscort = stream.boolean(),
    append = stream.boolean(),
    cohortBatchId = optional { stream.string() },
    rallyApproachLinkId = optional { stream.string() },
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeScriptButtonAction(value: ScriptButtonAction) {
    require(value.world === world)
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.string(value.buttonId)
    stream.long(value.atStep)
    optional(value.worldId) { stream.string(it) }
}

internal fun StateReader.readScriptButtonAction(): ScriptButtonAction = ScriptButtonAction(
    stream.string(), stream.string(), stream.string(), world, stream.long(), optional { stream.string() },
)

internal fun StateWriter.writeReleaseRallyAction(value: ReleaseRallyAction) {
    stream.string(value.actionId)
    stream.string(value.actorPlayerId)
    stream.long(value.missionId)
    require(value.world === world)
    optional(value.atStep) { item -> stream.long(item) }
    stream.string(value.unitId)
    optional(value.worldId) { item -> stream.string(item) }
}

internal fun StateReader.readReleaseRallyAction(): ReleaseRallyAction = ReleaseRallyAction(
    actionId = stream.string(),
    actorPlayerId = stream.string(),
    missionId = stream.long(),
    world = world,
    atStep = optional { stream.long() },
    unitId = stream.string(),
    worldId = optional { stream.string() },
)

internal fun StateWriter.writeNoParkingCorridor(value: NoParkingCorridor) {
    stream.double(value.originX)
    stream.double(value.originY)
    stream.double(value.dirX)
    stream.double(value.dirY)
    stream.double(value.clearDist)
    stream.double(value.halfWidth)
    stream.double(value.minSettleAlong)
}

internal fun StateReader.readNoParkingCorridor(): NoParkingCorridor = NoParkingCorridor(
    originX = stream.double(),
    originY = stream.double(),
    dirX = stream.double(),
    dirY = stream.double(),
    clearDist = stream.double(),
    halfWidth = stream.double(),
    minSettleAlong = stream.double(),
)

internal fun StateWriter.writeBlueprintPlacementRequest(value: BlueprintPlacementRequest) {
    stream.string(value.desiredTypeId)
    writePosition(value.target)
    stream.int(value.recruitmentScope.ordinal)
}

internal fun StateReader.readBlueprintPlacementRequest(): BlueprintPlacementRequest = BlueprintPlacementRequest(
    desiredTypeId = stream.string(),
    target = readPosition(),
    recruitmentScope = stream.ordinal(BlueprintRecruitmentScope.entries),
)

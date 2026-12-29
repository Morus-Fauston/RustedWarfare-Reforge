package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*

/** Stable wire names are independent of class names, content catalogs and save ordinals. */
internal fun Action.kind(): String = when (this) {
    is UnitAction -> "unit"
    is UnloadAction -> "unload"
    is LoadAction -> "load"
    is AmphibiousFlightAction -> "amphibious-flight"
    is SubmarineDepthAction -> "submarine-depth"
    is BuildAction -> "build"
    is RepairUnitAction -> "repair-unit"
    is ReclaimUnitAction -> "reclaim-unit"
    is ResumeConstructionAction -> "resume-construction"
    is CancelConstructionAction -> "cancel-construction"
    is UpgradeAction -> "upgrade"
    is CancelUpgradeAction -> "cancel-upgrade"
    is ProduceAction -> "produce"
    is CancelProductionAction -> "cancel-production"
    is AttackAction -> "attack"
    is MoveAction -> "move"
    is AttackMoveAction -> "attack-move"
    is GuardAction -> "guard"
    is StopAction -> "stop"
    is PatrolAction -> "patrol"
    is SelectAction -> "select"
    is SurrenderAction -> "surrender"
    is PlaceBlueprintAction -> "place-blueprint"
    is CancelBlueprintAction -> "cancel-blueprint"
    is ExpediteBlueprintAction -> "expedite-blueprint"
    is RebuildDestroyedAction -> "rebuild-destroyed"
    is EraseDestroyedRecordAction -> "erase-destroyed-record"
    is HoldPositionAction -> "hold-position"
    is RallyWaitAction -> "rally-wait"
    is ScriptButtonAction -> "script-button"
    is ReleaseRallyAction -> "release-rally"
}

internal fun StateWriter.writeBody(value: Action) {
    when (value) {
        is UnitAction -> writeUnitAction(value)
        is UnloadAction -> writeUnloadAction(value)
        is LoadAction -> writeLoadAction(value)
        is AmphibiousFlightAction -> writeAmphibiousFlightAction(value)
        is SubmarineDepthAction -> writeSubmarineDepthAction(value)
        is BuildAction -> writeBuildAction(value)
        is RepairUnitAction -> writeRepairUnitAction(value)
        is ReclaimUnitAction -> writeReclaimUnitAction(value)
        is ResumeConstructionAction -> writeResumeConstructionAction(value)
        is CancelConstructionAction -> writeCancelConstructionAction(value)
        is UpgradeAction -> writeUpgradeAction(value)
        is CancelUpgradeAction -> writeCancelUpgradeAction(value)
        is ProduceAction -> writeProduceAction(value)
        is CancelProductionAction -> writeCancelProductionAction(value)
        is AttackAction -> writeAttackAction(value)
        is MoveAction -> writeMoveAction(value)
        is AttackMoveAction -> writeAttackMoveAction(value)
        is GuardAction -> writeGuardAction(value)
        is StopAction -> writeStopAction(value)
        is PatrolAction -> writePatrolAction(value)
        is SelectAction -> writeSelectAction(value)
        is SurrenderAction -> writeSurrenderAction(value)
        is PlaceBlueprintAction -> writePlaceBlueprintAction(value)
        is CancelBlueprintAction -> writeCancelBlueprintAction(value)
        is ExpediteBlueprintAction -> writeExpediteBlueprintAction(value)
        is RebuildDestroyedAction -> writeRebuildDestroyedAction(value)
        is EraseDestroyedRecordAction -> writeEraseDestroyedRecordAction(value)
        is HoldPositionAction -> writeHoldPositionAction(value)
        is RallyWaitAction -> writeRallyWaitAction(value)
        is ScriptButtonAction -> writeScriptButtonAction(value)
        is ReleaseRallyAction -> writeReleaseRallyAction(value)
    }
}

internal fun StateReader.readBody(kind: String): Action = when (kind) {
    "unit" -> readUnitAction()
    "unload" -> readUnloadAction()
    "load" -> readLoadAction()
    "amphibious-flight" -> readAmphibiousFlightAction()
    "submarine-depth" -> readSubmarineDepthAction()
    "build" -> readBuildAction()
    "repair-unit" -> readRepairUnitAction()
    "reclaim-unit" -> readReclaimUnitAction()
    "resume-construction" -> readResumeConstructionAction()
    "cancel-construction" -> readCancelConstructionAction()
    "upgrade" -> readUpgradeAction()
    "cancel-upgrade" -> readCancelUpgradeAction()
    "produce" -> readProduceAction()
    "cancel-production" -> readCancelProductionAction()
    "attack" -> readAttackAction()
    "move" -> readMoveAction()
    "attack-move" -> readAttackMoveAction()
    "guard" -> readGuardAction()
    "stop" -> readStopAction()
    "patrol" -> readPatrolAction()
    "select" -> readSelectAction()
    "surrender" -> readSurrenderAction()
    "place-blueprint" -> readPlaceBlueprintAction()
    "cancel-blueprint" -> readCancelBlueprintAction()
    "expedite-blueprint" -> readExpediteBlueprintAction()
    "rebuild-destroyed" -> readRebuildDestroyedAction()
    "erase-destroyed-record" -> readEraseDestroyedRecordAction()
    "hold-position" -> readHoldPositionAction()
    "rally-wait" -> readRallyWaitAction()
    "script-button" -> readScriptButtonAction()
    "release-rally" -> readReleaseRallyAction()
    else -> throw IllegalArgumentException("Unsupported replay action: $kind")
}

private val supported = setOf(
    "unit",
    "unload",
    "load",
    "amphibious-flight",
    "submarine-depth",
    "build",
    "repair-unit",
    "reclaim-unit",
    "resume-construction",
    "cancel-construction",
    "upgrade",
    "cancel-upgrade",
    "produce",
    "cancel-production",
    "attack",
    "move",
    "attack-move",
    "guard",
    "stop",
    "patrol",
    "select",
    "surrender",
    "place-blueprint",
    "cancel-blueprint",
    "expedite-blueprint",
    "rebuild-destroyed",
    "erase-destroyed-record",
    "hold-position",
    "rally-wait",
    "release-rally",
    "script-button",
    "sandbox",
    "cohort",
)
internal fun supports(kind: String) = kind in supported

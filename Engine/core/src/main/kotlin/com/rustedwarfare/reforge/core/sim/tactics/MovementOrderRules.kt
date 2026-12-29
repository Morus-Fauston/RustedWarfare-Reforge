package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit

internal fun Action.movesBody() = this is MoveAction || this is AttackMoveAction || this is PatrolAction

internal fun Action.movementDenial(unit: MutableUnit): SimulationError? {
    if (this is SelectAction) {
        if (unit.definition.movement.unselectable) return SimulationError("unselectable", "Unit cannot be selected")
        if (unit.attachment?.slot?.policy?.unselectable == false) return null
    }
    if (movesBody() && unit.definition.movement.ignoreMoves)
        return SimulationError("move-disabled", "Unit ignores move orders")
    val relation = unit.attachment ?: return null
    if (movesBody() && (relation.slot.policy?.detach == true || relation.slot.policy?.keepMovement == true)) return null
    return SimulationError("attached-unit", "Use the chassis to control its slot")
}

internal fun constructionAppend(action: Action): Boolean? = when (action) {
        is BuildAction -> action.append
        is RepairUnitAction -> action.append
        is ReclaimUnitAction -> action.append
        is ResumeConstructionAction -> action.append
        else -> null
    }

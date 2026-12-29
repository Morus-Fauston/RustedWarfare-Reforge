package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.navigation.GroupMoveRequest

internal fun CommandDispatcher.formationRequest(
    actor: String,
    slotsByUnit: Map<String, Position>,
    midpoint: Position,
    cohortEscort: Boolean = false,
): GroupMoveRequest? {
    if (slotsByUnit.size < 2) return null
    val base = requestGroupMove(actor, slotsByUnit.keys, midpoint, cohortEscort) ?: return null
    val filteredSlots = LinkedHashMap<String, Position>(base.members.size * 2)
    for (id in base.members) {
        slotsByUnit[id]?.let { filteredSlots[id] = it }
    }
    if (filteredSlots.size < 2) return null
    return GroupMoveRequest(
        world = base.world,
        completedStep = base.completedStep,
        actor = base.actor,
        click = base.click,
        members = base.members,
        maxRadiusByMovement = base.maxRadiusByMovement,
        dynamicCluster = base.dynamicCluster,
        noParkingCorridor = base.noParkingCorridor,
        traversalMode = base.traversalMode,
        sharedCorridorRadiusByMovement = base.sharedCorridorRadiusByMovement,
        cohortEscortBiasByUnit = base.cohortEscortBiasByUnit,
        cohortStartDistances = base.cohortStartDistances,
        formationSlotsByUnit = filteredSlots,
    )
}

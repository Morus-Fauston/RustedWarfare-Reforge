package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot

/** Multi-world observation, dormancy, and strip-transfer extension facade on [SimulationContext] (`ENG-P039-003`). */
fun SimulationContext.observePlayer(world: WorldHandle, playerId: String, subWorldId: String): PlayerObservation =
    observations.observePlayer(world, playerId, subWorldId)

fun SimulationContext.knowledgeSnapshot(world: WorldHandle, playerId: String, subWorldId: String): KnowledgeSnapshot =
    fogBridgeHandle.knowledgeSnapshot(world, playerId, subWorldId)

fun SimulationContext.visionSnapshot(world: WorldHandle, playerId: String, subWorldId: String): VisionSnapshot =
    fogBridgeHandle.visionSnapshot(world, playerId, subWorldId)

fun SimulationContext.isSubWorldAwake(subWorldId: String): Boolean =
    subWorldCoordinator.isSubWorldAwake(subWorldId)

fun SimulationContext.subWorldSteppedCount(subWorldId: String): Long =
    subWorldCoordinator.subWorldSteppedCount(subWorldId)

fun SimulationContext.registerRegionTransferLink(world: WorldHandle, link: RegionTransferLink) =
    subWorldCoordinator.registerRegionTransferLink(world, link)

fun SimulationContext.registerBidirectionalStripTransfer(
    world: WorldHandle,
    linkIdPrefix: String,
    worldA: String,
    objectA: String,
    worldB: String,
    objectB: String,
    deadzoneTiles: Double = SandboxCommands.DEFAULT_TP_DEADZONE_TILES,
) {
    registerRegionTransferLink(world, RegionTransferLink("$linkIdPrefix:a2b", worldA, objectA, worldB, objectB, deadzoneTiles))
    registerRegionTransferLink(world, RegionTransferLink("$linkIdPrefix:b2a", worldB, objectB, worldA, objectA, deadzoneTiles))
}

fun SimulationContext.unregisterRegionTransferLink(world: WorldHandle, linkId: String): Boolean {
    checkKnowledgeWorld(world)
    return currentStepState.regionTransferLinks.removeAll { it.linkId == linkId }
}

fun SimulationContext.activeHysteresisLockCount(world: WorldHandle, unitId: String): Int {
    checkKnowledgeWorld(world)
    return currentStepState.transferHysteresisLocks[unitId]?.size ?: 0
}

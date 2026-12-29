package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.knowledge.KnowledgeException
import com.rustedwarfare.reforge.core.knowledge.KnowledgeSnapshot
import com.rustedwarfare.reforge.core.knowledge.VisionSnapshot
import com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount
import com.rustedwarfare.reforge.core.sim.runtime.accessFor
import java.util.Collections

/**
 * Fog-safe (`ADR-015`) own-unit sub-world location record used by client control-group persistence
 * and sub-world troop-presence indicators (`ENG-P039-004`). Strictly contains ONLY the caller's
 * own alive, non-reclaimed units — never reveals enemy, neutral, or fogged entities.
 */
data class OwnedUnitWorldLocator(
    val unitId: String,
    val worldId: String,
    val position: Position,
)

/** Multi-world observation, dormancy, and strip-transfer extension facade on [SimulationContext] (`ENG-P039-003` / `004`). */
fun SimulationContext.observePlayer(world: WorldHandle, playerId: String, subWorldId: String): PlayerObservation =
    observations.observePlayer(world, playerId, subWorldId)

fun SimulationContext.observeSpectatorFullMap(
    world: WorldHandle,
    viewerPlayerId: String? = null,
    subWorldId: String,
): PlayerObservation = observations.observeSpectatorFullMap(world, viewerPlayerId, subWorldId)

fun SimulationContext.observePostMatchFullMap(
    world: WorldHandle,
    viewerPlayerId: String,
    subWorldId: String,
): PlayerObservation = observations.observePostMatchFullMap(world, viewerPlayerId, subWorldId)

/**
 * Returns alive, non-reclaimed units owned by [playerId] on accessible stages.
 * Strictly obeys `ADR-015`: players always know the existence and location of their own forces
 * across sub-worlds, while zero hostile or neutral information is ever exposed.
 */
fun SimulationContext.observeOwnUnitsAcrossSubWorlds(
    world: WorldHandle,
    playerId: String,
): Map<String, OwnedUnitWorldLocator> {
    checkKnowledgeWorld(world)
    val root = checkNotNull(rootScenario)
    if (root.players.none { it.playerId == playerId }) {
        throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
    }
    val allowed = currentStepState.accessFor(root, playerId).labels
    val out = LinkedHashMap<String, OwnedUnitWorldLocator>()
    SubWorldStateMount.forEachSubWorldUnits(currentStepState) { wid, unitsMap ->
        if (wid !in allowed) return@forEachSubWorldUnits
        for (unit in unitsMap.values) {
            if (unit.alive && !unit.reclaimed && unit.ownerPlayerId == playerId) {
                out[unit.unitId] = OwnedUnitWorldLocator(unit.unitId, wid, unit.position)
            }
        }
    }
    return Collections.unmodifiableMap(out)
}

internal fun SimulationContext.validateSandboxSpawn(
    command: SandboxCommand.Spawn,
    generation: Long,
    sequence: Long,
    targetSubWorldId: String?,
): SimulationError? = sandboxCommands.validateSandboxSpawn(command, generation, sequence, targetSubWorldId)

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

data class StageChoice(val worldId: String, val label: String?, val sleeping: Boolean)

data class StageDirectory internal constructor(
    val choices: List<StageChoice>,
    val fallback: String?,
    val destroyed: Set<String>,
) {
    internal companion object {
        val EMPTY = StageDirectory(emptyList(), null, emptySet())
    }
}

/** Resolve focus before reading any terrain or entities, including a revoked current stage. */
fun SimulationContext.observeStages(world: WorldHandle, playerId: String?, focus: String? = null): StageDirectory {
    checkKnowledgeWorld(world)
    val root = checkNotNull(rootScenario)
    val state = currentStepState
    val slots = state.subWorlds.orEmpty()
    val view = if (playerId == null) {
        check(isPureAiSpectatorScenario || isReplayWorld || matchRules.isMatchFinished)
        root.effectiveSubWorlds().filter { slots[it.worldId]?.destroyed != true }.map {
            StageChoice(it.worldId, it.displayName, slots[it.worldId]?.sleeping == true)
        } to null
    } else {
        if (root.players.none { it.playerId == playerId }) throw KnowledgeException("unknown-player", "No such seat")
        val access = state.accessFor(root, playerId)
        access.labels.map { (id, label) -> StageChoice(id, label, slots[id]?.sleeping == true) } to access.redirects[focus ?: root.defaultWorldId]
    }
    return StageDirectory(Collections.unmodifiableList(view.first), view.second,
        Collections.unmodifiableSet(slots.filterValues { it.destroyed }.keys))
}

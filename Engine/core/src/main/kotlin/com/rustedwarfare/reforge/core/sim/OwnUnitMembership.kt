package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.knowledge.KnowledgeException
import java.util.Collections

/** Membership survives a hidden tab. Locations still require normal, visible stage access. */
internal fun SimulationContext.collectLivingOwnIds(world: WorldHandle, playerId: String): Set<String> {
    checkKnowledgeWorld(world)
    if (checkNotNull(rootScenario).players.none { it.playerId == playerId }) {
        throw KnowledgeException("unknown-player", "Player is not declared in the current scenario")
    }
    val state = currentStepState
    val ids = LinkedHashSet<String>()
    fun collect(stage: StepState) {
        for (unit in stage.units.values) {
            if (unit.ownerPlayerId == playerId && unit.alive && !unit.reclaimed) ids.add(unit.unitId)
        }
    }
    val stages = state.subWorlds
    if (stages == null) collect(state)
    else for ((id, slot) in stages) {
        // Read the active mount directly, without writing it back to the stored slot.
        if (!slot.destroyed) collect(if (id == state.activeSubWorldId) state else slot.state)
    }
    return Collections.unmodifiableSet(ids)
}

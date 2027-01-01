package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.primitives.TileDeltaRuntime

/** Keep mailbox, zone, tile and script hooks in one order for both world modes. */
internal object SimulationStepEndSettlement {
    fun settlePostPhysics(
        context: SimulationContext,
        candidate: CandidateStep,
        rootScenario: Scenario,
        step: Step,
        swMap: Map<String, SubWorldSlot>? = null,
        transferScenario: Scenario = rootScenario,
    ): Set<String> {
        val state = candidate.state
        val runHooks = swMap != null || rootScenario.compiledScript != null
        if (runHooks) {
            EndOfTickTransferMailbox.refreshHysteresisLocks(state, step.stepIndex)
            context.scriptBus.onPostPhysicsPreMailbox(context, rootScenario, step.stepIndex)
        }
        val transfers = if (swMap != null || state.transferHysteresisLocks.isNotEmpty() ||
            state.regionTransferLinks.isNotEmpty() || state.pendingTransfers.isNotEmpty()
        ) {
            if (!runHooks) EndOfTickTransferMailbox.refreshHysteresisLocks(state, step.stepIndex)
            state.totalHysteresisSkips += EndOfTickTransferMailbox.evaluateRegionTransferLinks(context, state, transferScenario)
            EndOfTickTransferMailbox.settleAll(context, state, transferScenario, step.stepIndex, candidate.planningRollback)
                .also { state.totalHysteresisSkips += it.skippedByHysteresisCount }
        } else null
        val zones = if (swMap != null || state.pendingZoneMutations.isNotEmpty()) {
            PlayableZoneRuntime.settlePendingMutations(context, state, rootScenario)
        } else emptySet()
        val tiles = if (swMap != null || state.pendingTileMutations.isNotEmpty()) {
            TileDeltaRuntime.settlePendingMutations(context, state, rootScenario)
        } else emptySet()
        if (runHooks) context.scriptBus.onPostMailboxSettlement(context, rootScenario, transfers?.arrivals.orEmpty(), step.stepIndex)
        if (swMap == null) return emptySet()
        val reStage = LinkedHashSet<String>()
        reStage.addAll(checkNotNull(transfers).affectedWorldIds)
        reStage.addAll(zones)
        reStage.addAll(tiles)
        if (rootScenario.compiledScript != null) {
            for (sw in rootScenario.subWorlds) if (swMap[sw.worldId]?.awake == true) reStage.add(sw.worldId)
        }
        return reStage
    }
}

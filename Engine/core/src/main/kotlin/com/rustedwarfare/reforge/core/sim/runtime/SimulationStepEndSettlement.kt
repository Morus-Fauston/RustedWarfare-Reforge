package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.primitives.TileDeltaRuntime

internal data class MultiWorldStepEndResult(
    val reStageWorldIds: Set<String>,
)

/**
 * Step-end transfer mailbox, playable-zone mask, and sparse tile-delta settlement helper
 * extracted from [SimulationStepRunner] to preserve identical 4-stage tick ordering across
 * multi-world and single-world candidate steps.
 */
internal object SimulationStepEndSettlement {
    fun settleMultiWorldPostPhysics(
        context: SimulationContext,
        candidate: CandidateStep,
        rootScenario: Scenario,
        swMap: Map<String, SubWorldSlot>,
        step: Step,
    ): MultiWorldStepEndResult {
        EndOfTickTransferMailbox.refreshHysteresisLocks(candidate.state, step.stepIndex)
        context.scriptBus.onPostPhysicsPreMailbox(context, rootScenario, step.stepIndex)
        candidate.state.totalHysteresisSkips +=
            EndOfTickTransferMailbox.evaluateRegionTransferLinks(context, candidate.state, rootScenario)
        val settlement = EndOfTickTransferMailbox.settleAll(
            context = context,
            state = candidate.state,
            rootScenario = rootScenario,
            currentStep = step.stepIndex,
            planningRollback = candidate.planningRollback,
        )
        candidate.state.totalHysteresisSkips += settlement.skippedByHysteresisCount
        val zoneAffected = PlayableZoneRuntime.settlePendingMutations(context, candidate.state, rootScenario)
        val tileAffected = TileDeltaRuntime.settlePendingMutations(context, candidate.state, rootScenario)
        context.scriptBus.onPostMailboxSettlement(context, rootScenario, settlement.arrivals, step.stepIndex)
        val reStage = LinkedHashSet<String>(settlement.affectedWorldIds.size + zoneAffected.size + tileAffected.size)
        reStage.addAll(settlement.affectedWorldIds)
        reStage.addAll(zoneAffected)
        reStage.addAll(tileAffected)
        if (rootScenario.compiledScript != null) {
            for (sw in rootScenario.subWorlds) if (swMap[sw.worldId]?.awake == true) reStage.add(sw.worldId)
        }
        return MultiWorldStepEndResult(reStage)
    }
}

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

private fun StateWriter.results(state: StepState, values: List<ActionResult>) {
    stream.list(values) { result ->
        writeActionResult(result)
        optional(state.actionResultOwners[result]) { string(it) }
    }
}

private fun StateReader.results(state: StepState) = stream.list {
    readActionResult().also { result -> optional { string() }?.let { state.actionResultOwners[result] = it } }
}

internal fun StateWriter.writePublication(state: StepState) {
    writeWindows(state)
    results(state, state.pendingActionResults)
    results(state, state.deferredWindowActionResults)
    val committed = checkNotNull(state.committedObservation)
    stream.boolean(state.publication.deferred)
    stream.boolean(committed === state.latestObservation)
    stream.list(committed.events) { writeEvent(it) }
    results(state, committed.actionResults)
    stream.list(committed.cohortMissionEvents) { writeCohortMissionEvent(it) }
    stream.list(committed.projectileEvents) { writeProjectileEventObservation(it) }
    stream.list(committed.soundTriggers) { writeSoundTriggerObservation(it) }
    optional(committed.timedSoundTriggers) { sounds ->
        stream.list(sounds) { (step, sound) -> long(step); writeSoundTriggerObservation(sound) }
    }
}

internal fun StateReader.readPublication(context: SimulationContext) {
    val state = context.currentStepState
    readWindows(state)
    state.pendingActionResults = results(state).toMutableList()
    state.deferredWindowActionResults = results(state).toMutableList()
    val deferred = stream.boolean()
    val latest = stream.boolean()
    val frame = if (deferred) null else context.observations.makeObservation(state.stepIndex, state.simulationTime, true, state.revision,
        includeDeferredWindow = false, includeCurrentPending = false, drainDeferredWindow = false, registerUnmaterialized = false)
    val restored = Observation(
        sampleId = frame?.sampleId ?: "${world.id}:deferred:${state.stepIndex}",
        worldId = world.id,
        scenarioId = checkNotNull(context.currentScenario).scenarioId,
        stepIndex = state.stepIndex,
        simulationTime = state.simulationTime,
        events = stream.list { readEvent() },
        actionResults = results(state),
        cohortMissionEvents = stream.list { readCohortMissionEvent() },
        projectileEvents = stream.list { readProjectileEventObservation() },
        soundTriggers = stream.list { readSoundTriggerObservation() },
        timedSoundTriggers = optional { stream.list { long() to readSoundTriggerObservation() } },
        combat = frame?.combat, economy = frame?.economy, production = frame?.production, upgrades = frame?.upgrades,
        construction = frame?.construction, matchOutcome = state.matchRuntime?.observe(),
        payloadSupplier = if (frame == null) PublicationWindow.emptyPayload else frame::ensureMaterialized,
    )
    state.publication.restore(restored, deferred, latest)
}

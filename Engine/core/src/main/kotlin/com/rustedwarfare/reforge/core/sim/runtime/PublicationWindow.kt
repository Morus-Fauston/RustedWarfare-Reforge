package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.*
import java.util.IdentityHashMap

/** A candidate owns its window. Rolling back the StepState restores the previous window intact. */
internal class PublicationWindow(private val state: StepState) {
    enum class Phase { INITIAL, COMMITTED, DEFERRED_PLACEHOLDER }

    var phase = if (state.hasAdvanced) Phase.COMMITTED else Phase.INITIAL
        private set
    val deferred get() = phase == Phase.DEFERRED_PLACEHOLDER

    fun inherit(previous: PublicationWindow) {
        phase = previous.phase
    }

    fun invalidate() {
        state.latestObservation = null
    }

    fun canRecycle(): Boolean =
        (deferred || state.committedObservation?.isMaterialized != false) &&
            state.latestObservation?.isMaterialized != false &&
            state.unmaterializedObservations.all { it.isMaterialized }

    fun release() {
        state.deferredWindowEvents.clear()
        state.deferredWindowCohortMissionEvents.clear()
        state.deferredWindowProjectileEvents.clear()
        state.deferredWindowActionResults.clear()
        state.deferredWindowSoundTriggers.clear()
        state.unmaterializedObservations.clear()
        state.committedObservation = null
        invalidate()
        phase = Phase.INITIAL
    }

    fun materializeRetained() {
        // An empty placeholder owns no live payload. Do not drain the window on a mutation.
        if (!deferred) state.committedObservation?.ensureMaterialized()
        state.latestObservation?.ensureMaterialized()
        for (frame in state.unmaterializedObservations) frame.ensureMaterialized()
        state.unmaterializedObservations.clear()
    }

    fun retain(frame: Observation) {
        state.unmaterializedObservations.removeAll { it.isMaterialized }
        state.unmaterializedObservations.add(frame)
    }

    fun restore(frame: Observation, placeholder: Boolean, latest: Boolean) {
        require(!placeholder || !latest) { "A deferred frame cannot be externally published" }
        state.unmaterializedObservations.clear()
        install(frame, if (placeholder) Phase.DEFERRED_PLACEHOLDER else Phase.COMMITTED, latest)
        if (!placeholder) retain(frame)
    }

    private fun install(frame: Observation, next: Phase, latest: Boolean) {
        phase = next
        state.committedObservation = frame
        state.latestObservation = frame.takeIf { latest }
    }

    fun observe(builder: WorldObservationBuilder): Observation {
        state.latestObservation?.let { return it }
        fun build(history: Boolean, pending: Boolean) = builder.makeObservation(
            state.stepIndex, state.simulationTime, state.hasAdvanced, state.revision,
            includeDeferredWindow = history, includeCurrentPending = pending,
        )
        if (deferred) {
            // Between-step commands belong only to the latest view. Keep the committed baseline separate.
            val pending = state.pendingEvents.isNotEmpty() || state.pendingCohortMissionEvents.isNotEmpty() ||
                state.pendingActionResults.isNotEmpty() || state.pendingProjectileEvents.isNotEmpty() ||
                state.pendingSoundTriggers.isNotEmpty()
            val settled = build(history = true, pending = false)
            install(settled, Phase.COMMITTED, latest = !pending)
            if (!pending) return settled
        }
        return build(history = false, pending = true).also { state.latestObservation = it }
    }

    class Baseline(
        val events: List<Event>,
        val results: List<ActionResult>,
        val owners: IdentityHashMap<ActionResult, String>,
        val missions: List<CohortMissionEvent>,
    )

    private fun ownersOf(results: List<ActionResult>): IdentityHashMap<ActionResult, String> {
        val owners = IdentityHashMap<ActionResult, String>(results.size)
        for (result in results) state.actionResultOwners[result]?.let { owners[result] = it }
        return owners
    }

    /** Freeze once for the complete seat batch, without consuming the external observation window. */
    fun baseline(): Baseline {
        val committed = if (deferred) null else state.committedObservation
        val latest = state.latestObservation
        fun <T> collect(history: List<T>, pending: List<T>, view: (Observation) -> List<T>): List<T> {
            val first = committed?.let(view).orEmpty()
            if (latest != null) {
                val last = view(latest)
                if (latest === committed || first.isEmpty()) return last
                return if (last.isEmpty()) first else first + last
            }
            if (history.isEmpty() && pending.isEmpty()) return first
            return buildList(first.size + history.size + pending.size) {
                addAll(first)
                addAll(history)
                addAll(pending)
            }
        }
        val events = collect(state.deferredWindowEvents, state.pendingEvents) { it.events }
        val results = collect(state.deferredWindowActionResults, state.pendingActionResults) { it.actionResults }
        val missions = collect(state.deferredWindowCohortMissionEvents, state.pendingCohortMissionEvents) { it.cohortMissionEvents }
        return Baseline(events, results, ownersOf(results), missions)
    }

    class Contents(
        val events: List<Event>,
        val results: List<ActionResult>,
        val missions: List<CohortMissionEvent>,
        val projectiles: List<ProjectileEventObservation>,
        val sounds: List<SoundTriggerObservation>,
        val timedSounds: List<Pair<Long, SoundTriggerObservation>>?,
    )

    fun contents(step: Long, history: Boolean, pending: Boolean, drain: Boolean): Contents {
        fun <T> merge(older: MutableList<T>, current: List<T>): List<T> {
            if (!history || older.isEmpty()) return if (pending) current.toList() else emptyList()
            val combined = if (pending && current.isNotEmpty()) older + current else older.toList()
            if (drain) older.clear()
            return combined
        }
        val past = state.deferredWindowSoundTriggers
        val current = if (pending) state.pendingSoundTriggers else emptyList()
        val timed = if (history && past.isNotEmpty()) {
            buildList(past.size + current.size) {
                addAll(past)
                for (sound in current) add(step to sound)
            }.also { if (drain) past.clear() }
        } else null
        return Contents(
            merge(state.deferredWindowEvents, state.pendingEvents),
            merge(state.deferredWindowActionResults, state.pendingActionResults),
            merge(state.deferredWindowCohortMissionEvents, state.pendingCohortMissionEvents),
            merge(state.deferredWindowProjectileEvents, state.pendingProjectileEvents),
            timed?.map { it.second } ?: current.toList(), timed,
        )
    }

    fun publish(
        input: Scenario, worldId: String, step: Step, nextTime: Double, nextRevision: Long,
        materialize: Boolean, observe: (Long, Double, Long) -> Observation,
    ): Observation {
        val frame = if (materialize) {
            observe(step.stepIndex, nextTime, nextRevision)
        } else {
            placeholder(input, worldId, step, nextTime, nextRevision)
        }
        val next = if (materialize) Phase.COMMITTED else Phase.DEFERRED_PLACEHOLDER
        install(frame, next, latest = materialize)
        state.actionResultOwners = ownersOf(if (materialize) frame.actionResults else state.deferredWindowActionResults)
        state.pendingEvents.clear()
        state.pendingCohortMissionEvents.clear()
        state.pendingProjectileEvents.clear()
        state.pendingSoundTriggers.clear()
        state.pendingActionResults.clear()
        return frame
    }

    private fun placeholder(input: Scenario, worldId: String, step: Step, nextTime: Double, nextRevision: Long): Observation {
        // Events accumulate across hidden steps. Action results describe only the last committed step.
        if (state.pendingEvents.isNotEmpty()) state.deferredWindowEvents.addAll(state.pendingEvents)
        if (state.pendingCohortMissionEvents.isNotEmpty()) {
            state.deferredWindowCohortMissionEvents.addAll(state.pendingCohortMissionEvents)
        }
        if (state.pendingProjectileEvents.isNotEmpty()) state.deferredWindowProjectileEvents.addAll(state.pendingProjectileEvents)
        state.deferredWindowActionResults.clear()
        if (state.pendingActionResults.isNotEmpty()) state.deferredWindowActionResults.addAll(state.pendingActionResults)
        if (state.pendingSoundTriggers.isNotEmpty()) {
            for (trigger in state.pendingSoundTriggers) {
                state.deferredWindowSoundTriggers += step.stepIndex to trigger
            }
        }
        val timed = if (state.deferredWindowSoundTriggers.isEmpty()) null else immutable(state.deferredWindowSoundTriggers)
        val allTriggers = timed?.map { it.second } ?: emptyList()
        return Observation(
            sampleId = "${input.scenarioId}:deferred:step${step.stepIndex}:$nextRevision",
            worldId = worldId,
            scenarioId = input.scenarioId,
            stepIndex = step.stepIndex,
            simulationTime = nextTime,
            events = emptyList(),
            actionResults = emptyList(),
            projectileEvents = emptyList(),
            soundTriggers = allTriggers,
            timedSoundTriggers = timed,
            matchOutcome = state.matchRuntime?.observe(),
            payloadSupplier = emptyPayload,
        )
    }

    companion object {
        // New and restored placeholders must never retain mutable world containers.
        val emptyPayload: () -> LazyObservationPayload = {
            LazyObservationPayload(
                units = emptyList(),
                projectiles = emptyList(),
                combat = null,
                economy = null,
                production = null,
                upgrades = null,
                construction = null,
                incomeStates = emptyList(),
                reclaimedUnitIds = null,
            )
        }

        // Detached public observations carry the fixed-tick clock. The first committed step has time 1.
        fun isInitial(simulationTime: Double, stepIndex: Long): Boolean = stepIndex == 0L && simulationTime == 0.0
    }
}

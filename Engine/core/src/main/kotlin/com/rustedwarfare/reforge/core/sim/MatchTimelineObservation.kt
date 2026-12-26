package com.rustedwarfare.reforge.core.sim

/**
 * Kernel-level secrecy gate for authoritative 300-step 4-metric timeline statistics
 * (`ENG-P041-002` / `ADR-031 §8`):
 * returns empty unless the match is finished, running in read-only replay, or a pure all-AI
 * spectator match (zero [PlayerControl.LOCAL] seats). Never injected into live [PlayerObservation].
 */
fun SimulationContext.observeMatchTimelineSeries(world: WorldHandle): MatchTimelineSeries {
    checkKnowledgeWorld(world)
    val state = currentStepState
    val finished = state.matchRuntime?.let { it.publishMatchOutcome && it.outcomeKind != MatchOutcomeKind.ONGOING } == true
    if (!finished && !isReplayWorld && !isPureAiSpectatorScenario) return MatchTimelineSeries.EMPTY
    return state.matchTimeline?.toSeries() ?: MatchTimelineSeries.EMPTY
}

fun SimulationContext.observeMatchTimeline(world: WorldHandle): List<MatchTimelineSample> =
    observeMatchTimelineSeries(world).samples

/** Zero-allocation secrecy-gated check for whether timeline samples are visible to the UI. */
fun SimulationContext.hasMatchTimelineSamples(world: WorldHandle): Boolean {
    checkKnowledgeWorld(world)
    val state = currentStepState
    val finished = state.matchRuntime?.let { it.publishMatchOutcome && it.outcomeKind != MatchOutcomeKind.ONGOING } == true
    if (!finished && !isReplayWorld && !isPureAiSpectatorScenario) return false
    return (state.matchTimeline?.sampleCount ?: 0) > 0
}

/** Zero-allocation secrecy-gated revision token used by client chart panels to avoid per-frame series rebuilds. */
fun SimulationContext.matchTimelineRevision(world: WorldHandle): Long {
    checkKnowledgeWorld(world)
    val state = currentStepState
    val finished = state.matchRuntime?.let { it.publishMatchOutcome && it.outcomeKind != MatchOutcomeKind.ONGOING } == true
    if (!finished && !isReplayWorld && !isPureAiSpectatorScenario) return -1L
    val tracker = state.matchTimeline ?: return -1L
    return if (tracker.sampleCount <= 0) 0L else tracker.seriesRevision
}

/** Monotonic count of full timeline series materializations (`toSeries()`) on the active world. */
fun SimulationContext.matchTimelineSeriesMaterializationCount(world: WorldHandle): Long {
    checkKnowledgeWorld(world)
    return currentStepState.matchTimeline?.toSeriesCallCountForTest ?: 0L
}

package com.rustedwarfare.reforge.core.sim.economy

import com.rustedwarfare.reforge.core.sim.Event
import com.rustedwarfare.reforge.core.sim.MatchEliminationReason
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.primitives.OutcomeDirectiveKind
import com.rustedwarfare.reforge.core.sim.runtime.StepState

/**
 * Direct authoritative match outcome settlement helper for `WorldPrimitiveCommand.Outcome`
 * (`ENG-P040-002`), extracted so [MatchRuleEngine] stays compact under the 950-line gate.
 */
internal object MatchRuleOutcomeHelper {
    fun forceOutcome(
        state: StepState,
        scenario: Scenario,
        kind: OutcomeDirectiveKind,
        targetSpec: String?,
        stepIndex: Long,
        simTime: Double,
    ): Boolean {
        val existing = state.matchRuntime
        if (existing != null && existing.publishMatchOutcome && existing.outcomeKind != MatchOutcomeKind.ONGOING) {
            return false
        }
        val runtime = ensurePublishableMatchRuntime(state, scenario)
        val players = state.dynamicRules.resolveEffectivePlayers(scenario.players)

        when (kind) {
            OutcomeDirectiveKind.DRAW -> {
                runtime.outcomeKind = MatchOutcomeKind.DRAW
                runtime.winningTeamId = null
                runtime.winningPlayerIds = emptySet()
                runtime.finishedAtStep = stepIndex
                runtime.finishedAtTime = simTime
                state.scheduledActions.clear()
                state.pendingEvents += Event("match-ended", null)
                PostMatchTimelineTracker.sampleStepEnd(state, scenario, stepIndex, simTime)
                return true
            }
            OutcomeDirectiveKind.VICTORY -> {
                val spec = targetSpec?.takeIf { it.isNotBlank() } ?: return false
                val winners = state.dynamicRules.resolveTargets(scenario.players, spec)
                    .filter { MatchRuleEngine.isParticipantPlayer(it) }
                if (winners.isEmpty()) return false
                val winnerIds = LinkedHashSet<String>()
                for (w in winners) {
                    winnerIds.add(w.playerId)
                    val wt = w.teamId?.takeIf { it.isNotBlank() }
                    if (wt != null) {
                        for (p in players) {
                            if (MatchRuleEngine.isParticipantPlayer(p) && p.teamId == wt) {
                                winnerIds.add(p.playerId)
                            }
                        }
                    }
                }
                for ((pid, stats) in runtime.participants) {
                    if (pid !in winnerIds && stats.status == MatchPlayerStatus.ACTIVE) {
                        stats.status = MatchPlayerStatus.ELIMINATED
                        stats.eliminationReason = MatchEliminationReason.LOST_SURVIVAL_PIVOT
                        stats.eliminatedAtStep = stepIndex
                        state.matchTimeline?.recordEliminated(pid, stepIndex)
                    }
                }
                val displayTeam = winners.first().teamId ?: winners.first().playerId
                runtime.outcomeKind = MatchOutcomeKind.TEAM_VICTORY
                runtime.winningTeamId = displayTeam
                runtime.winningPlayerIds = winnerIds
                runtime.finishedAtStep = stepIndex
                runtime.finishedAtTime = simTime
                state.scheduledActions.clear()
                state.pendingEvents += Event("match-ended", displayTeam)
                PostMatchTimelineTracker.sampleStepEnd(state, scenario, stepIndex, simTime)
                return true
            }
            OutcomeDirectiveKind.DEFEAT -> {
                val spec = targetSpec?.takeIf { it.isNotBlank() } ?: return false
                val losers = state.dynamicRules.resolveTargets(scenario.players, spec)
                    .filter { MatchRuleEngine.isParticipantPlayer(it) }
                if (losers.isEmpty()) return false
                val loserIds = losers.mapTo(LinkedHashSet()) { it.playerId }
                for (pid in loserIds) {
                    val stats = runtime.participants[pid] ?: continue
                    if (stats.status == MatchPlayerStatus.ACTIVE) {
                        stats.status = MatchPlayerStatus.ELIMINATED
                        stats.eliminationReason = MatchEliminationReason.LOST_SURVIVAL_PIVOT
                        stats.eliminatedAtStep = stepIndex
                        state.matchTimeline?.recordEliminated(pid, stepIndex)
                    }
                }
                val remaining = runtime.participants.values.filter { it.status == MatchPlayerStatus.ACTIVE }
                if (remaining.isEmpty()) {
                    runtime.outcomeKind = MatchOutcomeKind.DRAW
                    runtime.winningTeamId = null
                    runtime.winningPlayerIds = emptySet()
                } else {
                    val winnerIds = remaining.mapTo(LinkedHashSet()) { it.playerId }
                    val displayTeam = remaining.first().teamId ?: remaining.first().playerId
                    runtime.outcomeKind = MatchOutcomeKind.TEAM_VICTORY
                    runtime.winningTeamId = displayTeam
                    runtime.winningPlayerIds = winnerIds
                }
                runtime.finishedAtStep = stepIndex
                runtime.finishedAtTime = simTime
                state.scheduledActions.clear()
                state.pendingEvents += Event("match-ended", runtime.winningTeamId)
                PostMatchTimelineTracker.sampleStepEnd(state, scenario, stepIndex, simTime)
                return true
            }
        }
    }

    private fun ensurePublishableMatchRuntime(state: StepState, scenario: Scenario): MatchRuntimeState {
        val existing = state.matchRuntime
        if (existing != null && existing.publishMatchOutcome) {
            return existing
        }
        val players = state.dynamicRules.resolveEffectivePlayers(scenario.players)
        val participants = LinkedHashMap<String, MutablePlayerMatchStats>()
        val teamKeys = LinkedHashSet<String>()
        for (p in players) {
            if (!MatchRuleEngine.isParticipantPlayer(p)) continue
            val existingStats = existing?.participants?.get(p.playerId)
            val key = MatchRuleEngine.normalizedTeamKey(p)
            teamKeys.add(key)
            participants[p.playerId] = existingStats?.copy() ?: MutablePlayerMatchStats(
                playerId = p.playerId,
                teamId = p.teamId,
                normalizedTeamKey = key,
            )
        }
        return MatchRuntimeState(
            publishMatchOutcome = true,
            winMode = existing?.winMode ?: scenario.matchRulesContract?.winMode ?: MatchWinMode.STANDARD,
            incomeMultiplier = existing?.incomeMultiplier ?: scenario.matchRulesContract?.incomeMultiplier ?: 1.0f,
            initialDistinctTeamCount = maxOf(teamKeys.size, 2),
            participants = participants,
        ).also { state.matchRuntime = it }
    }
}

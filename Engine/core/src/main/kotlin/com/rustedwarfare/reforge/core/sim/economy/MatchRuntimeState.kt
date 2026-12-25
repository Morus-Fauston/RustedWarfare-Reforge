package com.rustedwarfare.reforge.core.sim.economy

import com.rustedwarfare.reforge.core.sim.MatchEliminationReason
import com.rustedwarfare.reforge.core.sim.MatchOutcomeKind
import com.rustedwarfare.reforge.core.sim.MatchOutcomeObservation
import com.rustedwarfare.reforge.core.sim.MatchPlayerStatus
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.PlayerMatchStats
import com.rustedwarfare.reforge.core.sim.runtime.sameOrder

/**
 * Per-participant mutable match stats and overall runtime state extracted from [MatchRuleEngine]
 * so [MatchRuleEngine] stays well below the 950-line monolith guard (`ENG-P041-002`).
 * [PlayerMatchStats] observation signature remains 100% source/binary compatible with `:Engine:research`.
 */
internal class MutablePlayerMatchStats(
    val playerId: String,
    val teamId: String?,
    val normalizedTeamKey: String,
    var status: MatchPlayerStatus = MatchPlayerStatus.ACTIVE,
    var eliminationReason: MatchEliminationReason? = null,
    var eliminatedAtStep: Long? = null,
    var unitsProduced: Int = 0,
    var buildingsConstructed: Int = 0,
    var unitsKilled: Int = 0,
    var unitsLost: Int = 0,
    var totalIncomeCredits: Double = 0.0,
) {
    fun copyFrom(source: MutablePlayerMatchStats) {
        status = source.status
        eliminationReason = source.eliminationReason
        eliminatedAtStep = source.eliminatedAtStep
        unitsProduced = source.unitsProduced
        buildingsConstructed = source.buildingsConstructed
        unitsKilled = source.unitsKilled
        unitsLost = source.unitsLost
        totalIncomeCredits = source.totalIncomeCredits
    }

    fun copy(): MutablePlayerMatchStats = MutablePlayerMatchStats(
        playerId = playerId,
        teamId = teamId,
        normalizedTeamKey = normalizedTeamKey,
        status = status,
        eliminationReason = eliminationReason,
        eliminatedAtStep = eliminatedAtStep,
        unitsProduced = unitsProduced,
        buildingsConstructed = buildingsConstructed,
        unitsKilled = unitsKilled,
        unitsLost = unitsLost,
        totalIncomeCredits = totalIncomeCredits,
    )

    fun toObservation(): PlayerMatchStats = PlayerMatchStats(
        playerId = playerId,
        teamId = teamId,
        status = status,
        eliminationReason = eliminationReason,
        eliminatedAtStep = eliminatedAtStep,
        unitsProduced = unitsProduced,
        buildingsConstructed = buildingsConstructed,
        unitsKilled = unitsKilled,
        unitsLost = unitsLost,
        totalIncomeCredits = totalIncomeCredits,
    )
}

internal class MatchRuntimeState(
    val publishMatchOutcome: Boolean,
    val winMode: MatchWinMode,
    val incomeMultiplier: Float,
    val initialDistinctTeamCount: Int,
    val participants: LinkedHashMap<String, MutablePlayerMatchStats>,
    var outcomeKind: MatchOutcomeKind = MatchOutcomeKind.ONGOING,
    var winningTeamId: String? = null,
    var winningPlayerIds: Set<String> = emptySet(),
    var finishedAtStep: Long? = null,
    var finishedAtTime: Double? = null,
) {
    fun fork(recycle: MatchRuntimeState? = null): MatchRuntimeState {
        val dst = recycle?.takeIf {
            it.publishMatchOutcome == publishMatchOutcome && it.winMode == winMode &&
                it.incomeMultiplier.toRawBits() == incomeMultiplier.toRawBits() &&
                it.initialDistinctTeamCount == initialDistinctTeamCount
        } ?: MatchRuntimeState(publishMatchOutcome, winMode, incomeMultiplier, initialDistinctTeamCount, LinkedHashMap())
        if (!dst.participants.keys.sameOrder(participants.keys)) dst.participants.clear()
        for ((id, src) in participants) {
            val stats = dst.participants[id]
            if (stats != null && stats.playerId == src.playerId && stats.teamId == src.teamId &&
                stats.normalizedTeamKey == src.normalizedTeamKey
            ) stats.copyFrom(src) else dst.participants[id] = src.copy()
        }
        dst.outcomeKind = outcomeKind
        dst.winningTeamId = winningTeamId
        dst.winningPlayerIds = winningPlayerIds
        dst.finishedAtStep = finishedAtStep
        dst.finishedAtTime = finishedAtTime
        return dst
    }

    fun observe(): MatchOutcomeObservation? {
        if (!publishMatchOutcome) return null
        return MatchOutcomeObservation(
            winMode = winMode,
            kind = outcomeKind,
            winningTeamId = winningTeamId,
            winningPlayerIds = winningPlayerIds,
            finishedAtStep = finishedAtStep,
            finishedAtTime = finishedAtTime,
            playerStats = participants.values.map { it.toObservation() },
        )
    }
}

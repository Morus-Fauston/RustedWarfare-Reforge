package com.rustedwarfare.reforge.client.session

import com.rustedwarfare.reforge.core.ai.BasicSkirmishAiController
import com.rustedwarfare.reforge.core.ai.DecisionReason
import com.rustedwarfare.reforge.core.sim.UnitObservation

/** F3 is a monospace, single-line readout. Never project a different seat's private orders into a fogged view. */
internal class AiSummary(
    private val session: SandboxSession,
    private val seats: Map<String, BasicSkirmishAiController>,
) {
    val personalities get() = seats.mapValues { it.value.profile.personality }

    fun line(unit: UnitObservation?): String? {
        val perspective = session.spectatorViewPlayerId
        val viewer = unit?.ownerPlayerId ?: perspective
        val player = if (session.isPostMatchFullMapReplay && unit == null && viewer !in seats) {
            seats.keys.firstOrNull() ?: return null
        } else viewer ?: return null
        val bot = seats[player] ?: return null
        val fullView = session.isPostMatchFullMapReplay || session.options.mode == SandboxMode.NO_FOG ||
            session.isAllAiSpectator && perspective == null
        if (!fullView && player != perspective) return "AI $player | unknown"
        val record = bot.latestDecision ?: return if (session.isPostMatchFullMapReplay) "AI $player | idle" else "AI $player | unknown"
        val phase = unit?.let { bot.phaseFor(it.unitId) } ?: record.phases.maxByOrNull { it.value }?.key
        val reason = when (record.reason) {
            DecisionReason.RALLY -> {
                val tier = bot.profile.personality.weights.rally
                "rally ${(100 * tier.ratio).toInt()}%"
            }
            DecisionReason.STALLED_ASSAULT -> "front stalled"
            DecisionReason.LOST_ASSAULT -> "wave lost"
            DecisionReason.SCOUT_FLANK -> "scout flank"
            DecisionReason.FLANK_ADVANCE -> "flank push"
            DecisionReason.DIRECT_ROUTE_REOPENED -> "route clear"
            DecisionReason.ADVANCE -> "push objective"
            DecisionReason.REPAIR -> "field repair"
            DecisionReason.RECALL -> "base defense"
            else -> record.reason.name.lowercase()
        }
        return "AI $player | ${phase?.name?.lowercase() ?: if (session.isPostMatchFullMapReplay) "idle" else "unknown"} | $reason"
    }
}

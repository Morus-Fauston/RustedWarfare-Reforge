package com.rustedwarfare.reforge.research

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.sim.*
import org.hjson.JsonObject

data class SeatSetup(val controller: String, val personality: String, val difficulty: String, val cohorts: Boolean)

data class TournamentSeatStats(
    val setup: SeatSetup, val income: Double, val killed: Int, val lost: Int,
    val fielded: Int, val engaged: Int, val reorders: Int, val decisionNs: Map<Int, Long>,
) {
    internal fun json(): String = JsonObject()
        .add("setup", JsonObject().add("controller", setup.controller).add("personality", setup.personality)
            .add("difficulty", setup.difficulty).add("cohorts", setup.cohorts))
        .add("income", income).add("killed", killed).add("lost", lost)
        .add("fielded", fielded).add("engaged", engaged).add("reorders", reorders)
        .add("decisionNs", JsonObject().apply { for ((step, ns) in decisionNs) add(step.toString(), ns) })
        .toString()
}

/** The evaluator samples completed frames outside the AI. Only seat-filtered inputs reach the delegate. */
internal class TournamentSeat(
    private val player: String,
    private val delegate: AiController,
) : AiController by delegate {
    private val profile = delegate as? BasicSkirmishAiController
    private val setup = SeatSetup(
        delegate.id, profile?.profile?.personality?.name ?: "CUSTOM",
        profile?.profile?.difficulty?.name ?: "CUSTOM", profile?.useCohorts ?: false,
    )
    private val fielded = HashSet<String>()
    private val engaged = HashSet<String>()
    private var lastQueues = HashMap<String, List<UnitTask>>()
    private val timings = linkedMapOf<Int, Long>()
    private var reorders = 0
    private var scheduled = -1

    override fun shouldRun(stepIndex: Long): Boolean {
        scheduled = Math.toIntExact(stepIndex)
        return delegate.shouldRun(stepIndex)
    }

    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
        val start = System.nanoTime()
        delegate.onStep(observation, sink)
        timings[scheduled] = System.nanoTime() - start
    }

    /** Participation counts distinct mobile combatants with a target at least once. A queued
     * successor or an order after an idle frame does not count as replacing an active order. */
    fun sample(frame: Observation, combatTypes: Set<String>) {
        val queues = HashMap<String, List<UnitTask>>()
        for (unit in frame.units) {
            if (!unit.alive || unit.ownerPlayerId != player) continue
            val id = unit.unitId
            if (unit.typeId in combatTypes) {
                fielded.add(id)
                if (unit.attackTargetId != null) engaged.add(id)
            }
            val head = unit.tasks.firstOrNull() ?: continue
            val previous = lastQueues[id]
            if (previous != null && previous.none { it.actionId == head.actionId }) reorders++
            queues[id] = unit.tasks
        }
        lastQueues = queues
    }

    fun finish(frame: Observation): TournamentSeatStats {
        val stats = requireNotNull(frame.matchOutcome).playerStats.single { it.playerId == player }
        return TournamentSeatStats(
            setup, stats.totalIncomeCredits, stats.unitsKilled, stats.unitsLost,
            fielded.size, engaged.size, reorders, timings.toMap(),
        )
    }
}

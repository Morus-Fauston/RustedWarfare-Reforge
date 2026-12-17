package com.rustedwarfare.reforge.core.ai.example

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.sim.*
import kotlin.math.hypot

/** A minimal plug-in using only public seat capabilities. */
class ScoutAndAdvanceController : AuditedAiController {
    override val id = "scout-and-advance"
    private val history = DecisionHistory()
    override val latestDecision get() = history.latest
    override fun decisionHistory() = history.snapshot()
    private lateinit var seat: AiMatchContext
    private var sentScout = false
    private var scheduled = 0L

    override fun onMatchStart(context: AiMatchContext) {
        seat = context
        history.clear()
        sentScout = false
    }

    override fun shouldRun(stepIndex: Long): Boolean {
        scheduled = stepIndex
        return stepIndex % 60L == 1L
    }

    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
        val recorder = DecisionRecorder(sink, 2)
        val own = observation.units.filter { it.alive && it.ownerPlayerId == seat.playerId }
        val enemies = observation.units.filter { it.alive && seat.isHostile(it.ownerPlayerId) }
        val ready = own.filter { u ->
            val role = seat.unitIntrospections[u.typeId]
            u.tasks.isEmpty() && role != null && role.moveSpeed > 0 && role.canAttackLandUnits
        }
        if (ready.isNotEmpty()) {
            val origin = ready.first().position
            val targets = enemies.map { it.position }.ifEmpty {
                seat.initialSpawnPointsByPlayer.filterKeys(seat::isHostile).values.flatten()
            }
            val goal = targets.map { p -> p to recorder.score(p, hypot(p.x - origin.x, p.y - origin.y)) }
                .minByOrNull { it.second }?.first
            if (goal != null) {
                if (!sentScout) {
                    val scout = ready.maxBy { seat.unitIntrospections.getValue(it.typeId).moveSpeed }
                    sentScout = recorder.moveFor(listOf(scout.unitId), goal, DecisionReason.SCOUT).any { it is ActionResult.Accepted }
                } else {
                    recorder.submitGroupAttackMove(ready.map { it.unitId }, goal, cohortEscort = true)
                }
            }
        }
        history.add(recorder.finish(observation, own.size, enemies.size, decisionStep = scheduled))
    }

    override fun onMatchEnd() = history.clear()
}

package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.sim.*
import java.util.Collections
import java.util.EnumMap

/** One callback's seat-local receipts. No work is cut off in the middle of a group submission. */
class DecisionRecorder(
    private val delegate: AiCommandSink,
    private val limit: Int,
) : AiCommandSink by delegate {
    private val submitted = ArrayList<String>()
    private val reasons = linkedSetOf<DecisionReason>()
    private val costs = ArrayList<DecisionCandidate>()
    private val counts = EnumMap<SquadPhase, Int>(SquadPhase::class.java)
    private val targets = EnumMap<DecisionReason, Position>(DecisionReason::class.java)
    private var accepted = 0
    private var commands = 0
    private var deferred = 0

    fun hasRoom(count: Int) = commands <= limit - count

    fun note(reason: DecisionReason, point: Position? = null) {
        reasons.add(reason)
        if (point != null) targets[reason] = point
    }

    internal val hasScores get() = costs.isNotEmpty()

    fun score(position: Position, cost: Double): Double {
        if (cost.isFinite()) {
            val candidate = DecisionCandidate(position, cost)
            if (costs.size < 8) costs.add(candidate) else {
                val worst = costs.indices.maxBy { costs[it].cost }
                if (cost < costs[worst].cost) costs[worst] = candidate
            }
        }
        return cost
    }

    fun phase(phase: SquadPhase) {
        counts[phase] = (counts[phase] ?: 0) + 1
    }

    internal fun tacticalSummary(tactics: AiTacticalSquadCoordinator, tacticalStep: Boolean) {
        for (member in tactics.squadStatus) {
            phase(member.phase)
            val reason = when (member.phase) {
                SquadPhase.RECALLING -> DecisionReason.RECALL
                SquadPhase.REPAIRING -> DecisionReason.REPAIR
                SquadPhase.RALLYING -> DecisionReason.RALLY
                SquadPhase.ADVANCING -> DecisionReason.ADVANCE
                SquadPhase.PATROLLING -> DecisionReason.PATROL
                else -> continue
            }
            member.goal?.let { if (!targets.containsKey(reason)) targets[reason] = it }
        }
        if (!tacticalStep) return
        for (event in tactics.routeEvents) {
            val reason = when (event.reason) {
                RouteReason.STALLED_ASSAULT -> DecisionReason.STALLED_ASSAULT
                RouteReason.LOST_ASSAULT -> DecisionReason.LOST_ASSAULT
                RouteReason.SCOUT_FLANK -> DecisionReason.SCOUT_FLANK
                RouteReason.FLANK_ADVANCE -> DecisionReason.FLANK_ADVANCE
                RouteReason.DIRECT_ROUTE_REOPENED -> DecisionReason.DIRECT_ROUTE_REOPENED
            }
            note(reason, tactics.sectors.center(event.sector))
        }
        if (SquadPhase.REPAIRING in counts) note(DecisionReason.REPAIR)
        if (SquadPhase.RECALLING in counts) note(DecisionReason.RECALL)
    }

    fun finish(
        observation: PlayerObservation, ownUnits: Int, visibleEnemies: Int, profile: BasicAiProfile? = null,
        decisionStep: Long = observation.stepIndex,
    ): DecisionAuditRecord {
        require(observation.playerId == playerId)
        val primary = when {
            DecisionReason.RECALL in reasons -> DecisionReason.RECALL
            DecisionReason.REPAIR in reasons -> DecisionReason.REPAIR
            DecisionReason.FLANK_ADVANCE in reasons -> DecisionReason.FLANK_ADVANCE
            DecisionReason.SCOUT_FLANK in reasons -> DecisionReason.SCOUT_FLANK
            DecisionReason.RALLY in reasons -> DecisionReason.RALLY
            reasons.isNotEmpty() -> reasons.last()
            SquadPhase.ENGAGING in counts -> DecisionReason.ENGAGE
            SquadPhase.RALLYING in counts -> DecisionReason.RALLY
            SquadPhase.ADVANCING in counts -> DecisionReason.ADVANCE
            SquadPhase.PATROLLING in counts -> DecisionReason.PATROL
            else -> DecisionReason.PREPARE
        }
        reasons.add(primary)
        return DecisionAuditRecord(
            decisionStep, observation.stepIndex, playerId, profile?.difficulty, profile?.personality, ownUnits, visibleEnemies, observation.credits,
            Collections.unmodifiableMap(EnumMap(counts)), primary, immutable(reasons), targets[primary], immutable(costs), immutable(submitted),
            accepted, submitted.size - accepted, commands, deferred,
        )
    }

    private fun track(result: ActionResult): ActionResult {
        submitted.add(result.actionId)
        if (result is ActionResult.Accepted) accepted++
        return result
    }

    private fun postpone(id: String) = ActionResult.Rejected(id, SimulationError("decision-budget", "Dispatch limit reached"))

    override fun submit(action: Action): ActionResult {
        if (!hasRoom(1)) {
            deferred++
            return postpone(action.actionId)
        }
        commands++
        val receipt = track(delegate.submit(action))
        if (receipt is ActionResult.Accepted) {
            when (action) {
                is MoveAction -> note(DecisionReason.REPOSITION, action.target)
                is AttackMoveAction -> note(DecisionReason.ADVANCE, action.target)
                is RepairUnitAction -> note(DecisionReason.REPAIR)
                is BuildAction -> note(DecisionReason.DEVELOP, action.target)
                else -> note(DecisionReason.DEVELOP)
            }
        }
        return receipt
    }

    private inline fun group(
        ids: Collection<String>, reason: DecisionReason, point: Position, send: () -> List<ActionResult>,
    ): List<ActionResult> {
        if (!hasRoom(1)) {
            deferred++
            return ids.map { postpone(nextActionId("deferred")) }
        }
        commands++
        val before = accepted
        val receipts = send()
        for (receipt in receipts) track(receipt)
        if (accepted > before) note(reason, point)
        return receipts
    }

    fun scoutAttackMove(ids: Collection<String>, target: Position): List<ActionResult> =
        group(ids, DecisionReason.SCOUT, target) { delegate.submitGroupAttackMove(ids, target) }

    fun moveFor(ids: Collection<String>, target: Position, reason: DecisionReason): List<ActionResult> =
        group(ids, reason, target) { delegate.submitGroupMove(ids, target) }

    override fun submitGroupMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean) =
        group(unitIds, DecisionReason.REPOSITION, target) { delegate.submitGroupMove(unitIds, target, cohortEscort, append) }

    override fun submitGroupAttackMove(unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean) =
        group(unitIds, DecisionReason.ADVANCE, target) { delegate.submitGroupAttackMove(unitIds, target, cohortEscort, append) }

    override fun submitGroupRallyWait(
        unitIds: Collection<String>, target: Position, tier: RallyThresholdTier, cohortEscort: Boolean,
        append: Boolean, rallyApproachLinkId: String?, atStep: Long?, timeoutSteps: Long?,
    ) = group(unitIds, DecisionReason.RALLY, target) {
        delegate.submitGroupRallyWait(unitIds, target, tier, cohortEscort, append, rallyApproachLinkId, atStep, timeoutSteps)
    }

    override fun submitGroupPatrol(
        unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean, atStep: Long?,
    ) = group(unitIds, DecisionReason.PATROL, target) {
        delegate.submitGroupPatrol(unitIds, target, cohortEscort, append, atStep)
    }

    override fun submitFormationDeploy(
        unitIds: Collection<String>, spec: FormationSpec, orderKind: UnitTaskKind, cohortEscort: Boolean, append: Boolean,
        rallyApproachLinkId: String?, atStep: Long?,
    ) = group(unitIds, if (orderKind == UnitTaskKind.PATROL) DecisionReason.PATROL else DecisionReason.ADVANCE, spec.lineStart) {
        delegate.submitFormationDeploy(unitIds, spec, orderKind, cohortEscort, append, rallyApproachLinkId, atStep)
    }

    override fun submitReleaseRally(missionId: Long): ActionResult {
        if (!hasRoom(1)) {
            deferred++
            return postpone(nextActionId("deferred"))
        }
        commands++
        val receipt = track(delegate.submitReleaseRally(missionId))
        if (receipt is ActionResult.Accepted) note(DecisionReason.ADVANCE)
        return receipt
    }
}

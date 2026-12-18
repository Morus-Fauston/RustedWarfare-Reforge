package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.FormationSpec
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.RallyThresholdTier
import com.rustedwarfare.reforge.core.sim.StopAction
import com.rustedwarfare.reforge.core.sim.UnitObservation
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import kotlin.math.hypot
import kotlin.math.sqrt

internal data class SquadStatus(val member: String, val phase: SquadPhase, val missionId: Long?, val goal: Position?)

/** Seat-private commitments. Only actions acknowledged by the host can reserve a member. */
internal class AiSquadMissions(
    private val reachability: AiReachabilityAndGeometry,
    private val intel: AiIntelAndThreatTracker,
    private val orders: MutableMap<String, SquadOrderRecord>,
) {
    internal class March(
        val goal: Position, val actions: List<String>, var observed: Position, var movedAt: Long,
        var phase: SquadPhase, var mission: Long? = null, val secondStation: Position? = null,
    )

    var rallyTier = RallyThresholdTier.STANDARD_85
    val patrolling get() = guards.any(::isPatrolling)
    internal val returning = LinkedHashSet<String>()
    internal val guards = LinkedHashSet<String>()
    internal val active = LinkedHashMap<String, March>()
    val reserved: Set<String> get() = active.keys
    internal val roles = LinkedHashMap<String, SquadStatus>()
    val status: Collection<SquadStatus> get() = roles.values

    fun reset() {
        returning.clear()
        guards.clear()
        active.clear()
        roles.clear()
    }

    fun observe(context: AiMatchContext, obs: PlayerObservation, units: List<UnitObservation>, sink: AiCommandSink) {
        val step = obs.stepIndex
        roles.clear()
        for (u in units) {
            val id = u.unitId
            val march = active[id]
            val head = u.tasks.firstOrNull()
            if (march != null) {
                if (aiDistSq(u.position, march.observed) > 32.0 * 32.0 || u.attackTargetId != null) {
                    march.observed = u.position
                    march.movedAt = step
                }
                val patrol = march.phase == SquadPhase.PATROLLING
                val valid = head != null && head.actionId in march.actions && head.cohortMissionId != null
                val stalled = !patrol && step - march.movedAt > 900L
                if (patrol && valid && march.secondStation != null &&
                    canPatrol(context, obs, u, march.goal, march.secondStation) == false
                ) {
                    val stop = StopAction(sink.nextActionId("stop"), sink.playerId, id, sink.world)
                    if (sink.submit(stop) is ActionResult.Accepted) {
                        guards.remove(id)
                        active.remove(id)
                        returning.add(id)
                    }
                } else if (!valid || stalled || (!patrol && id !in orders)) {
                    active.remove(id)
                } else {
                    march.mission = head.cohortMissionId
                    march.phase = when {
                        patrol -> SquadPhase.PATROLLING
                        u.attackTargetId != null -> SquadPhase.ENGAGING
                        head.kind == UnitTaskKind.ATTACK_MOVE -> SquadPhase.ADVANCING
                        else -> SquadPhase.RALLYING
                    }
                    if (march.phase == SquadPhase.ADVANCING && aiDistSq(u.position, march.goal) <= 105.0 * 105.0) {
                        active.remove(id)
                    }
                }
            }
            val current = active[id]
            val phase = when {
                current != null -> current.phase
                u.attackTargetId != null -> SquadPhase.ENGAGING
                head != null && id in orders -> SquadPhase.ADVANCING
                else -> SquadPhase.STAGING
            }
            roles[id] = SquadStatus(id, phase, current?.mission, head?.target ?: current?.goal)
        }
        active.keys.retainAll(roles.keys)
        guards.retainAll(roles.keys)
        returning.retainAll(roles.keys)
    }

    fun interrupt(ids: Set<String>, phase: SquadPhase) {
        for (id in ids) {
            active.remove(id)
            returning.add(id)
            if (phase == SquadPhase.REPAIRING) orders.remove(id)
            roles[id] = SquadStatus(id, phase, null, orders[id]?.target)
        }
    }

    fun isPatrolling(id: String) = active[id]?.phase == SquadPhase.PATROLLING

    fun returningUnits(units: List<UnitObservation>, busy: Set<String>): List<UnitObservation> {
        if (returning.isEmpty()) return emptyList()
        return units.filter { it.unitId !in busy && returning.remove(it.unitId) && it.unitId !in active }
    }

    // Exhausted quota leaves confirmed patrols unchanged and defers new assignments.
    private fun canPatrol(
        context: AiMatchContext, obs: PlayerObservation, u: UnitObservation, a: Position, b: Position,
    ): Boolean? {
        if (!intel.sectors.takeQuery()) return null
        if (reachability.resolveReachableCombatTarget(context, obs, u, a) != a) return false
        if (!intel.sectors.takeQuery()) return null
        return reachability.resolveReachableCombatTarget(context, obs, u, b) == b
    }

    fun patrol(
        context: AiMatchContext, obs: PlayerObservation, units: List<UnitObservation>, mines: List<UnitObservation>,
        busy: Set<String>, home: Position, sink: AiCommandSink,
    ) {
        val mine = mines.filter { it.constructionProgress >= 1f }.maxByOrNull { aiDistSq(it.position, home) }
        if (mine == null || units.size < 8) {
            for (id in guards) if (isPatrolling(id)) {
                active.remove(id)
                returning.add(id)
            }
            guards.clear()
            return
        }
        if (guards.size >= 2 && guards.all(::isPatrolling)) return
        if (guards.isEmpty() && units.size < 12) return
        val candidates = units.filter { u ->
            val id = u.unitId
            val intro = context.unitIntrospections[u.typeId]
            id !in busy && intro?.movementType == MovementType.LAND && intro.canAttackLandUnits &&
                (id in guards || (id !in orders && id !in active && u.tasks.isEmpty()))
        }.sortedWith(compareBy<UnitObservation> { it.unitId !in guards }
            .thenBy { context.unitIntrospections.getValue(it.typeId).cost }
            .thenBy { aiDistSq(it.position, mine.position) })
        if (candidates.size < 2) return
        val dx = mine.position.x - home.x
        val dy = mine.position.y - home.y
        val len = hypot(dx, dy).coerceAtLeast(1.0)
        fun station(offset: Double) = Position(mine.position.x - offset * dy / len, mine.position.y + offset * dx / len)
        val a = station(-175.0)
        val b = station(175.0)
        if (aiDistSq(a, b) < 160.0 * 160.0) return
        val selected = ArrayList<UnitObservation>(4)
        for (u in candidates.take(8)) {
            if (!intel.sectors.takeCandidate()) break
            if (canPatrol(context, obs, u, a, b) == true) selected.add(u)
            if (selected.size == 4) break
        }
        if (selected.size < 2) return
        if (sink is DecisionRecorder && !sink.hasRoom(2)) return
        val ids = selected.map { it.unitId }
        val one = sink.submitGroupPatrol(ids, a)
        if (!accepted(one, ids.size)) return
        val two = sink.submitGroupPatrol(ids, b, append = true)
        if (!accepted(two, ids.size)) return
        guards.clear()
        guards.addAll(ids)
        for ((i, u) in selected.withIndex()) {
            returning.remove(u.unitId)
            orders.remove(u.unitId)
            val actions = listOf(one[i].actionId, two[i].actionId)
            active[u.unitId] = March(a, actions, u.position, obs.stepIndex, SquadPhase.PATROLLING, secondStation = b)
            roles[u.unitId] = SquadStatus(u.unitId, SquadPhase.PATROLLING, null, a)
        }
    }

    private fun accepted(results: List<ActionResult>, size: Int) =
        results.size == size && results.all { it is ActionResult.Accepted }

    fun launch(
        context: AiMatchContext, observation: PlayerObservation, units: List<UnitObservation>,
        objective: Position, sink: AiCommandSink,
    ): Boolean {
        if (units.size !in 4..47 || units.any { orders[it.unitId]?.isDefenseOrder == false }) return false
        val origin = reachability.averagePosition(units) ?: return false
        val length = hypot(objective.x - origin.x, objective.y - origin.y)
        if (length < 640.0) return false
        val ux = (objective.x - origin.x) / length
        val uy = (objective.y - origin.y) / length
        val map = intel.sectors
        val leader = units.first()
        // One chassis can converge directly. Mixed ranks line up before the wait so the escort
        // governs the approach as well as the march to the front.
        val mixed = units.any { it.typeId != leader.typeId }
        if (sink is DecisionRecorder && !sink.hasRoom(if (mixed) 3 else 2)) return false
        val movement = context.unitDefinitions.getValue(leader.typeId).movement.type
        fun sample(distance: Double): Position? {
            if (!map.takeCandidate() || !map.takeQuery()) return null
            val p = Position(origin.x + distance * ux, origin.y + distance * uy)
            return reachability.resolveReachableCombatTarget(context, observation, leader, p)
        }
        val rally = listOf(0.35, 0.25, 0.15).firstNotNullOfOrNull { fraction ->
            sample(minOf(380.0, length * fraction))?.takeIf {
                val cell = map.at(it)
                cell.threat(movement) == 0.0 && cell.resistance == 0.0 && aiDistSq(it, origin) >= 100.0 * 100.0
            }
        } ?: return false
        val approach = sample(hypot(rally.x - origin.x, rally.y - origin.y) * 0.65) ?: return false
        val near = map.at(approach)
        if (near.threat(movement) > 0.0 || near.resistance > 0.0) return false
        val front = sample(length - 220.0) ?: return false
        val half = (sqrt(units.size.toDouble()) * 17.0).coerceAtMost(130.0)
        fun line(p: Position) = FormationSpec(Position(p.x - uy * half, p.y + ux * half), Position(p.x + uy * half, p.y - ux * half))
        val ids = units.map { it.unitId }
        val link = if (mixed) sink.nextActionId("approach") else null
        val move = link?.let { sink.submitFormationDeploy(ids, line(approach), UnitTaskKind.MOVE, rallyApproachLinkId = it) }
        if (move != null && !accepted(move, ids.size)) return false
        val wait = sink.submitGroupRallyWait(ids, rally, rallyTier, append = mixed, rallyApproachLinkId = link)
        if (!accepted(wait, ids.size)) return false
        val deploy = sink.submitFormationDeploy(ids, line(front), UnitTaskKind.ATTACK_MOVE, append = true)
        if (!accepted(deploy, ids.size)) return false
        val step = observation.stepIndex
        for ((i, u) in units.withIndex()) {
            val actions = listOfNotNull(move?.get(i)?.actionId, wait[i].actionId, deploy[i].actionId)
            active[u.unitId] = March(front, actions, u.position, step, SquadPhase.RALLYING)
            orders[u.unitId] = SquadOrderRecord(front, step, false, objective)
            roles[u.unitId] = SquadStatus(u.unitId, SquadPhase.RALLYING, null, rally)
        }
        return true
    }
}

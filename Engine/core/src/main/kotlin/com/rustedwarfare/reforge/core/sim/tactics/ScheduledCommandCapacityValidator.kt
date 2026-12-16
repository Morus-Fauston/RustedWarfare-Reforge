package com.rustedwarfare.reforge.core.sim.tactics

import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.UnitLocomotion
import com.rustedwarfare.reforge.core.sim.Action
import com.rustedwarfare.reforge.core.sim.AttackAction
import com.rustedwarfare.reforge.core.sim.AttackMoveAction
import com.rustedwarfare.reforge.core.sim.BuildAction
import com.rustedwarfare.reforge.core.sim.GuardAction
import com.rustedwarfare.reforge.core.sim.HoldPositionAction
import com.rustedwarfare.reforge.core.sim.LoadAction
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.PatrolAction
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.RallyWaitAction
import com.rustedwarfare.reforge.core.sim.ReclaimUnitAction
import com.rustedwarfare.reforge.core.sim.RepairUnitAction
import com.rustedwarfare.reforge.core.sim.ResumeConstructionAction
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.SimulationError
import com.rustedwarfare.reforge.core.sim.StopAction
import com.rustedwarfare.reforge.core.sim.UnloadAction
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit

/**
 * Single-source command activity (`alive && !deathPending && health > 0`) and execution-order
 * scheduled queue capacity validator shared by [CommandDispatcher.submit],
 * [SimulationContext.submitCohortBatch], and [SimulationStepRunner] scheduled batch execution.
 *
 * Keeps submission pre-validation and per-action dispatch 100% consistent so multi-unit batches
 * never split into half-accepted / half-rejected state.
 */
internal object ScheduledCommandCapacityValidator {
    const val MAX_ACTIVE_TASK_QUEUE: Int = 29

    fun isUnitCommandActive(unit: MutableUnit): Boolean {
        val hp = unit.health
        return unit.alive && !unit.deathPending && (hp == null || hp > 0.0)
    }

    /**
     * Projects [unit]'s task-queue depth at the execution moment of an order targeting [targetStep].
     *
     * - Immediate orders (`targetStep == null`) execute before any future `atStep` scheduled action,
     *   so they evaluate strictly against `unit.taskQueue.size`.
     * - Future scheduled orders (`targetStep != null`) fold all already-scheduled orders for [unit]
     *   with `sched.atStep <= targetStep` in exact execution order: ascending `(atStep, insertionIndex)`.
     */
    fun projectedQueueDepth(
        unit: MutableUnit,
        targetStep: Long?,
        scheduledActions: List<Action>,
    ): Int {
        var depth = unit.taskQueue.size
        if (targetStep == null || scheduledActions.isEmpty()) return depth
        val due = ArrayList<Action>()
        for (i in 0 until scheduledActions.size) {
            val sched = scheduledActions[i]
            if (sched.unitId != unit.unitId) continue
            val schedStep = sched.atStep ?: continue
            if (schedStep <= targetStep) {
                due.add(sched)
            }
        }
        if (due.isEmpty()) return depth
        // List.sortBy uses TimSort (stable), preserving insertion order for same-step ties.
        due.sortBy { checkNotNull(it.atStep) }
        for (i in 0 until due.size) {
            depth = foldScheduledActionDepth(depth, due[i])
        }
        return depth
    }

    private fun foldScheduledActionDepth(depth: Int, sched: Action): Int = when (sched) {
        is StopAction, is HoldPositionAction -> 0
        is MoveAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is AttackMoveAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is PatrolAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is RallyWaitAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is GuardAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is AttackAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is BuildAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is RepairUnitAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is ReclaimUnitAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is ResumeConstructionAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is LoadAction -> if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        is UnloadAction -> if (sched.unloading && sched.target != null) {
            if (sched.append) (depth + 1).coerceAtMost(MAX_ACTIVE_TASK_QUEUE) else 1
        } else {
            depth
        }
        else -> depth
    }

    fun preValidateCohortBatchUnit(
        context: SimulationContext,
        dispatcher: CommandDispatcher,
        action: Action,
        actor: Player,
        append: Boolean,
        includeScheduled: Boolean,
    ): SimulationError? {
        val unit = when (val access = dispatcher.resolveCommandActor(action, actor)) {
            is CommandDispatcher.CommandActor.Available -> access.unit
            is CommandDispatcher.CommandActor.Denied -> return access.error
        }
        if (!isUnitCommandActive(unit)) return SimulationError("inactive-unit", "Unit is not active")
        if (unit.carriedBy != null) return SimulationError("unit-unavailable", "Unit is not available")
        if (unit.attachment != null) return SimulationError("attached-unit", "Use the chassis to control its slot")
        if (unit.definition.movement.type == MovementType.NONE || UnitLocomotion.movement(unit).moveSpeed <= 0.0) {
            return SimulationError("immobile-unit", "Unit cannot move")
        }
        if (append) {
            val depth = if (includeScheduled) {
                projectedQueueDepth(unit, action.atStep, context.currentStepState.scheduledActions)
            } else {
                unit.taskQueue.size
            }
            if (depth >= MAX_ACTIVE_TASK_QUEUE) return SimulationError("queue-full", "Task queue is full")
        }
        return null
    }

    fun preValidateScheduledCohortBatch(
        context: SimulationContext,
        dispatcher: CommandDispatcher,
        batchActions: List<Action>,
        scenario: Scenario,
    ): SimulationError? {
        if (batchActions.isEmpty()) return null
        if (context.matchRules.isMatchFinished) return SimulationError("match-finished", "Match has already finished")
        val firstActorId = batchActions[0].actorPlayerId
        if (context.matchRules.isPlayerEliminated(firstActorId)) {
            return SimulationError("player-eliminated", "Player has been eliminated")
        }
        val actor = scenario.players.firstOrNull { it.playerId == firstActorId }
            ?: return SimulationError("unknown-actor", "Actor is not a declared player")
        for (i in 0 until batchActions.size) {
            val act = batchActions[i]
            val append = when (act) {
                is MoveAction -> act.append
                is AttackMoveAction -> act.append
                is PatrolAction -> act.append
                is RallyWaitAction -> act.append
                else -> false
            }
            preValidateCohortBatchUnit(context, dispatcher, act, actor, append, includeScheduled = false)?.let {
                return it
            }
        }
        return null
    }
}

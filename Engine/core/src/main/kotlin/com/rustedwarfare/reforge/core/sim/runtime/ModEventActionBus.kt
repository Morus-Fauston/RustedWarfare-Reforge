package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.economy.BuildingWork

internal fun StepState.enrollModUnit(unit: MutableUnit) {
    val bus = modBus ?: ModEventActionBus().also { modBus = it }
    if (unit.definition.initialActionTags.isNotEmpty()) slots.edit(unit).tags.addAll(unit.definition.initialActionTags)
    bus.actors[unit.worldId to unit.unitId] = ModActor()
    bus.emit(unit, "created")
}

internal data class ModOrder(val name: String, val time: Double, val point: Position?)
internal class ModActor(var ready: Boolean = false, var touching: String? = null) {
    val cooldown = linkedMapOf<String, Double>()
    val queue = ArrayDeque<ModOrder>()
    fun fork() = ModActor(ready, touching).also {
        it.cooldown.putAll(cooldown)
        it.queue.addAll(queue)
    }
}

internal data class ModSignal(val world: String, val id: String, val kind: String, val source: String?,
    val tags: Set<String> = emptySet(), val data: Map<String, UnitMemory> = emptyMap())

/** Delivery order is registration order, then declaration order. No host clock or hash-table traversal participates. */
internal class ModEventActionBus {
    val actors = linkedMapOf<Pair<String, String>, ModActor>()
    val teamTags = sortedMapOf<String, MutableSet<String>>()
    val pending = mutableListOf<ModSignal>()
    private val releasing = linkedSetOf<Pair<String, String>>()
    var randomState = 0L
    private var round = -1

    fun fork() = ModEventActionBus().also {
        for ((key, actor) in actors) it.actors[key] = actor.fork()
        for ((key, tags) in teamTags) it.teamTags[key] = tags.toSortedSet()
        it.pending.addAll(pending)
        it.releasing.addAll(releasing)
        it.randomState = randomState
    }

    fun sample(seed: Int): Double {
        if (randomState == 0L) randomState = seed.toLong() + 1L
        randomState = randomState * 6364136223846793005L + 1442695040888963407L
        return (randomState ushr 11).toDouble() / 9007199254740992.0
    }

    fun emit(unit: MutableUnit, kind: String, source: MutableUnit? = null,
             tags: Set<String> = emptySet(), data: Map<String, UnitMemory> = emptyMap()) {
        if (pending.size >= MAX_DISPATCH) return
        val receivers = unit.definition.modActions?.listeners?.get(kind) ?: return
        if (receivers.any { (filter, _) -> round < filter.recursion && (filter.tag == null || filter.tag in tags) })
            pending.add(ModSignal(unit.worldId, unit.unitId, kind, source?.unitId, tags, data))
    }

    fun deferRelease(unit: MutableUnit): Boolean {
        if (unit.definition.modActions == null) return false
        if (releasing.add(unit.worldId to unit.unitId)) emit(unit, "destroyed")
        return true
    }

    fun accepted(unit: MutableUnit, action: Action) {
        when (action) {
            is ProduceAction, is UpgradeAction -> emit(unit, "queueItemAdded")
            is CancelProductionAction, is CancelUpgradeAction -> emit(unit, "queueItemCancelled")
            else -> Unit
        }
    }

    fun request(state: StepState, input: Scenario, unit: MutableUnit, action: ModAction, request: UnitAction): Boolean {
        val actor = actors[unit.worldId to unit.unitId] ?: return false
        if (action.hidden || !BuildingWork.isReady(unit)) return false
        if (request.cancelQueued) {
            val index = actor.queue.indexOfLast { it.name == action.name }
            if (!action.cancel || index < 0) return false
            actor.queue.removeAt(index)
            emit(unit, "queueItemCancelled")
            return true
        }
        if (action.name in actor.cooldown || action.waypoint?.usePoint == true && request.target == null) return false
        val exec = ModActionExecutor(state, input, this)
        if (!exec.available(unit, action)) return false
        return enqueue(unit, actor, action, request.target)
    }

    fun enqueue(unit: MutableUnit, actor: ModActor, action: ModAction, point: Position?): Boolean {
        if (actor.queue.size >= MAX_DISPATCH || !action.multiple && actor.queue.any { it.name == action.name }) return false
        actor.queue.addLast(ModOrder(action.name, action.buildTime, point))
        emit(unit, "queueItemAdded")
        return true
    }

    fun settle(context: SimulationContext, input: Scenario, step: Step) {
        val state = context.currentStepState
        val world = state.activeSubWorldId
        val exec = ModActionExecutor(state, input, this, context)
        for ((key, actor) in actors.entries.toList()) {
            if (key.first != world) continue
            val unit = state.units[key.second]
            if (unit == null || unit.reclaimed || unit.definition.modActions == null) {
                actors.remove(key)
                continue
            }
            if (!unit.alive || unit.carriedBy != null || !BuildingWork.isReady(unit) ||
                PlayableZoneRuntime.isUnitDormant(unit, state.units, input.map)) continue
            if (!actor.ready) {
                actor.ready = true
                emit(unit, "completeAndActive")
            }
            if (!state.productionLedger?.queues?.get(unit.unitId).isNullOrEmpty()) emit(unit, "queuedUpdate")
            updateTouch(state, unit, actor)
            advance(exec, unit, actor, step)
        }
        for (wave in 0 until MAX_ROUNDS) {
            val batch = pending.filter { it.world == world }
            if (batch.isEmpty()) break
            pending.removeAll { it.world == world }
            round = wave
            var budget = MAX_DISPATCH
            for (signal in batch) {
                val unit = state.units[signal.id] ?: continue
                if (!unit.alive && signal.kind != "destroyed" && signal.kind != "tookDamage") continue
                val actor = actors[world to signal.id] ?: continue
                val form = unit.definition
                val living = unit.alive
                val listeners = form.modActions?.listeners?.get(signal.kind) ?: continue
                exec.source = signal.source?.let(state.units::get)
                for ((filter, action) in listeners) {
                    if (form !== unit.definition || living != unit.alive) break
                    if (wave > filter.recursion || filter.tag != null && filter.tag !in signal.tags) continue
                    if (--budget < 0) break
                    for ((key, value) in signal.data) if (unit.definition.customSchema.memory[key] == value.type)
                        state.slots.edit(unit).setMemory(unit.definition, key, value)
                    exec.execute(unit, actor, action)
                }
                if (budget <= 0) break
            }
        }
        round = -1
        pending.removeAll { it.world == world }
        releasing.removeAll { key ->
            if (key.first != world) false else {
                actors.remove(key)
                state.units[key.second]?.let(state.slots::release)
                true
            }
        }
    }

    private fun updateTouch(state: StepState, unit: MutableUnit, actor: ModActor) {
        if (unit.definition.modActions?.listeners?.containsKey("touchTargetSuccess") != true) return
        val other = (unit.taskQueue.head?.targetUnitId ?: unit.attackCommand?.targetUnitId)?.let(state.units::get)
        if (other == null || !other.alive || StrictMath.hypot(other.position.x - unit.position.x,
                other.position.y - unit.position.y) > unit.definition.radius + other.definition.radius + 1.0) {
            actor.touching = null
            return
        }
        if (actor.touching != other.unitId) emit(unit, "touchTargetSuccess", other)
        actor.touching = other.unitId
    }

    private fun advance(exec: ModActionExecutor, unit: MutableUnit, actor: ModActor, step: Step) {
        val set = unit.definition.modActions ?: return
        val expired = mutableSetOf<String>()
        actor.cooldown.entries.removeAll {
            it.setValue(it.value - step.delta)
            (it.value <= 0).also { done -> if (done) expired.add(it.key) }
        }
        val order = actor.queue.firstOrNull()
        if (order != null) {
            emit(unit, "queuedUpdate")
            if (order.time <= step.delta) {
                actor.queue.removeFirst()
                set.actions[order.name]?.let { exec.execute(unit, actor, it, order.point) }
            } else actor.queue[0] = order.copy(time = order.time - step.delta)
        }
        for (action in set.periodic) {
            if (!unit.alive || set !== unit.definition.modActions) break
            if (action.name in actor.cooldown) continue
            if (action.name in expired || (step.stepIndex + unit.unitId.hashCode()) % action.rate == 0L)
                if (exec.triggered(unit, action)) exec.execute(unit, actor, action)
        }
    }

    companion object {
        const val MAX_DISPATCH = 4096
        const val MAX_ROUNDS = 32
    }
}

/**
 * The shared definition validator expects positive health in base-definition units.
 * Check actual hit points against the instance limit first, then express the surplus
 * as the same life fraction for the duration of the synchronous structural checks.
 * Never round-trip the actual value through a division.
 */
internal fun StepState.validateInstanceLimits(input: Scenario) {
    val restore = mutableListOf<Pair<MutableUnit, Double>>()
    fun checkWorld(world: StepState) {
        for (unit in world.units.values) {
            val patch = world.slots.overlay(unit)?.stats ?: continue
            patch.maxShield?.let { cap -> require(unit.shield.isFinite() && unit.shield in 0f..cap.toFloat()) }
            val maximum = patch.maxHp ?: continue
            val actual = unit.health ?: continue
            require(actual.isFinite() && actual <= maximum) { "Health exceeds instance maximum" }
            val base = checkNotNull(unit.definition.maximumHealth)
            if (actual > base) {
                restore.add(unit to actual)
                unit.health = (actual / maximum) * base
            }
        }
    }
    try {
        val worlds = subWorlds
        if (worlds == null) checkWorld(this) else for (slot in worlds.values) checkWorld(slot.state)
        CandidateStepValidation.validate(this, input)
    } finally {
        for ((unit, health) in restore) unit.health = health
    }
}

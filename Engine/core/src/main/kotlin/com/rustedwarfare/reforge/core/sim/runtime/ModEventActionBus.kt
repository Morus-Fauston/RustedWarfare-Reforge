package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.economy.BuildingWork
import com.rustedwarfare.reforge.core.sim.economy.CustomUnitActions
import com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane

internal fun StepState.enrollModUnit(unit: MutableUnit, preplaced: Boolean = false) {
    val bus = modBus ?: ModEventActionBus().also { modBus = it }
    if (unit.definition.initialActionTags.isNotEmpty()) slots.edit(unit).tags.addAll(unit.definition.initialActionTags)
    // A preplaced, fully built unit activates once but has not just finished construction.
    bus.actors[unit.worldId to unit.unitId] = ModActor().apply {
        constructing = !preplaced || unit.constructionProgress < 1f
    }
    bus.emit(unit, "created")
}

internal data class ModOrder(val name: String, val time: Double, val point: Position?,
                             val started: Boolean = false, val target: String? = null)
internal class ModActor(var ready: Boolean = false, var touching: String? = null) {
    var constructing = false
    var triggerRemaining = 0.0
    val cooldown = linkedMapOf<String, Double>()
    val queue = ArrayDeque<ModOrder>()
    fun fork() = ModActor(ready, touching).also {
        it.constructing = constructing
        it.triggerRemaining = triggerRemaining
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

    // Detach complete per-stage queues once, so advancing another stage never visits
    // the sleeping actors. Forked buses share only the read-only suspended containers.
    private data class Suspended(
        val actors: Map<Pair<String, String>, ModActor>,
        val pending: List<ModSignal>,
        val releasing: Set<Pair<String, String>>,
    )
    private val suspended = sortedMapOf<String, Suspended>()

    fun suspendStage(id: String) {
        val saved = actors.filterKeys { it.first == id }
        val signals = pending.filter { it.world == id }
        val releases = releasing.filterTo(linkedSetOf()) { it.first == id }
        if (saved.isNotEmpty() || signals.isNotEmpty() || releases.isNotEmpty()) {
            actors.keys.removeAll(saved.keys)
            pending.removeAll { it.world == id }
            releasing.removeAll(releases)
            suspended[id] = Suspended(saved, signals, releases)
        }
    }

    fun resumeStage(id: String) {
        val saved = suspended.remove(id) ?: return
        for ((key, actor) in saved.actors) actors[key] = actor.fork()
        pending.addAll(saved.pending)
        releasing.addAll(saved.releasing)
    }

    fun retireStage(id: String) {
        suspended.remove(id)
        actors.keys.removeAll { it.first == id }
        pending.removeAll { it.world == id }
        releasing.removeAll { it.first == id }
    }

    fun actorForView(key: Pair<String, String>): ModActor? = actors[key] ?: suspended[key.first]?.actors?.get(key)

    fun checkpointActors(): Map<Pair<String, String>, ModActor> =
        if (suspended.isEmpty()) actors else LinkedHashMap(actors).also { all ->
            for (stage in suspended.values) all.putAll(stage.actors)
        }

    fun checkpointReleases(): Collection<Pair<String, String>> =
        if (suspended.isEmpty()) releasing else releasing + suspended.values.flatMap { it.releasing }

    fun restoreReleases(keys: List<Pair<String, String>>) {
        for (key in keys) require(releasing.add(key)) { "Duplicate delayed release" }
    }

    fun checkpointSignals(): List<ModSignal> =
        if (suspended.isEmpty()) pending else pending + suspended.values.flatMap { it.pending }

    fun fork() = ModEventActionBus().also {
        it.suspended.putAll(suspended)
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

    fun damaged(state: StepState, target: MutableUnit, source: MutableUnit?, tags: Set<String>) {
        if (state.slots[target.slotIndex] === target) {
            val data = state.slots.edit(target)
            data.damagedAt = state.simulationTime
            data.attacker = source?.takeIf { it.alive && state.slots[it.slotIndex] === it }?.let(state.slots::reference)
        }
        emit(target,"tookDamage",source,tags)
    }

    fun killed(slots: UnitSlots, source: MutableUnit, target: MutableUnit) {
        if (source.alive && slots[source.slotIndex] === source) {
            val progress = slots.edit(source).progress
            if (progress.kills < Int.MAX_VALUE) progress.kills++
        }
        emit(source, "killedAnyUnit", target)
    }

    fun emit(unit: MutableUnit, kind: String, source: MutableUnit? = null,
             tags: Set<String> = emptySet(), data: Map<String, UnitMemory> = emptyMap()) {
        if (kind == "transportUnloadedOrRemovedUnit" && source != null) emit(source,"leftTransport",unit)
        if (pending.size + suspended.values.sumOf { it.pending.size } >= MAX_DISPATCH) return
        if (kind == "destroyed" && !unit.definition.rules?.deathSpawns.isNullOrEmpty()) {
            pending.add(ModSignal(unit.worldId, unit.unitId, kind, source?.unitId))
            return
        }
        val receivers = unit.definition.modActions?.listeners?.get(kind) ?: return
        if (receivers.any { (filter, _) -> round < filter.recursion && (filter.tag == null || filter.tag in tags) })
            pending.add(ModSignal(unit.worldId, unit.unitId, kind, source?.unitId, tags, data))
    }

    fun deferRelease(unit: MutableUnit, attacker: MutableUnit? = null): Boolean {
        if (unit.definition.modActions == null) return false
        if (releasing.add(unit.worldId to unit.unitId)) emit(unit, "destroyed", attacker)
        return true
    }

    fun accepted(unit: MutableUnit, action: Action) {
        when (action) {
            is MoveAction, is AttackAction, is AttackMoveAction, is PatrolAction, is GuardAction,
            is LoadAction, is RepairUnitAction, is BuildAction, is ReclaimUnitAction -> emit(unit,"newWaypointGivenByPlayer")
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
            if (index == 0) restore(state, input, unit)
            ModActionExecutor(state,input,this).cancelCost(unit,action,actor.queue[index])
            actor.queue.removeAt(index)
            emit(unit, "queueItemCancelled",tags=action.control.tags)
            return true
        }
        if (action.name in actor.cooldown || (action.placement != null || action.control.aim || action.waypoint?.usePoint == true) && request.target == null) return false
        if (action.fire?.manual == true && request.target == null || request.target?.let { point ->
                !input.map.validModPosition(point) || action.fire?.terrain?.let { !input.map.passable(point, it) } == true
            } == true) return false
        if (state.slots.overlay(unit)?.progress?.previousForm != null) return false
        val exec = ModActionExecutor(state, input, this)
        if (!exec.available(unit, action)) return false
        if (!enqueue(state, input, unit, actor, action, request.target)) return false
        if (actor.queue.size == 1) start(state, input, unit, action)
        return true
    }

    fun revokeOrders(state: StepState, input: Scenario, unit: MutableUnit, refund: Boolean = true) {
        val actor = actors[unit.worldId to unit.unitId] ?: return
        val order = actor.queue.firstOrNull() ?: return
        val action = state.actionSet(unit,input)?.actions?.get(order.name)
        restore(state,input,unit)
        if (refund && action != null) ModActionExecutor(state,input,this).cancelCost(unit,action,order)
        actor.queue.clear()
    }

    private fun start(state: StepState, input: Scenario, unit: MutableUnit, action: ModAction) {
        val target = action.temporary ?: return
        val progress = state.slots.edit(unit).progress
        if (progress.previousForm != null) return
        action.temporaryKeep?.let { fields ->
            val overlay = state.slots.edit(unit)
            overlay.suspended = overlay.patches["action"] ?: StatPatch()
            overlay.patch("action",overlay.suspended?.keeping(fields))
            state.slots.install(unit,overlay)
        }
        progress.previousForm = unit.typeId
        val form = input.unitDefinitions.getValue(target)
        state.releaseMissingAccounts(unit,form)
        CustomUnitActions.convert(unit, form)
        state.reserveResources(unit)
        unit.combat?.rangeOverride = state.slots.overlay(unit)?.stats?.attackRange
        state.spatialIndex.relocate(unit)
    }

    private fun restore(state: StepState, input: Scenario, unit: MutableUnit) {
        val progress = state.slots.overlay(unit)?.progress ?: return
        val original = progress.previousForm ?: return
        val form = input.unitDefinitions.getValue(original)
        state.releaseMissingAccounts(unit,form)
        CustomUnitActions.convert(unit, form)
        state.reserveResources(unit)
        val overlay = state.slots.edit(unit)
        overlay.suspended?.let { prior ->
            overlay.suspended = null
            overlay.patch("action",prior.takeUnless { it == StatPatch() })
            state.slots.install(unit,overlay)
        }
        progress.previousForm = null
        unit.combat?.rangeOverride = state.slots.overlay(unit)?.stats?.attackRange
        state.spatialIndex.relocate(unit)
    }

    fun enqueue(state: StepState, input: Scenario, unit: MutableUnit, actor: ModActor, action: ModAction, point: Position?, target: String? = null): Boolean {
        if (!action.allowedIn(input,unit)) return false
        if (actor.queue.size >= MAX_DISPATCH || action.exclusive && actor.queue.isNotEmpty() ||
            actor.queue.any { unit.definition.modActions?.actions?.get(it.name)?.exclusive == true } || !action.multiple && actor.queue.any { it.name == action.name }) return false
        val order = ModOrder(action.name, action.buildTime, point, target=target)
        if (action.priority && actor.queue.isNotEmpty()) {
            val catalog = unit.definition.modActions?.actions
            var index = 1
            while (index < actor.queue.size && catalog?.get(actor.queue[index].name)?.priority == true) index++
            actor.queue.add(index, order)
        } else actor.queue.addLast(order)
        state.pendingEvents += Event("mod-queue:" + action.name,unit.unitId)
        emit(unit, "queueItemAdded",tags=action.control.tags)
        return true
    }

    fun settle(context: SimulationContext, input: Scenario, step: Step) {
        val state = context.currentStepState
        val world = state.activeSubWorldId
        val exec = ModActionExecutor(state, input, this, context)
        for ((key, actor) in actors.entries.toList()) {
            if (key.first != world) continue
            val unit = state.units[key.second]
            if (unit == null || unit.reclaimed || state.actionSet(unit, input) == null) {
                actors.remove(key)
                continue
            }
            if (!unit.alive || unit.carriedBy != null || PlayableZoneRuntime.isUnitDormant(unit, state.units, input.map)) continue
            val construction = unit.definition.rules?.construction
            if (!BuildingWork.isReady(unit)) {
                actor.ready = false
                actor.constructing = true
                if (construction != null && construction.selfRate > 0f) {
                    val next = minOf(1f,unit.constructionProgress + step.delta.toFloat() * construction.selfRate)
                    com.rustedwarfare.reforge.core.sim.economy.StreamedBuildPrice.advanceSite(state,unit,next)
                }
                if (!BuildingWork.isReady(unit)) {
                    if (construction?.check == true) advance(exec,unit,actor,step,state,input)
                    continue
                }
            }
            if (!exec.complete(unit,actor)) continue
            if (!state.productionLedger?.queues?.get(unit.unitId).isNullOrEmpty()) emit(unit, "queuedUpdate")
            if (unit.definition.rules?.capture == true && NeutralSeats.isPassive(unit.ownerPlayerId) &&
                unit.attachment == null && unit.definition.rules?.stay != true) {
                val candidate = state.units.values.firstOrNull { other ->
                    other.worldId == unit.worldId && other.alive && other.carriedBy == null && other.attachment == null &&
                        BuildingWork.isReady(other) && other.definition.movement.type != MovementType.AIR &&
                        input.players.any { it.playerId == other.ownerPlayerId && it.control.isCommandCapable } &&
                        ScreenPlane.distanceSquared(unit.position,other.position) < 170.0 * 170.0
                }
                if (candidate != null)
                    NeutralSeats.applyOwnerChangeInState(state,state,unit,candidate.ownerPlayerId,input.players,input,true)
            }
            updateTouch(state, unit, actor)
            exec.update(unit, step.delta)
            if (unit.alive) advance(exec, unit, actor, step, state, input)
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
                exec.eventData = signal.data
                exec.source = signal.source?.let(state.units::get)
                if (signal.kind == "destroyed") exec.spawn(unit,form.rules?.deathSpawns.orEmpty())
                val listeners = form.modActions?.listeners?.get(signal.kind) ?: continue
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

    private fun advance(exec: ModActionExecutor, unit: MutableUnit, actor: ModActor, step: Step, state: StepState, input: Scenario) {
        val set = state.actionSet(unit, input) ?: return
        val expired = mutableSetOf<String>()
        actor.cooldown.entries.removeAll {
            it.setValue(it.value - step.delta)
            (it.value <= 0).also { done -> if (done) expired.add(it.key) }
        }
        actor.queue.firstOrNull()?.let { order ->
            val action = set.actions[order.name]
            if (action == null || !action.allowedIn(input,unit)) {
                restore(state,input,unit)
                actor.queue.removeFirst()
            } else {
                start(state, input, unit, action)
                emit(unit, "queuedUpdate")
                exec.stepOrder(unit, actor, set, action, order, step.delta) { restore(state, input, unit) }
            }
        }
        // Trigger scans share a timer, independent of the manual queue and per-action locks.
        val recheck = actor.triggerRemaining > 0.0
        if (recheck) {
            actor.triggerRemaining = (actor.triggerRemaining - step.delta).coerceAtLeast(0.0)
            if (actor.triggerRemaining > 0.0) return
        }
        for (action in set.periodic) {
            if (!unit.alive || set !== unit.definition.modActions) break
            if (!action.allowedIn(input,unit) || action.name in actor.cooldown) continue
            if (!recheck && action.name !in expired && (step.stepIndex + unit.unitId.hashCode()) % action.rate != 0L) continue
            if (exec.triggered(unit, action)) {
                exec.execute(unit, actor, action)
                actor.triggerRemaining = unit.definition.rules?.triggerDelay ?: 0.0
            }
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
        if (worlds == null) checkWorld(this) else for (slot in worlds.values) if (!slot.sharedDormant) checkWorld(slot.state)
        CandidateStepValidation.validate(this, input)
    } finally {
        for ((unit, health) in restore) unit.health = health
    }
}

internal fun StepState.actionSet(unit: MutableUnit, input: Scenario): ModActionSet? =
    slots.overlay(unit)?.progress?.previousForm?.let { input.unitDefinitions.getValue(it).modActions } ?: unit.definition.modActions

internal fun StepState.modMenu(unit: MutableUnit, input: Scenario, base: UnitActionsObservation?): UnitActionsObservation? {
    val bus = modBus ?: return base
    val set = actionSet(unit, input) ?: return base
    val actor = bus.actorForView(unit.worldId to unit.unitId) ?: return base
    if (!unit.alive || set.actions.isEmpty()) return base
    val exec = ModActionExecutor(this, input, bus)
    val captions = LogicBooleanEvaluator(this, input, unit)
    val menu = set.actions.values.filter { exec.visible(unit, it) }.map { action ->
        val index = actor.queue.indexOfFirst { it.name == action.name }.takeIf { it >= 0 }
        val cooldown = actor.cooldown[action.name]
        val canQueue = actor.queue.none { set.actions[it.name]?.exclusive == true } &&
            (!action.exclusive || actor.queue.isEmpty()) && (action.multiple || index == null)
        UnitActionObservation(action.name, index, index?.let {
            if (action.buildTime == 0.0) 0f else (1.0 - actor.queue[it].time / action.buildTime).toFloat()
        }, cooldown?.let { StrictMath.ceil(it).toInt() } ?: 0,
            canQueue && cooldown == null && unit.definition.rules?.noOrders != true && BuildingWork.isReady(unit) &&
                slots.overlay(unit)?.progress?.previousForm == null && exec.available(unit, action),
            exec.lock(unit, action)?.message, action.placement != null || action.control.aim || action.fire?.manual == true || action.waypoint?.usePoint == true,
            action.fire?.terrain, true, action.cancel,
            action.title?.sample(captions::evaluate) ?: action.placement ?: action.name, action.titleZh?.sample(captions::evaluate))
    }
    if (menu.isEmpty()) return base
    val prior = base ?: UnitActionsObservation(emptyList(), 0f)
    return prior.copy(actions = immutable(prior.actions + menu))
}

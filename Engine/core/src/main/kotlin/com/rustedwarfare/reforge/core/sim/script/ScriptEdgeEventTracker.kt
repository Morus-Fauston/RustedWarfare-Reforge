package com.rustedwarfare.reforge.core.sim.script

import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.runtime.MutableUnit
import com.rustedwarfare.reforge.core.sim.runtime.StepState
import com.rustedwarfare.reforge.core.sim.runtime.balance

internal val StepState.scriptEdges: ScriptEdgeEventTracker?
    get() {
        val bus = dynamicRules.currentScriptBusStateOrNull() ?: return null
        return if (dynamicRules.currentScriptRuntimeStateOrNull()?.status == ScriptVmStatus.FAULTED_SUSPENDED) null else bus.edges
    }

internal fun StepState.stockpile(unit: MutableUnit): Int =
    if (unit.definition.attachmentModule?.interception != null) unit.attachmentInterceptor.ammo
    else balance(unit, "ammo").toInt()

internal data class ScriptEdge(val trigger: Int, val self: ScriptUnitHandle, val other: ScriptUnitHandle?)

internal fun TriggerSpec.accepts(unit: MutableUnit, state: StepState): Boolean =
    (unitFilter == null || unitFilter == unit.unitId) &&
        (typeFilter == null || typeFilter == unit.typeId) &&
        (ownerFilter == null || ownerFilter == unit.ownerPlayerId) &&
        (tagFilter == null || state.scriptSidecar.hasTag(unit.unitId, tagFilter))

/** Only store immutable birth identities. A slot can move, be reused, or no longer exist at dispatch. */
internal class ScriptEdgeEventTracker(
    val triggers: List<TriggerSpec>,
    private val listeners: Array<IntArray> = Array(TriggerKind.entries.size) { kind ->
        triggers.indices.filter { triggers[it].kind.ordinal == kind }.toIntArray()
    },
) {
    val pending = ArrayList<ScriptEdge>()
    val lastFire = HashMap<Int, MutableMap<Long, Long>>()
    val spotted = HashMap<String, MutableMap<Int, Set<Long>>>()
    val sightCaches = HashMap<String, SightInputs>()
    val watchesSight get() = listeners[TriggerKind.ON_UNIT_SPOTTED.ordinal].isNotEmpty()

    // Candidate and committed state share an immutable snapshot until an actual write.
    var shared = false
        private set
    val retired = LinkedHashSet<Long>()

    fun share(): ScriptEdgeEventTracker {
        shared = true
        return this
    }

    fun detached(): ScriptEdgeEventTracker {
        val copy = ScriptEdgeEventTracker(triggers, listeners)
        if (pending.isNotEmpty()) copy.pending.addAll(pending)
        for ((index, times) in lastFire) copy.lastFire[index] = HashMap(times)
        for ((world, exposures) in spotted) copy.spotted[world] = HashMap(exposures)
        copy.sightCaches.putAll(sightCaches)
        copy.retired.addAll(retired)
        return copy
    }

    fun retire(world: String) {
        spotted.remove(world)
        sightCaches.remove(world)
        pending.removeAll { it.self.worldId == world }
    }

    fun release(state: StepState, unit: MutableUnit) {
        val id = unit.objectId ?: return
        val bus = checkNotNull(state.dynamicRules.currentScriptBusStateOrNull())
        bus.queueDeparture(unit.worldId, unit.slotIndex, id)
        bus.editEdges().retired.add(id)
    }

    fun admit(index: Int, birthId: Long?, step: Long): Boolean {
        val t = triggers[index]
        val perUnit = t.belowHpPercent != null || t.kind.defaultParamType == ScriptType.UNIT && (t.paramName != null || t.unitFilter != null ||
            t.ownerFilter != null || t.typeFilter != null || t.tagFilter != null)
        val key = if (perUnit) birthId ?: return false else Long.MIN_VALUE
        val times = lastFire.getOrPut(index) { HashMap() }
        val last = times[key]
        if (last != null && (t.belowHpPercent != null || t.once || step - last < (t.cooldownTicks ?: 0L))) return false
        times[key] = step
        return true
    }

    fun health(state: StepState, unit: MutableUnit, before: Double, source: MutableUnit? = null) {
        val after = unit.health ?: return
        if (before == after) return
        val healed = before < after
        val kind = if (healed) TriggerKind.ON_UNIT_HEALED else TriggerKind.ON_UNIT_DAMAGED
        val indices = listeners[kind.ordinal]
        if (indices.isEmpty()) return
        val max = unit.effectiveStats?.maxHp ?: unit.definition.maximumHealth ?: return
        for (i in indices.indices) {
            val index = indices[i]
            val t = triggers[index]
            if (healed) {
                val ceiling = t.aboveHpPercent?.let { max * it / 100.0 } ?: max
                if (before >= ceiling || after < ceiling) continue
            } else if (t.belowHpPercent != null) {
                val floor = max * t.belowHpPercent / 100.0
                if (before <= floor || after > floor) continue
            }
            enqueue(index, state, unit, source)
        }
    }

    fun ammunition(state: StepState, unit: MutableUnit, before: Int) {
        val after = state.stockpile(unit)
        if (before >= after) return
        for (index in listeners[TriggerKind.ON_UNIT_STOCKPILE_REACH.ordinal]) {
            val required = triggers[index].count ?: 1
            if (before < required && after >= required) enqueue(index, state, unit)
        }
    }

    fun upgraded(state: StepState, unit: MutableUnit, from: Int) {
        val tech = unit.definition.techLevel
        if (tech <= from) return
        for (index in listeners[TriggerKind.ON_UNIT_UPGRADED.ordinal]) {
            val required = triggers[index].toTech
            if (required == null || required == tech) enqueue(index, state, unit)
        }
    }

    fun death(state: StepState, unit: MutableUnit, source: String?) {
        release(state, unit)
        val killer = source?.takeUnless { it == unit.unitId }?.let {
            com.rustedwarfare.reforge.core.sim.runtime.SubWorldStateMount.findUnit(state, it)
        }
        emit(TriggerKind.ON_UNIT_DIED, state, unit, killer)
        if (killer != null) emit(TriggerKind.ON_UNIT_KILL, state, killer, unit)
    }

    fun emit(kind: TriggerKind, state: StepState, unit: MutableUnit, other: MutableUnit? = null) {
        for (index in listeners[kind.ordinal]) enqueue(index, state, unit, other)
    }

    fun enqueue(index: Int, state: StepState, unit: MutableUnit, other: MutableUnit? = null) {
        if (!triggers[index].accepts(unit, state)) return
        val self = stable(unit) ?: return
        val writable = checkNotNull(state.dynamicRules.currentScriptBusStateOrNull()).editEdges()
        writable.pending.add(ScriptEdge(index, self, other?.let { stable(it) }))
    }

    private fun stable(unit: MutableUnit): ScriptUnitHandle? {
        val birth = unit.objectId ?: return null
        return ScriptUnitHandle(unit.worldId, -1, -1L, unit.unitId, birth)
    }

    fun dispatch(context: SimulationContext, vm: RwcmdVirtualMachine, program: CompiledMapScript, bus: ScriptBusState,
                 runtime: ScriptRuntimeState, step: Long) {
        if (pending.isEmpty() && retired.isEmpty()) return
        val writable = bus.editEdges()
        // Events emitted from a handler belong to the next batch, even if they target another handler.
        val batch = pending.toTypedArray()
        writable.pending.clear()
        // Keep the identity through the final damage/death/leave batch, then expire the account.
        val retiring = if (writable.retired.isEmpty()) null else writable.retired.toList()
        for (edge in batch) {
            if (!bus.isTriggerEnabled(edge.trigger)) continue
            val second = edge.other?.let { ScriptValue.UnitVal(it) } ?: ScriptValue.NullVal
            vm.executeTrigger(context, program, edge.trigger, ScriptValue.UnitVal(edge.self), step, second)
            if (runtime.status == ScriptVmStatus.FAULTED_SUSPENDED) break
        }
        if (retiring != null) {
            for (id in retiring) {
                if (bus.pendingDepartedObjectIds.any { id in it }) continue
                for (times in writable.lastFire.values) times.remove(id)
                writable.retired.remove(id)
            }
        }
    }
}

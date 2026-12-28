package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.sim.script.scriptEdges
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.content.rules
import com.rustedwarfare.reforge.core.sim.Step

internal data class UnitTraits(
    val hp: Double = 0.0,
    val shield: Double = 0.0,
    val delay: Int = 0,
    val invulnerable: Boolean = false,
    val stunImmune: Boolean = false,
    val untargetable: Boolean = false,
    val holdFire: Boolean = false,
) {
    init { require(hp.isFinite() && shield.isFinite() && delay >= 0) }
}

internal fun MutableUnit.bindInstanceStats(data: UnitInstanceOverlay?) {
    effectiveStats = when {
        data == null -> null
        data.traits != null -> data.stats.copy(traits = data.traits)
        data.patches.isEmpty() || data.patches.size == 1 && "weapon:hold" in data.patches -> null
        else -> data.stats
    }
}

internal fun UnitSlots.refresh(unit: MutableUnit, data: UnitInstanceOverlay, previous: Double?, keep: Boolean, track: Boolean = true) {
    val cap = maxHp(unit)
    val hp = unit.health
    if (hp != null && hp > 0 && cap != null && cap != previous) {
        val next = if (keep || previous == null || previous <= 0) hp else hp / previous * cap
        unit.health = next.coerceIn(Double.MIN_VALUE, cap)
    }
    unit.shield = minOf(unit.shield, data.stats.maxShield?.toFloat() ?: unit.definition.shield?.maximum ?: 0f)
    unit.bindInstanceStats(data)
    if (track) passive.track(unit.slotIndex, data)
}

/** Sparse set of active slots. Iteration and copying touch only holders, in stable identity order. */
internal class UnitTraitRuntime(private val owner: UnitSlots) {
    private var advancing = false
    private var removed = false
    private var slots = IntArray(0)
    private var positions = IntArray(0)
    var size = 0
        private set

    fun track(index: Int, data: UnitInstanceOverlay?) {
        val active = data != null && (data.traits != null || data.expires != Long.MAX_VALUE)
        val current = if (index in positions.indices) positions[index] - 1 else -1
        if (active == (current >= 0)) return
        if (!active) {
            positions[index] = 0
            if (advancing) {
                slots[current] = -1
                removed = true
                return
            }
            size--
            for (i in current until size) {
                slots[i] = slots[i+1]
                positions[slots[i]] = i + 1
            }
            return
        }
        if (positions.size <= index) positions = positions.copyOf(maxOf(16, index + 1, positions.size * 2))
        if (slots.size == size) slots = slots.copyOf(maxOf(16, size * 2))
        var i = size++
        val id = checkNotNull(owner[index]).unitId
        while (i > 0 && checkNotNull(owner[slots[i-1]]).unitId > id) {
            slots[i] = slots[i-1]
            positions[slots[i]] = i + 1
            i--
        }
        slots[i] = index
        positions[index] = i + 1
    }

    fun clear() {
        for (i in 0 until size) positions[slots[i]] = 0
        size = 0
    }

    fun copyInto(dst: UnitTraitRuntime) {
        dst.clear()
        if (size == 0) return
        if (dst.slots.size < size) dst.slots = IntArray(slots.size)
        if (dst.positions.size < positions.size) dst.positions = IntArray(positions.size)
        slots.copyInto(dst.slots, endIndex = size)
        for (i in 0 until size) dst.positions[slots[i]] = i + 1
        dst.size = size
    }

    fun advance(context: SimulationContext, step: Step) {
        if (size == 0) return
        advancing = true
        removed = false
        try {
            settle(context, step)
        } finally {
            advancing = false
            if (removed) compact()
        }
    }

    private fun settle(context: SimulationContext, step: Step) {
        val table = context.currentStepState.slots
        for (i in size - 1 downTo 0) {
            if (i >= size) continue
            val unit = table[slots[i]] ?: continue
            val data = table.overlay(unit) ?: continue
            if (!unit.alive || unit.deathPending || unit.reclaimed) continue
            if (step.stepIndex >= data.expires) {
                val old = table.maxHp(unit)
                val entries = data.patches.entries.iterator()
                while (entries.hasNext()) {
                    val (key, value) = entries.next()
                    if (key == "weapon:hold" || value.untilStep > step.stepIndex) continue
                    entries.remove()
                }
                data.recompute()
                table.refresh(unit, data, old, false, track = false)
                removed = true
            }
            val trait = data.traits ?: continue
            val hit = data.hitStep
            if (hit != null && step.stepIndex - hit < trait.delay) continue
            val seconds = step.delta / 60.0
            if (trait.shield != 0.0) {
                val cap = data.stats.maxShield?.toFloat() ?: unit.definition.shield?.maximum ?: 0f
                unit.shield = (unit.shield + trait.shield * seconds).toFloat().coerceIn(0f, cap)
            }
            val hp = unit.health ?: continue
            if (trait.hp == 0.0 || trait.hp < 0 && data.invulnerable) continue
            val floor = if (trait.invulnerable || unit.definition.rules?.immortal == true) minOf(1.0, hp) else 0.0
            unit.health = (hp + trait.hp * seconds).coerceIn(floor, checkNotNull(table.maxHp(unit)))
            context.currentStepState.scriptEdges?.health(context.currentStepState, unit, hp)
            if (!unit.alive) context.combat.processDeath(unit)
        }
    }

    private fun compact() {
        var kept = 0
        for (i in 0 until size) {
            val index = slots[i]
            if (index < 0) continue
            val data = owner[index]?.let(owner::overlay)
            positions[index] = 0
            if (data != null && (data.traits != null || data.expires != Long.MAX_VALUE)) {
                slots[kept] = index
                positions[index] = ++kept
            }
        }
        size = kept
    }
}

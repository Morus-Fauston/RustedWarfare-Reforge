package com.rustedwarfare.reforge.core.sim.runtime

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.CustomResourceObservation

// Only stable identity crosses a world boundary. The two integers below are a local cache.
internal data class UnitReference(val id: String, val objectId: Long?, val index: Int, val generation: Long) {
    fun resolve(slots: UnitSlots): MutableUnit? = slots.cached(index, generation, id)?.takeIf { it.objectId == objectId }
}

internal fun UnitSlots.reference(unit: MutableUnit): UnitReference {
    require(this[unit.slotIndex] === unit)
    return UnitReference(unit.unitId, unit.objectId, unit.slotIndex, slotGeneration(unit.slotIndex))
}

internal sealed class UnitMemory(val type: LogicType) {
    data class Flag(val value: Boolean) : UnitMemory(LogicType.BOOLEAN)
    data class Number(val value: Double) : UnitMemory(LogicType.NUMBER) { init { require(value.isFinite()) } }
    data class Text(val value: String) : UnitMemory(LogicType.STRING)
    data class Target(val value: UnitReference?) : UnitMemory(LogicType.UNIT)
}

internal data class StatPatch(
    val maxHp: Double? = null,
    val maxShield: Double? = null,
    val armour: Double? = null,
    val damage: Double = 1.0,
    val fireRate: Double = 1.0,
    val range: Double = 1.0,
    val speed: Double = 1.0,
    val sight: Int? = null,
    val displayName: String? = null,
    val untilStep: Long = Long.MAX_VALUE,
    val attackRange: Double? = null,
) {
    init {
        require(attackRange == null || attackRange in 0.0..1e9)
        require(maxShield == null || maxShield <= Float.MAX_VALUE)
        require(maxHp == null || maxHp.isFinite() && maxHp > 0)
        require(listOfNotNull(maxShield, armour, damage, fireRate, range, speed).all { it.isFinite() && it >= 0 })
        require((sight == null || sight >= 0) && untilStep >= 0)
    }

    fun followedBy(next: StatPatch) = StatPatch(
        next.maxHp ?: maxHp, next.maxShield ?: maxShield, next.armour ?: armour,
        damage * next.damage, fireRate * next.fireRate, range * next.range, speed * next.speed,
        next.sight ?: sight, next.displayName ?: displayName, attackRange = next.attackRange ?: attackRange,
    )
}

internal data class ModProgress(
    var flags: Int = 0, var ammo: Double = 0.0, var age: Double = 0.0, var memoryTime: Double = 0.0, var generationTime: Double = 0.0,
    var previousForm: String? = null, var kills: Int = 0,
)

internal class UnitInstanceOverlay(val originalType: String) {
    val patches = sortedMapOf<String, StatPatch>()
    val tags = sortedSetOf<String>()
    val memory = sortedMapOf<String, UnitMemory>()
    val resources = sortedMapOf<String, Double>()
    var reserved: Map<String,Double> = emptyMap()
    var progress = ModProgress()
    var timerStart = 0.0
    var customTarget1: UnitReference? = null
    var customTarget2: UnitReference? = null
    var stats = StatPatch()
        private set

    fun patch(id: String, value: StatPatch?) {
        require(id.isNotBlank())
        if (value == null) patches.remove(id) else patches[id] = value
        stats = patches.values.fold(StatPatch(), StatPatch::followedBy)
    }

    fun setMemory(definition: UnitDefinition, key: String, value: UnitMemory) {
        require(definition.customSchema.memory[key] == value.type)
        memory[key] = value
    }

    fun fork() = UnitInstanceOverlay(originalType).also {
        it.patches.putAll(patches)
        it.stats = stats
        it.tags.addAll(tags)
        it.memory.putAll(memory)
        it.resources.putAll(resources)
        it.progress = progress.copy()
        it.reserved = reserved
        it.timerStart = timerStart
        it.customTarget1 = customTarget1
        it.customTarget2 = customTarget2
    }

    fun invalidateStale(slots: UnitSlots) = mapReferences { ref ->
        if (ref.resolve(slots) == null) null else ref
    }

    fun remapVisible(original: UnitSlots, fork: StepState, retained: Set<String>) {
        mapReferences { ref ->
            val target = fork.units[ref.id]
            if (ref.id in retained && ref.resolve(original) != null && target != null && fork.slots[target.slotIndex] === target)
                fork.slots.reference(target) else null
        }
    }

    fun remap(slots: UnitSlots, units: Map<String, MutableUnit>) {
        mapReferences { ref ->
            val target = units[ref.id]
            if (target != null && target.objectId == ref.objectId && slots[target.slotIndex] === target)
                slots.reference(target) else null
        }
    }

    private inline fun mapReferences(bind: (UnitReference) -> UnitReference?) {
        customTarget1 = customTarget1?.let(bind)
        customTarget2 = customTarget2?.let(bind)
        for (entry in memory.entries) {
            val target = entry.value as? UnitMemory.Target ?: continue
            entry.setValue(UnitMemory.Target(target.value?.let(bind)))
        }
    }
}

internal fun StepState.initCustomResources(input: Scenario) {
    customResources = globalResources(input.unitDefinitions.values)
    customBalances.clear()
    for (resource in customResources.values) if (resource.initial != 0.0) {
        for (player in input.players) setGlobal(player.playerId, resource.name, resource.initial)
    }
}

internal fun StepState.setGlobal(player: String, name: String, amount: Double) {
    val value = customResources.getValue(name).clamp(amount)
    customBalances.getOrPut(player) { sortedMapOf() }[name] = value
}

internal fun StepState.global(player: String, name: String) = customBalances[player]?.get(name) ?: 0.0

internal fun UnitSlots.setLocal(unit: MutableUnit, name: String, amount: Double) {
    val value = unit.definition.customSchema.local.getValue(name).clamp(amount)
    edit(unit).resources[name] = value
}

internal fun UnitSlots.maxHp(unit: MutableUnit) = overlay(unit)?.stats?.maxHp ?: unit.definition.maximumHealth
internal fun UnitSlots.hasTag(unit: MutableUnit, tag: String) =
    tag in unit.definition.customSchema.tags || overlay(unit)?.tags?.contains(tag) == true

internal fun StepState.resourceObservations(player: String): List<CustomResourceObservation> {
    if (customResources.isEmpty()) return emptyList()
    return customResources.values.filterNot { it.hidden }
        .sortedWith(compareByDescending<CustomResourceDefinition> { it.priority }.thenBy { it.name })
        .mapNotNull {
            val value = global(player, it.name)
            if (it.displayWhenZero || value != 0.0) CustomResourceObservation(it.name, it.shortName, it.color,
                value, it.roundedDown, if (value < 0) it.negativePrefix else it.positivePrefix) else null
        }
}

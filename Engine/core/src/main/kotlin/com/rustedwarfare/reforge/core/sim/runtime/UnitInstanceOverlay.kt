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

internal data class UnitMarker(val position: com.rustedwarfare.reforge.core.sim.Position, val height: Double,
    val heading: Double, val owner: String) {
    init {
        require(position.x.isFinite() && position.y.isFinite() && height.isFinite() && heading.isFinite())
    }

    fun offset(x: Double, y: Double, z: Double, turn: Double, relative: Boolean): UnitMarker {
        val angle = StrictMath.toRadians(heading + turn)
        val dx = if (relative) StrictMath.cos(angle)*y - StrictMath.sin(angle)*x else x
        val dy = if (relative) StrictMath.sin(angle)*y + StrictMath.cos(angle)*x else y
        return UnitMarker(com.rustedwarfare.reforge.core.sim.Position(position.x+dx,position.y+dy),height+z,heading+turn,owner)
    }
}

internal fun Any?.marker(): UnitMarker? = when (this) {
    is UnitMarker -> this
    is MutableUnit -> UnitMarker(position,height,heading,ownerPlayerId)
    else -> null
}

internal sealed class UnitMemory(val type: LogicType) {
    data class Flag(val value: Boolean) : UnitMemory(LogicType.BOOLEAN)
    data class Number(val value: Double) : UnitMemory(LogicType.NUMBER) { init { require(value.isFinite()) } }
    data class Text(val value: String) : UnitMemory(LogicType.STRING)
    data class Marker(val value: UnitMarker) : UnitMemory(LogicType.UNIT)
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
    val extra: Map<String,Double> = emptyMap(),
    val taken: Double = 1.0,
    val traits: UnitTraits? = null,
) {
    init {
        require(extra.values.all { it.isFinite() && it in -1e12..1e12 })
        require(attackRange == null || attackRange in 0.0..1e9)
        require(maxShield == null || maxShield <= Float.MAX_VALUE)
        require(maxHp == null || maxHp.isFinite() && maxHp > 0)
        require(listOfNotNull(maxShield, armour, damage, fireRate, range, speed, taken).all { it.isFinite() && it >= 0 })
        require((sight == null || sight >= 0) && untilStep >= 0)
    }

    fun keeping(keep: Set<String>): StatPatch {
        val p = this
        return StatPatch(p.maxHp.takeIf { "maxhp" in keep }, p.maxShield.takeIf { "maxshield" in keep },
                p.armour.takeIf { "armour" in keep }, if ("damage" in keep || "shootdamagemultiplier" in keep) p.damage else 1.0,
                if ("firerate" in keep || "shootdelaymultiplier" in keep) p.fireRate else 1.0,
                attackRange = p.attackRange.takeIf { "maxattackrange" in keep },
                speed = if ("movespeed" in keep) p.speed else 1.0, sight = p.sight.takeIf { "fogofwarsightrange" in keep },
                extra = p.extra.filterKeys { it in keep || it == "damageOverride" && ("damage" in keep || "shootdamagemultiplier" in keep) })
    }

    fun followedBy(next: StatPatch) = StatPatch(
        next.maxHp ?: maxHp, next.maxShield ?: maxShield, next.armour ?: armour,
        product(damage, next.damage), product(fireRate, next.fireRate), product(range, next.range), product(speed, next.speed),
        next.sight ?: sight, next.displayName ?: displayName, attackRange = next.attackRange ?: attackRange,
        extra = if (next.extra.isEmpty()) extra else extra + next.extra, taken = product(taken, next.taken),
    )

    private fun product(a: Double, b: Double) = (a * b).coerceIn(0.0, 1e12)
}

internal data class ModProgress(
    var flags: Int = 0, var ammo: Double = 0.0, var age: Double = 0.0, var memoryTime: Double = 0.0, var generationTime: Double = 0.0,
    var previousForm: String? = null, var kills: Int = 0,
)

internal class UnitInstanceOverlay(val originalType: String) {
    var suspended: StatPatch? = null
    var traits: UnitTraits? = null
    var hitStep: Long? = null
    var variables: MutableMap<String, com.rustedwarfare.reforge.core.sim.script.ScriptValue>? = null
    var expires: Long = Long.MAX_VALUE
        private set
    val patches = sortedMapOf<String, StatPatch>()
    val tags = sortedSetOf<String>()
    // Script tags have their own lifetime. The global lookup index shares this immutable value.
    var scriptTags: Set<String> = emptySet()
    val memory = sortedMapOf<String, UnitMemory>()
    val resources = sortedMapOf<String, Double>()
    var reserved: Map<String,Double> = emptyMap()
    var progress = ModProgress()
    var timerStart = 0.0
    var customTarget1: UnitReference? = null
    var convertedAt: Double? = null
    var invulnerable = false
    var damagedAt: Double? = null
    var attacker: UnitReference? = null
    var customTarget2: UnitReference? = null
    var stats = StatPatch()
        private set

    fun patch(id: String, value: StatPatch?) {
        require(id.isNotBlank())
        if (value == null) patches.remove(id) else patches[id] = value
        recompute()
    }

    fun recompute() {
        stats = patches.values.fold(StatPatch(), StatPatch::followedBy)
        expires = patches.minOfOrNull { if (it.key == "weapon:hold") Long.MAX_VALUE else it.value.untilStep } ?: Long.MAX_VALUE
    }

    fun arraySize(name: String): Double = (memory.keys.asSequence().filter { it.startsWith("$name[") }
        .maxOfOrNull { it.substringAfter('[').dropLast(1).toInt() + 1 } ?: 0).toDouble()

    fun compact(name: String, slots: UnitSlots) {
        val keys = memory.keys.filter { it.startsWith("$name[") }.sortedBy { it.substringAfter('[').dropLast(1).toInt() }
        var index = 0
        for (key in keys) {
            val cell = memory.remove(key) ?: continue
            if (cell is UnitMemory.Number && cell.value == 0.0 || cell is UnitMemory.Flag && !cell.value ||
                cell is UnitMemory.Target && cell.value?.resolve(slots)?.alive != true) continue
            memory["$name[${index++}]"] = cell
        }
    }

    fun setMemory(definition: UnitDefinition, key: String, value: UnitMemory) {
        require(definition.customSchema.cellType(key) == value.type)
        memory[key] = value
    }

    fun fork() = UnitInstanceOverlay(originalType).also {
        it.suspended = suspended
        it.traits = traits
        it.hitStep = hitStep
        it.expires = expires
        it.variables = variables?.toSortedMap()
        it.patches.putAll(patches)
        it.stats = stats
        it.tags.addAll(tags)
        it.scriptTags = scriptTags
        it.memory.putAll(memory)
        it.resources.putAll(resources)
        it.progress = progress.copy()
        it.reserved = reserved
        it.timerStart = timerStart
        it.customTarget1 = customTarget1
        it.customTarget2 = customTarget2
        it.convertedAt = convertedAt
        it.invulnerable = invulnerable
        it.damagedAt = damagedAt
        it.attacker = attacker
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
        attacker = attacker?.let(bind)
        for (entry in memory.entries) {
            val target = entry.value as? UnitMemory.Target ?: continue
            entry.setValue(UnitMemory.Target(target.value?.let(bind)))
        }
    }
}

internal fun StepState.initCustomResources(input: Scenario) {
    customResources = globalResources(input.unitDefinitions.values)
    customBalances.clear()
    balanceRevision++
    for (resource in customResources.values) if (resource.initial != 0.0) {
        for (player in input.players) setGlobal(player.playerId, resource.name, resource.initial)
    }
}

internal fun StepState.setGlobal(player: String, name: String, amount: Double) {
    val value = customResources.getValue(name).clamp(amount)
    val previous = customBalances.getOrPut(player) { sortedMapOf() }.put(name, value)
    if (previous == null || previous.toRawBits() != value.toRawBits()) balanceRevision++
}

internal fun StepState.global(player: String, name: String) = customBalances[player]?.get(name) ?: 0.0

internal fun UnitSlots.setLocal(unit: MutableUnit, name: String, amount: Double) {
    val value = unit.definition.customSchema.local.getValue(name).clamp(amount)
    edit(unit).resources[name] = value
}

internal fun UnitSlots.maxHp(unit: MutableUnit) = overlay(unit)?.stats?.maxHp ?: unit.definition.maximumHealth
internal fun UnitSlots.hasTag(unit: MutableUnit, tag: String) =
    tag in unit.definition.customSchema.tags || overlay(unit)?.let { tag in it.tags || tag in it.scriptTags } == true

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

internal fun UnitSlots.damageFactor(unit: MutableUnit): Double {
    val stats = overlay(unit)?.stats
    val base = if (stats?.extra?.containsKey("damageOverride") == true) 1.0 else unit.definition.rules?.baseDamage ?: 1.0
    return base * (stats?.damage ?: 1.0)
}

internal fun OrdinarySplashProfile.scaled(factor: Double) =
    if (factor == 1.0) this else copy(damage = (damage * factor).toFloat())

internal fun GroundProjectileProfile.scaled(factor: Double) =
    if (factor == 1.0) this else copy(areaDamage = (areaDamage * factor).toFloat())

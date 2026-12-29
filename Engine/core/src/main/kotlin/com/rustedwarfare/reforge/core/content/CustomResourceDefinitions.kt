package com.rustedwarfare.reforge.core.content

import java.nio.file.Path
import java.util.Collections

data class CustomResourceDefinition(
    val name: String,
    val displayName: String,
    val shortName: String,
    val color: Int,
    val roundedDown: Boolean,
    val displayWhenZero: Boolean,
    val hidden: Boolean,
    val priority: Double,
    val positivePrefix: String,
    val negativePrefix: String,
    val icon: Path?,
    val minimum: Double,
    val maximum: Double,
    val initial: Double,
) {
    fun clamp(value: Double): Double {
        require(value.isFinite())
        return value.coerceIn(minimum, maximum)
    }
}

enum class LogicType { BOOLEAN, NUMBER, STRING, UNIT }

class CustomUnitSchema internal constructor(
    local: Map<String, CustomResourceDefinition> = emptyMap(),
    global: Map<String, CustomResourceDefinition> = emptyMap(),
    memory: Map<String, LogicType> = emptyMap(),
    tags: Set<String> = emptySet(),
) {
    val local: Map<String, CustomResourceDefinition> = Collections.unmodifiableMap(LinkedHashMap(local))
    val global: Map<String, CustomResourceDefinition> = Collections.unmodifiableMap(LinkedHashMap(global))
    val memory: Map<String, LogicType> = Collections.unmodifiableMap(LinkedHashMap(memory))

    internal fun cellType(key: String): LogicType? {
        if (!key.endsWith(']')) return memory[key]
        val index = key.substringAfter('[').dropLast(1).toIntOrNull() ?: return null
        val name = key.substringBefore('[')
        if (index !in 0..10000 || key != "$name[$index]") return null
        return memory["$name[]"]
    }
    val tags: Set<String> = Collections.unmodifiableSet(LinkedHashSet(tags))
}

internal fun globalResources(units: Collection<UnitDefinition>): Map<String, CustomResourceDefinition> {
    conversionSchemas(units)
    val result = sortedMapOf<String, CustomResourceDefinition>()
    for (unit in units) for ((name, definition) in unit.customSchema.global) {
        require(result.putIfAbsent(name, definition)?.let { it == definition } != false) {
            "Conflicting global_resource_$name"
        }
    }
    return result
}

/** Validate each connected conversion family once, including fields carried through intermediate forms. */
internal fun conversionSchemas(units: Collection<UnitDefinition>): Map<String, CustomUnitSchema> {
    val byId = units.associateBy { it.id }
    val edges = mutableMapOf<String, MutableSet<String>>()
    for (unit in units) for (action in unit.customActions?.actions.orEmpty()) {
        val target = action.targetTypeId ?: continue
        if (target !in byId) continue
        edges.getOrPut(unit.id) { mutableSetOf() }.add(target)
        edges.getOrPut(target) { mutableSetOf() }.add(unit.id)
    }
    val result = mutableMapOf<String, CustomUnitSchema>()
    for (start in edges.keys) {
        if (start in result) continue
        val family = linkedSetOf(start)
        val pending = ArrayDeque<String>()
        pending.add(start)
        val local = mutableMapOf<String, CustomResourceDefinition>()
        val memory = mutableMapOf<String, LogicType>()
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            val schema = byId.getValue(id).customSchema
            for ((key, resource) in schema.local) {
                val prior = local.putIfAbsent(key, resource)
                require(prior == null || prior.minimum == resource.minimum && prior.maximum == resource.maximum) {
                    "Incompatible convertTo local resource $key in $id"
                }
            }
            for ((key, type) in schema.memory) {
                require(memory.putIfAbsent(key, type)?.let { it == type } != false) {
                    "Incompatible convertTo memory $key in $id"
                }
            }
            for (next in edges.getValue(id)) if (family.add(next)) pending.add(next)
        }
        val combined = CustomUnitSchema(local = local, memory = memory)
        for (id in family) result[id] = combined
    }
    return result
}

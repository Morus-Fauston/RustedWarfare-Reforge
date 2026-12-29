package com.rustedwarfare.reforge.core.content

data class PlacementRuleDefinition(
    val group: String?, val team: String, val tags: Set<String>, val x: Double, val y: Double, val distance: Double,
    val min: Int, val max: Int, val complete: Boolean, val blocks: Boolean, val message: String, val messageZh: String? = null,
    val eachTile: Boolean = false, val buildings: Boolean = false,
)

class BuildOption internal constructor(
    val id: String, val pos: Double, val tech: Int?, val nano: Boolean, price: Map<String, Double>?,
    internal val visible: LogicNode?, internal val locked: LogicNode?, val message: String, val messageZh: String? = null,
    reward: Map<String,Double> = emptyMap(), internal val alternatives: List<ModLock> = emptyList(),
) {
    val reward: Map<String,Double> = java.util.Collections.unmodifiableMap(LinkedHashMap(reward))
    val price = price?.let { java.util.Collections.unmodifiableMap(LinkedHashMap(it)) }
}

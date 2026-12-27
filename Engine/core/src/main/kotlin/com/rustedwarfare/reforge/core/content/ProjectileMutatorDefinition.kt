package com.rustedwarfare.reforge.core.content

data class ProjectileMutatorDefinition(
    val include: Set<String>, val exclude: Set<String>, val direct: Double, val area: Double,
    val directResources: Map<String, Double>, val areaResources: Map<String, Double>, val effect: String?,
)

data class FlightRules(
    val create: List<SplitShot> = emptyList(), val mutators: List<ProjectileMutatorDefinition> = emptyList(),
    val detonate: Boolean = false, val full: Boolean = false, val edge: Boolean = false,
    val airLand: Boolean = false, val underwater: Boolean = false,
    val force: Double = 0.0, val velocity: Double = 0.0, val follow: Boolean = false,
    val sweepSpeed: Float = 1f, val sweepOffset: Float = 0f, val sweepRadius: Float = .4f,
    val nuclear: Boolean = false, val search: Boolean = false,
    val range: Double = 120.0, val lead: Double = 15.0, val interval: Double = 5.0,
    val only: Set<String> = emptySet(), val deathRange: Double = 120.0, val deathLead: Double = 15.0,
)

class FireRules internal constructor(
    val fixed: Boolean, val melee: Boolean, val reach: Double, val spread: Double,
    val passive: Boolean, val suicide: Boolean, val stop: Boolean, val clear: Boolean,
    val include: Set<String>, val exclude: Set<String>, val alternate: String?,
    internal val condition: LogicNode?, val actions: List<String>, val freeze: Double, val unload: Int,
)

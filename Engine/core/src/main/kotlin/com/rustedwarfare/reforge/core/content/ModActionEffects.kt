package com.rustedwarfare.reforge.core.content

class ModActionSet internal constructor(internal val actions: Map<String, ModAction>) {
    internal val periodic = actions.values.filter { it.trigger != null }
    internal val listeners = actions.values.flatMap { action -> action.events.map { it.kind to (it to action) } }
        .groupBy({ it.first }, { it.second })
}

internal data class ModEventFilter(val kind: String, val tag: String?, val recursion: Int)
internal data class ModAssignment(val key: String, val op: String, val value: LogicNode)
internal data class ModSpawn(val type: String, val count: Int, val chance: Double, val zero: Boolean,
    val x: Double, val y: Double, val dir: Double, val randomX: Double, val randomY: Double, val randomDir: Double,
    val neutral: Boolean, val attacker: Boolean, val owner: String?, val relative: Boolean)
internal data class ModWaypoint(val kind: String, val target: LogicNode?, val x: Double, val y: Double,
    val relative: Boolean, val prepend: Boolean, val usePoint: Boolean)
internal class ModAction(
    val name: String, val hidden: Boolean, val trigger: LogicNode?, val rate: Int, val cooldown: Double,
    val events: List<ModEventFilter>, val condition: LogicNode?, val active: LogicNode?, val locked: LogicNode?,
    val visible: LogicNode?, val direct: List<String>, val queued: List<String>, val chainIf: LogicNode?,
    val repeat: LogicNode?, val buildTime: Double, val message: LogicNode?, val tags: Set<String>,
    val payload: List<ModAssignment>, val memory: List<ModAssignment>, val stats: List<ModAssignment>, val reset: Boolean,
    val add: Set<String>, val remove: Set<String>, val teamAdd: Set<String>, val teamRemove: Set<String>,
    val price: Map<String, Double>, val resources: Map<String, Double>, val spawns: List<ModSpawn>,
    val waypoint: ModWaypoint?, val clear: Boolean, val clearActive: Boolean, val delete: Boolean, val convert: String?,
    val keepTags: Boolean, val keepFields: Set<String>?, val cancel: Boolean, val multiple: Boolean,
)

/** Field-validation view only. Reuse the conversion-family walk for both declaration formats.
 * The registered simulation definitions and their orderable action lists stay untouched. */
internal fun Map<String, UnitDefinition>.conversionFieldView(): Map<String, UnitDefinition> {
    if (values.none { unit -> unit.modActions?.actions?.values?.any { it.convert != null } == true }) return this
    return mapValues { (_, unit) ->
        val links = unit.modActions?.actions?.values?.mapNotNull { action ->
            action.convert?.let { CustomActionDefinition(action.name, action.name, it, 1f, null) }
        }.orEmpty()
        if (links.isEmpty()) unit else UnitDefinition(unit.id, unit.className, unit.radius, unit.displayRadius,
            unit.totalFrames, unit.imagePath, unit.imageScale, unit.movement, emptySet(),
            customSchema = unit.customSchema, customActions = CustomActionsProfile(unit.customActions?.actions.orEmpty() + links))
    }
}

package com.rustedwarfare.reforge.core.content

internal val standardResources = setOf("credits", "hp", "energy", "shield", "ammo")

class ModActionSet internal constructor(internal val actions: Map<String, ModAction>, internal val rules: ModRules = ModRules()) {
    internal val periodic = actions.values.filter { it.trigger != null }
    internal val listeners = actions.values.flatMap { action -> action.events.map { it.kind to (it to action) } }
        .groupBy({ it.first }, { it.second })
}

internal data class ModRules(
    val memory: List<ModAssignment> = emptyList(), val rate: Double = 0.0,
    val generation: List<ModAssignment> = emptyList(), val delay: Double = 40.0,
    val active: LogicNode? = null, val free: Boolean = false,
    val immune: Boolean = false, val immortal: Boolean = false, val ghost: Boolean = false,
    val noCap: Boolean = false, val noRepair: Boolean = false, val noOrders: Boolean = false,
    val attackers: Set<String> = emptySet(), val neutral: Boolean = false, val stay: Boolean = false,
    val bug: Boolean = false, val explode: Boolean = true, val deathSpawns: List<ModSpawn> = emptyList(),
    val deathTurret: String? = null, val aggressive: Boolean = false,
    val balances: BalanceRules = BalanceRules(),
    val construction: ConstructionRules = ConstructionRules(), val baseDamage: Double = 1.0, val capture: Boolean = false,
    val triggerDelay: Double = 0.0,
)
internal val UnitDefinition.rules get() = modActions?.rules

internal data class ConstructionRules(
    val aliases: List<String> = emptyList(), val die: Boolean = false, val noNuke: Boolean = false,
    val range: Double = 0.0, val sight: Int? = null, val check: Boolean = false, val spawn: String? = null, val selfRate: Float = 0f,
)

internal data class BalanceRules(
    val alive: Map<String,Double> = emptyMap(), val built: Map<String,Double> = emptyMap(),
    val emptyEnergy: Boolean = false, val rate: Double = 1.0, val salvageTags: Set<String> = emptySet(),
    val nextRange: Double = 0.0, val multiplier: Double = 1.0, val concurrent: Int = Int.MAX_VALUE,
    val similarTags: Set<String> = emptySet(),
)
internal data class ResourceExchange(val from: String, val to: String, val scale: Double, val limit: Double)

internal data class ModTake(
    val items: Map<String, Double>, val radius: Double?, val team: String, val tags: Set<String>,
    val reference: LogicNode?, val limit: Int, val each: List<String>, val search: Boolean,
    val first: Boolean, val second: Boolean, val parent: Boolean, val passengers: Boolean,
    val discard: Boolean, val keep: Boolean, val all: Boolean, val partial: Boolean,
    val exclude: Map<String, Double>, val sameTarget: LogicNode?, val any: List<String>, val none: List<String>, val drain: Set<String> = emptySet(),
    val restore: Boolean = false,
)
internal data class ModLock(val condition: LogicNode, val message: String?)
internal data class ModFire(val turret: String, val offset: Pair<Double, Double>?, val target: LogicNode?,
    val projectile: String?, val count: Int, val terrain: MovementType?) {
    val manual get() = offset == null && target == null
}

internal data class ModEventFilter(val kind: String, val tag: String?, val recursion: Int)
internal data class ModAssignment(val key: String, val op: String, val value: LogicNode, val index: LogicNode? = null)
internal data class ModSpawn(val type: String, val count: Int, val chance: Double, val zero: Boolean,
    val x: Double, val y: Double, val dir: Double, val randomX: Double, val randomY: Double, val randomDir: Double,
    val neutral: Boolean, val attacker: Boolean, val owner: String?, val relative: Boolean,
    val height: Double = 0.0, val limit: Int = Int.MAX_VALUE, val rewards: Map<String,Double> = emptyMap(), val copyOrders: Boolean = false,
    val origin: LogicNode? = null, val grid: Boolean = false, val skipOverlap: Boolean = false, val transfer: Int = 0)
internal data class ModWaypoint(val kind: String, val target: LogicNode?, val x: Double, val y: Double,
    val relative: Boolean, val prepend: Boolean, val usePoint: Boolean,
    val random: Boolean = false, val maxTime: Double? = null,
    val type: String? = null, val reachable: Boolean = false, val search: WaypointSearch? = null,
    val failure: List<String> = emptyList(), val success: List<String> = emptyList())
internal data class WaypointSearch(val random: Boolean, val range: Double, val team: String, val tags: Set<String>)
internal data class MountAddition(val type: String, val count: Int, val resources: Map<String,Double>,
    val origin: LogicNode?, val height: Double, val direction: Double, val hostile: Boolean)
internal data class MountChange(val slots: Set<String>, val add: List<MountAddition>, val delete: Int,
    val disconnect: Boolean, val unload: Boolean, val detach: Boolean, val force: Boolean, val cargoSlot: Int?,
    val start: Boolean, val discard: Int, val tags: Set<String>)

internal data class OrderControl(
    val id: String, val tags: Set<String>, val cooldownTargets: List<String>, val allCooldown: Double,
    val start: List<String>, val hold: Boolean, val rotate: Double?, val aim: Boolean, val wait: Boolean,
    val turret: String?, val backwards: Boolean, val normalSpeed: Boolean,
    val clear: Boolean, val refund: Boolean, val built: Float?, val noNuke: Boolean,
    val resetTags: Boolean, val first: LogicNode?, val second: LogicNode?, val chainTarget: LogicNode?,
    val offset: List<Double>, val shrink: List<String>,
)

internal class ModAction(
    val name: String, val hidden: Boolean, val trigger: LogicNode?, val rate: Int, val cooldown: Double,
    val events: List<ModEventFilter>, val condition: LogicNode?, val active: LogicNode?, val locked: LogicNode?,
    val visible: LogicNode?, val direct: List<String>, val queued: List<String>, val chainIf: LogicNode?,
    val repeat: LogicNode?, val buildTime: Double, val message: LogicNode?, val tags: Set<String>,
    val payload: List<ModAssignment>, val memory: List<ModAssignment>, val stats: List<ModAssignment>, val reset: Boolean,
    val add: Set<String>, val remove: Set<String>, val teamAdd: Set<String>, val teamRemove: Set<String>,
    val price: Map<String, Double>, val resources: List<ModAssignment>, val spawns: List<ModSpawn>,
    val waypoint: ModWaypoint?, val clear: Boolean, val clearActive: Boolean, val delete: Boolean, val convert: String?,
    val keepTags: Boolean, val keepFields: Set<String>?, val cancel: Boolean, val multiple: Boolean,
    val set: List<ModAssignment>, val addLogic: List<ModAssignment>, val take: ModTake?, val timer: LogicNode?,
    val exclusive: Boolean, val temporary: String?, val locks: List<ModLock>, val chainGate: LogicNode?,
    val teleport: LogicNode?, val team: LogicNode?, val fire: ModFire?, val title: ActionCaption?, val titleZh: ActionCaption?,
    val rotation: LogicNode?, val height: LogicNode?, val priority: Boolean, val mounts: MountChange? = null,
    val stream: Map<String,Double> = emptyMap(), val scaled: List<ModAssignment> = emptyList(),
    val exchange: ResourceExchange? = null, val control: OrderControl, val invulnerable: Boolean = false, val stop: String? = null,
    val placement: String? = null, val temporaryKeep: Set<String>? = null,
)

/** Field-validation view only. Reuse the conversion-family walk for both declaration formats.
 * The registered simulation definitions and their orderable action lists stay untouched. */
internal fun Map<String, UnitDefinition>.conversionFieldView(): Map<String, UnitDefinition> {
    if (values.none { unit -> unit.modActions?.actions?.values?.any { it.convert != null || it.temporary != null } == true }) return this
    return mapValues { (_, unit) ->
        val links = unit.modActions?.actions?.values?.flatMap { action ->
            listOfNotNull(action.convert, action.temporary).distinct().map {
                CustomActionDefinition(action.name, action.name, it, 1f, null)
            }
        }.orEmpty()
        if (links.isEmpty()) unit else UnitDefinition(unit.id, unit.className, unit.radius, unit.displayRadius,
            unit.totalFrames, unit.imagePath, unit.imageScale, unit.movement, emptySet(),
            customSchema = unit.customSchema, customActions = CustomActionsProfile(unit.customActions?.actions.orEmpty() + links))
    }
}

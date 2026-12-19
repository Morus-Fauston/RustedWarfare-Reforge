package com.rustedwarfare.reforge.testing

import java.math.BigDecimal
import kotlinx.serialization.json.*

/**
 * Domain sample validators and low-level JSON primitive guards extracted from [TraceComparator].
 */
internal object TraceSampleValidators {
    private val submarineLaunchAppearances = setOf("SUBMARINE_MISSILE", "SUBMARINE_TORPEDO")
    private val REQUIRED_UNIT_TASK_KEYS = setOf(
        "kind", "actionId", "target", "targetUnitId", "atStep",
        "buildingTypeId", "buildingNonce", "automaticRepair", "extraWorkRange",
    )
    private val OPEN_UNIT_TASK_KIND_REGEX = Regex("^[A-Z][A-Z0-9_]*$")
    private val TASK_EXTENSION_KEY_REGEX = Regex("^[a-z][A-Za-z0-9_]*$")

    fun upgradeTypes(scenario: JsonObject) = typesLoadedBy(scenario, setOf("turret-upgrades", "turret-construction")) +
        typesLoadedBy(scenario, setOf("economy-upgrades")).filter { it.endsWith("T1") || it.endsWith("T2") } +
        typesLoadedBy(scenario, setOf("author-upgrading-producer"))

    fun hasConstruction(scenario: JsonObject) = scenario.containsKey("maintenanceContract") ||
        typesLoadedBy(scenario, setOf("repair-bay", "mech-engineer")).isNotEmpty() ||
        scenario.arrayAt("actions").any { it.jsonObject.text("kind") == "build" }

    fun typesLoadedBy(scenario: JsonObject, loaders: Set<String>) =
        ScenarioDeclaration.unitReferences(scenario.objectAt("content")).filter { it["loader"]?.jsonPrimitive?.content in loaders }
            .map { it.id("id") }.toSet()

    fun submarineCoexistingAppearances(scenario: JsonObject): Set<String> =
        submarineLaunchAppearances + "STANDARD" +
            (if (typesLoadedBy(scenario, setOf("amphibious-jet")).isNotEmpty()) setOf("AMPHIBIOUS_LIGHTNING") else emptySet()) +
            (if (typesLoadedBy(scenario, setOf("aa-beam-gunship")).isNotEmpty()) setOf("AA_BEAM") else emptySet()) +
            (if (typesLoadedBy(scenario, setOf("bomber")).isNotEmpty()) setOf("BOMBER_BOMB", "BOMBER_DEPTH_CHARGE") else emptySet()) +
            (if (typesLoadedBy(scenario, setOf("nuclear-silo")).isNotEmpty()) setOf("NUCLEAR", "INTERCEPTOR") else emptySet()) +
            (if (typesLoadedBy(scenario, setOf("nautilus")).isNotEmpty()) setOf("SCOUT_PAYLOAD", "INTERCEPTOR") else emptySet())

    fun isSubmarineLaunchAppearance(style: String): Boolean = style in submarineLaunchAppearances

    fun validateConstructionSample(scenario: JsonObject, observation: JsonObject, units: List<JsonObject>, built: List<JsonObject>) {
        val construction = observation.objectAt("construction")
        construction.integer("clock")
        val buildings = construction.arrayAt("buildings").map { it.jsonObject }
        if (buildings.map { it.id("unitId") }.toSet() != built.map { it.id("unitId") }.toSet() || buildings.size != built.size)
            throw Incomplete("construction-identity", "Missing or unexpected constructed result")
        buildings.forEach { element ->
            val building = element.jsonObject
            building.id("unitId"); building.integer("objectId"); building.text("updateKey"); building.number("progress")
        }
        val builderTypes = typesLoadedBy(scenario, setOf("builder", "constructor", "repair-bay", "mech-engineer"))
        val expectedWorkers = units.filter { it.id("typeId") in builderTypes }.map { it.id("unitId") }.toSet()
        val workers = construction.arrayAt("workers").map { it.jsonObject }
        if (workers.size != expectedWorkers.size || workers.map { it.id("unitId") }.toSet() != expectedWorkers)
            throw Incomplete("construction-workers", "Incomplete worker diagnostics")
        workers.forEach { worker ->
            listOf("elapsed", "preparation").forEach { worker.number(it) }
            listOf("retryTime", "singleNodePathCount", "qBeforeDispatch").forEach { worker.integer(it) }
            listOf("working", "previousTargetActive", "movementRequested").forEach { booleanField(worker, it) }
            listOf("logicalRequestX", "logicalRequestY").forEach { field -> worker.required(field).let { if (it != JsonNull) worker.number(field) } }
            listOf("pendingPathNodeCounts", "consumedPathNodeCounts").forEach { field -> worker.arrayAt(field).forEach { value ->
                obj("value" to value).integer("value")
            } }
        }
        val nonces = construction.objectAt("nonces")
        val expectedNonces = built.groupBy { it.id("owner") }.mapValues { (_, declarations) -> declarations.map { it.id("buildingNonce") }.toSet() }
        if (nonces.keys != expectedNonces.keys) throw Incomplete("construction-nonces", "Missing construction nonce owner")
        nonces.forEach { (owner, values) ->
            val ids = values.jsonArray.map { obj("nonce" to it).id("nonce") }
            if (ids.size != ids.distinct().size || ids.toSet() != expectedNonces.getValue(owner))
                throw Incomplete("construction-nonces", "Incomplete or unknown construction nonce")
        }
    }

    fun validateTransportSamples(units: List<JsonObject>, scenario: JsonObject) {
        val nautilusTypes = typesLoadedBy(scenario, setOf("nautilus"))
        val authored = ScenarioDeclaration.transportTypes(scenario)
        val types = typesLoadedBy(scenario, setOf("hovercraft", "dropship")) + nautilusTypes + authored.keys
        if (types.isEmpty()) return
        fun invalid(reason: String): Nothing = throw Incomplete("transport-state", reason)
        fun number(value: JsonElement?, name: String): Double {
            val literal = value as? JsonPrimitive
            val result = literal?.doubleOrNull
            if (literal == null || literal.isString || result == null || !result.isFinite() || !result.toFloat().isFinite())
                invalid("Invalid transport $name")
            return result
        }
        fun id(value: JsonElement?): String {
            val literal = value as? JsonPrimitive
            if (literal == null || !literal.isString || literal.content.isBlank()) invalid("Invalid transport unit reference")
            return literal.content
        }
        val byId = units.associateBy { it.id("unitId") }
        val carried = mutableSetOf<String>()
        for (unit in units) {
            if (!unit.containsKey("carriedBy") || !unit.containsKey("transportExit")) invalid("Missing transport relation fields")
            val state = unit["transport"]
            if (unit.id("typeId") !in types) {
                if (state != null && state != JsonNull) invalid("Transport state on unsupported unit")
            } else {
                val cargo = state as? JsonObject ?: invalid("Missing carrier state")
                if (cargo.keys != setOf("passengerIds", "passengerCount", "occupiedSlots", "capacity", "unloading", "unloadRemaining", "canUnload"))
                    invalid("Incomplete or unapproved carrier fields")
                number(unit["height"], "height")
                val manifest = cargo["passengerIds"] as? JsonArray ?: invalid("Missing manifest")
                val passengers = manifest.map(::id)
                val nautilus = unit.id("typeId") in nautilusTypes
                val settings = authored[unit.id("typeId")]
                val capacity = settings?.integer("capacity") ?: if (nautilus) 3L else 4L
                val unloadTicks = settings?.integer("unloadTicks") ?: 30L
                val slotLimit = if (nautilus) 4L else capacity
                if (passengers.distinct().size != passengers.size || cargo["passengerCount"] != n(passengers.size) || cargo["capacity"] != n(capacity))
                    invalid("Invalid manifest count or capacity")
                val slots = number(cargo["occupiedSlots"], "occupiedSlots")
                if (slots !in 0.0..slotLimit.toDouble() || slots % 1.0 != 0.0 || passengers.isEmpty() && slots != 0.0)
                    invalid("Invalid occupied slots")
                if (nautilus && (slots != passengers.size.toDouble() || unit.id("typeId") != "nautilusSubmarineSurface" && (cargo["unloading"] != b(false) ||
                    cargo["canUnload"] != b(false)))
                    )
                    invalid("Submerged production must retain its single-slot products")
                if (cargo["unloading"] !in setOf(b(true), b(false)) || cargo["canUnload"] !in setOf(b(true), b(false)) ||
                    number(cargo["unloadRemaining"], "unloadRemaining") !in 0.0..unloadTicks.toDouble()) invalid("Invalid unload controls")
                if (cargo["canUnload"] == b(true) && (passengers.isEmpty() || cargo["unloading"] == b(true) || unit["alive"] != b(true)))
                    invalid("Impossible unload eligibility")
                for (passengerId in passengers) {
                    val passenger = byId[passengerId] ?: invalid("Unknown passenger")
                    if (!carried.add(passengerId) || passengerId == unit.id("unitId") || passenger["carriedBy"] != unit["unitId"] ||
                        passenger["ownerPlayerId"] != unit["ownerPlayerId"] || passenger.id("typeId") in types)
                        invalid("Inconsistent passenger relation")
                    if (nautilus && passenger.id("typeId") !in typesLoadedBy(scenario, setOf("hover-tank")))
                        invalid("Unqualified Nautilus product")
                }
            }
            val exit = unit["transportExit"]
            if (exit != JsonNull) {
                val fields = exit as? JsonObject ?: invalid("Invalid exit state")
                if (fields.keys != setOf("previousCarrierId", "remaining") || number(fields["remaining"], "remaining") !in Double.MIN_VALUE..45.0 ||
                    byId[id(fields["previousCarrierId"])]?.id("typeId") !in types)
                    invalid("Invalid exit reference or lifetime")
            }
        }
        for (unit in units) {
            val parent = unit["carriedBy"]
            if (parent != JsonNull) {
                if (id(parent) !in byId || unit.id("unitId") !in carried) invalid("Orphan passenger")
            } else if (unit.id("unitId") in carried) invalid("Missing passenger parent")
        }
    }

    fun validateBallisticSamples(observation: JsonObject, scenario: JsonObject, units: List<JsonObject>) {
        val types = typesLoadedBy(scenario, setOf("battleship"))
        if (types.isEmpty()) return
        val sources = units.filter { it.id("typeId") in types }.map { it.id("unitId") }.toSet()
        fun invalid(reason: String): Nothing = throw Incomplete("ballistic-state", reason)
        fun validate(shot: JsonObject) {
            if ((shot["sourceUnitId"] as? JsonPrimitive)?.content !in sources) return
            val name = shot["sourceWeaponName"] as? JsonPrimitive
            if (name?.isString != true || name.content !in setOf("1", "2", "3", "4", "5")) invalid("Missing or unknown naval source weapon")
            val state = shot["ballistic"]
            if (name.content !in setOf("4", "5")) {
                if (state != null && state != JsonNull) invalid("Unexpected ballistic state on a non-ballistic naval weapon")
                return
            }
            if (state !is JsonObject || state.keys != setOf("speed", "reachedApex", "rawAz")) invalid("Incomplete or unapproved ballistic state fields")
            for (field in listOf("speed", "rawAz")) {
                val value = state[field] as? JsonPrimitive
                val number = value?.doubleOrNull
                if (value == null || value.isString || number == null || !number.isFinite() || !number.toFloat().isFinite() ||
                    field == "speed" && number < 0.0) invalid("Invalid ballistic $field")
            }
            if (state["reachedApex"] !in setOf(b(true), b(false))) invalid("Expected a ballistic apex boolean")
            if (listOf("ground", "missile").any { shot[it] != null && shot[it] != JsonNull })
                invalid("Incompatible ballistic projectile profiles")
        }
        observation.arrayAt("projectiles").forEach { validate(it.jsonObject) }
        observation.arrayAt("projectileEvents").forEach { validate(it.jsonObject.objectAt("projectile")) }
    }

    /** Per-reader index of immutable declarations, independent of observed samples. */
    class UnitProfile(private val scenario: JsonObject) {
        private val cache = mutableMapOf<Set<String>, Set<String>>()
        val hasConstruction = hasConstruction(scenario)
        fun types(loaders: Set<String>) = cache.getOrPut(loaders) { typesLoadedBy(scenario, loaders) }
    }

    fun validateUnitSample(unit: JsonObject, scenario: JsonObject, observer: String? = null, initial: Boolean = false,
        profile: UnitProfile = UnitProfile(scenario)) {
        if ("owner" in unit || "type" in unit || "rawMovementState" in unit) throw Incomplete("reserved-field", "Raw unit contains normalization aliases")
        unit.id("unitId"); unit.id("ownerPlayerId"); unit.id("typeId"); point(unit.objectAt("position"))
        listOf("heading", "speed", "angularVelocity").forEach { unit.number(it) }
        unit.required("moveTarget").let { if (it != JsonNull) point(it.jsonObject) }
        unit.arrayAt("pathPoints").forEach { point(it.jsonObject) }
        val mechLegCount = when (unit.id("typeId")) {
            in profile.types(setOf("mech")) -> 2
            in profile.types(setOf("mech-heavy", "mech-bunker", "mech-engineer")) -> 4
            "nautilusSubmarineSurface", "nautilusSubmarineLand", "robotCrab", "robotCrabWater" -> 6
            else -> null
        }
        if (mechLegCount != null) validateMechPose(unit.objectAt("mechPose"), mechLegCount)
        validateShieldSample(unit, unit.id("typeId") in profile.types(setOf("mech-heavy")) || unit.id("typeId") == "mechBunkerDeployed")
        if (unit.id("typeId") in profile.types(setOf("helicopter", "dropship"))) validateFlightPose(unit)
        val aaBeam = unit.id("typeId") in profile.types(setOf("aa-beam-gunship"))
        if (aaBeam) {
            val boosted = unit.id("typeId") in UnitActionDeclaration.afterburnPairs(scenario).values
            validateRotorlessFlight(unit, 6.0, if (boosted) null else .5, "aa-beam-state")
            validateUnitActions(unit, observer, boosted)
        }
        else if (unit.id("typeId") in profile.types(setOf("bomber"))) {
            validateRotorlessFlight(unit, 3.0, 1.0, "bomber-state")
            if (unit["unitActions"] != null && unit["unitActions"] != JsonNull)
                throw Incomplete("unit-action-state", "Bomber has no unit actions")
        }
        else if (unit.id("typeId") in profile.types(setOf("mech-bunker"))) {
            validateUnitActions(unit, observer)
            if (unit["energy"] != null && unit["energy"] != JsonNull)
                throw Incomplete("unit-action-state", "Bunker cannot expose weapon energy")
        }
        else if (unit.id("typeId") in profile.types(setOf("nautilus"))) {
            val energy = unit["energy"] as? JsonObject ?: throw Incomplete("nautilus-state", "Missing Nautilus energy")
            val current = aaNumber(energy["current"])
            if (energy.keys != setOf("current", "maximum", "recharging") || current !in 0.0..6.0 ||
                aaNumber(energy["maximum"]) != 6.0 || energy["recharging"] !in setOf(b(true), b(false)) ||
                energy["recharging"] == b(true) && current >= 6.0 || energy["recharging"] == b(false) && current < 1.0 ||
                unit["flightPose"] != null && unit["flightPose"] != JsonNull)
                throw Incomplete("nautilus-state", "Invalid Nautilus energy or recharge lock")
            validateUnitActions(unit, observer)
        }
        else if (unit.id("typeId") in profile.types(setOf("scout-bot"))) {
            val energy = unit["energy"] as? JsonObject ?: throw Incomplete("scout-state", "Missing scout energy")
            if (energy.keys != setOf("current", "maximum", "recharging") || aaNumber(energy["maximum"]) != 1.0 ||
                aaNumber(energy["current"]) !in 0.0..1.0 || energy["recharging"] != b(false))
                throw Incomplete("scout-state", "Invalid scout energy")
            validateUnitActions(unit, observer)
        }
        else if (unit.id("typeId") in profile.types(setOf("nuclear-silo"))) {
            if (observer != null && unit.id("ownerPlayerId") != observer && unit["unitActions"] != null && unit["unitActions"] != JsonNull)
                throw Incomplete("nuclear-state", "Enemy stock and queue must remain private")
            if (unit.number("nuclearDoors") !in 0.0..1.0)
                throw Incomplete("nuclear-state", "Invalid door pose")
        }
        else if (unit.id("typeId") in ScenarioDeclaration.blinkTypes(scenario)) validateBlinkState(unit, observer)
        else {
            if (unit["energy"] != null && unit["energy"] != JsonNull)
                throw Incomplete("aa-beam-state", "Weapon energy on an unsupported unit")
            if (unit["unitActions"] != null && unit["unitActions"] != JsonNull)
                throw Incomplete("unit-action-state", "Unit actions on an unsupported unit")
        }
        if (unit.id("typeId") in profile.types(setOf("submarine"))) validateSubmarine(unit, observer, initial)
        else if (unit["submarine"] != null && unit["submarine"] != JsonNull)
            throw Incomplete("submarine-state", "Submarine state on an unsupported unit")
        if (unit.id("typeId") in profile.types(setOf("amphibious-jet"))) validateAmphibious(unit, observer)
        else if (unit["amphibiousJet"] != null && unit["amphibiousJet"] != JsonNull)
            throw Incomplete("amphibious-state", "Amphibious state on an unsupported unit")
        if (unit.id("typeId") in profile.types(setOf("battleship", "water-combat", "submarine"))) validateWaterPose(unit)
        if (unit.id("typeId") in profile.types(setOf("underwater-target"))) {
            val height = unit["height"] as? JsonPrimitive
            if (height == null || height.isString || height.doubleOrNull != -8.0 ||
                listOf("mechPose", "flightPose", "waterPose").any { unit[it] != null && unit[it] != JsonNull })
                throw Incomplete("underwater-target", "Expected the complete fixed-depth target height without another locomotion pose")
        }
        if (profile.hasConstruction) {
            unit.number("constructionProgress")
            unit.required("constructionTargetId").let { if (it != JsonNull) unit.id("constructionTargetId") }
        }
        if (scenario.containsKey("maintenanceContract")) {
            val tasks = unit.arrayAt("tasks").map { it.jsonObject }
            if (tasks.size > 29 || tasks.map { it.id("actionId") }.distinct().size != tasks.size)
                throw Incomplete("maintenance-tasks", "Invalid worker task queue")
            tasks.forEach(::validateUnitTaskSample)
        }
        if (unit.text("movementState") !in setOf("IDLE", "MOVING", "DECELERATING", "BLOCKED")) throw Incomplete("invalid-field", "Unknown movement state")
        if (scenario.containsKey("combatContract") || scenario.containsKey("economyContract")) {
            for (field in listOf("health", "maxHealth")) unit.required(field).let { if (it != JsonNull) unit.number(field) }
            if ((unit["health"] == JsonNull) != (unit["maxHealth"] == JsonNull)) throw Incomplete("invalid-field", "Partial durability sample")
            unit.required("attackTargetId").let { if (it != JsonNull) unit.id("attackTargetId") }
            booleanField(unit, "alive")
            unit.required("pointDefense").let { if (it != JsonNull) {
                val defense = it.jsonObject
                defense.number("energy"); booleanField(defense, "exhausted")
            } }
        }
    }

    fun validateAmphibious(unit: JsonObject, observer: String?) {
        fun invalid(reason: String): Nothing = throw Incomplete("amphibious-state", reason)
        val state = unit["amphibiousJet"] as? JsonObject ?: invalid("Missing native amphibious state")
        if (state.keys != setOf("flyingIntent", "verticalSpeed", "underwater", "surfacePresentation", "movementType",
                "maximumSpeed", "attackRange", "wingFold", "phase", "sinkSpeed", "settled", "canDive"))
            invalid("Incomplete or unapproved amphibious fields")
        fun number(value: JsonElement?, name: String): Double {
            val literal = value as? JsonPrimitive
            val result = literal?.doubleOrNull
            if (literal == null || literal.isString || result == null || !result.isFinite() || !result.toFloat().isFinite())
                invalid("Invalid amphibious $name")
            return result
        }
        val height = number(unit["height"], "height")
        val underwater = height < -1.0
        if (state["underwater"] != b(underwater)) invalid("Underwater category differs from actual height")
        for (key in listOf("surfacePresentation", "settled"))
            if (state[key] !in setOf(b(true), b(false))) invalid("Invalid $key boolean")
        if (number(state["wingFold"], "wingFold") !in 0.0..1.0 ||
            number(state["phase"], "phase") !in 0.0..360.0 || number(state["sinkSpeed"], "sinkSpeed") < 0.0)
            invalid("Invalid amphibious motion state")
        val water = state["movementType"] == s("WATER")
        if (state["movementType"] !in setOf(s("AIR"), s("WATER"))) invalid("Invalid amphibious movement type")
        if (number(state["maximumSpeed"], "maximumSpeed") != (if (underwater) .4 else 1.4) ||
            number(state["attackRange"], "attackRange") != (if (water) 100.0 else 170.0))
            invalid("Speed or range differs from actual physical state")
        if (listOf("flightPose", "waterPose", "submarine").any { unit[it] != null && unit[it] != JsonNull })
            invalid("Incompatible locomotion pose")
        if (observer == null || observer == unit.id("ownerPlayerId")) {
            if (state["flyingIntent"] !in setOf(b(true), b(false)) || state["canDive"] !in setOf(b(true), b(false)))
                invalid("Missing owner intent or dive eligibility")
            if (number(state["verticalSpeed"], "verticalSpeed") !in 0.0..0.6) invalid("Invalid vertical speed")
            if (water != (state["flyingIntent"] == b(false) || height < 0.0)) invalid("Movement differs from height and intent")
            if (state["canDive"] == b(true) && (state["flyingIntent"] != b(true) || unit["alive"] != b(true) || unit.number("constructionProgress") < 1.0))
                invalid("Invalid dive eligibility")
        } else if (listOf("flyingIntent", "verticalSpeed", "canDive").any { state[it] != JsonNull })
            invalid("Enemy amphibious controls must be redacted")
    }

    fun validateAmphibiousProjectiles(sample: JsonObject, scenario: JsonObject, units: List<JsonObject>, player: Boolean = false) {
        val types = typesLoadedBy(scenario, setOf("amphibious-jet"))
        if (types.isEmpty()) return
        fun invalid(reason: String): Nothing = throw Incomplete("amphibious-projectile", reason)
        fun finiteNum(value: JsonElement?): Boolean {
            val literal = value as? JsonPrimitive ?: return false
            return !literal.isString && literal.doubleOrNull?.let { it.isFinite() && it.toFloat().isFinite() } == true
        }
        fun validate(shot: JsonObject) {
            val source = shot["sourceUnitId"]?.jsonPrimitive?.contentOrNull
            val sourceUnit = units.singleOrNull { it["unitId"] == source?.let(::s) }
            val expected = sourceUnit?.id("typeId") in types
            val style = shot["appearance"]
            val line = shot["lightning"]
            if (style != s("AMPHIBIOUS_LIGHTNING")) {
                if (expected || line != null && line != JsonNull) invalid("Invalid native lightning appearance")
                return
            }
            if (sourceUnit != null && !expected) invalid("Lightning on an unsupported source")
            val segment = line as? JsonObject ?: invalid("Missing lightning geometry")
            if (segment.keys != setOf("end", "endHeight")) invalid("Unapproved lightning geometry fields")
            val end = segment["end"] as? JsonObject ?: invalid("Missing lightning endpoint")
            if (end.keys != setOf("x", "y") || !finiteNum(end["x"]) || !finiteNum(end["y"]) || !finiteNum(segment["endHeight"]))
                invalid("Invalid lightning endpoint")
            if (!player && (shot["sourceWeaponName"] !in setOf(s("left"), s("right")) ||
                listOf("ground", "missile", "ballistic", "areaExpansion").any { shot[it] != null && shot[it] != JsonNull }))
                invalid("Invalid lightning launch profile")
        }
        sample.arrayAt("projectiles").forEach { validate(it.jsonObject) }
        sample.arrayAt("projectileEvents").forEach {
            validate(if (player) it.jsonObject else it.jsonObject.objectAt("projectile"))
        }
    }

    private fun aaNumber(value: JsonElement?): Double {
        val literal = value as? JsonPrimitive
        val number = literal?.doubleOrNull
        if (literal == null || literal.isString || number == null || !number.isFinite() || !number.toFloat().isFinite())
            throw Incomplete("aa-beam-state", "Expected finite AA beam number")
        return number
    }

    fun validateBunkerQueue(
        unit: JsonObject,
        actions: List<JsonObject>,
        accepted: Set<String>,
        changes: List<JsonObject>,
        step: Long,
        initial: Boolean,
    ) {
        val pending = if (initial) null else actions.singleOrNull { action ->
            action["kind"] == s("unit-action") && action.id("unitId") == unit.id("unitId") &&
                action.id("actionId") in accepted && action.integer("atStep") <= step &&
                changes.none { it["actionId"] == action["actionId"] && it.integer("completionStepIndex") <= step }
        }
        val state = unit.objectAt("unitActions")
        if (state.number("automaticCooldown") != 0.0) throw Incomplete("bunker-queue", "Bunker has no automatic action timer")
        val name = if (unit.id("typeId") == "mechBunker") "deploy" else "undeploy"
        val entry = state.objectAt("actions").objectAt(name)
        if (entry.integer("cooldownRemaining") != 0L) throw Incomplete("bunker-queue", "Bunker has no action cooldown")
        if (pending == null) {
            if (entry["progress"] != JsonNull || entry["queueIndex"] != JsonNull)
                throw Incomplete("bunker-queue", "Queue without an accepted pending command")
        } else {
            var progress = 0f
            repeat((step - pending.integer("atStep") + 1).toInt()) { progress += if (name == "deploy") .006f else .010f }
            if (entry["queueIndex"] != n(0) || entry.number("progress") != JsonPrimitive(progress).double)
                throw Incomplete("bunker-queue", "Progress differs from accepted command and independent float schedule")
        }
    }

    fun blinkCompletions(scenario: JsonObject, contract: JsonObject): Map<Long, List<JsonObject>> {
        val rows = contract["blinkCompletions"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        if (rows.isEmpty()) return emptyMap()
        val known = ScenarioDeclaration.blinkTypes(scenario)
        val spawns = scenario.arrayAt("units").map { it.jsonObject }.associateBy { it.id("unitId") }
        val commands = scenario.arrayAt("actions").map { it.jsonObject }.associateBy { it.id("actionId") }
        val used = mutableSetOf<String>()
        val stepCount = scenario.objectAt("termination").arrayAt("steps").size
        for (row in rows) {
            if (row.keys != setOf("actionId", "unitId", "completionStepIndex")) throw InputError("Invalid Blink completion")
            val id = row.id("actionId")
            val unitId = row.id("unitId")
            val spawn = spawns[unitId]
            val command = commands[id] ?: throw InputError("Missing Blink command")
            if (!used.add(id) || spawn?.id("type") !in known || command.id("unitId") != unitId ||
                command.id("actor") != spawn?.id("owner") || command["kind"] != s("unit-action") ||
                command["actionName"] !in setOf(s("addBlink"), s("blink")) || command["cancelQueued"] != b(false) ||
                row.integer("completionStepIndex") !in command.integer("atStep") until stepCount.toLong())
                throw InputError("Invalid Blink command or completion boundary")
        }
        return rows.groupBy { it.integer("completionStepIndex") }
    }

    private fun validateBlinkState(unit: JsonObject, observer: String?) {
        fun invalid(): Nothing = throw Incomplete("blink-state", "Invalid or undisclosed Blink action state")
        val value = unit["unitActions"]
        if (observer != null && observer != unit.id("ownerPlayerId")) {
            if (value != null && value != JsonNull) invalid()
            return
        }
        val state = value as? JsonObject ?: invalid()
        val actions = state["actions"] as? JsonObject ?: invalid()
        val names = setOf("addBlink", "blink")
        if (state.keys - "queue" != setOf("actions", "automaticCooldown") || state["automaticCooldown"] != n(0f) ||
            actions.size != 1 || actions.keys.any { it !in names }) invalid()
        val action = actions.values.single() as? JsonObject ?: invalid()
        if (action.keys != setOf("queueIndex", "progress", "cooldownRemaining", "available") ||
            action["available"] !in setOf(b(true), b(false)) ||
            (action["cooldownRemaining"] as? JsonPrimitive)?.intOrNull?.let { it < 0 } != false) invalid()
        val queue = state["queue"]?.jsonArray.orEmpty()
        if (queue.isEmpty()) {
            if (action["queueIndex"] != JsonNull || action["progress"] != JsonNull) invalid()
        } else {
            val item = queue.singleOrNull() as? JsonObject ?: invalid()
            val name = actions.keys.single()
            if (item.keys - "target" != setOf("name", "progress") || item["name"] != s(name) ||
                action["queueIndex"] != n(0) || item["progress"] != action["progress"] ||
                aaNumber(item["progress"]) !in 0.0..<1.0 || action["available"] != b(false)) invalid()
            if (name == "blink") point(item["target"] as? JsonObject ?: invalid())
            else if (item["target"] != null && item["target"] != JsonNull) invalid()
        }
    }

    fun validateUnitActions(unit: JsonObject, observer: String?, boosted: Boolean = false) {
        fun invalid(reason: String): Nothing = throw Incomplete("unit-action-state", reason)
        val raw = unit["unitActions"]
        if (observer != null && unit.id("ownerPlayerId") != observer) {
            if (raw != null && raw != JsonNull) invalid("Enemy action state must remain private")
            return
        }
        val state = raw as? JsonObject ?: invalid("Missing owner custom action state")
        val mother = unit.id("typeId") in setOf("nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand")
        val queueFields = if (mother) setOf("queue", "stockpile") else emptySet()
        if (state.keys != setOf("actions", "automaticCooldown") + queueFields ||
            aaNumber(state["automaticCooldown"]) !in 0.0..60.0)
            invalid("Invalid automatic action cooldown")
        val actions = state["actions"] as? JsonObject ?: invalid("Missing action entries")
        val names = if (boosted) setOf("afterBurn", "cancelBurn") else when (unit.id("typeId")) {
            "mechBunker" -> setOf("deploy")
            "mechBunkerDeployed" -> setOf("undeploy")
            "nautilusSubmarine" -> setOf("surface", "buildAntiNuke")
            "nautilusSubmarineSurface" -> setOf("dive", "launchScoutBot", "buildAntiNuke")
            "nautilusSubmarineLand" -> setOf("launchScoutBot", "buildAntiNuke")
            "robotCrab", "robotCrabWater" -> emptySet()
            else -> setOf("afterBurn")
        }
        if (actions.keys != names) invalid("Missing or unapproved player action")
        val queued = if (mother) state.arrayAt("queue").map { rawItem ->
            val item = rawItem as? JsonObject ?: invalid("Invalid paid queue item")
            if (aaNumber(item["progress"]) !in 0.0..<1.0) invalid("Invalid paid progress")
            when (item["name"]) {
                s("launchScoutBot") -> {
                    if (item.keys != setOf("name", "progress", "target")) invalid("Invalid scout launch queue")
                    point(item.objectAt("target"))
                }
                s("buildAntiNuke") -> if (item.keys - "target" != setOf("name", "progress") ||
                    item["target"]?.let { it != JsonNull } == true) invalid("Invalid interceptor production queue")
                else -> invalid("Unknown paid queue item")
            }
            item
        } else emptyList()
        val ammunition = queued.filter { it["name"] == s("buildAntiNuke") }
        val scouts = queued.filter { it["name"] == s("launchScoutBot") }
        val stockpile = if (mother) state.integer("stockpile") else 0L
        if (stockpile !in 0L..4L || stockpile + ammunition.size > 4 || scouts.size > 1)
            invalid("Invalid stockpile or paid queue limit")
        for ((name, items) in listOf("buildAntiNuke" to ammunition, "launchScoutBot" to scouts)) {
            val entry = actions[name] as? JsonObject ?: continue
            val first = items.firstOrNull()
            if (first == null && entry["queueIndex"] != JsonNull ||
                first != null && (entry["progress"] != first["progress"] || entry["queueIndex"] == JsonNull))
                invalid("Paid queue does not match its first action entry")
        }
        val indexes = mutableListOf<Long>()
        for ((name, rawAction) in actions) {
            val action = rawAction as? JsonObject ?: invalid("Invalid action entry")
            if (action.keys != setOf("queueIndex", "progress", "cooldownRemaining", "available")) invalid("Invalid action fields")
            val cooldown = action["cooldownRemaining"] as? JsonPrimitive ?: invalid("Missing cooldown")
            val remaining = cooldown.longOrNull
            val maximumCooldown = when (name) { "launchScoutBot" -> 29999L; "afterBurn" -> 25000L; else -> 0L }
            if (cooldown.isString || remaining == null || remaining !in 0L..maximumCooldown)
                invalid("Invalid matching action cooldown")
            val index = action["queueIndex"]
            if (index == JsonNull) {
                if (action["progress"] != JsonNull) invalid("Unqueued action has progress")
            } else {
                val literal = index as? JsonPrimitive ?: invalid("Invalid queue index")
                val number = literal.longOrNull
                val maximumIndex = if (mother) queued.size.toLong() else 1L
                if (literal.isString || number == null || number !in 0L..maximumIndex || aaNumber(action["progress"]) !in 0.0..<1.0)
                    invalid("Invalid queued progress")
                indexes += number
            }
            val available = unit["alive"] == b(true) && unit.number("constructionProgress") >= 1.0 &&
                (unit["carriedBy"] == null || unit["carriedBy"] == JsonNull) && remaining == 0L &&
                (if (name == "buildAntiNuke") stockpile + ammunition.size < 4 else index == JsonNull)
            if (name in setOf("dive", "buildAntiNuke")) {
                if (action["available"] !in setOf(b(false), b(available))) invalid("Invalid conditional action availability")
            } else if (action["available"] != b(available)) invalid("Action availability differs from its public state")
        }
        if (indexes.size != indexes.toSet().size || !mother && indexes.sorted() != indexes.indices.map { it.toLong() })
            invalid("Invalid first queue indexes")
    }

    fun validateRotorlessFlight(unit: JsonObject, maximum: Double, shotCost: Double?, category: String) {
        fun invalid(reason: String): Nothing = throw Incomplete(category, reason)
        val energy = unit["energy"] as? JsonObject ?: invalid("Missing weapon energy")
        val current = aaNumber(energy["current"])
        if (energy.keys != setOf("current", "maximum", "recharging") || aaNumber(energy["maximum"]) != maximum ||
            current !in 0.0..maximum || energy["recharging"] !in setOf(b(true), b(false)) ||
            shotCost != null && (energy["recharging"] == b(true) && current >= maximum ||
                energy["recharging"] == b(false) && current < shotCost))
            invalid("Invalid weapon energy or recharge lock")
        val pose = unit["flightPose"] as? JsonObject ?: invalid("Missing rotorless flight pose")
        if (pose.keys != setOf("velocity", "height", "heightPhase", "rotorPhase", "rotorHeading", "rotorHeightOffset", "fall"))
            invalid("Incomplete rotorless flight pose")
        val velocity = pose["velocity"] as? JsonObject ?: invalid("Missing flight velocity")
        if (velocity.keys != setOf("x", "y")) invalid("Invalid flight velocity")
        velocity.values.forEach(::aaNumber)
        for (key in listOf("height", "heightPhase", "rotorPhase", "rotorHeading", "rotorHeightOffset")) aaNumber(pose[key])
        if (aaNumber(unit["height"]) != aaNumber(pose["height"]) || aaNumber(pose["rotorHeightOffset"]) != 0.0)
            invalid("Physical height or rotorless pose differs")
        val fall = pose["fall"] as? JsonObject ?: invalid("Missing AA fall state")
        if (fall.keys != setOf("speed", "landed", "landedInWater", "settled") || aaNumber(fall["speed"]) < 0.0 ||
            listOf("landed", "landedInWater", "settled").any { fall[it] !in setOf(b(true), b(false)) } ||
            fall["landed"] == b(false) && (fall["landedInWater"] == b(true) || fall["settled"] == b(true)) ||
            unit["alive"] == b(true) && (fall["landed"] != b(false) || aaNumber(fall["speed"]) != 0.0))
            invalid("Invalid rotorless fall state")
    }

    fun validateAaBeamProjectiles(sample: JsonObject, scenario: JsonObject, units: List<JsonObject>, player: Boolean = false) {
        val types = typesLoadedBy(scenario, setOf("aa-beam-gunship"))
        if (types.isEmpty()) return
        fun invalid(reason: String): Nothing = throw Incomplete("aa-beam-projectile", reason)
        val pairs = UnitActionDeclaration.afterburnPairs(scenario)
        fun validate(shot: JsonObject, active: Boolean) {
            val beam = shot["beam"]
            val visibleSource = (beam as? JsonObject)?.get("visibleSourceUnitId")
            val resource = (beam as? JsonObject)?.get("resourceUnitType")
            if (visibleSource != null && (!player || !active || resource == null ||
                    visibleSource !is JsonPrimitive || !visibleSource.isString))
                invalid("Unexpected active beam source")
            if (player && active && shot["sourceUnitId"] != null) invalid("Unexpected active projectile source")
            val source = (shot["sourceUnitId"] as? JsonPrimitive)?.takeUnless { it == JsonNull }
                ?: visibleSource
            val unit = units.singleOrNull { it["unitId"] == source }
            val sourceType = unit?.id("typeId")
            val normalForm = pairs.entries.firstOrNull { sourceType == it.key || sourceType == it.value }?.key
            val expected = unit?.id("typeId") in types
            if (shot["appearance"] != s("AA_BEAM")) {
                if (expected || beam != null && beam != JsonNull) invalid("Missing or invalid beam appearance")
                return
            }
            if (unit != null && !expected) invalid("AA beam on an unsupported source")
            if (player && !active && unit != null && shot["sourceWeaponName"] != s("1"))
                invalid("Invalid visible AA beam launch mount")
            val segment = beam as? JsonObject ?: invalid("Missing beam geometry")
            if (segment.keys - setOf("resourceUnitType", "visibleSourceUnitId") != setOf("end", "endHeight", "textureOffset"))
                invalid("Unapproved beam geometry fields")
            val expectedResource = normalForm?.takeUnless { it == "aaBeamGunship" }?.let(::s)
            if (resource != expectedResource && (player || unit != null) ||
                resource != null && (resource !in pairs.keys.map(::s) || source == null))
                invalid("Beam resource must identify the published source's normal form")
            val end = segment["end"] as? JsonObject ?: invalid("Missing beam endpoint")
            if (end.keys != setOf("x", "y")) invalid("Invalid beam endpoint")
            end.values.forEach(::aaNumber); aaNumber(segment["endHeight"])
            val offset = aaNumber(segment["textureOffset"])
            if (offset < 0.0 || listOf("ground", "missile", "ballistic", "areaExpansion", "lightning").any {
                    shot[it] != null && shot[it] != JsonNull }) invalid("Invalid AA beam launch profile")
            if (!player && (shot["sourceWeaponName"] != s("1") || aaNumber(shot["remainingLife"]) !in 0.0..15.0 ||
                offset.toFloat() != aaNumber(shot["age"]).toFloat() * 2f)) invalid("Invalid beam lifetime or texture age")
        }
        sample.arrayAt("projectiles").forEach { validate(it.jsonObject, active = true) }
        sample.arrayAt("projectileEvents").forEach {
            val event = it.jsonObject
            val shot = if (player) event else event.objectAt("projectile")
            validate(shot, active = false)
            if (shot["appearance"] == s("AA_BEAM") && event["kind"] !in setOf("born", "rearmed", "impact", "expired", "target-ended").map(::s))
                invalid("Unknown beam lifecycle event")
        }
    }

    fun validateSubmarine(unit: JsonObject, observer: String?, initial: Boolean) {
        fun invalid(reason: String): Nothing = throw Incomplete("submarine-state", reason)
        val state = unit["submarine"] as? JsonObject ?: invalid("Missing native submarine state")
        if (state.keys != setOf("surfaceIntent", "verticalSpeed", "underwater", "surfacePresentation", "maximumSpeed", "attackRange"))
            invalid("Incomplete or unapproved submarine fields")
        fun number(value: JsonElement?, name: String): Double {
            val literal = value as? JsonPrimitive
            val result = literal?.doubleOrNull
            if (literal == null || literal.isString || result == null || !result.isFinite() || !result.toFloat().isFinite())
                invalid("Invalid submarine $name")
            return result
        }
        val height = number(unit["height"], "height")
        val underwater = height < -1.0
        if (state["underwater"] != b(underwater) || state["surfacePresentation"] !in setOf(b(true), b(false)))
            invalid("Invalid submarine depth category or presentation")
        // Explicit initial depth does not run the first presentation update; corpses retain their death presentation.
        if (!initial && unit["alive"] == b(true) && state["surfacePresentation"] != b(!underwater))
            invalid("Submarine presentation differs from its live physical depth")
        if (number(state["maximumSpeed"], "maximumSpeed") != (if (underwater) .45 else .8) ||
            number(state["attackRange"], "attackRange") != (if (underwater) 180.0 else 250.0))
            invalid("Submarine speed or range differs from actual depth")
        if (observer == null || observer == unit.id("ownerPlayerId")) {
            if (state["surfaceIntent"] !in setOf(b(true), b(false))) invalid("Missing owner submarine intent")
            val speed = number(state["verticalSpeed"], "verticalSpeed")
            // n(Float) writes the shortest round-trip decimal (0.08), not its expanded binary64 conversion.
            if (speed !in 0.0..0.08) invalid("Invalid submarine vertical speed")
        } else if (state["surfaceIntent"] != JsonNull || state["verticalSpeed"] != JsonNull)
            invalid("Enemy submarine control state must be redacted")
    }

    fun validateSubmarineProjectiles(observation: JsonObject, scenario: JsonObject, units: List<JsonObject>) {
        val types = typesLoadedBy(scenario, setOf("submarine"))
        if (types.isEmpty()) return
        val sources = units.filter { it.id("typeId") in types }.map { it.id("unitId") }.toSet()
        fun invalid(reason: String): Nothing = throw Incomplete("submarine-projectile", reason)
        fun validate(shot: JsonObject) {
            val source = (shot["sourceUnitId"] as? JsonPrimitive)?.content
            val appearance = shot["appearance"] as? JsonPrimitive
            if (appearance?.isString != true || appearance.content !in submarineCoexistingAppearances(scenario))
                invalid("Missing or unknown launch appearance")
            if (source !in sources) {
                if (appearance.content in submarineLaunchAppearances) invalid("Submarine launch appearance on an unsupported source")
                return
            }
            // The existing native single-weapon channel exports null, unlike authored named-weapon channels.
            if (shot["sourceWeaponName"] != JsonNull || appearance.content !in submarineLaunchAppearances) invalid("Invalid native submarine launch identity")
            if (listOf("ground", "missile").any { shot[it] != null && shot[it] != JsonNull }) invalid("Incompatible submarine projectile profile")
            val ballistic = shot["ballistic"]
            if (appearance.content == "SUBMARINE_TORPEDO") {
                if (ballistic != null && ballistic != JsonNull) invalid("Underwater torpedo cannot be ballistic")
            } else {
                val state = ballistic as? JsonObject ?: invalid("Missing surface missile ballistic state")
                if (state.keys != setOf("speed", "reachedApex", "rawAz") || state["reachedApex"] !in setOf(b(true), b(false)))
                    invalid("Incomplete surface missile ballistic state")
                for (field in listOf("speed", "rawAz")) {
                    val value = state[field] as? JsonPrimitive
                    val number = value?.doubleOrNull
                    if (value == null || value.isString || number == null || !number.isFinite() || !number.toFloat().isFinite() ||
                        field == "speed" && number < 0.0) invalid("Invalid surface missile $field")
                }
            }
        }
        observation.arrayAt("projectiles").forEach { validate(it.jsonObject) }
        observation.arrayAt("projectileEvents").forEach { validate(it.jsonObject.objectAt("projectile")) }
    }

    private fun validateShieldSample(unit: JsonObject, required: Boolean) {
        fun invalid(reason: String): Nothing = throw Incomplete("shield-state", reason)
        val value = unit["shield"]
        if (!required && (value == null || value == JsonNull)) return
        val shield = value as? JsonObject ?: invalid("Missing visible shield state")
        if (shield.keys != setOf("current", "maximum", "displayDamage"))
            invalid("Incomplete or unapproved shield fields")
        val numbers = listOf("current", "maximum", "displayDamage").associateWith { key ->
            val literal = shield[key] as? JsonPrimitive
            val number = literal?.doubleOrNull
            if (literal == null || literal.isString || number == null || !number.isFinite() ||
                !number.toFloat().isFinite() || number < 0.0) invalid("Invalid shield $key")
            number
        }
        if (numbers.getValue("maximum").toFloat() <= 0f ||
            numbers.getValue("current") > numbers.getValue("maximum")) invalid("Invalid shield capacity or amount")
    }

    private fun validateWaterPose(unit: JsonObject) {
        fun invalid(reason: String): Nothing = throw Incomplete("water-pose", reason)
        val pose = unit["waterPose"] as? JsonObject ?: invalid("Missing ordinary water-body pose")
        if (pose.keys != setOf("reversing", "sinkSpeed", "settled")) invalid("Incomplete or unapproved water-body fields")
        for (key in listOf("reversing", "settled"))
            if (pose[key] !in setOf(b(false), b(true))) invalid("Expected water-body $key boolean")
        for ((name, value) in listOf("height" to unit["height"], "sinkSpeed" to pose["sinkSpeed"])) {
            val literal = value as? JsonPrimitive
            val number = literal?.doubleOrNull
            if (literal == null || literal.isString || number == null || !number.isFinite() ||
                !number.toFloat().isFinite() || name == "sinkSpeed" && number < 0.0) invalid("Invalid water-body $name")
        }
        if (listOf("mechPose", "flightPose").any { unit[it] != null && unit[it] != JsonNull })
            invalid("Incompatible water-body locomotion poses")
    }

    private fun validateFlightPose(unit: JsonObject) {
        val pose = unit["flightPose"] as? JsonObject ?: throw Incomplete("flight-pose", "Missing flight pose")
        if (pose.keys != setOf("velocity", "height", "heightPhase", "rotorPhase", "rotorHeading", "rotorHeightOffset"))
            throw Incomplete("flight-pose", "Incomplete or unapproved flight pose fields")
        val velocity = pose.objectAt("velocity")
        if (velocity.keys != setOf("x", "y")) throw Incomplete("flight-pose", "Invalid flight velocity fields")
        point(velocity)
        for (field in listOf("height", "heightPhase", "rotorPhase", "rotorHeading", "rotorHeightOffset")) pose.number(field)
        if (unit.number("height") != pose.number("height"))
            throw Incomplete("flight-pose", "Flight pose and physical unit height differ")
    }

    fun validateMechPose(pose: JsonObject, expectedLegCount: Int) {
        if (pose.keys != setOf("forwardHeading", "angularVelocity", "reversing", "legs"))
            throw Incomplete("mech-pose", "Incomplete or unapproved mech pose fields")
        pose.number("forwardHeading"); pose.number("angularVelocity"); booleanField(pose, "reversing")
        val legs = pose.arrayAt("legs")
        if (legs.size != expectedLegCount) throw Incomplete("mech-pose", "The declared finite mech requires $expectedLegCount legs")
        legs.forEachIndexed { index, value ->
            val leg = value.jsonObject
            if (leg.keys != setOf("index", "anchor", "foot", "height", "heading", "phase") ||
                leg.integer("index") != index.toLong())
                throw Incomplete("mech-pose", "Incomplete or incorrectly indexed mech leg")
            for (field in listOf("anchor", "foot")) {
                val vector = leg.objectAt(field)
                if (vector.keys != setOf("x", "y")) throw Incomplete("mech-pose", "Invalid mech leg vector fields")
                point(vector)
            }
            leg.number("height"); leg.number("heading")
            if (leg.text("phase") !in setOf("PLANTED", "WARMING_UP", "LIFTING", "SWINGING", "LOWERING"))
                throw Incomplete("mech-pose", "Unknown mech leg phase")
        }
    }

    fun validateUnitTaskSample(task: JsonObject) {
        if (!task.keys.containsAll(REQUIRED_UNIT_TASK_KEYS)) {
            throw Incomplete("maintenance-tasks", "Missing or invalid task fields")
        }
        val kindPrim = task["kind"] as? JsonPrimitive
        val kind = if (kindPrim != null && kindPrim.isString) kindPrim.content else ""
        if (!OPEN_UNIT_TASK_KIND_REGEX.matches(kind)) {
            throw Incomplete("maintenance-tasks", "Missing or invalid task fields")
        }
        for (extKey in task.keys - REQUIRED_UNIT_TASK_KEYS) {
            if (!TASK_EXTENSION_KEY_REGEX.matches(extKey)) {
                throw Incomplete("maintenance-tasks", "Invalid task extension field: $extKey")
            }
            finite(task.getValue(extKey))
        }
        task.id("actionId")
        booleanField(task, "automaticRepair")
        if (task.number("extraWorkRange") != 0.0 ||
            task.required("automaticRepair").jsonPrimitive.boolean && kind != "CONSTRUCT"
        ) {
            throw Incomplete("maintenance-tasks", "Invalid automatic repair task")
        }
        task.required("target").let {
            if (it != JsonNull) {
                val pt = it as? JsonObject ?: throw Incomplete("maintenance-tasks", "Invalid task target")
                if (pt.keys != setOf("x", "y")) throw Incomplete("maintenance-tasks", "Invalid task target")
                point(pt)
            }
        }
        task.required("atStep").let { if (it != JsonNull) task.integer("atStep") }
        listOf("targetUnitId", "buildingTypeId", "buildingNonce").forEach { field ->
            task.required(field).let { if (it != JsonNull) task.id(field) }
        }
    }

    fun booleanField(value: JsonObject, field: String) {
        if (value.required(field) !in setOf(b(true), b(false))) throw Incomplete("invalid-field", "Expected boolean $field")
    }

    fun validateUpgradeItems(queues: JsonObject, host: Boolean) {
        queues.values.forEach { queue -> queue.jsonArray.forEach { element ->
            val item = element.jsonObject
            item.id("actionKey"); item.id("targetTypeId"); item.number("progress")
            if (host) { item.integer("cost"); item.number("rate") }
        } }
    }

    fun point(value: JsonObject) { value.number("x"); value.number("y") }

    fun event(value: JsonObject) { value.text("kind"); value.required("unitId").let { if (it != JsonNull) value.id("unitId") } }

    fun actionResult(value: JsonObject) {
        value.id("actionId")
        when (value.text("status")) {
            "accepted" -> {
                value.required("queuedForStep").let { if (it != JsonNull) value.integer("queuedForStep") }
                value.arrayAt("events").forEach { event(it.jsonObject) }
            }
            "rejected" -> {
                value.objectAt("error").text("code")
                value.objectAt("error").text("message")
            }
            else -> throw Incomplete("invalid-field", "Unknown action result status")
        }
    }

    fun finite(value: JsonElement) {
        when (value) {
            is JsonObject -> value.values.forEach(::finite)
            is JsonArray -> value.forEach(::finite)
            is JsonPrimitive -> if (!value.isString && value != JsonNull && value.booleanOrNull == null) decimal(value)
        }
    }

    fun decimal(value: JsonElement): BigDecimal {
        val primitive = value as? JsonPrimitive ?: throw InputError("Expected finite JSON number")
        if (primitive.isString || primitive.doubleOrNull?.isFinite() != true) throw InputError("Expected finite JSON number")
        return primitive.content.toBigDecimalOrNull() ?: throw InputError("Expected finite JSON number")
    }
}

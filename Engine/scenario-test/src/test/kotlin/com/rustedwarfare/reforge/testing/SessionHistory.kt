package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

internal class SessionHistory(private val policy: JsonObject) {
    private val owner = policy["ownerPlayerId"] ?: s("p1")
    private val ledger = SessionLedger(policy, owner)
    private val noActions = policy["noActionIntents"]?.jsonArray.orEmpty().toSet()
    private val dead = mutableMapOf<String, JsonObject>()
    private var units = emptyMap<String, JsonObject>()
    private var call: HistoryCall? = null
    private val history = HistoryMechanisms(policy, owner)
    private val shots = SessionProjectiles(policy)
    private val production = policy["productionSession"]?.let { ProductionStages(it.jsonPrimitive.content) }

    init {
        check(policy.keys.all { it in setOf("initialBalance", "spend", "noActionIntents", "projectileBirthsRequired",
            "mechLegs", "ownerPlayerId", "initialOwnedTypes", "finalUnits", "unitsAfterIntents", "minimumBirths",
            "productionOrder", "completedUpgradeTypes", "initialIncome", "producedIncome", "transportStages",
            "unitActionStages", "bunkerStages", "reclaimRefunds", "nautilusTerrain", "nuclearHistory",
            "spiderMixedModules", "productionSession") }) { "Unknown history obligation" }
    }

    fun action(intent: JsonObject, row: JsonObject, before: JsonObject) {
        check(call == null && intent.required("intentId") !in noActions)
        call = HistoryCall(intent, row)
        ledger.order(intent, row, before)
        history.action(row)
        production?.action(intent.id("intentId"), row)
    }

    fun observe(phase: String, sample: JsonObject, intent: String?, before: JsonObject?) {
        if (phase == "after-action") requireNotNull(call).checkCall(requireNotNull(before), sample)
        val step = phase == "step"
        if (step) call?.step(sample)
        val prior = units
        units = sample.objects("units").associateBy { it.id("unitId") }
        check(units.size == sample.arrayAt("units").size)
        if (phase == "initial") check(units.values.filter { it["ownerPlayerId"] == owner }.map { it.id("typeId") }.sorted() ==
            policy.arrayAt("initialOwnedTypes").map { it.jsonPrimitive.content }.sorted())
        for ((id, u) in units) {
            if (u["alive"] == b(false)) dead[id] = u
            pose(u)
        }
        ledger.observe(sample, units, step)
        shots.observe(sample, units, prior)
        production?.observe(intent, units.values, sample)
        history.observe(phase, sample, units)
    }

    private fun pose(unit: JsonObject) = with(TraceSampleValidators) {
        val type = unit.id("typeId")
        val observer = owner.jsonPrimitive.content
        val legs = policy["mechLegs"]?.jsonObject?.get(type)
        if (legs == null) check("mechPose" !in unit) else validateMechPose(unit.objectAt("mechPose"), legs.jsonPrimitive.int)
        check((unit["carriedBy"] ?: JsonNull) == JsonNull)
        val mother = type in setOf("nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand")
        val carrier = type == "dropship" || type == "hovercraft" || mother
        if (carrier && unit["ownerPlayerId"] == owner) {
            val cargo = unit.objectAt("transport")
            val ids = cargo.arrayAt("passengerIds")
            check(cargo.keys == setOf("passengerIds", "passengerCount", "occupiedSlots", "capacity",
                "unloading", "unloadRemaining", "canUnload"))
            check(ids.distinct().size == ids.size && ids.none { it.jsonPrimitive.content in units })
            check(cargo.integer("passengerCount") == ids.size.toLong() && cargo.integer("capacity") == if (mother) 3L else 4L)
            val slots = cargo.integer("occupiedSlots")
            check(slots in 0..4 && (ids.isNotEmpty() || slots == 0L) && cargo.number("unloadRemaining") in 0.0..30.0)
            booleanField(cargo, "unloading")
            booleanField(cargo, "canUnload")
            unit.number("height")
            val unloading = cargo["unloading"] == b(true)
            val allowed = cargo["canUnload"] == b(true)
            if (allowed) check(ids.isNotEmpty() && !unloading && unit["alive"] == b(true))
            if (mother) check(slots == ids.size.toLong() && (type == "nautilusSubmarineSurface" || !allowed && !unloading))
        } else check((unit["transport"] ?: JsonNull) == JsonNull)
        (unit["transportExit"] as? JsonObject)?.let {
            check(unit["ownerPlayerId"] == owner && it.size == 2 && it.id("previousCarrierId").isNotBlank() &&
                it.number("remaining") > 0 && it.number("remaining") <= 45)
        }
        if (type == "amphibiousJet") validateAmphibious(unit, observer) else check((unit["amphibiousJet"] ?: JsonNull) == JsonNull)
        if (type == "attackSubmarine") validateSubmarine(unit, observer, initial = true) else check((unit["submarine"] ?: JsonNull) == JsonNull)
        when (type) {
            "aaBeamGunship", "aaBeamGunship_afterburn" -> {
                val boosted = type.endsWith("_afterburn")
                validateRotorlessFlight(unit, 6.0, if (boosted) null else .5, "history-aa")
                validateUnitActions(unit, observer, boosted)
            }
            "bomber" -> {
                validateRotorlessFlight(unit, 3.0, 1.0, "history-bomber")
                check((unit["unitActions"] ?: JsonNull) == JsonNull)
            }
            "nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand",
            "mechBunker", "mechBunkerDeployed", "robotCrab", "robotCrabWater" -> {
                if (mother) SessionControls.energy(unit, 6.0)
                else if (type.startsWith("robotCrab")) SessionControls.energy(unit, 1.0)
                else check((unit["energy"] ?: JsonNull) == JsonNull)
                validateUnitActions(unit, observer)
            }
            "modularSpider" -> SessionControls.spider(unit, owner)
            "nukeLauncherC", "antiNukeLauncherC" -> Unit
            else -> check((unit["unitActions"] ?: JsonNull) == JsonNull && (unit["energy"] ?: JsonNull) == JsonNull)
        }
    }

    fun boundary(id: String) {
        check((call == null) == (s(id) in noActions)) { "Missing action for $id" }
        call?.finish()
        call = null
        ledger.endIntent()
        production?.end(id, units.values)
        policy["unitsAfterIntents"]?.jsonObject?.objects(id)?.let { verifyUnits(it) }
        for (name in listOf("bunkerStages", "unitActionStages", "transportStages")) {
            val rule = policy.objects(name).singleOrNull { it["intentId"] == s(id) } ?: continue
            val type = rule["typeId"] ?: s("hovercraft")
            val selected = units.values.single { unit ->
                unit["ownerPlayerId"] == owner && when (name) {
                    "bunkerStages" -> unit.id("typeId") in setOf("mechBunker", "mechBunkerDeployed")
                    "unitActionStages" -> unit.id("typeId") in setOf("aaBeamGunship", "aaBeamGunship_afterburn")
                    else -> unit["typeId"] == type
                }
            }
            check(selected["typeId"] == type)
            if (name == "transportStages") {
                selected.objectAt("transport").expect(JsonObject(rule.filterKeys { it in setOf("passengerCount", "unloading") }))
                val x = selected.objectAt("position").number("x")
                if ("minimumX" in rule) check(x >= rule.number("minimumX"))
                if ("maximumX" in rule) check(x <= rule.number("maximumX"))
            }
            if (name == "unitActionStages") {
                val action = selected.valueAt("unitActions.actions.afterBurn").jsonObject
                check((action.number("cooldownRemaining") > 0) == (rule["cooldown"] == s("active")))
                action.expect(obj("queueIndex" to JsonNull, "available" to b(rule["cooldown"] == s("ready"))))
            }
        }
    }

    private fun verifyUnits(rules: List<JsonObject>) {
        for (rule in rules) {
            val fields = rule.objectAt("fields")
            check(fields.isNotEmpty() && fields.values.all { it is JsonPrimitive })
            fun matches(unit: JsonObject) = if ("unitId" in rule) unit["unitId"] == rule["unitId"] else
                unit["ownerPlayerId"] == rule["ownerPlayerId"] && unit["typeId"] == rule["typeId"]
            val current = units.values.filter(::matches)
            val choices = if (current.isEmpty() && fields["alive"] == b(false)) dead.values.filter(::matches) else current
            check(choices.size == 1) { "Missing or ambiguous $rule" }
            choices.single().expect(fields)
        }
    }

    fun finish() {
        ledger.finish()
        verifyUnits(policy.objects("finalUnits"))
        history.finish()
        shots.finish()
        production?.finish()
    }
}

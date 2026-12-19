package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

internal fun JsonElement.same(other: JsonElement?): Boolean = when {
    this is JsonPrimitive && other is JsonPrimitive && !isString && !other.isString && doubleOrNull != null ->
        double.isFinite() && double == other.doubleOrNull
    this is JsonObject && other is JsonObject -> keys == other.keys && all { (k, v) -> v.same(other[k]) }
    this is JsonArray && other is JsonArray -> size == other.size && indices.all { get(it).same(other[it]) }
    else -> this == other
}

internal fun JsonObject.expect(fields: JsonObject) {
    for ((key, value) in fields) check(value.same(this[key])) { "$key expected $value, got ${this[key]}" }
}

internal fun JsonObject.valueAt(path: String): JsonElement {
    val parts = path.split('.')
    var current: JsonElement = this
    var start = 0
    if (parts.first() == "weapons") {
        current = objects("weapons").single { it["unitId"] == s(parts[1]) && it["weaponName"] == s(parts[2]) }
        start = 3
    }
    for (key in parts.drop(start)) {
        current = when (current) {
            is JsonArray -> if (parts.first() == "projectiles") {
                if (key.isNotEmpty() && key.all { it in '0'..'9' }) {
                    val index = key.toInt()
                    require(key == index.toString()) { "Noncanonical projectile index: $key" }
                    current[index]
                } else current.single { it.jsonObject["token"] == s(key) }
            } else current.single { it.jsonObject["unitId"] == s(key) || it.jsonObject["factoryId"] == s(key) }
            else -> current.jsonObject.required(key)
        }
    }
    return current
}

/** One fixed call. Tail checks start on the exact scheduled tick. */
internal class IntentChecks(val intent: JsonObject, private val rule: JsonObject) {
    private val owner = intent["actor"] ?: s("p1")
    private val unitId = rule.id("unitId")
    private val tail = rule["tail"]?.jsonObject
    private val steps = intent["waitSteps"]?.jsonPrimitive?.int ?: 0
    private var seen = 0
    private val stable = mutableMapOf<String, JsonElement>()
    private val births = rule.objects("weaponBirths").associateWith { 0L }.toMutableMap()
    private var creations = 0
    private var originalUnits = emptySet<JsonElement>()
    private var pending: JsonObject? = null
    private lateinit var command: JsonObject

    init {
        if (tail != null) {
            require(tail.integer("samples") in 1..steps && tail.arrayAt("assertions").isNotEmpty())
        }
        require(births.size == rule.objects("weaponBirths").size)
        if ("weaponBirths" in rule) require(births.isNotEmpty())
        for (birth in births.keys) {
            require(birth.keys == setOf("unitId", "weaponName", "targetUnitId", "minimumOccurrences"))
            birth.id("unitId")
            birth.id("weaponName")
            birth.id("targetUnitId")
            require(birth.integer("minimumOccurrences") > 0)
        }
    }

    private fun validate(sample: JsonObject, previous: JsonObject) {
        sample.valueAt("units.$unitId").jsonObject.expect(rule["unitIdentity"]?.jsonObject ?: obj("ownerPlayerId" to owner))
        if (intent.text("kind") == "attack") {
            val id = intent.id("targetUnitId")
            val before = previous.valueAt("units.$id").jsonObject
            val target = sample.valueAt("units.$id").jsonObject
            check(command["targetUnitId"] == s(id) && target.required("ownerPlayerId") != owner && target.number("health") > 0)
            target.expect(rule["targetIdentity"]?.jsonObject ?: obj("typeId" to before.required("typeId"),
                "ownerPlayerId" to before.required("ownerPlayerId")))
        }
    }

    fun call(before: JsonObject, action: JsonObject, after: JsonObject) {
        check(!::command.isInitialized) { "Multiple actions for one intent" }
        command = action
        action.expect(obj("type" to rule.required("actionType"), "unitId" to s(unitId), "actorPlayerId" to owner))
        check(action.objectAt("result").required("accepted") == rule.required("accepted"))
        rule["actionFields"]?.let { action.expect(it.jsonObject) }
        if (rule["targetFromIntent"] == b(true)) check(intent.objectAt("position").same(action["target"]))
        validate(before, before)
        validate(after, before)
        originalUnits = before.objects("units").map { it.required("unitId") }.toSet()
        check(rule.arrayAt("assertions").isNotEmpty())
        for (assertion in rule.objects("assertions")) {
            val path = assertion.text("path")
            val value = after.valueAt(path)
            if (path == "units.$unitId.moveTarget" && intent.text("kind") == "move" &&
                rule["accepted"] == b(true) && value == JsonNull) {
                val unit = after.valueAt("units.$unitId").jsonObject
                if (unit.objects("tasks").isNotEmpty()) {
                    unit.objects("tasks").single().expect(obj("kind" to s("move"), "target" to action.required("target")))
                    check(unit.arrayAt("pathPoints").isEmpty() && unit["position"] == before.valueAt("units.$unitId.position"))
                    check(action.objectAt("result").arrayAt("events").isEmpty())
                    pending = unit
                    continue
                }
            }
            assertField(assertion, value, before)
        }
    }

    private fun assertField(rule: JsonObject, value: JsonElement, prior: JsonObject?) {
        val expected = when (rule.text("operator")) {
            "equalsActionTarget" -> command.objectAt("target")
            "equals" -> rule.required("value")
            "deltaEquals" -> {
                val base = requireNotNull(prior).valueAt(rule.text("path")).jsonPrimitive.double
                check(value.jsonPrimitive.double - base == rule.number("value"))
                return
            }
            else -> error("Invalid postcondition $rule")
        }
        check(expected.same(value)) { "$rule got $value" }
    }

    private fun route(sample: JsonObject, unit: JsonObject) {
        val current = sample.valueAt("units.$unitId").jsonObject
        current.expect(obj("ownerPlayerId" to owner, "typeId" to unit.required("typeId")))
        val events = sample.objects("events").filter { it["unitId"] == s(unitId) }.map { it.text("kind") }
            .filter { it in setOf("movement-started", "movement-cancelled", "path-unreachable") }.sorted()
        if (events.isEmpty()) {
            check(current["moveTarget"] == JsonNull && current.arrayAt("pathPoints").isEmpty() && current["tasks"] == unit["tasks"])
            return
        }
        check(events == if (intent["pathUnreachable"] == b(true)) listOf("movement-cancelled", "path-unreachable")
            else listOf("movement-started"))
        rule.objects("assertions").filter { it["path"] == s("units.$unitId.moveTarget") }.forEach {
            assertField(it, current.required("moveTarget"), null)
        }
        pending = null
    }

    fun step(sample: JsonObject) {
        if (!::command.isInitialized) return
        pending?.let { route(sample, it) }
        seen++
        if (tail != null && seen > steps - tail.integer("samples")) {
            for (assertion in tail.objects("assertions")) {
                val path = assertion.text("path")
                val actual = sample.valueAt(path)
                check(when (assertion.text("operator")) {
                    "equals" -> actual.same(assertion.required("value"))
                    "stable" -> actual.same(stable.getOrPut(path) { actual })
                    "lessThan" -> !actual.jsonPrimitive.isString && actual.jsonPrimitive.double.let {
                        it.isFinite() && it < assertion.number("value")
                    }
                    else -> false
                }) { "Tail $assertion got $actual" }
            }
        }
        if (births.isNotEmpty()) for (e in sample.objects("projectileEvents").filter { it["kind"] == s("born") }) {
            val count = e.integer("occurrences")
            check(count > 0)
            for ((identity, total) in births) if (identity["unitId"] == e["sourceUnitId"] &&
                identity["weaponName"] == e["sourceWeaponName"] && identity["targetUnitId"] == e["targetUnitId"]) {
                births[identity] = total + count
            }
        }
        rule["created"]?.jsonObject?.let { expected ->
            for (event in sample.objects("events").filter { it["kind"] == expected["event"] }) {
                check(event.required("unitId") !in originalUnits)
                val unit = sample.valueAt("units." + event.id("unitId")).jsonObject
                unit.expect(JsonObject(expected - "event" + ("ownerPlayerId" to owner)))
                creations++
            }
        }
    }

    fun finish() {
        check(::command.isInitialized && pending == null) { "Missing action or move outcome: $intent" }
        if ("created" in rule) check(creations == 1)
        for ((key, count) in births) check(count >= key.integer("minimumOccurrences")) { "Missing births $key" }
        check(seen == steps) { "Expected $steps steps after action, got $seen" }
    }
}

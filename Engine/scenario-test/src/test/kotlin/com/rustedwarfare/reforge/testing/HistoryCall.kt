package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

internal class HistoryCall(private val intent: JsonObject, private val action: JsonObject) {
    private val id = action.id("unitId")
    private val actor = intent["actor"] ?: s("p1")
    private val kind = intent.text("kind")
    private var pending: JsonObject? = null
    private val nearest = intent["pathNearest"]?.jsonObject
    private var heading: Double? = null
    private var stoppedTail = false

    fun checkCall(left: JsonObject, right: JsonObject) {
        check(action.objectAt("result")["accepted"] == b(true))
        val type = when (kind) {
            "amphibious-flight" -> "AmphibiousFlightAction"
            "submarine-depth" -> "SubmarineDepthAction"
            "unit-action" -> "UnitAction"
            "repair", "reclaim" -> kind.replaceFirstChar { it.uppercase() } + "UnitAction"
            else -> kind.replaceFirstChar { it.uppercase() } + "Action"
        }
        action.expect(obj("actorPlayerId" to actor, "type" to s(type)))
        action.expect(JsonObject(intent.filterKeys { it in setOf("unitId", "upgradeId", "targetUnitId",
            "direction", "unloading", "flying", "surface", "actionName") }))
        val old = left.valueAt("units.$id").jsonObject
        val new = right.objects("units").singleOrNull { it["unitId"] == s(id) }
        if (new == null) {
            check(kind == "load" && intent["direction"] == s("INTO"))
            check(s(id) in right.valueAt("units." + action.id("targetUnitId") + ".transport.passengerIds").jsonArray)
        }
        for (u in listOfNotNull(old, new)) check(u["alive"] == b(true) && (kind == "select" || u["ownerPlayerId"] == actor))
        if (kind in setOf("build", "move")) check(intent.objectAt("position").same(action["target"]))
        when (kind) {
            "build" -> check(action["buildingTypeId"] == intent.required("typeId"))
            "produce" -> {
                val start = left.valueAt("factoryQueues.$id.items").jsonArray
                val end = right.valueAt("factoryQueues.$id.items").jsonArray
                check(end.size == start.size + 1 && end.dropLast(1) == start && end.last().jsonObject["typeId"] == intent.required("typeId"))
            }
            "move" -> {
                val unit = requireNotNull(new)
                if (unit["moveTarget"] == JsonNull && unit.objects("tasks").isNotEmpty()) {
                    unit.objects("tasks").single().expect(obj("kind" to s("move"), "target" to action.objectAt("target")))
                    check(unit.arrayAt("pathPoints").isEmpty() && unit["position"] == old["position"])
                    check(action.objectAt("result").arrayAt("events").isEmpty())
                    pending = unit
                } else verifyRoute(unit, action.objectAt("result").objects("events")
                    .filter { it["unitId"] == s(id) }.map { it.text("kind") })
            }
            "repair", "reclaim", "attack" -> target(left)
            "submarine-depth", "amphibious-flight" -> switch(old, requireNotNull(new))
            "unit-action" -> queue(old, requireNotNull(new))
            "load", "unload", "stop", "select", "upgrade" -> Unit
            else -> error("Unknown history intention $kind")
        }
    }

    private fun queue(old: JsonObject, new: JsonObject) {
        val name = action.id("actionName")
        val cancel = intent["cancelQueued"] ?: b(false)
        check(action.required("cancelQueued") == cancel)
        val first = old.objectAt("unitActions")
        val last = new.objectAt("unitActions")
        if (old["typeId"] == s("modularSpider") || name in setOf("buildNuke", "buildAntiNuke", "launchNuke")) {
            check((intent["target"] ?: JsonNull).same(action["target"] ?: JsonNull))
            if (old["typeId"] == s("modularSpider")) SessionControls.slotCall(old, new, action)
            else check(old - "unitActions" == new - "unitActions") { "Silo command changed physical state" }
            return
        }
        val actions = first.objectAt("actions")
        val after = last.objectAt("actions")
        check(cancel == b(false) && old - "unitActions" == new - "unitActions" && actions - name == after - name)
        check(first["automaticCooldown"] == last["automaticCooldown"])
        val original = actions.objectAt(name)
        original.expect(obj("available" to b(true), "queueIndex" to JsonNull))
        after.objectAt(name).expect(obj("available" to b(false), "progress" to n(0),
            "queueIndex" to n(actions.values.count { it.jsonObject["queueIndex"] != JsonNull }),
            "cooldownRemaining" to original.required("cooldownRemaining")))
    }

    private fun target(sample: JsonObject) {
        val target = sample.valueAt("units." + action.id("targetUnitId")).jsonObject
        check(target["alive"] == b(true))
        val point = target.objectAt("position")
        if (kind == "attack") {
            check(target["ownerPlayerId"] != actor)
            (intent["targetGroundPosition"] ?: intent["position"])?.let { check(it.same(point)) }
        } else {
            check((target["carriedBy"] ?: JsonNull) == JsonNull && target["unitId"] != s(id))
            if (kind == "reclaim") check(target["ownerPlayerId"] == actor)
            intent["position"]?.jsonObject?.let {
                val radius = mapOf("c_tank" to 11, "mechGun" to 11, "builder" to 12).getValue(target.id("typeId"))
                check(kotlin.math.hypot(point.number("x") - it.number("x"), point.number("y") - it.number("y")) <= radius)
            }
        }
    }

    private fun switch(old: JsonObject, new: JsonObject) {
        val jet = kind == "amphibious-flight"
        val key = if (jet) "amphibiousJet" else "submarine"
        val field = if (jet) "flying" else "surface"
        val wanted = intent.required(field)
        val previous = old.objectAt(key)
        val current = new.objectAt(key)
        check(previous["${field}Intent"] != wanted && current["${field}Intent"] == wanted)
        val mutable = if (jet) setOf("flyingIntent", "movementType", "attackRange", "canDive") else setOf("surfaceIntent")
        check(previous - mutable == current - mutable && previous.keys == current.keys)
        for (f in listOf("position", "height", "moveTarget", "tasks")) check(old.required(f) == new.required(f))
        if (jet) {
            val water = wanted == b(false) || old.number("height") < 0
            current.expect(obj("movementType" to s(if (water) "WATER" else "AIR"), "attackRange" to n(if (water) 100 else 170)))
        }
    }

    private fun verifyRoute(unit: JsonObject, events: List<String>) {
        if (intent["pathUnreachable"] == b(true)) {
            check(unit["moveTarget"] == JsonNull && unit.arrayAt("tasks").isEmpty() && unit.arrayAt("pathPoints").isEmpty())
            check(events.sorted() == listOf("movement-cancelled", "path-unreachable"))
        } else {
            val stop = nearest?.objectAt("stoppedAt") ?: action.objectAt("target")
            check(stop.same(unit["moveTarget"]) && (nearest == null || !stop.same(action["target"])))
        }
    }

    fun step(sample: JsonObject) {
        if (pending == null && nearest == null) return
        val unit = sample.valueAt("units.$id").jsonObject
        val events = sample.objects("events").filter { it["unitId"] == s(id) }.map { it.text("kind") }
        pending?.let {
            unit.expect(obj("typeId" to it.required("typeId"), "ownerPlayerId" to actor))
            val lifecycle = events.filter { e -> e in setOf("movement-started", "movement-cancelled", "path-unreachable") }
            if (lifecycle.isEmpty()) {
                check(unit["moveTarget"] == JsonNull && unit.arrayAt("pathPoints").isEmpty() && unit["tasks"] == it["tasks"])
                return
            }
            if (intent["pathUnreachable"] != b(true)) check(lifecycle == listOf("movement-started"))
            verifyRoute(unit, lifecycle)
            pending = null
        }
        if (nearest == null) return
        if ("movement-nearest-reached" in events) {
            check(heading == null && events.count { it == "movement-nearest-reached" } == 1 && events.count { it == "movement-arrived" } == 1)
            heading = unit.number("heading")
            check(JsonObject(nearest + mapOf("originalTarget" to action.required("target"),
                "stepIndex" to sample.required("stepIndex"), "group" to b(false))).same(unit["moveArrival"]))
        } else if (heading != null) {
            check("movement-arrived" !in events && unit.number("heading") == heading)
            stoppedTail = true
        }
        if (heading != null) unit.expect(obj("position" to nearest.objectAt("stoppedAt"), "moveTarget" to JsonNull,
            "tasks" to array(emptyList()), "pathPoints" to array(emptyList()), "speed" to n(0),
            "angularVelocity" to n(0), "movementState" to s("idle")))
    }

    fun finish() = check(pending == null && (nearest == null || stoppedTail)) { "Missing move outcome $intent" }
}

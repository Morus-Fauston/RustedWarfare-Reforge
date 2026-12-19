package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

internal object SessionPolicy {
    private val sizes = setOf("frameWidth", "frameHeight", "totalFrames", "pixelWidth", "pixelHeight")
    private val carriers = setOf("hovercraft", "dropship", "nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand")

    fun validate(plan: JsonObject, contract: JsonObject) {
        val intents = plan.objects("intents").associateBy { it.id("intentId") }
        check(intents.isNotEmpty() && intents.size == plan.arrayAt("intents").size)
        check(contract.objects("rules").map { it.id("intentId") } == intents.keys.toList())
        if ("resourcePacks" in plan || "resourceImages" in contract) images(contract.objectAt("resourceImages"))
        if ("resourceSounds" in contract) sounds(contract.objectAt("resourceSounds"))
        if ("history" in contract) history(contract.objectAt("history"), intents) else {
            for (rule in contract.objects("rules")) {
                rule.id("actionType")
                rule.id("unitId")
                TraceSampleValidators.booleanField(rule, "accepted")
                check(rule.arrayAt("assertions").isNotEmpty())
                for (assertion in rule.objects("assertions")) {
                    assertion.text("path")
                    check(assertion.text("operator") in setOf("equals", "deltaEquals", "equalsActionTarget"))
                    if (assertion["operator"] != s("equalsActionTarget")) assertion.required("value")
                }
                if ("unitIdentity" in rule) rule.objectAt("unitIdentity").id("ownerPlayerId")
                if ("targetIdentity" in rule) check(rule.objectAt("targetIdentity").isNotEmpty())
                if ("tail" in rule) {
                    val tail = rule.objectAt("tail")
                    val steps = intents.getValue(rule.id("intentId")).integer("waitSteps")
                    check(tail.integer("samples") in 1..steps && tail.arrayAt("assertions").isNotEmpty())
                }
                if ("weaponBirths" in rule) {
                    val births = rule.objects("weaponBirths")
                    check(births.isNotEmpty() && births.distinctBy { it - "minimumOccurrences" }.size == births.size)
                }
            }
        }
    }

    private fun images(rule: JsonObject) {
        check(rule.keys == setOf("packOrder", "resources"))
        val order = rule.arrayAt("packOrder")
        check(order.distinct().size == order.size && order.lastOrNull() == s("reforge:base"))
        check(order.all { it.jsonPrimitive.isString && it.jsonPrimitive.content.isNotBlank() })
        val resources = rule.objectAt("resources")
        check(resources.isNotEmpty()) { "Empty image obligations" }
        for ((id, value) in resources) {
            val image = value.jsonObject
            check(id.isNotBlank() && image.keys == sizes + setOf("providerId", "bound"))
            check(image.required("providerId") in order && sizes.all { image.integer(it) > 0 })
            TraceSampleValidators.booleanField(image, "bound")
        }
    }

    private fun sounds(rule: JsonObject) {
        val event = rule.text("eventId")
        check(rule.integer("minimumRequests") in 1..600)
        if ("events" !in rule) {
            check(rule.keys == setOf("eventId", "resourceId", "providerId", "minimumRequests"))
            rule.text("resourceId")
            rule.text("providerId")
            return
        }
        check(rule.keys == setOf("eventId", "events", "minimumRequests") && event in rule.objectAt("events"))
        for ((id, raw) in rule.objectAt("events")) {
            val table = raw.jsonObject
            check(id.isNotBlank() && table.keys == setOf("providerId", "totalWeight", "candidates"))
            table.text("providerId")
            check(table.integer("totalWeight") > 0)
            for (candidate in table.objects("candidates")) {
                check(candidate.keys == setOf("sound", "weight", "providerId"))
                candidate.text("sound")
                candidate.text("providerId")
                check(candidate.integer("weight") in 1..Int.MAX_VALUE)
            }
        }
    }

    private fun history(rule: JsonObject, intents: Map<String, JsonObject>) {
        for (name in listOf("noActionIntents", "initialOwnedTypes", "productionOrder", "completedUpgradeTypes")) {
            if (name !in rule) continue
            val types = rule.arrayAt(name)
            check(types.all { it.jsonPrimitive.isString && it.jsonPrimitive.content.isNotEmpty() })
            if (name == "noActionIntents") check(types.distinct() == types &&
                types.all { intents[it.jsonPrimitive.content]?.get("kind") == s("select") })
        }
        if ("unitsAfterIntents" in rule) for ((id, rows) in rule.objectAt("unitsAfterIntents"))
            check(id in intents && rows.jsonArray.isNotEmpty())
        if ("projectileBirthsRequired" in rule) TraceSampleValidators.booleanField(rule, "projectileBirthsRequired")
        for (name in listOf("nuclearHistory", "spiderMixedModules")) if (name in rule) check(rule[name] == b(true))
        if ("mechLegs" in rule) {
            val counts = rule.objectAt("mechLegs")
            check(counts.keys.all { counts.integer(it) > 0 })
        }
        for (entry in rule.objects("minimumBirths")) {
            check(entry.keys == setOf("ownerPlayerId", "typeId", "weaponNames", "targetUnitId") &&
                entry.arrayAt("weaponNames").isNotEmpty())
        }
        val produced = rule.objects("producedIncome")
        check(produced.distinctBy { it.id("typeId") }.size == produced.size)
        for (entry in produced + listOfNotNull(rule["initialIncome"]?.jsonObject)) {
            val fields = setOf("typeId", "period", "credits")
            if (entry in produced) check(entry.keys == fields) else {
                check(entry.keys == fields + "unitId")
                entry.id("unitId")
            }
            entry.id("typeId")
            check(entry.integer("period") > 0 && entry.number("credits") > 0)
        }
        for (name in listOf("spend", "reclaimRefunds", "bunkerStages", "transportStages", "unitActionStages")) {
            val rows = rule.objects(name)
            check(rows.distinctBy { it.id("intentId") }.size == rows.size) { "Duplicate $name" }
            for (row in rows) {
                val intent = requireNotNull(intents[row.id("intentId")]) { "Unknown $name intent" }
                when (name) {
                    "spend" -> {
                        check(row.keys == setOf("intentId", "at", "amount") && row.number("amount") > 0)
                        check(row.text("at") in setOf("action", "first-step", "construction-created"))
                        if (row["at"] == s("construction-created")) check(intent["kind"] == s("build"))
                    }
                    "reclaimRefunds" -> {
                        check(row.keys == setOf("intentId", "typeId", "price") && row.integer("price") >= 0)
                        check(intent["kind"] == s("reclaim"))
                    }
                    "bunkerStages" -> check(row.keys == setOf("intentId", "typeId") &&
                        row.text("typeId") in setOf("mechBunker", "mechBunkerDeployed"))
                    "unitActionStages" -> check(row.keys == setOf("intentId", "typeId", "cooldown") &&
                        row.text("typeId") in setOf("aaBeamGunship", "aaBeamGunship_afterburn") &&
                        row.text("cooldown") in setOf("active", "ready"))
                    "transportStages" -> {
                        check(row.keys.all { it in setOf("intentId", "typeId", "passengerCount", "unloading", "minimumX", "maximumX") })
                        check("typeId" !in row || row.id("typeId") in carriers)
                        check(row.integer("passengerCount") >= 0)
                        TraceSampleValidators.booleanField(row, "unloading")
                        val min = if ("minimumX" in row) row.number("minimumX") else Double.NEGATIVE_INFINITY
                        if ("maximumX" in row) check(row.number("maximumX") >= min)
                    }
                }
            }
        }
    }
}

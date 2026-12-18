package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

/** Monetary obligations are paid at the contract boundary, including fractional native refunds. */
internal class SessionLedger(private val policy: JsonObject, private val owner: JsonElement) {
    private var credits = policy.number("initialBalance")
    private val income = policy["initialIncome"]?.jsonObject
    private val types = policy.objects("producedIncome").associateBy { it.id("typeId") }
    private val producers = mutableMapOf<String, Pair<String, Long>>()
    private val charges = policy.objects("spend").associateBy { it.id("intentId") }.toMutableMap()
    private val refunds = policy.objects("reclaimRefunds").associateBy { it.id("intentId") }.toMutableMap()
    private val pendingRefund = mutableMapOf<String, Double>()
    private val refunded = mutableSetOf<String>()
    private var site: Pair<JsonObject, Double>? = null
    private val sites = mutableSetOf<String>()
    private val seen = mutableSetOf<String>()
    private var debit = 0.0
    private val completed = mapOf("unit-produced" to "productionOrder", "upgrade-completed" to "completedUpgradeTypes")
    private val progress = completed.values.associateWith { mutableSetOf<String>() }

    init {
        check(charges.size == policy.objects("spend").size && refunds.size == policy.objects("reclaimRefunds").size)
    }

    fun order(intent: JsonObject, row: JsonObject, before: JsonObject) {
        val id = intent.id("intentId")
        refunds.remove(id)?.let {
            val target = row.id("targetUnitId")
            check(intent.text("kind") == "reclaim" && target !in refunded && target !in pendingRefund)
            before.valueAt("units.$target").jsonObject.expect(obj("typeId" to it.required("typeId"), "ownerPlayerId" to owner))
            pendingRefund[target] = it.number("price") * 0.8f.toDouble()
        }
        charges.remove(id)?.let {
            val amount = it.number("amount")
            check(amount >= 0)
            when (it.text("at")) {
                "action" -> credits += if (intent["cancelQueued"] == b(true)) amount else -amount
                "first-step" -> debit += amount
                "construction-created" -> {
                    check(site == null && intent["kind"] == s("build"))
                    site = intent to amount
                }
                else -> error("Unknown payment $it")
            }
        }
    }

    private fun event(e: JsonObject, units: Map<String, JsonObject>, events: List<JsonObject>) {
        val kind = e.text("kind")
        val id = e["unitId"]?.jsonPrimitive?.contentOrNull ?: return
        val unit = units[id]
        when (kind) {
            "building-reclaimed" -> {
                check(unit == null && events.none { it["kind"] == s("unit-died") && it["unitId"] == s(id) })
                credits += checkNotNull(pendingRefund.remove(id))
                check(refunded.add(id))
            }
            "attachment-slot-emptied" -> if (policy["spiderMixedModules"] == b(true)) credits += 350.0
            "construction-created" -> {
                check(id !in sites)
                val (intent, price) = site ?: return
                if (unit != null && unit["typeId"] == intent["typeId"] && unit["ownerPlayerId"] == owner &&
                    intent.required("position").same(unit["position"])) {
                    check(id !in seen && sites.add(id))
                    credits -= price
                    site = null
                }
            }
            in completed -> {
                val field = completed.getValue(kind)
                if (field !in policy) return
                if (requireNotNull(unit)["ownerPlayerId"] != owner) return
                val ids = progress.getValue(field)
                check(policy.arrayAt(field).getOrNull(ids.size) == unit.required("typeId") && ids.add(id)) {
                    "Unexpected $field completion $id"
                }
            }
        }
    }

    fun observe(sample: JsonObject, units: Map<String, JsonObject>, step: Boolean) {
        val tick = sample.integer("stepIndex")
        if (income != null) {
            val source = units.getValue(income.id("unitId"))
            source.expect(obj("typeId" to income.required("typeId"), "ownerPlayerId" to owner,
                "alive" to b(true), "constructionProgress" to n(1)))
        }
        if (step) {
            credits -= debit
            debit = 0.0
            if (income != null && (tick + 1) % income.integer("period") == 0L) credits += income.number("credits")
            val events = sample.objects("events")
            for (e in events) event(e, units, events)
            for ((id, value) in producers) {
                val unit = units.getValue(id)
                if (unit["alive"] == b(true) && unit.number("constructionProgress") == 1.0 &&
                    (unit["carriedBy"] ?: JsonNull) == JsonNull) {
                    val profile = types.getValue(value.first)
                    val elapsed = (value.second + 1) % profile.integer("period")
                    if (elapsed == 0L) credits += profile.number("credits")
                    producers[id] = value.first to elapsed
                }
            }
            if (types.isNotEmpty()) for (e in events.filter { it["kind"] == s("unit-produced") }) {
                val id = e.id("unitId")
                val unit = units.getValue(id)
                val type = unit.id("typeId")
                if (type in types && unit["ownerPlayerId"] == owner) check(producers.put(id, type to 0L) == null)
            }
        }
        for ((id, source) in producers) units.getValue(id).expect(obj("typeId" to s(source.first), "ownerPlayerId" to owner))
        if (types.isNotEmpty()) check(units.none { (id, u) ->
            u["ownerPlayerId"] == owner && u.id("typeId") in types && id !in producers
        })
        val fractional = income != null || types.isNotEmpty()
        val expected = if (fractional) kotlin.math.truncate(credits) else credits
        check(sample.number("balance") == expected && (!fractional || sample.number("credits") == credits)) {
            "Ledger at $tick expected $expected ($credits), got ${sample["balance"]} (${sample["credits"]})"
        }
        seen.addAll(units.keys)
    }

    fun endIntent() = check(site == null) { "Build lacks its new site" }

    fun finish() {
        check(charges.isEmpty() && refunds.isEmpty() && pendingRefund.isEmpty() && debit == 0.0 && site == null)
        check(producers.values.map { it.first }.toSet() == types.keys)
        for ((key, ids) in progress) if (key in policy) check(ids.size == policy.arrayAt(key).size) { "Missing $key" }
    }
}

package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

internal object SessionControls {
    private val slots = (1..6).map { "selectSlot$it" }.toSet() + "selectSlotBuild"
    private val paid = setOf("buildGun", "buildSmallLaser", "buildAntiair", "buildLightning", "buildArtillery",
        "buildFabricator", "buildShieldGen", "buildSpeed", "upgradeT2", "upgradeFlak", "buildLaserdefense",
        "buildAntinuke", "buildBlink", "buildAntiNuke")
    private val names = slots + paid + setOf("reclaim", "blink", "cancel", "blinkQueued", "isEnabled", "isDisabled")

    fun energy(unit: JsonObject, maximum: Double) {
        val energy = unit.objectAt("energy")
        val value = energy.number("current")
        check(energy.keys == setOf("current", "maximum", "recharging") && energy.number("maximum") == maximum &&
            value in 0.0..maximum && (unit["flightPose"] ?: JsonNull) == JsonNull)
        TraceSampleValidators.booleanField(energy, "recharging")
        val locked = energy["recharging"] == b(true)
        check(if (maximum == 1.0) !locked else if (locked) value < maximum else value >= 1.0)
    }

    fun spider(unit: JsonObject, owner: JsonElement) {
        if (unit["ownerPlayerId"] != owner || unit["alive"] != b(true)) {
            check((unit["unitActions"] ?: JsonNull) == JsonNull && (unit["attachmentOverview"] ?: JsonNull) == JsonNull)
            return
        }
        val layout = unit.objectAt("attachmentOverview")
        check(layout.keys == setOf("selectedSlot", "slots"))
        val selected = layout.required("selectedSlot")
        check(selected == JsonNull || layout.integer("selectedSlot") in 1..6) { "Invalid selectedSlot $selected" }
        val current = layout.objects("slots").singleOrNull { it["number"] == selected }
        val interceptor = current?.get("typeId") == s("modularSpider_antinuke")
        val state = unit.objectAt("unitActions")
        val queue = state.objects("queue")
        val fields = mutableSetOf("actions", "automaticCooldown")
        if (interceptor) fields.addAll(listOf("stockpile", "queue", "interceptorOnline"))
        if (queue.isNotEmpty()) fields.add("queue")
        check(state.keys == fields && state.number("automaticCooldown") == 0.0)
        val cards = state.objectAt("actions")
        check(cards.keys.containsAll(slots) && names.containsAll(cards.keys))
        for (entry in queue) {
            check(entry.keys == setOf("name", "progress", "target") && entry.number("progress") in 0.0..<1.0)
            if (entry.id("name") in setOf("blink", "blinkQueued")) TraceSampleValidators.point(entry.objectAt("target"))
        }
        if (interceptor) {
            TraceSampleValidators.booleanField(state, "interceptorOnline")
            val toggle = if (state["interceptorOnline"] == b(true)) "isEnabled" else "isDisabled"
            check(state.integer("stockpile") in 0..12 && "buildAntiNuke" in cards)
            check(cards.keys.intersect(setOf("isEnabled", "isDisabled")) == setOf(toggle))
            check(state.integer("stockpile") + queue.count { it["name"] == s("buildAntiNuke") } <= 12)
        }
        for ((name, raw) in cards) {
            val card = raw.jsonObject
            check(card.keys == setOf("queueIndex", "progress", "cooldownRemaining", "available"))
            TraceSampleValidators.booleanField(card, "available")
            check(card.integer("cooldownRemaining") in 0..(if (name == "blink") 30000 else 2000))
            if (card["queueIndex"] != JsonNull) {
                val item = queue[card.integer("queueIndex").toInt()]
                check(item["name"] == s(name) && item["progress"] == card["progress"])
            }
            if (card["progress"] != JsonNull) check(card.number("progress") in 0.0..1.0)
        }
    }

    fun slotCall(old: JsonObject, new: JsonObject, row: JsonObject) {
        val name = row.id("actionName")
        val left = old.objectAt("attachmentOverview")
        val right = new.objectAt("attachmentOverview")
        check(left["slots"] == right["slots"]) { "Slot state changed within call" }
        val before = old.objectAt("unitActions")
        val current = new.objectAt("unitActions")
        val queue = before.objects("queue").toMutableList()
        val after = current.objects("queue")
        val card = before.objectAt("actions").objectAt(name)
        val selection = left["selectedSlot"]
        if (row["cancelQueued"] == b(true)) {
            check(selection != JsonNull && selection == right["selectedSlot"])
            check(queue.removeAt(card.integer("queueIndex").toInt())["name"] == s(name))
            current.objectAt("actions").objectAt(name).expect(obj("queueIndex" to JsonNull, "progress" to JsonNull))
        } else {
            check(card["available"] == b(true))
            if (name in slots) {
                val selected = name.removePrefix("selectSlot").toIntOrNull()?.let(::n) ?: JsonNull
                check(right["selectedSlot"] == selected) { "Requested $selected, got ${right["selectedSlot"]}" }
                check(after.filter { it["name"] == s("blinkQueued") } == queue.filter { it["name"] == s("blinkQueued") })
                return
            }
            check(selection != JsonNull && right["selectedSlot"] == selection)
            if (name == "blink") {
                check(left.objects("slots")[left.integer("selectedSlot").toInt() - 1]["typeId"] == s("modularSpider_blink"))
                val target = JsonObject(row.objectAt("target").mapValues { n(it.value.jsonPrimitive.float.toDouble()) })
                queue.add(queue.takeWhile { it["name"] != s("reclaim") }.size,
                    obj("name" to s(name), "progress" to n(0), "target" to target))
            } else {
                current.objectAt("actions").objectAt(name).expect(obj("queueIndex" to n(queue.size), "available" to b(false), "progress" to n(0)))
                queue.add(obj("name" to s(name), "progress" to n(0), "target" to JsonNull))
            }
        }
        check(array(queue).same(array(after))) { "Expected slot queue $queue, got $after" }
    }
}

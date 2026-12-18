package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*
import kotlin.math.*

internal class SpiderHistory {
    private val expected = listOf(
        "1:attachment-install-started:smallgunturret", "2:attachment-install-started:laserdefense",
        "1:attachment-install-completed:smallgunturret", "2:attachment-install-completed:laserdefense",
        "3:attachment-install-started:blink", "3:attachment-install-completed:blink",
        "1:attachment-slot-emptied:emptySlot", "1:attachment-install-started:gunturret", "1:attachment-install-completed:gunturret",
    )
    private var index = 0
    private var slots = emptyList<JsonObject>()
    private var charge: Long? = null
    private var origin: JsonElement? = null
    private var target: JsonObject? = null
    private var teleported = false
    private var queued = false
    private var cancelled = false

    fun action(row: JsonObject) {
        if (row["actionName"] == s("blink")) target = JsonObject(row.objectAt("target").mapValues {
            n(it.value.jsonPrimitive.float.toDouble())
        })
    }

    fun observe(phase: String, sample: JsonObject, units: Map<String, JsonObject>) {
        val parent = units.getValue("a")
        val current = parent.objectAt("attachmentOverview").objects("slots")
        check(current.map { it.id("unitId") }.toSet().size == 6 && current.size == 6)
        if (slots.isNotEmpty()) check(slots.map { it["unitId"] } == current.map { it["unitId"] })
        slots = current
        val queue = parent.objectAt("unitActions").objects("queue")
        val names = queue.map { it.id("name") }
        if (names == listOf("blinkQueued", "upgradeT2")) queued = true
        if (queued && phase == "after-action" && names == listOf("blinkQueued")) cancelled = true
        if (phase != "step") return
        for (event in sample.objects("events")) {
            val slot = slots.singleOrNull { it["unitId"] == event["unitId"] } ?: continue
            val kind = event.text("kind")
            if (kind in setOf("attachment-install-started", "attachment-install-completed", "attachment-slot-emptied")) {
                val value = "${slot.integer("number")}:$kind:" + slot.id("typeId").removePrefix("modularSpider_")
                check(expected.getOrNull(index++) == value) { "Unexpected slot transition $value" }
            }
        }
        val tick = sample.integer("stepIndex")
        val jump = sample.objects("events").any { it["kind"] == s("teleported") && it["unitId"] == s("a") }
        val item = queue.singleOrNull { it["name"] == s("blinkQueued") }
        if (item != null) {
            if (charge == null) {
                charge = tick
                origin = parent["position"]
                check(item.number("progress") == 0.0 && requireNotNull(target).same(item["target"]))
            }
            check(parent["position"] == origin && !jump && abs(item.number("progress") - (tick - requireNotNull(charge)) / 210.0) < 1e-6)
        }
        if (jump) {
            check(!teleported && item == null && tick - requireNotNull(charge) == 210L)
            val point = requireNotNull(target)
            check(point.same(parent["position"]) && origin != parent["position"])
            val angle = Math.toRadians(parent.number("heading"))
            val offsets = listOf(Triple(-11, 32, 0), Triple(11, 32, 0), Triple(-11, 6, -90), Triple(11, 6, 90),
                Triple(-10, -20, 180), Triple(11, -20, 180))
            for ((slot, offset) in slots.zip(offsets)) {
                val (x, y, rotation) = offset
                val child = units.getValue(slot.id("unitId"))
                val pos = child.objectAt("position")
                check(abs(pos.number("x") - (point.number("x") + sin(angle) * y + cos(angle) * x)) < 1e-6)
                check(abs(pos.number("y") - (point.number("y") - cos(angle) * y + sin(angle) * x)) < 1e-6)
                check(child["height"] == parent["height"] &&
                    abs((child.number("heading") - parent.number("heading") - rotation + 180).mod(360.0) - 180) < 1e-6)
            }
            teleported = true
        }
    }

    fun finish() {
        check(teleported && cancelled && index == expected.size && slots.all { it.number("progress") == 1.0 })
        check(slots.map { it.id("typeId").removePrefix("modularSpider_") } ==
            listOf("gunturret", "laserdefense", "blink", "emptySlot", "emptySlot", "emptySlot"))
    }
}

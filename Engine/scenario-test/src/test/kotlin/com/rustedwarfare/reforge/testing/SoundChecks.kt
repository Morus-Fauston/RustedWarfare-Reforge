package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

internal class SoundChecks(private val contract: JsonObject) {
    private val event = contract.text("eventId")
    private val permitted = mutableSetOf<String>()
    private val paths = mutableSetOf<String>()
    private var frame = -1L
    private var count = 0
    private var backend = false
    private var loaded = false
    private lateinit var resources: JsonObject

    fun accept(kind: String, row: JsonObject) {
        when (kind) {
            "load-ready" -> { check(!loaded); loaded = true }
            "sound-backend-ready" -> { check(!backend && row.text("backend") == "device-free"); backend = true }
            "visual-assets-ready" -> {
                check(!::resources.isInitialized)
                val stack = row.objectAt("soundStack")
                resources = stack.objectAt("resources")
                val tables = stack.objectAt("events")
                if ("events" in contract) {
                    for ((id, fields) in contract.objectAt("events")) {
                        val table = fields.jsonObject
                        tables.objectAt(id).expect(table)
                        val candidates = table.objects("candidates")
                        check(candidates.isNotEmpty() && candidates.sumOf { it.integer("weight") } == table.integer("totalWeight"))
                        for (candidate in candidates) {
                            check(candidate.integer("weight") in 1..Int.MAX_VALUE)
                            val key = candidate.text("sound")
                            resources.objectAt(key)
                            if (id == event) permitted.add(key)
                        }
                    }
                } else {
                    val key = contract.text("resourceId")
                    tables.objectAt(event).expect(obj("sound" to s(key), "providerId" to contract.required("providerId")))
                    resources.objectAt(key)
                    permitted.add(key)
                }
            }
            "sound-play-requested" -> {
                check(backend && loaded && row.text("eventId") == event && row.text("resourceId") in permitted)
                check(row.keys == setOf("sequence", "kind", "generation", "eventId", "resourceId", "path", "sha256",
                    "volume", "pitch", "pan", "step", "serial", "frame", "voice"))
                val sound = resources.objectAt(row.text("resourceId"))
                check(row.text("path") == sound.text("path") && row.text("sha256") == sound.text("sha256"))
                // Core authorized pitch [0.93f, 1.07f] * client presentation jitter [0.95f, 1.05f] -> [0.8835f, 1.1235f]
                check(row.number("volume") > 0 && row.number("volume") <= .3f.toDouble() &&
                    row.number("pitch") in 0.88f.toDouble()..1.13f.toDouble() && row.number("pan") == 0.0)
                check(listOf("step", "serial", "frame", "voice").all { row.integer(it) >= 0 })
                if (row.integer("frame") > frame) { paths.clear(); frame = row.integer("frame") }
                check(row.integer("frame") == frame && paths.add(row.text("path")))
                count++
            }
        }
    }

    fun finish() = check(contract.integer("minimumRequests") in 1..600 && count >= contract.integer("minimumRequests"))
}

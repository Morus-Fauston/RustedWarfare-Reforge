package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

/** Independently decode normalized records. Each negative has its own reader and must fail in the intended category. */
internal class Recompare(input: LoadedScenario, family: String?) {
    private val scenario = input.scenarioDocument
    private val contract = input.contractDocument
    private val baseline = TraceComparator.StreamEvaluator(scenario, contract, live = true)
    private var line = 0
    private val probes = mutableListOf<Probe>()

    private inner class Probe(val name: String, val category: String, val select: (JsonObject) -> Boolean,
        val change: (JsonObject) -> JsonObject) {
        val reader = TraceComparator.StreamEvaluator(scenario, contract, live = true)
        var hit = false
        var rejected = false

        fun accept(row: JsonObject) {
            if (rejected) return
            val sample = row["observation"] as? JsonObject
            val tested = if (!hit && sample != null && select(sample)) {
                hit = true
                JsonObject(row + ("observation" to change(sample)))
            } else row
            reader.accept(tested)
            try {
                reader.checkStream()
            } catch (failure: TraceFailure) {
                check(hit && failure.code == 3 && category in failure.category) { "$name: ${failure.category}" }
                rejected = true
            }
        }
    }

    init {
        when (family) {
            "aa-beam" -> aa()
            "transport", "air-transport" -> transport(family == "air-transport")
            null -> Unit
            else -> error("Unknown recompare family $family")
        }
    }

    fun accept(normal: JsonObject) {
        line++
        val raw = decode(normal)
        check(normal == normalizeRecord(raw, line, if (line > 1) scenario.objectAt("coordinateModel").id("id") else null,
            if (line > 1) scenario.objectAt("timeModel").id("id") else null)) { "Invalid normalized row $line" }
        baseline.accept(raw)
        baseline.checkStream()
        for (probe in probes) probe.accept(raw)
    }

    private fun decode(normal: JsonObject): JsonObject {
        val raw = normal - setOf("source", "layer", "coordinateModel", "timeModel", "angleUnit")
        val view = raw["observation"] as? JsonObject ?: return JsonObject(raw)
        val units = view.objects("units").map { unit ->
            JsonObject(unit - setOf("type", "owner", "rawMovementState") + ("movementState" to unit.required("rawMovementState")))
        }
        return JsonObject(raw + ("observation" to JsonObject(view + ("units" to array(units)))))
    }

    fun finish() {
        baseline.finishLive()
        check(probes.all { it.hit && it.rejected }) { "Uncaught mutations: " + probes.filterNot { it.rejected }.map { it.name } }
    }

    private fun aa() {
        val early: (JsonObject) -> Boolean = { it["stepIndex"] == n(2) }
        val beam: (JsonObject) -> Boolean = { it.arrayAt("projectiles").isNotEmpty() }
        fun corrupt(name: String, select: (JsonObject) -> Boolean, player: Boolean, change: (JsonObject) -> JsonObject) {
            probes += Probe(name, "aa-beam", select) { observation ->
                if (player) {
                    val players = observation.objectAt("players")
                    JsonObject(observation + ("players" to JsonObject(players + ("p1" to change(players.objectAt("p1"))))))
                } else change(observation)
            }
        }
        for (player in listOf(false, true)) {
            fun unit(name: String, change: (JsonObject) -> JsonObject) = corrupt("$player-$name", early, player) { sample ->
                JsonObject(sample + ("units" to array(sample.arrayAt("units").map {
                    if (it.jsonObject["unitId"] == s("aa")) change(it.jsonObject) else it
                })))
            }
            unit("missing-energy") { JsonObject(it - "energy") }
            unit("over-energy") { JsonObject(it + ("energy" to JsonObject(it.objectAt("energy") + ("current" to n(7))))) }
            unit("string-lock") { JsonObject(it + ("energy" to JsonObject(it.objectAt("energy") + ("recharging" to s("false"))))) }
            unit("missing-fall") { JsonObject(it + ("flightPose" to JsonObject(it.objectAt("flightPose") - "fall"))) }
            corrupt("$player-missing-beam", beam, player) { sample ->
                JsonObject(sample + ("projectiles" to array(sample.arrayAt("projectiles").map { JsonObject(it.jsonObject - "beam") })))
            }
            corrupt("$player-invalid-scroll", beam, player) { sample ->
                JsonObject(sample + ("projectiles" to array(sample.arrayAt("projectiles").map {
                    JsonObject(it.jsonObject + ("beam" to JsonObject(it.jsonObject.objectAt("beam") + ("textureOffset" to n(-1)))))
                })))
            }
        }
    }

    private fun transport(air: Boolean) {
        fun corrupt(name: String, id: String, change: (JsonObject) -> JsonObject) {
            val category = if (name.startsWith("flight-")) "flight-pose" else "transport-"
            probes += Probe(name, category, { it["stepIndex"] == n(2) }) { view ->
                val units = view.objects("units").map { if (it["unitId"] == s(id)) change(it) else it }
                JsonObject(view + ("units" to array(units)))
            }
        }
        fun state(name: String, change: (JsonObject) -> JsonObject) = corrupt(name, "craft") {
            JsonObject(it + ("transport" to change(it.objectAt("transport"))))
        }
        if (air) corrupt("flight-missing", "craft") { JsonObject(it - "flightPose") }
        corrupt("missing-state", "craft") { JsonObject(it - "transport") }
        state("unknown-field") { JsonObject(it + ("hostCounter" to n(0))) }
        state("missing-manifest") { JsonObject(it - "passengerIds") }
        state("duplicate-passenger") { JsonObject(it + ("passengerIds" to array(listOf(s("a-passenger"), s("a-passenger"))))) }
        state("false-count") { JsonObject(it + ("passengerCount" to n(0))) }
        state("over-capacity") { JsonObject(it + ("occupiedSlots" to n(5))) }
        state("wrong-capacity") { JsonObject(it + ("capacity" to n(5))) }
        state("bad-clock") { JsonObject(it + ("unloadRemaining" to n(31))) }
        state("string-intent") { JsonObject(it + ("unloading" to s("true"))) }
        corrupt("missing-parent", "a-passenger") { JsonObject(it - "carriedBy") }
        corrupt("orphan-passenger", "a-passenger") { JsonObject(it + ("carriedBy" to JsonNull)) }
        corrupt("wrong-parent", "a-passenger") { JsonObject(it + ("carriedBy" to s("missing"))) }
        corrupt("foreign-passenger", "a-passenger") { JsonObject(it + ("ownerPlayerId" to s("p2"))) }
        corrupt("invalid-exit", "a-passenger") { JsonObject(it + ("transportExit" to obj("previousCarrierId" to s("craft"), "remaining" to n(46)))) }
    }
}

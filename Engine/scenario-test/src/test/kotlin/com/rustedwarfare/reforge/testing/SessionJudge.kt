package com.rustedwarfare.reforge.testing

import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.diagnostics.FixedDiagnosticRecord
import com.rustedwarfare.reforge.core.sim.PlayerObservation
import kotlinx.serialization.json.*

internal class SessionJudge(plan: JsonObject, private val policy: JsonObject, private val judge: ScenarioStreamJudge, private val checking: Boolean = true) : ClientEvidence {
    private val intents = plan.objects("intents")
    private val rules = policy.objects("rules")
    private val history = policy["history"]?.let { SessionHistory(it.jsonObject) }
    private val sound = policy["resourceSounds"]?.let { SoundChecks(it.jsonObject) }
    private var sequence = 0L
    private var expected = 0L
    private var index = 0
    private var active = false
    private var world: String? = null
    private var lastStep = 0L
    private var time = 0.0
    private var previous = ""
    private var before: JsonObject? = null
    private var action: JsonObject? = null
    private val identities = mutableSetOf<String>()
    private val pending = linkedMapOf<String, JsonObject>()
    private var committed: List<JsonObject> = emptyList()
    private var closed = false
    private var checks: IntentChecks? = null
    private var steps = 0L

    init {
        SessionPolicy.validate(plan, policy)
        check(plan.required("scenarioId") == policy.required("scenarioId"))
        check(intents.isNotEmpty() && intents.map { it.id("intentId") } == rules.map { it.id("intentId") })
        if ("testScene" in plan) paired(plan)
    }

    private fun paired(plan: JsonObject) {
        val actions = plan.objects("actions").associateBy { it.id("actionId") }.toMutableMap()
        check(actions.size == plan.arrayAt("actions").size)
        var step = 0L
        for (intent in intents) {
            val kind = intent.text("kind")
            if (kind == "select") check("coreActionId" !in intent) else {
                val action = requireNotNull(actions.remove(intent.id("coreActionId")))
                action.expect(obj("actor" to (intent["actor"] ?: s("p1")), "atStep" to n(step), "kind" to s(kind)))
                val fields = when (kind) {
                    "move" -> mapOf("position" to "target")
                    "build" -> mapOf("typeId" to "buildingTypeId", "position" to "target")
                    "produce" -> mapOf("typeId" to "productionTypeId")
                    "attack" -> mapOf("targetUnitId" to "targetUnitId")
                    "upgrade" -> mapOf("upgradeId" to "upgradeId")
                    "stop" -> emptyMap()
                    "load" -> mapOf("direction" to "direction", "targetUnitId" to "targetUnitId")
                    "unload" -> mapOf("unloading" to "unloading")
                    "submarine-depth" -> mapOf("surface" to "surface")
                    "unit-action" -> {
                        check((intent["cancelQueued"] ?: b(false)) == action.required("cancelQueued"))
                        check((intent["target"] ?: JsonNull).same(action["target"] ?: JsonNull))
                        mapOf("actionName" to "actionName")
                    }
                    else -> error("Unknown paired action $kind")
                }
                fields.forEach { (left, right) -> check(intent.required(left).same(action.required(right))) }
            }
            step += intent["waitSteps"]?.jsonPrimitive?.long ?: 0L
        }
        check(actions.isEmpty() && plan.objectAt("termination").arrayAt("steps").size.toLong() == step)
    }

    override fun recordObservation(phase: String, observation: PlayerObservation, generation: Long?) {
        val frozen = FixedDiagnosticRecord.observation(phase, observation, generation)
        acceptRecord(frozen.kind, frozen.values)
    }

    override fun acceptRecord(kind: String, values: Map<String, Any?>) {
        val header = obj("kind" to s(kind), "sequence" to n(sequence++), "generation" to n(1))
        check("kind" !in values && "sequence" !in values)
        val row = JsonObject(header + values.mapValues { PlatformSessionRunner.encode(it.value) })
        judge.accept(row) { if (checking) accept(row) }
    }

    fun accept(row: JsonObject) {
        val kind = row.text("kind")
        check(!closed && row.integer("sequence") == expected++) { "record-sequence" }
        check(row.integer("generation") == 1L) { "world-generation" }
        check((previous == "before-action") == (kind == "action")) { "before/action adjacency" }
        check((previous == "action") == (kind == "observation" && row["phase"] == s("after-action"))) { "action/after adjacency" }
        sound?.accept(kind, row)
        when (kind) {
            "visual-assets-ready" -> if ("resourceImages" in policy) {
                check(!judge.resourcesChecked)
                val images = policy.objectAt("resourceImages")
                val actual = row.objectAt("resourceStack")
                check(images.required("packOrder") == actual.required("packOrder"))
                for ((key, fields) in images.objectAt("resources")) {
                    val prepared = actual.objectAt("resources").objectAt(key)
                    for ((name, value) in fields.jsonObject) check(prepared[name] == value) { "Image $key.$name expected $value, got ${prepared[name]}" }
                }
                judge.resourcesChecked = true
            }
            "intent-start" -> {
                check(!active && row.id("intentId") == intents[index].id("intentId"))
                active = true
                steps = 0
                if (history == null) checks = IntentChecks(intents[index], rules[index])
            }
            "intent-end" -> {
                check(active && row.id("intentId") == intents[index].id("intentId"))
                checks?.finish()
                history?.boundary(row.id("intentId"))
                check(steps == (intents[index]["waitSteps"]?.jsonPrimitive?.long ?: 0L)) { "Step count $steps" }
                active = false
                checks = null
                index++
            }
            "observation" -> observe(row.text("phase"), row.objectAt("sample"))
            "action" -> {
                check(active && identities.add(row.objectAt("result").id("actionId"))) { "action-identity" }
                val result = row.objectAt("result")
                pending[result.id("actionId")] = result
                history?.action(intents[index], row, requireNotNull(before))
                action = row
            }
            "closed" -> {
                check(previous == "before-close" && !active && index == intents.size) { "closing-tail" }
                closed = true
            }
            else -> check("error" !in kind && !kind.endsWith("-failed")) { "Application failure $kind" }
        }
        previous = if (kind == "observation") row.text("phase") else kind
    }

    private fun observe(phase: String, sample: JsonObject) {
        if (phase == "step") {
            committed = pending.values.toList()
            pending.clear()
        }
        // Owner receipts persist for one committed tick. The authorized view may filter events.
        val actual = sample.objects("actionResults")
        if (actual.isNotEmpty() || committed.isNotEmpty() || pending.isNotEmpty()) {
            val wanted = committed + pending.values
            check(actual.size == wanted.size && actual.indices.all { i ->
                val shown = actual[i]
                val result = wanted[i]
                shown - "events" == result - "events" && projected(result.objects("events"), shown.objects("events"))
            }) { "actionResults expected $wanted got $actual in $phase" }
        }
        val step = sample.integer("stepIndex")
        val clock = sample.number("simulationTime")
        val left = before
        if (world == null) {
            check(phase == "initial" && step in -1..0 && clock == 0.0)
            world = sample.text("worldId")
            lastStep = step
            time = clock
        } else {
            check(world == sample.text("worldId")) { "world-identity" }
            if (phase == "step") {
                check(active && clock == time + 1 && step == stepsTotal) { "Step $step expected $stepsTotal at $clock after $time" }
                lastStep = step
                time = clock
                steps++
                stepsTotal++
                checks?.step(sample)
            } else {
                check(step == lastStep && clock == time) { "call-boundary" }
                when (phase) {
                    "before-action" -> before = sample
                    "after-action" -> {
                        checks?.call(checkNotNull(before), checkNotNull(action), sample)
                        before = null
                        action = null
                    }
                    "before-close" -> check(!active)
                    else -> error("Unexpected phase $phase")
                }
            }
        }
        history?.observe(phase, sample, if (active) intents[index].id("intentId") else null, left)
    }

    private fun projected(source: List<JsonObject>, shown: List<JsonObject>): Boolean {
        var i = 0
        for (event in source) if (i < shown.size && event == shown[i]) i++
        return i == shown.size
    }

    private var stepsTotal = 0L
    fun complete() {
        history?.finish()
        sound?.finish()
        check(closed && world != null && action == null && before == null) { "Missing completion" }
        check("resourceImages" !in policy || judge.resourcesChecked) { "Missing image preparation" }
    }
}

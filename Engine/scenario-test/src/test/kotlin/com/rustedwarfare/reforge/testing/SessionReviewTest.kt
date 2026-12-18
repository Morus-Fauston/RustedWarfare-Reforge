package com.rustedwarfare.reforge.testing

import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import java.nio.file.Files
import kotlin.test.*
import kotlinx.serialization.json.*

class SessionReviewTest {
    private fun case(id: String) = ScenarioMatrix.cases(true).single { it.id == id }
    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))
    private class EndOfProbe : RuntimeException()

    private fun inject(id: String, expected: String, change: (String, JsonObject) -> JsonObject): JsonObject {
        val test = case(id)
        val plan = readObject(test.scenario)
        val dir = Files.createTempDirectory("review")
        val judge = ScenarioStreamJudge(dir)
        val target = SessionJudge(plan, readObject(test.contract), judge)
        var line = 0L
        var changed = 0L
        var trailer = false
        val sink = ClientEvidence { kind, values ->
            val header = obj("kind" to s(kind), "sequence" to n(line++), "generation" to n(1))
            val row = JsonObject(header + values.mapValues { PlatformSessionRunner.encode(it.value) })
            val delivered = if (kind == "observation" && changed == 0L) {
                val sample = row.objectAt("sample")
                val edited = change(row.text("phase"), sample)
                if (edited != sample) changed = line
                row.with("sample", edited)
            } else {
                if (kind == "observation" && changed != 0L) trailer = true
                row
            }
            judge.accept(delivered) { target.accept(delivered) }
            if (trailer) throw EndOfProbe()
        }
        assertFailsWith<EndOfProbe> {
            PlatformSessionRunner.run(test.scenario.parent.resolve(plan.text("inputs")).toRealPath(),
                test.scenario, dir, sink)
        }
        val verdict = judge.finish {}
        assertFalse(verdict.passed)
        val difference = readObject(dir.resolve("difference.json"))
        assertContains(difference.text("mismatch"), expected)
        assertEquals(changed, difference.integer("line"))
        return difference
    }

    @Test fun dropOrReplacePendingReceipt() {
        for (replace in listOf(false, true)) inject("named-weapons-json-short", "actionResults") { phase, row ->
            if (phase == "step" && row.integer("stepIndex") == 0L) {
                val results = row.objects("actionResults")
                assertEquals(2, results.size)
                val extra = if (replace) listOf(results.last().with("actionId", s("wrong"))) else emptyList()
                row.with("actionResults", array(results.take(1) + extra))
            } else row
        }
    }

    @Test fun tailStartsAtFirstRequiredStep() {
        val diff = inject("resource-images-amber-first", "units.a.speed") { phase, sample ->
            if (phase == "step" && sample.integer("stepIndex") == 31L)
                sample.units { if (it["unitId"] == s("a")) it.with("speed", n(42)) else it }
            else sample
        }
        assertEquals((26L..32L).toList(), diff.objects("context").map { it.objectAt("sample").integer("stepIndex") })
    }

    private fun JsonObject.units(change: (JsonObject) -> JsonObject) = with("units", array(objects("units").map(change)))

    @Test fun missingEnergy() {
        inject("nautilus-json-land-forms", "energy") { _, sample ->
            sample.units { if (it.id("typeId").startsWith("nautilusSubmarine")) JsonObject(it - "energy") else it }
        }
    }

    @Test fun invalidSpiderSlot() {
        inject("modular-spider-mixed-modules", "selectedSlot") { phase, sample ->
            if (phase != "initial") sample else sample.units {
                if (it["typeId"] == s("modularSpider")) it.with("attachmentOverview",
                    it.objectAt("attachmentOverview").with("selectedSlot", n(99))) else it
            }
        }
    }

    @Test fun changedSilo() {
        inject("nuclear-json-production-chain", "physical state") { phase, sample ->
            if (phase != "after-action") sample else sample.units {
                if (it["typeId"] == s("nukeLauncherC") &&
                    it.objectAt("unitActions").objects("queue").any { q -> q["name"] == s("buildNuke") })
                    it.with("speed", n(1)) else it
            }
        }
    }

    @Test fun emptyOrDisconnectedRules() {
        fun reject(id: String, change: (JsonObject) -> JsonObject) {
            val test = case(id)
            val plan = readObject(test.scenario)
            val policy = change(readObject(test.contract))
            assertFails { SessionPolicy.validate(plan, policy) }
        }
        reject("resource-images-amber-first") { JsonObject(it - "resourceImages") }
        reject("resource-images-amber-first") {
            it.with("resourceImages", it.objectAt("resourceImages").with("resources", obj()))
        }
        for (duplicate in listOf(true, false)) reject("transport-json-production-chain") { policy ->
            val history = policy.objectAt("history")
            val stages = history.objects("transportStages")
            val extra = if (duplicate) stages.first() else stages.first().with("intentId", s("unknown"))
            policy.with("history", history.with("transportStages", array(stages + extra)))
        }
        reject("named-weapons-json-short") { policy ->
            policy.with("rules", array(policy.objects("rules").map { it.with("weaponBirths", array(emptyList())) }))
        }
        reject("resource-images-amber-first") { policy ->
            policy.with("rules", array(policy.objects("rules").map {
                if ("tail" in it) it.with("tail", it.objectAt("tail").with("assertions", array(emptyList()))) else it
            }))
        }
    }

    @Test fun sessionTreeMutationAtCompletion() {
        val test = case("named-weapons-json-short")
        for (op in 0..2) {
            val dir = Files.createTempDirectory("input").toRealPath()
            Files.writeString(dir.resolve("base"), "constant")
            val file = Files.writeString(dir.resolve("source"), "original")
            val inputs = CaseInputs(test.scenario, test.contract)
            val judge = ScenarioStreamJudge(Files.createTempDirectory("fail"))
            inputs.session(dir) {
                when (op) {
                    0 -> Files.writeString(file, "changed")
                    1 -> Files.writeString(dir.resolve("new"), "added")
                    else -> Files.delete(file)
                }
            }
            assertContains(requireNotNull(judge.finish(inputs::verify).issue), "Session input changed")
        }
    }

    @Test fun birthLedgerHasAHardLimit() {
        val checks = SessionProjectiles(obj(), 1024)
        fun tick(i: Int) {
            val shot = obj("token" to s("id-$i"), "kind" to s("born"))
            checks.observe(obj("stepIndex" to n(i), "projectileEvents" to array(listOf(shot))), emptyMap(), emptyMap())
        }
        repeat(1024, ::tick)
        assertContains(assertFails { tick(1024) }.message.orEmpty(), "budget")
    }
}

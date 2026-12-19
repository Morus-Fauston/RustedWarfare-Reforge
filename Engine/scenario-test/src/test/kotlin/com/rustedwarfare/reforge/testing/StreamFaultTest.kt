package com.rustedwarfare.reforge.testing

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.serialization.json.*

class StreamFaultTest {
    private val sample by lazy { ScenarioMatrix.cases(false).single { it.id == "select-move-stop" } }
    private val session by lazy { ScenarioMatrix.cases(false).single { it.id == "named-weapons-json-short" } }

    private fun failAt(token: String, feed: (ScenarioStreamJudge) -> Unit): JsonObject {
        val dir = Files.createTempDirectory("negative")
        val judge = ScenarioStreamJudge(dir)
        try { feed(judge) } catch (e: Exception) { judge.fail(e) }
        val verdict = judge.finish {}
        assertFalse(verdict.passed)
        val difference = readObject(dir.resolve("difference.json"))
        assertContains(difference.text("mismatch"), token)
        return difference
    }

    private fun corrupt(token: String, action: (JsonObject, (JsonObject) -> Unit) -> Unit) =
        failAt(token) { judge ->
            val input = ScenarioReader.load(sample.scenario, sample.contract)
            val reader = TraceComparator.StreamEvaluator(input.scenarioDocument, input.contractDocument, live = true)
            sample.drive(input) { row ->
                action(row) { delivered ->
                    judge.accept(delivered) {
                        reader.accept(delivered)
                        reader.checkStream()
                    }
                }
            }
            reader.checkStream()
            val result = reader.finish({ listTraceSource(emptyList()) })
            check(result.exitCode == 0) { result.document.toString() }
        }

    @Test fun wrongInitialStateAndMissingTail() {
        val diff = failAt("Initial simulationTime expected 0.0, got 1.0") { judge ->
            val input = ScenarioReader.load(sample.scenario, sample.contract)
            val reader = TraceComparator.StreamEvaluator(input.scenarioDocument, input.contractDocument, live = true)
            sample.drive(input, judge::fail, initial = {
                com.rustedwarfare.reforge.core.sim.Observation(it.sampleId, it.worldId, it.scenarioId,
                    it.stepIndex, 1.0, it.units, it.events, it.actionResults)
            }) { row ->
                if (row["kind"] != s("run-end")) judge.accept(row) { reader.accept(row) }
            }
            judge.verify(reader::finishLive)
        }
        assertEquals(2L, diff.integer("line"))
        assertContains(diff.text("integrity"), "Missing run-end")
        val views = diff.objects("context").filter { it["kind"] == s("observation") }
        assertEquals(2, views.size)
        assertEquals(1.0, views.first().objectAt("observation").number("simulationTime"))
    }

    @Test fun missingAction() {
        var removed = false
        val diff = corrupt("Observation action results") { row, send ->
            if (row["kind"] == s("action-result") && !removed) removed = true else send(row)
        }
        assertTrue(removed)
        assertEquals(3L, diff.integer("line"))
    }

    @Test fun delayedEvent() {
        var late: JsonObject? = null
        var delivered = false
        val diff = corrupt("Missing exported event") { row, send ->
            if (row["kind"] == s("event") && !delivered && late == null) late = row else {
                send(row)
                if (row["kind"] == s("observation") && late != null) {
                    send(requireNotNull(late))
                    late = null
                    delivered = true
                }
            }
        }
        assertTrue(delivered)
        assertTrue(diff.integer("line") > 3)
    }

    @Test fun missingTail() {
        val diff = corrupt("Missing run-end") { row, send -> if (row["kind"] != s("run-end")) send(row) }
        assertTrue(diff.integer("line") > 6)
    }

    @Test fun staleGenerationInsideCall() {
        val plan = readObject(session.scenario)
        var changed = false
        val diff = failAt("world-generation") { judge ->
            val target = SessionJudge(plan, readObject(session.contract), judge)
            val source = com.rustedwarfare.reforge.client.diagnostics.ClientEvidence { kind, fields ->
                if (!changed && kind == "action") {
                    changed = true
                    target.acceptRecord(kind, fields + ("generation" to 2L))
                } else target.acceptRecord(kind, fields)
            }
            PlatformSessionRunner.run(session.scenario.parent.resolve(plan.text("inputs")).normalize(),
                session.scenario, Files.createTempDirectory("session"), source)
            target.complete()
        }
        assertTrue(changed)
        val context = diff.objects("context")
        assertEquals("after-action", context.last().text("phase"))
        assertEquals(2L, context.single { it["kind"] == s("action") }.integer("generation"))
    }

    @Test fun changedInputDuringRun() {
        val copy = Files.createTempFile("policy", ".json")
        Files.write(copy, Files.readAllBytes(sample.contract))
        val diff = failAt("Input changed") { judge ->
            val inputs = CaseInputs(sample.scenario, copy)
            sample.drive(ScenarioReader.load(sample.scenario, copy)) { row ->
                judge.accept(row) {
                    if (row["phase"] == s("initial")) Files.writeString(copy, "{}")
                    inputs.verify()
                }
            }
        }
        assertEquals(2L, diff.integer("line"))
    }

    @Test fun unnamedWeaponStillNeedsAnActualBirth() {
        val rule = obj("ownerPlayerId" to s("p1"), "typeId" to s("c_tank"),
            "weaponNames" to array(listOf(JsonNull)), "targetUnitId" to s("tankTarget"))
        val policy = obj("minimumBirths" to array(listOf(rule)))
        val units = mapOf("a" to obj("ownerPlayerId" to s("p1"), "typeId" to s("c_tank")))
        val event = obj("token" to s("bullet"), "kind" to s("born"), "sourceUnitId" to s("a"),
            "targetUnitId" to s("tankTarget"))
        fun verify(events: List<JsonObject>) {
            val reader = SessionProjectiles(policy)
            reader.observe(obj("stepIndex" to n(1), "projectileEvents" to array(events)), units, emptyMap())
            reader.finish()
        }
        verify(listOf(event))
        assertFailsWith<IllegalStateException> { verify(emptyList()) }
        assertFailsWith<IllegalStateException> { verify(listOf(JsonObject(event + ("sourceWeaponName" to s("other"))))) }
    }

    @Test fun invalidFold() {
        val primary = obj("id" to s("core"))
        val alias = obj("id" to s("other"), "backend" to s("session"))
        val location = Files.createTempDirectory("invalid-fold")
        val result = assertFailsWith<IllegalStateException> {
            ScenarioMatrix.validateAliases(listOf(primary, JsonObject(alias + ("equivalentTo" to s("core")))),
                listOf(alias to primary), "suite", "short", location)
        }
        assertContains(requireNotNull(result.message), "Invalid backend equivalence")
        val run = Files.list(location).use { it.toList().single() }
        val diff = readObject(run.resolve("suite/session/default/other/difference.json"))
        assertContains(diff.text("mismatch"), "Invalid backend equivalence")
        assertEquals(1L, diff.integer("line"))
    }

    @Test fun budgetIsExplicit() {
        val dir = Files.createTempDirectory("limit")
        val judge = ScenarioStreamJudge(dir, 128)
        judge.accept(record("observation", "payload" to s("x".repeat(150)))) {}
        assertContains(requireNotNull(judge.finish {}.issue), "insufficient evidence")
        assertEquals(b(true), readObject(dir.resolve("difference.json"))["overBudget"])
    }

    @Test fun checkingDoesNotDriveSimulation() {
        val passive = ScenarioStreamJudge(Files.createTempDirectory("passive"))
        sample.drive(ScenarioReader.load(sample.scenario, sample.contract)) { row -> passive.accept(row) {} }
        val actual = sample.execute()
        assertTrue(actual.passed)
        assertEquals(passive.finish {}.digest, actual.digest)

        val plan = readObject(session.scenario)
        val sink = ScenarioStreamJudge(Files.createTempDirectory("passive"))
        val bridge = SessionJudge(plan, readObject(session.contract), sink, checking = false)
        PlatformSessionRunner.run(session.scenario.parent.resolve(plan.text("inputs")).normalize(),
            session.scenario, Files.createTempDirectory("session"), bridge)
        val checked = session.execute()
        assertTrue(checked.passed)
        assertEquals(sink.finish {}.digest, checked.digest)
    }
}

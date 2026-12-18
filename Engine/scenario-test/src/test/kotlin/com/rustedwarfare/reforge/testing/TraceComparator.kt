package com.rustedwarfare.reforge.testing

import kotlinx.serialization.json.*

data class Judgment(val exitCode: Int, val document: JsonObject) {
    val status: String get() = document.getValue("result").jsonPrimitive.content
}

/**
 * Evaluates immutable raw records via bounded-memory single-pass/dual-stream validation.
 * Stream/body structural validation lives in [TraceStreamValidation]; domain sample validators
 * live in [TraceSampleValidators].
 */
object TraceComparator {
    fun evaluate(
        scenario: JsonObject,
        contract: JsonObject,
        actual: List<JsonObject>,
        expected: List<JsonObject>? = null,
    ): Judgment = evaluateSources(
        scenario = scenario,
        contract = contract,
        actual = listTraceSource(actual),
        expected = expected?.let(::listTraceSource),
    )

    internal fun evaluateSources(
        scenario: JsonObject,
        contract: JsonObject,
        actual: TraceSource,
        expected: TraceSource? = null,
    ): Judgment = try {
        validateContract(scenario, contract)
        val expectedCount = expected?.let { TraceStreamValidation.validateTraceStream(scenario, contract, it) }
        val evaluator = StreamEvaluator(scenario, contract, expectedCount)
        if (expected != null) {
            actual.openIterator().use { actIter ->
                expected.openIterator().use { expIter ->
                    while (actIter.hasNext()) {
                        val actRow = actIter.next()
                        val expRow = if (expIter.hasNext()) expIter.next() else null
                        evaluator.accept(actRow, expRow, compareExpected = true)
                    }
                }
            }
        } else {
            actual.openIterator().use { actIter ->
                while (actIter.hasNext()) {
                    evaluator.accept(actIter.next())
                }
            }
        }
        evaluator.finish({ actual }, expected?.let { { it } })
    } catch (failure: TraceFailure) {
        judgment(failure.code, if (failure.code == 4) "execution-failed" else "evidence-insufficient", contract,
            failure.category, reason = failure.message)
    } catch (failure: InputError) {
        judgment(64, "execution-failed", contract, "input-error", reason = failure.message)
    } catch (failure: IllegalArgumentException) {
        judgment(64, "execution-failed", contract, "input-error", reason = failure.message)
    }

    internal fun validateContract(scenario: JsonObject, contract: JsonObject) {
        ScenarioDeclaration.validate(scenario); contract.header("behavior-contract")
        val products = ProductionDeclaration.products(scenario, contract)
        val buildings = ConstructionDeclaration.buildings(scenario, contract)
        UpgradeDeclaration.conversions(scenario, contract)
        UnitActionDeclaration.conversions(scenario, contract)
        TraceSampleValidators.blinkCompletions(scenario, contract)
        ReclaimDeclaration.removals(scenario, contract)
        if (contract.text("scope") != "self-behavior" || scenario.required("scenarioId") !in contract.arrayAt("scenarioIds")) {
            throw InputError("Only the declared self-behavior scenario can be evaluated")
        }
        contract.id("contractId")
        contract.objectAt("approval").text("source")
        if (contract.objectAt("approval").text("status") !in setOf("tool-fixture-only", "accepted")) {
            throw InputError("Contract approval is pending or unsupported")
        }
        if (s("original-compatibility") !in contract.arrayAt("exclusions")) throw InputError("Self contract must exclude original-compatibility")
        val comparison = contract.objectAt("comparison")
        if (comparison.keys.any { it !in setOf("numberMode", "tolerances", "eventOrder") } ||
            (comparison["eventOrder"] != null && comparison["eventOrder"] != s("strict-record-and-array-order"))) {
            throw InputError("Unsupported comparison policy")
        }
        if (comparison.text("numberMode") != "declared-per-field" || comparison.objectAt("tolerances").isNotEmpty()) {
            throw InputError("Only exact numbers are supported; no numeric tolerance is approved by this tool")
        }
        val rules = contract.arrayAt("rules").map { it.jsonObject }
        if (rules.map { it.id("ruleId") }.distinct().size != rules.size) throw InputError("Duplicate rule ID")
        rules.forEach { rule ->
            if (rule.keys.any { it !in setOf("ruleId", "when", "assertions") }) throw InputError("Unsupported rule field")
            rule["when"]?.let { value ->
                val condition = value.jsonObject
                if (condition.keys.any { it !in setOf("event", "actionKind", "actionId", "unitId", "stepIndex", "phase") })
                    throw InputError("Unsupported rule condition")
                if (condition["event"] != null) {
                    if (condition.text("event") !in setOf("action-accepted", "action-rejected")) throw InputError("Unsupported rule event")
                } else if (condition["stepIndex"] == null || condition["phase"] == null ||
                    condition.keys.any { it in setOf("actionKind", "actionId", "unitId") }) {
                    throw InputError("A sample checkpoint requires phase and stepIndex; action filters require an event")
                }
                condition["actionKind"]?.let { if (condition.text("actionKind") !in ScenarioDeclaration.actionKinds) throw InputError("Unsupported action kind") }
                condition["actionId"]?.let {
                    if (scenario.arrayAt("actions").none { it.jsonObject.id("actionId") == condition.id("actionId") })
                        throw InputError("Checkpoint references an unknown action")
                }
                condition["unitId"]?.let {
                    if ((scenario.arrayAt("units").map { it.jsonObject } + products + buildings).none { it.id("unitId") == condition.id("unitId") })
                        throw InputError("Checkpoint references an unknown unit")
                }
                condition["stepIndex"]?.let {
                    if (condition.integer("stepIndex") !in 0L until scenario.objectAt("termination").arrayAt("steps").size.toLong())
                        throw InputError("Checkpoint outside declared schedule")
                }
                condition["phase"]?.let {
                    if (condition.text("phase") !in setOf("initial", "after-advance") ||
                        (condition["phase"] == s("initial") && condition["stepIndex"] != n(0)))
                        throw InputError("Invalid checkpoint phase or initial boundary")
                }
            }
            if (rule.arrayAt("assertions").isEmpty()) throw InputError("Empty assertion set")
            rule.arrayAt("assertions").forEach { value ->
                val assertion = value.jsonObject
                if (assertion.keys.any { it !in setOf("path", "operator", "value") }) throw InputError("Unsupported assertion field")
                if (!Regex("[A-Za-z0-9_.:-]+").matches(assertion.text("path"))) throw InputError("Invalid assertion path")
                when (assertion.text("operator")) {
                    "equals", "contains" -> assertion.required("value")
                    "absent-or-null" -> Unit
                    else -> throw InputError("Unsupported assertion operator")
                }
                TraceSampleValidators.finite(assertion)
            }
        }
    }

    internal fun validateUnitTaskSample(task: JsonObject) = TraceSampleValidators.validateUnitTaskSample(task)

    private fun matches(condition: JsonObject?, row: JsonObject, recentActions: List<JsonObject>): Boolean {
        if (condition == null) return true
        val observation = row.objectAt("observation")
        if (condition["phase"] != null && condition["phase"] != row["phase"]) return false
        if (condition["stepIndex"] != null && condition.integer("stepIndex") != observation.integer("stepIndex")) return false
        if (condition["event"] == null) return true
        val status = if (condition.text("event") == "action-accepted") "accepted" else "rejected"
        return recentActions.any {
            it.objectAt("result").text("status") == status &&
                (condition["actionKind"] == null || it.objectAt("action")["kind"] == condition["actionKind"]) &&
                (condition["actionId"] == null || it.objectAt("action")["actionId"] == condition["actionId"]) &&
                (condition["unitId"] == null || it.objectAt("action")["unitId"] == condition["unitId"])
        } && observation.arrayAt("actionResults").isNotEmpty()
    }

    private sealed interface AssertionOutcome {
        data class Diverged(
            val ruleId: String,
            val difference: Difference,
            val index: Int,
            val evaluations: Int,
            val operator: String,
        ) : AssertionOutcome
        data class Failed(val error: RuntimeException) : AssertionOutcome
    }

    internal class StreamEvaluator(
        private val scenario: JsonObject,
        private val contract: JsonObject,
        private val expectedRecordCount: Int? = null,
        live: Boolean = false,
    ) {
        private val traceValidator = TraceStreamValidation.StreamTraceValidator(scenario, contract, live)
        private val rules = contract.arrayAt("rules").map { it.jsonObject }
        private val actionPlan = scenario.arrayAt("actions").map { it.jsonObject }.sortedBy { it.integer("atStep") }
        private val scheduledSteps = scenario.objectAt("termination").arrayAt("steps").map { it.jsonObject }
        private val spawnedUnits = scenario.arrayAt("units").map { it.jsonObject }
        private var index = 0
        private var evaluations = 0
        private var actionIndex = 0
        private var observations = 0
        private val recentActionRows = mutableListOf<JsonObject>()
        private val observedDeadUnits = mutableMapOf<String, JsonObject>()
        private val triggeredRuleIds = mutableSetOf<String>()
        private var firstAssertionOutcome: AssertionOutcome? = null

        fun finishLive() {
            if (firstAssertionOutcome != null) {
                traceValidator.finish()
                checkStream()
                return
            }
            val result = finish({ error("Live discrepancy already captured") })
            check(result.exitCode == 0) { result.document.toString() }
        }

        fun checkStream() {
            traceValidator.checkStream()
            when (val first = firstAssertionOutcome) {
                is AssertionOutcome.Failed -> throw first.error
                is AssertionOutcome.Diverged -> with(first.difference) {
                    error("${first.ruleId} $path expected $expected, got $actual")
                }
                null -> Unit
            }
        }

        fun accept(row: JsonObject, expectedRow: JsonObject? = null, compareExpected: Boolean = false) {
            traceValidator.accept(row)
            if (firstAssertionOutcome == null && !traceValidator.hasFailure() && rules.isNotEmpty()) {
                evaluateRowAssertions(index, row, expectedRow, compareExpected)
            }
            index++
        }

        private fun evaluateRowAssertions(
            rowIndex: Int,
            row: JsonObject,
            expectedRow: JsonObject?,
            compareExpected: Boolean,
        ) {
            try {
                val kind = (row["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (kind == "action-result") {
                    recentActionRows += row
                    val action = row.objectAt("action")
                    val declared = actionPlan.getOrNull(actionIndex++) ?: return
                    val boundary = scheduledSteps.getOrNull(observations - 1)?.required("stepIndex") ?: return
                    val diff = difference(declared, action, "action")
                        ?: difference(declared.required("atStep"), row.required("atStep"), "atStep")
                        ?: difference(boundary, row.required("atStep"), "input.effectiveBoundary")
                    if (diff != null) {
                        firstAssertionOutcome = AssertionOutcome.Diverged("input.schedule", diff, rowIndex, evaluations, "exact")
                        return
                    }
                }
                if (kind == "observation") {
                    observations++
                    val view = normalize(row).objectAt("observation")
                    for (u in view.arrayAt("units")) {
                        val uObj = u.jsonObject
                        if (uObj["alive"] == b(false)) {
                            (uObj["unitId"] as? JsonPrimitive)?.content?.let { uid -> observedDeadUnits[uid] = uObj }
                        }
                    }
                    if (row["phase"] == s("initial")) {
                        val unitsById = view.arrayAt("units").map { it.jsonObject }.associateBy { it["unitId"] }
                        for (spawn in spawnedUnits) {
                            val unit = unitsById[spawn["unitId"]] ?: return
                            val fields = obj(
                                "owner" to spawn.required("owner"),
                                "type" to spawn.required("type"),
                                "position" to spawn.required("position"),
                                "heading" to spawn.required("heading"),
                                "speed" to n(0),
                                "angularVelocity" to n(0),
                                "moveTarget" to JsonNull,
                                "pathPoints" to array(emptyList()),
                                "movementState" to s("idle"),
                            )
                            for ((key, wanted) in fields) {
                                val actualVal = unit[key] ?: return
                                val mismatch = difference(wanted, actualVal, "observation.units.${spawn.id("unitId")}.$key")
                                if (mismatch != null) {
                                    firstAssertionOutcome = AssertionOutcome.Diverged(
                                        "input.initial-state", mismatch, rowIndex, evaluations, "exact",
                                    )
                                    recentActionRows.clear()
                                    return
                                }
                            }
                        }
                    }
                    for (rule in rules) {
                        if (!matches(rule["when"] as? JsonObject, row, recentActionRows)) continue
                        triggeredRuleIds += rule.id("ruleId")
                        for (assertionElement in rule.arrayAt("assertions")) {
                            val assertion = assertionElement.jsonObject
                            evaluations++
                            val path = assertion.text("path")
                            val value = lookup(view, path, observedDeadUnits)
                            val wanted = assertion["value"] ?: JsonNull
                            val operator = assertion.text("operator")
                            val passed = when (operator) {
                                "equals" -> value != null && difference(wanted, value, path) == null
                                "absent-or-null" -> value == null || value == JsonNull
                                "contains" -> value is JsonArray && value.any {
                                    difference(wanted, if (it is JsonObject) it["kind"] ?: it else it, path) == null
                                }
                                else -> false // All operators were validated before collection.
                            }
                            if (value == null && operator != "absent-or-null") {
                                throw Incomplete("missing-field", "Assertion field is missing: $path")
                            }
                            if (!passed) {
                                firstAssertionOutcome = AssertionOutcome.Diverged(
                                    rule.id("ruleId"),
                                    Difference("observation.$path", wanted, value ?: JsonNull),
                                    rowIndex,
                                    evaluations,
                                    operator,
                                )
                                break
                            }
                        }
                        if (firstAssertionOutcome != null) break
                    }
                    recentActionRows.clear()
                }
                if (firstAssertionOutcome == null && compareExpected) {
                    val diff = difference(expectedRow?.let(::normalize) ?: JsonNull, normalize(row), "")
                    if (diff != null) {
                        firstAssertionOutcome = AssertionOutcome.Diverged("trace.exact", diff, rowIndex, evaluations, "exact")
                    }
                }
            } catch (failure: TraceFailure) {
                firstAssertionOutcome = AssertionOutcome.Failed(failure)
            } catch (failure: InputError) {
                firstAssertionOutcome = AssertionOutcome.Failed(failure)
            } catch (failure: IllegalArgumentException) {
                firstAssertionOutcome = AssertionOutcome.Failed(failure)
            }
        }

        fun finish(
            actualSource: () -> TraceSource,
            expectedSource: (() -> TraceSource)? = null,
        ): Judgment = try {
            val actualCount = traceValidator.finish()
            if (rules.isEmpty()) throw Incomplete("empty-rules", "No self-behavior assertions declared")
            when (val outcome = firstAssertionOutcome) {
                is AssertionOutcome.Failed -> throw outcome.error
                is AssertionOutcome.Diverged -> return buildDivergence(contract, outcome, actualSource(), expectedSource?.invoke())
                null -> Unit
            }
            val untriggered = rules.filter { it.id("ruleId") !in triggeredRuleIds }
            if (untriggered.isNotEmpty()) {
                throw Incomplete("untriggered-rule", "Rule never evaluated: ${untriggered.map { it.id("ruleId") }}")
            }
            val result = judgment(0, "completed", contract, "exact-self-behavior", evaluations)
            result.copy(document = JsonObject(result.document + ("comparison" to JsonObject(result.document.objectAt("comparison") + mapOf(
                "traceCompared" to b(expectedRecordCount != null),
                "actualRecordCount" to n(actualCount),
                "expectedRecordCount" to (expectedRecordCount?.let(::n) ?: JsonNull),
                "observationCount" to n(observations),
                "requiredSteps" to n(scheduledSteps.size),
            )))))
        } catch (failure: TraceFailure) {
            judgment(failure.code, if (failure.code == 4) "execution-failed" else "evidence-insufficient", contract,
                failure.category, reason = failure.message)
        } catch (failure: InputError) {
            judgment(64, "execution-failed", contract, "input-error", reason = failure.message)
        } catch (failure: IllegalArgumentException) {
            judgment(64, "execution-failed", contract, "input-error", reason = failure.message)
        }
    }

    internal fun normalize(row: JsonObject): JsonObject {
        if (row.text("kind") in setOf("run-start", "run-end")) return obj("kind" to row.required("kind"))
        val observation = row["observation"] as? JsonObject ?: return row
        return JsonObject(row + ("observation" to JsonObject(observation + ("units" to array(observation.arrayAt("units").map {
            val unit = it.jsonObject
            JsonObject(unit - "ownerPlayerId" - "typeId" + mapOf("owner" to unit.required("ownerPlayerId"),
                "type" to unit.required("typeId"), "movementState" to s(unit.text("movementState").lowercase())))
        })))))
    }

    private fun lookup(
        value: JsonElement,
        path: String,
        observedDeadUnits: Map<String, JsonObject> = emptyMap(),
    ): JsonElement? = when (value) {
        is JsonObject -> {
            val key = path.substringBefore('.')
            val next = value[key]
            if ('.' !in path) next
            else lookup(next ?: throw Incomplete("unresolved-path", "Missing path parent: $path"), path.substringAfter('.'), observedDeadUnits)
        }
        is JsonArray -> {
            // IDs may contain dots. Bind the longest complete ID before resolving its field path.
            val candidates = value.filterIsInstance<JsonObject>().mapNotNull { unit ->
                (unit["unitId"] as? JsonPrimitive ?: unit["actionId"] as? JsonPrimitive)?.content?.let { id ->
                    if (path == id || path.startsWith("$id.")) id to unit else null
                }
            }
            val resolved = candidates.maxByOrNull { it.first.length }
                ?: observedDeadUnits.entries.mapNotNull { (id, unit) ->
                    if (path == id || path.startsWith("$id.")) id to unit else null
                }.maxByOrNull { it.first.length }
                ?: throw Incomplete("unresolved-path", "No declared object resolves: $path")
            val (id, unit) = resolved
            if (path == id) unit else lookup(unit, path.removePrefix("$id."), observedDeadUnits)
        }
        else -> throw Incomplete("unresolved-path", "Cannot traverse scalar or null: $path")
    }

    private data class Difference(val path: String, val expected: JsonElement, val actual: JsonElement)

    private fun difference(expected: JsonElement, actual: JsonElement, path: String): Difference? {
        if (expected is JsonObject && actual is JsonObject) {
            for (key in (expected.keys + actual.keys).sorted()) {
                val a = expected[key]; val b = actual[key]
                if (a == null || b == null) return Difference("$path.$key".trimStart('.'), a ?: JsonNull, b ?: JsonNull)
                difference(a, b, "$path.$key".trimStart('.'))?.let { return it }
            }
            return null
        }
        if (expected is JsonArray && actual is JsonArray) {
            for (index in 0 until maxOf(expected.size, actual.size)) {
                val a = expected.getOrNull(index); val b = actual.getOrNull(index)
                if (a == null || b == null) return Difference("$path.$index", a ?: JsonNull, b ?: JsonNull)
                difference(a, b, "$path.$index")?.let { return it }
            }
            return null
        }
        if (expected is JsonPrimitive && actual is JsonPrimitive && !expected.isString && !actual.isString &&
            expected.doubleOrNull != null && actual.doubleOrNull != null) {
            return if (TraceSampleValidators.decimal(expected).compareTo(TraceSampleValidators.decimal(actual)) == 0) null
            else Difference(path, expected, actual)
        }
        return if (expected == actual) null else Difference(path, expected, actual)
    }

    private data class DivergenceWindow(val rawAtTarget: JsonObject?, val context: JsonArray)

    private fun extractDivergenceWindow(source: TraceSource, targetIndex: Int): DivergenceWindow {
        val window = ArrayList<Pair<Int, JsonObject>>()
        var rawAtTarget: JsonObject? = null
        var seenAfterObservation = false
        source.openIterator().use { iter ->
            var i = 0
            while (iter.hasNext()) {
                val row = iter.next()
                if (i < targetIndex) {
                    if (i > 0 && row["kind"] == s("observation")) {
                        window.clear()
                    }
                    window.add(i to row)
                } else if (i == targetIndex) {
                    rawAtTarget = row
                    window.add(i to row)
                } else {
                    if (!seenAfterObservation) {
                        window.add(i to row)
                        if (row["kind"] == s("observation")) {
                            seenAfterObservation = true
                        }
                    } else if (row["kind"] == s("event")) {
                        window.add(i to row)
                    } else {
                        break
                    }
                }
                i++
            }
        }
        val context = array(window.map { (lineIdx, row) ->
            obj("line" to n(lineIdx + 1), "raw" to row, "normalized" to normalize(row))
        })
        return DivergenceWindow(rawAtTarget, context)
    }

    private fun buildDivergence(
        contract: JsonObject,
        diverged: AssertionOutcome.Diverged,
        actualSource: TraceSource,
        expectedSource: TraceSource?,
    ): Judgment {
        val actualWin = extractDivergenceWindow(actualSource, diverged.index)
        val expectedWin = expectedSource?.let { extractDivergenceWindow(it, diverged.index) }
        val actualRow = actualWin.rawAtTarget ?: throw Incomplete("missing-step", "Divergence index outside trace")
        val first = obj(
            "line" to n(diverged.index + 1),
            "rawActual" to actualRow,
            "normalizedActual" to normalize(actualRow),
            "rawExpected" to expectedWin?.rawAtTarget,
            "normalizedExpected" to expectedWin?.rawAtTarget?.let(::normalize),
            "actualContext" to actualWin.context,
            "expectedContext" to expectedWin?.context,
            "operator" to s(diverged.operator),
        )
        val base = judgment(2, "assertion-failed", contract, "divergence", diverged.evaluations)
        return base.copy(document = JsonObject(base.document + mapOf(
            "firstDivergence" to first,
            "ruleId" to s(diverged.ruleId),
            "path" to s(diverged.difference.path),
            "expected" to diverged.difference.expected,
            "actual" to diverged.difference.actual,
        )))
    }

    internal fun judgment(code: Int, status: String, contract: JsonObject?, category: String, count: Int = 0, reason: String? = null): Judgment =
        Judgment(code, record("judgment", "result" to s(status), "exitCode" to n(code), "firstDivergence" to JsonNull,
            "ruleId" to JsonNull, "path" to JsonNull, "expected" to JsonNull, "actual" to JsonNull,
            "comparison" to obj("category" to s(category), "scope" to s("self-behavior"), "schemaVersion" to n(1),
                "contractId" to contract?.get("contractId"), "numericMode" to s("exact-decimal-value"),
                "identityPolicy" to s("strict-stable-ids-no-remapping"),
                "traceScope" to s("all-action-observation-event-fields-in-record-order"),
                "excludedTraceFields" to array(listOf(s("run-start payload"), s("run-end payload (validated separately)"))),
                "eventOrder" to s("strict-record-and-array-order"), "ruleEvaluations" to n(count), "originalCompatibility" to b(false)),
            "evidenceRefs" to array(listOf(s("reforge/raw.jsonl"), s("reforge/normalized.jsonl"))), "reason" to reason?.let(::s)))
}

internal open class TraceFailure(val code: Int, val category: String, message: String) : RuntimeException(message)
internal class Incomplete(category: String, message: String) : TraceFailure(3, category, message)
internal class ExecutionFailure(message: String) : TraceFailure(4, "execution-failed", message)

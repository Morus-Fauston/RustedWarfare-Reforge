package com.rustedwarfare.reforge.testing

import java.math.BigDecimal
import kotlinx.serialization.json.*

data class Judgment(val exitCode: Int, val document: JsonObject) {
    val status: String get() = document.getValue("result").jsonPrimitive.content
}

/** Evaluates immutable raw records via bounded-memory single-pass/dual-stream validation. */
object TraceComparator {
    private val RESERVED_RAW_RECORD_KEYS = setOf("source", "layer", "coordinateModel", "timeModel", "angleUnit")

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
        val expectedCount = expected?.let { validateTraceStream(scenario, contract, it) }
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
        blinkCompletions(scenario, contract)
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
                finite(assertion)
            }
        }
    }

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
    ) {
        private val traceValidator = StreamTraceValidator(scenario, contract)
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

    private fun validateTraceStream(scenario: JsonObject, contract: JsonObject, source: TraceSource): Int {
        val validator = StreamTraceValidator(scenario, contract)
        source.openIterator().use { iter ->
            while (iter.hasNext()) {
                validator.accept(iter.next())
            }
        }
        return validator.finish()
    }

    private fun normalizeTraceException(failure: RuntimeException): RuntimeException = when (failure) {
        is TraceFailure -> failure
        is InputError -> {
            if (failure.message?.contains("schema version") == true ||
                failure.message?.contains("identity mismatch") == true ||
                failure.message == "Recorded input error"
            ) failure
            else Incomplete("missing-or-invalid-field", failure.message ?: "Invalid trace field")
        }
        is IllegalArgumentException -> Incomplete("missing-or-invalid-field", failure.message ?: "Invalid trace field")
        else -> failure
    }

    private class StreamTraceValidator(
        private val scenario: JsonObject,
        contract: JsonObject,
    ) {
        private val steps = scenario.objectAt("termination").arrayAt("steps").map { it.jsonObject }
        private var rowCount = 0
        private var firstRow: JsonObject? = null
        private var pendingMiddleRow: JsonObject? = null

        private var headerError: RuntimeException? = null
        private var nautilusError: RuntimeException? = null
        private var nuclearError: RuntimeException? = null
        private var bodyError: RuntimeException? = null

        private val nautilusSession: NautilusTraceValidator.Session? = try {
            NautilusTraceValidator.Session(scenario, contract) { throw Incomplete("nautilus-transition", it) }
        } catch (failure: RuntimeException) {
            nautilusError = normalizeTraceException(failure)
            null
        }

        private val nuclearSession: NuclearTraceValidator.Session? = try {
            NuclearTraceValidator.Session(scenario, contract) { throw Incomplete("nuclear-history", it) }
        } catch (failure: RuntimeException) {
            nuclearError = normalizeTraceException(failure)
            null
        }

        private val bodySession: BodyValidatorSession? = try {
            BodyValidatorSession(
                scenario = scenario,
                contract = contract,
                steps = steps,
                nautilusTransitions = nautilusSession?.identities.orEmpty(),
                nuclearTransitions = nuclearSession?.ids.orEmpty(),
            )
        } catch (failure: RuntimeException) {
            bodyError = normalizeTraceException(failure)
            null
        }

        fun hasFailure(): Boolean =
            headerError != null || nautilusError != null || nuclearError != null || bodyError != null

        fun accept(row: JsonObject) {
            if (headerError == null) {
                try {
                    if (row.integer("schemaVersion") != 1L) throw InputError("Unknown trace schema version")
                    finite(row)
                    if (row.keys.any { it in RESERVED_RAW_RECORD_KEYS }) {
                        throw Incomplete("reserved-field", "Raw record contains normalized-layer metadata")
                    }
                } catch (failure: RuntimeException) {
                    headerError = normalizeTraceException(failure)
                }
            }
            if (nautilusError == null) {
                try {
                    nautilusSession?.accept(row)
                } catch (failure: RuntimeException) {
                    nautilusError = normalizeTraceException(failure)
                }
            }
            if (nuclearError == null) {
                try {
                    nuclearSession?.accept(row)
                } catch (failure: RuntimeException) {
                    nuclearError = normalizeTraceException(failure)
                }
            }
            if (rowCount == 0) {
                firstRow = row
            } else {
                if (rowCount >= 2 && bodyError == null) {
                    try {
                        bodySession?.acceptMiddleRow(pendingMiddleRow!!)
                    } catch (failure: RuntimeException) {
                        bodyError = normalizeTraceException(failure)
                    }
                }
                pendingMiddleRow = row
            }
            rowCount++
        }

        fun finish(): Int {
            if (rowCount == 0) throw Incomplete("missing-start", "Empty trace")
            headerError?.let { throw it }
            try {
                val startRow = firstRow!!
                val end = if (rowCount == 1) startRow else pendingMiddleRow!!
                if (startRow.text("kind") != "run-start") throw Incomplete("missing-start", "Missing run-start")
                startRow.id("runId"); startRow.text("startedAt")
                if (end.text("kind") != "run-end") throw Incomplete("missing-completion", "Missing run-end or truncated trace")
                val status = end.text("status")
                val exit = end.integer("exitCode")
                if (status == "execution-failed" || exit == 4L) throw ExecutionFailure("Recorded execution failed")
                if (exit == 64L) throw InputError("Recorded input error")
                if (status !in setOf("completed", "assertion-failed", "evidence-insufficient", "cancelled") ||
                    (status == "completed" && exit != 0L) || (status == "assertion-failed" && exit != 2L) ||
                    (status in setOf("evidence-insufficient", "cancelled") && exit != 3L)
                ) {
                    throw Incomplete("invalid-completion", "Inconsistent completion status and exit code")
                }
                if (end.required("complete") != b(true) || status == "cancelled") throw Incomplete("incomplete", "Collection is incomplete")
                if (status == "evidence-insufficient") throw Incomplete("producer-evidence-insufficient", "Producer did not establish sufficient evidence")
                if (steps.isEmpty() || end.integer("requiredSteps") != steps.size.toLong() || end.integer("observedSteps") != steps.size.toLong()) {
                    throw Incomplete("missing-step", "Completion counters do not match the independent schedule")
                }
            } catch (failure: RuntimeException) {
                throw normalizeTraceException(failure)
            }
            nautilusError?.let { throw it }
            nuclearError?.let { throw it }
            bodyError?.let { throw it }
            try {
                bodySession!!.finishBody()
            } catch (failure: RuntimeException) {
                throw normalizeTraceException(failure)
            }
            val total = rowCount
            firstRow = null
            pendingMiddleRow = null
            return total
        }
    }

    private class BodyValidatorSession(
        private val scenario: JsonObject,
        contract: JsonObject,
        private val steps: List<JsonObject>,
        private val nautilusTransitions: Set<String>,
        private val nuclearTransitions: Set<String>,
    ) {
        private val samples = mutableSetOf<String>()
        private val eventIds = mutableSetOf<String>()
        private val actionIds = mutableSetOf<String>()
        private val declaredActions = scenario.arrayAt("actions").map { it.jsonObject }
        private val declaredActionIds = declaredActions.map { it.id("actionId") }.toSet()
        private val spawnedUnits = scenario.arrayAt("units").map { it.jsonObject }
        private val unitIds = spawnedUnits.map { it.id("unitId") }.toSet()
        private val products = ProductionDeclaration.products(scenario, contract)
        private val buildings = ConstructionDeclaration.buildings(scenario, contract)
        private val conversions = UpgradeDeclaration.conversions(scenario, contract)
        private val conversionsByUnitId = conversions.groupBy { it.id("unitId") }
        private val allConversions = conversions + UnitActionDeclaration.conversions(scenario, contract)
        private val unitConversions = UnitActionDeclaration.conversions(scenario, contract)
        private val unitActionTypes = UnitActionDeclaration.types(scenario)
        private val blinkCompletions = blinkCompletions(scenario, contract)
        private val fixedActions = declaredActions.associateBy { it.id("actionId") }
        private val boostedTypes = UnitActionDeclaration.afterburnPairs(scenario).values
        private val actionClocks: IntArray = IntArray(steps.size).also { arr ->
            var now = 0
            for (i in steps.indices) {
                now = (now.toFloat() + steps[i].number("delta").toFloat() * 16.666666f).toInt()
                arr[i] = now
            }
        }
        private val automaticCooldowns: Map<String, FloatArray> = (spawnedUnits + products + buildings)
            .filter { (it["typeId"] ?: it["type"])?.jsonPrimitive?.content in unitActionTypes }
            .associate { declared ->
                val id = declared.id("unitId")
                var type = (declared["typeId"] ?: declared.required("type")).jsonPrimitive.content
                var remaining = 0f
                val changes = unitConversions.filter { it.id("unitId") == id }
                    .associateBy { it.integer("completionStepIndex") }
                val birth = declared["birthStepIndex"]?.jsonPrimitive?.long ?: -1L
                val schedule = FloatArray(steps.size)
                for (index in steps.indices) {
                    if (index.toLong() > birth) {
                        val change = changes[index.toLong()]
                        if (change != null) type = change.id("targetTypeId")
                        if (type in boostedTypes) remaining = maxOf(0f, remaining - steps[index].number("delta").toFloat())
                        if (change?.get("actionId") == JsonNull) remaining = 60f
                    }
                    schedule[index] = remaining
                }
                id to schedule
            }
        private val removals = ReclaimDeclaration.removals(scenario, contract)
        private val incomeTypes = typesLoadedBy(scenario, setOf("command-center", "economy", "economy-upgrades", "mech-engineer"))
        private val upgradeTypes = upgradeTypes(scenario)
        private val authorTypes = typesLoadedBy(scenario, setOf("author-upgrading-producer"))
        private val factoryTypes = typesLoadedBy(scenario, setOf("factory", "command-center", "author-producer", "author-upgrading-producer", "nautilus"))
        private val hasConstructionFlag = hasConstruction(scenario)
        private val scenarioId = scenario.id("scenarioId")

        private val acceptedActions = mutableSetOf<String>()
        private var sampleCount = 0
        private var time = BigDecimal.ZERO
        private var world: String? = null
        private val pendingActions = mutableListOf<JsonObject>()
        private val pendingEvents = ArrayDeque<JsonObject>()
        private var hasCurrentSample = false
        private var currentSampleId: JsonElement? = null
        private var currentStepIndex: JsonElement? = null
        private val wreckDiedAtStep = mutableMapOf<String, Long>()
        private val decayedWreckIds = mutableSetOf<String>()

        fun acceptMiddleRow(row: JsonObject) {
            if (row.text("kind") != "event" && pendingEvents.isNotEmpty()) {
                throw Incomplete("missing-event", "Missing exported event")
            }
            when (row.text("kind")) {
                "action-result" -> {
                    if (sampleCount == 0 || sampleCount > steps.size) throw Incomplete("action-order", "Action outside sampling boundary")
                    row.integer("atStep")
                    val action = row.objectAt("action")
                    val id = action.id("actionId")
                    if (!actionIds.add(id) || id !in declaredActionIds) throw Incomplete("action-identity", "Duplicate or unknown action")
                    action.integer("atStep"); action.id("actor"); action.id("unitId"); action.text("kind")
                    if (action.text("kind") == "move") point(action.objectAt("target"))
                    val result = row.objectAt("result")
                    actionResult(result)
                    if (result.text("status") == "accepted") acceptedActions += id
                    if (result.id("actionId") != id) throw Incomplete("action-identity", "Action/result ID mismatch")
                    pendingActions += result
                }
                "observation" -> {
                    val observation = row.objectAt("observation")
                    val initial = sampleCount == 0
                    if (row.text("phase") != if (initial) "initial" else "after-advance") throw Incomplete("sample-order", "Wrong sample phase")
                    if (!samples.add(observation.id("sampleId"))) throw Incomplete("duplicate-sample", "Duplicate sample ID")
                    val id = observation.id("worldId")
                    if (world != null && world != id) throw Incomplete("world-identity", "World changed within a run")
                    world = id
                    if (observation.id("scenarioId") != scenarioId) throw InputError("Scenario identity mismatch in observation")
                    val step = if (initial) 0L else steps.getOrNull(sampleCount - 1)?.integer("stepIndex")
                        ?: throw Incomplete("extra-step", "Unexpected sample beyond schedule")
                    if (observation.integer("stepIndex") != step) throw Incomplete("missing-step", "Missing, duplicate or reordered step")
                    if (!initial) time += decimal(steps[sampleCount - 1].required("delta"))
                    if (decimal(observation.required("simulationTime")).compareTo(time) != 0) throw Incomplete("time-alignment", "Simulation time differs from explicit schedule")
                    val born = ProductionDeclaration.born(products, row)
                    val built = ProductionDeclaration.born(buildings, row)
                    val removed = ProductionDeclaration.born(removals, row, "removalStepIndex")
                    val removedIds = removed.map { it.id("unitId") }.toSet()
                    val units = observation.arrayAt("units").map { it.jsonObject }
                    val observedIds = units.map { it.id("unitId") }.toSet()
                    for (u in units) {
                        if (u["alive"] == JsonPrimitive(false)) {
                            wreckDiedAtStep.putIfAbsent(u.id("unitId"), step)
                        }
                    }
                    // Battlefield wrecks deterministically decay after 45s (2,700 ticks, `ENG-P025-001` / `BattlefieldWreckRules`).
                    for ((uid, diedAt) in wreckDiedAtStep) {
                        if (uid !in observedIds && step - diedAt >= 2_700L) {
                            decayedWreckIds += uid
                        }
                    }
                    val expectedIds = (unitIds + born.map { it.id("unitId") } + built.map { it.id("unitId") }) - removedIds - decayedWreckIds
                    if (scenario.containsKey("maintenanceContract")) {
                        val registered = observation.arrayAt("reclaimedUnitIds").map { it.jsonPrimitive.content }
                        if (registered.size != removedIds.size || registered.toSet() != removedIds ||
                            removed.any { it.id("reclaimActionId") !in acceptedActions }
                        ) {
                            throw Incomplete("reclaim-identity", "Missing, premature or unknown reclaim registration")
                        }
                        for (removal in removed.filter { it.integer("removalStepIndex") == step && !initial }) {
                            if (observation.arrayAt("events").none {
                                    it.jsonObject["kind"] == s("building-reclaimed") &&
                                        it.jsonObject["unitId"] == removal["unitId"]
                                }) {
                                throw Incomplete("reclaim-event", "Removal has no formal reclaim event at its declared boundary")
                            }
                        }
                    }
                    validatePlayerSamples(scenario, observation, expectedIds)
                    if (observedIds != expectedIds || units.size != expectedIds.size) {
                        throw Incomplete("missing-object", "Missing, duplicate, early or unknown unit")
                    }
                    val unitsById = units.associateBy { it.id("unitId") }
                    if (products.isNotEmpty()) {
                        val births = observation.objectAt("production").arrayAt("units").map { it.jsonObject }
                        val expectedBorn = born.filter { it.id("unitId") !in decayedWreckIds }
                        if (births.map { it.id("unitId") }.toSet() != expectedBorn.map { it.id("unitId") }.toSet() || births.size != expectedBorn.size) {
                            throw Incomplete("production-identity", "Missing or unexpected formal production result")
                        }
                        val birthsById = births.associateBy { it.id("unitId") }
                        for (product in expectedBorn) {
                            val pid = product.id("unitId")
                            val birth = birthsById.getValue(pid)
                            if (product.id("productionActionId") !in acceptedActions || birth.id("producerId") != product.id("producerId")) {
                                throw Incomplete("production-identity", "Product differs from its accepted producer")
                            }
                            if (pid in removedIds) continue
                            val unit = unitsById.getValue(pid)
                            if (unit.id("ownerPlayerId") != product.id("owner") ||
                                unit.id("typeId") != UpgradeDeclaration.typeAt(pid, product.id("typeId"), allConversions, row)
                            ) {
                                throw Incomplete("production-identity", "Product differs from its accepted producer, owner or type")
                            }
                        }
                    }
                    if (buildings.isNotEmpty()) {
                        for (building in built) {
                            val bid = building.id("unitId")
                            if (bid in removedIds || bid in decayedWreckIds) continue
                            val unit = unitsById.getValue(bid)
                            if (building.id("buildActionId") !in acceptedActions || unit.id("ownerPlayerId") != building.id("owner") ||
                                unit.id("typeId") != UpgradeDeclaration.typeAt(bid, building.id("typeId"), conversions, row)
                            ) {
                                throw Incomplete("construction-identity", "Building differs from its accepted command")
                            }
                        }
                    }
                    for ((uid, changes) in conversionsByUnitId) {
                        val unit = unitsById[uid] ?: continue
                        val first = changes.minBy { it.integer("completionStepIndex") }
                        val completed = ProductionDeclaration.born(changes, row, "completionStepIndex")
                        if (completed.any { it.id("upgradeActionId") !in acceptedActions } || unit.id("typeId") !=
                            UpgradeDeclaration.typeAt(uid, first.id("sourceTypeId"), conversions, row)
                        ) {
                            throw Incomplete("conversion-identity", "Converted unit differs from its accepted ordinary upgrade")
                        }
                    }
                    if (unitActionTypes.isNotEmpty()) {
                        val actionObjects = (spawnedUnits + born + built)
                            .filter { (it["typeId"] ?: it["type"])?.jsonPrimitive?.content in unitActionTypes }
                        for (declared in actionObjects) {
                            val unitId = declared.id("unitId")
                            val unit = unitsById[unitId] ?: continue
                            val initialType = (declared["typeId"] ?: declared.required("type")).jsonPrimitive.content
                            val changes = unitConversions.filter { it.id("unitId") == unitId }
                            if (unit.id("typeId") != UpgradeDeclaration.typeAt(unitId, initialType, changes, row)) {
                                throw Incomplete("unit-action-identity", "Unit form differs from its independent conversion boundary")
                            }
                            val completed = ProductionDeclaration.born(changes, row, "completionStepIndex")
                            if (completed.any { it["actionId"] != JsonNull && it.id("actionId") !in acceptedActions }) {
                                throw Incomplete("unit-action-identity", "Conversion has no accepted unit action")
                            }
                            if (initialType.startsWith("mechBunker")) {
                                validateBunkerQueue(unit, declaredActions, acceptedActions, changes, step, initial)
                                continue
                            }
                            val now = if (initial) 0 else actionClocks[step.toInt()]
                            val cooldownEnd = completed.filter { change ->
                                change["actionId"] != JsonNull &&
                                    fixedActions[change.id("actionId")]?.get("actionName") == s("afterBurn")
                            }.maxOfOrNull { actionClocks[it.integer("completionStepIndex").toInt()] + 25000 }
                            val remaining = maxOf(0, (cooldownEnd ?: now) - now)
                            if (unit.objectAt("unitActions").objectAt("actions").objectAt("afterBurn")["cooldownRemaining"] != n(remaining)) {
                                throw Incomplete("unit-action-cooldown", "Cooldown differs from the independent integer action clock")
                            }
                            val automatic = if (initial) 0.0 else automaticCooldowns.getValue(unitId)[step.toInt()].toDouble()
                            if (unit.objectAt("unitActions").number("automaticCooldown") != automatic) {
                                throw Incomplete("unit-action-cooldown", "Automatic cooldown differs from the declared conversion and input schedule")
                            }
                        }
                    }
                    val blinkAtStep = if (initial) emptyList() else blinkCompletions[step].orEmpty()
                    var expectedActionEvents = if (initial) emptyList() else unitConversions.filter {
                        it.integer("completionStepIndex") == step
                    }.map {
                        it.id("unitId") to if (it["actionId"] == JsonNull) "unit-action-automatic" else "unit-action-completed"
                    }
                    expectedActionEvents += blinkAtStep.map { it.id("unitId") to "unit-action-completed" }
                    for (declared in blinkAtStep) {
                        val actionId = declared.id("actionId")
                        if (actionId !in acceptedActions) {
                            throw Incomplete("blink-completion", "A Blink completion has no accepted command")
                        }
                        val action = fixedActions.getValue(actionId)
                        if (action["actionName"] == s("blink")) {
                            val caster = unitsById.getValue(action.id("unitId"))
                            val target = action.objectAt("target")
                            val location = caster.objectAt("position")
                            if (listOf("x", "y").any { location.number(it).toFloat() != target.number(it).toFloat() } ||
                                observation.arrayAt("events").none {
                                    it.jsonObject["kind"] == s("teleported") && it.jsonObject["unitId"] == action["unitId"]
                                }) {
                                throw Incomplete("blink-completion", "The unit did not teleport to the declared ground point")
                            }
                        }
                    }
                    val actualActionEvents = observation.arrayAt("events").map { it.jsonObject }.filter {
                        it["unitId"]?.jsonPrimitive?.content !in nautilusTransitions + nuclearTransitions &&
                            it["kind"] in setOf(s("unit-action-completed"), s("unit-action-automatic"))
                    }.map { it.id("unitId") to it.text("kind") }
                    if (expectedActionEvents.sortedBy { it.first } != actualActionEvents.sortedBy { it.first }) {
                        throw Incomplete("unit-action-event", "Missing, premature or undeclared unit action completion")
                    }
                    units.forEach { validateUnitSample(it, scenario, initial = row["phase"] == s("initial")) }
                    validateTransportSamples(units, scenario)
                    validateBallisticSamples(observation, scenario, units)
                    validateSubmarineProjectiles(observation, scenario, units)
                    validateAmphibiousProjectiles(observation, scenario, units)
                    validateAaBeamProjectiles(observation, scenario, units)
                    if (hasConstructionFlag) validateConstructionSample(scenario, observation, units, built)
                    if (incomeTypes.isNotEmpty()) {
                        val incomes = observation.arrayAt("incomeStates").map { it.jsonObject }
                        val registered = spawnedUnits + born + built
                        val expectedIncome = registered.filter {
                            val type = (it["typeId"] ?: it.required("type")).jsonPrimitive.content
                            UpgradeDeclaration.typeAt(it.id("unitId"), type, conversions, row) in incomeTypes
                        }.map { it.id("unitId") }.toSet() - decayedWreckIds
                        if (incomes.size != expectedIncome.size || incomes.map { it.id("unitId") }.toSet() != expectedIncome) {
                            throw Incomplete("income-state", "Missing or extra income phase")
                        }
                        incomes.forEach { it.number("elapsed") }
                    }
                    if (upgradeTypes.isNotEmpty()) {
                        val queues = observation.objectAt("upgrades")
                        val registered = spawnedUnits
                            .filter { it.id("type") in upgradeTypes - authorTypes }.map { it.id("unitId") }.toSet() +
                            built.filter { it.id("typeId") in upgradeTypes - authorTypes }.map { it.id("unitId") } +
                            units.filter { it.id("typeId") in authorTypes }.map { it.id("unitId") }
                        if (queues.keys != registered) throw Incomplete("missing-upgrades", "Missing or extra registered upgrade queue")
                        validateUpgradeItems(queues, true)
                    }
                    if (scenario.containsKey("economyContract")) {
                        val state = observation.objectAt("economy")
                        val balances = state.objectAt("balances")
                        if (balances.keys != scenario.objectAt("economyContract").objectAt("initialBalances").keys) {
                            throw Incomplete("missing-economy", "Missing player balance")
                        }
                        balances.keys.forEach { balances.integer(it) }
                        if (incomeTypes.isNotEmpty()) {
                            val precise = state.objectAt("preciseBalances")
                            if (precise.keys != balances.keys) throw Incomplete("missing-economy", "Missing precise account")
                            precise.keys.forEach { precise.number(it) }
                        }
                        val queues = state.objectAt("queues")
                        val registeredFactories = (spawnedUnits.filter { it.id("type") in factoryTypes }.map { it.id("unitId") } +
                            (born + built).filter { it.id("typeId") in factoryTypes }.map { it.id("unitId") }).toSet()
                        if (queues.keys != registeredFactories) throw Incomplete("missing-economy", "Missing or extra registered factory queue")
                        queues.values.forEach { queue ->
                            queue.jsonArray.forEach { element ->
                                val item = element.jsonObject
                                item.id("typeId"); item.id("unitNonce"); item.number("progress"); item.integer("cost"); item.number("rate")
                            }
                        }
                    }
                    val results = observation.arrayAt("actionResults").map { it.jsonObject.also(::actionResult) }
                    if (results != pendingActions) throw Incomplete("action-order", "Observation action results differ from submitted records")
                    pendingActions.clear()
                    pendingEvents.clear()
                    observation.arrayAt("events").forEach { pendingEvents.addLast(it.jsonObject.also(::event)) }
                    hasCurrentSample = true
                    currentSampleId = observation.required("sampleId")
                    currentStepIndex = observation.required("stepIndex")
                    sampleCount++
                }
                "event" -> {
                    if (!eventIds.add(row.id("eventId"))) throw Incomplete("duplicate-event", "Duplicate event ID")
                    if (!hasCurrentSample || row.required("sampleId") != currentSampleId || row.required("stepIndex") != currentStepIndex) {
                        throw Incomplete("event-order", "Event does not reference the current sample")
                    }
                    val value = row.objectAt("event").also(::event)
                    if (pendingEvents.firstOrNull() != value) throw Incomplete("event-order", "Unexpected or reordered exported event")
                    pendingEvents.removeFirst()
                }
                else -> throw Incomplete("record-order", "Unknown, repeated or misplaced record kind")
            }
        }

        fun finishBody() {
            if (sampleCount != steps.size + 1 || pendingActions.isNotEmpty()) {
                throw Incomplete("missing-step", "Sampling plan or action collection is incomplete")
            }
            if (pendingEvents.isNotEmpty()) throw Incomplete("missing-event", "Missing exported event at end")
            if (actionIds != declaredActionIds) throw Incomplete("missing-action", "Missing declared action result")
        }
    }

    private fun upgradeTypes(scenario: JsonObject) = typesLoadedBy(scenario, setOf("turret-upgrades", "turret-construction")) +
        typesLoadedBy(scenario, setOf("economy-upgrades")).filter { it.endsWith("T1") || it.endsWith("T2") } +
        typesLoadedBy(scenario, setOf("author-upgrading-producer"))

    private fun hasConstruction(scenario: JsonObject) = scenario.containsKey("maintenanceContract") ||
        typesLoadedBy(scenario, setOf("repair-bay", "mech-engineer")).isNotEmpty() ||
        scenario.arrayAt("actions").any { it.jsonObject.text("kind") == "build" }

    private fun validateConstructionSample(scenario: JsonObject, observation: JsonObject, units: List<JsonObject>, built: List<JsonObject>) {
        val construction = observation.objectAt("construction")
        construction.integer("clock")
        val buildings = construction.arrayAt("buildings").map { it.jsonObject }
        if (buildings.map { it.id("unitId") }.toSet() != built.map { it.id("unitId") }.toSet() || buildings.size != built.size)
            throw Incomplete("construction-identity", "Missing or unexpected constructed result")
        buildings.forEach { element ->
            val building = element.jsonObject
            building.id("unitId"); building.integer("objectId"); building.text("updateKey"); building.number("progress")
        }
        val builderTypes = typesLoadedBy(scenario, setOf("builder", "constructor", "repair-bay", "mech-engineer"))
        val expectedWorkers = units.filter { it.id("typeId") in builderTypes }.map { it.id("unitId") }.toSet()
        val workers = construction.arrayAt("workers").map { it.jsonObject }
        if (workers.size != expectedWorkers.size || workers.map { it.id("unitId") }.toSet() != expectedWorkers)
            throw Incomplete("construction-workers", "Incomplete worker diagnostics")
        workers.forEach { worker ->
            listOf("elapsed", "preparation").forEach { worker.number(it) }
            listOf("retryTime", "singleNodePathCount", "qBeforeDispatch").forEach { worker.integer(it) }
            listOf("working", "previousTargetActive", "movementRequested").forEach { booleanField(worker, it) }
            listOf("logicalRequestX", "logicalRequestY").forEach { field -> worker.required(field).let { if (it != JsonNull) worker.number(field) } }
            listOf("pendingPathNodeCounts", "consumedPathNodeCounts").forEach { field -> worker.arrayAt(field).forEach { value ->
                obj("value" to value).integer("value")
            } }
        }
        val nonces = construction.objectAt("nonces")
        val expectedNonces = built.groupBy { it.id("owner") }.mapValues { (_, declarations) -> declarations.map { it.id("buildingNonce") }.toSet() }
        if (nonces.keys != expectedNonces.keys) throw Incomplete("construction-nonces", "Missing construction nonce owner")
        nonces.forEach { (owner, values) ->
            val ids = values.jsonArray.map { obj("nonce" to it).id("nonce") }
            if (ids.size != ids.distinct().size || ids.toSet() != expectedNonces.getValue(owner))
                throw Incomplete("construction-nonces", "Incomplete or unknown construction nonce")
        }
    }

    private fun typesLoadedBy(scenario: JsonObject, loaders: Set<String>) =
        ScenarioDeclaration.unitReferences(scenario.objectAt("content")).filter { it["loader"]?.jsonPrimitive?.content in loaders }
            .map { it.id("id") }.toSet()

    private fun validateTransportSamples(units: List<JsonObject>, scenario: JsonObject) {
        val nautilusTypes = typesLoadedBy(scenario, setOf("nautilus"))
        val authored = ScenarioDeclaration.transportTypes(scenario)
        val types = typesLoadedBy(scenario, setOf("hovercraft", "dropship")) + nautilusTypes + authored.keys
        if (types.isEmpty()) return
        fun invalid(reason: String): Nothing = throw Incomplete("transport-state", reason)
        fun number(value: JsonElement?, name: String): Double {
            val literal = value as? JsonPrimitive
            val result = literal?.doubleOrNull
            if (literal == null || literal.isString || result == null || !result.isFinite() || !result.toFloat().isFinite())
                invalid("Invalid transport $name")
            return result
        }
        fun id(value: JsonElement?): String {
            val literal = value as? JsonPrimitive
            if (literal == null || !literal.isString || literal.content.isBlank()) invalid("Invalid transport unit reference")
            return literal.content
        }
        val byId = units.associateBy { it.id("unitId") }
        val carried = mutableSetOf<String>()
        for (unit in units) {
            if (!unit.containsKey("carriedBy") || !unit.containsKey("transportExit")) invalid("Missing transport relation fields")
            val state = unit["transport"]
            if (unit.id("typeId") !in types) {
                if (state != null && state != JsonNull) invalid("Transport state on unsupported unit")
            } else {
                val cargo = state as? JsonObject ?: invalid("Missing carrier state")
                if (cargo.keys != setOf("passengerIds", "passengerCount", "occupiedSlots", "capacity", "unloading", "unloadRemaining", "canUnload"))
                    invalid("Incomplete or unapproved carrier fields")
                number(unit["height"], "height")
                val manifest = cargo["passengerIds"] as? JsonArray ?: invalid("Missing manifest")
                val passengers = manifest.map(::id)
                val nautilus = unit.id("typeId") in nautilusTypes
                val settings = authored[unit.id("typeId")]
                val capacity = settings?.integer("capacity") ?: if (nautilus) 3L else 4L
                val unloadTicks = settings?.integer("unloadTicks") ?: 30L
                val slotLimit = if (nautilus) 4L else capacity
                if (passengers.distinct().size != passengers.size || cargo["passengerCount"] != n(passengers.size) || cargo["capacity"] != n(capacity))
                    invalid("Invalid manifest count or capacity")
                val slots = number(cargo["occupiedSlots"], "occupiedSlots")
                if (slots !in 0.0..slotLimit.toDouble() || slots % 1.0 != 0.0 || passengers.isEmpty() && slots != 0.0)
                    invalid("Invalid occupied slots")
                if (nautilus && (slots != passengers.size.toDouble() || unit.id("typeId") != "nautilusSubmarineSurface" && (cargo["unloading"] != b(false) ||
                    cargo["canUnload"] != b(false)))
                    )
                    invalid("Submerged production must retain its single-slot products")
                if (cargo["unloading"] !in setOf(b(true), b(false)) || cargo["canUnload"] !in setOf(b(true), b(false)) ||
                    number(cargo["unloadRemaining"], "unloadRemaining") !in 0.0..unloadTicks.toDouble()) invalid("Invalid unload controls")
                if (cargo["canUnload"] == b(true) && (passengers.isEmpty() || cargo["unloading"] == b(true) || unit["alive"] != b(true)))
                    invalid("Impossible unload eligibility")
                for (passengerId in passengers) {
                    val passenger = byId[passengerId] ?: invalid("Unknown passenger")
                    if (!carried.add(passengerId) || passengerId == unit.id("unitId") || passenger["carriedBy"] != unit["unitId"] ||
                        passenger["ownerPlayerId"] != unit["ownerPlayerId"] || passenger.id("typeId") in types)
                        invalid("Inconsistent passenger relation")
                    if (nautilus && passenger.id("typeId") !in typesLoadedBy(scenario, setOf("hover-tank")))
                        invalid("Unqualified Nautilus product")
                }
            }
            val exit = unit["transportExit"]
            if (exit != JsonNull) {
                val fields = exit as? JsonObject ?: invalid("Invalid exit state")
                if (fields.keys != setOf("previousCarrierId", "remaining") || number(fields["remaining"], "remaining") !in Double.MIN_VALUE..45.0 ||
                    byId[id(fields["previousCarrierId"])]?.id("typeId") !in types)
                    invalid("Invalid exit reference or lifetime")
            }
        }
        for (unit in units) {
            val parent = unit["carriedBy"]
            if (parent != JsonNull) {
                if (id(parent) !in byId || unit.id("unitId") !in carried) invalid("Orphan passenger")
            } else if (unit.id("unitId") in carried) invalid("Missing passenger parent")
        }
    }

    private fun validateBallisticSamples(observation: JsonObject, scenario: JsonObject, units: List<JsonObject>) {
        val types = typesLoadedBy(scenario, setOf("battleship"))
        if (types.isEmpty()) return
        val sources = units.filter { it.id("typeId") in types }.map { it.id("unitId") }.toSet()
        fun invalid(reason: String): Nothing = throw Incomplete("ballistic-state", reason)
        fun validate(shot: JsonObject) {
            if ((shot["sourceUnitId"] as? JsonPrimitive)?.content !in sources) return
            val name = shot["sourceWeaponName"] as? JsonPrimitive
            if (name?.isString != true || name.content !in setOf("1", "2", "3", "4", "5")) invalid("Missing or unknown naval source weapon")
            val state = shot["ballistic"]
            if (name.content !in setOf("4", "5")) {
                if (state != null && state != JsonNull) invalid("Unexpected ballistic state on a non-ballistic naval weapon")
                return
            }
            if (state !is JsonObject || state.keys != setOf("speed", "reachedApex", "rawAz")) invalid("Incomplete or unapproved ballistic state fields")
            for (field in listOf("speed", "rawAz")) {
                val value = state[field] as? JsonPrimitive
                val number = value?.doubleOrNull
                if (value == null || value.isString || number == null || !number.isFinite() || !number.toFloat().isFinite() ||
                    field == "speed" && number < 0.0) invalid("Invalid ballistic $field")
            }
            if (state["reachedApex"] !in setOf(b(true), b(false))) invalid("Expected a ballistic apex boolean")
            if (listOf("ground", "missile").any { shot[it] != null && shot[it] != JsonNull })
                invalid("Incompatible ballistic projectile profiles")
        }
        observation.arrayAt("projectiles").forEach { validate(it.jsonObject) }
        observation.arrayAt("projectileEvents").forEach { validate(it.jsonObject.objectAt("projectile")) }
    }

    private fun validateUnitSample(unit: JsonObject, scenario: JsonObject, observer: String? = null, initial: Boolean = false) {
        if (unit.keys.any { it in setOf("owner", "type", "rawMovementState") }) throw Incomplete("reserved-field", "Raw unit contains normalization aliases")
        unit.id("unitId"); unit.id("ownerPlayerId"); unit.id("typeId"); point(unit.objectAt("position"))
        listOf("heading", "speed", "angularVelocity").forEach { unit.number(it) }
        unit.required("moveTarget").let { if (it != JsonNull) point(it.jsonObject) }
        unit.arrayAt("pathPoints").forEach { point(it.jsonObject) }
        val mechLegCount = when (unit.id("typeId")) {
            in typesLoadedBy(scenario, setOf("mech")) -> 2
            in typesLoadedBy(scenario, setOf("mech-heavy", "mech-bunker", "mech-engineer")) -> 4
            "nautilusSubmarineSurface", "nautilusSubmarineLand", "robotCrab", "robotCrabWater" -> 6
            else -> null
        }
        if (mechLegCount != null) validateMechPose(unit.objectAt("mechPose"), mechLegCount)
        validateShieldSample(unit, unit.id("typeId") in typesLoadedBy(scenario, setOf("mech-heavy")) || unit.id("typeId") == "mechBunkerDeployed")
        if (unit.id("typeId") in typesLoadedBy(scenario, setOf("helicopter", "dropship"))) validateFlightPose(unit)
        val aaBeam = unit.id("typeId") in typesLoadedBy(scenario, setOf("aa-beam-gunship"))
        if (aaBeam) {
            val boosted = unit.id("typeId") in UnitActionDeclaration.afterburnPairs(scenario).values
            validateRotorlessFlight(unit, 6.0, if (boosted) null else .5, "aa-beam-state")
            validateUnitActions(unit, observer, boosted)
        }
        else if (unit.id("typeId") in typesLoadedBy(scenario, setOf("bomber"))) {
            validateRotorlessFlight(unit, 3.0, 1.0, "bomber-state")
            if (unit["unitActions"] != null && unit["unitActions"] != JsonNull)
                throw Incomplete("unit-action-state", "Bomber has no unit actions")
        }
        else if (unit.id("typeId") in typesLoadedBy(scenario, setOf("mech-bunker"))) {
            validateUnitActions(unit, observer)
            if (unit["energy"] != null && unit["energy"] != JsonNull)
                throw Incomplete("unit-action-state", "Bunker cannot expose weapon energy")
        }
        else if (unit.id("typeId") in typesLoadedBy(scenario, setOf("nautilus"))) {
            val energy = unit["energy"] as? JsonObject ?: throw Incomplete("nautilus-state", "Missing Nautilus energy")
            val current = aaNumber(energy["current"])
            if (energy.keys != setOf("current", "maximum", "recharging") || current !in 0.0..6.0 ||
                aaNumber(energy["maximum"]) != 6.0 || energy["recharging"] !in setOf(b(true), b(false)) ||
                energy["recharging"] == b(true) && current >= 6.0 || energy["recharging"] == b(false) && current < 1.0 ||
                unit["flightPose"] != null && unit["flightPose"] != JsonNull)
                throw Incomplete("nautilus-state", "Invalid Nautilus energy or recharge lock")
            validateUnitActions(unit, observer)
        }
        else if (unit.id("typeId") in typesLoadedBy(scenario, setOf("scout-bot"))) {
            val energy = unit["energy"] as? JsonObject ?: throw Incomplete("scout-state", "Missing scout energy")
            if (energy.keys != setOf("current", "maximum", "recharging") || aaNumber(energy["maximum"]) != 1.0 ||
                aaNumber(energy["current"]) !in 0.0..1.0 || energy["recharging"] != b(false))
                throw Incomplete("scout-state", "Invalid scout energy")
            validateUnitActions(unit, observer)
        }
        else if (unit.id("typeId") in typesLoadedBy(scenario, setOf("nuclear-silo"))) {
            if (observer != null && unit.id("ownerPlayerId") != observer && unit["unitActions"] != null && unit["unitActions"] != JsonNull)
                throw Incomplete("nuclear-state", "Enemy stock and queue must remain private")
            if (unit.number("nuclearDoors") !in 0.0..1.0)
                throw Incomplete("nuclear-state", "Invalid door pose")
        }
        else if (unit.id("typeId") in ScenarioDeclaration.blinkTypes(scenario)) validateBlinkState(unit, observer)
        else {
            if (unit["energy"] != null && unit["energy"] != JsonNull)
                throw Incomplete("aa-beam-state", "Weapon energy on an unsupported unit")
            if (unit["unitActions"] != null && unit["unitActions"] != JsonNull)
                throw Incomplete("unit-action-state", "Unit actions on an unsupported unit")
        }
        if (unit.id("typeId") in typesLoadedBy(scenario, setOf("submarine"))) validateSubmarine(unit, observer, initial)
        else if (unit["submarine"] != null && unit["submarine"] != JsonNull)
            throw Incomplete("submarine-state", "Submarine state on an unsupported unit")
        if (unit.id("typeId") in typesLoadedBy(scenario, setOf("amphibious-jet"))) validateAmphibious(unit, observer)
        else if (unit["amphibiousJet"] != null && unit["amphibiousJet"] != JsonNull)
            throw Incomplete("amphibious-state", "Amphibious state on an unsupported unit")
        if (unit.id("typeId") in typesLoadedBy(scenario, setOf("battleship", "water-combat", "submarine"))) validateWaterPose(unit)
        if (unit.id("typeId") in typesLoadedBy(scenario, setOf("underwater-target"))) {
            val height = unit["height"] as? JsonPrimitive
            if (height == null || height.isString || height.doubleOrNull != -8.0 ||
                listOf("mechPose", "flightPose", "waterPose").any { unit[it] != null && unit[it] != JsonNull })
                throw Incomplete("underwater-target", "Expected the complete fixed-depth target height without another locomotion pose")
        }
        if (hasConstruction(scenario)) {
            unit.number("constructionProgress")
            unit.required("constructionTargetId").let { if (it != JsonNull) unit.id("constructionTargetId") }
        }
        if (scenario.containsKey("maintenanceContract")) {
            val tasks = unit.arrayAt("tasks").map { it.jsonObject }
            if (tasks.size > 29 || tasks.map { it.id("actionId") }.distinct().size != tasks.size)
                throw Incomplete("maintenance-tasks", "Invalid worker task queue")
            tasks.forEach(::validateUnitTaskSample)
        }
        if (unit.text("movementState") !in setOf("IDLE", "MOVING", "DECELERATING", "BLOCKED")) throw Incomplete("invalid-field", "Unknown movement state")
        if (scenario.containsKey("combatContract") || scenario.containsKey("economyContract")) {
            for (field in listOf("health", "maxHealth")) unit.required(field).let { if (it != JsonNull) unit.number(field) }
            if ((unit["health"] == JsonNull) != (unit["maxHealth"] == JsonNull)) throw Incomplete("invalid-field", "Partial durability sample")
            unit.required("attackTargetId").let { if (it != JsonNull) unit.id("attackTargetId") }
            booleanField(unit, "alive")
            unit.required("pointDefense").let { if (it != JsonNull) {
                val defense = it.jsonObject
                defense.number("energy"); booleanField(defense, "exhausted")
            } }
        }
    }

    private fun validateAmphibious(unit: JsonObject, observer: String?) {
        fun invalid(reason: String): Nothing = throw Incomplete("amphibious-state", reason)
        val state = unit["amphibiousJet"] as? JsonObject ?: invalid("Missing native amphibious state")
        if (state.keys != setOf("flyingIntent", "verticalSpeed", "underwater", "surfacePresentation", "movementType",
                "maximumSpeed", "attackRange", "wingFold", "phase", "sinkSpeed", "settled", "canDive"))
            invalid("Incomplete or unapproved amphibious fields")
        fun number(value: JsonElement?, name: String): Double {
            val literal = value as? JsonPrimitive
            val result = literal?.doubleOrNull
            if (literal == null || literal.isString || result == null || !result.isFinite() || !result.toFloat().isFinite())
                invalid("Invalid amphibious $name")
            return result
        }
        val height = number(unit["height"], "height")
        val underwater = height < -1.0
        if (state["underwater"] != b(underwater)) invalid("Underwater category differs from actual height")
        for (key in listOf("surfacePresentation", "settled"))
            if (state[key] !in setOf(b(true), b(false))) invalid("Invalid $key boolean")
        if (number(state["wingFold"], "wingFold") !in 0.0..1.0 ||
            number(state["phase"], "phase") !in 0.0..360.0 || number(state["sinkSpeed"], "sinkSpeed") < 0.0)
            invalid("Invalid amphibious motion state")
        val water = state["movementType"] == s("WATER")
        if (state["movementType"] !in setOf(s("AIR"), s("WATER"))) invalid("Invalid amphibious movement type")
        if (number(state["maximumSpeed"], "maximumSpeed") != (if (underwater) .4 else 1.4) ||
            number(state["attackRange"], "attackRange") != (if (water) 100.0 else 170.0))
            invalid("Speed or range differs from actual physical state")
        if (listOf("flightPose", "waterPose", "submarine").any { unit[it] != null && unit[it] != JsonNull })
            invalid("Incompatible locomotion pose")
        if (observer == null || observer == unit.id("ownerPlayerId")) {
            if (state["flyingIntent"] !in setOf(b(true), b(false)) || state["canDive"] !in setOf(b(true), b(false)))
                invalid("Missing owner intent or dive eligibility")
            if (number(state["verticalSpeed"], "verticalSpeed") !in 0.0..0.6) invalid("Invalid vertical speed")
            if (water != (state["flyingIntent"] == b(false) || height < 0.0)) invalid("Movement differs from height and intent")
            if (state["canDive"] == b(true) && (state["flyingIntent"] != b(true) || unit["alive"] != b(true) || unit.number("constructionProgress") < 1.0))
                invalid("Invalid dive eligibility")
        } else if (listOf("flyingIntent", "verticalSpeed", "canDive").any { state[it] != JsonNull })
            invalid("Enemy amphibious controls must be redacted")
    }

    private fun validateAmphibiousProjectiles(sample: JsonObject, scenario: JsonObject, units: List<JsonObject>, player: Boolean = false) {
        val types = typesLoadedBy(scenario, setOf("amphibious-jet"))
        if (types.isEmpty()) return
        fun invalid(reason: String): Nothing = throw Incomplete("amphibious-projectile", reason)
        fun finite(value: JsonElement?): Boolean {
            val literal = value as? JsonPrimitive ?: return false
            return !literal.isString && literal.doubleOrNull?.let { it.isFinite() && it.toFloat().isFinite() } == true
        }
        fun validate(shot: JsonObject) {
            val source = shot["sourceUnitId"]?.jsonPrimitive?.contentOrNull
            val sourceUnit = units.singleOrNull { it["unitId"] == source?.let(::s) }
            val expected = sourceUnit?.id("typeId") in types
            val style = shot["appearance"]
            val line = shot["lightning"]
            if (style != s("AMPHIBIOUS_LIGHTNING")) {
                if (expected || line != null && line != JsonNull) invalid("Invalid native lightning appearance")
                return
            }
            if (sourceUnit != null && !expected) invalid("Lightning on an unsupported source")
            val segment = line as? JsonObject ?: invalid("Missing lightning geometry")
            if (segment.keys != setOf("end", "endHeight")) invalid("Unapproved lightning geometry fields")
            val end = segment["end"] as? JsonObject ?: invalid("Missing lightning endpoint")
            if (end.keys != setOf("x", "y") || !finite(end["x"]) || !finite(end["y"]) || !finite(segment["endHeight"]))
                invalid("Invalid lightning endpoint")
            if (!player && (shot["sourceWeaponName"] !in setOf(s("left"), s("right")) ||
                listOf("ground", "missile", "ballistic", "areaExpansion").any { shot[it] != null && shot[it] != JsonNull }))
                invalid("Invalid lightning launch profile")
        }
        sample.arrayAt("projectiles").forEach { validate(it.jsonObject) }
        sample.arrayAt("projectileEvents").forEach {
            validate(if (player) it.jsonObject else it.jsonObject.objectAt("projectile"))
        }
    }

    private fun aaNumber(value: JsonElement?): Double {
        val literal = value as? JsonPrimitive
        val number = literal?.doubleOrNull
        if (literal == null || literal.isString || number == null || !number.isFinite() || !number.toFloat().isFinite())
            throw Incomplete("aa-beam-state", "Expected finite AA beam number")
        return number
    }

    private fun validateBunkerQueue(unit: JsonObject, actions: List<JsonObject>, accepted: Set<String>,
                                   changes: List<JsonObject>, step: Long, initial: Boolean) {
        val pending = if (initial) null else actions.singleOrNull { action ->
            action["kind"] == s("unit-action") && action.id("unitId") == unit.id("unitId") &&
                action.id("actionId") in accepted && action.integer("atStep") <= step &&
                changes.none { it["actionId"] == action["actionId"] && it.integer("completionStepIndex") <= step }
        }
        val state = unit.objectAt("unitActions")
        if (state.number("automaticCooldown") != 0.0) throw Incomplete("bunker-queue", "Bunker has no automatic action timer")
        val name = if (unit.id("typeId") == "mechBunker") "deploy" else "undeploy"
        val entry = state.objectAt("actions").objectAt(name)
        if (entry.integer("cooldownRemaining") != 0L) throw Incomplete("bunker-queue", "Bunker has no action cooldown")
        if (pending == null) {
            if (entry["progress"] != JsonNull || entry["queueIndex"] != JsonNull)
                throw Incomplete("bunker-queue", "Queue without an accepted pending command")
        } else {
            var progress = 0f
            repeat((step - pending.integer("atStep") + 1).toInt()) { progress += if (name == "deploy") .006f else .010f }
            if (entry["queueIndex"] != n(0) || entry.number("progress") != JsonPrimitive(progress).double)
                throw Incomplete("bunker-queue", "Progress differs from accepted command and independent float schedule")
        }
    }

    private fun blinkCompletions(scenario: JsonObject, contract: JsonObject): Map<Long, List<JsonObject>> {
        val rows = contract["blinkCompletions"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        if (rows.isEmpty()) return emptyMap()
        val known = ScenarioDeclaration.blinkTypes(scenario)
        val spawns = scenario.arrayAt("units").map { it.jsonObject }.associateBy { it.id("unitId") }
        val commands = scenario.arrayAt("actions").map { it.jsonObject }.associateBy { it.id("actionId") }
        val used = mutableSetOf<String>()
        val stepCount = scenario.objectAt("termination").arrayAt("steps").size
        for (row in rows) {
            if (row.keys != setOf("actionId", "unitId", "completionStepIndex")) throw InputError("Invalid Blink completion")
            val id = row.id("actionId")
            val unitId = row.id("unitId")
            val spawn = spawns[unitId]
            val command = commands[id] ?: throw InputError("Missing Blink command")
            if (!used.add(id) || spawn?.id("type") !in known || command.id("unitId") != unitId ||
                command.id("actor") != spawn?.id("owner") || command["kind"] != s("unit-action") ||
                command["actionName"] !in setOf(s("addBlink"), s("blink")) || command["cancelQueued"] != b(false) ||
                row.integer("completionStepIndex") !in command.integer("atStep") until stepCount.toLong())
                throw InputError("Invalid Blink command or completion boundary")
        }
        return rows.groupBy { it.integer("completionStepIndex") }
    }

    private fun validateBlinkState(unit: JsonObject, observer: String?) {
        fun invalid(): Nothing = throw Incomplete("blink-state", "Invalid or undisclosed Blink action state")
        val value = unit["unitActions"]
        if (observer != null && observer != unit.id("ownerPlayerId")) {
            if (value != null && value != JsonNull) invalid()
            return
        }
        val state = value as? JsonObject ?: invalid()
        val actions = state["actions"] as? JsonObject ?: invalid()
        val names = setOf("addBlink", "blink")
        if (state.keys - "queue" != setOf("actions", "automaticCooldown") || state["automaticCooldown"] != n(0f) ||
            actions.size != 1 || actions.keys.any { it !in names }) invalid()
        val action = actions.values.single() as? JsonObject ?: invalid()
        if (action.keys != setOf("queueIndex", "progress", "cooldownRemaining", "available") ||
            action["available"] !in setOf(b(true), b(false)) ||
            (action["cooldownRemaining"] as? JsonPrimitive)?.intOrNull?.let { it < 0 } != false) invalid()
        val queue = state["queue"]?.jsonArray.orEmpty()
        if (queue.isEmpty()) {
            if (action["queueIndex"] != JsonNull || action["progress"] != JsonNull) invalid()
        } else {
            val item = queue.singleOrNull() as? JsonObject ?: invalid()
            val name = actions.keys.single()
            if (item.keys - "target" != setOf("name", "progress") || item["name"] != s(name) ||
                action["queueIndex"] != n(0) || item["progress"] != action["progress"] ||
                aaNumber(item["progress"]) !in 0.0..<1.0 || action["available"] != b(false)) invalid()
            if (name == "blink") point(item["target"] as? JsonObject ?: invalid())
            else if (item["target"] != null && item["target"] != JsonNull) invalid()
        }
    }

    private fun validateUnitActions(unit: JsonObject, observer: String?, boosted: Boolean = false) {
        fun invalid(reason: String): Nothing = throw Incomplete("unit-action-state", reason)
        val raw = unit["unitActions"]
        if (observer != null && unit.id("ownerPlayerId") != observer) {
            if (raw != null && raw != JsonNull) invalid("Enemy action state must remain private")
            return
        }
        val state = raw as? JsonObject ?: invalid("Missing owner custom action state")
        val mother = unit.id("typeId") in setOf("nautilusSubmarine", "nautilusSubmarineSurface", "nautilusSubmarineLand")
        val queueFields = if (mother) setOf("queue", "stockpile") else emptySet()
        if (state.keys != setOf("actions", "automaticCooldown") + queueFields ||
            aaNumber(state["automaticCooldown"]) !in 0.0..60.0)
            invalid("Invalid automatic action cooldown")
        val actions = state["actions"] as? JsonObject ?: invalid("Missing action entries")
        val names = if (boosted) setOf("afterBurn", "cancelBurn") else when (unit.id("typeId")) {
            "mechBunker" -> setOf("deploy")
            "mechBunkerDeployed" -> setOf("undeploy")
             "nautilusSubmarine" -> setOf("surface", "buildAntiNuke")
            "nautilusSubmarineSurface" -> setOf("dive", "launchScoutBot", "buildAntiNuke")
            "nautilusSubmarineLand" -> setOf("launchScoutBot", "buildAntiNuke")
            "robotCrab", "robotCrabWater" -> emptySet()
            else -> setOf("afterBurn")
        }
        if (actions.keys != names) invalid("Missing or unapproved player action")
        val queued = if (mother) state.arrayAt("queue").map { rawItem ->
            val item = rawItem as? JsonObject ?: invalid("Invalid paid queue item")
            if (aaNumber(item["progress"]) !in 0.0..<1.0) invalid("Invalid paid progress")
            when (item["name"]) {
                s("launchScoutBot") -> {
                    if (item.keys != setOf("name", "progress", "target")) invalid("Invalid scout launch queue")
                    point(item.objectAt("target"))
                }
                s("buildAntiNuke") -> if (item.keys - "target" != setOf("name", "progress") ||
                    item["target"]?.let { it != JsonNull } == true) invalid("Invalid interceptor production queue")
                else -> invalid("Unknown paid queue item")
            }
            item
        } else emptyList()
        val ammunition = queued.filter { it["name"] == s("buildAntiNuke") }
        val scouts = queued.filter { it["name"] == s("launchScoutBot") }
        val stockpile = if (mother) state.integer("stockpile") else 0L
        if (stockpile !in 0L..4L || stockpile + ammunition.size > 4 || scouts.size > 1)
            invalid("Invalid stockpile or paid queue limit")
        for ((name, items) in listOf("buildAntiNuke" to ammunition, "launchScoutBot" to scouts)) {
            val entry = actions[name] as? JsonObject ?: continue
            val first = items.firstOrNull()
            if (first == null && entry["queueIndex"] != JsonNull ||
                first != null && (entry["progress"] != first["progress"] || entry["queueIndex"] == JsonNull))
                invalid("Paid queue does not match its first action entry")
        }
        val indexes = mutableListOf<Long>()
        for ((name, rawAction) in actions) {
            val action = rawAction as? JsonObject ?: invalid("Invalid action entry")
            if (action.keys != setOf("queueIndex", "progress", "cooldownRemaining", "available")) invalid("Invalid action fields")
            val cooldown = action["cooldownRemaining"] as? JsonPrimitive ?: invalid("Missing cooldown")
            val remaining = cooldown.longOrNull
            val maximumCooldown = when (name) { "launchScoutBot" -> 29999L; "afterBurn" -> 25000L; else -> 0L }
            if (cooldown.isString || remaining == null || remaining !in 0L..maximumCooldown)
                invalid("Invalid matching action cooldown")
            val index = action["queueIndex"]
            if (index == JsonNull) {
                if (action["progress"] != JsonNull) invalid("Unqueued action has progress")
            } else {
                val literal = index as? JsonPrimitive ?: invalid("Invalid queue index")
                val number = literal.longOrNull
                val maximumIndex = if (mother) queued.size.toLong() else 1L
                if (literal.isString || number == null || number !in 0L..maximumIndex || aaNumber(action["progress"]) !in 0.0..<1.0)
                    invalid("Invalid queued progress")
                indexes += number
            }
            val available = unit["alive"] == b(true) && unit.number("constructionProgress") >= 1.0 &&
                (unit["carriedBy"] == null || unit["carriedBy"] == JsonNull) && remaining == 0L &&
                (if (name == "buildAntiNuke") stockpile + ammunition.size < 4 else index == JsonNull)
            if (name in setOf("dive", "buildAntiNuke")) {
                if (action["available"] !in setOf(b(false), b(available))) invalid("Invalid conditional action availability")
            } else if (action["available"] != b(available)) invalid("Action availability differs from its public state")
        }
        if (indexes.size != indexes.toSet().size || !mother && indexes.sorted() != indexes.indices.map { it.toLong() })
            invalid("Invalid first queue indexes")
    }

    private fun validateRotorlessFlight(unit: JsonObject, maximum: Double, shotCost: Double?, category: String) {
        fun invalid(reason: String): Nothing = throw Incomplete(category, reason)
        val energy = unit["energy"] as? JsonObject ?: invalid("Missing weapon energy")
        val current = aaNumber(energy["current"])
        if (energy.keys != setOf("current", "maximum", "recharging") || aaNumber(energy["maximum"]) != maximum ||
            current !in 0.0..maximum || energy["recharging"] !in setOf(b(true), b(false)) ||
            shotCost != null && (energy["recharging"] == b(true) && current >= maximum ||
                energy["recharging"] == b(false) && current < shotCost))
            invalid("Invalid weapon energy or recharge lock")
        val pose = unit["flightPose"] as? JsonObject ?: invalid("Missing rotorless flight pose")
        if (pose.keys != setOf("velocity", "height", "heightPhase", "rotorPhase", "rotorHeading", "rotorHeightOffset", "fall"))
            invalid("Incomplete rotorless flight pose")
        val velocity = pose["velocity"] as? JsonObject ?: invalid("Missing flight velocity")
        if (velocity.keys != setOf("x", "y")) invalid("Invalid flight velocity")
        velocity.values.forEach(::aaNumber)
        for (key in listOf("height", "heightPhase", "rotorPhase", "rotorHeading", "rotorHeightOffset")) aaNumber(pose[key])
        if (aaNumber(unit["height"]) != aaNumber(pose["height"]) || aaNumber(pose["rotorHeightOffset"]) != 0.0)
            invalid("Physical height or rotorless pose differs")
        val fall = pose["fall"] as? JsonObject ?: invalid("Missing AA fall state")
        if (fall.keys != setOf("speed", "landed", "landedInWater", "settled") || aaNumber(fall["speed"]) < 0.0 ||
            listOf("landed", "landedInWater", "settled").any { fall[it] !in setOf(b(true), b(false)) } ||
            fall["landed"] == b(false) && (fall["landedInWater"] == b(true) || fall["settled"] == b(true)) ||
            unit["alive"] == b(true) && (fall["landed"] != b(false) || aaNumber(fall["speed"]) != 0.0))
            invalid("Invalid rotorless fall state")
    }

    private fun validateAaBeamProjectiles(sample: JsonObject, scenario: JsonObject, units: List<JsonObject>, player: Boolean = false) {
        val types = typesLoadedBy(scenario, setOf("aa-beam-gunship"))
        if (types.isEmpty()) return
        fun invalid(reason: String): Nothing = throw Incomplete("aa-beam-projectile", reason)
        val pairs = UnitActionDeclaration.afterburnPairs(scenario)
        fun validate(shot: JsonObject, active: Boolean) {
            val beam = shot["beam"]
            val visibleSource = (beam as? JsonObject)?.get("visibleSourceUnitId")
            val resource = (beam as? JsonObject)?.get("resourceUnitType")
            if (visibleSource != null && (!player || !active || resource == null ||
                    visibleSource !is JsonPrimitive || !visibleSource.isString))
                invalid("Unexpected active beam source")
            if (player && active && shot["sourceUnitId"] != null) invalid("Unexpected active projectile source")
            val source = (shot["sourceUnitId"] as? JsonPrimitive)?.takeUnless { it == JsonNull }
                ?: (visibleSource as? JsonPrimitive)
            val unit = units.singleOrNull { it["unitId"] == source }
            val sourceType = unit?.id("typeId")
            val normalForm = pairs.entries.firstOrNull { sourceType == it.key || sourceType == it.value }?.key
            val expected = unit?.id("typeId") in types
            if (shot["appearance"] != s("AA_BEAM")) {
                if (expected || beam != null && beam != JsonNull) invalid("Missing or invalid beam appearance")
                return
            }
            if (unit != null && !expected) invalid("AA beam on an unsupported source")
            val segment = beam as? JsonObject ?: invalid("Missing beam geometry")
            if (segment.keys - setOf("resourceUnitType", "visibleSourceUnitId") != setOf("end", "endHeight", "textureOffset"))
                invalid("Unapproved beam geometry fields")
            val expectedResource = normalForm?.takeUnless { it == "aaBeamGunship" }?.let(::s)
            if (resource != expectedResource && (player || unit != null) ||
                resource != null && (resource !in pairs.keys.map(::s) || source == null))
                invalid("Beam resource must identify the published source's normal form")
            val end = segment["end"] as? JsonObject ?: invalid("Missing beam endpoint")
            if (end.keys != setOf("x", "y")) invalid("Invalid beam endpoint")
            end.values.forEach(::aaNumber); aaNumber(segment["endHeight"])
            val offset = aaNumber(segment["textureOffset"])
            if (offset < 0.0 || listOf("ground", "missile", "ballistic", "areaExpansion", "lightning").any {
                    shot[it] != null && shot[it] != JsonNull }) invalid("Invalid AA beam launch profile")
            if (!player && (shot["sourceWeaponName"] != s("1") || aaNumber(shot["remainingLife"]) !in 0.0..15.0 ||
                offset.toFloat() != aaNumber(shot["age"]).toFloat() * 2f)) invalid("Invalid beam lifetime or texture age")
        }
        sample.arrayAt("projectiles").forEach { validate(it.jsonObject, active = true) }
        sample.arrayAt("projectileEvents").forEach {
            val event = it.jsonObject
            val shot = if (player) event else event.objectAt("projectile")
            validate(shot, active = false)
            if (shot["appearance"] == s("AA_BEAM") && event["kind"] !in setOf("born", "rearmed", "impact", "expired", "target-ended").map(::s))
                invalid("Unknown beam lifecycle event")
        }
    }

    private fun validateSubmarine(unit: JsonObject, observer: String?, initial: Boolean) {
        fun invalid(reason: String): Nothing = throw Incomplete("submarine-state", reason)
        val state = unit["submarine"] as? JsonObject ?: invalid("Missing native submarine state")
        if (state.keys != setOf("surfaceIntent", "verticalSpeed", "underwater", "surfacePresentation", "maximumSpeed", "attackRange"))
            invalid("Incomplete or unapproved submarine fields")
        fun number(value: JsonElement?, name: String): Double {
            val literal = value as? JsonPrimitive
            val result = literal?.doubleOrNull
            if (literal == null || literal.isString || result == null || !result.isFinite() || !result.toFloat().isFinite())
                invalid("Invalid submarine $name")
            return result
        }
        val height = number(unit["height"], "height")
        val underwater = height < -1.0
        if (state["underwater"] != b(underwater) || state["surfacePresentation"] !in setOf(b(true), b(false)))
            invalid("Invalid submarine depth category or presentation")
        // Explicit initial depth does not run the first presentation update; corpses retain their death presentation.
        if (!initial && unit["alive"] == b(true) && state["surfacePresentation"] != b(!underwater))
            invalid("Submarine presentation differs from its live physical depth")
        if (number(state["maximumSpeed"], "maximumSpeed") != (if (underwater) .45 else .8) ||
            number(state["attackRange"], "attackRange") != (if (underwater) 180.0 else 250.0))
            invalid("Submarine speed or range differs from actual depth")
        if (observer == null || observer == unit.id("ownerPlayerId")) {
            if (state["surfaceIntent"] !in setOf(b(true), b(false))) invalid("Missing owner submarine intent")
            val speed = number(state["verticalSpeed"], "verticalSpeed")
            // n(Float) writes the shortest round-trip decimal (0.08), not its expanded binary64 conversion.
            if (speed !in 0.0..0.08) invalid("Invalid submarine vertical speed")
        } else if (state["surfaceIntent"] != JsonNull || state["verticalSpeed"] != JsonNull)
            invalid("Enemy submarine control state must be redacted")
    }

    private val submarineLaunchAppearances = setOf("SUBMARINE_MISSILE", "SUBMARINE_TORPEDO")

    private fun submarineCoexistingAppearances(scenario: JsonObject): Set<String> =
        submarineLaunchAppearances + "STANDARD" +
            (if (typesLoadedBy(scenario, setOf("amphibious-jet")).isNotEmpty()) setOf("AMPHIBIOUS_LIGHTNING") else emptySet()) +
            (if (typesLoadedBy(scenario, setOf("aa-beam-gunship")).isNotEmpty()) setOf("AA_BEAM") else emptySet()) +
            (if (typesLoadedBy(scenario, setOf("bomber")).isNotEmpty()) setOf("BOMBER_BOMB", "BOMBER_DEPTH_CHARGE") else emptySet()) +
            (if (typesLoadedBy(scenario, setOf("nuclear-silo")).isNotEmpty()) setOf("NUCLEAR", "INTERCEPTOR") else emptySet()) +
            (if (typesLoadedBy(scenario, setOf("nautilus")).isNotEmpty()) setOf("SCOUT_PAYLOAD", "INTERCEPTOR") else emptySet())

    private fun validateSubmarineProjectiles(observation: JsonObject, scenario: JsonObject, units: List<JsonObject>) {
        val types = typesLoadedBy(scenario, setOf("submarine"))
        if (types.isEmpty()) return
        val sources = units.filter { it.id("typeId") in types }.map { it.id("unitId") }.toSet()
        fun invalid(reason: String): Nothing = throw Incomplete("submarine-projectile", reason)
        fun validate(shot: JsonObject) {
            val source = (shot["sourceUnitId"] as? JsonPrimitive)?.content
            val appearance = shot["appearance"] as? JsonPrimitive
            if (appearance?.isString != true || appearance.content !in submarineCoexistingAppearances(scenario))
                invalid("Missing or unknown launch appearance")
            if (source !in sources) {
                if (appearance.content in submarineLaunchAppearances) invalid("Submarine launch appearance on an unsupported source")
                return
            }
            // The existing native single-weapon channel exports null, unlike authored named-weapon channels.
            if (shot["sourceWeaponName"] != JsonNull || appearance.content !in submarineLaunchAppearances) invalid("Invalid native submarine launch identity")
            if (listOf("ground", "missile").any { shot[it] != null && shot[it] != JsonNull }) invalid("Incompatible submarine projectile profile")
            val ballistic = shot["ballistic"]
            if (appearance.content == "SUBMARINE_TORPEDO") {
                if (ballistic != null && ballistic != JsonNull) invalid("Underwater torpedo cannot be ballistic")
            } else {
                val state = ballistic as? JsonObject ?: invalid("Missing surface missile ballistic state")
                if (state.keys != setOf("speed", "reachedApex", "rawAz") || state["reachedApex"] !in setOf(b(true), b(false)))
                    invalid("Incomplete surface missile ballistic state")
                for (field in listOf("speed", "rawAz")) {
                    val value = state[field] as? JsonPrimitive
                    val number = value?.doubleOrNull
                    if (value == null || value.isString || number == null || !number.isFinite() || !number.toFloat().isFinite() ||
                        field == "speed" && number < 0.0) invalid("Invalid surface missile $field")
                }
            }
        }
        observation.arrayAt("projectiles").forEach { validate(it.jsonObject) }
        observation.arrayAt("projectileEvents").forEach { validate(it.jsonObject.objectAt("projectile")) }
    }

    private fun validateShieldSample(unit: JsonObject, required: Boolean) {
        fun invalid(reason: String): Nothing = throw Incomplete("shield-state", reason)
        val value = unit["shield"]
        if (!required && (value == null || value == JsonNull)) return
        val shield = value as? JsonObject ?: invalid("Missing visible shield state")
        if (shield.keys != setOf("current", "maximum", "displayDamage"))
            invalid("Incomplete or unapproved shield fields")
        val numbers = listOf("current", "maximum", "displayDamage").associateWith { key ->
            val literal = shield[key] as? JsonPrimitive
            val number = literal?.doubleOrNull
            if (literal == null || literal.isString || number == null || !number.isFinite() ||
                !number.toFloat().isFinite() || number < 0.0) invalid("Invalid shield $key")
            number
        }
        if (numbers.getValue("maximum").toFloat() <= 0f ||
            numbers.getValue("current") > numbers.getValue("maximum")) invalid("Invalid shield capacity or amount")
    }

    private fun validateWaterPose(unit: JsonObject) {
        fun invalid(reason: String): Nothing = throw Incomplete("water-pose", reason)
        val pose = unit["waterPose"] as? JsonObject ?: invalid("Missing ordinary water-body pose")
        if (pose.keys != setOf("reversing", "sinkSpeed", "settled")) invalid("Incomplete or unapproved water-body fields")
        for (key in listOf("reversing", "settled"))
            if (pose[key] !in setOf(b(false), b(true))) invalid("Expected water-body $key boolean")
        for ((name, value) in listOf("height" to unit["height"], "sinkSpeed" to pose["sinkSpeed"])) {
            val literal = value as? JsonPrimitive
            val number = literal?.doubleOrNull
            if (literal == null || literal.isString || number == null || !number.isFinite() ||
                !number.toFloat().isFinite() || name == "sinkSpeed" && number < 0.0) invalid("Invalid water-body $name")
        }
        if (listOf("mechPose", "flightPose").any { unit[it] != null && unit[it] != JsonNull })
            invalid("Incompatible water-body locomotion poses")
    }

    private fun validateFlightPose(unit: JsonObject) {
        val pose = unit["flightPose"] as? JsonObject ?: throw Incomplete("flight-pose", "Missing flight pose")
        if (pose.keys != setOf("velocity", "height", "heightPhase", "rotorPhase", "rotorHeading", "rotorHeightOffset"))
            throw Incomplete("flight-pose", "Incomplete or unapproved flight pose fields")
        val velocity = pose.objectAt("velocity")
        if (velocity.keys != setOf("x", "y")) throw Incomplete("flight-pose", "Invalid flight velocity fields")
        point(velocity)
        for (field in listOf("height", "heightPhase", "rotorPhase", "rotorHeading", "rotorHeightOffset")) pose.number(field)
        if (unit.number("height") != pose.number("height"))
            throw Incomplete("flight-pose", "Flight pose and physical unit height differ")
    }

    private fun validateMechPose(pose: JsonObject, expectedLegCount: Int) {
        if (pose.keys != setOf("forwardHeading", "angularVelocity", "reversing", "legs"))
            throw Incomplete("mech-pose", "Incomplete or unapproved mech pose fields")
        pose.number("forwardHeading"); pose.number("angularVelocity"); booleanField(pose, "reversing")
        val legs = pose.arrayAt("legs")
        if (legs.size != expectedLegCount) throw Incomplete("mech-pose", "The declared finite mech requires $expectedLegCount legs")
        legs.forEachIndexed { index, value ->
            val leg = value.jsonObject
            if (leg.keys != setOf("index", "anchor", "foot", "height", "heading", "phase") ||
                leg.integer("index") != index.toLong())
                throw Incomplete("mech-pose", "Incomplete or incorrectly indexed mech leg")
            for (field in listOf("anchor", "foot")) {
                val vector = leg.objectAt(field)
                if (vector.keys != setOf("x", "y")) throw Incomplete("mech-pose", "Invalid mech leg vector fields")
                point(vector)
            }
            leg.number("height"); leg.number("heading")
            if (leg.text("phase") !in setOf("PLANTED", "WARMING_UP", "LIFTING", "SWINGING", "LOWERING"))
                throw Incomplete("mech-pose", "Unknown mech leg phase")
        }
    }

    private val REQUIRED_UNIT_TASK_KEYS = setOf(
        "kind", "actionId", "target", "targetUnitId", "atStep",
        "buildingTypeId", "buildingNonce", "automaticRepair", "extraWorkRange",
    )
    private val OPEN_UNIT_TASK_KIND_REGEX = Regex("^[A-Z][A-Z0-9_]*$")
    private val TASK_EXTENSION_KEY_REGEX = Regex("^[a-z][A-Za-z0-9_]*$")

    internal fun validateUnitTaskSample(task: JsonObject) {
        if (!task.keys.containsAll(REQUIRED_UNIT_TASK_KEYS)) {
            throw Incomplete("maintenance-tasks", "Missing or invalid task fields")
        }
        val kindPrim = task["kind"] as? JsonPrimitive
        val kind = if (kindPrim != null && kindPrim.isString) kindPrim.content else ""
        if (!OPEN_UNIT_TASK_KIND_REGEX.matches(kind)) {
            throw Incomplete("maintenance-tasks", "Missing or invalid task fields")
        }
        for (extKey in task.keys - REQUIRED_UNIT_TASK_KEYS) {
            if (!TASK_EXTENSION_KEY_REGEX.matches(extKey)) {
                throw Incomplete("maintenance-tasks", "Invalid task extension field: $extKey")
            }
            finite(task.getValue(extKey))
        }
        task.id("actionId")
        booleanField(task, "automaticRepair")
        if (task.number("extraWorkRange") != 0.0 ||
            task.required("automaticRepair").jsonPrimitive.boolean && kind != "CONSTRUCT"
        ) {
            throw Incomplete("maintenance-tasks", "Invalid automatic repair task")
        }
        task.required("target").let {
            if (it != JsonNull) {
                val pt = it as? JsonObject ?: throw Incomplete("maintenance-tasks", "Invalid task target")
                if (pt.keys != setOf("x", "y")) throw Incomplete("maintenance-tasks", "Invalid task target")
                point(pt)
            }
        }
        task.required("atStep").let { if (it != JsonNull) task.integer("atStep") }
        listOf("targetUnitId", "buildingTypeId", "buildingNonce").forEach { field ->
            task.required(field).let { if (it != JsonNull) task.id(field) }
        }
    }

    private fun booleanField(value: JsonObject, field: String) {
        if (value.required(field) !in setOf(b(true), b(false))) throw Incomplete("invalid-field", "Expected boolean $field")
    }

    private fun validateUpgradeItems(queues: JsonObject, host: Boolean) {
        queues.values.forEach { queue -> queue.jsonArray.forEach { element ->
            val item = element.jsonObject
            item.id("actionKey"); item.id("targetTypeId"); item.number("progress")
            if (host) { item.integer("cost"); item.number("rate") }
        } }
    }

    private fun point(value: JsonObject) { value.number("x"); value.number("y") }
    private fun event(value: JsonObject) { value.text("kind"); value.required("unitId").let { if (it != JsonNull) value.id("unitId") } }
    private fun actionResult(value: JsonObject) {
        value.id("actionId")
        when (value.text("status")) {
            "accepted" -> { value.required("queuedForStep").let { if (it != JsonNull) value.integer("queuedForStep") }; value.arrayAt("events").forEach { event(it.jsonObject) } }
            "rejected" -> { value.objectAt("error").text("code"); value.objectAt("error").text("message") }
            else -> throw Incomplete("invalid-field", "Unknown action result status")
        }
    }

    private fun finite(value: JsonElement) {
        when (value) {
            is JsonObject -> value.values.forEach(::finite)
            is JsonArray -> value.forEach(::finite)
            is JsonPrimitive -> if (!value.isString && value != JsonNull && value.booleanOrNull == null) decimal(value)
        }
    }
    private fun decimal(value: JsonElement): BigDecimal {
        val primitive = value as? JsonPrimitive ?: throw InputError("Expected finite JSON number")
        if (primitive.isString || primitive.doubleOrNull?.isFinite() != true) throw InputError("Expected finite JSON number")
        return primitive.content.toBigDecimalOrNull() ?: throw InputError("Expected finite JSON number")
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

    private fun validatePlayerSamples(scenario: JsonObject, observation: JsonObject, knownIds: Set<String>) {
        val declaration = scenario["automaticVision"] as? JsonObject ?: return
        val expected = declaration.arrayAt("observers").map { it.jsonPrimitive.content }.toSet()
        val players = observation["players"] as? JsonObject
            ?: throw Incomplete("missing-player-sample", "Missing declared player observation")
        if (players.keys != expected) throw Incomplete("missing-player-sample", "Missing or extra player observation")
        val grid = declaration.objectAt("grid")
        val expectedWidth = grid.integer("width"); val expectedHeight = grid.integer("height")
        for ((id, element) in players) {
            val player = element.jsonObject
            if (player.text("playerId") != id || listOf("worldId", "stepIndex", "simulationTime").any { player[it] != observation[it] })
                throw Incomplete("player-boundary", "Player observation is from another world or boundary")
            val visible = player.arrayAt("visibleUnitIds").map { it.jsonPrimitive.content }
            if (visible.distinct().size != visible.size || visible.any { it !in knownIds })
                throw Incomplete("player-units", "Unknown or duplicate visible unit")
            player.arrayAt("events"); player.arrayAt("actionResults")
            if (scenario.containsKey("combatContract") || scenario.containsKey("economyContract")) {
                player.required("balance").let { if (scenario.containsKey("economyContract") || it != JsonNull) player.integer("balance") }
                player.required("credits").let { if (it != JsonNull) player.number("credits") }
                val factoryQueues = player.objectAt("factoryQueues")
                val upgradeQueues = player.objectAt("upgradeQueues")
                val units = player.arrayAt("units").map { it.jsonObject }
                if (units.map { it.id("unitId") }.toSet() != visible.toSet() || units.size != visible.size)
                    throw Incomplete("player-units", "Incomplete visible unit samples")
                if (typesLoadedBy(scenario, setOf("hovercraft", "dropship", "nautilus")).isNotEmpty()) {
                    val authoritative = observation.arrayAt("units").map { it.jsonObject }.associateBy { it.id("unitId") }
                    for (unit in units) {
                        val host = authoritative[unit.id("unitId")]
                            ?: throw Incomplete("transport-player", "Unknown projected passenger or carrier")
                        if (host["carriedBy"] != JsonNull || unit["carriedBy"] != JsonNull)
                            throw Incomplete("transport-player", "Carried passenger in player units")
                        if (unit.id("ownerPlayerId") == id) {
                            if (unit["transport"] != host["transport"] || unit["transportExit"] != host["transportExit"])
                                throw Incomplete("transport-player", "Missing or altered owner transport state")
                        } else if (listOf("transport", "transportExit").any { unit[it] != null && unit[it] != JsonNull })
                            throw Incomplete("transport-player", "Enemy transport controls must be redacted")
                    }
                }
                units.forEach { validateUnitSample(it, scenario, id, observation.number("simulationTime") == 0.0) }
                if (typesLoadedBy(scenario, setOf("aa-beam-gunship", "mech-bunker")).isNotEmpty()) {
                    val hosts = observation.arrayAt("units").map { it.jsonObject }.associateBy { it.id("unitId") }
                    for (unit in units) {
                        val host = hosts.getValue(unit.id("unitId"))
                        if (host.id("typeId") !in UnitActionDeclaration.types(scenario)) continue
                        if (unit["typeId"] != host["typeId"] ||
                            unit.id("ownerPlayerId") == id && unit["unitActions"] != host["unitActions"])
                            throw Incomplete("unit-action-player", "Projected form or owner action state differs from authority")
                    }
                }
                validateAmphibiousProjectiles(player, scenario, units, player = true)
                validateAaBeamProjectiles(player, scenario, units, player = true)
                if (typesLoadedBy(scenario, setOf("submarine")).isNotEmpty()) {
                    for (field in listOf("projectiles", "projectileEvents")) for (element in player.arrayAt(field)) {
                        val shot = element.jsonObject
                        val style = shot["appearance"] as? JsonPrimitive
                        if (style?.isString != true || style.content !in submarineCoexistingAppearances(scenario))
                            throw Incomplete("submarine-projectile", "Missing or unknown authorized launch appearance")
                        // Public projectile rows deliberately omit hidden source identity; never infer it from depth.
                        val source = (shot["sourceUnitId"] as? JsonPrimitive)?.content
                        if (source != null) {
                            val unit = units.singleOrNull { it["unitId"] == s(source) }
                            if (unit != null && (unit.id("typeId") in typesLoadedBy(scenario, setOf("submarine"))) != (style.content in submarineLaunchAppearances))
                                throw Incomplete("submarine-projectile", "Authorized source and launch appearance differ")
                        }
                    }
                }
                val local = scenario.arrayAt("players").map { it.jsonObject }.single { it.id("playerId") == id }.text("control") == "local"
                val factoryTypes = typesLoadedBy(scenario, setOf("factory", "command-center", "author-producer", "author-upgrading-producer", "nautilus"))
                val factories = units.filter { local && it.id("ownerPlayerId") == id && it["alive"] == b(true) && it.id("typeId") in factoryTypes }
                    .map { it.id("unitId") }.toSet()
                if (factoryQueues.keys != factories) throw Incomplete("player-queues", "Missing or extra authorized factory queue")
                factoryQueues.values.forEach { queue -> queue.jsonArray.forEach { element ->
                    val item = element.jsonObject
                    item.id("typeId"); item.number("progress")
                } }
                val upgradeTypes = upgradeTypes(scenario)
                val upgrades = units.filter { local && it.id("ownerPlayerId") == id && it["alive"] == b(true) && it.id("typeId") in upgradeTypes }
                    .map { it.id("unitId") }.toSet()
                if (upgradeQueues.keys != upgrades) throw Incomplete("player-queues", "Missing or extra authorized upgrade queue")
                validateUpgradeItems(upgradeQueues, false)
            }
            val knowledge = player.objectAt("knowledge")
            val width = knowledge.integer("width"); val height = knowledge.integer("height")
            val cells = knowledge.objectAt("cells")
            if (width != expectedWidth || height != expectedHeight || width * height != cells.size.toLong() ||
                cells.keys != cachedGridKeys(width, height))
                throw Incomplete("player-knowledge", "Incomplete player knowledge grid")
            cells.values.forEach { cell ->
                val value = cell.jsonObject
                if (value.required("visible").jsonPrimitive.booleanOrNull == null ||
                    value.required("lastKnownBlocked").let { it != JsonNull && it.jsonPrimitive.booleanOrNull == null })
                    throw Incomplete("player-knowledge", "Invalid player knowledge cell")
                value.required("lastKnownGroundGid")
            }
        }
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
            return if (decimal(expected).compareTo(decimal(actual)) == 0) null else Difference(path, expected, actual)
        }
        return if (expected == actual) null else Difference(path, expected, actual)
    }

    @Volatile
    private var lastGridKeyEntry: Pair<Pair<Long, Long>, Set<String>>? = null

    private fun cachedGridKeys(width: Long, height: Long): Set<String> {
        val cached = lastGridKeyEntry
        val dims = width to height
        if (cached != null && cached.first == dims) return cached.second
        val built = HashSet<String>((width * height).toInt())
        for (r in 0 until height) {
            for (c in 0 until width) {
                built.add("c${c}r${r}")
            }
        }
        lastGridKeyEntry = dims to built
        return built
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

private open class TraceFailure(val code: Int, val category: String, message: String) : RuntimeException(message)
private class Incomplete(category: String, message: String) : TraceFailure(3, category, message)
private class ExecutionFailure(message: String) : TraceFailure(4, "execution-failed", message)

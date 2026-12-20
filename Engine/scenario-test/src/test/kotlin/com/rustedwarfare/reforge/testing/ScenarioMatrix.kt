package com.rustedwarfare.reforge.testing

import com.rustedwarfare.reforge.core.sim.Observation
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlinx.serialization.json.*

internal object ScenarioMatrix {
    val root = Path.of(System.getProperty("public.fixtures.dir")).toRealPath().parent
    private val suites = listOf("content-movement-knowledge", "production-combat", "build-economy",
        "maintenance-defense", "platform-basics", "content-three-formats")

    fun cases(allFormats: Boolean): List<ScenarioCase> {
        check(System.getProperty("fixture.scope") == "PUBLIC")
        val families = readObject(input(root.resolve("scenario-equivalence.json"))).objects("families")
        return suites.flatMap { suite ->
            val plan = readObject(input(root.resolve("suites/$suite.json")))
            check(plan.integer("schemaVersion") == 1L)
            listOf("short", "long").flatMap { tier ->
                val declarations = plan.objects(tier)
                val aliases = families.filter {
                    it.text("suite") == suite && (it["category"] ?: s("short")) == s(tier)
                }.flatMap {
                    val members = it.objects("members")
                    members.drop(1).map { alias -> alias to members.first() }
                }
                validateAliases(declarations, aliases, suite, tier)
                declarations.filter { allFormats || "equivalentTo" !in it }.map { ScenarioCase(suite, tier, it) }
            }
        }
    }

    fun validateAliases(declarations: List<JsonObject>, aliases: List<Pair<JsonObject, JsonObject>>,
        suite: String, tier: String, failures: Path = reports) {
        val byId = declarations.associateBy { it.id("id") }
        check(byId.size == declarations.size)
        val registered = aliases.associateBy { it.first.id("id") }
        check(registered.size == aliases.size)
        // Registered mixed formats may run in both modes. Only explicitly folded cases can be skipped.
        for (alias in declarations.filter { "equivalentTo" in it }) {
            val id = alias.id("id")
            val primary = byId[alias.id("equivalentTo")]
            val judge = ScenarioStreamJudge(failureDirectory(failures, suite, alias))
            judge.accept(obj("kind" to s("equivalence"), "tier" to s(tier), "alias" to alias, "primary" to primary)) {
                check(primary != null && "equivalentTo" !in primary && alias.backend == primary.backend) {
                    "Invalid backend equivalence: expected ${primary?.backend}, got ${alias.backend}"
                }
                check("archiveAssertions" !in alias && (alias["recompare"] == null || primary["recompare"] == b(true)))
                check(registered[id] == (JsonObject(alias - "equivalentTo") to primary)) { "Unregistered equivalence $id" }
            }
            val verdict = judge.finish {}
            check(verdict.passed) { requireNotNull(verdict.issue) }
        }
    }

    fun input(path: Path): Path = path.normalize().toRealPath().also { check(it.startsWith(root)) }
}

internal fun JsonObject.objects(key: String) = if (key in this) arrayAt(key).map { it.jsonObject } else emptyList()
private val JsonObject.backend get() = if ("backend" in this) text("backend") else "core"

private val reports = Path.of("build/reports/scenario-failures")
private fun failureDirectory(base: Path, suite: String, data: JsonObject): Path {
    val id = data.id("id")
    require(listOf(id, suite, data.backend).all { it.matches(Regex("[a-z0-9][a-z0-9-]*")) })
    val format = Regex("(^|[-/])(hjson|json|ini|mixed)([-/.]|$)").find(id)?.groupValues?.get(2) ?: "default"
    return base.resolve(UUID.randomUUID().toString()).resolve(suite).resolve(data.backend).resolve(format).resolve(id)
}

internal class ScenarioCase(val suite: String, val tier: String, val data: JsonObject) {
    init {
        require(suite.matches(Regex("[a-z0-9][a-z0-9-]*")) && tier in setOf("short", "long"))
    }
    val id = data.id("id").also { require(it.matches(Regex("[a-z0-9][a-z0-9-]*"))) }
    val backend = data.backend
    val scenario = ScenarioMatrix.input(ScenarioMatrix.root.resolve(data.text("scenario")))
    val contract = ScenarioMatrix.input(ScenarioMatrix.root.resolve(data.text("contract")))
    init {
        require(backend in setOf("core", "session"))
        require("recompare" !in data || backend == "core" && data["recompare"] == b(true))
        require("archiveAssertions" !in data || "recompare" in data &&
            data.text("archiveAssertions") in setOf("transport", "air-transport", "aa-beam"))
    }

    fun execute(): Verdict {
        val judge = ScenarioStreamJudge(failureDirectory(reports, suite, data))
        val inputs = CaseInputs(scenario, contract)
        try {
            when (backend) {
                "core" -> core(judge)
                "session" -> {
                    val plan = readObject(scenario)
                    val policy = readObject(contract)
                    val evidence = SessionJudge(plan, policy["platform"]?.jsonObject ?: policy, judge)
                    val source = ScenarioMatrix.input(scenario.parent.resolve(plan.text("inputs")))
                    inputs.session(source) {
                        PlatformSessionRunner.run(source, scenario, Files.createTempDirectory("session"), evidence)
                        evidence.complete()
                    }
                }
            }
        } catch (e: Exception) {
            judge.fail(e)
        }
        return judge.finish(inputs::verify)
    }

    private fun core(judge: ScenarioStreamJudge) {
        val input = ScenarioReader.load(scenario, contract, allowedRoot = ScenarioMatrix.root)
        check(input.identities.all { it.path.startsWith(ScenarioMatrix.root) })
        TraceComparator.validateContract(input.scenarioDocument, input.contractDocument)
        val reader = TraceComparator.StreamEvaluator(input.scenarioDocument, input.contractDocument, live = true)
        val independent = if ("recompare" in data) Recompare(input, data["archiveAssertions"]?.jsonPrimitive?.content) else null
        var line = 0
        fun emit(row: JsonObject) = judge.accept(row) {
            line++
            judge.verify {
                reader.accept(row)
                reader.checkStream()
            }
            if (independent != null) independent.accept(normalizeRecord(row, line,
                if (line > 1) input.core.coordinateModel.id else null, if (line > 1) input.core.timeModel.id else null))
        }
        judge.verify { drive(input, judge::fail, emit = ::emit) }
        judge.verify(reader::finishLive)
        if (independent != null) judge.verify(independent::finish)
        check(input.identities.all { sha256(it.path) == it.sha256 }) { "Content changed" }
    }

    internal fun drive(input: LoadedScenario, report: (Exception) -> Unit = { throw it },
        initial: (Observation) -> Observation = { it }, emit: (JsonObject) -> Unit) =
        driveCore(input, id, report, initial, emit)
}

internal fun driveCore(input: LoadedScenario, id: String, report: (Exception) -> Unit = { throw it },
    initial: (Observation) -> Observation = { it }, emit: (JsonObject) -> Unit) {
    emit(record("run-start", "runId" to s(id), "startedAt" to s(java.time.Instant.EPOCH.toString())))
    val actions = input.actions.groupBy { it.integer("atStep") }
    CoreAdapter(input).use { core ->
        fun capture(sample: Observation, phase: String) {
            val players = core.playerViews()
            val view = sample.json()
            emit(record("observation", "phase" to s(phase), "observation" to
                if (players == null) view else JsonObject(view + ("players" to players))))
            sample.events.forEachIndexed { i, event ->
                emit(record("event", "eventId" to s("${sample.sampleId}:event:$i"),
                    "sampleId" to s(sample.sampleId), "stepIndex" to n(sample.stepIndex), "event" to event.json()))
            }
        }
        val first = initial(core.initialSample())
        capture(first, "initial")
        try { core.validateInitial(first) } catch (failure: CoreFailure) { report(failure) }
        for (step in input.steps) {
            for (action in actions[step.stepIndex].orEmpty()) {
                emit(record("action-result", "atStep" to n(step.stepIndex), "action" to action,
                    "result" to core.submit(action).json()))
            }
            capture(core.advance(step), "after-advance")
        }
    }
    emit(record("run-end", "status" to s("completed"), "exitCode" to n(0), "observedSteps" to n(input.steps.size),
        "requiredSteps" to n(input.steps.size), "complete" to b(true)))
}

internal class CaseInputs(scenario: Path, contract: Path) {
    private val originals = listOf(scenario, contract).associateWith(::sha256)
    private var content: Pair<Path, Map<String, String>>? = null

    private fun tree(root: Path): Map<String, String> {
        val files = sortedMapOf<String, String>()
        Files.walk(root).use { paths ->
            paths.forEach { path ->
                check(!Files.isSymbolicLink(path) && path.toRealPath() == path) { "Redirected content: $path" }
                if (!Files.isDirectory(path)) {
                    check(Files.isRegularFile(path))
                    files[root.relativize(path).toString()] = sha256(path)
                }
            }
        }
        check(files.isNotEmpty()) { "Empty session inputs" }
        return files
    }

    fun session(root: Path, run: () -> Unit) {
        content = root to tree(root)
        run()
    }

    fun verify() {
        content?.let { (path, files) ->
            val after = tree(path)
            val changed = (files.keys + after.keys).firstOrNull { files[it] != after[it] }
            check(changed == null) { "Session input changed $changed expected ${files[changed]} got ${after[changed]}" }
        }
        originals.forEach { (path, expected) -> check(sha256(path) == expected) { "Input changed: $path" } }
    }
}

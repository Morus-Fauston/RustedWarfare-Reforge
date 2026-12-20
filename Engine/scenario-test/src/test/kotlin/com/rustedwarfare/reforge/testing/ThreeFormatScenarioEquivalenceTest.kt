package com.rustedwarfare.reforge.testing

import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import com.rustedwarfare.reforge.client.session.ControlledScenario
import com.rustedwarfare.reforge.client.session.LoadedSandbox
import com.rustedwarfare.reforge.client.session.SandboxLoader
import com.rustedwarfare.reforge.client.render.SandboxRenderResources
import com.rustedwarfare.reforge.client.outgame.TestScenarioChoice
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.*

class ThreeFormatScenarioEquivalenceTest {
    private val publicRoot = Path.of(System.getProperty("repo.root")).resolve("SimulationTest/public")
    // Jupiter creates a fresh test instance for each batch. Never share sessions or rendered state.
    private val packs = mutableMapOf<List<Path>, com.rustedwarfare.reforge.core.content.LoadedContentSet>()
    private val trackedSuites = listOf(
        "content-movement-knowledge",
        "production-combat",
        "build-economy",
        "maintenance-defense",
        "platform-basics",
        "content-three-formats",
    )

    @Test fun selected_core_and_session_scenarios_load_equivalent_runtime_definitions_and_contracts() {
        val manifest = readObject(publicRoot.resolve("scenario-equivalence.json"))
        val families = manifest.arrayAt("families")
        assertEquals(68, families.size, "Expected all 68 short/long core/session equivalence families")
        verify(families)
    }

    @Test fun duplicate_format_missing_family_unregistered_alias_and_field_drift_are_rejected() {
        val families = readObject(publicRoot.resolve("scenario-equivalence.json")).arrayAt("families")
        val first = families.first().jsonObject
        val members = first.arrayAt("members")
        val repeated = JsonObject(first + ("members" to JsonArray(listOf(members[0], members[1], members[0]))))
        assertFailsWith<AssertionError> { verify(JsonArray(listOf(repeated) + families.drop(1))) }
        assertFailsWith<AssertionError> { verify(JsonArray(families.drop(1))) }

        val sessionFamily = families.map { it.jsonObject }.first { it["backend"]?.jsonPrimitive?.content == "session" }
        val sessionMembers = sessionFamily.arrayAt("members").map { it.jsonObject }
        val baseSemantics = loadSessionSemantics(sessionMembers[0], 0, "tamper-probe")
        val mutatedContract = buildJsonObject {
            for ((k, v) in readObject(publicFile(sessionMembers[1].text("contract")))) {
                put(k, if (k == "rules") JsonArray(emptyList()) else v)
            }
        }
        val drifted = LinkedHashMap(baseSemantics)
        drifted["contract"] = projectContract(mutatedContract)
        assertFailsWith<AssertionError> { assertEquals(baseSemantics, drifted) }

        val unregisteredAlias = JsonObject(first + ("members" to JsonArray(members.take(2))))
        assertFailsWith<AssertionError> { verify(JsonArray(listOf(unregisteredAlias) + families.drop(1))) }
    }

    private fun verify(families: JsonArray) {
        assertTrue(families.isNotEmpty())
        val suites = mutableMapOf<Pair<String, String>, Map<String, JsonObject>>()
        for (suite in trackedSuites) {
            val doc = readObject(publicRoot.resolve("suites/$suite.json"))
            for (category in listOf("short", "long")) {
                val raw = doc[category] ?: continue
                val list = when (raw) {
                    is JsonArray -> raw.map { it.jsonObject }
                    is JsonObject -> listOf(JsonObject(raw + ("id" to JsonPrimitive(category))))
                    else -> error("Unsupported suite section $suite/$category")
                }
                suites[suite to category] = list.associateBy { it.text("id") }
            }
        }
        val inherited = suites.flatMap { (suiteAndCat, scenarios) ->
            scenarios.values.filter { "equivalentTo" in it }.map { Triple(suiteAndCat.first, suiteAndCat.second, it.text("id")) }
        }
        val consumed = mutableListOf<Triple<String, String, String>>()
        // Reject missing families and registration drift before loading potentially large worlds.
        val comparisons = families.map { it.jsonObject }.map { family ->
            val title = family.text("name")
            val suite = family.text("suite")
            val category = family["category"]?.jsonPrimitive?.content ?: "short"
            val backend = family["backend"]?.jsonPrimitive?.content ?: "core"
            assertTrue(category in setOf("short", "long"), "$title invalid category $category")
            assertTrue(backend in setOf("core", "session"), "$title invalid backend $backend")
            val registered = suites.getValue(suite to category)
            val members = family.arrayAt("members").map { it.jsonObject }
            assertTrue(members.size in setOf(3, 4), "$title expected 3 or 4 members, got ${members.size}")
            assertEquals(members.size, members.map { it.text("id") }.toSet().size, "$title duplicate member id")
            val representative = members.first().text("id")
            members.forEachIndexed { index, member ->
                val identity = member.text("id")
                val entry = registered.getValue(identity)
                assertEquals(member, entry - "equivalentTo", "$title/$identity registration")
                assertEquals(backend, entry["backend"]?.jsonPrimitive?.content ?: "core", "$title/$identity backend")
                if (index == 0 || index == 3) {
                    assertTrue("equivalentTo" !in entry, "$title/$identity must remain active")
                } else {
                    assertEquals(representative, entry.text("equivalentTo"), "$title/$identity representative")
                    consumed += Triple(suite, category, identity)
                }
            }
            Triple(title, backend, members)
        }
        assertEquals(inherited.sortedBy { it.toString() }, consumed.sortedBy { it.toString() })
        for ((title, backend, members) in comparisons) {
            val semanticsList = members.mapIndexed { index, member ->
                val identity = member.text("id")
                if (backend == "core") loadCoreSemantics(member, index, "$title/$identity")
                else loadSessionSemantics(member, index, "$title/$identity")
            }
            val reference = semanticsList[0]
            for ((index, candidate) in semanticsList.withIndex()) {
                assertEquals(reference, candidate, "$title member $index")
            }
        }
    }

    private fun loadCoreSemantics(member: JsonObject, index: Int, label: String): Map<String, Any?> {
        val seed = publicFile(member.text("scenario"))
        val contract = publicFile(member.text("contract"))
        val input = ScenarioReader.load(seed, contract)
        val declarations = input.scenarioDocument.objectAt("content")
        val units = declarations["unitVariants"]?.jsonArray?.map { it.jsonObject }
            ?: listOf(declarations.objectAt("unitVariant"))
        verifyFormatExtensions(units.map { it.text("path") }, index, label)
        val core = input.core
        return linkedMapOf(
            "scenario" to projectScenario(input.scenarioDocument),
            "contract" to projectContract(input.contractDocument),
            "loaderSlots" to declarations.entries
                .filter { it.key != "dependencies" }.associate { (name, value) ->
                    name to when (value) {
                        is JsonArray -> value.map { it.jsonObject - setOf("path", "sha256") }
                        else -> value.jsonObject - setOf("path", "sha256")
                    }
                },
            "units" to core.unitDefinitions.mapValues { (_, definition) -> project(definition) },
            "map" to listOf(
                core.map.widthTiles,
                core.map.heightTiles,
                core.map.tileWidth,
                core.map.tileHeight,
                core.map.groundGids.toList(),
                core.map.tileSets.map(::project),
            ),
            "players" to core.players,
            "spawns" to core.units,
            "steps" to input.steps,
            "actions" to input.actions,
        )
    }

    private fun loadSessionSemantics(member: JsonObject, index: Int, label: String): Map<String, Any?> {
        val seed = publicFile(member.text("scenario"))
        val contract = publicFile(member.text("contract"))
        val scenarioDoc = readObject(seed)
        val contractDoc = readObject(contract)
        val inputsDir = seed.parent.resolve(scenarioDoc.text("inputs")).normalize().toRealPath()
        assertTrue(inputsDir.startsWith(publicRoot.toRealPath()), "$label inputs escape public root")

        val loaded = loadSessionSandbox(seed, inputsDir, scenarioDoc)
        val unitPaths = loaded.contentPack?.content?.provenance?.values?.map { it.entryPath.toString() }
            ?: loaded.contentSources.map { it.path.toString() }
        verifyFormatExtensions(unitPaths, index, label)

        val core = loaded.scenario
        return linkedMapOf(
            "scenario" to projectScenario(scenarioDoc),
            "contract" to projectContract(contractDoc),
            "units" to core.unitDefinitions.mapValues { (_, definition) -> project(definition) },
            "map" to listOf(
                core.map.widthTiles,
                core.map.heightTiles,
                core.map.tileWidth,
                core.map.tileHeight,
                core.map.groundGids.toList(),
                core.map.tileSets.map(::project),
            ),
            "players" to core.players,
            "spawns" to core.units,
            "nonUnitAssets" to nonUnitAssetDigests(inputsDir),
        )
    }

    private fun loadSessionSandbox(seed: Path, inputsDir: Path, document: JsonObject): LoadedSandbox {
        val testScenario = if ("testScene" in document) TestScenarioChoice.open(seed, inputsDir) else null
        if (testScenario == null && "contentPack" !in document) {
            val scenario = ControlledScenario.load(inputsDir)
            return LoadedSandbox(scenario, null, SandboxRenderResources.from(scenario))
        }
        val contentChoice = testScenario?.content ?: loadContentChoice(inputsDir, document)
        return SandboxLoader().use { loader ->
            if (testScenario != null) loader.requestTestScenario(testScenario, null)
            else loader.requestPack(inputsDir, contentChoice, null)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (System.nanoTime() < deadline) {
                loader.pollPrepared()?.let { result ->
                    val loaded = result.getOrThrow()
                    if (testScenario != null) {
                        ScenarioDeclaration.verifyTransportTypes(document, loaded.scenario.unitDefinitions)
                    }
                    return@use loaded
                }
                Thread.sleep(2)
            }
            error("Timed out loading session scenario $seed")
        }
    }

    private fun loadContentChoice(inputsDir: Path, document: JsonObject): ContentPackChoice {
        val selection = document.objectAt("contentPack")
        val names = when (selection.keys) {
            setOf("directory", "unitId") -> listOf(selection.text("directory"))
            setOf("directories", "unitId") -> selection.arrayAt("directories").map { it.jsonPrimitive.content }
            else -> error("Unsupported contentPack selection keys: ${selection.keys}")
        }
        val root = inputsDir.toAbsolutePath().normalize()
        val directories = names.map { name ->
            val resolved = root.resolve(Path.of(name)).normalize()
            require(resolved.startsWith(root)) { "Package directory escapes inputs: $name" }
            resolved
        }
        val content = packs.getOrPut(directories.map { it.toRealPath() }) {
            when (val result = ContentLoader.loadContentPacks(directories)) {
                is ContentResult.Success -> result.value
                is ContentResult.Failure -> error(result.error.describe())
            }
        }
        return ContentPackChoice(content, selection.text("unitId"))
    }

    private fun verifyFormatExtensions(paths: List<String>, index: Int, label: String) {
        val normalized = paths.map { it.lowercase() }.filterNot { it.endsWith("/pack.json") || it == "pack.json" }
        val knownExts = setOf("json", "ini", "hjson")
        if (index in 0..2) {
            val expected = listOf("json", "ini", "hjson")[index]
            assertTrue(normalized.any { it.endsWith(".$expected") }, "$label missing .$expected format in $normalized")
        } else {
            val present = normalized.mapNotNull { path ->
                val ext = path.substringAfterLast('.', "")
                if (ext in knownExts) ext else null
            }.toSet()
            assertTrue(present.size >= 2, "$label mixed member must span >= 2 formats, found $present")
        }
    }

    private fun nonUnitAssetDigests(inputsDir: Path): Map<String, String> {
        val out = sortedMapOf<String, String>()
        Files.walk(inputsDir).use { stream ->
            stream.filter { Files.isRegularFile(it) }.forEach { file ->
                val rel = inputsDir.relativize(file).toString().replace('\\', '/')
                val lower = rel.lowercase()
                if (!lower.endsWith(".json") && !lower.endsWith(".ini") && !lower.endsWith(".hjson")) {
                    out[rel] = sha256(file)
                }
            }
        }
        return out
    }

    private fun projectScenario(doc: JsonObject): JsonObject =
        JsonObject(doc - setOf("scenarioId", "inputs", "content", "testScene", "windowsDefaultStart"))

    private fun projectContract(doc: JsonObject): JsonObject {
        val base = (doc - setOf("contractId", "scenarioIds", "scenarioId")).toMutableMap()
        val approval = base["approval"] as? JsonObject
        if (approval != null && "source" in approval) {
            base["approval"] = JsonObject(approval - "source")
        }
        return JsonObject(base)
    }

    private fun publicFile(relative: String): Path {
        val resolved = publicRoot.resolve(relative).toRealPath()
        require(resolved.startsWith(publicRoot.toRealPath()))
        return resolved
    }

    private fun project(value: Any?): Any? = when (value) {
        null, is Number, is Boolean, is String, is Enum<*> -> value
        is Path -> listOf(value.fileName.toString(), sha256(value))
        is Map<*, *> -> value.entries.associate { (key, item) -> project(key) to project(item) }
        is Set<*> -> value.map(::project).toSet()
        is Iterable<*> -> value.map(::project)
        is Lazy<*> -> project(value.value)
        is ClosedRange<*> -> listOf(project(value.start), project(value.endInclusive))
        is IntArray -> value.toList()
        is BooleanArray -> value.toList()
        is Array<*> -> value.map(::project)
        else -> {
            require(value.javaClass.name.startsWith("com.rustedwarfare.reforge.core.")) {
                "Unknown runtime field projection: ${value.javaClass.name}"
            }
            value.javaClass.declaredFields.filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }
                .associate { field ->
                    check(field.trySetAccessible()) { "Cannot inspect runtime field ${field.name}" }
                    field.name to project(field.get(value))
                }
        }
    }
}

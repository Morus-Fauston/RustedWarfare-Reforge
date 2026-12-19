package com.rustedwarfare.reforge.core.sim

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Static physical line-count anti-regression guard for split core, client, and testing monolith
 * targets and their same-package collaborators (enforcing `<= 950` physical lines per file
 * and verifying narrow runtime/hotpath invariants on extracted combat modules).
 */
class MonolithLineCountGuardTest {
    private val maxPhysicalLines = 950

    private fun resolveRepoRoot(): Path {
        return generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull {
                Files.isDirectory(it.resolve("Engine/core/src/main/kotlin")) &&
                    Files.isRegularFile(it.resolve("Engine/settings.gradle.kts"))
            }
            ?: error("Could not locate repository root from working directory ${Path.of("").toAbsolutePath()}")
    }

    @Test
    fun split_monolith_families_stay_within_950_physical_lines() {
        val repoRoot = resolveRepoRoot()
        val guardedRelativePaths = listOf(
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/tactics/CommandDispatcher.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/economy/PlayerBlueprintCommandHandler.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/tactics/MovementCommandHandoff.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/combat/CombatSimulation.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/combat/CombatProjectileSettlement.kt",
        )
        for (rel in guardedRelativePaths) {
            val file = repoRoot.resolve(rel)
            assertTrue(Files.isRegularFile(file), "Expected split source file to exist: $rel")
            val lineCount = Files.readAllLines(file).size
            assertTrue(
                lineCount <= maxPhysicalLines,
                "$rel has $lineCount physical lines (limit <= $maxPhysicalLines)",
            )
        }
    }

    @Test
    fun registeredSourceRootsObeySizeAndPackageBoundaries() {
        val problems = audit(resolveRepoRoot().resolve("Engine"))
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    private fun audit(engine: Path): List<String> {
        val settings = Files.readString(engine.resolve("settings.gradle.kts"))
            .replace(Regex("""(?s)/\*.*?\*/|//[^\n]*"""), "")
        val registered = Regex("""\binclude\s*\(([^)]*)\)""").findAll(settings)
            .flatMap { Regex("""":([\w-]+)"""").findAll(it.groupValues[1]) }
            .map { it.groupValues[1] }.toSet()
        val actual = Files.list(engine).use { paths ->
            paths.filter { Files.isRegularFile(it.resolve("build.gradle.kts")) || Files.isDirectory(it.resolve("src")) }
                .map { it.fileName.toString() }.toList().toSet()
        }
        val problems = mutableListOf<String>()
        if (registered.isEmpty() || registered != actual) problems += "modules registered=$registered actual=$actual"
        for (module in registered) {
            val root = engine.resolve(module)
            if (!Files.isRegularFile(root.resolve("build.gradle.kts"))) problems += "missing build $module"
            val testsOnly = module == "scenario-test"
            val source = root.resolve(if (testsOnly) "src/test/kotlin" else "src/main/kotlin")
            if (!Files.isDirectory(source) || Files.walk(source).use { paths -> paths.noneMatch { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") } }) {
                problems += "missing sources $module"
            }
            val main = root.resolve("src/main")
            if (!Files.isDirectory(main)) continue
            Files.walk(main).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.fileName.toString().substringAfterLast('.') in setOf("kt", "java") }
                    .forEach { file ->
                        if (testsOnly) problems += "test-only module has production code $file"
                        problems += violations(module, file)
                    }
            }
        }
        return problems
    }

    private fun violations(module: String, file: Path): List<String> {
        val lines = Files.readAllLines(file)
        val failures = mutableListOf<String>()
        if (file.toString().endsWith(".kt") && lines.size > maxPhysicalLines) {
            failures += "oversize $file (limit $maxPhysicalLines)"
        }
        val permitted = when (module) {
            "core" -> setOf("core")
            "client", "research" -> setOf(module, "core")
            "android", "pc" -> setOf(module, "core", "client")
            else -> setOf(module)
        }
        val code = lines.joinToString("\n").replace(Regex("""(?s)/\*.*?\*/|//[^\n]*"""), "")
        val references = Regex("""\bcom\.rustedwarfare\.reforge\.([a-z][\w]*)(?:\.|\b)""")
        for (target in references.findAll(code).map { it.groupValues[1] }.distinct()) {
            if (target !in permitted) failures += "forbidden dependency $module -> $target in $file"
        }
        return failures
    }

    @Test
    fun architectureGuardRejectsMissingExtraOversizedAndReverseSources(@org.junit.jupiter.api.io.TempDir engine: Path) {
        Files.writeString(engine.resolve("settings.gradle.kts"), "include(\":core\")")
        val core = Files.createDirectories(engine.resolve("core"))
        Files.createFile(core.resolve("build.gradle.kts"))
        assertTrue("missing sources core" in audit(engine))
        val file = Files.createDirectories(core.resolve("src/main/kotlin")).resolve("Sample.kt")
        Files.createDirectory(file.resolveSibling("Empty.kt"))
        assertTrue("missing sources core" in audit(engine))
        Files.writeString(file, "package com.rustedwarfare.reforge.core\n" + "\n".repeat(949))
        assertTrue(audit(engine).isEmpty())
        Files.writeString(file, "x\n".repeat(951))
        assertTrue(audit(engine).single().startsWith("oversize"))
        Files.writeString(file, "import com.rustedwarfare.reforge.client.*\n")
        assertTrue(audit(engine).single().startsWith("forbidden dependency"))
        Files.writeString(file, "package com.rustedwarfare.reforge.core\n")
        Files.createDirectories(engine.resolve("unregistered/src/main/kotlin"))
        assertTrue(audit(engine).single().startsWith("modules"))
    }

    @Test
    fun baseline_core_xml_remains_physically_absent() {
        val repoRoot = resolveRepoRoot()
        val detektDir = repoRoot.resolve("Engine/config/detekt")
        assertTrue(Files.isDirectory(detektDir), "Missing Engine/config/detekt directory")
        val baselines = Files.list(detektDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.fileName.toString().startsWith("baseline-") && it.fileName.toString().endsWith(".xml") }
                .map { it.fileName.toString() }
                .sorted()
                .toList()
        }
        assertTrue(
            baselines.isEmpty(),
            "All detekt baseline-*.xml files must stay physically deleted; found: ${baselines.joinToString(", ")}",
        )
    }

    @Test
    fun combat_projectile_settlement_preserves_narrow_runtime_access_and_hotpath_invariants() {
        val repoRoot = resolveRepoRoot()
        val file = repoRoot.resolve(
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/combat/CombatProjectileSettlement.kt",
        )
        val raw = Files.readString(file)
        val codeOnly = raw.replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//.*"), "")
        assertFalse(
            Regex("\\bSimulationContext\\b").containsMatchIn(codeOnly),
            "CombatProjectileSettlement.kt must depend on StepRuntimeAccess instead of SimulationContext",
        )
        assertTrue(
            codeOnly.contains("StepRuntimeAccess"),
            "CombatProjectileSettlement.kt must depend on StepRuntimeAccess",
        )
        assertFalse("queryAllLayersCenterBox(" in codeOnly, "CombatProjectileSettlement must not allocate queryAllLayersCenterBox")
        assertFalse("players.associate" in codeOnly, "CombatProjectileSettlement must use cached teamsByPlayer")
        assertFalse("players.single" in codeOnly, "CombatProjectileSettlement must not scan via players.single")
        assertFalse("projectiles.remove(" in codeOnly, "CombatProjectileSettlement must not use ArrayList.remove")
    }
}

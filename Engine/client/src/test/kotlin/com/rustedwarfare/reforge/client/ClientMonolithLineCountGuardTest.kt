package com.rustedwarfare.reforge.client

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClientMonolithLineCountGuardTest {
    private fun findRepoRoot(): Path {
        var dir = Path.of("").toAbsolutePath().normalize()
        repeat(6) {
            if (Files.isDirectory(dir.resolve("Engine/client/src/main/kotlin"))) return dir
            dir = dir.parent ?: return@repeat
        }
        error("Could not locate repository root from ${Path.of("").toAbsolutePath()}")
    }

    @Test
    fun `split client monoliths and collaborators stay at or below 950 physical lines`() {
        val repoRoot = findRepoRoot()
        val maxPhysicalLines = 950
        val sourceRoots = listOf(
            "Engine/core/src/main/kotlin",
            "Engine/client/src/main/kotlin",
            "Engine/research/src/main/kotlin",
            "Engine/pc/src/main/kotlin",
            "Engine/android/src/main/kotlin",
            "SimulationTest/src/main/kotlin",
        )
        val violations = mutableListOf<String>()
        var totalScanned = 0
        for (rootRel in sourceRoots) {
            val root = repoRoot.resolve(rootRel)
            assertTrue(Files.isDirectory(root), "Missing production Kotlin source root: $rootRel")
            Files.walk(root).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }
                    .forEach { file ->
                        totalScanned++
                        val lineCount = Files.readAllLines(file).size
                        if (lineCount > maxPhysicalLines) {
                            val relPath = repoRoot.relativize(file).toString().replace('\\', '/')
                            violations += "$relPath: $lineCount lines (limit $maxPhysicalLines)"
                        }
                    }
            }
        }
        assertTrue(totalScanned >= 100, "Expected >= 100 production Kotlin source files across repository, found $totalScanned")
        assertTrue(
            violations.isEmpty(),
            "Full-repository production Kotlin line-count guard failed (zero-whitelist <= $maxPhysicalLines lines):\n${violations.joinToString("\n")}",
        )
    }

    @Test
    fun `detekt config contains zero legacy baseline xml files`() {
        val repoRoot = findRepoRoot()
        val detektDir = repoRoot.resolve("Engine/config/detekt")
        assertTrue(Files.isDirectory(detektDir), "Missing detekt config directory: Engine/config/detekt")
        val baselines = Files.list(detektDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.fileName.toString().startsWith("baseline-") && it.fileName.toString().endsWith(".xml") }
                .map { it.fileName.toString() }
                .sorted()
                .toList()
        }
        assertTrue(
            baselines.isEmpty(),
            "Legacy detekt baseline XML files must remain deleted; found: ${baselines.joinToString(", ")}",
        )
    }

    @Test
    fun `stable client utility package paths remain unchanged`() {
        val repoRoot = findRepoRoot()
        val clientDir = repoRoot.resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client")
        for (name in listOf("CollisionBoxView.kt", "ReforgeVersion.kt")) {
            val file = clientDir.resolve(name)
            assertTrue(Files.isRegularFile(file), "Expected stable file in com.rustedwarfare.reforge.client: $name")
            val packageLine = Files.readAllLines(file)
                .map { it.trim() }
                .firstOrNull { it.startsWith("package ") }
            assertEquals("package com.rustedwarfare.reforge.client", packageLine, "$name must keep its package path")
        }
    }

    @Test
    fun `client and core sim subpackage consolidation and public exposure reduction exceed 80 percent`() {
        val repoRoot = findRepoRoot()
        val clientDir = repoRoot.resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client")
        val simDir = repoRoot.resolve("Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim")

        val expectedClientSubpackages = listOf(
            "outgame", "session", "render", "overlay", "hud", "input", "assets", "audio", "diagnostics",
        )
        for (sub in expectedClientSubpackages) {
            val dir = clientDir.resolve(sub)
            assertTrue(Files.isDirectory(dir), "Expected client subpackage directory: client/$sub")
            val count = Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".kt") }.count() }
            assertTrue(count >= 4, "Expected cohesive files in client/$sub, found $count")
        }

        val expectedSimSubpackages = listOf("runtime", "combat", "economy", "tactics", "units", "benchmarks")
        for (sub in expectedSimSubpackages) {
            val dir = simDir.resolve(sub)
            assertTrue(Files.isDirectory(dir), "Expected core.sim subpackage directory: core/sim/$sub")
            val count = Files.list(dir).use { s -> s.filter { it.fileName.toString().endsWith(".kt") }.count() }
            assertTrue(count >= 5, "Expected cohesive files in core/sim/$sub, found $count")
        }

        val topLevelDeclRe = Regex(
            """^(?:(?:public|data|sealed|enum|value|abstract|open|inline|annotation|expect|actual|suspend|tailrec|operator|infix|external|const|lateinit)\s+)*""" +
                """(?:(?:fun\s+)?interface\s+[A-Za-z0-9_`]+|(?:class|object|typealias)\s+[A-Za-z0-9_`]+|(?:fun|val|var)\s+(?:<[^>]+>\s+)?(?:[A-Za-z0-9_.*?,<> ]+\.)?[A-Za-z0-9_`]+)""",
        )
        var publicTopLevelDecls = 0
        Files.walk(clientDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }
                .forEach { file ->
                    for (line in Files.readAllLines(file)) {
                        if (line.isEmpty() || line[0].isWhitespace()) continue
                        val s = line.trim()
                        if (s.startsWith("private ") || s.startsWith("internal ") || s.startsWith("//") ||
                            s.startsWith("/*") || s.startsWith("*") ||
                            s.startsWith("package ") || s.startsWith("import ")
                        ) continue
                        val normalized = s.replace(Regex("""^(?:@[A-Za-z0-9_.:]+(?:\([^)]*\))?\s+)+"""), "")
                        if (normalized.isEmpty() || normalized.startsWith("private ") || normalized.startsWith("internal ")) continue
                        if (topLevelDeclRe.containsMatchIn(normalized)) {
                            publicTopLevelDecls++
                        }
                    }
                }
        }
        val legacyBaselinePublicDecls = 313
        val reductionPct = (legacyBaselinePublicDecls - publicTopLevelDecls) * 100.0 / legacyBaselinePublicDecls
        assertTrue(
            reductionPct > 80.0,
            ":Engine:client top-level public declarations ($publicTopLevelDecls) must reduce baseline $legacyBaselinePublicDecls by > 80% (actual ${"%.1f".format(reductionPct)}%)",
        )
    }
}

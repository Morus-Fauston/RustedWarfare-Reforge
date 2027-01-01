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
        // The core guard checks the complete registered graph. Check the client
        // package independently, including new subpackages.
        val engine = repoRoot.resolve("Engine")
        val settings = Files.readString(engine.resolve("settings.gradle.kts"))
        assertTrue(Regex("""\binclude\s*\([^)]*":client"""").containsMatchIn(settings))
        val root = engine.resolve("client/src/main/kotlin")
        val files = Files.walk(root).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.toList()
        }
        assertTrue(files.isNotEmpty())
        for (file in files) {
            val lines = Files.readAllLines(file)
            assertTrue(lines.size <= 950, "$file exceeds 950 lines")
            val pkg = lines.first { it.startsWith("package ") }.removePrefix("package ").trim()
            assertTrue(pkg == "com.rustedwarfare.reforge.client" || pkg.startsWith("com.rustedwarfare.reforge.client."), "$file $pkg")
            for (line in lines.map { it.trim() }.filter { it.startsWith("import com.rustedwarfare.reforge.") }) {
                val target = line.substringAfter("reforge.").substringBefore('.')
                assertTrue(target in setOf("client", "core"), "$file imports $target")
            }
        }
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
    fun `client public exposure reduction exceeds 80 percent`() {
        val repoRoot = findRepoRoot()
        val clientDir = repoRoot.resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client")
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
            publicTopLevelDecls <= 58 && reductionPct > 81.0,
            ":Engine:client top-level public declarations ($publicTopLevelDecls) must stay within 58 and reduce baseline $legacyBaselinePublicDecls by > 81% (actual ${"%.1f".format(reductionPct)}%)",
        )
    }
}

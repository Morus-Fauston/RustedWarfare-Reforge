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
 * targets and their same-package collaborators (enforcing `<= 1,000` physical lines per file
 * and verifying narrow runtime/hotpath invariants on extracted combat modules).
 */
class MonolithLineCountGuardTest {
    private val maxPhysicalLines = 1000
    private val maxSplitCoreSimLines = 950

    private fun resolveRepoRoot(): Path {
        return generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull {
                Files.isDirectory(it.resolve("Engine/core/src/main/kotlin")) &&
                    Files.isDirectory(it.resolve("SimulationTest/src/main/kotlin"))
            }
            ?: error("Could not locate repository root from working directory ${Path.of("").toAbsolutePath()}")
    }

    @Test
    fun split_monolith_families_stay_within_1000_physical_lines() {
        val repoRoot = resolveRepoRoot()
        val guardedRelativePaths = listOf(
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/tactics/CommandDispatcher.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/economy/PlayerBlueprintCommandHandler.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/tactics/MovementCommandHandoff.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/combat/CombatSimulation.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/combat/CombatProjectileSettlement.kt",
            "SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceComparator.kt",
            "SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceStreamValidation.kt",
            "SimulationTest/src/main/kotlin/com/rustedwarfare/reforge/testing/TraceSampleValidators.kt",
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
    fun all_core_research_and_simulation_test_production_sources_stay_within_950_physical_lines() {
        val repoRoot = resolveRepoRoot()
        val guardedRoots = listOf(
            "Engine/core/src/main/kotlin",
            "Engine/client/src/main/kotlin",
            "Engine/research/src/main/kotlin",
            "Engine/pc/src/main/kotlin",
            "Engine/android/src/main/kotlin",
            "SimulationTest/src/main/kotlin",
        )
        val offenders = mutableListOf<String>()
        var checkedFiles = 0
        for (relRoot in guardedRoots) {
            val rootDir = repoRoot.resolve(relRoot)
            assertTrue(Files.isDirectory(rootDir), "Expected production source root to exist: $relRoot")
            Files.walk(rootDir).use { stream ->
                stream
                    .filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kt") }
                    .sorted()
                    .forEach { file ->
                        checkedFiles++
                        val lineCount = Files.readAllLines(file).size
                        if (lineCount > maxSplitCoreSimLines) {
                            val rel = repoRoot.relativize(file).toString().replace('\\', '/')
                            offenders += "$rel ($lineCount > $maxSplitCoreSimLines)"
                        }
                    }
            }
        }
        assertTrue(checkedFiles >= 100, "Expected >= 100 production Kotlin files scanned, got $checkedFiles")
        assertTrue(
            offenders.isEmpty(),
            "Production Kotlin files exceeding $maxSplitCoreSimLines physical lines:\n${offenders.joinToString("\n")}",
        )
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

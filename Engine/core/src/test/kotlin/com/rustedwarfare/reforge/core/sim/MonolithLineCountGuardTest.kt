package com.rustedwarfare.reforge.core.sim

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CommandDispatcher.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/PlayerBlueprintCommandHandler.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MovementCommandHandoff.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CombatSimulation.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CombatProjectileSettlement.kt",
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
    fun split_core_sim_runtime_modules_stay_within_950_physical_lines() {
        val repoRoot = resolveRepoRoot()
        val guardedCoreSimPaths = listOf(
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationContext.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationStepRunner.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationUnitStepAdvance.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/SimulationFogAndSandboxBridge.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MovementPlanningCoordinator.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/AuthorizedTerrainCacheCoordinator.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/TacticalRouteAndConnectionRepair.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/TacticalTaskDriver.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/GuardAndUnloadTaskDriver.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/TacticalEngagementReachability.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MatchRuleEngine.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/FogVisionAndBuildingKnowledgeCommitter.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MutableRuntimeState.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/MutableUnitComponentsAndProjectiles.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/WorldObservationBuilder.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/AiSeatDirectObserver.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/BlueprintWorkScheduler.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/BlueprintTouchdownYielder.kt",
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/FogBuildingGhostMemory.kt",
        )
        for (rel in guardedCoreSimPaths) {
            val file = repoRoot.resolve(rel)
            assertTrue(Files.isRegularFile(file), "Expected split core.sim file to exist: $rel")
            val lineCount = Files.readAllLines(file).size
            assertTrue(
                lineCount <= maxSplitCoreSimLines,
                "$rel has $lineCount physical lines (limit <= $maxSplitCoreSimLines)",
            )
        }
    }

    @Test
    fun combat_projectile_settlement_preserves_narrow_runtime_access_and_hotpath_invariants() {
        val repoRoot = resolveRepoRoot()
        val file = repoRoot.resolve(
            "Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim/CombatProjectileSettlement.kt",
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

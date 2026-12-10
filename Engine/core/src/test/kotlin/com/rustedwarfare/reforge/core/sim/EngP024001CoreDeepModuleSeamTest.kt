package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.knowledge.KnowledgeException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*

/**
 * Static seam and deep-module structural guard for `ENG-P024-001` (`ADR-020`).
 */
class EngP024001CoreDeepModuleSeamTest {
    private val blockComments = Regex("/\\*[\\s\\S]*?\\*/")
    private val lineComments = Regex("//.*")

    private fun stripComments(source: String): String =
        source.replace(blockComments, "").replace(lineComments, "")

    private fun resolveSimDir(): Path {
        val direct = Path.of("src/main/kotlin/com/rustedwarfare/reforge/core/sim").toAbsolutePath()
        if (Files.isDirectory(direct)) return direct
        val repoRoot = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .firstOrNull { Files.isDirectory(it.resolve("Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim")) }
            ?: error("Could not locate core/sim directory from ${Path.of("").toAbsolutePath()}")
        return repoRoot.resolve("Engine/core/src/main/kotlin/com/rustedwarfare/reforge/core/sim")
    }

    @Test
    fun legacy_monoliths_removed_and_deep_modules_exist() {
        val simDir = resolveSimDir()
        assertFalse(Files.exists(simDir.resolve("Model.kt")), "Legacy Model.kt must be physically split and removed")
        assertFalse(Files.exists(simDir.resolve("CommandExecution.kt")), "Legacy CommandExecution.kt must be physically split and removed")

        val expectedModules = listOf(
            "runtime/StepRuntimeAccess.kt",
            "runtime/AiSessionHost.kt",
            "runtime/WorldObservationBuilder.kt",
            "tactics/MovementPlanningCoordinator.kt",
            "tactics/CommandDispatcher.kt",
            "tactics/TacticalTaskDriver.kt",
            "runtime/SandboxCommandExecutor.kt",
            "SimulationContracts.kt",
            "PlayerObservationModel.kt",
            "ObservationModel.kt",
            "runtime/MutableRuntimeState.kt",
        )
        for (name in expectedModules) {
            assertTrue(Files.isRegularFile(simDir.resolve(name)), "Expected deep module $name in core/sim")
        }
    }

    @Test
    fun combat_and_match_rules_depend_only_on_step_runtime_access_seam() {
        val simDir = resolveSimDir()
        val forbidden = Regex("\\bSimulationContext\\b")
        for (name in listOf("combat/CombatSimulation.kt", "economy/MatchRuleEngine.kt")) {
            val codeOnly = stripComments(Files.readString(simDir.resolve(name)))
            assertFalse(
                forbidden.containsMatchIn(codeOnly),
                "$name must depend on StepRuntimeAccess instead of SimulationContext",
            )
            assertTrue(
                codeOnly.contains("StepRuntimeAccess"),
                "$name must declare its narrow StepRuntimeAccess seam",
            )
        }
    }

    @Test
    fun authorized_navigation_terrain_preserves_unknown_player_exception_contract() {
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(TestContentFactory.openScenario())).context
        try {
            val ex = assertFailsWith<KnowledgeException> {
                ctx.authorizedNavigationTerrain(ctx.world, "nonexistent-player")
            }
            assertEquals("unknown-player", ex.code)
            assertEquals("Player is not declared in the current scenario", ex.message)
        } finally {
            ctx.close()
        }
    }
}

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
    fun `split client monoliths and collaborators stay at or below 1000 physical lines`() {
        val repoRoot = findRepoRoot()
        val clientDir = repoRoot.resolve("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client")
        val maxPhysicalLines = 1_000
        val guardedFiles = listOf(
            "SandboxInput.kt",
            "SandboxInputTargetState.kt",
            "SandboxInputPointerRouter.kt",
            "SandboxInputReleaseHandler.kt",
            "SandboxInputKeyAndTouchPlacement.kt",
            "InGameMatchScreen.kt",
            "InGameMatchActorFactory.kt",
            "InGameMatchRenderPipeline.kt",
            "InGameMatchLifecycleController.kt",
            "BootstrapScreen.kt",
            "BootstrapOutGameFactory.kt",
            "BootstrapEvidenceAndAutomation.kt",
            "MatchOrderDispatcher.kt",
            "MatchProductionAndConstructionDispatcher.kt",
            "HudActionPanel.kt",
            "HudActionFloatingCardsController.kt",
            "SettingsScreen.kt",
            "SettingsScreenWidgets.kt",
            "SettingsCategorySectionControls.kt",
            "InGameHudOverlay.kt",
            "InGameHudHitActors.kt",
            "BattlefieldOverlayRenderer.kt",
            "BattlefieldEffectsOverlayRenderer.kt",
            "BattlefieldTacticalOverlayRenderer.kt",
        )
        val violations = mutableListOf<String>()
        for (fileName in guardedFiles) {
            val file = clientDir.resolve(fileName)
            assertTrue(Files.isRegularFile(file), "Missing guarded client source file: $fileName")
            val lineCount = Files.readAllLines(file).size
            if (lineCount > maxPhysicalLines) {
                violations += "$fileName: $lineCount lines (limit $maxPhysicalLines)"
            }
        }
        assertTrue(
            violations.isEmpty(),
            "Client monolith line-count guard failed:\n${violations.joinToString("\n")}",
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
}

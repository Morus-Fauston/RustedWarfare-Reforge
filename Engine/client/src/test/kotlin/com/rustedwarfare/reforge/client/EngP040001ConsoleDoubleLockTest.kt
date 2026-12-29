package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.outgame.MoreMatchRules
import com.rustedwarfare.reforge.client.outgame.OutGameMapCatalog
import com.rustedwarfare.reforge.client.outgame.SkirmishLobbyState
import com.rustedwarfare.reforge.client.hud.HudSandboxConsole
import com.rustedwarfare.reforge.client.hud.HudSidebarProjection
import com.rustedwarfare.reforge.client.session.OfflineRate
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.SandboxCommandStatus
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EngP040001ConsoleDoubleLockTest {

    private fun findPublicScenarioSeed(fileName: String): Path {
        val candidates = listOf(
            Path.of("../SimulationTest/public/scenarios/$fileName"),
            Path.of("../../SimulationTest/public/scenarios/$fileName"),
            Path.of("SimulationTest/public/scenarios/$fileName"),
        )
        return candidates.first { Files.isRegularFile(it) }.toAbsolutePath().normalize()
    }

    @Test
    fun ordinary_skirmish_locks_console_even_under_process_development_flag_and_release_dev_mode_unlocks_it() {
        val seed = findPublicScenarioSeed("phase-six-a-json.json")
        val contentRoot = seed.parent.resolve("../inputs/phase-six-a-sandbox/json").normalize()

        // 1. Even with --development (development = true), ordinary skirmish (developerMode = false) hard-locks deploymentEnabled=false
        val devScreen = BootstrapScreen(
            initialRoot = contentRoot,
            testScenarioSeed = seed,
            selectDefaultTestScenario = false,
            development = true,
            initialContent = true,
            openSetup = true,
        )
        try {
            devScreen.markLobbyExplicitMapChosenForTest(OutGameMapCatalog.defaultEntry())
            devScreen.skirmishLobbyState.moreRules = MoreMatchRules.DEFAULT
            assertFalse(devScreen.prepareSkirmishLobbyLaunchOptionsForTest())
            assertFalse(
                devScreen.currentLaunchOptionsForTest.deploymentEnabled,
                "Ordinary skirmish must force deploymentEnabled=false even when process --development is true",
            )
            assertFalse(devScreen.currentLaunchOptionsForTest.developerMode)

            // Enabling per-match developerMode unlocks deploymentEnabled=true
            devScreen.skirmishLobbyState.moreRules = MoreMatchRules(developerMode = true)
            assertFalse(devScreen.prepareSkirmishLobbyLaunchOptionsForTest())
            assertTrue(devScreen.currentLaunchOptionsForTest.deploymentEnabled)
            assertTrue(devScreen.currentLaunchOptionsForTest.developerMode)
        } finally {
            devScreen.dispose()
        }

        // 2. Release build (development = false) with match developerMode = true or Free Sandbox unlocks both canDeploy and console UI
        val releaseScreen = BootstrapScreen(
            initialRoot = contentRoot,
            testScenarioSeed = seed,
            selectDefaultTestScenario = false,
            development = false,
            initialContent = true,
            openSetup = true,
        )
        try {
            releaseScreen.markLobbyExplicitMapChosenForTest(OutGameMapCatalog.defaultEntry())
            releaseScreen.skirmishLobbyState.moreRules = MoreMatchRules(developerMode = true)
            assertFalse(releaseScreen.prepareSkirmishLobbyLaunchOptionsForTest())
            assertTrue(releaseScreen.currentLaunchOptionsForTest.deploymentEnabled)
            assertTrue(releaseScreen.currentLaunchOptionsForTest.developerMode)
        } finally {
            releaseScreen.dispose()
        }

        // 3. HudSandboxConsole.canOpenConsole obeys matchDeveloperMode in release build and blocks when canDeploy = false
        assertTrue(
            HudSandboxConsole.canOpenConsole(
                development = false,
                commandConsoleOpen = false,
                appPaused = false,
                loading = false,
                hudMenuOpen = false,
                touchControls = false,
                canDeploy = true,
                textFieldFocused = false,
                matchDeveloperMode = true,
            ),
            "Release build (development=false) must open console when per-match developerMode=true and canDeploy=true",
        )
        assertFalse(
            HudSandboxConsole.canOpenConsole(
                development = true,
                commandConsoleOpen = false,
                appPaused = false,
                loading = false,
                hudMenuOpen = false,
                touchControls = false,
                canDeploy = false,
                textFieldFocused = false,
                matchDeveloperMode = false,
            ),
            "Process --development=true must NOT open console when ordinary skirmish sets canDeploy=false",
        )
    }

    private fun minimalScenario(): Scenario {
        val root = Path.of(checkNotNull(System.getProperty("p001.inputs.dir")))
        val map = (ContentLoader.loadMap(root.resolve("maps/p001-controlled.tmx")) as ContentResult.Success).value
        val unit = (ContentLoader.loadUnitVariant(root.resolve("units/weaponless_tank.ini")) as ContentResult.Success).value
        return Scenario(
            "p040-001-console-lock",
            map,
            mapOf("tank" to unit),
            listOf(Player("p1", PlayerControl.LOCAL), Player("p2", PlayerControl.NONE)),
            listOf(
                UnitSpawn("u1", "p1", "tank", Position(110.0, 110.0), 90.0),
                UnitSpawn("u2", "p2", "tank", Position(510.0, 310.0), 0.0),
            ),
            CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            MovementContract(16.0, 4.0),
        )
    }

    @Test
    fun core_host_and_session_double_lock_ordinary_skirmish_all_ai_spectator_and_allow_dev_skirmish() {
        val base = minimalScenario()
        val mapEntry = OutGameMapCatalog.defaultEntry()

        // Ordinary skirmish: deployment disabled -> session.canDeploy = false & submitSandboxCommand rejected by core host
        val normalCfg = SkirmishLobbyState(mapEntry, freeSandboxMode = false).buildLaunchConfig()
        val normalOpts = normalCfg.applyToSandboxOptions(SandboxOptions())
        assertFalse(normalOpts.deploymentEnabled)
        SandboxSession(base, options = normalOpts).use { session ->
            assertFalse(session.canDeploy)
            for (cmd in listOf("/stat set u1 max_hp=250", "/trait set u1 hold_fire=true", "/uvar set u1 xp 7", "/uvar get u1 xp")) {
                assertEquals("deployment-disabled", session.submitSandboxCommand(cmd).code)
            }
            val rejected = session.submitSandboxCommand("/tag add u1 nope")
            assertEquals(SandboxCommandStatus.REJECTED, rejected.status)
            assertEquals("deployment-disabled", rejected.code)
        }

        // Developer-mode skirmish in release config: deploymentEnabled = true -> session.canDeploy = true & command applies
        val devLobby = SkirmishLobbyState(mapEntry, freeSandboxMode = false).apply {
            moreRules = MoreMatchRules(developerMode = true)
        }
        val devOpts = devLobby.buildLaunchConfig().applyToSandboxOptions(SandboxOptions())
        assertTrue(devOpts.deploymentEnabled)
        assertTrue(devOpts.developerMode)
        // Both teams in this fixture own only a tank. Standard victory would remove them on the first tick.
        SandboxSession(base, options = devOpts.copy(matchRulesContract = com.rustedwarfare.reforge.core.sim.MatchRulesContract(
            com.rustedwarfare.reforge.core.sim.MatchWinMode.ELIMINATION, 1f))).use { session ->
            assertTrue(session.canDeploy)
            val queued = session.submitSandboxCommand("/tag add u1 ok")
            assertEquals(SandboxCommandStatus.QUEUED, queued.status)
            session.tick()
            assertEquals(SandboxCommandStatus.APPLIED, session.lastSandboxReceipt?.status)
            for (cmd in listOf("/stat set u1 max_hp=250 armor=12 display_name=Captain", "/uvar set u1 xp 7", "/uvar get u1 xp")) {
                assertEquals(SandboxCommandStatus.QUEUED, session.submitSandboxCommand(cmd).status)
                session.tick()
                assertEquals(SandboxCommandStatus.APPLIED, session.lastSandboxReceipt?.status,
                    "$cmd ${session.lastSandboxReceipt} ${session.observation.units.map { it.unitId }}")
            }
            assertEquals("7", session.lastSandboxReceipt?.generated?.get("u1"))
            assertTrue(session.sandboxCommandFeedback.contains("xp=7"))
            assertTrue(session.selectDeployedUnit("u1"))
            val card = checkNotNull(HudSidebarProjection.project(session, false, false, OfflineRate.NORMAL).selectionCard)
            assertEquals("Captain", card.displayName)
            assertEquals("Captain", card.modified?.title)
            assertTrue(checkNotNull(card.modified).rows.any { it.value == "12" })
        }

        // Pure all-AI spectator scenario always blocks canDeploy AND core OfflineSandboxHost even if deploymentEnabled requested
        val aiOnly = base.copy(players = base.players.map { it.copy(control = PlayerControl.AI) })
        SandboxSession(aiOnly, options = SandboxOptions(deploymentEnabled = true, developerMode = true)).use { session ->
            assertTrue(session.isAllAiSpectator)
            assertFalse(session.canDeploy)
            for (cmd in listOf("/stat set u1 max_hp=250", "/trait set u1 hold_fire=true", "/uvar set u1 xp 7", "/uvar get u1 xp")) {
                assertEquals("deployment-disabled", session.submitSandboxCommand(cmd).code)
            }
            val rejected = session.submitSandboxCommand("/tag add u1 blocked")
            assertEquals(SandboxCommandStatus.REJECTED, rejected.status)
            assertEquals("deployment-disabled", rejected.code)
        }
    }
}

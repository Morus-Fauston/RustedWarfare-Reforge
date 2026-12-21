package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.ai.BasicAiDifficulty
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.PlayerControl
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

class EngP022005LobbyAndSandboxAiWiringTest {

    private fun coreDefinitions() =
        (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units

    @Test
    fun `skirmish lobby mounts live BasicSkirmishAiController for EASY NORMAL HARD without Phase 9 placeholder`() {
        val defs = coreDefinitions()
        val ringAtoll = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, originalDirectory = null, userMapsDirectory = null).first { it.slug == "ring_atoll" }
        val mapPath = ringAtoll.tmxPath ?: Paths.get("ring_atoll.tmx")
        val lobby = SkirmishLobbyState(initialMap = ringAtoll, freeSandboxMode = false)
        // Out-of-the-box default is 1v1 (2 seats, `ENG-P024-009`); add 2 AI seats to test EASY/NORMAL/HARD across 3 AI seats
        assertEquals(2, lobby.seats.size)
        assertNotNull(lobby.addAiSeat())
        assertNotNull(lobby.addAiSeat())
        lobby.assignSeatAiDifficulty(1, SkirmishAiDifficulty.EASY)
        lobby.assignSeatAiDifficulty(2, SkirmishAiDifficulty.NORMAL)
        lobby.assignSeatAiDifficulty(3, SkirmishAiDifficulty.HARD)

        // Verify AI N naming contract (`SPEC §4`)
        assertEquals("AI 1", lobby.seats[1].displayName(UiLanguage.EN))
        assertEquals("AI 2", lobby.seats[2].displayName(UiLanguage.EN))
        assertEquals("AI 3", lobby.seats[3].displayName(UiLanguage.EN))
        assertEquals("AI 1", lobby.seats[1].displayName(UiLanguage.ZH))

        val config = lobby.buildLaunchConfig().copy(
            fogMode = SkirmishFogMode.NONE,
            randomSeed = 202605L,
        )
        val built = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = mapPath,
            map = ringAtoll.mapDefinition,
            definitions = defs,
            displayNameOverride = "Wiring Check",
            launchConfig = config,
        )

        assertTrue(
            built.startupNotices.none { it.contains("九期") || it.contains("Phase IX", ignoreCase = true) },
            "Must not emit Phase IX placeholder notice: ${built.startupNotices}",
        )
        assertEquals(SkirmishAiDifficulty.EASY, built.seatAiDifficulties["p2"])
        assertEquals(SkirmishAiDifficulty.NORMAL, built.seatAiDifficulties["p3"])
        assertEquals(SkirmishAiDifficulty.HARD, built.seatAiDifficulties["p4"])

        val options = config.applyToSandboxOptions(SandboxOptions()).copy(
            mode = SandboxMode.NO_FOG,
            localPlayerId = built.localPlayerId,
            playerColorOverrides = built.playerColorOverrides,
            seatDisplayNames = built.seatDisplayNames,
            seatAiDifficulties = built.seatAiDifficulties,
        )
        SandboxSession(built.scenario, options = options).use { session ->
            assertEquals("basic-skirmish:easy", session.registeredAiControllerIds["p2"])
            assertEquals("basic-skirmish:normal", session.registeredAiControllerIds["p3"])
            assertEquals("basic-skirmish:hard", session.registeredAiControllerIds["p4"])
            assertNull(session.registeredAiControllerIds["p1"], "Local human seat must not register an AI controller")

            val initialP4Units = session.observation.units.count { it.ownerPlayerId == "p4" && it.alive }
            // Advance 25 seconds (1500 ticks @ 60Hz) — HARD AI must spawn units / construct buildings
            repeat(1_500) { session.tick(publishRenderFrame = false) }
            session.tick(publishRenderFrame = true)
            val p4UnitsAfter = session.observation.units.count { it.ownerPlayerId == "p4" && it.alive }
            assertTrue(
                p4UnitsAfter > initialP4Units,
                "Live HARD AI mounted via Skirmish Lobby must actively expand/produce within 1500 ticks " +
                    "(units=$initialP4Units->$p4UnitsAfter)",
            )
        }
    }

    @Test
    fun `free sandbox defaults IDLE seats to NoOpAiController and activates live AI when switched to HARD`() {
        val defs = coreDefinitions()
        val mapEntry = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, originalDirectory = null, userMapsDirectory = null).first { it.slug == "river_crossing" }
        val mapPath = mapEntry.tmxPath ?: Paths.get("river_crossing.tmx")

        // 1. Default Free Sandbox: AI dummy seat defaults to IDLE -> NoOpAiController
        val sandboxLobby = SkirmishLobbyState(initialMap = mapEntry, freeSandboxMode = true)
        assertEquals(SkirmishAiDifficulty.IDLE, sandboxLobby.seats[1].aiDifficulty)
        val idleConfig = sandboxLobby.buildLaunchConfig().copy(
            fogMode = SkirmishFogMode.NONE,
            randomSeed = 77L,
        )
        val builtIdle = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = mapPath,
            map = mapEntry.mapDefinition,
            definitions = defs,
            launchConfig = idleConfig,
        )
        assertEquals(SkirmishAiDifficulty.IDLE, builtIdle.seatAiDifficulties["p2"])
        val idleOptions = idleConfig.applyToSandboxOptions(SandboxOptions(), allowSandboxDeployment = true).copy(
            mode = SandboxMode.NO_FOG,
            localPlayerId = builtIdle.localPlayerId,
            seatDisplayNames = builtIdle.seatDisplayNames,
            seatAiDifficulties = builtIdle.seatAiDifficulties,
        )
        SandboxSession(builtIdle.scenario, options = idleOptions).use { session ->
            assertEquals("noop", session.registeredAiControllerIds["p2"])
            val p2StartUnits = session.observation.units.filter { it.ownerPlayerId == "p2" && it.alive }
            repeat(1_200) { session.tick(publishRenderFrame = false) }
            session.tick(publishRenderFrame = true)
            val p2AfterUnits = session.observation.units.filter { it.ownerPlayerId == "p2" && it.alive }
            assertEquals(p2StartUnits.size, p2AfterUnits.size, "IDLE Free Sandbox dummy must not produce or build")
            assertEquals(
                p2StartUnits.associate { it.unitId to it.position },
                p2AfterUnits.associate { it.unitId to it.position },
                "IDLE Free Sandbox dummy units must remain strictly stationary under NoOpAiController",
            )
        }

        // 2. Switching Free Sandbox dummy seat to HARD mounts live BasicSkirmishAiController
        sandboxLobby.assignSeatAiDifficulty(1, SkirmishAiDifficulty.HARD)
        val activeConfig = sandboxLobby.buildLaunchConfig().copy(
            fogMode = SkirmishFogMode.NONE,
            randomSeed = 77L,
        )
        val builtActive = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = mapPath,
            map = mapEntry.mapDefinition,
            definitions = defs,
            launchConfig = activeConfig,
        )
        assertEquals(SkirmishAiDifficulty.HARD, builtActive.seatAiDifficulties["p2"])
        val activeOptions = activeConfig.applyToSandboxOptions(SandboxOptions(), allowSandboxDeployment = true).copy(
            mode = SandboxMode.NO_FOG,
            localPlayerId = builtActive.localPlayerId,
            seatDisplayNames = builtActive.seatDisplayNames,
            seatAiDifficulties = builtActive.seatAiDifficulties,
        )
        SandboxSession(builtActive.scenario, options = activeOptions).use { session ->
            assertEquals("basic-skirmish:hard", session.registeredAiControllerIds["p2"])
            val p2StartCount = session.observation.units.count { it.ownerPlayerId == "p2" && it.alive }
            repeat(1_500) { session.tick(publishRenderFrame = false) }
            session.tick(publishRenderFrame = true)
            val p2AfterCount = session.observation.units.count { it.ownerPlayerId == "p2" && it.alive }
            assertTrue(
                p2AfterCount > p2StartCount,
                "Free Sandbox dummy switched to HARD must actively produce/build ($p2StartCount->$p2AfterCount)",
            )
        }
    }

    @Test
    fun `RANDOM spawn assignment preserves each AI seat difficulty on its shuffled playerId`() {
        val defs = coreDefinitions()
        val ringAtoll = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, originalDirectory = null, userMapsDirectory = null).first { it.slug == "ring_atoll" }
        val mapPath = ringAtoll.tmxPath ?: Paths.get("ring_atoll.tmx")
        val lobby = SkirmishLobbyState(initialMap = ringAtoll, freeSandboxMode = false)
        assertNotNull(lobby.addAiSeat())
        assertNotNull(lobby.addAiSeat())
        lobby.assignSeatAiDifficulty(1, SkirmishAiDifficulty.EASY)
        lobby.assignSeatAiDifficulty(2, SkirmishAiDifficulty.NORMAL)
        lobby.assignSeatAiDifficulty(3, SkirmishAiDifficulty.HARD)
        lobby.moreRules = lobby.moreRules.copy(spawnAssignment = SkirmishSpawnAssignment.RANDOM)

        val config = lobby.buildLaunchConfig().copy(randomSeed = 9001L)
        val built = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = mapPath,
            map = ringAtoll.mapDefinition,
            definitions = defs,
            launchConfig = config,
        )

        val aiPlayerIds = built.scenario.players.filter { it.control == PlayerControl.AI }.map { it.playerId }.toSet()
        assertEquals(aiPlayerIds, built.seatAiDifficulties.keys)
        assertEquals(
            setOf(SkirmishAiDifficulty.EASY, SkirmishAiDifficulty.NORMAL, SkirmishAiDifficulty.HARD),
            built.seatAiDifficulties.values.toSet(),
        )
        assertFalse(built.localPlayerId in built.seatAiDifficulties)
        assertEquals(BasicAiDifficulty.EASY, SkirmishAiDifficulty.EASY.toCoreAiDifficulty())
        assertEquals(BasicAiDifficulty.NORMAL, SkirmishAiDifficulty.NORMAL.toCoreAiDifficulty())
        assertEquals(BasicAiDifficulty.HARD, SkirmishAiDifficulty.HARD.toCoreAiDifficulty())
        assertNull(SkirmishAiDifficulty.IDLE.toCoreAiDifficulty())
    }

    @Test
    fun `UiStrings removes lobby_ai_pendingPhase9 and keeps ZH and EN key sets strictly identical`() {
        assertFalse(
            "lobby.ai.pendingPhase9" in UiStrings.keysZh(),
            "ZH UiStrings must remove obsolete lobby.ai.pendingPhase9 key",
        )
        assertFalse(
            "lobby.ai.pendingPhase9" in UiStrings.keysEn(),
            "EN UiStrings must remove obsolete lobby.ai.pendingPhase9 key",
        )
        assertEquals(
            UiStrings.keysZh(),
            UiStrings.keysEn(),
            "ZH and EN UiStrings key sets must be 100% identical",
        )
        assertNotEquals("", UiStrings.get("lobby.ai.easy", UiLanguage.ZH))
        assertNotEquals("", UiStrings.get("lobby.ai.normal", UiLanguage.ZH))
        assertNotEquals("", UiStrings.get("lobby.ai.hard", UiLanguage.ZH))
        assertNotNull(UiStrings.get("lobby.seat.aiN", UiLanguage.EN))
    }
}

package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.input.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

class EngP018004SkirmishSeatsAndReplayTest {

    private fun loadBaseAndPhaseSevenDefs(): Pair<Scenario, Map<String, UnitDefinition>> {
        val publicFixtures = System.getProperty("public.fixtures.dir")?.let { Path.of(it) }
            ?: listOf(
                Paths.get("../../SimulationTest/public/inputs"),
                Paths.get("../SimulationTest/public/inputs"),
                Paths.get("SimulationTest/public/inputs"),
            ).first { Files.isDirectory(it) }
        val packRoot = publicFixtures.resolve("phase-seven-sandbox/json/package")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(
            ContentLoader.loadContentPack(packRoot),
        ).value
        val p001Root = System.getProperty("p001.inputs.dir")?.let { Path.of(it) }
            ?: publicFixtures.resolve("production-combat/combat")
        val base = ControlledScenario.load(p001Root)
        return base to pack.units
    }

    @Test
    fun `SandboxSession source file contains zero hardcoded p1 literals`() {
        val candidates = listOf(
            Paths.get("src/main/kotlin/com/rustedwarfare/reforge/client/session/SandboxSession.kt"),
            Paths.get("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/session/SandboxSession.kt"),
        )
        val file = assertNotNull(candidates.firstOrNull { Files.isRegularFile(it) }, "Could not locate SandboxSession.kt")
        val content = Files.readString(file)
        assertFalse(content.contains("\"p1\""), "SandboxSession.kt must contain 0 hardcoded \"p1\" string literals")
    }

    @Test
    fun `Local human can command arbitrary seats p3 p8 and p10 with custom palette colors and voluntary surrender`() {
        val (base, defs) = loadBaseAndPhaseSevenDefs()
        val maint = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(defs)

        for ((humanId, colorIdx) in listOf("p3" to 8, "p8" to 5, "p10" to 9)) {
            val players = (1..10).map { idx ->
                val pid = "p$idx"
                Player(
                    playerId = pid,
                    control = if (pid == humanId) PlayerControl.LOCAL else PlayerControl.AI,
                    teamId = if (pid == humanId) "team-A" else "team-B",
                )
            }
            val spawns = listOf(
                UnitSpawn("$humanId-cc", humanId, "commandCenter", Position(180.0, 180.0), 0.0),
                UnitSpawn("$humanId-builder", humanId, "builder", Position(260.0, 180.0), 0.0),
                UnitSpawn("$humanId-fac", humanId, "landFactory", Position(340.0, 180.0), 0.0),
                UnitSpawn("p1-enemy-cc", "p1", "commandCenter", Position(520.0, 320.0), 0.0),
            )
            val scene = Scenario(
                scenarioId = "seat-$humanId",
                map = base.map,
                unitDefinitions = defs,
                players = players,
                units = spawns,
                coordinateModel = base.coordinateModel,
                timeModel = base.timeModel,
                movementContract = base.movementContract,
                combatContract = CombatContract(12345, -1, spawns.mapIndexed { i, u -> u.unitId to (i + 8L) }.toMap(), spawns.size + 8L),
                economyContract = EconomyContract(players.associate { it.playerId to 12_000L }),
                maintenanceContract = maint,
                matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
            )
            val customRgb = MatchPlayerColors.PALETTE_RGB[colorIdx]
            val opts = SandboxOptions(
                mode = SandboxMode.MEMORY,
                shareAlliedVision = true,
                localPlayerId = humanId,
                playerColorOverrides = mapOf(humanId to customRgb),
                matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
            )

            SandboxSession(scene, options = opts).use { session ->
                assertEquals(humanId, session.localPlayerId)
                assertEquals(customRgb, session.renderResources.playerColorRgb(humanId))
                assertEquals(humanId, session.renderResources.localPlayerId)

                // Select & move builder as p3/p8/p10
                session.select(Position(260.0, 180.0))
                assertEquals("$humanId-builder", session.selectedId)
                val moveRes = assertNotNull(session.move(Position(260.0, 240.0)))
                assertIs<ActionResult.Accepted>(moveRes)

                // Select & produce unit in factory as p3/p8/p10
                session.select(Position(340.0, 180.0))
                assertEquals("$humanId-fac", session.selectedId)
                val prodRes = assertNotNull(session.produce("c_tank"))
                assertIs<ActionResult.Accepted>(prodRes)

                // Voluntary surrender as p3/p8/p10 -> eliminates human seat and finishes match (`team-B` wins)
                assertTrue(session.canSurrender)
                val surrRes = assertNotNull(session.surrender())
                assertIs<ActionResult.Accepted>(surrRes)
                assertTrue(session.isLocalPlayerEliminated)
                assertTrue(session.isMatchFinished)
                assertFalse(session.canSurrender)
            }
        }
    }

    @Test
    fun `TmxSkirmishScenarioBuilder wires 10 seats, random spawns, Standard Base mode, credits, No Nukes, and Phase IX AI notice`() {
        val (_, defs) = loadBaseAndPhaseSevenDefs()
        val ringAtoll = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, originalDirectory = null, userMapsDirectory = null).first { it.slug == "ring_atoll" }
        val mapPath = ringAtoll.tmxPath ?: Paths.get("ring_atoll.tmx")
        val lobby = SkirmishLobbyState(initialMap = ringAtoll, freeSandboxMode = false)
        while (lobby.canAddSeat) {
            lobby.addAiSeat(SkirmishAiDifficulty.HARD)
        }
        assertEquals(10, lobby.seats.size)
        // Put local human on spawnPoint 10 (`p10`) with P9 Indigo (`colorIndex = 8`)!
        lobby.assignSeatSpawnPoint(0, 10)
        lobby.assignSeatColor(0, 8)
        lobby.applyFreeForAllTeams()
        lobby.startingCredits = SkirmishStartingCredits.CREDITS_50000
        lobby.moreRules = MoreMatchRules(
            incomeMultiplier = SkirmishIncomeMultiplier.X3_0,
            sharedVision = false,
            spawnAssignment = SkirmishSpawnAssignment.FIXED,
            startingUnits = SkirmishStartingUnits.STANDARD_BASE,
            noNukes = true,
        )

        val fixedCfg = lobby.buildLaunchConfig().copy(randomSeed = 42L)
        val builtFixed = TmxSkirmishScenarioBuilder.buildFromMap(
            mapPath = mapPath,
            map = ringAtoll.mapDefinition,
            definitions = defs,
            displayNameOverride = "Ring Atoll 10P",
            launchConfig = fixedCfg,
        )
        assertEquals("p10", builtFixed.localPlayerId)
        assertEquals(MatchPlayerColors.PALETTE_RGB[8], builtFixed.playerColorOverrides["p10"])
        assertEquals(10, builtFixed.scenario.players.count { it.playerId.startsWith("p") })
        assertEquals(PlayerControl.LOCAL, builtFixed.scenario.players.first { it.playerId == "p10" }.control)
        assertEquals(9, builtFixed.scenario.players.count { it.control == PlayerControl.AI })
        assertFalse(builtFixed.scenario.nukesEnabled)
        assertEquals(MatchWinMode.STANDARD, builtFixed.scenario.matchRulesContract?.winMode)
        assertEquals(3.0f, builtFixed.scenario.matchRulesContract?.incomeMultiplier)
        assertEquals(50_000L, builtFixed.scenario.economyContract?.initialBalances?.get("p10"))
        // STANDARD_BASE: each active player gets exactly 1 commandCenter (no extra builders/tanks)
        for (idx in 1..10) {
            val pid = "p$idx"
            val ownUnits = builtFixed.scenario.units.filter { it.ownerPlayerId == pid }
            assertEquals(1, ownUnits.size, "STANDARD_BASE must spawn 1 commandCenter for $pid")
            assertEquals("commandCenter", ownUnits.single().typeId)
        }
        assertTrue(
            builtFixed.startupNotices.none { it.contains("九期") || it.contains("Phase IX", ignoreCase = true) },
            "Phase IX live AI wiring must no longer emit Phase IX placeholder notice, got ${builtFixed.startupNotices}",
        )
        assertEquals(9, builtFixed.seatAiDifficulties.size, "All 9 AI seats must carry configured difficulties")
        assertTrue(builtFixed.seatAiDifficulties.values.all { it != SkirmishAiDifficulty.IDLE })
        assertIs<InitResult.Accepted>(SimulationContext.initialize(builtFixed.scenario)).context.close()

        // RANDOM spawn assignment: different seeds deterministically shuffle seat spawn assignments
        val randomCfgA = fixedCfg.copy(
            moreRules = fixedCfg.moreRules.copy(spawnAssignment = SkirmishSpawnAssignment.RANDOM),
            randomSeed = 1001L,
        )
        val randomCfgB = fixedCfg.copy(
            moreRules = fixedCfg.moreRules.copy(spawnAssignment = SkirmishSpawnAssignment.RANDOM),
            randomSeed = 999999L,
        )
        val builtRandA = TmxSkirmishScenarioBuilder.buildFromMap(mapPath, ringAtoll.mapDefinition, defs, "RandA", randomCfgA)
        val builtRandB = TmxSkirmishScenarioBuilder.buildFromMap(mapPath, ringAtoll.mapDefinition, defs, "RandB", randomCfgB)
        assertEquals(10, builtRandA.scenario.players.count { it.playerId.startsWith("p") })
        assertEquals(MatchPlayerColors.PALETTE_RGB[8], builtRandA.playerColorOverrides[builtRandA.localPlayerId])
        assertNotEquals(
            builtRandA.playerColorOverrides,
            builtRandB.playerColorOverrides,
            "Distinct seeds in RANDOM spawn mode must shuffle spawn-to-seat assignments",
        )
    }

    @Test
    fun `SandboxSession strictly blocks full-map replay during 2v2 mid-match elimination and unlocks only after match end`() {
        val (base, defs) = loadBaseAndPhaseSevenDefs()
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "team-A"),
            Player("p2", PlayerControl.AI, "team-A"),
            Player("p3", PlayerControl.LOCAL, "team-B"),
        )
        val spawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(100.0, 100.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(100.0, 260.0), 0.0),
            UnitSpawn("p3-cc", "p3", "commandCenter", Position(540.0, 300.0), 0.0),
        )
        val scene = Scenario(
            scenarioId = "replay-isolation-2v2",
            map = base.map,
            unitDefinitions = defs,
            players = players,
            units = spawns,
            coordinateModel = base.coordinateModel,
            timeModel = base.timeModel,
            movementContract = base.movementContract,
            combatContract = CombatContract(12345, -1, spawns.mapIndexed { i, u -> u.unitId to (i + 8L) }.toMap(), spawns.size + 8L),
            economyContract = EconomyContract(players.associate { it.playerId to 5_000L }),
            maintenanceContract = TmxSkirmishScenarioBuilder.buildDefaultMaintenanceContract(defs),
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
        val opts = SandboxOptions(
            mode = SandboxMode.MEMORY,
            shareAlliedVision = true,
            deploymentEnabled = true,
            localPlayerId = "p1",
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
        SandboxSession(scene, options = opts).use { session ->
            session.tick()
            assertTrue(session.observation.units.none { it.unitId == "p3-cc" }, "Enemy p3-cc starts hidden in fog")

            // p1 surrenders mid-match while ally p2 is still alive
            assertIs<ActionResult.Accepted>(assertNotNull(session.surrender()))
            assertTrue(session.isLocalPlayerEliminated)
            assertFalse(session.isMatchFinished)

            // Mid-match full-map replay MUST be denied (`false`) and keep p3-cc hidden!
            assertFalse(session.enterPostMatchFullMapReplay())
            assertFalse(session.isPostMatchFullMapReplay)
            assertTrue(session.observation.units.none { it.unitId == "p3-cc" })

            // Destroy enemy p3-cc -> Team A wins -> match finishes -> full-map replay unlocks!
            session.submitSandboxCommand("/destroy p3-cc")
            session.tick()
            assertTrue(session.isMatchFinished)
            assertTrue(session.enterPostMatchFullMapReplay())
            assertTrue(session.isPostMatchFullMapReplay)
            assertTrue(session.frame.terrain.all { it.known && it.visible }, "Full-map replay reveals all map tiles")
            assertTrue(session.observation.units.any { it.unitId == "p3-cc" }, "Full-map replay reveals destroyed enemy base")
        }
    }
}

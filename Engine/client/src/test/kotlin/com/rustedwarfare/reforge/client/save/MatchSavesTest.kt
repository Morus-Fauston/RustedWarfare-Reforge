package com.rustedwarfare.reforge.client.save

import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.content.*
import java.nio.file.Paths
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class MatchSavesTest {
    @TempDir lateinit var temp: Path
    private val camera = MapCamera(Position(650.125, 428.75), 1.375)
    private val pack by lazy { builtInSavePack() }
    private val entry by lazy { OutGameMapCatalog.defaultEntry(originalDirectory = null, userMapsDirectory = null) }
    private val files by lazy { MatchSaveRepository(temp.resolve("saves")) }
    private val saves by lazy { MatchSaves(files, pack, listOf(entry)) }

    private fun play(free: Boolean, test: (SandboxSession, SkirmishLaunchConfig) -> Unit) {
        val config = SkirmishLobbyState(entry, free).buildLaunchConfig()
        val built = TmxSkirmishScenarioBuilder.build(entry.tmxPath!!, pack.content.units, null, entry.localizedTitle(), config)
        val options = config.applyToSandboxOptions(SandboxOptions(), free).copy(localPlayerId = built.localPlayerId)
        SandboxSession(built.scenario, options = options).use { live ->
            repeat(16) { live.tick() }
            test(live, config)
        }
    }

    @Test fun bundledMapSurvivesLanguageChange() {
        val before = UiStrings.currentLanguage
        try {
            UiStrings.currentLanguage = UiLanguage.ZH
            play(false) { live, config ->
                saves.write("slot-1", live, camera, config)
                UiStrings.currentLanguage = UiLanguage.EN
                assertNotEquals(config.mapDisplayName, entry.localizedTitle())
                val result = saves.read("slot-1")
                assertNotNull(result.value, result.status.toString()).use {
                    assertEquals(config, it.launch)
                    assertEquals(live.scenario.scenarioId, it.match.scenario.scenarioId)
                }
            }
        } finally { UiStrings.currentLanguage = before }
    }

    @Test fun cameraTenGroupsAndNextWorldStepSurviveBothLaunchModes() {
        for (free in listOf(false, true)) play(free) { live, config ->
            val mine = live.observation.units.first { it.alive && it.ownerPlayerId == live.localPlayerId }
            val ids = List(10) { listOf(mine.unitId, "gone", "p2-hidden") }
            live.selectionController.restoreGroups(ids)
            assertEquals(List(10) { listOf(mine.unitId) }, live.selectionController.snapshotGroups())
            saves.write("slot-1", live, camera, config)
            val rows = saves.scan()
            assertEquals(MatchSaveRepository.slots, rows.map { it.slotId })
            val summary = rows[1]
            assertEquals(15L, summary.header?.stepIndex)
            assertEquals(SaveCompatibilityStatus.COMPATIBLE, summary.status)
            assertEquals(pack.content.fingerprint, summary.header?.contentDigestSha256)
            val load = assertNotNull(saves.read("slot-1").value)
            assertEquals(config, load.launch)
            assertEquals(camera, load.view.camera)
            SandboxSession(load.match.scenario, options = live.options, generation = 17,
                restored = load.match, restoredView = load.view).use { copy ->
                copy.selectionController.restoreGroups(load.view.groups)
                assertEquals(live.nextStep, copy.nextStep)
                assertEquals(List(10) { 1 }, (0..9).map(copy::groupCount))
                repeat(90) {
                    live.tick()
                    copy.tick()
                    assertEquals(live.observation.units.map { it.unitId to it.position },
                        copy.observation.units.map { it.unitId to it.position })
                    assertEquals(live.observation.stepIndex, copy.observation.stepIndex)
                }
            }
        }
    }

    @Test fun scanAndReadReportFailuresAndKeepOlderFightingSave() = play(false) { live, config ->
        assertFailsWith<IllegalArgumentException> { saves.write("autosave", live, camera, config) }
        saves.write("slot-2", live, camera, config)
        live.tick()
        saves.write("slot-2", live, camera, config)
        Files.write(temp.resolve("saves/slot-2.sav"), byteArrayOf(0))
        assertTrue(saves.scan()[2].backupFallbackAvailable)
        assertEquals(SaveCompatibilityStatus.MAP_MISSING, MatchSaves(files, pack, emptyList()).read("slot-2").status)
        val backup = saves.read("slot-2")
        assertTrue(backup.recoveredFromBackup)
        assertEquals(15L, backup.stepIndex)
        assertNotNull(backup.value).close()
        saves.delete("slot-2")
        assertTrue(saves.scan().all { it.empty })
    }

    @Test fun fixedScriptCannotEnableShortcutsOrAutosaveEvenWithALaunchConfig() {
        for (free in listOf(true, false)) play(free) { live, config ->
            val normal = SandboxConfiguration(temp, live.options, skirmishMapPath = config.tmxPath, skirmishLaunchConfig = config)
            assertEquals(config, SandboxLoad(1, normal).playableConfig())
            val scenario = TestScenarioChoice.fromPack(temp, pack, live.scenario)
            assertNull(SandboxLoad(2, normal.copy(testScenario = scenario)).playableConfig())
        }
    }

    @Test fun quickLoadUsesNewestVerifiedPayloadIncludingActualBackupTime() = play(false) { live, config ->
        var time = 1L
        val timed = MatchSaves(files, pack, listOf(entry)) { time++ }
        timed.write("slot-1", live, camera, config)
        live.tick()
        timed.write("slot-4", live, camera, config)
        live.tick()
        timed.write("slot-1", live, camera, config)
        val main = temp.resolve("saves/slot-1.sav")
        val bytes = Files.readAllBytes(main)
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        Files.write(main, bytes)
        val latest = assertNotNull(timed.latest())
        assertEquals("slot-4", latest.header?.slotId)
        assertEquals(16L, latest.stepIndex)
        assertNotNull(latest.value).close()
    }

    @Test fun periodicSaveIsPublishedEvenBetweenRenderFrames() = play(true) { live, config ->
        val calls = mutableListOf<Long>()
        live.localState.periodicSave = {
            calls += live.observation.stepIndex
            assertTrue(saves.auto(live, camera, config, leaving = false))
        }
        while (live.nextStep < 18_002) live.tick(publishRenderFrame = false)
        assertEquals(listOf(18_000L), calls)
        val result = saves.read("autosave")
        assertEquals(18_000L, result.stepIndex)
        assertNotNull(result.value).use { assertEquals(18_001L, it.match.nextStep) }
    }

    @Test fun spectatorResumesChosenFoggedSeatBeforeFirstFrame() {
        val lobby = SkirmishLobbyState(entry, false)
        assertTrue(lobby.setSpectatorMode(true))
        val config = lobby.buildLaunchConfig()
        val built = TmxSkirmishScenarioBuilder.build(entry.tmxPath!!, pack.content.units, null, entry.localizedTitle(), config)
        val options = config.applyToSandboxOptions(SandboxOptions())
        SandboxSession(built.scenario, options = options).use { live ->
            repeat(35) { live.tick() }
            assertTrue(live.setSpectatorPerspectiveBySlot(1))
            assertNotEquals(SandboxMode.NO_FOG, live.options.mode)
            saves.write("slot-1", live, camera, config)
            val load = assertNotNull(saves.read("slot-1").value)
            SandboxSession(load.match.scenario, options = options, restored = load.match,
                restoredView = load.view).use { copy ->
                assertEquals(live.spectatorViewPlayerId, copy.spectatorViewPlayerId)
                assertEquals(live.observation.units.map { it.unitId }, copy.observation.units.map { it.unitId })
            }
        }
    }

    @Test fun sourceChangedOnDiskRejectsQuickLoadBeforeReplacingCurrentGame() {
        val root = Paths.get(System.getProperty("repo.root")).resolve("Engine/core/src/main/resources/content/reforge-core")
        val dir = temp.resolve("source")
        Files.walk(root).use { paths -> paths.forEach { path ->
            val dest = dir.resolve(root.relativize(path))
            if (Files.isDirectory(path)) Files.createDirectories(dest) else Files.copy(path, dest)
        } }
        val checked = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(dir)).value
        val local = ContentPackChoice(checked, checked.units.keys.first())
        val game = MatchSaves(files, local, listOf(entry))
        val config = SkirmishLobbyState(entry, false).buildLaunchConfig()
        val built = TmxSkirmishScenarioBuilder.build(entry.tmxPath!!, local.content.units, null, entry.localizedTitle(), config)
        SandboxSession(built.scenario, options = config.applyToSandboxOptions(SandboxOptions())).use { live ->
            repeat(5) { live.tick() }
            game.write("slot-1", live, camera, config)
            assertNotNull(game.read("slot-1").value).close()
            Files.write(dir.resolve("pack.json"), byteArrayOf(0))
            val result = game.latest()
            result?.value?.close()
            assertEquals(SaveCompatibilityStatus.CONTENT_PACK_MISMATCH, result?.status)
            live.tick()
            assertTrue(live.isOpen)
            assertEquals(6L, live.nextStep)
        }
    }

    @Test fun distantUnloadStillDispatchesAfterCheckpoint() {
        val fixtures = Paths.get(System.getProperty("public.fixtures.dir"))
        val base = ControlledScenario.load(fixtures.resolve("platform-basics/maintenance"))
        val defs = assertIs<ContentResult.Success<LoadedContentPack>>(
            ContentLoader.loadContentPack(fixtures.resolve("authored-roles/package"))).value.units
        val scene = base.copy(
            unitDefinitions = defs, maintenanceContract = null,
            units = listOf(
                UnitSpawn("carrier", "p1", "support_hover", Position(210.0, 230.0), 90.0),
                UnitSpawn("cargo", "p1", "scout_hull", Position(224.0, 230.0), 90.0),
                UnitSpawn("watch", "p2", "scout_hull", Position(260.0, 230.0), 270.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("carrier" to 8L, "cargo" to 9L, "watch" to 10L), 11L),
            economyContract = EconomyContract(base.players.associate { it.playerId to 4000L }),
        )
        SandboxSession(scene).use { live ->
            live.select(Position(224.0, 230.0))
            assertIs<ActionResult.Accepted>(live.command(Position(210.0, 230.0)))
            repeat(40) { live.tick() }
            live.select(live.observation.units.single { it.unitId == "carrier" }.position)
            assertIs<ActionResult.Accepted>(live.unloadAt(Position(310.25, 230.5)))
            live.tick()
            assertTrue(live.hasPendingUnload("carrier"))
            val header = SaveSlotHeader("slot-3", SaveMatchMode.FREE_SANDBOX, "transport", "Transport",
                live.nextStep - 1, .5, "2P", 1, "test", "c".repeat(64), emptyList())
            files.save(header) { live.localState.write(this, camera, live) }
            val restored = assertNotNull(files.load("slot-3", SaveRequirements("test", "c".repeat(64)) { true }) {
                readWorld(scene.map, defs)
            }.value)
            val view = SavedView.read(assertNotNull(restored.attachment))
            SandboxSession(scene, restored = restored, restoredView = view).use { copy ->
                assertTrue(copy.hasPendingUnload("carrier"))
                repeat(180) {
                    live.tick()
                    copy.tick()
                    assertEquals(live.observation.units.map { it.position to it.transport?.passengerCount },
                        copy.observation.units.map { it.position to it.transport?.passengerCount })
                }
                assertEquals(0, copy.observation.units.single { it.unitId == "carrier" }.transport?.passengerCount)
            }
        }
    }

    @Test fun periodicAndExitSavesRequireAnUnfinishedPlayableStep() {
        for (ended in listOf(false, true)) for (leaving in listOf(false, true)) {
            for (step in listOf(-1L, 0L, 1L, 17999L, 18000L, 18001L, 36000L)) {
                val expected = !ended && step > 0 && (leaving || step == 18000L || step == 36000L)
                assertEquals(expected, shouldAutosave(step, ended, leaving))
            }
        }
    }

    @Test fun hiddenDecisionBecomesReadableAfterSettlementAndAutosaveStaysUntouched() = play(false) { live, config ->
        assertNotEquals(SandboxMode.NO_FOG, live.options.mode)
        repeat(120) { live.tick() }
        val id = live.registeredAiControllerIds.keys.first()
        val target = live.observation.units.first().copy(ownerPlayerId = id)
        assertTrue(assertNotNull(live.aiSummary.line(target)).endsWith("| unknown"))
        assertTrue(saves.auto(live, camera, config, leaving = true))
        val file = temp.resolve("saves/autosave.sav")
        val fighting = Files.readAllBytes(file)
        assertIs<ActionResult.Accepted>(live.surrender())
        repeat(5) { if (!live.isMatchFinished) live.tick() }
        assertTrue(live.isMatchFinished)
        assertFalse(saves.auto(live, camera, config, leaving = true))
        assertTrue(live.enterPostMatchFullMapReplay())
        assertFalse("unknown" in assertNotNull(live.aiSummary.line(target)))
        assertNotNull(live.aiSummary.line(null))
        assertNull(live.aiSummary.line(target.copy(ownerPlayerId = live.localPlayerId)))
        assertFalse(saves.auto(live, camera, config, leaving = true))
        assertContentEquals(fighting, Files.readAllBytes(file))
    }

    @Test fun idleSlotIsReadOnlyAndAllSaveKeysHaveBothTranslations() {
        val config = SkirmishLobbyState(entry, true).buildLaunchConfig()
        val seat = config.immutableSeats.first { it.kind == MatchSeatKind.AI }
        for (level in SkirmishAiDifficulty.entries) {
            val current = seat.copy(aiDifficulty = level)
            assertFalse(current.styleEnabled(false))
            assertEquals(level != SkirmishAiDifficulty.IDLE, current.styleEnabled(true))
        }
        assertEquals(uiStringTableZh.keys, uiStringTableEn.keys)
        assertTrue("save.write" in uiStringTableZh)
        for (key in uiStringTableZh.keys.filter { it.startsWith("save.") }) {
            for (lang in UiLanguage.entries) assertTrue(UiStrings.get(key, lang).isNotBlank())
        }
    }

    @Test fun confirmBeforeReplacingOrDeletingAndNeverWriteAutoByHand() = play(true) { live, config ->
        saves.write("slot-1", live, camera, config)
        val rows = saves.scan()
        val save = SlotMenu(true, rows)
        assertNull(save.primary(rows[0]))
        val replace = SlotTarget(SlotAction.SAVE, "slot-1")
        assertNull(save.select(replace))
        assertEquals(replace, save.confirmation)
        assertNull(save.select(SlotTarget(SlotAction.CANCEL)))
        assertNull(save.confirmation)
        assertNull(save.select(replace))
        assertEquals(replace, save.select(SlotTarget(SlotAction.CONFIRM)))
        assertEquals(save.primary(rows[2]), save.select(SlotTarget(SlotAction.SAVE, "slot-2")))
        val read = SlotMenu(false, rows)
        assertNull(read.primary(rows[2]))
        val delete = SlotTarget(SlotAction.DELETE, "slot-1")
        assertNull(read.select(delete))
        assertEquals(delete, read.select(SlotTarget(SlotAction.CONFIRM)))
        assertNull(SandboxLoad(1, SandboxConfiguration(temp, live.options)).playableConfig())
    }
}

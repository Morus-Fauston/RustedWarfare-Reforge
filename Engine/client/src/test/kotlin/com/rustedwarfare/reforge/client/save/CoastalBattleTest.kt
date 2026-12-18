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

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.badlogic.gdx.utils.Array

class CoastalBattleTest {
    @TempDir lateinit var temp: Path
    private val camera = MapCamera(Position(395.125, 325.75), 1.125)
    private val entry by lazy { OutGameMapCatalog.defaultEntry(null, null) }
    private val file get() = temp.resolve("saves/slot-1.sav")
    private val group = linkedSetOf("left", "center", "right")
    private val groups = List(10) { if (it == 0) group.toList() else emptyList() }

    private fun coast(): Path {
        val root = Paths.get(System.getProperty("repo.root")).resolve("Engine/core/src/main/resources/content/reforge-core")
        val dir = temp.resolve("coast")
        Files.walk(root).use { files -> files.forEach { source ->
            val to = dir.resolve(root.relativize(source))
            when {
                Files.isDirectory(source) -> Files.createDirectories(to)
                source.toString().endsWith(".json") -> {
                    val text = String(Files.readAllBytes(source), Charsets.UTF_8)
                        .replace("reforge:core", "custom:coast")
                        .replace("\"collisionLength\": 102", "\"collisionLength\": 164")
                    val next = if (source.fileName.toString() == "heavyTank.json") {
                        text.replace("\"radius\": 15", "\"radius\": 42")
                    } else text
                    Files.write(to, next.toByteArray())
                }
                else -> Files.copy(source, to)
            }
        } }
        return dir
    }

    private fun ready(state: ContentPackSelectionSession): ContentPackChoice {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (state.busy && System.nanoTime() < deadline) {
            if (!state.poll()) Thread.sleep(5)
        }
        assertFalse(state.busy)
        assertNull(state.reloadError)
        return assertNotNull(state.choice())
    }

    private fun toggle(state: ContentPackSelectionSession, enable: Boolean): ContentPackChoice {
        val font = BitmapFont(BitmapFont.BitmapFontData(), Array.with(TextureRegion()), true)
        val skin = Skin()
        val generation = state.reloadGeneration
        try {
            DualColumnPackManagerView(skin, PackManagerKind.CONTENT_PACKS, { UiTheme.DEFAULT }, { null }, { font },
                onMovePriority = { _, _ -> fail() },
                onSetPackEnabled = { id, value -> state.selectPackage(id); state.enable(value) },
                onReload = { state.reload() },
            ).use { manager ->
                fun update() = manager.setEntries(state.packages.map {
                    DualColumnPackEntry(it.id, it.name, it.id, it in state.enabledPackages,
                        badgeStyle = PackIconBadgeStyle.CUSTOM_CONTENT)
                })
                update()
                assertTrue(manager.triggerPackActionForTest("amber.scouts.json", if (enable) "enable" else "disable"))
                update()
                manager.reloadButton.triggerClick()
                assertTrue(state.reloading)
                assertTrue(state.reloadGeneration > generation)
                return ready(state)
            }
        } finally { skin.dispose(); font.dispose() }
    }

    private fun battle(pack: ContentPackChoice, config: SkirmishLaunchConfig): Scenario {
        val defs = pack.content.units
        val ship = defs.getValue("heavyBattleship")
        assertEquals(164.0, assertIs<MovementCollisionShape.Rectangle>(ship.movementCollision).length)
        assertTrue(assertNotNull(ship.combat).weaponAssembly.slots.size > 1)
        assertEquals(42.0, defs.getValue("heavyTank").radius)
        assertEquals(MovementType.HOVER, defs.getValue("hoverTank").movement.type)
        assertNotNull(defs.getValue("builder").builder)
        val template = TmxSkirmishScenarioBuilder.build(entry.tmxPath!!, defs, null, entry.localizedTitle(), config).scenario
        val units = listOf(
            UnitSpawn("left", "p1", "hoverTank", Position(110.0, 270.0), 0.0),
            UnitSpawn("center", "p1", "heavyTank", Position(120.0, 355.0), 0.0),
            UnitSpawn("right", "p1", "hoverTank", Position(110.0, 445.0), 0.0),
            UnitSpawn("ship", "p1", "heavyBattleship", Position(490.0, 360.0), 90.0),
            UnitSpawn("repair", "p1", "builder", Position(65.0, 520.0), 0.0),
            UnitSpawn("north", "p2", "c_tank", Position(310.0, 235.0), 180.0),
            UnitSpawn("south", "p3", "c_tank", Position(325.0, 510.0), 180.0),
        )
        return template.copy(units = units, combatContract = CombatContract(config.combatSeed, -1,
            units.mapIndexed { i, unit -> unit.unitId to i + 8L }.toMap(), 100L))
    }

    private fun open(scene: Scenario, options: SandboxOptions): SandboxSession {
        val game = SandboxSession(scene, options = options)
        try {
            assertEquals(2, game.registeredAiControllerIds.size)
            assertNotEquals(SandboxMode.NO_FOG, game.options.mode)
            game.tick()
            game.selectionController.restoreGroups(groups)
            val line = FormationSpec(Position(340.0, 245.0), Position(340.0, 490.0), FormationShape.LINE)
            assertIs<ActionResult.Accepted>(game.deployFormation(line, UnitTaskKind.ATTACK_MOVE, members = group))
            assertIs<ActionResult.Accepted>(game.rallyWait(Position(310.0, 375.0), append = true, members = group))
            assertIs<ActionResult.Accepted>(game.patrol(Position(235.0, 265.0), true, group))
            repeat(30) { game.tick() }
            assertFalse(game.isMatchFinished)
            val tasks = game.observation.units.filter { it.unitId in group }.flatMap { it.tasks }.map { it.kind }
            assertTrue(tasks.containsAll(listOf(UnitTaskKind.ATTACK_MOVE, UnitTaskKind.RALLY_WAIT, UnitTaskKind.PATROL)), "$tasks")
            return game
        } catch (failure: Throwable) {
            game.close()
            throw failure
        }
    }

    @Test fun reloadedCompositionRestoresTheWholeBattleThroughVictory() {
        ContentPackSelectionSession().use { packs ->
            val addon = Paths.get(System.getProperty("public.fixtures.dir")).resolve("content-packs/amber-scouts-json")
            packs.reload(listOf(coast(), addon))
            val first = ready(packs)
            assertEquals(2, first.content.packages.size)
            val lobby = SkirmishLobbyState(entry, false)
            assertNotNull(lobby.addAiSeat(SkirmishAiDifficulty.HARD))
            lobby.assignSeatTeam(2, 1)
            lobby.assignSeatAiPersonality(1, SkirmishAiPersonality.AGGRESSIVE)
            lobby.assignSeatAiPersonality(2, SkirmishAiPersonality.DEFENSIVE)
            lobby.updateWinMode(SkirmishWinMode.ELIMINATION)
            val config = lobby.buildLaunchConfig().copy(randomSeed = 7309L)
            val scene = battle(first, config)
            val options = config.applyToSandboxOptions(SandboxOptions())
            fun saves(pack: ContentPackChoice) = MatchSaves(MatchSaveRepository(file.parent), pack, listOf(entry)) { 1000L }
            open(scene, options).use { live ->
                open(scene, options).use { saves(first).write("slot-1", it, camera, config) }
                val bytes = Files.readAllBytes(file)
                val changed = toggle(packs, false)
                val wrong = saves(changed)
                assertEquals(SaveCompatibilityStatus.CONTENT_PACK_MISMATCH, wrong.scan()[1].status)
                val rejected = wrong.read("slot-1")
                assertEquals(SaveCompatibilityStatus.CONTENT_PACK_MISMATCH, rejected.status)
                assertNull(rejected.value)
                assertSame(changed.content, packs.composition)
                assertContentEquals(bytes, Files.readAllBytes(file))
                val original = toggle(packs, true)
                assertNotSame(first.content, original.content)
                assertEquals(first.content.fingerprint, original.content.fingerprint)
                val repo = saves(original)
                assertEquals(SaveCompatibilityStatus.COMPATIBLE, repo.scan()[1].status)
                val load = assertNotNull(repo.read("slot-1").value)
                assertEquals(camera, load.view.camera)
                assertEquals(groups, load.view.groups)
                SandboxSession(load.match.scenario, options = load.launch.applyToSandboxOptions(SandboxOptions()),
                    restored = load.match, restoredView = load.view).use { resumed ->
                    resumed.selectionController.restoreGroups(load.view.groups)
                    assertEquals(3, resumed.groupCount(0))
                    fun snapshot(game: SandboxSession): ByteArray {
                        repo.write("slot-1", game, camera, config)
                        return Files.readAllBytes(file)
                    }
                    assertContentEquals(bytes, snapshot(live))
                    while (!live.isMatchFinished && live.nextStep < 1200L) {
                        live.tick()
                        resumed.tick()
                        assertContentEquals(snapshot(live), snapshot(resumed), "step=${live.nextStep - 1}")
                    }
                    assertEquals(MatchOutcomeKind.TEAM_VICTORY, live.matchOutcome?.kind)
                    assertEquals(live.matchOutcome?.winningPlayerIds, resumed.matchOutcome?.winningPlayerIds)
                    println("victory=${live.matchOutcome?.finishedAtStep} winners=${live.matchOutcome?.winningPlayerIds}")
                }
            }
        }
    }
}

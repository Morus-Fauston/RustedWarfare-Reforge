package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.MatchRulesContract
import com.rustedwarfare.reforge.core.sim.MatchWinMode
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.ScenarioCatalogEntry
import com.rustedwarfare.reforge.core.sim.ScenarioCategory
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.benchmarks.PathfindingCorridor
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("gl-visual")
class AiSkirmishVisualTest {

    private val coordModel = CoordinateModel(
        "p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64",
    )
    private val timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta")

    private fun repoRoot(): Path = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first {
            Files.isRegularFile(
                it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
            )
        }

    private fun saveCurrentFramebufferPng(target: Path, width: Int, height: Int) {
        Files.createDirectories(target.parent)
        val pixmap = Pixmap.createFromFrameBuffer(0, 0, width, height)
        val png = PixmapIO.PNG(width * height * 2)
        try {
            png.setFlipY(true)
            png.setCompression(Deflater.BEST_SPEED)
            png.write(FileHandle(target.toFile()), pixmap)
        } finally {
            png.dispose()
            pixmap.dispose()
        }
    }

    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        @Suppress("UNCHECKED_CAST")
        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Int>>
        val coords = assertNotNull(uiButtons[actionId], "Missing '$actionId' in uiButtons: ${uiButtons.keys}")
        Gdx.input.inputProcessor.touchDown(coords.getValue("x"), coords.getValue("y"), 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(coords.getValue("x"), coords.getValue("y"), 0, Input.Buttons.LEFT)
    }

    private fun buildMap(w: Int, h: Int, withBridge: Boolean, wallCol: Int = 40, bridgeRowStart: Int = 28, bridgeRows: Int = 3, flank: Boolean = false): MapDefinition {
        val biomeTiles = checkNotNull(ScenarioCatalog.byId(PathfindingCorridor.SCENE_ID)).buildMap().tileSets
        val total = w * h
        val gids = IntArray(total) { 1 }
        val blocked = BooleanArray(total)
        val waterBlocked = BlockingGrid(w, h, BooleanArray(total) { true })
        if (withBridge) {
            for (r in 0 until h) {
                if (r !in bridgeRowStart until (bridgeRowStart + bridgeRows) && (!flank || r !in 20..28)) {
                    blocked[r * w + wallCol] = true
                    blocked[r * w + wallCol + 1] = true
                    gids[r * w + wallCol] = 3
                    gids[r * w + wallCol + 1] = 3
                }
            }
        }
        val clear = BlockingGrid(w, h, BooleanArray(total))
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = biomeTiles,
            groundGids = gids,
            blocking = BlockingGrid(w, h, blocked),
            visualLayers = listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, gids)),
            waterBlockingOverride = waterBlocked,
            hoverBlockingOverride = clear,
            overCliffBlockingOverride = clear,
            overCliffWaterBlockingOverride = clear,
        )
    }

    private fun bridge(): ScenarioCatalogEntry {
        val map = buildMap(90, 60, withBridge = true, wallCol = 32, bridgeRowStart = 28, bridgeRows = 4)
        return ScenarioCatalogEntry(
            id = "ai-bridge", displayName = "Mixed company", category = ScenarioCategory.SANDBOX_PRESET,
            family = "squads", group = "A", seed = 90901L, description = "Rally and cross the bridge",
            defaultSteps = 1900, playerCount = 2, startingUnitCount = 11, buildMap = { map },
            buildScenario = { defs ->
                val army = List(10) {
                    val type = if (it < 5) "heavyTank" else "c_artillery"
                    UnitSpawn("unit$it", "p1", type, Position(350.0 + it / 5 * 55, 510.0 + (it % 5) * 48), 0.0)
                }
                val units = army + UnitSpawn("rival", "p2", "heavyTank", Position(1630.0, 610.0), 0.0)
                Scenario(
                    scenarioId = "ai-bridge", map = map,
                    players = listOf(Player("p1", PlayerControl.AI, "a"), Player("p2", PlayerControl.AI, "b")),
                    unitDefinitions = defs, units = units, coordinateModel = coordModel, timeModel = timeModel,
                    movementContract = MovementContract(16.0, 4.0),
                    matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1f),
                    combatContract = CombatContract(90901, -1, units.mapIndexed { i, u -> u.unitId to i + 1L }.toMap(), 10000L),
                )
            },
        )
    }

    private fun crossing(): ScenarioCatalogEntry {
        val map = buildMap(128, 80, withBridge = true, wallCol = 52, bridgeRowStart = 36, bridgeRows = 9, flank = true)
        fun tile(x: Int, y: Int) = Position(x * 20.0 + 10, y * 20.0 + 10)
        return ScenarioCatalogEntry(
            id = "ai-crossing", displayName = "Two crossings", category = ScenarioCategory.SANDBOX_PRESET,
            family = "squads", group = "A", seed = 90901L, description = "Scout the second crossing",
            defaultSteps = 1600, playerCount = 2, startingUnitCount = 32, buildMap = { map },
            buildScenario = { defs ->
                val vanguard = List(28) {
                    val x = if (it < 16) 44 + it % 4 * 2 else 34 + it % 4 * 2
                    UnitSpawn("tank$it", "p1", "c_tank", tile(x, 37 + it / 4 % 4 * 2), 0.0)
                }
                val defenders = List(3) {
                    UnitSpawn("guard$it", "p2", "c_experimentalTank", tile(58, 37 + 3 * it), 180.0)
                }
                val units = vanguard + defenders + UnitSpawn("a-scout", "p1", "c_tank", tile(30, 40), 0.0)
                Scenario(
                    scenarioId = "ai-crossing", map = map,
                    players = listOf(Player("p1", PlayerControl.AI, "a"), Player("p2", PlayerControl.AI, "b")),
                    unitDefinitions = defs, units = units, coordinateModel = coordModel, timeModel = timeModel,
                    movementContract = MovementContract(16.0, 4.0),
                    matchRulesContract = MatchRulesContract(MatchWinMode.SANDBOX, 1f),
                    combatContract = CombatContract(90901, -1, units.mapIndexed { i, u -> u.unitId to i + 1L }.toMap(), 10000L),
                )
            },
        )
    }

    private fun captureFlank(screen: BootstrapScreen, session: SandboxSession, shot: (String, String) -> Unit) {
        var last = ""
        val trace = mutableListOf<String>()
        for (i in 1..1600) {
            session.tick(publishRenderFrame = i % 5 == 0)
            if (i % 5 != 0) continue
            val army = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
            val line = assertNotNull(session.aiSummary.line(null))
            val north = army.count { (it.tasks.firstOrNull()?.target?.y ?: 900.0) < 590.0 }
            if (line != last) {
                trace.add("$i $line units=${army.size} north=$north")
                last = line
            }
            if ("flank push" in line && north > 1) {
                screen.setCameraForAutomation(957.0, 600.0, 1.05)
                screen.inGameScreen.debugLayerState = screen.inGameScreen.debugLayerState.copy(showRoutes = true)
                shot("flank", "trigger=${session.observation.stepIndex} north=$north $line")
                return
            }
        }
        error("No flank: $trace")
    }

    private fun lobby(screen: BootstrapScreen, shot: (String, String) -> Unit) {
        val state = screen.skirmishLobbyState
        val maps = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH)
        screen.skirmishLobbyScreen.applySelectedMap(maps.first { it.maxPlayers >= 6 })
        while (state.seats.size < 6) checkNotNull(state.addAiSeat())
        state.applyTwoTeamsSplit()
        state.assignSeatAiDifficulty(1, SkirmishAiDifficulty.HARD)
        state.assignSeatAiDifficulty(4, SkirmishAiDifficulty.EASY)
        screen.skirmishLobbyScreen.syncControlsFromState()
        screen.render()
        val table = screen.skirmishLobbyScreen.slotTableView
        for ((i, personality) in SkirmishAiPersonality.entries.withIndex()) {
            val key = "lobby-seat-${i + 2}-personality"
            val actor = table.drawnActions("lobby").associateBy { it.actionId }.getValue(key).actor
            clickUiButton(screen, key)
            screen.render()
            val dropdown = actor as UnifiedDropdown<*>
            check(dropdown.isPopupOpen)
            val overlay = actor.stage.actors.peek() as com.badlogic.gdx.scenes.scene2d.Group
            val list = overlay.children.peek() as com.badlogic.gdx.scenes.scene2d.Group
            val option = list.children[i]
            val coords = option.localToScreenCoordinates(com.badlogic.gdx.math.Vector2(option.width / 2f, option.height / 2f))
            Gdx.input.inputProcessor.touchDown(coords.x.toInt(), coords.y.toInt(), 0, Input.Buttons.LEFT)
            Gdx.input.inputProcessor.touchUp(coords.x.toInt(), coords.y.toInt(), 0, Input.Buttons.LEFT)
            screen.render()
            assertEquals(personality, state.seats[i + 1].aiPersonality)
        }
        val summary = state.seats.drop(1).joinToString { it.aiPersonality.name }
        shot("lobby-zh", summary)
        screen.setLanguage(UiLanguage.EN, persist = false)
        shot("lobby-en", summary)
        screen.setLanguage(UiLanguage.ZH, persist = false)
    }

    private fun captureBridge(screen: BootstrapScreen, session: SandboxSession, shot: (String, String) -> Unit) {
        var rally = false
        var deployed = false
        for (i in 1..1800) {
            session.tick(publishRenderFrame = i % 10 == 0)
            if (i % 10 != 0) continue
            val army = session.observation.units.filter { it.ownerPlayerId == "p1" && it.alive }
            val center = army.map { it.position.x }.average()
            val line = assertNotNull(session.aiSummary.line(null), session.registeredAiControllerIds.toString())
            if (!rally && center > 430 && army.count { it.tasks.firstOrNull()?.kind == UnitTaskKind.RALLY_WAIT } >= 5) {
                screen.setCameraForAutomation(610.0, 552.0, 1.75)
                shot("rally", "trigger=${session.observation.stepIndex} $line")
                rally = true
            }
            if (rally && army.size == 10 && army.all { it.position.x > 770.0 }) {
                val front = army.filter { it.typeId == "heavyTank" }.map { it.position.x }.average()
                val rear = army.filter { it.typeId == "c_artillery" }.map { it.position.x }.average()
                if (front > rear + 15 && army.maxOf { it.position.y } - army.minOf { it.position.y } > 95) {
                    screen.setCameraForAutomation(center, 552.0, 1.75)
                    shot("advance", "trigger=${session.observation.stepIndex} front=$front rear=$rear $line")
                    screen.inGameScreen.debugLayerState = screen.inGameScreen.debugLayerState.copy(showBoxes = true)
                    shot("advance-boxes", "F3+B")
                    deployed = true
                    break
                }
            }
        }
        assertTrue(rally && deployed, "rally=$rally deployment=$deployed")
    }

    private fun window(width: Int, height: Int, capture: Path?, manifest: MutableList<String>, flank: Boolean = false) {
        val root = repoRoot()
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val source = System.getenv("RTS_ORIGINAL_ASSETS")?.let { Path.of(it) }
        val saved = UiStrings.currentLanguage
        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val args = if (source == null) emptyArray() else arrayOf("--original-assets", source.toString())
                val settings = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
                if (source != null) {
                    val assets = settings.prepare(settings.initialSelection)
                    manifest += "profile=${assets.profileId} identity=${assets.identity}"
                }
                val store = UserSettingsStore(fixture.root.resolve("settings.json"))
                store.update {
                    it.copy(
                        language = UiLanguage.ZH, themeId = BuiltInUiThemeId.DARK,
                        inputControlMode = InputControlMode.FORCE_DESKTOP, touchPresetChosen = true,
                        enabledResourcePacks = listOfNotNull(
                            source?.let { VisualAssetSource.ORIGINAL.resourcePackId }, UserSettings.BASE_RESOURCE_PACK_ID,
                        ),
                    )
                }
                val sounds = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float) = 0L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }
                val screen = BootstrapScreen(
                    initialRoot = core, evidence = ClientEvidence.NONE, touchControls = false, visualSettings = settings,
                    soundFactory = sounds, development = true, initialContent = true, openSetup = true,
                    userSettingsStore = store, initialCatalogEntryOverride = if (flank) crossing() else bridge(),
                )
                val failure = AtomicReference<Throwable?>(null)
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("AI skirmish")
                    setWindowedMode(width, height)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(false)
                    disableAudio(true)
                }
                val app = object : ApplicationAdapter() {
                    var frames = 0
                    var launched = false
                    var done = false

                    override fun create() {
                        screen.create()
                        UiStrings.currentLanguage = UiLanguage.ZH
                        manifest += "renderer=" + Gdx.gl.glGetString(com.badlogic.gdx.graphics.GL20.GL_RENDERER)
                    }

                    override fun resize(width: Int, height: Int) = screen.resize(width, height)

                    fun shot(name: String, note: String) {
                        repeat(2) { screen.render() }
                        val w = Gdx.graphics.backBufferWidth
                        val h = Gdx.graphics.backBufferHeight
                        val file = "$name-${w}x$h.png"
                        if (capture != null) saveCurrentFramebufferPng(capture.resolve(file), w, h)
                        val session = screen.activeMatchSession
                        val rendered = session?.let { " | rendered=${it.observation.stepIndex} ${it.aiSummary.line(null)}" }.orEmpty()
                        manifest += "$file | $note$rendered"
                    }

                    override fun render() {
                        try {
                            screen.render()
                            if (++frames >= 3000 || screen.launchCoordinator.loadError != null) {
                                shot("loading", "launch=$launched")
                                error("launch=$launched ${screen.automationStatus().filterKeys { it != "uiButtons" }}")
                            }
                            if (!launched) {
                                val st = screen.automationStatus()
                                if (frames < 6 || st["canStart"] != true) return
                                if (!flank) lobby(screen, ::shot)
                                if (width < 1200) {
                                    done = true
                                    Gdx.app.exit()
                                    return
                                }
                                val state = screen.skirmishLobbyState
                                while (state.seats.size > 2) check(state.removeOrKickSeat(state.seats.lastIndex))
                                state.setSpectatorMode(true)
                                state.assignSeatAiDifficulty(0, SkirmishAiDifficulty.NORMAL)
                                state.assignSeatAiDifficulty(1, SkirmishAiDifficulty.IDLE)
                                state.assignSeatAiPersonality(0, SkirmishAiPersonality.DEFENSIVE)
                                state.fogMode = if (flank) SkirmishFogMode.MEMORY else SkirmishFogMode.NONE
                                state.applyFreeForAllTeams()
                                screen.launchCoordinator.launchFromSkirmishLobby(state.buildLaunchConfig().copy(randomSeed = 90901L))
                                launched = true
                            } else {
                                val session = screen.activeMatchSession ?: run {
                                    Thread.sleep(10)
                                    return
                                }
                                if (!session.isOpen) return
                                check(session.isAllAiSpectator && session.setSpectatorPerspective("p1"))
                                assertEquals(
                                    com.rustedwarfare.reforge.core.ai.AiPersonality.DEFENSIVE,
                                    session.aiSummary.personalities["p1"],
                                )
                                val visuals = screen.automationStatus()["visualAssets"] as Map<*, *>
                                manifest += "active=$visuals"
                                if (source != null) assertEquals(VisualAssetSource.ORIGINAL.value, visuals["source"])
                                screen.inGameScreen.debugLayerState = screen.inGameScreen.debugLayerState.copy(
                                    enabled = true, showBoxes = false, showRoutes = false,
                                )
                                if (flank) captureFlank(screen, session, ::shot) else captureBridge(screen, session, ::shot)
                                done = true
                                Gdx.app.exit()
                            }
                        } catch (e: Throwable) {
                            failure.set(e)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() = screen.dispose()
                }
                Lwjgl3Application(app, cfg)
                failure.get()?.let { throw it }
                assertTrue(app.done)
            }
        } finally { UiStrings.currentLanguage = saved }
    }

    @Test
    fun realLobbyAndActiveSquads() {
        val dir = System.getenv("RTS_AI_CAPTURE_DIR")?.let { Path.of(it) }
        val git = ProcessBuilder("git", "rev-parse", "HEAD").directory(repoRoot().toFile()).start()
        val sha = git.inputStream.bufferedReader().use { it.readText().trim() }
        check(git.waitFor() == 0 && sha.matches(Regex("[a-f0-9]{40}")))
        val status = ProcessBuilder("git", "status", "--porcelain").directory(repoRoot().toFile()).start()
        val clean = status.inputStream.bufferedReader().use { it.readText().isBlank() }
        check(status.waitFor() == 0)
        val manifest = mutableListOf(if (clean) "candidate_sha=$sha" else "base_sha=$sha")
        window(960, 640, dir, manifest)
        window(1280, 720, dir, manifest)
        window(1280, 720, dir, manifest, flank = true)
        if (dir != null) Files.write(dir.resolve("capture.txt"), manifest)
    }
}

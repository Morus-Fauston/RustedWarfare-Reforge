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
import com.rustedwarfare.reforge.client.render.MapCamera
import com.rustedwarfare.reforge.client.save.*
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.*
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
class SavedMatchVisualTest {
    private fun repoRoot(): Path = sequenceOf(java.nio.file.Paths.get(""), java.nio.file.Paths.get(".."), java.nio.file.Paths.get("../.."))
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

    private fun window(width: Int, height: Int, capture: Path?, manifest: MutableList<String>) {
        val root = repoRoot()
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val source = System.getenv("RTS_ORIGINAL_ASSETS")?.let { java.nio.file.Paths.get(it) }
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
                var rejectGraphics = false
                var rejectIdentity = false
                var rejectWrite = false
                val readyGenerations = mutableListOf<Long>()
                val evidence = object : ClientEvidence {
                    override fun prepareLoadReady(generation: Long, loaded: LoadedSandbox): () -> Unit {
                        if (rejectIdentity) {
                            rejectIdentity = false
                            throw java.io.IOException("Missing input during identity preparation")
                        }
                        return super.prepareLoadReady(generation, loaded)
                    }

                    override fun acceptRecord(kind: String, values: Map<String, Any?>) {
                        if (rejectGraphics && kind == "load-graphics-ready") {
                            rejectGraphics = false
                            error("Injected failure during graphics preparation")
                        }
                        if (kind == "load-ready") {
                            if (rejectWrite) {
                                rejectWrite = false
                                throw java.io.IOException("Injected diagnostic output failure")
                            }
                            readyGenerations += values.getValue("generation") as Long
                        }
                    }
                }
                val screen = BootstrapScreen(
                    initialRoot = core, evidence = evidence, touchControls = false, visualSettings = settings,
                    soundFactory = sounds, development = true, initialContent = false, openSetup = true,
                    userSettingsStore = store,
                )
                val failure = AtomicReference<Throwable?>(null)
                val cfg = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("Saved matches")
                    setWindowedMode(width, height)
                    setResizable(false)
                    setInitialVisible(false)
                    useVsync(false)
                    disableAudio(true)
                }
                val app = object : ApplicationAdapter() {
                    var previousGeneration = 0L
                    var frames = 0
                    var phase = 0
                    var savedCamera: MapCamera? = null
                    val directory = store.file.parent.resolve("saves")
                    lateinit var original: SandboxSession
                    lateinit var before: ByteArray
                    fun both(label: String, note: String = "") {
                        for (lang in UiLanguage.entries) {
                            screen.setLanguage(lang, persist = false)
                            shot("$label-${lang.code}", note)
                        }
                        screen.setLanguage(UiLanguage.ZH, persist = false)
                    }

                    fun key(code: Int) {
                        check(Gdx.input.inputProcessor.keyDown(code)) { "unhandled key $code" }
                        Gdx.input.inputProcessor.keyUp(code)
                    }

                    fun click(action: String) {
                        screen.render()
                        clickUiButton(screen, action)
                        screen.render()
                    }

                    fun pressRow(index: Int) {
                        val stage = screen.stage
                        val h = minOf(568f, stage.height - 24)
                        val w = minOf(920f, stage.width - 24)
                        val gap = if (screen.activeMatchSession != null && h >= 510f) 88f else 62f
                        val y = (stage.height + h) / 2 - 52 - (index + .5f) * (h - gap) / 9
                        val p = stage.stageToScreenCoordinates(com.badlogic.gdx.math.Vector2((stage.width + w) / 2 - 124, y))
                        Gdx.input.inputProcessor.touchDown(p.x.toInt(), p.y.toInt(), 0, Input.Buttons.LEFT)
                        Gdx.input.inputProcessor.touchUp(p.x.toInt(), p.y.toInt(), 0, Input.Buttons.LEFT)
                    }

                    fun populate() {
                        val repo = MatchSaveRepository(directory)
                        val h = checkNotNull(repo.scan(SaveRequirements("test", "0".repeat(64)) { true })[1].header)
                        repo.save(h.copy(slotId = "slot-3", engineVersion = "other")) { int(1) }
                        repo.save(h.copy(slotId = "slot-4", contentDigestSha256 = "a".repeat(64))) { int(2) }
                        repo.save(h.copy(slotId = "slot-5", mapId = "removed")) { int(3) }
                        Files.write(directory.resolve("slot-6.sav"), byteArrayOf(4))
                        Files.write(directory.resolve("slot-1.sav"), byteArrayOf(5))
                    }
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
                            check(++frames < 3000 && screen.launchCoordinator.loadError == null) {
                                "phase=$phase error=${screen.launchCoordinator.loadError}"
                            }
                            if (screen.launchCoordinator.loading) {
                                Thread.sleep(8)
                                return
                            }
                            when (phase) {
                                0 -> {
                                    if (frames < 6 || screen.automationStatus()["canStart"] != true) return
                                    screen.showStartupPage(BootstrapScreen.StartupPage.DEVELOPMENT)
                                    screen.testAndSandboxScreen.selectMode(TestSandboxMode.FREE_SANDBOX)
                                    val entry = OutGameMapCatalog.entries().first { it.maxPlayers >= 2 }
                                    screen.testAndSandboxScreen.applySelectedMap(entry)
                                    screen.render()
                                    val table = screen.testAndSandboxScreen.slotTableView
                                    fun enabled() = table.drawnActions("sandbox").single { it.actionId == "sandbox-seat-2-personality" }.enabled
                                    val state = screen.freeSandboxLobbyState
                                    check(!enabled())
                                    both("idle", "personality disabled")
                                    for (difficulty in SkirmishAiDifficulty.SKIRMISH_OPTIONS) {
                                        state.assignSeatAiDifficulty(1, difficulty)
                                        table.syncRows()
                                        check(enabled())
                                    }
                                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                    screen.launchCoordinator.lobbyExplicitMapChosen = true
                                    val lobby = screen.skirmishLobbyScreen
                                    lobby.applySelectedMap(entry)
                                    val config = lobby.lobbyState.buildLaunchConfig().copy(randomSeed = 73L)
                                    screen.launchCoordinator.launchFromSkirmishLobby(config)
                                }
                                1 -> {
                                    val live = checkNotNull(screen.activeMatchSession)
                                    original = live
                                    val visuals = screen.automationStatus()["visualAssets"] as Map<*, *>
                                    manifest += "active=$visuals"
                                    if (source != null) assertEquals(VisualAssetSource.ORIGINAL.value, visuals["source"])
                                    check(screen.saveControls.allowed)
                                    repeat(150) { live.tick() }
                                    val mine = live.observation.units.first { it.alive && it.ownerPlayerId == live.localPlayerId }
                                    val x = mine.position.x - 160
                                    val y = mine.position.y
                                    val request = live.submitSandboxBatch(SandboxCommand.SpawnBatch(List(8) { n ->
                                        val start = Position(x - 96 + 64 * (n % 4), y + 105 + 54 * (n / 4))
                                        SandboxCommand.Deployment("wing$n", SandboxCommand.Spawn("hoverTank", start,
                                            live.localPlayerId, -90.0))
                                    }))
                                    live.tick()
                                    val receipt = checkNotNull(live.sandboxReceipt(request.sequence))
                                    check(receipt.status == SandboxCommandStatus.APPLIED) { receipt.toString() }
                                    val wing = receipt.generated.values.toList()
                                    assertEquals(8, wing.size)
                                    live.selectionController.restoreGroups(List(10) { wing })
                                    val line = FormationSpec(Position(x - 150, y - 185), Position(x + 150, y - 185),
                                        FormationShape.LINE)
                                    check(live.deployFormation(line, members = wing.toSet()) is ActionResult.Accepted)
                                    repeat(42) { live.tick() }
                                    screen.setCameraForAutomation(x, y, 2.1)
                                    savedCamera = screen.inGameScreen.graphics!!.projection.camera
                                    key(Input.Keys.F5)
                                    check(Files.exists(directory.resolve("slot-1.sav")))
                                    live.tick()
                                    key(Input.Keys.F5)
                                    check(Files.exists(directory.resolve("slot-1.sav.bak")))
                                    populate()
                                    click("open-menu")
                                    both("system")
                                    click("match-save")
                                    check(screen.saveControls.open)
                                    both("save")
                                    pressRow(1)
                                    check(screen.saveControls.menu?.confirmation != null)
                                    both("confirm")
                                    key(Input.Keys.ESCAPE)
                                    screen.render()
                                    pressRow(2)
                                    check(!screen.saveControls.open && Files.exists(directory.resolve("slot-2.sav")))
                                    click("menu-resume")
                                    click("pause-simulation")
                                    both("pause")
                                    click("match-load")
                                    check(screen.saveControls.open)
                                    both("read")
                                    key(Input.Keys.ESCAPE)
                                    check(!screen.saveControls.open)
                                    screen.inGameScreen.stepClock.setRate(OfflineStepClock.Rate.QUADRUPLE)
                                    key(Input.Keys.F9)
                                    check(screen.launchCoordinator.preparingReplacement && live.isOpen)
                                    key(Input.Keys.ESCAPE)
                                    check(!screen.launchCoordinator.loading && live.isOpen)
                                    previousGeneration = screen.launchCoordinator.generation
                                    rejectGraphics = true
                                    key(Input.Keys.F9)
                                    check(screen.launchCoordinator.preparingReplacement && live.isOpen)
                                }
                                2 -> {
                                    check(!rejectGraphics)
                                    check(original.isOpen && screen.activeMatchSession === original)
                                    assertEquals(previousGeneration, screen.launchCoordinator.generation)
                                    val step = original.nextStep
                                    original.tick()
                                    assertEquals(step + 1, original.nextStep)
                                    check(readyGenerations == listOf(previousGeneration))
                                    both("graphics-failure", "graphics failure kept generation=$previousGeneration tick=$step")
                                    rejectIdentity = true
                                    key(Input.Keys.F9)
                                    check(screen.launchCoordinator.preparingReplacement)
                                }
                                20 -> {
                                    check(!rejectIdentity && readyGenerations == listOf(previousGeneration))
                                    check(original.isOpen && screen.activeMatchSession === original)
                                    assertEquals(previousGeneration, screen.launchCoordinator.generation)
                                    val step = original.nextStep
                                    original.tick()
                                    assertEquals(step + 1, original.nextStep)
                                    both("identity-failure", "identity failure kept generation=$previousGeneration tick=$step")
                                    rejectWrite = true
                                    key(Input.Keys.F9)
                                    check(screen.launchCoordinator.preparingReplacement)
                                }
                                3 -> {
                                    val live = checkNotNull(screen.activeMatchSession)
                                    check(live !== original && !original.isOpen)
                                    check(!rejectWrite && screen.launchCoordinator.postActivationFailure is java.io.IOException)
                                    val tick = live.nextStep
                                    live.tick()
                                    assertEquals(tick + 1, live.nextStep)
                                    both("write-failure", "new session survived diagnostic write failure, tick=$tick")
                                    check(!screen.inGameScreen.stepClock.isPaused && screen.inGameScreen.stepClock.rate == OfflineStepClock.Rate.NORMAL)
                                    assertEquals(savedCamera, screen.inGameScreen.graphics!!.projection.camera)
                                    assertEquals(List(10) { 8 }, (0..9).map(live::groupCount))
                                    screen.launchCoordinator.leaveMatch()
                                    before = Files.readAllBytes(directory.resolve("autosave.sav"))
                                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                                    both("entrance")
                                    click("lobby-load")
                                    val rows = checkNotNull(screen.saveControls.menu).rows
                                    check(rows[1].backupFallbackAvailable)
                                    assertEquals(SaveCompatibilityStatus.COMPATIBLE, rows[2].status)
                                    assertEquals(SaveCompatibilityStatus.ENGINE_VERSION_MISMATCH, rows[3].status)
                                    assertEquals(SaveCompatibilityStatus.CONTENT_PACK_MISMATCH, rows[4].status)
                                    assertEquals(SaveCompatibilityStatus.MAP_MISSING, rows[5].status)
                                    assertEquals(SaveCompatibilityStatus.CORRUPTED, rows[6].status)
                                    both("lobby")
                                    pressRow(1)
                                    check(screen.launchCoordinator.loading)
                                }
                                4 -> {
                                    val live = checkNotNull(screen.activeMatchSession)
                                    assertEquals(savedCamera, screen.inGameScreen.graphics!!.projection.camera)
                                    assertEquals(List(10) { 8 }, (0..9).map(live::groupCount))
                                    live.selectionController.recallGroup(0)
                                    fun formation() = live.observation.units.filter { it.unitId in live.selectedIds }
                                    val start = formation().associate { it.unitId to it.position }
                                    assertEquals(8, start.size)
                                    repeat(16) { live.tick() }
                                    val moving = formation().count { it.position != start[it.unitId] && it.moveTarget != null }
                                    check(moving > 0)
                                    both("restored", "camera=$savedCamera groups=10 selected=8 advancing=$moving")
                                    check(live.surrender() is ActionResult.Accepted)
                                    repeat(10) { if (!live.isMatchFinished) live.tick() }
                                    check(live.enterPostMatchFullMapReplay())
                                    screen.render()
                                    screen.inGameScreen.settlementOverlay.collapseToSpectate()
                                    live.selectionController.clearSelection()
                                    key(Input.Keys.F3)
                                    check(screen.inGameScreen.debugLayerState.enabled)
                                    val summary = checkNotNull(live.aiSummary.line(null))
                                    check("unknown" !in summary)
                                    both("replay", summary)
                                    val mapId = checkNotNull(screen.launchCoordinator.lastSkirmishLaunchConfig).mapId
                                    val other = OutGameMapCatalog.entries().first { it.id != mapId }
                                    screen.skirmishLobbyScreen.lobbyState.selectMapEntry(other)
                                    screen.launchCoordinator.requestLoad()
                                    assertEquals(mapId, screen.matchLoadingScreen.currentSummary?.mapId)
                                    manifest += "restart=$mapId lobby=${other.id}"
                                    screen.launchCoordinator.leaveMatch()
                                    check(before.contentEquals(Files.readAllBytes(directory.resolve("autosave.sav"))))
                                    screen.showStartupPage(BootstrapScreen.StartupPage.DEVELOPMENT)
                                    screen.selectTestSceneSeedForTest(root.resolve("SimulationTest/public/scenarios/phase-six-a-json.json"))
                                    checkNotNull(screen.testScenes.choice)
                                    screen.launchCoordinator.launchFromTestScenes(followScriptedCamera = false)
                                    check(screen.launchCoordinator.loading)
                                }
                                5 -> {
                                    val fixed = checkNotNull(screen.activeMatchSession)
                                    check(!screen.saveControls.allowed)
                                    val quick = Files.readAllBytes(directory.resolve("slot-1.sav"))
                                    for (key in listOf(Input.Keys.F5, Input.Keys.F9)) {
                                        Gdx.input.inputProcessor.keyDown(key)
                                        Gdx.input.inputProcessor.keyUp(key)
                                    }
                                    check(fixed.isOpen && !screen.launchCoordinator.loading)
                                    check(quick.contentEquals(Files.readAllBytes(directory.resolve("slot-1.sav"))))
                                    click("open-menu")
                                    val buttons = screen.automationStatus()["uiButtons"] as Map<*, *>
                                    check("match-save" !in buttons && "match-load" !in buttons)
                                    repeat(10) { fixed.tick() }
                                    original = fixed
                                    screen.launchCoordinator.requestLoad()
                                    check(screen.launchCoordinator.loading && fixed.isOpen)
                                }
                                6 -> {
                                    val restarted = checkNotNull(screen.activeMatchSession)
                                    check(restarted !== original && !original.isOpen)
                                    check(screen.launchCoordinator.postActivationFailure == null)
                                    assertEquals(screen.launchCoordinator.generation, readyGenerations.last())
                                    both("restarted", "restart generation=${screen.launchCoordinator.generation}")
                                    screen.launchCoordinator.leaveMatch()
                                    check(before.contentEquals(Files.readAllBytes(directory.resolve("autosave.sav"))))
                                    done = true
                                    Gdx.app.exit()
                                }
                            }
                            manifest += "phase=$phase frames=$frames window=${width}x$height"
                            phase = when (phase) { 2 -> 20; 20 -> 3; else -> phase + 1 }
                            frames = 0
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
    fun savesAcrossMenusAndFreshSessions() {
        val dir = System.getenv("RTS_SAVE_CAPTURE_DIR")?.let { java.nio.file.Paths.get(it) }
        val git = ProcessBuilder("git", "rev-parse", "HEAD").directory(repoRoot().toFile()).start()
        val sha = git.inputStream.bufferedReader().use { it.readText().trim() }
        check(git.waitFor() == 0 && sha.matches(Regex("[a-f0-9]{40}")))
        val status = ProcessBuilder("git", "status", "--porcelain").directory(repoRoot().toFile()).start()
        val clean = status.inputStream.bufferedReader().use { it.readText().isBlank() }
        check(status.waitFor() == 0)
        val manifest = mutableListOf(if (clean) "candidate_sha=$sha" else "base_sha=$sha")
        window(960, 640, dir, manifest)
        window(1280, 720, dir, manifest)
        if (dir != null) Files.write(dir.resolve("capture.txt"), manifest)
    }
}

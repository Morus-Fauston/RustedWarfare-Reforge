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
import com.rustedwarfare.reforge.client.session.seekReplayTo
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
class CatalogVisualTest {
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

    private fun window(
        fixture: ResourceImagePackApplicationFixture,
        width: Int,
        height: Int,
        capture: Path?,
        manifest: MutableList<String>,
        scene: String?,
        hazard: Boolean = false,
        campaign: String? = null,
    ) {
        val root = repoRoot()
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val source = (System.getenv("RTS_ORIGINAL_ASSETS") ?: System.getProperty("cohort.visual.assets"))?.let { java.nio.file.Paths.get(it) }
        val saved = UiStrings.currentLanguage
        try {
            val args = if (source == null) emptyArray() else arrayOf("--original-assets", source.toString())
            val settings = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
            if (source != null) {
                val assets = settings.prepare(settings.initialSelection)
                manifest += "profile=${assets.profileId} identity=${assets.identity}"
            }
            val store = UserSettingsStore(fixture.root.resolve("settings-$width-$scene.json"))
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
                initialRoot = core, visualSettings = settings, soundFactory = sounds,
                development = true, initialContent = scene != null, openSetup = true,
                userSettingsStore = store, initialCatalogSceneId = scene,
                diagnosticsDirectory = if (campaign == "reforge_feature_gallery") fixture.root.resolve("diags") else null,
            )
            val failure = AtomicReference<Throwable?>(null)
            val cfg = Lwjgl3ApplicationConfiguration().apply {
                setTitle("Catalog and match entry")
                setWindowedMode(width, height)
                setResizable(false)
                setInitialVisible(capture != null && !hazard && campaign == null)
                useVsync(false)
                disableAudio(true)
            }
            val app = object : ApplicationAdapter() {
                var done = false
                var started = false
                var recordedClick: Long? = null
                var frames = 0

                override fun create() {
                    screen.create()
                    manifest += "renderer=" + Gdx.gl.glGetString(com.badlogic.gdx.graphics.GL20.GL_RENDERER)
                }

                override fun resize(width: Int, height: Int) = screen.resize(width, height)
                override fun dispose() = screen.dispose()

                private fun both(label: String) {
                    for (language in UiLanguage.entries) {
                        screen.setLanguage(language, persist = false)
                        repeat(3) { screen.render() }
                        val picker = screen.mapPickerScreen
                        if (picker.isVisible) {
                            val until = System.nanoTime() + 60_000_000_000L
                            while (picker.visibleEntries().isEmpty() || picker.uploads < picker.visibleEntries().size) {
                                check(System.nanoTime() < until) { "Map thumbnails not ready for $label" }
                                screen.render()
                                Thread.sleep(2)
                            }
                        }
                        check(Gdx.graphics.backBufferWidth == width && Gdx.graphics.backBufferHeight == height)
                        val file = "$label-${language.code}-${width}x$height.png"
                        if (capture != null) saveCurrentFramebufferPng(capture.resolve(file), width, height)
                        manifest += "$file step=${screen.activeMatchSession?.observation?.stepIndex}"
                    }
                    screen.setLanguage(UiLanguage.ZH, persist = false)
                    screen.render()
                }

                private fun importHazard() {
                    val path = fixture.root.resolve("Storm.map")
                    val original = root.resolve("SimulationTest/public/inputs/p040-official-maps/corridor_breakthrough.map")
                    val module = "scripts/" + "relay_".repeat(13) + "events.rwcmd"
                    java.util.zip.ZipFile(original.toFile()).use { zip ->
                        java.util.zip.ZipOutputStream(Files.newOutputStream(path)).use { out ->
                            fun write(name: String, bytes: ByteArray) {
                                out.putNextEntry(java.util.zip.ZipEntry(name))
                                out.write(bytes)
                                out.closeEntry()
                            }
                            for (entry in zip.entries()) {
                                if (entry.name.startsWith("scripts/")) continue
                                val body = zip.getInputStream(entry).use { it.readBytes() }
                                if (entry.name == "map.json") {
                                    write(entry.name, String(body).replace("corridor_breakthrough", "signal_loop")
                                        .replace("破障长廊 · Corridor Breakthrough", "信号中继站").toByteArray())
                                } else write(entry.name, body)
                            }
                            write(module, "export proc route() {\nemit feedback\n}".toByteArray())
                            write("scripts/main.rwcmd", """
                                use "$module" as relay
                                on signal pulse { relay.route() }
                                on signal feedback { emit pulse }
                                every 1t { let n = count(@e[owner=p1]) }
                            """.trimIndent().toByteArray())
                        }
                    }
                    fun await(condition: () -> Boolean) {
                        val deadline = System.nanoTime() + 45_000_000_000L
                        do {
                            screen.render()
                            Thread.sleep(3)
                            check(System.nanoTime() < deadline) { "Import timeout: ${screen.imports.status}" }
                        } while (!condition())
                    }
                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                    screen.render()
                    val modal = screen.imports.modal
                    for (key in listOf(Input.Keys.ENTER, Input.Keys.BUTTON_A, Input.Keys.ESCAPE, null)) {
                        screen.receiveExternalFile { desktopDocument(path) }
                        await { modal.active || screen.imports.status != "wait" }
                        check(modal.active) { "Not prompted: ${screen.imports.status}" }
                        check(!Files.exists(fixture.root.resolve("maps")))
                        if (key != null) {
                            check(Gdx.input.inputProcessor.keyDown(key))
                            await { screen.imports.status == "cancelled" }
                            check(Files.newDirectoryStream(fixture.root, ".incoming-*").use { it.none() })
                        } else {
                            if (capture != null) saveCurrentFramebufferPng(capture.resolve("01-confirm.png"), width, height)
                            val viewport = screen.viewport
                            val point = viewport.project(com.badlogic.gdx.math.Vector2(
                                viewport.worldWidth / 2 + 135f, viewport.worldHeight / 2 - 187f,
                            ))
                            val x = point.x.toInt()
                            val y = height - point.y.toInt()
                            Gdx.input.inputProcessor.touchDown(x, y, 0, Input.Buttons.LEFT)
                            Gdx.input.inputProcessor.touchUp(x, y, 0, Input.Buttons.LEFT)
                            check(!modal.active)
                            await { screen.imports.status == "MAP" }
                        }
                    }
                    clickUiButton(screen, "skirmish-maps")
                    val picker = screen.mapPickerScreen
                    await { picker.visibleEntries().any { it.hazards.isNotEmpty() } && picker.uploads > 2 && screen.imports.status == null }
                    val entry = picker.visibleEntries().single { it.hazards.isNotEmpty() }
                    assertEquals(2, entry.hazards.size)
                    if (capture != null) saveCurrentFramebufferPng(capture.resolve("02-picker.png"), width, height)
                    val card = picker.drawnActions().first { it.actionId == "map-picker-card:${entry.id}" }.actor
                    // User campaigns follow standard maps and can start below the viewport.
                    val pane = card.parent.parent as com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
                    pane.validate()
                    pane.scrollY = pane.maxY - card.y + (pane.scrollHeight - card.height) * .5f
                    pane.updateVisualScroll()
                    screen.render()
                    val point = card.localToStageCoordinates(com.badlogic.gdx.math.Vector2(card.width / 2, card.height - 18f))
                    check(screen.stage.hit(point.x, point.y, true) === card) { "warning not in view: $point" }
                    screen.stage.stageToScreenCoordinates(point)
                    Gdx.input.inputProcessor.touchDown(point.x.toInt(), point.y.toInt(), 0, Input.Buttons.LEFT)
                    Gdx.input.inputProcessor.touchUp(point.x.toInt(), point.y.toInt(), 0, Input.Buttons.LEFT)
                    screen.render()
                    check(modal.active && picker.isVisible)
                    check(Gdx.input.inputProcessor.keyDown(Input.Keys.ESCAPE))
                    check(picker.selectMap(entry.id))
                    repeat(4) { screen.render() }
                    if (capture != null) saveCurrentFramebufferPng(capture.resolve("03-lobby.png"), width, height)
                    manifest += "cancel=ENTER,BUTTON_A,ESCAPE approved=left-click hazards=${entry.hazards.size}"
                }

                private fun captureFrame(label: String) {
                    repeat(3) { screen.render() }
                    if (capture != null) saveCurrentFramebufferPng(capture.resolve("$label.png"), width, height)
                    manifest += "$label step=${screen.activeMatchSession?.observation?.stepIndex}"
                }

                private fun launchDemo(slug: String) {
                    val first = slug == "elevator_extraction"
                    if (first) {
                        screen.showStartupPage(BootstrapScreen.StartupPage.HOME)
                        captureFrame("01-home")
                        screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                        repeat(3) { screen.render() }
                    }
                    clickUiButton(screen, "skirmish-maps")
                    val picker = screen.mapPickerScreen
                    val deadline = System.nanoTime() + 60_000_000_000L
                    fun await(condition: () -> Boolean) {
                        while (!condition()) {
                            check(System.nanoTime() < deadline) { "picker: ${picker.visibleEntries().size} uploads=${picker.uploads}" }
                            screen.render()
                            Thread.sleep(4)
                        }
                    }
                    await { picker.visibleEntries().isNotEmpty() }
                    picker.categories.select(MapCategory.STANDARD)
                    screen.render()
                    check(picker.visibleEntries().none { MapCategory.CAMPAIGN.accepts(it) })
                    picker.categories.select(MapCategory.CAMPAIGN)
                    await { picker.visibleEntries().size == 6 && picker.uploads >= 6 }
                    if (first) captureFrame("02-campaigns")
                    check(picker.selectMap(picker.visibleEntries().single { it.slug == slug }.id))
                    repeat(4) { screen.render() }
                    val lobby = screen.skirmishLobbyScreen
                    check(lobby.lobbyState.seatsLocked && !lobby.slotTableView.enabled)
                    if (first) captureFrame("03-briefing")
                    clickUiButton(screen, "start-match")
                }

                private fun playDemo(slug: String) {
                    val live = checkNotNull(screen.activeMatchSession)
                    val visuals = screen.automationStatus()["visualAssets"] as Map<*, *>
                    if (source != null) assertEquals(VisualAssetSource.ORIGINAL.value, visuals["source"])
                    manifest += "$slug assets=$visuals"
                    val expected = when (slug) {
                        "elevator_extraction" -> "descend"
                        "colossus_awakening" -> "repair"
                        "veteran_bastion_defense" -> "attack"
                        else -> "build"
                    }
                    val deadline = System.nanoTime() + 30_000_000_000L
                    fun await(id: String) {
                        while (live.observation.stepIndex < 6 || live.observation.buttons.none { it.id == id }) {
                            check(System.nanoTime() < deadline && !live.isMatchFinished) { "$slug $id step=${live.observation.stepIndex}" }
                            screen.render()
                            Thread.sleep(5)
                        }
                    }
                    await(expected)
                    captureFrame(slug)
                    val key = if (expected == "attack") Input.Keys.K else if (expected == "build") Input.Keys.J else Input.Keys.G
                    check(Gdx.input.inputProcessor.keyDown(key))
                    Gdx.input.inputProcessor.keyUp(key)
                    when (expected) {
                        "descend" -> await("ascend")
                        "repair" -> await("lance")
                        "attack" -> await("strike")
                        else -> await("service")
                    }
                    repeat(15) { Thread.sleep(5); screen.render() }
                    captureFrame("after-$slug")
                    if (expected == "repair" || expected == "attack") {
                        check(Gdx.input.inputProcessor.keyDown(Input.Keys.K))
                        Gdx.input.inputProcessor.keyUp(Input.Keys.K)
                        val id = if (expected == "repair") "lance" else "strike"
                        while (live.observation.buttons.none { it.id == id && it.lastClickStep != null }) {
                            check(System.nanoTime() < deadline)
                            screen.render()
                            Thread.sleep(5)
                        }
                        captureFrame("cooldown-$slug")
                    }
                }

                private fun reviewRecording(at: Long) {
                    val viewer = checkNotNull(screen.activeMatchSession)
                    check(viewer.isReplaySession)
                    screen.inGameScreen.stepClock.setPaused(true)
                    for (target in listOf(at - 1, at)) {
                        checkNotNull(viewer.seekReplayTo(target))
                        screen.setCameraForAutomation(585.0, 462.0, 1.0)
                        screen.inGameScreen.onHudDirty()
                        captureFrame(if (target == at) "05-replayed" else "04-before")
                        check(viewer.observation.stepIndex == target)
                        val button = viewer.observation.buttons.single { it.id == "build" }
                        assertEquals(if (target == at) at else null, button.lastClickStep)
                    }
                    check(Gdx.input.inputProcessor.keyDown(Input.Keys.F10))
                    Gdx.input.inputProcessor.keyUp(Input.Keys.F10)
                    screen.setCameraForAutomation(585.0, 462.0, 1.0)
                    captureFrame("06-cinema")
                    check(screen.inGameScreen.cinemaModeEnabled && !screen.inGameScreen.hudOverlay.isVisible)
                    assertEquals(at, viewer.observation.stepIndex)
                    manifest += "replay click=$at playback=${viewer.isReplaySession} cinema=true"
                }

                private fun menus() {
                    screen.showStartupPage(BootstrapScreen.StartupPage.HOME)
                    both("home")
                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                    val entry = OutGameMapCatalog.entries().first { it.maxPlayers >= 2 }
                    screen.launchCoordinator.lobbyExplicitMapChosen = true
                    val lobby = screen.skirmishLobbyScreen
                    lobby.applySelectedMap(entry)
                    both("lobby")
                    clickUiButton(screen, "skirmish-maps")
                    check(screen.mapPickerScreen.isVisible)
                    both("map-picker")
                    check(screen.mapPickerScreen.selectMap(entry.id))
                    screen.showStartupPage(BootstrapScreen.StartupPage.DEVELOPMENT)
                    screen.testAndSandboxScreen.selectMode(TestSandboxMode.TEST_SCENES)
                    both("test-scenes")
                    screen.testAndSandboxScreen.selectMode(TestSandboxMode.FREE_SANDBOX)
                    screen.testAndSandboxScreen.applySelectedMap(entry)
                    both("sandbox")
                    clickUiButton(screen, "skirmish-maps")
                    check(screen.mapPickerScreen.activeFilter == MapPickerFilter.FREE_SANDBOX)
                    both("sandbox-picker")
                    screen.setBuiltInTheme(BuiltInUiThemeId.WHITE, persist = false)
                    check(screen.mapPickerScreen.isVisible)
                    both("sandbox-picker-white")
                    screen.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    check(screen.mapPickerScreen.selectMap(entry.id))
                    screen.showStartupPage(BootstrapScreen.StartupPage.SETUP)
                    lobby.applySelectedMap(entry)
                    screen.launchCoordinator.launchFromSkirmishLobby(lobby.lobbyState.buildLaunchConfig().copy(randomSeed = 73L))
                }

                private fun match() {
                    val live = checkNotNull(screen.activeMatchSession)
                    val visuals = screen.automationStatus()["visualAssets"] as Map<*, *>
                    manifest += "scene=${live.observation.scenarioId} active=$visuals"
                    if (source != null) assertEquals(VisualAssetSource.ORIGINAL.value, visuals["source"])
                    if (scene != null) {
                        assertEquals(scene, live.observation.scenarioId)
                        check(!live.isMatchFinished && !live.isLocalPlayerEliminated) { "$scene ended on load" }
                        manifest += "entry=catalog-lobby winMode=SANDBOX step=${live.observation.stepIndex} finished=${live.isMatchFinished}"
                        both(scene)
                        check(!live.isMatchFinished && !live.isLocalPlayerEliminated) { "$scene ended during capture" }
                        return
                    }
                    check(screen.saveControls.allowed)
                    check(!live.isAllAiSpectator)
                    clickUiButton(screen, "set-speed:8")
                    both("skirmish")
                    check(screen.automationStatus()["rate"] == 8)
                    clickUiButton(screen, "set-speed:1")
                    for (enabled in listOf(true, false)) {
                        check(Gdx.input.inputProcessor.keyDown(Input.Keys.F3))
                        check(Gdx.input.inputProcessor.keyUp(Input.Keys.F3))
                        screen.render()
                        check(screen.inGameScreen.debugLayerState.enabled == enabled)
                        if (enabled) both("skirmish-debug")
                    }
                    clickUiButton(screen, "open-menu")
                    screen.render()
                    clickUiButton(screen, "match-save")
                    check(screen.saveControls.open)
                    both("save")
                    check(Gdx.input.inputProcessor.keyDown(Input.Keys.ESCAPE))
                    Gdx.input.inputProcessor.keyUp(Input.Keys.ESCAPE)
                    screen.render()
                    clickUiButton(screen, "menu-resume")
                    screen.render()
                    clickUiButton(screen, "pause-simulation")
                    screen.render()
                    clickUiButton(screen, "match-load")
                    check(screen.saveControls.open)
                    both("load")
                }

                override fun render() {
                    try {
                        screen.render()
                        check(++frames < 5000 && screen.launchCoordinator.loadError == null) {
                            "scene=$scene started=$started error=${screen.launchCoordinator.loadError}"
                        }
                        if (screen.launchCoordinator.loading || screen.automationStatus()["visualBusy"] == true) {
                            Thread.sleep(8)
                            return
                        }
                        if (!started) {
                            if (frames < 6 || screen.automationStatus()["canStart"] != true) return
                            if (hazard) {
                                importHazard()
                                done = true
                                Gdx.app.exit()
                                return
                            }
                            if (campaign != null) {
                                launchDemo(campaign)
                            } else if (scene == null) {
                                menus()
                            } else {
                                val lobby = screen.skirmishLobbyScreen
                                lobby.winModeSegmented.select(SkirmishWinMode.SANDBOX)
                                screen.render()
                                assertEquals(SkirmishWinMode.SANDBOX, lobby.lobbyState.winMode)
                                assertEquals(scene, screen.currentSelectedCatalogIdForTest)
                                clickUiButton(screen, "start-match")
                            }
                            started = true
                        } else if (screen.activeMatchSession?.isOpen == true) {
                            if (scene != null && checkNotNull(screen.activeMatchSession).observation.stepIndex < 5) {
                                check(!checkNotNull(screen.activeMatchSession).isMatchFinished) { "$scene ended on load" }
                                return
                            }
                            val at = recordedClick
                            if (at != null) {
                                if (screen.activeMatchSession?.isReplaySession != true) return
                                reviewRecording(at)
                            } else if (campaign != null) {
                                playDemo(campaign)
                                if (campaign == "reforge_feature_gallery") {
                                    val live = checkNotNull(screen.activeMatchSession)
                                    recordedClick = checkNotNull(live.observation.buttons.single { it.id == "build" }.lastClickStep)
                                    repeat(40) { live.tick() }
                                    screen.watchCurrentMatchReplay()
                                    return
                                }
                            } else match()
                            done = true
                            Gdx.app.exit()
                        }
                    } catch (e: Throwable) {
                        failure.set(e)
                        Gdx.app.exit()
                    }
                }
            }
            Lwjgl3Application(app, cfg)
            failure.get()?.let { throw it }
            assertTrue(app.done)
        } finally {
            UiStrings.currentLanguage = saved
        }
    }

    @Test
    fun campaigns() {
        val dir = System.getenv("RWRE_MAP_CAPTURES")?.let { Path.of(it) }
        val manifest = mutableListOf<String>()
        for (slug in listOf("elevator_extraction", "colossus_awakening", "veteran_bastion_defense", "reforge_feature_gallery")) {
            ResourceImagePackApplicationFixture().use { fixture -> window(fixture, 1280, 720, dir, manifest, null, campaign = slug) }
        }
        if (dir != null) Files.write(dir.resolve("campaigns.txt"), manifest)
    }

    @Test
    fun stagedHazardApprovalAndCatalog() {
        val dir = System.getenv("RWRE_HAZARD_CAPTURES")?.let { Path.of(it) }
        val manifest = mutableListOf<String>()
        ResourceImagePackApplicationFixture().use { fixture -> window(fixture, 1280, 720, dir, manifest, null, hazard = true) }
        if (dir != null) Files.write(dir.resolve("capture.txt"), manifest)
    }

    @Test
    fun catalogAndMatchWindows() {
        val dir = (System.getProperty("cohort.visual.catalog.dir") ?: System.getenv("RTS_CATALOG_CAPTURE_DIR"))
            ?.let { Path.of(it) }
        val manifest = mutableListOf<String>()
        fun git(vararg args: String): String {
            val process = ProcessBuilder("git", *args).directory(repoRoot().toFile()).start()
            val result = process.inputStream.bufferedReader().use { it.readText().trim() }
            check(process.waitFor() == 0)
            return result
        }
        if (dir != null) {
            val sha = git("rev-parse", "HEAD")
            check(sha.matches(Regex("[a-f0-9]{40}")))
            val clean = git("status", "--porcelain").isEmpty()
            manifest += if (clean) "candidate_sha=$sha" else "base_sha=$sha"
        }
        ResourceImagePackApplicationFixture().use { fixture ->
            window(fixture, 960, 640, dir, manifest, null)
            window(fixture, 960, 640, dir, manifest, "unit-exhibition-gallery")
            window(fixture, 960, 640, dir, manifest, "pathfinding-corridor")
            window(fixture, 1280, 720, dir, manifest, null)
        }
        if (dir != null) Files.write(dir.resolve("capture.txt"), manifest)
    }
}

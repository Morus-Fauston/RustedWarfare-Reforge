package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.rustedwarfare.reforge.client.*
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import jdk.jfr.Recording
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*

@Tag("gl-visual")
class CrossSeaProfileTest {
    private val capture = System.getenv("RWRE_SEA_CAPTURE") == "1"
    private val playback = System.getenv("RWRE_SEA_REPLAY")?.let { Path.of(it) }
    private val original = System.getenv("RWRE_SEA_ORIGINAL")?.let { Path.of(it) }
    private val tmx = original?.resolve("assets/maps/skirmish/[p6]Shore to Shore (6p).tmx")
    private val steps = System.getenv("RWRE_SEA_STEPS")?.toInt() ?: 480
    private val entry = checkNotNull(ScenarioCatalog.byId("cross-sea-3v3"))

    @Suppress("UNCHECKED_CAST")
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val buttons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(buttons[actionId], "Missing '$actionId' in uiButtons: ${buttons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }


    @Test fun profile(@org.junit.jupiter.api.io.TempDir scratch: Path) {
        val output = System.getenv("RWRE_SEA_OUTPUT")?.let { Files.createDirectory(Path.of(it)) } ?: scratch
        val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }.first { Files.isDirectory(it.resolve("Engine/core/src")) }
        val packRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val defs = (ContentLoader.loadContentPack(packRoot) as ContentResult.Success).value.units
        val seats = (1..6).map { i ->
            MatchSeatConfig(seatId = i, kind = MatchSeatKind.AI, colorIndex = i - 1, ordinalInKind = i,
                aiDifficulty = SkirmishAiDifficulty.NORMAL, teamIndex = (i - 1) % 2, spawnPoint = i)
        }
        val config = SkirmishLaunchConfig(
            mapId = entry.id, mapSlug = entry.id, mapDisplayName = entry.displayName,
            tmxPath = tmx, catalogSceneId = if (tmx == null) entry.id else null, maxSpawns = 6,
            winMode = SkirmishWinMode.STANDARD, fogMode = SkirmishFogMode.MEMORY,
            startingCredits = SkirmishStartingCredits.CREDITS_4000, moreRules = MoreMatchRules.DEFAULT,
            seats = seats, spectatorMode = true,
        )
        val scene = if (tmx == null) entry.buildScenario(defs) else TmxSkirmishScenarioBuilder.build(
            mapPath = tmx, definitions = defs, originalDirectory = original, displayNameOverride = config.mapDisplayName,
            launchConfig = config,
        ).scenario
        SandboxSession(scene, options = config.applyToSandboxOptions(SandboxOptions())).use { session ->
            check(session.registeredAiControllerIds.size == 6)
            val bean = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
            val warm = minOf(steps / 4, 600)
            repeat(warm) { session.tick(it % 8 == 7) }
            session.flushPendingRenderFrame()
            val start = bean.currentThreadAllocatedBytes
            val started = System.nanoTime()
            for (i in warm until steps) session.tick(i % 8 == 7)
            val elapsed = System.nanoTime() - started
            val bytes = bean.currentThreadAllocatedBytes - start
            session.flushPendingRenderFrame()
            val count = steps - warm
            check(bytes > 0 && session.observation.stepIndex >= steps - 1)
            Files.writeString(output.resolve("headless.txt"),
                "warm=$warm measured=$count ns=$elapsed bytes=$bytes bytesPerStep=${bytes.toDouble() / count} live=${session.observation.units.count { it.alive }}")
        }
        val savedLang = UiStrings.currentLanguage
        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val launchArgs = if (original != null) arrayOf("--original-assets", original.toString()) else emptyArray()
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, WindowsLaunchOptions.parse(launchArgs, repoRoot))
                val settings = UserSettingsStore(fixture.root.resolve("settings-sea.json"))
                if (original != null) {
                    backend.prepare(backend.initialSelection)
                    settings.update { it.copy(enabledResourcePacks = listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)) }
                }
                val app = BootstrapScreen(
                    development = capture,
                    initialRoot = packRoot, evidence = ClientEvidence.NONE, visualSettings = backend,
                    soundFactory = PcPlaybackSoundFactory(), initialContent = tmx == null, openSetup = true,
                    initialSkirmishMap = tmx, initialCatalogSceneId = if (tmx == null && playback == null) entry.id else null,
                    diagnosticsDirectory = output.resolve("diagnostics"), initialReplay = playback,
                    userSettingsStore = settings, hotspotSummaryPath = output.resolve("hotspot-summary.json"),
                )
                runWindow(app, output)
            }
        } finally {
            UiStrings.currentLanguage = savedLang
            OutGameMapCatalog.configureDirectories(null, null)
            OutGameMapCatalog.invalidateCache()
            RealBiomeMapPreviewSynthesizer.clearCache()
        }
        if (playback == null) {
            val archive = com.rustedwarfare.reforge.client.replay.ReplayArchive(output.resolve("diagnostics"))
            val tape = com.rustedwarfare.reforge.client.replay.ReplayArchive.load(archive.latest())
            check(tape.lastStep >= steps)
            val zip = archive.exportLatest()
            java.util.zip.ZipFile(zip.toFile()).use { bundle ->
                val bytes = bundle.getInputStream(bundle.getEntry("match.rwrereplay")).use { it.readBytes() }
                check(bytes.contentEquals(Files.readAllBytes(archive.latest())))
                check(bundle.getEntry("hotspot-summary.json").size > 0L)
            }
            Files.writeString(output.resolve("anchors.txt"),
                "seed=${tape.seed} anchors=${tape.keySteps} last=${tape.lastStep} commands=${tape.commandCount}")
        }
        val json = com.badlogic.gdx.utils.JsonReader().parse(Files.readString(output.resolve("hotspot-summary.json")))
        assertTrue(json["renderCalls"].getDouble("mean") > 0)
        assertTrue(json["pacing"].getInt("requestedRateMultiplier") == 8)
        assertTrue(json["stagesMs"].size == 12)
        if (original != null) assertTrue(json["visualAssets"].getString("source") == VisualAssetSource.ORIGINAL.value)
    }

    private fun snapshot(path: Path) {
        val pixels = com.badlogic.gdx.graphics.Pixmap.createFromFrameBuffer(0, 0,
            Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
        try {
            com.badlogic.gdx.graphics.PixmapIO.writePNG(com.badlogic.gdx.files.FileHandle(path.toFile()), pixels, 1, true)
        } finally {
            pixels.dispose()
        }
    }

    private fun runWindow(app: BootstrapScreen, output: Path) {
        val failure = AtomicReference<Throwable>()
        val start = System.nanoTime()
        val cfg = Lwjgl3ApplicationConfiguration().apply {
            setTitle("Cross-sea match profile")
            setWindowedMode(1920, 1080)
            setResizable(false)
            setInitialVisible(false)
            useVsync(true)
            setForegroundFPS(60)
        }
        Recording().use { recording ->
            recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(10))
            recording.enable("jdk.ObjectAllocationInNewTLAB").withStackTrace()
            recording.enable("jdk.ObjectAllocationOutsideTLAB").withStackTrace()
            recording.enable("jdk.ObjectAllocationSample").withStackTrace()
            Lwjgl3Application(object : ApplicationAdapter() {
                var frames = 0
                var startTime = 0L
                var startStep = 0L
                var peakProjectiles = 0
                var peakUnits = 0
                var shown = false
                var captured = false
                var phase = if (playback != null) 2 else 0
                override fun create() = guard { app.create() }
                override fun resize(width: Int, height: Int) = guard { app.resize(width, height) }
                override fun dispose() = guard { app.dispose() }
                fun guard(block: () -> Unit) {
                    try { block() } catch (error: Throwable) {
                        failure.compareAndSet(null, error)
                        Gdx.app.exit()
                    }
                }
                override fun render() = guard {
                    app.render()
                    frames++
                    check(System.nanoTime() - start < 180_000_000_000L) { "Timeout at $phase: ${app.automationStatus().keys}" }
                    val session = app.activeMatchSession
                    when (phase) {
                        0 -> if (frames >= 4 && app.automationStatus()["canStart"] == true && app.automationStatus()["visualBusy"] != true) {
                            val lobby = app.skirmishLobbyState
                            if (tmx != null) {
                                clickUiButton(app, "lobby-spectator-toggle")
                                repeat(4) { clickUiButton(app, "lobby-add-seat") }
                                repeat(6) { i ->
                                    lobby.assignSeatTeam(i, i % 2)
                                    lobby.assignSeatAiDifficulty(i, SkirmishAiDifficulty.NORMAL)
                                    lobby.assignSeatSpawnPoint(i, i + 1)
                                }
                            }
                            lobby.fogMode = SkirmishFogMode.MEMORY
                            lobby.startingCredits = SkirmishStartingCredits.CREDITS_4000
                            phase = 1
                            frames = 0
                        }
                        1 -> if (frames == 3) {
                            app.launchCoordinator.launchFromSkirmishLobby(app.skirmishLobbyState.buildLaunchConfig(73L))
                            phase = 2
                        }
                        2 -> if (session != null && session.isOpen) {
                            check(session.isAllAiSpectator && session.registeredAiControllerIds.size == 6)
                            if (playback != null) {
                                check(session.setSpectatorPerspective("p1"))
                                check(session.setSpectatorPerspective(null))
                                check(session.command(com.rustedwarfare.reforge.core.sim.Position(1.0, 1.0)) == null)
                            }
                            if (capture && original != null) {
                                // Frame the coast and opposing ships instead of the spectator spawn at the map edge.
                                app.inGameScreen.setCameraForAutomation(1250.0, 800.0, 1.1)
                            }
                            clickUiButton(app, "set-speed:8")
                            phase = 3
                        } else if (frames > 600) error("Load failed: ${app.automationStatus().filterKeys { it.contains("error", true) }}")
                        3 -> if (checkNotNull(session).observation.stepIndex >= minOf(steps / 4, 600)) {
                            check(app.automationStatus()["rate"] == 8)
                            recording.start()
                            startStep = session.observation.stepIndex
                            startTime = System.nanoTime()
                            phase = 4
                        }
                        4 -> {
                            val step = checkNotNull(session).observation.stepIndex
                            peakProjectiles = maxOf(peakProjectiles, session.projectileCountForProfiler)
                            peakUnits = maxOf(peakUnits, session.liveUnitCountForProfiler)
                            if (capture && step >= steps * 2 / 3 && !captured) {
                                if (!shown && playback == null) {
                                    with(Gdx.input.inputProcessor) {
                                        keyDown(Input.Keys.F3)
                                        keyUp(Input.Keys.F3)
                                        keyDown(Input.Keys.F3)
                                        keyDown(Input.Keys.H)
                                        keyUp(Input.Keys.H)
                                        keyUp(Input.Keys.F3)
                                    }
                                    check(app.inGameScreen.debugLayerState.showHotspots)
                                    shown = true
                                } else if (session.projectileCountForProfiler > 0 || step >= steps - 20) {
                                    val name = if (playback == null) "hotspots" else "playback"
                                    snapshot(output.resolve("$name-$step.png"))
                                    captured = true
                                }
                            }
                            if (step >= steps) {
                                val elapsed = System.nanoTime() - startTime
                                recording.stop()
                                recording.dump(output.resolve("window.jfr"))
                                Files.writeString(output.resolve("window.txt"),
                                    "start=$startStep end=$step ns=$elapsed units=$peakUnits projectiles=$peakProjectiles " +
                                        "gl=${Gdx.gl.glGetString(com.badlogic.gdx.graphics.GL20.GL_RENDERER)}")
                                check(!capture || captured)
                                phase = 5
                                Gdx.app.exit()
                            }
                        }
                    }
                }
            }, cfg)
            failure.get()?.let { throw it }
            check(Files.isRegularFile(output.resolve("window.jfr")))
        }
    }
}

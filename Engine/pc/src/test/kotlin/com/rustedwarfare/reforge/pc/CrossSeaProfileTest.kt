package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.badlogic.gdx.graphics.glutils.ShapeRenderer
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.checkpoint.*
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.UnitSpawn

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
            seats = seats, spectatorMode = true, randomSeed = 73L,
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
            val step = session.observation.stepIndex
            check(step == steps - 1L) { "Unexpected final step $step" }
            val header = SaveSlotHeader("slot-1", SaveMatchMode.FREE_SANDBOX, "pack", "Match",
                step, step / 60.0, "6P", 1, "test", "a".repeat(64), emptyList())
            MatchSaveRepository(output).save(header) { writeWorld(session.commandContextInternal) }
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
            check(BootstrapScreen.Environment.isBundleName(zip.fileName.toString()))
            check(zip.fileName.toString().contains(" Desktop PC "))
            java.util.zip.ZipFile(zip.toFile()).use { bundle ->
                val env = bundle.getInputStream(bundle.getEntry("environment.json")).bufferedReader().use {
                    com.badlogic.gdx.utils.JsonReader().parse(it.readText())
                }
                check(env.getString("deviceModel") == "Desktop PC")
                check(env.getString("osVersion").contains(System.getProperty("os.arch")))
                check(env.getString("socModel").isNotBlank())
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
        assertTrue(json["stagesMs"].size == 14)
        if (playback == null) assertTrue(json["stagesMs"]["sim.ai"].getDouble("max") > 0)
        assertTrue(json["stagesMs"]["sim.rules"].getDouble("max") > 0)
        if (original != null) assertTrue(json["visualAssets"].getString("source") == VisualAssetSource.ORIGINAL.value)
    }

    @Test fun mixedFleet(@org.junit.jupiter.api.io.TempDir output: Path) {
        drawFleet(output) { graphics, frame, batch, _ ->
            batch.begin()
            graphics.drawHealthBarFills(batch, frame, setOf("shield"), true)
            batch.end()
            assertTrue(batch.renderCalls == 1, "All bars must share a texture")
        }
    }

    internal fun drawFleet(
        output: Path,
        bars: (SandboxGraphics, SandboxFrame, SpriteBatch, ShapeRenderer) -> Unit,
    ) {
        val root = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
            .map { it.toAbsolutePath().normalize() }.first { Files.isDirectory(it.resolve("Engine/core/src")) }
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val scenario = mixedScene(entry.buildScenario(pack.units))
        ResourceImagePackApplicationFixture().use { fixture ->
            val args = if (original != null) arrayOf("--original-assets", original.toString()) else emptyArray()
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
            val visuals = backend.prepare(backend.initialSelection)
            if (original != null) check(visuals.selection.source == VisualAssetSource.ORIGINAL)
            val resources = SandboxRenderResources.from(scenario).withVisuals(visuals)
            SandboxSession(scenario).use { session ->
                repeat(200) {
                    if (session.observation.projectiles.count { it.beam != null } < 2) session.tick()
                }
                val frame = session.frame
                check(BeamPresentation.project(frame.observation, resources).size >= 2)
                check(frame.observation.units.any { it.unitId == "shield" && it.shield != null })
                check(frame.observation.units.map { it.ownerPlayerId }.toSet().size == 6)
                val config = Lwjgl3ApplicationConfiguration().apply {
                    setWindowedMode(1440, 960)
                    setInitialVisible(false)
                    useVsync(false)
                }
                val failure = AtomicReference<Throwable>()
                Lwjgl3Application(object : ApplicationAdapter() {
                    override fun create() {
                        try {
                            SandboxGraphics.load(resources, root, fullBattlefield = true).use { graphics ->
                                val parts = UnitSceneProjector.projectScene(frame.observation, resources, graphics.projection)
                                    .unitsByLayer.flatten()
                                check(parts.any { it.mechLegs.isNotEmpty() })
                                check(parts.any { it.rotor != null })
                                check(parts.any { it.shadows.isNotEmpty() })
                                check(parts.any { it.turrets.isNotEmpty() })
                                val metrics = captureFleet(output, graphics, frame, resources, bars)
                                Files.writeString(output.resolve("fleet.txt"),
                                    "${visuals.selection.source} ${visuals.profileId} ${visuals.identity} " +
                                        "step=${frame.observation.stepIndex} ${Gdx.gl.glGetString(GL20.GL_RENDERER)}\n$metrics")
                            }
                        } catch (error: Throwable) {
                            failure.set(error)
                        } finally {
                            Gdx.app.exit()
                        }
                    }
                }, config)
                failure.get()?.let { throw it }
            }
        }
    }

    private fun mixedScene(base: Scenario): Scenario {
        val players = (1..6).map { Player("p$it", if (it == 1) PlayerControl.LOCAL else PlayerControl.NONE, "t$it") }
        val units = buildList {
            for (i in 1..6) {
                val y = 470.0 + i * 95
                for ((type, x) in listOf("mechGun" to 900, "c_tank" to 990, "c_helicopter" to 1100, "gunBoat" to 1440)) {
                    add(UnitSpawn("$type-$i", "p$i", type, Position(x.toDouble(), y), 20.0, pacifistShowcase = true))
                }
            }
            add(UnitSpawn("legs", "p4", "modularSpider", Position(430.0, 285.0), 45.0, pacifistShowcase = true))
            add(UnitSpawn("flame", "p3", "mechFlame", Position(555.0, 230.0), 12.0, pacifistShowcase = true))
            add(UnitSpawn("air", "p5", "c_interceptor", Position(555.0, 345.0), 30.0, pacifistShowcase = true))
            add(UnitSpawn("shield", "p3", "experimentalHoverTank", Position(1300.0, 855.0), 30.0, pacifistShowcase = true))
            for (i in 0..2) {
                val y = 610.0 + i * 190
                add(UnitSpawn("left$i", "p1", "aaBeamGunship", Position(1960.0, y), 0.0))
                add(UnitSpawn("right$i", "p2", "aaBeamGunship", Position(2190.0, y), 180.0))
            }
        }
        return base.copy(
            players = players, units = units, automaticVision = null, matchRulesContract = null,
            combatContract = checkNotNull(base.combatContract).copy(
                unitObjectIds = units.mapIndexed { i, unit -> unit.unitId to (100L + i) }.toMap(),
                nextObjectId = units.size + 200L,
            ),
        )
    }

    private fun captureFleet(
        output: Path, graphics: SandboxGraphics, frame: SandboxFrame, resources: SandboxRenderResources,
        bars: (SandboxGraphics, SandboxFrame, SpriteBatch, ShapeRenderer) -> Unit,
    ): String {
        val batch = SpriteBatch()
        val shapes = ShapeRenderer()
        val metrics = StringBuilder()
        try {
            val camera = com.badlogic.gdx.graphics.OrthographicCamera().apply { setToOrtho(false, 960f, 640f) }
            batch.projectionMatrix = camera.combined
            shapes.projectionMatrix = camera.combined
            for ((name, center) in listOf("units" to 1190.0, "beams" to 2075.0, "ghosts" to 480.0, "parts" to 990.0, "layers" to 480.0)) {
                if (name == "parts" || name == "layers") {
                    camera.setToOrtho(false, 352f, 235f)
                    if (name == "layers") {
                        camera.position.y = 390f
                        camera.update()
                    }
                    batch.projectionMatrix = camera.combined
                }
                val focus = when (name) {
                    "parts" -> Position(center + 304.0, 800.0 - 202.5)
                    "layers" -> Position(center + 304.0, 320.0)
                    else -> Position(center, 800.0)
                }
                graphics.projection.restoreCamera(MapCamera(focus, 2.5))
                if (name == "layers") {
                    val scene = UnitSceneProjector.projectScene(frame.observation, resources, graphics.projection)
                    for (p in scene.unitsByLayer.flatten().filter { it.unit.unitId in setOf("legs", "air", "flame") }) {
                        metrics.appendLine("${p.unit.typeId} body=${p.bodyX},${p.bodyY} shadows=${p.shadows}")
                        for (leg in p.mechLegs) metrics.appendLine("leg ${leg.anchorX},${leg.anchorY} to ${leg.footX},${leg.footY}")
                    }
                }
                Gdx.gl.glClearColor(0.12f, 0.15f, 0.17f, 1f)
                Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
                batch.begin()
                graphics.drawTerrain(batch, frame)
                batch.flush()
                val before = batch.renderCalls
                val raw = Gdx.gl
                val raw20 = Gdx.gl20
                val counters = FrameGlCounters(raw)
                try {
                    counters.begin()
                    Gdx.gl = counters
                    Gdx.gl20 = counters
                    graphics.drawEntities(batch, frame)
                    batch.flush()
                } finally {
                    Gdx.gl = raw
                    Gdx.gl20 = raw20
                }
                metrics.appendLine("$name entities draws=${counters.draws} textures=${counters.textures} shaders=${counters.shaders}")
                if (name == "ghosts") {
                    val drawer = graphics.createBuildingGhostDrawer(batch)
                    try {
                        PlacementState.entries.forEachIndexed { i, state ->
                            check(drawer.drawGhost("landFactory", Position(255.0 + i * 220, 800.0), "p2",
                                BuildingGhostProjection.tintForPlacementState(state)))
                        }
                    } finally {
                        drawer.end()
                    }
                }
                batch.end()
                metrics.appendLine("$name calls=${batch.renderCalls - before}")
                snapshot(output.resolve("$name.png"))
                if (name == "units") {
                    Gdx.gl.glEnable(GL20.GL_BLEND)
                    Gdx.gl.glBlendFunc(GL20.GL_SRC_ALPHA, GL20.GL_ONE_MINUS_SRC_ALPHA)
                    bars(graphics, frame, batch, shapes)
                    graphics.drawMinimap(shapes, frame, batch)
                    snapshot(output.resolve("bars.png"))
                }
                check(Gdx.gl.glGetError() == GL20.GL_NO_ERROR)
            }
        } finally {
            batch.dispose()
            shapes.dispose()
        }
        return metrics.toString()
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

    // Diagnostic mode only. Never mix this frame with a timing comparison.
    private fun traceDraws(output: Path, draw: () -> Unit) {
        val raw = Gdx.gl
        val previous = Gdx.gl20
        val sites = mutableMapOf<String, Int>()
        val tracer = object : com.badlogic.gdx.graphics.GL20 by raw {
            override fun glBindTexture(target: Int, texture: Int) {
                raw.glBindTexture(target, texture)
                val site = Throwable().stackTrace.asSequence()
                    .filter { it.className.startsWith("com.rustedwarfare") }
                    .drop(2).take(3).joinToString("/") { it.className.substringAfterLast('.') + ":" + it.lineNumber }
                sites[site] = (sites[site] ?: 0) + 1
            }
        }
        try {
            Gdx.gl = tracer
            Gdx.gl20 = tracer
            draw()
        } finally {
            Gdx.gl = raw
            Gdx.gl20 = previous
        }
        Files.write(output.resolve("draws.txt"), sites.entries.sortedByDescending { it.value }.map { "${it.value} ${it.key}" })
        if (original != null && playback == null) {
            val terrain = sites.entries.filter { "TerrainCacheRenderer:" in it.key }.sumOf { it.value }
            assertTrue(terrain in 1..2, "Expected one or two terrain texture binds, got $terrain")
        }
    }

    private fun runWindow(app: BootstrapScreen, output: Path) {
        val failure = AtomicReference<Throwable>()
        val start = System.nanoTime()
        val cfg = Lwjgl3ApplicationConfiguration().apply {
            setTitle("Cross-sea match profile")
            if (System.getenv("RWRE_COMPACT_CAPTURE") == "1") setWindowedMode(960, 640) else setWindowedMode(1920, 1080)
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
                private val traceOneFrame = System.getenv("RWRE_SEA_TRACE") == "1"

                override fun render() = guard {
                    if (traceOneFrame && phase == 4 && frames % 60 == 0 && !Files.exists(output.resolve("draws.txt"))) {
                        traceDraws(output) { app.render() }
                    } else {
                        app.render()
                    }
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
                            if (step - startStep >= steps - minOf(steps / 4, 600)) {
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

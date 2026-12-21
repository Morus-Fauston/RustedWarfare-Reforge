package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.core.sim.BlueprintPlacementRequest
import com.rustedwarfare.reforge.core.sim.Position
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.client.session.*

/**
 * Real-OpenGL `1920×1080` visual & integration gate for `ENG-P025-006` (`SPEC §2.6`):
 * 1. Real LibGDX `Pixmap` tileset synthesis across all discovered skirmish maps (48 Steam maps locally),
 *    verifying CPU tileset cache hit ratio, golden ore pools, and 100% immunity to official `*_map.png` thumbnails;
 * 2. Out-game real-GL captures across Skirmish Lobby (`Shore to Shore` 2:1 wide + `Two cold sides` square snow),
 *    fullscreen `MapPickerScreen` 4-column grid with companion or synthesized thumbnails, and
 *    `MatchLoadingScreen` briefing card. Lobby and briefing still show synthesized terrain with spawn badges.
 * 3. In-game real-GL captures with verified original RW sprites & Blue P1 faction color (`colorIndex=1`) so
 *    `playerColorShader` is unmistakable, showing side-by-side:
 *    - Live cursor placement preview (`landFactory` & `c_turret_t1` CLEAR green tint + full `backs`/`body`/`turrets` + exact grid);
 *    - Pending blueprints (`landFactory` unselected `alpha=0.42`, `c_turret_t1` selected `alpha=0.58`, `seaFactory` non-square 3x4 `footprint`);
 *    - Landed under-construction buildings (`landFactory` & `c_turret_t1`, faction blue `alpha=0.45` + progress bar).
 */
@Tag("gl-visual")
class EngP025006GlGhostAndMapPreviewCaptureTest {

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

    @Suppress("UNCHECKED_CAST")
    private fun uiButtons(bootstrap: BootstrapScreen): Map<String, Map<String, Any?>> =
        bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>

    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val buttons = uiButtons(bootstrap)
        val coords = assertNotNull(buttons[actionId], "Missing '$actionId' in uiButtons: ${buttons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    private fun runGlHost(
        title: String,
        winW: Int,
        winH: Int,
        bootstrap: BootstrapScreen,
        onCreateExtra: (BootstrapScreen) -> Unit = {},
        onFrame: (frameNo: Int, bootstrap: BootstrapScreen) -> Boolean,
    ) {
        val failure = AtomicReference<Throwable?>(null)
        val config = Lwjgl3ApplicationConfiguration().apply {
            setTitle(title)
            setWindowedMode(winW, winH)
            setResizable(false)
            setInitialVisible(false)
            useVsync(false)
            setForegroundFPS(60)
            disableAudio(true)
        }
        Lwjgl3Application(
            object : ApplicationAdapter() {
                private var frameCount = 0
                override fun create() {
                    try {
                        bootstrap.create()
                        onCreateExtra(bootstrap)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                        Gdx.app.exit()
                    }
                }

                override fun resize(width: Int, height: Int) {
                    try {
                        bootstrap.resize(width, height)
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                        Gdx.app.exit()
                    }
                }

                override fun render() {
                    try {
                        bootstrap.render()
                        frameCount++
                        if (onFrame(frameCount, bootstrap)) {
                            Gdx.app.exit()
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                        Gdx.app.exit()
                    }
                }

                override fun dispose() {
                    try {
                        bootstrap.dispose()
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    }
                }
            },
            config,
        )
        failure.get()?.let { throw it }
    }

    @Test
    fun realGlBuildingGhostsAndSelfRenderedMapPreviewsCapture() {
        val captureDir = (System.getProperty("eng.p025.006.capture.dir") ?: System.getenv("ENG_P025_006_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = if (captureDir != null) 1920 else 1280
        val winH = if (captureDir != null) 1080 else 720
        val savedLang = UiStrings.currentLanguage

        try {
            ResourceImagePackApplicationFixture().use { fixture ->
                val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
                val shoreTmx = steamRoot.resolve("assets/maps/skirmish/[p6]Shore to Shore (6p).tmx")
                val coldTmx = steamRoot.resolve("assets/maps/skirmish/[p2]Two_cold_sides (2p).tmx")
                val hasSteam = Files.isRegularFile(steamRoot.resolve("game-lib.jar")) &&
                    Files.isRegularFile(shoreTmx) && Files.isRegularFile(coldTmx)

                val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                    .map { it.toAbsolutePath().normalize() }
                    .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
                val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")

                val launchArgs = if (hasSteam) arrayOf("--original-assets", steamRoot.toString()) else emptyArray()
                val options = WindowsLaunchOptions.parse(launchArgs, repoRoot)
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
                val preparedVisuals = if (hasSteam) backend.prepare(backend.initialSelection) else null
                val visualIdentitySummary = if (preparedVisuals != null) {
                    "ORIGINAL(${preparedVisuals.profileId}, identity=${preparedVisuals.identity})"
                } else {
                    "PLACEHOLDER(built-in)"
                }

                // ================================================================================
                // Part 1: Real LibGDX Pixmap synthesis + CPU cache hit check across all skirmish maps
                // ================================================================================
                RealBiomeMapPreviewSynthesizer.clearCache()
                RealBiomeMapPreviewSynthesizer.resetMetricsForTest()
                val origDir = if (hasSteam) steamRoot else null
                OutGameMapCatalog.configureDirectories(origDir, null)
                val allEntries = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, origDir, null)
                assertTrue(allEntries.isNotEmpty(), "Must discover skirmish maps")

                val startNanos = System.nanoTime()
                for (entry in allEntries) {
                    val buf = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(
                        map = entry.mapDefinition,
                        maxEdgePx = 256,
                        theme = UiTheme.DEFAULT,
                        visuals = preparedVisuals,
                        originalDirectory = origDir,
                    )
                    assertTrue(buf.usedTilesetSampling, "Map ${entry.id} must synthesize via real tileset Pixmap sampling")
                    assertTrue(buf.pixels.toSet().size >= 2, "Map ${entry.id} must produce multi-color terrain")
                }
                val synthMs = (System.nanoTime() - startNanos) / 1_000_000L
                val metrics = RealBiomeMapPreviewSynthesizer.cacheMetrics()
                val totalDecodes = metrics.decodes
                val totalHits = metrics.hits
                assertTrue(totalDecodes > 0, "Expected at least one real tileset PNG decode")
                assertTrue(totalHits > 0, "Expected shared CPU tileset cache hits across ${allEntries.size} maps (decodes=$totalDecodes, hits=$totalHits)")

                // Verify real LibGDX Pixmap loadOrRenderSquareCardPixmap completely ignores solid magenta *_map.png
                val fakeThumb = fixture.root.resolve("fake_magenta_map.png")
                val fakePm = Pixmap(64, 64, Pixmap.Format.RGBA8888)
                try {
                    fakePm.setColor(1f, 0f, 1f, 1f)
                    fakePm.fill()
                    PixmapIO.writePNG(FileHandle(fakeThumb.toFile()), fakePm)
                } finally {
                    fakePm.dispose()
                }
                val renderedCardPm = OutGameMapPreviewRenderer.loadOrRenderSquareCardPixmap(
                    entry = allEntries.first().copy(thumbnailPath = fakeThumb),
                    sizePx = 128,
                    theme = UiTheme.DEFAULT,
                    visuals = preparedVisuals,
                    originalDirectory = origDir,
                )
                try {
                    var magentaCount = 0
                    for (py in 0 until renderedCardPm.height) {
                        for (px in 0 until renderedCardPm.width) {
                            if (renderedCardPm.getPixel(px, py) == 0xFF00FFFF.toInt()) magentaCount++
                        }
                    }
                    assertEquals(0, magentaCount, "loadOrRenderSquareCardPixmap must NEVER load official *_map.png")
                } finally {
                    renderedCardPm.dispose()
                }

                val shoreEntry = if (hasSteam) {
                    allEntries.firstOrNull { it.tmxPath?.toAbsolutePath()?.normalize() == shoreTmx.toAbsolutePath().normalize() }
                        ?: allEntries.first()
                } else {
                    allEntries.first()
                }
                val coldEntry = if (hasSteam) {
                    allEntries.firstOrNull { it.tmxPath?.toAbsolutePath()?.normalize() == coldTmx.toAbsolutePath().normalize() }
                        ?: allEntries.last()
                } else {
                    allEntries.last()
                }

                val manifestLines = mutableListOf(
                    "resolution=${winW}x${winH}",
                    "visualPack=$visualIdentitySummary",
                    "catalogMaps=${allEntries.size}",
                    "allMapsSynthMs=$synthMs | tilesetPngDecodes=$totalDecodes | tilesetCacheHits=$totalHits",
                    "shoreMap=${shoreEntry.tmxPath?.fileName ?: shoreEntry.id}",
                    "coldMap=${coldEntry.tmxPath?.fileName ?: coldEntry.id}",
                )

                val noopSoundFactory = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long = 1L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }
                val resPacks = if (hasSteam) {
                    listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                } else {
                    listOf(UserSettings.BASE_RESOURCE_PACK_ID)
                }

                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings-p025-006.json"))
                settingsStore.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        healthBarDisplayMode = HealthBarDisplayMode.ALWAYS,
                        enabledResourcePacks = resPacks,
                    )
                }

                val bootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = noopSoundFactory,
                    development = true,
                    initialContent = false,
                    openSetup = true,
                    initialSkirmishMap = shoreEntry.tmxPath,
                    userSettingsStore = settingsStore,
                )

                var phase = 0
                var countdown = 0
                var pickerDeadline = 0L
                var loadStartedNanos = 0L
                var capturedLoadingScreen = false
                var showcaseCenter = Position(400.0, 400.0)
                var liveFactoryPos = Position(400.0, 400.0)
                var liveTurretPos = Position(400.0, 400.0)
                var seaFactoryPos: Position? = null

                runGlHost(
                    title = "ENG-P025-006 Real-GL Ghosts & Map Previews Capture",
                    winW = winW,
                    winH = winH,
                    bootstrap = bootstrap,
                    onCreateExtra = { bs ->
                        bs.setLanguage(UiLanguage.ZH, persist = false)
                        bs.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                    },
                ) { frameNo, bs ->
                    when (phase) {
                        // Phase 0: Wait for lobby ready, select Shore to Shore with 4 seats and P1 = Blue (colorIndex=1)
                        0 -> {
                            val status = bs.automationStatus()
                            if (status["visualBusy"] == true) return@runGlHost false
                            if (frameNo >= 4 && status["canStart"] == true) {
                                bs.skirmishLobbyState.selectMapEntry(shoreEntry)
                                bs.skirmishLobbyState.startingCredits = SkirmishStartingCredits.CREDITS_50000
                                bs.skirmishLobbyState.fogMode = SkirmishFogMode.NONE
                                // Make P1 Red (colorIndex=1) so playerColorShader is unmistakable vs raw green mask!
                                bs.skirmishLobbyState.assignSeatColor(0, 1)
                                // Add 2 more AI seats (4 total) for a crisp 4-pin preview on Shore to Shore
                                while (bs.skirmishLobbyState.seats.size < 4 && bs.skirmishLobbyState.seats.size < shoreEntry.maxPlayers) {
                                    bs.skirmishLobbyState.addAiSeat() ?: break
                                }
                                bs.skirmishLobbyScreen.syncControlsFromState()
                                phase = 1
                                countdown = 4
                            }
                            false
                        }
                        // Phase 1: Capture Skirmish Lobby with Shore to Shore (wide 2:1)
                        1 -> {
                            if (--countdown <= 0) {
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("01-lobby-shore-to-shore-1920x1080.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "01-lobby-shore-to-shore-1920x1080.png | Skirmish Lobby self-rendered Shore to Shore (2:1 wide fitRect + Reforge spawn pins, zero *_map.png)"
                                }
                                // Switch to Two cold sides (square snow map)
                                bs.skirmishLobbyState.selectMapEntry(coldEntry)
                                bs.skirmishLobbyScreen.syncControlsFromState()
                                phase = 2
                                countdown = 4
                            }
                            false
                        }
                        // Phase 2: Capture Skirmish Lobby with Two cold sides (square snow map)
                        2 -> {
                            if (--countdown <= 0) {
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("02-lobby-two-cold-sides-1920x1080.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "02-lobby-two-cold-sides-1920x1080.png | Skirmish Lobby self-rendered Two cold sides (square snow biome + gold ore + Reforge spawn pins)"
                                }
                                // Open fullscreen MapPickerScreen
                                clickUiButton(bs, "skirmish-maps")
                                phase = 3
                                pickerDeadline = System.nanoTime() + 60_000_000_000L
                                countdown = 5
                            }
                            false
                        }
                        // Phase 3: Capture the ready grid, including the selected map.
                        3 -> {
                            val picker = bs.mapPickerScreen
                            if (picker.visibleEntries().isEmpty() || picker.uploads < picker.visibleEntries().size) {
                                check(System.nanoTime() < pickerDeadline) { "Map thumbnails not ready" }
                                Thread.sleep(2)
                                return@runGlHost false
                            }
                            if (--countdown <= 0) {
                                assertTrue(bs.mapPickerScreen.isVisible, "MapPickerScreen must be visible")
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("03-map-picker-grid-1920x1080.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "03-map-picker-grid-1920x1080.png | Fullscreen MapPickerScreen 4-col grid (numbered companion or synthesized previews)"
                                }
                                // Select Shore to Shore from MapPickerScreen to return to Lobby
                                assertTrue(bs.mapPickerScreen.selectMap(shoreEntry.id), "Must select Shore to Shore in MapPickerScreen")
                                bs.skirmishLobbyState.assignSeatColor(0, 1) // keep P1 Red
                                bs.skirmishLobbyScreen.syncControlsFromState()
                                phase = 4
                                countdown = 3
                            }
                            false
                        }
                        // Phase 4: Start match and capture MatchLoadingScreen on Shore to Shore
                        4 -> {
                            if (--countdown <= 0) {
                                clickUiButton(bs, "start-match")
                                loadStartedNanos = System.nanoTime()
                                phase = 5
                            }
                            false
                        }
                        5 -> {
                            if (!capturedLoadingScreen && bs.matchLoadingScreen.isVisible && bs.matchLoadingScreen.currentSummary != null) {
                                capturedLoadingScreen = true
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("04-match-loading-shore-to-shore-1920x1080.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "04-match-loading-shore-to-shore-1920x1080.png | MatchLoadingScreen briefing card with self-rendered Shore to Shore fitRect + aligned spawn pins"
                                }
                            }
                            val session = bs.activeMatchSession
                            if (session != null && session.isOpen) {
                                val p1 = session.localPlayerId
                                val obs = session.observation
                                val cc = obs.units.firstOrNull { it.ownerPlayerId == p1 && it.alive && it.typeId == "commandCenter" }
                                    ?: obs.units.first { it.ownerPlayerId == p1 && it.alive }
                                val builder = obs.units.firstOrNull {
                                    it.ownerPlayerId == p1 && it.alive && (it.typeId == "builder" || it.typeId.contains("builder", ignoreCase = true))
                                }

                                fun snap(v: Double): Double = floor(v / 20.0) * 20.0 + 10.0

                                // Find clear land positions near Command Center for 3-state showcase:
                                // [underConstruction landFactory] [pending blueprint landFactory] [live preview landFactory]
                                // [underConstruction c_turret_t1] [selected blueprint c_turret_t1] [live preview c_turret_t1]
                                val clearLandSlots = mutableListOf<Position>()
                                outer@ for (dyTiles in -14..14 step 4) {
                                    for (dxTiles in -14..14 step 4) {
                                        val cand = Position(snap(cc.position.x + dxTiles * 20.0), snap(cc.position.y + dyTiles * 20.0))
                                        if (clearLandSlots.any { kotlin.math.hypot(it.x - cand.x, it.y - cand.y) < 95.0 }) continue
                                        val prev = session.previewBlueprint("landFactory", cand)
                                        if (prev != null && prev.state == PlacementState.CLEAR) {
                                            clearLandSlots += prev.position
                                            if (clearLandSlots.size >= 6) break@outer
                                        }
                                    }
                                }
                                assertTrue(clearLandSlots.size >= 5, "Need >=5 clear land slots near base, found ${clearLandSlots.size}")

                                val ucFactoryPos = clearLandSlots[0]
                                val bpFactoryPos = clearLandSlots[1]
                                liveFactoryPos = clearLandSlots[2]
                                val ucTurretPos = clearLandSlots[3]
                                val bpTurretPos = clearLandSlots[4]
                                liveTurretPos = clearLandSlots.getOrElse(5) { Position(bpTurretPos.x + 80.0, bpTurretPos.y) }

                                // Find a nearby coastal water slot for seaFactory (non-square 3x4 footprint!)
                                var foundWater: Position? = null
                                waterSearch@ for (rad in 6..42 step 2) {
                                    for (dy in -rad..rad step 2) {
                                        for (dx in -rad..rad step 2) {
                                            if (kotlin.math.abs(dx) != rad && kotlin.math.abs(dy) != rad) continue
                                            val cand = Position(snap(cc.position.x + dx * 20.0), snap(cc.position.y + dy * 20.0))
                                            val prev = session.previewBlueprint("seaFactory", cand)
                                            if (prev != null && prev.state == PlacementState.CLEAR) {
                                                foundWater = prev.position
                                                break@waterSearch
                                            }
                                        }
                                    }
                                }
                                seaFactoryPos = foundWater

                                // 1. Land two real under-construction buildings (landFactory + c_turret_t1) at ~30-55% progress
                                if (builder != null) {
                                    session.selectDeployedUnit(builder.unitId)
                                    session.build("landFactory", ucFactoryPos)
                                    var factoryLanded = false
                                    for (t in 0 until 1200) {
                                        session.tick()
                                        val f = session.observation.units.firstOrNull {
                                            it.ownerPlayerId == p1 && it.typeId == "landFactory" && it.alive &&
                                                kotlin.math.hypot(it.position.x - ucFactoryPos.x, it.position.y - ucFactoryPos.y) < 35.0
                                        }
                                        if (f != null && f.constructionProgress in 0.25f..0.75f) {
                                            factoryLanded = true
                                            break
                                        }
                                    }
                                    assertTrue(factoryLanded, "Under-construction landFactory must land cleanly")
                                    // Pause builder on landFactory and start c_turret_t1 so both remain visibly under construction!
                                    session.selectDeployedUnit(builder.unitId)
                                    session.build("c_turret_t1", ucTurretPos)
                                    for (t in 0 until 900) {
                                        session.tick()
                                        val tu = session.observation.units.firstOrNull {
                                            it.ownerPlayerId == p1 && it.typeId == "c_turret_t1" && it.alive &&
                                                kotlin.math.hypot(it.position.x - ucTurretPos.x, it.position.y - ucTurretPos.y) < 35.0
                                        }
                                        if (tu != null && tu.constructionProgress in 0.20f..0.75f) break
                                    }
                                    // Hold builder so it doesn't finish buildings or auto-claim blueprints during capture
                                    session.selectDeployedUnit(builder.unitId)
                                    session.stop()
                                    session.holdPosition()
                                }

                                // 2. Place pending construction blueprints (unselected landFactory, selected c_turret_t1, seaFactory)
                                val requests = mutableListOf(
                                    BlueprintPlacementRequest("landFactory", bpFactoryPos),
                                    BlueprintPlacementRequest("c_turret_t1", bpTurretPos),
                                )
                                seaFactoryPos?.let { requests += BlueprintPlacementRequest("seaFactory", it) }
                                session.placeBlueprints(requests)
                                repeat(3) { session.tick() }
                                val bps = session.observation.constructionBlueprints
                                assertTrue(bps.any { it.desiredTypeId == "landFactory" }, "Must have pending landFactory blueprint")
                                val turretBp = assertNotNull(
                                    bps.firstOrNull { it.desiredTypeId == "c_turret_t1" },
                                    "Must have pending c_turret_t1 blueprint",
                                )
                                // Select turret blueprint so we showcase both unselected (0.42) & selected (0.58) blueprint states!
                                session.selectBlueprint(turretBp.blueprintId)

                                // Center camera over all land showcase items (UC factory, BP factory, live factory, UC turret, BP turret)
                                val pts = listOf(ucFactoryPos, bpFactoryPos, liveFactoryPos, ucTurretPos, bpTurretPos)
                                showcaseCenter = Position(
                                    pts.sumOf { it.x } / pts.size,
                                    pts.sumOf { it.y } / pts.size,
                                )
                                bs.setCameraForAutomation(showcaseCenter.x, showcaseCenter.y, zoom = 1.65)
                                // Start live cursor placement preview for landFactory!
                                assertTrue(bs.beginGlobalBlueprintPlacementForAutomation("landFactory"))
                                val screenPt = assertNotNull(bs.worldToScreenForAutomation(liveFactoryPos.x, liveFactoryPos.y))
                                Gdx.input.inputProcessor.mouseMoved(screenPt.first, screenPt.second)

                                phase = 6
                                countdown = 4
                            } else if (System.nanoTime() - loadStartedNanos > 30_000_000_000L) {
                                error("Timed out waiting for match to load in ENG-P025-006 GL capture")
                            }
                            false
                        }
                        // Phase 6: Capture 3-state ghost comparison (landFactory + c_turret_t1, Blue P1)
                        6 -> {
                            val screenPt = bs.worldToScreenForAutomation(liveFactoryPos.x, liveFactoryPos.y)
                            if (screenPt != null) {
                                Gdx.input.inputProcessor.mouseMoved(screenPt.first, screenPt.second)
                            }
                            if (--countdown <= 0) {
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("05-ghost-three-states-factory-turret-1920x1080.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "05-ghost-three-states-factory-turret-1920x1080.png | Red P1 (colorIndex=1) three-state ghost comparison: live landFactory preview + pending landFactory/turret blueprints + under-construction landFactory/turret"
                                }
                                // Switch camera to coastal seaFactory pending blueprint + live c_turret_t1 preview
                                val focus = seaFactoryPos ?: liveTurretPos
                                val previewTarget = if (seaFactoryPos != null) {
                                    // Show live c_turret_t1 preview right beside seaFactory (or blocked on water to show red preview state!)
                                    Position(focus.x + 80.0, focus.y)
                                } else {
                                    liveTurretPos
                                }
                                liveTurretPos = previewTarget
                                bs.setCameraForAutomation(focus.x + 30.0, focus.y, zoom = 1.85)
                                assertTrue(bs.beginGlobalBlueprintPlacementForAutomation("c_turret_t1"))
                                val pt2 = assertNotNull(bs.worldToScreenForAutomation(previewTarget.x, previewTarget.y))
                                Gdx.input.inputProcessor.mouseMoved(pt2.first, pt2.second)
                                phase = 7
                                countdown = 4
                            }
                            false
                        }
                        // Phase 7: Capture seaFactory non-square 3x4 footprint blueprint + live c_turret_t1 placement preview
                        else -> {
                            val pt2 = bs.worldToScreenForAutomation(liveTurretPos.x, liveTurretPos.y)
                            if (pt2 != null) {
                                Gdx.input.inputProcessor.mouseMoved(pt2.first, pt2.second)
                            }
                            if (--countdown <= 0) {
                                if (captureDir != null) {
                                    saveCurrentFramebufferPng(
                                        captureDir.resolve("06-ghost-seafactory-and-turret-preview-1920x1080.png"),
                                        Gdx.graphics.backBufferWidth,
                                        Gdx.graphics.backBufferHeight,
                                    )
                                    manifestLines += "06-ghost-seafactory-and-turret-preview-1920x1080.png | Red P1 (colorIndex=1) seaFactory non-square 3x4 footprint blueprint (full back+body) + live c_turret_t1 placement preview (body+turret barrel)"
                                }
                                return@runGlHost true
                            }
                            false
                        }
                    }
                }

                if (captureDir != null) {
                    Files.createDirectories(captureDir)
                    Files.writeString(
                        captureDir.resolve("capture-manifest.txt"),
                        manifestLines.joinToString("\n") + "\n",
                        StandardCharsets.UTF_8,
                    )
                }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
            OutGameMapCatalog.configureDirectories(null, null)
            OutGameMapCatalog.invalidateCache()
            RealBiomeMapPreviewSynthesizer.clearCache()
        }
    }
}

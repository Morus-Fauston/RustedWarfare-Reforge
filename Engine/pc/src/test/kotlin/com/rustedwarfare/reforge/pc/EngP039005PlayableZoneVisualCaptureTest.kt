package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.PlaybackSound
import com.rustedwarfare.reforge.client.audio.PlaybackSoundFactory
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import org.junit.jupiter.api.Tag
import java.awt.Color as AwtColor
import java.awt.image.BufferedImage
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real-OpenGL visual verification & raw PNG capture for `ENG-P039-005` (`PlayableZoneMask`):
 * 1. `01-n-shape-steel-hatch-vs-fog.png`: Concave `N`-shaped map under fog of war showing
 *    simultaneously lit playable corridor, dark fog of war, and constructivist dark-steel diagonal
 *    hatch + amber perimeter border over the non-playable concave cutouts (plus matching minimap).
 * 2. `02-two-stage-before-unlock-no-spoiler.png`: Two-stage expansion map in `NO_FOG` mode BEFORE
 *    `/zone unlock @zone_east`: left half open with player forces, right half covered in dark-steel
 *    diagonal hatch with ZERO enemy base/unit spoiler, minimap tightly fitted to west AABB.
 * 3. `03-two-stage-after-unlock-expanded.png`: Immediately AFTER `/zone unlock @zone_east`: right
 *    half hatch cleared, previously dormant enemy Command Center & tanks visibly awake, and minimap
 *    expanded smoothly to the full map aspect ratio.
 */
@Tag("gl-visual")
class EngP039005PlayableZoneVisualCaptureTest {

    private fun saveFramebufferPng(target: Path, width: Int, height: Int) {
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

    private fun writeTerrainTileset(path: Path) {
        Files.createDirectories(path.parent)
        val img = BufferedImage(80, 20, BufferedImage.TYPE_INT_ARGB)
        val colors = arrayOf(
            AwtColor(78, 114, 66),
            AwtColor(92, 128, 76),
            AwtColor(68, 102, 58),
            AwtColor(106, 134, 84),
        )
        for (i in 0 until 4) {
            val c = colors[i]
            val border = AwtColor((c.red * 0.86).toInt(), (c.green * 0.86).toInt(), (c.blue * 0.86).toInt(), 255)
            for (y in 0 until 20) {
                for (x in 0 until 20) {
                    img.setRGB(i * 20 + x, y, if (x == 0 || y == 0) border.rgb else c.rgb)
                }
            }
        }
        ImageIO.write(img, "png", path.toFile())
    }

    private fun buildNShapeMapPackage(root: Path): Path {
        val mapDir = root.resolve("n_corridor_fog.map")
        Files.createDirectories(mapDir.resolve("assets"))
        Files.createDirectories(mapDir.resolve("worlds/main"))
        writeTerrainTileset(mapDir.resolve("assets/terrain.png"))

        val w = 48
        val h = 36
        val gids = IntArray(w * h) { idx ->
            val col = idx % w
            val row = idx / w
            1 + ((col / 3 + row / 3) % 4)
        }
        Files.write(
            mapDir.resolve("worlds/main/tiles.bin"),
            TilesBinCodec.encode(w, h, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, gids)), ShortArray(w * h)),
        )
        Files.writeString(
            mapDir.resolve("worlds/main/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {
                  "uid": 1,
                  "name": "n_zone",
                  "kind": "region",
                  "shape": {
                    "type": "polygon",
                    "points": [
                      {"x": 0.0, "y": 0.0},
                      {"x": 240.0, "y": 0.0},
                      {"x": 720.0, "y": 460.0},
                      {"x": 720.0, "y": 0.0},
                      {"x": 960.0, "y": 0.0},
                      {"x": 960.0, "y": 720.0},
                      {"x": 720.0, "y": 720.0},
                      {"x": 240.0, "y": 260.0},
                      {"x": 240.0, "y": 720.0},
                      {"x": 0.0, "y": 720.0}
                    ]
                  }
                },
                {"uid": 2, "name": "p1_hq", "kind": "spawn", "shape": {"type": "point", "x": 140.0, "y": 140.0}, "props": {"unitType": "commandCenter", "team": 0}},
                {"uid": 3, "name": "p2_hq", "kind": "spawn", "shape": {"type": "point", "x": 840.0, "y": 580.0}, "props": {"unitType": "commandCenter", "team": 1}}
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        Files.writeString(
            mapDir.resolve("map.json"),
            """
            {
              "formatVersion": 1,
              "id": "n_corridor_fog",
              "title": "N-Corridor",
              "dependencies": [],
              "defaultWorld": "main",
              "tilesets": [
                {"firstGid": 1, "name": "terrain", "image": "assets/terrain.png", "tileWidth": 20, "tileHeight": 20, "columns": 4, "tileCount": 4}
              ],
              "worlds": [
                {
                  "id": "main",
                  "width": $w,
                  "height": $h,
                  "tileSize": 20,
                  "tilesFile": "worlds/main/tiles.bin",
                  "objectsFile": "worlds/main/objects.json",
                  "initialZones": ["n_zone"],
                  "wakeOnEnter": false
                }
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        return mapDir
    }

    private fun buildTwoStageUnlockMapPackage(root: Path): Path {
        val mapDir = root.resolve("two_stage_unlock.map")
        Files.createDirectories(mapDir.resolve("assets"))
        Files.createDirectories(mapDir.resolve("worlds/main"))
        writeTerrainTileset(mapDir.resolve("assets/terrain.png"))

        val w = 50
        val h = 30
        val gids = IntArray(w * h) { idx ->
            val col = idx % w
            val row = idx / w
            1 + ((col / 3 + row / 3) % 4)
        }
        Files.write(
            mapDir.resolve("worlds/main/tiles.bin"),
            TilesBinCodec.encode(w, h, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, gids)), ShortArray(w * h)),
        )
        Files.writeString(
            mapDir.resolve("worlds/main/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "zone_west", "kind": "region", "shape": {"type": "rect", "x": 0.0, "y": 0.0, "width": 500.0, "height": 600.0}},
                {"uid": 2, "name": "zone_east", "kind": "region", "shape": {"type": "rect", "x": 500.0, "y": 0.0, "width": 500.0, "height": 600.0}},
                {"uid": 3, "name": "p1_hq", "kind": "spawn", "shape": {"type": "point", "x": 200.0, "y": 300.0}, "props": {"unitType": "commandCenter", "team": 0}},
                {"uid": 4, "name": "p2_hq", "kind": "spawn", "shape": {"type": "point", "x": 760.0, "y": 300.0}, "props": {"unitType": "commandCenter", "team": 1}},
                {"uid": 5, "name": "p2_tank_1", "kind": "spawn", "shape": {"type": "point", "x": 620.0, "y": 240.0}, "props": {"unitType": "c_tank", "team": 1}},
                {"uid": 6, "name": "p2_tank_2", "kind": "spawn", "shape": {"type": "point", "x": 620.0, "y": 360.0}, "props": {"unitType": "c_tank", "team": 1}}
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        Files.writeString(
            mapDir.resolve("map.json"),
            """
            {
              "formatVersion": 1,
              "id": "two_stage_unlock",
              "title": "Two Stage Unlock",
              "dependencies": [],
              "defaultWorld": "main",
              "tilesets": [
                {"firstGid": 1, "name": "terrain", "image": "assets/terrain.png", "tileWidth": 20, "tileHeight": 20, "columns": 4, "tileCount": 4}
              ],
              "worlds": [
                {
                  "id": "main",
                  "width": $w,
                  "height": $h,
                  "tileSize": 20,
                  "tilesFile": "worlds/main/tiles.bin",
                  "objectsFile": "worlds/main/objects.json",
                  "initialZones": ["zone_west"],
                  "wakeOnEnter": false,
                  "rulesOverride": {"fog": "none"}
                }
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        return mapDir
    }

    @Suppress("UNCHECKED_CAST")
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val uiButtons = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(uiButtons[actionId], "Missing '$actionId' in uiButtons: ${uiButtons.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }

    @Test
    fun realGlNShapeSteelHatchVsFogAndTwoStageZoneUnlockCapture() {
        val captureDir = (System.getProperty("eng.p039.005.capture.dir") ?: System.getenv("ENG_P039_005_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        val winW = 1280
        val winH = 720

        ResourceImagePackApplicationFixture().use { fixture ->
            val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                .map { it.toAbsolutePath().normalize() }
                .first { Files.isRegularFile(it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json")) }
            val reforgeCoreRoot = repoRoot.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
            val originalEnv = System.getenv("RWRE_IMPORT_ORIGINAL")?.takeIf { it.isNotBlank() }
            val hasOriginal = originalEnv != null && (
                Files.isRegularFile(Path.of(originalEnv).resolve("game-lib.jar")) ||
                    Files.isDirectory(Path.of(originalEnv).resolve("assets"))
                )

            val options = WindowsLaunchOptions.parse(
                if (hasOriginal) arrayOf("--original-assets", originalEnv) else emptyArray(),
                repoRoot,
            )
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
            val visualSummary = if (hasOriginal) {
                val prep = backend.prepare(backend.initialSelection)
                "ORIGINAL(${prep.profileId}, identity=${prep.identity})"
            } else "PUBLIC_BUILTIN"

            val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings.json"))
            settingsStore.update {
                it.copy(
                    language = UiLanguage.ZH,
                    themeId = BuiltInUiThemeId.DARK,
                    enabledResourcePacks = if (hasOriginal) {
                        listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                    } else listOf(UserSettings.BASE_RESOURCE_PACK_ID),
                )
            }
            val noopSoundFactory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }

            val nMapDir = buildNShapeMapPackage(fixture.root)
            val twoStageDir = buildTwoStageUnlockMapPackage(fixture.root)
            val manifestLines = mutableListOf<String>()

            // Run 1: Concave N-shaped map under fog of war (lit corridor + dark fog + steel-hatched cutouts)
            runGlSession(
                title = "ENG-P039-005 N-Shape Steel Hatch vs Fog",
                winW = winW,
                winH = winH,
                reforgeCoreRoot = reforgeCoreRoot,
                mapPath = nMapDir,
                backend = backend,
                noopSoundFactory = noopSoundFactory,
                settingsStore = settingsStore,
                fogSelection = null,
            ) { bootstrap, phase, setPhase ->
                val st = bootstrap.automationStatus()
                val session = bootstrap.activeMatchSession
                when (phase) {
                    0 -> if (session != null && session.isOpen && st["loading"] != true) {
                        val pz = assertNotNull(session.observation.playableZone, "N-shape map must expose PlayableZoneObservation")
                        assertFalse(pz.isFullOpen)
                        session.submitSandboxCommand("/spawn c_tank 180 220 p1")
                        session.submitSandboxCommand("/spawn c_helicopter 360 320 p1")
                        session.tick()
                        session.tick()
                        // Pan slightly right-down toward the concave notch so lit terrain, black fog, and steel hatch all show clearly.
                        repeat(6) {
                            Gdx.input.inputProcessor.scrolled(0f, 1.5f)
                        }
                        setPhase(1)
                    }
                    1 -> {
                        captureDir?.let { dir ->
                            saveFramebufferPng(dir.resolve("01-n-shape-steel-hatch-vs-fog.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            manifestLines += "01-n-shape-steel-hatch-vs-fog.png | N-corridor with MEMORY fog + constructivist dark-steel diagonal hatch cutouts | visual=$visualSummary | gl=${Gdx.gl.glGetString(GL20.GL_RENDERER)}"
                        }
                        setPhase(99)
                    }
                }
            }

            // Run 2: Two-stage unlock map in NO_FOG mode (Before & After `/zone unlock @zone_east`)
            runGlSession(
                title = "ENG-P039-005 Two-Stage Zone Unlock",
                winW = winW,
                winH = winH,
                reforgeCoreRoot = reforgeCoreRoot,
                mapPath = twoStageDir,
                backend = backend,
                noopSoundFactory = noopSoundFactory,
                settingsStore = settingsStore,
                fogSelection = "NO_FOG",
            ) { bootstrap, phase, setPhase ->
                val st = bootstrap.automationStatus()
                val session = bootstrap.activeMatchSession
                when (phase) {
                    0 -> if (session != null && session.isOpen && st["loading"] != true) {
                        val pzBefore = assertNotNull(session.observation.playableZone, "Two-stage map must start with partial PlayableZoneObservation")
                        assertFalse(pzBefore.isFullOpen)
                        assertEquals(null, session.observation.vision, "Run 2 must run in true NO_FOG mode to prove zero-spoiler dormancy")
                        assertTrue(
                            session.observation.units.none { it.ownerPlayerId == "p2" },
                            "Before /zone unlock, dormant enemy units in zone_east must be 100% hidden even with fog OFF",
                        )
                        session.submitSandboxCommand("/spawn c_tank 420 250 p1")
                        session.submitSandboxCommand("/spawn c_tank 420 350 p1")
                        session.tick()
                        session.tick()
                        // Zoom out slightly and pan right toward the west/east locked border so both sides are in frame.
                        repeat(5) {
                            Gdx.input.inputProcessor.scrolled(0f, 1.5f)
                        }
                        setPhase(1)
                    }
                    1 -> {
                        if (session != null && session.isOpen) {
                            assertTrue(session.observation.units.none { it.ownerPlayerId == "p2" })
                            captureDir?.let { dir ->
                                saveFramebufferPng(dir.resolve("02-two-stage-before-unlock-no-spoiler.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                manifestLines += "02-two-stage-before-unlock-no-spoiler.png | NO_FOG before /zone unlock @zone_east: zero enemy spoiler, steel hatch covers east, minimap fitted to west AABB | visual=$visualSummary"
                            }
                            session.submitSandboxCommand("/zone unlock @zone_east")
                            session.tick()
                            session.tick()
                            setPhase(2)
                        }
                    }
                    2 -> {
                        if (session != null && session.isOpen) {
                            val pzAfter = assertNotNull(session.observation.playableZone)
                            assertTrue(pzAfter.isFullOpen, "After /zone unlock @zone_east, entire map must be open")
                            assertTrue(
                                session.observation.units.any { it.ownerPlayerId == "p2" },
                                "After /zone unlock @zone_east, enemy HQ and defense tanks must immediately appear",
                            )
                            captureDir?.let { dir ->
                                saveFramebufferPng(dir.resolve("03-two-stage-after-unlock-expanded.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                manifestLines += "03-two-stage-after-unlock-expanded.png | after /zone unlock @zone_east: steel hatch cleared, enemy garrison awake, zero camera jump, minimap widened to full aspect | visual=$visualSummary"
                                Files.writeString(dir.resolve("capture-manifest.txt"), manifestLines.joinToString("\n") + "\n", StandardCharsets.UTF_8)
                            }
                            setPhase(99)
                        }
                    }
                }
            }
        }
    }

    private fun runGlSession(
        title: String,
        winW: Int,
        winH: Int,
        reforgeCoreRoot: Path,
        mapPath: Path,
        backend: PcVisualAssetSettings,
        noopSoundFactory: PlaybackSoundFactory,
        settingsStore: UserSettingsStore,
        fogSelection: String?,
        onStep: (BootstrapScreen, Int, (Int) -> Unit) -> Unit,
    ) {
        val bootstrap = BootstrapScreen(
            initialRoot = reforgeCoreRoot,
            evidence = ClientEvidence.NONE,
            touchControls = false,
            visualSettings = backend,
            soundFactory = noopSoundFactory,
            development = true,
            initialContent = true,
            openSetup = true,
            initialSkirmishMap = mapPath,
            userSettingsStore = settingsStore,
        )
        val failure = AtomicReference<Throwable?>(null)
        val savedLang = UiStrings.currentLanguage
        val config = Lwjgl3ApplicationConfiguration().apply {
            setTitle(title)
            setWindowedMode(winW, winH)
            setInitialVisible(false)
            setResizable(false)
            disableAudio(true)
            useVsync(false)
            setForegroundFPS(60)
        }
        try {
            Lwjgl3Application(
                object : ApplicationAdapter() {
                    private var launched = false
                    private var fogSelected = fogSelection == null
                    private var phase = 0
                    private var wait = 0
                    private val deadline = System.nanoTime() + 90_000_000_000L

                    override fun create() {
                        try {
                            bootstrap.create()
                            bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                            bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                            bootstrap.resize(Gdx.graphics.width, Gdx.graphics.height)
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun render() {
                        try {
                            bootstrap.render()
                            check(System.nanoTime() < deadline) { "Timeout at phase $phase (launched=$launched)" }
                            if (!launched) {
                                val st = bootstrap.automationStatus()
                                if (st["visualBusy"] != true && st["canStart"] == true) {
                                    if (!fogSelected && fogSelection == "NO_FOG") {
                                        @Suppress("UNCHECKED_CAST")
                                        val btns = st["uiButtons"] as? Map<String, Map<String, Any?>>
                                        val fogCtrl = btns?.get("match-vision-mode")
                                        if (fogCtrl != null) {
                                            // SegmentedControl index 0 is SkirmishFogMode.NONE (leftmost segment).
                                            val x = (fogCtrl.getValue("x") as Number).toDouble()
                                            val w = (fogCtrl["width"] as? Number)?.toDouble() ?: 200.0
                                            val sy = (fogCtrl.getValue("y") as Number).toInt()
                                            val sx = (x - w * 0.38).toInt().coerceAtLeast(1)
                                            Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
                                            Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
                                        }
                                        fogSelected = true
                                        return
                                    }
                                    clickUiButton(bootstrap, "start-match")
                                    launched = true
                                    wait = 0
                                }
                                return
                            }
                            if (++wait < 8) return
                            wait = 0
                            onStep(bootstrap, phase) { next -> phase = next }
                            if (phase >= 99) {
                                Gdx.app.exit()
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        bootstrap.dispose()
                    }
                },
                config,
            )
        } finally {
            UiStrings.currentLanguage = savedLang
        }
        failure.get()?.let { throw AssertionError("GL session '$title' failed", it) }
    }
}

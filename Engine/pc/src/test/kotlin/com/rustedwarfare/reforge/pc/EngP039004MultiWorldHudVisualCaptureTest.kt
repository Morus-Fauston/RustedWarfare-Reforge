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
import com.rustedwarfare.reforge.client.session.*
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
 * Real-OpenGL visual verification & raw PNG capture for `ENG-P039-004`:
 * 1. `01-single-world-zero-ui-baseline.png`: single-world match verifying zero multi-world switch bar.
 * 2. `02-multi-world-alpha-standard.png`: two-world `.map` match focused on `alpha` (`40×30`), showing top
 *    sub-world switch bar with presence indicators and bottom-left `1..0` control group bar (amber off-world pip).
 * 3. `03-multi-world-beta-switched.png`: after clicking `subworld:beta` tab (`64×36`), verifying terrain, entities,
 *    and minimap aspect ratio switch cleanly with zero FBOs.
 * 4. `04-multi-world-safe-insets-notch.png`: simulated asymmetric notch `DisplaySafeInsets`, verifying clean safe-area
 *    avoidance with zero overlap or clipping.
 * 5. `05-multi-world-group-chase-after-tp.png`: after `/tp` transfers Group 1's tank to `beta` (zero hijack) and
 *    re-pressing `1` chases `activeWorldId` into `beta` and centers camera on the transferred tank.
 */
@Tag("gl-visual")
class EngP039004MultiWorldHudVisualCaptureTest {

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

    private fun writeTilesetPng(path: Path, tileA: AwtColor, tileB: AwtColor, tileC: AwtColor, tileD: AwtColor) {
        Files.createDirectories(path.parent)
        val img = BufferedImage(80, 20, BufferedImage.TYPE_INT_ARGB)
        val colors = arrayOf(tileA, tileB, tileC, tileD)
        for (i in 0 until 4) {
            val c = colors[i]
            val border = AwtColor((c.red * 0.85).toInt(), (c.green * 0.85).toInt(), (c.blue * 0.85).toInt(), 255)
            for (y in 0 until 20) {
                for (x in 0 until 20) {
                    val col = if (x == 0 || y == 0) border else c
                    img.setRGB(i * 20 + x, y, col.rgb)
                }
            }
        }
        ImageIO.write(img, "png", path.toFile())
    }

    private fun buildDualWorldMapPackage(root: Path): Path {
        val mapDir = root.resolve("dual_front.map")
        Files.createDirectories(mapDir.resolve("assets"))
        Files.createDirectories(mapDir.resolve("worlds/alpha"))
        Files.createDirectories(mapDir.resolve("worlds/beta"))

        // World Alpha (40x30): lush temperate forest/grass tileset
        writeTilesetPng(
            mapDir.resolve("assets/alpha_tiles.png"),
            AwtColor(72, 108, 62),
            AwtColor(84, 120, 70),
            AwtColor(62, 95, 56),
            AwtColor(96, 126, 78),
        )
        // World Beta (64x36): arid ochre/desert canyon tileset (visually unmistakable from Alpha!)
        writeTilesetPng(
            mapDir.resolve("assets/beta_tiles.png"),
            AwtColor(156, 124, 78),
            AwtColor(172, 138, 88),
            AwtColor(138, 108, 68),
            AwtColor(186, 152, 98),
        )

        val alphaW = 40
        val alphaH = 30
        val alphaGround = IntArray(alphaW * alphaH) { idx ->
            val col = idx % alphaW
            val row = idx / alphaW
            1 + ((col / 3 + row / 3) % 4)
        }
        Files.write(
            mapDir.resolve("worlds/alpha/tiles.bin"),
            TilesBinCodec.encode(
                alphaW,
                alphaH,
                listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, alphaGround)),
                ShortArray(alphaW * alphaH),
            ),
        )
        Files.writeString(
            mapDir.resolve("worlds/alpha/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "p1_start", "kind": "spawn", "shape": {"type": "point", "x": 180.0, "y": 180.0}, "props": {"unitType": "commandCenter", "team": 0}},
                {"uid": 2, "name": "p2_start", "kind": "spawn", "shape": {"type": "point", "x": 620.0, "y": 420.0}, "props": {"unitType": "commandCenter", "team": 1}},
                {"uid": 3, "name": "alpha_gate", "kind": "region", "shape": {"type": "rect", "x": 380.0, "y": 240.0, "width": 60.0, "height": 80.0}}
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val betaW = 64
        val betaH = 36
        val betaGround = IntArray(betaW * betaH) { idx ->
            val col = idx % betaW
            val row = idx / betaW
            5 + ((col / 4 + row / 2) % 4)
        }
        Files.write(
            mapDir.resolve("worlds/beta/tiles.bin"),
            TilesBinCodec.encode(
                betaW,
                betaH,
                listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, betaGround)),
                ShortArray(betaW * betaH),
            ),
        )
        Files.writeString(
            mapDir.resolve("worlds/beta/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 10, "name": "beta_gate", "kind": "region", "shape": {"type": "rect", "x": 300.0, "y": 280.0, "width": 60.0, "height": 80.0}}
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
              "id": "dual_front",
              "title": "Dual Front",
              "dependencies": [],
              "defaultWorld": "alpha",
              "tilesets": [
                {"firstGid": 1, "name": "alpha_tiles", "image": "assets/alpha_tiles.png", "tileWidth": 20, "tileHeight": 20, "columns": 4, "tileCount": 4},
                {"firstGid": 5, "name": "beta_tiles", "image": "assets/beta_tiles.png", "tileWidth": 20, "tileHeight": 20, "columns": 4, "tileCount": 4}
              ],
              "worlds": [
                {
                  "id": "alpha",
                  "width": $alphaW,
                  "height": $alphaH,
                  "tileSize": 20,
                  "tilesFile": "worlds/alpha/tiles.bin",
                  "objectsFile": "worlds/alpha/objects.json",
                  "wakeOnEnter": false,
                  "rulesOverride": {"title": "Alpha 主战区"}
                },
                {
                  "id": "beta",
                  "width": $betaW,
                  "height": $betaH,
                  "tileSize": 20,
                  "tilesFile": "worlds/beta/tiles.bin",
                  "objectsFile": "worlds/beta/objects.json",
                  "wakeOnEnter": true,
                  "rulesOverride": {"title": "Beta 侧翼区"}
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
    fun realGlSingleWorldZeroUiAndMultiWorldSwitchNotchAndGroupChaseCapture() {
        val captureDir = (System.getProperty("eng.p039.004.capture.dir") ?: System.getenv("ENG_P039_004_CAPTURE_DIR"))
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

            val singleMap = TilesetAtlasResolver.builtInSkirmishMaps().first().path
            val dualWorldMap = buildDualWorldMapPackage(fixture.root)
            val manifestLines = mutableListOf<String>()

            // Run 1: Single-world zero-UI baseline
            runGlSession(
                title = "ENG-P039-004 Single-World Baseline",
                winW = winW,
                winH = winH,
                reforgeCoreRoot = reforgeCoreRoot,
                mapPath = singleMap,
                backend = backend,
                noopSoundFactory = noopSoundFactory,
                settingsStore = settingsStore,
            ) { bootstrap, phase, setPhase ->
                when (phase) {
                    0 -> {
                        val st = bootstrap.automationStatus()
                        val session = bootstrap.activeMatchSession
                        if (session != null && session.isOpen && st["loading"] != true) {
                            assertFalse(session.isMultiWorld)
                            @Suppress("UNCHECKED_CAST")
                            val btns = st["uiButtons"] as Map<String, *>
                            assertTrue(btns.keys.none { it.startsWith("subworld:") }, "Single-world HUD must expose ZERO subworld buttons: ${btns.keys}")
                            captureDir?.let { dir ->
                                saveFramebufferPng(dir.resolve("01-single-world-zero-ui-baseline.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                manifestLines += "01-single-world-zero-ui-baseline.png | single-world baseline | visual=$visualSummary | gl=${Gdx.gl.glGetString(GL20.GL_RENDERER)}"
                            }
                            setPhase(99)
                        }
                    }
                }
            }

            // Run 2: Multi-world HUD switch bar + notch safe insets + /tp anti-hijack + cross-world group chase
            runGlSession(
                title = "ENG-P039-004 Multi-World Visual Verification",
                winW = winW,
                winH = winH,
                reforgeCoreRoot = reforgeCoreRoot,
                mapPath = dualWorldMap,
                backend = backend,
                noopSoundFactory = noopSoundFactory,
                settingsStore = settingsStore,
            ) { bootstrap, phase, setPhase ->
                val st = bootstrap.automationStatus()
                val session = bootstrap.activeMatchSession
                when (phase) {
                    0 -> {
                        if (session != null && session.isOpen && st["loading"] != true) {
                            assertTrue(session.isMultiWorld, "Dual-world .map package must launch as multi-world session")
                            assertEquals("alpha", session.activeWorldId)
                            // Spawn two tanks in Alpha and bind Group 1 & Group 2
                            session.submitSandboxCommand("/spawn c_tank 260 220 p1")
                            session.submitSandboxCommand("/spawn c_tank 320 220 p1")
                            session.tick()
                            setPhase(1)
                        }
                    }
                    1 -> {
                        if (session != null && session.isOpen) {
                            val tanks = session.observation.units.filter { it.alive && it.ownerPlayerId == session.localPlayerId && it.typeId == "c_tank" }
                            if (tanks.size >= 2) {
                                val t1 = tanks[0]
                                val t2 = tanks[1]
                                session.select(t1.position)
                                session.selectionController.saveGroup(1)
                                session.select(t2.position)
                                session.selectionController.saveGroup(2)
                                // Teleport t2 to Beta so Group 2 becomes an off-world group while player stays in Alpha!
                                session.submitSandboxCommand("/tp ${t2.unitId} beta 520 340")
                                session.tick()
                                session.tick()
                                setPhase(2)
                            }
                        }
                    }
                    2 -> {
                        if (session != null && session.isOpen) {
                            val tanksInAlpha = session.observation.units.count { it.alive && it.ownerPlayerId == session.localPlayerId && it.typeId == "c_tank" }
                            if (tanksInAlpha == 1 && session.groupCount(2) == 1) {
                                assertEquals("alpha", session.activeWorldId, "/tp must never hijack activeWorldId")
                                val t1 = session.observation.units.first { it.alive && it.ownerPlayerId == session.localPlayerId && it.typeId == "c_tank" }
                                session.select(t1.position)
                                setPhase(3)
                            }
                        }
                    }
                    3 -> {
                        captureDir?.let { dir ->
                            saveFramebufferPng(dir.resolve("02-multi-world-alpha-standard.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            manifestLines += "02-multi-world-alpha-standard.png | alpha 40x30 + top switch bar + off-world pip on group 2 | visual=$visualSummary"
                        }
                        clickUiButton(bootstrap, "subworld:beta")
                        setPhase(4)
                    }
                    4 -> {
                        if (session != null && session.activeWorldId == "beta") {
                            captureDir?.let { dir ->
                                saveFramebufferPng(dir.resolve("03-multi-world-beta-switched.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                manifestLines += "03-multi-world-beta-switched.png | beta 64x36 after tab click + minimap aspect switch | visual=$visualSummary"
                            }
                            bootstrap.setRawDisplayInsetsPx(RawDisplayInsetsPx(96, 48, 24, 36, 40, 24, 24, 24))
                            setPhase(5)
                        }
                    }
                    5 -> {
                        captureDir?.let { dir ->
                            saveFramebufferPng(dir.resolve("04-multi-world-safe-insets-notch.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            manifestLines += "04-multi-world-safe-insets-notch.png | beta with asymmetric notch DisplaySafeInsets (L=96 R=48 T=24 B=36)"
                        }
                        bootstrap.setRawDisplayInsetsPx(RawDisplayInsetsPx.ZERO)
                        clickUiButton(bootstrap, "subworld:alpha")
                        setPhase(6)
                    }
                    6 -> {
                        if (session != null && session.activeWorldId == "alpha") {
                            // Recall off-world Group 2 -> chases back to Beta and focuses transferred tank!
                            Gdx.input.inputProcessor.keyDown(Input.Keys.NUM_2)
                            Gdx.input.inputProcessor.keyUp(Input.Keys.NUM_2)
                            assertEquals("beta", session.activeWorldId)
                            assertFalse(session.selectedIds.isEmpty())
                            setPhase(7)
                        }
                    }
                    7 -> {
                        captureDir?.let { dir ->
                            saveFramebufferPng(dir.resolve("05-multi-world-group-chase-after-tp.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            manifestLines += "05-multi-world-group-chase-after-tp.png | after recalling off-world Group 2 -> chased to beta & centered"
                            Files.writeString(dir.resolve("capture-manifest.txt"), manifestLines.joinToString("\n") + "\n", StandardCharsets.UTF_8)
                        }
                        setPhase(99)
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

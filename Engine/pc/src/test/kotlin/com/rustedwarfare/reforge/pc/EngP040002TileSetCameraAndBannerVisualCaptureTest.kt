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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real-OpenGL visual verification & raw PNG capture for `ENG-P040-002`:
 * 1. `01-bridge-before-tile-set.png`: Intact stone/timber bridge across river with tank crossing + synced minimap.
 * 2. `02-bridge-after-tile-set-destroy.png`: Immediately after `/tile set @bridge_span ground=terrain:1 items=clear on_conflict=destroy`
 *    — bridge demolished into river water, tank destroyed on bridge, ONLY the touched `32x32` chunk rebuilt locally,
 *    base static `SpriteCache` build count stays 1, and minimap repainted.
 * 3. `03-camera-3d-subworld-zoom.png`: Cross-sub-world 3D `/camera activate @bunker:cam_overview` smoothly switching to
 *    `bunker` sub-world with zoomed-in framing and multi-world switch bar reflecting `bunker`.
 * 4. `04-tactical-banner-and-objectives.png`: `/msg all "..." channel=banner duration=5s` + `/objective set ...`
 *    rendered cleanly below top multi-world bar with zero FBO and zero HUD overlap.
 */
@Tag("gl-visual")
class EngP040002TileSetCameraAndBannerVisualCaptureTest {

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

    private fun writeBridgeTileset(path: Path) {
        Files.createDirectories(path.parent)
        // 4 tiles in 1 row (80x20):
        // local 0 (gid 1): lush grass land
        // local 1 (gid 2): deep river water with subtle wave lines
        // local 2 (gid 3): dark rocky cliff
        // local 3 (gid 4): steel/timber bridge deck (waterBridge on Items layer)
        val img = BufferedImage(80, 20, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 20) {
            for (x in 0 until 20) {
                // 0: Grass
                val grass = if ((x + y) % 5 == 0) AwtColor(84, 122, 68) else AwtColor(74, 110, 62)
                img.setRGB(x, y, if (x == 0 || y == 0) AwtColor(62, 94, 52).rgb else grass.rgb)
                // 1: River Water
                val wave = if (y % 6 == 2 && (x in 4..12)) AwtColor(72, 138, 184) else AwtColor(32, 82, 132)
                img.setRGB(20 + x, y, wave.rgb)
                // 2: Cliff
                val cliff = if ((x + y) % 4 == 0) AwtColor(96, 92, 86) else AwtColor(72, 68, 64)
                img.setRGB(40 + x, y, cliff.rgb)
                // 3: Bridge deck (transparent edge rails, warm timber/steel planks)
                val bridge = when {
                    y == 1 || y == 18 -> AwtColor(196, 152, 72)
                    x % 4 == 0 -> AwtColor(112, 88, 62)
                    else -> AwtColor(152, 124, 92)
                }
                img.setRGB(60 + x, y, bridge.rgb)
            }
        }
        ImageIO.write(img, "png", path.toFile())
    }

    private fun buildBridgeAndBunkerMapPackage(root: Path): Path {
        val mapDir = root.resolve("bridge_and_bunker.map")
        Files.createDirectories(mapDir.resolve("assets"))
        Files.createDirectories(mapDir.resolve("worlds/main"))
        Files.createDirectories(mapDir.resolve("worlds/bunker"))
        writeBridgeTileset(mapDir.resolve("assets/terrain.png"))

        // Main world: 48x30 tiles (2x1 32x32 chunks -> river & bridge sit squarely in chunk (0,0), east base in chunk (1,0))
        val mw = 48
        val mh = 30
        val mainGround = IntArray(mw * mh) { 1 }
        val mainItems = IntArray(mw * mh) { 0 }
        // Vertical river at cols 18..22 (360..460 px)
        for (r in 0 until mh) {
            for (c in 18..22) {
                mainGround[r * mw + c] = 2 // water
            }
        }
        // Bridge crossing river at cols 18..22, rows 13..16 (y=260..340)
        for (r in 13..16) {
            for (c in 18..22) {
                mainItems[r * mw + c] = 4 // bridge deck
            }
        }
        val mainSem = ShortArray(mw * mh) { idx ->
            val g = mainGround[idx]
            val it = mainItems[idx]
            val isWater = g == 2 && it != 4
            TilesBinCodec.packSemantics(
                landBlocked = isWater,
                waterBlocked = g == 1,
                hoverBlocked = false,
                overCliffBlocked = isWater,
                overCliffWaterBlocked = false,
                resourcePool = false,
                buildingBlocked = isWater,
                waterCell = isWater,
                nativeLiquidCell = isWater,
                cliffCell = false,
            )
        }
        Files.write(
            mapDir.resolve("worlds/main/tiles.bin"),
            TilesBinCodec.encode(
                mw,
                mh,
                listOf(
                    MapVisualLayer("Ground", MapVisualLayerKind.GROUND, mainGround),
                    MapVisualLayer("Items", MapVisualLayerKind.ITEMS, mainItems),
                ),
                mainSem,
            ),
        )
        Files.writeString(
            mapDir.resolve("worlds/main/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "bridge_span", "kind": "region", "shape": {"type": "rect", "x": 360.0, "y": 260.0, "width": 100.0, "height": 80.0}},
                {"uid": 2, "name": "p1_hq", "kind": "spawn", "shape": {"type": "point", "x": 200.0, "y": 300.0}, "props": {"unitType": "commandCenter", "team": 0}},
                {"uid": 3, "name": "p2_hq", "kind": "spawn", "shape": {"type": "point", "x": 760.0, "y": 300.0}, "props": {"unitType": "commandCenter", "team": 1}}
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        // Bunker sub-world: 32x24 tiles with rock walls, fortified inner chamber walls & pillars
        // visible right inside the 1.85x zoom viewport centered at (320, 240) (col 16, row 12).
        val bw = 32
        val bh = 24
        val bunkerGround = IntArray(bw * bh) { idx ->
            val c = idx % bw
            val r = idx / bw
            val outerWall = c !in 3..(bw - 4) || r !in 3..(bh - 4)
            val chamberWallX = (c == 11 || c == 20) && r in 8..15 && r !in 11..12
            val chamberWallY = (r == 8 || r == 15) && c in 11..20 && c !in 14..17
            val interiorPillar = (c == 13 && r == 10) || (c == 18 && r == 10) ||
                (c == 13 && r == 13) || (c == 18 && r == 13)
            val coolingTrench = (c in 15..16 && r == 9) || (c in 15..16 && r == 14)
            when {
                outerWall || chamberWallX || chamberWallY || interiorPillar -> 3 // rocky cliff / bunker wall
                coolingTrench -> 2 // interior cooling moat
                else -> 1 // bunker floor
            }
        }
        val bunkerSem = ShortArray(bw * bh) { idx ->
            val g = bunkerGround[idx]
            val blocked = g == 3 || g == 2
            TilesBinCodec.packSemantics(
                landBlocked = blocked,
                waterBlocked = g != 2,
                hoverBlocked = g == 3,
                overCliffBlocked = blocked,
                overCliffWaterBlocked = g == 3,
                resourcePool = false,
                buildingBlocked = blocked,
                waterCell = g == 2,
                nativeLiquidCell = g == 2,
                cliffCell = g == 3,
            )
        }
        Files.write(
            mapDir.resolve("worlds/bunker/tiles.bin"),
            TilesBinCodec.encode(bw, bh, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, bunkerGround)), bunkerSem),
        )
        Files.writeString(
            mapDir.resolve("worlds/bunker/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 10, "name": "cam_overview", "kind": "camera", "shape": {"type": "point", "x": 320.0, "y": 240.0}, "props": {"zoom": 1.85, "transitionTicks": 12}},
                {"uid": 11, "name": "bunker_guard_1", "kind": "spawn", "shape": {"type": "point", "x": 280.0, "y": 240.0}, "props": {"unitType": "c_tank", "team": 0}},
                {"uid": 12, "name": "bunker_guard_2", "kind": "spawn", "shape": {"type": "point", "x": 360.0, "y": 240.0}, "props": {"unitType": "c_tank", "team": 0}}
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
              "id": "bridge_and_bunker",
              "title": "Bridge & Bunker",
              "dependencies": [],
              "defaultWorld": "main",
              "tilesets": [
                {
                  "firstGid": 1,
                  "name": "terrain",
                  "image": "assets/terrain.png",
                  "tileWidth": 20,
                  "tileHeight": 20,
                  "columns": 4,
                  "tileCount": 4
                }
              ],
              "worlds": [
                {
                  "id": "main",
                  "width": $mw,
                  "height": $mh,
                  "tileSize": 20,
                  "tilesFile": "worlds/main/tiles.bin",
                  "objectsFile": "worlds/main/objects.json",
                  "wakeOnEnter": false,
                  "rulesOverride": {"title": "Surface Bridge"}
                },
                {
                  "id": "bunker",
                  "width": $bw,
                  "height": $bh,
                  "tileSize": 20,
                  "tilesFile": "worlds/bunker/tiles.bin",
                  "objectsFile": "worlds/bunker/objects.json",
                  "wakeOnEnter": false,
                  "rulesOverride": {"title": "Bunker Sector"}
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
    fun realGlTileSetBridgeDestruction3DCameraAndTacticalBannerCapture() {
        val captureDir = (System.getProperty("eng.p040.002.capture.dir") ?: System.getenv("ENG_P040_002_CAPTURE_DIR"))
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

            val mapDir = buildBridgeAndBunkerMapPackage(fixture.root)
            val manifestLines = mutableListOf<String>()
            val failure = AtomicReference<Throwable?>(null)

            val bootstrap = BootstrapScreen(
                initialRoot = reforgeCoreRoot,
                evidence = ClientEvidence.NONE,
                touchControls = false,
                visualSettings = backend,
                soundFactory = noopSoundFactory,
                development = true,
                initialContent = true,
                openSetup = true,
                initialSkirmishMap = mapDir,
                userSettingsStore = settingsStore,
            )

            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle("ENG-P040-002 Visual Capture")
                setWindowedMode(winW, winH)
                setInitialVisible(false)
                setResizable(false)
                disableAudio(true)
                useVsync(false)
                setForegroundFPS(60)
            }
            val savedLang = UiStrings.currentLanguage
            try {
                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        private var launchStep = 0
                        private var phase = 0
                        private var wait = 0
                        private val deadline = System.nanoTime() + 45_000_000_000L

                        override fun create() {
                            try {
                                bootstrap.create()
                                bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                                bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                                bootstrap.resize(Gdx.graphics.width, Gdx.graphics.height)
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t)
                                Gdx.app.exit()
                            }
                        }

                        @Suppress("UNCHECKED_CAST")
                        override fun render() {
                            try {
                                bootstrap.render()
                                val st = bootstrap.automationStatus()
                                check(System.nanoTime() < deadline) {
                                    "Timeout at launchStep=$launchStep phase=$phase hasSession=${st["hasSession"]} loading=${st["loading"]} canStart=${st["canStart"]} error=${st["error"]} btns=${(st["uiButtons"] as? Map<*, *>)?.keys}"
                                }
                                if (launchStep < 5) {
                                    if (st["visualBusy"] == true) return
                                    if (++wait < 3) return
                                    wait = 0
                                    val btns = st["uiButtons"] as? Map<String, Map<String, Any?>> ?: return
                                    when (launchStep) {
                                        0 -> if (st["canStart"] == true && "lobby-more-settings" in btns) {
                                            clickUiButton(bootstrap, "lobby-more-settings")
                                            launchStep = 1
                                        }
                                        1 -> if ("more-settings-dev-mode" in btns) {
                                            val ctrl = btns.getValue("more-settings-dev-mode")
                                            val cx = (ctrl.getValue("x") as Number).toDouble()
                                            val cw = (ctrl["width"] as? Number)?.toDouble() ?: 160.0
                                            val sy = (ctrl.getValue("y") as Number).toInt()
                                            val rightX = (cx + cw * 0.25).toInt()
                                            Gdx.input.inputProcessor.touchDown(rightX, sy, 0, Input.Buttons.LEFT)
                                            Gdx.input.inputProcessor.touchUp(rightX, sy, 0, Input.Buttons.LEFT)
                                            launchStep = 2
                                        }
                                        2 -> if ("more-settings-confirm" in btns) {
                                            clickUiButton(bootstrap, "more-settings-confirm")
                                            launchStep = 3
                                        }
                                        3 -> if ("more-settings-confirm" !in btns && "match-vision-mode" in btns) {
                                            val fogCtrl = btns.getValue("match-vision-mode")
                                            val x = (fogCtrl.getValue("x") as Number).toDouble()
                                            val w = (fogCtrl["width"] as? Number)?.toDouble() ?: 200.0
                                            val sy = (fogCtrl.getValue("y") as Number).toInt()
                                            val sx = (x - w * 0.38).toInt().coerceAtLeast(1)
                                            Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
                                            Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
                                            launchStep = 4
                                        }
                                        4 -> if ("more-settings-confirm" !in btns && st["canStart"] == true && "start-match" in btns) {
                                            clickUiButton(bootstrap, "start-match")
                                            launchStep = 5
                                            wait = 0
                                        }
                                    }
                                    return
                                }

                                if (++wait < 10) return
                                wait = 0
                                val session = bootstrap.activeMatchSession ?: return
                                if (!session.isOpen || st["loading"] == true) return
                                val gfx = bootstrap.inGameScreen.graphics ?: return
                                val cam = st["camera"] as? Map<String, Any?>
                                when (phase) {
                                    0 -> {
                                        assertTrue(session.canDeploy, "Per-match developer mode must unlock / console")
                                        session.submitSandboxCommand("/camera locate main 410 300 zoom=1.4")
                                        session.submitSandboxCommand("/spawn c_tank 410 300 p1")
                                        session.submitSandboxCommand("/spawn c_tank 330 280 p1")
                                        // Deploy live garrison units inside the fortified bunker chamber for 03-camera-3d-subworld-zoom
                                        session.submitSandboxCommand("/spawn c_tank bunker 290 240 p1")
                                        session.submitSandboxCommand("/spawn c_tank bunker 350 240 p1")
                                        session.submitSandboxCommand("/spawn builder bunker 320 220 p1")
                                        session.tick()
                                        session.tick()
                                        phase = 1
                                    }
                                    1 -> {
                                        assertEquals(1, gfx.terrainSpriteCacheBuildCount, "Initial full static cache build must be 1")
                                        assertEquals(0, gfx.dirtyTerrainChunkRebuildCount)
                                        captureDir?.let { dir ->
                                            saveFramebufferPng(dir.resolve("01-bridge-before-tile-set.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                            manifestLines += "01-bridge-before-tile-set.png | Intact bridge over river with tank crossing | visual=$visualSummary | gl=${Gdx.gl.glGetString(GL20.GL_RENDERER)}"
                                        }
                                        session.submitSandboxCommand("/tile set @bridge_span ground=terrain:1 items=clear semantics=water on_conflict=destroy")
                                        session.tick()
                                        session.tick()
                                        phase = 2
                                    }
                                    2 -> {
                                        assertEquals(1, gfx.terrainSpriteCacheBuildCount, "Full static cache MUST NOT rebuild on tile set")
                                        assertEquals(1, gfx.dirtyTerrainChunkRebuildCount, "ONLY the single touched 32x32 chunk (0,0) must rebuild")
                                        assertEquals(setOf(0 to 0), gfx.lastRebuiltTerrainChunks)
                                        captureDir?.let { dir ->
                                            saveFramebufferPng(dir.resolve("02-bridge-after-tile-set-destroy.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                            manifestLines += "02-bridge-after-tile-set-destroy.png | After tile set destroy: bridge demolished into river water, dirtyChunkRebuilds=1 (chunk 0,0 only), minimap synced | visual=$visualSummary"
                                        }
                                        session.submitSandboxCommand("""/msg all "BRIDGE DESTROYED — SECURE BUNKER SECTOR" channel=banner duration=6s""")
                                        session.submitSandboxCommand("""/objective set obj_bridge completed "Destroy Surface River Bridge"""")
                                        session.submitSandboxCommand("""/objective set obj_bunker active "Inspect Bunker Garrison"""")
                                        session.tick()
                                        phase = 3
                                    }
                                    3 -> {
                                        // Wait one more 10-frame interval so banner fade-in reaches full alpha cleanly
                                        phase = 4
                                    }
                                    4 -> {
                                        captureDir?.let { dir ->
                                            saveFramebufferPng(dir.resolve("04-tactical-banner-and-objectives.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                            manifestLines += "04-tactical-banner-and-objectives.png | Constructivist top-center banner below multi-world bar + top-left objectives, zero FBO | visual=$visualSummary"
                                        }
                                        // Sequential 2-chunk dirty-rebuild non-regression: edit a cell in chunk (1,0)
                                        // and assert ONLY chunk (1,0) rebuilds (chunk (0,0) MUST NOT rebuild again).
                                        session.submitSandboxCommand("/tile set main:34 14 ground=terrain:1 semantics=water")
                                        session.tick()
                                        phase = 5
                                    }
                                    5 -> {
                                        assertEquals(1, gfx.terrainSpriteCacheBuildCount, "Full static cache MUST remain 1")
                                        assertEquals(2, gfx.dirtyTerrainChunkRebuildCount, "Second tile set in chunk (1,0) must only add 1 dirty rebuild")
                                        assertEquals(setOf(1 to 0), gfx.lastRebuiltTerrainChunks, "Previous chunk (0,0) must NOT be rebuilt again")
                                        session.submitSandboxCommand("/camera activate @bunker:cam_overview")
                                        session.tick()
                                        phase = 6
                                    }
                                    6 -> {
                                        // Advance frame-by-frame so live 3D camera smoothstep interpolation completes naturally
                                        repeat(14) {
                                            session.tick()
                                            bootstrap.inGameScreen.syncRuntimeScriptedCamera()
                                        }
                                        phase = 7
                                    }
                                    7 -> {
                                        assertEquals("bunker", session.activeWorldId, "3D camera activate must switch to bunker sub-world")
                                        val bunkerAlive = session.observation.units.count { it.alive && it.ownerPlayerId == session.localPlayerId }
                                        assertTrue(bunkerAlive >= 3, "Bunker garrison units must be live and rendered in bunker sub-world, got $bunkerAlive")
                                        val zoomNow = (cam?.get("zoom") as? Number)?.toDouble() ?: 0.0
                                        assertTrue(zoomNow >= 1.7, "3D camera activate must interpolate zoom to ~1.85, got $zoomNow")
                                        captureDir?.let { dir ->
                                            saveFramebufferPng(dir.resolve("03-camera-3d-subworld-zoom.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                            manifestLines += "03-camera-3d-subworld-zoom.png | Cross-sub-world 3D camera activate @bunker:cam_overview (world=bunker, zoom=$zoomNow, bunkerUnits=$bunkerAlive) | visual=$visualSummary"
                                            Files.writeString(dir.resolve("capture-manifest.txt"), manifestLines.joinToString("\n") + "\n", StandardCharsets.UTF_8)
                                        }
                                        phase = 99
                                        Gdx.app.exit()
                                    }
                                }
                            } catch (t: Throwable) {
                                failure.compareAndSet(null, t)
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
            failure.get()?.let { throw AssertionError("ENG-P040-002 GL visual capture failed", it) }
        }
    }
}

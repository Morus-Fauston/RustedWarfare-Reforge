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
import com.rustedwarfare.reforge.client.audio.ClientUiSoundCue
import com.rustedwarfare.reforge.client.audio.PlaybackSound
import com.rustedwarfare.reforge.client.audio.PlaybackSoundFactory
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.core.content.MapVisualLayer
import com.rustedwarfare.reforge.core.content.MapVisualLayerKind
import com.rustedwarfare.reforge.core.content.TilesBinCodec
import com.rustedwarfare.reforge.core.sim.text.RichTextParser
import com.rustedwarfare.reforge.core.sim.text.RichTextParseResult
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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertSame

/**
 * Real-OpenGL visual verification & raw PNG capture for `ENG-P040-003`:
 * 1. `01-world-text-fog-and-zoom-normal.png`: World Text Display in `MEMORY` fog mode at standard zoom
 *    showing `visibility=always` across fog, `visibility=fog` near friendly base (and hidden in black fog),
 *    with rich-text `[#FFAA00][b][i]` and rare pre-warmed CJK (`饕餮枢纽`).
 * 2. `02-world-text-zoom-clamped-far.png`: Zoomed-out view (`zoom=0.6`) verifying minimum readable pixel clamp
 *    (`scale >= 0.72f`) with crisp high-contrast plates and zero FBOs.
 * 3. `03-five-anchors-objectives-notch-safe.png`: All 5 screen anchors (`top_left`, `top_center`, `top_right`,
 *    `center`, `bottom_center`) + unified `top_left` `objective` stack + active `msg channel=banner` +
 *    asymmetric notch `DisplaySafeInsets` + multi-world top bar with ZERO overlap.
 * 4. `04-richtext-cjk-and-injection-safety.png`: Rich-text `[#FFAA00][b][i]` bold+italic + rare pre-warmed
 *    CJK (`饕餮穹顶戍堡`) + substituted literal `[red]Hacked[b` rendered 100% verbatim without style hijack,
 *    and `BitmapFontData.markupEnabled == false` asserted across fonts.
 */
@Tag("gl-visual")
class EngP040003DualModeTextDisplayVisualCaptureTest {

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

    private fun writeTileset(path: Path) {
        Files.createDirectories(path.parent)
        val img = BufferedImage(60, 20, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 20) {
            for (x in 0 until 20) {
                val grass = if ((x + y) % 5 == 0) AwtColor(78, 114, 66) else AwtColor(68, 102, 58)
                img.setRGB(x, y, if (x == 0 || y == 0) AwtColor(58, 88, 50).rgb else grass.rgb)
                val water = if (y % 6 == 2 && x in 4..14) AwtColor(68, 132, 178) else AwtColor(32, 80, 128)
                img.setRGB(20 + x, y, water.rgb)
                val rock = if ((x + y) % 4 == 0) AwtColor(98, 94, 88) else AwtColor(74, 70, 66)
                img.setRGB(40 + x, y, rock.rgb)
            }
        }
        ImageIO.write(img, "png", path.toFile())
    }

    private fun buildTextShowcaseMapPackage(root: Path, campaign: Boolean): Path {
        val mapDir = root.resolve("text_display_showcase.map")
        Files.createDirectories(mapDir.resolve("assets"))
        Files.createDirectories(mapDir.resolve("worlds/main"))
        Files.createDirectories(mapDir.resolve("worlds/outpost"))
        Files.createDirectories(mapDir.resolve("scripts"))
        writeTileset(mapDir.resolve("assets/terrain.png"))

        val mw = 48
        val mh = 32
        val mainGround = IntArray(mw * mh) { idx ->
            val c = idx % mw
            val r = idx / mw
            if (c in 22..25 && r in 4..27) 2 else 1
        }
        val mainSem = ShortArray(mw * mh) { idx ->
            val isW = mainGround[idx] == 2
            TilesBinCodec.packSemantics(
                landBlocked = isW, waterBlocked = !isW, hoverBlocked = false,
                overCliffBlocked = isW, overCliffWaterBlocked = false, resourcePool = false,
                buildingBlocked = isW, waterCell = isW, nativeLiquidCell = isW, cliffCell = false,
            )
        }
        Files.write(
            mapDir.resolve("worlds/main/tiles.bin"),
            TilesBinCodec.encode(mw, mh, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, mainGround)), mainSem),
        )
        Files.writeString(
            mapDir.resolve("worlds/main/objects.json"),
            """
            {
              "formatVersion": 1,
              "objects": [
                {"uid": 1, "name": "p1_hq", "kind": "spawn", "shape": {"type": "point", "x": 180.0, "y": 320.0}, "props": {"unitType": "commandCenter", "team": 0}},
                {"uid": 2, "name": "p2_hq", "kind": "spawn", "shape": {"type": "point", "x": 820.0, "y": 320.0}, "props": {"unitType": "commandCenter", "team": 1}},
                {"uid": 6, "name": "gate", "kind": "region", "shape": {"type": "rect", "x": 274, "y": 145, "width": 124, "height": 88}},
                {"uid": 7, "name": "relay", "kind": "region", "shape": {"type": "circle", "x": 340, "y": 414, "radius": 60}},
                {"uid": 3, "name": "sign_base_fog", "kind": "text", "shape": {"type": "point", "x": 200.0, "y": 240.0}, "props": {"text": "[#FFAA00][b][i]饕餮枢纽 · 前线基地", "visibility": "fog", "scale": 1.15}},
                {"uid": 4, "name": "sign_fog_beacon", "kind": "text", "shape": {"type": "point", "x": 480.0, "y": 280.0}, "props": {"text": "[cyan][b]穹顶航标[/] [white]全图常显", "visibility": "always", "scale": 1.1}},
                {"uid": 5, "name": "sign_hidden_in_fog", "kind": "text", "shape": {"type": "point", "x": 820.0, "y": 180.0}, "props": {"text": "[red]未探索黑雾不可见", "visibility": "fog"}}
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val ow = 28
        val oh = 20
        val outGround = IntArray(ow * oh) { 1 }
        Files.write(
            mapDir.resolve("worlds/outpost/tiles.bin"),
            TilesBinCodec.encode(ow, oh, listOf(MapVisualLayer("Ground", MapVisualLayerKind.GROUND, outGround)), ShortArray(ow * oh)),
        )
        Files.writeString(
            mapDir.resolve("worlds/outpost/objects.json"),
            """{"formatVersion": 1, "objects": []}""",
            StandardCharsets.UTF_8,
        )
        Files.writeString(
            mapDir.resolve("scripts/main.rwcmd"),
            """
            # Static CJK glyphs pre-baked at prepare time
            on start {
                text screen set wave_card top_center "[#FFAA00][b][i]饕餮穹顶戍堡 · 第3波倒计时 00:45"
                text screen set safe_inject bottom_center "防注入校验: [[red]Hacked[[b"
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        Files.writeString(
            mapDir.resolve("map.json"),
            """
            {
              "formatVersion": 1,
              "id": "text_display_showcase",
              "title": "Text Display Showcase",
              "dependencies": [],
              "defaultWorld": "main",
              "entryScript": "scripts/main.rwcmd",
              "tilesets": [
                {"firstGid": 1, "name": "terrain", "image": "assets/terrain.png", "tileWidth": 20, "tileHeight": 20, "columns": 3, "tileCount": 3}
              ],
              "worlds": [
                {"id": "main", "width": $mw, "height": $mh, "tileSize": 20, "tilesFile": "worlds/main/tiles.bin", "objectsFile": "worlds/main/objects.json", "wakeOnEnter": false, "rulesOverride": {"title": "饕餮枢纽"}},
                {"id": "outpost", "width": $ow, "height": $oh, "tileSize": 20, "tilesFile": "worlds/outpost/tiles.bin", "objectsFile": "worlds/outpost/objects.json", "wakeOnEnter": false, "rulesOverride": {"title": "穹顶戍堡"}}
              ]
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        if (campaign) {
            // Header-only sample for the recording backend. No device decoder is used by this fixture.
            val sounds = Files.createDirectories(mapDir.resolve("assets/sounds"))
            Files.write(sounds.resolve("ready.ogg"), "OggS".toByteArray() + ByteArray(23))
            val manifest = mapDir.resolve("map.json")
            Files.writeString(manifest, Files.readString(manifest).replace(
                "\"id\": \"outpost\"", "\"id\": \"outpost\", \"initiallySelectable\": false",
            ))
            Files.writeString(mapDir.resolve("scripts/main.rwcmd"), """
                on start {
                    text world clear *
                    button world set defend @p1_hq "[b]部署守卫[/]" hotkey=G
                    button screen set wave top_right "[b]请求增援[/]" cooldown=12s hotkey=K
                    button screen set route top_right "查看路线"
                    objective set beacon active "守住前线基地"
                    text screen set orders top_center "运载机将在南岸着陆"
                    button screen set extract top_right "撤离" enabled=false disabled_hint="等待运输机"
                }
                on button route { button clear * }
                on button wave (clicker) {
                    world select allow outpost label="前哨站"
                    sfx play assets/sounds/ready.ogg
                }
            """.trimIndent())
        }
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
    fun realGlDualModeTextDisplayRichTextNotchAvoidanceAndCjkPrewarmCapture() = capture(false)

    @Test
    fun campaignControlsAcrossZoomAndWorldAccess() {
        for (theme in BuiltInUiThemeId.entries) capture(true, theme)
    }

    private fun capture(campaign: Boolean, theme: BuiltInUiThemeId = BuiltInUiThemeId.DARK) {
        val captureDir = if (campaign) System.getenv("RWRE_CAMPAIGN_CAPTURES")?.let { Files.createDirectories(Path.of(it)) } else (System.getProperty("eng.p040.003.capture.dir") ?: System.getenv("ENG_P040_003_CAPTURE_DIR"))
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
                    themeId = theme,
                    enabledResourcePacks = if (hasOriginal) {
                        listOf(VisualAssetSource.ORIGINAL.resourcePackId, UserSettings.BASE_RESOURCE_PACK_ID)
                    } else listOf(UserSettings.BASE_RESOURCE_PACK_ID),
                )
            }
            var mapSampleRequests = 0
            val noopSoundFactory = object : PlaybackSoundFactory {
                override fun load(sound: PreparedResourceSound) = sink(false)
                override fun loadMapSound(path: Path): PlaybackSound {
                    assertTrue(Files.readAllBytes(path).contentEquals("OggS".toByteArray() + ByteArray(23)))
                    return sink(true)
                }

                private fun sink(mapSample: Boolean): PlaybackSound = object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long {
                        if (mapSample) mapSampleRequests++
                        return 1L
                    }
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }

            val mapDir = buildTextShowcaseMapPackage(fixture.root, campaign)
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
                setTitle("ENG-P040-003 Visual Capture")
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
                        private var clicks = 0
                        private var phase = 0
                        private var wait = 0
                        private val deadline = System.nanoTime() + 45_000_000_000L

                        override fun create() {
                            try {
                                bootstrap.create()
                                bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                                bootstrap.setBuiltInTheme(theme, persist = false)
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
                                check(System.nanoTime() < deadline) { "Timeout at launchStep=$launchStep phase=$phase" }
                                if (launchStep < 4) {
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
                                        3 -> if ("more-settings-confirm" !in btns && st["canStart"] == true && "start-match" in btns) {
                                            // Keep default MEMORY fog mode so we verify fog vs always world texts!
                                            clickUiButton(bootstrap, "start-match")
                                            launchStep = 4
                                            wait = 0
                                        }
                                    }
                                    return
                                }

                                if (++wait < 10) return
                                wait = 0
                                val session = bootstrap.activeMatchSession ?: return
                                if (!session.isOpen || st["loading"] == true) return

                                // Guardrail: BitmapFontData.markupEnabled MUST stay false everywhere
                                bootstrap.inGameScreen.fontsProvider()?.let { fs ->
                                    assertFalse(fs.body.data.markupEnabled, "body font markupEnabled must remain false")
                                    assertFalse(fs.keyBold.data.markupEnabled, "keyBold font markupEnabled must remain false")
                                    assertFalse(fs.title.data.markupEnabled, "title font markupEnabled must remain false")
                                }

                                if (campaign) {
                                    val screen = bootstrap.inGameScreen
                                    val buttons = screen.renderPipeline.campaignButtons
                                    fun captureButtons(name: String, unlocked: Boolean, collapsed: Boolean) {
                                        captureDir?.let {
                                            saveFramebufferPng(it.resolve("${theme.code}-$name.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                            manifestLines += "$name | $visualSummary | ${Gdx.gl.glGetString(GL20.GL_RENDERER)} | ${buttons.bounds}"
                                            Files.writeString(it.resolve("manifest.txt"), manifestLines.joinToString("\n"))
                                        }
                                        assertEquals(setOf("defend", "wave", "route", "extract"), buttons.bounds.keys)
                                        assertEquals(collapsed, "defend" in buttons.collapsed)
                                        assertEquals(unlocked, screen.hudSubWorldBar.isVisible)
                                        for ((id, rect) in buttons.bounds) {
                                            assertTrue(rect.height >= 44f && rect.width >= 44f)
                                            assertFalse(buttons.bounds.any { (key, other) -> key != id && rect.overlaps(other) })
                                        }
                                    }
                                    if (phase == 2 && session.observation.buttons.single { it.id == "wave" }.cooldownUntilStep == 0L) return
                                    when (phase++) {
                                        0 -> {
                                            session.submitSandboxCommand("/camera locate main 360 320 zoom=1.15")
                                            session.tick()
                                        }
                                        1 -> {
                                            captureButtons("01-ready", false, false)
                                            assertEquals(theme, bootstrap.currentBuiltInThemeId)
                                            val old = buttons.bounds.getValue("route")
                                            val x = old.x + old.width / 2
                                            val y = old.y + old.height / 2
                                            val view = bootstrap.viewport
                                            val sx = (view.screenX + x * view.screenWidth / bootstrap.battlefieldWidth).toInt()
                                            val sy = Gdx.graphics.height - 1 - (view.screenY + y * view.screenHeight / bootstrap.battlefieldHeight).toInt()
                                            Gdx.input.inputProcessor.mouseMoved(sx, sy)
                                            bootstrap.render()
                                            assertSame(old, buttons.bounds.getValue("route"))
                                            assertEquals("route", buttons.hovered)
                                            captureButtons("01-hover", false, false)
                                            val input = Gdx.input.inputProcessor
                                            assertTrue(input.touchDown(sx, sy, 0, Input.Buttons.LEFT))
                                            assertEquals(Input.Buttons.LEFT, screen.mapInput.ownerButton)
                                            val modal = bootstrap.imports.modal
                                            val answer = java.util.concurrent.CompletableFuture.supplyAsync {
                                                modal.awaitImport(emptyList())
                                            }
                                            while (!modal.active) {
                                                check(System.nanoTime() < deadline)
                                                bootstrap.render()
                                            }
                                            assertTrue(input.touchUp(sx, sy, 0, Input.Buttons.LEFT))
                                            assertTrue(input.keyDown(Input.Keys.ESCAPE))
                                            input.keyUp(Input.Keys.ESCAPE)
                                            assertFalse(answer.get(2, java.util.concurrent.TimeUnit.SECONDS))
                                            assertEquals(null, screen.mapInput.ownerButton)
                                            assertEquals(null, screen.mapInput.ownerPointer)
                                            assertEquals(null, session.observation.buttons.single { it.id == "route" }.lastClickStep)
                                            input.mouseMoved(0, 0)
                                            clicks = bootstrap.uiAudio.playCountForTest(ClientUiSoundCue.UI_CLICK)
                                            assertTrue(screen.mapInput.keyDown(Input.Keys.K))
                                            screen.mapInput.keyUp(Input.Keys.K)
                                            // Let the normal presentation loop drain the click tick's audio.
                                            assertTrue("assets/sounds/ready.ogg" in session.mapSounds)
                                            assertNotNull(screen.sounds)
                                        }
                                        2 -> {
                                            captureButtons("02-cooldown", true, false)
                                            assertEquals(clicks + 1, bootstrap.uiAudio.playCountForTest(ClientUiSoundCue.UI_CLICK))
                                            assertTrue(session.observation.buttons.single { it.id == "wave" }.cooldownUntilStep > session.nextStep)
                                            session.submitSandboxCommand("/camera locate main 410 320 zoom=0.6")
                                            session.tick()
                                        }
                                        3 -> {
                                            captureButtons("03-far", true, true)
                                            assertEquals(1, mapSampleRequests)
                                            // A one-shot action vanishes before the next paint. Sound must
                                            // follow acceptance, not be inferred from the next observation.
                                            val previous = bootstrap.uiAudio.playCountForTest(ClientUiSoundCue.UI_CLICK)
                                            val target = buttons.bounds.getValue("route")
                                            val view = bootstrap.viewport
                                            val sx = (view.screenX + (target.x + target.width / 2) * view.screenWidth /
                                                bootstrap.battlefieldWidth).toInt()
                                            val sy = Gdx.graphics.height - 1 - (view.screenY + (target.y + target.height / 2) *
                                                view.screenHeight / bootstrap.battlefieldHeight).toInt()
                                            val input = Gdx.input.inputProcessor
                                            input.touchDown(sx, sy, 0, Input.Buttons.LEFT)
                                            input.touchUp(sx, sy, 0, Input.Buttons.LEFT)
                                            assertEquals(previous + 1, bootstrap.uiAudio.playCountForTest(ClientUiSoundCue.UI_CLICK))
                                            session.tick()
                                            assertTrue(session.observation.buttons.isEmpty())
                                            val boss = session.observation.units.first { it.ownerPlayerId == "p1" }.unitId
                                            for (line in listOf(
                                                "button clear *",
                                                "damage $boss 400",
                                                "button world set defend $boss \"[b]部署守卫[r]\" hotkey=G",
                                                "text unit set post $boss \"[b]前线基地[r] · 坚守阵地\"",
                                                "marker unit set watch $boss arrow minimap=icon offscreen=true",
                                                "marker area set box @gate rect color=#50EFFF minimap=pulse pulse=true visibility=always",
                                                "marker area set ring @relay circle color=#FFD246 minimap=pulse pulse=true visibility=always",
                                                "camera locate main 360 320 zoom=1.12",
                                            )) {
                                                session.submitSandboxCommand("/$line")
                                                session.tick()
                                            }
                                        }
                                        4, 5, 6 -> {
                                            val marks = screen.renderPipeline.tacticalDisplays
                                            val name = listOf("04-perimeters", "05-overhead", "06-bearing")[phase - 5]
                                            captureDir?.let {
                                                saveFramebufferPng(it.resolve("${theme.code}-$name.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                                manifestLines += "$name | $visualSummary | ${Gdx.gl.glGetString(GL20.GL_RENDERER)} | " +
                                                    "${marks.layers} ${buttons.bounds} ${marks.bearings}"
                                                Files.writeString(it.resolve("manifest.txt"), manifestLines.joinToString("\n"))
                                            }
                                            assertEquals(3, session.observation.markers.size)
                                            if (phase == 7) {
                                                assertEquals(1, marks.bearings.size)
                                                assertTrue(buttons.bounds.isEmpty())
                                                screen.toggleCinemaModeInternal()
                                            } else {
                                                val unit = session.observation.units.first { it.ownerPlayerId == "p1" }
                                                assertTrue(checkNotNull(unit.health) < checkNotNull(unit.maxHealth))
                                                val layers = listOf("bars:${unit.unitId}", "text:post", "arrow:watch").map { marks.layers.getValue(it) } +
                                                    buttons.bounds.getValue("defend")
                                                for ((a, b) in layers.zipWithNext()) {
                                                    assertTrue(a.y + a.height < b.y && !a.overlaps(b), "stack $layers")
                                                }
                                                val camera = if (phase == 5) "195 300 zoom=2.2" else "760 330 zoom=2.2"
                                                session.submitSandboxCommand("/camera locate main $camera")
                                                session.tick()
                                            }
                                        }
                                        7 -> {
                                            assertTrue(screen.cinemaModeEnabled)
                                            assertTrue(buttons.bounds.isEmpty())
                                            screen.toggleCinemaModeInternal()
                                            session.submitSandboxCommand("/world destroy main fallback=outpost")
                                            session.tick()
                                        }
                                        8 -> {
                                            assertEquals("outpost", session.activeWorldId)
                                            assertFalse(screen.hudSubWorldBar.isVisible)
                                            Gdx.app.exit()
                                        }
                                    }
                                    return
                                }
                                when (phase) {
                                    0 -> {
                                        session.submitSandboxCommand("/camera locate main 360 280 zoom=1.15")
                                        session.submitSandboxCommand("""/text world set w_dyn 320 360 "[green][b]动态路标[/] [gold]补给点" visibility=fog scale=1.05""")
                                        session.tick()
                                        session.tick()
                                        phase = 1
                                    }
                                    1 -> {
                                        // Verify fog-hidden static label is NOT leaked in MEMORY fog
                                        val ids = session.observation.worldTexts.map { it.id }.toSet()
                                        assertTrue("sign_base_fog" in ids, "Base fog text must be visible near CC")
                                        assertTrue("sign_fog_beacon" in ids, "Always-visible beacon must be visible in fog")
                                        assertFalse("sign_hidden_in_fog" in ids, "Unexplored fog text must be hidden")
                                        captureDir?.let { dir ->
                                            saveFramebufferPng(dir.resolve("01-world-text-fog-and-zoom-normal.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                            manifestLines += "01-world-text-fog-and-zoom-normal.png | World Text in MEMORY fog at zoom=1.15: base fog text + always beacon visible, far fog hidden, rare CJK 饕餮枢纽 | visual=$visualSummary | gl=${Gdx.gl.glGetString(GL20.GL_RENDERER)}"
                                        }
                                        // Zoom far out to verify readable pixel lower-bound clamp
                                        session.submitSandboxCommand("/camera locate main 420 300 zoom=0.6")
                                        session.tick()
                                        phase = 2
                                    }
                                    2 -> {
                                        val drawnScales = bootstrap.inGameScreen.renderPipeline.worldTextOverlay.lastDrawnScalesForTest
                                        assertTrue(drawnScales.isNotEmpty(), "World texts must be drawn at zoomed-out view")
                                        for ((id, sc) in drawnScales) {
                                            assertTrue(sc >= 0.72f, "World text $id scale $sc must clamp >= 0.72f")
                                        }
                                        captureDir?.let { dir ->
                                            saveFramebufferPng(dir.resolve("02-world-text-zoom-clamped-far.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                            manifestLines += "02-world-text-zoom-clamped-far.png | Zoomed-out (0.6x) world texts clamped to readable scale >= 0.72f with crisp plates | visual=$visualSummary"
                                        }
                                        // Turn on asymmetric notch DisplaySafeInsets + populate all 5 screen anchors + objectives + banner
                                        bootstrap.setRawDisplayInsetsPx(
                                            RawDisplayInsetsPx(
                                                cutoutLeftPx = 36,
                                                cutoutRightPx = 12,
                                                cutoutTopPx = 28,
                                                cutoutBottomPx = 18,
                                            ),
                                        )
                                        session.submitSandboxCommand("/camera locate main 360 280 zoom=1.15")
                                        session.submitSandboxCommand("""/msg all "[#FFAA00][b]战术警报[/] · 饕餮枢纽外围接敌" channel=banner duration=8s""")
                                        session.submitSandboxCommand("""/objective set obj1 completed "[green]建立饕餮前哨"""" )
                                        session.submitSandboxCommand("""/objective set obj2 active "[gold]坚守穹顶戍堡 [white](2/3)"""" )
                                        session.submitSandboxCommand("""/objective set obj3 failed "[red]外围雷达失联"""" )
                                        session.submitSandboxCommand("""/text screen set tl_sub top_left "[cyan]附加情报:[/] 能源富余 +42/s" priority=10""")
                                        session.submitSandboxCommand("""/text screen set tc_wave top_center "[#FFAA00][b][i]第 3 波进攻倒计时 00:45" priority=20""")
                                        session.submitSandboxCommand("""/text screen set tr_score top_right "[gold]撤离进度: 68%\n[gray]剩余护送: 4 单位" priority=10""")
                                        session.submitSandboxCommand("""/text screen set ctr_brief center "[#FFAA00][b][i]穹顶戍堡[/] [white]战术简报" priority=10""")
                                        session.submitSandboxCommand("""/text screen set bc_hint bottom_center "[cyan][b]提示:[/] 点击顶部标签切换至 穹顶戍堡 子图" priority=10""")
                                        session.tick()
                                        phase = 3
                                    }
                                    3 -> {
                                        // Let banner fade-in finish & layout stabilize
                                        phase = 4
                                    }
                                    4 -> {
                                        val rects = bootstrap.inGameScreen.hudOverlay.screenTextOverlay.lastPlacedRectsForTest
                                        assertTrue(rects.size >= 8, "Expected 3 objectives + 5 anchor screen texts, got ${rects.size}")
                                        val rectList = rects.entries.toList()
                                        for (i in rectList.indices) {
                                            for (j in i + 1 until rectList.size) {
                                                assertFalse(
                                                    rectList[i].value.overlaps(rectList[j].value),
                                                    "HUD overlap between ${rectList[i].key} and ${rectList[j].key}",
                                                )
                                            }
                                        }
                                        captureDir?.let { dir ->
                                            saveFramebufferPng(dir.resolve("03-five-anchors-objectives-notch-safe.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                            manifestLines += "03-five-anchors-objectives-notch-safe.png | All 5 screen anchors + unified top_left objective stack + banner + DisplaySafeInsets notch + multi-world bar (zero overlap) | visual=$visualSummary"
                                        }
                                        // Capture 04: Injection-safety + bold/italic + rare CJK showcase + rich feed message
                                        bootstrap.setRawDisplayInsetsPx(RawDisplayInsetsPx.ZERO)
                                        session.submitSandboxCommand("/text screen clear *")
                                        session.submitSandboxCommand("/objective clear *")
                                        // Simulate pre-parsed variable substitution containing literal `[red]Hacked[b`
                                        val injectedCheck = assertIs<RichTextParseResult.Ok>(
                                            RichTextParser.parseTemplateWithVariables(
                                                "[gold]玩家名: {name}",
                                                resolver = { "[red]Hacked[b" },
                                                strict = true,
                                            ),
                                        )
                                        assertEquals("玩家名: [red]Hacked[b", injectedCheck.spans[0].text)
                                        // In console command, `[[` represents literal `[` to display the identical escaped literal
                                        session.submitSandboxCommand("""/text screen set rich_demo center "[#FFAA00][b][i]饕餮穹顶戍堡 · 富文本粗斜体检验[/]\n[gold]防注入字面量: [[red]Hacked[[b[/] [cyan]样式零泄漏" priority=10""")
                                        session.submitSandboxCommand("""/msg all "[green][b]消息流富文本:[/] [gold]饕餮戍堡[/] 字面量 [[red]安全隔离" channel=feed""")
                                        session.tick()
                                        phase = 5
                                    }
                                    5 -> {
                                        captureDir?.let { dir ->
                                            saveFramebufferPng(dir.resolve("04-richtext-cjk-and-injection-safety.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                            manifestLines += "04-richtext-cjk-and-injection-safety.png | Rich-text [#FFAA00][b][i] geometric italic + rare pre-warmed CJK 饕餮穹顶戍堡 + literal [red]Hacked[b injection safety + rich feed | visual=$visualSummary"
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
            failure.get()?.let { throw AssertionError("ENG-P040-003 GL visual capture failed", it) }
        }
    }
}

package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.BuiltInUiThemeId
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.audio.PlaybackSound
import com.rustedwarfare.reforge.client.audio.PlaybackSoundFactory
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.assets.UiStrings
import com.rustedwarfare.reforge.client.UserSettingsStore
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("gl-visual")
class ManagedImportCaptureTest {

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

    @Suppress("UNCHECKED_CAST")
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String) {
        val btns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(btns[actionId], "Missing '$actionId' in uiButtons: ${btns.keys}")
        val sx = (coords.getValue("x") as Number).toInt()
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }


    @Test fun importFromVisibleButtons() {
        val repo = sequenceOf(Path.of(""), Path.of(".."), Path.of("../..")).map { it.toAbsolutePath().normalize() }
            .first { Files.isDirectory(it.resolve("Engine/core/src/main/resources/content")) }
        ResourceImagePackApplicationFixture().use { fixture ->
            val captures = System.getenv("RWRE_IMPORT_CAPTURE")?.let { Path.of(it) } ?: fixture.root.resolve("captures")
            val original = System.getenv("RWRE_IMPORT_ORIGINAL")
            val options = WindowsLaunchOptions.parse(if (original == null) emptyArray() else arrayOf("--original-assets", original), repo)
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repo, options)
            val profile = original?.let { backend.prepare(backend.initialSelection) }
            val settings = UserSettingsStore(fixture.root.resolve("settings.json"))
            settings.update { it.copy(language = UiLanguage.ZH, themeId = BuiltInUiThemeId.DARK) }
            val sounds = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }
            val screen = BootstrapScreen(
                repo.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}"),
                ClientEvidence.NONE, visualSettings = backend, soundFactory = sounds, initialContent = false, isAndroidPlatform = true,
                openSetup = false, userSettingsStore = settings, diagnosticsDirectory = fixture.root.resolve("diagnostics"),
            )
            val source = Path.of(System.getProperty("public.fixtures.dir")).resolve("authored-roles/package")
            val mod = fixture.root.resolve("example.rwmod")
            java.util.zip.ZipOutputStream(Files.newOutputStream(mod)).use { zip ->
                Files.walk(source).use { files ->
                    files.filter { Files.isRegularFile(it) }.forEach {
                        zip.putNextEntry(java.util.zip.ZipEntry("example/" + source.relativize(it).toString().replace('\\', '/')))
                        Files.copy(it, zip)
                        zip.closeEntry()
                    }
                }
            }
            val map = fixture.root.resolve("Delta.tmx")
            requireNotNull(javaClass.getResourceAsStream("/maps/skirmish/river_crossing.tmx")).use { Files.copy(it, map) }
            val invalid = Files.write(fixture.root.resolve("invalid.zip"), byteArrayOf(1, 2))
            val queue = ArrayDeque(listOf(invalid, invalid, mod, map))
            screen.chooseExternalFile = {
                val path = queue.removeFirst()
                screen.receiveExternalFile { desktopDocument(path) }
            }
            val config = Lwjgl3ApplicationConfiguration().apply {
                setWindowedMode(1280, 720)
                setInitialVisible(false)
                setResizable(false)
                disableAudio(true)
                useVsync(false)
                setForegroundFPS(60)
            }
            val previous = UiStrings.currentLanguage
            val failure = AtomicReference<Throwable?>()
            var step = 0
            try {
                Lwjgl3Application(object : ApplicationAdapter() {
                    private var wait = 0
                    private val limit = System.nanoTime() + 120_000_000_000L

                    override fun create() {
                        try {
                            Files.createDirectories(captures)
                            Files.write(captures.resolve("renderer.txt"), listOf(
                                Gdx.gl.glGetString(GL20.GL_RENDERER), Gdx.gl.glGetString(GL20.GL_VERSION),
                                profile?.profileId ?: "public", profile?.identity ?: "public",
                            ))
                            for (lang in UiLanguage.entries) {
                                com.rustedwarfare.reforge.client.BootstrapScreen.StartupTransition(lang == UiLanguage.ZH).use {
                                    it.draw(false)
                                    snap("loading-${lang.code}")
                                    it.draw(true)
                                    snap("failure-${lang.code}")
                                }
                            }
                            screen.create()
                            screen.resize(Gdx.graphics.width, Gdx.graphics.height)
                        } catch (error: Throwable) {
                            failure.set(error)
                            Gdx.app.exit()
                        }
                    }

                    private fun snap(name: String) {
                        saveFramebufferPng(captures.resolve("$name.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                    }

                    private fun click(id: String) {
                        clickUiButton(screen, id)
                        // Model the GL presentation loss and rebuild around the system document picker.
                        if (id == "map-import-file" || (id == "settings-import-file" && step == 6)) {
                            screen.pause()
                            screen.resume()
                        }
                    }

                    override fun render() {
                        try {
                            screen.render()
                            val state = screen.automationStatus()
                            val status = state["importStatus"]
                            check(System.nanoTime() < limit) { "Timeout at step $step, status $status" }
                            // Map thumbnails arrive independently of list publication.
                            val frames = if (step == 12 || step == 13) 80 else 10
                            if (++wait < frames || state["visualBusy"] == true) return
                            if (step == 0 && (state["uiButtons"] as Map<*, *>).containsKey("touch-onboarding-modern")) {
                                click("touch-onboarding-modern")
                                wait = 0
                                return
                            }
                            when (step) {
                                0 -> click("main-menu-settings")
                                1 -> click("resource-tab")
                                2 -> { snap("resources-zh"); screen.setLanguage(UiLanguage.EN) }
                                3 -> { snap("resources-en"); click("content-tab") }
                                4 -> { snap("content-en"); click("settings-import-file") }
                                5 -> {
                                    if (status == "wait") return
                                    check(status == "failed") { "Unexpected status $status" }
                                    snap("invalid-en")
                                    screen.setLanguage(UiLanguage.ZH)
                                    click("settings-import-file")
                                }
                                6 -> {
                                    if (status == "wait") return
                                    check(status == "failed")
                                    snap("invalid-zh")
                                    click("settings-import-file")
                                }
                                7 -> {
                                    if (status == "wait") return
                                    check(status == "CONTENT") { "Content import $status" }
                                    check("sp-role-composition" in settings.effective.knownContentPackPaths)
                                    check((state["uiButtons"] as Map<*, *>).containsKey("settings-import-file"))
                                    snap("installed")
                                }
                                8 -> {
                                    if (status != null) return
                                    snap("content-zh")
                                    click("startup-back")
                                }
                                9 -> click("main-menu-sandbox")
                                10 -> { snap("replay-zh"); screen.setLanguage(UiLanguage.EN) }
                                11 -> { snap("replay-en"); click("skirmish-maps") }
                                12 -> { snap("maps-en"); click("map-import-file") }
                                13 -> {
                                    if (status == "wait") return
                                    check(status == "MAP") { "Map import $status" }
                                    snap("added")
                                    screen.setLanguage(UiLanguage.ZH)
                                }
                                14 -> {
                                    if (status != null) return
                                    val buttons = state["uiButtons"] as Map<*, *>
                                    check(buttons.keys.any { it.toString().contains("Delta.tmx") })
                                    snap("maps-zh")
                                    click(buttons.keys.single { it.toString().contains("Delta.tmx") }.toString())
                                }
                                15 -> {
                                    check(state["sandboxMap"] == "Delta.tmx")
                                    check((state["uiButtons"] as Map<*, *>).containsKey("replay-import-file"))
                                    snap("selected-zh")
                                    Gdx.app.exit()
                                }
                            }
                            step++
                            wait = 0
                        } catch (error: Throwable) {
                            failure.set(error)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() = screen.dispose()
                }, config)
            } finally {
                UiStrings.currentLanguage = previous
            }
            failure.get()?.let { throw it }
            assertTrue(step == 16 && queue.isEmpty())
        }
    }

    @Test fun captureMapPackagePickerAndErrorVisuals() {
        val repo = sequenceOf(Path.of(""), Path.of(".."), Path.of("../..")).map { it.toAbsolutePath().normalize() }
            .first { Files.isDirectory(it.resolve("Engine/core/src/main/resources/content")) }
        ResourceImagePackApplicationFixture().use { fixture ->
            val captures = System.getenv("RWRE_MAP_IMPORT_CAPTURE")?.let { Path.of(it) } ?: fixture.root.resolve("map-captures")
            val original = System.getenv("RWRE_IMPORT_ORIGINAL")
            val options = WindowsLaunchOptions.parse(if (original == null) emptyArray() else arrayOf("--original-assets", original), repo)
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repo, options)
            val profile = original?.let { backend.prepare(backend.initialSelection) }
            val settings = UserSettingsStore(fixture.root.resolve("settings.json"))
            settings.update { it.copy(language = UiLanguage.ZH, themeId = BuiltInUiThemeId.DARK) }
            val sounds = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }
            val screen = BootstrapScreen(
                repo.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}"),
                ClientEvidence.NONE, visualSettings = backend, soundFactory = sounds, initialContent = false, isAndroidPlatform = false,
                openSetup = false, userSettingsStore = settings, diagnosticsDirectory = fixture.root.resolve("diagnostics"),
            )

            // Prepare 3 import targets: (1) valid .map with embedded preview.png, (2) valid .map without preview.png, (3) corrupt .map
            val builtIn = com.rustedwarfare.reforge.client.assets.TilesetAtlasResolver.builtInSkirmishMaps()
            val roots = listOf(com.rustedwarfare.reforge.client.assets.TilesetAtlasResolver.placeholderTilesetDir())
            val previewPath = fixture.root.resolve("custom_preview.png")
            val previewImg = java.awt.image.BufferedImage(256, 256, java.awt.image.BufferedImage.TYPE_INT_ARGB).apply {
                for (y in 0 until 256) {
                    for (x in 0 until 256) {
                        val river = kotlin.math.abs((x - 128) + (y - 128) / 3) < 22
                        val grid = (x % 32 == 0) || (y % 32 == 0)
                        val argb = when {
                            river -> 0xFF1E5E82.toInt()
                            grid -> 0xFF3A5238.toInt()
                            else -> 0xFF4C6E45.toInt()
                        }
                        setRGB(x, y, argb)
                    }
                }
            }
            javax.imageio.ImageIO.write(previewImg, "png", previewPath.toFile())

            val mapWithPreview = fixture.root.resolve("AlphaPreview.map")
            com.rustedwarfare.reforge.core.content.MapPackageTranspiler.transpile(
                sourcePath = builtIn[0].path,
                outputPath = mapWithPreview,
                format = com.rustedwarfare.reforge.core.content.MapPackageOutputFormat.ZIP,
                options = com.rustedwarfare.reforge.core.content.MapTranspileOptions(
                    packageId = "owned:alpha_preview",
                    title = "Alpha Package Preview",
                    tilesetFallbackRoots = roots,
                    previewPngPath = previewPath,
                ),
            )
            val mapSynth = fixture.root.resolve("BetaSynth.map")
            com.rustedwarfare.reforge.core.content.MapPackageTranspiler.transpile(
                sourcePath = builtIn[1].path,
                outputPath = mapSynth,
                format = com.rustedwarfare.reforge.core.content.MapPackageOutputFormat.ZIP,
                options = com.rustedwarfare.reforge.core.content.MapTranspileOptions(
                    packageId = "owned:beta_synth",
                    title = "Beta Synth Biome",
                    tilesetFallbackRoots = roots,
                ),
            )
            val corruptMap = Files.write(fixture.root.resolve("Corrupt.map"), byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00))

            val queue = ArrayDeque(listOf(mapWithPreview, mapSynth, corruptMap, corruptMap))
            screen.chooseExternalFile = {
                val path = queue.removeFirst()
                screen.receiveExternalFile { desktopDocument(path) }
            }
            val config = Lwjgl3ApplicationConfiguration().apply {
                setWindowedMode(1280, 720)
                setInitialVisible(false)
                setResizable(false)
                disableAudio(true)
                useVsync(false)
                setForegroundFPS(60)
            }
            val previous = UiStrings.currentLanguage
            val failure = AtomicReference<Throwable?>()
            var step = 0
            try {
                Lwjgl3Application(object : ApplicationAdapter() {
                    private var wait = 0
                    private val limit = System.nanoTime() + 120_000_000_000L

                    override fun create() {
                        try {
                            Files.createDirectories(captures)
                            Files.write(captures.resolve("renderer.txt"), listOf(
                                Gdx.gl.glGetString(GL20.GL_RENDERER), Gdx.gl.glGetString(GL20.GL_VERSION),
                                profile?.profileId ?: "public", profile?.identity ?: "public",
                            ))
                            screen.create()
                            screen.resize(Gdx.graphics.width, Gdx.graphics.height)
                        } catch (error: Throwable) {
                            failure.set(error)
                            Gdx.app.exit()
                        }
                    }

                    private fun snap(name: String) {
                        saveFramebufferPng(captures.resolve("$name.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                    }

                    override fun render() {
                        try {
                            screen.render()
                            val state = screen.automationStatus()
                            val status = state["importStatus"]
                            check(System.nanoTime() < limit) { "Timeout at step $step, status $status" }
                            val frames = if (step in listOf(2, 4, 5)) 90 else 12
                            if (++wait < frames || state["visualBusy"] == true) return
                            when (step) {
                                0 -> clickUiButton(screen, "skirmish-setup")
                                1 -> clickUiButton(screen, "skirmish-maps")
                                2 -> clickUiButton(screen, "map-import-file") // import AlphaPreview.map
                                3 -> {
                                    if (status == "wait") return
                                    check(status == "MAP") { "Expected MAP import status, got $status" }
                                    clickUiButton(screen, "map-import-file") // import BetaSynth.map
                                }
                                4 -> {
                                    if (status == "wait") return
                                    check(status == "MAP") { "Expected MAP import status, got $status" }
                                }
                                5 -> {
                                    if (status != null) return
                                    // Map picker now displays both .tmx built-ins and both imported .map cards (preview.png + synthesized)
                                    snap("map-picker-tmx-and-map-zh")
                                    clickUiButton(screen, "map-import-file") // import Corrupt.map (ZH error notice)
                                }
                                6 -> {
                                    if (status == "wait") return
                                    check(status == "failed") { "Expected failed status on Corrupt.map, got $status" }
                                    snap("map-picker-corrupt-error-zh")
                                    screen.setLanguage(UiLanguage.EN)
                                    clickUiButton(screen, "map-import-file") // import Corrupt.map (EN error notice)
                                }
                                7 -> {
                                    if (status == "wait") return
                                    check(status == "failed") { "Expected failed status on Corrupt.map EN, got $status" }
                                    snap("map-picker-corrupt-error-en")
                                    Gdx.app.exit()
                                }
                            }
                            step++
                            wait = 0
                        } catch (error: Throwable) {
                            failure.set(error)
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() = screen.dispose()
                }, config)
            } finally {
                UiStrings.currentLanguage = previous
            }
            failure.get()?.let { throw it }
            assertTrue(step == 8 && queue.isEmpty())
        }
    }
}

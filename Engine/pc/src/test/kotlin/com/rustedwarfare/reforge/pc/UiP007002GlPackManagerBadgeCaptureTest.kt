package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.Input
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.BuiltInUiThemeId
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.outgame.OfficialPackBadgeRasterizer
import com.rustedwarfare.reforge.client.outgame.PackIconBadgeStyle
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

/**
 * Real-OpenGL visual verification capture for `DualColumnPackManagerView` official S1 built-in pack badges
 * (`reforge:base` & `reforge:core`) across Dark, Bone, and White themes, while also exercising live
 * `PcWindowIcons.applyTo(Lwjgl3ApplicationConfiguration)` window icon binding.
 */
@Tag("gl-visual")
class UiP007002GlPackManagerBadgeCaptureTest {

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

    private fun saveRgbaBufferPng(target: Path, sizePx: Int, rgba: IntArray) {
        Files.createDirectories(target.parent)
        val pm = Pixmap(sizePx, sizePx, Pixmap.Format.RGBA8888)
        val png = PixmapIO.PNG(sizePx * sizePx * 4)
        try {
            pm.blending = Pixmap.Blending.None
            for (py in 0 until sizePx) {
                val off = py * sizePx
                for (px in 0 until sizePx) {
                    pm.drawPixel(px, py, rgba[off + px])
                }
            }
            png.setFlipY(false)
            png.setCompression(Deflater.BEST_SPEED)
            png.write(FileHandle(target.toFile()), pm)
        } finally {
            png.dispose()
            pm.dispose()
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

    @Test
    fun captureSettingsPackManagerOfficialBadgesAcrossThemesWithWindowIconBound() {
        val explicitDir = (System.getProperty("ui.p007.capture.dir") ?: System.getenv("UI_P007_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }
            ?.let(Path::of)
        val tempDir = if (explicitDir == null) Files.createTempDirectory("ui-p007-002-gl-") else null
        val outDir = explicitDir ?: tempDir!!

        try {
            val repoRoot = sequenceOf(Path.of(""), Path.of(".."), Path.of("../.."))
                .map { it.toAbsolutePath().normalize() }
                .first {
                    Files.isRegularFile(
                        it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
                    )
                }
            val reforgeCoreRoot = repoRoot.resolve(
                "Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}",
            )

            ResourceImagePackApplicationFixture().use { fixture ->
                val options = WindowsLaunchOptions.parse(emptyArray(), repoRoot)
                val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repoRoot, options)
                val settingsStore = UserSettingsStore(fixture.root.resolve("user-settings.json"))
                settingsStore.update { it.copy(language = UiLanguage.ZH, themeId = BuiltInUiThemeId.DARK) }

                val silentSoundFactory = PlaybackSoundFactory {
                    object : PlaybackSound {
                        override fun play(volume: Float, pitch: Float): Long = 1L
                        override fun stop() = Unit
                        override fun close() = Unit
                    }
                }

                val bootstrap = BootstrapScreen(
                    initialRoot = reforgeCoreRoot,
                    evidence = ClientEvidence.NONE,
                    touchControls = false,
                    visualSettings = backend,
                    soundFactory = silentSoundFactory,
                    development = false,
                    initialContent = false,
                    openSetup = false,
                    userSettingsStore = settingsStore,
                )

                val captured = ArrayList<Path>()
                val failure = AtomicReference<Throwable?>(null)
                val savedLang = UiStrings.currentLanguage

                val config = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("RustedWarfare-Reforge Pack Badge Visual Check")
                    PcWindowIcons.applyTo(this)
                    setWindowedMode(1280, 720)
                    setInitialVisible(false)
                    setResizable(false)
                    disableAudio(true)
                    useVsync(false)
                }

                Lwjgl3Application(
                    object : ApplicationAdapter() {
                        private var step = 0
                        private var wait = 0

                        override fun create() {
                            try {
                                bootstrap.create()
                                bootstrap.resize(Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                                bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                                bootstrap.setBuiltInTheme(BuiltInUiThemeId.DARK, persist = false)
                                // Also export raw 88x88 rasterized badges for pixel-level visual inspection
                                saveRgbaBufferPng(
                                    outDir.resolve("badge-reforge-base-88.png"),
                                    88,
                                    OfficialPackBadgeRasterizer.renderToRgbaBuffer(88, PackIconBadgeStyle.BASE_RESOURCE),
                                )
                                saveRgbaBufferPng(
                                    outDir.resolve("badge-reforge-core-88.png"),
                                    88,
                                    OfficialPackBadgeRasterizer.renderToRgbaBuffer(88, PackIconBadgeStyle.BASE_CONTENT),
                                )
                            } catch (t: Throwable) {
                                failure.set(t)
                                Gdx.app.exit()
                            }
                        }

                        private fun snap(name: String) {
                            val target = outDir.resolve(name)
                            saveFramebufferPng(target, Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                            captured.add(target)
                        }

                        override fun render() {
                            try {
                                bootstrap.render()
                                when (step) {
                                    0 -> if (++wait >= 6) {
                                        clickUiButton(bootstrap, "main-menu-settings")
                                        wait = 0
                                        step = 1
                                    }
                                    1 -> if (++wait >= 4) {
                                        clickUiButton(bootstrap, "resource-tab")
                                        wait = 0
                                        step = 2
                                    }
                                    2 -> if (++wait >= 4) {
                                        snap("01-settings-resource-packs-dark.png")
                                        clickUiButton(bootstrap, "content-tab")
                                        wait = 0
                                        step = 3
                                    }
                                    3 -> if (++wait >= 4) {
                                        snap("02-settings-content-packs-dark.png")
                                        bootstrap.setBuiltInTheme(BuiltInUiThemeId.WHITE, persist = false)
                                        clickUiButton(bootstrap, "resource-tab")
                                        wait = 0
                                        step = 4
                                    }
                                    4 -> if (++wait >= 4) {
                                        snap("03-settings-resource-packs-white.png")
                                        clickUiButton(bootstrap, "content-tab")
                                        wait = 0
                                        step = 5
                                    }
                                    5 -> if (++wait >= 4) {
                                        snap("04-settings-content-packs-white.png")
                                        bootstrap.setBuiltInTheme(BuiltInUiThemeId.BONE, persist = false)
                                        clickUiButton(bootstrap, "resource-tab")
                                        wait = 0
                                        step = 6
                                    }
                                    6 -> if (++wait >= 4) {
                                        snap("05-settings-resource-packs-bone.png")
                                        clickUiButton(bootstrap, "content-tab")
                                        wait = 0
                                        step = 7
                                    }
                                    7 -> if (++wait >= 4) {
                                        snap("06-settings-content-packs-bone.png")
                                        Gdx.app.exit()
                                    }
                                }
                            } catch (t: Throwable) {
                                failure.set(t)
                                Gdx.app.exit()
                            }
                        }

                        override fun dispose() {
                            runCatching { bootstrap.dispose() }
                        }
                    },
                    config,
                )

                UiStrings.currentLanguage = savedLang
                failure.get()?.let { throw it }

                assertTrue(captured.size == 6, "Expected 6 real-GL screenshots, got ${captured.size}")
                captured.forEach { p ->
                    assertTrue(Files.isRegularFile(p) && Files.size(p) > 4096, "Invalid capture PNG: $p")
                }
            }
        } finally {
            tempDir?.toFile()?.deleteRecursively()
        }
    }
}

package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.BootstrapScreen
import com.rustedwarfare.reforge.client.BuiltInUiThemeId
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.assets.DefaultBaseContentPack
import com.rustedwarfare.reforge.client.InputControlMode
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
import kotlin.test.assertTrue

/**
 * Real-OpenGL visual capture of the first-launch touch preset onboarding modal
 * verifying the newly added bilingual optional Compact HUD layout hint line
 * across Chinese/English and Dark/White themes.
 */
@Tag("gl-visual")
class UiP007003GlTouchOnboardingHintCaptureTest {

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

    @Test
    fun captureFirstLaunchTouchOnboardingModalWithCompactHudHint() {
        val explicitDir = (System.getProperty("ui.p007.003.capture.dir") ?: System.getenv("UI_P007_003_CAPTURE_DIR"))
            ?.takeIf { it.isNotBlank() }
            ?.let(Path::of)
        val tempDir = if (explicitDir == null) Files.createTempDirectory("ui-p007-003-gl-") else null
        val outDir = explicitDir ?: tempDir!!

        val savedLang = UiStrings.currentLanguage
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
                settingsStore.update {
                    it.copy(
                        language = UiLanguage.ZH,
                        themeId = BuiltInUiThemeId.DARK,
                        inputControlMode = InputControlMode.FORCE_TOUCH,
                        touchPresetChosen = false,
                        hudLayoutDensity = null,
                    )
                }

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
                    touchControls = true,
                    visualSettings = backend,
                    soundFactory = silentSoundFactory,
                    development = false,
                    initialContent = false,
                    openSetup = false,
                    userSettingsStore = settingsStore,
                )

                val captured = ArrayList<Path>()
                val failure = AtomicReference<Throwable?>(null)

                val config = Lwjgl3ApplicationConfiguration().apply {
                    setTitle("RustedWarfare-Reforge Touch Onboarding Visual Check")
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
                                    0 -> if (++wait >= 8) {
                                        @Suppress("UNCHECKED_CAST")
                                        val btns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
                                        assertTrue(
                                            btns.containsKey("touch-onboarding-modern") && btns.containsKey("touch-onboarding-classic"),
                                            "Expected first-launch touch onboarding modal to be visible, buttons=${btns.keys}",
                                        )
                                        snap("01-touch-onboarding-zh-dark.png")
                                        bootstrap.setLanguage(UiLanguage.EN, persist = false)
                                        wait = 0
                                        step = 1
                                    }
                                    1 -> if (++wait >= 4) {
                                        snap("02-touch-onboarding-en-dark.png")
                                        bootstrap.setLanguage(UiLanguage.ZH, persist = false)
                                        bootstrap.setBuiltInTheme(BuiltInUiThemeId.WHITE, persist = false)
                                        wait = 0
                                        step = 2
                                    }
                                    2 -> if (++wait >= 4) {
                                        snap("03-touch-onboarding-zh-white.png")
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

                failure.get()?.let { throw it }
                assertTrue(captured.size == 3, "Expected 3 touch onboarding screenshots, got ${captured.size}")
                captured.forEach { p ->
                    assertTrue(Files.isRegularFile(p) && Files.size(p) > 4096, "Invalid screenshot: $p")
                }
            }
        } finally {
            UiStrings.currentLanguage = savedLang
            tempDir?.toFile()?.deleteRecursively()
        }
    }
}

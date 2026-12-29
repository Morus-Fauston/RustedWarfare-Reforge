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
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.math.Vector2
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

internal object MenuGlHarness {
    val repo: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("Engine/settings.gradle.kts")) }
    val core: Path = repo.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")

    fun run(draw: () -> Unit) {
        val saved = UiStrings.currentLanguage
        val failure = AtomicReference<Throwable>()
        try {
            Lwjgl3Application(object : ApplicationAdapter() {
                override fun create() {
                    try {
                        println(Gdx.gl.glGetString(GL20.GL_RENDERER))
                        draw()
                    } catch (error: Throwable) {
                        failure.set(error)
                    } finally {
                        Gdx.app.exit()
                    }
                }
            }, Lwjgl3ApplicationConfiguration().apply {
                setWindowedMode(1440, 900)
                setInitialVisible(false)
                disableAudio(true)
                useVsync(false)
            })
        } finally { UiStrings.currentLanguage = saved }
        failure.get()?.let { throw it }
    }

    fun menu(fixture: ResourceImagePackApplicationFixture, store: UserSettingsStore, android: Boolean = false, exercise: BootstrapScreen.() -> Unit) {
        UiStrings.currentLanguage = store.effective.language
        val screen = BootstrapScreen(
            initialRoot = core, evidence = ClientEvidence.NONE, touchControls = false, isAndroidPlatform = android,
            visualSettings = fixture.backend(), initialContent = false, openSetup = false, userSettingsStore = store,
            soundFactory = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float): Long = 1L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            },
        )
        try {
            screen.create()
            screen.resize(Gdx.graphics.width, Gdx.graphics.height)
            repeat(4) { screen.render() }
            screen.exercise()
        } finally { screen.dispose() }
    }

    fun snap(name: String) {
        val image = Pixmap.createFromFrameBuffer(0, 0, Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
        val png = PixmapIO.PNG()
        try {
            check(Gdx.gl.glGetError() == GL20.GL_NO_ERROR)
            val path = System.getenv("RWRE_MENU_CAPTURE")?.let { Path.of(it) } ?: return
            Files.createDirectories(path)
            png.setFlipY(true)
            png.write(FileHandle(path.resolve("$name.png").toFile()), image)
        } finally {
            png.dispose()
            image.dispose()
        }
    }

    fun click(x: Int, y: Int) {
        val input = Gdx.input.inputProcessor
        input.touchDown(x, y, 0, Input.Buttons.LEFT)
        input.touchUp(x, y, 0, Input.Buttons.LEFT)
    }

    fun click(screen: BootstrapScreen, box: Rectangle) {
        val p = screen.viewport.project(box.getCenter(Vector2()))
        click(p.x.toInt(), Gdx.graphics.height - 1 - p.y.toInt())
    }

    fun click(screen: BootstrapScreen, id: String) {
        val buttons = screen.automationStatus()["uiButtons"] as Map<*, *>
        val item = checkNotNull(buttons[id] as? Map<*, *>) { "$id ${buttons.keys}" }
        click((item["x"] as Number).toInt(), (item["y"] as Number).toInt())
    }

    fun settle(screen: BootstrapScreen) {
        val start = System.nanoTime()
        while (screen.packState.busy || screen.packSettings.reload.pending) {
            check(System.nanoTime() - start < 30_000_000_000L)
            screen.render()
            Thread.sleep(2)
        }
        repeat(3) { screen.render() }
    }
}

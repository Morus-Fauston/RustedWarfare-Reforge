package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.InputMultiplexer
import com.badlogic.gdx.math.Vector2
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.Stage
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.rustedwarfare.reforge.client.assets.RawDisplayInsetsPx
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
class SafeAreaCaptureTest {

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
    private fun clickUiButton(bootstrap: BootstrapScreen, actionId: String, offset: Int = 0) {
        val btns = bootstrap.automationStatus()["uiButtons"] as Map<String, Map<String, Any?>>
        val coords = assertNotNull(btns[actionId], "Missing '$actionId' in uiButtons: ${btns.keys}")
        val sx = (coords.getValue("x") as Number).toInt() + offset
        val sy = (coords.getValue("y") as Number).toInt()
        Gdx.input.inputProcessor.touchDown(sx, sy, 0, Input.Buttons.LEFT)
        Gdx.input.inputProcessor.touchUp(sx, sy, 0, Input.Buttons.LEFT)
    }


    @Test fun bothLandscapeOrientationsAndRuntimeFrameCaps() {
        val repo = sequenceOf(Path.of(""), Path.of(".."), Path.of("../..")).map { it.toAbsolutePath().normalize() }
            .first { Files.isDirectory(it.resolve("Engine/core/src/main/resources/content")) }
        ResourceImagePackApplicationFixture().use { fixture ->
            val captures = System.getenv("RWRE_IMPORT_CAPTURE")?.let { Path.of(it) } ?: fixture.root.resolve("captures")
            val original = System.getenv("RWRE_IMPORT_ORIGINAL")
            val options = WindowsLaunchOptions.parse(if (original == null) emptyArray() else arrayOf("--original-assets", original), repo)
            val backend = PcVisualAssetSettings(fixture.store, fixture.cache, repo, options)
            val profile = original?.let { backend.prepare(backend.initialSelection) }
            val compact = System.getenv("RWRE_COMPACT_CAPTURE") == "1"
            val width = if (compact) 960 else 1280
            val height = if (compact) 640 else 720
            val settings = UserSettingsStore(fixture.root.resolve("settings.json"))
            settings.update { it.copy(
                language = if (compact) UiLanguage.EN else UiLanguage.ZH,
                themeId = BuiltInUiThemeId.DARK, uiScaleMultiplier = if (compact) 1.5f else 1f,
            ) }
            if (original != null) {
                settings.update { it.copy(enabledResourcePacks = listOf(
                    com.rustedwarfare.reforge.client.assets.VisualAssetSource.ORIGINAL.resourcePackId,
                    com.rustedwarfare.reforge.client.UserSettings.BASE_RESOURCE_PACK_ID,
                )) }
            }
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
                environment = BootstrapScreen.Environment("Android 16 (API 36)", "Xiaomi Pad 8 Pro", "Qualcomm SM8750-AB"),
                openSetup = false, userSettingsStore = settings, diagnosticsDirectory = fixture.root.resolve("diagnostics"),
            )
            val invalid = Files.write(fixture.root.resolve("incomplete.zip"), byteArrayOf(1, 2))
            screen.chooseExternalFile = { screen.receiveExternalFile { desktopDocument(invalid) } }
            var shared: Path? = null
            screen.shareDiagnostics = { shared = it }
            var left = if (compact) 52 else 108
            var right = if (compact) 108 else 52
            val caps = mutableListOf<Int>()
            screen.applyDesktopLimit = { caps += it }
            fun inject() = screen.setRawDisplayInsetsPx(RawDisplayInsetsPx(
                left, right, 18, 44, 48, if (compact) 0 else 52, 46, if (compact) 0 else 50,
            ))
            val config = Lwjgl3ApplicationConfiguration().apply {
                setWindowedMode(width, height)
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
                            inject()
                            screen.create()
                            screen.resize(Gdx.graphics.width, Gdx.graphics.height)
                        } catch (error: Throwable) {
                            failure.set(error)
                            Gdx.app.exit()
                        }
                    }

                    private fun snap(name: String) {
                        saveFramebufferPng(captures.resolve("$name.png"), Gdx.graphics.backBufferWidth, Gdx.graphics.backBufferHeight)
                        val stage = (Gdx.input.inputProcessor as InputMultiplexer).processors.filterIsInstance<Stage>().single()
                        val back = stage.actors.single { it.javaClass.simpleName == "DynamicMapBackdrop" }
                        check(back.isVisible && back.x == 0f && back.y == 0f && back.width == stage.width && back.height == stage.height)
                        val layer = stage.actors.filterIsInstance<Group>().single {
                            it.javaClass.simpleName == "SafePageLayer" && it.children.first().isVisible
                        }
                        var controls = 0
                        fun verify(actor: Actor) {
                            if (!actor.isVisible) return
                            if (actor.width > 0f && actor.height > 0f && (actor === layer || actor.listeners.size > 0)) {
                                val a = stage.stageToScreenCoordinates(actor.localToStageCoordinates(Vector2(0f, 0f)))
                                val b = stage.stageToScreenCoordinates(actor.localToStageCoordinates(Vector2(actor.width, actor.height)))
                                check(a.x >= left - 1 && b.x <= width + 1 - right && b.y >= 17 && a.y <= height - 43) {
                                    "$name $actor $a..$b"
                                }
                                controls++
                            }
                            if (actor is Group && actor !is ScrollPane) actor.children.forEach { verify(it) }
                        }
                        verify(layer)
                        if (name == "dropdown") {
                            val popup = stage.actors.single { it.name == "outgame-dropdown-popup" } as Group
                            verify(popup.children.last())
                        }
                        check(controls > 1)
                        Files.writeString(captures.resolve("$name.txt"), "$left $right 18 44 $controls")
                    }

                    private fun click(id: String) = clickUiButton(screen, id)

                    override fun render() {
                        try {
                            screen.render()
                            val state = screen.automationStatus()
                            val status = state["loading"]
                            check(System.nanoTime() < limit) { "Timeout at step $step, status $status" }
                            // Map thumbnails arrive independently of list publication.
                            if (step == 23 && status == true) {
                                snap("loading")
                                step++
                                Gdx.app.exit()
                                return
                            }
                            val frames = if (step == 9) 80 else 12
                            if (++wait < frames || state["visualBusy"] == true) return
                            if (step == 0 && (state["uiButtons"] as Map<*, *>).containsKey("touch-onboarding-modern")) {
                                click("touch-onboarding-modern")
                                wait = 0
                                return
                            }
                            when (step) {
                                0 -> { snap("home"); click("main-menu-settings") }
                                1 -> {
                                    click("settings-nav-about")
                                    screen.render()
                                    snap("about")
                                    if (compact) {
                                        click("settings-benchmark")
                                        step = 14
                                    } else click("settings-nav-video")
                                }
                                2 -> {
                                    snap("video")
                                    clickUiButton(screen, "settings-frame-limit", 40)
                                    screen.render()
                                    check(screen.frameRateLimit.fps == 120)
                                    clickUiButton(screen, "settings-ui-scale", 106)
                                    screen.render()
                                    snap("scale")
                                    click("ui-scale-revert")
                                    screen.setLanguage(UiLanguage.EN)
                                    left = 52
                                    right = 108
                                    inject()
                                }
                                3 -> {
                                    snap("video-right")
                                    screen.setLanguage(UiLanguage.ZH)
                                    click("resource-tab")
                                }
                                4 -> {
                                    snap("packs")
                                    val gear = (state["uiButtons"] as Map<*, *>).keys.first { it.toString().startsWith("resource-pack-options:") }
                                    click(gear.toString())
                                    screen.render()
                                    snap("options")
                                    click("pack-options-close")
                                    screen.render()
                                    click("startup-back")
                                }
                                5 -> click("skirmish-setup")
                                6 -> {
                                    snap("lobby")
                                    click("lobby-starting-credits")
                                    screen.render()
                                    snap("dropdown")
                                    Gdx.input.inputProcessor.keyDown(Input.Keys.ESCAPE)
                                    Gdx.input.inputProcessor.keyUp(Input.Keys.ESCAPE)
                                    screen.render()
                                    click("lobby-more-settings")
                                }
                                7 -> { snap("more"); click("more-settings-close") }
                                8 -> click("skirmish-maps")
                                9 -> {
                                    snap("maps")
                                    click("map-import-file")
                                    screen.render()
                                    check(screen.automationStatus()["importStatus"] == "wait")
                                    snap("notice")
                                    click("startup-back")
                                }
                                10 -> {
                                    if (state["importStatus"] != null) return
                                    click("startup-back")
                                }
                                11 -> click("main-menu-sandbox")
                                12 -> {
                                    snap("sandbox")
                                    left = 108
                                    right = 52
                                    inject()
                                }
                                13 -> {
                                    snap("sandbox-left")
                                    for (value in com.rustedwarfare.reforge.client.UserSettings.FrameRateLimit.entries) {
                                        settings.update { it.copy(frameRateLimit = value) }
                                        screen.render()
                                        if (value.fps == 30) {
                                            click("startup-back")
                                            screen.render()
                                            click("main-menu-settings")
                                            screen.render()
                                            click("settings-nav-video")
                                        }
                                        if (screen.settingsScreen.isVisible) {
                                            screen.settingsScreen.syncControlsFromStore()
                                            screen.render()
                                            snap("cap-${value.fps}")
                                        }
                                    }
                                    check(caps == listOf(60, 120, 30, 60, 120, 0)) { "$caps" }
                                    click("startup-back")
                                    screen.render()
                                    click("main-menu-sandbox")
                                }
                                14 -> click("benchmark")
                                15 -> {
                                    if (!screen.benchmark.overlay.open) {
                                        if (screen.activeMatchSession != null) wait = 0
                                        return
                                    }
                                    snap("result")
                                    val input = Gdx.input.inputProcessor
                                    val share = screen.benchmark.overlay.share
                                    val panel = screen.benchmark.overlay.panel
                                    val lower = screen.viewport.project(Vector2(panel.x, panel.y))
                                    val upper = screen.viewport.project(Vector2(panel.x + panel.width, panel.y + panel.height))
                                    check(lower.x >= left && upper.x <= width - right && lower.y >= 44 && upper.y <= height - 18)
                                    val min = screen.viewport.project(Vector2(share.x, share.y))
                                    val max = screen.viewport.project(Vector2(share.x + share.width, share.y + share.height))
                                    if (compact) check(screen.currentUserScaleMultiplier == 1.5f && right > left)
                                    check(min.x >= left && max.x <= width - right && min.y >= 44 && max.y <= height - 18) {
                                        "Share outside safe area: $min..$max"
                                    }
                                    val point = screen.viewport.project(Vector2(share.x + share.width / 2, share.y + share.height / 2))
                                    input.touchDown(point.x.toInt(), height - point.y.toInt(), 0, 0)
                                    input.touchUp(point.x.toInt(), height - point.y.toInt(), 0, 0)
                                    val exported = checkNotNull(shared)
                                    check(BootstrapScreen.Environment.isBundleName(exported.fileName.toString()))
                                    check(exported.fileName.toString().contains(" Xiaomi Pad 8 Pro "))
                                    Files.copy(exported, captures.resolve("benchmark.zip"))
                                    check(Files.size(exported) > 0L)
                                    input.keyDown(com.badlogic.gdx.Input.Keys.ESCAPE)
                                    input.keyUp(com.badlogic.gdx.Input.Keys.ESCAPE)
                                    check(!screen.benchmark.overlay.open)
                                    if (compact) {
                                        step = 24
                                        Gdx.app.exit()
                                        return
                                    }
                                }
                                16 -> click("replay-latest")
                                17 -> {
                                    check(screen.launchCoordinator.loadError == null) { "Replay load failed" }
                                    val session = screen.activeMatchSession ?: return
                                    check(session.recorder == null && session.isAllAiSpectator)
                                    if (session.observation.stepIndex < 30) return
                                    saveFramebufferPng(captures.resolve("replay.png"), 1280, 720)
                                    screen.launchCoordinator.leaveMatch()
                                }
                                18 -> {
                                    shared = null
                                    screen.requestBenchmark(original != null, 99, 1200, 120) {
                                        shared = checkNotNull(it)
                                    }
                                }
                                19 -> {
                                    if (!screen.benchmark.overlay.open) return
                                    Files.copy(checkNotNull(shared), captures.resolve("second.zip"))
                                    check(screen.frameRateLimit.fps == 0)
                                    screen.benchmark.overlay.close()
                                    var cancelled = false
                                    screen.requestBenchmark(false, 41, 1200, 30) { cancelled = it == null }
                                    screen.render()
                                    screen.pause()
                                    check(cancelled && screen.frameRateLimit.fps == 0)
                                    screen.resume()
                                }
                                20 -> click("startup-back")
                                21 -> click("skirmish-setup")
                                22 -> {
                                    if (!(state["uiButtons"] as Map<*, *>).containsKey("start-match")) return
                                    click("start-match")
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
            assertTrue(step == 24)
        }
    }
}

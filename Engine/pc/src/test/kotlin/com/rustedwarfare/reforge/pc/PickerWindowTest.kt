package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.WidgetGroup
import com.rustedwarfare.reforge.client.render.FrameGlCounters
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.files.FileHandle
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.rustedwarfare.reforge.client.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.audio.*
import com.rustedwarfare.reforge.client.outgame.*
import com.rustedwarfare.reforge.core.sim.*
import org.junit.jupiter.api.Tag
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertTrue

@Tag("gl-visual")
class PickerWindowTest {
    private fun repoRoot(): Path = sequenceOf(java.nio.file.Paths.get(""), java.nio.file.Paths.get(".."), java.nio.file.Paths.get("../.."))
        .map { it.toAbsolutePath().normalize() }
        .first {
            Files.isRegularFile(
                it.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}/pack.json"),
            )
        }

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

    private fun window(
        fixture: ResourceImagePackApplicationFixture,
        width: Int,
        height: Int,
        capture: Path?,
        manifest: MutableList<String>,

    ) {
        val root = repoRoot()
        val core = root.resolve("Engine/core/src/main/resources/content/${DefaultBaseContentPack.SANDBOX_PACKAGE_RELATIVE_PATH}")
        val source = (System.getenv("RTS_ORIGINAL_ASSETS") ?: System.getProperty("cohort.visual.assets"))?.let { java.nio.file.Paths.get(it) }
        val saved = UiStrings.currentLanguage
        try {
            val args = if (source == null) emptyArray() else arrayOf("--original-assets", source.toString())
            val settings = PcVisualAssetSettings(fixture.store, fixture.cache, root, WindowsLaunchOptions.parse(args, root))
            if (source != null) {
                val assets = settings.prepare(settings.initialSelection)
                manifest += "profile=${assets.profileId} identity=${assets.identity}"
            }
            val store = UserSettingsStore(fixture.root.resolve("browser-$width.json"))
            store.update {
                it.copy(
                    language = UiLanguage.ZH, themeId = BuiltInUiThemeId.DARK,
                    inputControlMode = InputControlMode.FORCE_DESKTOP, touchPresetChosen = true,
                    enabledResourcePacks = listOfNotNull(
                        source?.let { VisualAssetSource.ORIGINAL.resourcePackId }, UserSettings.BASE_RESOURCE_PACK_ID,
                    ),
                )
            }
            val sounds = PlaybackSoundFactory {
                object : PlaybackSound {
                    override fun play(volume: Float, pitch: Float) = 0L
                    override fun stop() = Unit
                    override fun close() = Unit
                }
            }

            val screen = BootstrapScreen(
                initialRoot = core, visualSettings = settings, soundFactory = sounds,
                development = true, initialContent = false, openSetup = false,
                userSettingsStore = store,
            )
            val failure = AtomicReference<Throwable?>(null)
            val cfg = Lwjgl3ApplicationConfiguration().apply {
                setTitle("Map browser")
                setWindowedMode(width, height)
                setResizable(false)
                setInitialVisible(false)
                useVsync(false)
                disableAudio(true)
            }
            val app = object : ApplicationAdapter() {
                var done = false
                var started = false
                var frames = 0
                val deadlineNanos = System.nanoTime() + 240_000_000_000L

                override fun create() {
                    screen.create()
                    manifest += "renderer=" + Gdx.gl.glGetString(com.badlogic.gdx.graphics.GL20.GL_RENDERER)
                }

                override fun resize(width: Int, height: Int) = screen.resize(width, height)
                override fun dispose() = screen.dispose()

                private var tapped: String? = null
                private val cold = mutableListOf("frame,uploads,ns")
                private val sampleNanos = mutableListOf<Long>()

                private fun snap(name: String) {
                    if (capture == null) return
                    check(Gdx.graphics.backBufferWidth == width && Gdx.graphics.backBufferHeight == height)
                    val file = "$name-${UiStrings.currentLanguage.code}-$width-${screen.currentBuiltInThemeId.code}.png"
                    saveCurrentFramebufferPng(capture.resolve(file), width, height)
                    manifest += file
                }

                private fun open() {
                    val maps = OutGameMapCatalog.entries(MapPickerFilter.ALL)
                    val additional = if (source == null) List(70) { i ->
                        maps[i % minOf(2, maps.size)].copy(
                            id = "sample-$i", tmxPath = null, titleKeyOrRaw = "Sample island $i", isTranslationKey = false,
                        )
                    } else emptyList()
                    picker.open(null, MapPickerFilter.ALL, additional) { tapped = it.id }
                    while (picker.visibleEntries().isEmpty()) {
                        check(System.nanoTime() < deadlineNanos)
                        screen.render()
                        Thread.sleep(2)
                    }
                    screen.render()
                    check(picker.isVisible)
                    pane = picker.children.filterIsInstance<Group>().flatMap { it.children.toList() }
                        .filterIsInstance<ScrollPane>().single()
                    grid = pane.actor as WidgetGroup
                    pane.scrollY = 0f
                    pane.updateVisualScroll()
                    screen.render()
                    check(pane.maxY > 0)
                }

                private fun gestures() {
                    pane.scrollY = 0f
                    pane.updateVisualScroll()
                    screen.render()
                    val first = grid.children.first()
                    val center = first.localToScreenCoordinates(com.badlogic.gdx.math.Vector2(first.width / 2f, first.height / 2f))
                    val stage = screen.stage
                    val x = center.x.toInt()
                    val y = center.y.toInt()
                    check(stage.touchDown(x, y, 0, 0))
                    stage.touchDragged(x, y - 56, 0)
                    stage.touchDragged(x, y - 72, 0)
                    stage.touchUp(x, y - 72, 0, 0)
                    check(tapped == null && picker.isVisible && pane.scrollY > 0f)
                    pane.fling(0f, 0f, 0f)
                    pane.scrollY = 0f
                    pane.updateVisualScroll()
                    screen.render()
                    val expected = picker.visibleEntries().first().id
                    val handles = picker.uploadedHandles()
                    check(handles.size == grid.children.size && handles.all { Gdx.gl.glIsTexture(it) })
                    check(stage.touchDown(x, y, 0, 0))
                    stage.touchUp(x, y, 0, 0)
                    check(tapped == expected && !picker.isVisible && picker.uploads == 0)
                    check(handles.none { Gdx.gl.glIsTexture(it) })
                    manifest += "drag and tap passed, released=${handles.size}"
                }

                private fun matrix() {
                    open()
                    while (picker.uploads == 0) {
                        check(System.nanoTime() < deadlineNanos)
                        screen.render()
                        Thread.sleep(2)
                    }
                    val old = picker.uploadedHandles()
                    check(old.isNotEmpty())
                    OutGameMapCatalog.invalidateCache()
                    screen.setBuiltInTheme(BuiltInUiThemeId.WHITE, persist = false)
                    check(!picker.selectMap(picker.visibleEntries().first().id))
                    screen.render()
                    check(picker.visibleEntries().isEmpty() && picker.uploads == 0)
                    check(old.none { Gdx.gl.glIsTexture(it) })
                    picker.cancel()
                    for (theme in BuiltInUiThemeId.entries) {
                        screen.showStartupPage(BootstrapScreen.StartupPage.HOME)
                        screen.setBuiltInTheme(theme, persist = false)
                        for (language in UiLanguage.entries) {
                            screen.setLanguage(language, persist = false)
                            repeat(3) { screen.render() }
                            snap("home")
                        }
                        open()
                        picker.setCustomTmxExpanded(true)
                        screen.render()
                        check(picker.synchronousLoads == 0)
                        picker.setCustomTmxExpanded(false)
                        val deadline = System.nanoTime() + 45_000_000_000L
                        while (picker.uploads < grid.children.size) {
                            check(System.nanoTime() < deadline) { "unfinished: ${picker.uploads}/${grid.children.size}" }
                            screen.render()
                            Thread.sleep(2)
                        }
                        for (language in UiLanguage.entries) {
                            screen.setLanguage(language, persist = false)
                            pane.scrollY = 0f
                            pane.updateVisualScroll()
                            repeat(3) { screen.render() }
                            snap("grid")
                            pane.scrollY = pane.maxY * 0.51f
                            pane.updateVisualScroll()
                            screen.render()
                            snap("middle")
                        }
                        picker.cancel()
                        screen.render()
                        check(!picker.isVisible && picker.uploads == 0)
                    }
                }

                private lateinit var pane: ScrollPane
                private lateinit var grid: WidgetGroup
                private lateinit var counters: FrameGlCounters
                private val trace = mutableListOf("round,frame,visible,draws,textures,ns")
                private var frame = 0
                private val steps = 144
                private val picker get() = screen.mapPickerScreen

                private fun start() {
                    open()
                    lastUploads = picker.uploads
                    if (source == null) check(picker.visibleEntries().size > 64)
                    if (source != null) check(picker.visibleEntries().count { it.id.startsWith("orig:") } >= 48)
                    counters = FrameGlCounters(Gdx.gl)
                    manifest += "size=$width,$height entries=${grid.children.size} scroll=${pane.maxY} viewport=${pane.scrollHeight}"
                    check(pane.maxY > 0)
                }

                private var layouts = -1
                private var readyFrames = 0
                private var lastUploads = 0
                private var twelve = 0

                private fun warm(): Boolean {
                    val phase = frames % 180
                    pane.scrollY = pane.maxY * minOf(phase, 180 - phase) / 90f
                    pane.updateVisualScroll()
                    screen.stage.act(0f)
                    check(lastUploads == picker.uploads)
                    val before = System.nanoTime()
                    screen.render()
                    val ns = System.nanoTime() - before
                    val current = picker.uploads
                    cold += "$frames,$current,$ns"
                    check(current - lastUploads in 0..1) { "uploads $lastUploads -> $current" }
                    lastUploads = current
                    check(picker.synchronousLoads == 0)
                    if (current < minOf(128, grid.children.size)) {
                        if (frames % 500 == 0) println("waiting for uploads $current of ${grid.children.size}")
                        Thread.sleep(2)
                        return false
                    }
                    if (++readyFrames < 3) return false
                    layouts = picker.titleLayouts
                    manifest += "uploads=$current companions=${picker.companionCount} layouts=$layouts"
                    if (source != null) check(picker.companionCount >= 48)
                    if (capture != null) Files.write(capture.resolve("cold-$width.csv"), cold)
                    return true
                }

                private fun sample(): Boolean {
                    val round = frame / (2 * steps)
                    val step = frame % (2 * steps)
                    pane.scrollY = pane.maxY * minOf(step, 2 * steps - step) / steps
                    pane.updateVisualScroll()
                    val old = Gdx.gl20
                    counters.begin()
                    val elapsed = try {
                        Gdx.gl = counters
                        Gdx.gl20 = counters
                        val start = System.nanoTime()
                        screen.render()
                        System.nanoTime() - start
                    } finally {
                        Gdx.gl = counters.raw
                        Gdx.gl20 = old
                    }
                    val visible = grid.children.count { it.y + grid.y < pane.scrollHeight && it.y + grid.y + it.height > 0f }
                    check(picker.titleLayouts == layouts && picker.synchronousLoads == 0)
                    if (visible == 12 && round >= 2) {
                        twelve++
                        check(counters.draws <= 35) { "calls=${counters.draws}" }
                    }
                    if (round >= 2) {
                        check(picker.uploads == lastUploads)
                        sampleNanos += elapsed
                    }
                    trace += "$round,$step,$visible,${counters.draws},${counters.textures},$elapsed"
                    frame++
                    return frame == 2 * steps * 7
                }

                override fun render() {
                    try {
                        frames++
                        check(System.nanoTime() < deadlineNanos) { "waiting at frame $frames uploads=${picker.uploads}" }
                        if (!started) {
                            screen.render()
                            if (frames < 8 || screen.automationStatus()["visualBusy"] == true) {
                                Thread.sleep(3)
                                return
                            }
                            start()
                            started = true
                        } else if ((layouts >= 0 || warm()) && sample()) {
                            check(twelve > 0)
                            manifest += "12 visible=$twelve layouts=$layouts sync=${picker.synchronousLoads}"
                            sampleNanos.sort()
                            manifest += "p99=${sampleNanos[sampleNanos.size * 99 / 100]}"
                            gestures()
                            if (capture != null) matrix()
                            if (capture != null) Files.write(capture.resolve("frames-$width.csv"), trace)
                            done = true
                            Gdx.app.exit()
                        }
                    } catch (t: Throwable) {
                        failure.set(t)
                        Gdx.app.exit()
                    }
                }
            }
            Lwjgl3Application(app, cfg)
            failure.get()?.let { throw it }
            assertTrue(app.done)
        } finally {
            UiStrings.currentLanguage = saved
            OutGameMapCatalog.configureDirectories(null, null)
            OutGameMapCatalog.invalidateCache()
        }
    }

    @Test
    fun scrollCatalog() {
        val dir = System.getenv("RWRE_PICKER_OUTPUT")?.let { Files.createDirectories(Path.of(it)) }
        val manifest = mutableListOf<String>()
        ResourceImagePackApplicationFixture().use { fixture ->
            window(fixture, 1280, 720, dir, manifest)
            if (dir != null) window(fixture, 960, 640, dir, manifest)
        }
        if (dir != null) Files.write(dir.resolve("capture.txt"), manifest)
    }
}

package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.PixmapIO
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.rustedwarfare.reforge.client.PreparedVisualAssets
import com.rustedwarfare.reforge.client.SandboxGraphics
import com.rustedwarfare.reforge.client.SandboxMode
import com.rustedwarfare.reforge.client.SandboxOptions
import com.rustedwarfare.reforge.client.SandboxRenderResources
import com.rustedwarfare.reforge.client.SandboxSession
import com.rustedwarfare.reforge.client.VisualAssetSelection
import com.rustedwarfare.reforge.client.VisualAssetSource
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.UnitExhibitionGallery
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.Deflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngP019009FinalDualTrackGalleryTest {
    private fun loadCorePack(): LoadedContentPack {
        val result = ContentLoader.loadBuiltInCorePack()
        return assertIs<ContentResult.Success<LoadedContentPack>>(result, "Failed to load built-in reforge:core: $result").value
    }

    @Test
    fun `all 115 reforge core units bind cleanly in both placeholder and local original visual profiles`() {
        val pack = loadCorePack()
        assertEquals(115, pack.units.size, "Expected complete 115 units in reforge:core")
        val gallery = UnitExhibitionGallery.build(pack.units)
        val baseResources = SandboxRenderResources.from(gallery.scenario)

        val phRoot = Files.createTempDirectory("p019-009-ph-")
        try {
            val phVisuals = PcPlaceholderVisualAssets().prepare(
                VisualAssetSelection(VisualAssetSource.PLACEHOLDER, phRoot.resolve("missing")),
            )
            assertTrue(pack.units.keys.all { it in phVisuals.units }, "Missing placeholder bindings: ${pack.units.keys - phVisuals.units.keys}")
            val bound = baseResources.withVisuals(phVisuals)
            assertTrue(bound.units.keys.containsAll(pack.units.keys))
        } finally {
            phRoot.toFile().deleteRecursively()
        }

        val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
        if (Files.isRegularFile(steamRoot.resolve("game-lib.jar"))) {
            ResourceImagePackApplicationFixture().use { fixture ->
                val options = WindowsLaunchOptions.parse(
                    arrayOf("--mode", "demo", "--original-assets", steamRoot.toString()),
                    fixture.root,
                )
                val settings = PcVisualAssetSettings(fixture.store, fixture.cache, fixture.root, options)
                val origVisuals = settings.prepare(settings.initialSelection)
                origVisuals.verifyForPublication()
                val mappedProfile = PcOriginalImageProfile.bundled().mappedImages!!
                val origUnitNames = buildSet {
                    var node = mappedProfile.json.get("unitBindings").child
                    while (node != null) {
                        node.name?.let(::add)
                        node = node.next
                    }
                }
                assertTrue(pack.units.keys.all { it in origUnitNames }, "Missing original bindings: ${pack.units.keys - origUnitNames}")
                val bound = baseResources.withVisuals(origVisuals)
                assertTrue(bound.units.keys.containsAll(pack.units.keys))
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "P019_GL_OUT_DIR", matches = ".+")
    fun `render final 115-unit UnitExhibitionGallery across static and live-fire frames for both tracks`() {
        val outDir = Path.of(System.getenv("P019_GL_OUT_DIR"))
        Files.createDirectories(outDir)
        val pack = loadCorePack()
        val gallery = UnitExhibitionGallery.build(pack.units)

        val phRoot = Files.createTempDirectory("p019-009-gl-ph-")
        try {
            val phVisuals = PcPlaceholderVisualAssets().prepare(
                VisualAssetSelection(VisualAssetSource.PLACEHOLDER, phRoot.resolve("missing")),
            )
            captureGalleryTrack("placeholder", gallery, phVisuals, outDir)
        } finally {
            phRoot.toFile().deleteRecursively()
        }

        val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
        if (Files.isRegularFile(steamRoot.resolve("game-lib.jar"))) {
            ResourceImagePackApplicationFixture().use { fixture ->
                val options = WindowsLaunchOptions.parse(
                    arrayOf("--mode", "demo", "--original-assets", steamRoot.toString()),
                    fixture.root,
                )
                val settings = PcVisualAssetSettings(fixture.store, fixture.cache, fixture.root, options)
                val origVisuals = settings.prepare(settings.initialSelection)
                captureGalleryTrack("original", gallery, origVisuals, outDir)
            }
        }
    }

    private fun captureGalleryTrack(
        trackName: String,
        gallery: UnitExhibitionGallery.BuiltGallery,
        visuals: PreparedVisualAssets,
        outDir: Path,
    ) {
        val scenario = gallery.scenario
        val renderResources = SandboxRenderResources.from(scenario).withVisuals(visuals)
        val tempMapDir = Files.createTempDirectory("p019-009-mapdir-")
        var capturedError: Throwable? = null
        val config = Lwjgl3ApplicationConfiguration().apply {
            setInitialVisible(false)
            setWindowedMode(1440, 960)
            disableAudio(true)
            setTitle("P019-009 Final Gallery $trackName")
        }
        try {
            Lwjgl3Application(
                object : ApplicationAdapter() {
                    private var rendered = false
                    private var batch: SpriteBatch? = null
                    private var graphics: SandboxGraphics? = null
                    private var session: SandboxSession? = null

                    override fun create() {
                        try {
                            val s = SandboxSession(scenario, options = SandboxOptions(mode = SandboxMode.NO_FOG))
                            s.tick(publishRenderFrame = true)
                            val g = SandboxGraphics.load(renderResources, tempMapDir, fullBattlefield = true)
                            g.projection.zoomAt(480.0, 320.0, scroll = -3.2, keepCenter = true)
                            session = s
                            graphics = g
                            batch = SpriteBatch()
                        } catch (t: Throwable) {
                            capturedError = t
                            Gdx.app.exit()
                        }
                    }

                    private fun captureZones(
                        phaseTag: String,
                        s: SandboxSession,
                        g: SandboxGraphics,
                        b: SpriteBatch,
                        cam: OrthographicCamera,
                    ) {
                        val visH = g.projection.mapArea.height / g.projection.scale
                        val shots = mutableListOf<Pair<String, Position>>()
                        for (z in gallery.zones) {
                            val h = z.maxY - z.minY
                            val step = (visH * 0.72).coerceAtLeast(220.0)
                            val count = kotlin.math.ceil((h + 80.0) / step).toInt().coerceAtLeast(1)
                            if (count <= 1) {
                                shots += "$trackName-$phaseTag-z${z.zone.index}-${z.zone.name.lowercase()}.png" to Position(z.centerX, z.centerY)
                            } else {
                                for (i in 0 until count) {
                                    val frac = (i + 0.5) / count
                                    shots += "$trackName-$phaseTag-z${z.zone.index}-${z.zone.name.lowercase()}-p${i + 1}.png" to
                                        Position(z.centerX, z.minY + h * frac)
                                }
                            }
                        }
                        val fbW = Gdx.graphics.backBufferWidth
                        val fbH = Gdx.graphics.backBufferHeight
                        for ((fileName, center) in shots) {
                            g.projection.centerOn(center)
                            Gdx.gl.glClearColor(0.05f, 0.08f, 0.07f, 1f)
                            Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
                            b.projectionMatrix = cam.combined
                            b.begin()
                            g.drawTerrain(b, s.frame)
                            g.drawEntities(b, s.frame, null, emptySet())
                            b.end()
                            val outFile = outDir.resolve(fileName)
                            val pixmap = Pixmap.createFromFrameBuffer(0, 0, fbW, fbH)
                            try {
                                PixmapIO.writePNG(
                                    Gdx.files.absolute(outFile.toAbsolutePath().toString()),
                                    pixmap,
                                    Deflater.DEFAULT_COMPRESSION,
                                    true,
                                )
                            } finally {
                                pixmap.dispose()
                            }
                        }
                    }

                    override fun render() {
                        if (rendered || capturedError != null) {
                            Gdx.app.exit()
                            return
                        }
                        rendered = true
                        try {
                            val s = checkNotNull(session)
                            val g = checkNotNull(graphics)
                            val b = checkNotNull(batch)
                            val cam = OrthographicCamera().apply {
                                setToOrtho(false, 960f, 640f)
                                update()
                            }
                            captureZones("static", s, g, b, cam)
                            for (t in 0 until 89) {
                                s.tick(publishRenderFrame = true)
                            }
                            captureZones("live", s, g, b, cam)
                        } catch (t: Throwable) {
                            capturedError = t
                        } finally {
                            Gdx.app.exit()
                        }
                    }

                    override fun dispose() {
                        batch?.dispose()
                        graphics?.close()
                        session?.close()
                    }
                },
                config,
            )
            capturedError?.let { throw AssertionError("GL gallery render failed for $trackName", it) }
        } finally {
            tempMapDir.toFile().deleteRecursively()
        }
    }
}

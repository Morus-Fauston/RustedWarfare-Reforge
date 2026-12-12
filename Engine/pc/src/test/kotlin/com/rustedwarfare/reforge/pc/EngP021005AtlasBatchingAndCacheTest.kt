package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.badlogic.gdx.ApplicationAdapter
import com.badlogic.gdx.Gdx
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.OrthographicCamera
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.rustedwarfare.reforge.client.session.SandboxFrame
import com.rustedwarfare.reforge.client.render.SandboxGraphics
import com.rustedwarfare.reforge.client.render.SandboxRenderResources
import com.rustedwarfare.reforge.client.assets.VisualAssetSelection
import com.rustedwarfare.reforge.client.assets.VisualAssetSource
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.sim.InitResult
import com.rustedwarfare.reforge.core.sim.SimulationContext
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.benchmarks.UnitExhibitionGallery
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * ENG-P021-005 real GL atlas batching & PC cache-first verification:
 * 1. Renders the full 115-unit `reforge:core` UnitExhibitionGallery in a real offscreen GL window,
 *    verifying >= 85% reduction in entity GL textures and single-frame `SpriteBatch.renderCalls`,
 *    and confirming each unique shadow PNG is decoded exactly once (0 double-decodes).
 * 2. Verifies [PcVisualAssetService] hits the trusted disk cache on second prepare with zero
 *    re-cropping (`renderPassCount == 1`), while still rejecting forged cache outputs.
 */
@Tag("gl-visual")
class EngP021005AtlasBatchingAndCacheTest {

    @Test
    fun pc_visual_asset_service_skips_re_cropping_on_trusted_cache_hit_and_rejects_forgery() {
        VisualAssetTestFixture().use { fixture ->
            val service1 = fixture.service()
            val first = service1.prepare(fixture.root)
            assertEquals(1, service1.renderPassCount, "Cold prepare must run 1 crop/encode pass")

            // Second prepare with a fresh service instance against the untouched disk cache: zero re-crop!
            val service2 = fixture.service()
            val second = service2.prepare(fixture.root)
            assertEquals(first.generation, second.generation, "Second prepare must reuse existing generation")
            assertEquals(0, service2.renderPassCount, "Trusted disk cache hit must perform zero BufferedImage re-cropping")

            // Forging a cached output image + manifest + ready pointer must still be rejected and re-rendered
            val imagePath = first.outputs.getValue("body")
            val forged = BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB)
            forged.setRGB(0, 0, 0xff2040d0.toInt())
            forged.setRGB(1, 0, 0xff2040d0.toInt())
            assertTrue(ImageIO.write(forged, "png", imagePath.toFile()))
            val changed = Files.readAllBytes(imagePath)
            val manifestPath = first.generation.resolve("manifest.json")
            val readyPath = first.generation.parent.parent.resolve("ready.json")
            val parser = com.badlogic.gdx.utils.JsonReader()
            val manifest = parser.parse(Files.readString(manifestPath))
            val body = manifest.get("outputs").get("body")
            body.remove("bytes")
            body.addChild("bytes", com.badlogic.gdx.utils.JsonValue(changed.size.toLong()))
            body.remove("sha256")
            body.addChild("sha256", com.badlogic.gdx.utils.JsonValue(visualHash(changed)))
            val manifestBytes = manifest.toJson(com.badlogic.gdx.utils.JsonWriter.OutputType.json).toByteArray()
            Files.write(manifestPath, manifestBytes)
            val ready = parser.parse(Files.readString(readyPath))
            ready.remove("manifestSha256")
            ready.addChild("manifestSha256", com.badlogic.gdx.utils.JsonValue(visualHash(manifestBytes)))
            Files.writeString(readyPath, ready.toJson(com.badlogic.gdx.utils.JsonWriter.OutputType.json))

            val service3 = fixture.service()
            val repaired = service3.prepare(fixture.root)
            assertEquals(1, service3.renderPassCount, "Forged disk cache must fall back to full re-cropping")
            assertNotEquals(first.generation, repaired.generation)
            assertEquals(0xffff0000.toInt(), ImageIO.read(repaired.outputs.getValue("body").toFile()).getRGB(0, 0))
        }
    }

    @Test
    fun full_115_unit_exhibition_gallery_achieves_85_percent_plus_gl_texture_and_draw_call_reduction() {
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        val gallery = UnitExhibitionGallery.build(pack.units)
        val frame = DualTrackGalleryCaptureHarness.captureHeadlessFrames(
            scenario = gallery.scenario,
            captureTicks = listOf("static" to 1),
        ).single().frame
        val obs = frame.observation
        val phRoot = Files.createTempDirectory("p021-005-gl-batch-")
        try {
            val phVisuals = PcPlaceholderVisualAssets().prepare(
                VisualAssetSelection(VisualAssetSource.PLACEHOLDER, phRoot.resolve("missing")),
            )
            val boundResources = SandboxRenderResources.from(gallery.scenario).withVisuals(phVisuals)
            // Compute legacy unbatched baseline: every unit part loaded as its own Texture, and each drawn unit
            // flushing at least for body + shadow/turret/overlay transitions across 115+ units.
            val uniqueShadowPaths = boundResources.units.values
                .mapNotNull { it.shadowImagePath?.toAbsolutePath()?.normalize() }
                .toSet()
            var legacyUnpackedTextureCalls = 0
            for (u in boundResources.units.values) {
                legacyUnpackedTextureCalls++ // body
                if (u.deadImagePath != null) legacyUnpackedTextureCalls++
                if (u.backImagePath != null) legacyUnpackedTextureCalls++
                if (u.legImagePath != null) legacyUnpackedTextureCalls++
                if (u.footImagePath != null) legacyUnpackedTextureCalls++
                if (u.rotorImagePath != null) legacyUnpackedTextureCalls++
                if (u.shadowImagePath != null) legacyUnpackedTextureCalls++
                if (u.shieldImagePath != null) legacyUnpackedTextureCalls++
                if (u.leftWingImagePath != null) legacyUnpackedTextureCalls++
                if (u.rightWingImagePath != null) legacyUnpackedTextureCalls++
                if (u.arm1ImagePath != null) legacyUnpackedTextureCalls++
                if (u.arm2ImagePath != null) legacyUnpackedTextureCalls++
                if (u.slotOverlayImagePath != null) legacyUnpackedTextureCalls++
            }
            val drawnUnitsCount = obs.units.count { boundResources.units.getValue(it.typeId).isDrawn(it) }
            // Conservative legacy draw-call floor: each drawn unit in the unbatched loop binds >= 2 distinct
            // part textures + shader switches (body/turret/shadow/legs/wings), yielding >= drawnUnitsCount * 2 calls.
            val conservativeLegacyRenderCalls = drawnUnitsCount * 2

            val failure = AtomicReference<Throwable?>(null)
            val metrics = AtomicReference<String?>(null)
            val config = Lwjgl3ApplicationConfiguration().apply {
                setTitle("ENG-P021-005 GL Atlas Batch Test")
                setWindowedMode(1280, 720)
                setInitialVisible(false)
                setResizable(false)
                useVsync(false)
            }
            Lwjgl3Application(
                object : ApplicationAdapter() {
                    override fun create() {
                        try {
                            val graphics = SandboxGraphics.load(
                                resources = boundResources,
                                root = Path.of("."),
                                fullBattlefield = true,
                            )
                            val batch = SpriteBatch()
                            try {
                                val camera = OrthographicCamera(1280f, 720f)
                                camera.setToOrtho(false, 1280f, 720f)
                                camera.update()
                                Gdx.gl.glViewport(0, 0, 1280, 720)
                                Gdx.gl.glClearColor(0f, 0f, 0f, 1f)
                                Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)

                                batch.projectionMatrix = camera.combined
                                batch.begin()
                                graphics.drawEntities(batch, frame)
                                batch.end()

                                val renderCalls = batch.renderCalls
                                val entityTextures = graphics.entityGlTextureCount
                                val atlasPages = graphics.unitAtlasPageCount
                                val iconPages = graphics.iconAtlasPageCount
                                val standaloneTex = graphics.standaloneEntityTextureCount
                                val shadowDecodes = graphics.shadowPixmapDecodeCount

                                val texReduction = 1.0 - entityTextures.toDouble() / legacyUnpackedTextureCalls.toDouble()
                                val callReduction = 1.0 - renderCalls.toDouble() / conservativeLegacyRenderCalls.toDouble()

                                metrics.set(
                                    "ENG-P021-005 GL METRICS | drawnUnits=$drawnUnitsCount | " +
                                        "entityTextures=$entityTextures (atlasPages=$atlasPages, standalone=$standaloneTex, iconPages=$iconPages) vs legacy=$legacyUnpackedTextureCalls " +
                                        "(reduction=${"%.1f".format(texReduction * 100)}%) | " +
                                        "renderCalls=$renderCalls vs conservativeLegacy>=$conservativeLegacyRenderCalls " +
                                        "(reduction=${"%.1f".format(callReduction * 100)}%) | " +
                                        "shadowDecodes=$shadowDecodes uniqueShadows=${uniqueShadowPaths.size}",
                                )

                                assertTrue(
                                    texReduction >= 0.85,
                                    "Expected >= 85% GL texture reduction, got ${texReduction * 100}% ($entityTextures vs $legacyUnpackedTextureCalls)",
                                )
                                assertTrue(
                                    callReduction >= 0.85,
                                    "Expected >= 85% SpriteBatch.renderCalls reduction, got ${callReduction * 100}% ($renderCalls vs $conservativeLegacyRenderCalls)",
                                )
                                assertEquals(
                                    uniqueShadowPaths.size,
                                    shadowDecodes,
                                    "Every unique shadow PNG must be decoded exactly once (zero double-decode)",
                                )
                                assertTrue(iconPages in 1..2, "Composite unit icons should pack into 1-2 Linear atlas pages, got $iconPages")
                            } finally {
                                batch.dispose()
                                graphics.close()
                            }
                        } catch (t: Throwable) {
                            failure.set(t)
                        } finally {
                            Gdx.app.exit()
                        }
                    }
                },
                config,
            )
            failure.get()?.let { throw it }
            println(metrics.get())
            assertTrue(metrics.get() != null)
        } finally {
            phRoot.toFile().deleteRecursively()
        }
    }
}

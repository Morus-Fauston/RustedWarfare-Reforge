package com.rustedwarfare.reforge.pc

import org.junit.jupiter.api.Tag

import com.rustedwarfare.reforge.client.render.SandboxRenderResources
import com.rustedwarfare.reforge.client.assets.VisualAssetSelection
import com.rustedwarfare.reforge.client.assets.VisualAssetSource
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.sim.benchmarks.UnitExhibitionGallery
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Tag("gl-visual")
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
                    arrayOf("--mode", "sandbox", "--original-assets", steamRoot.toString()),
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

        val phRoot = Files.createTempDirectory("p019-009-gl-ph-")
        val steamRoot = Path.of("E:/SteamLibrary/steamapps/common/Rusted Warfare")
        val hasSteamOriginal = Files.isRegularFile(steamRoot.resolve("game-lib.jar"))
        val origFixture = if (hasSteamOriginal) ResourceImagePackApplicationFixture() else null
        var phFuture: CompletableFuture<com.rustedwarfare.reforge.client.assets.PreparedVisualAssets>? = null
        var origFuture: CompletableFuture<com.rustedwarfare.reforge.client.assets.PreparedVisualAssets>? = null
        try {
            // Overlap independent content/simulation work with placeholder & original visual preparation.
            phFuture = CompletableFuture.supplyAsync {
                PcPlaceholderVisualAssets().prepare(
                    VisualAssetSelection(VisualAssetSource.PLACEHOLDER, phRoot.resolve("missing")),
                )
            }
            origFuture = origFixture?.let { fixture ->
                CompletableFuture.supplyAsync {
                    val options = WindowsLaunchOptions.parse(
                        arrayOf("--mode", "sandbox", "--original-assets", steamRoot.toString()),
                        fixture.root,
                    )
                    val settings = PcVisualAssetSettings(fixture.store, fixture.cache, fixture.root, options)
                    settings.prepare(settings.initialSelection)
                }
            }
            val pack = loadCorePack()
            val gallery = UnitExhibitionGallery.build(pack.units)
            val snapshots = DualTrackGalleryCaptureHarness.captureHeadlessFrames(
                scenario = gallery.scenario,
                captureTicks = listOf("static" to 1, "live" to 90),
            )
            val tracks = ArrayList<GalleryTrackVisuals>(2)
            tracks += GalleryTrackVisuals("placeholder", phFuture.join())
            if (origFuture != null) {
                tracks += GalleryTrackVisuals("original", origFuture.join())
            }
            DualTrackGalleryCaptureHarness.renderTracksSingleWindow(
                gallery = gallery,
                snapshots = snapshots,
                tracks = tracks,
                outDir = outDir,
                windowTitle = "P019-009 Final Gallery Dual-Track",
            ) { trackName, phaseTag, z, partIndex, partCount ->
                if (partCount <= 1) {
                    "$trackName-$phaseTag-z${z.zone.index}-${z.zone.name.lowercase()}.png"
                } else {
                    "$trackName-$phaseTag-z${z.zone.index}-${z.zone.name.lowercase()}-p${partIndex + 1}.png"
                }
            }
        } finally {
            runCatching { phFuture?.join() }
            runCatching { origFuture?.join() }
            origFixture?.close()
            phRoot.toFile().deleteRecursively()
        }
    }
}

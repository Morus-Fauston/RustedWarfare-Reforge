package com.rustedwarfare.reforge.pc

import com.badlogic.gdx.Gdx
import com.badlogic.gdx.graphics.GL20
import com.badlogic.gdx.graphics.Pixmap
import com.badlogic.gdx.graphics.g2d.SpriteBatch
import com.rustedwarfare.reforge.client.render.*
import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.session.LoadedSandbox
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import org.junit.jupiter.api.Tag
import java.nio.file.Path
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

@Tag("gl-visual")
class ModTextureBudgetVisualTest {
    @Test fun resumeKeepsSmallJsonPackDynamicAndBaseResident() = MenuGlHarness.run {
        val fixtures = MenuGlHarness.repo.resolve("SimulationTest/public/inputs")
        val root = fixtures.resolve("three-format-tanks/ini")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(
            ContentLoader.loadContentPack(fixtures.resolve("content-packs/amber-scouts-json"))).value
        val choice = ContentPackChoice(pack, "amber_scout")
        val scene = contentPackScenario(root, choice)
        val resources = SandboxRenderResources.from(scene)
        val raw = resources.withUnits(resources.units + ("resident" to resources.units.getValue("amber_scout").copy(preload = true)))
        val loaded = LoadedSandbox(scene, null, raw, contentPack = choice)
        SandboxGraphics.load(loaded, root).use { original ->
            assertEquals(pack.units.keys, original.dynamicUnitIds())
            raw.rememberOwnership(original)
        }
        SandboxGraphics.load(raw.resolveTileAtlases(), root).use { resumed ->
            assertEquals(pack.units.keys, resumed.dynamicUnitIds())
            val dynamic = checkNotNull(resumed.atlases.dynamic)
            dynamic.budget.limit = 1
            dynamic.endFrame()
            dynamic.endFrame()
            assertEquals(setOf("resident"), resumed.atlases.units.keys)
        }
    }

    @Test fun liveParticleProtectsItsOwnStripButNotOtherEffectGroups(@TempDir root: Path) = MenuGlHarness.run {
        val source = SandboxRenderResources.from(ModMechScene.prepare(root))
        val image = source.units.getValue("sentinel")
        val mixed = source.withUnits(source.units + ("other" to image.copy(spawned = false)))
        SandboxGraphics.load(mixed, MenuGlHarness.repo, fullBattlefield = true).use { graphics ->
            val store = graphics.atlases
            val dynamic = assertNotNull(store.dynamic)
            val particle = BoundedModEffectPool(store)
            val flash = image.visuals!!.effects.getValue("flash")
            val retained = store.strips.getValue(checkNotNull(flash.image))[0].texture
            particle.spawn(flash, 0f, 100f, 100f, 0f, null)
            store.ensure("other")
            val cold = store.units.getValue("other").texture
            dynamic.budget.limit = 1
            dynamic.endFrame(true)
            val batch = SpriteBatch()
            try {
                repeat(3) {
                    batch.begin()
                    particle.draw(batch, graphics.projection, 0f, emptyMap(), true)
                    particle.draw(batch, graphics.projection, 0f, emptyMap(), false)
                    batch.end()
                    dynamic.particlesDrawn()
                    dynamic.endFrame(particle.count > 0)
                    assertTrue(retained.textureObjectHandle != 0)
                    assertEquals(0, cold.textureObjectHandle)
                    assertEquals(GL20.GL_NO_ERROR, Gdx.gl.glGetError())
                }
                particle.clear()
                dynamic.endFrame()
                assertEquals(0L, dynamic.budget.bytes)
            } finally { batch.dispose() }
        }
    }

    @Test fun evictionReuploadsIdenticalPixelsAtBatchBoundaries(@TempDir root: Path) = MenuGlHarness.run {
        val resources = SandboxRenderResources.from(ModMechScene.prepare(root))
        val mixed = resources.withUnits(resources.units + ("resident" to resources.units.getValue("sample").copy(preload = true)))
        val graphics = SandboxGraphics.load(mixed, MenuGlHarness.repo, fullBattlefield = true)
        val store = graphics.atlases
        val dynamic = assertNotNull(store.dynamic)
        val budget = dynamic.budget
        val main = store.units.getValue("resident").texture
        val batch = SpriteBatch()
        val first = store.units.getValue("sentinel").texture
        val terrainCount = store.loadedTerrainTextureCount
        fun checkTotals() {
            val all = store.extraAtlases.flatMap { it.textures.toList() } + store.ownedTextures.filter { it !== main }.drop(terrainCount)
            assertEquals(budget.bytes, all.sumOf { it.width * 4L * it.height })
        }
        fun draw(): IntArray {
            Gdx.gl.glClearColor(0f, 0f, 0f, 1f)
            Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT)
            batch.begin()
            store.ensure("sentinel", batch)
            batch.draw(store.units.getValue("sentinel"), 0f, 0f, 160f, 136f)
            store.ensure("ship1", batch)
            assertTrue(store.units.getValue("sentinel").texture.textureObjectHandle != 0)
            batch.end()
            val pixels = Pixmap.createFromFrameBuffer(0, 0, 160, 136)
            try {
                return IntArray(160 * 136) { pixels.getPixel(it % 160, it / 160) }
                    .also { assertTrue(it.distinct().size > 3) }
            } finally { pixels.dispose() }
        }
        try {
            assertEquals(256L shl 20, budget.limit)
            assertEquals(setOf("resident", "sentinel", "shield"), store.units.keys)
            checkTotals()
            val before = draw()
            checkTotals()
            budget.limit = 1
            dynamic.endFrame()
            assertTrue(first.textureObjectHandle != 0)
            store.ensure("ship1")
            dynamic.endFrame()
            assertEquals(0, first.textureObjectHandle)
            assertFalse("sentinel" in store.units || "shield" in store.bodies)
            assertTrue(main.textureObjectHandle != 0)
            checkTotals()
            dynamic.endFrame()
            assertEquals(0L, budget.bytes)
            val after = draw()
            assertContentEquals(before, after)
            assertTrue(main === store.units.getValue("resident").texture)
            store.ensure("titan")
            val giant = store.units.getValue("titan")
            assertTrue(giant.texture.width <= 2048 && giant.regionWidth == 1600)
            checkTotals()
            assertEquals(GL20.GL_NO_ERROR, Gdx.gl.glGetError())
            println("reloaded=${budget.bytes} sampled=${giant.texture.width} logical=${giant.regionWidth}")
        } finally {
            batch.dispose()
            graphics.close()
        }
        assertEquals(0L, budget.bytes)
        assertEquals(0, main.textureObjectHandle)
    }
}

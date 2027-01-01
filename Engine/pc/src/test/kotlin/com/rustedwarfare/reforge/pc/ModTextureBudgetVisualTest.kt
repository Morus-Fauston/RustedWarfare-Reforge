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
import java.nio.file.Files
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.core.sim.Position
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

    @Test fun concurrentDefaultShotsKeepTheirOwnAtlasUnderPressure(@TempDir root: Path) = MenuGlHarness.run {
        val base = ModMechScene.prepare(root)
        fun install(unit: String, sprite: String) {
            val sheet = Files.createDirectory(root.resolve(unit))
            Files.copy(root.resolve(sprite), sheet.resolve("1.png"))
            Files.copy(root.resolve("pod.png"), sheet.resolve("pod.png"))
            val ini = root.resolve("$unit.ini")
            Files.writeString(ini, Files.readString(ini)
                .replace("image: pod.png", "image: $unit/pod.png")
                .replace("[projectile_1]", "[projectile_1]\nimage: $unit/1.png")
                .replace("speed: 10", "speed: 3"))
        }
        install("one", "arm.png")
        install("two", "gun.png")
        val pack = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(root)).value
        val scene = base.copy(unitDefinitions = pack.units, units = base.units.map {
            if (it.unitId == "beta") it.copy(position = Position(270.0, 160.0)) else it
        })
        SandboxSession(scene).use { live ->
            for (tick in 0..120) {
                live.tick()
                if (live.observation.projectiles.size >= 2) break
            }
            val shots = live.observation.projectiles
            assertEquals(2, shots.size)
            val keys = shots.map { assertNotNull(it.appearance.imageKey) }
            assertEquals(2, keys.distinct().size)
            val raw = SandboxRenderResources.from(scene)
            val ids = listOf("sentinel", "shield")
            val expected = ids.map { raw.units.getValue(it).projectileImages.keys.single() }
            assertEquals(expected.toSet(), keys.toSet())
            assertTrue(keys.all { it.startsWith("shot:") && it.length == 69 })
            val alias = raw.units.getValue("sentinel").copy(spawned = false)
            val resources = raw.withUnits(raw.units + ("alias" to alias))
            SandboxGraphics.load(resources, MenuGlHarness.repo, fullBattlefield = true).use { graphics ->
                val store = graphics.atlases
                val dynamic = assertNotNull(store.dynamic)
                val hosts = ids.map { store.units.getValue(it).texture }
                assertNotSame(hosts.first(), hosts.last())
                store.ensure("ship1")
                val cold = store.units.getValue("ship1").texture
                dynamic.budget.limit = 1
                dynamic.endFrame()
                val batch = SpriteBatch()
                try {
                    batch.begin()
                    dynamic.ensureProjectiles(live.frame, batch)
                    batch.end()
                    val aliasTexture = store.units.getValue("alias").texture
                    dynamic.endFrame()
                    assertEquals(0, cold.textureObjectHandle)
                    assertTrue(aliasTexture.textureObjectHandle != 0)
                    for (i in ids.indices) {
                        val region = assertNotNull(graphics.specialVisuals.resolveProjectileRegion(expected[i]))
                        assertSame(hosts[i], region.texture)
                    }
                    assertTrue(hosts.all { it.textureObjectHandle != 0 })
                    dynamic.endFrame()
                    assertTrue(hosts.all { it.textureObjectHandle == 0 })
                    assertEquals(0, aliasTexture.textureObjectHandle)
                } finally { batch.dispose() }
            }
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
            val persistent = assertNotNull(graphics.modRenderer).pool
            persistent.spawn(flash, 0f, 80f, 70f, 0f, null)
            assertTrue(persistent.count > 0)
            graphics.resetAfterSeek()
            assertEquals(0, persistent.count)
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

package com.rustedwarfare.reforge.client

import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.assets.UiTheme
import com.rustedwarfare.reforge.client.outgame.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class PickerStreamTest {
    @Test
    fun continuousBlueprintMotion() {
        DynamicMapBackdrop(Skin(), { UiTheme.BONE }, deepScrimProvider = { false }).use { bg ->
            repeat(720) {
                val x = bg.panX
                val y = bg.panY
                bg.act(1f / 120)
                assertTrue(bg.panX < x && bg.panX > x - 0.1f)
                assertTrue(bg.panY < y && bg.panY > y - 0.1f)
            }
        }
    }

    @Test
    fun scrollReusesWarmRowsAndEvictsByAccess() {
        val main = Thread.currentThread()
        val loads = AtomicInteger()
        val released = mutableListOf<Int>()
        val freed = AtomicInteger()
        val sync = AtomicInteger()
        val cache = PickerStream<Int, Int, Int>(
            128,
            load = {
                if (Thread.currentThread() === main) sync.incrementAndGet()
                loads.incrementAndGet()
                it
            },
            discard = { freed.incrementAndGet() },
            upload = { check(Thread.currentThread() === main); it },
            release = { check(Thread.currentThread() === main); released += it },
        )
        fun awaitUploads(n: Int) {
            val end = System.nanoTime() + 5_000_000_000L
            while (cache.uploads < n && System.nanoTime() < end) {
                val before = cache.uploads
                cache.pump()
                assertTrue(cache.uploads - before in 0..1)
                Thread.yield()
            }
            assertEquals(n, cache.uploads)
        }
        cache.use {
            repeat(128) { cache.request(it) }
            awaitUploads(128)
            repeat(6) {
                for (i in 0..127) assertEquals(i, cache[i])
                for (i in 127 downTo 0) assertEquals(i, cache[i])
            }
            assertEquals(128, loads.get())
            cache.request(128)
            awaitUploads(129)
            assertEquals(listOf(127), released)
            assertNull(cache[127])
            assertEquals(0, cache[0])
            assertEquals(0, sync.get())
        }
        cache.close()
        assertEquals(129, freed.get())
        assertEquals((0..128).toList(), released.sorted())
    }

    @Test
    fun leavingWhileDecodingDiscardsPendingAndLateImages() {
        val seen = CountDownLatch(1)
        val freed = CountDownLatch(2)
        val unblock = CountDownLatch(1)
        val cache = PickerStream<Int, Int, Int>(
            128,
            load = {
                if (it == 2) {
                    seen.countDown()
                    try { unblock.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { /* simulate non-cancellable decode */ }
                }
                it
            },
            discard = { freed.countDown() },
            upload = { error("upload after page exit") },
            release = { error("no texture") },
        )
        cache.request(1)
        cache.request(2)
        assertTrue(seen.await(5, TimeUnit.SECONDS))
        cache.close()
        unblock.countDown()
        assertTrue(freed.await(5, TimeUnit.SECONDS))
        cache.pump()
        assertEquals(0, cache.uploads)
    }

    @Test
    fun unchangedCatalogKeepsLazyMetadataAndReplacementInvalidatesIt(@org.junit.jupiter.api.io.TempDir root: java.nio.file.Path) {
        val dir = java.nio.file.Files.createDirectories(root.resolve("assets/maps/skirmish"))
        val tmx = dir.resolve("[p2]Island (2p).tmx")
        fun replace(name: String) {
            val bytes = checkNotNull(javaClass.getResourceAsStream("/maps/skirmish/$name.tmx")).use { it.readBytes() }
            java.nio.file.Files.write(tmx, bytes)
        }
        fun entry() = OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, root, null)
            .single { !it.id.startsWith("official:") }
        try {
            replace("river_crossing")
            OutGameMapCatalog.invalidateCache()
            var checks = 0
            assertFailsWith<java.util.concurrent.CancellationException> {
                OutGameMapCatalog.entries(MapPickerFilter.SKIRMISH, root, null) { ++checks == 3 }
            }
            val io = PickerIo.current
            val lookups = io.lookups
            val parses = io.parses
            val before = entry()
            assertTrue(io.lookups > lookups)
            assertEquals(parses, io.parses)
            assertFalse(before.selectable)
            assertSame(before, entry())
            assertSame(before.spawnPointsNormalized, entry().spawnPointsNormalized)
            assertTrue(before.selectable)
            assertEquals(parses + 1, io.parses)
            replace("ring_atoll")
            val after = entry()
            assertNotSame(before, after)
            assertNotSame(before.mapDefinition, after.mapDefinition)
            assertSame(after, entry())
        } finally {
            OutGameMapCatalog.invalidateCache()
        }
    }

    @Test
    fun fallbackBufferHasExactlyTheDeclaredPixelCount() {
        for ((w, h) in listOf(80 to 10, 10 to 80)) {
            val map = com.rustedwarfare.reforge.core.content.MapDefinition(
                widthTiles = w, heightTiles = h, tileWidth = 20, tileHeight = 20,
                tileSets = emptyList(), groundGids = IntArray(w * h),
                blocking = com.rustedwarfare.reforge.core.content.BlockingGrid(w, h, BooleanArray(w * h)),
            )
            val result = RealBiomeMapPreviewSynthesizer.synthesizeRgbaBuffer(map, 256, UiTheme.BONE)
            assertFalse(result.usedTilesetSampling)
            assertEquals(32, minOf(result.width, result.height))
            assertEquals(result.width * result.height, result.pixels.size)
        }
    }
}

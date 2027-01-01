package com.rustedwarfare.reforge.client

import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import com.rustedwarfare.reforge.client.render.SandboxRenderResources
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.client.assets.ModLoadJournal
import com.rustedwarfare.reforge.client.render.ModTextureBudgetPool
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class ModRecoveryTest {
    @Test fun crossSeaCoreVisualsStayOnResidentAtlas() {
        val core = (ContentLoader.loadBuiltInCoreContentSet() as ContentResult.Success).value
        val scenario = ScenarioCatalog.crossSea.buildScenario(core.units).copy(unitDefinitions = core.units)
        val raw = SandboxRenderResources.from(scenario)
        val bound = raw.withPackOwnership(ContentPackChoice(core, "builder"))
        assertEquals(core.units.keys, bound.units.keys)
        assertEquals(emptySet(), bound.units.filterValues { !it.preload }.keys)
    }

    @Test fun durableSelectionIsSeparateFromCrashMarker(@TempDir dir: Path) {
        val store = UserSettingsStore(dir.resolve("settings.json"))
        val original = store.update { it.copy(enabledContentPacks = listOf("mine", "reforge:core"),
            knownContentPackPaths = mapOf("mine" to "test/内容包")) }
        val bytes = Files.readAllBytes(store.file)
        val journal = ModLoadJournal(dir)
        val entries = listOf(ModLoadJournal.Item("mine", "自定义包", "test/内容包"))
        journal.begin(entries)
        val cold = ModLoadJournal(dir)
        assertEquals(entries, cold.consume()!!.items)
        assertEquals(entries, ModLoadJournal(dir).consume()!!.items)
        assertContentEquals(bytes, Files.readAllBytes(store.file))
        assertEquals(original.enabledContentPacks, UserSettingsStore(store.file).effective.enabledContentPacks)
        journal.begin(entries)
        journal.finish()
        assertNull(cold.consume())
        Files.write(dir.resolve("mod-load.journal"), byteArrayOf(0))
        assertTrue(cold.consume()!!.items.isEmpty())
        assertTrue(ModLoadJournal(dir).consume()!!.items.isEmpty())
    }

    @Test fun releaseFailuresDoNotSkipRemainingTextures() {
        val pool = ModTextureBudgetPool(128)
        var attempted = 0
        repeat(3) { i -> pool.add("unit$i", 64) { attempted++; error("dispose$i") } }
        val failure = assertFailsWith<IllegalStateException> { pool.clear() }
        assertEquals(3, attempted)
        assertEquals(2, failure.suppressed.size)
        assertEquals(0L, pool.bytes)
    }

    @Test fun coldestFirstAndNoDisposalOfQueuedSprites() {
        assertEquals(256L shl 20, ModTextureBudgetPool.limit(false))
        assertEquals(128L shl 20, ModTextureBudgetPool.limit(true))
        val pool = ModTextureBudgetPool(128)
        val gone = mutableListOf<String>()
        fun add(id: String) = pool.add(id, 64L) { gone += id }
        add("a")
        pool.endFrame()
        add("b")
        pool.endFrame()
        pool.touch("a")
        add("c")
        pool.endFrame()
        assertEquals(listOf("b"), gone)
        assertEquals(128, pool.bytes)
        pool.touch("a")
        pool.touch("c")
        add("d")
        pool.endFrame()
        assertEquals(192, pool.bytes)
        pool.endFrame()
        assertEquals(128, pool.bytes)
        pool.clear()
        assertEquals(0, pool.bytes)
        assertEquals(4, gone.distinct().size)
        assertEquals(4, gone.size)
    }
}

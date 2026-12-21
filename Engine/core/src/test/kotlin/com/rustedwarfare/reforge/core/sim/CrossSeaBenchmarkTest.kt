package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import kotlin.test.*

class CrossSeaBenchmarkTest {
    @Test fun sixAiSeatsShareTwoBanksAndAnIslandEconomy() {
        val entry = assertNotNull(ScenarioCatalog.byId("cross-sea-3v3"))
        val defs = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value.units
        val scene = entry.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(defs))
        assertEquals(6, entry.playerCount)
        assertEquals(entry.startingUnitCount, scene.units.size)
        assertEquals(listOf(3, 3), scene.players.groupBy { it.teamId }.values.map { it.size })
        assertTrue(scene.players.all { it.control == PlayerControl.AI })
        assertEquals(TerrainRetention.MEMORY, scene.automaticVision?.retention)
        assertEquals(scene.players.associate { it.playerId to 4000L }, scene.economyContract?.initialBalances)
        val map = entry.buildMap()
        assertTrue(map.isResourcePool(map.widthTiles / 2, map.heightTiles / 2))
        assertTrue(map.blocking.isBlocked(map.widthTiles / 3, map.heightTiles / 2))
        val result = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(result, result.toString()).context
        try {
            repeat(64) { ctx.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            assertEquals(63L, ctx.observe().stepIndex) // Last committed index of steps 0..63.
        } finally {
            ctx.close()
        }
    }
}

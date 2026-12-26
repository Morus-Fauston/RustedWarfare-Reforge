package com.rustedwarfare.reforge.core.sim.replay

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.*
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class EngP041008CoreHotAnchorCatchupAndWorldIdsTest {
    @TempDir lateinit var temp: Path

    private fun testMap(widthTiles: Int = 16, heightTiles: Int = 16, fillGid: Int = 1): MapDefinition {
        val total = widthTiles * heightTiles
        return MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { fillGid },
            blocking = BlockingGrid(widthTiles, heightTiles, BooleanArray(total)),
            waterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(total) { true }),
            hoverBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(total)),
            overCliffBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(total)),
            overCliffWaterBlockingOverride = BlockingGrid(widthTiles, heightTiles, BooleanArray(total)),
            mapProperties = mapOf("disableAi" to "true"),
        )
    }

    private fun minimalScenario(
        subWorlds: List<ScenarioSubWorld> = emptyList(),
        defaultWorldId: String = Scenario.DEFAULT_SUB_WORLD_ID,
    ): Scenario {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val unitType = pack.units.keys.first { pack.units.getValue(it).construction == null }
        val map = subWorlds.firstOrNull { it.worldId == defaultWorldId }?.map ?: testMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "1"),
            Player("p2", PlayerControl.AI, "2"),
        )
        val units = listOf(
            UnitSpawn("u1", "p1", unitType, Position(70.0, 70.0), heading = 0.0, worldId = defaultWorldId),
            UnitSpawn("u2", "p2", unitType, Position(250.0, 250.0), heading = 0.0, worldId = subWorlds.lastOrNull()?.worldId ?: defaultWorldId),
        )
        return Scenario(
            scenarioId = "mini-replay-scene",
            map = map,
            unitDefinitions = pack.units,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(pathPointRadius = 10.0, targetRadius = 10.0),
            combatContract = CombatContract(
                worldSeed = 41008,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("u1" to 10L, "u2" to 11L),
                nextObjectId = 30L,
            ),
            economyContract = EconomyContract(players.associate { it.playerId to 5_000L }),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(pack.units).associateWith {
                    pack.units.getValue(it).construction?.price ?: pack.units.getValue(it).build?.price ?: 500L
                },
            ),
            subWorlds = subWorlds,
            defaultWorldId = defaultWorldId,
        )
    }

    @Test
    fun reopenCatchupFromInitialMinusOneTo2000Collects899And1799HotAnchorsAndCapsAtSix() {
        val scene = minimalScenario()
        val id = ReplayIdentity("v0.11.23", "a".repeat(64), "map:mini.tmx")
        // Record 2,050 steps with interval = 14_400 so ZERO persistent file anchors exist in the tape!
        val tape = OfflineSandboxHost(scene).use { host ->
            val recorder = ReplayRecorder(host, id, interval = 14_400, seed = 99L)
            for (step in 0L..2050L) {
                host.advance(Step(step, 1.0, "sim-tick"), false)
                recorder.committed()
            }
            recorder.snapshot()
        }
        assertTrue(tape.anchors.isEmpty(), "Fixture must contain zero persistent file anchors")

        ReplayDriver(tape, scene.map, scene.unitDefinitions).use { initial ->
            assertEquals(-1L, initial.currentStep)
            // Seek directly from -1 to non-boundary step 2000 -> must cross and collect 899 and 1799!
            initial.reopenAt(
                targetStep = 2000L,
                hotAnchors = emptyList(),
                collectHotAnchorInterval = 900L,
                collectHotAnchorCapacity = 6,
            ).use { caughtUp ->
                assertEquals(2000L, caughtUp.currentStep)
                val collected = caughtUp.capturedHotAnchors
                assertEquals(listOf(899L, 1799L), collected.map { it.step })
                // Reopen back to 1850 using collected hot anchors -> restores directly from 1799!
                caughtUp.reopenAt(1850L, collected).use { back ->
                    assertEquals(1799L, back.restoredFromHotAnchorStep)
                    assertEquals(1850L, back.currentStep)
                }
            }

            // Verify capacity cap (e.g. interval=250 across 2010 steps crosses 8 boundaries: 249..1999 -> keeps latest 6)
            initial.reopenAt(
                targetStep = 2010L,
                hotAnchors = emptyList(),
                collectHotAnchorInterval = 250L,
                collectHotAnchorCapacity = 6,
            ).use { capped ->
                assertEquals(listOf(749L, 999L, 1249L, 1499L, 1749L, 1999L), capped.capturedHotAnchors.map { it.step })
            }
        }
    }

    @Test
    fun headerHasLaunchMatchesTerrainTapeInspectsWorldIdsAndCorruptFrameThrowsReplayFailure() {
        val base = minimalScenario()
        val otherMap = testMap(widthTiles = 20, heightTiles = 16, fillGid = 2)
        val mwScene = minimalScenario(
            subWorlds = listOf(
                ScenarioSubWorld("surface", base.map, wakeOnEnter = false),
                ScenarioSubWorld("bunker", otherMap, wakeOnEnter = true),
            ),
            defaultWorldId = "surface",
        )
        val idSingle = ReplayIdentity("v0.11.23", "b".repeat(64), "tmx:mini.tmx")
        val singleNoLaunch = OfflineSandboxHost(base).use { host ->
            val rec = ReplayRecorder(host, idSingle, interval = 14_400)
            for (s in 0L..25L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        assertFalse(singleNoLaunch.header.hasLaunch)
        assertTrue(singleNoLaunch.header.matches(base.map))
        assertFalse(singleNoLaunch.header.matches(otherMap))
        assertEquals(setOf("main"), singleNoLaunch.inspectWorldIds())

        val idMw = ReplayIdentity("v0.11.23", "c".repeat(64), "map:dual.map")
        val mwWithLaunch = OfflineSandboxHost(mwScene).use { host ->
            val rec = ReplayRecorder(host, idMw, interval = 14_400) { string("launch-payload") }
            host.advance(Step(0L, 1.0, "sim-tick"), false)
            rec.committed()
            rec.snapshot()
        }
        assertTrue(mwWithLaunch.header.hasLaunch)
        assertTrue(mwWithLaunch.header.matches(mwScene))
        assertEquals(setOf("surface", "bunker"), mwWithLaunch.inspectWorldIds())

        // Anchor-only tape (initial empty, resumed mid-match) also inspects exact worldIds
        val mwAnchorOnly = OfflineSandboxHost(mwScene).use { host ->
            host.advance(Step(0L, 1.0, "sim-tick"), false)
            val rec = ReplayRecorder(host, idMw, interval = 10)
            host.advance(Step(1L, 1.0, "sim-tick"), false)
            rec.committed()
            rec.snapshot()
        }
        assertTrue(mwAnchorOnly.initial.isEmpty())
        assertEquals(setOf("surface", "bunker"), mwAnchorOnly.inspectWorldIds())

        // Corrupt late-frame payload with valid outer envelope throws ReplayFailure on reopenAt leaving initial driver healthy
        val badFrames = singleNoLaunch.frames + ReplayFrame(15L, "p1", "move", byteArrayOf(0x01, 0x02))
        val corruptLateTape = ReplayTape(
            singleNoLaunch.identity,
            singleNoLaunch.terrainHash,
            singleNoLaunch.seed,
            singleNoLaunch.lastStep,
            byteArrayOf(),
            singleNoLaunch.initial,
            badFrames,
            singleNoLaunch.anchors,
        )
        ReplayDriver(corruptLateTape, base.map, base.unitDefinitions).use { driver ->
            driver.fastForwardTo(10L)
            assertEquals(10L, driver.currentStep)
            assertFailsWith<ReplayFailure> {
                driver.reopenAt(20L, emptyList(), collectHotAnchorInterval = 5L)
            }
            // Original driver remains un-failed at step 10!
            assertFalse(driver.isFailed)
            assertEquals(10L, driver.currentStep)
            driver.advance(false)
            assertEquals(11L, driver.currentStep)
        }
    }
}

package com.rustedwarfare.reforge.client.replay

import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.ActionResult
import com.rustedwarfare.reforge.core.sim.CombatContract
import com.rustedwarfare.reforge.core.sim.CoordinateModel
import com.rustedwarfare.reforge.core.sim.EconomyContract
import com.rustedwarfare.reforge.core.sim.MaintenanceContract
import com.rustedwarfare.reforge.core.sim.MoveAction
import com.rustedwarfare.reforge.core.sim.MovementContract
import com.rustedwarfare.reforge.core.sim.OfflineSandboxHost
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.Step
import com.rustedwarfare.reforge.core.sim.TimeModel
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayFailure
import com.rustedwarfare.reforge.core.sim.replay.ReplayHotAnchor
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import com.rustedwarfare.reforge.core.sim.replay.ReplayTape
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.zip.CRC32
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngP041011HotAnchorDrainQuotaTest {
    private fun minimalFastScenario(): Scenario {
        val pack = (ContentLoader.loadBuiltInCorePack() as ContentResult.Success).value
        val unitType = "c_tank"
        val w = 16
        val h = 16
        val total = w * h
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(w, h, BooleanArray(total)),
            waterBlockingOverride = BlockingGrid(w, h, BooleanArray(total) { true }),
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(total)),
            overCliffBlockingOverride = BlockingGrid(w, h, BooleanArray(total)),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, BooleanArray(total)),
            mapProperties = mapOf("disableAi" to "true"),
        )
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "1"),
            Player("p2", PlayerControl.AI, "2"),
        )
        val spawns = listOf(
            UnitSpawn("unit_alpha", "p1", unitType, Position(60.0, 60.0), heading = 0.0),
            UnitSpawn("unit_beta", "p2", unitType, Position(260.0, 260.0), heading = 180.0),
        )
        return Scenario(
            scenarioId = "p041-011-hot-anchor-quota",
            map = map,
            unitDefinitions = pack.units,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("public.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("public.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(pathPointRadius = 10.0, targetRadius = 10.0),
            combatContract = CombatContract(
                worldSeed = 41011,
                initialFrameCounter = -1,
                unitObjectIds = mapOf("unit_alpha" to 1L, "unit_beta" to 2L),
                nextObjectId = 20L,
            ),
            economyContract = EconomyContract(mapOf("p1" to 4_000L, "p2" to 4_000L)),
            maintenanceContract = MaintenanceContract(
                MaintenanceContract.requiredBuildingTypeIds(pack.units).associateWith {
                    pack.units.getValue(it).construction?.price ?: pack.units.getValue(it).build?.price ?: 500L
                },
            ),
        )
    }

    @Test
    fun longReplaySeekTo5400ThenForwardTo10800DrainsDriverQueueAndCapsCombinedDistinctSnapshotsAtSix() {
        val scene = minimalFastScenario()
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "a".repeat(64), "map:quota.tmx")
        // Record 11,000 steps (> 10,800) with standard 14,400-step persistent anchor interval (0 file anchors).
        val tape = OfflineSandboxHost(scene).use { host ->
            val recorder = ReplayRecorder(host, id, interval = 14_400)
            for (s in 0L..10_999L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                recorder.committed()
            }
            recorder.snapshot()
        }
        assertTrue(tape.keySteps.isEmpty(), "Standard 14,400-step interval over 11,000 steps must create zero file anchors")

        ReplayPlaybackController(ReplayDriver(tape, scene.map, scene.unitDefinitions)).use { controller ->
            assertEquals(-1L, controller.driver.currentStep)

            // 1) Seek from -1 to 5,400: crosses and captures 899..5,399 (6 hot anchors).
            val seekRes = controller.seekTo(5_400L)
            assertEquals(5_400L, seekRes.targetStep)
            assertEquals(listOf(899L, 1799L, 2699L, 3599L, 4499L, 5399L), controller.hotAnchorSteps())

            val oldSixSnapshots = Collections.newSetFromMap(IdentityHashMap<ReplayHotAnchor, Boolean>()).apply {
                addAll(controller.retainedHotAnchorsForTest())
            }
            assertEquals(6, oldSixSnapshots.size)

            // 2) Continue normal playback through 10,800: rotates LRU to 6,299..10,799 (6 new hot anchors).
            while (controller.currentStep < 10_800L) {
                controller.advance(materializeObservation = false)
            }
            assertEquals(10_800L, controller.currentStep)
            assertEquals(listOf(6299L, 7199L, 8099L, 8999L, 9899L, 10799L), controller.hotAnchorSteps())

            // 3) Combined distinct hot-anchor snapshot instances across ReplayDriver + ReplayPlaybackController must be 6!
            val combinedDistinct = Collections.newSetFromMap(IdentityHashMap<ReplayHotAnchor, Boolean>())
            combinedDistinct.addAll(controller.retainedHotAnchorsForTest())
            combinedDistinct.addAll(controller.driver.capturedHotAnchors)
            assertEquals(
                6,
                combinedDistinct.size,
                "Active ReplayDriver + ReplayPlaybackController combined distinct hot anchors must be capped at 6",
            )
            assertTrue(
                controller.driver.capturedHotAnchors.isEmpty(),
                "ReplayDriver staging queue must be drained immediately upon handoff to ReplayPlaybackController",
            )
            assertTrue(
                oldSixSnapshots.none { it in combinedDistinct },
                "Evicted 899..5,399 hot-anchor snapshots must have zero strong references in driver or controller",
            )
        }
    }

    private fun tamperLastOccurrenceAndResignTrailer(rawReplay: ByteArray, needleAscii: String, replacementAscii: String): ByteArray {
        val needle = needleAscii.toByteArray(Charsets.UTF_8)
        val repl = replacementAscii.toByteArray(Charsets.UTF_8)
        require(needle.size == repl.size)
        val bodyEnd = rawReplay.size - 36
        val copy = rawReplay.copyOf()
        var matchPos = -1
        for (i in (bodyEnd - needle.size) downTo 0) {
            var ok = true
            for (j in needle.indices) {
                if (copy[i + j] != needle[j]) {
                    ok = false
                    break
                }
            }
            if (ok) {
                matchPos = i
                break
            }
        }
        require(matchPos >= 0) { "Needle '$needleAscii' not found in replay body" }
        System.arraycopy(repl, 0, copy, matchPos, repl.size)
        val crc = CRC32().apply { update(copy, 0, bodyEnd) }.value.toInt()
        ByteBuffer.wrap(copy, bodyEnd, 4).putInt(crc)
        val sha = MessageDigest.getInstance("SHA-256").apply { update(copy, 0, bodyEnd) }.digest()
        System.arraycopy(sha, 0, copy, bodyEnd + 4, 32)
        return copy
    }

    @Test
    fun failedForwardSeekRecoveryPathAlsoDrainsRecoveredDriverCapturedHotAnchors() {
        val scene = minimalFastScenario()
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, "b".repeat(64), "map:quota-recover.tmx")
        val cleanTape = OfflineSandboxHost(scene).use { host ->
            val recorder = ReplayRecorder(host, id, interval = 14_400)
            for (s in 0L..2_200L) {
                if (s == 2_050L) {
                    assertIs<ActionResult.Accepted>(
                        host.context.submit(MoveAction("mv-late-2050", "p1", "unit_alpha", Position(180.0, 180.0), host.context.world)),
                    )
                }
                host.advance(Step(s, 1.0, "sim-tick"), false)
                recorder.committed()
            }
            recorder.snapshot()
        }
        val tamperedBytes = tamperLastOccurrenceAndResignTrailer(cleanTape.encode(), "unit_alpha", "unit_ghost")
        val corruptLateTape = ReplayTape.decode(tamperedBytes)
        // Start driver directly at step 1,900 without controller hot anchors yet, then seek forward across bad step 2,050.
        val initialAt1900 = ReplayDriver(corruptLateTape, scene.map, scene.unitDefinitions, targetStep = 1_900L)
        ReplayPlaybackController(initialAt1900).use { controller ->
            assertEquals(1_900L, controller.currentStep)
            assertTrue(controller.hotAnchorSteps().isEmpty())

            assertFailsWith<ReplayFailure> {
                controller.seekTo(2_100L)
            }
            // Recovery reopened at lastHealthyStep = 1,900, populated 899 and 1799 into controller LRU, AND drained driver!
            assertEquals(1_900L, controller.currentStep)
            assertEquals(listOf(899L, 1799L), controller.hotAnchorSteps())
            assertTrue(
                controller.driver.capturedHotAnchors.isEmpty(),
                "Recovered driver after forward-seek failure must also drain its staging queue upon handoff",
            )
        }
    }
}

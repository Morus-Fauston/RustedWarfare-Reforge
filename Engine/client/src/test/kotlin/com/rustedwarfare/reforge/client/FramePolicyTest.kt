package com.rustedwarfare.reforge.client
import com.rustedwarfare.reforge.client.UserSettings.FrameRateLimit

import com.rustedwarfare.reforge.client.assets.*
import com.rustedwarfare.reforge.client.diagnostics.*
import com.rustedwarfare.reforge.client.session.*
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.client.outgame.*
import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.graphics.g2d.TextureRegion
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import kotlin.test.*

class FramePolicyTest {
    @Test fun fullPackOptionsLeaveRoomForFooterAndNotice() {
        val font = BitmapFont(BitmapFont.BitmapFontData(), com.badlogic.gdx.utils.Array.with(TextureRegion()), true)
        val modal = ResourcePackOptionsModal(
            Skin(), AppShell(initialRoute = OutGameRoute.SETTINGS), { UiTheme.DEFAULT },
            { null }, { null }, { font }, { emptyMap() }, { _, _, _ -> }, {},
        )
        assertEquals(944f, UnifiedDropdown.popupWidth(296f, 4_000f, 960f))
        val choices = List(16) { ResourcePackOptionChoice("c$it", "W".repeat(300) + it) }
        val entry = DualColumnPackEntry(
            "community:full", "Full", "1", true, badgeStyle = PackIconBadgeStyle.CUSTOM_RESOURCE,
            options = List(16) {
                if (it == 0) ResourcePackOption("textures", ResourcePackOptionType.BOOLEAN, "Images",
                    defaultValue = "false", whenTrue = ResourcePackVariantSpec(images = "overlay.json"))
                else ResourcePackOption("row$it", ResourcePackOptionType.ENUM, "Option $it",
                    defaultValue = "c0", choices = choices)
            },
        )
        for (locked in listOf(false, true)) {
            modal.open(entry, inMatch = locked)
            modal.updateModalBounds(960f, 640f)
            val actions = modal.drawnActions()
            val footer = actions.single { it.actionId == "pack-options-confirm" }.actor
            val rows = actions.filter { it.actionId.startsWith("pack-option:") }.map { it.actor }
            assertEquals(16, rows.size)
            assertTrue(rows.last().y > footer.y + footer.height)
            rows.zipWithNext().forEach { (a, b) -> assertTrue(a.y > b.y + b.height) }
            modal.dismiss()
        }
    }

    @Test fun shellMarginsIncludeBothCutoutsCornersAndGestureStrip() {
        val raw = RawDisplayInsetsPx(128, 40, 12, 48, 52, 72, 30, 60)
        assertEquals(DisplaySafeInsets(64f, 36f, 6f, 24f), DisplaySafeInsets.fromShellPixels(raw, 2f))
        assertEquals(90f, DisplaySafeInsets.fromShellPixels(raw.copy(cutoutRightPx = 180), 2f).right)
    }

    @Test fun frameLimitsRoundTripAndAdjustSimulationBudget() {
        assertEquals(FrameRateLimit.FPS_60, UserSettings().frameRateLimit)
        assertEquals(listOf(30, 60, 120, 0), FrameRateLimit.entries.map { it.fps })
        for (limit in FrameRateLimit.entries) {
            val json = UserSettingsStore.serializeJson(UserSettings(frameRateLimit = limit))
            val restored = UserSettingsStore.parseJson(json.toByteArray())
            assertEquals(limit, restored.frameRateLimit)
            assertTrue(restored.displaySafeAreaAvoidance)
        }
        assertEquals(7_000_000L, InGameSimulationDriver.simulationBudget(1_000_000L, 120))
        assertEquals(34_000_000L, InGameSimulationDriver.simulationBudget(1_000_000L, 30))
        assertEquals(1_000_000L, InGameSimulationDriver.simulationBudget(24_000_000L, 144))
    }

    @Test fun hotSessionDropsToTwoAndRecoversOnlyAfterSustainedCooling() {
        val policy = AvoidancePolicy(true, 8)
        assertEquals(1, AvoidancePolicy(false, 8).threads(true, 3, 0L))
        assertEquals(2, AvoidancePolicy(true, 4).threads(false, null, 0L))
        assertEquals(3, policy.threads(false, null, 0L))
        val fixtures = java.nio.file.Path.of(checkNotNull(System.getProperty("public.fixtures.dir")))
            .resolve("content-movement-knowledge/P001-移动沙盒输入")
        val scene = ControlledScenario.load(fixtures)
        fun populate(session: SandboxSession) {
            val tankType = scene.unitDefinitions.keys.first { scene.unitDefinitions.getValue(it).movement.type != com.rustedwarfare.reforge.core.content.MovementType.NONE }
            val spawnEntries = (0 until 20).map { i ->
                com.rustedwarfare.reforge.core.sim.SandboxCommand.Deployment(
                    "t$i",
                    com.rustedwarfare.reforge.core.sim.SandboxCommand.Spawn(
                        tankType,
                        Position(36.0 + i % 4 * 32.0, 42.0 + i / 4 * 32.0),
                        "p1",
                    ),
                )
            }
            session.submitSandboxBatch(com.rustedwarfare.reforge.core.sim.SandboxCommand.SpawnBatch(spawnEntries))
            session.tick()
            session.selectBox(Position(0.0, 0.0), Position(200.0, 200.0))
            assertTrue(session.selectedIds.size >= 20)
            session.move(Position(510.0, 215.0))
        }
        val options = SandboxOptions(deploymentEnabled = true)
        SandboxSession(scene, options = options).use { reference ->
            SandboxSession(scene, options = options).use { active ->
                populate(reference)
                populate(active)
                listOf(4, 2, 2, 2, 4).forEachIndexed { index, expected ->
                    val heat = listOf(0, 2, 3, 1, 0)[index]
                    active.avoidanceThreads = policy.threads(true, heat, index * 5_000_000_000L)
                    assertEquals(expected, active.avoidanceThreads)
                    val before = active.parallelAvoidanceBatches
                    repeat(8) {
                        reference.tick()
                        active.tick()
                        val one = reference.observation
                        val parallel = active.observation
                        assertTrue(one.units.size >= 20)
                        assertEquals(one.stepIndex, parallel.stepIndex)
                        assertEquals(one.units, parallel.units)
                        assertEquals(one.events, parallel.events)
                        assertEquals(one.projectiles, parallel.projectiles)
                    }
                    assertTrue(active.parallelAvoidanceBatches > before, "No parallel batch at stage $index")
                    assertEquals(0L, reference.parallelAvoidanceBatches)
                }
            }
        }
    }

    @Test fun slowFramesRetainThermalSampleAtCaptureTime() {
        val ledger = PerformanceLedger(8)
        ledger.thermalStatus = 2
        ledger.finish(true, true, 3, 70_000_000L, 0.5, 4, 0, LongArray(HotspotStage.COUNT), null)
        ledger.thermalStatus = null
        assertTrue(ledger.fields().contains("\"thermalStatus\":2"))
    }
}

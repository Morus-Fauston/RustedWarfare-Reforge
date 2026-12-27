package com.rustedwarfare.reforge.client.hud

import com.badlogic.gdx.graphics.g2d.BitmapFont
import com.badlogic.gdx.math.Rectangle
import com.badlogic.gdx.scenes.scene2d.ui.Skin
import com.rustedwarfare.reforge.client.ReforgeVersion
import com.rustedwarfare.reforge.client.assets.ContentPackChoice
import com.rustedwarfare.reforge.client.assets.DisplaySafeInsets
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.endReplayScrub
import com.rustedwarfare.reforge.client.session.hasMatchTimelineSamples
import com.rustedwarfare.reforge.client.session.observeMatchTimeline
import com.rustedwarfare.reforge.client.session.observeMatchTimelineSeries
import com.rustedwarfare.reforge.client.session.seekReplayTo
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.replay.ReplayDriver
import com.rustedwarfare.reforge.core.sim.replay.ReplayIdentity
import com.rustedwarfare.reforge.core.sim.replay.ReplayRecorder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class EngP041002TimelineChartAndReplaySeekTest {
    private fun builtInPack(): ContentPackChoice {
        val loaded = assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadBuiltInCorePack()).value
        return ContentPackChoice(loaded, loaded.units.keys.first())
    }

    @Test
    fun sandboxSessionHonorsSecrecyGateAndReplaySeekMatchesTimelineSamples() {
        val pack = builtInPack()
        val base = ScenarioCatalog.crossSea.buildScenario(ScenarioCatalog.deriveBenchmarkDefinitions(pack.content.units))
            .copy(
                unitDefinitions = pack.content.units,
                matchRulesContract = MatchRulesContract(winMode = MatchWinMode.ELIMINATION),
            )

        // 1) Live human match: SandboxSession.observeMatchTimeline() must return empty before finish!
        val humanScene = base.copy(
            players = base.players.mapIndexed { idx, p ->
                if (idx == 0) p.copy(control = PlayerControl.LOCAL) else p.copy(control = PlayerControl.AI)
            },
        )
        SandboxSession(humanScene).use { live ->
            repeat(310) { live.tick() }
            assertFalse(live.isMatchFinished)
            assertTrue(live.observeMatchTimeline().isEmpty(), "Live human match must expose empty timeline")
            assertTrue(live.observeMatchTimelineSeries().samples.isEmpty())
        }

        // 2) Record 620 steps and play back in ReplayDriver -> timeline unlocked & clicking sample step seeks accurately
        val id = ReplayIdentity(ReforgeVersion.DISPLAY_VERSION, pack.content.fingerprint, "scene:cross-sea-3v3")
        val tape = OfflineSandboxHost(humanScene).use { host ->
            val rec = ReplayRecorder(host, id, interval = 14_400, seed = 42L)
            for (s in 0L..620L) {
                host.advance(Step(s, 1.0, "sim-tick"), false)
                rec.committed()
            }
            rec.snapshot()
        }
        SandboxSession(humanScene, playback = ReplayDriver(tape, humanScene.map, pack.content.units)).use { replay ->
            assertTrue(replay.isReplaySession)
            val res620 = assertNotNull(replay.seekReplayTo(620L))
            assertEquals(620L, res620.targetStep)
            assertTrue(replay.hasMatchTimelineSamples())
            val series = replay.observeMatchTimelineSeries()
            assertEquals(listOf(0L, 300L, 600L), series.samples.map { it.stepIndex })

            // Regression for R1 Blocking #1 & #2: metric tab active sync + high-water x-axis preservation on backward seek
            var scrubEndedStep = -1L
            val panel = MatchTimelineChartPanel(
                skin = Skin(),
                fontsProvider = { null },
                fallbackFontProvider = { error("headless test") },
                embedded = false,
                onScrubEnded = { step ->
                    scrubEndedStep = step
                    replay.endReplayScrub(step)
                },
            )
            panel.updateFloatingOverlay(
                visible = true,
                session = replay,
                sidebarLeft = 1020f,
                replayBarTopY = 72f,
                stageHeight = 720f,
                safeInsets = DisplaySafeInsets.ZERO,
                lang = UiLanguage.ZH,
            )
            assertEquals(600L, panel.activeSeriesMaxStepForTest())
            assertTrue(panel.metricButtonActiveForTest(MatchTimelineMetric.TOTAL_INCOME))

            // Switching metric without full relayout immediately updates active tab highlight
            panel.selectMetric(MatchTimelineMetric.KILL_VALUE)
            assertFalse(panel.metricButtonActiveForTest(MatchTimelineMetric.TOTAL_INCOME))
            assertTrue(panel.metricButtonActiveForTest(MatchTimelineMetric.KILL_VALUE))

            // Backward seek to step 300 via chart scrub must NOT collapse chart maxStep below 600
            val ctrl = assertNotNull(replay.replayController)
            val plotW = panel.plotRectForTest().width
            val stepMid = assertNotNull(panel.stepForLocalX(plotW * 0.5f))
            assertEquals(300L, stepMid)
            ctrl.beginScrub(stepMid, nowMs = 1_000L)
            replay.endReplayScrub(stepMid)
            assertEquals(300L, replay.observation.stepIndex)
            assertEquals(listOf(0L, 300L), replay.observeMatchTimeline().map { it.stepIndex })

            // Refreshing panel after backward seek preserves high-water x-axis (600L) so dragging right seeks forward!
            panel.refreshSeries(replay)
            assertEquals(600L, panel.activeSeriesMaxStepForTest(), "High-water x-axis must not collapse after backward seek")
            val innerW = (plotW - MatchTimelineChartPanel.PLOT_INSET_X * 2f).coerceAtLeast(1f)
            val stepRight = assertNotNull(panel.stepForLocalX(MatchTimelineChartPanel.PLOT_INSET_X + innerW * 0.75f))
            assertEquals(450L, stepRight)
            ctrl.beginScrub(stepRight, nowMs = 2_000L)
            val fwdRes = assertNotNull(replay.endReplayScrub(stepRight))
            assertEquals(450L, fwdRes.targetStep)
            assertEquals(450L, replay.observation.stepIndex)
            assertEquals(-1L, scrubEndedStep)
        }
    }

    @Test
    fun axisFormattingAndFrontierStubRetirementHold() {
        assertEquals(10L, MatchTimelineChartPanel.niceAxisCeil(0L))
        assertEquals(20L, MatchTimelineChartPanel.niceAxisCeil(15L))
        assertEquals(500L, MatchTimelineChartPanel.niceAxisCeil(320L))
        assertEquals(10_000L, MatchTimelineChartPanel.niceAxisCeil(6_500L))
        assertEquals("$12K", MatchTimelineChartPanel.formatMetricAxisValue(MatchTimelineMetric.TOTAL_INCOME, 12_000L))
        assertEquals("$1.5K", MatchTimelineChartPanel.formatMetricAxisValue(MatchTimelineMetric.ARMY_VALUE, 1_500L))
        assertEquals("42", MatchTimelineChartPanel.formatMetricAxisValue(MatchTimelineMetric.UNIT_COUNT, 42L))

        val barSource = Path.of("src/main/kotlin/com/rustedwarfare/reforge/client/replay/HudReplayControlBar.kt")
            .takeIf { Files.isRegularFile(it) }
            ?: Path.of("client/src/main/kotlin/com/rustedwarfare/reforge/client/replay/HudReplayControlBar.kt")
                .takeIf { Files.isRegularFile(it) }
            ?: Path.of("Engine/client/src/main/kotlin/com/rustedwarfare/reforge/client/replay/HudReplayControlBar.kt")
        val text = String(Files.readAllBytes(barSource), Charsets.UTF_8)
        assertFalse(text.contains("replaced by ENG-P041-002"), "ENG-P041-001 timeline chart frontier stub must be retired")
    }
}

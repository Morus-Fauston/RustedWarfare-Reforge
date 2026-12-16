package com.rustedwarfare.reforge.client

import com.badlogic.gdx.Input
import com.rustedwarfare.reforge.client.assets.UiLanguage
import com.rustedwarfare.reforge.client.diagnostics.ClientEvidence
import com.rustedwarfare.reforge.client.input.SandboxInput
import com.rustedwarfare.reforge.client.render.MapArea
import com.rustedwarfare.reforge.client.render.MapProjection
import com.rustedwarfare.reforge.client.session.SandboxMode
import com.rustedwarfare.reforge.client.session.SandboxOptions
import com.rustedwarfare.reforge.client.session.SandboxSession
import com.rustedwarfare.reforge.client.session.UnitSpecialActionProjector
import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.ContentLoader
import com.rustedwarfare.reforge.core.content.ContentResult
import com.rustedwarfare.reforge.core.content.LoadedContentPack
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.FormationAssignmentStrategy
import com.rustedwarfare.reforge.core.sim.FormationShape
import com.rustedwarfare.reforge.core.sim.FormationSpacingTier
import com.rustedwarfare.reforge.core.sim.FormationSpec
import com.rustedwarfare.reforge.core.sim.Player
import com.rustedwarfare.reforge.core.sim.PlayerControl
import com.rustedwarfare.reforge.core.sim.Position
import com.rustedwarfare.reforge.core.sim.Scenario
import com.rustedwarfare.reforge.core.sim.ScenarioCatalog
import com.rustedwarfare.reforge.core.sim.UnitSpawn
import com.rustedwarfare.reforge.core.sim.UnitTaskKind
import com.rustedwarfare.reforge.core.sim.tactics.FormationMemberInput
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner
import java.lang.management.ManagementFactory
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EngP032004FormationPlannerAndInputTest {

    private fun fixturesDir(): Path =
        System.getProperty("public.fixtures.dir")?.let(Path::of)
            ?: Path.of("..", "..", "SimulationTest", "public", "inputs").toAbsolutePath().normalize()

    private fun loadPack(): Map<String, UnitDefinition> {
        val packDir = fixturesDir().resolve("phase-five-sandbox/ini/package")
        return assertIs<ContentResult.Success<LoadedContentPack>>(ContentLoader.loadContentPack(packDir)).value.units
    }

    private fun buildInput(
        session: SandboxSession,
        worldW: Double,
        worldH: Double,
        touchControls: Boolean = false,
        preset: TouchControlPreset = TouchControlPreset.MODERN,
        evidence: ClientEvidence = ClientEvidence.NONE,
    ): SandboxInput {
        val projection = MapProjection(worldW, worldH, MapArea(0.0, 0.0, worldW, worldH))
        return SandboxInput(
            session = { session },
            projection = { projection },
            uiPoint = { sx, sy -> Position(sx.toDouble(), worldH - sy.toDouble()) },
            active = { true },
            editing = { false },
            pressed = { false },
            evidence = evidence,
            touchControls = touchControls,
            touchSettingsProvider = { UserSettings(touchControlPreset = preset) },
        )
    }

    @Test
    fun role_layered_vs_nearest_and_selection_order_independence() {
        val membersForward = listOf(
            FormationMemberInput("tank-1", Position(100.0, 100.0), MovementType.LAND, 15.0, roleRank = 0),
            FormationMemberInput("tank-2", Position(120.0, 100.0), MovementType.LAND, 15.0, roleRank = 0),
            FormationMemberInput("art-1", Position(100.0, 160.0), MovementType.LAND, 14.0, roleRank = 1),
            FormationMemberInput("art-2", Position(120.0, 160.0), MovementType.LAND, 14.0, roleRank = 1),
        )
        val membersReversed = membersForward.reversed()
        val specLayered = FormationSpec(
            lineStart = Position(400.0, 280.0),
            lineEnd = Position(400.0, 340.0),
            shape = FormationShape.RECTANGLE,
            spacing = FormationSpacingTier.STANDARD,
            assignment = FormationAssignmentStrategy.ROLE_LAYERED,
        )
        val planA = FormationSlotPlanner.plan(membersForward, specLayered, 1280.0, 1280.0) { _, _, _ -> true }
        val planB = FormationSlotPlanner.plan(membersReversed, specLayered, 1280.0, 1280.0) { _, _, _ -> true }
        assertEquals(planA.assignments, planB.assignments, "Selection order must not alter slot assignment")

        val headingRad = Math.toRadians(planA.facingAngle)
        val fwdX = sin(headingRad)
        val fwdY = -cos(headingRad)
        val tankAvgProj = planA.assignments.filter { it.unitId.startsWith("tank") }
            .map { it.slotPosition.x * fwdX + it.slotPosition.y * fwdY }.average()
        val artAvgProj = planA.assignments.filter { it.unitId.startsWith("art") }
            .map { it.slotPosition.x * fwdX + it.slotPosition.y * fwdY }.average()
        assertTrue(tankAvgProj > artAvgProj, "Frontline tanks must be placed ahead of artillery in ROLE_LAYERED")

        val planNearest = FormationSlotPlanner.plan(
            membersForward,
            specLayered.copy(assignment = FormationAssignmentStrategy.NEAREST_MIN_CROSS),
            1280.0,
            1280.0,
        ) { _, _, _ -> true }
        assertEquals(4, planNearest.assignments.size)
    }

    @Test
    fun three_spacing_tiers_non_overlap_and_180_flip() {
        val members = (0 until 8).map { idx ->
            FormationMemberInput(
                unitId = "u-$idx",
                position = Position(100.0 + idx * 20.0, 100.0),
                movementType = MovementType.LAND,
                outerRadius = 15.0,
                roleRank = if (idx < 4) 0 else 1,
            )
        }
        val tiers = listOf(FormationSpacingTier.TIGHT, FormationSpacingTier.STANDARD, FormationSpacingTier.LOOSE)
        val minPairDists = tiers.map { tier ->
            val spec = FormationSpec(
                lineStart = Position(500.0, 300.0),
                lineEnd = Position(500.0, 600.0),
                shape = FormationShape.RECTANGLE,
                spacing = tier,
            )
            val plan = FormationSlotPlanner.plan(members, spec, 1600.0, 1600.0) { _, _, _ -> true }
            var minD = Double.POSITIVE_INFINITY
            for (i in 0 until plan.assignments.size) {
                for (j in i + 1 until plan.assignments.size) {
                    val a = plan.assignments[i]
                    val b = plan.assignments[j]
                    val d = hypot(a.slotPosition.x - b.slotPosition.x, a.slotPosition.y - b.slotPosition.y)
                    if (d < minD) minD = d
                    assertTrue(d >= a.outerRadius + b.outerRadius - 1e-3, "Slots must not overlap for $tier (d=$d)")
                }
            }
            minD
        }
        assertTrue(minPairDists[0] <= minPairDists[1] && minPairDists[1] < minPairDists[2])

        val baseSpec = FormationSpec(Position(500.0, 300.0), Position(500.0, 600.0), flipFacing = false)
        val flippedSpec = baseSpec.copy(flipFacing = true)
        val pBase = FormationSlotPlanner.plan(members, baseSpec, 1600.0, 1600.0) { _, _, _ -> true }
        val pFlip = FormationSlotPlanner.plan(members, flippedSpec, 1600.0, 1600.0) { _, _, _ -> true }
        val angleDiff = abs(((pFlip.facingAngle - pBase.facingAngle + 540.0) % 360.0) - 180.0)
        assertTrue(abs(angleDiff - 180.0) < 1e-3, "180° flip must invert facingAngle by 180 deg")
    }

    @Test
    fun two_hundred_unit_planning_performance_and_multi_domain() {
        val members = (0 until 200).map { idx ->
            FormationMemberInput(
                unitId = "u-${idx.toString().padStart(3, '0')}",
                position = Position(100.0 + (idx % 20) * 30.0, 100.0 + (idx / 20) * 30.0),
                movementType = if (idx % 5 == 0) MovementType.AIR else MovementType.LAND,
                outerRadius = 14.0,
                roleRank = if (idx % 5 == 0) 2 else if (idx % 2 == 0) 0 else 1,
            )
        }
        val spec = FormationSpec(
            lineStart = Position(1200.0, 600.0),
            lineEnd = Position(1200.0, 1400.0),
            shape = FormationShape.RECTANGLE,
            spacing = FormationSpacingTier.STANDARD,
            assignment = FormationAssignmentStrategy.ROLE_LAYERED,
        )
        // Warm up past HotSpot C2 Tier-4 compile threshold (>10k slot invocations) before timing.
        // Empirically probe ThreadMXBean resolution: use nanosecond per-thread CPU P95 on Linux
        // (immune to parallel-fork CFS preemption while catching sparse compute tails) and fall back
        // strictly to System.nanoTime() wall-clock P95 when CPU time is coarse (e.g. Windows 15.625 ms).
        repeat(120) { FormationSlotPlanner.plan(members, spec, 3200.0, 3200.0) { _, _, _ -> true } }
        var plan = FormationSlotPlanner.plan(members, spec, 3200.0, 3200.0) { _, _, _ -> true }
        val useHighResCpu = probeHighResThreadCpuClock()
        val bean = if (useHighResCpu) ManagementFactory.getThreadMXBean() else null
        val windows = 5
        val samplesPerWindow = 60
        val wallWindowMedians = DoubleArray(windows)
        val wallWindowP95s = DoubleArray(windows)
        val effectiveWindowP95s = DoubleArray(windows)
        var maxMs = 0.0
        var overLimitCount = 0
        for (w in 0 until windows) {
            val wallSamplesMs = DoubleArray(samplesPerWindow)
            val effectiveSamplesMs = DoubleArray(samplesPerWindow)
            for (i in 0 until samplesPerWindow) {
                val w0 = System.nanoTime()
                val c0 = bean?.currentThreadCpuTime ?: 0L
                plan = FormationSlotPlanner.plan(members, spec, 3200.0, 3200.0) { _, _, _ -> true }
                val wallMs = (System.nanoTime() - w0) / 1_000_000.0
                val effMs = if (bean != null) (bean.currentThreadCpuTime - c0) / 1_000_000.0 else wallMs
                wallSamplesMs[i] = wallMs
                effectiveSamplesMs[i] = effMs
                if (effMs > maxMs) maxMs = effMs
                if (effMs >= 1.0) overLimitCount++
            }
            wallSamplesMs.sort()
            effectiveSamplesMs.sort()
            wallWindowMedians[w] = wallSamplesMs[samplesPerWindow / 2]
            wallWindowP95s[w] = wallSamplesMs[((samplesPerWindow - 1) * 0.95).toInt()]
            effectiveWindowP95s[w] = effectiveSamplesMs[((samplesPerWindow - 1) * 0.95).toInt()]
        }
        wallWindowMedians.sort()
        wallWindowP95s.sort()
        effectiveWindowP95s.sort()
        val wallMedianMs = wallWindowMedians[windows / 2]
        val wallP95Ms = wallWindowP95s[windows / 2]
        val effectiveP95Ms = effectiveWindowP95s[windows / 2]
        val clockMode = if (useHighResCpu) "high-res-thread-cpu" else "wall-clock"
        assertEquals(200, plan.assignments.size)
        val diag = "mode=$clockMode, wallMedian=${"%.3f".format(wallMedianMs)}ms, effectiveP95=${"%.3f".format(effectiveP95Ms)}ms, wallP95=${"%.3f".format(wallP95Ms)}ms, max=${"%.3f".format(maxMs)}ms, over1ms=$overLimitCount/${windows * samplesPerWindow}"
        assertTrue(wallMedianMs < 1.0, "200-unit formation plan wall median must be < 1.0 ms ($diag)")
        assertTrue(effectiveP95Ms < 1.0, "200-unit formation plan effective P95 must be < 1.0 ms ($diag)")
    }

    @Volatile
    private var cpuProbeSink: Long = 0L

    private fun probeHighResThreadCpuClock(): Boolean {
        val bean = ManagementFactory.getThreadMXBean()
        if (!bean.isCurrentThreadCpuTimeSupported) return false
        if (!bean.isThreadCpuTimeEnabled) {
            try {
                bean.isThreadCpuTimeEnabled = true
            } catch (_: UnsupportedOperationException) {
                return false
            }
        }
        if (!bean.isThreadCpuTimeEnabled) return false
        var sink = 0x9E3779B97F4A7C15UL.toLong()
        repeat(5) {
            val c0 = bean.currentThreadCpuTime
            var dCpu = 0L
            var iters = 0
            while (dCpu < 200_000L && iters < 2_000_000) {
                repeat(100) { sink = sink * 6364136223846793005L + 1L }
                dCpu = bean.currentThreadCpuTime - c0
                iters += 100
            }
            if (dCpu !in 200_000L..800_000L) return false
        }
        cpuProbeSink = sink
        return true
    }

    @Test
    fun fog_safe_ab_preview_does_not_leak_hidden_enemy_building() {
        val defs = ScenarioCatalog.deriveBenchmarkDefinitions(loadPack())
        val map = ScenarioCatalog.buildCohortVanguardMap()
        val worldW = map.widthTiles.toDouble() * map.tileWidth
        val worldH = map.heightTiles.toDouble() * map.tileHeight
        val enemyPos = Position(worldW - 140.0, worldH * 0.5)
        val players = listOf(Player("p1", PlayerControl.LOCAL, "p1"), Player("p2", PlayerControl.AI, "p2"))
        val ownSpawns = listOf(
            UnitSpawn("t1", "p1", "heavy_vanguard", Position(120.0, 200.0), 0.0),
            UnitSpawn("t2", "p1", "fast_ranged_light", Position(120.0, 240.0), 0.0),
        )
        val sceneWithoutEnemy = ScenarioCatalog.baseScenario("fog-a", map, defs, ownSpawns, players = players)
        val sceneWithHiddenEnemy = ScenarioCatalog.baseScenario(
            "fog-b",
            map,
            defs,
            ownSpawns + UnitSpawn("e-fac", "p2", "landFactory", enemyPos, 0.0),
            players = players,
        )
        val spec = FormationSpec(Position(enemyPos.x, enemyPos.y - 80.0), Position(enemyPos.x, enemyPos.y + 80.0))
        val planA = SandboxSession(sceneWithoutEnemy, options = SandboxOptions(SandboxMode.MEMORY)).use { s ->
            s.selectBox(Position(80.0, 160.0), Position(180.0, 280.0))
            s.previewFormation(spec)
        }
        val planB = SandboxSession(sceneWithHiddenEnemy, options = SandboxOptions(SandboxMode.MEMORY)).use { s ->
            s.selectBox(Position(80.0, 160.0), Position(180.0, 280.0))
            s.previewFormation(spec)
        }
        assertEquals(planA, planB, "Hidden enemy building in unexplored fog must not alter formation preview")
    }

    @Test
    fun pc_normal_right_click_zero_misclick_and_hotkeys_work() {
        val defs = ScenarioCatalog.deriveBenchmarkDefinitions(loadPack())
        val map = ScenarioCatalog.buildCohortVanguardMap()
        val worldW = map.widthTiles.toDouble() * map.tileWidth
        val worldH = map.heightTiles.toDouble() * map.tileHeight
        val spawns = listOf(
            UnitSpawn("u1", "p1", "heavy_vanguard", Position(180.0, 220.0), 0.0),
            UnitSpawn("u2", "p1", "fast_ranged_light", Position(180.0, 280.0), 0.0),
        )
        val scene = ScenarioCatalog.baseScenario("pc-formation-input", map, defs, spawns)
        val records = mutableListOf<Pair<String, Map<String, Any?>>>()
        SandboxSession(scene, ClientEvidence { k, f -> records += k to f }).use { session ->
            session.selectBox(Position(140.0, 180.0), Position(240.0, 320.0))
            val input = buildInput(session, worldW, worldH, touchControls = false)

            // Normal right-click & drag must NEVER trigger formation deploy mode.
            assertTrue(input.touchDown(500, 250, 0, Input.Buttons.RIGHT))
            assertTrue(input.touchDragged(620, 250, 0))
            assertTrue(input.touchUp(620, 250, 0, Input.Buttons.RIGHT))
            assertFalse(input.formationDeployMode)
            assertTrue(records.any { it.first == "action" && it.second["type"] == "MoveAction" })

            // Explicit F key enters FormationDeploy; A/R/TAB adjust preview; left drag + release commits.
            assertTrue(input.keyDown(Input.Keys.F))
            input.keyUp(Input.Keys.F)
            assertTrue(input.formationDeployMode)
            assertTrue(input.keyDown(Input.Keys.A))
            input.keyUp(Input.Keys.A)
            assertEquals(UnitTaskKind.ATTACK_MOVE, input.formationDeployState?.orderKind)
            assertTrue(input.keyDown(Input.Keys.R))
            input.keyUp(Input.Keys.R)
            assertTrue(input.formationDeployState?.flipped180 == true)
            assertTrue(input.keyDown(Input.Keys.TAB))
            input.keyUp(Input.Keys.TAB)
            assertEquals(FormationSpacingTier.LOOSE, input.formationDeployState?.spacingTier)

            assertTrue(input.touchDown(600, 220, 0, Input.Buttons.LEFT))
            assertTrue(input.touchDragged(600, 360, 0))
            assertNotNull(input.formationDeployState?.preview)
            assertTrue(input.touchUp(600, 360, 0, Input.Buttons.LEFT))
            assertFalse(input.formationDeployMode)
            assertTrue(records.any { it.first == "action" && it.second["type"] == "AttackMoveAction" })

            // Explicit V key enters RallyWait and left-click submits RallyWaitAction.
            assertTrue(input.keyDown(Input.Keys.V))
            input.keyUp(Input.Keys.V)
            assertTrue(input.rallyWaitMode)
            assertTrue(input.touchDown(700, 260, 0, Input.Buttons.LEFT))
            assertTrue(input.touchUp(700, 260, 0, Input.Buttons.LEFT))
            assertFalse(input.rallyWaitMode)
            assertTrue(records.any { it.first == "action" && it.second["type"] == "RallyWaitAction" })
        }
    }

    @Test
    fun android_modern_and_classic_touch_drag_and_action_bar_confirm() {
        val defs = ScenarioCatalog.deriveBenchmarkDefinitions(loadPack())
        val map = ScenarioCatalog.buildCohortVanguardMap()
        val worldW = map.widthTiles.toDouble() * map.tileWidth
        val worldH = map.heightTiles.toDouble() * map.tileHeight
        val spawns = listOf(
            UnitSpawn("u1", "p1", "heavy_vanguard", Position(180.0, 220.0), 0.0),
            UnitSpawn("u2", "p1", "fast_ranged_light", Position(180.0, 280.0), 0.0),
        )
        val scene = ScenarioCatalog.baseScenario("touch-formation-input", map, defs, spawns)

        for (preset in listOf(TouchControlPreset.MODERN, TouchControlPreset.CLASSIC)) {
            SandboxSession(scene).use { session ->
                session.selectBox(Position(140.0, 180.0), Position(240.0, 320.0))
                val cmds = UnitSpecialActionProjector.projectCommonCommands(
                    session = session,
                    touchControls = true,
                    language = UiLanguage.ZH,
                    attackMoveMode = false,
                    patrolMode = false,
                    guardMode = false,
                )
                assertTrue(cmds.any { it.id == "choose-formation-deploy" }, "Shared bar must expose formation deploy in $preset")
                assertTrue(cmds.any { it.id == "choose-rally-wait" }, "Shared bar must expose rally wait in $preset")

                val input = buildInput(session, worldW, worldH, touchControls = true, preset = preset)
                assertTrue(input.formationInput.beginFormationDeploy())
                assertTrue(input.isTouchFormationDeployMode)

                // Single-finger drag updates preview and keeps preview alive after finger lift.
                assertTrue(input.touchDown(520, 220, 0, Input.Buttons.LEFT))
                assertTrue(input.touchDragged(520, 380, 0))
                assertTrue(input.touchUp(520, 380, 0, Input.Buttons.LEFT))
                assertTrue(input.formationDeployMode)
                assertTrue(input.showTouchPlacementBar)
                assertTrue(input.touchPlacementConfirmValid)

                // Flip + cycle spacing + confirm.
                assertTrue(input.formationInput.flip180())
                assertTrue(input.formationInput.cycleSpacing())
                assertTrue(input.confirmTouchPlacement(keepMode = false))
                assertFalse(input.formationDeployMode)
            }
        }
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.DurabilityProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.sim.tactics.CohortReceptionEvaluator
import com.rustedwarfare.reforge.core.sim.tactics.FormationMemberInput
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner
import com.rustedwarfare.reforge.core.sim.tactics.PatrolLegSpec
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import java.lang.management.ManagementFactory
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Comprehensive adversarial verification for final cross-review items R1~R8, R9.1 negative-control,
 * and MC4/MC5/MC6 boundary controls.
 */
class EngP032009FinalReviewRemediationTest {

    private fun openScenario(
        id: String,
        w: Int = 60,
        h: Int = 40,
        blocked: BooleanArray = BooleanArray(w * h),
        water: BooleanArray = BooleanArray(w * h),
        units: List<UnitSpawn>,
        players: List<Player> = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
        extraDefs: Map<String, UnitDefinition> = emptyMap(),
    ): Scenario {
        val base = TestContentFactory.openScenario()
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = base.map.tileWidth,
            tileHeight = base.map.tileHeight,
            tileSets = base.map.tileSets,
            groundGids = IntArray(w * h) { base.map.groundGids[0] },
            blocking = BlockingGrid(w, h, blocked),
            waterCellsOverride = water,
            hoverBlockingOverride = BlockingGrid(w, h, BooleanArray(w * h)),
        )
        return base.copy(
            scenarioId = id,
            map = map,
            players = players,
            unitDefinitions = base.unitDefinitions + extraDefs,
            units = units,
            combatContract = CombatContract(
                worldSeed = 32009,
                initialFrameCounter = -1,
                unitObjectIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (units.size + 100L),
            ),
        )
    }

    @Test
    fun r1_scheduled_batches_same_external_batch_id_stay_isolated_across_release_and_rollback() {
        val scene = openScenario(
            id = "r1-scheduled-isolation",
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(100.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(100.0, 240.0), 0.0),
                UnitSpawn("u3", "p1", "tank", Position(100.0, 360.0), 0.0),
                UnitSpawn("u4", "p1", "tank", Position(100.0, 400.0), 0.0),
            ),
        )
        val anchor = Position(640.0, 300.0)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // Submit TWO distinct future batches (atStep = 2) reusing the EXACT same external cohortBatchId = "x"
            val rBatchA = ctx.submitCohortBatch(
                listOf(
                    RallyWaitAction("ba-1", "p1", "u1", anchor, RallyThresholdTier.FULL_100, null, ctx.world, atStep = 2L, cohortBatchId = "x"),
                    RallyWaitAction("ba-2", "p1", "u2", anchor, RallyThresholdTier.FULL_100, null, ctx.world, atStep = 2L, cohortBatchId = "x"),
                ),
            )
            val rBatchB = ctx.submitCohortBatch(
                listOf(
                    RallyWaitAction("bb-1", "p1", "u3", anchor, RallyThresholdTier.FULL_100, null, ctx.world, atStep = 2L, cohortBatchId = "x"),
                    RallyWaitAction("bb-2", "p1", "u4", anchor, RallyThresholdTier.FULL_100, null, ctx.world, atStep = 2L, cohortBatchId = "x"),
                ),
            )
            assertTrue(rBatchA.all { it is ActionResult.Accepted })
            assertTrue(rBatchB.all { it is ActionResult.Accepted })

            // Queue follow-up move on both squads at step 3 so releasing A does not release B.
            ctx.submitCohortBatch(
                listOf(
                    MoveAction("ma-1", "p1", "u1", Position(800.0, 200.0), ctx.world, atStep = 3L, append = true, cohortBatchId = "x"),
                    MoveAction("ma-2", "p1", "u2", Position(800.0, 240.0), ctx.world, atStep = 3L, append = true, cohortBatchId = "x"),
                ),
            )
            ctx.submitCohortBatch(
                listOf(
                    MoveAction("mb-1", "p1", "u3", Position(800.0, 360.0), ctx.world, atStep = 3L, append = true, cohortBatchId = "x"),
                    MoveAction("mb-2", "p1", "u4", Position(800.0, 400.0), ctx.world, atStep = 3L, append = true, cohortBatchId = "x"),
                ),
            )

            // Verify candidate-step rollback safety: force a throwing hook on step 2, then re-run cleanly.
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertFailsWith<IllegalStateException> {
                ctx.advanceInternal(Step(2L, 1.0, "sim-tick")) { throw IllegalStateException("inject-rollback") }
            }
            // State must still be pre-step-2 with zero leaked missions.
            assertTrue(ctx.observePlayer(ctx.world, "p1").cohortMissions.isEmpty())

            ctx.advance(Step(2L, 1.0, "sim-tick"))
            ctx.advance(Step(3L, 1.0, "sim-tick"))
            val obs3 = ctx.observePlayer(ctx.world, "p1")
            val m1 = assertNotNull(obs3.cohortMissionForUnit("u1"))
            val m2 = assertNotNull(obs3.cohortMissionForUnit("u2"))
            val m3 = assertNotNull(obs3.cohortMissionForUnit("u3"))
            val m4 = assertNotNull(obs3.cohortMissionForUnit("u4"))
            assertEquals(m1.missionId, m2.missionId, "Squad A must share one mission")
            assertEquals(m3.missionId, m4.missionId, "Squad B must share one mission")
            assertNotEquals(m1.missionId, m3.missionId, "Distinct submitCohortBatch calls with same external batchId='x' must NOT merge")

            // Manually release Squad A only -> Squad B must stay WAITING on RallyWait!
            assertIs<ActionResult.Accepted>(ctx.submit(ReleaseRallyAction("rel-a", "p1", m1.missionId, ctx.world)))
            ctx.advance(Step(4L, 1.0, "sim-tick"))
            val obs4 = ctx.observePlayer(ctx.world, "p1")
            assertEquals(UnitTaskKind.MOVE, obs4.units.single { it.unitId == "u1" }.tasks.firstOrNull()?.kind)
            assertEquals(UnitTaskKind.RALLY_WAIT, obs4.units.single { it.unitId == "u3" }.tasks.firstOrNull()?.kind)
            assertEquals(RallyReleaseReason.WAITING, obs4.cohortMissionForUnit("u3")?.rallyReleaseReason)

            // B1/R1: Two separate 1-element submitCohortBatch calls reusing external cohortBatchId="x" must NEVER merge!
            val soloA = ctx.submitCohortBatch(listOf(PatrolAction("s1-a", "p1", "u1", Position(400.0, 200.0), false, ctx.world, atStep = 6L, cohortBatchId = "x")))
            val soloB = ctx.submitCohortBatch(listOf(PatrolAction("s1-b", "p1", "u2", Position(400.0, 200.0), false, ctx.world, atStep = 6L, cohortBatchId = "x")))
            assertTrue(soloA.single() is ActionResult.Accepted && soloB.single() is ActionResult.Accepted)
            ctx.advance(Step(5L, 1.0, "sim-tick"))
            ctx.advance(Step(6L, 1.0, "sim-tick"))
            val obs6 = ctx.observePlayer(ctx.world, "p1")
            assertEquals(null, obs6.cohortMissionForUnit("u1"), "1-element submitCohortBatch must not merge across calls via external batchId")
            assertEquals(null, obs6.cohortMissionForUnit("u2"), "1-element submitCohortBatch must not merge across calls via external batchId")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun r2_atomic_batch_prevalidation_rejects_head_mid_tail_faults_and_mixed_rally_anchor_with_zero_side_effects() {
        val bldBase = BuildingTestContent.scenario()
        val w = 48
        val h = 32
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = bldBase.map.tileWidth,
            tileHeight = bldBase.map.tileHeight,
            tileSets = bldBase.map.tileSets,
            groundGids = IntArray(w * h) { bldBase.map.groundGids[0] },
            blocking = BlockingGrid(w, h, BooleanArray(w * h)),
        )
        val tankId = bldBase.unitDefinitions.keys.first { it == "tank" || bldBase.unitDefinitions[it]?.building == null }
        val scene = bldBase.copy(
            scenarioId = "r2-atomic-preval",
            map = map,
            units = listOf(
                UnitSpawn("u1", "p1", tankId, Position(120.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", tankId, Position(120.0, 240.0), 0.0),
                UnitSpawn("u3", "p1", tankId, Position(120.0, 280.0), 0.0),
                UnitSpawn("turret", "p1", "landFactory", Position(120.0, 460.0), 0.0),
                UnitSpawn("full-q", "p1", tankId, Position(220.0, 200.0), 0.0),
            ),
            combatContract = CombatContract(320092, -1, mapOf("u1" to 1L, "u2" to 2L, "u3" to 3L, "turret" to 4L, "full-q" to 5L), 100L),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 0L)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // Fill `full-q` to max capacity 29 tasks.
            for (k in 0 until 29) {
                assertIs<ActionResult.Accepted>(
                    ctx.submit(MoveAction("fill-$k", "p1", "full-q", Position(200.0 + k * 5.0, 400.0), ctx.world, append = k > 0)),
                )
            }
            val nextObjBefore = ctx.currentStepState.nextObjectId
            val actionIdsBefore = ctx.currentStepState.scheduledActions.size

            // Helper asserting complete rejection + zero side effects.
            fun assertAtomicReject(label: String, batch: List<Action>) {
                val res = ctx.submitCohortBatch(batch)
                assertTrue(res.all { it is ActionResult.Rejected }, "$label must reject ENTIRE batch atomically, got $res")
                assertTrue(ctx.currentStepState.units.getValue("u1").tasks.isEmpty(), "$label leaked task to u1")
                assertTrue(ctx.currentStepState.units.getValue("u2").tasks.isEmpty(), "$label leaked task to u2")
                assertTrue(ctx.currentStepState.units.getValue("u3").tasks.isEmpty(), "$label leaked task to u3")
                assertTrue(ctx.currentStepState.cohortMissions.missions.isEmpty(), "$label leaked cohort mission")
                assertEquals(nextObjBefore, ctx.currentStepState.nextObjectId, "$label consumed nextObjectId")
                assertEquals(actionIdsBefore, ctx.currentStepState.scheduledActions.size, "$label leaked scheduledActions")
            }

            // 1. Fault at TAIL (non-existent unit)
            assertAtomicReject(
                "tail-missing",
                listOf(
                    MoveAction("tm-1", "p1", "u1", Position(400.0, 200.0), ctx.world),
                    MoveAction("tm-2", "p1", "u2", Position(400.0, 240.0), ctx.world),
                    MoveAction("tm-3", "p1", "missing-unit", Position(400.0, 280.0), ctx.world),
                ),
            )
            // 2. Fault at MIDDLE (immobile unit)
            assertAtomicReject(
                "mid-immobile",
                listOf(
                    PatrolAction("mi-1", "p1", "u1", Position(400.0, 200.0), false, ctx.world),
                    PatrolAction("mi-2", "p1", "turret", Position(400.0, 240.0), false, ctx.world),
                    PatrolAction("mi-3", "p1", "u3", Position(400.0, 280.0), false, ctx.world),
                ),
            )
            // 3. Fault at HEAD (queue-full unit)
            assertAtomicReject(
                "head-full-queue",
                listOf(
                    MoveAction("hf-1", "p1", "full-q", Position(400.0, 200.0), ctx.world, append = true),
                    MoveAction("hf-2", "p1", "u1", Position(400.0, 240.0), ctx.world, append = true),
                ),
            )
            // 4. Mismatched RallyWait anchors
            assertAtomicReject(
                "mixed-rally-anchor",
                listOf(
                    RallyWaitAction("ra-1", "p1", "u1", Position(400.0, 200.0), RallyThresholdTier.STANDARD_85, 450L, ctx.world),
                    RallyWaitAction("ra-2", "p1", "u2", Position(520.0, 200.0), RallyThresholdTier.STANDARD_85, 450L, ctx.world),
                ),
            )

            // 5. After rejecting all invalid batches, reusing the same actionIds in a valid 1-unit batch must succeed!
            val validSolo = ctx.submitCohortBatch(listOf(MoveAction("tm-1", "p1", "u1", Position(400.0, 200.0), ctx.world)))
            assertTrue(validSolo.single() is ActionResult.Accepted, "Rejected batch must not poison actionIds")

            // 6. B2/R2: Scheduled future-step MoveAction capacity enforcement at submit time & atomic rejection at execution step!
            for (k in 0 until 28) {
                assertIs<ActionResult.Accepted>(
                    ctx.submit(MoveAction("f28-$k", "p1", "u2", Position(300.0 + k * 4.0, 240.0), ctx.world, append = k > 0)),
                )
            }
            // Batch 1 atStep=2 brings u2 projected depth to 29 -> accepted; Batch 2 atStep=2 would push u2 to 30 -> rejected atomically!
            val schedOk = ctx.submitCohortBatch(
                listOf(
                    MoveAction("sch-ok-2", "p1", "u2", Position(480.0, 240.0), ctx.world, atStep = 2L, append = true),
                    MoveAction("sch-ok-3", "p1", "u3", Position(480.0, 280.0), ctx.world, atStep = 2L, append = true),
                ),
            )
            assertTrue(schedOk.all { it is ActionResult.Accepted })
            val schedOverflow = ctx.submitCohortBatch(
                listOf(
                    MoveAction("sch-ov-2", "p1", "u2", Position(520.0, 240.0), ctx.world, atStep = 2L, append = true),
                    MoveAction("sch-ov-3", "p1", "u3", Position(520.0, 280.0), ctx.world, atStep = 2L, append = true),
                ),
            )
            assertTrue(schedOverflow.all { it is ActionResult.Rejected }, "Scheduled batch exceeding projected 29-task cap must reject atomically")
            // Also verify execution-step atomicity: fill u2 to 29 on step 0 immediately -> when schedOk runs at step 2, BOTH u2 & u3 reject atomically!
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("fill-u2-29", "p1", "u2", Position(450.0, 240.0), ctx.world, append = true)))
            assertEquals(29, ctx.currentStepState.units.getValue("u2").tasks.size)
            val u3TasksBefore = ctx.currentStepState.units.getValue("u3").tasks.size
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            assertEquals(u3TasksBefore, ctx.currentStepState.units.getValue("u3").tasks.size, "Execution-step queue-full on u2 must reject scheduled batch atomically without leaking onto u3")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun r3_mixed_busy_and_idle_shift_rally_wait_co_groups_in_both_orders_across_all_tiers() {
        for (tier in listOf(RallyThresholdTier.FAST_60, RallyThresholdTier.STANDARD_85, RallyThresholdTier.FULL_100)) {
            for (reversed in listOf(false, true)) {
                val scene = openScenario(
                    id = "r3-${tier.name}-$reversed",
                    units = listOf(
                        UnitSpawn("busy", "p1", "tank", Position(120.0, 200.0), 0.0),
                        UnitSpawn("idle", "p1", "tank", Position(500.0, 200.0), 0.0),
                    ),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
                try {
                    // `busy` is already executing a Move detour south while `idle` stands right on the rally point!
                    assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("detour", "p1", "busy", Position(120.0, 360.0), ctx.world)))
                    val rallyPt = Position(500.0, 200.0)
                    val orderedIds = if (reversed) listOf("idle", "busy") else listOf("busy", "idle")
                    val rallyRes = ctx.submitCohortBatch(
                        orderedIds.map { uid ->
                            RallyWaitAction("rw-$uid", "p1", uid, rallyPt, tier, 600L, ctx.world, append = true)
                        },
                    )
                    assertTrue(rallyRes.all { it is ActionResult.Accepted })
                    ctx.submitCohortBatch(
                        orderedIds.map { uid ->
                            AttackMoveAction("am-$uid", "p1", uid, Position(820.0, 200.0), ctx.world, append = true)
                        },
                    )

                    // Step 0: BOTH units MUST belong to ONE shared mission (2 active members), so `idle` waits!
                    ctx.advance(Step(0L, 1.0, "sim-tick"))
                    val obs0 = ctx.observePlayer(ctx.world, "p1")
                    val m = obs0.cohortMissions.single { it.kind == CohortMissionKind.RALLY_WAIT }
                    assertEquals(2, m.activeMemberCount, "tier=$tier rev=$reversed must co-group busy+idle into 1 mission")
                    assertEquals(RallyReleaseReason.WAITING, m.rallyReleaseReason, "Idle unit must NOT release solo on step 0 ($tier, rev=$reversed)")
                    assertEquals(UnitTaskKind.RALLY_WAIT, obs0.units.single { it.unitId == "idle" }.tasks.firstOrNull()?.kind)

                    // Advance until busy finishes detour, enters rally zone, and triggers THRESHOLD_REACHED!
                    var released: CohortMissionEvent? = null
                    for (s in 1L until 520L) {
                        val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                        obs.cohortMissionEvents.firstOrNull { it.kind == CohortMissionEventKind.RALLY_RELEASED }?.let {
                            released = it
                            break
                        }
                    }
                    val rel = assertNotNull(released, "Mixed busy+idle rally ($tier, rev=$reversed) must release once busy joins")
                    assertEquals(RallyReleaseReason.THRESHOLD_REACHED, rel.releaseReason)
                } finally {
                    ctx.close()
                }
            }
        }
    }

    @Test
    fun r4_delayed_patrol_member_auto_aligns_at_near_and_far_spawns_and_solo_shift_patrol_detaches_cleanly() {
        // Part A: Delayed patrol member at both near (x=440) and far (x=840) spawns auto-aligns to currentLegIndex and completes 2 laps.
        for (lateX in listOf(440.0, 840.0)) {
            val scene = openScenario(
                id = "r4-late-$lateX",
                w = 64,
                h = 36,
                units = listOf(
                    UnitSpawn("vanguard", "p1", "tank", Position(440.0, 240.0), 0.0),
                    UnitSpawn("late", "p1", "tank", Position(lateX, 240.0), 0.0),
                ),
            )
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                // Pre-detour for `late` so `vanguard` completes Leg 0 (440,240) and rotates to Leg 1 (760,240) before `late` enters patrol!
                assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("pre-late", "p1", "late", Position(lateX, 420.0), ctx.world)))
                val ids = listOf("vanguard", "late")
                ctx.submitCohortBatch(ids.map { PatrolAction("p0-$it", "p1", it, Position(440.0, 240.0), append = true, world = ctx.world) })
                ctx.submitCohortBatch(ids.map { PatrolAction("p1-$it", "p1", it, Position(760.0, 240.0), append = true, world = ctx.world) })

                var reachedTwoLaps = false
                for (s in 0L until 1800L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                    val m = ctx.observePlayer(ctx.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                    if (m != null && m.lapIndex >= 2) {
                        reachedTwoLaps = true
                        break
                    }
                }
                assertTrue(reachedTwoLaps, "Late-joining member at x=$lateX must auto-align to currentLegIndex and complete >= 2 laps")
            } finally {
                ctx.close()
            }
        }

        // Part B: 2-unit single-point Patrol P0, then solo Shift+Patrol P1 on u1 -> u1 loops P0<->P1 cleanly, u2 unblocked!
        val soloScene = openScenario(
            id = "r4-solo-shift-detach",
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(200.0, 220.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(200.0, 260.0), 0.0),
                UnitSpawn("solo", "p1", "tank", Position(200.0, 420.0), 0.0),
            ),
        )
        val sCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(soloScene)).context
        try {
            val p0 = Position(360.0, 240.0)
            val p1 = Position(580.0, 240.0)
            sCtx.submitCohortBatch(
                listOf(
                    PatrolAction("c-p0-1", "p1", "u1", p0, append = false, world = sCtx.world),
                    PatrolAction("c-p0-2", "p1", "u2", p0, append = false, world = sCtx.world),
                ),
            )
            // Pure solo patrol baseline
            assertIs<ActionResult.Accepted>(sCtx.submit(PatrolAction("solo-p0", "p1", "solo", Position(360.0, 420.0), false, sCtx.world)))
            assertIs<ActionResult.Accepted>(sCtx.submit(PatrolAction("solo-p1", "p1", "solo", Position(540.0, 420.0), true, sCtx.world)))

            // Now select ONLY u1 and Shift+Patrol P1 (via 1-element submitCohortBatch, matching client Shift+P!)
            val appendRes = sCtx.submitCohortBatch(listOf(PatrolAction("u1-p1", "p1", "u1", p1, append = true, world = sCtx.world)))
            assertTrue(appendRes.single() is ActionResult.Accepted)

            // Verify u1 detached from cohort mission & has [P0(null), P1(null)], while u2 stays in mission!
            val u1Tasks = sCtx.currentStepState.units.getValue("u1").tasks
            assertEquals(2, u1Tasks.size)
            assertTrue(u1Tasks.all { it.kind == UnitTaskKind.PATROL && it.cohortMissionId == null }, "Detached solo patrol must clear cohortMissionId on trailing P0: $u1Tasks")

            var u1ReachedP1 = false
            var u1ReturnedToP0 = false
            var u2ReachedP0 = false
            var soloReachedP1 = false
            for (s in 0L until 900L) {
                sCtx.advance(Step(s, 1.0, "sim-tick"))
                val u1Pos = sCtx.currentStepState.units.getValue("u1").position
                val u2Pos = sCtx.currentStepState.units.getValue("u2").position
                val soloPos = sCtx.currentStepState.units.getValue("solo").position
                if (hypot(u1Pos.x - p1.x, u1Pos.y - p1.y) <= 45.0) u1ReachedP1 = true
                if (u1ReachedP1 && hypot(u1Pos.x - p0.x, u1Pos.y - p0.y) <= 45.0) u1ReturnedToP0 = true
                if (hypot(u2Pos.x - p0.x, u2Pos.y - p0.y) <= 45.0) u2ReachedP0 = true
                if (hypot(soloPos.x - 540.0, soloPos.y - 420.0) <= 45.0) soloReachedP1 = true
            }
            assertTrue(u1ReachedP1 && u1ReturnedToP0, "u1 must execute full P0 <-> P1 solo patrol loop without stalling")
            assertTrue(u2ReachedP0, "Remaining peer u2 must reach P0 without deadlocking")
            assertTrue(soloReachedP1, "Pure solo multi-point patrol must remain unaffected")
        } finally {
            sCtx.close()
        }

        // Part C (B1/R4): Solo Shift+Patrol WITH explicit cohortBatchId AND 2-of-3 true-subset Shift+Patrol split cleanly without deadlocking!
        val subsetScene = openScenario(
            id = "r4-subset-and-explicit-solo",
            units = listOf(
                UnitSpawn("s1", "p1", "tank", Position(200.0, 180.0), 0.0),
                UnitSpawn("s2", "p1", "tank", Position(200.0, 220.0), 0.0),
                UnitSpawn("s3", "p1", "tank", Position(200.0, 260.0), 0.0),
                UnitSpawn("e1", "p1", "tank", Position(200.0, 440.0), 0.0),
                UnitSpawn("e2", "p1", "tank", Position(200.0, 480.0), 0.0),
            ),
        )
        val subCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(subsetScene)).context
        try {
            val sp0 = Position(340.0, 220.0)
            val sp1 = Position(500.0, 220.0)
            val sp2 = Position(340.0, 340.0)
            val sAll = listOf("s1", "s2", "s3")
            subCtx.submitCohortBatch(sAll.map { PatrolAction("sp0-$it", "p1", it, sp0, false, subCtx.world) })
            subCtx.submitCohortBatch(sAll.map { PatrolAction("sp1-$it", "p1", it, sp1, true, subCtx.world) })
            // 2-of-3 true subset [s1, s2] appends sp2 -> splits cleanly into a 2-unit cohort patrol while s3 keeps [sp0, sp1]!
            subCtx.submitCohortBatch(listOf("s1", "s2").map { PatrolAction("sp2-$it", "p1", it, sp2, true, subCtx.world) })

            val ep0 = Position(340.0, 460.0)
            val ep1 = Position(540.0, 460.0)
            subCtx.submitCohortBatch(listOf("e1", "e2").map { PatrolAction("ep0-$it", "p1", it, ep0, false, subCtx.world) })
            // Solo e1 with EXPLICIT cohortBatchId="solo-b" via 1-element submitCohortBatch -> must still detach cleanly!
            subCtx.submitCohortBatch(listOf(PatrolAction("ep1-e1", "p1", "e1", ep1, true, subCtx.world, cohortBatchId = "solo-b")))
            assertTrue(subCtx.currentStepState.units.getValue("e1").tasks.all { it.cohortMissionId == null })

            var s1Lap1 = false
            var s3Lap1 = false
            var e1ReachedEp1 = false
            for (step in 0L until 1400L) {
                subCtx.advance(Step(step, 1.0, "sim-tick"))
                val obs = subCtx.observePlayer(subCtx.world, "p1")
                if ((obs.cohortMissionForUnit("s1")?.lapIndex ?: 0) >= 1) s1Lap1 = true
                if ((obs.cohortMissionForUnit("s3")?.lapIndex ?: 0) >= 1) s3Lap1 = true
                val e1Pos = subCtx.currentStepState.units.getValue("e1").position
                if (hypot(e1Pos.x - ep1.x, e1Pos.y - ep1.y) <= 45.0) e1ReachedEp1 = true
                if (s1Lap1 && s3Lap1 && e1ReachedEp1) break
            }
            assertTrue(s1Lap1 && s3Lap1, "2-of-3 subset split must complete laps for BOTH subset (s1Lap1=$s1Lap1) and remaining peer (s3Lap1=$s3Lap1)")
            assertTrue(e1ReachedEp1, "Solo explicit cohortBatchId Shift+Patrol must detach and reach ep1")
        } finally {
            subCtx.close()
        }
    }

    @Test
    fun r5_majority_engaged_uses_live_presence_duplicate_waypoints_advance_once_and_lap_leg_ledger_is_honest() {
        val base = BuildingTestContent.scenario()
        val tankSrc = base.unitDefinitions["tank"] ?: base.unitDefinitions.values.first { it.combat != null && it.building == null }
        val toughEnemy = UnitDefinition(
            id = "tough-foe",
            className = tankSrc.className,
            radius = tankSrc.radius,
            displayRadius = tankSrc.displayRadius,
            totalFrames = tankSrc.totalFrames,
            imagePath = tankSrc.imagePath,
            imageScale = tankSrc.imageScale,
            movement = tankSrc.movement,
            retainedUnconsumed = emptySet(),
            durability = DurabilityProfile(maxHp = 5000.0, deadImagePath = null),
            combat = null,
        )
        val w = 60
        val h = 36
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = base.map.tileWidth,
            tileHeight = base.map.tileHeight,
            tileSets = base.map.tileSets,
            groundGids = IntArray(w * h) { base.map.groundGids[0] },
            blocking = BlockingGrid(w, h, BooleanArray(w * h)),
        )
        val scene = base.copy(
            scenarioId = "r5-engaged-and-ledger",
            map = map,
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(300.0, 240.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(120.0, 240.0), 0.0),
                UnitSpawn("foe", "p2", "tough-foe", Position(340.0, 240.0), 180.0),
            ),
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.LOCAL, "t2")),
            unitDefinitions = base.unitDefinitions + ("tank" to tankSrc) + ("tough-foe" to toughEnemy),
            combatContract = CombatContract(320095, -1, mapOf("u1" to 1L, "u2" to 2L, "foe" to 3L), 100L),
            economyContract = EconomyContract(mapOf("p1" to 0L, "p2" to 0L)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // Submit duplicate waypoint [P0, P0, P1] to also prove duplicate legs advance at most 1 leg per step.
            val p0 = Position(300.0, 240.0)
            val p1 = Position(680.0, 240.0)
            val ids = listOf("u1", "u2")
            ctx.submitCohortBatch(ids.map { PatrolAction("l0-$it", "p1", it, p0, false, ctx.world) })
            ctx.submitCohortBatch(ids.map { PatrolAction("l1-$it", "p1", it, p0, true, ctx.world) })
            ctx.submitCohortBatch(ids.map { PatrolAction("l2-$it", "p1", it, p1, true, ctx.world) })

            // Step 0: u1 is in zone & engages foe (1/2 = 50% >= 50% majority engaged!), u2 starts outside zone.
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val mRec = ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", 1L)!!
            assertEquals(0, mRec.currentLegIndex, "With 1/2 engaged & u2 outside zone, leg must hold at 0")

            // Simulate u2 having historically arrived earlier, then moving back outside the reception zone
            // while u1 remains engaged (>= 50% engaged): majority-engaged must check LIVE currentlyInZone!
            mRec.arrivedUnitIds.add("u2")
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertEquals(
                0,
                ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", 1L)!!.currentLegIndex,
                "Majority-engaged exception must require live currentlyInZone == effectiveCount (NOT historical arrivedUnitIds)",
            )
            // Clear the synthetic historical flag on the committed Step-1 state before testing u2's real arrival ledger.
            ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", 1L)!!.arrivedUnitIds.remove("u2")

            // Disengage by eliminating foe -> u2 genuinely enters zone -> duplicate waypoints [P0, P0, P1] advance AT MOST 1 leg per step!
            ctx.currentStepState.units.getValue("foe").let { it.health = 0.0; it.deathPending = true }
            ctx.currentStepState.units.getValue("u2").position = p0
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            val legAfterStep2 = ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", 1L)!!.currentLegIndex
            assertEquals(1, legAfterStep2, "Duplicate consecutive waypoints must advance at most 1 leg per step")

            // Verify per-(lap, leg) real arrival ledger recorded ONLY genuinely arrived units.
            val lap0Leg0Arrivals = ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", 1L)!!.realArrivalsForLapLeg(0, 0)
            assertTrue("u1" in lap0Leg0Arrivals && "u2" in lap0Leg0Arrivals)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun r6_manual_release_step0_and_boundary_transitions_report_live_shortfall_and_distinct_event_counts() {
        val base = BuildingTestContent.scenario()
        val tankSrc = base.unitDefinitions["tank"] ?: base.unitDefinitions.values.first { it.building == null }

        fun runBoundaryCase(
            caseId: String,
            u1Start: Position,
            u2Start: Position,
            setupBeforeRelease: (SimulationContext) -> Long = { 0L },
            mutateOnReleaseStep: (SimulationContext) -> Unit = {},
            expectedArrived: Int,
            expectedEffective: Int,
            expectedShortfall: Int,
        ) {
            val w = 60
            val h = 40
            val map = MapDefinition(
                widthTiles = w,
                heightTiles = h,
                tileWidth = base.map.tileWidth,
                tileHeight = base.map.tileHeight,
                tileSets = base.map.tileSets,
                groundGids = IntArray(w * h) { base.map.groundGids[0] },
                blocking = BlockingGrid(w, h, BooleanArray(w * h)),
            )
            val scene = base.copy(
                scenarioId = "r6-$caseId",
                map = map,
                players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
                unitDefinitions = base.unitDefinitions + ("tank" to tankSrc),
                units = listOf(
                    UnitSpawn("u1", "p1", "tank", u1Start, 0.0),
                    UnitSpawn("u2", "p1", "tank", u2Start, 0.0),
                ),
                combatContract = CombatContract(320096, -1, mapOf("u1" to 1L, "u2" to 2L), 50L),
                economyContract = EconomyContract(mapOf("p1" to 0L, "p2" to 0L)),
            )
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val ids = listOf("u1", "u2")
                val anchor = Position(760.0, 230.0)
                ctx.submitCohortBatch(ids.map { RallyWaitAction("r-$it", "p1", it, anchor, RallyThresholdTier.FULL_100, null, ctx.world) })
                ctx.submitCohortBatch(ids.map { MoveAction("m-$it", "p1", it, Position(920.0, 230.0), ctx.world, append = true) })
                val nextStep = setupBeforeRelease(ctx)
                val mid = ctx.observePlayer(ctx.world, "p1").cohortMissions.single { it.kind == CohortMissionKind.RALLY_WAIT }.missionId
                mutateOnReleaseStep(ctx)
                assertIs<ActionResult.Accepted>(ctx.submit(ReleaseRallyAction("rel-$caseId", "p1", mid, ctx.world)))
                ctx.advance(Step(nextStep, 1.0, "sim-tick"))
                val p1Obs = ctx.observePlayer(ctx.world, "p1")
                val requested = p1Obs.cohortMissionEvents.filter { it.kind == CohortMissionEventKind.RALLY_RELEASE_REQUESTED }
                val released = p1Obs.cohortMissionEvents.filter { it.kind == CohortMissionEventKind.RALLY_RELEASED }
                assertEquals(1, requested.size, "$caseId must emit exactly 1 RALLY_RELEASE_REQUESTED")
                assertEquals(1, released.size, "$caseId must emit exactly 1 RALLY_RELEASED")
                val rel = released.single()
                assertEquals(RallyReleaseReason.RELEASED_MANUALLY, rel.releaseReason)
                assertEquals(expectedArrived, rel.arrivedCount, "$caseId arrivedCount mismatch")
                assertEquals(expectedEffective, rel.effectiveCount, "$caseId effectiveCount mismatch")
                assertEquals(expectedShortfall, rel.missingShortfallCount, "$caseId missingShortfallCount mismatch")
            } finally {
                ctx.close()
            }
        }

        // 1) Step-0 both distant -> 0/2, shortfall 2
        runBoundaryCase("step0-both-distant", Position(80.0, 200.0), Position(80.0, 260.0), expectedArrived = 0, expectedEffective = 2, expectedShortfall = 2)
        // 2) u1 inside zone, u2 distant -> 1/2, shortfall 1
        runBoundaryCase("one-in-zone", Position(760.0, 230.0), Position(80.0, 260.0), expectedArrived = 1, expectedEffective = 2, expectedShortfall = 1)
        // 3) u1 enters on step 0 then leaves zone before manual release on step 1 -> live 0/2, shortfall 2
        runBoundaryCase(
            caseId = "enter-then-leave",
            u1Start = Position(760.0, 230.0),
            u2Start = Position(80.0, 260.0),
            setupBeforeRelease = { c ->
                c.advance(Step(0L, 1.0, "sim-tick"))
                assertEquals(1, c.observePlayer(c.world, "p1").cohortMissions.single { it.kind == CohortMissionKind.RALLY_WAIT }.arrivedCount)
                1L
            },
            mutateOnReleaseStep = { c -> c.currentStepState.units.getValue("u1").position = Position(120.0, 230.0) },
            expectedArrived = 0,
            expectedEffective = 2,
            expectedShortfall = 2,
        )
        // 4) u2 dies on the same step as manual release while u1 is distant -> live 0/1, shortfall 1
        runBoundaryCase(
            caseId = "death-coincides-release",
            u1Start = Position(80.0, 200.0),
            u2Start = Position(80.0, 260.0),
            setupBeforeRelease = { c -> c.advance(Step(0L, 1.0, "sim-tick")); 1L },
            mutateOnReleaseStep = { c -> c.currentStepState.units.getValue("u2").let { it.health = 0.0; it.deathPending = true } },
            expectedArrived = 0,
            expectedEffective = 1,
            expectedShortfall = 1,
        )
    }

    @Test
    fun r7_explicit_rally_escort_paces_decouples_recouples_and_release_only_skips_same_cohort_pre_move() {
        // Part A: Explicit RallyWaitAction(cohortEscort = true) fast+slow mixed squad paces, decouples when blocked, and recouples!
        val base = TestContentFactory.openScenario()
        val tankSrc = base.unitDefinitions.getValue("tank")
        val fastScout = TestContentFactory.unitWith(tankSrc, movement = tankSrc.movement.copy(moveSpeed = 2.6))
        val slowHeavy = TestContentFactory.unitWith(tankSrc, movement = tankSrc.movement.copy(moveSpeed = 1.0))
        val w = 64
        val h = 30
        val blocked = BooleanArray(w * h)
        // Deep detour wall for slowHeavy at x=col 10, rows 0..24 so progressLag stays > 220px past 90 ticks
        for (r in 0..24) blocked[r * w + 10] = true
        val scene = openScenario(
            id = "r7-rally-escort-pacing",
            w = w,
            h = h,
            blocked = blocked,
            units = listOf(
                UnitSpawn("fast-1", "p1", "fast_scout", Position(340.0, 220.0), 90.0),
                UnitSpawn("fast-2", "p1", "fast_scout", Position(340.0, 260.0), 90.0),
                UnitSpawn("slow-3", "p1", "slow_heavy", Position(60.0, 80.0), 90.0),
            ),
            extraDefs = mapOf("fast_scout" to fastScout, "slow_heavy" to slowHeavy),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val rallyPt = Position(1140.0, 240.0)
            val ids = listOf("fast-1", "fast-2", "slow-3")
            val res = ctx.submitCohortBatch(
                ids.map { RallyWaitAction("re-$it", "p1", it, rallyPt, RallyThresholdTier.FULL_100, null, ctx.world, cohortEscort = true) },
            )
            assertTrue(res.all { it is ActionResult.Accepted })

            var slowedSamples = 0
            var slowedSum = 0.0
            var decoupledSeen = false
            var accelSamples = 0
            var accelSum = 0.0
            for (s in 0L until 320L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                val f1 = ctx.currentStepState.units.getValue("fast-1")
                val s3 = ctx.currentStepState.units.getValue("slow-3")
                if (s in 25L..75L && !s3.cohortPacingDecoupled) {
                    slowedSum += f1.speed
                    slowedSamples++
                }
                if (s3.cohortPacingDecoupled) {
                    decoupledSeen = true
                    if (f1.moveTarget != null && accelSamples < 35) {
                        accelSum += f1.speed
                        accelSamples++
                    }
                }
            }
            assertTrue(slowedSamples > 0 && decoupledSeen && accelSamples > 0, "Expected escort pacing then decoupling (slow=$slowedSamples, dec=$decoupledSeen, accel=$accelSamples)")
            assertTrue(
                (accelSum / accelSamples) > (slowedSum / slowedSamples) * 1.25,
                "Explicit RallyWait(cohortEscort=true) must pace vanguard before decouple (${slowedSum / slowedSamples}) and accelerate after (${accelSum / accelSamples})",
            )

            // Let slow-3 naturally finish the detour around the wall, catch up, recouple, and release FULL_100 (zero teleport!).
            var recoupled = false
            var released = false
            for (s in 320L until 1800L) {
                val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                if (!ctx.currentStepState.units.getValue("slow-3").cohortPacingDecoupled) {
                    recoupled = true
                }
                if (obs.cohortMissionEvents.any { it.kind == CohortMissionEventKind.RALLY_RELEASED }) {
                    released = true
                    break
                }
            }
            assertTrue(recoupled, "Naturally caught-up straggler must recouple without artificial teleport")
            assertTrue(released, "FULL_100 rally must naturally release once straggler catches up")
        } finally {
            ctx.close()
        }

        // Part B: Rally release MUST NOT delete an independent solo pre-rally MoveAction!
        val indScene = openScenario(
            id = "r7-preserve-solo-move",
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(100.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(420.0, 200.0), 0.0),
            ),
        )
        val iCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(indScene)).context
        try {
            // u1 has an INDEPENDENT solo MoveAction to (100, 480) — NOT a same-cohort move!
            assertIs<ActionResult.Accepted>(iCtx.submit(MoveAction("solo-move-u1", "p1", "u1", Position(100.0, 480.0), iCtx.world)))
            iCtx.submitCohortBatch(
                listOf(
                    RallyWaitAction("rw-1", "p1", "u1", Position(420.0, 200.0), RallyThresholdTier.FAST_60, 2L, iCtx.world, append = true),
                    RallyWaitAction("rw-2", "p1", "u2", Position(420.0, 200.0), RallyThresholdTier.FAST_60, 2L, iCtx.world, append = true),
                ),
            )
            iCtx.submitCohortBatch(
                listOf(
                    AttackMoveAction("post-1", "p1", "u1", Position(760.0, 200.0), iCtx.world, append = true),
                    AttackMoveAction("post-2", "p1", "u2", Position(760.0, 200.0), iCtx.world, append = true),
                ),
            )
            for (s in 0L until 10L) iCtx.advance(Step(s, 1.0, "sim-tick"))
            val u1Head = iCtx.observe().units.single { it.unitId == "u1" }.tasks.firstOrNull()
            assertEquals("solo-move-u1", u1Head?.actionId, "Rally release must NEVER skip an independent solo MoveAction!")
        } finally {
            iCtx.close()
        }

        // Part C (B3/R7): Rally release must NEVER delete independent pre-rally BuildAction, RepairUnitAction, or LoadAction!
        run {
            val bldBase = BuildingTestContent.scenario()
            val unitsDir = System.getProperty("public.fixtures.dir")
                ?.let { java.nio.file.Path.of(it).resolve("build-economy/factory/units") }
                ?: generateSequence(java.nio.file.Path.of("").toAbsolutePath()) { it.parent }
                    .first { java.nio.file.Files.isDirectory(it.resolve("SimulationTest/public")) }
                    .resolve("SimulationTest/public/inputs/build-economy/factory/units")
            val builderDef = assertIs<com.rustedwarfare.reforge.core.content.ContentResult.Success<UnitDefinition>>(
                com.rustedwarfare.reforge.core.content.ContentLoader.loadLegacyUnit("builder", unitsDir.resolve("builder.properties")),
            ).value
            val factoryDef = assertIs<com.rustedwarfare.reforge.core.content.ContentResult.Success<UnitDefinition>>(
                com.rustedwarfare.reforge.core.content.ContentLoader.loadLegacyUnit("factory", unitsDir.resolve("landFactory.properties")),
            ).value
            val dropshipDef = DropshipScene.definition()
            val flatW = 48
            val flatH = 32
            val flatMap = MapDefinition(
                widthTiles = flatW,
                heightTiles = flatH,
                tileWidth = bldBase.map.tileWidth,
                tileHeight = bldBase.map.tileHeight,
                tileSets = bldBase.map.tileSets,
                groundGids = IntArray(flatW * flatH) { bldBase.map.groundGids[0] },
                blocking = BlockingGrid(flatW, flatH, BooleanArray(flatW * flatH)),
            )
            val workScene = bldBase.copy(
                scenarioId = "r7-preserve-build-repair-load",
                map = flatMap,
                unitDefinitions = bldBase.unitDefinitions + mapOf(
                    builderDef.id to builderDef,
                    factoryDef.id to factoryDef,
                    dropshipDef.id to dropshipDef,
                ),
                units = listOf(
                    UnitSpawn("b-build", "p1", builderDef.id, Position(120.0, 140.0), 0.0),
                    UnitSpawn("b-repair", "p1", builderDef.id, Position(120.0, 240.0), 0.0),
                    UnitSpawn("b-load", "p1", builderDef.id, Position(120.0, 340.0), 0.0),
                    UnitSpawn("ally-dmg", "p1", factoryDef.id, Position(260.0, 240.0), 0.0),
                    UnitSpawn("air-trans", "p1", dropshipDef.id, Position(280.0, 340.0), 0.0),
                    UnitSpawn("peer-wait", "p1", builderDef.id, Position(360.0, 140.0), 0.0),
                ),
                combatContract = CombatContract(
                    320097,
                    -1,
                    mapOf("b-build" to 1L, "b-repair" to 2L, "b-load" to 3L, "ally-dmg" to 4L, "air-trans" to 5L, "peer-wait" to 6L),
                    50L,
                ),
                economyContract = EconomyContract(mapOf("p1" to 5000L, "p2" to 0L)),
                maintenanceContract = MaintenanceContract(mapOf(factoryDef.id to 700L)),
            )
            val wCtx = DropshipScene.open(workScene)
            try {
                // Damage ally-dmg building so RepairUnitAction is valid and non-trivial.
                wCtx.currentStepState.units.getValue("ally-dmg").health = 10.0
                val buildRes = wCtx.submit(BuildAction("ind-build", "p1", "b-build", factoryDef.id, Position(240.0, 120.0), "a".repeat(32), wCtx.world))
                assertIs<ActionResult.Accepted>(buildRes, "BuildAction rejected: $buildRes")
                val repairRes = wCtx.submit(RepairUnitAction("ind-repair", "p1", "b-repair", "ally-dmg", wCtx.world))
                assertIs<ActionResult.Accepted>(repairRes, "RepairUnitAction rejected: $repairRes")
                val loadRes = wCtx.submit(LoadAction("ind-load", "p1", "b-load", "air-trans", LoadDirection.INTO, wCtx.world))
                assertIs<ActionResult.Accepted>(loadRes, "LoadAction rejected: $loadRes")
                val workers = listOf("b-build", "b-repair", "b-load", "peer-wait")
                wCtx.submitCohortBatch(
                    workers.map { RallyWaitAction("rw-w-$it", "p1", it, Position(360.0, 140.0), RallyThresholdTier.FAST_60, 2L, wCtx.world, append = true) },
                )
                wCtx.submitCohortBatch(
                    workers.map { MoveAction("post-w-$it", "p1", it, Position(520.0, 140.0), wCtx.world, append = true) },
                )
                for (s in 0L until 6L) wCtx.advance(Step(s, 1.0, "sim-tick"))
                val byId = wCtx.observe().units.associateBy { it.unitId }
                assertEquals(UnitTaskKind.BUILD, byId.getValue("b-build").tasks.firstOrNull()?.kind, "Rally release must preserve independent BuildAction")
                assertEquals(UnitTaskKind.CONSTRUCT, byId.getValue("b-repair").tasks.firstOrNull()?.kind, "Rally release must preserve independent RepairUnitAction")
                assertEquals(UnitTaskKind.LOAD_INTO, byId.getValue("b-load").tasks.firstOrNull()?.kind, "Rally release must preserve independent LoadAction")
            } finally {
                wCtx.close()
            }
        }
    }

    @Test
    fun r8_and_mc5_planner_critical_253_all_permutations_identical_and_patrol_leg_anchor_linear_order_invariant() {
        // Exact 253rd critical input from final cross-review where floating-point centroid rounding flipped 180°.
        val baseInputs = listOf(
            FormationMemberInput("k0", Position(638.4615384615385, 100.0), MovementType.LAND, 12.0, roleRank = 0),
            FormationMemberInput("k1", Position(529.0598290598291, 160.0), MovementType.LAND, 12.0, roleRank = 0),
            FormationMemberInput("k2", Position(283.7606837606838, 220.0), MovementType.LAND, 12.0, roleRank = 0),
        )
        val spec = FormationSpec(
            lineStart = Position(483.76068476068383, 200.0),
            lineEnd = Position(483.76068476068383, 420.0),
            shape = FormationShape.RECTANGLE,
            spacing = FormationSpacingTier.STANDARD,
            assignment = FormationAssignmentStrategy.ROLE_LAYERED,
        )
        val perms = listOf(
            listOf(0, 1, 2),
            listOf(0, 2, 1),
            listOf(1, 0, 2),
            listOf(1, 2, 0),
            listOf(2, 0, 1),
            listOf(2, 1, 0),
        )
        val baseline = FormationSlotPlanner.plan(baseInputs, spec, 1000.0, 800.0) { _, _, _ -> true }
        for (p in perms) {
            val ordered = p.map { baseInputs[it] }
            val actual = FormationSlotPlanner.plan(ordered, spec, 1000.0, 800.0) { _, _, _ -> true }
            assertEquals(baseline.facingAngle.toRawBits(), actual.facingAngle.toRawBits(), "Facing flipped for perm=$p")
            assertEquals(baseline.assignments, actual.assignments, "Assignments differed for perm=$p")
        }

        // MC5: PatrolLegSpec 500-unit anchor reduction is O(N) dirty-marked insertion + single O(N log N)
        // canonical sort on first read/seal & bit-identical across forward/reversed insertion.
        val legFwd = PatrolLegSpec(legId = 0)
        val legRev = PatrolLegSpec(legId = 0)
        val pts = (0 until 500).map { i -> "u-%04d".format(i) to Position(100.1234567 * (i % 17), 200.9876543 * (i / 17)) }
        for ((uid, pt) in pts) legFwd.addMemberSlot(uid, pt, 90.0)
        for ((uid, pt) in pts.reversed()) legRev.addMemberSlot(uid, pt, 90.0)
        assertEquals(legFwd.commonAnchor.x.toRawBits(), legRev.commonAnchor.x.toRawBits())
        assertEquals(legFwd.commonAnchor.y.toRawBits(), legRev.commonAnchor.y.toRawBits())
        assertTrue(legFwd.hasDistinctSlots)
    }

    @Test
    fun r9_1_wall_clock_multi_window_p95_gate_catches_10_percent_sparse_tail_regression() {
        val rng = java.util.Random(32009L)
        val members500 = (0 until 500).map { i ->
            FormationMemberInput(
                unitId = "u-%04d".format(i),
                position = Position(200.0 + rng.nextDouble() * 400.0, 400.0 + rng.nextDouble() * 1800.0),
                movementType = MovementType.LAND,
                outerRadius = if (i % 3 == 0) 14.0 else 10.0,
                roleRank = i % 3,
            )
        }
        val spec = FormationSpec(
            lineStart = Position(1800.0, 400.0),
            lineEnd = Position(1800.0, 2200.0),
            shape = FormationShape.RECTANGLE,
            spacing = FormationSpacingTier.STANDARD,
            assignment = FormationAssignmentStrategy.ROLE_LAYERED,
        )
        // Warm up past C2 threshold before running the exact 5x60 multi-window wall-clock gate.
        var sink = 0
        repeat(120) {
            sink += FormationSlotPlanner.plan(members500, spec, 4000.0, 4000.0) { _, _, _ -> true }.assignments.size
        }

        // Negative control on real 500-unit planning: 10% sparse tail (>= 2.2 ms) keeps wall median < 1.0 ms
        // while the active high-resolution P95 gate MUST detect the >= 2.0 ms tail and fail < 1.0 ms!
        val useHighResCpu = PlannerLatencyGate.probeHighResThreadCpuClock()
        if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
            assertFalse(useHighResCpu, "Coarse Windows ThreadMXBean clock must be rejected by resolution probe")
        }
        val bean = if (useHighResCpu) ManagementFactory.getThreadMXBean() else null
        var blackhole = 0x9E3779B97F4A7C15UL.toLong()
        val stats = PlannerLatencyGate.measure { callIdx ->
            val c0 = bean?.currentThreadCpuTime ?: 0L
            val w0 = System.nanoTime()
            val res = FormationSlotPlanner.plan(members500, spec, 4000.0, 4000.0) { _, _, _ -> true }
            sink += res.assignments.size
            if (callIdx % 10 == 9) {
                // Inject >= 2.2 ms compute work on 10% of invocations (burns both CPU and wall time).
                while (
                    if (bean != null) (bean.currentThreadCpuTime - c0) < 2_200_000L
                    else (System.nanoTime() - w0) < 2_200_000L
                ) {
                    repeat(100) { blackhole = blackhole * 6364136223846793005L + 1L }
                }
            }
        }
        assertTrue(sink > 0 && blackhole != Long.MIN_VALUE)
        val diag = stats.formatDiag()
        assertTrue(stats.wallMedianMs < 1.0, "Negative control wall median must remain < 1.0 ms ($diag)")
        assertTrue(stats.effectiveP95Ms >= 2.0, "High-res P95 gate must detect 10% sparse >= 2ms spikes ($diag)")
        assertTrue(stats.overLimitCount >= 30, "Expected >= 30/300 samples over 1.0ms ($diag)")
        assertFailsWith<AssertionError> {
            assertTrue(stats.effectiveP95Ms < 1.0, "Expected < 1.0 ms effective P95 ($diag)")
        }
    }

    @Test
    fun mc4_dynamic_blocker_removal_and_mc6_large_hull_and_cross_water_connectivity_controls() {
        // MC6 Part A: Large-hull (r=36) vs standard-hull (r=12) reception radius scales cleanly by boundingRadius.
        val base = TestContentFactory.openScenario()
        val tankSrc = base.unitDefinitions.getValue("tank")
        val largeHullDef = TestContentFactory.unitWith(tankSrc, radius = 36.0)
        val hoverDef = TestContentFactory.unitWith(tankSrc, movement = tankSrc.movement.copy(type = MovementType.HOVER))

        val rSmall = run {
            val s = openScenario(
                id = "mc6-small-hull",
                units = (0 until 10).map { i -> UnitSpawn("s-$i", "p1", "tank", Position(100.0 + i * 24.0, 200.0), 0.0) },
            )
            val c = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
            try {
                CohortReceptionEvaluator.computeReceptionRadius(c.currentStepState.units.values)
            } finally {
                c.close()
            }
        }
        val rLarge = run {
            val s = openScenario(
                id = "mc6-large-hull",
                units = (0 until 10).map { i -> UnitSpawn("l-$i", "p1", "large_hull", Position(100.0 + i * 80.0, 200.0), 0.0) },
                extraDefs = mapOf("large_hull" to largeHullDef),
            )
            val c = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
            try {
                CohortReceptionEvaluator.computeReceptionRadius(c.currentStepState.units.values)
            } finally {
                c.close()
            }
        }
        assertTrue(rLarge > rSmall, "Large hull radius ($rLarge) must exceed small hull radius ($rSmall)")

        // MC6 Part B: Cross-water connectivity — land tank separated by river cannot fake-arrive, while HOVER can!
        val w = 36
        val h = 24
        val water = BooleanArray(w * h)
        // River at columns 16..18 (blocks LAND via blocking grid, passable to HOVER via hoverBlockingOverride!)
        for (r in 0 until h) {
            for (c in 16..18) water[r * w + c] = true
        }
        val scene = openScenario(
            id = "mc6-cross-water-connectivity",
            w = w,
            h = h,
            blocked = water,
            water = water,
            units = listOf(
                UnitSpawn("land-1", "p1", "tank", Position(15.0 * 20.0, 12.0 * 20.0), 90.0),
                UnitSpawn("hover-1", "p1", "hover_tank", Position(15.0 * 20.0, 12.0 * 20.0), 90.0),
            ),
            extraDefs = mapOf("hover_tank" to hoverDef),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val eastBankAnchor = Position(20.0 * 20.0, 12.0 * 20.0)
            val landUnit = ctx.currentStepState.units.getValue("land-1")
            val hoverUnit = ctx.currentStepState.units.getValue("hover-1")
            // Both are only 100 px (< 140 px radius) from eastBankAnchor, yet river strictly disconnects LAND while HOVER is connected!
            assertFalse(
                CohortReceptionEvaluator.isUnitInConnectedReceptionZone(ctx, landUnit, eastBankAnchor, scene.map, 140.0),
                "Land unit across impassable river must NOT fake-arrive inside connected reception zone",
            )
            assertTrue(
                CohortReceptionEvaluator.isUnitInConnectedReceptionZone(ctx, hoverUnit, eastBankAnchor, scene.map, 140.0),
                "Hover unit across river must be connected to reception zone on east bank",
            )
        } finally {
            ctx.close()
        }

        // MC4: Dynamic building blocking a doorway temporarily marks unit unreachable; removing building restores patrol rotation!
        val bldBase = BuildingTestContent.scenario()
        val bw = 32
        val bh = 24
        val bBlocked = BooleanArray(bw * bh)
        for (r in 0 until bh) {
            if (r !in 10..12) bBlocked[r * bw + 12] = true
        }
        val bMap = MapDefinition(
            widthTiles = bw,
            heightTiles = bh,
            tileWidth = bldBase.map.tileWidth,
            tileHeight = bldBase.map.tileHeight,
            tileSets = bldBase.map.tileSets,
            groundGids = IntArray(bw * bh) { bldBase.map.groundGids[0] },
            blocking = BlockingGrid(bw, bh, bBlocked),
        )
        val tankId = bldBase.unitDefinitions.keys.first { it == "tank" || bldBase.unitDefinitions[it]?.building == null }
        val bScene = bldBase.copy(
            scenarioId = "mc4-dynamic-door-patrol",
            map = bMap,
            units = listOf(
                UnitSpawn("p-east", "p1", tankId, Position(340.0, 220.0), 0.0),
                UnitSpawn("p-west", "p1", tankId, Position(100.0, 220.0), 0.0),
                UnitSpawn("door-plug", "p1", "landFactory", Position(12.5 * bMap.tileWidth, 11.5 * bMap.tileHeight), 0.0),
            ),
            combatContract = CombatContract(320094, -1, mapOf("p-east" to 1L, "p-west" to 2L, "door-plug" to 3L), 20L),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 0L)),
        )
        val bCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(bScene)).context
        try {
            val ids = listOf("p-east", "p-west")
            bCtx.submitCohortBatch(ids.map { PatrolAction("d1-$it", "p1", it, Position(580.0, 220.0), false, bCtx.world) })
            bCtx.submitCohortBatch(ids.map { PatrolAction("d2-$it", "p1", it, Position(340.0, 420.0), true, bCtx.world) })
            for (s in 0L until 40L) bCtx.advance(Step(s, 1.0, "sim-tick"))
            assertEquals(1, bCtx.observePlayer(bCtx.world, "p1").cohortMissions.single().unreachableCount)

            // Destroy dynamic blocker -> terrain revision bumps -> p-west re-evaluates as reachable!
            bCtx.currentStepState.units.getValue("door-plug").let { it.health = 0.0; it.deathPending = true }
            var reconnected = false
            for (s in 40L until 260L) {
                bCtx.advance(Step(s, 1.0, "sim-tick"))
                val m = bCtx.observePlayer(bCtx.world, "p1").cohortMissions.single()
                if (m.unreachableCount == 0 && m.effectiveMemberCount == 2) {
                    reconnected = true
                    break
                }
            }
            assertTrue(reconnected, "Removing dynamic doorway building must re-evaluate reachability and restore effectiveMemberCount=2")
        } finally {
            bCtx.close()
        }
    }
}

internal object PlannerLatencyGate {
    data class Stats(
        val clockMode: String,
        val wallMedianMs: Double,
        val effectiveP95Ms: Double,
        val wallP95Ms: Double,
        val maxMs: Double,
        val overLimitCount: Int,
        val totalSamples: Int,
    ) {
        fun formatDiag(): String =
            "mode=$clockMode, wallMedian=${"%.3f".format(wallMedianMs)}ms, " +
                "effectiveP95=${"%.3f".format(effectiveP95Ms)}ms, " +
                "wallP95=${"%.3f".format(wallP95Ms)}ms, " +
                "max=${"%.3f".format(maxMs)}ms, " +
                "over1ms=$overLimitCount/$totalSamples"
    }

    @Volatile
    private var probeSink: Long = 0L

    /**
     * Empirically probes per-thread CPU clock resolution via 5 consecutive 0.20 ms spins.
     * On Windows (15.625 ms GetThreadTimes quantum) each spin reads 0 ns or 15.625 ms and fails;
     * on Linux (CLOCK_THREAD_CPUTIME_ID) each spin reads ~0.20 ms and proves sub-ms accuracy
     * immune to parallel-fork CFS preemption.
     */
    fun probeHighResThreadCpuClock(): Boolean {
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
        probeSink = sink
        return true
    }

    fun measure(
        windows: Int = 5,
        samplesPerWindow: Int = 60,
        block: (callIdx: Int) -> Unit,
    ): Stats {
        val useHighResCpu = probeHighResThreadCpuClock()
        val bean = if (useHighResCpu) ManagementFactory.getThreadMXBean() else null
        val wallWindowMedians = DoubleArray(windows)
        val wallWindowP95s = DoubleArray(windows)
        val effectiveWindowP95s = DoubleArray(windows)
        var maxMs = 0.0
        var overLimitCount = 0
        var callIdx = 0
        for (w in 0 until windows) {
            val wallSamplesMs = DoubleArray(samplesPerWindow)
            val effectiveSamplesMs = DoubleArray(samplesPerWindow)
            for (i in 0 until samplesPerWindow) {
                val w0 = System.nanoTime()
                val c0 = bean?.currentThreadCpuTime ?: 0L
                block(callIdx++)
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
        return Stats(
            clockMode = if (useHighResCpu) "high-res-thread-cpu" else "wall-clock",
            wallMedianMs = wallWindowMedians[windows / 2],
            effectiveP95Ms = effectiveWindowP95s[windows / 2],
            wallP95Ms = wallWindowP95s[windows / 2],
            maxMs = maxMs,
            overLimitCount = overLimitCount,
            totalSamples = windows * samplesPerWindow,
        )
    }
}

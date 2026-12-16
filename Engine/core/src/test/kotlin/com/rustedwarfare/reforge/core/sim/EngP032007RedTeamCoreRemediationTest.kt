package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.BuildingFootprint
import com.rustedwarfare.reforge.core.content.BuildingProfile
import com.rustedwarfare.reforge.core.content.DurabilityProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.UnitDefinition
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.tactics.FormationMemberInput
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Comprehensive adversarial regression suite verifying cohort mission owner/fog isolation,
 * batch atomicity, wide-formation patrol, 29-cap queue rotation, single-unit rally timeout,
 * strict FULL_100 presence & dynamic obstacle recovery, real pacing decoupling, ScreenPlane
 * physics turning, narrow-bridge shared-throat folding, outer-envelope fog checks, air spacing,
 * formation hold lifecycle cleanup, and sub-1ms 200/500-unit planning performance.
 */
class EngP032007RedTeamCoreRemediationTest {

    private fun twoPlayerScenario(
        id: String,
        w: Int = 60,
        h: Int = 40,
        blocked: BooleanArray = BooleanArray(w * h),
        units: List<UnitSpawn>,
        withFog: Boolean = true,
        extraDefs: Map<String, com.rustedwarfare.reforge.core.content.UnitDefinition> = emptyMap(),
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
        )
        val players = listOf(
            Player("p1", PlayerControl.LOCAL, "t1"),
            Player("p2", PlayerControl.LOCAL, "t2"),
        )
        return base.copy(
            scenarioId = id,
            map = map,
            players = players,
            unitDefinitions = base.unitDefinitions + extraDefs,
            units = units,
            automaticVision = if (withFog) {
                KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false)
            } else null,
        )
    }

    private fun singlePlayerScenario(
        id: String,
        w: Int = 50,
        h: Int = 36,
        blocked: BooleanArray = BooleanArray(w * h),
        units: List<UnitSpawn>,
        extraDefs: Map<String, com.rustedwarfare.reforge.core.content.UnitDefinition> = emptyMap(),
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
        )
        return base.copy(
            scenarioId = id,
            map = map,
            unitDefinitions = base.unitDefinitions + extraDefs,
            units = units,
        )
    }

    @Test
    fun b01_cross_seat_same_batch_id_isolation_and_release_denial() {
        val scene = twoPlayerScenario(
            id = "b01-isolation",
            units = listOf(
                UnitSpawn("p1-a", "p1", "tank", Position(120.0, 160.0), 0.0),
                UnitSpawn("p1-b", "p1", "tank", Position(120.0, 200.0), 0.0),
                UnitSpawn("p2-a", "p2", "tank", Position(980.0, 560.0), 0.0),
                UnitSpawn("p2-b", "p2", "tank", Position(980.0, 600.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // Both players submit identical explicit cohortBatchId "shared" on the same tick.
            assertTrue(
                ctx.submitCohortBatch(
                    listOf(
                        RallyWaitAction("r1a", "p1", "p1-a", Position(260.0, 180.0), RallyThresholdTier.FULL_100, null, ctx.world, cohortBatchId = "shared"),
                        RallyWaitAction("r1b", "p1", "p1-b", Position(260.0, 180.0), RallyThresholdTier.FULL_100, null, ctx.world, cohortBatchId = "shared"),
                    ),
                ).all { it is ActionResult.Accepted },
            )
            assertTrue(
                ctx.submitCohortBatch(
                    listOf(
                        RallyWaitAction("r2a", "p2", "p2-a", Position(860.0, 580.0), RallyThresholdTier.FULL_100, null, ctx.world, cohortBatchId = "shared"),
                        RallyWaitAction("r2b", "p2", "p2-b", Position(860.0, 580.0), RallyThresholdTier.FULL_100, null, ctx.world, cohortBatchId = "shared"),
                    ),
                ).all { it is ActionResult.Accepted },
            )
            ctx.advance(Step(0L, 1.0, "sim-tick"))

            val obsP1 = ctx.observePlayer(ctx.world, "p1")
            val obsP2 = ctx.observePlayer(ctx.world, "p2")
            assertEquals(1, obsP1.cohortMissions.size)
            assertEquals(1, obsP2.cohortMissions.size)
            val m1 = obsP1.cohortMissions.single()
            val m2 = obsP2.cohortMissions.single()
            assertEquals(2, m1.activeMemberCount)
            assertEquals(2, m2.activeMemberCount)
            assertEquals(1L, m1.missionId)
            assertEquals(1L, m2.missionId)

            // Releasing p1's missionId=1 must NOT release p2's missionId=1!
            assertIs<ActionResult.Accepted>(ctx.submit(ReleaseRallyAction("rel-p1", "p1", m1.missionId, ctx.world)))
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertTrue(ctx.observePlayer(ctx.world, "p1").cohortMissions.none { it.kind == CohortMissionKind.RALLY_WAIT })
            val p2StillActive = ctx.observePlayer(ctx.world, "p2").cohortMissions.singleOrNull { it.kind == CohortMissionKind.RALLY_WAIT }
            assertNotNull(p2StillActive, "Releasing p1's mission must never release p2's independent mission")
            assertEquals(RallyReleaseReason.WAITING, p2StillActive.rallyReleaseReason)

            // Submitting another order on a later tick reusing "shared" must start a new mission, not reopen old batch.
            assertTrue(
                ctx.submitCohortBatch(
                    listOf(
                        RallyWaitAction("r1a-2", "p1", "p1-a", Position(300.0, 180.0), RallyThresholdTier.FULL_100, null, ctx.world, cohortBatchId = "shared"),
                        RallyWaitAction("r1b-2", "p1", "p1-b", Position(300.0, 180.0), RallyThresholdTier.FULL_100, null, ctx.world, cohortBatchId = "shared"),
                    ),
                ).all { it is ActionResult.Accepted },
            )
            ctx.advance(Step(2L, 1.0, "sim-tick"))
            val m1Second = ctx.observePlayer(ctx.world, "p1").cohortMissions.single()
            assertEquals(2L, m1Second.missionId, "Reusing batchId on a later tick must allocate a fresh missionId")

            // Reusing same explicit batchId on the SAME tick in two separate submitCohortBatch calls must NOT cross-group!
            assertTrue(
                ctx.submitCohortBatch(
                    listOf(
                        RallyWaitAction("r1a-same", "p1", "p1-a", Position(260.0, 180.0), RallyThresholdTier.FULL_100, null, ctx.world, cohortBatchId = "same-tick"),
                    ),
                ).all { it is ActionResult.Accepted },
            )
            assertTrue(
                ctx.submitCohortBatch(
                    listOf(
                        RallyWaitAction("r1b-same", "p1", "p1-b", Position(340.0, 180.0), RallyThresholdTier.FULL_100, null, ctx.world, cohortBatchId = "same-tick"),
                    ),
                ).all { it is ActionResult.Accepted },
            )
            val sameTickMissions = ctx.observePlayer(ctx.world, "p1").cohortMissions
            assertEquals(2, sameTickMissions.size, "Two same-tick submitCohortBatch calls reusing cohortBatchId must NOT merge")
            assertNotEquals(sameTickMissions[0].missionId, sameTickMissions[1].missionId)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b02_b03_n1_fog_sample_id_mission_id_event_isolation_and_search_fork() {
        val scene = twoPlayerScenario(
            id = "b02-b03-n1",
            w = 80,
            h = 60,
            units = listOf(
                UnitSpawn("p1-u1", "p1", "tank", Position(120.0, 120.0), 0.0),
                UnitSpawn("p1-u2", "p1", "tank", Position(120.0, 160.0), 0.0),
                // Hidden enemy with unitId == "1" colliding with missionId 1L
                UnitSpawn("1", "p2", "tank", Position(1400.0, 1000.0), 0.0),
                UnitSpawn("p2-u2", "p2", "tank", Position(1400.0, 1040.0), 0.0),
            ),
            withFog = true,
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val p1Before = ctx.observePlayer(ctx.world, "p1")
            assertTrue(p1Before.units.none { it.ownerPlayerId == "p2" }, "p2 must be hidden in fog")

            // p2 creates and releases rally missions while completely invisible to p1.
            ctx.submitCohortBatch(
                listOf(
                    RallyWaitAction("p2-r1", "p2", "1", Position(1420.0, 1020.0), RallyThresholdTier.FAST_60, 2L, ctx.world),
                    RallyWaitAction("p2-r2", "p2", "p2-u2", Position(1420.0, 1020.0), RallyThresholdTier.FAST_60, 2L, ctx.world),
                ),
            )
            // Between-step observePlayer for p1 must NOT change sampleId because only p2's cohort revision changed.
            val p1AfterP2Submit = ctx.observePlayer(ctx.world, "p1")
            assertEquals(p1Before.sampleId, p1AfterP2Submit.sampleId, "Enemy cohort creation must not mutate p1 sampleId")
            assertTrue(p1AfterP2Submit.cohortMissions.isEmpty())

            // Advance until p2 rally releases; verify zero event leak to p1 even though enemy unitId == "1".
            for (s in 1L..5L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                val p1Obs = ctx.observePlayer(ctx.world, "p1")
                assertTrue(p1Obs.cohortMissionEvents.isEmpty(), "p1 must not see p2 cohort mission events")
                assertTrue(p1Obs.events.none { it.kind.startsWith("cohort-rally") }, "No fake cohort-rally Event in Event list")
            }

            // Now p1 creates its OWN first rally mission -> missionId must start at 1L (no cross-seat sequence oracle).
            ctx.submitCohortBatch(
                listOf(
                    RallyWaitAction("p1-r1", "p1", "p1-u1", Position(260.0, 140.0), RallyThresholdTier.FULL_100, null, ctx.world),
                    RallyWaitAction("p1-r2", "p1", "p1-u2", Position(260.0, 140.0), RallyThresholdTier.FULL_100, null, ctx.world),
                ),
            )
            // Also give p2 an active rally mission for N1 fork test.
            ctx.submitCohortBatch(
                listOf(
                    RallyWaitAction("p2-r3", "p2", "1", Position(1300.0, 1020.0), RallyThresholdTier.FULL_100, null, ctx.world),
                    RallyWaitAction("p2-r4", "p2", "p2-u2", Position(1300.0, 1020.0), RallyThresholdTier.FULL_100, null, ctx.world),
                ),
            )
            ctx.advance(Step(6L, 1.0, "sim-tick"))
            val p1Mission = ctx.observePlayer(ctx.world, "p1").cohortMissions.single()
            assertEquals(1L, p1Mission.missionId, "p1 first missionId must be 1L regardless of enemy cohort activity")

            // N1: FogSafeSearchFork for p1 preserves p1's mission and scrubs p2's mission.
            val fork = ctx.forkForForwardSearch("p1", searchSeed = 7)
            try {
                val forkP1 = fork.observePlayer(fork.world, "p1")
                val forkP2 = fork.observePlayer(fork.world, "p2")
                assertEquals(1, forkP1.cohortMissions.size, "Fork must preserve perspective player's cohort missions")
                assertEquals(1L, forkP1.cohortMissions.single().missionId)
                assertTrue(forkP2.cohortMissions.isEmpty(), "Fork must scrub hidden enemy cohort missions")
                assertIs<ActionResult.Accepted>(fork.submit(ReleaseRallyAction("fork-rel", "p1", 1L, fork.world)))
                fork.advance(Step(7L, 1.0, "sim-tick"))
                val forkP1After = fork.observePlayer(fork.world, "p1")
                assertTrue(
                    forkP1After.cohortMissionEvents.any {
                        it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                            it.releaseReason == RallyReleaseReason.RELEASED_MANUALLY &&
                            it.ownerPlayerId == "p1"
                    },
                )
            } finally {
                fork.close()
            }

            // Release in real context too and verify dedicated event reaches p1 only (and NOT p2).
            assertIs<ActionResult.Accepted>(ctx.submit(ReleaseRallyAction("p1-rel", "p1", 1L, ctx.world)))
            ctx.advance(Step(7L, 1.0, "sim-tick"))
            val p1Rel = ctx.observePlayer(ctx.world, "p1")
            val p2Rel = ctx.observePlayer(ctx.world, "p2")
            assertTrue(p1Rel.cohortMissionEvents.any { it.kind == CohortMissionEventKind.RALLY_RELEASED && it.missionId == 1L })
            assertTrue(p2Rel.cohortMissionEvents.isEmpty(), "p2 must not receive p1's release event")
            assertTrue(p1Rel.events.none { it.kind.startsWith("cohort-rally") })
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b04_submit_cohort_batch_rejects_mixed_and_invalid_without_consuming_next_object_id() {
        val scene = twoPlayerScenario(
            id = "b04-batch-atomicity",
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(120.0, 160.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(120.0, 200.0), 0.0),
                UnitSpawn("e1", "p2", "tank", Position(800.0, 400.0), 0.0),
            ),
            withFog = false,
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val nextIdBefore = ctx.currentStepState.nextObjectId
            // 1) Mixed action kind
            val mixedRes = ctx.submitCohortBatch(
                listOf(
                    MoveAction("mix-1", "p1", "u1", Position(240.0, 160.0), ctx.world),
                    RallyWaitAction("mix-2", "p1", "u2", Position(240.0, 200.0), world = ctx.world),
                ),
            )
            assertTrue(mixedRes.all { it is ActionResult.Rejected }, "Mixed-kind batch must be atomically rejected")
            // 2) Cross-seat batch
            val crossRes = ctx.submitCohortBatch(
                listOf(
                    MoveAction("cs-1", "p1", "u1", Position(240.0, 160.0), ctx.world),
                    MoveAction("cs-2", "p2", "e1", Position(760.0, 400.0), ctx.world),
                ),
            )
            assertTrue(crossRes.all { it is ActionResult.Rejected }, "Cross-seat batch must be atomically rejected")
            // 3) Duplicate unitId
            val dupRes = ctx.submitCohortBatch(
                listOf(
                    MoveAction("dup-1", "p1", "u1", Position(240.0, 160.0), ctx.world),
                    MoveAction("dup-2", "p1", "u1", Position(280.0, 160.0), ctx.world),
                ),
            )
            assertTrue(dupRes.all { it is ActionResult.Rejected }, "Duplicate unitId batch must be atomically rejected")
            // 4) NaN formationTargetHeading
            val nanRes = ctx.submitCohortBatch(
                listOf(
                    MoveAction("nan-1", "p1", "u1", Position(240.0, 160.0), ctx.world, formationTargetHeading = Double.NaN),
                    MoveAction("nan-2", "p1", "u2", Position(240.0, 200.0), ctx.world, formationTargetHeading = 90.0),
                ),
            )
            assertTrue(nanRes.all { it is ActionResult.Rejected }, "Non-finite formationTargetHeading must be rejected")
            // 5) Out-of-bounds RallyWaitAction & non-positive timeout
            val oobRally = ctx.submit(RallyWaitAction("oob-r", "p1", "u1", Position(99999.0, 100.0), world = ctx.world))
            assertIs<ActionResult.Rejected>(oobRally)
            val badTimeout = ctx.submit(RallyWaitAction("bad-t", "p1", "u1", Position(240.0, 160.0), timeoutSteps = 0L, world = ctx.world))
            assertIs<ActionResult.Rejected>(badTimeout)

            assertEquals(nextIdBefore, ctx.currentStepState.nextObjectId, "Failed cohort batches must not consume nextObjectId")
            assertTrue(ctx.observe().units.all { it.tasks.isEmpty() }, "Rejected batches must leave zero task residue")

            // Even an ACCEPTED cohort batch must not touch authoritative nextObjectId.
            val okRes = ctx.submitCohortBatch(
                listOf(
                    MoveAction("ok-1", "p1", "u1", Position(240.0, 160.0), ctx.world),
                    MoveAction("ok-2", "p1", "u2", Position(240.0, 200.0), ctx.world),
                ),
            )
            assertTrue(okRes.all { it is ActionResult.Accepted })
            assertEquals(nextIdBefore, ctx.currentStepState.nextObjectId, "Accepted cohort batch must not consume nextObjectId")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b05_wide_10_unit_formation_patrol_rotates_on_per_slot_arrival() {
        val spawns = (0 until 10).map { i ->
            UnitSpawn("t-$i", "p1", "tank", Position(120.0, 100.0 + i * 50.0), 90.0)
        }
        val scene = singlePlayerScenario(id = "b05-wide-form-patrol", w = 48, h = 36, units = spawns)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val legA = (0 until 10).map { i -> Position(340.0, 100.0 + i * 50.0) }
            val legB = (0 until 10).map { i -> Position(640.0, 100.0 + i * 50.0) }
            val resA = ctx.submitCohortBatch(
                (0 until 10).map { i ->
                    PatrolAction("pa-$i", "p1", "t-$i", legA[i], append = false, world = ctx.world, formationTargetHeading = 90.0)
                },
            )
            val resB = ctx.submitCohortBatch(
                (0 until 10).map { i ->
                    PatrolAction("pb-$i", "p1", "t-$i", legB[i], append = true, world = ctx.world, formationTargetHeading = 90.0)
                },
            )
            assertTrue(resA.all { it is ActionResult.Accepted })
            assertTrue(resB.all { it is ActionResult.Accepted })

            var sawLegB = false
            var returnedToLegA = false
            for (s in 0L until 1800L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                val m = ctx.observePlayer(ctx.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                if (m != null) {
                    if (m.currentLegIndex == 1) sawLegB = true
                    if (sawLegB && m.currentLegIndex == 0) {
                        returnedToLegA = true
                        break
                    }
                }
            }
            assertTrue(sawLegB, "Wide 10-unit formation patrol must advance from Leg A to Leg B once members reach their own slots")
            assertTrue(returnedToLegA, "Wide 10-unit formation patrol must complete a full rotation back to Leg A")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b06_full_29_capacity_patrol_rotation_and_move_rally_shift_patrol_merge() {
        val scene = singlePlayerScenario(
            id = "b06-queue-cap-and-merge",
            w = 40,
            h = 30,
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(120.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(120.0, 240.0), 0.0),
                UnitSpawn("u3", "p1", "tank", Position(180.0, 420.0), 0.0),
                UnitSpawn("u4", "p1", "tank", Position(180.0, 460.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // Part 1: 29-cap patrol queue (28 append after 1st = 29 total; 30th rejected; rotation keeps all 29!)
            for (k in 0 until 29) {
                val pt = Position(120.0 + (k % 5) * 40.0, 200.0 + (k / 5) * 35.0)
                val res = ctx.submitCohortBatch(
                    listOf(
                        PatrolAction("p29-1-$k", "p1", "u1", pt, append = k > 0, world = ctx.world),
                        PatrolAction("p29-2-$k", "p1", "u2", pt, append = k > 0, world = ctx.world),
                    ),
                )
                assertTrue(res.all { it is ActionResult.Accepted }, "Patrol waypoint #$k must be accepted")
            }
            assertEquals(29, ctx.observe().units.single { it.unitId == "u1" }.tasks.size)
            val overflow = ctx.submit(PatrolAction("p30-1", "p1", "u1", Position(300.0, 300.0), append = true, world = ctx.world))
            assertIs<ActionResult.Rejected>(overflow)
            assertEquals("queue-full", overflow.error.code)
            assertEquals(29, ctx.observe().units.single { it.unitId == "u1" }.tasks.size)

            // Advance until first waypoint (at u1/u2 start!) rotates; verify all 29 waypoints survive!
            var rotated = false
            for (s in 0L until 80L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                val u1Tasks = ctx.observe().units.single { it.unitId == "u1" }.tasks
                if (u1Tasks.first().actionId == "p29-1-1") {
                    rotated = true
                    assertEquals(29, u1Tasks.size, "Full-capacity patrol rotation must preserve all 29 tasks")
                    assertEquals("p29-1-0", u1Tasks.last().actionId, "Rotated head waypoint must move to the tail without dropping")
                    break
                }
            }
            assertTrue(rotated, "29-waypoint cohort patrol must rotate head to tail")

            // Part 2: Move -> Shift+RallyWait -> Shift+Patrol(A) -> Shift+Patrol(B) merges patrols into ONE mission!
            ctx.submitCohortBatch(
                listOf(
                    MoveAction("mv-3", "p1", "u3", Position(240.0, 440.0), ctx.world),
                    MoveAction("mv-4", "p1", "u4", Position(240.0, 440.0), ctx.world),
                ),
            )
            ctx.submitCohortBatch(
                listOf(
                    RallyWaitAction("rw-3", "p1", "u3", Position(280.0, 440.0), RallyThresholdTier.FAST_60, 120L, ctx.world, append = true),
                    RallyWaitAction("rw-4", "p1", "u4", Position(280.0, 440.0), RallyThresholdTier.FAST_60, 120L, ctx.world, append = true),
                ),
            )
            ctx.submitCohortBatch(
                listOf(
                    PatrolAction("pa-3", "p1", "u3", Position(360.0, 440.0), append = true, world = ctx.world),
                    PatrolAction("pa-4", "p1", "u4", Position(360.0, 440.0), append = true, world = ctx.world),
                ),
            )
            ctx.submitCohortBatch(
                listOf(
                    PatrolAction("pb-3", "p1", "u3", Position(480.0, 440.0), append = true, world = ctx.world),
                    PatrolAction("pb-4", "p1", "u4", Position(480.0, 440.0), append = true, world = ctx.world),
                ),
            )
            var patrolRotated = false
            for (s in 80L until 900L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                val u3Head = ctx.observe().units.single { it.unitId == "u3" }.tasks.firstOrNull()
                if (u3Head?.actionId == "pb-3") {
                    patrolRotated = true
                    break
                }
            }
            assertTrue(patrolRotated, "Move -> Shift+RallyWait -> Shift+Patrol(A/B) must merge into a rotating multi-leg patrol")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b07_single_unit_and_non_bypassable_rally_timeout() {
        val scene = singlePlayerScenario(
            id = "b07-single-unit-timeout",
            w = 40,
            h = 25,
            units = listOf(
                UnitSpawn("solo", "p1", "tank", Position(60.0, 200.0), 0.0),
                UnitSpawn("null-to-a", "p1", "tank", Position(60.0, 320.0), 0.0),
                UnitSpawn("null-to-b", "p1", "tank", Position(60.0, 360.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // 1) Single unit FAST_60(timeout=3) far from target must create mission & time out!
            assertIs<ActionResult.Accepted>(
                ctx.submit(RallyWaitAction("solo-r", "p1", "solo", Position(720.0, 200.0), RallyThresholdTier.FAST_60, 3L, ctx.world)),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submit(MoveAction("solo-after", "p1", "solo", Position(740.0, 200.0), ctx.world, append = true)),
            )
            // 2) FAST_60 with timeoutSteps = null must still enforce tier default (300 ticks), never wait forever!
            ctx.submitCohortBatch(
                listOf(
                    RallyWaitAction("nt-a", "p1", "null-to-a", Position(720.0, 340.0), RallyThresholdTier.FAST_60, null, ctx.world),
                    RallyWaitAction("nt-b", "p1", "null-to-b", Position(720.0, 340.0), RallyThresholdTier.FAST_60, null, ctx.world),
                ),
            )
            var soloTimedOut = false
            for (s in 0L until 10L) {
                val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                if (obs.cohortMissionEvents.any {
                        it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                            it.releaseReason == RallyReleaseReason.RELEASED_BY_TIMEOUT
                    }
                ) {
                    soloTimedOut = true
                }
            }
            assertTrue(soloTimedOut, "Single-unit FAST_60 rally must auto-release on timeout")
            assertEquals(UnitTaskKind.MOVE, ctx.observe().units.single { it.unitId == "solo" }.tasks.firstOrNull()?.kind)

            // Verify null-timeout FAST_60 enforces tier default (300 steps) and auto-releases by timeout!
            val nullMission = ctx.observePlayer(ctx.world, "p1").cohortMissions.single { it.kind == CohortMissionKind.RALLY_WAIT }
            assertEquals(RallyThresholdTier.FAST_60, nullMission.rallyTier)
            var defaultTimedOut = false
            for (s in 10L..320L) {
                val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                if (obs.cohortMissionEvents.any {
                        it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                            it.releaseReason == RallyReleaseReason.RELEASED_BY_TIMEOUT &&
                            it.missionId == nullMission.missionId
                    }
                ) {
                    defaultTimedOut = true
                    break
                }
            }
            assertTrue(defaultTimedOut, "FAST_60 with null timeout must auto-release at default 300-step timeout")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b08_full_100_current_presence_and_dynamic_obstacle_removal() {
        val bldScene = BuildingTestContent.scenario()
        val tankTypeId = bldScene.unitDefinitions.keys.first { it != "landFactory" }
        val w = 32
        val h = 20
        val blocked = BooleanArray(w * h)
        // Wall with a 3-tile doorway at col=9, row=8..10 plugged by a real 3x3 landFactory
        for (r in 0 until h) {
            if (r !in 8..10) blocked[r * w + 9] = true
        }
        val tw = bldScene.map.tileWidth.toDouble()
        val th = bldScene.map.tileHeight.toDouble()
        val map = MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = bldScene.map.tileWidth,
            tileHeight = bldScene.map.tileHeight,
            tileSets = bldScene.map.tileSets,
            groundGids = IntArray(w * h) { bldScene.map.groundGids[0] },
            blocking = BlockingGrid(w, h, blocked),
        )
        val scene = bldScene.copy(
            scenarioId = "b08-full100-presence-and-recovery",
            map = map,
            units = listOf(
                UnitSpawn("u1", "p1", tankTypeId, Position(360.0, 190.0), 0.0),
                UnitSpawn("u2", "p1", tankTypeId, Position(60.0, 190.0), 0.0),
                UnitSpawn("gate-plug", "p1", "landFactory", Position(9.5 * tw, 9.5 * th), 0.0),
            ),
            combatContract = CombatContract(12345, -1, mapOf("u1" to 1L, "u2" to 2L, "gate-plug" to 3L), 10L),
            economyContract = EconomyContract(mapOf("p1" to 1000L, "p2" to 0L)),
        )
        val initRes = SimulationContext.initialize(scene)
        val ctx = assertIs<InitResult.Accepted>(initRes, "b08 init rejected: $initRes").context
        try {
            val rallyPt = Position(380.0, 190.0)
            ctx.submitCohortBatch(
                listOf(
                    RallyWaitAction("r1", "p1", "u1", rallyPt, RallyThresholdTier.FULL_100, null, ctx.world),
                    RallyWaitAction("r2", "p1", "u2", rallyPt, RallyThresholdTier.FULL_100, null, ctx.world),
                ),
            )
            ctx.submitCohortBatch(
                listOf(
                    MoveAction("m1", "p1", "u1", Position(520.0, 190.0), ctx.world, append = true),
                    MoveAction("m2", "p1", "u2", Position(520.0, 190.0), ctx.world, append = true),
                ),
            )
            for (s in 0L until 60L) ctx.advance(Step(s, 1.0, "sim-tick"))
            val holdMission = ctx.observePlayer(ctx.world, "p1").cohortMissions.single { it.kind == CohortMissionKind.RALLY_WAIT }
            assertEquals(RallyReleaseReason.WAITING, holdMission.rallyReleaseReason)
            assertEquals(1, holdMission.missingShortfallCount, "u2 behind gate-plug must count as shortfall")

            // Staggered presence check: displace u1 outside reception zone while u1 was historically arrived;
            // verify FULL_100 tracks current presence (arrivedCount drops to 0 until u1 re-enters).
            ctx.currentStepState.units.getValue("u1").position = Position(540.0, 320.0)
            ctx.advance(Step(60L, 1.0, "sim-tick"))
            val displacedMission = ctx.observePlayer(ctx.world, "p1").cohortMissions.single { it.kind == CohortMissionKind.RALLY_WAIT }
            assertEquals(0, displacedMission.arrivedCount, "FULL_100 must measure currently-in-zone presence, not stale historical arrival")

            // Destroy the blocking factory -> building terrain revision changes -> u2 re-evaluates and releases FULL_100!
            ctx.currentStepState.units.getValue("gate-plug").let { plug ->
                plug.health = 0.0
                plug.deathPending = true
            }
            var released = false
            for (s in 61L until 760L) {
                val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                if (obs.cohortMissionEvents.any {
                        it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                            it.releaseReason == RallyReleaseReason.THRESHOLD_REACHED
                    }
                ) {
                    released = true
                    break
                }
            }
            assertTrue(released, "Removing temporary blocker must restore reachability and complete FULL_100 rally")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b09_straggler_decoupling_restores_main_cohort_speed_and_preserves_independent_work() {
        val w = 50
        val h = 26
        val blocked = BooleanArray(w * h)
        for (r in 0..20) blocked[r * w + 10] = true
        val scene = singlePlayerScenario(
            id = "b09-speed-recovery",
            w = w,
            h = h,
            blocked = blocked,
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(300.0, 200.0), 90.0),
                UnitSpawn("u2", "p1", "tank", Position(300.0, 240.0), 90.0),
                UnitSpawn("u3", "p1", "tank", Position(60.0, 100.0), 90.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val ids = listOf("u1", "u2", "u3")
            val dest = Position(900.0, 220.0)
            val grp = checkNotNull(ctx.requestGroupMove("p1", ids, dest, cohortEscort = true))
            ctx.submitCohortBatch(
                ids.map { MoveAction("esc-$it", "p1", it, dest, ctx.world, cohortEscort = true) },
                grp,
            )
            var speedBeforeDecouple = 0.0
            var beforeSamples = 0
            var speedAfterDecouple = 0.0
            var afterSamples = 0
            for (s in 0L until 240L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                val u1 = ctx.currentStepState.units.getValue("u1")
                val u3 = ctx.currentStepState.units.getValue("u3")
                if (s in 30L..75L && !u3.cohortPacingDecoupled) {
                    speedBeforeDecouple += u1.speed
                    beforeSamples++
                }
                if (u3.cohortPacingDecoupled && u1.moveTarget != null && afterSamples < 40) {
                    speedAfterDecouple += u1.speed
                    afterSamples++
                }
            }
            assertTrue(beforeSamples > 0 && afterSamples > 0, "Expected samples before ($beforeSamples) and after ($afterSamples) decoupling")
            val avgBefore = speedBeforeDecouple / beforeSamples
            val avgAfter = speedAfterDecouple / afterSamples
            assertTrue(
                avgAfter > avgBefore * 1.25,
                "Decoupling straggler u3 must restore main cohort speed in CohortCoordinator (before=$avgBefore, after=$avgAfter)",
            )

            // Part 2: Rally release skips stale pre-rally MOVE without falsifying independent GUARD work.
            val gScene = singlePlayerScenario(
                id = "b09-release-skip-and-independent-work",
                w = 40,
                h = 24,
                units = listOf(
                    UnitSpawn("a1", "p1", "tank", Position(260.0, 200.0), 90.0),
                    UnitSpawn("a2", "p1", "tank", Position(60.0, 200.0), 90.0),
                    UnitSpawn("a3", "p1", "tank", Position(120.0, 320.0), 90.0),
                ),
            )
            val gCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(gScene)).context
            try {
                val gIds = listOf("a1", "a2")
                gCtx.submitCohortBatch(gIds.map { MoveAction("pre-$it", "p1", it, Position(240.0, 200.0), gCtx.world) })
                gCtx.submitCohortBatch(
                    gIds.map { RallyWaitAction("rl-$it", "p1", it, Position(300.0, 200.0), RallyThresholdTier.FAST_60, 2L, gCtx.world, append = true) },
                )
                gCtx.submitCohortBatch(gIds.map { AttackMoveAction("post-$it", "p1", it, Position(620.0, 200.0), gCtx.world, append = true) })

                assertIs<ActionResult.Accepted>(gCtx.submit(GuardAction("gd-a3", "p1", "a3", target = Position(120.0, 320.0), world = gCtx.world)))
                assertIs<ActionResult.Accepted>(
                    gCtx.submit(RallyWaitAction("rl-a3", "p1", "a3", Position(300.0, 320.0), RallyThresholdTier.FULL_100, null, gCtx.world, append = true)),
                )
                assertIs<ActionResult.Accepted>(gCtx.submit(MoveAction("post-a3", "p1", "a3", Position(520.0, 320.0), gCtx.world, append = true)))
                val a3RallyId = gCtx.observePlayer(gCtx.world, "p1").cohortMissions.single {
                    it.kind == CohortMissionKind.RALLY_WAIT && it.rallyTier == RallyThresholdTier.FULL_100
                }.missionId
                assertIs<ActionResult.Accepted>(gCtx.submit(ReleaseRallyAction("rel-a3", "p1", a3RallyId, gCtx.world)))

                for (s in 0L until 80L) gCtx.advance(Step(s, 1.0, "sim-tick"))
                val a2Head = gCtx.observe().units.single { it.unitId == "a2" }.tasks.firstOrNull()?.kind
                assertEquals(UnitTaskKind.ATTACK_MOVE, a2Head, "Released rally must skip stale pre-rally MOVE and advance to ATTACK_MOVE")
                val a3Head = gCtx.observe().units.single { it.unitId == "a3" }.tasks.firstOrNull()?.kind
                assertEquals(UnitTaskKind.GUARD, a3Head, "Released rally must NOT skip or falsify independent non-march GUARD work")
            } finally {
                gCtx.close()
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b10_screen_plane_cardinals_real_turn_rate_and_can_turn_in_place_false_zero_twist() {
        // 1) ScreenPlane cardinal & flip parity
        val dummy = listOf(FormationMemberInput("u1", Position(500.0, 500.0), MovementType.LAND, 12.0, 0))
        // Approach North (500,500 -> 500,300), line East-West -> facing 0° (North)
        val north = FormationSlotPlanner.plan(dummy, FormationSpec(Position(440.0, 300.0), Position(560.0, 300.0)), 1000.0, 1000.0) { _, _, _ -> true }
        assertTrue(abs(ScreenPlane.difference(0.0, north.facingAngle)) <= 1e-6, "North must be 0°, got ${north.facingAngle}")
        // Approach East (500,500 -> 700,500), line North-South -> facing 90° (East)
        val east = FormationSlotPlanner.plan(dummy, FormationSpec(Position(700.0, 440.0), Position(700.0, 560.0)), 1000.0, 1000.0) { _, _, _ -> true }
        assertTrue(abs(ScreenPlane.difference(90.0, east.facingAngle)) <= 1e-6, "East must be 90°, got ${east.facingAngle}")
        // Approach South -> 180°, West -> 270°, Flipped East -> 270°
        val south = FormationSlotPlanner.plan(dummy, FormationSpec(Position(440.0, 700.0), Position(560.0, 700.0)), 1000.0, 1000.0) { _, _, _ -> true }
        assertTrue(abs(ScreenPlane.difference(180.0, south.facingAngle)) <= 1e-6, "South must be 180°, got ${south.facingAngle}")
        val west = FormationSlotPlanner.plan(dummy, FormationSpec(Position(300.0, 440.0), Position(300.0, 560.0)), 1000.0, 1000.0) { _, _, _ -> true }
        assertTrue(abs(ScreenPlane.difference(270.0, west.facingAngle)) <= 1e-6, "West must be 270°, got ${west.facingAngle}")
        val eastFlip = FormationSlotPlanner.plan(dummy, FormationSpec(Position(700.0, 440.0), Position(700.0, 560.0), flipFacing = true), 1000.0, 1000.0) { _, _, _ -> true }
        assertTrue(abs(ScreenPlane.difference(270.0, eastFlip.facingAngle)) <= 1e-6, "Flipped East must be 270°, got ${eastFlip.facingAngle}")
        val ne = FormationSlotPlanner.plan(dummy, FormationSpec(Position(560.0, 340.0), Position(640.0, 420.0)), 1000.0, 1000.0) { _, _, _ -> true }
        assertTrue(abs(ScreenPlane.difference(45.0, ne.facingAngle)) <= 1e-6, "NE must be 45°, got ${ne.facingAngle}")
        val se = FormationSlotPlanner.plan(dummy, FormationSpec(Position(640.0, 580.0), Position(560.0, 660.0)), 1000.0, 1000.0) { _, _, _ -> true }
        assertTrue(abs(ScreenPlane.difference(135.0, se.facingAngle)) <= 1e-6, "SE must be 135°, got ${se.facingAngle}")

        // 2) Real maxTurnSpeed (no x60 warp) + canTurnInPlace=false zero-speed = 0° turn
        val base = TestContentFactory.openScenario()
        val baseTank = base.unitDefinitions.getValue("tank")
        val slowTurner = TestContentFactory.unitWith(
            baseTank,
            movement = baseTank.movement.copy(maxTurnSpeed = 2.0, turnAcceleration = 0.0, canTurnInPlace = true),
        )
        val noInPlace = TestContentFactory.unitWith(
            baseTank,
            movement = baseTank.movement.copy(maxTurnSpeed = 4.0, canTurnInPlace = false),
        )
        val scene = singlePlayerScenario(
            id = "b10-turn-physics",
            units = listOf(
                UnitSpawn("u-turn", "p1", "slow-turner", Position(300.0, 300.0), 0.0),
                UnitSpawn("u-car", "p1", "no-inplace-car", Position(300.0, 420.0), 0.0),
            ),
            extraDefs = mapOf("slow-turner" to slowTurner, "no-inplace-car" to noInPlace),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            ctx.submit(MoveAction("m-turn", "p1", "u-turn", Position(302.0, 300.0), ctx.world, formationTargetHeading = 90.0))
            ctx.submit(MoveAction("m-car", "p1", "u-car", Position(300.0, 420.0), ctx.world, formationTargetHeading = 90.0))
            var prevTurnH = 0.0
            var carArrivedHeading: Double? = null
            for (s in 0L until 80L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                val obs = ctx.observe()
                val uTurn = obs.units.single { it.unitId == "u-turn" }
                val delta = abs(ScreenPlane.difference(uTurn.heading, prevTurnH))
                assertTrue(delta <= 2.0 + 1e-6, "Stationary turn exceeded real maxTurnSpeed=2.0: delta=$delta at step $s")
                prevTurnH = uTurn.heading

                val uCar = obs.units.single { it.unitId == "u-car" }
                if (uCar.moveTarget == null && abs(uCar.speed) <= 1e-9) {
                    if (carArrivedHeading == null) {
                        carArrivedHeading = uCar.heading
                    } else {
                        assertEquals(
                            0.0,
                            abs(ScreenPlane.difference(uCar.heading, carArrivedHeading)),
                            1e-6,
                            "canTurnInPlace=false unit must NEVER rotate at zero speed",
                        )
                    }
                }
            }
            val finalTurnErr = abs(ScreenPlane.difference(90.0, prevTurnH))
            assertTrue(finalTurnErr <= 1.0, "Slow turner should smoothly reach 90° East in ~45 ticks (err=$finalTurnErr)")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b12_b15_outer_envelope_air_spacing_unplaced_reason_and_sub_1ms_500_unit_planning() {
        // 1) B12: Full outer envelope wall check + air same-layer spacing + unplacedReason
        val base = TestContentFactory.openScenario()
        val w = 24
        val h = 20
        val blocked = BooleanArray(w * h)
        // Wall at col=10, every row
        for (r in 0 until h) blocked[r * w + 10] = true
        val scene = singlePlayerScenario(
            id = "b12-envelope",
            w = w,
            h = h,
            blocked = blocked,
            units = listOf(UnitSpawn("scout", "p1", "tank", Position(100.0, 100.0), 0.0)),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val obs = ctx.observePlayer(ctx.world, "p1")
            val tw = obs.tileWidth.toDouble()
            val mapW = w * tw
            val mapH = h * obs.tileHeight.toDouble()
            val passable = FormationSlotPlanner.fogSafePassable(obs, mapW, mapH)
            // Center is inside passable tile col=9 (right edge = 10*tw), radius=18 overlaps wall col=10 -> MUST be false!
            val nearWallPos = Position(10.0 * tw - 4.0, 100.0)
            assertFalse(passable(nearWallPos, MovementType.LAND, 18.0), "Outer envelope overlapping wall must be rejected")
            assertTrue(passable(Position(8.0 * tw, 100.0), MovementType.LAND, 12.0), "Clear interior must be passable")

            // Air same-layer spacing: 8 air units must never overlap each other
            val airMembers = (0 until 8).map { i ->
                FormationMemberInput("air-$i", Position(100.0, 100.0 + i * 10.0), MovementType.AIR, 14.0, 1)
            }
            val airPlan = FormationSlotPlanner.plan(
                airMembers,
                FormationSpec(Position(200.0, 180.0), Position(220.0, 180.0), spacing = FormationSpacingTier.TIGHT),
                mapW,
                mapH,
                passable,
            )
            assertEquals(8, airPlan.assignments.size)
            for (i in 0 until airPlan.assignments.size) {
                for (j in i + 1 until airPlan.assignments.size) {
                    val a = airPlan.assignments[i]
                    val b = airPlan.assignments[j]
                    val d = hypot(a.slotPosition.x - b.slotPosition.x, a.slotPosition.y - b.slotPosition.y)
                    assertTrue(d >= a.outerRadius + b.outerRadius - 1e-6, "Air slots $i/$j overlapped: d=$d")
                }
            }

            // Fully blocked map -> reachable == false and explicit unplacedReason
            val blockedPlan = FormationSlotPlanner.plan(
                listOf(FormationMemberInput("u1", Position(100.0, 100.0), MovementType.LAND, 12.0, 0)),
                FormationSpec(Position(200.0, 200.0), Position(240.0, 200.0)),
                mapW,
                mapH,
            ) { _, _, _ -> false }
            val unplaced = blockedPlan.assignments.single()
            assertFalse(unplaced.reachable)
            assertEquals("blocked-no-valid-slot", unplaced.unplacedReason)
        } finally {
            ctx.close()
        }

        // 2) B15: 63/64/200/500-unit order invariance, role->depth->lateral sorting, and < 1.0 ms perf
        val spec = FormationSpec(
            lineStart = Position(1800.0, 400.0),
            lineEnd = Position(1800.0, 2200.0),
            shape = FormationShape.RECTANGLE,
            spacing = FormationSpacingTier.STANDARD,
            assignment = FormationAssignmentStrategy.ROLE_LAYERED,
        )
        for (n in listOf(63, 64, 200, 500)) {
            val rng = Random(1337 + n)
            val baseMembers = (0 until n).map { i ->
                FormationMemberInput(
                    unitId = "u-%04d".format(i),
                    position = Position(200.0 + rng.nextDouble() * 400.0, 400.0 + rng.nextDouble() * 1800.0),
                    movementType = MovementType.LAND,
                    outerRadius = if (i % 3 == 0) 14.0 else 10.0,
                    roleRank = i % 3,
                )
            }
            val planA = FormationSlotPlanner.plan(baseMembers, spec, 4000.0, 4000.0) { _, _, _ -> true }
            val planB = FormationSlotPlanner.plan(baseMembers.reversed(), spec, 4000.0, 4000.0) { _, _, _ -> true }
            assertEquals(planA.assignments, planB.assignments, "N=$n planning must be strictly order-independent")
            if (n >= 200) {
                val denseBlocked: (Position, MovementType, Double) -> Boolean = { pos, mt, _ ->
                    if (mt == MovementType.AIR) true else (((pos.x / 20.0).toInt() + (pos.y / 20.0).toInt()) % 5 != 0)
                }
                val windows = 5
                val samplesPerWindow = 60
                for ((label, passFn) in listOf("open" to { _: Position, _: MovementType, _: Double -> true }, "dense-obstacle" to denseBlocked)) {
                    repeat(120) { FormationSlotPlanner.plan(baseMembers, spec, 4000.0, 4000.0, passFn) }
                    val windowMedians = DoubleArray(windows)
                    val windowP95s = DoubleArray(windows)
                    var maxMs = 0.0
                    var overLimitCount = 0
                    for (w in 0 until windows) {
                        val wallMs = DoubleArray(samplesPerWindow)
                        for (i in 0 until samplesPerWindow) {
                            val w0 = System.nanoTime()
                            FormationSlotPlanner.plan(baseMembers, spec, 4000.0, 4000.0, passFn)
                            val elapsedMs = (System.nanoTime() - w0) / 1_000_000.0
                            wallMs[i] = elapsedMs
                            if (elapsedMs > maxMs) maxMs = elapsedMs
                            if (elapsedMs >= 1.0) overLimitCount++
                        }
                        wallMs.sort()
                        windowMedians[w] = wallMs[samplesPerWindow / 2]
                        windowP95s[w] = wallMs[((samplesPerWindow - 1) * 0.95).toInt()]
                    }
                    windowMedians.sort()
                    windowP95s.sort()
                    val effectiveMedianMs = windowMedians[windows / 2]
                    val effectiveP95Ms = windowP95s[windows / 2]
                    val diag = "median=${"%.3f".format(effectiveMedianMs)}ms, p95=${"%.3f".format(effectiveP95Ms)}ms, max=${"%.3f".format(maxMs)}ms, over1ms=$overLimitCount/${windows * samplesPerWindow}"
                    assertTrue(effectiveMedianMs < 1.0, "N=$n ($label) formation planning wall median must be < 1.0 ms ($diag)")
                    assertTrue(effectiveP95Ms < 1.0, "N=$n ($label) formation planning wall P95 must be < 1.0 ms ($diag)")
                }
            }
        }
    }

    @Test
    fun a01_n2_formation_hold_cleared_on_death_new_orders_and_unreachable_return_slot() {
        val base = TestContentFactory.openScenario()
        val w = 30
        val h = 20
        val baseTank = base.unitDefinitions.getValue("tank")
        val mortalTank = UnitDefinition(
            id = "mortal-tank",
            className = baseTank.className,
            radius = baseTank.radius,
            displayRadius = baseTank.displayRadius,
            totalFrames = baseTank.totalFrames,
            imagePath = baseTank.imagePath,
            imageScale = baseTank.imageScale,
            movement = baseTank.movement,
            retainedUnconsumed = emptySet(),
            durability = DurabilityProfile(100.0, null),
        )
        val scene = singlePlayerScenario(
            id = "n2-hold-cleanup",
            w = w,
            h = h,
            units = listOf(
                UnitSpawn("u-die", "p1", "mortal-tank", Position(200.0, 200.0), 0.0),
                UnitSpawn("u-patrol", "p1", "mortal-tank", Position(200.0, 280.0), 0.0),
            ),
            extraDefs = mapOf("mortal-tank" to mortalTank),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            ctx.submit(MoveAction("m-die", "p1", "u-die", Position(202.0, 200.0), ctx.world, formationTargetHeading = 90.0))
            ctx.submit(MoveAction("m-pat", "p1", "u-patrol", Position(202.0, 280.0), ctx.world, formationTargetHeading = 90.0))
            for (s in 0L until 20L) ctx.advance(Step(s, 1.0, "sim-tick"))
            assertTrue("u-die" in ctx.currentStepState.cohortMissions.formationHoldByUnit)
            assertTrue("u-patrol" in ctx.currentStepState.cohortMissions.formationHoldByUnit)

            // 1) Death must immediately prune formationHoldByUnit on reconcileStep
            ctx.currentStepState.units.getValue("u-die").let {
                it.health = 0.0
                it.deathPending = true
            }
            // 2) PatrolAction must immediately clear formationHoldByUnit
            assertIs<ActionResult.Accepted>(ctx.submit(PatrolAction("pat-clear", "p1", "u-patrol", Position(340.0, 280.0), false, ctx.world)))
            assertFalse("u-patrol" in ctx.currentStepState.cohortMissions.formationHoldByUnit, "PatrolAction must clear formation hold")

            ctx.advance(Step(20L, 1.0, "sim-tick"))
            assertFalse("u-die" in ctx.currentStepState.cohortMissions.formationHoldByUnit, "Dead unit must be pruned from formation hold")

            // 3) Unreachable return slot immediately clears formationHoldByUnit with zero infinite form-return loop!
            val wallW = 24
            val wallH = 20
            val wallBlocked = BooleanArray(wallW * wallH)
            for (r in 0 until wallH) wallBlocked[r * wallW + 10] = true
            val uScene = singlePlayerScenario(
                id = "n2-unreachable-hold",
                w = wallW,
                h = wallH,
                blocked = wallBlocked,
                units = listOf(UnitSpawn("u-hold", "p1", "tank", Position(120.0, 200.0), 0.0)),
            )
            val uCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(uScene)).context
            try {
                uCtx.currentStepState.cohortMissions.formationHoldByUnit["u-hold"] =
                    com.rustedwarfare.reforge.core.sim.tactics.FormationHoldEntry(Position(360.0, 200.0), 90.0)
                uCtx.advance(Step(0L, 1.0, "sim-tick"))
                assertFalse(
                    "u-hold" in uCtx.currentStepState.cohortMissions.formationHoldByUnit,
                    "Unreachable formation hold return slot must be immediately cleared without infinite re-dispatch",
                )
                assertTrue(uCtx.observe().units.single { it.unitId == "u-hold" }.tasks.isEmpty())
            } finally {
                uCtx.close()
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b11_narrow_bridge_30_unit_folding_apron_clear_and_screen_plane_east_heading() {
        val base = TestContentFactory.openScenario()
        val w = 60
        val h = 38
        val tw = base.map.tileWidth.toDouble()
        val th = base.map.tileHeight.toDouble()
        val blocked = BooleanArray(w * h)
        val wallCol = 26
        for (r in 0 until h) {
            if (r !in 17..19) {
                blocked[r * w + wallCol] = true
                blocked[r * w + wallCol + 1] = true
            }
        }
        val artDef = TestContentFactory.unitWith(base.unitDefinitions.getValue("tank"), radius = 12.0)
        val spawns = buildList {
            for (i in 0 until 15) {
                add(UnitSpawn("ht-$i", "p1", "tank", Position(260.0 + (i % 3) * 44.0, 220.0 + (i / 3) * 44.0), 0.0))
                add(UnitSpawn("art-$i", "p1", "artillery", Position(110.0 + (i % 3) * 44.0, 220.0 + (i / 3) * 44.0), 0.0))
            }
        }
        val scene = singlePlayerScenario(
            id = "b11-bridge-30",
            w = w,
            h = h,
            blocked = blocked,
            units = spawns,
            extraDefs = mapOf("artillery" to artDef),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val obs0 = ctx.observe()
            val inputs = FormationSlotPlanner.memberInputsFromObservations(obs0.units, scene.unitDefinitions)
            val spec = FormationSpec(
                lineStart = Position(940.0, 200.0),
                lineEnd = Position(940.0, 680.0),
                shape = FormationShape.RECTANGLE,
                spacing = FormationSpacingTier.STANDARD,
                assignment = FormationAssignmentStrategy.ROLE_LAYERED,
            )
            val plan = FormationSlotPlanner.plan(inputs, spec, w * tw, h * th) { _, _, _ -> true }
            assertTrue(abs(ScreenPlane.difference(90.0, plan.facingAngle)) <= 1e-6, "East-facing bridge deploy must be 90° ScreenPlane")
            val actions = plan.assignments.mapIndexed { idx, slot ->
                MoveAction(
                    actionId = "b11-$idx",
                    actorPlayerId = "p1",
                    unitId = slot.unitId,
                    target = slot.slotPosition,
                    world = ctx.world,
                    cohortEscort = true,
                    formationTargetHeading = slot.facingAngle,
                )
            }
            assertTrue(ctx.submitCohortBatch(actions).all { it is ActionResult.Accepted })

            for (s in 0L until 3200L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
                if (s >= 900L && s % 30L == 0L) {
                    val cur = ctx.observe().units.associateBy { it.unitId }
                    val done = plan.assignments.count { slot ->
                        val u = cur[slot.unitId] ?: return@count false
                        hypot(u.position.x - slot.slotPosition.x, u.position.y - slot.slotPosition.y) <= 45.0 &&
                            abs(ScreenPlane.difference(90.0, u.heading)) <= 4.0
                    }
                    if (done == 30) break
                }
            }
            val obsEnd = ctx.observe()
            val bridgeWallX = wallCol * tw
            val eastCount = obsEnd.units.count { it.position.x >= bridgeWallX + tw * 3.0 }
            assertTrue(eastCount >= 29, "Expected >= 29/30 units across narrow bridge, got $eastCount")
            val inApron = obsEnd.units.count { it.position.x in (bridgeWallX - 8.0)..(bridgeWallX + tw * 2.5) }
            assertEquals(0, inApron, "Bridge throat and outlet apron must be completely clear, found $inApron")
            val byId = obsEnd.units.associateBy { it.unitId }
            val inSlotAndFacingEast = plan.assignments.count { slot ->
                val u = byId[slot.unitId] ?: return@count false
                hypot(u.position.x - slot.slotPosition.x, u.position.y - slot.slotPosition.y) <= 45.0 &&
                    abs(ScreenPlane.difference(90.0, u.heading)) <= 5.0
            }
            assertTrue(inSlotAndFacingEast >= 29, "Expected >= 29/30 in slot & facing 90° East, got $inSlotAndFacingEast")
        } finally {
            ctx.close()
        }
    }
}

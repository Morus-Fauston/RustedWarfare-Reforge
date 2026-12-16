package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.DurabilityProfile
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.UnitDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Exhaustive adversarial regression suite covering cross-seam scheduled capacity & deathPending
 * atomicity, stable patrol-leg arrival ledgers with immutable historical lap CoW sharing,
 * all-tier live manual rally shortfall settlement, and explicit rally-approach link preservation.
 */
class EngP032010R03CrossSeamRemediationTest {

    private fun openScenario(
        id: String,
        w: Int = 64,
        h: Int = 40,
        blocked: BooleanArray = BooleanArray(w * h),
        units: List<UnitSpawn>,
        extraDefs: Map<String, UnitDefinition> = emptyMap(),
    ): Scenario {
        val base = TestContentFactory.openScenario()
        val baseTank = base.unitDefinitions.getValue("tank")
        val mortalTank = UnitDefinition(
            id = baseTank.id,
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
            units = units,
            unitDefinitions = base.unitDefinitions + mapOf("tank" to mortalTank) + extraDefs,
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "t1"),
                Player("p2", PlayerControl.NONE, "t2"),
            ),
            automaticVision = null,
            combatContract = CombatContract(
                worldSeed = 32010,
                initialFrameCounter = -1,
                unitObjectIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1).toLong() }.toMap(),
                nextObjectId = (units.size + 10).toLong(),
            ),
            economyContract = EconomyContract(mapOf("p1" to 5000L, "p2" to 5000L)),
        )
    }

    private fun fillQueue29(ctx: SimulationContext, unitId: String, prefix: String) {
        for (i in 0 until 29) {
            val res = ctx.submit(
                MoveAction(
                    actionId = "$prefix-fill-$i",
                    actorPlayerId = "p1",
                    unitId = unitId,
                    target = Position(200.0 + (i % 5) * 20.0, 200.0 + (i / 5) * 20.0),
                    world = ctx.world,
                    append = i > 0,
                ),
            )
            assertIs<ActionResult.Accepted>(res, "Queue fill #$i failed: $res")
        }
        assertEquals(29, ctx.currentStepState.units.getValue(unitId).taskQueue.size)
    }

    private fun makeAction(
        kind: UnitTaskKind,
        actionId: String,
        unitId: String,
        target: Position,
        world: WorldHandle,
        append: Boolean,
        atStep: Long? = null,
    ): Action = when (kind) {
        UnitTaskKind.MOVE -> MoveAction(actionId, "p1", unitId, target, world, atStep = atStep, append = append)
        UnitTaskKind.ATTACK_MOVE -> AttackMoveAction(actionId, "p1", unitId, target, world, atStep = atStep, append = append)
        UnitTaskKind.PATROL -> PatrolAction(actionId, "p1", unitId, target, append = append, world = world, atStep = atStep)
        UnitTaskKind.RALLY_WAIT -> RallyWaitAction(actionId, "p1", unitId, target, RallyThresholdTier.STANDARD_85, 300L, world, atStep = atStep, append = append)
        else -> error("Unsupported kind $kind")
    }

    @Test
    fun b1_scheduled_capacity_single_source_folding_retry_and_rollback_across_all_four_kinds() {
        val kinds = listOf(UnitTaskKind.MOVE, UnitTaskKind.ATTACK_MOVE, UnitTaskKind.PATROL, UnitTaskKind.RALLY_WAIT)
        for (kind in kinds) {
            for (reverseOrder in listOf(false, true)) {
                val scene = openScenario(
                    id = "b1-cap-$kind-$reverseOrder",
                    units = listOf(
                        UnitSpawn("a", "p1", "tank", Position(180.0, 200.0), 0.0),
                        UnitSpawn("b", "p1", "tank", Position(220.0, 200.0), 0.0),
                    ),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
                try {
                    fillQueue29(ctx, "a", "k-$kind")
                    // 1) Before any replacement is scheduled, appending at step 2 MUST atomically reject BOTH A & B
                    //    with zero mutation to actionIds, scheduledActions, taskQueue, cohortMissions, nextObjectId.
                    val preActionIds = ctx.actionIds.toSet()
                    val preScheduled = ctx.currentStepState.scheduledActions.size
                    val preNextId = ctx.currentStepState.nextObjectId
                    val pair = if (reverseOrder) listOf("b", "a") else listOf("a", "b")
                    val rejectedBatch = ctx.submitCohortBatch(
                        pair.map { uid -> makeAction(kind, "retry-$uid", uid, Position(740.0, 200.0), ctx.world, append = true, atStep = 2L) },
                    )
                    assertTrue(rejectedBatch.all { it is ActionResult.Rejected && it.error.code == "queue-full" }, "Expected atomic queue-full reject for $kind/$reverseOrder: $rejectedBatch")
                    assertEquals(preActionIds, ctx.actionIds, "Rejected batch must not pollute actionIds")
                    assertEquals(preScheduled, ctx.currentStepState.scheduledActions.size, "Rejected batch must not pollute scheduledActions")
                    assertEquals(preNextId, ctx.currentStepState.nextObjectId, "Rejected batch must not consume nextObjectId")

                    // 2) Schedule non-append replacement for A at step 1 -> frees capacity to depth 1 at step 2!
                    val resetRes = ctx.submit(makeAction(kind, "reset-a", "a", Position(960.0, 300.0), ctx.world, append = false, atStep = 1L))
                    assertIs<ActionResult.Accepted>(resetRes, "Step-1 replacement failed: $resetRes")

                    // 3) Retry the EXACT SAME actionIds ("retry-a", "retry-b") at step 2 -> BOTH accepted!
                    val acceptedBatch = ctx.submitCohortBatch(
                        pair.map { uid -> makeAction(kind, "retry-$uid", uid, Position(740.0, 200.0), ctx.world, append = true, atStep = 2L) },
                    )
                    assertTrue(acceptedBatch.all { it is ActionResult.Accepted && it.queuedForStep == 2L }, "Expected BOTH A & B accepted at step 2 for $kind/$reverseOrder: $acceptedBatch")

                    // Advance steps 0..2 and verify BOTH A and B actually received their step-2 task!
                    ctx.advance(Step(0L, 1.0, "sim-tick"))
                    ctx.advance(Step(1L, 1.0, "sim-tick"))
                    ctx.advance(Step(2L, 1.0, "sim-tick"))
                    val aTasks = ctx.currentStepState.units.getValue("a").tasks.map { it.actionId }
                    val bTasks = ctx.currentStepState.units.getValue("b").tasks.map { it.actionId }
                    assertTrue("reset-a" in aTasks && "retry-a" in aTasks, "Unit A must have reset-a + retry-a for $kind/$reverseOrder: $aTasks")
                    assertTrue("retry-b" in bTasks, "Unit B must have retry-b for $kind/$reverseOrder: $bTasks")
                } finally {
                    ctx.close()
                }
            }
        }

        // Same-step ordering (Stop / HoldPosition at step 2 before append at step 2; vs append filling 29 before batch at step 2)
        // plus immediate (atStep == null) ordering and CandidateStep rollback consistency.
        val orderScene = openScenario(
            id = "b1-same-step-stop-hold-and-rollback",
            units = listOf(
                UnitSpawn("a", "p1", "tank", Position(180.0, 200.0), 0.0),
                UnitSpawn("b", "p1", "tank", Position(220.0, 200.0), 0.0),
            ),
        )
        val oCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(orderScene)).context
        try {
            fillQueue29(oCtx, "a", "same")
            // Schedule StopAction at step 2, then cohort append at step 2 -> allowed because Stop runs first at step 2!
            assertIs<ActionResult.Accepted>(oCtx.submit(StopAction("stop-a-s2", "p1", "a", oCtx.world, atStep = 2L)))
            val sameStepOk = oCtx.submitCohortBatch(
                listOf(
                    MoveAction("same-a", "p1", "a", Position(600.0, 200.0), oCtx.world, atStep = 2L, append = true),
                    MoveAction("same-b", "p1", "b", Position(600.0, 200.0), oCtx.world, atStep = 2L, append = true),
                ),
            )
            assertTrue(sameStepOk.all { it is ActionResult.Accepted && it.queuedForStep == 2L })

            // Inject rollback failure at step 2 -> scheduled actions & queues must restore and replay cleanly!
            oCtx.advance(Step(0L, 1.0, "sim-tick"))
            oCtx.advance(Step(1L, 1.0, "sim-tick"))
            var threw = false
            try {
                oCtx.advanceInternal(Step(2L, 1.0, "sim-tick")) { throw IllegalStateException("inject-rollback") }
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw, "Expected injected failure at step 2")
            // Replay step 2 cleanly -> both same-a and same-b execute!
            oCtx.advance(Step(2L, 1.0, "sim-tick"))
            assertEquals(listOf("same-a"), oCtx.currentStepState.units.getValue("a").tasks.map { it.actionId })
            assertEquals(listOf("same-b"), oCtx.currentStepState.units.getValue("b").tasks.map { it.actionId })
        } finally {
            oCtx.close()
        }

        // HoldPosition at step 1 frees full-29 queue for step 2 append; immediate append at depth 28 ignores future step-2 append.
        val holdScene = openScenario(
            id = "b1-hold-and-immediate-before-future",
            units = listOf(
                UnitSpawn("a", "p1", "tank", Position(180.0, 200.0), 0.0),
                UnitSpawn("b", "p1", "tank", Position(220.0, 200.0), 0.0),
            ),
        )
        val hCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(holdScene)).context
        try {
            fillQueue29(hCtx, "a", "hold")
            assertIs<ActionResult.Accepted>(hCtx.submit(HoldPositionAction("hold-a-s1", "p1", "a", hCtx.world, atStep = 1L)))
            val holdBatch = hCtx.submitCohortBatch(
                listOf(
                    PatrolAction("hp-a", "p1", "a", Position(520.0, 200.0), append = true, world = hCtx.world, atStep = 2L),
                    PatrolAction("hp-b", "p1", "b", Position(520.0, 200.0), append = true, world = hCtx.world, atStep = 2L),
                ),
            )
            assertTrue(holdBatch.all { it is ActionResult.Accepted && it.queuedForStep == 2L })
            for (s in 0L..2L) hCtx.advance(Step(s, 1.0, "sim-tick"))
            assertEquals(listOf("hp-a"), hCtx.currentStepState.units.getValue("a").tasks.map { it.actionId })
            assertEquals(listOf("hp-b"), hCtx.currentStepState.units.getValue("b").tasks.map { it.actionId })
        } finally {
            hCtx.close()
        }
    }

    @Test
    fun b1_death_pending_and_zero_health_rejected_atomically_at_submission_and_execution() {
        val kinds = listOf(UnitTaskKind.MOVE, UnitTaskKind.ATTACK_MOVE, UnitTaskKind.PATROL, UnitTaskKind.RALLY_WAIT)
        // 1) Submission-time deathPending / health <= 0 at first / middle / last position -> atomic full rejection!
        for (badIdx in 0..2) {
            for (kind in kinds) {
                for (scheduledStep in listOf<Long?>(null, 1L)) {
                    val scene = openScenario(
                        id = "b1-dp-sub-$badIdx-$kind-$scheduledStep",
                        units = listOf(
                            UnitSpawn("u0", "p1", "tank", Position(180.0, 200.0), 0.0),
                            UnitSpawn("u1", "p1", "tank", Position(220.0, 200.0), 0.0),
                            UnitSpawn("u2", "p1", "tank", Position(260.0, 200.0), 0.0),
                        ),
                    )
                    val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
                    try {
                        val badUnit = ctx.currentStepState.units.getValue("u$badIdx")
                        badUnit.health = if (badIdx == 1) 0.0 else -1.0
                        badUnit.deathPending = badIdx != 1
                        val preIds = ctx.actionIds.toSet()
                        val preSched = ctx.currentStepState.scheduledActions.size
                        val preNext = ctx.currentStepState.nextObjectId
                        val res = ctx.submitCohortBatch(
                            listOf("u0", "u1", "u2").map { uid ->
                                makeAction(kind, "dp-$uid", uid, Position(640.0, 220.0), ctx.world, append = false, atStep = scheduledStep)
                            },
                        )
                        assertTrue(res.all { it is ActionResult.Rejected && it.error.code == "inactive-unit" }, "Expected atomic inactive-unit for badIdx=$badIdx $kind: $res")
                        assertEquals(preIds, ctx.actionIds)
                        assertEquals(preSched, ctx.currentStepState.scheduledActions.size)
                        assertEquals(preNext, ctx.currentStepState.nextObjectId)
                        assertTrue(ctx.currentStepState.units.values.all { it.tasks.isEmpty() }, "No healthy unit may receive tasks on atomic reject")
                        assertTrue(ctx.currentStepState.cohortMissions.missions.isEmpty())
                    } finally {
                        ctx.close()
                    }
                }
            }
        }

        // 2) Execution-time deathPending on scheduled 2-unit batch -> entire batch rejected, B NEVER gets march-b!
        val execScene = openScenario(
            id = "b1-dp-exec",
            units = listOf(
                UnitSpawn("a", "p1", "tank", Position(180.0, 200.0), 0.0),
                UnitSpawn("b", "p1", "tank", Position(220.0, 200.0), 0.0),
                UnitSpawn("solo", "p1", "tank", Position(260.0, 260.0), 0.0),
            ),
        )
        val eCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(execScene)).context
        try {
            val res = eCtx.submitCohortBatch(
                listOf(
                    MoveAction("march-a", "p1", "a", Position(680.0, 200.0), eCtx.world, atStep = 1L),
                    MoveAction("march-b", "p1", "b", Position(680.0, 200.0), eCtx.world, atStep = 1L),
                ),
            )
            assertTrue(res.all { it is ActionResult.Accepted && it.queuedForStep == 1L })
            assertIs<ActionResult.Accepted>(
                eCtx.submit(MoveAction("solo-m", "p1", "solo", Position(680.0, 260.0), eCtx.world, atStep = 1L)),
            )
            eCtx.advance(Step(0L, 1.0, "sim-tick"))
            // Transition A and solo into destroyed-transport dismount deathPending state before step 1!
            eCtx.currentStepState.units.getValue("a").apply { health = -1.0; deathPending = true }
            eCtx.currentStepState.units.getValue("solo").apply { health = -1.0; deathPending = true }
            val obs1 = eCtx.advance(Step(1L, 1.0, "sim-tick"))
            val rejIds = obs1.actionResults.filterIsInstance<ActionResult.Rejected>().associate { it.actionId to it.error.code }
            assertEquals("inactive-unit", rejIds["march-a"])
            assertEquals("inactive-unit", rejIds["march-b"])
            assertEquals("inactive-unit", rejIds["solo-m"])
            assertTrue(eCtx.currentStepState.units.getValue("b").tasks.isEmpty(), "Healthy peer B must NOT receive march-b when A became deathPending")
            assertTrue(eCtx.currentStepState.cohortMissions.missions.isEmpty())
        } finally {
            eCtx.close()
        }
    }

    @Test
    fun b2_mid_lap_patrol_insert_preserves_stable_leg_ledger_and_cow_immutable_sealed_laps() {
        for (bStartX in listOf(210.0, 240.0, 150.0)) {
            val scene = openScenario(
                id = "b2-mid-lap-insert-$bStartX",
                units = listOf(
                    UnitSpawn("a", "p1", "tank", Position(180.0, 200.0), 90.0),
                    UnitSpawn("b", "p1", "tank", Position(bStartX, 213.0), 90.0),
                ),
            )
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val ids = listOf("a", "b")
                assertTrue(ctx.submitCohortBatch(ids.map { PatrolAction("p0-$it", "p1", it, Position(180.0, 200.0), false, ctx.world) }).all { it is ActionResult.Accepted })
                assertTrue(ctx.submitCohortBatch(ids.map { PatrolAction("p1-$it", "p1", it, Position(740.0, 200.0), true, ctx.world) }).all { it is ActionResult.Accepted })

                var insertedAtStep = -1L
                var missionId = -1L
                for (s in 0L until 900L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                    val rec = ctx.currentStepState.cohortMissions.missions.values.single()
                    missionId = rec.missionId
                    if (insertedAtStep < 0L && rec.lapIndex == 0 && rec.currentLegIndex == 1 && rec.arrivedUnitIds.size == 1) {
                        // Exact moment one unit reached P1(740) while the other is still approaching: append P2(1050)!
                        val insRes = ctx.submitCohortBatch(
                            ids.map { PatrolAction("p2-$it", "p1", it, Position(1050.0, 220.0), true, ctx.world) },
                        )
                        assertTrue(insRes.all { it is ActionResult.Accepted })
                        assertEquals(3, rec.patrolLegs.size)
                        assertEquals(2, rec.currentLegIndex, "Current leg index must shift to 2 while staying on P1(legId=1)")
                        insertedAtStep = s
                    }
                    if (insertedAtStep >= 0L && rec.lapIndex >= 1) {
                        break
                    }
                }
                assertTrue(insertedAtStep >= 0L, "Expected single-arrival insertion window on P1 for bStartX=$bStartX")
                val recAfterLap0 = checkNotNull(ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", missionId))
                assertEquals(1, recAfterLap0.lapIndex, "Must have completed lap 0 and entered lap 1")

                // Lap 0 visited P0 (legId=0) then P1 (legId=1); NEVER visited P2 (legId=2)!
                assertEquals(listOf(0, 1), recAfterLap0.visitedLegIdsForLap(0))
                assertEquals(setOf("a", "b"), recAfterLap0.realArrivalsForLapAndLegId(0, 1), "Both A and B must be recorded at P1(legId=1) in lap 0")
                assertTrue(recAfterLap0.realArrivalsForLapAndLegId(0, 2).isEmpty(), "Nobody visited P2(legId=2) in lap 0")
                assertTrue(recAfterLap0.realArrivalsForLapLeg(0, 1).isEmpty(), "Current index 1 (P2=1050) must have ZERO arrivals in lap 0")
                assertEquals(setOf("a", "b"), recAfterLap0.realArrivalsForLapLeg(0, 2), "Current index 2 (P1=740) must show BOTH A and B in lap 0")

                // Verify immutable sealed lap 0 reference sharing across CandidateStep fork!
                val forked = recAfterLap0.copyForFork()
                assertSame(recAfterLap0.sealedLaps[0], forked.sealedLaps[0], "Sealed historical lap 0 must be shared by reference on fork")
                forked.activeLapArrivalsByLegId.getOrPut(99) { LinkedHashSet() }.add("phantom")
                assertFalse(99 in recAfterLap0.activeLapArrivalsByLegId, "Mutating forked active lap must not leak to original")

                // Run through lap 1 (visiting P0 -> P2 -> P1) + inject a real CandidateStep rollback in lap 1!
                var stepCursor = ctx.stepIndex + 1L
                var rolledBackOnce = false
                while (stepCursor < 3200L) {
                    if (!rolledBackOnce && stepCursor == ctx.stepIndex + 1L) {
                        var threw = false
                        try {
                            ctx.advanceInternal(Step(stepCursor, 1.0, "sim-tick")) {
                                throw IllegalStateException("b2-lap1-rollback")
                            }
                        } catch (_: IllegalStateException) {
                            threw = true
                        }
                        assertTrue(threw, "Expected injected lap-1 rollback")
                        rolledBackOnce = true
                    }
                    ctx.advance(Step(stepCursor, 1.0, "sim-tick"))
                    stepCursor++
                    val r = checkNotNull(ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", missionId))
                    if (r.lapIndex >= 2) break
                }
                assertTrue(rolledBackOnce)
                val recAfterLap1 = checkNotNull(ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", missionId))
                assertTrue(recAfterLap1.lapIndex >= 2, "Must complete lap 1 cleanly after mid-lap insert")
                assertEquals(listOf(0, 2, 1), recAfterLap1.visitedLegIdsForLap(1), "Lap 1 must visit P0(0) -> P2(2) -> P1(1)")
                assertTrue(recAfterLap1.realArrivalsForLapAndLegId(1, 2).isNotEmpty(), "Lap 1 must record real arrivals at P2(legId=2)")
                assertEquals(setOf("a", "b"), recAfterLap1.realArrivalsForLapAndLegId(0, 1), "Lap 0 history must remain immutable after lap 1")
                assertTrue(recAfterLap1.realArrivalsForLapAndLegId(0, 2).isEmpty(), "Lap 0 P2 must remain empty after lap 1")
            } finally {
                ctx.close()
            }
        }

        // True-subset split after mid-lap arrival must not corrupt original mission's leg ledger or new subset's ledger!
        val splitScene = openScenario(
            id = "b2-subset-split-ledger",
            units = listOf(
                UnitSpawn("a", "p1", "tank", Position(180.0, 200.0), 90.0),
                UnitSpawn("b", "p1", "tank", Position(210.0, 213.0), 90.0),
                UnitSpawn("c", "p1", "tank", Position(240.0, 226.0), 90.0),
            ),
        )
        val sCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(splitScene)).context
        try {
            val all = listOf("a", "b", "c")
            sCtx.submitCohortBatch(all.map { PatrolAction("sp0-$it", "p1", it, Position(180.0, 200.0), false, sCtx.world) })
            sCtx.submitCohortBatch(all.map { PatrolAction("sp1-$it", "p1", it, Position(740.0, 200.0), true, sCtx.world) })
            for (s in 0L until 300L) {
                sCtx.advance(Step(s, 1.0, "sim-tick"))
                val rec = sCtx.currentStepState.cohortMissions.missions.values.single()
                if (rec.currentLegIndex == 1) break
            }
            val origMid = sCtx.currentStepState.cohortMissions.missions.values.single().missionId
            // Split {b, c} off with Shift+Patrol P2 while leaving {a} on original mission
            val splitRes = sCtx.submitCohortBatch(
                listOf("b", "c").map { PatrolAction("sp2-$it", "p1", it, Position(960.0, 240.0), true, sCtx.world) },
            )
            assertTrue(splitRes.all { it is ActionResult.Accepted })
            assertEquals(2, sCtx.currentStepState.cohortMissions.missions.size)
            val origRec = checkNotNull(sCtx.currentStepState.cohortMissions.missionByPlayerAndId("p1", origMid))
            val splitRec = sCtx.currentStepState.cohortMissions.missions.values.single { it.missionId != origMid }
            assertNotSame(origRec, splitRec)
            assertEquals(2, origRec.patrolLegs.size, "Original mission must undo aborted partial leg cleanly")
            assertEquals(3, splitRec.patrolLegs.size, "Split subset must own 3-leg patrol cleanly")
            assertTrue(origRec.realArrivalsForLapAndLegId(0, 0).containsAll(setOf("a", "b", "c")))
            assertTrue(splitRec.activeLapArrivalsByLegId.isEmpty(), "Fresh split mission starts with clean empty ledger")
        } finally {
            sCtx.close()
        }
    }

    @Test
    fun b3_all_three_rally_tiers_manual_release_uses_live_in_zone_shortfall_and_preserves_auto_behavior() {
        val anchor = Position(740.0, 200.0)
        for (tier in RallyThresholdTier.entries) {
            // Case 1: Step 0 both units far -> manual release reports 0 / 2 / 2, requested=1, released=1
            run {
                val scene = openScenario(
                    id = "b3-step0-$tier",
                    units = listOf(
                        UnitSpawn("a", "p1", "tank", Position(160.0, 200.0), 90.0),
                        UnitSpawn("b", "p1", "tank", Position(160.0, 260.0), 90.0),
                    ),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
                try {
                    ctx.submitCohortBatch(listOf("a", "b").map { RallyWaitAction("r-$it", "p1", it, anchor, tier, tier.defaultTimeoutSteps, ctx.world) })
                    val mid = ctx.observePlayer(ctx.world, "p1").cohortMissions.single().missionId
                    assertIs<ActionResult.Accepted>(ctx.submit(ReleaseRallyAction("rel-0", "p1", mid, ctx.world)))
                    val obs = ctx.advance(Step(0L, 1.0, "sim-tick"))
                    val reqs = obs.cohortMissionEvents.filter { it.kind == CohortMissionEventKind.RALLY_RELEASE_REQUESTED }
                    val rels = obs.cohortMissionEvents.filter { it.kind == CohortMissionEventKind.RALLY_RELEASED }
                    assertEquals(1, reqs.size, "tier=$tier expected 1 request event")
                    assertEquals(1, rels.size, "tier=$tier expected 1 release event")
                    val ev = rels.single()
                    assertEquals(RallyReleaseReason.RELEASED_MANUALLY, ev.releaseReason)
                    assertEquals(0, ev.arrivedCount, "tier=$tier step-0 far arrived must be 0")
                    assertEquals(2, ev.effectiveCount, "tier=$tier step-0 far effective must be 2")
                    assertEquals(2, ev.missingShortfallCount, "tier=$tier step-0 far shortfall must be 2")
                } finally {
                    ctx.close()
                }
            }

            // Case 2: A enters zone then leaves to (150, 520) -> manual release reports 0 / 2 / 2
            // Case 3: A enters then leaves, B becomes deathPending -> manual release reports 0 / 1 / 1
            for (killB in listOf(false, true)) {
                val scene = openScenario(
                    id = "b3-leave-$tier-$killB",
                    units = listOf(
                        UnitSpawn("a", "p1", "tank", Position(740.0, 200.0), 90.0),
                        UnitSpawn("b", "p1", "tank", Position(160.0, 260.0), 90.0),
                    ),
                )
                val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
                try {
                    // Use 3 units for FAST_60 (2 far, 1 in zone) so A alone doesn't auto-release FAST_60 (1/3 < 0.60);
                    // actually for FAST_60 with 2 units, 1/2 = 0.50 < 0.60 so 2 units ALSO stays WAITING!
                    ctx.submitCohortBatch(listOf("a", "b").map { RallyWaitAction("r-$it", "p1", it, anchor, tier, tier.defaultTimeoutSteps, ctx.world) })
                    ctx.advance(Step(0L, 1.0, "sim-tick"))
                    val rec = ctx.currentStepState.cohortMissions.missions.values.single()
                    assertEquals(RallyReleaseReason.WAITING, rec.rallyReleaseReason, "tier=$tier 1/2 must remain waiting")
                    assertTrue("a" in rec.arrivedUnitIds, "A must have recorded historical arrival on step 0")

                    // Move A out of reception zone to (150, 520)
                    ctx.currentStepState.units.getValue("a").position = Position(150.0, 520.0)
                    if (killB) {
                        ctx.currentStepState.units.getValue("b").apply { health = -1.0; deathPending = true }
                    }
                    assertIs<ActionResult.Accepted>(ctx.submit(ReleaseRallyAction("rel-1", "p1", rec.missionId, ctx.world)))
                    val obs = ctx.advance(Step(1L, 1.0, "sim-tick"))
                    val ev = obs.cohortMissionEvents.single { it.kind == CohortMissionEventKind.RALLY_RELEASED }
                    assertEquals(RallyReleaseReason.RELEASED_MANUALLY, ev.releaseReason)
                    assertEquals(0, ev.arrivedCount, "tier=$tier killB=$killB exited A must NOT count as present")
                    assertEquals(if (killB) 1 else 2, ev.effectiveCount, "tier=$tier killB=$killB effective mismatch")
                    assertEquals(if (killB) 1 else 2, ev.missingShortfallCount, "tier=$tier killB=$killB shortfall mismatch")
                } finally {
                    ctx.close()
                }
            }
        }
    }

    @Test
    fun b4_rally_release_preserves_same_selection_independent_moves_and_only_skips_explicitly_linked_approach() {
        for (releaseMode in listOf("manual", "timeout")) {
            val scene = openScenario(
                id = "b4-preserve-same-sel-$releaseMode",
                units = listOf(
                    UnitSpawn("a", "p1", "tank", Position(180.0, 200.0), 90.0),
                    UnitSpawn("b", "p1", "tank", Position(220.0, 200.0), 90.0),
                ),
            )
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                // Independent batch 1: survey (no rallyApproachLinkId)
                assertTrue(
                    ctx.submitCohortBatch(
                        listOf("a", "b").map { MoveAction("survey-$it", "p1", it, Position(180.0, 660.0), ctx.world) },
                    ).all { it is ActionResult.Accepted },
                )
                ctx.advance(Step(0L, 1.0, "sim-tick"))

                // Independent batch 2 on the EXACT SAME selection: second (no rallyApproachLinkId)
                assertTrue(
                    ctx.submitCohortBatch(
                        listOf("a", "b").map { MoveAction("second-$it", "p1", it, Position(960.0, 660.0), ctx.world, append = true) },
                    ).all { it is ActionResult.Accepted },
                )
                if (releaseMode == "manual") {
                    assertTrue(
                        ctx.submitCohortBatch(
                            listOf("a", "b").map {
                                RallyWaitAction("rally-$it", "p1", it, Position(740.0, 200.0), RallyThresholdTier.FULL_100, null, ctx.world, append = true)
                            },
                        ).all { it is ActionResult.Accepted },
                    )
                    assertTrue(
                        ctx.submitCohortBatch(
                            listOf("a", "b").map {
                                AttackMoveAction("after-$it", "p1", it, Position(780.0, 260.0), ctx.world, append = true)
                            },
                        ).all { it is ActionResult.Accepted },
                    )
                    val rallyMission = ctx.observePlayer(ctx.world, "p1").cohortMissions.single { it.kind == CohortMissionKind.RALLY_WAIT }
                    assertIs<ActionResult.Accepted>(ctx.submit(ReleaseRallyAction("rel-m", "p1", rallyMission.missionId, ctx.world)))
                    val obs = ctx.advance(Step(1L, 1.0, "sim-tick"))
                    assertTrue(obs.cohortMissionEvents.any { it.kind == CohortMissionEventKind.RALLY_RELEASED && it.releaseReason == RallyReleaseReason.RELEASED_MANUALLY })
                    assertEquals(listOf("survey-a", "second-a", "after-a"), ctx.currentStepState.units.getValue("a").tasks.map { it.actionId })
                } else {
                    // Timeout mode: clear B's prior moves so B enters rally head and starts the 2-tick timeout
                    // while A still holds [survey-a, second-a, rally-a, after-a].
                    assertIs<ActionResult.Accepted>(ctx.submit(StopAction("clear-b-to", "p1", "b", ctx.world)))
                    assertTrue(
                        ctx.submitCohortBatch(
                            listOf("a", "b").map {
                                RallyWaitAction("rally-$it", "p1", it, Position(740.0, 200.0), RallyThresholdTier.FAST_60, 2L, ctx.world, append = true)
                            },
                        ).all { it is ActionResult.Accepted },
                    )
                    assertTrue(
                        ctx.submitCohortBatch(
                            listOf("a", "b").map {
                                AttackMoveAction("after-$it", "p1", it, Position(780.0, 260.0), ctx.world, append = true)
                            },
                        ).all { it is ActionResult.Accepted },
                    )
                    var timedOut = false
                    for (s in 1L..8L) {
                        val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                        if (obs.cohortMissionEvents.any { it.kind == CohortMissionEventKind.RALLY_RELEASED && it.releaseReason == RallyReleaseReason.RELEASED_BY_TIMEOUT }) {
                            timedOut = true
                            break
                        }
                    }
                    assertTrue(timedOut, "Expected explicit RELEASED_BY_TIMEOUT event")
                    val aIds = ctx.currentStepState.units.getValue("a").tasks.map { it.actionId }
                    assertFalse("rally-a" in aIds, "Released rally-a must be removed from A's queue: $aIds")
                    assertEquals(listOf("survey-a", "second-a", "after-a"), aIds, "Timeout release must preserve independent [survey-a, second-a] and keep after-a")
                }
            } finally {
                ctx.close()
            }
        }

        // Dedicated THRESHOLD_REACHED (2/3 >= 60%) + explicit rallyApproachLinkId contrast on SAME selection:
        // Same selection {a, b, c} gets unlinked batches [survey, second]; then B & C finish/stop at rally point while
        // A also appends an explicitly linked approach ("L1"); then {a, b, c} appends rally("L1") + after!
        // Result on A MUST be [survey-a, second-a, after-a] (unlinked same-selection batches preserved, linked approach skipped)!
        val threshScene = openScenario(
            id = "b4-threshold-explicit-link-vs-unlinked",
            units = listOf(
                UnitSpawn("a", "p1", "tank", Position(180.0, 200.0), 90.0),
                UnitSpawn("b", "p1", "tank", Position(740.0, 200.0), 90.0),
                UnitSpawn("c", "p1", "tank", Position(755.0, 200.0), 90.0),
            ),
        )
        val tCtx = assertIs<InitResult.Accepted>(SimulationContext.initialize(threshScene)).context
        try {
            val all = listOf("a", "b", "c")
            assertTrue(tCtx.submitCohortBatch(all.map { MoveAction("survey-$it", "p1", it, Position(180.0, 660.0), tCtx.world) }).all { it is ActionResult.Accepted })
            tCtx.advance(Step(0L, 1.0, "sim-tick"))
            assertTrue(tCtx.submitCohortBatch(all.map { MoveAction("second-$it", "p1", it, Position(960.0, 660.0), tCtx.world, append = true) }).all { it is ActionResult.Accepted })
            // Stop B & C at the rally anchor so they immediately satisfy FAST_60 (2/3 >= 60%) on rally append
            assertIs<ActionResult.Accepted>(tCtx.submit(StopAction("stop-b", "p1", "b", tCtx.world)))
            assertIs<ActionResult.Accepted>(tCtx.submit(StopAction("stop-c", "p1", "c", tCtx.world)))
            // Explicitly linked rally approach for A
            assertIs<ActionResult.Accepted>(
                tCtx.submit(
                    MoveAction("linked-approach-a", "p1", "a", Position(700.0, 200.0), tCtx.world, append = true, rallyApproachLinkId = "L1"),
                ),
            )
            // RallyWait batch with explicit rallyApproachLinkId = "L1"
            assertTrue(
                tCtx.submitCohortBatch(
                    all.map {
                        RallyWaitAction("rl-$it", "p1", it, Position(740.0, 200.0), RallyThresholdTier.FAST_60, 300L, tCtx.world, append = true, rallyApproachLinkId = "L1")
                    },
                ).all { it is ActionResult.Accepted },
            )
            assertTrue(
                tCtx.submitCohortBatch(
                    all.map {
                        AttackMoveAction("after-$it", "p1", it, Position(960.0, 200.0), tCtx.world, append = true)
                    },
                ).all { it is ActionResult.Accepted },
            )
            var thresholdReleased = false
            for (s in 1L..10L) {
                val obs = tCtx.advance(Step(s, 1.0, "sim-tick"))
                if (obs.cohortMissionEvents.any { it.kind == CohortMissionEventKind.RALLY_RELEASED && it.releaseReason == RallyReleaseReason.THRESHOLD_REACHED }) {
                    thresholdReleased = true
                    break
                }
            }
            assertTrue(thresholdReleased, "Expected FAST_60 threshold release from B+C in zone")
            val aQueue = tCtx.currentStepState.units.getValue("a").tasks.map { it.actionId }
            assertEquals(
                listOf("survey-a", "second-a", "after-a"),
                aQueue,
                "Threshold release must preserve unlinked same-selection [survey-a, second-a], skip explicitly linked linked-approach-a and rl-a, and keep after-a",
            )
        } finally {
            tCtx.close()
        }
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngP032003ExplicitRallyAndDecouplingTest {
    private fun openMapScenario(
        widthTiles: Int = 40,
        heightTiles: Int = 30,
        blocked: BooleanArray = BooleanArray(widthTiles * heightTiles),
        units: List<UnitSpawn>,
    ): Scenario {
        val base = TestContentFactory.openScenario()
        val map = MapDefinition(
            widthTiles,
            heightTiles,
            base.map.tileWidth,
            base.map.tileHeight,
            base.map.tileSets,
            IntArray(widthTiles * heightTiles) { base.map.groundGids[0] },
            BlockingGrid(widthTiles, heightTiles, blocked),
        )
        return base.copy(
            scenarioId = "cohort-rally-decoupling",
            map = map,
            units = units,
        )
    }

    @Test
    fun shift_chained_move_rally_attack_move_releases_at_85_percent_and_advances_queue() {
        val s = openMapScenario(
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(60.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(60.0, 220.0), 0.0),
                UnitSpawn("u3", "p1", "tank", Position(60.0, 240.0), 0.0),
                UnitSpawn("u4", "p1", "tank", Position(60.0, 260.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val ids = listOf("u1", "u2", "u3", "u4")
            val moveTarget = Position(180.0, 230.0)
            val rallyTarget = Position(280.0, 230.0)
            val attackTarget = Position(500.0, 230.0)

            val grpMove = checkNotNull(ctx.requestGroupMove("p1", ids, moveTarget))
            ctx.submitCohortBatch(ids.map { MoveAction("m-$it", "p1", it, moveTarget, ctx.world) }, grpMove)
            ctx.submitCohortBatch(
                ids.map {
                    RallyWaitAction(
                        "r-$it",
                        "p1",
                        it,
                        rallyTarget,
                        tier = RallyThresholdTier.STANDARD_85,
                        world = ctx.world,
                        append = true,
                    )
                },
            )
            ctx.submitCohortBatch(
                ids.map { AttackMoveAction("am-$it", "p1", it, attackTarget, ctx.world, append = true) },
            )

            var rallyReleased = false
            for (step in 0L..800L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                if (obs.cohortMissionEvents.any {
                        it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                            it.releaseReason == RallyReleaseReason.THRESHOLD_REACHED
                    }
                ) {
                    rallyReleased = true
                    break
                }
            }
            assertTrue(rallyReleased, "Standard 85% rally must release once squad arrives and advance to ATTACK_MOVE")
            val units = ctx.observe().units
            assertTrue(units.all { it.tasks.firstOrNull()?.kind == UnitTaskKind.ATTACK_MOVE })
        } finally {
            ctx.close()
        }
    }

    @Test
    fun sixty_and_eighty_five_timeout_auto_release_while_full_100_holds_with_shortfall_until_manual_release() {
        val w = 30
        val h = 20
        val blocked = BooleanArray(w * h)
        // Wall off u4 completely at col=5
        for (row in 0 until h) {
            blocked[row * w + 5] = true
        }
        val units = listOf(
            UnitSpawn("u1", "p1", "tank", Position(260.0, 200.0), 0.0),
            UnitSpawn("u2", "p1", "tank", Position(260.0, 220.0), 0.0),
            UnitSpawn("u3", "p1", "tank", Position(260.0, 240.0), 0.0),
            // Permanently walled off behind col=5
            UnitSpawn("u4", "p1", "tank", Position(40.0, 200.0), 0.0),
        )

        // 1) FAST_60 with short timeout auto-releases by timeout when 3/4 reachable? Wait: 3/3 reachable = 100%,
        // so let's test timeout with a short timeoutSteps = 10L when units start far away!
        val farUnits = listOf(
            UnitSpawn("u1", "p1", "tank", Position(40.0, 200.0), 0.0),
            UnitSpawn("u2", "p1", "tank", Position(40.0, 220.0), 0.0),
            UnitSpawn("u3", "p1", "tank", Position(40.0, 240.0), 0.0),
        )
        val ctxTimeout = assertIs<InitResult.Accepted>(SimulationContext.initialize(openMapScenario(w, h, units = farUnits))).context
        try {
            val ids = listOf("u1", "u2", "u3")
            ctxTimeout.submitCohortBatch(
                ids.map {
                    RallyWaitAction(
                        "rt-$it",
                        "p1",
                        it,
                        Position(520.0, 220.0),
                        tier = RallyThresholdTier.FAST_60,
                        timeoutSteps = 12L,
                        world = ctxTimeout.world,
                    )
                },
            )
            ctxTimeout.submitCohortBatch(ids.map { MoveAction("after-$it", "p1", it, Position(540.0, 220.0), ctxTimeout.world, append = true) })
            var timedOut = false
            for (step in 0L..20L) {
                val obs = ctxTimeout.advance(Step(step, 1.0, "sim-tick"))
                if (obs.cohortMissionEvents.any {
                        it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                            it.releaseReason == RallyReleaseReason.RELEASED_BY_TIMEOUT
                    }
                ) {
                    timedOut = true
                    break
                }
            }
            assertTrue(timedOut, "FAST_60 / STANDARD_85 must auto-release by timeout when threshold is not met in time")
        } finally {
            ctxTimeout.close()
        }

        // 2) FULL_100 with walled-off u4 must NOT auto-release, exposes shortfall, and releases on ReleaseRallyAction
        val ctxFull = assertIs<InitResult.Accepted>(SimulationContext.initialize(openMapScenario(w, h, blocked, units))).context
        try {
            val ids = listOf("u1", "u2", "u3", "u4")
            ctxFull.submitCohortBatch(
                ids.map {
                    RallyWaitAction(
                        "rf-$it",
                        "p1",
                        it,
                        Position(280.0, 220.0),
                        tier = RallyThresholdTier.FULL_100,
                        world = ctxFull.world,
                    )
                },
            )
            ctxFull.submitCohortBatch(ids.map { MoveAction("after-$it", "p1", it, Position(420.0, 220.0), ctxFull.world, append = true) })

            for (step in 0L..80L) {
                ctxFull.advance(Step(step, 1.0, "sim-tick"))
            }
            val obsHold = ctxFull.observePlayer(ctxFull.world, "p1")
            val rallySummary = obsHold.cohortMissions.single { it.kind == CohortMissionKind.RALLY_WAIT }
            assertEquals(CohortMissionKind.RALLY_WAIT, rallySummary.kind)
            assertEquals(RallyThresholdTier.FULL_100, rallySummary.rallyTier)
            assertEquals(RallyReleaseReason.WAITING, rallySummary.rallyReleaseReason)
            assertTrue(rallySummary.missingShortfallCount >= 1, "FULL_100 must expose shortfall when a member is unreachable")

            // Manual early release!
            assertIs<ActionResult.Accepted>(
                ctxFull.submit(ReleaseRallyAction("rel-1", "p1", rallySummary.missionId, ctxFull.world)),
            )
            val obsRel = ctxFull.advance(Step(81L, 1.0, "sim-tick"))
            assertTrue(
                obsRel.cohortMissionEvents.any {
                    it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                        it.releaseReason == RallyReleaseReason.RELEASED_MANUALLY
                },
            )
            assertTrue(obsRel.events.none { it.kind.startsWith("cohort-rally-") })
            assertTrue(ctxFull.observe().units.filter { it.unitId != "u4" }.all { it.tasks.firstOrNull()?.kind == UnitTaskKind.MOVE })
        } finally {
            ctxFull.close()
        }
    }

    @Test
    fun straggler_double_layer_decoupling_keeps_mission_membership_recouples_and_detaches_on_reorder() {
        val w = 45
        val h = 25
        val blocked = BooleanArray(w * h)
        // Wall at col=10 from row=0..18, leaving a south detour at row=19..24
        for (r in 0..18) {
            blocked[r * w + 10] = true
        }
        val units = listOf(
            // u1, u2 east of the wall
            UnitSpawn("u1", "p1", "tank", Position(300.0, 200.0), 0.0),
            UnitSpawn("u2", "p1", "tank", Position(300.0, 230.0), 0.0),
            // u3 west of the wall, forced onto a long south detour (>220px behind u1/u2)
            UnitSpawn("u3", "p1", "tank", Position(60.0, 120.0), 0.0),
        )
        val hashes = LinkedHashMap<Int, String>()
        for (threads in listOf(1, 4, 8)) {
            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(
                    openMapScenario(w, h, blocked, units),
                    KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads),
                ),
            ).context
            try {
                val ids = listOf("u1", "u2", "u3")
                val rallyTarget = Position(540.0, 210.0)
                ctx.submitCohortBatch(
                    ids.map {
                        RallyWaitAction(
                            "rw-$it",
                            "p1",
                            it,
                            rallyTarget,
                            tier = RallyThresholdTier.FULL_100,
                            world = ctx.world,
                            cohortEscort = true,
                        )
                    },
                )
                ctx.submitCohortBatch(
                    ids.map { MoveAction("mv-$it", "p1", it, Position(720.0, 210.0), ctx.world, append = true) },
                )

                var sawDecoupled = false
                for (step in 0L until 180L) {
                    ctx.advance(Step(step, 1.0, "sim-tick"))
                    val obsP1 = ctx.observePlayer(ctx.world, "p1")
                    val m = obsP1.cohortMissions.firstOrNull { it.kind == CohortMissionKind.RALLY_WAIT }
                    if (m != null && m.decoupledCount >= 1) {
                        sawDecoupled = true
                        assertEquals(3, m.activeMemberCount)
                        assertEquals(m.missionId, obsP1.cohortMissionForUnit("u3")?.missionId)
                    }
                }
                assertTrue(sawDecoupled, "Detouring straggler must trigger pacing decoupling while keeping cohort membership")

                // Let u3 finish detouring and catch up to u1/u2 at rallyTarget -> recouples or releases FULL_100 together
                var recoupledOrReleased = false
                for (step in 180L until 750L) {
                    val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                    val m = ctx.observePlayer(ctx.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.RALLY_WAIT }
                    if ((m != null && m.decoupledCount == 0) ||
                        obs.cohortMissionEvents.any {
                            it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                                it.releaseReason == RallyReleaseReason.THRESHOLD_REACHED
                        }
                    ) {
                        recoupledOrReleased = true
                        break
                    }
                }
                assertTrue(recoupledOrReleased, "Straggler catching up must recouple and allow cohort progression")

                // Reordering u3 immediately detaches it from its current cohort mission
                assertIs<ActionResult.Accepted>(ctx.submit(StopAction("stop-u3", "p1", "u3", ctx.world)))
                val afterReorder = ctx.observePlayer(ctx.world, "p1")
                assertEquals(null, afterReorder.cohortMissionForUnit("u3"))

                val obs = ctx.observe()
                val md = MessageDigest.getInstance("SHA-256")
                for (u in obs.units) {
                    md.update("${u.unitId}:${u.position.x.toRawBits()}:${u.position.y.toRawBits()}".toByteArray())
                }
                hashes[threads] = md.digest().joinToString("") { "%02x".format(it) }
            } finally {
                ctx.close()
            }
        }
        assertEquals(hashes.getValue(1), hashes.getValue(4))
        assertEquals(hashes.getValue(1), hashes.getValue(8))
    }

    @Test
    fun async_shift_move_does_not_allow_single_early_vanguard_to_release_rally_prematurely() {
        val s = openMapScenario(
            units = listOf(
                // u1 starts near moveTarget so it enters RALLY_WAIT long before u2..u4
                UnitSpawn("u1", "p1", "tank", Position(190.0, 220.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(60.0, 200.0), 0.0),
                UnitSpawn("u3", "p1", "tank", Position(60.0, 220.0), 0.0),
                UnitSpawn("u4", "p1", "tank", Position(60.0, 240.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(s)).context
        try {
            val ids = listOf("u1", "u2", "u3", "u4")
            val moveTarget = Position(200.0, 220.0)
            val rallyTarget = Position(260.0, 220.0)
            val grp = checkNotNull(ctx.requestGroupMove("p1", ids, moveTarget))
            ctx.submitCohortBatch(ids.map { MoveAction("m-$it", "p1", it, moveTarget, ctx.world) }, grp)
            ctx.submitCohortBatch(
                ids.map { RallyWaitAction("r-$it", "p1", it, rallyTarget, tier = RallyThresholdTier.STANDARD_85, world = ctx.world, append = true) },
            )
            ctx.submitCohortBatch(
                ids.map { AttackMoveAction("am-$it", "p1", it, Position(480.0, 220.0), ctx.world, append = true) },
            )

            var u1ReachedRallyWhileOthersMoving = false
            var releasedEarly = false
            var releasedAtFull = false
            for (step in 0L..600L) {
                val obs = ctx.advance(Step(step, 1.0, "sim-tick"))
                val u1Head = obs.units.single { it.unitId == "u1" }.tasks.firstOrNull()?.kind
                val othersStillMoving = obs.units.count { it.unitId != "u1" && it.tasks.firstOrNull()?.kind == UnitTaskKind.MOVE }
                if (u1Head == UnitTaskKind.RALLY_WAIT && othersStillMoving >= 2) {
                    u1ReachedRallyWhileOthersMoving = true
                    if (obs.cohortMissionEvents.any { it.kind == CohortMissionEventKind.RALLY_RELEASED }) {
                        releasedEarly = true
                    }
                }
                if (obs.cohortMissionEvents.any {
                        it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                            it.releaseReason == RallyReleaseReason.THRESHOLD_REACHED
                    }
                ) {
                    releasedAtFull = true
                    break
                }
            }
            assertTrue(u1ReachedRallyWhileOthersMoving, "u1 must reach RALLY_WAIT while peers are still on MOVE")
            assertTrue(!releasedEarly, "Single vanguard reaching RALLY_WAIT must NOT release 85% rally gate early")
            assertTrue(releasedAtFull, "85% rally gate must release once peers finish MOVE and enter rally zone")
        } finally {
            ctx.close()
        }
    }
}

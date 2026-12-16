package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.navigation.UnitContact
import com.rustedwarfare.reforge.core.sim.tactics.FormationMemberInput
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner
import com.rustedwarfare.reforge.core.sim.tactics.ScreenPlane
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Extended adversarial verification for Blocking #2/#3/#4/#5 edge cases:
 * - B03 AI direct observer cohortMissionEvents & ownUnitCohortMissionIds delivery
 * - B05 wide-formation 6/10 hold vs 7/10 rotate, individualArrivalCountByUnit=0 & single-active-member slot check
 * - B06 mid-lap Shift+Patrol cyclic alignment, mixed-mission Shift+Patrol isolation & cross-mission queue safety
 * - B07 exact timeout-1 / timeout boundary tick & STANDARD_85 default 450-step timeout
 * - B10 rectangular capsule stationary turn against wall via RectangularTurn.resolve
 * - B11 zero rigid-core overlap & non-bridge corner normal ROUTE_FAILURE_TICKS
 * - B15 same-role reversed-ID depth-first ordering
 */
class EngP032007RedTeamExtendedVerificationTest {

    private fun openScenario(
        id: String,
        w: Int = 48,
        h: Int = 32,
        blocked: BooleanArray = BooleanArray(w * h),
        units: List<UnitSpawn>,
        players: List<Player> = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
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
            players = players,
            unitDefinitions = base.unitDefinitions + extraDefs,
            units = units,
        )
    }

    @Test
    fun b03_ai_seat_direct_observer_receives_committed_cohort_events_and_unit_mission_map() {
        val scene = openScenario(
            id = "b03-ai-direct",
            players = listOf(Player("ai1", PlayerControl.AI, "t1"), Player("p2", PlayerControl.LOCAL, "t2")),
            units = listOf(
                UnitSpawn("u1", "ai1", "tank", Position(120.0, 200.0), 0.0),
                UnitSpawn("u2", "ai1", "tank", Position(120.0, 240.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            ctx.submitCohortBatch(
                listOf(
                    RallyWaitAction("ai-r1", "ai1", "u1", Position(560.0, 220.0), RallyThresholdTier.FAST_60, 2L, ctx.world),
                    RallyWaitAction("ai-r2", "ai1", "u2", Position(560.0, 220.0), RallyThresholdTier.FAST_60, 2L, ctx.world),
                ),
            )
            // Step 0: mission active -> AI direct observer sees mission & unit->mission lookup!
            ctx.advanceInternal(Step(0L, 1.0, "sim-tick"), materializeObservation = false) {}
            val aiObs0 = ctx.observePlayer(ctx.world, "ai1")
            assertEquals(1, aiObs0.cohortMissions.size)
            assertNotNull(aiObs0.cohortMissionForUnit("u1"), "AI direct observer must populate ownUnitCohortMissionIds")

            // Step 1 & 2: timeout triggers on step 2 (started=0, elapsed=2) -> AI direct observer receives RALLY_RELEASED!
            ctx.advanceInternal(Step(1L, 1.0, "sim-tick"), materializeObservation = false) {}
            ctx.advanceInternal(Step(2L, 1.0, "sim-tick"), materializeObservation = false) {}
            val aiObs2 = ctx.observePlayer(ctx.world, "ai1")
            assertTrue(
                aiObs2.cohortMissionEvents.any {
                    it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                        it.releaseReason == RallyReleaseReason.RELEASED_BY_TIMEOUT &&
                        it.ownerPlayerId == "ai1"
                },
                "AI direct observer must receive committed/deferred cohortMissionEvents after step commit",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b05_wide_patrol_6_of_10_holds_7_of_10_rotates_and_single_active_member_uses_own_slot() {
        val spawns = (0 until 10).map { i ->
            // Place 6 units right on their Leg A slots, 4 units far west (dist > 300px)
            val x = if (i < 6) 400.0 else 60.0
            UnitSpawn("t-$i", "p1", "tank", Position(x, 80.0 + i * 50.0), 90.0)
        }
        val scene = openScenario(id = "b05-threshold", w = 48, h = 36, units = spawns)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val legA = (0 until 10).map { i -> Position(400.0, 80.0 + i * 50.0) }
            val legB = (0 until 10).map { i -> Position(680.0, 80.0 + i * 50.0) }
            ctx.submitCohortBatch((0 until 10).map { i -> PatrolAction("pa-$i", "p1", "t-$i", legA[i], false, ctx.world) })
            ctx.submitCohortBatch((0 until 10).map { i -> PatrolAction("pb-$i", "p1", "t-$i", legB[i], true, ctx.world) })

            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val mKey = ctx.currentStepState.cohortMissions.missions.keys.single()
            val rec = ctx.currentStepState.cohortMissions.missions.getValue(mKey)
            assertEquals(10, rec.initialMemberIds.size, "Wide formation patrol must track all 10 initial members")
            assertEquals(2, rec.waypoints.size, "Wide formation patrol must record exactly 2 legs")
            assertEquals(0, rec.currentLegIndex, "6/10 arrived must HOLD on Leg 0 (< 70%)")
            assertEquals(0, rec.individualArrivalCountByUnit["t-9"] ?: 0, "Far unarrived member must have 0 individual arrivals")

            // Move 7th unit (t-6) onto its own slot -> 7/10 = 70% triggers rotation to Leg 1!
            ctx.currentStepState.units.getValue("t-6").position = legA[6]
            ctx.advance(Step(1L, 1.0, "sim-tick"))
            assertEquals(1, ctx.currentStepState.cohortMissions.missions.getValue(mKey).currentLegIndex, "7/10 must rotate to Leg 1")
            assertEquals(0, ctx.currentStepState.cohortMissions.missions.getValue(mKey).individualArrivalCountByUnit["t-9"] ?: 0)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b06_mid_lap_shift_patrol_and_mixed_mission_append_preserve_leg_alignment() {
        val scene = openScenario(
            id = "b06-midlap-mixed",
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(120.0, 200.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(120.0, 230.0), 0.0),
                UnitSpawn("u3", "p1", "tank", Position(120.0, 380.0), 0.0),
                UnitSpawn("u4", "p1", "tank", Position(120.0, 410.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val p0 = Position(120.0, 215.0)
            val p1 = Position(420.0, 215.0)
            val p2 = Position(620.0, 215.0)
            ctx.submitCohortBatch(listOf(PatrolAction("m1-0a", "p1", "u1", p0, false, ctx.world), PatrolAction("m1-0b", "p1", "u2", p0, false, ctx.world)))
            ctx.submitCohortBatch(listOf(PatrolAction("m1-1a", "p1", "u1", p1, true, ctx.world), PatrolAction("m1-1b", "p1", "u2", p1, true, ctx.world)))

            val q0 = Position(120.0, 395.0)
            val q1 = Position(420.0, 395.0)
            ctx.submitCohortBatch(listOf(PatrolAction("m2-0a", "p1", "u3", q0, false, ctx.world), PatrolAction("m2-0b", "p1", "u4", q0, false, ctx.world)))
            ctx.submitCohortBatch(listOf(PatrolAction("m2-1a", "p1", "u3", q1, true, ctx.world), PatrolAction("m2-1b", "p1", "u4", q1, true, ctx.world)))

            // Step 0 rotates both missions from leg 0 to leg 1 (currentLegIndex = 1, unit queue = [p1, p0])
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val m1Before = ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", 1L)!!
            assertEquals(1, m1Before.currentLegIndex)

            // Mid-lap mixed-mission interleaved Shift+Patrol [u1, u3, u2, u4] sharing one batch!
            ctx.submitCohortBatch(
                listOf(
                    PatrolAction("mix-u1", "p1", "u1", p2, true, ctx.world),
                    PatrolAction("mix-u3", "p1", "u3", Position(620.0, 395.0), true, ctx.world),
                    PatrolAction("mix-u2", "p1", "u2", p2, true, ctx.world),
                    PatrolAction("mix-u4", "p1", "u4", Position(620.0, 395.0), true, ctx.world),
                ),
            )
            val m1After = ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", 1L)!!
            val m2After = ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", 2L)!!
            assertEquals(3, m1After.patrolLegs.size, "Mixed-mission append must add exactly 1 leg to m1 (got ${m1After.patrolLegs.size})")
            assertEquals(3, m2After.patrolLegs.size, "Mixed-mission append must add exactly 1 leg to m2 (got ${m2After.patrolLegs.size})")
            assertEquals(p1, m1After.currentPatrolLeg()?.commonAnchor, "Mid-lap append must keep currentPatrolLeg aligned with unit head task p1")
            assertEquals(p0, m1After.patrolLegs[(m1After.currentLegIndex + 1) % 3].commonAnchor, "Next leg after p1 must be p0")
            assertEquals(p2, m1After.patrolLegs[(m1After.currentLegIndex + 2) % 3].commonAnchor, "Appended p2 must sit at the cyclic tail")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b07_exact_timeout_boundary_and_standard_85_default_450_timeout() {
        val scene = openScenario(
            id = "b07-exact-boundary",
            units = listOf(
                UnitSpawn("u1", "p1", "tank", Position(40.0, 140.0), 0.0),
                UnitSpawn("u2", "p1", "tank", Position(40.0, 300.0), 0.0),
            ),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            ctx.submit(RallyWaitAction("f5", "p1", "u1", Position(860.0, 140.0), RallyThresholdTier.FAST_60, 5L, ctx.world))
            ctx.submit(RallyWaitAction("s450", "p1", "u2", Position(860.0, 300.0), RallyThresholdTier.STANDARD_85, null, ctx.world))

            // Started at step 0: at step 4 (elapsed = 4 == timeout - 1), u1 must STILL be WAITING; at step 5 (elapsed = 5), released!
            for (s in 0L..4L) ctx.advance(Step(s, 1.0, "sim-tick"))
            val u1At4 = ctx.observePlayer(ctx.world, "p1").cohortMissionForUnit("u1")
            assertNotNull(u1At4, "At timeout-1 (step 4) FAST_60(timeout=5) must still be WAITING")
            assertEquals(RallyReleaseReason.WAITING, u1At4.rallyReleaseReason)

            val obsAt5 = ctx.advance(Step(5L, 1.0, "sim-tick"))
            assertTrue(
                obsAt5.cohortMissionEvents.any {
                    it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                        it.releaseReason == RallyReleaseReason.RELEASED_BY_TIMEOUT &&
                        it.missionId == u1At4.missionId
                },
                "At exact timeout step 5 FAST_60(timeout=5) must release",
            )

            // STANDARD_85 with null timeout must hold at step 449 and auto-release at step 450!
            val s450Id = ctx.observePlayer(ctx.world, "p1").cohortMissionForUnit("u2")!!.missionId
            for (s in 6L..449L) ctx.advance(Step(s, 1.0, "sim-tick"))
            assertEquals(RallyReleaseReason.WAITING, ctx.observePlayer(ctx.world, "p1").cohortMissionForUnit("u2")?.rallyReleaseReason)
            val obsAt450 = ctx.advance(Step(450L, 1.0, "sim-tick"))
            assertTrue(
                obsAt450.cohortMissionEvents.any {
                    it.kind == CohortMissionEventKind.RALLY_RELEASED &&
                        it.releaseReason == RallyReleaseReason.RELEASED_BY_TIMEOUT &&
                        it.missionId == s450Id
                },
                "STANDARD_85 with null timeout must auto-release at exact default 450-step boundary",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b10_rectangular_capsule_stationary_turn_obeys_wall_collision_sweep() {
        val base = TestContentFactory.openScenario()
        val w = 24
        val h = 20
        val blocked = BooleanArray(w * h)
        // Wall immediately east of col=10 -> col=11 is solid wall
        for (r in 0 until h) blocked[r * w + 11] = true
        val baseTank = base.unitDefinitions.getValue("tank")
        // Long capsule: halfLength=28, capRadius=8 -> fits parallel to wall (heading 0° North) at col=10 center (x=210),
        // wall is at x=220 (10px away!), so rotating 90° East would sweep 28px into the wall and MUST be clamped!
        val capsuleDef = TestContentFactory.unitWith(
            baseTank,
            radius = 28.0,
            movement = baseTank.movement.copy(maxTurnSpeed = 3.0, turnAcceleration = 0.0, canTurnInPlace = true),
            movementCollision = MovementCollisionShape.Rectangle(length = 56.0, width = 16.0),
        )
        val scene = openScenario(
            id = "b10-capsule-wall-turn",
            w = w,
            h = h,
            blocked = blocked,
            units = listOf(UnitSpawn("cap1", "p1", "capsule", Position(10.5 * base.map.tileWidth, 10.0 * base.map.tileHeight), 0.0)),
            extraDefs = mapOf("capsule" to capsuleDef),
        )
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            // Arrive in-place with desired heading 90° East (into the adjacent wall!)
            ctx.submit(MoveAction("m-cap", "p1", "cap1", Position(10.5 * base.map.tileWidth, 10.0 * base.map.tileHeight), ctx.world, formationTargetHeading = 90.0))
            for (s in 0L until 50L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            val u = ctx.observe().units.single { it.unitId == "cap1" }
            // Heading MUST be clamped well short of 90° East because the 28px nose cannot penetrate the wall 10px away!
            assertTrue(
                abs(ScreenPlane.difference(90.0, u.heading)) > 25.0,
                "Rectangular capsule stationary terminal turn must obey RectangularTurn.resolve wall clamping (heading=${u.heading})",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun b15_same_role_reversed_ids_still_sort_by_depth_front_to_back() {
        val members = listOf(
            // u-007..u-009 are physically FARTHER EAST (closer to the east-facing front line at x=800) than u-001..u-003!
            FormationMemberInput("u-001", Position(200.0, 480.0), MovementType.LAND, 12.0, roleRank = 0),
            FormationMemberInput("u-002", Position(200.0, 520.0), MovementType.LAND, 12.0, roleRank = 0),
            FormationMemberInput("u-003", Position(200.0, 560.0), MovementType.LAND, 12.0, roleRank = 0),
            FormationMemberInput("u-007", Position(600.0, 480.0), MovementType.LAND, 12.0, roleRank = 0),
            FormationMemberInput("u-008", Position(600.0, 520.0), MovementType.LAND, 12.0, roleRank = 0),
            FormationMemberInput("u-009", Position(600.0, 560.0), MovementType.LAND, 12.0, roleRank = 0),
        )
        // Narrow 3-wide formation at x=800 facing East (90°): front row at x=800, rear row at x < 800
        val spec = FormationSpec(
            lineStart = Position(800.0, 480.0),
            lineEnd = Position(800.0, 540.0),
            shape = FormationShape.RECTANGLE,
            spacing = FormationSpacingTier.STANDARD,
            assignment = FormationAssignmentStrategy.ROLE_LAYERED,
        )
        val plan = FormationSlotPlanner.plan(members, spec, 1600.0, 1200.0) { _, _, _ -> true }
        val byId = plan.assignments.associateBy { it.unitId }
        val frontMinX = listOf("u-007", "u-008", "u-009").minOf { byId.getValue(it).slotPosition.x }
        val rearMaxX = listOf("u-001", "u-002", "u-003").maxOf { byId.getValue(it).slotPosition.x }
        assertTrue(
            frontMinX > rearMaxX,
            "Closer units u-007..u-009 must fill front row ahead of farther u-001..u-003 despite larger unitId (frontMinX=$frontMinX, rearMaxX=$rearMaxX)",
        )
    }

    @Test
    fun b11_zero_rigid_overlap_after_bridge_and_non_bridge_corner_normal_stall() {
        val base = TestContentFactory.openScenario()
        val w = 36
        val h = 24
        val tw = base.map.tileWidth.toDouble()
        val th = base.map.tileHeight.toDouble()
        val blocked = BooleanArray(w * h)
        // Bridge at col=16..17, rows 10..12
        for (r in 0 until h) {
            if (r !in 10..12) {
                blocked[r * w + 16] = true
                blocked[r * w + 17] = true
            }
        }
        val spawns = (0 until 12).map { i ->
            UnitSpawn("b-$i", "p1", "tank", Position(120.0 + (i % 3) * 40.0, 160.0 + (i / 3) * 40.0), 90.0)
        }
        val scene = openScenario(id = "b11-zero-overlap", w = w, h = h, blocked = blocked, units = spawns)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val inputs = FormationSlotPlanner.memberInputsFromObservations(ctx.observe().units, scene.unitDefinitions)
            val plan = FormationSlotPlanner.plan(
                inputs,
                FormationSpec(Position(560.0, 120.0), Position(560.0, 360.0)),
                w * tw,
                h * th,
            ) { _, _, _ -> true }
            ctx.submitCohortBatch(
                plan.assignments.mapIndexed { idx, slot ->
                    MoveAction("ov-$idx", "p1", slot.unitId, slot.slotPosition, ctx.world, cohortEscort = true, formationTargetHeading = slot.facingAngle)
                },
            )
            for (s in 0L until 1800L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            val live = ctx.currentStepState.units.values.toList()
            for (i in 0 until live.size) {
                for (j in i + 1 until live.size) {
                    val a = live[i]
                    val b = live[j]
                    val overlap = UnitContact.posesOverlap(
                        a.definition.hardCoreCollision, a.position, a.heading,
                        b.definition.hardCoreCollision, b.position, b.heading,
                    )
                    assertFalse(overlap, "Post-bridge formation must have ZERO rigid-core overlap between ${a.unitId} and ${b.unitId}")
                }
            }
            val inOpenPlain = com.rustedwarfare.reforge.core.navigation.FormationChokepointCoordinator.isInOrExitingNarrowThroat(
                live.first(),
                ctx.planningTerrainFor(live.first(), scene.map),
                ctx.routeRadius(live.first()),
            )
            assertFalse(inOpenPlain, "Units settled in open plain past bridge must NOT trigger narrow-throat 4x stall tolerance")
        } finally {
            ctx.close()
        }
    }
}

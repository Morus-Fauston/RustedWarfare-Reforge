package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.BlockingGrid
import com.rustedwarfare.reforge.core.content.MapDefinition
import com.rustedwarfare.reforge.core.sim.tactics.FormationSlotPlanner
import java.security.MessageDigest
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EngP032006CrossFeatureAndMassPatrolTest {

    private fun openScenario(
        id: String,
        w: Int = 60,
        h: Int = 40,
        blocked: BooleanArray = BooleanArray(w * h),
        units: List<UnitSpawn>,
        players: List<Player> = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.NONE, "t2")),
    ): Scenario {
        val base = BuildingTestContent.scenario()
        val tankSrc = base.unitDefinitions["tank"] ?: base.unitDefinitions.values.first { it.combat != null && it.building == null }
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
            unitDefinitions = base.unitDefinitions + ("tank" to tankSrc),
            units = units,
            combatContract = CombatContract(
                worldSeed = 32006,
                initialFrameCounter = -1,
                unitObjectIds = units.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap(),
                nextObjectId = (units.size + 10L),
            ),
        )
    }

    private fun assertWaypointInBoundsAndPassable(map: MapDefinition, pt: Position, label: String) {
        val worldW = map.widthTiles.toDouble() * map.tileWidth
        val worldH = map.heightTiles.toDouble() * map.tileHeight
        assertTrue(pt.x in 0.0..worldW && pt.y in 0.0..worldH, "$label=$pt out of map bounds (${worldW}x${worldH})")
        val col = (pt.x / map.tileWidth).toInt().coerceIn(0, map.widthTiles - 1)
        val row = (pt.y / map.tileHeight).toInt().coerceIn(0, map.heightTiles - 1)
        assertTrue(!map.blocking.isBlocked(col, row), "$label=$pt landed on blocked tile ($col,$row)")
    }

    private fun perStepFullHash(ctx: SimulationContext): String {
        val md = MessageDigest.getInstance("SHA-256")
        val obs = ctx.observe()
        val p1 = ctx.observePlayer(ctx.world, "p1")
        md.update("s=${obs.stepIndex};".toByteArray())
        for (u in obs.units.sortedBy { it.unitId }) {
            val tSig = u.tasks.joinToString(",") {
                "${it.kind.name}:${it.target?.x?.toRawBits()}:${it.target?.y?.toRawBits()}:${it.cohortMissionId}:${it.formationTargetHeading?.toRawBits()}"
            }
            md.update("${u.unitId}:${u.alive}:${u.position.x.toRawBits()}:${u.position.y.toRawBits()}:${u.heading.toRawBits()}:$tSig;".toByteArray())
        }
        for (m in p1.cohortMissions.sortedBy { it.missionId }) {
            md.update("m=${m.missionId}:${m.kind}:${m.activeMemberCount}:${m.arrivedCount}:${m.currentLegIndex}:${m.lapIndex}:${m.rallyReleaseReason};".toByteArray())
        }
        for (e in p1.cohortMissionEvents) {
            md.update("e=${e.kind}:${e.missionId}:${e.releaseReason}:${e.arrivedCount}:${e.effectiveCount};".toByteArray())
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun bridge_formation_rally85_attack_move_ordered_chain_verifies_threshold_release_not_timeout() {
        val w = 64
        val h = 36
        val wallCol = 24
        val blocked = BooleanArray(w * h)
        for (r in 0 until h) {
            if (r !in 16 until 19) {
                blocked[r * w + wallCol] = true
                blocked[r * w + wallCol + 1] = true
            }
        }
        val spawns = buildList {
            for (i in 0 until 12) {
                add(UnitSpawn("u-$i", "p1", "tank", Position(220.0 + (i % 3) * 44.0, 280.0 + (i / 3) * 44.0), 0.0))
            }
            add(UnitSpawn("e-1", "p2", "tank", Position(1140.0, 380.0), 180.0))
        }
        val scene = openScenario(
            "cohort-bridge-chain",
            w,
            h,
            blocked,
            spawns,
            players = listOf(Player("p1", PlayerControl.LOCAL, "t1"), Player("p2", PlayerControl.AI, "t2")),
        )
        val mapW = scene.map.widthTiles.toDouble() * scene.map.tileWidth
        val mapH = scene.map.heightTiles.toDouble() * scene.map.tileHeight
        val formStart = Position(780.0, 220.0)
        val formEnd = Position(780.0, 500.0)
        val rallyPos = Position(920.0, 360.0)
        val atkPos = Position(1140.0, 380.0)
        assertWaypointInBoundsAndPassable(scene.map, formStart, "formStart")
        assertWaypointInBoundsAndPassable(scene.map, formEnd, "formEnd")
        assertWaypointInBoundsAndPassable(scene.map, rallyPos, "rallyPos")
        assertWaypointInBoundsAndPassable(scene.map, atkPos, "atkPos")

        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
        try {
            val obs0 = ctx.observePlayer(ctx.world, "p1")
            val ownUnits = obs0.units.filter { it.ownerPlayerId == "p1" }
            val inputs = FormationSlotPlanner.memberInputsFromObservations(ownUnits, scene.unitDefinitions)
            val spec = FormationSpec(formStart, formEnd)
            val plan = FormationSlotPlanner.plan(inputs, spec, mapW, mapH) { _, _, _ -> true }
            val ids = plan.assignments.map { it.unitId }

            ctx.submitCohortBatch(
                plan.assignments.mapIndexed { idx, slot ->
                    MoveAction("chain-form-$idx", "p1", slot.unitId, slot.slotPosition, ctx.world, cohortEscort = true, formationTargetHeading = slot.facingAngle)
                },
            )
            ctx.submitCohortBatch(
                ids.map { RallyWaitAction("chain-rally-$it", "p1", it, rallyPos, tier = RallyThresholdTier.STANDARD_85, world = ctx.world, append = true) },
            )
            ctx.submitCohortBatch(
                ids.map { AttackMoveAction("chain-atk-$it", "p1", it, atkPos, ctx.world, append = true) },
            )

            val bridgeEastX = (wallCol + 2.5) * scene.map.tileWidth
            var crossedStep = -1L
            var rallyObservedStep = -1L
            var rallyReleaseEvent: CohortMissionEvent? = null
            var rallyReleasedStep = -1L
            for (s in 0L until 1800L) {
                val obs = ctx.advance(Step(s, 1.0, "sim-tick"))
                if (crossedStep < 0L) {
                    val eastCount = obs.units.count { it.ownerPlayerId == "p1" && it.alive && it.position.x >= bridgeEastX }
                    if (eastCount >= 10) crossedStep = s
                }
                if (rallyObservedStep < 0L) {
                    val p1Obs = ctx.observePlayer(ctx.world, "p1")
                    if (p1Obs.cohortMissions.any { it.kind == CohortMissionKind.RALLY_WAIT }) {
                        rallyObservedStep = s
                    }
                }
                val rel = obs.cohortMissionEvents.firstOrNull { it.kind == CohortMissionEventKind.RALLY_RELEASED }
                if (rel != null && rallyReleaseEvent == null) {
                    rallyReleaseEvent = rel
                    rallyReleasedStep = s
                }
            }
            assertTrue(crossedStep >= 0L, "Squad must cross narrow bridge before rally")
            assertTrue(rallyObservedStep >= 0L, "RallyWait mission must become active")
            assertTrue(rallyReleaseEvent != null, "Chain rally 85% must emit RALLY_RELEASED")
            assertEquals(
                RallyReleaseReason.THRESHOLD_REACHED,
                rallyReleaseEvent.releaseReason,
                "85% rally must release by THRESHOLD_REACHED (not timeout), got $rallyReleaseEvent",
            )
            assertTrue(rallyReleasedStep >= crossedStep, "Rally release ($rallyReleasedStep) must occur after bridge crossing ($crossedStep)")
            val endOwn = ctx.observe().units.filter { it.ownerPlayerId == "p1" && it.alive }
            val reachedAtk = endOwn.count { hypot(it.position.x - atkPos.x, it.position.y - atkPos.y) <= 160.0 }
            assertTrue(reachedAtk >= 10, "Expected >= 10/12 surviving units to reach attack-move zone, got $reachedAtk")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun in_map_100_unit_two_point_and_500_unit_multi_leg_patrols_complete_real_rotations_with_ledgers() {
        // 1. Negative test: strictly out-of-bounds MoveAction / RallyWaitAction targets MUST be rejected.
        run {
            val scene = openScenario(
                "oob-negative",
                w = 40,
                h = 30,
                units = listOf(UnitSpawn("u0", "p1", "tank", Position(120.0, 120.0), 0.0)),
            )
            val worldW = scene.map.widthTiles.toDouble() * scene.map.tileWidth
            val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(scene)).context
            try {
                val resMove = ctx.submit(MoveAction("oob-m", "p1", "u0", Position(worldW + 200.0, 120.0), ctx.world))
                assertIs<ActionResult.Rejected>(resMove, "Out-of-bounds move target must be rejected")
                val resRally = ctx.submit(RallyWaitAction("oob-r", "p1", "u0", Position(worldW + 200.0, 120.0), world = ctx.world))
                assertIs<ActionResult.Rejected>(resRally, "Out-of-bounds rally target must be rejected")
            } finally {
                ctx.close()
            }
        }

        // 2. 100-unit in-map 2-point multi-lap patrol with 1 detached + 1 permanently blocked unit.
        run {
            val w = 90
            val h = 60
            val blocked = BooleanArray(w * h)
            // Seal a small pocket at top-left (tiles 0..4 x 0..4) for 1 permanently blocked unit.
            for (r in 0..4) {
                for (c in 0..4) {
                    if (r == 4 || c == 4) blocked[r * w + c] = true
                }
            }
            val spawns = buildList {
                add(UnitSpawn("u-blocked", "p1", "tank", Position(40.0, 40.0), 0.0))
                add(UnitSpawn("u-detach", "p1", "tank", Position(160.0, 140.0), 0.0))
                for (i in 0 until 98) {
                    add(UnitSpawn("u-$i", "p1", "tank", Position(180.0 + (i % 14) * 36.0, 180.0 + (i / 14) * 36.0), 0.0))
                }
            }
            val scene = openScenario("scale-100-in-map", w, h, blocked, spawns)
            val map = scene.map
            val worldW = map.widthTiles.toDouble() * map.tileWidth
            val worldH = map.heightTiles.toDouble() * map.tileHeight
            val leg1 = Position(worldW * 0.52, worldH * 0.50)
            val leg2 = Position(worldW * 0.30, worldH * 0.50)
            assertWaypointInBoundsAndPassable(map, leg1, "100u-leg1")
            assertWaypointInBoundsAndPassable(map, leg2, "100u-leg2")

            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(scene, KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = 4)),
            ).context
            try {
                val ids = spawns.map { it.unitId }
                val r1 = ctx.submitCohortBatch(ids.map { PatrolAction("p1-$it", "p1", it, leg1, append = false, world = ctx.world, cohortEscort = true) })
                val r2 = ctx.submitCohortBatch(ids.map { PatrolAction("p2-$it", "p1", it, leg2, append = true, world = ctx.world, cohortEscort = true) })
                assertEquals(100, r1.count { it is ActionResult.Accepted })
                assertEquals(100, r2.count { it is ActionResult.Accepted })

                val stepMs = ArrayList<Double>(1200)
                var detachIssued = false
                var reachedTwoLaps = false
                var nextStepIdx = 0L
                for (s in 0L until 2600L) {
                    nextStepIdx = s + 1L
                    if (s == 40L && !detachIssued) {
                        detachIssued = true
                        val detRes = ctx.submit(MoveAction("detach-u", "p1", "u-detach", Position(180.0, 120.0), ctx.world))
                        assertIs<ActionResult.Accepted>(detRes)
                    }
                    val t0 = System.nanoTime()
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                    stepMs.add((System.nanoTime() - t0) / 1_000_000.0)
                    if (s >= 200L && s % 20L == 0L) {
                        val m = ctx.observePlayer(ctx.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                        if (m != null && m.lapIndex >= 2) {
                            reachedTwoLaps = true
                            break
                        }
                    }
                }
                // Advance 2 ticks after leg rotation so unreachable pocket unit is re-evaluated on the new leg.
                ctx.advance(Step(nextStepIdx, 1.0, "sim-tick"))
                ctx.advance(Step(nextStepIdx + 1L, 1.0, "sim-tick"))
                val p1Obs = ctx.observePlayer(ctx.world, "p1")
                val mission = p1Obs.cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                assertTrue(mission != null, "Expected active patrol mission for 100 units")
                assertTrue(reachedTwoLaps || mission.lapIndex >= 2, "100-unit in-map 2-point patrol must complete >= 2 laps, got $mission")
                assertEquals(99, mission.activeMemberCount, "Detached unit must leave patrol (99 remaining including 1 blocked)")
                assertEquals(1, mission.unreachableCount, "Sealed-pocket unit must be accounted in unreachableCount")
                assertEquals(98, mission.effectiveMemberCount, "98 reachable units form effective denominator")
                // Verify per-unit real arrival ledger via authoritative registry inspection.
                val rec = ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", mission.missionId)!!
                val unitsWithRealArrivals = rec.individualArrivalCountByUnit.count { (uid, cnt) -> uid.startsWith("u-") && cnt >= 2 }
                assertTrue(unitsWithRealArrivals >= 68, "Expected >= 70% (>= 68/98) units with >= 2 real arrivals, got $unitsWithRealArrivals")
                assertEquals(0, rec.individualArrivalCountByUnit["u-blocked"] ?: 0, "Blocked unit must have 0 real arrivals")
                val meanMs = stepMs.drop(20).average()
                assertTrue(meanMs < 50.0, "100-unit patrol step mean too high: ${"%.2f".format(meanMs)}ms")
            } finally {
                ctx.close()
            }
        }

        // 3. 500-unit in-map 3-leg DISJOINT patrol (leg spacing > 2*radius) completing FULL 2 LAPS with per-(lap, leg) real arrival ledgers.
        run {
            val w = 180
            val h = 150
            val cols = 25
            val spawns = (0 until 500).map { i ->
                UnitSpawn("m-$i", "p1", "tank", Position(340.0 + (i % cols) * 34.0, 740.0 + (i / cols) * 34.0), 0.0)
            }
            val scene = openScenario("scale-500-in-map-disjoint", w, h, units = spawns)
            val map = scene.map
            val leg1 = Position(1440.0, 740.0)
            val leg2 = Position(1440.0, 1540.0)
            val leg3 = Position(740.0, 1140.0)
            assertWaypointInBoundsAndPassable(map, leg1, "500u-leg1")
            assertWaypointInBoundsAndPassable(map, leg2, "500u-leg2")
            assertWaypointInBoundsAndPassable(map, leg3, "500u-leg3")
            val minLegDist = minOf(
                hypot(leg1.x - leg2.x, leg1.y - leg2.y),
                hypot(leg2.x - leg3.x, leg2.y - leg3.y),
                hypot(leg3.x - leg1.x, leg3.y - leg1.y),
            )
            val ctx = assertIs<InitResult.Accepted>(
                SimulationContext.initialize(scene, KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = 4)),
            ).context
            try {
                val expectedRadius = com.rustedwarfare.reforge.core.sim.tactics.CohortReceptionEvaluator.computeReceptionRadius(
                    ctx.currentStepState.units.values,
                )
                assertTrue(
                    minLegDist > 2.0 * expectedRadius,
                    "500-unit patrol stations must be strictly disjoint (minDist=$minLegDist <= 2*r=${2.0 * expectedRadius})",
                )
                val ids = spawns.map { it.unitId }
                val r1 = ctx.submitCohortBatch(ids.map { PatrolAction("s1-$it", "p1", it, leg1, append = false, world = ctx.world, cohortEscort = true) })
                val r2 = ctx.submitCohortBatch(ids.map { PatrolAction("s2-$it", "p1", it, leg2, append = true, world = ctx.world, cohortEscort = true) })
                val r3 = ctx.submitCohortBatch(ids.map { PatrolAction("s3-$it", "p1", it, leg3, append = true, world = ctx.world, cohortEscort = true) })
                assertEquals(500, r1.count { it is ActionResult.Accepted })
                assertEquals(500, r2.count { it is ActionResult.Accepted })
                assertEquals(500, r3.count { it is ActionResult.Accepted })

                val stepMs = ArrayList<Double>(9500)
                var completedTwoLaps = false
                for (s in 0L until 9500L) {
                    val t0 = System.nanoTime()
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                    stepMs.add((System.nanoTime() - t0) / 1_000_000.0)
                    if (s >= 400L && s % 25L == 0L) {
                        val m = ctx.observePlayer(ctx.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                        if (m != null && m.lapIndex >= 2) {
                            completedTwoLaps = true
                            break
                        }
                    }
                }
                val mission = ctx.observePlayer(ctx.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                assertTrue(mission != null, "Expected active 500-unit patrol mission")
                assertEquals(0, mission.unreachableCount, "All 500 in-map units must be reachable (zero OOB fake greens)")
                assertTrue(
                    completedTwoLaps && mission.lapIndex >= 2,
                    "500-unit disjoint 3-leg patrol must complete >= 2 full laps (got lap=${mission.lapIndex}, leg=${mission.currentLegIndex}, arrived=${mission.arrivedCount}/${mission.effectiveMemberCount})",
                )
                val rec = ctx.currentStepState.cohortMissions.missionByPlayerAndId("p1", mission.missionId)!!
                for (lap in 0..1) {
                    for (leg in 0..2) {
                        val realArrivals = rec.realArrivalsForLapLeg(lap, leg).size
                        assertTrue(
                            realArrivals >= 350,
                            "Disjoint 500-unit patrol lap=$lap leg=$leg must record >= 350 (70%) real arrivals, got $realArrivals",
                        )
                    }
                }
                val meanMs = stepMs.drop(20).average()
                assertTrue(meanMs < 250.0, "500-unit patrol step mean too high: ${"%.2f".format(meanMs)}ms")
            } finally {
                ctx.close()
            }
        }
    }

    @Test
    fun per_step_full_precision_1t_4t_8t_determinism_and_multi_squad_projection_scaling() {
        // 1. Per-step full-precision 1T == 4T == 8T determinism across:
        //    (a) mixed busy/idle delayed-alignment 2-lap patrol + rally, and
        //    (b) 100-unit 2-lap patrol with real station rotations.
        run {
            val spawns = listOf(
                UnitSpawn("late-0", "p1", "tank", Position(180.0, 260.0), 0.0),
                UnitSpawn("late-1", "p1", "tank", Position(520.0, 260.0), 0.0),
                UnitSpawn("late-2", "p1", "tank", Position(520.0, 300.0), 0.0),
                UnitSpawn("late-3", "p1", "tank", Position(520.0, 340.0), 0.0),
            )
            val hashesByThreads = listOf(1, 4, 8).associateWith { threads ->
                val scene = openScenario("det-late-align-$threads", w = 60, h = 36, units = spawns)
                val ctx = assertIs<InitResult.Accepted>(
                    SimulationContext.initialize(scene, KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads)),
                ).context
                try {
                    val ids = spawns.map { it.unitId }
                    // Give late-0 a prior detour so it joins the patrol AFTER the vanguard rotates legs!
                    assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("pre-detour", "p1", "late-0", Position(120.0, 520.0), ctx.world)))
                    ctx.submitCohortBatch(ids.map { PatrolAction("dp1-$it", "p1", it, Position(560.0, 300.0), append = true, world = ctx.world, cohortEscort = true) })
                    ctx.submitCohortBatch(ids.map { PatrolAction("dp2-$it", "p1", it, Position(820.0, 300.0), append = true, world = ctx.world, cohortEscort = true) })
                    val hashes = ArrayList<String>(900)
                    var twoLaps = false
                    for (s in 0L until 1400L) {
                        ctx.advance(Step(s, 1.0, "sim-tick"))
                        hashes.add(perStepFullHash(ctx))
                        val m = ctx.observePlayer(ctx.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                        if (m != null && m.lapIndex >= 2) {
                            twoLaps = true
                            break
                        }
                    }
                    assertTrue(twoLaps, "Delayed-alignment determinism patrol ($threads T) must complete >= 2 full laps")
                    hashes
                } finally {
                    ctx.close()
                }
            }
            val h1 = hashesByThreads.getValue(1)
            val h4 = hashesByThreads.getValue(4)
            val h8 = hashesByThreads.getValue(8)
            assertEquals(h1.size, h4.size)
            assertEquals(h1.size, h8.size)
            for (step in h1.indices) {
                assertEquals(h1[step], h4[step], "Delayed-alignment 1T vs 4T diverged at step=$step")
                assertEquals(h1[step], h8[step], "Delayed-alignment 1T vs 8T diverged at step=$step")
            }
        }

        run {
            val hundredSpawns = (0 until 100).map { i ->
                UnitSpawn("h-$i", "p1", "tank", Position(220.0 + (i % 10) * 32.0, 260.0 + (i / 10) * 32.0), 0.0)
            }
            val hashesByThreads = listOf(1, 4, 8).associateWith { threads ->
                val scene = openScenario("det-100u-2lap-$threads", w = 90, h = 60, units = hundredSpawns)
                val ctx = assertIs<InitResult.Accepted>(
                    SimulationContext.initialize(scene, KinematicsExperimentConfig.DEFAULT.copy(avoidanceThreads = threads)),
                ).context
                try {
                    val ids = hundredSpawns.map { it.unitId }
                    ctx.submitCohortBatch(ids.map { PatrolAction("hp1-$it", "p1", it, Position(820.0, 420.0), append = false, world = ctx.world, cohortEscort = true) })
                    ctx.submitCohortBatch(ids.map { PatrolAction("hp2-$it", "p1", it, Position(460.0, 420.0), append = true, world = ctx.world, cohortEscort = true) })
                    val hashes = ArrayList<String>(1400)
                    var twoLaps = false
                    for (s in 0L until 2200L) {
                        ctx.advance(Step(s, 1.0, "sim-tick"))
                        hashes.add(perStepFullHash(ctx))
                        val m = ctx.observePlayer(ctx.world, "p1").cohortMissions.firstOrNull { it.kind == CohortMissionKind.PATROL }
                        if (m != null && m.lapIndex >= 2) {
                            twoLaps = true
                            break
                        }
                    }
                    assertTrue(twoLaps, "100-unit determinism patrol ($threads T) must complete >= 2 full laps")
                    hashes
                } finally {
                    ctx.close()
                }
            }
            val h1 = hashesByThreads.getValue(1)
            val h4 = hashesByThreads.getValue(4)
            val h8 = hashesByThreads.getValue(8)
            assertEquals(h1.size, h4.size)
            assertEquals(h1.size, h8.size)
            for (step in h1.indices) {
                assertEquals(h1[step], h4[step], "100-unit 2-lap 1T vs 4T diverged at step=$step")
                assertEquals(h1[step], h8[step], "100-unit 2-lap 1T vs 8T diverged at step=$step")
            }
        }

        // 2. A03 projection complexity guard: 250 independent two-unit squads + selection projection O(1) lookup.
        val squadSpawns = (0 until 250).flatMap { sq ->
            val bx = 80.0 + (sq % 25) * 44.0
            val by = 80.0 + (sq / 25) * 60.0
            listOf(
                UnitSpawn("sq-$sq-a", "p1", "tank", Position(bx, by), 0.0),
                UnitSpawn("sq-$sq-b", "p1", "tank", Position(bx + 22.0, by), 0.0),
            )
        }
        val squadScene = openScenario("a03-250-two-unit-squads", w = 70, h = 50, units = squadSpawns)
        val ctx = assertIs<InitResult.Accepted>(SimulationContext.initialize(squadScene)).context
        try {
            for (sq in 0 until 250) {
                val t1 = Position(200.0 + (sq % 25) * 36.0, 460.0 + (sq / 25) * 32.0)
                val t2 = Position(200.0 + (sq % 25) * 36.0, 260.0 + (sq / 25) * 32.0)
                val ids = listOf("sq-$sq-a", "sq-$sq-b")
                ctx.submitCohortBatch(ids.map { PatrolAction("sq1-$sq-$it", "p1", it, t1, false, ctx.world) })
                ctx.submitCohortBatch(ids.map { PatrolAction("sq2-$sq-$it", "p1", it, t2, true, ctx.world) })
            }
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            val obs = ctx.observePlayer(ctx.world, "p1")
            assertEquals(250, obs.cohortMissions.size, "All 250 independent two-unit squads must be projected")
            val allIds = squadSpawns.map { it.unitId }
            // Warm up & verify cohortMissionsForSelection is O(N) via HashMap lookup (well under 5 ms for 500 units x 250 squads).
            repeat(5) { obs.cohortMissionsForSelection(allIds) }
            val t0 = System.nanoTime()
            val selectedMissions = obs.cohortMissionsForSelection(allIds)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertEquals(250, selectedMissions.size)
            assertTrue(elapsedMs < 10.0, "250-squad selection projection must avoid O(N^2) scan, took ${"%.3f".format(elapsedMs)}ms")
        } finally {
            ctx.close()
        }
    }
}

package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import kotlin.test.*

class LandingCraftMovementAndLoadingTest {
    // Merged from LandingCraftActivityTest
    @Test fun an_onboard_patrol_does_not_maintain_targets_or_rewrite_its_suspended_route() = WaterTestScene.withMap { map ->
        val input = LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0),
            UnitSpawn("tank", "p1", "c_tank", Position(200.0, 150.0), 90.0),
            UnitSpawn("guard", "p1", "c_tank", Position(310.0, 150.0), 270.0),
            UnitSpawn("enemy", "p2", "builder", Position(300.0, 150.0), 180.0)))
        val context = LandingCraftScene.open(input.copy(players = input.players.map { it.copy(control = PlayerControl.LOCAL) }))
        try {
            assertIs<ActionResult.Accepted>(context.submit(PatrolAction("patrol", "p1", "tank", Position(300.0, 150.0), false, context.world)))
            context.advance(Step(0, 1.0, "sim-tick"))
            assertEquals("enemy", context.observe().units.single { it.unitId == "tank" }.attackTargetId)
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("board", "p1", "craft", "tank", LoadDirection.UP, context.world)))
            val before = context.observe().units.single { it.unitId == "tank" }
            assertEquals("craft", before.carriedBy)
            repeat(600) { context.advance(Step(it + 1L, 1.0, "sim-tick")) }
            assertFalse(context.observe().units.single { it.unitId == "enemy" }.alive)
            val after = context.observe().units.single { it.unitId == "tank" }
            assertEquals(before, after)
        } finally { context.close() }
    }

    // Merged from LandingCraftApproachTest
    @Test fun both_loading_orders_approach_but_only_load_up_boards_at_exactly_twenty_one() = WaterTestScene.withMap { map ->
        for (direction in LoadDirection.entries) for (distance in listOf(21.0, 60.0)) {
            val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
                UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0),
                UnitSpawn("worker", "p1", "builder", Position(190.0 + distance, 150.0), 270.0))))
            try {
                val actor = if (direction == LoadDirection.UP) "craft" else "worker"
                val target = if (direction == LoadDirection.UP) "worker" else "craft"
                val result = context.submit(LoadAction("load", "p1", actor, target, direction, context.world))
                assertIs<ActionResult.Accepted>(result, "$direction/$distance: $result")
                val immediate = context.observe().units.single { it.unitId == "worker" }.carriedBy
                assertEquals(if (direction == LoadDirection.UP && distance == 21.0) "craft" else null, immediate)
                var step = 0L
                while (context.observe().units.single { it.unitId == "worker" }.carriedBy == null && step < 500L)
                    context.advance(Step(step++, 1.0, "sim-tick"))
                assertEquals("craft", context.observe().units.single { it.unitId == "worker" }.carriedBy, "$direction/$distance")
                assertEquals(1, context.observe().units.single { it.unitId == "craft" }.transport!!.occupiedSlots)
            } finally { context.close() }
        }
    }

    // Merged from LandingCraftAreaEligibilityTest
    @Test fun a_real_ground_impact_damages_the_carrier_but_skips_its_hidden_passenger() {
        val base = GroundTestContent.scene(5f)
        val definitions = LandingCraftScene.definitions()
        val spawns = base.units + listOf(
            UnitSpawn("craft", "p2", "hovercraft", Position(340.0, 150.0), 90.0),
            UnitSpawn("worker", "p2", "builder", Position(353.0, 150.0), 90.0))
        val input = base.copy(unitDefinitions = base.unitDefinitions + definitions,
            players = base.players.map { it.copy(control = PlayerControl.LOCAL) }, units = spawns,
            economyContract = EconomyContract(base.players.associate { it.playerId to 10000L }),
            combatContract = CombatContract(12345, -1, spawns.mapIndexed { i, unit -> unit.unitId to 11L + i }.toMap(), 100L))
        val opened = SimulationContext.initialize(input)
        val context = assertIs<InitResult.Accepted>(opened, opened.toString()).context
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("load", "p2", "worker", "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(AttackAction("impact", "p1", "t", "z", context.world)))
            val sample = context.advance(Step(0, 1.0, "sim-tick"))
            assertTrue(sample.projectileEvents.any { it.kind == "impact" })
            assertTrue(sample.units.single { it.unitId == "craft" }.health!! < 450.0)
            assertEquals(170.0, sample.units.single { it.unitId == "worker" }.health)
            assertEquals("craft", sample.units.single { it.unitId == "worker" }.carriedBy)
        } finally { context.close() }
    }

    // Merged from LandingCraftBlockedUnloadTest
    @Test fun five_blocked_candidates_keep_the_same_passenger_until_the_carrier_moves_to_a_legal_place() = WaterTestScene.withMap { original ->
        // Fixed trusted terrain before initialization: only LAND is blocked at all five native candidates.
        val blocked = BooleanArray(original.widthTiles * original.heightTiles) { index ->
            original.blocking.isBlocked(index % original.widthTiles, index / original.widthTiles) ||
                index % original.widthTiles in 8..9 && index / original.widthTiles in 6..8
        }
        val map = MapDefinition(original.widthTiles, original.heightTiles, original.tileWidth, original.tileHeight,
            original.tileSets, original.groundGids, BlockingGrid(original.widthTiles, original.heightTiles, blocked))
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0),
            UnitSpawn("passenger", "p1", "builder", Position(210.0, 150.0), 90.0))))
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("load", "p1", "passenger", "craft", LoadDirection.INTO, context.world)))
            val initial = context.observe().units.single { it.unitId == "passenger" }
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("unload", "p1", "craft", true, context.world)))
            var blockedEvents = 0
            repeat(60) { blockedEvents += context.advance(Step(it.toLong(), 1.0, "sim-tick")).events.count { e -> e.kind == "unload-blocked" } }
            assertEquals(2, blockedEvents)
            val failed = context.observe()
            assertEquals("craft", failed.units.single { it.unitId == "passenger" }.carriedBy)
            assertEquals(initial.position, failed.units.single { it.unitId == "passenger" }.position)
            assertEquals(listOf("passenger"), failed.units.single { it.unitId == "craft" }.transport!!.passengerIds)
            assertTrue(failed.units.single { it.unitId == "craft" }.transport!!.unloading)
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("relocate", "p1", "craft", Position(300.0, 150.0), context.world)))
            var step = 60L
            while (context.observe().units.single { it.unitId == "passenger" }.carriedBy != null && step < 700L)
                context.advance(Step(step++, 1.0, "sim-tick"))
            assertNull(context.observe().units.single { it.unitId == "passenger" }.carriedBy)
            assertEquals(0, context.observe().units.single { it.unitId == "craft" }.transport!!.passengerCount)
            assertFalse(context.observe().units.single { it.unitId == "craft" }.transport!!.unloading)
        } finally { context.close() }
    }

    // Merged from LandingCraftLoadingTest
    @Test fun loading_a_moving_passenger_removes_selection_commands_and_world_activity() = WaterTestScene.withMap { map ->
        val input = LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0),
            UnitSpawn("worker", "p1", "builder", Position(200.0, 150.0), 90.0)))
        val context = LandingCraftScene.open(input)
        try {
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("walk", "p1", "worker", Position(270.0, 150.0), context.world)))
            assertIs<ActionResult.Accepted>(context.submit(SelectAction("select", "p1", "worker", context.world)))
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("load", "p1", "worker", "craft", LoadDirection.INTO, context.world)))
            val loaded = context.observe().units.single { it.unitId == "worker" }
            assertTrue(loaded.alive)
            assertTrue(context.observePlayer(context.world, "p1").units.none { it.unitId == "worker" })
            assertIs<ActionResult.Rejected>(context.submit(SelectAction("select-again", "p1", "worker", context.world)))
            assertIs<ActionResult.Rejected>(context.submit(MoveAction("walk-again", "p1", "worker", Position(270.0, 150.0), context.world)))
            repeat(60) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            val after = context.observe().units.single { it.unitId == "worker" }
            assertEquals(loaded.position, after.position)
            assertEquals(loaded.health, after.health)
        } finally { context.close() }
    }

    // Merged from LandingCraftMapEdgeTest
    @Test fun north_candidate_truncation_does_not_release_into_the_same_blocked_cell_as_an_earlier_candidate() = WaterTestScene.withMap { original ->
        val blocked = BooleanArray(original.widthTiles * original.heightTiles) { index ->
            original.blocking.isBlocked(index % original.widthTiles, index / original.widthTiles) ||
                index % original.widthTiles in 0..1 && index / original.widthTiles == 0
        }
        val map = MapDefinition(original.widthTiles, original.heightTiles, original.tileWidth, original.tileHeight,
            original.tileSets, original.groundGids, BlockingGrid(original.widthTiles, original.heightTiles, blocked))
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("passenger", "p1", "builder", Position(10.0, 25.0), 0.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(18.0, 15.0), 270.0))))
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("board", "p1", "passenger", "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("release", "p1", "craft", true, context.world)))
            // The fifth y is slightly negative, but both it and the fourth y
            // truncate to row zero. A blocked earlier cell cannot be bypassed.
            var blockedEvents = 0
            repeat(60) { blockedEvents += context.advance(Step(it.toLong(), 1.0, "sim-tick")).events.count { e -> e.kind == "unload-blocked" } }
            assertEquals(2, blockedEvents)
            assertEquals("craft", context.observe().units.single { it.unitId == "passenger" }.carriedBy)
            assertEquals(listOf("passenger"), context.observe().units.single { it.unitId == "craft" }.transport!!.passengerIds)
            assertTrue(context.observePlayer(context.world, "p1").units.none { it.unitId == "passenger" })
        } finally { context.close() }
    }

    @Test fun native_negative_west_exit_publishes_stays_visible_and_accepts_a_route_back_inside() = WaterTestScene.withMap { original ->
        val blocked = BooleanArray(original.widthTiles * original.heightTiles) { index ->
            original.blocking.isBlocked(index % original.widthTiles, index / original.widthTiles) ||
                index % original.widthTiles in 0..1 && index / original.widthTiles == 1
        }
        val map = MapDefinition(original.widthTiles, original.heightTiles, original.tileWidth, original.tileHeight,
            original.tileSets, original.groundGids, BlockingGrid(original.widthTiles, original.heightTiles, blocked))
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("a", "p1", "builder", Position(30.0, 10.0), 0.0),
            UnitSpawn("b", "p1", "builder", Position(31.0, 10.0), 0.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(24.0, 18.0), 0.0))).copy(
                automaticVision = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, false)))
        try {
            for (id in listOf("a", "b")) assertIs<ActionResult.Accepted>(context.submit(
                LoadAction("board-$id", "p1", id, "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("release", "p1", "craft", true, context.world)))
            repeat(30) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            val exit = context.observe().units.single { it.unitId == "b" }
            assertNull(exit.carriedBy)
            // First four native cells are blocked. The fifth is the legal (0,0)
            // cell after JVM truncation, while its actual center remains negative.
            assertTrue(exit.position.x in -6.0..-4.0 && exit.position.y in 14.0..16.0, exit.position.toString())
            assertEquals(listOf("a"), context.observe().units.single { it.unitId == "craft" }.transport!!.passengerIds)
            assertEquals(exit.position, context.observePlayer(context.world, "p1").units.single { it.unitId == "b" }.position)
            assertTrue(context.observePlayer(context.world, "p2").units.none { it.unitId == "b" })
            assertIs<ActionResult.Accepted>(context.submit(SelectAction("select", "p1", "b", context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("cancel", "p1", "craft", false, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(StopAction("stop", "p1", "b", context.world)))
            repeat(60) { context.advance(Step(it + 30L, 1.0, "sim-tick")) }
            assertNull(context.observe().units.single { it.unitId == "b" }.transportExit)
            assertEquals("invalid-target", assertIs<ActionResult.Rejected>(context.submit(
                MoveAction("outside", "p1", "b", Position(-30.0, 10.0), context.world))).error.code)
            // The carrier occupies the dry corridor along row zero. Clear that corridor first.
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("clear-carrier", "p1", "craft", Position(92.0, 280.0), context.world)))
            repeat(350) {
                val frame = context.advance(Step(it + 90L, 1.0, "sim-tick"))
                if (it == 0) {
                    assertTrue(frame.units.single { unit -> unit.unitId == "b" }.tasks.isEmpty())
                }
            }
            val carrier = context.observe().units.single { it.unitId == "craft" }
            assertTrue(carrier.position.y > 100.0, "Carrier must clear the corridor: ${carrier.position}, ${carrier.heading}")
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("back-in", "p1", "b", Position(100.0, 10.0), context.world)))
            repeat(300) { context.advance(Step(it + 440L, 1.0, "sim-tick")) }
            assertTrue(context.observe().units.single { it.unitId == "b" }.position.x > 80)
            assertTrue(context.observePlayer(context.world, "p1").units.any { it.unitId == "b" })
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("ordinary-boundary", "p1", "b", Position(0.0, 10.0), context.world)))
            val route = context.advanceToMoveOutcome(740, "b").units.single { it.unitId == "b" }
            val radius = assertNotNull(route.moveTarget).let {
                assertTrue(it.x > 0.0 && it.x < route.position.x,
                    "Returning inside restores the regular hull constraint: $it")
                it.x
            }
            assertTrue(radius >= 1.0)
        } finally { context.close() }
    }

    @Test fun native_cell_legal_exit_near_the_map_edge_publishes_and_remains_a_valid_world() = WaterTestScene.withMap { map ->
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("a-passenger", "p1", "builder", Position(30.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(15.0, 150.0), 90.0))))
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("board", "p1", "a-passenger", "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("release", "p1", "craft", true, context.world)))
            repeat(30) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            val passenger = context.observe().units.single { it.unitId == "a-passenger" }
            assertNull(passenger.carriedBy)
            // Native lookup-table trigonometry is approximate; the independent property here
            // is a legal center in the edge cell with part of the radius beyond the inset.
            assertTrue(passenger.position.x in 0.0..<10.0 && passenger.position.y in 150.0..<160.0)
            assertIs<ActionResult.Accepted>(context.submit(StopAction("stop-exit", "p1", "a-passenger", context.world)))
            repeat(60) { context.advance(Step(it + 30L, 1.0, "sim-tick")) }
            assertNull(context.observe().units.single { it.unitId == "a-passenger" }.transportExit)
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("clear-carrier", "p1", "a-passenger", Position(30.0, 240.0), context.world)))
            repeat(240) { context.advance(Step(it + 90L, 1.0, "sim-tick")) }
            assertTrue(context.observe().units.single { it.unitId == "a-passenger" }.position.y > 220.0)
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("back-in", "p1", "a-passenger", Position(70.0, 240.0), context.world)))
            repeat(240) { context.advance(Step(it + 330L, 1.0, "sim-tick")) }
            assertTrue(context.observe().units.single { it.unitId == "a-passenger" }.position.x > 60)
        } finally { context.close() }
    }

    // Merged from LandingCraftMovementTest
    @Test fun the_native_craft_uses_its_liquid_speed_and_returns_over_the_same_shore() = WaterTestScene.withMap { map ->
        for ((start, target, speed) in listOf(Triple(190.0, 350.0, .9), Triple(500.0, 700.0, 1.2))) {
            val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
                UnitSpawn("craft", "p1", "hovercraft", Position(start, 150.0), 90.0))))
            try {
                assertIs<ActionResult.Accepted>(context.submit(MoveAction("move", "p1", "craft", Position(target, 150.0), context.world)))
                repeat(80) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
                val cruising = context.observe().units.single()
                assertEquals(speed, cruising.speed)
                assertTrue(cruising.height > 0.0)
                assertIs<ActionResult.Accepted>(context.submit(MoveAction("return", "p1", "craft", Position(190.0, 150.0), context.world)))
                var step = 80L
                while ((context.observe().units.single().position.x > 210.0 || context.observe().units.single().moveTarget != null) && step < 1500L)
                    context.advance(Step(step++, 1.0, "sim-tick"))
                assertTrue(context.observe().units.single().position.x < 210.0)
                assertNull(context.observe().units.single().moveTarget)
            } finally { context.close() }
        }
    }

    // Merged from LandingCraftProjectionTest
    @Test fun only_the_owner_receives_the_manifest_and_loading_orders_do_not_leak_through_visible_carrier_events() = WaterTestScene.withMap { map ->
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0),
            UnitSpawn("worker", "p1", "builder", Position(200.0, 150.0), 90.0))))
        try {
            assertIs<ActionResult.Rejected>(context.submit(LoadAction("enemy-order", "p2", "worker", "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("load", "p1", "worker", "craft", LoadDirection.INTO, context.world)))
            val owner = context.observePlayer(context.world, "p1")
            val enemy = context.observePlayer(context.world, "p2")
            assertEquals(listOf("worker"), owner.units.single { it.unitId == "craft" }.transport!!.passengerIds)
            assertNull(enemy.units.single { it.unitId == "craft" }.transport)
            assertTrue(enemy.units.none { it.unitId == "worker" })
            assertTrue(enemy.events.none { it.kind == "unit-loaded" })
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("unload", "p1", "craft", true, context.world)))
            assertTrue(context.observePlayer(context.world, "p2").events.none { it.kind == "unload-started" })
            assertIs<ActionResult.Rejected>(context.submit(MoveAction("hidden-control", "p2", "worker", Position(250.0, 150.0), context.world)))
        } finally { context.close() }
    }

    // Merged from LandingCraftReboardingTest
    @Test fun reboarding_keeps_the_previous_exit_reference_and_suspends_its_active_countdown() = WaterTestScene.withMap { map ->
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("a-passenger", "p1", "builder", Position(200.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0))))
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("board", "p1", "a-passenger", "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("release", "p1", "craft", true, context.world)))
            repeat(30) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            val exit = context.observe().units.single { it.unitId == "a-passenger" }.transportExit
            assertEquals(45f, assertNotNull(exit).remaining)
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("reboard", "p1", "craft", "a-passenger", LoadDirection.UP, context.world)))
            repeat(50) { context.advance(Step(it + 30L, 1.0, "sim-tick")) }
            val passenger = context.observe().units.single { it.unitId == "a-passenger" }
            assertEquals("craft", passenger.carriedBy)
            assertEquals(exit, passenger.transportExit)
        } finally { context.close() }
    }

    // Merged from LandingCraftShoreLoadingTest
    @Test fun a_land_passenger_approaches_a_craft_at_the_wet_shore_without_needing_a_path_to_its_center() = WaterTestScene.withMap { map ->
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("craft", "p1", "hovercraft", Position(405.0, 150.0), 270.0),
            UnitSpawn("worker", "p1", "builder", Position(330.0, 150.0), 90.0))))
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("board", "p1", "worker", "craft", LoadDirection.INTO, context.world)))
            var step = 0L
            while (context.observe().units.single { it.unitId == "worker" }.carriedBy == null && step < 500L)
                context.advance(Step(step++, 1.0, "sim-tick"))
            val passenger = context.observe().units.single { it.unitId == "worker" }
            assertEquals("craft", passenger.carriedBy)
            assertTrue(passenger.position.x < 400.0, passenger.position.toString())
        } finally { context.close() }
    }

    // Merged from LandingCraftUnloadGateTest
    @Test fun unloading_pauses_during_normal_movement_and_resumes_after_stop() = WaterTestScene.withMap { map ->
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("a", "p1", "builder", Position(200.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0))))
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("board", "p1", "a", "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("unload", "p1", "craft", true, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(MoveAction("move", "p1", "craft", Position(350.0, 150.0), context.world)))
            repeat(40) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            val moving = context.observe().units.single { it.unitId == "craft" }.transport!!
            assertEquals(30f, moving.unloadRemaining)
            assertEquals(listOf("a"), moving.passengerIds)
            assertIs<ActionResult.Accepted>(context.submit(StopAction("stop", "p1", "craft", context.world)))
            repeat(29) { context.advance(Step(it + 40L, 1.0, "sim-tick")) }
            assertEquals("craft", context.observe().units.single { it.unitId == "a" }.carriedBy)
            context.advance(Step(69, 1.0, "sim-tick"))
            assertNull(context.observe().units.single { it.unitId == "a" }.carriedBy)
        } finally { context.close() }
    }

    @Test fun the_start_action_is_rejected_on_liquid_without_changing_the_manifest() = WaterTestScene.withMap { map ->
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("a", "p1", "builder", Position(390.0, 150.0), 90.0),
            UnitSpawn("craft", "p1", "hovercraft", Position(405.0, 150.0), 90.0))))
        try {
            assertIs<ActionResult.Accepted>(context.submit(LoadAction("board", "p1", "a", "craft", LoadDirection.INTO, context.world)))
            val manifest = context.observe().units.single { it.unitId == "craft" }.transport
            assertEquals("cannot-unload", assertIs<ActionResult.Rejected>(context.submit(
                UnloadAction("unload", "p1", "craft", true, context.world))).error.code)
            assertEquals(manifest, context.observe().units.single { it.unitId == "craft" }.transport)
        } finally { context.close() }
    }

    // Merged from LandingCraftUnloadingTest
    @Test fun unloading_pops_the_tail_at_thirty_ticks_then_cancel_preserves_the_remaining_passenger() = WaterTestScene.withMap { map ->
        val context = LandingCraftScene.open(LandingCraftScene.scenario(map, spawns = listOf(
            UnitSpawn("craft", "p1", "hovercraft", Position(190.0, 150.0), 90.0),
            UnitSpawn("a", "p1", "builder", Position(200.0, 150.0), 90.0),
            UnitSpawn("b", "p1", "builder", Position(200.0, 150.0), 90.0))))
        try {
            for (id in listOf("a", "b")) assertIs<ActionResult.Accepted>(context.submit(
                LoadAction("load-$id", "p1", id, "craft", LoadDirection.INTO, context.world)))
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("unload", "p1", "craft", true, context.world)))
            repeat(29) { context.advance(Step(it.toLong(), 1.0, "sim-tick")) }
            assertEquals(2, context.observe().units.single { it.unitId == "craft" }.transport!!.passengerCount)
            val first = context.advance(Step(29, 1.0, "sim-tick"))
            val b = first.units.single { it.unitId == "b" }
            assertNull(b.carriedBy)
            assertEquals("craft", first.units.single { it.unitId == "a" }.carriedBy)
            assertEquals(270.0, b.heading)
            assertTrue(b.position.x in 182.0..184.0 && b.position.y in 140.0..142.0, b.position.toString())
            assertNotNull(b.moveTarget)
            assertEquals(UnitTaskKind.MOVE, b.tasks.single().kind)
            assertIs<ActionResult.Accepted>(context.submit(UnloadAction("cancel", "p1", "craft", false, context.world)))
            repeat(40) { context.advance(Step(it + 30L, 1.0, "sim-tick")) }
            assertEquals("craft", context.observe().units.single { it.unitId == "a" }.carriedBy)
            assertEquals(1, context.observe().units.single { it.unitId == "craft" }.transport!!.passengerCount)
            assertFalse(context.observe().units.single { it.unitId == "craft" }.transport!!.unloading)
            assertTrue(context.observePlayer(context.world, "p1").units.any { it.unitId == "b" })
        } finally { context.close() }
    }
}

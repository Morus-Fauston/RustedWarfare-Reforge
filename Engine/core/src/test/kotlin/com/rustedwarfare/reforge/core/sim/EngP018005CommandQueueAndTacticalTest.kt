package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import kotlin.test.*

class EngP018005CommandQueueAndTacticalTest {

    private fun openChecked(scene: Scenario): SimulationContext =
        when (val res = SimulationContext.initialize(scene)) {
            is InitResult.Accepted -> res.context
            is InitResult.Rejected -> fail("Scenario initialization rejected: ${res.error.code} - ${res.error.message}")
        }

    private fun loadPhaseSevenPack(): Pair<Map<String, UnitDefinition>, MaintenanceContract> {
        val root = ReadOnlyTestContentPacks.publicFixturesRoot().resolve("phase-seven-sandbox/json/package")
        val pack = ReadOnlyTestContentPacks.loadStaticPack(root)
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val maintenancePrices = mapOf(
            "commandCenter" to 3000L,
            "landFactory" to 700L,
            "laserDefence" to 1200L,
            "c_turret_t1" to 500L,
            "c_turret_t2_gun" to 1500L,
            "c_turret_t1_artillery" to 2100L,
            "extractorT1" to 700L,
            "extractorT2" to 2100L,
            "extractorT3" to 6100L,
            "fabricatorT1" to 2200L,
            "fabricatorT2" to 6600L,
            "fabricatorT3" to 14100L,
            "repairbay" to 1500L,
            "seaFactory" to 1000L,
            "seaFactoryT2" to 3000L,
            "mechFactory" to 1000L,
            "mechFactoryT2" to 5000L,
            "airFactory" to 1000L,
            "airFactoryT2" to 2500L,
            "experimentalLandFactory" to 11000L,
        )
        val basePrices = requiredIds.associateWith { id ->
            val def = pack.units.getValue(id)
            def.nuclearSilo?.kind?.constructionPrice
                ?: maintenancePrices[id]
                ?: checkNotNull(def.construction?.price) { "Missing maintenance price for $id" }
        }
        return pack.units to MaintenanceContract(basePrices)
    }

    private fun buildScene(
        widthTiles: Int = 60,
        heightTiles: Int = 60,
        players: List<Player> = listOf(
            Player("p1", PlayerControl.LOCAL, "team-A"),
            Player("p2", PlayerControl.LOCAL, "team-B"),
        ),
        units: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract?,
        rules: KnowledgeRules? = null,
        cliffCells: Set<Pair<Int, Int>> = emptySet(),
    ): Scenario {
        val total = widthTiles * heightTiles
        val blocked = BooleanArray(total) { idx -> ((idx % widthTiles) to (idx / widthTiles)) in cliffCells }
        val cliffOverride = BooleanArray(total) { idx -> ((idx % widthTiles) to (idx / widthTiles)) in cliffCells }
        val waterBlock = BlockingGrid(widthTiles, heightTiles, BooleanArray(total) { true })
        val hoverBlock = BlockingGrid(widthTiles, heightTiles, cliffOverride.copyOf())
        val zeroBlock = BlockingGrid(widthTiles, heightTiles, BooleanArray(total))
        val map = MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = IntArray(total) { 1 },
            blocking = BlockingGrid(widthTiles, heightTiles, blocked),
            waterBlockingOverride = waterBlock,
            hoverBlockingOverride = hoverBlock,
            overCliffBlockingOverride = zeroBlock,
            overCliffWaterBlockingOverride = zeroBlock,
            cliffCellsOverride = cliffOverride,
        )
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 8L) }.toMap()
        return Scenario(
            scenarioId = "eng-p018-005-core-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = rules,
            combatContract = CombatContract(12345, -1, objIds, units.size + 8L),
            economyContract = EconomyContract(players.associate { it.playerId to 25_000L }),
            maintenanceContract = maintenance,
        )
    }

    @Test
    fun `Unified command queue executes mixed Move Build Repair AttackMove Patrol chain and cleans on non-append or Stop`() {
        val (defs, maint) = loadPhaseSevenPack()
        OfflineSandboxHost(
            buildScene(
                units = listOf(
                    UnitSpawn("b1", "p1", "builder", Position(120.0, 160.0), 0.0),
                    UnitSpawn("ally-turret", "p1", "c_turret_t1", Position(420.0, 160.0), 0.0),
                    UnitSpawn("t1", "p1", "c_tank", Position(120.0, 400.0), 0.0),
                    UnitSpawn("e1", "p2", "c_tank", Position(420.0, 400.0), 180.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(1020.0, 1020.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
            ),
            deploymentEnabled = true,
        ).use { host ->
            val ctx = host.context
            // Damage ally-turret so Repair has real work
            assertEquals(SandboxCommandStatus.QUEUED, host.submit(SandboxCommandRequest(1L, ctx.world, 1L, "/health ally-turret -200")).status)
            var step = 0L
            host.advance(Step(step++, 1.0, "sim-tick"))
            val damagedHp = checkNotNull(ctx.observe().units.first { it.unitId == "ally-turret" }.health)
            val maxTurretHp = checkNotNull(ctx.observe().units.first { it.unitId == "ally-turret" }.maxHealth)
            assertTrue(damagedHp < maxTurretHp)

            // Queue on builder b1: Move -> Build(landFactory) -> Repair(ally-turret) -> Patrol
            val nonce = "0123456789abcdef0123456789abcdef"
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("m-1", "p1", "b1", Position(220.0, 160.0), ctx.world, append = false)))
            assertIs<ActionResult.Accepted>(ctx.submit(BuildAction("b-2", "p1", "b1", "landFactory", Position(283.0, 167.0), nonce, ctx.world, append = true)))
            assertIs<ActionResult.Accepted>(ctx.submit(RepairUnitAction("r-3", "p1", "b1", "ally-turret", ctx.world, append = true)))
            assertIs<ActionResult.Accepted>(ctx.submit(PatrolAction("p-4", "p1", "b1", Position(520.0, 160.0), append = true, world = ctx.world)))

            // Verify UnitObservation.tasks exposes all 4 queued tasks including queued BUILD buildingTypeId & snappedBuildPosition!
            val initialBuilderObs = ctx.observePlayer(ctx.world, "p1").units.first { it.unitId == "b1" }
            assertEquals(
                listOf(UnitTaskKind.MOVE, UnitTaskKind.BUILD, UnitTaskKind.CONSTRUCT, UnitTaskKind.PATROL),
                initialBuilderObs.tasks.map { it.kind },
            )
            val queuedBuildTask = initialBuilderObs.tasks[1]
            assertEquals("landFactory", queuedBuildTask.buildingTypeId)
            val snapped = assertNotNull(queuedBuildTask.snappedBuildPosition(defs))
            assertEquals(
                ConstructionPlacement.snap(Position(283.0, 167.0), defs.getValue("landFactory").building?.anchor),
                snapped,
            )

            // Queue on tank t1: Move -> Attack(e1) -> AttackMove -> Patrol
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("tm-1", "p1", "t1", Position(220.0, 400.0), ctx.world, append = false)))
            assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("ta-2", "p1", "t1", "e1", ctx.world, append = true)))
            assertIs<ActionResult.Accepted>(ctx.submit(AttackMoveAction("tam-3", "p1", "t1", Position(620.0, 400.0), ctx.world, append = true)))
            assertIs<ActionResult.Accepted>(ctx.submit(PatrolAction("tp-4", "p1", "t1", Position(720.0, 400.0), append = true, world = ctx.world)))
            assertEquals(
                listOf(UnitTaskKind.MOVE, UnitTaskKind.ATTACK, UnitTaskKind.ATTACK_MOVE, UnitTaskKind.PATROL),
                ctx.observe().units.first { it.unitId == "t1" }.tasks.map { it.kind },
            )

            // Weaken e1 so t1 kills it quickly once Attack(e1) activates
            assertEquals(SandboxCommandStatus.QUEUED, host.submit(SandboxCommandRequest(2L, ctx.world, 1L, "/health e1 -180")).status)

            // Advance until builder finishes Move -> Build(landFactory) -> Repair(ally-turret) -> reaches Patrol,
            // and tank finishes Move -> Attack(e1) -> AttackMove(620,400) -> reaches Patrol!
            while (step < 3600L) {
                val obs = host.advance(Step(step++, 1.0, "sim-tick"))
                val bTasks = obs.units.first { it.unitId == "b1" }.tasks
                val tTasks = obs.units.first { it.unitId == "t1" }.tasks
                if (bTasks.size == 1 && bTasks.single().kind == UnitTaskKind.PATROL &&
                    tTasks.size == 1 && tTasks.single().kind == UnitTaskKind.PATROL
                ) {
                    break
                }
            }
            val finalObs = ctx.observe()
            val builtFactory = finalObs.units.firstOrNull { it.ownerPlayerId == "p1" && it.typeId == "landFactory" }
            assertNotNull(builtFactory, "Queued BuildAction must place and finish landFactory")
            assertEquals(1f, builtFactory.constructionProgress)
            assertEquals(maxTurretHp, finalObs.units.first { it.unitId == "ally-turret" }.health, "Queued Repair must restore full HP")
            assertFalse(finalObs.units.first { it.unitId == "e1" }.alive, "Queued Attack must eliminate e1")
            assertEquals(listOf(UnitTaskKind.PATROL), finalObs.units.first { it.unitId == "b1" }.tasks.map { it.kind })
            assertEquals(listOf(UnitTaskKind.PATROL), finalObs.units.first { it.unitId == "t1" }.tasks.map { it.kind })

            // Non-append order immediately replaces queue, and StopAction wipes queue completely
            assertIs<ActionResult.Accepted>(ctx.submit(AttackMoveAction("override-am", "p1", "t1", Position(300.0, 320.0), ctx.world, append = false)))
            assertEquals(listOf(UnitTaskKind.ATTACK_MOVE), ctx.observe().units.first { it.unitId == "t1" }.tasks.map { it.kind })
            assertIs<ActionResult.Accepted>(ctx.submit(StopAction("stop-t1", "p1", "t1", ctx.world)))
            assertTrue(ctx.observe().units.first { it.unitId == "t1" }.tasks.isEmpty())
        }
    }

    @Test
    fun `Intermediate unreachable dead and full-HP tasks auto-skip while Shift+Alt cohortEscort and atStep group move succeed`() {
        val (defs, maint) = loadPhaseSevenPack()
        // Seal a 21x21 cliff ring (`12..32` x `2..22`, half-width 210px > 170px builder nano range!) around tile (22, 12) -> world (450, 250) is 100% unreachable!
        val sealedCliffs = buildSet {
            for (c in 12..32) {
                for (r in 2..22) {
                    if (c == 12 || c == 32 || r == 2 || r == 22) add(c to r)
                }
            }
        }
        OfflineSandboxHost(
            buildScene(
                units = listOf(
                    UnitSpawn("b1", "p1", "builder", Position(120.0, 200.0), 0.0),
                    UnitSpawn("t1", "p1", "c_tank", Position(120.0, 260.0), 0.0),
                    UnitSpawn("t2", "p1", "mechGun", Position(120.0, 310.0), 0.0),
                    UnitSpawn("trapped-ally", "p1", "c_turret_t1", Position(450.0, 250.0), 0.0),
                    UnitSpawn("full-ally", "p1", "c_turret_t1", Position(180.0, 120.0), 0.0),
                    UnitSpawn("doomed-e", "p2", "c_tank", Position(180.0, 480.0), 180.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(1050.0, 1050.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
                cliffCells = sealedCliffs,
            ),
            deploymentEnabled = true,
        ).use { host ->
            val ctx = host.context
            var step = 0L
            host.advance(Step(step++, 1.0, "sim-tick"))

            // 1. Scheduled `atStep` group move (`MoveAction` AND `AttackMoveAction`) MUST NOT reject with stale-group-move!
            val grp1 = assertNotNull(ctx.requestGroupMove("p1", listOf("t1", "t2"), Position(180.0, 280.0), cohortEscort = true))
            val schedStep = ctx.stepIndex + 2L
            for (uid in listOf("t1", "t2")) {
                val res = ctx.submitGroupMove(
                    MoveAction("sched-gm-$uid", "p1", uid, Position(180.0, 280.0), ctx.world, atStep = schedStep, cohortEscort = true),
                    grp1,
                )
                assertIs<ActionResult.Accepted>(res, "atStep group move must be accepted without stale-group-move")
                assertEquals(schedStep, res.queuedForStep)
            }
            repeat(4) { host.advance(Step(step++, 1.0, "sim-tick")) }
            assertEquals(listOf(UnitTaskKind.MOVE), ctx.observe().units.first { it.unitId == "t1" }.tasks.map { it.kind })

            // Damage trapped-ally first so RepairUnitAction sees real missing HP, then fails pathing across the 21x21 cliff ring!
            assertEquals(SandboxCommandStatus.QUEUED, host.submit(SandboxCommandRequest(1L, ctx.world, 1L, "/health trapped-ally -100")).status)
            host.advance(Step(step++, 1.0, "sim-tick"))

            // 2. Queue Shift+Alt (`append = true, cohortEscort = true`) behind an unreachable waypoint and a dead target!
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("unreach-m", "p1", "t1", Position(450.0, 250.0), ctx.world, append = false)))
            assertIs<ActionResult.Accepted>(ctx.submit(AttackAction("dead-atk", "p1", "t1", "doomed-e", ctx.world, append = true)))
            val escortGrp = assertNotNull(ctx.requestGroupMove("p1", listOf("t1", "t2"), Position(760.0, 560.0), cohortEscort = true))
            assertIs<ActionResult.Accepted>(
                ctx.submitGroupAttackMove(
                    AttackMoveAction("final-escort-t1", "p1", "t1", Position(760.0, 560.0), ctx.world, cohortEscort = true, append = true),
                    escortGrp,
                ),
            )
            assertIs<ActionResult.Accepted>(
                ctx.submitGroupAttackMove(
                    AttackMoveAction("final-escort-t2", "p1", "t2", Position(760.0, 560.0), ctx.world, cohortEscort = true, append = false),
                    escortGrp,
                ),
            )

            // Queue on builder b1: unreachable Repair(trapped-ally inside sealed cliff) -> full-HP Repair(full-ally) -> valid final Move(180, 560)
            assertIs<ActionResult.Accepted>(ctx.submit(RepairUnitAction("unreach-repair", "p1", "b1", "trapped-ally", ctx.world, append = false)))
            assertIs<ActionResult.Accepted>(ctx.submit(RepairUnitAction("already-full", "p1", "b1", "full-ally", ctx.world, append = true)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("b1-final", "p1", "b1", Position(180.0, 560.0), ctx.world, append = true)))

            // Kill doomed-e immediately so t1's queued Attack target is dead before t1 finishes skipping unreach-m!
            assertEquals(SandboxCommandStatus.QUEUED, host.submit(SandboxCommandRequest(2L, ctx.world, 1L, "/destroy doomed-e")).status)

            while (step < 1200L) {
                val obs = host.advance(Step(step++, 1.0, "sim-tick"))
                val t1 = obs.units.first { it.unitId == "t1" }
                val b1 = obs.units.first { it.unitId == "b1" }
                if (t1.tasks.isEmpty() && b1.tasks.isEmpty()) break
            }
            val endObs = ctx.observe()
            val t1End = endObs.units.first { it.unitId == "t1" }
            val b1End = endObs.units.first { it.unitId == "b1" }
            assertTrue(t1End.tasks.isEmpty(), "t1 must auto-skip unreachable Move & dead Attack and finish Shift+Alt AttackMove")
            assertTrue(kotlin.math.hypot(t1End.position.x - 760.0, t1End.position.y - 560.0) < 90.0, "t1 final pos=${t1End.position}")
            assertTrue(b1End.tasks.isEmpty(), "b1 must auto-skip unreachable Repair & full-HP Repair and finish final Move")
            assertTrue(kotlin.math.hypot(b1End.position.x - 180.0, b1End.position.y - 560.0) < 40.0, "b1 final pos=${b1End.position}")
        }
    }

    @Test
    fun `Group AttackMove uses shared flow-field, ignores hidden fog enemies, engages visible enemies, and resumes to goal`() {
        val (defs, maint) = loadPhaseSevenPack()
        val squadIds = (1..5).map { "sq-$it" }
        val spawns = squadIds.mapIndexed { idx, id ->
            UnitSpawn(id, "p1", "c_tank", Position(120.0, 420.0 + idx * 28.0), 0.0)
        } + listOf(
            // Visible corridor blocker directly along y ~ 470
            UnitSpawn("corridor-foe", "p2", "c_tank", Position(520.0, 476.0), 180.0),
            // Hidden enemy far north in unexplored fog (`y = 60`, > 360px outside tank sight radius!)
            UnitSpawn("fog-hidden-foe", "p2", "c_tank", Position(520.0, 60.0), 180.0),
        )
        val ctx = openChecked(
            buildScene(
                units = spawns,
                defs = defs,
                maintenance = maint,
                rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            ),
        )
        try {
            var step = 0L
            ctx.advance(Step(step++, 1.0, "sim-tick"))
            val goal = Position(960.0, 476.0)
            val grp = assertNotNull(ctx.requestGroupMove("p1", squadIds, goal))
            for (id in squadIds) {
                assertIs<ActionResult.Accepted>(
                    ctx.submitGroupAttackMove(AttackMoveAction("am-$id", "p1", id, goal, ctx.world), grp),
                )
            }

            var engagedCorridorFoe = false
            while (step < 1100L) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                if (squadIds.any { id -> obs.units.first { it.unitId == id }.attackTargetId == "corridor-foe" }) {
                    engagedCorridorFoe = true
                }
                // Squad must NEVER target or peel north toward unseen `fog-hidden-foe`!
                for (id in squadIds) {
                    val u = obs.units.first { it.unitId == id }
                    assertNotEquals("fog-hidden-foe", u.attackTargetId, "AttackMove must never target unseen enemy in fog")
                    assertTrue(u.position.y > 320.0, "Squad member $id must not peel into northern fog: ${u.position}")
                }
                if (squadIds.all { id -> obs.units.first { it.unitId == id }.tasks.isEmpty() }) break
            }
            val finalObs = ctx.observe()
            assertTrue(engagedCorridorFoe, "Squad must automatically engage visible corridor enemy en route")
            assertFalse(finalObs.units.first { it.unitId == "corridor-foe" }.alive, "Visible corridor enemy must be destroyed")
            assertTrue(finalObs.units.first { it.unitId == "fog-hidden-foe" }.alive, "Unseen fog enemy must remain untouched")
            for (id in squadIds) {
                val u = finalObs.units.first { it.unitId == id }
                assertTrue(u.tasks.isEmpty(), "Squad member $id must transition to IDLE after reaching AttackMove destination")
                assertTrue(kotlin.math.hypot(u.position.x - goal.x, u.position.y - goal.y) < 110.0, "Member $id reached shared cluster near goal: ${u.position}")
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `Dual-target Guard enforces alertRadius and leashRadius hysteresis pullback, builder auto-repair and co-build, and ward death idle`() {
        val (defs, maint) = loadPhaseSevenPack()
        // Part A: Friendly unit escort + alertRadius pullback + builder auto-repair & co-build + ward death -> idle
        OfflineSandboxHost(
            buildScene(
                units = listOf(
                    UnitSpawn("lead-builder", "p1", "builder", Position(260.0, 300.0), 0.0),
                    UnitSpawn("assist-builder", "p1", "builder", Position(200.0, 300.0), 0.0),
                    UnitSpawn("escort-tank", "p1", "c_tank", Position(220.0, 340.0), 0.0),
                    UnitSpawn("kiter", "p2", "hoverTank", Position(490.0, 340.0), 0.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(1060.0, 1060.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
            ),
            deploymentEnabled = true,
        ).use { host ->
            val ctx = host.context
            var step = 0L
            // Damage lead-builder so assist-builder auto-repairs it while guarding!
            assertEquals(SandboxCommandStatus.QUEUED, host.submit(SandboxCommandRequest(1L, ctx.world, 1L, "/health lead-builder -80")).status)
            host.advance(Step(step++, 1.0, "sim-tick"))
            val damagedLeadHp = checkNotNull(ctx.observe().units.first { it.unitId == "lead-builder" }.health)
            val maxLeadHp = checkNotNull(ctx.observe().units.first { it.unitId == "lead-builder" }.maxHealth)
            assertTrue(damagedLeadHp < maxLeadHp)

            assertIs<ActionResult.Accepted>(ctx.submit(GuardAction("g-assist", "p1", "assist-builder", targetUnitId = "lead-builder", world = ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(GuardAction("g-escort", "p1", "escort-tank", targetUnitId = "lead-builder", world = ctx.world)))

            val escortAlertRadius = ctx.tacticalTasks.guardAlertRadius(ctx.units.getValue("escort-tank"), ctx.currentScenario!!.map)
            // Make enemy kiter flee east to (950, 340) so escort-tank chases up to alertRadius of lead-builder and then pulls back!
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("kite-east", "p2", "kiter", Position(950.0, 340.0), ctx.world)))

            // Also order lead-builder to build a landFactory nearby so assist-builder co-builds it!
            assertIs<ActionResult.Accepted>(
                ctx.submit(
                    BuildAction(
                        "lead-build-fac", "p1", "lead-builder", "landFactory", Position(300.0, 260.0),
                        "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", ctx.world,
                    ),
                ),
            )

            var sawEscortChase = false
            var sawEscortPullback = false
            while (step < 1200L) {
                val obs = host.advance(Step(step++, 1.0, "sim-tick"))
                val leadPos = obs.units.first { it.unitId == "lead-builder" }.position
                val escort = obs.units.first { it.unitId == "escort-tank" }
                val dist = kotlin.math.hypot(escort.position.x - leadPos.x, escort.position.y - leadPos.y)
                if (escort.attackTargetId == "kiter" || dist > 160.0) sawEscortChase = true
                if (ctx.units.getValue("escort-tank").headTask?.guardReturningToAnchor == true) {
                    sawEscortPullback = true
                }
                val builtFac = obs.units.firstOrNull { it.ownerPlayerId == "p1" && it.typeId == "landFactory" }
                if (builtFac?.constructionProgress == 1f && sawEscortPullback && dist < 140.0) break
            }
            val midObs = ctx.observe()
            assertTrue(sawEscortChase, "Escort tank must intercept nearby enemy approaching ward")
            assertTrue(sawEscortPullback, "Escort tank must latch pullback when enemy kites beyond ward alertRadius ($escortAlertRadius)")
            assertEquals(maxLeadHp, midObs.units.first { it.unitId == "lead-builder" }.health, "Guarding builder must auto-repair damaged ward")
            val completedFac = assertNotNull(midObs.units.firstOrNull { it.ownerPlayerId == "p1" && it.typeId == "landFactory" })
            assertEquals(1f, completedFac.constructionProgress, "Guarding builder must co-build unfinished friendly building")

            // Destroy ward `lead-builder` -> both guarding units must drop Guard and become IDLE!
            assertEquals(SandboxCommandStatus.QUEUED, host.submit(SandboxCommandRequest(2L, ctx.world, 1L, "/destroy lead-builder")).status)
            repeat(3) { host.advance(Step(step++, 1.0, "sim-tick")) }
            assertTrue(ctx.observe().units.first { it.unitId == "escort-tank" }.tasks.isEmpty(), "Escort tank must turn IDLE on ward death")
            assertTrue(ctx.observe().units.first { it.unitId == "assist-builder" }.tasks.isEmpty(), "Assist builder must turn IDLE on ward death")
        }

        // Part B: Ground anchor Guard + leashRadius (`alertRadius + 160px`) hysteresis pullback + stationary in-range auto-repair
        OfflineSandboxHost(
            buildScene(
                units = listOf(
                    UnitSpawn("anchor-tank", "p1", "c_tank", Position(360.0, 500.0), 0.0),
                    UnitSpawn("anchor-builder", "p1", "builder", Position(360.0, 540.0), 0.0),
                    UnitSpawn("wounded-ally", "p1", "c_tank", Position(410.0, 540.0), 0.0),
                    UnitSpawn("bait", "p2", "hoverTank", Position(560.0, 500.0), 0.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(1060.0, 1060.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
            ),
            deploymentEnabled = true,
        ).use { host ->
            val ctx = host.context
            var step = 0L
            assertEquals(SandboxCommandStatus.QUEUED, host.submit(SandboxCommandRequest(1L, ctx.world, 1L, "/health wounded-ally -100")).status)
            host.advance(Step(step++, 1.0, "sim-tick"))
            val anchor = Position(360.0, 500.0)
            val builderAnchor = Position(360.0, 540.0)
            assertIs<ActionResult.Accepted>(ctx.submit(GuardAction("g-ground-tank", "p1", "anchor-tank", target = anchor, world = ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(GuardAction("g-ground-builder", "p1", "anchor-builder", target = builderAnchor, world = ctx.world)))

            val tankUnit = ctx.units.getValue("anchor-tank")
            val alertR = ctx.tacticalTasks.guardAlertRadius(tankUnit, ctx.currentScenario!!.map)
            val leashR = ctx.tacticalTasks.guardLeashRadius(tankUnit, ctx.currentScenario!!.map)
            assertEquals(alertR + 160.0, leashR, 1e-6)

            // Bait kites east to (1140, 500), pulling anchor-tank past leashRadius and triggering smooth pullback to anchor!
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("bait-flee", "p2", "bait", Position(1140.0, 500.0), ctx.world)))
            var triggeredLeash = false
            var pullbackTransitions = 0
            var prevReturning = false
            while (step < 1200L) {
                host.advance(Step(step++, 1.0, "sim-tick"))
                val curReturning = ctx.units.getValue("anchor-tank").headTask?.guardReturningToAnchor == true
                if (curReturning && !prevReturning) {
                    triggeredLeash = true
                    pullbackTransitions++
                }
                prevReturning = curReturning
            }
            val endObs = ctx.observe()
            val endTank = endObs.units.first { it.unitId == "anchor-tank" }
            val endBuilder = endObs.units.first { it.unitId == "anchor-builder" }
            val endWounded = endObs.units.first { it.unitId == "wounded-ally" }
            assertTrue(triggeredLeash, "Ground guard must trigger leash pullback past leashRadius=$leashR")
            assertEquals(1, pullbackTransitions, "Hysteresis latch must prevent boundary oscillation (expected 1 pullback transition)")
            assertTrue(kotlin.math.hypot(endTank.position.x - anchor.x, endTank.position.y - anchor.y) < 48.0, "Tank returned to ground anchor: ${endTank.position}")
            assertEquals(listOf(UnitTaskKind.GUARD), endTank.tasks.map { it.kind }, "Ground guard remains anchored on guard duty")
            assertEquals(endWounded.maxHealth, endWounded.health, "Stationary ground-guarding builder must auto-repair nearby wounded ally")
            assertTrue(kotlin.math.hypot(endBuilder.position.x - builderAnchor.x, endBuilder.position.y - builderAnchor.y) < 36.0)
        }
    }

    @Test
    fun `Group AttackMove nearest-fallback resumes after mid-march combat and transitions to queued Shift successor`() {
        val (defs, maint) = loadPhaseSevenPack()
        val eastCliffBlock = buildSet {
            for (c in 42..54) {
                for (r in 18..28) add(c to r)
            }
        }
        val squadIds = listOf("sq-1", "sq-2", "sq-3")
        val ctx = openChecked(
            buildScene(
                units = listOf(
                    UnitSpawn("sq-1", "p1", "c_tank", Position(120.0, 440.0), 0.0),
                    UnitSpawn("sq-2", "p1", "c_tank", Position(120.0, 470.0), 0.0),
                    UnitSpawn("sq-3", "p1", "c_tank", Position(120.0, 500.0), 0.0),
                    UnitSpawn("mid-foe", "p2", "c_tank", Position(440.0, 470.0), 180.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(1120.0, 1120.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
                cliffCells = eastCliffBlock,
            ),
        )
        try {
            var step = 0L
            ctx.advance(Step(step++, 1.0, "sim-tick"))
            // Click directly inside the blocked cliff interior (960, 470) so shared flow-field uses goalWasNearestFallback!
            val blockedClick = Position(960.0, 470.0)
            val successorGoal = Position(720.0, 180.0)
            val grp = assertNotNull(ctx.requestGroupMove("p1", squadIds, blockedClick))
            val nextGrp = assertNotNull(ctx.requestGroupMove("p1", squadIds, successorGoal))
            for (id in squadIds) {
                assertIs<ActionResult.Accepted>(
                    ctx.submitGroupAttackMove(AttackMoveAction("am-fb-$id", "p1", id, blockedClick, ctx.world, append = false), grp),
                )
                assertIs<ActionResult.Accepted>(
                    ctx.submitGroupMove(MoveAction("m-next-$id", "p1", id, successorGoal, ctx.world, append = true), nextGrp),
                )
            }

            var engagedMidFoe = false
            var reachedFallbackEdge = false
            while (step < 2600L) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                if (squadIds.any { id -> obs.units.first { it.unitId == id }.attackTargetId == "mid-foe" }) {
                    engagedMidFoe = true
                }
                if (squadIds.all { id -> obs.units.first { it.unitId == id }.position.x > 700.0 }) {
                    reachedFallbackEdge = true
                }
                if (squadIds.all { id -> obs.units.first { it.unitId == id }.tasks.isEmpty() }) break
            }
            val finalObs = ctx.observe()
            assertTrue(engagedMidFoe, "Squad must engage mid-march enemy before resuming nearest-fallback AttackMove")
            assertFalse(finalObs.units.first { it.unitId == "mid-foe" }.alive, "Mid-march enemy must be eliminated")
            assertTrue(reachedFallbackEdge, "Squad must resume nearest-fallback AttackMove past x=700 after combat")
            for (id in squadIds) {
                val u = finalObs.units.first { it.unitId == id }
                assertTrue(
                    u.tasks.isEmpty(),
                    "Unit $id must complete nearest-fallback AttackMove and queued Shift Move without stalling: tasks=${u.tasks}, pos=${u.position}, moveTarget=${u.moveTarget}",
                )
                assertTrue(kotlin.math.hypot(u.position.x - successorGoal.x, u.position.y - successorGoal.y) < 95.0, "Unit $id final pos=${u.position}")
            }
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `Non-append targeted UnloadAction clears active queue and route for both immediate and distant drop points`() {
        val (defs, maint) = loadPhaseSevenPack()
        val ctx = openChecked(
            buildScene(
                units = listOf(
                    UnitSpawn("craft1", "p1", "dropship", Position(200.0, 200.0), 0.0),
                    UnitSpawn("pass1", "p1", "builder", Position(214.0, 200.0), 0.0),
                    UnitSpawn("craft2", "p1", "dropship", Position(200.0, 420.0), 0.0),
                    UnitSpawn("pass2", "p1", "builder", Position(214.0, 420.0), 0.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(1120.0, 1120.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
            ),
        )
        try {
            var step = 0L
            ctx.advance(Step(step++, 1.0, "sim-tick"))
            assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("load-1", "p1", "pass1", "craft1", LoadDirection.INTO, ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(LoadAction("load-2", "p1", "pass2", "craft2", LoadDirection.INTO, ctx.world)))
            while (step < 80L) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                if (obs.units.first { it.unitId == "pass1" }.carriedBy == "craft1" &&
                    obs.units.first { it.unitId == "pass2" }.carriedBy == "craft2"
                ) break
            }
            assertEquals("craft1", ctx.observe().units.first { it.unitId == "pass1" }.carriedBy)
            assertEquals("craft2", ctx.observe().units.first { it.unitId == "pass2" }.carriedBy)

            // Give both carriers active [MOVE(far east), PATROL] queues and advance 3 ticks so routes are live
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("c1-far", "p1", "craft1", Position(980.0, 200.0), ctx.world, append = false)))
            assertIs<ActionResult.Accepted>(ctx.submit(PatrolAction("c1-patrol", "p1", "craft1", Position(980.0, 520.0), append = true, world = ctx.world)))
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("c2-far", "p1", "craft2", Position(980.0, 420.0), ctx.world, append = false)))
            assertIs<ActionResult.Accepted>(ctx.submit(PatrolAction("c2-patrol", "p1", "craft2", Position(980.0, 120.0), append = true, world = ctx.world)))
            repeat(3) { ctx.advance(Step(step++, 1.0, "sim-tick")) }
            val c1Before = ctx.observe().units.first { it.unitId == "craft1" }
            assertEquals(2, c1Before.tasks.size)

            // 1) Immediate <= 24px targeted UnloadAction(append = false) must wipe [MOVE, PATROL] & active route and start unloading immediately
            val nearDrop = Position(c1Before.position.x + 8.0, c1Before.position.y)
            assertIs<ActionResult.Accepted>(ctx.submit(UnloadAction("u-near", "p1", "craft1", unloading = true, world = ctx.world, target = nearDrop, append = false)))
            val c1After = ctx.observe().units.first { it.unitId == "craft1" }
            assertTrue(c1After.tasks.isEmpty(), "Immediate <=24px non-append targeted UnloadAction must clear prior [MOVE, PATROL] queue")
            assertNull(c1After.moveTarget, "Immediate <=24px non-append targeted UnloadAction must cancel active route")
            assertTrue(c1After.transport!!.unloading, "Carrier must enter unloading state immediately")

            // 2) Distant > 24px targeted UnloadAction(append = false) must replace [MOVE, PATROL] with [UNLOAD]
            val farDrop = Position(480.0, 420.0)
            assertIs<ActionResult.Accepted>(ctx.submit(UnloadAction("u-far", "p1", "craft2", unloading = true, world = ctx.world, target = farDrop, append = false)))
            val c2After = ctx.observe().units.first { it.unitId == "craft2" }
            assertEquals(listOf(UnitTaskKind.UNLOAD), c2After.tasks.map { it.kind }, "Distant non-append targeted UnloadAction must replace prior queue")

            while (step < 500L) {
                val obs = ctx.advance(Step(step++, 1.0, "sim-tick"))
                if (obs.units.first { it.unitId == "pass1" }.carriedBy == null &&
                    obs.units.first { it.unitId == "pass2" }.carriedBy == null &&
                    obs.units.first { it.unitId == "craft2" }.tasks.isEmpty()
                ) break
            }
            val endObs = ctx.observe()
            val p1End = endObs.units.first { it.unitId == "pass1" }
            val p2End = endObs.units.first { it.unitId == "pass2" }
            val c1End = endObs.units.first { it.unitId == "craft1" }
            val c2End = endObs.units.first { it.unitId == "craft2" }
            assertNull(p1End.carriedBy)
            assertNull(p2End.carriedBy)
            assertTrue(c1End.tasks.isEmpty())
            assertTrue(c2End.tasks.isEmpty())
            assertTrue(c1End.position.x < 340.0, "craft1 must not continue toward cancelled x=980 route: ${c1End.position}")
            assertTrue(kotlin.math.hypot(p2End.position.x - farDrop.x, p2End.position.y - farDrop.y) < 80.0, "pass2 must unload near farDrop: ${p2End.position}")
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `Friendly escort Guard drops immediately without leaking coordinates when allied ward enters unseen fog`() {
        val (defs, maint) = loadPhaseSevenPack()
        // Vertical cliff wall at col=18 (`x = 360..380`) keeps LAND escort tank on the west side while AIR allied ward flies east into unseen fog!
        val dividingCliff = (0 until 60).map { r -> 18 to r }.toSet()
        val ctx = openChecked(
            buildScene(
                players = listOf(
                    Player("p1", PlayerControl.LOCAL, "team-A"),
                    Player("p2", PlayerControl.LOCAL, "team-A"),
                    Player("p3", PlayerControl.LOCAL, "team-B"),
                ),
                units = listOf(
                    UnitSpawn("escort", "p1", "c_tank", Position(200.0, 300.0), 0.0),
                    UnitSpawn("ally-ward", "p2", "dropship", Position(240.0, 300.0), 0.0),
                    UnitSpawn("p3-cc", "p3", "commandCenter", Position(1120.0, 1120.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
                rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
                cliffCells = dividingCliff,
            ),
        )
        try {
            var step = 0L
            ctx.advance(Step(step++, 1.0, "sim-tick"))
            assertIs<ActionResult.Accepted>(ctx.submit(GuardAction("g-ally", "p1", "escort", targetUnitId = "ally-ward", world = ctx.world)))
            val secretFogDest = Position(1060.0, 860.0)
            assertIs<ActionResult.Accepted>(ctx.submit(MoveAction("ally-fly-fog", "p2", "ally-ward", secretFogDest, ctx.world)))

            var droppedOnSightLoss = false
            while (step < 500L) {
                ctx.advance(Step(step++, 1.0, "sim-tick"))
                val p1Obs = ctx.observePlayer(ctx.world, "p1")
                val escortObs = p1Obs.units.first { it.unitId == "escort" }
                val wardVisibleToP1 = p1Obs.units.any { it.unitId == "ally-ward" }
                if (!wardVisibleToP1) {
                    // As soon as allied ward leaves p1's vision (with shareAlliedVision=false), Guard MUST have dropped with zero fog route leak!
                    assertTrue(escortObs.tasks.isEmpty(), "Escort Guard must drop as soon as unshared-vision ally leaves p1 sight")
                    assertNull(escortObs.moveTarget, "Escort moveTarget must be cleared on sight loss (no fog coordinate leak)")
                    assertTrue(escortObs.pathPoints.isEmpty(), "Escort pathPoints must be empty on sight loss")
                    droppedOnSightLoss = true
                    break
                }
            }
            assertTrue(droppedOnSightLoss, "Allied dropship must leave p1 vision and trigger immediate Guard drop")
            // Also verify re-submitting Guard while ally-ward is unseen in fog is rejected
            val retry = ctx.submit(GuardAction("g-ally-hidden", "p1", "escort", targetUnitId = "ally-ward", world = ctx.world))
            assertIs<ActionResult.Rejected>(retry)
        } finally {
            ctx.close()
        }
    }
}

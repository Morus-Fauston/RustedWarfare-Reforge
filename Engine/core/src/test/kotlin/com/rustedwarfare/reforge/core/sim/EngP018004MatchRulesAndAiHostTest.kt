package com.rustedwarfare.reforge.core.sim

import com.rustedwarfare.reforge.core.ai.AiCommandSink
import com.rustedwarfare.reforge.core.ai.AiController
import com.rustedwarfare.reforge.core.ai.DirectorDirective
import com.rustedwarfare.reforge.core.ai.NoOpAiController
import com.rustedwarfare.reforge.core.ai.StrategyVector
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import kotlin.test.*

class EngP018004MatchRulesAndAiHostTest {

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
        players: List<Player>,
        units: List<UnitSpawn>,
        defs: Map<String, UnitDefinition>,
        maintenance: MaintenanceContract?,
        rules: KnowledgeRules? = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
        matchRules: MatchRulesContract? = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        nukesEnabled: Boolean = true,
        balances: Map<String, Long>? = null,
        resourcePools: Set<Pair<Int, Int>> = emptySet(),
        waterCells: Set<Pair<Int, Int>> = emptySet(),
        cliffCells: Set<Pair<Int, Int>> = emptySet(),
    ): Scenario {
        val total = widthTiles * heightTiles
        val blocked = BooleanArray(total) { idx ->
            val cell = (idx % widthTiles) to (idx / widthTiles)
            cell in waterCells || cell in cliffCells
        }
        val waterOverride = BooleanArray(total) { idx -> ((idx % widthTiles) to (idx / widthTiles)) in waterCells }
        val liquidOverride = BooleanArray(total) { idx -> ((idx % widthTiles) to (idx / widthTiles)) in waterCells }
        val cliffOverride = BooleanArray(total) { idx -> ((idx % widthTiles) to (idx / widthTiles)) in cliffCells }
        val poolOverride = BooleanArray(total) { idx -> ((idx % widthTiles) to (idx / widthTiles)) in resourcePools }
        val waterBlockGrid = BlockingGrid(widthTiles, heightTiles, BooleanArray(total) { idx -> !waterOverride[idx] })
        val hoverBlockGrid = BlockingGrid(widthTiles, heightTiles, cliffOverride.copyOf())
        val zeroBlockGrid = BlockingGrid(widthTiles, heightTiles, BooleanArray(total))
        val gids = IntArray(total) { 1 }
        val map = MapDefinition(
            widthTiles = widthTiles,
            heightTiles = heightTiles,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = emptyList(),
            groundGids = gids,
            blocking = BlockingGrid(widthTiles, heightTiles, blocked),
            waterBlockingOverride = waterBlockGrid,
            hoverBlockingOverride = hoverBlockGrid,
            overCliffBlockingOverride = zeroBlockGrid,
            overCliffWaterBlockingOverride = zeroBlockGrid,
            resourcePoolsOverride = poolOverride,
            waterCellsOverride = waterOverride,
            nativeLiquidCellsOverride = liquidOverride,
            cliffCellsOverride = cliffOverride,
        )
        val objIds = units.mapIndexed { idx, u -> u.unitId to (idx + 8L) }.toMap()
        val effectiveBalances = balances ?: players.associate { it.playerId to 10_000L }
        return Scenario(
            scenarioId = "eng-p018-004-core-test",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = units,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = rules,
            combatContract = CombatContract(12345, -1, objIds, units.size + 8L),
            economyContract = EconomyContract(effectiveBalances),
            maintenanceContract = maintenance,
            nukesEnabled = nukesEnabled,
            matchRulesContract = matchRules,
        )
    }

    @Test
    fun `Standard mode keeps player alive via carried builder in hovercraft while isolated unfinished shell fails to preserve survival`() {
        val (defs, maint) = loadPhaseSevenPack()
        // Case A: p1 has NO commandCenter/factories on ground, only a hovercraft carrying a live builder + a combat tank.
        val sceneA = buildScene(
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "team-A"),
                Player("p2", PlayerControl.LOCAL, "team-B"),
            ),
            units = listOf(
                UnitSpawn("p1-carrier", "p1", "hovercraft", Position(140.0, 140.0), 0.0),
                UnitSpawn("p1-builder", "p1", "builder", Position(165.0, 140.0), 0.0),
                UnitSpawn("p1-tank", "p1", "c_tank", Position(200.0, 140.0), 0.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(900.0, 900.0), 0.0),
            ),
            defs = defs,
            maintenance = maint,
            rules = null,
            matchRules = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
        val ctxA = openChecked(sceneA)
        try {
            val loadRes = ctxA.submit(LoadAction("load-builder", "p1", "p1-builder", "p1-carrier", LoadDirection.INTO, ctxA.world))
            assertIs<ActionResult.Accepted>(loadRes)
            var stepIdx = 0L
            repeat(30) {
                ctxA.advance(Step(stepIdx++, 1.0, "sim-tick"))
            }
            val obsCarried = ctxA.observe()
            val carriedCarrier = obsCarried.units.first { it.unitId == "p1-carrier" }
            assertEquals(1, carriedCarrier.transport?.passengerCount, "Builder must be inside hovercraft")
            assertEquals(MatchOutcomeKind.ONGOING, obsCarried.matchOutcome?.kind, "Carried builder inside friendly transport MUST keep p1 alive in Standard mode")
            assertEquals(MatchPlayerStatus.ACTIVE, obsCarried.matchOutcome?.statusOf("p1"))

            // Now destroy p1-carrier via OfflineSandboxHost/direct combat damage? Let's use OfflineSandboxHost in Case B!
        } finally {
            ctxA.close()
        }

        // Case B: p1 starts constructing a landFactory (`constructionProgress < 1f`), then p1's builder is destroyed while p1 still owns
        // an unfinished landFactory shell + combat tank + extractor. Standard mode MUST eliminate p1 and self-destruct residual shells/tanks!
        OfflineSandboxHost(
            buildScene(
                players = listOf(
                    Player("p1", PlayerControl.LOCAL, "team-A"),
                    Player("p2", PlayerControl.LOCAL, "team-B"),
                ),
                units = listOf(
                    UnitSpawn("p1-builder", "p1", "builder", Position(200.0, 200.0), 0.0),
                    UnitSpawn("p1-tank", "p1", "c_tank", Position(260.0, 200.0), 0.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(900.0, 900.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
                rules = null,
                matchRules = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
            ),
            deploymentEnabled = true,
        ).use { host ->
            val ctx = host.context
            val buildNonce = "0123456789abcdef0123456789abcdef"
            assertIs<ActionResult.Accepted>(
                ctx.submit(BuildAction("b-fac", "p1", "p1-builder", "landFactory", Position(200.0, 240.0), buildNonce, ctx.world)),
            )
            var step = 0L
            var siteId: String? = null
            while (step < 120L && siteId == null) {
                val obs = host.advance(Step(step++, 1.0, "sim-tick"))
                siteId = obs.units.firstOrNull { it.ownerPlayerId == "p1" && it.typeId == "landFactory" }?.unitId
            }
            val unfinishedSiteId = assertNotNull(siteId, "Unfinished landFactory site must exist")
            val siteBefore = ctx.observe().units.first { it.unitId == unfinishedSiteId }
            assertTrue(siteBefore.constructionProgress < 1f, "Site must still be unfinished: ${siteBefore.constructionProgress}")

            // Destroy p1's only builder -> only unfinished factory shell + combat tank remain -> p1 MUST be eliminated & residuals self-destructed!
            val destroyReceipt = host.submit(SandboxCommandRequest(1L, ctx.world, 1L, "/destroy p1-builder"))
            assertEquals(SandboxCommandStatus.QUEUED, destroyReceipt.status)
            val afterElim = host.advance(Step(step++, 1.0, "sim-tick"))
            val outcome = assertNotNull(afterElim.matchOutcome)
            assertEquals(MatchPlayerStatus.ELIMINATED, outcome.statusOf("p1"))
            assertEquals(MatchOutcomeKind.TEAM_VICTORY, outcome.kind)
            assertEquals("team-B", outcome.winningTeamId)
            assertEquals(setOf("p2"), outcome.winningPlayerIds)

            // Both the unfinished shell and p1-tank must be self-destructed (`alive == false`) and free of building collision obstacles!
            assertFalse(afterElim.units.first { it.unitId == unfinishedSiteId }.alive)
            assertFalse(afterElim.units.first { it.unitId == "p1-tank" }.alive)
        }
    }

    @Test
    fun `Retired or eliminated parent factory keeps surviving produced units valid across CandidateStep validation`() {
        val (defs, maint) = loadPhaseSevenPack()
        OfflineSandboxHost(
            buildScene(
                players = listOf(
                    Player("p1", PlayerControl.LOCAL, "team-A"),
                    Player("p2", PlayerControl.LOCAL, "team-B"),
                ),
                units = listOf(
                    UnitSpawn("p1-cc", "p1", "commandCenter", Position(180.0, 180.0), 0.0),
                    UnitSpawn("p1-fac", "p1", "landFactory", Position(320.0, 180.0), 0.0),
                    UnitSpawn("p1-eng", "p1", "mechEngineer", Position(380.0, 180.0), 0.0),
                    UnitSpawn("p2-cc", "p2", "commandCenter", Position(900.0, 900.0), 0.0),
                ),
                defs = defs,
                maintenance = maint,
                rules = null,
                matchRules = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
            ),
            deploymentEnabled = true,
        ).use { host ->
            val ctx = host.context
            val prodNonce = "fedcba9876543210fedcba9876543210"
            assertIs<ActionResult.Accepted>(
                ctx.submit(ProduceAction("prod-1", "p1", "p1-fac", "c_tank", prodNonce, ctx.world)),
            )
            var step = 0L
            val producedId = "produced:p1:$prodNonce"
            while (step < 1200L && ctx.observe().units.none { it.unitId == producedId && it.alive }) {
                host.advance(Step(step++, 1.0, "sim-tick"))
            }
            assertTrue(ctx.observe().units.any { it.unitId == producedId && it.alive }, "Produced tank must spawn")

            // Destroy parent factory AND remove its entry from StepState.units to simulate complete parent retirement, then advance 10 steps:
            assertEquals(SandboxCommandStatus.QUEUED, host.submit(SandboxCommandRequest(1L, ctx.world, 1L, "/destroy p1-fac")).status)
            host.advance(Step(step++, 1.0, "sim-tick"))
            ctx.units.remove("p1-fac")

            repeat(10) {
                val obs = host.advance(Step(step++, 1.0, "sim-tick"))
                assertTrue(obs.units.any { it.unitId == producedId && it.alive })
            }
        }
    }

    @Test
    fun `2v2 mid-match eliminated teammate never leaks enemy fog while post-match full-map replay unlocks after victory`() {
        val (defs, maint) = loadPhaseSevenPack()
        val scene = buildScene(
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "team-A"),
                Player("p2", PlayerControl.LOCAL, "team-A"),
                Player("p3", PlayerControl.LOCAL, "team-B"),
            ),
            units = listOf(
                UnitSpawn("p1-cc", "p1", "commandCenter", Position(140.0, 140.0), 0.0),
                UnitSpawn("p1-tank", "p1", "c_tank", Position(200.0, 140.0), 0.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(140.0, 500.0), 0.0),
                UnitSpawn("p3-cc", "p3", "commandCenter", Position(1020.0, 1020.0), 0.0),
            ),
            defs = defs,
            maintenance = maint,
            rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            matchRules = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
        val ctx = openChecked(scene)
        try {
            ctx.advance(Step(0L, 1.0, "sim-tick"))
            // p1 voluntarily surrenders while ally p2 and enemy p3 are still active!
            val surrRes = ctx.submit(SurrenderAction("p1-surrender", "p1", ctx.world))
            assertIs<ActionResult.Accepted>(surrRes)
            assertTrue(surrRes.events.any { it.kind == "player-surrendered" && it.unitId == "p1" })
            assertTrue(surrRes.events.any { it.kind == "player-eliminated" && it.unitId == "p1" })

            // Match is STILL ONGOING because ally p2 vs enemy p3 continues!
            val p1ObsMid = ctx.observePlayer(ctx.world, "p1")
            assertEquals(MatchOutcomeKind.ONGOING, p1ObsMid.matchOutcome?.kind)
            assertEquals(MatchPlayerStatus.ELIMINATED, p1ObsMid.matchOutcome?.statusOf("p1"))
            // p1 retains ally p2's shared vision (sees p2-cc), own units are dead, and MUST NOT see hidden p3-cc in fog!
            assertTrue(p1ObsMid.units.any { it.unitId == "p2-cc" && it.alive }, "Eliminated p1 still shares ally p2 vision")
            assertTrue(p1ObsMid.units.none { it.unitId == "p3-cc" }, "Eliminated p1 MUST NOT see enemy p3-cc in unexplored fog")
            assertFalse(p1ObsMid.isCellKnown(51, 51), "Enemy corner (51, 51) must remain unknown to eliminated p1")

            // Calling observePostMatchFullMap mid-match MUST throw!
            assertFailsWith<IllegalStateException> {
                ctx.observePostMatchFullMap(ctx.world, "p1")
            }

            // Gameplay commands from eliminated p1 are rejected with `player-eliminated`
            val moveRej = ctx.submit(MoveAction("illegal-move", "p1", "p2-cc", Position(300.0, 300.0), ctx.world))
            assertIs<ActionResult.Rejected>(moveRej)
            assertEquals("player-eliminated", moveRej.error.code)

            // Now enemy p3 surrenders -> Team A (`p1`, `p2`) wins the match!
            val p3Surr = ctx.submit(SurrenderAction("p3-surrender", "p3", ctx.world))
            assertIs<ActionResult.Accepted>(p3Surr)
            val p1ObsEnd = ctx.observePlayer(ctx.world, "p1")
            val endOutcome = assertNotNull(p1ObsEnd.matchOutcome)
            assertTrue(endOutcome.isFinished)
            assertEquals(MatchOutcomeKind.TEAM_VICTORY, endOutcome.kind)
            assertEquals("team-A", endOutcome.winningTeamId)
            assertEquals(setOf("p1", "p2"), endOutcome.winningPlayerIds)

            // Post-match full-map replay is now authorized!
            val replayObs = ctx.observePostMatchFullMap(ctx.world, "p1")
            assertTrue(replayObs.isCellKnown(51, 51), "Post-match replay unlocks full map")
            assertTrue(replayObs.units.any { it.unitId == "p3-cc" }, "Post-match replay reveals p3 wreckage across the map")

            // Post-match gameplay orders from surviving p2 are rejected with `match-finished`!
            val postEndOrder = ctx.submit(ProduceAction("after-end", "p2", "p2-cc", "builder", "11112222333344445555666677778888", ctx.world))
            assertIs<ActionResult.Rejected>(postEndOrder)
            assertEquals("match-finished", postEndOrder.error.code)
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `Single-team opening never auto-triggers victory while income multiplier and No Nukes enforce rules`() {
        val (defs, maint) = loadPhaseSevenPack()
        // 1. Single-team opening (`p1` and `p2` both on `team-A`) + 2.0x income multiplier + No Nukes (`nukesEnabled = false`)
        //    with a map-preplaced nuclear silo (`nukeLauncherC`)!
        val siloTypeId = defs.keys.first { defs.getValue(it).nuclearSilo?.kind == NuclearSiloKind.LAUNCHER }
        val scene = buildScene(
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "team-A"),
                Player("p2", PlayerControl.LOCAL, "team-A"),
            ),
            units = listOf(
                UnitSpawn("p1-cc", "p1", "commandCenter", Position(180.0, 180.0), 0.0),
                UnitSpawn("p1-builder", "p1", "builder", Position(260.0, 180.0), 0.0),
                UnitSpawn("p1-silo", "p1", siloTypeId, Position(360.0, 180.0), 0.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(600.0, 180.0), 0.0),
            ),
            defs = defs,
            maintenance = maint,
            rules = null,
            matchRules = MatchRulesContract(MatchWinMode.STANDARD, incomeMultiplier = 2.5f),
            nukesEnabled = false,
            balances = mapOf("p1" to 20_000L, "p2" to 4_000L),
        )
        val ctx = openChecked(scene)
        try {
            // Advance 120 ticks (2 seconds): single-team opening MUST remain ONGOING (no false victory)!
            val initialP1Credits = checkNotNull(ctx.observePlayer(ctx.world, "p1").credits)
            for (s in 0L until 120L) {
                ctx.advance(Step(s, 1.0, "sim-tick"))
            }
            val obs = ctx.observePlayer(ctx.world, "p1")
            assertEquals(MatchOutcomeKind.ONGOING, obs.matchOutcome?.kind, "Single-team opening must never auto-trigger victory")

            // Verify 2.5x passive income multiplier vs p2's 1x equivalent formula:
            val ccIncome = checkNotNull(defs.getValue("commandCenter").income)
            val expectedCycles = 120 / ccIncome.period.toInt()
            assertTrue(expectedCycles >= 1)
            val gainedP1 = checkNotNull(obs.credits) - initialP1Credits
            val expectedSingleCycle2_5x = (ccIncome.credits * 2.5f).toDouble()
            assertTrue(gainedP1 >= expectedSingleCycle2_5x - 1e-3, "Expected 2.5x passive income ($expectedSingleCycle2_5x+), got $gainedP1")
            val p1Stats = obs.matchOutcome!!.playerStats.first { it.playerId == "p1" }
            assertEquals(gainedP1, p1Stats.totalIncomeCredits, 1e-3)

            // Verify No Nukes blocks BOTH new silo construction AND pre-placed silo buildNuke/launchNuke!
            val siloObs = obs.units.first { it.unitId == "p1-silo" }
            assertTrue(
                siloObs.unitActions?.actions.orEmpty().all { !it.available },
                "Pre-placed nuclear silo actions must all be unavailable when nukesEnabled = false",
            )
            val buildNukeRej = ctx.submit(UnitAction("try-build-nuke", "p1", "p1-silo", "buildNuke", ctx.world))
            assertIs<ActionResult.Rejected>(buildNukeRej)
            assertEquals("nukes-disabled", buildNukeRej.error.code)

            val launchNukeRej = ctx.submit(UnitAction("try-launch-nuke", "p1", "p1-silo", "launchNuke", ctx.world, target = Position(800.0, 800.0)))
            assertIs<ActionResult.Rejected>(launchNukeRej)
            assertEquals("nukes-disabled", launchNukeRej.error.code)

            val buildSiloSite = ctx.submit(
                BuildAction("try-build-silo", "p1", "p1-builder", siloTypeId, Position(260.0, 280.0), "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", ctx.world),
            )
            val rejectedBuildSilo = assertIs<ActionResult.Rejected>(buildSiloSite)
            assertTrue(
                rejectedBuildSilo.error.code.isNotBlank(),
                "Builder must immediately reject nuclear silo build order when nukesEnabled = false: ${rejectedBuildSilo.error}",
            )
        } finally {
            ctx.close()
        }
    }

    @Test
    fun `Phase IX AI host contracts expose AI queues, submit orders, enforce fog-safe resource queries, and emit 5-scalar MacroTelemetry`() {
        // 1. Structural reflection assertion: MacroTelemetry contains ONLY 5 scalar Double properties (zero coordinates or unit IDs).
        val nonSyntheticFields = MacroTelemetry::class.java.declaredFields.filter { !it.isSynthetic }
        assertEquals(5, nonSyntheticFields.size, "MacroTelemetry must have strictly 5 fields: ${nonSyntheticFields.map { it.name }}")
        assertTrue(
            nonSyntheticFields.all { it.type == Double::class.javaPrimitiveType },
            "All 5 MacroTelemetry fields must be primitive Double scalars: ${nonSyntheticFields.map { "${it.name}:${it.type}" }}",
        )

        val (defs, maint) = loadPhaseSevenPack()
        val nearPool = 6 to 6       // Inside p2's initial base sight at (160, 160) -> (8, 8)
        val hiddenFogPool = 45 to 45 // Deep in unexplored fog at (910, 910)
        val waterTile = 10 to 8
        val cliffTile = 11 to 8

        val scene = buildScene(
            players = listOf(
                Player("p1", PlayerControl.LOCAL, "team-A"),
                Player("p2", PlayerControl.AI, "team-B"),
            ),
            units = listOf(
                UnitSpawn("p1-cc", "p1", "commandCenter", Position(1000.0, 200.0), 0.0),
                UnitSpawn("p2-cc", "p2", "commandCenter", Position(160.0, 160.0), 0.0),
                UnitSpawn("p2-fac", "p2", "landFactory", Position(260.0, 160.0), 0.0),
                UnitSpawn("p2-fab", "p2", "fabricatorT1", Position(260.0, 260.0), 0.0),
                UnitSpawn("p2-scout", "p2", "c_tank", Position(340.0, 340.0), 0.0),
            ),
            defs = defs,
            maintenance = maint,
            rules = KnowledgeRules(TerrainRetention.MEMORY, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
            matchRules = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
            resourcePools = setOf(nearPool, hiddenFogPool),
            waterCells = setOf(waterTile),
            cliffCells = setOf(cliffTile),
        )

        val ctx = openChecked(scene)
        try {
            // Default controller on AI seat is NoOpAiController
            assertSame(NoOpAiController, ctx.aiControllerFor(ctx.world, "p2"))

            // Check safe resource-pool & terrain semantics BEFORE scouting (45, 45)
            val initialAiObs = ctx.observePlayer(ctx.world, "p2")
            assertTrue(initialAiObs.isCellKnown(nearPool.first, nearPool.second))
            assertTrue(initialAiObs.hasKnownResourcePool(nearPool.first, nearPool.second))
            assertEquals(listOf(nearPool), initialAiObs.knownResourcePoolCells(), "Unexplored fog resource pool MUST NOT be leaked")
            assertFalse(initialAiObs.isCellKnown(hiddenFogPool.first, hiddenFogPool.second))
            assertFalse(initialAiObs.hasKnownResourcePool(hiddenFogPool.first, hiddenFogPool.second))
            assertEquals(KnownTerrainKind.UNKNOWN, initialAiObs.knownTerrainKind(hiddenFogPool.first, hiddenFogPool.second))
            assertEquals(KnownTerrainKind.WATER, initialAiObs.knownTerrainKind(waterTile.first, waterTile.second))
            assertEquals(KnownTerrainKind.CLIFF, initialAiObs.knownTerrainKind(cliffTile.first, cliffTile.second))
            assertEquals(KnownTerrainKind.LAND, initialAiObs.knownTerrainKind(nearPool.first, nearPool.second))
            assertFalse(initialAiObs.isKnownTerrainPassable(waterTile.first, waterTile.second, MovementType.LAND))
            assertTrue(initialAiObs.isKnownTerrainPassable(waterTile.first, waterTile.second, MovementType.WATER))

            // AI seat sees its own factoryQueues & upgradeQueues!
            assertTrue(initialAiObs.factoryQueues.any { it.factoryId == "p2-fac" }, "PlayerControl.AI must read its own factoryQueues")
            assertTrue(initialAiObs.upgradeQueues.any { it.unitId == "p2-fab" }, "PlayerControl.AI must read its own upgradeQueues")

            // Register a test AiController that queues production, upgrades, sends p2-scout to explore (45, 45), and tests cross-actor rejection
            var receivedDirective: DirectorDirective? = null
            var observedQueuedItems = 0
            var observedUpgradeItems = 0
            var crossActorRejectedCode: String? = null
            val testController = object : AiController {
                override val id: String = "test-phase9-probe"
                private var issuedOpeningOrders = false

                override fun onDirective(directive: DirectorDirective) {
                    receivedDirective = directive
                }

                override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                    val facQ = observation.factoryQueues.firstOrNull { it.factoryId == "p2-fac" }
                    if (facQ != null && facQ.items.isNotEmpty()) {
                        observedQueuedItems = maxOf(observedQueuedItems, facQ.items.size)
                    }
                    val upgQ = observation.upgradeQueues.firstOrNull { it.unitId == "p2-fab" }
                    if (upgQ != null && upgQ.items.isNotEmpty()) {
                        observedUpgradeItems = maxOf(observedUpgradeItems, upgQ.items.size)
                    }
                    if (!issuedOpeningOrders) {
                        issuedOpeningOrders = true
                        // Attempt cross-seat spoofing -> must be rejected by AiCommandSink
                        val spoof = sink.submit(MoveAction(sink.nextActionId("spoof"), "p1", "p1-cc", Position(500.0, 500.0), sink.world))
                        if (spoof is ActionResult.Rejected) {
                            crossActorRejectedCode = spoof.error.code
                        }
                        // Submit valid AI production + fabricator upgrade + scout movement toward (910, 910) -> tile (45, 45)
                        assertIs<ActionResult.Accepted>(
                            sink.submit(ProduceAction(sink.nextActionId("prod"), "p2", "p2-fac", "c_tank", "abcdef0123456789abcdef0123456789", sink.world)),
                        )
                        val fabUpgrades = checkNotNull(defs.getValue("fabricatorT1").upgrades).actions
                        assertIs<ActionResult.Accepted>(
                            sink.submit(UpgradeAction(sink.nextActionId("upg"), "p2", "p2-fab", fabUpgrades.first().actionKey, sink.world)),
                        )
                        assertIs<ActionResult.Accepted>(
                            sink.submit(MoveAction(sink.nextActionId("scout"), "p2", "p2-scout", Position(900.0, 900.0), sink.world)),
                        )
                    }
                }
            }
            ctx.registerAiController(ctx.world, "p2", testController)
            val directive = DirectorDirective(
                planning = 0.9,
                micro = 0.8,
                noise = 0.15,
                strategy = StrategyVector(econ = 1.2, tempo = 1.4),
                overtRatio = 0.25,
            )
            ctx.publishDirectorDirective(ctx.world, "p2", directive)
            assertEquals(directive, receivedDirective)

            val snap0 = ctx.macroTelemetry(ctx.world)
            assertEquals(0L, snap0.sampledAtStep)
            assertEquals(setOf("p1", "p2"), snap0.byPlayer.keys)

            var step = 0L
            while (step < 650L) {
                ctx.advance(Step(step++, 1.0, "sim-tick"))
                if (step == 60L) {
                    // Within 2.0s (120 ticks), macroTelemetry returns cached sample at step 0
                    assertEquals(0L, ctx.macroTelemetry(ctx.world).sampledAtStep)
                }
                if (ctx.observePlayer(ctx.world, "p2").hasKnownResourcePool(hiddenFogPool.first, hiddenFogPool.second)) {
                    break
                }
            }
            assertEquals("actor-mismatch", crossActorRejectedCode)
            assertTrue(observedQueuedItems >= 1, "AI must observe its own active factory production queue")
            assertTrue(observedUpgradeItems >= 1, "AI must observe its own active upgrade queue")

            val postScoutObs = ctx.observePlayer(ctx.world, "p2")
            assertTrue(postScoutObs.isCellKnown(hiddenFogPool.first, hiddenFogPool.second), "Scout must reveal tile (45, 45)")
            assertTrue(postScoutObs.hasKnownResourcePool(hiddenFogPool.first, hiddenFogPool.second), "Revealed resource pool must now be visible to AI")
            assertEquals(setOf(nearPool, hiddenFogPool), postScoutObs.knownResourcePoolCells().toSet())

            // Ensure >= 120 ticks have passed so MacroTelemetry refreshes at 2.0s cadence
            while (step <= 125L) {
                ctx.advance(Step(step++, 1.0, "sim-tick"))
            }
            val snapAfter = ctx.macroTelemetry(ctx.world)
            assertTrue(snapAfter.sampledAtStep >= 120L)
            val p2Macro = snapAfter.byPlayer.getValue("p2")
            assertTrue(p2Macro.economicPower > 0.0)
            assertTrue(p2Macro.totalAssetValue > 0.0)
            assertTrue(p2Macro.combatMomentum in -1.0..1.0)
        } finally {
            ctx.close()
        }
    }
}

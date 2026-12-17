package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Paths
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import com.rustedwarfare.reforge.core.ai.EngP022005MatchAuditSupport.AuditedMatchResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.jupiter.api.Tag

internal object EngP022005MatchAuditSupport {
    data class AuditedMatchResult(
        val label: String,
        val mapKind: String,
        val seed: Int,
        val finished: Boolean,
        val finishStep: Long,
        val winnerTeamId: String?,
        val winnerPlayerIds: List<String>,
        val surrenderCalls: Int,
        val fogLeakViolations: List<String>,
        val submittedActionsByPlayer: Map<String, Int>,
        val finalUnitsByPlayer: Map<String, Int>,
        val finalCreditsByPlayer: Map<String, Long>,
        val unitSignature: List<String>,
    )

    class AuditingAiProxy(
        private val delegate: BasicSkirmishAiController,
    ) : AiController {
        override val id: String get() = delegate.id
        var surrenderCalls: Int = 0
        var submittedActions: Int = 0
        val fogLeakViolations = ArrayList<String>()

        override fun onMatchStart(context: AiMatchContext) = delegate.onMatchStart(context)
        override fun shouldRun(stepIndex: Long): Boolean = delegate.shouldRun(stepIndex)

        override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
            val visibleIds = observation.units.mapTo(HashSet(observation.units.size * 2)) { it.unitId }
            val wrappedSink = object : AiCommandSink by sink {
                override val world: WorldHandle get() = sink.world
                override val playerId: String get() = sink.playerId
                override fun nextActionId(prefix: String): String = sink.nextActionId(prefix)

                override fun submit(action: Action): ActionResult {
                    submittedActions += 1
                    if (action is SurrenderAction) surrenderCalls += 1
                    if (action is AttackAction && action.targetUnitId !in visibleIds) {
                        fogLeakViolations += "step=${observation.stepIndex} player=${sink.playerId} attacked_non_visible=${action.targetUnitId}"
                    }
                    return sink.submit(action)
                }

                override fun submitFormationDeploy(
                    unitIds: Collection<String>, spec: FormationSpec, orderKind: UnitTaskKind, cohortEscort: Boolean,
                    append: Boolean, rallyApproachLinkId: String?, atStep: Long?,
                ): List<ActionResult> {
                    submittedActions += 1
                    return sink.submitFormationDeploy(unitIds, spec, orderKind, cohortEscort, append, rallyApproachLinkId, atStep)
                }

                override fun submitGroupRallyWait(
                    unitIds: Collection<String>, target: Position, tier: RallyThresholdTier, cohortEscort: Boolean,
                    append: Boolean, rallyApproachLinkId: String?, atStep: Long?, timeoutSteps: Long?,
                ): List<ActionResult> {
                    submittedActions += 1
                    return sink.submitGroupRallyWait(unitIds, target, tier, cohortEscort, append, rallyApproachLinkId, atStep, timeoutSteps)
                }

                override fun submitGroupPatrol(
                    unitIds: Collection<String>, target: Position, cohortEscort: Boolean, append: Boolean, atStep: Long?,
                ): List<ActionResult> {
                    submittedActions += 1
                    return sink.submitGroupPatrol(unitIds, target, cohortEscort, append, atStep)
                }

                override fun submitReleaseRally(missionId: Long): ActionResult {
                    submittedActions += 1
                    return sink.submitReleaseRally(missionId)
                }

                override fun submitGroupMove(
                    unitIds: Collection<String>,
                    target: Position,
                    cohortEscort: Boolean,
                    append: Boolean,
                ): List<ActionResult> {
                    submittedActions += 1
                    return sink.submitGroupMove(unitIds, target, cohortEscort, append)
                }

                override fun submitGroupAttackMove(
                    unitIds: Collection<String>,
                    target: Position,
                    cohortEscort: Boolean,
                    append: Boolean,
                ): List<ActionResult> {
                    submittedActions += 1
                    return sink.submitGroupAttackMove(unitIds, target, cohortEscort, append)
                }
            }
            delegate.onStep(observation, wrappedSink)
        }

        override fun onMatchEnd() = delegate.onMatchEnd()
    }
    val corePack: Pair<Map<String, UnitDefinition>, MaintenanceContract> by lazy {
        val pack = when (val loaded = ContentLoader.loadBuiltInCorePack()) {
            is ContentResult.Success -> loaded.value
            is ContentResult.Failure -> fail("Failed to load built-in reforge:core: ${loaded.error}")
        }
        val requiredIds = MaintenanceContract.requiredBuildingTypeIds(pack.units)
        val prices = requiredIds.associateWith { id ->
            val def = pack.units.getValue(id)
            def.siteConstruction?.price ?: def.construction?.price ?: def.build?.price ?: 1000L
        }
        pack.units to MaintenanceContract(prices)
    }

    fun buildMap(
        w: Int,
        h: Int,
        resourcePools: Set<Pair<Int, Int>>,
        waterCells: Set<Pair<Int, Int>> = emptySet(),
        cliffCells: Set<Pair<Int, Int>> = emptySet(),
    ): MapDefinition {
        val cellCount = w * h
        val landBlocked = BooleanArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            cell in waterCells || cell in cliffCells
        }
        val waterBlocked = BooleanArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            cell !in waterCells
        }
        val hoverBlocked = BooleanArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            cell in cliffCells
        }
        val overCliffBlocked = BooleanArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            cell in waterCells
        }
        val overCliffWaterBlocked = BooleanArray(cellCount) { false }
        val poolFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in resourcePools }
        val bldBlocked = BooleanArray(cellCount) { false }
        val waterFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in waterCells }
        val cliffFlags = BooleanArray(cellCount) { idx -> ((idx % w) to (idx / w)) in cliffCells }
        val dummyTileSet = TileSetDefinition(
            firstGid = 1,
            name = "test",
            tileWidth = 20,
            tileHeight = 20,
            imagePath = Paths.get("dummy.png"),
            blockedTileIds = setOf(2),
            tileCount = 8,
            columns = 8,
            resourcePoolTileIds = setOf(3),
            waterTileIds = setOf(1),
            hoverBlockedTileIds = setOf(2),
            overCliffBlockedTileIds = emptySet(),
            buildingBlockedTileIds = emptySet(),
        )
        val gids = IntArray(cellCount) { idx ->
            val cell = (idx % w) to (idx / w)
            when {
                cell in waterCells -> 2
                cell in cliffCells -> 3
                cell in resourcePools -> 4
                else -> 1
            }
        }
        return MapDefinition(
            widthTiles = w,
            heightTiles = h,
            tileWidth = 20,
            tileHeight = 20,
            tileSets = listOf(dummyTileSet),
            groundGids = gids,
            blocking = BlockingGrid(w, h, landBlocked),
            waterBlockingOverride = BlockingGrid(w, h, waterBlocked),
            hoverBlockingOverride = BlockingGrid(w, h, hoverBlocked),
            overCliffBlockingOverride = BlockingGrid(w, h, overCliffBlocked),
            overCliffWaterBlockingOverride = BlockingGrid(w, h, overCliffWaterBlocked),
            resourcePoolsOverride = poolFlags,
            buildingBlockedOverride = bldBlocked,
            waterCellsOverride = waterFlags,
            nativeLiquidCellsOverride = waterFlags,
            cliffCellsOverride = cliffFlags,
            triggerInfo = MapTriggerInfo(mapType = "skirmish", properties = emptyMap()),
        )
    }

    fun buildSymmetricLandMap(): Pair<MapDefinition, List<Pair<Int, Int>>> {
        val w = 64
        val h = 64
        val halfPools = listOf(
            6 to 10,
            10 to 6,
            15 to 10,
            18 to 16,
            24 to 10,
            29 to 26,
        )
        val pools = LinkedHashSet<Pair<Int, Int>>()
        for ((x, y) in halfPools) {
            pools += x to y
            pools += (w - 1 - x) to (h - 1 - y)
        }
        return buildMap(w, h, pools) to listOf(10 to 10, 53 to 53)
    }

    fun buildSymmetricIslandMap(): Pair<MapDefinition, List<Pair<Int, Int>>> {
        val w = 56
        val h = 56
        val water = LinkedHashSet<Pair<Int, Int>>()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val onNw = x <= 21 && y <= 21
                val onSe = x >= 34 && y >= 34
                if (!onNw && !onSe) water += x to y
            }
        }
        val halfPools = listOf(
            6 to 10,
            10 to 6,
            16 to 8,
            8 to 16,
            16 to 16,
        )
        val pools = LinkedHashSet<Pair<Int, Int>>()
        for ((x, y) in halfPools) {
            pools += x to y
            pools += (w - 1 - x) to (h - 1 - y)
        }
        return buildMap(w, h, pools, waterCells = water) to listOf(10 to 10, 45 to 45)
    }

    fun buildFourPlayerFfaMap(): Pair<MapDefinition, List<Pair<Int, Int>>> {
        val w = 64
        val h = 64
        val corners = listOf(10 to 10, 53 to 10, 10 to 53, 53 to 53)
        val pools = LinkedHashSet<Pair<Int, Int>>()
        val baseOffsets = listOf(-4 to 0, 0 to -4, 5 to 0, 0 to 5)
        for ((cx, cy) in corners) {
            val sx = if (cx < w / 2) 1 else -1
            val sy = if (cy < h / 2) 1 else -1
            for ((dx, dy) in baseOffsets) {
                val px = (cx + dx * sx).coerceIn(3, w - 4)
                val py = (cy + dy * sy).coerceIn(3, h - 4)
                pools += px to py
            }
        }
        pools += 31 to 31
        pools += 32 to 32
        return buildMap(w, h, pools) to corners
    }

    fun buildTenPlayerRingMap(): Pair<MapDefinition, List<Pair<Int, Int>>> {
        val w = 84
        val h = 84
        val cx = w / 2.0
        val cy = h / 2.0
        val radius = 30.0
        val spawns = ArrayList<Pair<Int, Int>>(10)
        val pools = LinkedHashSet<Pair<Int, Int>>()
        for (i in 0 until 10) {
            val angle = (2.0 * PI * i) / 10.0
            val sx = (cx + cos(angle) * radius).roundToInt().coerceIn(7, w - 8)
            val sy = (cy + sin(angle) * radius).roundToInt().coerceIn(7, h - 8)
            spawns += sx to sy
            val p1x = (sx + cos(angle + 0.35) * 4.5).roundToInt().coerceIn(3, w - 4)
            val p1y = (sy + sin(angle + 0.35) * 4.5).roundToInt().coerceIn(3, w - 4)
            val p2x = (sx + cos(angle - 0.35) * 4.5).roundToInt().coerceIn(3, w - 4)
            val p2y = (sy + sin(angle - 0.35) * 4.5).roundToInt().coerceIn(3, w - 4)
            pools += p1x to p1y
            pools += p2x to p2y
        }
        pools += 40 to 40
        pools += 43 to 40
        pools += 40 to 43
        pools += 43 to 43
        return buildMap(w, h, pools) to spawns
    }

    fun duelSpawns(coords: List<Pair<Int, Int>>, playerIds: List<String>): List<UnitSpawn> =
        playerIds.mapIndexed { idx, pid ->
            val (tx, ty) = coords[idx]
            UnitSpawn("$pid-cc", pid, "commandCenter", Position(tx * 20.0 + 10.0, ty * 20.0 + 10.0), 0.0)
        }

    fun runAuditedMatch(
        label: String,
        mapKind: String,
        map: MapDefinition,
        players: List<Player>,
        spawns: List<UnitSpawn>,
        aiDifficulties: Map<String, BasicAiDifficulty>,
        seed: Int,
        startingCredits: Long = 4_000L,
        retention: TerrainRetention = TerrainRetention.MEMORY,
        maxSteps: Long = 36_000L,
    ): AuditedMatchResult {
        val (defs, maint) = corePack
        val objIds = spawns.mapIndexed { idx, u -> u.unitId to (idx + 1L) }.toMap()
        val scenario = Scenario(
            scenarioId = "eng-p022-005-$label-$seed",
            map = map,
            unitDefinitions = defs,
            players = players,
            units = spawns,
            coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
            timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
            movementContract = MovementContract(16.0, 4.0),
            automaticVision = KnowledgeRules(retention, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = true),
            combatContract = CombatContract(seed, -1, objIds, (spawns.size + 40).toLong()),
            economyContract = EconomyContract(players.associate { it.playerId to startingCredits }),
            maintenanceContract = maint,
            nukesEnabled = true,
            matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
        )
        val ctx = when (val init = SimulationContext.initialize(scenario)) {
            is InitResult.Accepted -> init.context
            is InitResult.Rejected -> fail("Init rejected for $label: ${init.error}")
        }
        val proxies = LinkedHashMap<String, AuditingAiProxy>()
        val probePlayerId = players.first().playerId
        try {
            for (player in players) {
                val diff = aiDifficulties[player.playerId] ?: continue
                val controller = BasicAiControllerFactory.create(diff) as BasicSkirmishAiController
                val proxy = AuditingAiProxy(controller)
                proxies[player.playerId] = proxy
                ctx.registerAiController(ctx.world, player.playerId, proxy)
            }

            var step = 0L
            var outcome: MatchOutcomeObservation? = null
            while (step < maxSteps) {
                ctx.advance(Step(step, 1.0, "sim-tick"))
                step += 1L
                if (step % 30L == 0L || step == maxSteps) {
                    val currentOutcome = ctx.observePlayer(ctx.world, probePlayerId).matchOutcome
                    if (currentOutcome?.isFinished == true) {
                        outcome = currentOutcome
                        break
                    }
                }
            }
            if (outcome == null) {
                outcome = ctx.observePlayer(ctx.world, probePlayerId).matchOutcome
            }
            val finalCredits = LinkedHashMap<String, Long>()
            val finalUnits = LinkedHashMap<String, Int>()
            val sig = ArrayList<String>()
            val allAliveIds = LinkedHashSet<String>()
            for (p in players) {
                val obs = ctx.observePlayer(ctx.world, p.playerId)
                finalCredits[p.playerId] = (obs.credits ?: 0.0).roundToInt().toLong()
                val ownAlive = obs.units.filter { it.ownerPlayerId == p.playerId && it.alive }
                finalUnits[p.playerId] = ownAlive.size
                for (u in ownAlive.sortedBy { it.unitId }) {
                    if (allAliveIds.add(u.unitId)) {
                        val hp = (u.health ?: 0.0).roundToInt()
                        sig += "${u.unitId}:${u.typeId}:${u.ownerPlayerId}:${u.position.x.roundToInt()},${u.position.y.roundToInt()}:$hp"
                    }
                }
            }
            val winnerTeam = outcome?.winningTeamId
            val winnerPlayers = players.filter { it.teamId == winnerTeam }.map { it.playerId }
            return AuditedMatchResult(
                label = label,
                mapKind = mapKind,
                seed = seed,
                finished = outcome?.isFinished == true,
                finishStep = outcome?.finishedAtStep ?: step,
                winnerTeamId = winnerTeam,
                winnerPlayerIds = winnerPlayers,
                surrenderCalls = proxies.values.sumOf { it.surrenderCalls },
                fogLeakViolations = proxies.values.flatMap { it.fogLeakViolations },
                submittedActionsByPlayer = proxies.mapValues { it.value.submittedActions },
                finalUnitsByPlayer = finalUnits,
                finalCreditsByPlayer = finalCredits,
                unitSignature = sig.sorted(),
            )
        } finally {
            ctx.close()
        }
    }
}

@Tag("heavy-bench")
class EngP022005DifficultyMatrixHeavyStressTest {

    @Test
    fun `multi-map multi-mode headless completion matrix resolves cleanly with zero surrenders`() {
        val (landMap, landSpawns) = EngP022005MatchAuditSupport.buildSymmetricLandMap()
        val (islandMap, islandSpawns) = EngP022005MatchAuditSupport.buildSymmetricIslandMap()
        val (ffa4Map, ffa4Coords) = EngP022005MatchAuditSupport.buildFourPlayerFfaMap()
        val (ffa10Map, ffa10Coords) = EngP022005MatchAuditSupport.buildTenPlayerRingMap()
        val landPlayers = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val ffa4Players = listOf(
            Player("p1", PlayerControl.AI, "team-1"),
            Player("p2", PlayerControl.AI, "team-2"),
            Player("p3", PlayerControl.AI, "team-3"),
            Player("p4", PlayerControl.AI, "team-4"),
        )
        val ally2v2Players = listOf(
            Player("p1", PlayerControl.LOCAL, "team-A"),
            Player("p2", PlayerControl.AI, "team-A"),
            Player("p3", PlayerControl.AI, "team-B"),
            Player("p4", PlayerControl.AI, "team-B"),
        )
        val ffa10Players = (1..10).map { i -> Player("p$i", PlayerControl.AI, "team-$i") }
        val ffa10Diffs = ffa10Players.associate { p ->
            val idx = p.playerId.removePrefix("p").toInt()
            p.playerId to when {
                idx % 3 == 1 -> BasicAiDifficulty.HARD
                idx % 3 == 2 -> BasicAiDifficulty.NORMAL
                else -> BasicAiDifficulty.EASY
            }
        }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val (landRes, islandRes, ffa4Res, ally2v2Res, ffa10Res) = try {
            val fLand = pool.submit<AuditedMatchResult> {
                EngP022005MatchAuditSupport.runAuditedMatch(
                    label = "land-1v1",
                    mapKind = "land-64x64",
                    map = landMap,
                    players = landPlayers,
                    spawns = EngP022005MatchAuditSupport.duelSpawns(landSpawns, listOf("p1", "p2")),
                    aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                    seed = 2026501,
                    maxSteps = 96_000L,
                )
            }
            val fIsland = pool.submit<AuditedMatchResult> {
                EngP022005MatchAuditSupport.runAuditedMatch(
                    label = "island-1v1",
                    mapKind = "island-56x56",
                    map = islandMap,
                    players = landPlayers,
                    spawns = EngP022005MatchAuditSupport.duelSpawns(islandSpawns, listOf("p1", "p2")),
                    aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                    seed = 2026502,
                    maxSteps = 110_000L,
                )
            }
            val fFfa4 = pool.submit<AuditedMatchResult> {
                EngP022005MatchAuditSupport.runAuditedMatch(
                    label = "ffa-4p",
                    mapKind = "land-4p-64x64",
                    map = ffa4Map,
                    players = ffa4Players,
                    spawns = EngP022005MatchAuditSupport.duelSpawns(ffa4Coords, ffa4Players.map { it.playerId }),
                    aiDifficulties = mapOf(
                        "p1" to BasicAiDifficulty.HARD,
                        "p2" to BasicAiDifficulty.NORMAL,
                        "p3" to BasicAiDifficulty.NORMAL,
                        "p4" to BasicAiDifficulty.EASY,
                    ),
                    seed = 2026503,
                    maxSteps = 260_000L,
                )
            }
            val fAlly2v2 = pool.submit<AuditedMatchResult> {
                EngP022005MatchAuditSupport.runAuditedMatch(
                    label = "ally-2v2",
                    mapKind = "land-2v2-64x64",
                    map = ffa4Map,
                    players = ally2v2Players,
                    spawns = EngP022005MatchAuditSupport.duelSpawns(ffa4Coords, ally2v2Players.map { it.playerId }),
                    aiDifficulties = mapOf(
                        "p2" to BasicAiDifficulty.HARD,
                        "p3" to BasicAiDifficulty.NORMAL,
                        "p4" to BasicAiDifficulty.EASY,
                    ),
                    seed = 2026504,
                    maxSteps = 100_000L,
                )
            }
            val fFfa10 = pool.submit<AuditedMatchResult> {
                EngP022005MatchAuditSupport.runAuditedMatch(
                    label = "ffa-10p",
                    mapKind = "ring-10p-84x84",
                    map = ffa10Map,
                    players = ffa10Players,
                    spawns = EngP022005MatchAuditSupport.duelSpawns(ffa10Coords, ffa10Players.map { it.playerId }),
                    aiDifficulties = ffa10Diffs,
                    seed = 2026505,
                    maxSteps = 110_000L,
                )
            }
            listOf(fLand.get(), fIsland.get(), fFfa4.get(), fAlly2v2.get(), fFfa10.get())
        } finally {
            pool.shutdownNow()
        }

        for (r in listOf(landRes, islandRes, ffa4Res, ally2v2Res, ffa10Res)) {
            assertTrue(r.finished, "${r.label} must resolve naturally without stalling")
            assertEquals(0, r.surrenderCalls, "${r.label} must never surrender")
            assertTrue(r.fogLeakViolations.isEmpty(), "Fog leak in ${r.label}: ${r.fogLeakViolations}")
        }
    }

    @Test
    fun `full-completion 72000-step memory and hardcore fog matches replay deterministically`() {
        val (landMap, landSpawns) = EngP022005MatchAuditSupport.buildSymmetricLandMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        for (retention in listOf(TerrainRetention.MEMORY, TerrainRetention.HARDCORE_FORGET)) {
            val runA = EngP022005MatchAuditSupport.runAuditedMatch(
                label = "det-${retention.name.lowercase()}-A",
                mapKind = "land-64x64",
                map = landMap,
                players = players,
                spawns = EngP022005MatchAuditSupport.duelSpawns(landSpawns, listOf("p1", "p2")),
                aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                seed = 777101,
                retention = retention,
                maxSteps = 72_000L,
            )
            val runB = EngP022005MatchAuditSupport.runAuditedMatch(
                label = "det-${retention.name.lowercase()}-B",
                mapKind = "land-64x64",
                map = landMap,
                players = players,
                spawns = EngP022005MatchAuditSupport.duelSpawns(landSpawns, listOf("p1", "p2")),
                aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                seed = 777101,
                retention = retention,
                maxSteps = 72_000L,
            )
            assertTrue(runA.finished, "Match under $retention fog must finish cleanly")
            assertEquals(runA.finished, runB.finished)
            assertEquals(runA.finishStep, runB.finishStep, "Same seed must finish on exact same step under $retention")
            assertEquals(runA.winnerTeamId, runB.winnerTeamId, "Same seed must produce identical winner under $retention")
            assertEquals(runA.submittedActionsByPlayer, runB.submittedActionsByPlayer, "Action counts must match under $retention")
            assertEquals(runA.finalCreditsByPlayer, runB.finalCreditsByPlayer, "Final credits must match under $retention")
            assertEquals(runA.unitSignature, runB.unitSignature, "Final unit positions & HP must match 100% under $retention")
            assertEquals(0, runA.surrenderCalls)
            assertTrue(runA.fogLeakViolations.isEmpty())
        }
    }

    @Test
    fun `statistical difficulty gradient achieves HARD over NORMAL and NORMAL over EASY across land and island maps`() {
        val (landMap, landSpawns) = EngP022005MatchAuditSupport.buildSymmetricLandMap()
        val (islandMap, islandSpawns) = EngP022005MatchAuditSupport.buildSymmetricIslandMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )

        data class MatchupSpec(
            val series: String,
            val mapKind: String,
            val map: MapDefinition,
            val spawns: List<Pair<Int, Int>>,
            val seed: Int,
            val p1Diff: BasicAiDifficulty,
            val p2Diff: BasicAiDifficulty,
        )

        val matchups = listOf(
            MatchupSpec("HARD_vs_NORMAL", "land", landMap, landSpawns, 101, BasicAiDifficulty.HARD, BasicAiDifficulty.NORMAL),
            MatchupSpec("HARD_vs_NORMAL", "land", landMap, landSpawns, 102, BasicAiDifficulty.HARD, BasicAiDifficulty.NORMAL),
            MatchupSpec("HARD_vs_NORMAL", "land", landMap, landSpawns, 103, BasicAiDifficulty.NORMAL, BasicAiDifficulty.HARD),
            MatchupSpec("HARD_vs_NORMAL", "land", landMap, landSpawns, 104, BasicAiDifficulty.NORMAL, BasicAiDifficulty.HARD),
            MatchupSpec("HARD_vs_NORMAL", "island", islandMap, islandSpawns, 201, BasicAiDifficulty.HARD, BasicAiDifficulty.NORMAL),
            MatchupSpec("HARD_vs_NORMAL", "island", islandMap, islandSpawns, 202, BasicAiDifficulty.HARD, BasicAiDifficulty.NORMAL),
            MatchupSpec("HARD_vs_NORMAL", "island", islandMap, islandSpawns, 203, BasicAiDifficulty.NORMAL, BasicAiDifficulty.HARD),
            MatchupSpec("HARD_vs_NORMAL", "island", islandMap, islandSpawns, 204, BasicAiDifficulty.NORMAL, BasicAiDifficulty.HARD),
            MatchupSpec("NORMAL_vs_EASY", "land", landMap, landSpawns, 301, BasicAiDifficulty.NORMAL, BasicAiDifficulty.EASY),
            MatchupSpec("NORMAL_vs_EASY", "land", landMap, landSpawns, 302, BasicAiDifficulty.NORMAL, BasicAiDifficulty.EASY),
            MatchupSpec("NORMAL_vs_EASY", "land", landMap, landSpawns, 303, BasicAiDifficulty.EASY, BasicAiDifficulty.NORMAL),
            MatchupSpec("NORMAL_vs_EASY", "land", landMap, landSpawns, 304, BasicAiDifficulty.EASY, BasicAiDifficulty.NORMAL),
            MatchupSpec("NORMAL_vs_EASY", "island", islandMap, islandSpawns, 401, BasicAiDifficulty.NORMAL, BasicAiDifficulty.EASY),
            MatchupSpec("NORMAL_vs_EASY", "island", islandMap, islandSpawns, 402, BasicAiDifficulty.NORMAL, BasicAiDifficulty.EASY),
            MatchupSpec("NORMAL_vs_EASY", "island", islandMap, islandSpawns, 403, BasicAiDifficulty.EASY, BasicAiDifficulty.NORMAL),
            MatchupSpec("NORMAL_vs_EASY", "island", islandMap, islandSpawns, 404, BasicAiDifficulty.EASY, BasicAiDifficulty.NORMAL),
        )

        var hardWins = 0
        var hardTotal = 0
        var normalWins = 0
        var normalTotal = 0

        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        val results = try {
            val futures = matchups.map { m ->
                pool.submit<Pair<MatchupSpec, AuditedMatchResult>> {
                    m to EngP022005MatchAuditSupport.runAuditedMatch(
                        label = "${m.series}-${m.mapKind}-${m.seed}",
                        mapKind = m.mapKind,
                        map = m.map,
                        players = players,
                        spawns = EngP022005MatchAuditSupport.duelSpawns(m.spawns, listOf("p1", "p2")),
                        aiDifficulties = mapOf("p1" to m.p1Diff, "p2" to m.p2Diff),
                        seed = m.seed,
                        maxSteps = if (m.mapKind == "island") 300_000L else 90_000L,
                    )
                }
            }
            futures.map { it.get() }
        } finally {
            pool.shutdownNow()
        }

        val stalled = ArrayList<String>()
        for ((m, res) in results) {
            val winnerPid = res.winnerPlayerIds.singleOrNull()
            val winnerDiff = when (winnerPid) {
                "p1" -> m.p1Diff
                "p2" -> m.p2Diff
                else -> null
            }
            if (!res.finished) stalled += "${m.series}-${m.mapKind}-${m.seed}"
            assertEquals(0, res.surrenderCalls)
            assertTrue(res.fogLeakViolations.isEmpty(), "Fog leak in ${m.series}-${m.seed}: ${res.fogLeakViolations}")
            if (m.series == "HARD_vs_NORMAL") {
                hardTotal += 1
                if (winnerDiff == BasicAiDifficulty.HARD) hardWins += 1
            } else {
                normalTotal += 1
                if (winnerDiff == BasicAiDifficulty.NORMAL) normalWins += 1
            }
        }

        assertTrue(stalled.isEmpty(), "Matches must resolve naturally without stalling: $stalled")
        assertTrue(
            hardWins >= 6,
            "Expected HARD to beat NORMAL in at least 6/$hardTotal matches (75%+), got $hardWins/$hardTotal",
        )
        assertTrue(
            normalWins >= 6,
            "Expected NORMAL to beat EASY in at least 6/$normalTotal matches (75%+), got $normalWins/$normalTotal",
        )
    }
}

package com.rustedwarfare.reforge.core.ai

import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.KnowledgeRules
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.sim.*
import java.nio.file.Path
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

private data class AuditedMatchResult(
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

private class AuditingAiProxy(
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
        val wrappedSink = object : AiCommandSink {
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

class EngP022005DifficultyMatrixAndDeterminismTest {

    private val corePack: Pair<Map<String, UnitDefinition>, MaintenanceContract> by lazy {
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

    private fun buildMap(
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
            imagePath = Path.of("dummy.png"),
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

    private fun buildSymmetricLandMap(): Pair<MapDefinition, List<Pair<Int, Int>>> {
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

    private fun buildSymmetricIslandMap(): Pair<MapDefinition, List<Pair<Int, Int>>> {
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

    private fun buildFourPlayerFfaMap(): Pair<MapDefinition, List<Pair<Int, Int>>> {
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

    private fun buildTenPlayerRingMap(): Pair<MapDefinition, List<Pair<Int, Int>>> {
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
            val p1y = (sy + sin(angle + 0.35) * 4.5).roundToInt().coerceIn(3, h - 4)
            val p2x = (sx + cos(angle - 0.35) * 4.5).roundToInt().coerceIn(3, w - 4)
            val p2y = (sy + sin(angle - 0.35) * 4.5).roundToInt().coerceIn(3, h - 4)
            pools += p1x to p1y
            pools += p2x to p2y
        }
        pools += 40 to 40
        pools += 43 to 40
        pools += 40 to 43
        pools += 43 to 43
        return buildMap(w, h, pools) to spawns
    }

    private fun runAuditedMatch(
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
            if (outcome?.isFinished != true) {
                for (p in players) {
                    val obs = ctx.observePlayer(ctx.world, p.playerId)
                    val own = obs.units.filter { it.ownerPlayerId == p.playerId && it.alive }
                    val counts = own.groupingBy { it.typeId }.eachCount()
                    val sampleUnits = own.take(12).joinToString(", ") {
                        "${it.typeId}@(${it.position.x.roundToInt()},${it.position.y.roundToInt()})[hp=${it.health?.roundToInt()},t=${it.tasks.map { t -> t.kind }}]"
                    }
                    println("  [STALL_DUMP] $label ${p.playerId} credits=${obs.credits?.roundToInt()} total=${own.size} counts=$counts sample=[$sampleUnits]")
                }
            }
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

    private fun duelSpawns(coords: List<Pair<Int, Int>>, playerIds: List<String>): List<UnitSpawn> =
        playerIds.mapIndexed { idx, pid ->
            val (tx, ty) = coords[idx]
            UnitSpawn("$pid-cc", pid, "commandCenter", Position(tx * 20.0 + 10.0, ty * 20.0 + 10.0), 0.0)
        }

    @Test
    fun `multi-map multi-mode headless completion matrix resolves cleanly with zero surrenders`() {
        // 1. Standard Land 1v1 (HARD vs NORMAL)
        val (landMap, landSpawns) = buildSymmetricLandMap()
        val (islandMap, islandSpawns) = buildSymmetricIslandMap()
        val (ffa4Map, ffa4Coords) = buildFourPlayerFfaMap()
        val (ffa10Map, ffa10Coords) = buildTenPlayerRingMap()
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
                runAuditedMatch(
                    label = "land-1v1",
                    mapKind = "land-64x64",
                    map = landMap,
                    players = landPlayers,
                    spawns = duelSpawns(landSpawns, listOf("p1", "p2")),
                    aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                    seed = 2026501,
                    // v0.8.30: scout/mech torso idle return slightly shifts battle pacing; p1 finishes demolishing p2 naturally.
                    maxSteps = 96_000L,
                )
            }
            val fIsland = pool.submit<AuditedMatchResult> {
                runAuditedMatch(
                    label = "island-1v1",
                    mapKind = "island-56x56",
                    map = islandMap,
                    players = landPlayers,
                    spawns = duelSpawns(islandSpawns, listOf("p1", "p2")),
                    aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                    seed = 2026502,
                    // ENG-P026-001: small naval units reverting to circular turn-in-place slightly shifts island mirror pacing.
                    maxSteps = 110_000L,
                )
            }
            val fFfa4 = pool.submit<AuditedMatchResult> {
                runAuditedMatch(
                    label = "ffa-4p",
                    mapKind = "land-4p-64x64",
                    map = ffa4Map,
                    players = ffa4Players,
                    spawns = duelSpawns(ffa4Coords, ffa4Players.map { it.playerId }),
                    aiDifficulties = mapOf(
                        "p1" to BasicAiDifficulty.HARD,
                        "p2" to BasicAiDifficulty.NORMAL,
                        "p3" to BasicAiDifficulty.NORMAL,
                        "p4" to BasicAiDifficulty.EASY,
                    ),
                    seed = 2026503,
                    // ENG-TEST015-002 / ENG-TEST015-004: calibrated capsule hulls + centrifugal factory ejection
                    // keep all 4 factories flowing cleanly without jamming; allow 3-way late FFA attrition to finish naturally.
                    maxSteps = 260_000L,
                )
            }
            val fAlly2v2 = pool.submit<AuditedMatchResult> {
                runAuditedMatch(
                    label = "ally-2v2",
                    mapKind = "land-2v2-64x64",
                    map = ffa4Map,
                    players = ally2v2Players,
                    spawns = duelSpawns(ffa4Coords, ally2v2Players.map { it.playerId }),
                    aiDifficulties = mapOf(
                        "p2" to BasicAiDifficulty.HARD,
                        "p3" to BasicAiDifficulty.NORMAL,
                        "p4" to BasicAiDifficulty.EASY,
                    ),
                    seed = 2026504,
                    // ENG-P026-001: returning 8 mass-produced regular units to circles shifts 2v2 battle pacing slightly
                    // (p1 CC already at 102 HP at step 72,000 with p3 units closing in).
                    maxSteps = 100_000L,
                )
            }
            val fFfa10 = pool.submit<AuditedMatchResult> {
                runAuditedMatch(
                    label = "ffa-10p",
                    mapKind = "ring-10p-84x84",
                    map = ffa10Map,
                    players = ffa10Players,
                    spawns = duelSpawns(ffa10Coords, ffa10Players.map { it.playerId }),
                    aiDifficulties = ffa10Diffs,
                    seed = 2026505,
                    // ENG-TEST015-003: non-fluid `!canTurnInPlace` anti-twitch shifts late 10-player land battle pacing
                    // slightly (resolves naturally at step 97,327 with p7 winning, zero stall; ffa-4p improved 161k -> 97k).
                    maxSteps = 110_000L,
                )
            }
            listOf(fLand.get(), fIsland.get(), fFfa4.get(), fAlly2v2.get(), fFfa10.get())
        } finally {
            pool.shutdownNow()
        }

        println("[MATRIX] ${landRes.label}: finished=${landRes.finished} step=${landRes.finishStep} winner=${landRes.winnerPlayerIds} units=${landRes.finalUnitsByPlayer}")
        println("[MATRIX] ${islandRes.label}: finished=${islandRes.finished} step=${islandRes.finishStep} winner=${islandRes.winnerPlayerIds} units=${islandRes.finalUnitsByPlayer}")
        println("[MATRIX] ${ffa4Res.label}: finished=${ffa4Res.finished} step=${ffa4Res.finishStep} winner=${ffa4Res.winnerPlayerIds} units=${ffa4Res.finalUnitsByPlayer}")
        println("[MATRIX] ${ally2v2Res.label}: finished=${ally2v2Res.finished} step=${ally2v2Res.finishStep} winnerTeam=${ally2v2Res.winnerTeamId} units=${ally2v2Res.finalUnitsByPlayer}")
        println("[MATRIX] ${ffa10Res.label}: finished=${ffa10Res.finished} step=${ffa10Res.finishStep} winner=${ffa10Res.winnerPlayerIds} units=${ffa10Res.finalUnitsByPlayer}")

        for (r in listOf(landRes, islandRes, ffa4Res, ally2v2Res, ffa10Res)) {
            assertTrue(r.finished, "${r.label} must resolve naturally without stalling")
            assertEquals(0, r.surrenderCalls, "${r.label} must never surrender")
            assertTrue(r.fogLeakViolations.isEmpty(), "Fog leak in ${r.label}: ${r.fogLeakViolations}")
        }
    }

    @Test
    fun `memory and hardcore fog enforce zero black-fog leak, zero credit cheat, and 100 percent replay determinism`() {
        val (landMap, landSpawns) = buildSymmetricLandMap()
        val players = listOf(
            Player("p1", PlayerControl.AI, "team-A"),
            Player("p2", PlayerControl.AI, "team-B"),
        )
        val (defs, maint) = corePack
        val baseSpawns = listOf(
            UnitSpawn("p1-cc", "p1", "commandCenter", Position(landSpawns[0].first * 20.0 + 10.0, landSpawns[0].second * 20.0 + 10.0), 0.0),
            UnitSpawn("p2-cc", "p2", "commandCenter", Position(landSpawns[1].first * 20.0 + 10.0, landSpawns[1].second * 20.0 + 10.0), 0.0),
        )
        val trapSpawns = baseSpawns + UnitSpawn("p2-secret-tank", "p2", "c_tank", Position(140.0, 1080.0), 0.0)

        // Counterfactual zero-leak proof under HARDCORE_FORGET:
        // Compare identical matches WITH vs WITHOUT `p2-secret-tank` hidden in black fog.
        // Prior to visual contact, `p1` must NEVER target `p2-secret-tank` AND must emit the exact
        // same action stream (proving the hidden unit in black fog has zero causal influence on AI decisions).
        fun runFogAudit(scenarioId: String, spawns: List<UnitSpawn>): Pair<List<String>, Boolean> {
            val scenario = Scenario(
                scenarioId = scenarioId,
                map = landMap,
                unitDefinitions = defs,
                players = players,
                units = spawns,
                coordinateModel = CoordinateModel("p001.coordinate.v1", "2d", "x-right", "y-down", "top-left", "world-unit", "double", "ieee754-binary64"),
                timeModel = TimeModel("p001.time.v1", "sim-tick", "ieee754-binary64", "fixed-explicit-delta"),
                movementContract = MovementContract(16.0, 4.0),
                automaticVision = KnowledgeRules(TerrainRetention.HARDCORE_FORGET, PathInformationSource.PLAYER_KNOWLEDGE, shareAlliedVision = false),
                combatContract = CombatContract(90901, -1, spawns.mapIndexed { i, u -> u.unitId to (i + 1L) }.toMap(), 80L),
                economyContract = EconomyContract(mapOf("p1" to 4_000L, "p2" to 4_000L)),
                maintenanceContract = maint,
                nukesEnabled = true,
                matchRulesContract = MatchRulesContract(MatchWinMode.STANDARD, 1.0f),
            )
            val ctx = (SimulationContext.initialize(scenario) as InitResult.Accepted).context
            try {
                val p1Delegate = BasicSkirmishAiController(BasicAiProfile.HARD)
                var p1SawSecret = false
                var p1LeakedSecret = false
                val preContactTrace = ArrayList<String>()
                ctx.registerAiController(ctx.world, "p1", object : AiController {
                    override val id: String get() = p1Delegate.id
                    override fun onMatchStart(context: AiMatchContext) = p1Delegate.onMatchStart(context)
                    override fun shouldRun(stepIndex: Long): Boolean = p1Delegate.shouldRun(stepIndex)
                    override fun onStep(observation: PlayerObservation, sink: AiCommandSink) {
                        if (observation.units.any { it.unitId == "p2-secret-tank" }) p1SawSecret = true
                        val wrapped = object : AiCommandSink by sink {
                            override fun submit(action: Action): ActionResult {
                                if (!p1SawSecret) {
                                    if (action is AttackAction && action.targetUnitId == "p2-secret-tank") {
                                        p1LeakedSecret = true
                                    }
                                    preContactTrace += "${observation.stepIndex}:${action.javaClass.simpleName}:${action.actionId}"
                                }
                                return sink.submit(action)
                            }

                            override fun submitGroupAttackMove(
                                unitIds: Collection<String>,
                                target: Position,
                                cohortEscort: Boolean,
                                append: Boolean,
                            ): List<ActionResult> {
                                if (!p1SawSecret) {
                                    preContactTrace += "${observation.stepIndex}:GAM:${unitIds.size}@${target.x.toInt()},${target.y.toInt()}"
                                }
                                return sink.submitGroupAttackMove(unitIds, target, cohortEscort, append)
                            }
                        }
                        p1Delegate.onStep(observation, wrapped)
                    }

                    override fun onMatchEnd() = p1Delegate.onMatchEnd()
                })
                ctx.registerAiController(ctx.world, "p2", NoOpAiController)
                var prevCredits = 4_000.0
                for (s in 0L until 2_400L) {
                    ctx.advance(Step(s, 1.0, "sim-tick"))
                    val curCredits = ctx.observePlayer(ctx.world, "p1").credits ?: 0.0
                    val delta = curCredits - prevCredits
                    assertTrue(delta < 500.0, "Unexpected credit jump on step $s: $prevCredits -> $curCredits")
                    prevCredits = curCredits
                    if (p1SawSecret) break
                }
                return preContactTrace to p1LeakedSecret
            } finally {
                ctx.close()
            }
        }

        val (traceWithSecret, leakedSecret) = runFogAudit("eng-p022-005-fog-trap-with", trapSpawns)
        val (traceWithoutSecret, _) = runFogAudit("eng-p022-005-fog-trap-without", baseSpawns)
        assertFalse(leakedSecret, "AI must never target a unit hidden in black fog prior to visual contact")
        assertTrue(traceWithSecret.isNotEmpty(), "AI must submit active commands during fog audit")
        assertEquals(
            traceWithoutSecret.take(traceWithSecret.size),
            traceWithSecret,
            "Prior to visual contact, AI decisions must be 100% invariant to a hidden enemy unit in black fog",
        )

        // 2. 100% same-seed replay determinism across BOTH Memory Fog and Hardcore Fog
        for (retention in listOf(TerrainRetention.MEMORY, TerrainRetention.HARDCORE_FORGET)) {
            val runA = runAuditedMatch(
                label = "det-${retention.name.lowercase()}-A",
                mapKind = "land-64x64",
                map = landMap,
                players = players,
                spawns = duelSpawns(landSpawns, listOf("p1", "p2")),
                aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                seed = 777101,
                retention = retention,
                maxSteps = 72_000L,
            )
            val runB = runAuditedMatch(
                label = "det-${retention.name.lowercase()}-B",
                mapKind = "land-64x64",
                map = landMap,
                players = players,
                spawns = duelSpawns(landSpawns, listOf("p1", "p2")),
                aiDifficulties = mapOf("p1" to BasicAiDifficulty.HARD, "p2" to BasicAiDifficulty.NORMAL),
                seed = 777101,
                retention = retention,
                maxSteps = 72_000L,
            )
            println("[DETERMINISM] retention=$retention finished=${runA.finished} step=${runA.finishStep} winner=${runA.winnerPlayerIds} actions=${runA.submittedActionsByPlayer}")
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
        val (landMap, landSpawns) = buildSymmetricLandMap()
        val (islandMap, islandSpawns) = buildSymmetricIslandMap()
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
            // HARD vs NORMAL (8 matches: 4 Land + 4 Island, side-swapped)
            MatchupSpec("HARD_vs_NORMAL", "land", landMap, landSpawns, 101, BasicAiDifficulty.HARD, BasicAiDifficulty.NORMAL),
            MatchupSpec("HARD_vs_NORMAL", "land", landMap, landSpawns, 102, BasicAiDifficulty.HARD, BasicAiDifficulty.NORMAL),
            MatchupSpec("HARD_vs_NORMAL", "land", landMap, landSpawns, 103, BasicAiDifficulty.NORMAL, BasicAiDifficulty.HARD),
            MatchupSpec("HARD_vs_NORMAL", "land", landMap, landSpawns, 104, BasicAiDifficulty.NORMAL, BasicAiDifficulty.HARD),
            MatchupSpec("HARD_vs_NORMAL", "island", islandMap, islandSpawns, 201, BasicAiDifficulty.HARD, BasicAiDifficulty.NORMAL),
            MatchupSpec("HARD_vs_NORMAL", "island", islandMap, islandSpawns, 202, BasicAiDifficulty.HARD, BasicAiDifficulty.NORMAL),
            MatchupSpec("HARD_vs_NORMAL", "island", islandMap, islandSpawns, 203, BasicAiDifficulty.NORMAL, BasicAiDifficulty.HARD),
            MatchupSpec("HARD_vs_NORMAL", "island", islandMap, islandSpawns, 204, BasicAiDifficulty.NORMAL, BasicAiDifficulty.HARD),

            // NORMAL vs EASY (8 matches: 4 Land + 4 Island, side-swapped)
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
                    m to runAuditedMatch(
                        label = "${m.series}-${m.mapKind}-${m.seed}",
                        mapKind = m.mapKind,
                        map = m.map,
                        players = players,
                        spawns = duelSpawns(m.spawns, listOf("p1", "p2")),
                        aiDifficulties = mapOf("p1" to m.p1Diff, "p2" to m.p2Diff),
                        seed = m.seed,
                        // ENG-TEST015-002 / ENG-P026-004: calibrated capsules + elastic flow-field & ATTACK_MOVE corridor
                        // pacing shift cross-sea island attrition timing (e.g. HARD_vs_NORMAL-island-204 resolves naturally
                        // at step 271,073 with p2(HARD) winning 48 vs 0, zero stall); keep the exact original seed sequence
                        // 101..404 and allow cross-sea island attrition to finish naturally.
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
            println(
                "[GRADIENT] ${m.series} | map=${m.mapKind} | seed=${m.seed} | p1=${m.p1Diff} vs p2=${m.p2Diff} | " +
                    "finished=${res.finished} | step=${res.finishStep} | winner=$winnerPid($winnerDiff) | units=${res.finalUnitsByPlayer}",
            )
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

        println("[GRADIENT_SUMMARY] HARD_vs_NORMAL=$hardWins/$hardTotal | NORMAL_vs_EASY=$normalWins/$normalTotal | stalled=$stalled")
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
